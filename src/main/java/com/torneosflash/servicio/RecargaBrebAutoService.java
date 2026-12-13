package com.torneosflash.servicio;

import com.google.gson.JsonObject;
import com.torneosflash.config.AppConfig;
import com.torneosflash.config.Ejecutores;
import com.torneosflash.dao.ConexionDB;
import com.torneosflash.dao.GenericDAO;
import com.torneosflash.eventos.EventBus;
import com.torneosflash.eventos.Eventos;
import com.torneosflash.servicio.ImapBrebCliente.CorreoTransferenciaBreb;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.text.Normalizer;
import java.text.NumberFormat;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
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
 *   <li><b>Anti-cruce y anti-doble saldo estricto (1 a 1):</b> exige monto idéntico, correo dentro de la
 *       ventana {@code [solicitud - antesMin, solicitud + despuesMin]} y coincidencia de nombre/apellido,
 *       verificando además depósitos ya aprobados recientemente en la misma ventana y correos duplicados.
 *       Ante cualquier coincidencia ambigua de correos o solicitudes, bloquea la acreditación automática
 *       y envía una alerta idempotente al correo del administrador.</li>
 * </ul>
 */
public class RecargaBrebAutoService {
    private static final Logger logger = LoggerFactory.getLogger(RecargaBrebAutoService.class);

    private static final ZoneId ZONA_BOGOTA = ZoneId.of("America/Bogota");
    private static final DateTimeFormatter FORMATO_FECHA_CORREO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'COT'").withZone(ZONA_BOGOTA);
    private static final Set<String> CONECTORES_NOMBRE = Set.of(
            "de", "del", "la", "las", "los", "el", "en", "y"
    );

