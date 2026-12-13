package com.torneosflash.servicio;

import com.google.gson.JsonObject;
import com.torneosflash.config.AppConfig;
import com.torneosflash.config.Ejecutores;
import com.torneosflash.dao.ConexionDB;
import com.torneosflash.dao.GenericDAO;
import com.torneosflash.dao.UsuarioDAO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.text.NumberFormat;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Envía al correo administrativo:
 * <ol>
 *   <li><b>Por cada cambio de distribución:</b> un resumen breve con los saldos actuales de cada apartado.</li>
 *   <li><b>Resúmenes periódicos (diario, semanal, mensual en hora Colombia):</b> recopilación idempotente de todos
 *       los movimientos del periodo cerrado y el estado de cierre.</li>
 * </ol>
 */
public class DistribucionCorreoService {
    private static final Logger logger = LoggerFactory.getLogger(DistribucionCorreoService.class);
    public static final ZoneId ZONA_COLOMBIA = ZoneId.of("America/Bogota");
    private static final DateTimeFormatter FMT_FECHA_HORA_CO = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    public record SnapshotDistribucion(
            BigDecimal saldoJugadoresAdmin,
            BigDecimal saldoJugadoresTotal,
            BigDecimal pozoSorteosActual,
            BigDecimal pozoRankingActual,
            BigDecimal gananciaHistoricaAdmin,
            BigDecimal gananciaRetiradaAdmin,
            BigDecimal gananciaDisponibleAdmin,
            BigDecimal totalRespaldoActual
    ) {}

    private final GenericDAO db;
    private final UsuarioDAO usuarioDAO;
    private final AppConfig config;
    private final CorreoServicio correo;
    private final Ejecutores ejecutores;
    private final Clock clock;

    public DistribucionCorreoService(GenericDAO db, UsuarioDAO usuarioDAO, AppConfig config,
                                     CorreoServicio correo, Ejecutores ejecutores) {
        this(db, usuarioDAO, config, correo, ejecutores, Clock.system(ZONA_COLOMBIA));
    }

    public DistribucionCorreoService(GenericDAO db, UsuarioDAO usuarioDAO, AppConfig config,
                                     CorreoServicio correo, Ejecutores ejecutores, Clock clock) {
        this.db = db;
        this.usuarioDAO = usuarioDAO;
        this.config = config;
        this.correo = correo;
        this.ejecutores = ejecutores;
        this.clock = clock != null ? clock : Clock.system(ZONA_COLOMBIA);
    }

    /** Envía en segundo plano la nueva distribución actual tras un cambio en Zona Normal. */
    public void enviarNuevaDistribucionAsync(String motivoCambio) {
        if (ConexionDB.esZonaPrueba() || correo == null || !correo.isHabilitado()) {
            return;
        }
        String destino = config.getAdminDistribucionEmail();
        if (destino == null || destino.isBlank()) {
            return;
        }
        if (ejecutores != null) {
            ejecutores.ejecutarIO("correo distribución admin", () -> {
                if (ConexionDB.esZonaPrueba()) return;
                enviarNuevaDistribucionSync(motivoCambio, destino);
            });
        } else {
            enviarNuevaDistribucionSync(motivoCambio, destino);
        }
    }

