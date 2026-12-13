package com.torneosflash.servicio;

import com.google.gson.JsonObject;
import com.torneosflash.config.AppConfig;
import com.torneosflash.config.Ejecutores;
import com.torneosflash.dao.ConexionDB;
import com.torneosflash.dao.GenericDAO;
import com.torneosflash.eventos.EventBus;
import com.torneosflash.eventos.Eventos;
import com.torneosflash.servicio.ImapBrebCliente.CorreoTransferenciaBreb;
import com.torneosflash.servicio.ServicioException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Conciliación automática de recargas Nequi / Bre-B a partir de correos bancarios verificados.
 *
 * <ul>
 *   <li><b>Bajo demanda (0 consumo en reposo):</b> permanece dormido si no hay solicitudes pendientes.
 *       Al crearse una solicitud de recarga (de un usuario del admin principal en {@code ZONA_NORMAL}),
 *       revisa el correo de inmediato (por si el pago llegó antes) y sondea periódicamente solo mientras
 *       haya solicitudes dentro de la ventana configurada.</li>
 *   <li><b>Anti-cruce estricto (1 a 1):</b> exige monto idéntico, correo dentro de la ventana
 *       {@code [solicitud - antesMin, solicitud + despuesMin]} y al menos una palabra completa coincidente
 *       entre el nombre/apellido escrito por el usuario y el titular del correo. Si hay más de un candidato
 *       compatible, no adivina y deja la solicitud pendiente para revisión manual.</li>
 * </ul>
 */
public class RecargaBrebAutoService {
    private static final Logger logger = LoggerFactory.getLogger(RecargaBrebAutoService.class);

    private static final Set<String> CONECTORES_NOMBRE = Set.of(
            "de", "del", "la", "las", "los", "el", "en", "y"
    );

    private final GenericDAO db;
    private final AppConfig config;
    private final WalletService wallet;
    private final NotificadorUsuarios notificador;
    private final Ejecutores ejecutores;
    private final ProveedorCorreosBreb proveedor;

    private final Object lockConciliacion = new Object();
    private final Object lockSondeo = new Object();
    private final AtomicBoolean sondeoActivo = new AtomicBoolean(false);
    private ScheduledFuture<?> tareaSondeo;

    public RecargaBrebAutoService(GenericDAO db,
                                  AppConfig config,
                                  WalletService wallet,
                                  NotificadorUsuarios notificador,
                                  Ejecutores ejecutores,
                                  ProveedorCorreosBreb proveedor) {
        this.db = db;
        this.config = config;
        this.wallet = wallet;
        this.notificador = notificador;
        this.ejecutores = ejecutores;
        this.proveedor = proveedor;
    }

    /** Suscribe el servicio al {@link EventBus} para despertar solo cuando se crea una recarga pendiente. */
    public void registrar(EventBus bus) {
        if (bus == null) return;
        bus.on(Eventos.TRANSACCION_PENDIENTE_CREADA, "recarga-breb-auto", this::alCrearTransaccionPendiente);
    }

    private void alCrearTransaccionPendiente(EventBus.Evento evento) {
        if (ConexionDB.esZonaPrueba() || proveedor == null || !proveedor.isDisponible()) {
            return;
        }
        Eventos.TransaccionPendiente tx = evento.datos(Eventos.TransaccionPendiente.class);
        if (tx == null || !"deposito".equalsIgnoreCase(tx.tipo()) || "wompi".equalsIgnoreCase(tx.metodo())) {
            return;
        }
        if (perteneceAModerador(tx.userId())) {
            return;
        }
        activarSondeoSiNecesario();
        if (ejecutores != null) {
            ejecutores.ejecutarIO("revisión inmediata recarga Bre-B #" + tx.transactionId(),
                    this::ejecutarSondeoYVerificarVigencia);
        }
    }

    /** Si al arrancar quedaron solicitudes recientes en ventana, reanuda la vigilancia en Zona Normal. */
    public void reanudarSiHayPendientes() {
        if (ConexionDB.esZonaPrueba() || proveedor == null || !proveedor.isDisponible()) {
            return;
        }
        if (haySolicitudesPendientesEnVentana()) {
            activarSondeoSiNecesario();
            if (ejecutores != null) {
                ejecutores.ejecutarIO("reanudación Bre-B tras arranque", this::ejecutarSondeoYVerificarVigencia);
            }
        }
    }