    private final GenericDAO db;
    private final AppConfig config;
    private final WalletService wallet;
    private final NotificadorUsuarios notificador;
    private final Ejecutores ejecutores;
    private final ProveedorCorreosBreb proveedor;
    private final CorreoServicio correo;
    private final Clock clock;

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
        this(db, config, wallet, notificador, ejecutores, proveedor, null, Clock.systemUTC());
    }

    public RecargaBrebAutoService(GenericDAO db,
                                  AppConfig config,
                                  WalletService wallet,
                                  NotificadorUsuarios notificador,
                                  Ejecutores ejecutores,
                                  ProveedorCorreosBreb proveedor,
                                  CorreoServicio correo) {
        this(db, config, wallet, notificador, ejecutores, proveedor, correo, Clock.systemUTC());
    }

    public RecargaBrebAutoService(GenericDAO db,
                                  AppConfig config,
                                  WalletService wallet,
                                  NotificadorUsuarios notificador,
                                  Ejecutores ejecutores,
                                  ProveedorCorreosBreb proveedor,
                                  CorreoServicio correo,
                                  Clock clock) {
        this.db = db;
        this.config = config;
        this.wallet = wallet;
        this.notificador = notificador;
        this.ejecutores = ejecutores;
        this.proveedor = proveedor;
        this.correo = correo;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /** Suscribe el servicio al {@link EventBus} para despertar solo cuando se crea una recarga pendiente. */
    public void registrar(EventBus bus) {
        if (bus == null) return;
        bus.on(Eventos.TRANSACCION_PENDIENTE_CREADA, "recarga-breb-auto", this::alCrearTransaccionPendiente);
    }

    private void alCrearTransaccionPendiente(EventBus.Evento evento) {
        if (ConexionDB.esZonaPrueba()) {
            return;
        }
        Eventos.TransaccionPendiente tx = evento.datos(Eventos.TransaccionPendiente.class);
        if (tx == null || !"deposito".equalsIgnoreCase(tx.tipo())) {
            return;
        }
        if (perteneceAModerador(tx.userId())) {
            return;
        }
        if (proveedor != null && proveedor.isDisponible()) {
            activarSondeoSiNecesario();
            if (ejecutores != null) {
                ejecutores.ejecutarIO("revisión inmediata recarga Bre-B #" + tx.transactionId(),
                        this::ejecutarSondeoYVerificarVigencia);
            } else {
                ejecutarSondeoYVerificarVigencia();
            }
            return;
        }
        // Incluso sin IMAP activo, revisar si hay coincidencias entre solicitudes para alertar al admin.
        if (ejecutores != null) {
            ejecutores.ejecutarIO("detección de coincidencias de recarga #" + tx.transactionId(),
                    this::conciliarEnZonaNormal);
        } else {
            conciliarEnZonaNormal();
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
            int cadaSeg = config != null ? config.getBrebImapPollSegundos() : 15;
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
            verificarYAlertarPendientesVencidos();
        } catch (Exception e) {
            logger.warn("⚠️ Error en ciclo automático Bre-B: {}", e.getMessage());
        } finally {
            detenerSondeoSiNoHayPendientes();
        }
    }

    /**
     * Consulta nuevos correos bancarios en el proveedor, los persiste de forma idempotente, alerta al admin
     * ante coincidencias de correos o solicitudes y acredita únicamente coincidencias únicas (1 a 1). // REVIEW-MONEY
     */
    public int conciliarEnZonaNormal() {
        if (ConexionDB.esZonaPrueba()) {
            return 0;
        }
        synchronized (lockConciliacion) {
            if (proveedor != null && proveedor.isDisponible()) {
                try {
                    List<CorreoTransferenciaBreb> correos = proveedor.leerTransferenciasRecientes(
                            clock.instant().minus(Duration.ofDays(2)));
                    List<CorreoTransferenciaBreb> persistidos = guardarCorreosIdempotentes(correos);
                    if (!persistidos.isEmpty()) {
                        proveedor.confirmarPersistidos(persistidos);
                    }
                } catch (Exception e) {
                    logger.warn("⚠️ No se pudo leer el correo Bre-B por IMAP: {}", e.getMessage());
                }
            }
            return emparejarPendientesConCorreos();
        }
    }

    /**
     * Envía una alerta idempotente por correo cuando vence {@code BREB_VENTANA_DESPUES_MINUTOS}
     * sin que la solicitud Bre-B se haya acreditado, para que el administrador pueda revisarla manualmente. // REVIEW-MONEY
     */
    public int verificarYAlertarPendientesVencidos() {
        if (ConexionDB.esZonaPrueba() || db == null) {
            return 0;
        }
        synchronized (lockConciliacion) {
            Instant ahora = clock.instant();
            int antesMin = config != null ? config.getBrebVentanaAntesMinutos() : 15;
            int despuesMin = config != null ? config.getBrebVentanaDespuesMinutos() : 20;
            Instant limiteVencido = ahora.minus(Duration.ofMinutes(despuesMin));
            Instant desdeBusqueda = ahora.minus(Duration.ofHours(48));

            List<DepositoEnVentana> vencidas = new ArrayList<>();
            String sql = "SELECT t.id, t.usuario_id, COALESCE(t.usuario_nombre, u.username, '') AS username, " +
                    "       t.metodo, t.monto, t.referencia, t.estado, t.external_id, " +
                    "       COALESCE(t.creado_en_tz, t.fecha AT TIME ZONE 'UTC') AS creado_ts " +
                    "FROM transactions t " +
                    "JOIN users u ON u.id = t.usuario_id " +
                    "LEFT JOIN referrals r ON r.referred_user_id = u.id " +
                    "LEFT JOIN users m ON m.id = COALESCE(u.referido_por_id, r.referrer_user_id) " +
                    "WHERE t.tipo = 'deposito' " +
                    "  AND t.estado = 'pendiente' " +
                    "  AND t.external_id IS NULL " +
                    "  AND (m.id IS NULL OR m.id = u.id OR LOWER(COALESCE(m.tipo_suscripcion, '')) <> 'moderador') " +
                    "  AND COALESCE(t.creado_en_tz, t.fecha AT TIME ZONE 'UTC') <= ? " +
                    "  AND COALESCE(t.creado_en_tz, t.fecha AT TIME ZONE 'UTC') >= ? " +
                    "  AND NOT EXISTS ( " +
                    "        SELECT 1 FROM breb_coincidence_alerts a " +
                    "        WHERE a.clave_coincidencia = ('ventana-vencida:tx=' || t.id) " +
                    "      ) " +
                    "ORDER BY t.id ASC";
            try (Connection conn = db.getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setTimestamp(1, Timestamp.from(limiteVencido));
                ps.setTimestamp(2, Timestamp.from(desdeBusqueda));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Timestamp ts = rs.getTimestamp("creado_ts");
                        vencidas.add(new DepositoEnVentana(
                                rs.getInt("id"),
                                rs.getInt("usuario_id"),
                                rs.getString("username"),
                                rs.getString("metodo"),
                                rs.getBigDecimal("monto"),
                                rs.getString("referencia"),
                                rs.getString("estado"),
                                rs.getString("external_id"),
                                ts != null ? ts.toInstant() : ahora));
                    }
                }
            } catch (SQLException e) {
                logger.warn("Error consultando recargas Bre-B con ventana vencida: {}", e.getMessage());
                return 0;
            }

            int alertadas = 0;
            for (DepositoEnVentana tx : vencidas) {
                if (tx.monto() == null || tx.monto().signum() <= 0) continue;
                DepositoEnVentana previoCompatible = buscarDepositoCompletadoReciente(
                        tx, tx.creadoEn().minus(Duration.ofMinutes((long) antesMin + despuesMin)), ahora);
                String clave = construirClaveCoincidencia("ventana-vencida", "tx=" + tx.id());
                String asunto = "Recarga Bre-B #" + tx.id() + " sin acreditar tras " + despuesMin
                        + " min ($" + formatoCop(tx.monto()) + ")";
                String detalle = construirDetalleAlertaVentanaVencida(tx, despuesMin, previoCompatible);
                if (registrarYEnviarAlertaCoincidencia(
                        clave, "ventana_vencida_sin_acreditar", tx.monto(), asunto, detalle)) {
                    alertadas++;
                }
            }
            return alertadas;
        }
    }

    private DepositoEnVentana buscarDepositoCompletadoReciente(DepositoEnVentana pendiente, Instant desde, Instant hasta) {
        if (db == null || pendiente == null || pendiente.monto() == null) return null;
        String sql = "SELECT t.id, t.usuario_id, COALESCE(t.usuario_nombre, u.username, '') AS username, " +
                "       t.metodo, t.monto, t.referencia, t.estado, t.external_id, " +
                "       COALESCE(t.creado_en_tz, t.fecha AT TIME ZONE 'UTC') AS creado_ts " +
                "FROM transactions t " +
                "JOIN users u ON u.id = t.usuario_id " +
                "WHERE t.id <> ? AND t.tipo = 'deposito' AND t.estado = 'completado' AND t.monto = ? " +
                "  AND COALESCE(t.creado_en_tz, t.fecha AT TIME ZONE 'UTC') >= ? " +
                "  AND COALESCE(t.creado_en_tz, t.fecha AT TIME ZONE 'UTC') <= ? " +
                "ORDER BY t.id DESC LIMIT 10";
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, pendiente.id());
            ps.setBigDecimal(2, pendiente.monto());
            ps.setTimestamp(3, Timestamp.from(desde));
            ps.setTimestamp(4, Timestamp.from(hasta));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int otherUid = rs.getInt("usuario_id");
                    String otherRef = rs.getString("referencia");
                    if (otherUid == pendiente.userId()
                            || coincideNombrePagador(pendiente.referencia(), otherRef)) {
                        Timestamp ts = rs.getTimestamp("creado_ts");
                        return new DepositoEnVentana(
                                rs.getInt("id"),
                                otherUid,
                                rs.getString("username"),
                                rs.getString("metodo"),
                                rs.getBigDecimal("monto"),
                                otherRef,
                                rs.getString("estado"),
                                rs.getString("external_id"),
                                ts != null ? ts.toInstant() : hasta);
                    }
                }
            }
        } catch (SQLException e) {
            logger.warn("No se pudo verificar depósitos recientes compatibles para tx #{}: {}",
                    pendiente.id(), e.getMessage());
        }
        return null;
    }

    private String construirDetalleAlertaVentanaVencida(DepositoEnVentana tx, int despuesMin,
                                                         DepositoEnVentana previoCompatible) {
        StringBuilder sb = new StringBuilder();
        sb.append("La solicitud de recarga Bre-B #").append(tx.id())
                .append(" superó los ").append(despuesMin)
                .append(" minutos de espera posteriores sin ser acreditada.\n")
                .append("Verifica en tu correo o Nequi si la transferencia realmente llegó (o si hubo diferencia de nombre/monto) antes de aprobar o rechazar manualmente.\n\n")
                .append("Solicitud pendiente:\n");
        agregarListadoDepositos(sb, List.of(tx));
        if (previoCompatible != null) {
            sb.append("\n⚠️ ATENCIÓN: Existe un depósito ya completado recientemente del mismo monto ($")
                    .append(formatoCop(previoCompatible.monto())).append(" COP):\n")
                    .append("- Tx #").append(previoCompatible.id())
                    .append(" | Usuario: ").append(textoO(previoCompatible.username(), "Usuario"))
                    .append(" (id ").append(previoCompatible.userId()).append(")")
                    .append(" | Titular escrito: ").append(textoO(previoCompatible.referencia(), "Sin dato"))
                    .append(" | Vínculo: ").append(textoO(previoCompatible.externalId(), "aprobación manual"))
                    .append(" | Fecha: ").append(FORMATO_FECHA_CORREO.format(previoCompatible.creadoEn()))
                    .append("\nConfirma si se trata de un segundo envío real para no acreditar doble saldo.\n");
        }
        agregarPiePanelAdmin(sb);
        return sb.toString();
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

    private List<CorreoTransferenciaBreb> guardarCorreosIdempotentes(List<CorreoTransferenciaBreb> correos) {
        if (correos == null || correos.isEmpty() || db == null) return List.of();
        List<CorreoTransferenciaBreb> persistidos = new ArrayList<>(correos.size());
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
                ps.setTimestamp(7, Timestamp.from(c.fechaCorreo() != null ? c.fechaCorreo() : clock.instant()));
                ps.executeUpdate();
                persistidos.add(c);
            }
        } catch (SQLException e) {
            logger.warn("No se pudieron registrar correos Bre-B en BD: {}", e.getMessage());
        }
        return persistidos;
    }

    private record EmailRegistro(
            int id,
            String messageId,
            String remitente,
            String pagadorNombre,
            String bancoOrigen,
            BigDecimal monto,
            Instant fechaCorreo,
            Integer matchedTransactionId
    ) {
        boolean estaDisponible() {
            return matchedTransactionId == null;
        }
    }

    private record DepositoEnVentana(
            int id,
            int userId,
            String username,
            String metodo,
            BigDecimal monto,
            String referencia,
            String estado,
            String externalId,
            Instant creadoEn
    ) {
        boolean esPendiente() {
            return "pendiente".equalsIgnoreCase(estado) && (externalId == null || externalId.isBlank());
        }

        boolean esCompletadoManualSinCorreo() {
            return "completado".equalsIgnoreCase(estado) && (externalId == null || externalId.isBlank());
        }
    }

    private int emparejarPendientesConCorreos() {
        if (db == null) return 0;

        int antesMin = config != null ? config.getBrebVentanaAntesMinutos() : 15;
        int despuesMin = config != null ? config.getBrebVentanaDespuesMinutos() : 20;
        int ventanaMutuaMin = antesMin + despuesMin;

        Instant ahora = clock.instant();
        Instant desdeCorreos = ahora.minus(Duration.ofHours(24));
        Instant desdeCompletados = desdeCorreos.minus(Duration.ofMinutes(ventanaMutuaMin));

        List<EmailRegistro> emailsDisponibles = new ArrayList<>();
        List<DepositoEnVentana> todosDepositos = new ArrayList<>();

        try (Connection conn = db.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, message_id, remitente, pagador_nombre, banco_origen, monto, fecha_correo, matched_transaction_id " +
                    "FROM breb_email_notifications " +
                    "WHERE matched_transaction_id IS NULL AND fecha_correo >= ? " +
                    "ORDER BY fecha_correo ASC, id ASC")) {
                ps.setTimestamp(1, Timestamp.from(desdeCorreos));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Timestamp ts = rs.getTimestamp("fecha_correo");
                        Object mObj = rs.getObject("matched_transaction_id");
                        emailsDisponibles.add(new EmailRegistro(
                                rs.getInt("id"),
                                rs.getString("message_id"),
                                rs.getString("remitente"),
                                rs.getString("pagador_nombre"),
                                rs.getString("banco_origen"),
                                rs.getBigDecimal("monto"),
                                ts != null ? ts.toInstant() : ahora,
                                mObj instanceof Number n ? n.intValue() : null));
                    }
                }
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT t.id, t.usuario_id, COALESCE(t.usuario_nombre, u.username, '') AS username, " +
                    "       t.metodo, t.monto, t.referencia, t.estado, t.external_id, " +
                    "       COALESCE(t.creado_en_tz, t.fecha AT TIME ZONE 'UTC') AS creado_ts " +
                    "FROM transactions t " +
                    "JOIN users u ON u.id = t.usuario_id " +
                    "LEFT JOIN referrals r ON r.referred_user_id = u.id " +
                    "LEFT JOIN users m ON m.id = COALESCE(u.referido_por_id, r.referrer_user_id) " +
                    "WHERE t.tipo = 'deposito' " +
                    "  AND t.external_id IS NULL " +
                    "  AND (m.id IS NULL OR m.id = u.id OR LOWER(COALESCE(m.tipo_suscripcion, '')) <> 'moderador') " +
                    "  AND ( " +
                    "        t.estado = 'pendiente' " +
                    "        OR (t.estado = 'completado' AND COALESCE(t.creado_en_tz, t.fecha AT TIME ZONE 'UTC') >= ?) " +
                    "      ) " +
                    "ORDER BY t.id ASC")) {
                ps.setTimestamp(1, Timestamp.from(desdeCompletados));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Timestamp ts = rs.getTimestamp("creado_ts");
                        todosDepositos.add(new DepositoEnVentana(
                                rs.getInt("id"),
                                rs.getInt("usuario_id"),
                                rs.getString("username"),
                                rs.getString("metodo"),
                                rs.getBigDecimal("monto"),
                                rs.getString("referencia"),
                                rs.getString("estado"),
                                rs.getString("external_id"),
                                ts != null ? ts.toInstant() : ahora));
                    }
                }
            }
        } catch (SQLException e) {
            logger.warn("Error consultando pendientes Bre-B: {}", e.getMessage());
            return 0;
        }

        List<DepositoEnVentana> pendientes = new ArrayList<>();
        for (DepositoEnVentana d : todosDepositos) {
            if (d.esPendiente()) pendientes.add(d);
        }
        if (pendientes.isEmpty()) {
            return 0;
        }

        Map<Integer, List<DepositoEnVentana>> matchesPorEmailDisponible = new LinkedHashMap<>();
        for (EmailRegistro e : emailsDisponibles) {
            List<DepositoEnVentana> lista = new ArrayList<>();
            for (DepositoEnVentana d : todosDepositos) {
                if (esCompatibleEmailDeposito(e, d, antesMin, despuesMin)) {
                    lista.add(d);
                }
            }
            if (!lista.isEmpty()) {
                matchesPorEmailDisponible.put(e.id(), lista);
            }
        }

        Map<Integer, List<EmailRegistro>> emailsCompatiblesPorPendiente = new LinkedHashMap<>();
        for (DepositoEnVentana p : pendientes) {
            LinkedHashMap<Integer, EmailRegistro> encontrados = new LinkedHashMap<>();
            for (EmailRegistro em : emailsDisponibles) {
                if (esCompatibleEmailDeposito(em, p, antesMin, despuesMin)) {
                    encontrados.put(em.id(), em);
                }
            }
            if (!encontrados.isEmpty()) {
                List<EmailRegistro> base = new ArrayList<>(encontrados.values());
                for (EmailRegistro emBase : base) {
                    for (EmailRegistro otro : emailsDisponibles) {
                        if (encontrados.containsKey(otro.id())) continue;
                        if (sonCorreosCoincidentes(emBase, otro, ventanaMutuaMin)) {
                            encontrados.put(otro.id(), otro);
                        }
                    }
                }
                emailsCompatiblesPorPendiente.put(p.id(), new ArrayList<>(encontrados.values()));
            }
        }

        Set<Integer> bloqueadasPorCoincidencia = new HashSet<>();
        Set<Integer> txEnAlertaConCorreo = new HashSet<>();

        // Caso A: 1 correo bancario disponible coincide con 2+ depósitos en ventana (pendientes o ya aprobado manualmente).
        for (EmailRegistro e : emailsDisponibles) {
            List<DepositoEnVentana> compatibles = matchesPorEmailDisponible.get(e.id());
            if (compatibles == null || compatibles.size() <= 1) continue;

            boolean hayPendiente = false;
            boolean hayCompletado = false;
            for (DepositoEnVentana d : compatibles) {
                if (d.esPendiente()) hayPendiente = true;
                else hayCompletado = true;
            }
            if (!hayPendiente) continue;

            for (DepositoEnVentana d : compatibles) {
                if (d.esPendiente()) bloqueadasPorCoincidencia.add(d.id());
                txEnAlertaConCorreo.add(d.id());
            }

            logger.warn("⚠️ Pago Bre-B #{} ($ {}) coincide con {} depósitos en ventana; bloqueado para revisión manual",
                    e.id(), e.monto(), compatibles.size());
            String tipo = hayCompletado ? "coincidencia_manual_y_pendiente" : "coincidencia_email_solicitudes";
            String clave = construirClaveCoincidencia("email-tx", "e=" + e.id() + ":tx=" + idsDepositosOrdenados(compatibles));
            String asunto = hayCompletado
                    ? "Posible duplicado Bre-B: correo coincide con depósito aprobado y solicitud pendiente ($" + formatoCop(e.monto()) + ")"
                    : "Coincidencia de pago Bre-B con " + compatibles.size() + " solicitudes ($" + formatoCop(e.monto()) + ")";
            String detalle = construirDetalleAlertaEmailConDepositos(e, compatibles, hayCompletado);
            registrarYEnviarAlertaCoincidencia(clave, tipo, e.monto(), asunto, detalle);
        }

        // Caso B: 1 solicitud pendiente coincide con 2+ correos bancarios en ventana.
        for (DepositoEnVentana p : pendientes) {
            List<EmailRegistro> correos = emailsCompatiblesPorPendiente.get(p.id());
            if (correos == null || correos.size() <= 1) continue;

            bloqueadasPorCoincidencia.add(p.id());
            logger.warn("⚠️ Solicitud #{} ($ {}) tiene {} correos bancarios coincidentes; bloqueada para revisión manual",
                    p.id(), p.monto(), correos.size());
            String clave = construirClaveCoincidencia("tx-emails", "tx=" + p.id() + ":e=" + idsCorreosOrdenados(correos));
            String asunto = "Coincidencia de " + correos.size() + " correos bancarios para solicitud #" + p.id()
                    + " ($" + formatoCop(p.monto()) + ")";
            String detalle = construirDetalleAlertaSolicitudConCorreos(p, correos);
            registrarYEnviarAlertaCoincidencia(clave, "coincidencia_correos_solicitud", p.monto(), asunto, detalle);
        }

        // Caso C: Coincidencia entre solicitudes (2+ pendientes o 1 pendiente + 1 aprobado manual sin correo vinculado).
        List<DepositoEnVentana> depositosParaCruce = new ArrayList<>();
        for (DepositoEnVentana d : todosDepositos) {
            if (d.esPendiente() || d.esCompletadoManualSinCorreo()) {
                depositosParaCruce.add(d);
            }
        }
        detectarCoincidenciasEntreSolicitudes(depositosParaCruce, ventanaMutuaMin, bloqueadasPorCoincidencia, txEnAlertaConCorreo);

        // Acreditación estricta 1 a 1 únicamente cuando no existe ambigüedad ni cruce.
        if (emailsDisponibles.isEmpty() || wallet == null) {
            return 0;
        }
        int acreditadas = 0;
        for (EmailRegistro e : emailsDisponibles) {
            List<DepositoEnVentana> compatiblesTx = matchesPorEmailDisponible.get(e.id());
            if (compatiblesTx == null || compatiblesTx.size() != 1) continue;

            DepositoEnVentana tx = compatiblesTx.get(0);
            if (!tx.esPendiente() || bloqueadasPorCoincidencia.contains(tx.id())) {
                continue;
            }
            List<EmailRegistro> correosTx = emailsCompatiblesPorPendiente.get(tx.id());
            if (correosTx == null || correosTx.size() != 1 || correosTx.get(0).id() != e.id()) {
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

    private void detectarCoincidenciasEntreSolicitudes(List<DepositoEnVentana> depositosParaCruce,
                                                       int ventanaMutuaMin,
                                                       Set<Integer> bloqueadasPorCoincidencia,
                                                       Set<Integer> txEnAlertaConCorreo) {
        int n = depositosParaCruce.size();
        if (n < 2) return;

        Map<Integer, List<Integer>> adj = new HashMap<>();
        Map<Integer, DepositoEnVentana> porId = new HashMap<>();
        for (DepositoEnVentana d : depositosParaCruce) {
            porId.put(d.id(), d);
            adj.put(d.id(), new ArrayList<>());
        }
        for (int i = 0; i < n; i++) {
            DepositoEnVentana a = depositosParaCruce.get(i);
            for (int j = i + 1; j < n; j++) {
                DepositoEnVentana b = depositosParaCruce.get(j);
                if (!a.esPendiente() && !b.esPendiente()) continue;
                if (sonDepositosCoincidentes(a, b, ventanaMutuaMin)) {
                    adj.get(a.id()).add(b.id());
                    adj.get(b.id()).add(a.id());
                }
            }
        }

        Set<Integer> visitados = new HashSet<>();
        for (DepositoEnVentana semilla : depositosParaCruce) {
            if (visitados.contains(semilla.id()) || adj.get(semilla.id()).isEmpty()) continue;

            List<DepositoEnVentana> grupo = new ArrayList<>();
            ArrayDeque<Integer> cola = new ArrayDeque<>();
            cola.add(semilla.id());
            visitados.add(semilla.id());
            while (!cola.isEmpty()) {
                int actual = cola.poll();
                grupo.add(porId.get(actual));
                for (int vecino : adj.get(actual)) {
                    if (visitados.add(vecino)) {
                        cola.add(vecino);
                    }
                }
            }
            if (grupo.size() < 2) continue;

            boolean tienePendiente = false;
            boolean hayCompletado = false;
            boolean yaCubiertoPorEmail = true;
            for (DepositoEnVentana d : grupo) {
                if (d.esPendiente()) tienePendiente = true;
                else hayCompletado = true;
                if (!txEnAlertaConCorreo.contains(d.id())) {
                    yaCubiertoPorEmail = false;
                }
            }
            if (!tienePendiente) continue;

            grupo.sort(Comparator.comparingInt(DepositoEnVentana::id));
            for (DepositoEnVentana d : grupo) {
                if (d.esPendiente()) {
                    bloqueadasPorCoincidencia.add(d.id());
                }
            }
            if (yaCubiertoPorEmail) continue;

            BigDecimal montoGrupo = grupo.get(0).monto();
            logger.warn("⚠️ Coincidencia detectada entre {} solicitudes de recarga ($ {}); auto-acreditación bloqueada",
                    grupo.size(), montoGrupo);
            String tipo = hayCompletado ? "coincidencia_solicitudes_con_manual" : "coincidencia_solicitudes";
            String clave = construirClaveCoincidencia("sol",
                    "m=" + montoGrupo.stripTrailingZeros().toPlainString() + ":tx=" + idsDepositosOrdenados(grupo));
            String asunto = "Coincidencia de " + grupo.size() + " solicitudes de recarga ($" + formatoCop(montoGrupo) + ")";
            String detalle = construirDetalleAlertaSolicitudes(grupo, hayCompletado);
            registrarYEnviarAlertaCoincidencia(clave, tipo, montoGrupo, asunto, detalle);
        }
    }

    private boolean registrarYEnviarAlertaCoincidencia(String clave, String tipo, BigDecimal monto,
                                                        String asunto, String detalle) {
        if (db == null || ConexionDB.esZonaPrueba() || clave == null || clave.isBlank()
                || monto == null || monto.signum() <= 0) {
            return false;
        }
        String destino = config != null ? config.getAdminDistribucionEmail() : "";
        boolean correoDisponible = correo != null && correo.isHabilitado();

        boolean esNuevaAlerta = false;
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "INSERT INTO breb_coincidence_alerts " +
                     "(clave_coincidencia, tipo, monto, asunto, detalle, correo_enviado) " +
                     "VALUES (?, ?, ?, ?, ?, ?) " +
                     "ON CONFLICT (clave_coincidencia) DO NOTHING")) {
            ps.setString(1, limitar(clave, 160));
            ps.setString(2, limitar(tipo, 40));
            ps.setBigDecimal(3, monto);
            ps.setString(4, limitar(asunto, 220));
            ps.setString(5, detalle != null ? detalle : "");
            ps.setBoolean(6, correoDisponible);
            esNuevaAlerta = ps.executeUpdate() == 1;
        } catch (SQLException e) {
            logger.warn("No se pudo registrar alerta de coincidencia Bre-B ({}): {}", clave, e.getMessage());
            return false;
        }

        if (!esNuevaAlerta || !correoDisponible) {
            return esNuevaAlerta;
        }

        if (destino != null && !destino.isBlank()) {
            correo.enviar(destino, "⚠️ " + asunto, detalle);
        } else {
            correo.notificarAdmin(asunto, detalle);
        }
        return true;
    }

    private String construirDetalleAlertaEmailConDepositos(EmailRegistro e,
                                                            List<DepositoEnVentana> compatibles,
                                                            boolean hayCompletado) {
        StringBuilder sb = new StringBuilder();
        sb.append("Se detectó un pago bancario que coincide con ")
                .append(compatibles.size())
                .append(" solicitudes de depósito dentro de la ventana de verificación.\n");
        if (hayCompletado) {
            sb.append("⚠️ ATENCIÓN: Al menos una de estas solicitudes ya fue marcada como completada (aprobación manual previa). ")
                    .append("Se bloqueó la acreditación automática de la(s) solicitud(es) pendiente(s) para evitar acreditar dos veces el mismo depósito.\n");
        } else {
            sb.append("La acreditación automática fue bloqueada para evitar acreditar dos veces el mismo depósito.\n");
        }
        sb.append("\nCorreo bancario detectado:\n")
                .append("- Correo #").append(e.id())
                .append(" | Monto: $").append(formatoCop(e.monto())).append(" COP")
                .append(" | Pagador: ").append(textoO(e.pagadorNombre(), "Sin nombre"))
                .append(" | Banco: ").append(textoO(e.bancoOrigen(), "No especificado"))
                .append(" | Remitente: ").append(textoO(e.remitente(), "Desconocido"))
                .append(" | Fecha correo: ").append(FORMATO_FECHA_CORREO.format(e.fechaCorreo()))
                .append("\n\nSolicitudes coincidentes:\n");
        agregarListadoDepositos(sb, compatibles);
        agregarPiePanelAdmin(sb);
        return sb.toString();
    }

    private String construirDetalleAlertaSolicitudConCorreos(DepositoEnVentana p, List<EmailRegistro> correos) {
        StringBuilder sb = new StringBuilder();
        sb.append("Una solicitud de recarga coincide con ")
                .append(correos.size())
                .append(" correos bancarios dentro de la ventana de verificación.\n")
                .append("Se bloqueó la acreditación automática para que verifiques manualmente si corresponde a pagos distintos o a un aviso duplicado del banco.\n\n")
                .append("Solicitud afectada:\n");
        agregarListadoDepositos(sb, List.of(p));
        sb.append("\nCorreos bancarios coincidentes:\n");
        for (EmailRegistro em : correos) {
            sb.append("- Correo #").append(em.id())
                    .append(" | Monto: $").append(formatoCop(em.monto())).append(" COP")
                    .append(" | Pagador: ").append(textoO(em.pagadorNombre(), "Sin nombre"))
                    .append(" | Banco: ").append(textoO(em.bancoOrigen(), "No especificado"))
                    .append(" | Remitente: ").append(textoO(em.remitente(), "Desconocido"))
                    .append(" | Vínculo: ").append(em.matchedTransactionId() != null
                            ? "ya vinculado a tx #" + em.matchedTransactionId()
                            : "sin vincular")
                    .append(" | Fecha correo: ").append(FORMATO_FECHA_CORREO.format(em.fechaCorreo()))
                    .append("\n");
        }
        agregarPiePanelAdmin(sb);
        return sb.toString();
    }

    private String construirDetalleAlertaSolicitudes(List<DepositoEnVentana> grupo, boolean hayCompletado) {
        StringBuilder sb = new StringBuilder();
        sb.append("Se detectaron ")
                .append(grupo.size())
                .append(" solicitudes de depósito compatibles entre sí en monto, titular y ventana de tiempo.\n");
        if (hayCompletado) {
            sb.append("⚠️ Una de ellas ya fue aprobada manualmente sin correo vinculado. ")
                    .append("Si ambas corresponden al mismo depósito, rechaza la solicitud duplicada en /admin.\n\n");
        } else {
            sb.append("La acreditación automática queda bloqueada hasta revisión manual para evitar doble saldo.\n\n");
        }
        sb.append("Solicitudes involucradas:\n");
        agregarListadoDepositos(sb, grupo);
        agregarPiePanelAdmin(sb);
        return sb.toString();
    }

    private static void agregarListadoDepositos(StringBuilder sb, List<DepositoEnVentana> depositos) {
        for (DepositoEnVentana d : depositos) {
            sb.append("- Tx #").append(d.id())
                    .append(" | Usuario: ").append(textoO(d.username(), "Usuario"))
                    .append(" (id ").append(d.userId()).append(")")
                    .append(" | Monto: $").append(formatoCop(d.monto())).append(" COP")
                    .append(" | Método: ").append(textoO(d.metodo(), "breb_nequi"))
                    .append(" | Titular escrito: ").append(textoO(d.referencia(), "Sin dato"))
                    .append(" | Estado: ").append(textoO(d.estado(), "pendiente"))
                    .append(" | Creada: ").append(FORMATO_FECHA_CORREO.format(d.creadoEn()))
                    .append("\n");
        }
    }

    private void agregarPiePanelAdmin(StringBuilder sb) {
        String base = config != null && config.getAppBaseUrl() != null
                ? config.getAppBaseUrl().replaceAll("/+$", "")
                : "";
        if (!base.isEmpty()) {
            sb.append("\nRevisa y aprueba o rechaza manualmente en: ").append(base).append("/admin");
        }
    }

    private static boolean esCompatibleEmailDeposito(EmailRegistro email, DepositoEnVentana tx,
                                                     int antesMin, int despuesMin) {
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

    private static boolean sonDepositosCoincidentes(DepositoEnVentana a, DepositoEnVentana b, int ventanaMutuaMin) {
        if (a.id() == b.id() || a.monto() == null || b.monto() == null || a.monto().compareTo(b.monto()) != 0) {
            return false;
        }
        long diffSeg = Math.abs(Duration.between(a.creadoEn(), b.creadoEn()).getSeconds());
        if (diffSeg > ventanaMutuaMin * 60L) {
            return false;
        }
        return coincideNombrePagador(a.referencia(), b.referencia());
    }

    private static boolean sonCorreosCoincidentes(EmailRegistro a, EmailRegistro b, int ventanaMutuaMin) {
        if (a.id() == b.id() || a.monto() == null || b.monto() == null || a.monto().compareTo(b.monto()) != 0) {
            return false;
        }
        long diffSeg = Math.abs(Duration.between(a.fechaCorreo(), b.fechaCorreo()).getSeconds());
        if (diffSeg > ventanaMutuaMin * 60L) {
            return false;
        }
        return coincideNombrePagador(a.pagadorNombre(), b.pagadorNombre());
    }

    private static String idsDepositosOrdenados(List<DepositoEnVentana> lista) {
        List<Integer> ids = new ArrayList<>(lista.size());
        for (DepositoEnVentana d : lista) ids.add(d.id());
        ids.sort(Integer::compareTo);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(ids.get(i));
        }
        return sb.toString();
    }

    private static String idsCorreosOrdenados(List<EmailRegistro> lista) {
        List<Integer> ids = new ArrayList<>(lista.size());
        for (EmailRegistro e : lista) ids.add(e.id());
        ids.sort(Integer::compareTo);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(ids.get(i));
        }
        return sb.toString();
    }

    private static String construirClaveCoincidencia(String prefijo, String cuerpo) {
        String completa = prefijo + ":" + cuerpo;
        if (completa.length() <= 160) {
            return completa;
        }
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(completa.getBytes(StandardCharsets.UTF_8));
            return prefijo + ":sha256:" + HexFormat.of().formatHex(hash).substring(0, 48);
        } catch (Exception e) {
            return completa.substring(0, 160);
        }
    }

    private static String formatoCop(BigDecimal monto) {
        if (monto == null) return "0";
        BigDecimal norm = monto.stripTrailingZeros();
        NumberFormat nf = NumberFormat.getNumberInstance(Locale.forLanguageTag("es-CO"));
        if (norm.scale() <= 0) {
            nf.setMaximumFractionDigits(0);
            nf.setMinimumFractionDigits(0);
            return nf.format(monto.setScale(0, RoundingMode.DOWN));
        }
        nf.setMinimumFractionDigits(2);
        nf.setMaximumFractionDigits(2);
        return nf.format(monto.setScale(2, RoundingMode.HALF_UP));
    }

    private static String textoO(String valor, String respaldo) {
        return valor == null || valor.isBlank() ? respaldo : valor.trim();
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
        if (ConexionDB.esZonaPrueba() || db == null) return false;
        int despuesMin = config != null ? config.getBrebVentanaDespuesMinutos() : 20;
        Instant corte = clock.instant().minus(Duration.ofMinutes(despuesMin));
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT 1 " +
                     "FROM transactions t " +
                     "JOIN users u ON u.id = t.usuario_id " +
                     "LEFT JOIN referrals r ON r.referred_user_id = u.id " +
                     "LEFT JOIN users m ON m.id = COALESCE(u.referido_por_id, r.referrer_user_id) " +
                     "WHERE t.tipo = 'deposito' AND t.estado = 'pendiente' AND t.external_id IS NULL " +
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
        if (userId <= 0 || db == null) return false;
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
