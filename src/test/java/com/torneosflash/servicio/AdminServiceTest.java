package com.torneosflash.servicio;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.torneosflash.dao.ConexionDB;
import com.torneosflash.dao.GenericDAO;
import com.torneosflash.socketio.SocketEspia;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdminServiceTest {

    @Test
    void estadisticasSumaGananciaYSobrantesSinAfectarLosApartadosIndividualesYCalculaAportePorJugador() {
        Map<String, BigDecimal> montosPorCategoria = Map.of(
                "sorteos", new BigDecimal("1000.00"),
                "misiones", new BigDecimal("500.00"),
                "logros", new BigDecimal("250.00"),
                "leaderboard", new BigDecimal("750.00"),
                "devolucion", new BigDecimal("750.00"),
                "ganancia", new BigDecimal("1250.00"),
                "referidos", new BigDecimal("500.00")
        );

        GenericDAO daoFalso = new GenericDAO(null) {
            @Override
            public JsonObject queryOne(String sql, Object... params) {
                JsonObject fila = new JsonObject();
                if (sql.contains("FROM users")) {
                    fila.addProperty("total", new BigDecimal("150000.00"));
                    return fila;
                }
                if (sql.contains("FROM leaderboard_cut_payments") && sql.contains("user_id = ?")) {
                    assertEquals(7, params[0]);
                    fila.addProperty("total", new BigDecimal("375.50"));
                    return fila;
                }
                if (sql.contains("FROM admin_wallet WHERE categoria = ?")) {
                    String cat = (String) params[0];
                    fila.addProperty("total", montosPorCategoria.getOrDefault(cat, BigDecimal.ZERO));
                    return fila;
                }
                if (sql.contains("FROM admin_wallet WHERE monto > 0")) {
                    fila.addProperty("total", new BigDecimal("5000.00"));
                    return fila;
                }
                return null;
            }

            @Override
            public ArrayList<JsonObject> query(String sql, Object... params) {
                ArrayList<JsonObject> lista = new ArrayList<>();

                JsonObject u1 = new JsonObject();
                u1.addProperty("id", 10);
                u1.addProperty("username", "jugador_uno");
                u1.addProperty("email", "uno@example.invalid");
                u1.addProperty("saldo", new BigDecimal("12000.00"));
                u1.addProperty("tipo_suscripcion", "gratis");
                u1.addProperty("ganancia_generada", new BigDecimal("625.00"));
                u1.addProperty("gen_sorteos", new BigDecimal("500.00"));
                u1.addProperty("gen_misiones", new BigDecimal("250.00"));
                u1.addProperty("gen_logros", new BigDecimal("125.50"));
                u1.addProperty("gen_leaderboard", new BigDecimal("375.00"));
                u1.addProperty("gen_devolucion", new BigDecimal("375.00"));
                u1.addProperty("gen_referidos", new BigDecimal("250.00"));
                lista.add(u1);

                JsonObject u2 = new JsonObject();
                u2.addProperty("id", 11);
                u2.addProperty("username", "jugador_nuevo");
                u2.addProperty("email", "nuevo@example.invalid");
                u2.addProperty("saldo", BigDecimal.ZERO);
                u2.addProperty("tipo_suscripcion", "gratis");
                lista.add(u2);

                return lista;
            }
        };

        AdminService servicio = new AdminService(daoFalso, null, null, null, null, null);
        JsonObject stats = servicio.estadisticas(7);

        // Las cuentas originales permanecen intactas y separadas
        assertMonto("5000.00", stats.get("totalGanancias").getAsBigDecimal());
        JsonObject desglose = stats.getAsJsonObject("desglose");
        assertNotNull(desglose);
        assertMonto("1250.00", desglose.get("ganancia").getAsBigDecimal());
        assertMonto("375.50", stats.get("gananciaAdminLeaderboard").getAsBigDecimal());

        // Histórico vs Actual descontado por categoría
        JsonObject desgloseHistorico = stats.getAsJsonObject("desgloseHistorico");
        JsonObject desgloseActual = stats.getAsJsonObject("desgloseActual");
        JsonObject desgloseDescontado = stats.getAsJsonObject("desgloseDescontado");
        assertNotNull(desgloseHistorico);
        assertNotNull(desgloseActual);
        assertNotNull(desgloseDescontado);
        assertMonto("1000.00", desgloseHistorico.get("sorteos").getAsBigDecimal());
        assertMonto("1000.00", desgloseActual.get("sorteos").getAsBigDecimal());
        assertMonto("750.00", desgloseHistorico.get("leaderboard").getAsBigDecimal());
        assertMonto("750.00", desgloseActual.get("leaderboard").getAsBigDecimal());
        assertMonto("0", desgloseActual.get("misiones").getAsBigDecimal());
        assertMonto("0", desgloseActual.get("logros").getAsBigDecimal());
        assertMonto("0", desgloseActual.get("devolucion").getAsBigDecimal());
        assertMonto("0", desgloseActual.get("referidos").getAsBigDecimal());
        assertMonto("500.00", desgloseDescontado.get("misiones").getAsBigDecimal());
        assertMonto("250.00", desgloseDescontado.get("logros").getAsBigDecimal());
        assertMonto("750.00", desgloseDescontado.get("devolucion").getAsBigDecimal());
        assertMonto("500.00", desgloseDescontado.get("referidos").getAsBigDecimal());
        assertMonto("1250.00", desgloseActual.get("ganancia").getAsBigDecimal());

        // La nueva zona combinada suma base + divisiones inactivas + sobrantes sin alterar las categorías individuales
        assertMonto("1250.00", stats.get("gananciaBaseComisionesAdmin").getAsBigDecimal());
        assertMonto("1500.00", stats.get("gananciaInactivasAdmin").getAsBigDecimal());
        assertMonto("2750.00", stats.get("gananciaComisionesAdmin").getAsBigDecimal());
        assertMonto("3125.50", stats.get("gananciaTotalCombinadaAdmin").getAsBigDecimal());

        // Cada usuario conserva el aporte por categoría dividido entre 2 y el total aportado
        JsonArray usuarios = stats.getAsJsonArray("listaUsuarios");
        assertEquals(2, usuarios.size());

        JsonObject primero = usuarios.get(0).getAsJsonObject();
        assertMonto("625.00", primero.get("ganancia_generada").getAsBigDecimal());
        assertMonto("500.00", primero.get("gen_sorteos").getAsBigDecimal());
        assertMonto("250.00", primero.get("gen_misiones").getAsBigDecimal());
        assertMonto("125.50", primero.get("gen_logros").getAsBigDecimal());
        assertMonto("375.00", primero.get("gen_leaderboard").getAsBigDecimal());
        assertMonto("375.00", primero.get("gen_devolucion").getAsBigDecimal());
        assertMonto("250.00", primero.get("gen_referidos").getAsBigDecimal());
        assertMonto("750.50", primero.get("ganancia_inactivas_admin").getAsBigDecimal());
        assertMonto("1375.50", primero.get("ganancia_efectiva_admin").getAsBigDecimal());
        assertMonto("2500.50", primero.get("comision_total_aportada").getAsBigDecimal());

        JsonObject segundo = usuarios.get(1).getAsJsonObject();
        assertMonto("0", segundo.get("ganancia_generada").getAsBigDecimal());
        assertMonto("0", segundo.get("gen_sorteos").getAsBigDecimal());
        assertMonto("0", segundo.get("ganancia_inactivas_admin").getAsBigDecimal());
        assertMonto("0", segundo.get("ganancia_efectiva_admin").getAsBigDecimal());
        assertMonto("0", segundo.get("comision_total_aportada").getAsBigDecimal());
    }

    @Test
    void estadisticasDescuentaPagosDeLeaderboardYSorteosEnActualManteniendoHistorico() {
        Map<String, BigDecimal> montosPorCategoria = Map.of(
                "sorteos", new BigDecimal("5000.00"),
                "misiones", new BigDecimal("1000.00"),
                "logros", new BigDecimal("500.00"),
                "leaderboard", new BigDecimal("3000.00"),
                "devolucion", new BigDecimal("1500.00"),
                "ganancia", new BigDecimal("2500.00"),
                "referidos", new BigDecimal("1000.00")
        );

        GenericDAO daoFalso = new GenericDAO(null) {
            @Override
            public JsonObject queryOne(String sql, Object... params) {
                JsonObject fila = new JsonObject();
                if (sql.contains("FROM leaderboard_pools WHERE id = 1")) {
                    fila.addProperty("total", new BigDecimal("600.00"));
                    return fila;
                }
                if (sql.contains("FROM leaderboard_cut_payments WHERE estado = 'pendiente'")) {
                    fila.addProperty("total", new BigDecimal("150.00"));
                    return fila;
                }
                if (sql.contains("FROM raffle_pool WHERE id = 1")) {
                    fila.addProperty("total", new BigDecimal("2000.00"));
                    return fila;
                }
                if (sql.contains("FROM leaderboard_cut_payments")) {
                    fila.addProperty("total", new BigDecimal("900.00"));
                    return fila;
                }
                if (sql.contains("FROM admin_wallet WHERE categoria = ?")) {
                    String cat = (String) params[0];
                    fila.addProperty("total", montosPorCategoria.getOrDefault(cat, BigDecimal.ZERO));
                    return fila;
                }
                if (sql.contains("FROM admin_wallet WHERE monto > 0")) {
                    fila.addProperty("total", new BigDecimal("14500.00"));
                    return fila;
                }
                if (sql.contains("FROM users")) {
                    fila.addProperty("total", new BigDecimal("100000.00"));
                    return fila;
                }
                return null;
            }

            @Override
            public ArrayList<JsonObject> query(String sql, Object... params) {
                return new ArrayList<>();
            }
        };

        AdminService servicio = new AdminService(daoFalso, null, null, null, null, null);
        JsonObject stats = servicio.estadisticas(7);

        JsonObject actual = stats.getAsJsonObject("desgloseActual");
        JsonObject historico = stats.getAsJsonObject("desgloseHistorico");
        JsonObject descontado = stats.getAsJsonObject("desgloseDescontado");

        assertMonto("3000.00", historico.get("leaderboard").getAsBigDecimal());
        assertMonto("750.00", actual.get("leaderboard").getAsBigDecimal());
        assertMonto("2250.00", descontado.get("leaderboard").getAsBigDecimal());

        assertMonto("5000.00", historico.get("sorteos").getAsBigDecimal());
        assertMonto("2000.00", actual.get("sorteos").getAsBigDecimal());
        assertMonto("3000.00", descontado.get("sorteos").getAsBigDecimal());

        assertMonto("0", actual.get("referidos").getAsBigDecimal());
        assertMonto("0", actual.get("misiones").getAsBigDecimal());
        assertMonto("0", actual.get("logros").getAsBigDecimal());
        assertMonto("0", actual.get("devolucion").getAsBigDecimal());
        assertMonto("2500.00", actual.get("ganancia").getAsBigDecimal());
    }

    @Test
    void comisionServiceRedirigeDivisionesInactivasAGananciaEfectivaAdmin() {
        assertTrue(ComisionService.Categoria.SORTEOS.isActiva());
        assertTrue(ComisionService.Categoria.LEADERBOARD.isActiva());
        assertTrue(ComisionService.Categoria.GANANCIA.isActiva());
        assertTrue(ComisionService.Categoria.REFERIDOS.isActiva());
        assertFalse(ComisionService.Categoria.MISIONES.isActiva());
        assertFalse(ComisionService.Categoria.LOGROS.isActiva());
        assertFalse(ComisionService.Categoria.DEVOLUCION.isActiva());

        ComisionService servicio = new ComisionService();
        assertMonto("0.30", servicio.fraccionInactivas());
        assertMonto("0.55", servicio.fraccionGananciaEfectivaAdmin());

        ComisionService.Desglose desglose = servicio.calcular(new BigDecimal("10000"));
        assertMonto("2000", desglose.getComisionTotal());
        assertMonto("500", desglose.getGananciaBaseAdmin());
        assertMonto("600", desglose.getGananciaInactivasAdmin());
        assertMonto("1100", desglose.getGananciaEfectivaAdmin());
        assertMonto("300.00", desglose.utilidadInactivasPorJugador());
        assertMonto("550.00", desglose.utilidadEfectivaPorJugador());
    }

    @Test
    void cambiarSuscripcionYZonaAdminValidaRolesYTiposPermitidos() {
        GenericDAO daoFalso = new GenericDAO(null) {
            @Override
            public JsonObject queryOne(String sql, Object... params) {
                int id = (int) params[0];
                JsonObject fila = new JsonObject();
                fila.addProperty("id", id);
                fila.addProperty("username", "user_" + id);
                fila.addProperty("tipo_suscripcion",
                        (id == 1 || id == 2) ? "admin" : (id == 50 ? "moderador" : "free"));
                return fila;
            }

            @Override
            public int update(String sql, Object... params) {
                return 1;
            }
        };

        AdminService servicio = new AdminService(daoFalso, null, null, null, null, null);

        JsonObject aPrueba = servicio.cambiarSuscripcionUsuario(1, 25, "prueba");
        assertTrue(aPrueba.get("success").getAsBoolean());
        assertEquals("prueba", aPrueba.get("tipoSuscripcion").getAsString());
        assertEquals("prueba", aPrueba.get("zonaAsignada").getAsString());

        JsonObject aFree = servicio.cambiarSuscripcionUsuario(1, 25, "free");
        assertTrue(aFree.get("success").getAsBoolean());
        assertEquals("free", aFree.get("tipoSuscripcion").getAsString());
        assertEquals("normal", aFree.get("zonaAsignada").getAsString());

        assertEquals(400, assertThrows(ServicioException.class,
                () -> servicio.cambiarSuscripcionUsuario(1, 1, "prueba")).getStatus());
        assertEquals(403, assertThrows(ServicioException.class,
                () -> servicio.cambiarSuscripcionUsuario(1, 2, "prueba")).getStatus());
        assertEquals(400, assertThrows(ServicioException.class,
                () -> servicio.cambiarSuscripcionUsuario(1, 25, "admin")).getStatus());

        // El admin también puede ingresar y sacar a un moderador de la zona de pruebas conservando su rol
        JsonObject modAPrueba = servicio.cambiarSuscripcionUsuario(1, 50, "prueba");
        assertTrue(modAPrueba.get("success").getAsBoolean());
        assertEquals("moderador", modAPrueba.get("tipoSuscripcion").getAsString());
        assertEquals("prueba", modAPrueba.get("zonaAsignada").getAsString());

        JsonObject modAFree = servicio.cambiarSuscripcionUsuario(1, 50, "free");
        assertTrue(modAFree.get("success").getAsBoolean());
        assertEquals("moderador", modAFree.get("tipoSuscripcion").getAsString());
        assertEquals("normal", modAFree.get("zonaAsignada").getAsString());

        assertEquals(403, assertThrows(ServicioException.class,
                () -> servicio.cambiarSuscripcionUsuario(50, 25, "prueba")).getStatus());

        JsonObject zonaPrueba = servicio.cambiarZonaAdmin(1, "prueba");
        assertTrue(zonaPrueba.get("success").getAsBoolean());
        assertEquals("prueba", zonaPrueba.get("zona_activa").getAsString());

        JsonObject zonaNormal = servicio.cambiarZonaAdmin(1, "normal");
        assertTrue(zonaNormal.get("success").getAsBoolean());
        assertEquals("normal", zonaNormal.get("zona_activa").getAsString());

        assertEquals(400, assertThrows(ServicioException.class,
                () -> servicio.cambiarZonaAdmin(1, "invalida")).getStatus());
        ConexionDB.limpiarZonaActual();
    }

    @Test
    void moderadorTienePanelFinanzasAisladoYNoAccedeAZonaPruebasNiVerificaciones() {
        List<JsonObject> nequis = new ArrayList<>();
        AtomicInteger seqNequi = new AtomicInteger(10);

        GenericDAO daoFalso = new GenericDAO(null) {
            @Override
            public JsonObject queryOne(String sql, Object... params) {
                if (sql.contains("SELECT tipo_suscripcion FROM users WHERE id = ?")) {
                    int id = (int) params[0];
                    JsonObject fila = new JsonObject();
                    fila.addProperty("tipo_suscripcion", id == 50 ? "moderador" : (id == 1 ? "admin" : "free"));
                    return fila;
                }
                if (sql.contains("SELECT id, username, codigo_referido")) {
                    JsonObject mod = new JsonObject();
                    mod.addProperty("id", 50);
                    mod.addProperty("username", "aliado_norte");
                    mod.addProperty("codigo_referido", "MODNORTE");
                    mod.addProperty("pct", new BigDecimal("10"));
                    return mod;
                }
                if (sql.contains("SELECT COALESCE(SUM(u.saldo), 0) AS total")) {
                    JsonObject fila = new JsonObject();
                    fila.addProperty("total", new BigDecimal("45000.00"));
                    return fila;
                }
                if (sql.contains("FROM moderator_wallet") && sql.contains("categoria = 'ganancia'")) {
                    JsonObject fila = new JsonObject();
                    fila.addProperty("total", new BigDecimal("1250.00"));
                    return fila;
                }
                if (sql.contains("FROM moderator_wallet") && sql.contains("categoria = 'referidos'")) {
                    JsonObject fila = new JsonObject();
                    fila.addProperty("total", new BigDecimal("450.00"));
                    return fila;
                }
                if (sql.contains("SELECT COUNT(*) AS total") && sql.contains("FROM users u")) {
                    JsonObject fila = new JsonObject();
                    fila.addProperty("total", 1L);
                    return fila;
                }
                if (sql.contains("FROM referral_payouts WHERE referrer_user_id = ?")) {
                    JsonObject fila = new JsonObject();
                    fila.addProperty("total_base", new BigDecimal("500.00"));
                    fila.addProperty("total_referidor", new BigDecimal("450.00"));
                    fila.addProperty("total_devuelto", new BigDecimal("50.00"));
                    return fila;
                }
                if (sql.contains("SELECT usuario_id FROM transactions WHERE id = ?")) {
                    JsonObject tx = new JsonObject();
                    tx.addProperty("usuario_id", 200);
                    return tx;
                }
                if (sql.contains("AS moderator_id") && params.length > 0 && ((int) params[0]) == 100) {
                    JsonObject row = new JsonObject();
                    row.addProperty("moderator_id", 50);
                    return row;
                }
                if (sql.contains("SELECT COUNT(*) AS total FROM moderator_nequis")) {
                    JsonObject row = new JsonObject();
                    row.addProperty("total", nequis.size());
                    return row;
                }
                if (sql.contains("SELECT id FROM moderator_nequis WHERE moderator_id = ? AND numero = ?")) {
                    String num = (String) params[1];
                    return nequis.stream().filter(n -> num.equals(n.get("numero").getAsString())).findFirst().orElse(null);
                }
                return null;
            }

            @Override
            public ArrayList<JsonObject> query(String sql, Object... params) {
                ArrayList<JsonObject> res = new ArrayList<>();
                if (sql.contains("FROM moderator_nequis")) {
                    res.addAll(nequis);
                    return res;
                }
                if (sql.contains("mod_ganancia_partidas")) {
                    JsonObject u = new JsonObject();
                    u.addProperty("id", 100);
                    u.addProperty("username", "jugador_mod");
                    u.addProperty("email", "modj@example.invalid");
                    u.addProperty("saldo", new BigDecimal("45000.00"));
                    u.addProperty("tipo_suscripcion", "free");
                    u.addProperty("mod_ganancia_partidas", new BigDecimal("1250.00"));
                    u.addProperty("mod_ganancia_referidos", new BigDecimal("450.00"));
                    u.addProperty("devuelto_referido", new BigDecimal("50.00"));
                    u.addProperty("total_partidas", 4);
                    u.addProperty("total_victorias", 3);
                    u.addProperty("victorias_normales", 3);
                    u.addProperty("victorias_disputa", 0);
                    u.addProperty("total_derrotas", 1);
                    u.addProperty("derrotas_normales", 1);
                    u.addProperty("derrotas_disputa", 0);
                    u.addProperty("faltas", 0);
                    u.addProperty("salidas_chat", 0);
                    res.add(u);
                }
                return res;
            }

            @Override
            public int update(String sql, Object... params) {
                if (sql.contains("INTO moderator_nequis")) {
                    JsonObject n = new JsonObject();
                    n.addProperty("id", seqNequi.getAndIncrement());
                    n.addProperty("numero", (String) params[1]);
                    n.addProperty("titular", (String) params[2]);
                    n.addProperty("creado_en", "2026-11-17T20:00:00Z");
                    nequis.add(n);
                    return 1;
                }
                if (sql.contains("DELETE FROM moderator_nequis")) {
                    int idBorrar = (int) params[0];
                    return nequis.removeIf(n -> n.get("id").getAsInt() == idBorrar) ? 1 : 0;
                }
                return 0;
            }
        };

        AdminService servicio = new AdminService(daoFalso, null, null, null, null, null);

        JsonObject stats = servicio.estadisticas(50);
        assertTrue(stats.get("esModerador").getAsBoolean());
        assertEquals("MODNORTE", stats.get("codigoReferido").getAsString());
        assertMonto("45000.00", stats.get("totalUsuarios").getAsBigDecimal());
        assertMonto("1250.00", stats.get("gananciaComisionesModerador").getAsBigDecimal());
        assertMonto("450.00", stats.get("gananciaReferidosModerador").getAsBigDecimal());
        assertMonto("1700.00", stats.get("gananciaTotalModerador").getAsBigDecimal());
        assertFalse(stats.has("desglose"));
        assertFalse(stats.has("gananciaAdminLeaderboard"));

        JsonArray listaUsuarios = stats.getAsJsonArray("listaUsuarios");
        assertEquals(1, listaUsuarios.size());
        assertMonto("1700.00", listaUsuarios.get(0).getAsJsonObject().get("comision_total_aportada").getAsBigDecimal());

        assertEquals(403, assertThrows(ServicioException.class,
                () -> servicio.estadoZonaPruebas(50)).getStatus());
        assertEquals(403, assertThrows(ServicioException.class,
                () -> servicio.cambiarZonaAdmin(50, "prueba")).getStatus());
        assertEquals(403, assertThrows(ServicioException.class,
                () -> servicio.confirmarVerificacionClash(100, 50)).getStatus());
        assertEquals(403, assertThrows(ServicioException.class,
                () -> servicio.procesarTransaccion(50, 99, "approve")).getStatus());
        assertEquals(403, assertThrows(ServicioException.class,
                () -> servicio.listarNequisModerador(1)).getStatus());

        List<JsonObject> lista = servicio.agregarNequiModerador(50, "300 123 4567", "Aliado Norte");
        assertEquals(1, lista.size());
        assertEquals("3001234567", lista.get(0).get("numero").getAsString());
        assertEquals(400, assertThrows(ServicioException.class,
                () -> servicio.agregarNequiModerador(50, "3001234567", "Duplicado")).getStatus());
        assertEquals(400, assertThrows(ServicioException.class,
                () -> servicio.agregarNequiModerador(50, "12345", "Corto")).getStatus());
        int creadoId = lista.get(0).get("id").getAsInt();
        assertTrue(servicio.eliminarNequiModerador(50, creadoId).isEmpty());
    }

    @Test
    void formatearLogDisputaMuestraSoloGanadorOCulpableSiExisteYPublicaEnRegistro() {
        assertEquals("🏆 DISPUTA #42 — Ganador: jugadorA",
                AdminService.formatearLogDisputaResuelta(42, "jugadorA", "nadie", false));
        assertEquals("🏆 DISPUTA #42 — Ganador: jugadorA",
                AdminService.formatearLogDisputaResuelta(42, "jugadorA", "", false));
        assertEquals("🏆 DISPUTA #42 — Ganador: jugadorA",
                AdminService.formatearLogDisputaResuelta(42, "jugadorA", null, false));
        assertEquals("🏆 DISPUTA #42 — Ganador: jugadorA | Culpable: jugadorB",
                AdminService.formatearLogDisputaResuelta(42, "jugadorA", "jugadorB", false));
        assertEquals("🔄 DISPUTA #42 (invertida) — Ganador: jugadorB",
                AdminService.formatearLogDisputaResuelta(42, "jugadorB", "nadie", true));
        assertEquals("🔄 DISPUTA #42 (invertida) — Ganador: jugadorB | Culpable: jugadorA",
                AdminService.formatearLogDisputaResuelta(42, "jugadorB", "jugadorA", true));

        List<String> logsGuardados = new ArrayList<>();
        GenericDAO dao = new GenericDAO(null) {
            @Override
            public JsonObject queryOne(String sql, Object... params) {
                if (sql.contains("SELECT * FROM matches WHERE id = ?")) {
                    JsonObject m = new JsonObject();
                    m.addProperty("id", 42);
                    m.addProperty("estado", "disputa");
                    m.addProperty("jugador1", "jugadorA");
                    m.addProperty("jugador2", "jugadorB");
                    m.addProperty("monto", new BigDecimal("2000"));
                    return m;
                }
                if (sql.contains("SELECT id, saldo FROM users WHERE username = ?")) {
                    JsonObject u = new JsonObject();
                    u.addProperty("id", 10);
                    u.addProperty("saldo", new BigDecimal("5000"));
                    return u;
                }
                if (sql.contains("SELECT id FROM users WHERE username = ?")) {
                    JsonObject u = new JsonObject();
                    u.addProperty("id", "jugadorA".equals(params[0]) ? 10 : 20);
                    return u;
                }
                return null;
            }

            @Override
            public int update(String sql, Object... params) {
                if (sql.contains("INSERT INTO messages (canal, usuario, texto, tipo)")) {
                    logsGuardados.add((String) params[0]);
                }
                return 1;
            }
        };

        WalletService walletFalso = new WalletService(null, new ComisionService(), null) {
            @Override
            public LiquidacionResult liquidar(int idGanador, int idPerdedor, BigDecimal monto, int matchDbId,
                                              String razonComision, String estadoEsperadoMatch,
                                              String ganadorNombre, String culpableNombre) {
                ComisionService.Desglose d = new ComisionService().calcular(monto);
                try {
                    var ctor = LiquidacionResult.class.getDeclaredConstructor(
                            boolean.class, BigDecimal.class, BigDecimal.class, BigDecimal.class,
                            BigDecimal.class, BigDecimal.class, BigDecimal.class, BigDecimal.class,
                            BigDecimal.class, BigDecimal.class, BigDecimal.class, BigDecimal.class,
                            ComisionService.Desglose.class, List.class, String.class);
                    ctor.setAccessible(true);
                    return ctor.newInstance(true, d.getPremio(), d.getComisionTotal(),
                            BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                            BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                            new BigDecimal("8600"), d, List.of(), null);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
        };

        SocketEspia espia = new SocketEspia();
        AdminService servicio = new AdminService(dao, null, walletFalso, null, null, espia);

        servicio.resolverDisputa(42, "jugadorA", "nadie");
        assertEquals(1, logsGuardados.size());
        assertEquals("🏆 DISPUTA #42 — Ganador: jugadorA", logsGuardados.get(0));
        assertFalse(logsGuardados.get(0).toLowerCase().contains("culpable"));
        assertFalse(logsGuardados.get(0).toLowerCase().contains("nadie"));
        assertTrue(espia.emitidos.stream().anyMatch(e ->
                "mensaje_chat".equals(e.evento())
                        && "clash_logs".equals(e.payload().get("canal").getAsString())
                        && "🏆 DISPUTA #42 — Ganador: jugadorA".equals(e.payload().get("texto").getAsString())));

        servicio.resolverDisputa(42, "jugadorA", "jugadorB");
        assertEquals(2, logsGuardados.size());
        assertEquals("🏆 DISPUTA #42 — Ganador: jugadorA | Culpable: jugadorB", logsGuardados.get(1));
    }

    @Test
    void invertirDisputaPublicaLogEmiteSaldosYPropagaErrorDeWallet() {
        List<String> logsGuardados = new ArrayList<>();
        GenericDAO dao = new GenericDAO(null) {
            @Override
            public JsonObject queryOne(String sql, Object... params) {
                if (sql.contains("FROM wallet_ledger") && params.length > 0 && "Match #88".equals(params[0])) {
                    JsonObject row = new JsonObject();
                    row.addProperty("monto", new BigDecimal("3600"));
                    return row;
                }
                return null;
            }

            @Override
            public ArrayList<JsonObject> query(String sql, Object... params) {
                ArrayList<JsonObject> lista = new ArrayList<>();
                if (sql.contains("FROM matches m")) {
                    JsonObject m = new JsonObject();
                    m.addProperty("id", 88);
                    m.addProperty("jugador1", "jugadorA");
                    m.addProperty("jugador2", "jugadorB");
                    m.addProperty("monto", new BigDecimal("2000"));
                    m.addProperty("ganador", "jugadorA");
                    m.addProperty("estado", "finalizada");
                    m.addProperty("culpable", "nadie");
                    m.addProperty("veces_invertida", 0);
                    m.addProperty("saldo_ganador_actual", new BigDecimal("4000"));
                    lista.add(m);

                    JsonObject mSinLedger = new JsonObject();
                    mSinLedger.addProperty("id", 89);
                    mSinLedger.addProperty("jugador1", "jugadorA");
                    mSinLedger.addProperty("jugador2", "jugadorB");
                    mSinLedger.addProperty("monto", new BigDecimal("2000"));
                    mSinLedger.addProperty("ganador", "jugadorB");
                    mSinLedger.addProperty("estado", "finalizada");
                    mSinLedger.addProperty("culpable", "jugadorA");
                    mSinLedger.addProperty("veces_invertida", 0);
                    mSinLedger.addProperty("saldo_ganador_actual", new BigDecimal("1000"));
                    lista.add(mSinLedger);
                }
                return lista;
            }

            @Override
            public int update(String sql, Object... params) {
                if (sql.contains("INSERT INTO messages (canal, usuario, texto, tipo)")) {
                    logsGuardados.add((String) params[0]);
                }
                return 1;
            }
        };

        WalletService walletFalso = new WalletService(null, new ComisionService(), null) {
            @Override
            public InversionDisputaResult invertirResultadoDisputa(int matchDbId, String nuevoGanadorEsperado,
                                                                  String nuevoCulpableOpcional) {
                if (matchDbId == 999) {
                    return InversionDisputaResult.fail("No tiene saldo suficiente");
                }
                try {
                    var ctor = InversionDisputaResult.class.getDeclaredConstructor(
                            boolean.class, int.class, int.class, String.class, int.class, String.class,
                            String.class, BigDecimal.class, BigDecimal.class, BigDecimal.class,
                            int.class, String.class);
                    ctor.setAccessible(true);
                    return ctor.newInstance(true, matchDbId, 10, "jugadorA", 20, "jugadorB",
                            nuevoCulpableOpcional == null ? "nadie" : nuevoCulpableOpcional,
                            new BigDecimal("3600"), new BigDecimal("400"), new BigDecimal("5600"), 1, null);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
        };

        SocketEspia espia = new SocketEspia();
        espia.registrarUsuario(10);
        espia.registrarUsuario(20);
        NotificadorUsuarios notificador = new NotificadorUsuarios(espia, dao, null);
        AdminService servicio = new AdminService(dao, null, walletFalso, null, notificador, espia);

        ArrayList<JsonObject> resueltas = servicio.disputasResueltas();
        assertEquals(2, resueltas.size());
        assertEquals("jugadorB", resueltas.get(0).get("nuevoGanador").getAsString());
        assertTrue(resueltas.get(0).get("puedeInvertir").getAsBoolean());
        assertMonto("3600", resueltas.get(0).get("premio").getAsBigDecimal());

        assertEquals("jugadorA", resueltas.get(1).get("nuevoGanador").getAsString());
        assertFalse(resueltas.get(1).get("puedeInvertir").getAsBoolean());
        assertMonto(new ComisionService().calcular(new BigDecimal("2000")).getPremio().toPlainString(),
                resueltas.get(1).get("premio").getAsBigDecimal());

        JsonObject resp = servicio.invertirDisputa(88, "jugadorB", "nadie");
        assertTrue(resp.get("success").getAsBoolean());
        assertEquals("jugadorB", resp.get("nuevoGanador").getAsString());
        assertEquals(1, logsGuardados.size());
        assertEquals("🔄 DISPUTA #88 (invertida) — Ganador: jugadorB", logsGuardados.get(0));
        assertTrue(espia.emitidos.stream().anyMatch(e ->
                "user:10".equals(e.room()) && "movimiento_actualizado".equals(e.evento())));
        assertTrue(espia.emitidos.stream().anyMatch(e ->
                "user:20".equals(e.room()) && "movimiento_actualizado".equals(e.evento())));
        assertTrue(espia.emitidos.stream().anyMatch(e ->
                "mensaje_chat".equals(e.evento())
                        && "🔄 DISPUTA #88 (invertida) — Ganador: jugadorB".equals(e.payload().get("texto").getAsString())));

        ServicioException ex = assertThrows(ServicioException.class,
                () -> servicio.invertirDisputa(999, "jugadorB", "nadie"));
        assertEquals(200, ex.getStatus());
        assertTrue(ex.getMessage().contains("saldo"));
    }

    @Test
    void estadisticasYRetiroGananciaValidanPermisosYMontos() {
        GenericDAO dao = new GenericDAO(null) {
            @Override
            public JsonObject queryOne(String sql, Object... params) {
                JsonObject obj = new JsonObject();
                if (sql.contains("SELECT tipo_suscripcion FROM users")) {
                    int uid = ((Number) params[0]).intValue();
                    obj.addProperty("tipo_suscripcion", uid == 2 ? "moderador" : "admin");
                    return obj;
                }
                if (sql.contains("FROM admin_profit_withdrawals")) {
                    obj.addProperty("total", new BigDecimal("3500"));
                    return obj;
                }
                if (sql.contains("FROM admin_wallet") && sql.contains("WHERE categoria = ?")) {
                    String categoria = String.valueOf(params[0]);
                    obj.addProperty("total", "ganancia".equals(categoria)
                            ? new BigDecimal("10000") : BigDecimal.ZERO);
                    return obj;
                }
                if (sql.contains("FROM admin_wallet") && sql.contains("GROUP BY categoria")) {
                    return null;
                }
                if (sql.contains("FROM referral_payouts")) {
                    obj.addProperty("total_admin", new BigDecimal("2000"));
                    obj.addProperty("total_base", new BigDecimal("2000"));
                    obj.addProperty("total_referidores", BigDecimal.ZERO);
                    obj.addProperty("total_devuelto", BigDecimal.ZERO);
                    return obj;
                }
                if (sql.contains("FROM leaderboard_cut_payments")) {
                    obj.addProperty("total", new BigDecimal("1000"));
                    return obj;
                }
                if (sql.contains("FROM admin_wallet") && sql.contains("COALESCE(SUM(monto)")) {
                    obj.addProperty("total", new BigDecimal("10000"));
                    return obj;
                }
                if (sql.contains("COALESCE(SUM(saldo)")) {
                    obj.addProperty("total", new BigDecimal("50000"));
                    return obj;
                }
                if (sql.contains("COUNT(*)")) {
                    obj.addProperty("total", 0);
                    return obj;
                }
                return obj;
            }

            @Override
            public ArrayList<JsonObject> query(String sql, Object... params) {
                if (sql.contains("FROM admin_wallet") && sql.contains("GROUP BY categoria")) {
                    ArrayList<JsonObject> rows = new ArrayList<>();
                    JsonObject g = new JsonObject();
                    g.addProperty("categoria", "ganancia");
                    g.addProperty("total", new BigDecimal("10000"));
                    rows.add(g);
                    return rows;
                }
                return new ArrayList<>();
            }
        };

        AdminService servicio = new AdminService(dao, null, null, null, null, null);
        JsonObject stats = servicio.estadisticas(1);
        // Ganancia admin comisiones (10000) + leaderboard (1000) + referidos (2000) = 13000; retirado 3500 => disponible 9500
        assertMonto("13000", stats.get("gananciaTotalConReferidosAdmin").getAsBigDecimal());
        assertMonto("3500", stats.get("gananciaRetiradaAdmin").getAsBigDecimal());
        assertMonto("9500", stats.get("gananciaDisponibleAdmin").getAsBigDecimal());

        assertEquals(403, assertThrows(ServicioException.class,
                () -> servicio.retirarGananciaAdmin(2, new com.google.gson.JsonPrimitive(1000), false, "", "")).getStatus());
        assertEquals(400, assertThrows(ServicioException.class,
                () -> servicio.retirarGananciaAdmin(1, new com.google.gson.JsonPrimitive(0), false, "", "")).getStatus());
        assertEquals(400, assertThrows(ServicioException.class,
                () -> servicio.retirarGananciaAdmin(1, new com.google.gson.JsonPrimitive("100.123"), false, "", "")).getStatus());
    }

    private static void assertMonto(String esperado, BigDecimal actual) {
        assertEquals(0, new BigDecimal(esperado).compareTo(actual),
                () -> "Esperado " + esperado + " pero fue " + actual);
    }
}
