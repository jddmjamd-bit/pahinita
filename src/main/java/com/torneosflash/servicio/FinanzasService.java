package com.torneosflash.servicio;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.torneosflash.config.AppConfig;
import com.torneosflash.dao.ConexionDB;
import com.torneosflash.dao.GenericDAO;
import com.torneosflash.eventos.EventBus;
import com.torneosflash.eventos.Eventos;
import com.torneosflash.servicio.WalletService.WalletResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.text.NumberFormat;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Lógica de solicitudes de recarga Bre-B, retiros y consulta de movimientos (A3).
 * Todo movimiento de dinero pasa por {@link WalletService}; todo monto que llega del cliente pasa por
 * {@link ValidadorMonto} antes de tocar la BD (D5), y todo cálculo monetario usa {@link BigDecimal} (D1).
 * No conoce HTTP: {@code RutasFinanzas} solo parsea y responde.
 */
public class FinanzasService {
    private static final Logger logger = LoggerFactory.getLogger(FinanzasService.class);

    private final GenericDAO db;
    private final AppConfig config;
    private final WalletService wallet;
    private final ValidadorMonto validador;
    private final NotificadorUsuarios notificador;
    private final CorreoServicio correo;
    private final EventBus eventos;
    private final ComisionService comisionService = new ComisionService();

    public FinanzasService(GenericDAO db, AppConfig config, WalletService wallet,
                           ValidadorMonto validador, NotificadorUsuarios notificador) {
        this(db, config, wallet, validador, notificador, null, null);
    }

    public FinanzasService(GenericDAO db, AppConfig config, WalletService wallet,
                           ValidadorMonto validador, NotificadorUsuarios notificador,
                           CorreoServicio correo) {
        this(db, config, wallet, validador, notificador, correo, null);
    }

    public FinanzasService(GenericDAO db, AppConfig config, WalletService wallet,
                           ValidadorMonto validador, NotificadorUsuarios notificador,
                           CorreoServicio correo, EventBus eventos) {
        this.db = db;
        this.config = config;
        this.wallet = wallet;
        this.validador = validador;
        this.notificador = notificador;
        this.correo = correo;
        this.eventos = eventos;
    }

    /** S2: Obtiene el username real desde la BD a partir del userId de la sesión JWT. */
    private String usernameDeUsuario(int userId) {
        JsonObject u = db.queryOne("SELECT username FROM users WHERE id = ?", userId);
        if (u == null || !u.has("username") || u.get("username").isJsonNull()) {
            throw ServicioException.noAutenticado("Usuario no encontrado");
        }
        return u.get("username").getAsString();
    }