    /** Envío manual desde `/admin`. En Zona de Pruebas no envía correos reales. */
    public JsonObject enviarDistribucionActualManual(int adminUserId) {
        if (adminUserId <= 0 || !esAdmin(adminUserId)) {
            throw ServicioException.prohibido("Solo el administrador principal puede enviar este reporte");
        }
        if (ConexionDB.esZonaPrueba()) {
            try {
                SnapshotDistribucion snap = calcularDistribucionActual();
                String motivo = "Vista previa desde Zona de Pruebas";
                JsonObject res = new JsonObject();
                res.addProperty("success", true);
                res.addProperty("simuladoEnPruebas", true);
                res.addProperty("message", "Vista previa generada con datos de la Zona de Pruebas. No se envió ningún correo.");
                res.addProperty("asunto", "📊 Nueva distribución actual — " + motivo);
                res.addProperty("previsualizacion", formatearCorreoNuevaDistribucion(motivo, snap));
                res.add("distribucion", snapshotAJson(snap));
                return res;
            } catch (SQLException e) {
                throw ServicioException.interno("No se pudo generar la vista previa de distribución de pruebas", e);
            }
        }
        String destino = config.getAdminDistribucionEmail();
        if (correo == null || !correo.isHabilitado() || destino == null || destino.isBlank()) {
            throw ServicioException.noDisponible("Configura BREVO_API_KEY y BREVO_SENDER_EMAIL para enviar correos");
        }
        SnapshotDistribucion snap = enviarNuevaDistribucionSync("Envío manual desde /admin", destino);
        JsonObject res = new JsonObject();
        res.addProperty("success", true);
        res.addProperty("message", "Distribución actual enviada al correo " + enmascararCorreo(destino));
        res.add("distribucion", snapshotAJson(snap));
        return res;
    }

    private SnapshotDistribucion enviarNuevaDistribucionSync(String motivoCambio, String destino) {
        try {
            SnapshotDistribucion snap = calcularDistribucionActual();
            String motivo = (motivoCambio == null || motivoCambio.isBlank()) ? "Actualización de saldos" : motivoCambio.trim();
            String asunto = "📊 Nueva distribución actual — " + motivo;
            String cuerpo = formatearCorreoNuevaDistribucion(motivo, snap);
            correo.enviar(destino, asunto, cuerpo);
            return snap;
        } catch (Exception e) {
            logger.warn("No se pudo enviar correo de nueva distribución: {}", e.getMessage());
            return null;
        }
    }

    public SnapshotDistribucion calcularDistribucionActual() throws SQLException {
        try (Connection conn = db.getConnection()) {
            return calcularDistribucionEnConexion(conn);
        }
    }

    private SnapshotDistribucion calcularDistribucionEnConexion(Connection conn) throws SQLException {
        BigDecimal saldoJugadoresAdmin = consultarBigDecimal(conn,
                "SELECT COALESCE(SUM(u.saldo), 0) AS total " +
                "FROM users u " +
                "LEFT JOIN referrals r ON r.referred_user_id = u.id " +
                "LEFT JOIN users m ON m.id = COALESCE(u.referido_por_id, r.referrer_user_id) " +
                "WHERE m.id IS NULL OR m.id = u.id OR LOWER(COALESCE(m.tipo_suscripcion, '')) <> 'moderador'");
        BigDecimal saldoJugadoresTotal = consultarBigDecimal(conn,
                "SELECT COALESCE(SUM(saldo), 0) AS total FROM users");
        BigDecimal pozoSorteosActual = consultarBigDecimal(conn,
                "SELECT COALESCE(monto, 0) AS total FROM raffle_pool WHERE id = 1");
        BigDecimal pozoRanking = consultarBigDecimal(conn,
                "SELECT (COALESCE(dia, 0) + COALESCE(semana, 0) + COALESCE(mes, 0) + COALESCE(ano, 0)) AS total " +
                "FROM leaderboard_pools WHERE id = 1");
        BigDecimal rankingPendientes = consultarBigDecimal(conn,
                "SELECT COALESCE(SUM(monto), 0) AS total FROM leaderboard_cut_payments WHERE estado = 'pendiente'");
        BigDecimal pozoRankingActual = pozoRanking.add(rankingPendientes).max(BigDecimal.ZERO);

        BigDecimal gananciaPartidas = consultarBigDecimal(conn,
                "SELECT COALESCE(SUM(monto), 0) AS total FROM admin_wallet " +
                "WHERE monto > 0 AND categoria IN ('ganancia', 'misiones', 'logros', 'devolucion')");
        BigDecimal gananciaLeaderboardAdmin = consultarBigDecimal(conn,
                "SELECT COALESCE(SUM(monto), 0) AS total FROM leaderboard_cut_payments " +
                "WHERE tipo_pago = 'admin' AND estado = 'pagado'");
        BigDecimal gananciaReferidosAdmin = consultarBigDecimal(conn,
                "SELECT COALESCE(SUM(monto_admin), 0) AS total FROM referral_payouts");
        BigDecimal gananciaHistoricaAdmin = gananciaPartidas
                .add(gananciaLeaderboardAdmin)
                .add(gananciaReferidosAdmin);
        BigDecimal gananciaRetiradaAdmin = consultarBigDecimal(conn,
                "SELECT COALESCE(SUM(monto), 0) AS total FROM admin_profit_withdrawals");
        BigDecimal gananciaDisponibleAdmin = gananciaHistoricaAdmin
                .subtract(gananciaRetiradaAdmin)
                .max(BigDecimal.ZERO);
        BigDecimal totalRespaldoActual = saldoJugadoresAdmin
                .add(pozoSorteosActual)
                .add(pozoRankingActual)
                .add(gananciaDisponibleAdmin);

        return new SnapshotDistribucion(
                saldoJugadoresAdmin,
                saldoJugadoresTotal,
                pozoSorteosActual,
                pozoRankingActual,
                gananciaHistoricaAdmin,
                gananciaRetiradaAdmin,
                gananciaDisponibleAdmin,
                totalRespaldoActual);
    }