    public boolean isSondeoActivo() {
        return sondeoActivo.get();
    }

    private void activarSondeoSiNecesario() {
        if (ConexionDB.esZonaPrueba() || ejecutores == null || proveedor == null || !proveedor.isDisponible()) {
            return;
        }
        synchronized (lockSondeo) {
            if (sondeoActivo.get()) return;
            int cadaSeg = config.getBrebImapPollSegundos();
            sondeoActivo.set(true);
            tareaSondeo = ejecutores.timers().scheduleWithFixedDelay(
                    () -> {
                        if (ConexionDB.esZonaPrueba()) return;
                        ejecutores.ejecutarIO("sondeo periódico Bre-B IMAP", this::ejecutarSondeoYVerificarVigencia);
                    },
                    cadaSeg, cadaSeg, TimeUnit.SECONDS);
            logger.info("🔍 Sondeo bajo demanda de recargas Bre-B activado (cada {} s)", cadaSeg);
        }
    }

    private void detenerSondeoSiNoHayPendientes() {
        if (haySolicitudesPendientesEnVentana()) {
            return;
        }
        synchronized (lockSondeo) {
            if (haySolicitudesPendientesEnVentana()) {
                return;
            }
            if (tareaSondeo != null) {
                tareaSondeo.cancel(false);
                tareaSondeo = null;
            }
            if (sondeoActivo.getAndSet(false)) {
                logger.info("😴 Sondeo Bre-B pausado automáticamente (no hay solicitudes pendientes recientes)");
            }
        }
    }

    private void ejecutarSondeoYVerificarVigencia() {
        if (ConexionDB.esZonaPrueba()) return;
        try {
            conciliarEnZonaNormal();
        } catch (Exception e) {
            logger.warn("⚠️ Error en ciclo automático Bre-B: {}", e.getMessage());
        } finally {
            detenerSondeoSiNoHayPendientes();
        }
    }

    /**
     * Consulta nuevos correos bancarios en el proveedor, los persiste de forma idempotente y acredita
     * únicamente coincidencias únicas (1 a 1) de monto, ventana horaria y nombre/apellido. // REVIEW-MONEY
     */
    public int conciliarEnZonaNormal() {
        if (ConexionDB.esZonaPrueba()) {
            return 0;
        }
        synchronized (lockConciliacion) {
            if (proveedor != null && proveedor.isDisponible()) {
                try {
                    List<CorreoTransferenciaBreb> correos = proveedor.leerTransferenciasRecientes(
                            Instant.now().minus(Duration.ofDays(2)));
                    guardarCorreosIdempotentes(correos);
                } catch (Exception e) {
                    logger.warn("⚠️ No se pudo leer el correo Bre-B por IMAP: {}", e.getMessage());
                }
            }
            return emparejarPendientesConCorreos();
        }
    }

    /**
     * Simula en la base aislada un correo entrante para una recarga Bre-B pendiente.
     * Nunca consulta IMAP ni se puede invocar desde Zona Normal. // REVIEW-MONEY
     */
    public JsonObject simularCorreoBrebEnZonaPruebas(int transaccionId) {
        if (!ConexionDB.esZonaPrueba()) {
            throw ServicioException.prohibido("La simulación Bre-B solo está disponible en Zona de Pruebas");
        }
        if (transaccionId <= 0) {
            throw ServicioException.solicitudInvalida("La recarga indicada no es válida");
        }

        synchronized (lockConciliacion) {
            BigDecimal monto;
            String nombrePagador;
            Instant creadaEn;
            String sql = "SELECT t.monto, t.referencia, " +
                    "COALESCE(t.creado_en_tz, t.fecha AT TIME ZONE 'UTC') AS creado_ts " +
                    "FROM transactions t " +
                    "JOIN users u ON u.id = t.usuario_id " +
                    "LEFT JOIN referrals r ON r.referred_user_id = u.id " +
                    "LEFT JOIN users m ON m.id = COALESCE(u.referido_por_id, r.referrer_user_id) " +
                    "WHERE t.id = ? AND t.tipo = 'deposito' AND t.metodo = 'breb_nequi' " +
                    "AND t.estado = 'pendiente' AND t.external_id IS NULL " +
                    "AND (m.id IS NULL OR m.id = u.id OR LOWER(COALESCE(m.tipo_suscripcion, '')) <> 'moderador')";
            try (Connection conn = db.getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, transaccionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw ServicioException.noEncontrado(
                                "Solo puedes simular una recarga Bre-B propia del administrador y aún pendiente");
                    }
                    monto = rs.getBigDecimal("monto");
                    nombrePagador = rs.getString("referencia");
                    Timestamp ts = rs.getTimestamp("creado_ts");
                    creadaEn = ts != null ? ts.toInstant() : Instant.now();
                }
            } catch (SQLException e) {
                throw ServicioException.interno("No se pudo consultar la recarga para simular Bre-B", e);
            }
            if (nombrePagador == null || nombrePagador.isBlank() || monto == null || monto.signum() <= 0) {
                throw ServicioException.solicitudInvalida("La recarga no tiene nombre o monto válido para simular");
            }

