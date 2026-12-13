package com.torneosflash.servicio;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.torneosflash.config.AppConfig;
import com.torneosflash.dao.GenericDAO;
import com.torneosflash.servicio.DistribucionCorreoService.SnapshotDistribucion;
import com.torneosflash.servicio.ImapBrebCliente.CorreoTransferenciaBreb;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class RecargaBrebYDistribucionTest {

    @Test
    void parsearCorreoNequiBrebRealSinSignoPesosYVerificadoDkimSpf() {
        String subjectB64 = Base64.getEncoder().encodeToString("¡Recibiste plata por Bre-B!".getBytes(StandardCharsets.UTF_8));
        String raw = "From: Nequi <notificaciones@nequi.com.co>\r\n"
                + "Subject: =?UTF-8?B?" + subjectB64 + "?=\r\n"
                + "Date: Wed, 09 Dec 2026 18:15:30 +0000\r\n"
                + "Message-ID: <breb-test-001@nequi.com.co>\r\n"
                + "Authentication-Results: mx.google.com; dkim=pass header.i=@nequi.com.co; spf=pass smtp.mailfrom=nequi.com.co\r\n"
                + "Content-Type: text/plain; charset=UTF-8\r\n"
                + "\r\n"
                + "Hola Juan, ¡Recibiste 15000 de MARIA FERNANDA GOMEZ el 09 de diciembre de 2026 a las 13:15, desde el banco Bancolombia.\r\n";

        CorreoTransferenciaBreb parsed = ImapBrebCliente.parsearYAnalizarCorreo(
                101L,
                raw.getBytes(StandardCharsets.ISO_8859_1),
                List.of("notificaciones@nequi.com.co"),
                true);

        assertNotNull(parsed);
        assertEquals(101L, parsed.uid());
        assertEquals("breb-test-001@nequi.com.co", parsed.messageId());
        assertEquals("notificaciones@nequi.com.co", parsed.remitente());
        assertEquals("MARIA FERNANDA GOMEZ", parsed.pagadorNombre());
        assertEquals("Bancolombia", parsed.bancoOrigen());
        assertEquals("bre-b", parsed.canalPago());
        assertEquals(0, new BigDecimal("15000").compareTo(parsed.monto()));
        assertEquals(Instant.parse("2026-12-09T18:15:30Z"), parsed.fechaCorreo());
    }

    @Test
    void rechazaCorreosDeSalidaRemitenteNoPermitidoYFalloDkimSpf() {
        String cuerpoIngreso = "From: Nequi <notificaciones@nequi.com.co>\r\n"
                + "Subject: Recibiste plata\r\n"
                + "Date: Wed, 09 Dec 2026 18:15:30 +0000\r\n"
                + "Authentication-Results: mx.google.com; dkim=fail; spf=softfail\r\n"
                + "Content-Type: text/plain; charset=UTF-8\r\n\r\n"
                + "Recibiste 20000 de CARLOS PEREZ el 09 de diciembre de 2026.\r\n";
        assertNull(ImapBrebCliente.parsearYAnalizarCorreo(
                1L, cuerpoIngreso.getBytes(StandardCharsets.ISO_8859_1),
                List.of("notificaciones@nequi.com.co"), true));

        String remitenteFalso = "From: Impostor <notificaciones@falso.com>\r\n"
                + "Subject: Recibiste plata\r\n"
                + "Date: Wed, 09 Dec 2026 18:15:30 +0000\r\n"
                + "Authentication-Results: mx.google.com; dkim=pass; spf=pass\r\n"
                + "Content-Type: text/plain; charset=UTF-8\r\n\r\n"
                + "Recibiste 20000 de CARLOS PEREZ.\r\n";
        assertNull(ImapBrebCliente.parsearYAnalizarCorreo(
                2L, remitenteFalso.getBytes(StandardCharsets.ISO_8859_1),
                List.of("notificaciones@nequi.com.co"), true));

        String salida = "From: Nequi <notificaciones@nequi.com.co>\r\n"
                + "Subject: Enviaste plata\r\n"
                + "Date: Tue, 09 Dec 2026 18:15:30 +0000\r\n"
                + "Authentication-Results: mx.google.com; dkim=pass; spf=pass\r\n"
                + "Content-Type: text/plain; charset=UTF-8\r\n\r\n"
                + "Enviaste $20.000 a CARLOS PEREZ desde tu Nequi.\r\n";
        assertNull(ImapBrebCliente.parsearYAnalizarCorreo(
                3L, salida.getBytes(StandardCharsets.ISO_8859_1),
                List.of("notificaciones@nequi.com.co"), true));

        String bancolombiaHtml = "From: Bancolombia <alertasynotificaciones@notificacionesbancolombia.com>\r\n"
                + "Subject: Transferencia recibida\r\n"
                + "Date: Wed, 09 Dec 2026 19:00:00 +0000\r\n"
                + "Authentication-Results: mx.google.com; dkim=pass; spf=pass\r\n"
                + "Content-Type: text/html; charset=UTF-8\r\n\r\n"
                + "<p>Bancolombia le informa que recibiste una transferencia por $25.000,00 de Andrea López a tu cuenta.</p>\r\n";
        CorreoTransferenciaBreb parsedBanco = ImapBrebCliente.parsearYAnalizarCorreo(
                4L, bancolombiaHtml.getBytes(StandardCharsets.ISO_8859_1),
                List.of("alertasynotificaciones@notificacionesbancolombia.com"), true);
        assertNotNull(parsedBanco);
        assertEquals(0, new BigDecimal("25000").compareTo(parsedBanco.monto()));
        assertEquals("Andrea López", parsedBanco.pagadorNombre());
        assertEquals("", parsedBanco.bancoOrigen());
        assertEquals("transferencia_bancaria", parsedBanco.canalPago());

        String bancolombiaNombreAntes = "From: Bancolombia <alertasynotificaciones@notificacionesbancolombia.com>\r\n"
                + "Subject: Transferencia recibida\r\n"
                + "Date: Wed, 09 Dec 2026 19:05:00 +0000\r\n"
                + "Authentication-Results: mx.google.com; dkim=pass; spf=pass\r\n"
                + "Content-Type: text/plain; charset=UTF-8\r\n\r\n"
                + "Transferencia recibida de CARLOS RUIZ por $30.000 a tu cuenta.\r\n";
        CorreoTransferenciaBreb parsedCarlos = ImapBrebCliente.parsearYAnalizarCorreo(
                5L, bancolombiaNombreAntes.getBytes(StandardCharsets.ISO_8859_1),
                List.of("alertasynotificaciones@notificacionesbancolombia.com"), true);
        assertNotNull(parsedCarlos);
        assertEquals(0, new BigDecimal("30000").compareTo(parsedCarlos.monto()));
        assertEquals("CARLOS RUIZ", parsedCarlos.pagadorNombre());
    }

    @Test
    void coincidenciaDeNombreOApellidoIgnoraTildesMayusculasYConectores() {
        assertTrue(RecargaBrebAutoService.coincideNombrePagador("juan", "JUAN DAVID PEREZ"));
        assertTrue(RecargaBrebAutoService.coincideNombrePagador("Pérez", "JUAN DAVID PEREZ"));
        assertTrue(RecargaBrebAutoService.coincideNombrePagador("maria gomez", "MARIA DEL CARMEN RODRIGUEZ"));
        assertFalse(RecargaBrebAutoService.coincideNombrePagador("de del la", "MARIA DEL PILAR"));
        assertFalse(RecargaBrebAutoService.coincideNombrePagador("andres", "JUAN DAVID PEREZ"));
        assertFalse(RecargaBrebAutoService.coincideNombrePagador("j", "JOSE LUIS"));
    }

    @Test
    void simulacionBrebNoSePuedeInvocarDesdeZonaNormal() {
        RecargaBrebAutoService servicio = new RecargaBrebAutoService(null, null, null, null, null, null);
        ServicioException error = assertThrows(ServicioException.class,
                () -> servicio.simularCorreoBrebEnZonaPruebas(1));
        assertEquals(403, error.getStatus());
    }

    @Test
    void formatoCorreoDistribucionIncluyeSoloApartadosVigentes() {
        AppConfig cfg = new AppConfig(Map.of(
                "DATABASE_URL", "postgres://u:p@localhost:5432/db",
                "JWT_SECRET", "clave-de-prueba-super-larga-1234567890",
                "APP_BASE_URL", "https://example.invalid"
        ));
        DistribucionCorreoService srv = new DistribucionCorreoService(null, null, cfg, null, null);
        SnapshotDistribucion snap = new SnapshotDistribucion(
                new BigDecimal("120000"),
                new BigDecimal("135000"),
                new BigDecimal("45000"),
                new BigDecimal("30000"),
                new BigDecimal("50000"),
                new BigDecimal("12000"),
                new BigDecimal("38000"),
                new BigDecimal("233000")
        );
        String cuerpo = srv.formatearCorreoNuevaDistribucion("Partida #42 finalizada", snap);
        assertTrue(cuerpo.contains("Saldo jugadores (Admin)"));
        assertTrue(cuerpo.contains("Bolsillo Sorteos (actual)"));
        assertTrue(cuerpo.contains("Bolsillo Rankings / Leaderboard (actual)"));
        assertTrue(cuerpo.contains("Ganancia Admin disponible (actual)"));
        assertTrue(cuerpo.contains("Partida #42 finalizada"));
    }

    @Test
    void dobleSolicitudMismoDepositoYAprobacionManualNuncaAcreditanDosVecesYEnvianAlertaUnica() {
        BaseEnMemoriaBreb mem = new BaseEnMemoriaBreb();
        mem.users.put(10, new UsuarioMem(10, "juan_perez", BigDecimal.ZERO));

        Instant ahora = Instant.now();
        int tx1 = mem.agregarTx(10, "juan_perez", "breb_nequi", new BigDecimal("20000.00"),
                "Juan Perez", "pendiente", null, ahora);
        int tx2 = mem.agregarTx(10, "juan_perez", "breb_nequi", new BigDecimal("20000.00"),
                "Juan Perez", "pendiente", null, ahora.plusSeconds(20));

        List<CorreoTransferenciaBreb> bandeja = new ArrayList<>();
        bandeja.add(new CorreoTransferenciaBreb(
                101L, "msg-doble-001", "notificaciones@nequi.com.co",
                "JUAN PEREZ", "Nequi", "bre-b", new BigDecimal("20000.00"), ahora.plusSeconds(35)));

        List<CorreoEnviado> correos = new ArrayList<>();
        AppConfig cfg = configBrebPrueba();
        WalletService wallet = mem.crearWallet();
        RecargaBrebAutoService srv = new RecargaBrebAutoService(
                mem.crearDao(), cfg, wallet, null, null, proveedor(bandeja), correoEspia(correos));

        // 1. Dos solicitudes + 1 correo: 0 auto-acreditaciones y exactamente 1 correo de alerta (S6 sin email personal)
        assertEquals(0, srv.conciliarEnZonaNormal());
        assertEquals(0, BigDecimal.ZERO.compareTo(mem.users.get(10).saldo));
        assertEquals(1, correos.size());
        assertEquals("destino-admin@example.invalid", correos.get(0).to());
        assertTrue(correos.get(0).subject().contains("Coincidencia"));
        assertTrue(correos.get(0).body().contains("juan_perez"));
        assertFalse(correos.get(0).body().contains("@gmail.com"));

        // 2. El siguiente sondeo (15s después) NO vuelve a enviar el mismo correo de alerta
        assertEquals(0, srv.conciliarEnZonaNormal());
        assertEquals(1, correos.size());

        // 3. El admin aprueba manualmente TX #1: acredita $20.000 una vez y consume el correo E1
        WalletService.ResultadoTransaccionAdmin manualRes = wallet.procesarTransaccionAdmin(tx1, "approve");
        assertTrue(manualRes.aprobada);
        assertEquals(0, new BigDecimal("20000.00").compareTo(mem.users.get(10).saldo));
        assertEquals(Integer.valueOf(tx1), mem.emails.get(1).matchedTransactionId);
        assertNotNull(mem.txs.get(tx1).externalId);
        assertTrue(mem.txs.get(tx1).externalId.startsWith("manual-breb:"));

        // 4. Siguiente ciclo automático: TX #2 jamás se acredita porque E1 ya quedó consumido por TX #1
        assertEquals(0, srv.conciliarEnZonaNormal());
        assertEquals(0, new BigDecimal("20000.00").compareTo(mem.users.get(10).saldo));
        assertEquals("pendiente", mem.txs.get(tx2).estado);
    }

    @Test
    void aprobacionManualPreviaALlegadaDeCorreoBloqueaSegundaSolicitudYAlertaDuplicado() {
        BaseEnMemoriaBreb mem = new BaseEnMemoriaBreb();
        mem.users.put(20, new UsuarioMem(20, "laura_g", BigDecimal.ZERO));

        Instant ahora = Instant.now();
        int tx1 = mem.agregarTx(20, "laura_g", "breb_nequi", new BigDecimal("35000.00"),
                "Laura Gomez", "pendiente", null, ahora);
        int tx2 = mem.agregarTx(20, "laura_g", "breb_nequi", new BigDecimal("35000.00"),
                "Laura", "pendiente", null, ahora.plusSeconds(40));

        WalletService wallet = mem.crearWallet();
        // Admin aprueba manualmente tx1 ANTES de que IMAP lea ningún correo (external_id queda NULL)
        wallet.procesarTransaccionAdmin(tx1, "approve");
        assertEquals(0, new BigDecimal("35000.00").compareTo(mem.users.get(20).saldo));
        assertNull(mem.txs.get(tx1).externalId);

        // Segundos después IMAP lee el único correo real del pago
        List<CorreoTransferenciaBreb> bandeja = List.of(new CorreoTransferenciaBreb(
                201L, "msg-post-manual-001", "notificaciones@nequi.com.co",
                "LAURA MARIA GOMEZ", "Bancolombia", "bre-b", new BigDecimal("35000.00"), ahora.plusSeconds(10)));
        List<CorreoEnviado> correos = new ArrayList<>();
        RecargaBrebAutoService srv = new RecargaBrebAutoService(
                mem.crearDao(), configBrebPrueba(), wallet, null, null, proveedor(bandeja), correoEspia(correos));

        assertEquals(0, srv.conciliarEnZonaNormal());
        assertEquals(0, new BigDecimal("35000.00").compareTo(mem.users.get(20).saldo));
        assertEquals("pendiente", mem.txs.get(tx2).estado);
        assertEquals(1, correos.size());
        assertTrue(correos.get(0).subject().contains("Posible duplicado Bre-B"));
    }

    @Test
    void dosCorreosBancariosParaUnaSolicitudYDosSolicitudesSinCorreoEnvianAlertaIdempotente() {
        BaseEnMemoriaBreb mem = new BaseEnMemoriaBreb();
        mem.users.put(30, new UsuarioMem(30, "andrea_l", BigDecimal.ZERO));
        mem.users.put(31, new UsuarioMem(31, "carlos_r", BigDecimal.ZERO));

        Instant ahora = Instant.now();
        int txUnica = mem.agregarTx(30, "andrea_l", "breb_nequi", new BigDecimal("15000.00"),
                "Andrea Lopez", "pendiente", null, ahora);

        List<CorreoTransferenciaBreb> bandeja = new ArrayList<>(List.of(
                new CorreoTransferenciaBreb(301L, "msg-dup-1", "notificaciones@nequi.com.co",
                        "ANDREA LOPEZ", "Bancolombia", "bre-b", new BigDecimal("15000.00"), ahora.plusSeconds(5)),
                new CorreoTransferenciaBreb(302L, "msg-dup-2", "alertasynotificaciones@notificacionesbancolombia.com",
                        "Andrea López", "Bancolombia", "transferencia_bancaria", new BigDecimal("15000.00"), ahora.plusSeconds(15))
        ));

        List<CorreoEnviado> correos = new ArrayList<>();
        RecargaBrebAutoService srv = new RecargaBrebAutoService(
                mem.crearDao(), configBrebPrueba(), mem.crearWallet(), null, null, proveedor(bandeja), correoEspia(correos));

        assertEquals(0, srv.conciliarEnZonaNormal());
        assertEquals(0, BigDecimal.ZERO.compareTo(mem.users.get(30).saldo));
        assertEquals("pendiente", mem.txs.get(txUnica).estado);
        assertEquals(1, correos.size());
        assertTrue(correos.get(0).subject().contains("correos bancarios"));

        // Sondeo repetido no duplica la alerta
        assertEquals(0, srv.conciliarEnZonaNormal());
        assertEquals(1, correos.size());

        // Caso de 2 solicitudes pendientes coincidentes sin correo bancario todavía
        mem.agregarTx(30, "andrea_l", "breb_nequi", new BigDecimal("18000.00"),
                "Carlos Ruiz", "pendiente", null, ahora.plusSeconds(10));
        mem.agregarTx(31, "carlos_r", "breb_nequi", new BigDecimal("18000.00"),
                "Carlos", "pendiente", null, ahora.plusSeconds(25));

        assertEquals(0, srv.conciliarEnZonaNormal());
        assertEquals(2, correos.size());
        assertTrue(correos.get(1).subject().contains("solicitudes de recarga"));
        assertEquals(0, srv.conciliarEnZonaNormal());
        assertEquals(2, correos.size());
    }

    @Test
    void finanzasRechazaSolicitudDuplicadaDentroDe30SegundosDelMismoUsuario() {
        AppConfig cfg = configBrebPrueba();
        AtomicBoolean hayDuplicada = new AtomicBoolean(true);
        GenericDAO daoMock = new GenericDAO(null) {
            @Override
            public JsonObject queryOne(String sql, Object... params) {
                JsonObject obj = new JsonObject();
                if (sql.contains("SELECT username FROM users")) {
                    obj.addProperty("username", "jugador_doble");
                    return obj;
                }
                if (sql.contains("FROM transactions") && sql.contains("estado = 'pendiente'")) {
                    if (hayDuplicada.get()) {
                        obj.addProperty("id", 77);
                        return obj;
                    }
                    return null;
                }
                return null;
            }
        };
        FinanzasService finanzas = new FinanzasService(daoMock, cfg, null, new ValidadorMonto(cfg), null, null, null);
        ServicioException ex = assertThrows(ServicioException.class,
                () -> finanzas.crearSolicitudRecarga(5, "breb_nequi", "Juan Perez", new JsonPrimitive(10000)));
        assertEquals(400, ex.getStatus());
        assertTrue(ex.getMessage().contains("misma solicitud"));
    }

    @Test
    void dosRecargasSeguidasDelMismoMontoConDistintoIdDeCorreoSeAcreditanSolasSinAlerta() {
        BaseEnMemoriaBreb mem = new BaseEnMemoriaBreb();
        mem.users.put(40, new UsuarioMem(40, "juan_recurrente", BigDecimal.ZERO));

        Instant ahora = Instant.now();
        int tx1 = mem.agregarTx(40, "juan_recurrente", "breb_nequi", new BigDecimal("10000.00"),
                "Juan Perez", "pendiente", null, ahora);
        List<CorreoTransferenciaBreb> bandeja = new ArrayList<>();
        bandeja.add(new CorreoTransferenciaBreb(
                401L, "msg-recarga-unica-1", "notificaciones@nequi.com.co",
                "JUAN PEREZ", "Nequi", "bre-b", new BigDecimal("10000.00"), ahora.plusSeconds(15)));

        List<CorreoEnviado> correos = new ArrayList<>();
        WalletService wallet = mem.crearWallet();
        RecargaBrebAutoService srv = new RecargaBrebAutoService(
                mem.crearDao(), configBrebPrueba(), wallet, null, null, proveedor(bandeja), correoEspia(correos));

        assertEquals(1, srv.conciliarEnZonaNormal());
        assertEquals(0, new BigDecimal("10000.00").compareTo(mem.users.get(40).saldo));
        assertEquals("breb:msg-recarga-unica-1", mem.txs.get(tx1).externalId);
        assertEquals(0, correos.size());

        // Minutos después vuelve a recargar exactamente el mismo monto con un correo nuevo (otro Message-ID)
        int tx2 = mem.agregarTx(40, "juan_recurrente", "breb_nequi", new BigDecimal("10000.00"),
                "Juan Perez", "pendiente", null, ahora.plusSeconds(60));
        bandeja.add(new CorreoTransferenciaBreb(
                402L, "msg-recarga-unica-2", "notificaciones@nequi.com.co",
                "JUAN PEREZ", "Nequi", "bre-b", new BigDecimal("10000.00"), ahora.plusSeconds(75)));

        assertEquals(1, srv.conciliarEnZonaNormal());
        assertEquals(0, new BigDecimal("20000.00").compareTo(mem.users.get(40).saldo));
        assertEquals("breb:msg-recarga-unica-2", mem.txs.get(tx2).externalId);
        assertEquals(0, correos.size());
    }

    @Test
    void ventanaVencidaSinAcreditarEnviaUnicoCorreoAlAdminEIndicaSiYaHuboDepositoPrevio() {
        BaseEnMemoriaBreb mem = new BaseEnMemoriaBreb();
        mem.users.put(50, new UsuarioMem(50, "lucas", BigDecimal.ZERO));

        Instant t0 = Instant.parse("2026-12-10T18:00:00Z");
        int txPrevia = mem.agregarTx(50, "lucas", "breb_nequi", new BigDecimal("20000"),
                "Lucas Gomez", "completado", null, t0.minusSeconds(300));
        int txPendiente = mem.agregarTx(50, "lucas", "breb_nequi", new BigDecimal("20000"),
                "Lucas", "pendiente", null, t0);

        AtomicReference<Instant> ahoraRef = new AtomicReference<>(t0.plusSeconds(19 * 60));
        Clock reloj = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return ahoraRef.get();
            }
        };

        List<CorreoEnviado> correos = new ArrayList<>();
        RecargaBrebAutoService srv = new RecargaBrebAutoService(
                mem.crearDao(), configBrebPrueba(), mem.crearWallet(), null, null,
                proveedor(List.of()), correoEspia(correos), reloj);

        // Antes de cumplirse los 20 minutos posteriores no debe alertar
        assertEquals(0, srv.verificarYAlertarPendientesVencidos());
        assertEquals(0, correos.size());

        // Al superar los 20 minutos posteriores debe enviar 1 alerta con aviso de depósito previo compatible
        ahoraRef.set(t0.plusSeconds(21 * 60));
        assertEquals(1, srv.verificarYAlertarPendientesVencidos());
        assertEquals(1, correos.size());
        assertTrue(mem.alertas.containsKey("ventana-vencida:tx=" + txPendiente));
        assertEquals("destino-admin@example.invalid", correos.get(0).to());
        assertTrue(correos.get(0).subject().contains("#" + txPendiente));
        assertTrue(correos.get(0).body().contains("20 minutos"));
        assertTrue(correos.get(0).body().contains("Tx #" + txPrevia));
        assertTrue(correos.get(0).body().contains("https://example.invalid/admin"));

        // Ejecución posterior debe ser idempotente (0 correos repetidos)
        ahoraRef.set(t0.plusSeconds(25 * 60));
        assertEquals(0, srv.verificarYAlertarPendientesVencidos());
        assertEquals(1, correos.size());
    }

    @Test
    void uidDeCorreoTransferenciaSoloSeCacheaTrasConfirmarPersistenciaEnBd() throws Exception {
        BaseEnMemoriaBreb mem = new BaseEnMemoriaBreb();
        mem.users.put(60, new UsuarioMem(60, "sofia", BigDecimal.ZERO));
        mem.users.put(61, new UsuarioMem(61, "mateo", BigDecimal.ZERO));

        Instant ahora = Instant.now();
        mem.agregarTx(60, "sofia", "breb_nequi", new BigDecimal("30000"),
                "Sofia Rojas", "pendiente", null, ahora.minusSeconds(60));
        mem.agregarTx(61, "mateo", "breb_nequi", new BigDecimal("45000"),
                "Mateo Diaz", "pendiente", null, ahora.minusSeconds(60));

        CorreoTransferenciaBreb correoOk = new CorreoTransferenciaBreb(
                201L, "msg-uid-ok", "notificaciones@nequi.com.co",
                "Sofia Rojas", "Nequi", "bre-b", new BigDecimal("30000"), ahora.minusSeconds(30));
        CorreoTransferenciaBreb correoFallaPrimero = new CorreoTransferenciaBreb(
                202L, "msg-uid-falla", "notificaciones@nequi.com.co",
                "Mateo Diaz", "Nequi", "bre-b", new BigDecimal("45000"), ahora.minusSeconds(30));

        // Simula caché IMAP en memoria que solo oculta UIDs confirmados vía confirmarPersistidos(...)
        Set<Long> uidsConfirmados = new HashSet<>();
        List<CorreoTransferenciaBreb> bandejaCompleta = List.of(correoOk, correoFallaPrimero);
        ProveedorCorreosBreb proveedorConConfirmacion = new ProveedorCorreosBreb() {
            @Override
            public boolean isDisponible() {
                return true;
            }

            @Override
            public List<CorreoTransferenciaBreb> leerTransferenciasRecientes(Instant desde) {
                List<CorreoTransferenciaBreb> visibles = new ArrayList<>();
                for (CorreoTransferenciaBreb c : bandejaCompleta) {
                    if (!uidsConfirmados.contains(c.uid())) {
                        visibles.add(c);
                    }
                }
                return visibles;
            }

            @Override
            public void confirmarPersistidos(List<CorreoTransferenciaBreb> persistidos) {
                for (CorreoTransferenciaBreb c : persistidos) {
                    uidsConfirmados.add(c.uid());
                }
            }
        };

        // Primer intento: falla la inserción del segundo correo en PostgreSQL
        mem.failOnInsertMsgIds.add("msg-uid-falla");
        RecargaBrebAutoService srv = new RecargaBrebAutoService(
                mem.crearDao(), configBrebPrueba(), mem.crearWallet(), null, null,
                proveedorConConfirmacion, correoEspia(new ArrayList<>()));

        assertEquals(1, srv.conciliarEnZonaNormal());
        assertEquals(0, new BigDecimal("30000.00").compareTo(mem.users.get(60).saldo));
        assertEquals(0, BigDecimal.ZERO.compareTo(mem.users.get(61).saldo));
        assertTrue(uidsConfirmados.contains(201L));
        assertFalse(uidsConfirmados.contains(202L),
                "El UID del correo no persistido NO debe quedar cacheado antes de guardarse en PostgreSQL");

        // Segundo intento tras recuperarse la BD: relee el correo pendiente, lo persiste, confirma UID y acredita
        mem.failOnInsertMsgIds.remove("msg-uid-falla");
        assertEquals(1, srv.conciliarEnZonaNormal());
        assertEquals(0, new BigDecimal("45000.00").compareTo(mem.users.get(61).saldo));
        assertTrue(uidsConfirmados.contains(202L));
        assertTrue(proveedorConConfirmacion.leerTransferenciasRecientes(ahora.minusSeconds(3600)).isEmpty());
    }

    // =====================================================================
    // Dobles ligeros de apoyo para probar conciliación sin PostgreSQL externo
    // =====================================================================

    private record CorreoEnviado(String to, String subject, String body) {}

    private static AppConfig configBrebPrueba() {
        return new AppConfig(Map.of(
                "DATABASE_URL", "postgres://u:p@localhost:5432/db",
                "JWT_SECRET", "clave-de-prueba-super-larga-1234567890",
                "APP_BASE_URL", "https://example.invalid",
                "BREVO_API_KEY", "test-key",
                "BREVO_SENDER_EMAIL", "admin@example.invalid",
                "ADMIN_DISTRIBUCION_EMAIL", "destino-admin@example.invalid"
        ));
    }

    private static ProveedorCorreosBreb proveedor(List<CorreoTransferenciaBreb> bandeja) {
        return new ProveedorCorreosBreb() {
            @Override
            public boolean isDisponible() {
                return true;
            }

            @Override
            public List<CorreoTransferenciaBreb> leerTransferenciasRecientes(Instant desde) {
                return new ArrayList<>(bandeja);
            }
        };
    }

    private static CorreoServicio correoEspia(List<CorreoEnviado> registro) {
        return new CorreoServicio("test-key", "admin@example.invalid", null) {
            @Override
            public boolean isHabilitado() {
                return true;
            }

            @Override
            public void enviar(String to, String subject, String body) {
                registro.add(new CorreoEnviado(to, subject, body));
            }
        };
    }

    private static final class UsuarioMem {
        final int id;
        final String username;
        BigDecimal saldo;

        UsuarioMem(int id, String username, BigDecimal saldo) {
            this.id = id;
            this.username = username;
            this.saldo = saldo;
        }
    }

    private static final class TxMem {
        final int id;
        final int userId;
        final String username;
        final String tipo = "deposito";
        final String metodo;
        final BigDecimal monto;
        final String referencia;
        String estado;
        String externalId;
        final Instant creadoEn;

        TxMem(int id, int userId, String username, String metodo, BigDecimal monto,
              String referencia, String estado, String externalId, Instant creadoEn) {
            this.id = id;
            this.userId = userId;
            this.username = username;
            this.metodo = metodo;
            this.monto = monto;
            this.referencia = referencia;
            this.estado = estado;
            this.externalId = externalId;
            this.creadoEn = creadoEn;
        }
    }

    private static final class EmailMem {
        final int id;
        final String messageId;
        final String remitente;
        final String pagadorNombre;
        final String bancoOrigen;
        final BigDecimal monto;
        final Instant fechaCorreo;
        Integer matchedTransactionId;

        EmailMem(int id, String messageId, String remitente, String pagadorNombre, String bancoOrigen,
                 BigDecimal monto, Instant fechaCorreo) {
            this.id = id;
            this.messageId = messageId;
            this.remitente = remitente;
            this.pagadorNombre = pagadorNombre;
            this.bancoOrigen = bancoOrigen;
            this.monto = monto;
            this.fechaCorreo = fechaCorreo;
        }
    }

    private static final class BaseEnMemoriaBreb {
        final Map<Integer, UsuarioMem> users = new LinkedHashMap<>();
        final Map<Integer, TxMem> txs = new LinkedHashMap<>();
        final Map<Integer, EmailMem> emails = new LinkedHashMap<>();
        final Map<String, EmailMem> emailsPorMsgId = new HashMap<>();
        final Map<String, Boolean> alertas = new LinkedHashMap<>();
        final Set<String> failOnInsertMsgIds = new HashSet<>();
        final List<String> ledger = new ArrayList<>();
        int nextTxId = 1;
        int nextEmailId = 1;

        int agregarTx(int userId, String username, String metodo, BigDecimal monto, String referencia,
                      String estado, String externalId, Instant creadoEn) {
            int id = nextTxId++;
            txs.put(id, new TxMem(id, userId, username, metodo, monto, referencia, estado, externalId, creadoEn));
            return id;
        }

        GenericDAO crearDao() {
            return new GenericDAO(null) {
                @Override
                public Connection getConnection() {
                    return crearConexionProxy();
                }
            };
        }

        WalletService crearWallet() {
            return new WalletService(null, new ComisionService(), null) {
                @Override
                protected Connection abrirConexion() {
                    return crearConexionProxy();
                }
            };
        }

        Connection crearConexionProxy() {
            AtomicBoolean autoCommit = new AtomicBoolean(true);
            return (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        String name = method.getName();
                        if ("prepareStatement".equals(name)) {
                            return crearPreparedStatementProxy((String) args[0]);
                        }
                        if ("setAutoCommit".equals(name)) {
                            autoCommit.set((Boolean) args[0]);
                            return null;
                        }
                        if ("getAutoCommit".equals(name)) {
                            return autoCommit.get();
                        }
                        if ("commit".equals(name) || "rollback".equals(name) || "close".equals(name)) {
                            return null;
                        }
                        if ("isClosed".equals(name)) {
                            return false;
                        }
                        throw new UnsupportedOperationException("Connection." + name);
                    });
        }

        PreparedStatement crearPreparedStatementProxy(String sql) {
            Map<Integer, Object> params = new HashMap<>();
            return (PreparedStatement) Proxy.newProxyInstance(
                    PreparedStatement.class.getClassLoader(),
                    new Class<?>[]{PreparedStatement.class},
                    (proxy, method, args) -> {
                        String name = method.getName();
                        switch (name) {
                            case "setInt", "setString", "setBigDecimal", "setTimestamp", "setBoolean", "setObject" -> {
                                params.put((Integer) args[0], args[1]);
                                return null;
                            }
                            case "setNull" -> {
                                params.put((Integer) args[0], null);
                                return null;
                            }
                            case "execute" -> {
                                return Boolean.TRUE;
                            }
                            case "executeQuery" -> {
                                return ejecutarQuery(sql, params);
                            }
                            case "executeUpdate" -> {
                                return ejecutarUpdate(sql, params);
                            }
                            case "close" -> {
                                return null;
                            }
                            default -> throw new UnsupportedOperationException("PreparedStatement." + name);
                        }
                    });
        }

        ResultSet ejecutarQuery(String sql, Map<Integer, Object> p) {
            List<Map<String, Object>> filas = new ArrayList<>();
            if (sql.contains("pg_advisory_xact_lock")) {
                return crearResultSetProxy(filas);
            }
            if (sql.contains("FROM breb_email_notifications") && sql.contains("AND monto = ?")) {
                BigDecimal monto = (BigDecimal) p.get(1);
                Instant minF = ((Timestamp) p.get(2)).toInstant();
                Instant maxF = ((Timestamp) p.get(3)).toInstant();
                for (EmailMem e : emails.values()) {
                    if (e.matchedTransactionId == null && e.monto.compareTo(monto) == 0
                            && !e.fechaCorreo.isBefore(minF) && !e.fechaCorreo.isAfter(maxF)) {
                        filas.add(filaEmail(e));
                    }
                }
            } else if (sql.contains("FROM breb_email_notifications") && sql.contains("fecha_correo >= ?")) {
                Instant desde = ((Timestamp) p.get(1)).toInstant();
                boolean soloLibres = sql.contains("matched_transaction_id IS NULL");
                for (EmailMem e : emails.values()) {
                    if ((!soloLibres || e.matchedTransactionId == null) && !e.fechaCorreo.isBefore(desde)) {
                        filas.add(filaEmail(e));
                    }
                }
            } else if (sql.contains("FROM breb_email_notifications WHERE id = ? FOR UPDATE")) {
                int id = ((Number) p.get(1)).intValue();
                EmailMem e = emails.get(id);
                if (e != null) filas.add(filaEmail(e));
            } else if (sql.contains("FROM transactions t") && sql.contains("ventana-vencida:tx=")) {
                Instant limiteVencido = ((Timestamp) p.get(1)).toInstant();
                Instant desdeBusqueda = ((Timestamp) p.get(2)).toInstant();
                for (TxMem t : txs.values()) {
                    if ("pendiente".equalsIgnoreCase(t.estado)
                            && t.externalId == null
                            && !t.creadoEn.isAfter(limiteVencido)
                            && !t.creadoEn.isBefore(desdeBusqueda)
                            && !alertas.containsKey("ventana-vencida:tx=" + t.id)) {
                        filas.add(filaTx(t));
                    }
                }
            } else if (sql.contains("FROM transactions t") && sql.contains("t.id <> ?") && sql.contains("t.estado = 'completado'")) {
                int excludeId = ((Number) p.get(1)).intValue();
                BigDecimal monto = (BigDecimal) p.get(2);
                Instant desde = ((Timestamp) p.get(3)).toInstant();
                Instant hasta = ((Timestamp) p.get(4)).toInstant();
                for (TxMem t : txs.values()) {
                    if (t.id != excludeId
                            && "completado".equalsIgnoreCase(t.estado)
                            && t.monto.compareTo(monto) == 0
                            && !t.creadoEn.isBefore(desde)
                            && !t.creadoEn.isAfter(hasta)) {
                        filas.add(filaTx(t));
                    }
                }
            } else if (sql.contains("FROM transactions t") && sql.contains("JOIN users u")) {
                Instant desdeComp = ((Timestamp) p.get(1)).toInstant();
                for (TxMem t : txs.values()) {
                    boolean pend = "pendiente".equalsIgnoreCase(t.estado) && t.externalId == null;
                    boolean comp = "completado".equalsIgnoreCase(t.estado) && t.externalId == null
                            && !t.creadoEn.isBefore(desdeComp);
                    if (pend || comp) {
                        filas.add(filaTx(t));
                    }
                }
            } else if (sql.contains("FROM transactions WHERE id = ? FOR UPDATE")) {
                int id = ((Number) p.get(1)).intValue();
                TxMem t = txs.get(id);
                if (t != null) filas.add(filaTx(t));
            } else if (sql.contains("FROM transactions WHERE external_id = ?")) {
                String ext = (String) p.get(1);
                for (TxMem t : txs.values()) {
                    if (ext != null && ext.equals(t.externalId)) {
                        filas.add(Map.of("id", t.id));
                        break;
                    }
                }
            } else if (sql.contains("FROM transactions WHERE external_id IN (?, ?) AND id <> ?")) {
                String ext1 = (String) p.get(1);
                String ext2 = (String) p.get(2);
                int txId = ((Number) p.get(3)).intValue();
                for (TxMem t : txs.values()) {
                    if (t.id != txId && t.externalId != null
                            && (t.externalId.equals(ext1) || t.externalId.equals(ext2))) {
                        filas.add(Map.of("id", t.id));
                        break;
                    }
                }
            } else if (sql.contains("SELECT saldo FROM users WHERE id = ? FOR UPDATE")) {
                int userId = ((Number) p.get(1)).intValue();
                UsuarioMem u = users.get(userId);
                if (u != null) filas.add(Map.of("saldo", u.saldo));
            } else if (sql.contains("LEFT JOIN referrals r")) {
                // Ningún usuario en estas pruebas pertenece a moderador
            } else {
                throw new UnsupportedOperationException("SQL SELECT no soportado en doble: " + sql);
            }
            return crearResultSetProxy(filas);
        }

        int ejecutarUpdate(String sql, Map<Integer, Object> p) throws SQLException {
            if (sql.startsWith("INSERT INTO breb_email_notifications")) {
                String msgId = (String) p.get(1);
                if (failOnInsertMsgIds.contains(msgId)) {
                    throw new SQLException("Fallo simulado de BD");
                }
                if (emailsPorMsgId.containsKey(msgId)) return 0;
                int id = nextEmailId++;
                EmailMem e = new EmailMem(id, msgId, (String) p.get(2), (String) p.get(3),
                        (String) p.get(4), (BigDecimal) p.get(6), ((Timestamp) p.get(7)).toInstant());
                emails.put(id, e);
                emailsPorMsgId.put(msgId, e);
                return 1;
            }
            if (sql.startsWith("INSERT INTO breb_coincidence_alerts")) {
                String clave = (String) p.get(1);
                if (alertas.containsKey(clave)) return 0;
                alertas.put(clave, Boolean.TRUE);
                return 1;
            }
            if (sql.startsWith("UPDATE transactions SET estado = ? WHERE id = ? AND estado = 'pendiente'")) {
                String nuevo = (String) p.get(1);
                int txId = ((Number) p.get(2)).intValue();
                TxMem t = txs.get(txId);
                if (t != null && "pendiente".equalsIgnoreCase(t.estado)) {
                    t.estado = nuevo;
                    return 1;
                }
                return 0;
            }
            if (sql.startsWith("UPDATE transactions SET estado = 'completado', external_id = ?")) {
                String ext = (String) p.get(1);
                int txId = ((Number) p.get(2)).intValue();
                TxMem t = txs.get(txId);
                if (t != null && "pendiente".equalsIgnoreCase(t.estado) && t.externalId == null) {
                    t.estado = "completado";
                    t.externalId = ext;
                    return 1;
                }
                return 0;
            }
            if (sql.startsWith("UPDATE transactions SET external_id = ? WHERE id = ? AND external_id IS NULL")) {
                String ext = (String) p.get(1);
                int txId = ((Number) p.get(2)).intValue();
                TxMem t = txs.get(txId);
                if (t != null && t.externalId == null) {
                    t.externalId = ext;
                    return 1;
                }
                return 0;
            }
            if (sql.startsWith("UPDATE breb_email_notifications SET matched_transaction_id = ?")) {
                int txId = ((Number) p.get(1)).intValue();
                int emailId = ((Number) p.get(2)).intValue();
                EmailMem e = emails.get(emailId);
                if (e != null && e.matchedTransactionId == null) {
                    e.matchedTransactionId = txId;
                    return 1;
                }
                return 0;
            }
            if (sql.startsWith("UPDATE users SET saldo = saldo + ? WHERE id = ?")) {
                BigDecimal inc = (BigDecimal) p.get(1);
                int userId = ((Number) p.get(2)).intValue();
                UsuarioMem u = users.get(userId);
                if (u != null) {
                    u.saldo = u.saldo.add(inc);
                    return 1;
                }
                return 0;
            }
            if (sql.startsWith("INSERT INTO wallet_ledger")) {
                ledger.add(p.get(1) + ":" + p.get(3) + ":" + p.get(6));
                return 1;
            }
            throw new SQLException("SQL UPDATE no soportado en doble: " + sql);
        }

        private static Map<String, Object> filaEmail(EmailMem e) {
            Map<String, Object> m = new HashMap<>();
            m.put("id", e.id);
            m.put("message_id", e.messageId);
            m.put("remitente", e.remitente);
            m.put("pagador_nombre", e.pagadorNombre);
            m.put("banco_origen", e.bancoOrigen);
            m.put("monto", e.monto);
            m.put("fecha_correo", Timestamp.from(e.fechaCorreo));
            m.put("matched_transaction_id", e.matchedTransactionId);
            return m;
        }

        private static Map<String, Object> filaTx(TxMem t) {
            Map<String, Object> m = new HashMap<>();
            m.put("id", t.id);
            m.put("usuario_id", t.userId);
            m.put("usuario_nombre", t.username);
            m.put("username", t.username);
            m.put("tipo", t.tipo);
            m.put("metodo", t.metodo);
            m.put("monto", t.monto);
            m.put("referencia", t.referencia);
            m.put("estado", t.estado);
            m.put("external_id", t.externalId);
            m.put("creado_ts", Timestamp.from(t.creadoEn));
            return m;
        }

        private static ResultSet crearResultSetProxy(List<Map<String, Object>> filas) {
            final int[] idx = {-1};
            final boolean[] wasNull = {false};
            return (ResultSet) Proxy.newProxyInstance(
                    ResultSet.class.getClassLoader(),
                    new Class<?>[]{ResultSet.class},
                    (proxy, method, args) -> {
                        String name = method.getName();
                        if ("next".equals(name)) {
                            idx[0]++;
                            return idx[0] < filas.size();
                        }
                        if ("wasNull".equals(name)) {
                            return wasNull[0];
                        }
                        if ("close".equals(name)) {
                            return null;
                        }
                        Object val = args != null && args.length > 0 && args[0] instanceof String col
                                ? filas.get(idx[0]).get(col.toLowerCase(Locale.ROOT))
                                : null;
                        wasNull[0] = val == null;
                        return switch (name) {
                            case "getInt" -> val instanceof Number n ? n.intValue() : 0;
                            case "getBigDecimal" -> (BigDecimal) val;
                            case "getString" -> val != null ? val.toString() : null;
                            case "getTimestamp" -> (Timestamp) val;
                            case "getObject" -> val;
                            default -> throw new UnsupportedOperationException("ResultSet." + name);
                        };
                    });
        }
    }
}