    /** Crea una solicitud de recarga por Llave Bre-B pendiente de conciliación o aprobación admin. */
    public void crearSolicitudRecarga(int userId, String metodo, String referencia,
                                      JsonElement montoCrudo) {
        // D5: nunca se guarda una solicitud con un monto que el servidor no haya validado
        BigDecimal monto = exigirValido(validador.deposito(montoCrudo)); // REVIEW-MONEY
        String metodoCrudo = ChatSanitizer.limpiarTexto(metodo, 40);
        String metodoLimpio = metodoCrudo.isEmpty() ? "breb_nequi" : metodoCrudo.toLowerCase(Locale.ROOT);
        String refLimpia = ChatSanitizer.limpiarTexto(referencia, 120);
        if (!"breb_nequi".equals(metodoLimpio)) {
            throw ServicioException.solicitudInvalida(
                    "Solo están habilitadas las recargas por Llave Bre-B");
        }
        if (refLimpia.isEmpty()) {
            throw ServicioException.solicitudInvalida(
                    "El nombre o apellido del titular que envía es obligatorio");
        }
        String refSinTildes = java.text.Normalizer.normalize(refLimpia, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "");
        if (!refSinTildes.matches(".*[A-Za-z]{2,}.*")) {
            throw ServicioException.solicitudInvalida(
                    "Escribe al menos un nombre o apellido del titular desde donde enviaste el pago");
        }
        String username = usernameDeUsuario(userId);

        JsonObject duplicadaReciente = db.queryOne(
                "SELECT id FROM transactions " +
                "WHERE usuario_id = ? AND tipo = 'deposito' AND estado = 'pendiente' " +
                "  AND LOWER(COALESCE(metodo, '')) = LOWER(?) " +
                "  AND monto = ? " +
                "  AND LOWER(TRIM(COALESCE(referencia, ''))) = LOWER(TRIM(?)) " +
                "  AND COALESCE(creado_en_tz, fecha AT TIME ZONE 'UTC') >= ? " +
                "ORDER BY id DESC LIMIT 1",
                userId, metodoLimpio, monto, refLimpia,
                java.sql.Timestamp.from(Instant.now().minusSeconds(30)));
        if (duplicadaReciente != null) {
            throw ServicioException.solicitudInvalida(
                    "Ya registraste esta misma solicitud de recarga hace unos segundos y está pendiente de verificación.");
        }

        int txId = db.insertReturningId(
                "INSERT INTO transactions (usuario_id, usuario_nombre, tipo, metodo, monto, referencia) " +
                "VALUES (?, ?, 'deposito', ?, ?, ?) RETURNING id",
                userId, username, metodoLimpio, monto, refLimpia);
        if (txId <= 0) {
            throw ServicioException.interno("No se pudo registrar la solicitud de recarga", null);
        }
        if (eventos != null) {
            eventos.emit(Eventos.TRANSACCION_PENDIENTE_CREADA, new Eventos.TransaccionPendiente(
                    txId, userId, username, "deposito", metodoLimpio, monto, refLimpia));
        }
        if (correo != null && !ConexionDB.esZonaPrueba() && obtenerModeradorDeUsuario(userId) == null) {
            String detalleAviso = "Un usuario registró una solicitud de recarga.\n\n"
                    + "Usuario: " + username + " (id " + userId + ")\n"
                    + "Monto: $" + monto.toPlainString() + " COP\n"
                    + "Método: " + metodoLimpio + "\n"
                    + "Titular que envía: " + refLimpia + "\n\n"
                    + "Panel de administración: " + config.getAppBaseUrl() + "/admin";
            String destino = config.getAdminDistribucionEmail();
            if (destino != null && !destino.isBlank()) {
                correo.enviar(destino, "🔔 Nueva solicitud de depósito", detalleAviso);
            } else {
                correo.notificarAdmin("Nueva solicitud de depósito", detalleAviso);
            }
        }
    }

    /**
     * C3: Solicita un retiro descontando el saldo e insertando la solicitud en UNA sola transacción SQL atómica.
     *
     * @return el saldo nuevo como {@link BigDecimal} (D1), para que el frontend lo actualice sin otra petición
     */
    public BigDecimal solicitarRetiro(int userId, String metodo, String referencia,
                                      JsonElement montoCrudo) {
        JsonObject estadoVerificacion = db.queryOne(
                "SELECT player_tag_verificado FROM users WHERE id = ?", userId);
        if (estadoVerificacion == null) throw ServicioException.noAutenticado("Usuario no encontrado");
        if (!estadoVerificacion.has("player_tag_verificado")
                || !estadoVerificacion.get("player_tag_verificado").getAsBoolean()) {
            throw ServicioException.prohibido(
                    "Los retiros se habilitan cuando el administrador verifique manualmente tu cuenta de Clash Royale.");
        }
        BigDecimal monto = exigirValido(validador.retiro(montoCrudo)); // REVIEW-MONEY
        String metodoLimpio = ChatSanitizer.limpiarTexto(metodo != null ? metodo : "nequi_retiro", 40);
        String refLimpia = ChatSanitizer.limpiarTexto(referencia, 160);
        if (refLimpia.isEmpty()) {
            throw ServicioException.solicitudInvalida("Los datos de la cuenta de destino son obligatorios");
        }
        String username = usernameDeUsuario(userId);

        // Descontar saldo e insertar en transactions dentro de la misma transacción SQL // REVIEW-MONEY
        WalletResult result = wallet.solicitarRetiroTransaccional(userId, username, metodoLimpio, refLimpia, monto);
        if (!result.isSuccess()) {
            String error = result.getError();
            if ("Saldo insuficiente".equals(error)) {
                // A diferencia de los flujos heredados de depósito/admin, el retiro es un endpoint nuevo:
                // indicar 400 permite al cliente reconocer el rechazo sin reportarlo como una operación exitosa.
                throw ServicioException.solicitudInvalida(error);
            }
            throw ServicioException.interno(error != null ? error : "No se pudo solicitar el retiro", null);
        }

        notificador.notificarSaldo(userId, "⏳ Retiro en proceso...", result.getNuevoSaldo());
        return result.getNuevoSaldo();
    }

    // --- Helpers ---