    /**
     * Revisa si ya cerraron los periodos anterior diario, semanal y mensual (hora Colombia) y envía
     * de forma idempotente un correo recopilando todos los movimientos ocurridos en cada periodo.
     */
    public int verificarYEnviarResumenesPeriodicos() {
        if (ConexionDB.esZonaPrueba() || correo == null || !correo.isHabilitado()) {
            return 0;
        }
        String destino = config.getAdminDistribucionEmail();
        if (destino == null || destino.isBlank()) {
            return 0;
        }

        ZonedDateTime ahoraBogota = clock.instant().atZone(ZONA_COLOMBIA);
        LocalDate hoy = ahoraBogota.toLocalDate();

        ZonedDateTime finDia = hoy.atStartOfDay(ZONA_COLOMBIA);
        ZonedDateTime iniDia = finDia.minusDays(1);
        String claveDia = hoy.minusDays(1).toString();

        LocalDate lunesActual = hoy.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        ZonedDateTime finSemana = lunesActual.atStartOfDay(ZONA_COLOMBIA);
        ZonedDateTime iniSemana = finSemana.minusWeeks(1);
        String claveSemana = lunesActual.minusWeeks(1).toString();

        LocalDate inicioMesActual = hoy.withDayOfMonth(1);
        ZonedDateTime finMes = inicioMesActual.atStartOfDay(ZONA_COLOMBIA);
        ZonedDateTime iniMes = finMes.minusMonths(1);
        String claveMes = YearMonth.from(inicioMesActual.minusMonths(1)).toString();

        int enviados = 0;
        try (Connection conn = db.getConnection()) {
            if (procesarPeriodoCerrado(conn, "dia", "Diario", claveDia, iniDia.toInstant(), finDia.toInstant(), destino)) {
                enviados++;
            }
            if (procesarPeriodoCerrado(conn, "semana", "Semanal", claveSemana, iniSemana.toInstant(), finSemana.toInstant(), destino)) {
                enviados++;
            }
            if (procesarPeriodoCerrado(conn, "mes", "Mensual", claveMes, iniMes.toInstant(), finMes.toInstant(), destino)) {
                enviados++;
            }
        } catch (Exception e) {
            logger.warn("Error verificando resúmenes periódicos de distribución: {}", e.getMessage());
        }
        return enviados;
    }