            String messageId = "test-zone-breb-" + transaccionId;
            CorreoTransferenciaBreb correoSimulado = new CorreoTransferenciaBreb(
                    0L,
                    messageId,
                    "simulacion@torneosflash.test",
                    nombrePagador,
                    "Simulado en Zona de Pruebas",
                    "bre-b-test",
                    monto,
                    creadaEn.plusSeconds(1));
            guardarCorreosIdempotentes(List.of(correoSimulado));
            emparejarPendientesConCorreos();

            boolean acreditada = false;
            try (Connection conn = db.getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                         "SELECT estado, external_id FROM transactions WHERE id = ?")) {
                ps.setInt(1, transaccionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        acreditada = "completado".equalsIgnoreCase(rs.getString("estado"))
                                && rs.getString("external_id") != null
                                && rs.getString("external_id").equals("breb:" + messageId);
                    }
                }
            } catch (SQLException e) {
                throw ServicioException.interno("No se pudo comprobar el resultado de la simulación Bre-B", e);
            }

            JsonObject resultado = new JsonObject();
            resultado.addProperty("success", true);
            resultado.addProperty("simuladoEnPruebas", true);
            resultado.addProperty("acreditada", acreditada);
            resultado.addProperty("zonaActiva", ConexionDB.zonaActual());
            resultado.addProperty("message", acreditada
                    ? "Correo Bre-B simulado: la recarga se verificó y acreditó en la Zona de Pruebas."
                    : "Correo Bre-B simulado. La recarga continúa pendiente porque hay coincidencias ambiguas.");
            return resultado;
        }
    }

    private void guardarCorreosIdempotentes(List<CorreoTransferenciaBreb> correos) {
        if (correos == null || correos.isEmpty()) return;
        String sql = "INSERT INTO breb_email_notifications " +
                "(message_id, remitente, pagador_nombre, banco_origen, canal_pago, monto, fecha_correo) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT (message_id) DO NOTHING";
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            for (CorreoTransferenciaBreb c : correos) {
                if (c == null || c.messageId() == null || c.messageId().isBlank()
                        || c.monto() == null || c.monto().signum() <= 0) {
                    continue;
                }
                ps.setString(1, limitar(c.messageId(), 255));
                ps.setString(2, limitar(c.remitente(), 160));
                ps.setString(3, limitar(c.pagadorNombre(), 160));
                ps.setString(4, limitar(c.bancoOrigen(), 100));
                ps.setString(5, limitar(c.canalPago(), 40));
                ps.setBigDecimal(6, c.monto());
                ps.setTimestamp(7, Timestamp.from(c.fechaCorreo() != null ? c.fechaCorreo() : Instant.now()));
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            logger.warn("No se pudieron registrar correos Bre-B en BD: {}", e.getMessage());
        }
    }

    private record EmailDisponible(int id, String messageId, String pagadorNombre, BigDecimal monto, Instant fechaCorreo) {}
    private record SolicitudPendiente(int id, int userId, BigDecimal monto, String referencia, Instant creadoEn) {}

    private int emparejarPendientesConCorreos() {
        List<EmailDisponible> emails = new ArrayList<>();
        List<SolicitudPendiente> solicitudes = new ArrayList<>();

        Instant desdeCorreos = Instant.now().minus(Duration.ofHours(24));
        try (Connection conn = db.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, message_id, pagador_nombre, monto, fecha_correo " +
                    "FROM breb_email_notifications " +
                    "WHERE matched_transaction_id IS NULL AND fecha_correo >= ? " +
                    "ORDER BY fecha_correo ASC, id ASC")) {
                ps.setTimestamp(1, Timestamp.from(desdeCorreos));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Timestamp ts = rs.getTimestamp("fecha_correo");
                        emails.add(new EmailDisponible(
                                rs.getInt("id"),
                                rs.getString("message_id"),
                                rs.getString("pagador_nombre"),
                                rs.getBigDecimal("monto"),
                                ts != null ? ts.toInstant() : Instant.now()));
                    }
                }
            }

            if (emails.isEmpty()) {
                return 0;
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT t.id, t.usuario_id, t.monto, t.referencia, COALESCE(t.creado_en_tz, t.fecha AT TIME ZONE 'UTC') AS creado_ts " +
                    "FROM transactions t " +
                    "JOIN users u ON u.id = t.usuario_id " +
                    "LEFT JOIN referrals r ON r.referred_user_id = u.id " +
                    "LEFT JOIN users m ON m.id = COALESCE(u.referido_por_id, r.referrer_user_id) " +
                    "WHERE t.tipo = 'deposito' AND t.estado = 'pendiente' AND t.external_id IS NULL " +
                    "  AND LOWER(COALESCE(t.metodo, '')) <> 'wompi' " +
                    "  AND (m.id IS NULL OR m.id = u.id OR LOWER(COALESCE(m.tipo_suscripcion, '')) <> 'moderador') " +
                    "ORDER BY t.id ASC")) {
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Timestamp ts = rs.getTimestamp("creado_ts");
                        solicitudes.add(new SolicitudPendiente(
                                rs.getInt("id"),
                                rs.getInt("usuario_id"),
                                rs.getBigDecimal("monto"),
                                rs.getString("referencia"),
                                ts != null ? ts.toInstant() : Instant.now()));
                    }
                }
            }
        } catch (SQLException e) {
            logger.warn("Error consultando pendientes Bre-B: {}", e.getMessage());
            return 0;
        }

        if (solicitudes.isEmpty()) {
            return 0;
        }

        int antesMin = config.getBrebVentanaAntesMinutos();
        int despuesMin = config.getBrebVentanaDespuesMinutos();

        Map<Integer, List<SolicitudPendiente>> matchesPorEmail = new LinkedHashMap<>();
        Map<Integer, List<EmailDisponible>> matchesPorTx = new LinkedHashMap<>();

        for (EmailDisponible e : emails) {
            for (SolicitudPendiente s : solicitudes) {
                if (!esCompatible(e, s, antesMin, despuesMin)) continue;
                matchesPorEmail.computeIfAbsent(e.id(), ignored -> new ArrayList<>()).add(s);
                matchesPorTx.computeIfAbsent(s.id(), ignored -> new ArrayList<>()).add(e);
            }
        }

        int acreditadas = 0;
        for (EmailDisponible e : emails) {
            List<SolicitudPendiente> candidatasTx = matchesPorEmail.get(e.id());
            if (candidatasTx == null || candidatasTx.isEmpty()) continue;
            if (candidatasTx.size() > 1) {
                logger.warn("⚠️ Pago Bre-B #{} ($ {}) coincide con {} solicitudes pendientes; se deja para revisión manual",
                        e.id(), e.monto(), candidatasTx.size());
                continue;
            }
            SolicitudPendiente tx = candidatasTx.get(0);
            List<EmailDisponible> candidatosEmail = matchesPorTx.get(tx.id());
            if (candidatosEmail == null || candidatosEmail.size() != 1) {
                logger.warn("⚠️ Solicitud #{} ($ {}) tiene {} correos compatibles; se deja para revisión manual",
                        tx.id(), tx.monto(), candidatosEmail != null ? candidatosEmail.size() : 0);
                continue;
            }

            WalletService.ResultadoTransaccionAdmin res = wallet.acreditarDepositoBrebAutomatico(
                    tx.id(), e.id(), e.messageId(), e.monto());
            if (res != null && res.aprobada) {
                acreditadas++;
                if (notificador != null) {
                    notificador.notificarSaldo(res.userId,
                            "✅ Recarga Bre-B verificada y acreditada automáticamente.",
                            res.nuevoSaldo);
                }
            }
        }
        return acreditadas;
    }

    private static boolean esCompatible(EmailDisponible email, SolicitudPendiente tx, int antesMin, int despuesMin) {
        if (email.monto() == null || tx.monto() == null || email.monto().compareTo(tx.monto()) != 0) {
            return false;
        }
        Instant minFecha = tx.creadoEn().minus(Duration.ofMinutes(antesMin));
        Instant maxFecha = tx.creadoEn().plus(Duration.ofMinutes(despuesMin));
        if (email.fechaCorreo().isBefore(minFecha) || email.fechaCorreo().isAfter(maxFecha)) {
            return false;
        }
        return coincideNombrePagador(tx.referencia(), email.pagadorNombre());
    }

    /**
     * Comprueba si al menos una palabra completa (nombre o apellido, >= 2 letras, sin tildes ni conectores)
     * de lo que escribió el jugador coincide exactamente con una palabra del titular real del correo.
     */
    public static boolean coincideNombrePagador(String escritoUsuario, String nombreCorreo) {
        Set<String> tokensUsuario = tokenizarNombre(escritoUsuario);
        Set<String> tokensCorreo = tokenizarNombre(nombreCorreo);
        if (tokensUsuario.isEmpty() || tokensCorreo.isEmpty()) {
            return false;
        }
        for (String tok : tokensUsuario) {
            if (tokensCorreo.contains(tok)) {
                return true;
            }
        }
        return false;
    }

    public static Set<String> tokenizarNombre(String crudo) {
        if (crudo == null || crudo.isBlank()) return Set.of();
        String sinTildes = Normalizer.normalize(crudo, Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "")
                .toLowerCase(Locale.ROOT);
        Set<String> tokens = new LinkedHashSet<>();
        for (String parte : sinTildes.split("[^a-z0-9]+")) {
            if (parte.length() < 2) continue;
            if (!parte.matches(".*[a-z].*")) continue;
            if (CONECTORES_NOMBRE.contains(parte)) continue;
            tokens.add(parte);
        }
        return tokens;
    }

    private boolean haySolicitudesPendientesEnVentana() {
        if (ConexionDB.esZonaPrueba()) return false;
        Instant corte = Instant.now().minus(Duration.ofMinutes(config.getBrebVentanaDespuesMinutos()));
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT 1 " +
                     "FROM transactions t " +
                     "JOIN users u ON u.id = t.usuario_id " +
                     "LEFT JOIN referrals r ON r.referred_user_id = u.id " +
                     "LEFT JOIN users m ON m.id = COALESCE(u.referido_por_id, r.referrer_user_id) " +
                     "WHERE t.tipo = 'deposito' AND t.estado = 'pendiente' AND t.external_id IS NULL " +
                     "  AND LOWER(COALESCE(t.metodo, '')) <> 'wompi' " +
                     "  AND COALESCE(t.creado_en_tz, t.fecha AT TIME ZONE 'UTC') >= ? " +
                     "  AND (m.id IS NULL OR m.id = u.id OR LOWER(COALESCE(m.tipo_suscripcion, '')) <> 'moderador') " +
                     "LIMIT 1")) {
            ps.setTimestamp(1, Timestamp.from(corte));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            return false;
        }
    }

    private boolean perteneceAModerador(int userId) {
        if (userId <= 0) return false;
        JsonObject row = db.queryOne(
                "SELECT m.id AS moderator_id " +
                "FROM users u " +
                "LEFT JOIN referrals r ON r.referred_user_id = u.id " +
                "JOIN users m ON m.id = COALESCE(u.referido_por_id, r.referrer_user_id) " +
                "WHERE u.id = ? AND m.id <> u.id AND LOWER(COALESCE(m.tipo_suscripcion, '')) = 'moderador' " +
                "LIMIT 1",
                userId);
        return row != null && row.has("moderator_id") && !row.get("moderator_id").isJsonNull();
    }

    private static String limitar(String val, int max) {
        if (val == null) return "";
        String t = val.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }
}