    private static String texto(JsonObject padre, String campo) {
        if (padre == null) return "";
        JsonElement elem = padre.get(campo);
        return (elem != null && elem.isJsonPrimitive()) ? elem.getAsString().trim() : "";
    }

    private static BigDecimal exigirValido(ValidadorMonto.Resultado r) {
        if (!r.isValido()) {
            throw ServicioException.solicitudInvalida(r.getError());
        }
        return r.getMonto();
    }

    /**
     * Historial unificado de movimientos financieros del usuario: recargas, retiros, partidas,
     * comisiones de referidos, devoluciones, premios de ranking y abonos manuales,
     * con estado visual (gris/verde/rojo), fecha+hora y origen exacto.
     */
    public JsonObject obtenerMovimientos(int userId) {
        String username = usernameDeUsuario(userId);
        List<MovimientoOrdenado> lista = new ArrayList<>();

        int pendientesCount = 0;
        int enCursoCount = 0;
        BigDecimal totalIngresos = BigDecimal.ZERO;
        BigDecimal totalEgresos = BigDecimal.ZERO;
        BigDecimal totalReferidos = BigDecimal.ZERO;
        BigDecimal totalPremios = BigDecimal.ZERO;

        // A. Transacciones (recargas y retiros)
        List<JsonObject> txs = db.query(
                "SELECT id, tipo, metodo, monto, referencia, estado, fecha " +
                "FROM transactions WHERE usuario_id = ? ORDER BY fecha DESC, id DESC LIMIT 120",
                userId);
        for (JsonObject tx : txs) {
            int id = enteroJson(tx, "id");
            String tipo = texto(tx, "tipo");
            String metodo = texto(tx, "metodo");
            String referencia = texto(tx, "referencia");
            String estado = texto(tx, "estado");
            String fecha = texto(tx, "fecha");
            BigDecimal monto = montoJson(tx, "monto");

            JsonObject item = new JsonObject();
            item.addProperty("id", "tx-" + id);
            item.addProperty("transaccionId", id);
            item.addProperty("tipoTransaccion", tipo);
            item.addProperty("metodo", metodo);
            item.addProperty("referencia", referencia);
            item.addProperty("estado", estado);
            item.addProperty("fecha", fecha);
            item.addProperty("monto", monto);

            String metodoLegible = metodoLegible(metodo, tipo);
            if ("deposito".equalsIgnoreCase(tipo)) {
                item.addProperty("categoriaMovimiento", "recarga");
                item.addProperty("tipo", "recarga");
                item.addProperty("origen", metodoLegible);
                if ("pendiente".equalsIgnoreCase(estado)) {
                    item.addProperty("estadoVisual", "pendiente");
                    item.addProperty("estadoTexto", "Pendiente");
                    item.addProperty("signo", "");
                    item.addProperty("titulo", "Recarga en revisión");
                    pendientesCount++;
                } else if ("completado".equalsIgnoreCase(estado)) {
                    item.addProperty("estadoVisual", "positivo");
                    item.addProperty("estadoTexto", "Aprobado");
                    item.addProperty("signo", "+");
                    item.addProperty("titulo", "Recarga aprobada");
                    totalIngresos = totalIngresos.add(monto);
                } else {
                    item.addProperty("estadoVisual", "negativo");
                    item.addProperty("estadoTexto", "Rechazado");
                    item.addProperty("signo", "");
                    item.addProperty("titulo", "Recarga rechazada");
                }
            } else {
                item.addProperty("categoriaMovimiento", "retiro");
                item.addProperty("tipo", "retiro");
                if ("pendiente".equalsIgnoreCase(estado)) {
                    item.addProperty("estadoVisual", "pendiente");
                    item.addProperty("estadoTexto", "Pendiente");
                    item.addProperty("signo", "-");
                    item.addProperty("titulo", "Retiro en revisión");
                    item.addProperty("origen", metodoLegible);
                    pendientesCount++;
                } else if ("completado".equalsIgnoreCase(estado)) {
                    item.addProperty("estadoVisual", "negativo");
                    item.addProperty("estadoTexto", "Enviado");
                    item.addProperty("signo", "-");
                    item.addProperty("titulo", "Retiro enviado");
                    item.addProperty("origen", metodoLegible);
                    totalEgresos = totalEgresos.add(monto);
                } else {
                    item.addProperty("estadoVisual", "positivo");
                    item.addProperty("estadoTexto", "Rechazado (saldo devuelto)");
                    item.addProperty("signo", "+");
                    item.addProperty("titulo", "Retiro rechazado (reembolso)");
                    item.addProperty("origen", "Devolución de retiro (" + metodoLegible + ")");
                }
            }
            item.addProperty("detalle", !referencia.isBlank()
                    ? ("deposito".equalsIgnoreCase(tipo) ? "Titular: " + referencia : "Ref: " + referencia)
                    : "");
            lista.add(new MovimientoOrdenado(parsearFecha(fecha), id, item));
        }

        // B. Partidas (en curso, disputa y finalizadas)
        List<JsonObject> matches = db.query(
                "SELECT id, sala_id, jugador1, jugador2, modo, monto, ganador, estado, fecha " +
                "FROM matches WHERE jugador1 = ? OR jugador2 = ? ORDER BY fecha DESC, id DESC LIMIT 120",
                username, username);
        for (JsonObject m : matches) {
            int matchId = enteroJson(m, "id");
            String j1 = texto(m, "jugador1");
            String j2 = texto(m, "jugador2");
            String modo = texto(m, "modo");
            String ganador = texto(m, "ganador");
            String estado = texto(m, "estado");
            String fecha = texto(m, "fecha");
            BigDecimal montoEntrada = montoJson(m, "monto");
            String rival = username.equalsIgnoreCase(j1) ? j2 : j1;

            String origenPartida = "Partida #" + matchId + " vs @" + rival + (!modo.isBlank() ? " (" + modo + ")" : "");
            long tieIdMatch = matchId * 2L;
            JsonObject item = new JsonObject();
            item.addProperty("id", "match-" + matchId);
            item.addProperty("matchId", matchId);
            item.addProperty("categoriaMovimiento", "partida");
            item.addProperty("tipo", "partida");
            item.addProperty("estado", estado);
            item.addProperty("rival", rival);
            item.addProperty("modo", modo);
            item.addProperty("fecha", fecha);
            item.addProperty("origen", origenPartida);

            if ("en_curso".equalsIgnoreCase(estado)) {
                item.addProperty("estadoVisual", "pendiente");
                item.addProperty("estadoTexto", "En curso");
                item.addProperty("signo", "-");
                item.addProperty("monto", montoEntrada);
                item.addProperty("titulo", "Partida #" + matchId + " vs @" + rival);
                item.addProperty("detalle", "Entrada de $" + formatoCop(montoEntrada) + " en juego");
                enCursoCount++;
                lista.add(new MovimientoOrdenado(parsearFecha(fecha), tieIdMatch, item));
            } else if ("disputa".equalsIgnoreCase(estado)) {
                item.addProperty("estadoVisual", "pendiente");
                item.addProperty("estadoTexto", "En disputa");
                item.addProperty("signo", "-");
                item.addProperty("monto", montoEntrada);
                item.addProperty("titulo", "Partida #" + matchId + " vs @" + rival + " (En disputa)");
                item.addProperty("detalle", "Pendiente de resolución administrativa");
                enCursoCount++;
                lista.add(new MovimientoOrdenado(parsearFecha(fecha), tieIdMatch, item));
            } else if ("Cancelada".equalsIgnoreCase(ganador)) {
                item.addProperty("estadoVisual", "pendiente");
                item.addProperty("estadoTexto", "Cancelada (reembolso)");
                item.addProperty("signo", "");
                item.addProperty("monto", montoEntrada);
                item.addProperty("titulo", "Partida #" + matchId + " cancelada");
                item.addProperty("detalle", "Entrada de $" + formatoCop(montoEntrada) + " devuelta a tu billetera");
                lista.add(new MovimientoOrdenado(parsearFecha(fecha), tieIdMatch, item));
            } else if (username.equalsIgnoreCase(ganador)) {
                ComisionService.Desglose d = comisionService.calcular(montoEntrada);
                BigDecimal premio = d.getPremio();
                BigDecimal neto = premio.subtract(montoEntrada);
                item.addProperty("estadoVisual", "positivo");
                item.addProperty("estadoTexto", "Victoria");
                item.addProperty("signo", "+");
                item.addProperty("monto", premio);
                item.addProperty("montoSecundario", neto);
                item.addProperty("titulo", "Victoria en Partida #" + matchId + " vs @" + rival);
                item.addProperty("detalle", "Premio acreditado $" + formatoCop(premio)
                        + " (entrada $" + formatoCop(montoEntrada) + " + ganancia neta $" + formatoCop(neto) + ")");
                totalIngresos = totalIngresos.add(premio);
                totalPremios = totalPremios.add(premio);
                lista.add(new MovimientoOrdenado(parsearFecha(fecha), tieIdMatch + 1L, item));

                JsonObject entradaItem = new JsonObject();
                entradaItem.addProperty("id", "match-entry-" + matchId);
                entradaItem.addProperty("matchId", matchId);
                entradaItem.addProperty("categoriaMovimiento", "partida");
                entradaItem.addProperty("tipo", "partida_entrada");
                entradaItem.addProperty("estado", estado);
                entradaItem.addProperty("rival", rival);
                entradaItem.addProperty("modo", modo);
                entradaItem.addProperty("fecha", fecha);
                entradaItem.addProperty("origen", origenPartida);
                entradaItem.addProperty("estadoVisual", "negativo");
                entradaItem.addProperty("estadoTexto", "Entrada");
                entradaItem.addProperty("signo", "-");
                entradaItem.addProperty("monto", montoEntrada);
                entradaItem.addProperty("titulo", "Entrada a Partida #" + matchId + " vs @" + rival);
                entradaItem.addProperty("detalle", "Entrada descontada al iniciar la partida");
                totalEgresos = totalEgresos.add(montoEntrada);
                lista.add(new MovimientoOrdenado(parsearFecha(fecha), tieIdMatch, entradaItem));
            } else {
                item.addProperty("estadoVisual", "negativo");
                item.addProperty("estadoTexto", "Derrota");
                item.addProperty("signo", "-");
                item.addProperty("monto", montoEntrada);
                item.addProperty("titulo", "Derrota en Partida #" + matchId + " vs @" + rival);
                item.addProperty("detalle", !ganador.isBlank() ? "Ganador: @" + ganador : "Partida finalizada");
                totalEgresos = totalEgresos.add(montoEntrada);
                lista.add(new MovimientoOrdenado(parsearFecha(fecha), tieIdMatch, item));
            }
        }

        // C1. Comisiones ganadas como referidor (excluye billetera de moderador)
        List<JsonObject> pagosReferidor = db.query(
                "SELECT rp.id, rp.match_id, rp.monto_referidor, rp.porcentaje_compartido, rp.creado_en, " +
                "u.username AS invitado_username " +
                "FROM referral_payouts rp " +
                "JOIN users u ON u.id = rp.jugador_id " +
                "WHERE rp.referrer_user_id = ? AND rp.destino_tipo = 'referidor' AND rp.monto_referidor > 0 " +
                "ORDER BY rp.creado_en DESC, rp.id DESC LIMIT 120",
                userId);
        for (JsonObject rp : pagosReferidor) {
            int rpId = enteroJson(rp, "id");
            int matchId = enteroJson(rp, "match_id");
            BigDecimal monto = montoJson(rp, "monto_referidor");
            BigDecimal pct = montoJson(rp, "porcentaje_compartido");
            String invitado = texto(rp, "invitado_username");
            String fecha = texto(rp, "creado_en");
            String tagInvitado = !invitado.isBlank() ? "@" + invitado : "invitado";

            JsonObject item = new JsonObject();
            item.addProperty("id", "ref-gan-" + rpId);
            item.addProperty("categoriaMovimiento", "referido");
            item.addProperty("tipo", "referido_comision");
            item.addProperty("estadoVisual", "positivo");
            item.addProperty("estadoTexto", "Acreditado");
            item.addProperty("signo", "+");
            item.addProperty("monto", monto);
            item.addProperty("titulo", "Comisión de referido");
            item.addProperty("origen", "Referidos · Invitado " + tagInvitado
                    + (matchId > 0 ? " (Partida #" + matchId + ")" : ""));
            item.addProperty("detalle", pct.compareTo(BigDecimal.ZERO) > 0
                    ? "Compartiendo " + pct.stripTrailingZeros().toPlainString() + "% con " + tagInvitado
                    : "Comisión completa de referido (100%)");
            item.addProperty("fecha", fecha);
            totalIngresos = totalIngresos.add(monto);
            totalReferidos = totalReferidos.add(monto);
            lista.add(new MovimientoOrdenado(parsearFecha(fecha), rpId, item));
        }

        // C2. Devoluciones por comisión compartida como referido
        List<JsonObject> pagosDevueltos = db.query(
                "SELECT rp.id, rp.match_id, rp.monto_devuelto_referido, rp.porcentaje_compartido, rp.creado_en, " +
                "u.username AS referidor_username " +
                "FROM referral_payouts rp " +
                "LEFT JOIN users u ON u.id = rp.referrer_user_id " +
                "WHERE rp.jugador_id = ? AND rp.monto_devuelto_referido > 0 " +
                "ORDER BY rp.creado_en DESC, rp.id DESC LIMIT 120",
                userId);
        for (JsonObject rp : pagosDevueltos) {
            int rpId = enteroJson(rp, "id");
            int matchId = enteroJson(rp, "match_id");
            BigDecimal monto = montoJson(rp, "monto_devuelto_referido");
            BigDecimal pct = montoJson(rp, "porcentaje_compartido");
            String referidor = texto(rp, "referidor_username");
            String fecha = texto(rp, "creado_en");
            String tagRef = !referidor.isBlank() ? "@" + referidor : "tu referidor";

            JsonObject item = new JsonObject();
            item.addProperty("id", "ref-dev-" + rpId);
            item.addProperty("categoriaMovimiento", "referido");
            item.addProperty("tipo", "referido_devolucion");
            item.addProperty("estadoVisual", "positivo");
            item.addProperty("estadoTexto", "Acreditado");
            item.addProperty("signo", "+");
            item.addProperty("monto", monto);
            item.addProperty("titulo", "Devolución por comisión compartida");
            item.addProperty("origen", "Referidos · Compartido por " + tagRef
                    + (matchId > 0 ? " (Partida #" + matchId + ")" : ""));
            item.addProperty("detalle", "Reembolso automático de "
                    + pct.stripTrailingZeros().toPlainString() + "% compartido por tu referidor");
            item.addProperty("fecha", fecha);
            totalIngresos = totalIngresos.add(monto);
            totalReferidos = totalReferidos.add(monto);
            lista.add(new MovimientoOrdenado(parsearFecha(fecha), rpId, item));
        }

        // D. Premios de leaderboard para jugadores (los sobrantes de admin van solo al panel admin)
        List<JsonObject> lbPagos = db.query(
                "SELECT lcp.id, lcp.tipo_pago, lcp.posicion, lcp.monto, lcp.estado, lcp.creado_en, lcp.pagado_en, " +
                "lc.periodo, lc.clave_corte " +
                "FROM leaderboard_cut_payments lcp " +
                "JOIN leaderboard_cuts lc ON lc.id = lcp.corte_id " +
                "WHERE lcp.user_id = ? AND lcp.tipo_pago = 'jugador' " +
                "ORDER BY COALESCE(lcp.pagado_en, lcp.creado_en) DESC, lcp.id DESC LIMIT 100",
                userId);
        for (JsonObject lb : lbPagos) {
            int lbId = enteroJson(lb, "id");
            String tipoPago = texto(lb, "tipo_pago");
            int posicion = enteroJson(lb, "posicion");
            BigDecimal monto = montoJson(lb, "monto");
            String estado = texto(lb, "estado");
            String periodo = texto(lb, "periodo");
            String claveCorte = texto(lb, "clave_corte");
            String pagadoEn = texto(lb, "pagado_en");
            String creadoEn = texto(lb, "creado_en");
            String fecha = !pagadoEn.isBlank() ? pagadoEn : creadoEn;
            boolean pagado = "pagado".equalsIgnoreCase(estado);

            JsonObject item = new JsonObject();
            item.addProperty("id", "lb-" + lbId);
            item.addProperty("categoriaMovimiento", "ranking");
            item.addProperty("tipo", "ranking");
            item.addProperty("estadoVisual", pagado ? "positivo" : "pendiente");
            item.addProperty("estadoTexto", pagado ? "Acreditado" : "Pendiente");
            item.addProperty("signo", "+");
            item.addProperty("monto", monto);
            item.addProperty("titulo", "admin".equalsIgnoreCase(tipoPago)
                    ? "Sobrante de Ranking (" + periodo + ")"
                    : "Premio de Ranking #" + posicion + " (" + periodo + ")");
            item.addProperty("origen", "Ranking " + periodo + (!claveCorte.isBlank() ? " · " + claveCorte : ""));
            item.addProperty("detalle", "admin".equalsIgnoreCase(tipoPago)
                    ? "Sobrante acreditado desde corte " + claveCorte
                    : "Premio por puesto #" + posicion + " en corte " + claveCorte);
            item.addProperty("fecha", fecha);
            if (pagado) {
                totalIngresos = totalIngresos.add(monto);
                totalPremios = totalPremios.add(monto);
            } else {
                pendientesCount++;
            }
            lista.add(new MovimientoOrdenado(parsearFecha(fecha), lbId, item));
        }

        // E. Movimientos adicionales del ledger no duplicados en A-D (abonos manuales admin, referidos sin referidor, premios extra)
        List<JsonObject> ledger = db.query(
                "SELECT id, tipo, monto, referencia, fecha FROM wallet_ledger " +
                "WHERE user_id = ? ORDER BY fecha DESC, id DESC LIMIT 120",
                userId);
        for (JsonObject lg : ledger) {
            int lgId = enteroJson(lg, "id");
            String tipo = texto(lg, "tipo");
            BigDecimal monto = montoJson(lg, "monto");
            String ref = texto(lg, "referencia");
            String fecha = texto(lg, "fecha");
            if (yaCubiertoEnFuentesPrincipales(tipo, ref)) {
                continue;
            }
            boolean esRefAdmin = ref.startsWith("Comisión referidos (sin referidor");
            boolean esManual = "deposito".equalsIgnoreCase(tipo);

            JsonObject item = new JsonObject();
            item.addProperty("id", "ledger-" + lgId);
            item.addProperty("categoriaMovimiento", esRefAdmin ? "referido" : (esManual ? "recarga" : "sistema"));
            item.addProperty("tipo", esRefAdmin ? "referido_admin" : tipo);
            item.addProperty("estadoVisual", "positivo");
            item.addProperty("estadoTexto", "Acreditado");
            item.addProperty("signo", "+");
            item.addProperty("monto", monto);
            item.addProperty("titulo", esRefAdmin ? "Comisión referidos (sin referidor)"
                    : (esManual ? "Recarga manual administrativa" : "Crédito en billetera"));
            item.addProperty("origen", esRefAdmin ? ref
                    : (esManual ? "Abono manual admin" : (!ref.isBlank() ? ref : "Sistema TorneosFlash")));
            item.addProperty("detalle", ref);
            item.addProperty("fecha", fecha);
            totalIngresos = totalIngresos.add(monto);
            if (esRefAdmin) {
                totalReferidos = totalReferidos.add(monto);
            }
            lista.add(new MovimientoOrdenado(parsearFecha(fecha), lgId, item));
        }

        lista.sort(Comparator.comparing(MovimientoOrdenado::instante).reversed()
                .thenComparing(Comparator.comparingLong(MovimientoOrdenado::tieId).reversed()));

        JsonArray arr = new JsonArray();
        for (MovimientoOrdenado m : lista) {
            arr.add(m.datos());
        }

        JsonObject resumen = new JsonObject();
        resumen.addProperty("pendientesCount", pendientesCount);
        resumen.addProperty("enCursoCount", enCursoCount);
        resumen.addProperty("totalIngresos", totalIngresos);
        resumen.addProperty("totalEgresos", totalEgresos);
        resumen.addProperty("totalReferidos", totalReferidos);
        resumen.addProperty("totalPremios", totalPremios);
        resumen.addProperty("totalMovimientos", arr.size());

        JsonObject resp = new JsonObject();
        resp.addProperty("success", true);
        resp.add("movimientos", arr);
        resp.add("resumen", resumen);
        return resp;
    }