    private boolean procesarPeriodoCerrado(Connection conn, String periodo, String etiqueta,
                                           String clave, Instant desde, Instant hasta, String destino)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM admin_distribution_reports WHERE periodo = ? AND clave_periodo = ?")) {
            ps.setString(1, periodo);
            ps.setString(2, clave);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return false;
            }
        }

        ResumenMovimientosPeriodo movs = consultarMovimientosPeriodo(conn, desde, hasta);
        int previosPeriodo = contarFilas(conn, "SELECT COUNT(*) FROM admin_distribution_reports WHERE periodo = ?", periodo);
        if (previosPeriodo == 0 && movs.estaVacio()) {
            registrarReporteEnviado(conn, periodo, clave, desde, hasta);
            return false;
        }

        if (!registrarReporteEnviado(conn, periodo, clave, desde, hasta)) {
            return false;
        }

        SnapshotDistribucion snap = calcularDistribucionEnConexion(conn);
        String asunto = "📅 Resumen " + etiqueta + " de distribuciones (" + clave + ")";
        String cuerpo = formatearCorreoResumenPeriodo(etiqueta, clave, desde, hasta, movs, snap);
        correo.enviar(destino, asunto, cuerpo);
        return true;
    }

    private boolean registrarReporteEnviado(Connection conn, String periodo, String clave, Instant desde, Instant hasta)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO admin_distribution_reports (periodo, clave_periodo, desde_tz, hasta_tz) " +
                "VALUES (?, ?, ?, ?) ON CONFLICT (periodo, clave_periodo) DO NOTHING")) {
            ps.setString(1, periodo);
            ps.setString(2, clave);
            ps.setTimestamp(3, Timestamp.from(desde));
            ps.setTimestamp(4, Timestamp.from(hasta));
            return ps.executeUpdate() == 1;
        }
    }

    private record ResumenMovimientosPeriodo(
            long partidasFinalizadas,
            BigDecimal comisionGananciaAdmin,
            BigDecimal comisionSorteos,
            BigDecimal comisionLeaderboard,
            BigDecimal comisionReferidosAdmin,
            long recargasCount,
            long recargasBrebAutoCount,
            BigDecimal recargasTotal,
            long retirosUsuariosCount,
            BigDecimal retirosUsuariosTotal,
            long cortesRankingCount,
            BigDecimal cortesRankingPozo,
            long sorteosReservadosCount,
            BigDecimal sorteosReservadosTotal,
            long retirosAdminCount,
            BigDecimal retirosAdminTotal
    ) {
        boolean estaVacio() {
            return partidasFinalizadas == 0
                    && recargasCount == 0
                    && retirosUsuariosCount == 0
                    && cortesRankingCount == 0
                    && sorteosReservadosCount == 0
                    && retirosAdminCount == 0;
        }
    }

    private ResumenMovimientosPeriodo consultarMovimientosPeriodo(Connection conn, Instant desde, Instant hasta)
            throws SQLException {
        Timestamp tsDesde = Timestamp.from(desde);
        Timestamp tsHasta = Timestamp.from(hasta);

        long partidas = contarRango(conn,
                "SELECT COUNT(*) FROM matches WHERE estado = 'finalizada' " +
                "AND (fecha AT TIME ZONE 'UTC') >= ? AND (fecha AT TIME ZONE 'UTC') < ?",
                tsDesde, tsHasta);

        Map<String, BigDecimal> cats = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT categoria, COALESCE(SUM(monto), 0) AS total FROM admin_wallet " +
                "WHERE monto > 0 AND (fecha AT TIME ZONE 'UTC') >= ? AND (fecha AT TIME ZONE 'UTC') < ? " +
                "GROUP BY categoria")) {
            ps.setTimestamp(1, tsDesde);
            ps.setTimestamp(2, tsHasta);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    cats.put(rs.getString("categoria"), rs.getBigDecimal("total"));
                }
            }
        }
        BigDecimal comGanancia = cats.getOrDefault("ganancia", BigDecimal.ZERO)
                .add(cats.getOrDefault("misiones", BigDecimal.ZERO))
                .add(cats.getOrDefault("logros", BigDecimal.ZERO))
                .add(cats.getOrDefault("devolucion", BigDecimal.ZERO));
        BigDecimal comSorteos = cats.getOrDefault("sorteos", BigDecimal.ZERO);
        BigDecimal comLeaderboard = cats.getOrDefault("leaderboard", BigDecimal.ZERO);

        BigDecimal comReferidosAdmin = consultarBigDecimal(conn,
                "SELECT COALESCE(SUM(monto_admin), 0) AS total FROM referral_payouts " +
                "WHERE (creado_en AT TIME ZONE 'UTC') >= ? AND (creado_en AT TIME ZONE 'UTC') < ?",
                tsDesde, tsHasta);

        long recargasCount = 0;
        long recargasBrebAuto = 0;
        BigDecimal recargasTotal = BigDecimal.ZERO;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) AS cnt, " +
                "COALESCE(SUM(CASE WHEN COALESCE(external_id, '') LIKE 'breb:%' THEN 1 ELSE 0 END), 0) AS breb_cnt, " +
                "COALESCE(SUM(monto), 0) AS total " +
                "FROM transactions " +
                "WHERE tipo = 'deposito' AND estado = 'completado' " +
                "AND COALESCE(creado_en_tz, fecha AT TIME ZONE 'UTC') >= ? " +
                "AND COALESCE(creado_en_tz, fecha AT TIME ZONE 'UTC') < ?")) {
            ps.setTimestamp(1, tsDesde);
            ps.setTimestamp(2, tsHasta);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    recargasCount = rs.getLong("cnt");
                    recargasBrebAuto = rs.getLong("breb_cnt");
                    recargasTotal = rs.getBigDecimal("total") != null ? rs.getBigDecimal("total") : BigDecimal.ZERO;
                }
            }
        }

        long retirosUsuariosCount = 0;
        BigDecimal retirosUsuariosTotal = BigDecimal.ZERO;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) AS cnt, COALESCE(SUM(monto), 0) AS total FROM transactions " +
                "WHERE tipo = 'retiro' AND estado = 'completado' " +
                "AND COALESCE(creado_en_tz, fecha AT TIME ZONE 'UTC') >= ? " +
                "AND COALESCE(creado_en_tz, fecha AT TIME ZONE 'UTC') < ?")) {
            ps.setTimestamp(1, tsDesde);
            ps.setTimestamp(2, tsHasta);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    retirosUsuariosCount = rs.getLong("cnt");
                    retirosUsuariosTotal = rs.getBigDecimal("total") != null ? rs.getBigDecimal("total") : BigDecimal.ZERO;
                }
            }
        }

        long cortesCount = 0;
        BigDecimal cortesPozo = BigDecimal.ZERO;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) AS cnt, COALESCE(SUM(pozo), 0) AS total FROM leaderboard_cuts " +
                "WHERE estado = 'completado' AND COALESCE(completado_en, creado_en) >= ? " +
                "AND COALESCE(completado_en, creado_en) < ?")) {
            ps.setTimestamp(1, tsDesde);
            ps.setTimestamp(2, tsHasta);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    cortesCount = rs.getLong("cnt");
                    cortesPozo = rs.getBigDecimal("total") != null ? rs.getBigDecimal("total") : BigDecimal.ZERO;
                }
            }
        }

        long sorteosReservados = 0;
        BigDecimal sorteosTotal = BigDecimal.ZERO;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) AS cnt, COALESCE(SUM(ABS(variacion)), 0) AS total FROM raffle_pool_movements " +
                "WHERE tipo = 'reserva' AND (fecha AT TIME ZONE 'UTC') >= ? AND (fecha AT TIME ZONE 'UTC') < ?")) {
            ps.setTimestamp(1, tsDesde);
            ps.setTimestamp(2, tsHasta);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    sorteosReservados = rs.getLong("cnt");
                    sorteosTotal = rs.getBigDecimal("total") != null ? rs.getBigDecimal("total") : BigDecimal.ZERO;
                }
            }
        }

        long retirosAdminCount = 0;
        BigDecimal retirosAdminTotal = BigDecimal.ZERO;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) AS cnt, COALESCE(SUM(monto), 0) AS total FROM admin_profit_withdrawals " +
                "WHERE creado_en_tz >= ? AND creado_en_tz < ?")) {
            ps.setTimestamp(1, tsDesde);
            ps.setTimestamp(2, tsHasta);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    retirosAdminCount = rs.getLong("cnt");
                    retirosAdminTotal = rs.getBigDecimal("total") != null ? rs.getBigDecimal("total") : BigDecimal.ZERO;
                }
            }
        }

        return new ResumenMovimientosPeriodo(
                partidas, comGanancia, comSorteos, comLeaderboard, comReferidosAdmin,
                recargasCount, recargasBrebAuto, recargasTotal,
                retirosUsuariosCount, retirosUsuariosTotal,
                cortesCount, cortesPozo, sorteosReservados, sorteosTotal,
                retirosAdminCount, retirosAdminTotal);
    }

    public String formatearCorreoNuevaDistribucion(String motivo, SnapshotDistribucion snap) {
        String horaCo = FMT_FECHA_HORA_CO.format(clock.instant().atZone(ZONA_COLOMBIA));
        StringBuilder sb = new StringBuilder();
        sb.append("Nueva distribución actual de tus bolsillos en Torneos Flash\n");
        sb.append("Motivo: ").append(motivo).append("\n");
        sb.append("Fecha (Colombia): ").append(horaCo).append("\n\n");
        sb.append("• Saldo jugadores (Admin): $").append(formatoCop(snap.saldoJugadoresAdmin())).append(" COP\n");
        if (snap.saldoJugadoresTotal().compareTo(snap.saldoJugadoresAdmin()) > 0) {
            sb.append("  (Saldo global incluyendo referidos de moderadores: $")
                    .append(formatoCop(snap.saldoJugadoresTotal())).append(" COP)\n");
        }
        sb.append("• Bolsillo Sorteos (actual): $").append(formatoCop(snap.pozoSorteosActual())).append(" COP\n");
        sb.append("• Bolsillo Rankings / Leaderboard (actual): $").append(formatoCop(snap.pozoRankingActual())).append(" COP\n");
        sb.append("• Ganancia Admin disponible (actual): $").append(formatoCop(snap.gananciaDisponibleAdmin())).append(" COP\n");
        sb.append("  (Histórico acumulado: $").append(formatoCop(snap.gananciaHistoricaAdmin()))
                .append(" | Ya retirado: $").append(formatoCop(snap.gananciaRetiradaAdmin())).append(")\n");
        sb.append("--------------------------------------------------\n");
        sb.append("TOTAL RESPALDO ACTUAL EN CUENTA: $").append(formatoCop(snap.totalRespaldoActual())).append(" COP\n\n");
        sb.append("Panel Admin: ").append(config.getAppBaseUrl()).append("/admin");
        return sb.toString();
    }

    public String formatearCorreoResumenPeriodo(String etiqueta, String clave,
                                                Instant desde, Instant hasta,
                                                ResumenMovimientosPeriodo m,
                                                SnapshotDistribucion snap) {
        String desdeTxt = FMT_FECHA_HORA_CO.format(desde.atZone(ZONA_COLOMBIA));
        String hastaTxt = FMT_FECHA_HORA_CO.format(hasta.atZone(ZONA_COLOMBIA));
        return "Resumen " + etiqueta + " de movimientos y distribuciones (" + clave + ")\n"
                + "Ventana (Colombia): " + desdeTxt + " a " + hastaTxt + "\n\n"
                + "MOVIMIENTOS DEL PERIODO:\n"
                + "• Partidas finalizadas: " + m.partidasFinalizadas() + "\n"
                + "  - Ganancia Admin (partidas + inactivas): +$" + formatoCop(m.comisionGananciaAdmin()) + " COP\n"
                + "  - Referidos Admin (sin invitador): +$" + formatoCop(m.comisionReferidosAdmin()) + " COP\n"
                + "  - Aporte a Sorteos: +$" + formatoCop(m.comisionSorteos()) + " COP\n"
                + "  - Aporte a Rankings: +$" + formatoCop(m.comisionLeaderboard()) + " COP\n"
                + "• Recargas aprobadas: " + m.recargasCount() + " (+$" + formatoCop(m.recargasTotal())
                + " COP; automáticas Bre-B: " + m.recargasBrebAutoCount() + ")\n"
                + "• Retiros enviados a jugadores: " + m.retirosUsuariosCount()
                + " (-$" + formatoCop(m.retirosUsuariosTotal()) + " COP)\n"
                + "• Cortes de ranking completados: " + m.cortesRankingCount()
                + " (pozo $" + formatoCop(m.cortesRankingPozo()) + " COP)\n"
                + "• Reservas de sorteos: " + m.sorteosReservadosCount()
                + " ($" + formatoCop(m.sorteosReservadosTotal()) + " COP)\n"
                + "• Retiros de ganancias del Admin: " + m.retirosAdminCount()
                + " (-$" + formatoCop(m.retirosAdminTotal()) + " COP)\n\n"
                + "DISTRIBUCIÓN ACTUAL AL CIERRE:\n"
                + "• Saldo jugadores (Admin): $" + formatoCop(snap.saldoJugadoresAdmin()) + " COP\n"
                + "• Bolsillo Sorteos: $" + formatoCop(snap.pozoSorteosActual()) + " COP\n"
                + "• Bolsillo Rankings: $" + formatoCop(snap.pozoRankingActual()) + " COP\n"
                + "• Ganancia Admin disponible: $" + formatoCop(snap.gananciaDisponibleAdmin()) + " COP\n"
                + "• TOTAL EN CUENTA ADMIN: $" + formatoCop(snap.totalRespaldoActual()) + " COP\n\n"
                + "Panel Admin: " + config.getAppBaseUrl() + "/admin";
    }

    private JsonObject snapshotAJson(SnapshotDistribucion snap) {
        JsonObject o = new JsonObject();
        if (snap == null) return o;
        o.addProperty("saldoJugadoresAdmin", snap.saldoJugadoresAdmin());
        o.addProperty("saldoJugadoresTotal", snap.saldoJugadoresTotal());
        o.addProperty("pozoSorteosActual", snap.pozoSorteosActual());
        o.addProperty("pozoRankingActual", snap.pozoRankingActual());
        o.addProperty("gananciaHistoricaAdmin", snap.gananciaHistoricaAdmin());
        o.addProperty("gananciaRetiradaAdmin", snap.gananciaRetiradaAdmin());
        o.addProperty("gananciaDisponibleAdmin", snap.gananciaDisponibleAdmin());
        o.addProperty("totalRespaldoActual", snap.totalRespaldoActual());
        return o;
    }

    private boolean esAdmin(int userId) {
        if (usuarioDAO != null && usuarioDAO.getConexionDB() != null) {
            return usuarioDAO.esAdminEnPrincipal(userId);
        }
        JsonObject f = db.queryOne("SELECT tipo_suscripcion FROM users WHERE id = ?", userId);
        return f != null && f.has("tipo_suscripcion") && !f.get("tipo_suscripcion").isJsonNull()
                && "admin".equalsIgnoreCase(f.get("tipo_suscripcion").getAsString());
    }

    private static BigDecimal consultarBigDecimal(Connection conn, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    BigDecimal v = rs.getBigDecimal(1);
                    return v != null ? v : BigDecimal.ZERO;
                }
            }
        }
        return BigDecimal.ZERO;
    }

    private static long contarRango(Connection conn, String sql, Timestamp d, Timestamp h) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setTimestamp(1, d);
            ps.setTimestamp(2, h);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private static int contarFilas(Connection conn, String sql, String param) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, param);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private static String formatoCop(BigDecimal monto) {
        if (monto == null) return "0";
        NumberFormat nf = NumberFormat.getNumberInstance(Locale.forLanguageTag("es-CO"));
        nf.setMinimumFractionDigits(0);
        nf.setMaximumFractionDigits(2);
        return nf.format(monto);
    }

    private static String enmascararCorreo(String correo) {
        int at = correo.indexOf('@');
        if (at <= 2) return "***" + (at >= 0 ? correo.substring(at) : "");
        return correo.substring(0, 2) + "***" + correo.substring(at);
    }
}