    private static boolean yaCubiertoEnFuentesPrincipales(String tipo, String ref) {
        if ("retiro".equalsIgnoreCase(tipo)
                || "torneo".equalsIgnoreCase(tipo)
                || "liquidacion".equalsIgnoreCase(tipo)
                || "reversion_disputa".equalsIgnoreCase(tipo)
                || "inversion_disputa".equalsIgnoreCase(tipo)
                || "comision".equalsIgnoreCase(tipo)) {
            return true;
        }
        if ("reembolso".equalsIgnoreCase(tipo)) {
            return ref.startsWith("Retiro rechazado")
                    || ref.contains("Match #")
                    || ref.toLowerCase(Locale.ROOT).contains("partida")
                    || ref.toLowerCase(Locale.ROOT).contains("cancel");
        }
        if ("deposito".equalsIgnoreCase(tipo)) {
            return ref.startsWith("Depósito aprobado por admin #")
                    || ref.startsWith("Pago Wompi ref:");
        }
        if ("premio".equalsIgnoreCase(tipo)) {
            return ref.startsWith("Comisión de referido")
                    || ref.startsWith("Comisión referidos (sin referidor")
                    || ref.startsWith("Devolución comisión referid")
                    || ref.startsWith("Premio leaderboard")
                    || ref.startsWith("Leaderboard sobrantes");
        }
        return false;
    }

    private static String metodoLegible(String metodo, String tipo) {
        if ("nequi_retiro".equalsIgnoreCase(metodo)) return "Retiro Nequi";
        if ("retiro".equalsIgnoreCase(tipo)) return !metodo.isBlank() ? metodo : "Retiro Nequi";
        if ("breb_nequi".equalsIgnoreCase(metodo) || "nequi".equalsIgnoreCase(metodo) || metodo.isBlank()) {
            return "Llave Bre-B";
        }
        return metodo;
    }

    private static int enteroJson(JsonObject o, String k) {
        if (o == null || !o.has(k) || o.get(k).isJsonNull()) return 0;
        try { return o.get(k).getAsInt(); } catch (Exception e) { return 0; }
    }

    private static BigDecimal montoJson(JsonObject o, String k) {
        if (o == null || !o.has(k) || o.get(k).isJsonNull()) return BigDecimal.ZERO;
        try { return o.get(k).getAsBigDecimal(); } catch (Exception e) { return BigDecimal.ZERO; }
    }

    private static Instant parsearFecha(String fecha) {
        if (fecha == null || fecha.isBlank()) return Instant.EPOCH;
        try {
            return Instant.parse(fecha.trim());
        } catch (Exception e) {
            return Instant.EPOCH;
        }
    }

    private static String formatoCop(BigDecimal monto) {
        if (monto == null) return "0";
        NumberFormat nf = NumberFormat.getNumberInstance(Locale.forLanguageTag("es-CO"));
        nf.setMaximumFractionDigits(2);
        nf.setMinimumFractionDigits(0);
        return nf.format(monto);
    }

    private Integer obtenerModeradorDeUsuario(int userId) {
        if (userId <= 0) return null;
        JsonObject row = db.queryOne(
                "SELECT m.id AS moderator_id " +
                "FROM users u " +
                "LEFT JOIN referrals r ON r.referred_user_id = u.id " +
                "JOIN users m ON m.id = COALESCE(u.referido_por_id, r.referrer_user_id) " +
                "WHERE u.id = ? AND m.id <> u.id AND LOWER(COALESCE(m.tipo_suscripcion, '')) = 'moderador' " +
                "LIMIT 1",
                userId);
        if (row == null || !row.has("moderator_id") || row.get("moderator_id").isJsonNull()) {
            return null;
        }
        int modId = enteroJson(row, "moderator_id");
        return modId > 0 ? modId : null;
    }

    /**
     * Devuelve los números Nequi disponibles para que {@code userId} realice su recarga manual.
     * Si el usuario entró con el referido de un moderador, devuelve exclusivamente los Nequis de ese moderador;
     * de lo contrario, devuelve el número principal del administrador.
     */
    public JsonObject obtenerNequisParaRecarga(int userId) {
        Integer modId = obtenerModeradorDeUsuario(userId);
        JsonObject resp = new JsonObject();
        JsonArray nequisArr = new JsonArray();
        if (modId != null) {
            List<JsonObject> filas = db.query(
                    "SELECT id, numero, titular FROM moderator_nequis WHERE moderator_id = ? ORDER BY id ASC",
                    modId);
            for (JsonObject f : filas) {
                JsonObject item = new JsonObject();
                item.addProperty("id", enteroJson(f, "id"));
                item.addProperty("numero", texto(f, "numero"));
                item.addProperty("titular", texto(f, "titular"));
                nequisArr.add(item);
            }
            resp.addProperty("success", true);
            resp.addProperty("esDeModerador", true);
            resp.addProperty("esBrebAutomatico", false);
            resp.addProperty("esLlaveBreb", false);
            resp.add("nequis", nequisArr);
            return resp;
        }
        JsonObject def = new JsonObject();
        def.addProperty("id", 0);
        def.addProperty("numero", config.getNequiBrebLlave());
        def.addProperty("titular", config.getNequiBrebTitular());
        def.addProperty("esLlaveBreb", true);
        nequisArr.add(def);
        resp.addProperty("success", true);
        resp.addProperty("esDeModerador", false);
        resp.addProperty("esBrebAutomatico", config.hasBrebImap());
        resp.addProperty("esLlaveBreb", true);
        resp.add("nequis", nequisArr);
        return resp;
    }

    private record MovimientoOrdenado(Instant instante, long tieId, JsonObject datos) {}
}
