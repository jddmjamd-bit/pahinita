package com.torneosflash.servicio;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.torneosflash.dao.ConexionDB;
import com.torneosflash.eventos.EventBus;
import com.torneosflash.eventos.Eventos;
import com.torneosflash.servicio.ComisionService.Categoria;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.*;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * WalletService — Servicio centralizado para todo movimiento de dinero (D2).
 *
 * Reglas:
 *  - Todo UPDATE de saldo pasa por aquí. Nunca hacer UPDATE users SET saldo directo.
 *  - Usa BigDecimal internamente. Nunca double para cálculos de dinero.
 *  - Las deducciones verifican saldo con WHERE saldo >= ? dentro de la misma transacción.
 *  - Cada operación es atómica (conn.setAutoCommit(false) + commit/rollback).
 *  - Cada movimiento se registra en wallet_ledger dentro de la misma transacción (D3).
 *    El ledger es inmutable: solo INSERT, nunca UPDATE ni DELETE.
 *  - Después de cada commit exitoso se emite un evento al bus (A4) para que
 *    listeners como notificaciones de dinero (Prio 1) reaccionen sin acoplar.
 *
 * // REVIEW-MONEY — Archivo completo trata con dinero real.
 */
public class WalletService {
    private static final Logger logger = LoggerFactory.getLogger(WalletService.class);

    // Tipos de movimiento para wallet_ledger (D3). Coinciden con la columna tipo VARCHAR(20).
    private static final String TIPO_DEPOSITO     = "deposito";
    private static final String TIPO_RETIRO       = "retiro";
    private static final String TIPO_REEMBOLSO    = "reembolso";
    private static final String TIPO_TORNEO       = "torneo";
    private static final String TIPO_PREMIO        = "premio";
    private static final String TIPO_COMISION      = "comision";
    private static final String TIPO_LIQUIDACION   = "liquidacion";
    private static final String TIPO_REV_DISPUTA   = "reversion_disputa";
    private static final String TIPO_INV_DISPUTA   = "inversion_disputa";
    private static final ZoneId ZONA_BOGOTA        = ZoneId.of("America/Bogota");

    private final ConexionDB db;
    private final ComisionService comisiones;
    /** Bus de eventos (A4). Puede ser null en tests o constructores legacy. */
    private final EventBus eventos;
    private volatile int brebVentanaAntesMinutos = 15;
    private volatile int brebVentanaDespuesMinutos = 20;

    /** Constructor principal: con bus de eventos y política de comisiones. */
    public WalletService(ConexionDB db, ComisionService comisiones, EventBus eventos) {
        this.db = db;
        this.comisiones = comisiones;
        this.eventos = eventos;
    }

    /** Compatibilidad: sin bus de eventos (los movimientos no se notifican al bus). */
    public WalletService(ConexionDB db, ComisionService comisiones) {
        this(db, comisiones, null);
    }

    /** Compatibilidad: usa la política de comisiones por defecto, sin bus. */
    public WalletService(ConexionDB db) {
        this(db, new ComisionService(), null);
    }

    /** Configura las ventanas temporales usadas para vincular correos Bre-B cuando el admin aprueba manualmente. */
    public void setVentanaBrebMinutos(int antesMin, int despuesMin) {
        this.brebVentanaAntesMinutos = Math.max(1, antesMin);
        this.brebVentanaDespuesMinutos = Math.max(1, despuesMin);
    }

    // ═══════════════════════════════════════════
    // RESULTADO DE OPERACIÓN
    // ═══════════════════════════════════════════

    /**
     * Resultado inmutable de una operación de wallet.
     * Contiene si fue exitosa, el nuevo saldo, y un mensaje de error en caso de fallo.
     */
    public static class WalletResult {
        private final boolean success;
        private final BigDecimal nuevoSaldo;
        private final String error;
        private final boolean applied;

        private WalletResult(boolean success, BigDecimal nuevoSaldo, String error, boolean applied) {
            this.success = success;
            this.nuevoSaldo = nuevoSaldo;
            this.error = error;
            this.applied = applied;
        }

        public static WalletResult ok(BigDecimal nuevoSaldo) {
            return new WalletResult(true, nuevoSaldo, null, true);
        }

        /** Resultado exitoso de una operación idempotente que ya se había aplicado. */
        public static WalletResult yaAplicado(BigDecimal saldoActual) {
            return new WalletResult(true, saldoActual, null, false);
        }

        public static WalletResult fail(String error) {
            return new WalletResult(false, null, error, false);
        }

        public boolean isSuccess() { return success; }
        public BigDecimal getNuevoSaldo() { return nuevoSaldo != null ? nuevoSaldo : BigDecimal.ZERO; }
        public String getError() { return error; }
        /** Indica si esta llamada aplicó un movimiento nuevo, para evitar notificaciones repetidas. */
        public boolean wasApplied() { return success && applied; }
    }

    /** Resultado atómico del inicio de una partida entre dos jugadores (C1). */
    public static final class InicioPartidaResult {
        public final boolean success;
        /** true solo cuando esta transacción descontó los saldos y creó el match. */
        public final boolean nuevoInicio;
        public final int matchId;
        public final BigDecimal nuevoSaldoJugador1;
        public final BigDecimal nuevoSaldoJugador2;
        public final String error;
        /** La fila queda preservada para conciliación manual y no debe cancelarse por timeout. */
        public final boolean requiereRevision;

        private InicioPartidaResult(boolean success, int matchId, BigDecimal nuevoSaldoJugador1,
                                    BigDecimal nuevoSaldoJugador2, String error, boolean nuevoInicio,
                                    boolean requiereRevision) {
            this.success = success;
            this.matchId = matchId;
            this.nuevoSaldoJugador1 = nuevoSaldoJugador1;
            this.nuevoSaldoJugador2 = nuevoSaldoJugador2;
            this.error = error;
            this.nuevoInicio = nuevoInicio;
            this.requiereRevision = requiereRevision;
        }

        public static InicioPartidaResult ok(int matchId, BigDecimal saldo1, BigDecimal saldo2) {
            return new InicioPartidaResult(true, matchId, saldo1, saldo2, null, true, false);
        }

        public static InicioPartidaResult yaIniciada(int matchId, BigDecimal saldo1, BigDecimal saldo2) {
            return new InicioPartidaResult(true, matchId, saldo1, saldo2, null, false, false);
        }

        public static InicioPartidaResult fail(String error) {
            return new InicioPartidaResult(false, -1, null, null, error, false, false);
        }

        public static InicioPartidaResult requiereRevision(String error) {
            return new InicioPartidaResult(false, -1, null, null, error, false, true);
        }
    }

    private static final class PartidaLegada {
        final int matchId;
        final BigDecimal monto;
        final Timestamp fecha;

        PartidaLegada(int matchId, BigDecimal monto, Timestamp fecha) {
            this.matchId = matchId;
            this.monto = monto;
            this.fecha = fecha;
        }
    }

    /** Resultado atómico de aprobar o rechazar una transacción en el panel admin (C3). */
    public static final class ResultadoTransaccionAdmin {
        public final int userId;
        public final String tipo;
        public final boolean aprobada;
        public final BigDecimal monto;
        public final BigDecimal nuevoSaldo;

        public ResultadoTransaccionAdmin(int userId, String tipo, boolean aprobada, BigDecimal monto, BigDecimal nuevoSaldo) {
            this.userId = userId;
            this.tipo = tipo;
            this.aprobada = aprobada;
            this.monto = monto;
            this.nuevoSaldo = nuevoSaldo;
        }
    }

    // ═══════════════════════════════════════════
    // DEPOSITAR
    // ═══════════════════════════════════════════

    /**
     * Deposita dinero en la cuenta de un usuario.
     * No requiere verificación de saldo (siempre se puede depositar).
     *
     * @param userId ID del usuario
     * @param monto  Monto a depositar (debe ser positivo)
     * @param motivo Descripción del depósito (ej: "Recarga Wompi", "Recarga manual admin")
     * @return WalletResult con éxito/fallo y nuevo saldo
     */
    // REVIEW-MONEY
    public WalletResult depositar(int userId, BigDecimal monto, String motivo) {
        if (monto == null || monto.compareTo(BigDecimal.ZERO) <= 0) {
            return WalletResult.fail("El monto debe ser positivo");
        }

        Connection conn = null;
        try {
            conn = db.getConnection();
            conn.setAutoCommit(false);

            // Leer y bloquear saldo anterior (D3 / M3: FOR UPDATE evita lecturas sucias bajo concurrencia)
            BigDecimal saldoAnterior = leerSaldoBloqueando(conn, userId);
            if (saldoAnterior == null) {
                conn.rollback();
                return WalletResult.fail("Usuario no encontrado");
            }

            // Acreditar saldo
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE users SET saldo = saldo + ? WHERE id = ?")) {
                ps.setBigDecimal(1, monto);
                ps.setInt(2, userId);
                int rows = ps.executeUpdate();
                if (rows == 0) {
                    conn.rollback();
                    return WalletResult.fail("Usuario no encontrado");
                }
            }

            BigDecimal nuevoSaldo = saldoAnterior.add(monto);

            // D3: registrar en ledger (inmutable, dentro de la transacción)
            insertarLedger(conn, userId, TIPO_DEPOSITO, monto, saldoAnterior, nuevoSaldo, motivo);

            conn.commit();
            logger.info("💰 DEPÓSITO userId={} monto={} motivo='{}' nuevoSaldo={}",
                    userId, monto, motivo, nuevoSaldo);
            emitirEvento(Eventos.WALLET_DEPOSITED, new Eventos.MovimientoWallet(
                    Eventos.TipoMovimiento.DEPOSITO, userId, monto, nuevoSaldo, motivo));
            return WalletResult.ok(nuevoSaldo);

        } catch (SQLException e) {
            rollbackSilencioso(conn);
            logger.error("❌ Error en depositar userId={}: {}", userId, e.getMessage());
            return WalletResult.fail("Error interno al depositar");
        } finally {
            cerrarConexion(conn);
        }
    }

    // ═══════════════════════════════════════════
    // RETIRAR
    // ═══════════════════════════════════════════

    /**
     * Retira dinero de la cuenta de un usuario.
     * Verifica que el saldo sea suficiente dentro de la misma transacción con WHERE saldo >= ?.
     *
     * @param userId ID del usuario
     * @param monto  Monto a retirar (debe ser positivo)
     * @param motivo Descripción del retiro
     * @return WalletResult con éxito/fallo y nuevo saldo
     */
    // REVIEW-MONEY
    public WalletResult retirar(int userId, BigDecimal monto, String motivo) {
        if (monto == null || monto.compareTo(BigDecimal.ZERO) <= 0) {
            return WalletResult.fail("El monto debe ser positivo");
        }

        Connection conn = null;
        try {
            conn = db.getConnection();
            conn.setAutoCommit(false);

            // Leer y bloquear saldo anterior (D3 / M3)
            BigDecimal saldoAnterior = leerSaldoBloqueando(conn, userId);
            if (saldoAnterior == null || saldoAnterior.compareTo(monto) < 0) {
                conn.rollback();
                return WalletResult.fail("Saldo insuficiente");
            }

            // Descontar con guarda atómica
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE users SET saldo = saldo - ? WHERE id = ? AND saldo >= ?")) {
                ps.setBigDecimal(1, monto);
                ps.setInt(2, userId);
                ps.setBigDecimal(3, monto);
                int rows = ps.executeUpdate();
                if (rows == 0) {
                    conn.rollback();
                    return WalletResult.fail("Saldo insuficiente");
                }
            }

            BigDecimal nuevoSaldo = saldoAnterior.subtract(monto);

            // D3: registrar en ledger (inmutable, dentro de la transacción)
            insertarLedger(conn, userId, TIPO_RETIRO, monto, saldoAnterior, nuevoSaldo, motivo);

            conn.commit();
            logger.info("💸 RETIRO userId={} monto={} motivo='{}' nuevoSaldo={}",
                    userId, monto, motivo, nuevoSaldo);
            emitirEvento(Eventos.WALLET_WITHDRAWN, new Eventos.MovimientoWallet(
                    Eventos.TipoMovimiento.RETIRO, userId, monto, nuevoSaldo, motivo));
            return WalletResult.ok(nuevoSaldo);

        } catch (SQLException e) {
            rollbackSilencioso(conn);
            logger.error("❌ Error en retirar userId={}: {}", userId, e.getMessage());
            return WalletResult.fail("Error interno al retirar");
        } finally {
            cerrarConexion(conn);
        }
    }

    // ═══════════════════════════════════════════
    // REALIZAR TORNEO
    // ═══════════════════════════════════════════

    /**
     * Descuenta el monto del torneo de un jugador al iniciar una partida.
     * Verifica saldo con WHERE saldo >= ? y también actualiza total_monto_torneos y estado.
     *
     * @param userId ID del jugador
     * @param monto  Monto del torneo (debe ser positivo)
     * @return WalletResult con éxito/fallo y nuevo saldo
     */
    // REVIEW-MONEY
    public WalletResult realizarTorneo(int userId, BigDecimal monto) {
        if (monto == null || monto.compareTo(BigDecimal.ZERO) <= 0) {
            return WalletResult.fail("El monto debe ser positivo");
        }

        Connection conn = null;
        try {
            conn = db.getConnection();
            conn.setAutoCommit(false);

            // Leer y bloquear saldo anterior (D3 / M3)
            BigDecimal saldoAnterior = leerSaldoBloqueando(conn, userId);
            if (saldoAnterior == null || saldoAnterior.compareTo(monto) < 0) {
                conn.rollback();
                return WalletResult.fail("Saldo insuficiente para realizar el torneo");
            }

            // Descontar monto y actualizar estado + total_monto_torneos atómicamente
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE users SET saldo = saldo - ?, total_monto_torneos = total_monto_torneos + ?, " +
                    "estado = 'jugando', paso_juego = 0 " +
                    "WHERE id = ? AND saldo >= ?")) {
                ps.setBigDecimal(1, monto);
                ps.setBigDecimal(2, monto);
                ps.setInt(3, userId);
                ps.setBigDecimal(4, monto);
                int rows = ps.executeUpdate();
                if (rows == 0) {
                    conn.rollback();
                    return WalletResult.fail("Saldo insuficiente para realizar el torneo");
                }
            }

            BigDecimal nuevoSaldo = saldoAnterior.subtract(monto);

            // D3: registrar en ledger (inmutable, dentro de la transacción)
            insertarLedger(conn, userId, TIPO_TORNEO, monto, saldoAnterior, nuevoSaldo, "Torneo");

            conn.commit();
            logger.info("🎲 TORNEO userId={} monto={} nuevoSaldo={}", userId, monto, nuevoSaldo);
            emitirEvento(Eventos.WALLET_BET, new Eventos.MovimientoWallet(
                    Eventos.TipoMovimiento.TORNEO, userId, monto, nuevoSaldo, "Torneo"));
            return WalletResult.ok(nuevoSaldo);

        } catch (SQLException e) {
            rollbackSilencioso(conn);
            logger.error("❌ Error en realizarTorneo userId={}: {}", userId, e.getMessage());
            return WalletResult.fail("Error interno al realizar el torneo");
        } finally {
            cerrarConexion(conn);
        }
    }

    /**
     * C1: Inicia una partida descontando el monto a AMBOS jugadores y creando la fila en {@code matches}
     * dentro de UNA sola transacción SQL atómica. Si el segundo jugador no tiene saldo o falla cualquier
     * paso, el rollback devuelve automáticamente todo al estado inicial (nadie pierde dinero). // REVIEW-MONEY
     */
    public InicioPartidaResult iniciarPartidaTorneo(int player1Id, String player1Username,
                                                    int player2Id, String player2Username,
                                                    String salaId, String modo, BigDecimal monto,
                                                    String playerTag1, String playerTag2, String matchStartTime) {
        if (monto == null || monto.compareTo(BigDecimal.ZERO) <= 0) {
            return InicioPartidaResult.fail("El monto debe ser positivo");
        }
        if (player1Id <= 0 || player2Id <= 0 || player1Id == player2Id
                || salaId == null || salaId.isBlank()) {
            return InicioPartidaResult.fail("Jugadores inválidos para iniciar la partida");
        }

        Connection conn = null;
        boolean commitSolicitado = false;
        try {
            conn = db.getConnection();
            conn.setAutoCommit(false);

            // Serializa los intentos de la misma sala, incluso si llegan desde más de una instancia.
            int salaPlayer1;
            int salaPlayer2;
            boolean yaIniciada;
            int matchPersistidoId;
            String modoPersistido;
            String dineroPersistido;
            Timestamp negociacionActualizadaEn;
            boolean requiereRevision;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT player1_id, player2_id, iniciado, inicio_revision, match_db_id, last_modo, last_dinero, actualizado_en " +
                    "FROM active_matches WHERE sala_id = ? FOR UPDATE")) {
                ps.setString(1, salaId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        conn.rollback();
                        return InicioPartidaResult.fail("La sala ya no está activa");
                    }
                    salaPlayer1 = rs.getInt("player1_id");
                    salaPlayer2 = rs.getInt("player2_id");
                    yaIniciada = rs.getBoolean("iniciado");
                    requiereRevision = rs.getBoolean("inicio_revision");
                    matchPersistidoId = rs.getInt("match_db_id");
                    modoPersistido = rs.getString("last_modo");
                    dineroPersistido = rs.getString("last_dinero");
                    negociacionActualizadaEn = rs.getTimestamp("actualizado_en");
                }
            }
            if (salaPlayer1 != player1Id || salaPlayer2 != player2Id) {
                conn.rollback();
                return InicioPartidaResult.fail("Los jugadores de la sala cambiaron; vuelve a negociar");
            }

            if (yaIniciada) {
                if (matchPersistidoId <= 0 || !matchEnCursoDeSala(conn, salaId, matchPersistidoId)) {
                    conn.rollback();
                    return InicioPartidaResult.fail("La partida ya fue procesada");
                }
                InicioPartidaResult existente = resultadoInicioExistente(conn, matchPersistidoId, player1Id, player2Id);
                if (!existente.success) {
                    conn.rollback();
                    return existente;
                }
                commitSolicitado = true;
                conn.commit();
                return existente;
            }

            if (requiereRevision) {
                conn.rollback();
                return InicioPartidaResult.requiereRevision(
                        "El inicio de esta partida requiere revisión administrativa; no se volvió a cobrar");
            }

            if (modoPersistido == null || !modoPersistido.equals(modo)
                    || dineroPersistido == null || !coincideMontoPersistido(dineroPersistido, monto)) {
                conn.rollback();
                return InicioPartidaResult.fail("La negociación cambió; confirma nuevamente el inicio");
            }

            // Defensa adicional de idempotencia: si ya existe el vínculo por sala, completa solo el estado.
            Integer matchSalaId = buscarMatchDeSala(conn, salaId);
            if (matchSalaId != null) {
                if (!matchEnCursoDeSala(conn, salaId, matchSalaId)) {
                    conn.rollback();
                    return InicioPartidaResult.fail("La partida ya fue procesada");
                }
                marcarSalaIniciada(conn, salaId, matchSalaId, monto, modo, playerTag1, playerTag2, matchStartTime);
                InicioPartidaResult existente = resultadoInicioExistente(conn, matchSalaId, player1Id, player2Id);
                if (!existente.success) {
                    conn.rollback();
                    return existente;
                }
                commitSolicitado = true;
                conn.commit();
                return existente;
            }

            // Compatibilidad: detecta un cobro comprometido por una versión anterior que aún no vinculaba la sala.
            ArrayList<PartidaLegada> partidasLegadas = buscarPartidasLegadas(conn,
                    player1Id, player2Id, player1Username, player2Username, modoPersistido, monto,
                    negociacionActualizadaEn);
            if (partidasLegadas.size() > 1) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE active_matches SET inicio_revision = TRUE, actualizado_en = CURRENT_TIMESTAMP " +
                        "WHERE sala_id = ? AND iniciado = FALSE AND match_db_id = 0")) {
                    ps.setString(1, salaId);
                    ps.executeUpdate();
                }
                commitSolicitado = true;
                conn.commit();
                return InicioPartidaResult.requiereRevision(
                        "Hay más de un cobro anterior compatible; la sala quedó bloqueada para revisión administrativa");
            }
            if (partidasLegadas.size() == 1) {
                PartidaLegada legada = partidasLegadas.get(0);
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE matches SET sala_id = ? WHERE id = ? AND sala_id IS NULL")) {
                    ps.setString(1, salaId);
                    ps.setInt(2, legada.matchId);
                    if (ps.executeUpdate() != 1) {
                        conn.rollback();
                        return InicioPartidaResult.fail("No se pudo reconciliar el cobro anterior");
                    }
                }
                String horaInicioLegada = legada.fecha.toInstant().toString();
                marcarSalaIniciada(conn, salaId, legada.matchId, legada.monto, modoPersistido,
                        playerTag1, playerTag2, horaInicioLegada);
                InicioPartidaResult existente = resultadoInicioExistente(conn, legada.matchId, player1Id, player2Id);
                if (!existente.success) {
                    conn.rollback();
                    return existente;
                }
                commitSolicitado = true;
                conn.commit();
                logger.warn("Se reconcilió el match legado #{} con la sala {} sin volver a cobrar", legada.matchId, salaId);
                return existente;
            }

            // Bloquear siempre en orden ascendente de ID para evitar deadlocks entre transacciones concurrentes
            int primeroId = Math.min(player1Id, player2Id);
            int segundoId = Math.max(player1Id, player2Id);
            BigDecimal saldoPrimero = leerSaldoBloqueando(conn, primeroId);
            BigDecimal saldoSegundo = leerSaldoBloqueando(conn, segundoId);

            BigDecimal saldoAntesP1 = (player1Id == primeroId) ? saldoPrimero : saldoSegundo;
            BigDecimal saldoAntesP2 = (player2Id == primeroId) ? saldoPrimero : saldoSegundo;

            if (saldoAntesP1 == null || saldoAntesP1.compareTo(monto) < 0) {
                conn.rollback();
                return InicioPartidaResult.fail("Saldo insuficiente para " + player1Username);
            }
            if (saldoAntesP2 == null || saldoAntesP2.compareTo(monto) < 0) {
                conn.rollback();
                return InicioPartidaResult.fail("Saldo insuficiente para " + player2Username);
            }

            // 1. Crear el registro del match en BD dentro de la misma transacción
            int matchId = -1;
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO matches (sala_id, jugador1, jugador2, modo, monto, estado) " +
                    "VALUES (?, ?, ?, ?, ?, 'en_curso') RETURNING id")) {
                ps.setString(1, salaId);
                ps.setString(2, player1Username);
                ps.setString(3, player2Username);
                ps.setString(4, modo != null ? modo : "N/A");
                ps.setBigDecimal(5, monto);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        matchId = rs.getInt(1);
                    }
                }
            }
            if (matchId <= 0) {
                conn.rollback();
                return InicioPartidaResult.fail("No se pudo registrar la partida");
            }

            // 2. Descontar a ambos jugadores y actualizar su estado y sala_actual
            int[] jugadores = { player1Id, player2Id };
            String[] nombres = { player1Username, player2Username };
            for (int i = 0; i < 2; i++) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE users SET saldo = saldo - ?, total_monto_torneos = total_monto_torneos + ?, " +
                        "estado = 'jugando', sala_actual = ?, paso_juego = 0 " +
                        "WHERE id = ? AND saldo >= ?")) {
                    ps.setBigDecimal(1, monto);
                    ps.setBigDecimal(2, monto);
                    ps.setString(3, salaId);
                    ps.setInt(4, jugadores[i]);
                    ps.setBigDecimal(5, monto);
                    int rows = ps.executeUpdate();
                    if (rows == 0) {
                        conn.rollback();
                        return InicioPartidaResult.fail("Saldo insuficiente para " + nombres[i]);
                    }
                }
            }

            BigDecimal nuevoSaldoP1 = saldoAntesP1.subtract(monto);
            BigDecimal nuevoSaldoP2 = saldoAntesP2.subtract(monto);
            String refMatch = "Torneo Match #" + matchId;

            // 3. Registrar ambos descuentos en wallet_ledger
            insertarLedger(conn, player1Id, TIPO_TORNEO, monto, saldoAntesP1, nuevoSaldoP1, refMatch);
            insertarLedger(conn, player2Id, TIPO_TORNEO, monto, saldoAntesP2, nuevoSaldoP2, refMatch);

            // 4. Guardar el estado recuperable de la sala dentro de la misma transacción del cobro. // REVIEW-MONEY
            marcarSalaIniciada(conn, salaId, matchId, monto, modo, playerTag1, playerTag2, matchStartTime);

            commitSolicitado = true;
            conn.commit();
            logger.info("🎲 PARTIDA INICIADA match#{} p1={} (nuevoSaldo={}) p2={} (nuevoSaldo={}) monto={}",
                    matchId, player1Id, nuevoSaldoP1, player2Id, nuevoSaldoP2, monto);

            emitirEvento(Eventos.WALLET_BET, new Eventos.MovimientoWallet(
                    Eventos.TipoMovimiento.TORNEO, player1Id, monto, nuevoSaldoP1, refMatch));
            emitirEvento(Eventos.WALLET_BET, new Eventos.MovimientoWallet(
                    Eventos.TipoMovimiento.TORNEO, player2Id, monto, nuevoSaldoP2, refMatch));

            return InicioPartidaResult.ok(matchId, nuevoSaldoP1, nuevoSaldoP2);

        } catch (SQLException e) {
            rollbackSilencioso(conn);
            if (commitSolicitado) {
                InicioPartidaResult recuperado = consultarInicioPersistido(salaId, player1Id, player2Id);
                if (recuperado != null) {
                    logger.warn("Se reconcilió el resultado de COMMIT para la sala {}", salaId);
                    return recuperado;
                }
            }
            logger.error("❌ Error en iniciarPartidaTorneo ({} vs {}): {}", player1Id, player2Id, e.getMessage());
            return InicioPartidaResult.fail("Error interno al iniciar la partida");
        } finally {
            cerrarConexion(conn);
        }
    }

    /**
     * Repara al arrancar las salas que quedaron negociando por una versión anterior del servidor,
     * aunque exista evidencia completa del cobro en matches y wallet_ledger. No crea cobros nuevos. // REVIEW-MONEY
     */
    public List<Eventos.PartidaIniciada> reconciliarPartidasTorneoAlReiniciar() {
        ArrayList<String> salas = new ArrayList<>();
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT sala_id FROM active_matches WHERE iniciado = FALSE AND match_db_id = 0 " +
                     "AND inicio_revision = FALSE AND last_modo <> '' AND last_dinero <> '' ORDER BY id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) salas.add(rs.getString("sala_id"));
        } catch (SQLException e) {
            logger.error("No se pudieron buscar partidas previas para reconciliar al arrancar: {}", e.getMessage());
            return List.of();
        }

        ArrayList<Eventos.PartidaIniciada> reconciliadas = new ArrayList<>();
        for (String salaId : salas) {
            Eventos.PartidaIniciada reparada = reconciliarSalaLegada(salaId);
            if (reparada != null) reconciliadas.add(reparada);
        }
        return List.copyOf(reconciliadas);
    }

    private Eventos.PartidaIniciada reconciliarSalaLegada(String salaId) {
        try (Connection conn = db.getConnection()) {
            conn.setAutoCommit(false);
            int player1Id;
            int player2Id;
            String username1;
            String username2;
            String modo;
            String montoTexto;
            String tag1;
            String tag2;
            Timestamp negociacionActualizadaEn;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT a.player1_id, a.player2_id, a.player1_username, a.player2_username, " +
                    "a.last_modo, a.last_dinero, a.player_tag1, a.player_tag2, a.actualizado_en, " +
                    "a.iniciado, a.inicio_revision, a.match_db_id, " +
                    "COALESCE(NULLIF(u1.player_tag, ''), '') AS tag_actual1, " +
                    "COALESCE(NULLIF(u2.player_tag, ''), '') AS tag_actual2 " +
                    "FROM active_matches a " +
                    "JOIN users u1 ON u1.id = a.player1_id JOIN users u2 ON u2.id = a.player2_id " +
                    "WHERE a.sala_id = ? FOR UPDATE OF a")) {
                ps.setString(1, salaId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next() || rs.getBoolean("iniciado") || rs.getBoolean("inicio_revision")
                            || rs.getInt("match_db_id") != 0) {
                        conn.rollback();
                        return null;
                    }
                    player1Id = rs.getInt("player1_id");
                    player2Id = rs.getInt("player2_id");
                    username1 = rs.getString("player1_username");
                    username2 = rs.getString("player2_username");
                    modo = rs.getString("last_modo");
                    montoTexto = rs.getString("last_dinero");
                    tag1 = rs.getString("player_tag1");
                    tag2 = rs.getString("player_tag2");
                    if (tag1 == null || tag1.isBlank()) tag1 = rs.getString("tag_actual1");
                    if (tag2 == null || tag2.isBlank()) tag2 = rs.getString("tag_actual2");
                    negociacionActualizadaEn = rs.getTimestamp("actualizado_en");
                }
            }

            BigDecimal monto;
            try {
                monto = new BigDecimal(montoTexto);
            } catch (RuntimeException e) {
                conn.rollback();
                return null;
            }
            if (monto.compareTo(BigDecimal.ZERO) <= 0 || modo == null || modo.isBlank()) {
                conn.rollback();
                return null;
            }

            ArrayList<PartidaLegada> candidatas = buscarPartidasLegadas(conn,
                    player1Id, player2Id, username1, username2, modo, monto, negociacionActualizadaEn);
            if (candidatas.size() > 1) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE active_matches SET inicio_revision = TRUE, actualizado_en = CURRENT_TIMESTAMP " +
                        "WHERE sala_id = ? AND iniciado = FALSE AND match_db_id = 0")) {
                    ps.setString(1, salaId);
                    ps.executeUpdate();
                }
                conn.commit();
                logger.error("Sala {} tiene más de un cobro legado compatible; queda bloqueada para revisión", salaId);
                return null;
            }
            if (candidatas.isEmpty()) {
                conn.rollback();
                return null;
            }

            PartidaLegada candidata = candidatas.get(0);
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE matches SET sala_id = ? WHERE id = ? AND sala_id IS NULL")) {
                ps.setString(1, salaId);
                ps.setInt(2, candidata.matchId);
                if (ps.executeUpdate() != 1) {
                    conn.rollback();
                    return null;
                }
            }
            marcarSalaIniciada(conn, salaId, candidata.matchId, candidata.monto, modo,
                    tag1, tag2, candidata.fecha.toInstant().toString());
            conn.commit();
            logger.warn("Partida cobrada #{} reconciliada con sala {} al arrancar, sin repetir el cobro",
                    candidata.matchId, salaId);
            return new Eventos.PartidaIniciada(candidata.matchId, List.of(player1Id, player2Id));
        } catch (SQLException e) {
            logger.error("Error reconciliando la sala {} al arrancar: {}", salaId, e.getMessage());
            return null;
        }
    }

    private ArrayList<PartidaLegada> buscarPartidasLegadas(Connection conn,
                                                           int player1Id, int player2Id,
                                                           String username1, String username2,
                                                           String modo, BigDecimal monto, Timestamp negociacionActualizadaEn)
            throws SQLException {
        ArrayList<PartidaLegada> partidas = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT m.id, m.monto, m.fecha " +
                "FROM matches m " +
                "WHERE m.sala_id IS NULL AND m.estado = 'en_curso' " +
                "AND m.jugador1 = ? AND m.jugador2 = ? AND m.modo = ? AND m.monto = ? AND m.fecha >= ? " +
                "AND EXISTS (SELECT 1 FROM wallet_ledger l WHERE l.user_id = ? AND l.tipo = 'torneo' " +
                "AND l.monto = m.monto AND l.referencia = 'Torneo Match #' || m.id::text) " +
                "AND EXISTS (SELECT 1 FROM wallet_ledger l WHERE l.user_id = ? AND l.tipo = 'torneo' " +
                "AND l.monto = m.monto AND l.referencia = 'Torneo Match #' || m.id::text) " +
                "AND NOT EXISTS (SELECT 1 FROM active_matches a WHERE a.match_db_id = m.id AND a.iniciado = TRUE) " +
                "ORDER BY m.fecha, m.id LIMIT 2")) {
            ps.setString(1, username1);
            ps.setString(2, username2);
            ps.setString(3, modo);
            ps.setBigDecimal(4, monto);
            ps.setTimestamp(5, negociacionActualizadaEn);
            ps.setInt(6, player1Id);
            ps.setInt(7, player2Id);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    partidas.add(new PartidaLegada(rs.getInt("id"), rs.getBigDecimal("monto"),
                            rs.getTimestamp("fecha")));
                }
            }
        }
        return partidas;
    }

    private boolean coincideMontoPersistido(String texto, BigDecimal monto) {
        try {
            return new BigDecimal(texto).compareTo(monto) == 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private Integer buscarMatchDeSala(Connection conn, String salaId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM matches WHERE sala_id = ?")) {
            ps.setString(1, salaId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : null;
            }
        }
    }

    private boolean matchEnCursoDeSala(Connection conn, String salaId, int matchId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM matches WHERE id = ? AND sala_id = ? AND estado = 'en_curso'")) {
            ps.setInt(1, matchId);
            ps.setString(2, salaId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private InicioPartidaResult resultadoInicioExistente(Connection conn, int matchId, int player1Id, int player2Id)
            throws SQLException {
        BigDecimal saldo1 = leerSaldo(conn, player1Id);
        BigDecimal saldo2 = leerSaldo(conn, player2Id);
        if (saldo1 == null || saldo2 == null) {
            return InicioPartidaResult.fail("No se pudieron verificar los saldos de la partida existente");
        }
        return InicioPartidaResult.yaIniciada(matchId, saldo1, saldo2);
    }

    private void marcarSalaIniciada(Connection conn, String salaId, int matchId, BigDecimal monto, String modo,
                                    String playerTag1, String playerTag2, String matchStartTime) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE active_matches SET iniciado = TRUE, inicio_revision = FALSE, monto = ?, match_db_id = ?, player_tag1 = ?, " +
                "player_tag2 = ?, match_start_time = ?, last_modo = ?, last_dinero = ?, votos_json = '{}', " +
                "confirmaciones_json = '{}', poll_count = 0, actualizado_en = CURRENT_TIMESTAMP " +
                "WHERE sala_id = ? AND iniciado = FALSE AND inicio_revision = FALSE AND match_db_id = 0")) {
            ps.setBigDecimal(1, monto);
            ps.setInt(2, matchId);
            ps.setString(3, playerTag1 == null ? "" : playerTag1);
            ps.setString(4, playerTag2 == null ? "" : playerTag2);
            ps.setString(5, matchStartTime == null ? "" : matchStartTime);
            ps.setString(6, modo == null ? "N/A" : modo);
            ps.setString(7, monto.toPlainString());
            ps.setString(8, salaId);
            if (ps.executeUpdate() != 1) throw new SQLException("No se pudo persistir el inicio de la sala");
        }
    }

    private InicioPartidaResult consultarInicioPersistido(String salaId, int player1Id, int player2Id) {
        try (Connection conn = db.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT iniciado, inicio_revision, match_db_id FROM active_matches WHERE sala_id = ? FOR UPDATE")) {
                ps.setString(1, salaId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        conn.rollback();
                        return null;
                    }
                    if (rs.getBoolean("inicio_revision")) {
                        conn.commit();
                        return InicioPartidaResult.requiereRevision(
                                "El inicio de esta partida requiere revisión administrativa; no se volvió a cobrar");
                    }
                    if (!rs.getBoolean("iniciado")) {
                        conn.rollback();
                        return null;
                    }
                    int matchId = rs.getInt("match_db_id");
                    if (matchId <= 0 || !matchEnCursoDeSala(conn, salaId, matchId)) {
                        conn.rollback();
                        return null;
                    }
                    InicioPartidaResult resultado = resultadoInicioExistente(conn, matchId, player1Id, player2Id);
                    if (resultado.success) conn.commit(); else conn.rollback();
                    return resultado.success ? resultado : null;
                }
            }
        } catch (SQLException e) {
            logger.warn("No se pudo reconciliar la partida de sala {} tras un error de COMMIT: {}", salaId, e.getMessage());
            return null;
        }
    }

    /**
     * C3: Solicita un retiro descontando el saldo e insertando la fila en {@code transactions}
     * dentro de UNA sola transacción SQL atómica. Si el INSERT falla, el saldo no se descuenta. // REVIEW-MONEY
     */
    public WalletResult solicitarRetiroTransaccional(int userId, String username, String metodo,
                                                     String referencia, BigDecimal monto) {
        if (monto == null || monto.compareTo(BigDecimal.ZERO) <= 0) {
            return WalletResult.fail("El monto debe ser positivo");
        }

        Connection conn = null;
        try {
            conn = db.getConnection();
            conn.setAutoCommit(false);

            BigDecimal saldoAnterior = leerSaldoBloqueando(conn, userId);
            if (saldoAnterior == null || saldoAnterior.compareTo(monto) < 0) {
                conn.rollback();
                return WalletResult.fail("Saldo insuficiente");
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE users SET saldo = saldo - ? WHERE id = ? AND saldo >= ?")) {
                ps.setBigDecimal(1, monto);
                ps.setInt(2, userId);
                ps.setBigDecimal(3, monto);
                if (ps.executeUpdate() == 0) {
                    conn.rollback();
                    return WalletResult.fail("Saldo insuficiente");
                }
            }

            BigDecimal nuevoSaldo = saldoAnterior.subtract(monto);
            String motivo = "Retiro " + (metodo != null ? metodo : "nequi_retiro");
            insertarLedger(conn, userId, TIPO_RETIRO, monto, saldoAnterior, nuevoSaldo, motivo);

            int transId;
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO transactions (usuario_id, usuario_nombre, tipo, metodo, monto, referencia, estado) " +
                    "VALUES (?, ?, 'retiro', ?, ?, ?, 'pendiente') RETURNING id")) {
                ps.setInt(1, userId);
                ps.setString(2, username);
                ps.setString(3, metodo);
                ps.setBigDecimal(4, monto);
                ps.setString(5, referencia);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        conn.rollback();
                        return WalletResult.fail("No se pudo registrar la solicitud de retiro");
                    }
                    transId = rs.getInt(1);
                }
            }

            conn.commit();
            logger.info("💸 RETIRO SOLICITADO userId={} monto={} metodo='{}' nuevoSaldo={}",
                    userId, monto, metodo, nuevoSaldo);
            emitirEvento(Eventos.WALLET_WITHDRAWN, new Eventos.MovimientoWallet(
                    Eventos.TipoMovimiento.RETIRO, userId, monto, nuevoSaldo, motivo));
            emitirEvento(Eventos.TRANSACCION_PENDIENTE_CREADA, new Eventos.TransaccionPendiente(
                    transId, userId, username, "retiro",
                    metodo != null ? metodo : "nequi_retiro", monto, referencia));
            return WalletResult.ok(nuevoSaldo);

        } catch (SQLException e) {
            rollbackSilencioso(conn);
            logger.error("❌ Error en solicitarRetiroTransaccional userId={}: {}", userId, e.getMessage());
            return WalletResult.fail("Error interno al solicitar el retiro");
        } finally {
            cerrarConexion(conn);
        }
    }

    /**
     * C3: Aprueba o rechaza una transacción pendiente de forma 100% atómica (FOR UPDATE sobre transactions +
     * movimiento de saldo + wallet_ledger en la misma transacción SQL). Impide dobles pagos por doble clic. // REVIEW-MONEY
     */
    public ResultadoTransaccionAdmin procesarTransaccionAdmin(int transId, String action) {
        if (!"approve".equals(action) && !"reject".equals(action)) {
            throw ServicioException.solicitudInvalida("La acción debe ser 'approve' o 'reject'");
        }
        boolean aprobar = "approve".equals(action);

        Connection conn = null;
        try {
            conn = abrirConexion();
            conn.setAutoCommit(false);

            // Serializa frente a acreditarDepositoBrebAutomatico para evitar deadlocks AB-BA entre
            // transactions y breb_email_notifications.
            try (PreparedStatement lockPs = conn.prepareStatement("SELECT pg_advisory_xact_lock(813405)")) {
                lockPs.execute();
            }

            int userId;
            String usuarioNombre;
            String tipo;
            String metodo;
            BigDecimal monto;
            String referencia;
            String estadoActual;
            String externalExistente;
            Instant creadoEn;

            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT usuario_id, usuario_nombre, tipo, metodo, monto, referencia, estado, external_id, " +
                    "COALESCE(creado_en_tz, fecha AT TIME ZONE 'UTC') AS creado_ts " +
                    "FROM transactions WHERE id = ? FOR UPDATE")) {
                ps.setInt(1, transId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        conn.rollback();
                        throw ServicioException.respuestaConError("No existe");
                    }
                    userId = rs.getInt("usuario_id");
                    usuarioNombre = rs.getString("usuario_nombre");
                    tipo = rs.getString("tipo");
                    metodo = rs.getString("metodo");
                    monto = rs.getBigDecimal("monto");
                    referencia = rs.getString("referencia");
                    estadoActual = rs.getString("estado");
                    externalExistente = rs.getString("external_id");
                    Timestamp ts = rs.getTimestamp("creado_ts");
                    creadoEn = ts != null ? ts.toInstant() : Instant.now();
                }
            }

            if ("wompi".equalsIgnoreCase(metodo)) {
                conn.rollback();
                throw ServicioException.prohibido("Los pagos Wompi solo se procesan por confirmación de Wompi");
            }

            if (!"pendiente".equals(estadoActual)) {
                conn.rollback();
                throw ServicioException.respuestaConError("Esta transacción ya fue procesada (" + estadoActual + ")");
            }

            String nuevoEstado = aprobar ? "completado" : "rechazado";
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE transactions SET estado = ? WHERE id = ? AND estado = 'pendiente'")) {
                ps.setString(1, nuevoEstado);
                ps.setInt(2, transId);
                if (ps.executeUpdate() == 0) {
                    conn.rollback();
                    throw ServicioException.respuestaConError("Esta transacción ya fue procesada");
                }
            }

            BigDecimal nuevoSaldo;
            boolean movioSaldo = false;
            String motivoLedger = null;
            Eventos.TipoMovimiento tipoEvento = Eventos.TipoMovimiento.DEPOSITO;

            if (aprobar && "deposito".equals(tipo)) {
                BigDecimal saldoAnterior = leerSaldoBloqueando(conn, userId);
                if (saldoAnterior == null) {
                    conn.rollback();
                    throw ServicioException.respuestaConError("Usuario no encontrado");
                }
                if ((externalExistente == null || externalExistente.isBlank()) && !esUsuarioDeModeradorTx(conn, userId)) {
                    vincularCorreoBrebSiEsUnico(conn, transId, monto, referencia, creadoEn);
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE users SET saldo = saldo + ? WHERE id = ?")) {
                    ps.setBigDecimal(1, monto);
                    ps.setInt(2, userId);
                    if (ps.executeUpdate() == 0) {
                        conn.rollback();
                        throw ServicioException.respuestaConError("Usuario no encontrado");
                    }
                }
                nuevoSaldo = saldoAnterior.add(monto);
                motivoLedger = "Depósito aprobado por admin #" + transId;
                insertarLedger(conn, userId, TIPO_DEPOSITO, monto, saldoAnterior, nuevoSaldo, motivoLedger);
                movioSaldo = true;
            } else if (!aprobar && "retiro".equals(tipo)) {
                BigDecimal saldoAnterior = leerSaldoBloqueando(conn, userId);
                if (saldoAnterior == null) {
                    conn.rollback();
                    throw ServicioException.respuestaConError("Usuario no encontrado");
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE users SET saldo = saldo + ? WHERE id = ?")) {
                    ps.setBigDecimal(1, monto);
                    ps.setInt(2, userId);
                    if (ps.executeUpdate() == 0) {
                        conn.rollback();
                        throw ServicioException.respuestaConError("Usuario no encontrado");
                    }
                }
                nuevoSaldo = saldoAnterior.add(monto);
                motivoLedger = "Retiro rechazado, devolución #" + transId;
                insertarLedger(conn, userId, TIPO_REEMBOLSO, monto, saldoAnterior, nuevoSaldo, motivoLedger);
                tipoEvento = Eventos.TipoMovimiento.REEMBOLSO;
                movioSaldo = true;
            } else {
                nuevoSaldo = leerSaldo(conn, userId);
            }

            conn.commit();
            if (movioSaldo) {
                logger.info("💰 TRANSACCIÓN ADMIN #{} ({}) userId={} monto={} nuevoSaldo={}",
                        transId, nuevoEstado, userId, monto, nuevoSaldo);
                emitirEvento(Eventos.WALLET_DEPOSITED, new Eventos.MovimientoWallet(
                        tipoEvento, userId, monto, nuevoSaldo, motivoLedger));
            }
            emitirEvento(Eventos.TRANSACCION_PROCESADA, new Eventos.TransaccionProcesada(
                    transId, userId, usuarioNombre, tipo, metodo, monto, nuevoEstado, referencia));
            return new ResultadoTransaccionAdmin(userId, tipo, aprobar, monto, nuevoSaldo);

        } catch (ServicioException e) {
            rollbackSilencioso(conn);
            throw e;
        } catch (SQLException e) {
            rollbackSilencioso(conn);
            logger.error("❌ Error en procesarTransaccionAdmin id={}: {}", transId, e.getMessage());
            throw ServicioException.respuestaConError("Error interno al procesar la transacción");
        } finally {
            cerrarConexion(conn);
        }
    }

    /**
     * Acredita automáticamente una recarga pendiente al coincidir con un correo verificado
     * de {@code breb_email_notifications} en una única transacción SQL atómica e idempotente. // REVIEW-MONEY
     *
     * @return {@link ResultadoTransaccionAdmin} si acreditó ahora, o {@code null} si ya había sido procesada
     */
    public ResultadoTransaccionAdmin acreditarDepositoBrebAutomatico(int transId, int brebEmailId,
                                                                    String messageId, BigDecimal montoCorreo) {
        if (transId <= 0 || brebEmailId <= 0 || messageId == null || messageId.isBlank()
                || montoCorreo == null || montoCorreo.signum() <= 0) {
            return null;
        }
        String externalId = "breb:" + (messageId.length() > 240 ? messageId.substring(0, 240) : messageId);
        Connection conn = null;
        try {
            conn = abrirConexion();
            conn.setAutoCommit(false);

            try (PreparedStatement lockPs = conn.prepareStatement("SELECT pg_advisory_xact_lock(813405)")) {
                lockPs.execute();
            }

            BigDecimal montoEmailBd;
            Integer matchedTx;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT monto, matched_transaction_id FROM breb_email_notifications WHERE id = ? FOR UPDATE")) {
                ps.setInt(1, brebEmailId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        conn.rollback();
                        return null;
                    }
                    montoEmailBd = rs.getBigDecimal("monto");
                    Object mObj = rs.getObject("matched_transaction_id");
                    matchedTx = mObj instanceof Number n ? n.intValue() : null;
                }
            }
            if (matchedTx != null || montoEmailBd == null || montoEmailBd.compareTo(montoCorreo) != 0) {
                conn.rollback();
                return null;
            }

            int userId;
            String usuarioNombre;
            String tipo;
            String metodo;
            BigDecimal montoTx;
            String referencia;
            String estadoActual;
            String externalExistente;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT usuario_id, usuario_nombre, tipo, metodo, monto, referencia, estado, external_id " +
                    "FROM transactions WHERE id = ? FOR UPDATE")) {
                ps.setInt(1, transId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        conn.rollback();
                        return null;
                    }
                    userId = rs.getInt("usuario_id");
                    usuarioNombre = rs.getString("usuario_nombre");
                    tipo = rs.getString("tipo");
                    metodo = rs.getString("metodo");
                    montoTx = rs.getBigDecimal("monto");
                    referencia = rs.getString("referencia");
                    estadoActual = rs.getString("estado");
                    externalExistente = rs.getString("external_id");
                }
            }

            if (!"deposito".equalsIgnoreCase(tipo)
                    || !"pendiente".equalsIgnoreCase(estadoActual)
                    || "wompi".equalsIgnoreCase(metodo)
                    || (externalExistente != null && !externalExistente.isBlank())
                    || montoTx == null
                    || montoTx.compareTo(montoEmailBd) != 0) {
                conn.rollback();
                return null;
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id FROM transactions WHERE external_id = ?")) {
                ps.setString(1, externalId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        conn.rollback();
                        return null;
                    }
                }
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE transactions SET estado = 'completado', external_id = ? " +
                    "WHERE id = ? AND tipo = 'deposito' AND estado = 'pendiente' AND external_id IS NULL")) {
                ps.setString(1, externalId);
                ps.setInt(2, transId);
                if (ps.executeUpdate() != 1) {
                    conn.rollback();
                    return null;
                }
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE breb_email_notifications SET matched_transaction_id = ? " +
                    "WHERE id = ? AND matched_transaction_id IS NULL")) {
                ps.setInt(1, transId);
                ps.setInt(2, brebEmailId);
                if (ps.executeUpdate() != 1) {
                    conn.rollback();
                    return null;
                }
            }

            BigDecimal saldoAnterior = leerSaldoBloqueando(conn, userId);
            if (saldoAnterior == null) {
                conn.rollback();
                return null;
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE users SET saldo = saldo + ? WHERE id = ?")) {
                ps.setBigDecimal(1, montoTx);
                ps.setInt(2, userId);
                if (ps.executeUpdate() != 1) {
                    conn.rollback();
                    return null;
                }
            }

            BigDecimal nuevoSaldo = saldoAnterior.add(montoTx);
            String motivoLedger = "Depósito aprobado por admin #" + transId + " (Bre-B automático)";
            insertarLedger(conn, userId, TIPO_DEPOSITO, montoTx, saldoAnterior, nuevoSaldo, motivoLedger);

            conn.commit();
            logger.info("💰 BRE-B AUTOMÁTICO ACREDITADO txId={} emailId={} userId={} monto={} nuevoSaldo={}",
                    transId, brebEmailId, userId, montoTx, nuevoSaldo);
            emitirEvento(Eventos.WALLET_DEPOSITED, new Eventos.MovimientoWallet(
                    Eventos.TipoMovimiento.DEPOSITO, userId, montoTx, nuevoSaldo, motivoLedger));
            emitirEvento(Eventos.TRANSACCION_PROCESADA, new Eventos.TransaccionProcesada(
                    transId, userId, usuarioNombre, "deposito", metodo, montoTx, "completado", referencia));
            return new ResultadoTransaccionAdmin(userId, "deposito", true, montoTx, nuevoSaldo);
        } catch (SQLException e) {
            rollbackSilencioso(conn);
            logger.error("❌ Error SQL en acreditarDepositoBrebAutomatico txId={} emailId={}: {}",
                    transId, brebEmailId, e.getMessage());
            return null;
        } finally {
            cerrarConexion(conn);
        }
    }

    private boolean esUsuarioDeModeradorTx(Connection conn, int userId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM users u " +
                "LEFT JOIN referrals r ON r.referred_user_id = u.id " +
                "JOIN users m ON m.id = COALESCE(u.referido_por_id, r.referrer_user_id) " +
                "WHERE u.id = ? AND m.id <> u.id AND LOWER(COALESCE(m.tipo_suscripcion, '')) = 'moderador' " +
                "LIMIT 1")) {
            ps.setInt(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * Si el admin aprueba manualmente una recarga propia y ya existe exactamente un correo bancario
     * verificado sin vincular compatible en monto, ventana y titular, lo consume de inmediato para
     * impedir que el ciclo automático lo reutilice después sobre una solicitud duplicada. // REVIEW-MONEY
     */
    private void vincularCorreoBrebSiEsUnico(Connection conn, int transId, BigDecimal monto,
                                             String referencia, Instant creadoEn) throws SQLException {
        if (monto == null || monto.signum() <= 0 || referencia == null || referencia.isBlank()) {
            return;
        }
        Instant base = creadoEn != null ? creadoEn : Instant.now();
        Instant minFecha = base.minus(Duration.ofMinutes(brebVentanaAntesMinutos));
        Instant maxFecha = base.plus(Duration.ofMinutes(brebVentanaDespuesMinutos));

        Integer emailIdUnico = null;
        String msgIdUnico = null;
        int compatibles = 0;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, message_id, pagador_nombre " +
                "FROM breb_email_notifications " +
                "WHERE matched_transaction_id IS NULL " +
                "  AND monto = ? " +
                "  AND fecha_correo >= ? AND fecha_correo <= ? " +
                "ORDER BY fecha_correo ASC, id ASC " +
                "FOR UPDATE")) {
            ps.setBigDecimal(1, monto);
            ps.setTimestamp(2, Timestamp.from(minFecha));
            ps.setTimestamp(3, Timestamp.from(maxFecha));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (!RecargaBrebAutoService.coincideNombrePagador(referencia, rs.getString("pagador_nombre"))) {
                        continue;
                    }
                    compatibles++;
                    if (compatibles == 1) {
                        emailIdUnico = rs.getInt("id");
                        msgIdUnico = rs.getString("message_id");
                    } else {
                        return;
                    }
                }
            }
        }
        if (compatibles != 1 || emailIdUnico == null || msgIdUnico == null || msgIdUnico.isBlank()) {
            return;
        }

        String msgRecortado = msgIdUnico.length() > 235 ? msgIdUnico.substring(0, 235) : msgIdUnico;
        String extAuto = "breb:" + (msgIdUnico.length() > 240 ? msgIdUnico.substring(0, 240) : msgIdUnico);
        String extManual = "manual-breb:" + msgRecortado;
        try (PreparedStatement psDup = conn.prepareStatement(
                "SELECT id FROM transactions WHERE external_id IN (?, ?) AND id <> ? LIMIT 1")) {
            psDup.setString(1, extAuto);
            psDup.setString(2, extManual);
            psDup.setInt(3, transId);
            try (ResultSet rs = psDup.executeQuery()) {
                if (rs.next()) {
                    return;
                }
            }
        }

        try (PreparedStatement psEmail = conn.prepareStatement(
                "UPDATE breb_email_notifications SET matched_transaction_id = ? " +
                "WHERE id = ? AND matched_transaction_id IS NULL")) {
            psEmail.setInt(1, transId);
            psEmail.setInt(2, emailIdUnico);
            if (psEmail.executeUpdate() != 1) {
                return;
            }
        }

        try (PreparedStatement psTx = conn.prepareStatement(
                "UPDATE transactions SET external_id = ? WHERE id = ? AND external_id IS NULL")) {
            psTx.setString(1, extManual);
            psTx.setInt(2, transId);
            psTx.executeUpdate();
        }
        logger.info("🔗 Aprobación manual txId={} consumió correo Bre-B #{} ({})", transId, emailIdUnico, msgRecortado);
    }

    /**
     * C4: Acredita un pago de Wompi y marca su transacción como {@code completado} en UNA sola transacción SQL.
     * Si la transacción ya fue completada por un webhook previo, retorna {@code null} sin duplicar ni fallar. // REVIEW-MONEY
     */
    public WalletResult acreditarDepositoWompi(String reference, long pagadoCentavos,
                                               java.util.function.Function<BigDecimal, Long> calculadorCentavos) {
        return acreditarDepositoWompi(reference, null, pagadoCentavos, calculadorCentavos);
    }

    public WalletResult acreditarDepositoWompi(String reference, String wompiTransactionId, long pagadoCentavos,
                                               java.util.function.Function<BigDecimal, Long> calculadorCentavos) {
        Connection conn = null;
        try {
            conn = db.getConnection();
            conn.setAutoCommit(false);

            int transaccionId;
            int userId;
            String usuarioNombre;
            BigDecimal monto;
            String estado;
            String externalIdExistente;

            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, usuario_id, usuario_nombre, monto, estado, external_id FROM transactions " +
                    "WHERE referencia = ? AND tipo = 'deposito' AND metodo = 'wompi' FOR UPDATE")) {
                ps.setString(1, reference);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        conn.rollback();
                        return null;
                    }
                    transaccionId = rs.getInt("id");
                    userId = rs.getInt("usuario_id");
                    usuarioNombre = rs.getString("usuario_nombre");
                    monto = rs.getBigDecimal("monto");
                    estado = rs.getString("estado");
                    externalIdExistente = rs.getString("external_id");

                    if (rs.next()) {
                        conn.rollback();
                        logger.error("⛔ Hay varias transacciones Wompi con la referencia '{}'", reference);
                        throw ServicioException.solicitudInvalida(
                                "La referencia Wompi no identifica una sola transacción");
                    }
                }
            }

            if (!"pendiente".equals(estado)) {
                conn.rollback();
                if (wompiTransactionId != null && externalIdExistente != null
                        && !wompiTransactionId.equals(externalIdExistente)) {
                    logger.error("⛔ Intento de asociar wompiId={} a ref={} ya completada con external_id={}",
                            wompiTransactionId, reference, externalIdExistente);
                    throw ServicioException.solicitudInvalida("La referencia ya fue acreditada con otra transacción");
                }
                return null; // Idempotente: ya fue acreditada antes
            }

            // S7: Verificar que este transaction.id de Wompi no haya sido usado en ninguna otra referencia
            if (wompiTransactionId != null && !wompiTransactionId.isBlank()) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT referencia FROM transactions WHERE external_id = ? AND id <> ?")) {
                    ps.setString(1, wompiTransactionId);
                    ps.setInt(2, transaccionId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            String otraRef = rs.getString("referencia");
                            conn.rollback();
                            logger.warn("⛔ Reutilización de transaction.id Wompi '{}' detectada (ya usado en ref '{}', intentado en '{}')",
                                    wompiTransactionId, otraRef, reference);
                            throw ServicioException.solicitudInvalida("El identificador de pago Wompi ya fue utilizado");
                        }
                    }
                }
            }

            long esperadoCentavos = calculadorCentavos.apply(monto);
            if (pagadoCentavos != esperadoCentavos) {
                conn.rollback();
                logger.warn("⚠️ Webhook Wompi rechazado ref {}: monto en centavos recibido ({}) != esperado ({})",
                        reference, pagadoCentavos, esperadoCentavos);
                throw ServicioException.solicitudInvalida("El monto pagado no coincide con la transacción registrada");
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE transactions SET estado = 'completado', external_id = ? " +
                    "WHERE id = ? AND tipo = 'deposito' AND metodo = 'wompi' AND estado = 'pendiente'")) {
                if (wompiTransactionId != null && !wompiTransactionId.isBlank()) {
                    ps.setString(1, wompiTransactionId);
                } else {
                    ps.setNull(1, Types.VARCHAR);
                }
                ps.setInt(2, transaccionId);
                if (ps.executeUpdate() == 0) {
                    conn.rollback();
                    return null;
                }
            }

            BigDecimal saldoAnterior = leerSaldoBloqueando(conn, userId);
            if (saldoAnterior == null) {
                conn.rollback();
                throw ServicioException.interno("Usuario de transacción Wompi no encontrado", null);
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE users SET saldo = saldo + ? WHERE id = ?")) {
                ps.setBigDecimal(1, monto);
                ps.setInt(2, userId);
                if (ps.executeUpdate() == 0) {
                    conn.rollback();
                    throw ServicioException.interno("No se pudo acreditar el saldo Wompi", null);
                }
            }

            BigDecimal nuevoSaldo = saldoAnterior.add(monto);
            String motivo = (wompiTransactionId != null && !wompiTransactionId.isBlank())
                    ? "Pago Wompi ref:" + reference + " id:" + wompiTransactionId
                    : "Pago Wompi ref:" + reference;
            insertarLedger(conn, userId, TIPO_DEPOSITO, monto, saldoAnterior, nuevoSaldo, motivo);

            conn.commit();
            logger.info("💰 WOMPI ACREDITADO userId={} monto={} ref='{}' nuevoSaldo={}",
                    userId, monto, reference, nuevoSaldo);
            emitirEvento(Eventos.WALLET_DEPOSITED, new Eventos.MovimientoWallet(
                    Eventos.TipoMovimiento.DEPOSITO, userId, monto, nuevoSaldo, motivo));
            emitirEvento(Eventos.TRANSACCION_PROCESADA, new Eventos.TransaccionProcesada(
                    transaccionId, userId, usuarioNombre, "deposito", "wompi", monto, "completado", reference));
            return WalletResult.ok(nuevoSaldo);

        } catch (ServicioException e) {
            rollbackSilencioso(conn);
            throw e;
        } catch (SQLException e) {
            rollbackSilencioso(conn);
            logger.error("❌ Error SQL en acreditarDepositoWompi ref={}: {}", reference, e.getMessage());
            throw ServicioException.interno("Error de base de datos al procesar pago Wompi", e);
        } finally {
            cerrarConexion(conn);
        }
    }

    /** Vincula el ID del pago PENDING a su referencia local sin acreditar dinero todavía. */
    public int vincularDepositoWompi(String reference, String wompiTransactionId, long pagadoCentavos,
                                     java.util.function.Function<BigDecimal, Long> calculadorCentavos) {
        if (wompiTransactionId == null || wompiTransactionId.isBlank()) {
            throw ServicioException.solicitudInvalida("Falta el identificador de la transacción Wompi");
        }
        Connection conn = null;
        try {
            conn = db.getConnection();
            conn.setAutoCommit(false);
            int transaccionId;
            int userId;
            BigDecimal monto;
            String estado;
            String externalId;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, usuario_id, monto, estado, external_id FROM transactions " +
                            "WHERE referencia = ? AND tipo = 'deposito' AND metodo = 'wompi' FOR UPDATE")) {
                ps.setString(1, reference);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        conn.rollback();
                        return 0;
                    }
                    transaccionId = rs.getInt("id");
                    userId = rs.getInt("usuario_id");
                    monto = rs.getBigDecimal("monto");
                    estado = rs.getString("estado");
                    externalId = rs.getString("external_id");
                    if (rs.next()) {
                        conn.rollback();
                        throw ServicioException.solicitudInvalida("La referencia Wompi no identifica una sola transacción");
                    }
                }
            }
            if (!"pendiente".equals(estado)) {
                conn.rollback();
                return 0;
            }
            if (pagadoCentavos != calculadorCentavos.apply(monto)) {
                conn.rollback();
                throw ServicioException.solicitudInvalida("El monto pagado no coincide con la transacción registrada");
            }
            if (externalId != null && !wompiTransactionId.equals(externalId)) {
                conn.rollback();
                throw ServicioException.solicitudInvalida("La referencia ya está asociada a otro pago Wompi");
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id FROM transactions WHERE external_id = ? AND id <> ?")) {
                ps.setString(1, wompiTransactionId);
                ps.setInt(2, transaccionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        conn.rollback();
                        throw ServicioException.solicitudInvalida("El identificador de pago Wompi ya fue utilizado");
                    }
                }
            }
            if (externalId == null) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE transactions SET external_id = ? WHERE id = ? AND estado = 'pendiente' AND external_id IS NULL")) {
                    ps.setString(1, wompiTransactionId);
                    ps.setInt(2, transaccionId);
                    if (ps.executeUpdate() != 1) {
                        conn.rollback();
                        return 0;
                    }
                }
            }
            conn.commit();
            return userId;
        } catch (ServicioException e) {
            rollbackSilencioso(conn);
            throw e;
        } catch (SQLException e) {
            rollbackSilencioso(conn);
            logger.error("❌ Error al vincular pago Wompi ref={}: {}", reference, e.getMessage());
            throw ServicioException.interno("No se pudo actualizar el estado del pago Wompi", e);
        } finally {
            cerrarConexion(conn);
        }
    }

    /** Marca un pago Wompi fallido sin tocar el saldo; solo una transición pendiente puede actualizarse. */
    public int rechazarDepositoWompi(String reference, String wompiTransactionId) {
        Connection conn = null;
        try {
            conn = db.getConnection();
            conn.setAutoCommit(false);
            int transaccionId;
            int userId;
            String usuarioNombre;
            BigDecimal monto;
            String estado;
            String externalId;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, usuario_id, usuario_nombre, monto, estado, external_id FROM transactions " +
                            "WHERE referencia = ? AND tipo = 'deposito' AND metodo = 'wompi' FOR UPDATE")) {
                ps.setString(1, reference);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        conn.rollback();
                        return 0;
                    }
                    transaccionId = rs.getInt("id");
                    userId = rs.getInt("usuario_id");
                    usuarioNombre = rs.getString("usuario_nombre");
                    monto = rs.getBigDecimal("monto");
                    estado = rs.getString("estado");
                    externalId = rs.getString("external_id");
                    if (rs.next()) {
                        conn.rollback();
                        throw ServicioException.solicitudInvalida("La referencia Wompi no identifica una sola transacción");
                    }
                }
            }
            if (!"pendiente".equals(estado)) {
                conn.rollback();
                return 0;
            }
            if (wompiTransactionId != null && !wompiTransactionId.isBlank()) {
                if (externalId != null && !wompiTransactionId.equals(externalId)) {
                    conn.rollback();
                    throw ServicioException.solicitudInvalida("La referencia ya está asociada a otro pago Wompi");
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT referencia FROM transactions WHERE external_id = ? AND id <> ?")) {
                    ps.setString(1, wompiTransactionId);
                    ps.setInt(2, transaccionId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            conn.rollback();
                            throw ServicioException.solicitudInvalida("El identificador de pago Wompi ya fue utilizado");
                        }
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE transactions SET estado = 'rechazado', external_id = ? " +
                            "WHERE id = ? AND estado = 'pendiente'")) {
                if (wompiTransactionId == null || wompiTransactionId.isBlank()) ps.setNull(1, Types.VARCHAR);
                else ps.setString(1, wompiTransactionId);
                ps.setInt(2, transaccionId);
                if (ps.executeUpdate() != 1) {
                    conn.rollback();
                    return 0;
                }
            }
            conn.commit();
            emitirEvento(Eventos.TRANSACCION_PROCESADA, new Eventos.TransaccionProcesada(
                    transaccionId, userId, usuarioNombre, "deposito", "wompi", monto, "rechazado", reference));
            return userId;
        } catch (ServicioException e) {
            rollbackSilencioso(conn);
            throw e;
        } catch (SQLException e) {
            rollbackSilencioso(conn);
            logger.error("❌ Error al rechazar pago Wompi ref={}: {}", reference, e.getMessage());
            throw ServicioException.interno("No se pudo actualizar el estado del pago Wompi", e);
        } finally {
            cerrarConexion(conn);
        }
    }

    // ═══════════════════════════════════════════
    // LIQUIDAR (resultado de partida)
    // ═══════════════════════════════════════════

    /** Resultado puro del cálculo de reparto de comisión de referido. */
    public record RepartoReferido(BigDecimal montoReferidor, BigDecimal montoDevueltoReferido,
                                  BigDecimal porcentajeAplicado) {}

    /** Movimiento individual generado por la comisión de referidos en una liquidación. */
    public record CambioSaldoReferido(int userId, BigDecimal monto, BigDecimal nuevoSaldo, String motivo) {}

    /**
     * Resultado de la liquidación de una partida. Incluye desglose de comisiones y reparto de referidos.
     */
    public static class LiquidacionResult {
        public final boolean success;
        public final BigDecimal premio;
        public final BigDecimal comisionTotal;
        public final BigDecimal comSorteos;
        public final BigDecimal comMisiones;
        public final BigDecimal comLogros;
        public final BigDecimal comLeaderboard;
        public final BigDecimal comDevolucion;
        public final BigDecimal comReferidos;
        public final BigDecimal comGanancia;
        public final BigDecimal utilidadPorJugador;
        public final BigDecimal nuevoSaldoGanador;
        /** Desglose completo de la comisión (D4). Null si la liquidación falló. */
        public final ComisionService.Desglose desglose;
        /** Acreditaciones realizadas al referidor, referido (si hubo devolución) y/o admin sin referidor. */
        public final List<CambioSaldoReferido> pagosReferidos;
        public final String error;

        private LiquidacionResult(boolean success, BigDecimal premio, BigDecimal comisionTotal,
                                  BigDecimal comSorteos, BigDecimal comMisiones, BigDecimal comLogros,
                                  BigDecimal comLeaderboard, BigDecimal comDevolucion, BigDecimal comReferidos,
                                  BigDecimal comGanancia, BigDecimal utilidadPorJugador,
                                  BigDecimal nuevoSaldoGanador, ComisionService.Desglose desglose,
                                  List<CambioSaldoReferido> pagosReferidos, String error) {
            this.success = success;
            this.premio = premio;
            this.comisionTotal = comisionTotal;
            this.comSorteos = comSorteos;
            this.comMisiones = comMisiones;
            this.comLogros = comLogros;
            this.comLeaderboard = comLeaderboard;
            this.comDevolucion = comDevolucion;
            this.comReferidos = comReferidos;
            this.comGanancia = comGanancia;
            this.utilidadPorJugador = utilidadPorJugador;
            this.nuevoSaldoGanador = nuevoSaldoGanador;
            this.desglose = desglose;
            this.pagosReferidos = pagosReferidos != null ? List.copyOf(pagosReferidos) : List.of();
            this.error = error;
        }

        public static LiquidacionResult fail(String error) {
            return new LiquidacionResult(false, null, null, null, null, null, null, null, null, null, null, null, null, List.of(), error);
        }
    }

    /**
     * Calcula de forma pura cómo se divide la comisión de referido de un jugador entre el referidor
     * y la devolución al jugador referido según el porcentaje compartido (0 a 100%, opcional). // REVIEW-MONEY
     */
    public static RepartoReferido calcularRepartoReferido(BigDecimal montoBase, BigDecimal porcentajeCompartido) {
        if (montoBase == null || montoBase.compareTo(BigDecimal.ZERO) <= 0) {
            BigDecimal cero = BigDecimal.ZERO.setScale(2, RoundingMode.FLOOR);
            return new RepartoReferido(cero, cero, cero);
        }
        BigDecimal base = montoBase.setScale(2, RoundingMode.FLOOR);
        BigDecimal pct = porcentajeCompartido == null ? BigDecimal.ZERO : porcentajeCompartido;
        if (pct.compareTo(BigDecimal.ZERO) < 0) pct = BigDecimal.ZERO;
        if (pct.compareTo(BigDecimal.valueOf(100)) > 0) pct = BigDecimal.valueOf(100);
        pct = pct.setScale(2, RoundingMode.HALF_UP);

        BigDecimal montoDevuelto = base.multiply(pct).divide(BigDecimal.valueOf(100), 2, RoundingMode.FLOOR);
        if (montoDevuelto.compareTo(base) > 0) montoDevuelto = base;
        BigDecimal montoReferidor = base.subtract(montoDevuelto).setScale(2, RoundingMode.HALF_UP);
        return new RepartoReferido(montoReferidor, montoDevuelto, pct);
    }

    private record ModeradorUsuario(int id, String username) {}

    private ModeradorUsuario buscarModeradorDeUsuario(Connection conn, int userId) throws SQLException {
        if (userId <= 0) return null;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT m.id, m.username " +
                "FROM users u " +
                "LEFT JOIN referrals r ON r.referred_user_id = u.id " +
                "JOIN users m ON m.id = COALESCE(u.referido_por_id, r.referrer_user_id) " +
                "WHERE u.id = ? AND m.id <> u.id AND LOWER(COALESCE(m.tipo_suscripcion, '')) = 'moderador' " +
                "LIMIT 1")) {
            ps.setInt(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new ModeradorUsuario(rs.getInt("id"), rs.getString("username"));
                }
            }
        }
        return null;
    }

    /**
     * Liquida el resultado de una partida: paga al ganador, distribuye comisiones,
     * actualiza estadísticas y admin_wallet. Todo en una sola transacción SQL atómica.
     *
     * @param idGanador   ID del jugador ganador
     * @param idPerdedor  ID del jugador perdedor
     * @param monto       Monto original del torneo (lo que cada jugador puso)
     * @param matchDbId   ID de la partida en la BD
     * @param razonComision  "comision_match" o "comision_disputa"
     * @return LiquidacionResult con desglose completo
     */
    // REVIEW-MONEY
    public LiquidacionResult liquidar(int idGanador, int idPerdedor, BigDecimal monto,
                                       int matchDbId, String razonComision) {
        return liquidar(idGanador, idPerdedor, monto, matchDbId, razonComision, null, null, null);
    }

    /**
     * C2: Liquida el resultado de una partida de forma idempotente: si se indica {@code estadoEsperadoMatch}
     * ('en_curso' para API, 'disputa' para resolución de admin), cambia {@code matches.estado = 'finalizada'}
     * con {@code WHERE id = ? AND estado = ?} DENTRO de la misma transacción SQL antes de pagar.
     * Si la partida ya había sido liquidada antes, hace rollback inmediato evitando cualquier doble pago. // REVIEW-MONEY
     */
    public LiquidacionResult liquidar(int idGanador, int idPerdedor, BigDecimal monto,
                                       int matchDbId, String razonComision,
                                       String estadoEsperadoMatch, String ganadorNombre, String culpableNombre) {
        if (monto == null || monto.compareTo(BigDecimal.ZERO) <= 0) {
            return LiquidacionResult.fail("Monto inválido");
        }

        Connection conn = null;
        try {
            conn = db.getConnection();
            conn.setAutoCommit(false);

            // 0. Guarda atómica de idempotencia sobre la fila de matches (C2)
            if (matchDbId > 0 && estadoEsperadoMatch != null) {
                // V28: si la partida sale de una disputa, queda marcada (y con su culpable) para poder invertirla luego
                boolean vieneDeDisputa = "disputa".equals(estadoEsperadoMatch);
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE matches SET estado = 'finalizada', ganador = COALESCE(?, ganador), " +
                        "resuelta_por_disputa = (resuelta_por_disputa OR ?), " +
                        "culpable = CASE WHEN ? THEN ? ELSE culpable END " +
                        "WHERE id = ? AND estado = ?")) {
                    ps.setString(1, ganadorNombre);
                    ps.setBoolean(2, vieneDeDisputa);
                    ps.setBoolean(3, vieneDeDisputa);
                    ps.setString(4, culpableNombre == null || culpableNombre.isBlank() ? "nadie" : culpableNombre);
                    ps.setInt(5, matchDbId);
                    ps.setString(6, estadoEsperadoMatch);
                    int updated = ps.executeUpdate();
                    if (updated == 0) {
                        conn.rollback();
                        return LiquidacionResult.fail("La partida #" + matchDbId + " ya fue procesada o no está en estado '" + estadoEsperadoMatch + "'");
                    }
                }
            }

            // --- Cálculo de comisiones: única fuente de verdad en ComisionService (D4) ---
            ComisionService.Desglose desglose = comisiones.calcular(monto);
            BigDecimal premio = desglose.getPremio();
            BigDecimal comisionReal = desglose.getComisionTotal();

            BigDecimal comSorteos     = desglose.getMonto(Categoria.SORTEOS);
            BigDecimal comMisiones    = desglose.getMonto(Categoria.MISIONES);
            BigDecimal comLogros      = desglose.getMonto(Categoria.LOGROS);
            BigDecimal comLeaderboard = desglose.getMonto(Categoria.LEADERBOARD);
            BigDecimal comDevolucion  = desglose.getMonto(Categoria.DEVOLUCION);
            BigDecimal comReferidos   = desglose.getMonto(Categoria.REFERIDOS);
            BigDecimal comGanancia    = desglose.getMonto(Categoria.GANANCIA);
            BigDecimal utilidadPorJugador = desglose.utilidadPorJugador();

            String detalle = "Match #" + matchDbId;

            // D3 / M3: leer y bloquear saldo del ganador ANTES del pago
            BigDecimal saldoAnteriorGanador = leerSaldoBloqueando(conn, idGanador);
            if (saldoAnteriorGanador == null) {
                conn.rollback();
                return LiquidacionResult.fail("Ganador no encontrado");
            }

            // 1. Pagar al ganador
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE users SET saldo = saldo + ?, total_ganado = total_ganado + ? WHERE id = ?")) {
                ps.setBigDecimal(1, premio);
                ps.setBigDecimal(2, premio);
                ps.setInt(3, idGanador);
                ps.executeUpdate();
            }

            // 2. Estadísticas de ganancia generada para ambos jugadores
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE users SET ganancia_generada = ganancia_generada + ?, " +
                    "gen_sorteos = gen_sorteos + ?, gen_misiones = gen_misiones + ?, " +
                    "gen_logros = gen_logros + ?, gen_leaderboard = gen_leaderboard + ?, " +
                    "gen_devolucion = gen_devolucion + ?, gen_referidos = gen_referidos + ? " +
                    "WHERE id IN (?, ?)")) {
                ps.setBigDecimal(1, utilidadPorJugador);
                ps.setBigDecimal(2, desglose.porJugador(Categoria.SORTEOS));
                ps.setBigDecimal(3, desglose.porJugador(Categoria.MISIONES));
                ps.setBigDecimal(4, desglose.porJugador(Categoria.LOGROS));
                ps.setBigDecimal(5, desglose.porJugador(Categoria.LEADERBOARD));
                ps.setBigDecimal(6, desglose.porJugador(Categoria.DEVOLUCION));
                ps.setBigDecimal(7, desglose.porJugador(Categoria.REFERIDOS));
                ps.setInt(8, idGanador);
                ps.setInt(9, idPerdedor);
                ps.executeUpdate();
            }

            if (comSorteos.compareTo(BigDecimal.ZERO) > 0) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE raffle_pool SET monto = monto + ?, actualizado_en = CURRENT_TIMESTAMP WHERE id = 1")) {
                    ps.setBigDecimal(1, comSorteos);
                    if (ps.executeUpdate() != 1) throw new SQLException("No existe el saldo del pozo de sorteos");
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO raffle_pool_movements (tipo, variacion, referencia) VALUES ('acumulacion', ?, ?)")) {
                    ps.setBigDecimal(1, comSorteos);
                    ps.setString(2, detalle);
                    ps.executeUpdate();
                }
            }

            // 3. Estadísticas de victoria/derrota (normales o por disputa dentro de la misma transacción)
            boolean esDisputa = "disputa".equals(estadoEsperadoMatch) || "comision_disputa".equals(razonComision);
            String colVictoria = esDisputa ? "victorias_disputa" : "victorias_normales";
            String colDerrota = esDisputa ? "derrotas_disputa" : "derrotas_normales";

            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE users SET total_victorias = total_victorias + 1, " +
                    colVictoria + " = " + colVictoria + " + 1, total_partidas = total_partidas + 1, " +
                    "victorias_dia = victorias_dia + 1, victorias_semana = victorias_semana + 1, " +
                    "victorias_mes = victorias_mes + 1, victorias_ano = victorias_ano + 1 WHERE id = ?")) {
                ps.setInt(1, idGanador);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE users SET total_derrotas = total_derrotas + 1, " +
                    colDerrota + " = " + colDerrota + " + 1, total_partidas = total_partidas + 1 WHERE id = ?")) {
                ps.setInt(1, idPerdedor);
                ps.executeUpdate();
            }

            if (esDisputa && culpableNombre != null && !"nadie".equals(culpableNombre)) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE users SET faltas = faltas + 1 WHERE username = ?")) {
                    ps.setString(1, culpableNombre);
                    ps.executeUpdate();
                }
            }

            // 4. Registrar comisiones en admin_wallet y moderator_wallet según pertenencia de cada jugador // REVIEW-MONEY
            ModeradorUsuario modGanador = buscarModeradorDeUsuario(conn, idGanador);
            ModeradorUsuario modPerdedor = buscarModeradorDeUsuario(conn, idPerdedor);

            BigDecimal gananciaAdminEfectiva = BigDecimal.ZERO;
            BigDecimal mitadGanancia = desglose.porJugador(Categoria.GANANCIA);
            BigDecimal segundaMitadGanancia = comGanancia.subtract(mitadGanancia);

            if (modGanador != null && mitadGanancia.compareTo(BigDecimal.ZERO) > 0) {
                String detalleMod = detalle + " · @" + modGanador.username();
                insertarComisionModerador(conn, modGanador.id(), matchDbId, idGanador,
                        Categoria.GANANCIA.getClave(), mitadGanancia, razonComision, detalleMod);
                insertarLedger(conn, 0, TIPO_COMISION, mitadGanancia, BigDecimal.ZERO, BigDecimal.ZERO,
                        detalle + " ganancia_moderador @" + modGanador.username());
            } else {
                gananciaAdminEfectiva = gananciaAdminEfectiva.add(mitadGanancia);
            }

            if (modPerdedor != null && segundaMitadGanancia.compareTo(BigDecimal.ZERO) > 0) {
                String detalleMod = detalle + " · @" + modPerdedor.username();
                insertarComisionModerador(conn, modPerdedor.id(), matchDbId, idPerdedor,
                        Categoria.GANANCIA.getClave(), segundaMitadGanancia, razonComision, detalleMod);
                insertarLedger(conn, 0, TIPO_COMISION, segundaMitadGanancia, BigDecimal.ZERO, BigDecimal.ZERO,
                        detalle + " ganancia_moderador @" + modPerdedor.username());
            } else {
                gananciaAdminEfectiva = gananciaAdminEfectiva.add(segundaMitadGanancia);
            }

            for (Map.Entry<Categoria, BigDecimal> entrada : desglose.getMontos().entrySet()) {
                if (entrada.getKey() == Categoria.GANANCIA) {
                    if (gananciaAdminEfectiva.compareTo(BigDecimal.ZERO) > 0) {
                        insertarComisionAdmin(conn, gananciaAdminEfectiva, razonComision, detalle,
                                Categoria.GANANCIA.getClave());
                    }
                } else {
                    insertarComisionAdmin(conn, entrada.getValue(), razonComision, detalle, entrada.getKey().getClave());
                }
            }

            // 5. Repartir comisión de leaderboard en los 4 pozos
            BigDecimal parteLeaderboard = comLeaderboard.divide(BigDecimal.valueOf(4), 2, RoundingMode.HALF_UP);
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE leaderboard_pools SET dia = dia + ?, semana = semana + ?, " +
                    "mes = mes + ?, ano = ano + ? WHERE id = 1")) {
                ps.setBigDecimal(1, parteLeaderboard);
                ps.setBigDecimal(2, parteLeaderboard);
                ps.setBigDecimal(3, parteLeaderboard);
                ps.setBigDecimal(4, parteLeaderboard);
                ps.executeUpdate();
            }

            // 6. Calcular saldo final exacto del ganador
            BigDecimal nuevoSaldoGanador = saldoAnteriorGanador.add(premio);

            // D3: registrar en ledger — premio del ganador
            insertarLedger(conn, idGanador, TIPO_LIQUIDACION, premio,
                    saldoAnteriorGanador, nuevoSaldoGanador, detalle);

            // D3: registrar en ledger — cada categoría de comisión (user_id=0 = sistema/admin)
            for (Map.Entry<Categoria, BigDecimal> entrada : desglose.getMontos().entrySet()) {
                BigDecimal montoCategoria = entrada.getKey() == Categoria.GANANCIA
                        ? gananciaAdminEfectiva
                        : entrada.getValue();
                if (montoCategoria.compareTo(BigDecimal.ZERO) > 0) {
                    insertarLedger(conn, 0, TIPO_COMISION, montoCategoria,
                            BigDecimal.ZERO, BigDecimal.ZERO,
                            detalle + " " + entrada.getKey().getClave());
                }
            }

            // 7. Distribuir la categoría REFERIDOS: al referidor/referido o a la cuenta admin si no fue referido // REVIEW-MONEY
            List<CambioSaldoReferido> pagosReferidos = distribuirComisionReferidos(
                    conn, matchDbId, idGanador, idPerdedor, desglose.porJugador(Categoria.REFERIDOS), detalle);
            nuevoSaldoGanador = leerSaldo(conn, idGanador);

            conn.commit();
            logger.info("🏆 LIQUIDACIÓN match#{} ganador={} premio={} comisión={} nuevoSaldo={}",
                    matchDbId, idGanador, premio, comisionReal, nuevoSaldoGanador);

            for (CambioSaldoReferido pago : pagosReferidos) {
                emitirEvento(Eventos.WALLET_AWARDED, new Eventos.MovimientoWallet(
                        Eventos.TipoMovimiento.PREMIO, pago.userId(), pago.monto(), pago.nuevoSaldo(), pago.motivo()));
            }

            return new LiquidacionResult(true, premio, comisionReal,
                    comSorteos, comMisiones, comLogros, comLeaderboard,
                    comDevolucion, comReferidos, comGanancia, utilidadPorJugador,
                    nuevoSaldoGanador, desglose, pagosReferidos, null);

        } catch (SQLException e) {
            rollbackSilencioso(conn);
            logger.error("❌ Error en liquidar match#{}: {}", matchDbId, e.getMessage());
            return LiquidacionResult.fail("Error interno al liquidar partida");
        } finally {
            cerrarConexion(conn);
        }
    }

    /** Resultado de invertir el ganador de una disputa ya liquidada. // REVIEW-MONEY */
    public static class InversionDisputaResult {
        public final boolean success;
        public final int matchId;
        public final int idAnteriorGanador;
        public final String anteriorGanadorNombre;
        public final int idNuevoGanador;
        public final String nuevoGanadorNombre;
        public final String culpableFinal;
        public final BigDecimal premio;
        public final BigDecimal nuevoSaldoAnteriorGanador;
        public final BigDecimal nuevoSaldoNuevoGanador;
        public final int vecesInvertida;
        public final String error;

        private InversionDisputaResult(boolean success, int matchId, int idAnteriorGanador,
                                       String anteriorGanadorNombre, int idNuevoGanador,
                                       String nuevoGanadorNombre, String culpableFinal,
                                       BigDecimal premio, BigDecimal nuevoSaldoAnteriorGanador,
                                       BigDecimal nuevoSaldoNuevoGanador, int vecesInvertida, String error) {
            this.success = success;
            this.matchId = matchId;
            this.idAnteriorGanador = idAnteriorGanador;
            this.anteriorGanadorNombre = anteriorGanadorNombre;
            this.idNuevoGanador = idNuevoGanador;
            this.nuevoGanadorNombre = nuevoGanadorNombre;
            this.culpableFinal = culpableFinal;
            this.premio = premio;
            this.nuevoSaldoAnteriorGanador = nuevoSaldoAnteriorGanador;
            this.nuevoSaldoNuevoGanador = nuevoSaldoNuevoGanador;
            this.vecesInvertida = vecesInvertida;
            this.error = error;
        }

        public static InversionDisputaResult fail(String error) {
            return new InversionDisputaResult(false, 0, 0, null, 0, null, null, null, null, null, 0, error);
        }
    }

    /**
     * Invierte de forma atómica el resultado de una partida resuelta por disputa:
     * transfiere únicamente el premio entre el ganador anterior y el nuevo ganador e invierte
     * las estadísticas de disputa (y faltas si se indica un nuevo culpable).
     * NO altera comisiones calculadas, admin_wallet, moderator_wallet, referidos, pozos ni tickets. // REVIEW-MONEY
     */
    public InversionDisputaResult invertirResultadoDisputa(int matchDbId, String nuevoGanadorEsperado,
                                                           String nuevoCulpableOpcional) {
        if (matchDbId <= 0) {
            return InversionDisputaResult.fail("ID de partida inválido");
        }

        Connection conn = null;
        try {
            conn = db.getConnection();
            conn.setAutoCommit(false);

            String j1;
            String j2;
            BigDecimal montoPartida;
            String anteriorGanadorNombre;
            String estadoMatch;
            boolean resueltaPorDisputa;
            String culpableAnterior;
            int vecesInvertidaAntes;
            Timestamp fechaMatch;

            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, jugador1, jugador2, monto, ganador, estado, resuelta_por_disputa, culpable, " +
                    "COALESCE(veces_invertida, 0) AS veces_invertida, fecha " +
                    "FROM matches WHERE id = ? FOR UPDATE")) {
                ps.setInt(1, matchDbId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        conn.rollback();
                        return InversionDisputaResult.fail("No existe la partida #" + matchDbId);
                    }
                    j1 = rs.getString("jugador1");
                    j2 = rs.getString("jugador2");
                    montoPartida = rs.getBigDecimal("monto");
                    anteriorGanadorNombre = rs.getString("ganador");
                    estadoMatch = rs.getString("estado");
                    resueltaPorDisputa = rs.getBoolean("resuelta_por_disputa");
                    culpableAnterior = rs.getString("culpable");
                    vecesInvertidaAntes = rs.getInt("veces_invertida");
                    fechaMatch = rs.getTimestamp("fecha");
                }
            }

            if (!"finalizada".equalsIgnoreCase(estadoMatch)) {
                conn.rollback();
                return InversionDisputaResult.fail("Solo se pueden invertir disputas ya finalizadas (estado actual: " + estadoMatch + ")");
            }

            if (!resueltaPorDisputa) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT 1 FROM admin_wallet WHERE razon = 'comision_disputa' AND detalle = ? LIMIT 1")) {
                    ps.setString(1, "Match #" + matchDbId);
                    try (ResultSet rs = ps.executeQuery()) {
                        resueltaPorDisputa = rs.next();
                    }
                }
            }
            if (!resueltaPorDisputa) {
                conn.rollback();
                return InversionDisputaResult.fail("Solo se puede invertir el resultado de partidas resueltas por disputa");
            }

            if (j1 == null || j2 == null || anteriorGanadorNombre == null
                    || (!anteriorGanadorNombre.equals(j1) && !anteriorGanadorNombre.equals(j2))) {
                conn.rollback();
                return InversionDisputaResult.fail("La partida #" + matchDbId + " no tiene un ganador invertible");
            }

            String nuevoGanadorNombre = anteriorGanadorNombre.equals(j1) ? j2 : j1;
            if (nuevoGanadorEsperado != null && !nuevoGanadorEsperado.isBlank()
                    && !nuevoGanadorEsperado.trim().equals(nuevoGanadorNombre)) {
                conn.rollback();
                return InversionDisputaResult.fail(
                        "El resultado de esta disputa ya fue cambiado (ganador actual: " + anteriorGanadorNombre + ")");
            }

            boolean culpableProvisto = nuevoCulpableOpcional != null && !nuevoCulpableOpcional.isBlank();
            String culpableFinal;
            if (!culpableProvisto) {
                culpableFinal = (culpableAnterior == null || culpableAnterior.isBlank()) ? "nadie" : culpableAnterior.trim();
            } else {
                String candidato = nuevoCulpableOpcional.trim();
                if ("nadie".equalsIgnoreCase(candidato)) {
                    culpableFinal = "nadie";
                } else if (candidato.equals(j1) || candidato.equals(j2)) {
                    culpableFinal = candidato;
                } else {
                    conn.rollback();
                    return InversionDisputaResult.fail("El culpable debe ser uno de los dos jugadores o 'nadie'");
                }
            }

            Integer idAnteriorGanador = buscarUserIdPorUsername(conn, anteriorGanadorNombre);
            Integer idNuevoGanador = buscarUserIdPorUsername(conn, nuevoGanadorNombre);
            if (idAnteriorGanador == null || idNuevoGanador == null || idAnteriorGanador.equals(idNuevoGanador)) {
                conn.rollback();
                return InversionDisputaResult.fail("No se encontraron los dos jugadores de la partida");
            }

            BigDecimal premio = leerPremioLiquidadoMatch(conn, matchDbId);
            if ((premio == null || premio.compareTo(BigDecimal.ZERO) <= 0)
                    && montoPartida != null && montoPartida.compareTo(BigDecimal.ZERO) > 0) {
                premio = comisiones.calcular(montoPartida).getPremio();
            }
            if (premio == null || premio.compareTo(BigDecimal.ZERO) <= 0) {
                conn.rollback();
                return InversionDisputaResult.fail("No se pudo determinar el premio de la partida #" + matchDbId);
            }

            // Bloquear ambos usuarios en orden ascendente de ID para evitar deadlocks
            int primerId = Math.min(idAnteriorGanador, idNuevoGanador);
            int segundoId = Math.max(idAnteriorGanador, idNuevoGanador);
            BigDecimal saldoPrimero = leerSaldoBloqueando(conn, primerId);
            BigDecimal saldoSegundo = leerSaldoBloqueando(conn, segundoId);
            if (saldoPrimero == null || saldoSegundo == null) {
                conn.rollback();
                return InversionDisputaResult.fail("No se pudo bloquear el saldo de ambos jugadores");
            }
            BigDecimal saldoAntesAnterior = (idAnteriorGanador == primerId) ? saldoPrimero : saldoSegundo;
            BigDecimal saldoAntesNuevo = (idNuevoGanador == primerId) ? saldoPrimero : saldoSegundo;

            if (saldoAntesAnterior.compareTo(premio) < 0) {
                conn.rollback();
                return InversionDisputaResult.fail("No se puede invertir: @" + anteriorGanadorNombre
                        + " no tiene saldo suficiente para devolver el premio ($"
                        + premio.stripTrailingZeros().toPlainString() + " requeridos, disponible $"
                        + saldoAntesAnterior.stripTrailingZeros().toPlainString() + ")");
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE matches SET ganador = ?, resuelta_por_disputa = TRUE, culpable = ?, " +
                    "veces_invertida = COALESCE(veces_invertida, 0) + 1, invertida_en = CURRENT_TIMESTAMP " +
                    "WHERE id = ? AND estado = 'finalizada' AND ganador = ?")) {
                ps.setString(1, nuevoGanadorNombre);
                ps.setString(2, culpableFinal);
                ps.setInt(3, matchDbId);
                ps.setString(4, anteriorGanadorNombre);
                if (ps.executeUpdate() != 1) {
                    conn.rollback();
                    return InversionDisputaResult.fail("La partida #" + matchDbId + " cambió mientras se invertía");
                }
            }

            // Mover únicamente el premio (sin tocar comisiones ni pozos)
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE users SET saldo = saldo - ?, " +
                    "total_ganado = GREATEST(0, COALESCE(total_ganado, 0) - ?) " +
                    "WHERE id = ? AND saldo >= ?")) {
                ps.setBigDecimal(1, premio);
                ps.setBigDecimal(2, premio);
                ps.setInt(3, idAnteriorGanador);
                ps.setBigDecimal(4, premio);
                if (ps.executeUpdate() != 1) {
                    conn.rollback();
                    return InversionDisputaResult.fail("Saldo insuficiente en @" + anteriorGanadorNombre);
                }
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE users SET saldo = saldo + ?, " +
                    "total_ganado = COALESCE(total_ganado, 0) + ? " +
                    "WHERE id = ?")) {
                ps.setBigDecimal(1, premio);
                ps.setBigDecimal(2, premio);
                ps.setInt(3, idNuevoGanador);
                if (ps.executeUpdate() != 1) {
                    conn.rollback();
                    return InversionDisputaResult.fail("No se pudo acreditar el premio a @" + nuevoGanadorNombre);
                }
            }

            // Invertir estadísticas de victorias/derrotas de disputa y periodos aún abiertos
            boolean mismoDia = false;
            boolean mismaSemana = false;
            boolean mismoMes = false;
            boolean mismoAno = false;
            if (fechaMatch != null) {
                LocalDate fechaLocalMatch = fechaMatch.toInstant().atZone(ZONA_BOGOTA).toLocalDate();
                LocalDate hoy = LocalDate.now(ZONA_BOGOTA);
                mismoDia = fechaLocalMatch.equals(hoy) && !huboCorteDespues(conn, "dia", fechaMatch);
                mismaSemana = fechaLocalMatch.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                        .equals(hoy.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)))
                        && !huboCorteDespues(conn, "semana", fechaMatch);
                mismoMes = fechaLocalMatch.withDayOfMonth(1).equals(hoy.withDayOfMonth(1))
                        && !huboCorteDespues(conn, "mes", fechaMatch);
                mismoAno = fechaLocalMatch.withDayOfYear(1).equals(hoy.withDayOfYear(1))
                        && !huboCorteDespues(conn, "ano", fechaMatch);
            }

            StringBuilder sqlRestarVictoria = new StringBuilder(
                    "UPDATE users SET total_victorias = GREATEST(0, COALESCE(total_victorias, 0) - 1), " +
                    "victorias_disputa = GREATEST(0, COALESCE(victorias_disputa, 0) - 1), " +
                    "total_derrotas = COALESCE(total_derrotas, 0) + 1, " +
                    "derrotas_disputa = COALESCE(derrotas_disputa, 0) + 1");
            if (mismoDia) sqlRestarVictoria.append(", victorias_dia = GREATEST(0, COALESCE(victorias_dia, 0) - 1)");
            if (mismaSemana) sqlRestarVictoria.append(", victorias_semana = GREATEST(0, COALESCE(victorias_semana, 0) - 1)");
            if (mismoMes) sqlRestarVictoria.append(", victorias_mes = GREATEST(0, COALESCE(victorias_mes, 0) - 1)");
            if (mismoAno) sqlRestarVictoria.append(", victorias_ano = GREATEST(0, COALESCE(victorias_ano, 0) - 1)");
            sqlRestarVictoria.append(" WHERE id = ?");
            try (PreparedStatement ps = conn.prepareStatement(sqlRestarVictoria.toString())) {
                ps.setInt(1, idAnteriorGanador);
                ps.executeUpdate();
            }

            StringBuilder sqlSumarVictoria = new StringBuilder(
                    "UPDATE users SET total_victorias = COALESCE(total_victorias, 0) + 1, " +
                    "victorias_disputa = COALESCE(victorias_disputa, 0) + 1, " +
                    "total_derrotas = GREATEST(0, COALESCE(total_derrotas, 0) - 1), " +
                    "derrotas_disputa = GREATEST(0, COALESCE(derrotas_disputa, 0) - 1)");
            if (mismoDia) sqlSumarVictoria.append(", victorias_dia = COALESCE(victorias_dia, 0) + 1");
            if (mismaSemana) sqlSumarVictoria.append(", victorias_semana = COALESCE(victorias_semana, 0) + 1");
            if (mismoMes) sqlSumarVictoria.append(", victorias_mes = COALESCE(victorias_mes, 0) + 1");
            if (mismoAno) sqlSumarVictoria.append(", victorias_ano = COALESCE(victorias_ano, 0) + 1");
            sqlSumarVictoria.append(" WHERE id = ?");
            try (PreparedStatement ps = conn.prepareStatement(sqlSumarVictoria.toString())) {
                ps.setInt(1, idNuevoGanador);
                ps.executeUpdate();
            }

            // Ajustar faltas solo si se proveyó un nuevo culpable y cambió respecto al anterior
            String culpableAnteriorNorm = culpableAnterior == null ? "" : culpableAnterior.trim();
            if (culpableProvisto && !culpableAnteriorNorm.equalsIgnoreCase(culpableFinal)) {
                if (!culpableAnteriorNorm.isEmpty() && !"nadie".equalsIgnoreCase(culpableAnteriorNorm)) {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE users SET faltas = GREATEST(0, COALESCE(faltas, 0) - 1) WHERE username = ?")) {
                        ps.setString(1, culpableAnteriorNorm);
                        ps.executeUpdate();
                    }
                }
                if (!"nadie".equalsIgnoreCase(culpableFinal)) {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE users SET faltas = COALESCE(faltas, 0) + 1 WHERE username = ?")) {
                        ps.setString(1, culpableFinal);
                        ps.executeUpdate();
                    }
                }
            }

            BigDecimal nuevoSaldoAnterior = saldoAntesAnterior.subtract(premio);
            BigDecimal nuevoSaldoNuevo = saldoAntesNuevo.add(premio);

            insertarLedger(conn, idAnteriorGanador, TIPO_REV_DISPUTA, premio,
                    saldoAntesAnterior, nuevoSaldoAnterior,
                    "Inversión disputa Match #" + matchDbId + " -> @" + nuevoGanadorNombre);
            insertarLedger(conn, idNuevoGanador, TIPO_INV_DISPUTA, premio,
                    saldoAntesNuevo, nuevoSaldoNuevo,
                    "Inversión disputa Match #" + matchDbId + " <- @" + anteriorGanadorNombre);

            conn.commit();
            int vecesInvertidaFinal = vecesInvertidaAntes + 1;
            logger.info("🔄 INVERSIÓN DISPUTA match#{} {} -> {} premio={} veces={}",
                    matchDbId, anteriorGanadorNombre, nuevoGanadorNombre, premio, vecesInvertidaFinal);

            return new InversionDisputaResult(true, matchDbId, idAnteriorGanador, anteriorGanadorNombre,
                    idNuevoGanador, nuevoGanadorNombre, culpableFinal, premio,
                    nuevoSaldoAnterior, nuevoSaldoNuevo, vecesInvertidaFinal, null);

        } catch (SQLException e) {
            rollbackSilencioso(conn);
            logger.error("❌ Error en invertirResultadoDisputa match#{}: {}", matchDbId, e.getMessage());
            return InversionDisputaResult.fail("Error interno al invertir el resultado de la disputa");
        } finally {
            cerrarConexion(conn);
        }
    }

    private Integer buscarUserIdPorUsername(Connection conn, String username) throws SQLException {
        if (username == null || username.isBlank()) return null;
        try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM users WHERE username = ?")) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return rs.getInt("id");
            }
        }
        return null;
    }

    private BigDecimal leerPremioLiquidadoMatch(Connection conn, int matchDbId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT monto FROM wallet_ledger WHERE referencia = ? AND tipo = 'liquidacion' ORDER BY id ASC LIMIT 1")) {
            ps.setString(1, "Match #" + matchDbId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return rs.getBigDecimal("monto");
            }
        }
        return null;
    }

    private boolean huboCorteDespues(Connection conn, String periodo, Timestamp fechaMatch) throws SQLException {
        if (fechaMatch == null) return true;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM leaderboard_cuts WHERE periodo = ? AND creado_en > ? LIMIT 1")) {
            ps.setString(1, periodo);
            ps.setTimestamp(2, fechaMatch);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * Distribuye la mitad de la comisión de referidos correspondiente a cada jugador de la partida:
     * si tiene referidor, divide entre referidor y devolución al referido según {@code porcentaje_compartido};
     * si no tiene referidor, acredita el monto a las cuentas {@code admin}. // REVIEW-MONEY
     */
    private List<CambioSaldoReferido> distribuirComisionReferidos(Connection conn, int matchDbId,
                                                                    int idGanador, int idPerdedor,
                                                                    BigDecimal partePorJugador,
                                                                    String detalleMatch) throws SQLException {
        if (partePorJugador == null || partePorJugador.compareTo(BigDecimal.ZERO) <= 0) {
            return List.of();
        }
        List<Integer> jugadores = new ArrayList<>(2);
        if (idGanador > 0) jugadores.add(idGanador);
        if (idPerdedor > 0 && idPerdedor != idGanador) jugadores.add(idPerdedor);
        jugadores.sort(Integer::compareTo);

        List<CambioSaldoReferido> movimientos = new ArrayList<>();
        for (int jugadorId : jugadores) {
            if (matchDbId > 0 && yaLiquidadoReferidoMatchJugador(conn, matchDbId, jugadorId)) {
                continue;
            }

            String jugadorUsername = null;
            try (PreparedStatement ps = conn.prepareStatement("SELECT username FROM users WHERE id = ?")) {
                ps.setInt(1, jugadorId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        jugadorUsername = rs.getString("username");
                    }
                }
            }
            String tagJugador = (jugadorUsername != null && !jugadorUsername.isBlank())
                    ? "@" + jugadorUsername
                    : "usuario#" + jugadorId;

            Integer referralId = null;
            Integer referrerUserId = null;
            String referrerUsername = null;
            String referrerTipo = "free";
            BigDecimal porcentajeCompartido = BigDecimal.ZERO;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT r.id, r.referrer_user_id, r.porcentaje_compartido, u.username AS referrer_username, " +
                    "LOWER(COALESCE(u.tipo_suscripcion, 'free')) AS referrer_tipo " +
                    "FROM referrals r " +
                    "JOIN users u ON u.id = r.referrer_user_id " +
                    "WHERE r.referred_user_id = ? FOR UPDATE OF r")) {
                ps.setInt(1, jugadorId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        int refId = rs.getInt("referrer_user_id");
                        if (refId > 0 && refId != jugadorId) {
                            referralId = rs.getInt("id");
                            referrerUserId = refId;
                            referrerUsername = rs.getString("referrer_username");
                            referrerTipo = rs.getString("referrer_tipo");
                            BigDecimal pct = rs.getBigDecimal("porcentaje_compartido");
                            porcentajeCompartido = pct != null ? pct : BigDecimal.ZERO;
                        }
                    }
                }
            }
            if (referrerUserId == null) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT m.id, m.username, LOWER(COALESCE(m.tipo_suscripcion, 'free')) AS referrer_tipo, " +
                        "COALESCE(m.referido_porcentaje_compartido, 0) AS porcentaje " +
                        "FROM users u JOIN users m ON m.id = u.referido_por_id " +
                        "WHERE u.id = ? AND m.id <> u.id LIMIT 1")) {
                    ps.setInt(1, jugadorId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            referrerUserId = rs.getInt("id");
                            referrerUsername = rs.getString("username");
                            referrerTipo = rs.getString("referrer_tipo");
                            BigDecimal pct = rs.getBigDecimal("porcentaje");
                            porcentajeCompartido = pct != null ? pct : BigDecimal.ZERO;
                        }
                    }
                }
            }

            if (referrerUserId != null) {
                RepartoReferido reparto = calcularRepartoReferido(partePorJugador, porcentajeCompartido);
                String tagReferidor = (referrerUsername != null && !referrerUsername.isBlank())
                        ? "@" + referrerUsername
                        : "usuario#" + referrerUserId;
                boolean esModeradorRef = "moderador".equalsIgnoreCase(referrerTipo);
                boolean esAdminRef = "admin".equalsIgnoreCase(referrerTipo);
                if (reparto.montoReferidor().compareTo(BigDecimal.ZERO) > 0) {
                    if (esModeradorRef) {
                        String motivoModRef = "Comisión referido (billetera moderador) por " + tagJugador + " " + detalleMatch;
                        insertarComisionModerador(conn, referrerUserId, matchDbId, jugadorId,
                                Categoria.REFERIDOS.getClave(), reparto.montoReferidor(),
                                "comision_referido", motivoModRef);
                        insertarLedger(conn, 0, TIPO_COMISION, reparto.montoReferidor(),
                                BigDecimal.ZERO, BigDecimal.ZERO, motivoModRef);
                    } else if (esAdminRef) {
                        String motivoAdminRef = "Comisión referidos (referidor admin: " + tagJugador + ") " + detalleMatch;
                        insertarLedger(conn, 0, TIPO_COMISION, reparto.montoReferidor(),
                                BigDecimal.ZERO, BigDecimal.ZERO, motivoAdminRef);
                    } else {
                        String motivoRef = "Comisión de referido por " + tagJugador + " " + detalleMatch;
                        BigDecimal nuevoSaldoRef = acreditarSaldoEnTransaccion(conn, referrerUserId,
                                reparto.montoReferidor(), motivoRef);
                        if (nuevoSaldoRef != null) {
                            movimientos.add(new CambioSaldoReferido(referrerUserId, reparto.montoReferidor(),
                                    nuevoSaldoRef, motivoRef));
                        }
                    }
                }
                if (reparto.montoDevueltoReferido().compareTo(BigDecimal.ZERO) > 0) {
                    String motivoDev = "Devolución comisión referida de " + tagReferidor + " " + detalleMatch;
                    BigDecimal nuevoSaldoJug = acreditarSaldoEnTransaccion(conn, jugadorId,
                            reparto.montoDevueltoReferido(), motivoDev);
                    if (nuevoSaldoJug != null) {
                        movimientos.add(new CambioSaldoReferido(jugadorId, reparto.montoDevueltoReferido(),
                                nuevoSaldoJug, motivoDev));
                    }
                }

                if (referralId != null) {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE referrals SET partidas_jugadas = partidas_jugadas + 1, " +
                            "total_comision_referido = total_comision_referido + ?, " +
                            "total_ganado_referidor = total_ganado_referidor + ?, " +
                            "total_devuelto_referido = total_devuelto_referido + ? WHERE id = ?")) {
                        ps.setBigDecimal(1, partePorJugador);
                        ps.setBigDecimal(2, reparto.montoReferidor());
                        ps.setBigDecimal(3, reparto.montoDevueltoReferido());
                        ps.setInt(4, referralId);
                        ps.executeUpdate();
                    }
                }

                if (matchDbId > 0) {
                    insertarReferralPayout(conn, matchDbId, jugadorId,
                            esModeradorRef ? "moderador" : (esAdminRef ? "admin" : "referidor"), referrerUserId,
                            partePorJugador, reparto.porcentajeAplicado(),
                            esAdminRef ? BigDecimal.ZERO : reparto.montoReferidor(),
                            reparto.montoDevueltoReferido(),
                            esAdminRef ? reparto.montoReferidor() : BigDecimal.ZERO);
                }
            } else {
                String motivoAdmin = "Comisión referidos (sin referidor: " + tagJugador + ") " + detalleMatch;
                insertarLedger(conn, 0, TIPO_COMISION, partePorJugador,
                        BigDecimal.ZERO, BigDecimal.ZERO, motivoAdmin);
                if (matchDbId > 0) {
                    insertarReferralPayout(conn, matchDbId, jugadorId, "admin", null,
                            partePorJugador, BigDecimal.ZERO,
                            BigDecimal.ZERO, BigDecimal.ZERO, partePorJugador);
                }
            }
        }
        return List.copyOf(movimientos);
    }

    private boolean yaLiquidadoReferidoMatchJugador(Connection conn, int matchDbId, int jugadorId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM referral_payouts WHERE match_id = ? AND jugador_id = ? LIMIT 1")) {
            ps.setInt(1, matchDbId);
            ps.setInt(2, jugadorId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private void insertarReferralPayout(Connection conn, int matchDbId, int jugadorId, String destinoTipo,
                                        Integer referrerUserId, BigDecimal montoBase,
                                        BigDecimal porcentajeCompartido, BigDecimal montoReferidor,
                                        BigDecimal montoDevueltoReferido, BigDecimal montoAdmin) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO referral_payouts (match_id, jugador_id, destino_tipo, referrer_user_id, monto_base, " +
                "porcentaje_compartido, monto_referidor, monto_devuelto_referido, monto_admin) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (match_id, jugador_id) DO NOTHING")) {
            ps.setInt(1, matchDbId);
            ps.setInt(2, jugadorId);
            ps.setString(3, destinoTipo);
            if (referrerUserId != null) ps.setInt(4, referrerUserId);
            else ps.setNull(4, Types.INTEGER);
            ps.setBigDecimal(5, montoBase);
            ps.setBigDecimal(6, porcentajeCompartido);
            ps.setBigDecimal(7, montoReferidor);
            ps.setBigDecimal(8, montoDevueltoReferido);
            ps.setBigDecimal(9, montoAdmin);
            ps.executeUpdate();
        }
    }

    private BigDecimal acreditarSaldoEnTransaccion(Connection conn, int userId, BigDecimal monto,
                                                   String motivo) throws SQLException {
        if (monto == null || monto.compareTo(BigDecimal.ZERO) <= 0) return null;
        BigDecimal saldoAnterior = leerSaldoBloqueando(conn, userId);
        if (saldoAnterior == null) return null;
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE users SET saldo = saldo + ? WHERE id = ?")) {
            ps.setBigDecimal(1, monto);
            ps.setInt(2, userId);
            if (ps.executeUpdate() != 1) return null;
        }
        BigDecimal saldoPosterior = saldoAnterior.add(monto);
        insertarLedger(conn, userId, TIPO_PREMIO, monto, saldoAnterior, saldoPosterior, motivo);
        return saldoPosterior;
    }

    // ═══════════════════════════════════════════
    // PREMIAR (leaderboard, sorteos, admin)
    // ═══════════════════════════════════════════

    /**
     * Otorga un premio a un usuario (leaderboard, sorteo, etc.)
     * Similar a depositar, pero con semántica diferente para logs.
     *
     * @param userId ID del usuario
     * @param monto  Monto del premio (debe ser positivo)
     * @param motivo Descripción (ej: "Premio leaderboard #1 diario")
     * @return WalletResult con éxito/fallo y nuevo saldo
     */
    // REVIEW-MONEY
    public WalletResult premiar(int userId, BigDecimal monto, String motivo) {
        if (monto == null || monto.compareTo(BigDecimal.ZERO) <= 0) {
            return WalletResult.fail("El monto del premio debe ser positivo");
        }

        Connection conn = null;
        try {
            conn = db.getConnection();
            conn.setAutoCommit(false);

            // Leer y bloquear saldo anterior (D3 / M3)
            BigDecimal saldoAnterior = leerSaldoBloqueando(conn, userId);
            if (saldoAnterior == null) {
                conn.rollback();
                return WalletResult.fail("Usuario no encontrado");
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE users SET saldo = saldo + ? WHERE id = ?")) {
                ps.setBigDecimal(1, monto);
                ps.setInt(2, userId);
                int rows = ps.executeUpdate();
                if (rows == 0) {
                    conn.rollback();
                    return WalletResult.fail("Usuario no encontrado");
                }
            }

            BigDecimal nuevoSaldo = saldoAnterior.add(monto);

            // D3: registrar en ledger (inmutable, dentro de la transacción)
            insertarLedger(conn, userId, TIPO_PREMIO, monto, saldoAnterior, nuevoSaldo, motivo);

            conn.commit();
            logger.info("🎁 PREMIO userId={} monto={} motivo='{}' nuevoSaldo={}",
                    userId, monto, motivo, nuevoSaldo);
            emitirEvento(Eventos.WALLET_AWARDED, new Eventos.MovimientoWallet(
                    Eventos.TipoMovimiento.PREMIO, userId, monto, nuevoSaldo, motivo));
            return WalletResult.ok(nuevoSaldo);

        } catch (SQLException e) {
            rollbackSilencioso(conn);
            logger.error("❌ Error en premiar userId={}: {}", userId, e.getMessage());
            return WalletResult.fail("Error interno al premiar");
        } finally {
            cerrarConexion(conn);
        }
    }

    /**
     * Acredita un pago persistido de leaderboard una sola vez. La acreditación, el ledger y el cambio
     * a estado pagado comparten la misma transacción SQL; un reinicio puede reintentar el mismo ID.
     */
    // REVIEW-MONEY
    public WalletResult premiarLeaderboard(long pagoId, String motivo) {
        Connection conn = null;
        int userId = 0;
        String tipoPago = "jugador";
        BigDecimal monto = null;
        try {
            conn = db.getConnection();
            conn.setAutoCommit(false);

            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT user_id, tipo_pago, monto, estado FROM leaderboard_cut_payments WHERE id = ? FOR UPDATE")) {
                ps.setLong(1, pagoId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        conn.rollback();
                        return WalletResult.fail("Pago de leaderboard no encontrado");
                    }
                    userId = rs.getInt("user_id");
                    tipoPago = rs.getString("tipo_pago");
                    monto = rs.getBigDecimal("monto");
                    if ("pagado".equals(rs.getString("estado"))) {
                        BigDecimal saldoActual = leerSaldo(conn, userId);
                        conn.commit();
                        return WalletResult.yaAplicado(saldoActual);
                    }
                }
            }

            if (monto == null || monto.compareTo(BigDecimal.ZERO) <= 0) {
                conn.rollback();
                registrarFalloPagoLeaderboard(pagoId, "Monto persistido inválido");
                return WalletResult.fail("Monto del pago de leaderboard inválido");
            }

            if ("admin".equalsIgnoreCase(tipoPago)) {
                BigDecimal saldoActual = leerSaldo(conn, userId);
                insertarLedger(conn, 0, TIPO_COMISION, monto, BigDecimal.ZERO, BigDecimal.ZERO, motivo);
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE leaderboard_cut_payments SET estado = 'pagado', intentos = intentos + 1, " +
                        "ultimo_error = NULL, pagado_en = CURRENT_TIMESTAMP WHERE id = ? AND estado = 'pendiente'")) {
                    ps.setLong(1, pagoId);
                    if (ps.executeUpdate() != 1) {
                        conn.rollback();
                        return WalletResult.fail("El pago de leaderboard cambió mientras se procesaba");
                    }
                }
                conn.commit();
                logger.info("🎁 SOBRANTE ADMIN leaderboard pagoId={} adminId={} monto={} motivo='{}' (solo panel admin)",
                        pagoId, userId, monto, motivo);
                return WalletResult.ok(saldoActual);
            }

            BigDecimal saldoAnterior = leerSaldoBloqueando(conn, userId);
            if (saldoAnterior == null) {
                conn.rollback();
                registrarFalloPagoLeaderboard(pagoId, "Usuario del pago no encontrado");
                return WalletResult.fail("Usuario no encontrado");
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE users SET saldo = saldo + ? WHERE id = ?")) {
                ps.setBigDecimal(1, monto);
                ps.setInt(2, userId);
                if (ps.executeUpdate() != 1) {
                    conn.rollback();
                    registrarFalloPagoLeaderboard(pagoId, "Usuario del pago no encontrado");
                    return WalletResult.fail("Usuario no encontrado");
                }
            }

            BigDecimal nuevoSaldo = saldoAnterior.add(monto);
            insertarLedger(conn, userId, TIPO_PREMIO, monto, saldoAnterior, nuevoSaldo, motivo);
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE leaderboard_cut_payments SET estado = 'pagado', intentos = intentos + 1, " +
                    "ultimo_error = NULL, pagado_en = CURRENT_TIMESTAMP WHERE id = ? AND estado = 'pendiente'")) {
                ps.setLong(1, pagoId);
                if (ps.executeUpdate() != 1) {
                    conn.rollback();
                    return WalletResult.fail("El pago de leaderboard cambió mientras se procesaba");
                }
            }

            conn.commit();
            logger.info("🎁 PREMIO leaderboard pagoId={} userId={} monto={} motivo='{}' nuevoSaldo={}",
                    pagoId, userId, monto, motivo, nuevoSaldo);
            emitirEvento(Eventos.WALLET_AWARDED, new Eventos.MovimientoWallet(
                    Eventos.TipoMovimiento.PREMIO, userId, monto, nuevoSaldo, motivo));
            return WalletResult.ok(nuevoSaldo);
        } catch (SQLException e) {
            rollbackSilencioso(conn);
            registrarFalloPagoLeaderboard(pagoId, e.getMessage());
            logger.error("❌ Error en pago leaderboard id={}: {}", pagoId, e.getMessage());
            return WalletResult.fail("Error interno al pagar leaderboard");
        } finally {
            cerrarConexion(conn);
        }
    }

    private void registrarFalloPagoLeaderboard(long pagoId, String error) {
        try (Connection conn = db.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE leaderboard_cut_payments SET intentos = intentos + 1, ultimo_error = ?, " +
                     "pagado_en = NULL WHERE id = ? AND estado = 'pendiente'")) {
            String seguro = error == null ? "Error desconocido" : error;
            ps.setString(1, seguro.length() > 1000 ? seguro.substring(0, 1000) : seguro);
            ps.setLong(2, pagoId);
            ps.executeUpdate();
        } catch (SQLException e) {
            logger.warn("No se pudo registrar el fallo del pago leaderboard id={}: {}", pagoId, e.getMessage());
        }
    }

    /**
     * Registra sobrantes del leaderboard para los administradores únicamente en el panel admin,
     * sin acreditar su saldo personal de jugador.
     *
     * @param montoPorAdmin Monto correspondiente a cada admin
     * @param motivo        Descripción
     * @return WalletResult con el total registrado en el panel
     */
    // REVIEW-MONEY
    public WalletResult premiarAdmins(BigDecimal montoPorAdmin, String motivo) {
        if (montoPorAdmin == null || montoPorAdmin.compareTo(BigDecimal.ZERO) <= 0) {
            return WalletResult.fail("El monto debe ser positivo");
        }

        Connection conn = null;
        try {
            conn = db.getConnection();
            conn.setAutoCommit(false);

            int cantidadAdmins = 0;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COUNT(*) AS total FROM users WHERE tipo_suscripcion = 'admin'")) {
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        cantidadAdmins = rs.getInt("total");
                    }
                }
            }

            BigDecimal totalAdmin = cantidadAdmins > 0
                    ? montoPorAdmin.multiply(BigDecimal.valueOf(cantidadAdmins))
                    : montoPorAdmin;
            insertarComisionAdmin(conn, totalAdmin, "sobrante_leaderboard", motivo, Categoria.LEADERBOARD.getClave());
            insertarLedger(conn, 0, TIPO_COMISION, totalAdmin, BigDecimal.ZERO, BigDecimal.ZERO, motivo);

            conn.commit();
            logger.info("🎁 SOBRANTE ADMINS (solo panel admin) montoPorAdmin={} total={} motivo='{}' admins={}",
                    montoPorAdmin, totalAdmin, motivo, cantidadAdmins);
            return WalletResult.ok(totalAdmin);

        } catch (SQLException e) {
            rollbackSilencioso(conn);
            logger.error("❌ Error en premiarAdmins: {}", e.getMessage());
            return WalletResult.fail("Error interno al registrar ingreso admin");
        } finally {
            cerrarConexion(conn);
        }
    }

    // ═══════════════════════════════════════════
    // CONSULTAR SALDO
    // ═══════════════════════════════════════════

    /**
     * Obtiene el saldo actual de un usuario.
     *
     * @param userId ID del usuario
     * @return Saldo como BigDecimal, o BigDecimal.ZERO si no se encuentra
     */
    public BigDecimal obtenerSaldo(int userId) {
        try (Connection conn = db.getConnection()) {
            return leerSaldo(conn, userId);
        } catch (SQLException e) {
            logger.error("❌ Error obteniendo saldo userId={}: {}", userId, e.getMessage());
            return BigDecimal.ZERO;
        }
    }

    // ═══════════════════════════════════════════
    // CÁLCULO DE COMISIÓN
    // ═══════════════════════════════════════════

    /**
     * @deprecated La política de comisiones vive en {@link ComisionService#calcularPorcentaje(BigDecimal)} (D4).
     *             Se mantiene como delegado para no romper código existente.
     */
    @Deprecated
    public static BigDecimal calcularPorcentajeComision(BigDecimal pozo) {
        return ComisionService.calcularPorcentaje(pozo);
    }

    // ═══════════════════════════════════════════
    // EMISIÓN DE EVENTOS (A4)
    // ═══════════════════════════════════════════

    /**
     * Emite un evento al bus si existe. Se llama DESPUÉS del commit SQL.
     * No lanza: un listener roto no puede tumbar una operación de dinero ya confirmada.
     */
    private void emitirEvento(String nombre, Object datos) {
        if (eventos != null) {
            eventos.emit(nombre, datos);
        }
    }

    // ═══════════════════════════════════════════
    // HELPERS PRIVADOS
    // ═══════════════════════════════════════════

    /**
     * Lee el saldo actual de un usuario (solo lectura).
     */
    private BigDecimal leerSaldo(Connection conn, int userId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT saldo FROM users WHERE id = ?")) {
            ps.setInt(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    BigDecimal saldo = rs.getBigDecimal("saldo");
                    return saldo != null ? saldo : BigDecimal.ZERO;
                }
            }
        }
        return BigDecimal.ZERO;
    }

    /**
     * M3: Lee el saldo de un usuario bloqueando la fila con FOR UPDATE dentro de la transacción activa.
     * Devuelve {@code null} si el usuario no existe.
     */
    private BigDecimal leerSaldoBloqueando(Connection conn, int userId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT saldo FROM users WHERE id = ? FOR UPDATE")) {
            ps.setInt(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    BigDecimal saldo = rs.getBigDecimal("saldo");
                    return saldo != null ? saldo : BigDecimal.ZERO;
                }
            }
        }
        return null;
    }

    /**
     * Inserta un registro de comisión en admin_wallet dentro de la transacción activa.
     */
    private void insertarComisionAdmin(Connection conn, BigDecimal monto, String razon,
                                        String detalle, String categoria) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO admin_wallet (monto, razon, detalle, categoria) VALUES (?, ?, ?, ?)")) {
            ps.setBigDecimal(1, monto);
            ps.setString(2, razon);
            ps.setString(3, detalle);
            ps.setString(4, categoria);
            ps.executeUpdate();
        }
    }

    /**
     * Inserta un registro de comisión en la billetera independiente del moderador dentro de la transacción activa. // REVIEW-MONEY
     */
    private void insertarComisionModerador(Connection conn, int moderatorId, int matchDbId, int jugadorId,
                                            String categoria, BigDecimal monto, String razon,
                                            String detalle) throws SQLException {
        if (moderatorId <= 0 || monto == null || monto.compareTo(BigDecimal.ZERO) <= 0) return;
        String detalleSeguro = detalle != null && detalle.length() > 200
                ? detalle.substring(0, 200) : (detalle != null ? detalle : "");
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO moderator_wallet (moderator_id, match_id, jugador_id, categoria, monto, razon, detalle) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT (match_id, jugador_id, categoria) DO NOTHING")) {
            ps.setInt(1, moderatorId);
            if (matchDbId > 0) ps.setInt(2, matchDbId);
            else ps.setNull(2, Types.INTEGER);
            if (jugadorId > 0) ps.setInt(3, jugadorId);
            else ps.setNull(3, Types.INTEGER);
            ps.setString(4, categoria);
            ps.setBigDecimal(5, monto);
            ps.setString(6, razon != null ? razon : "comision_match");
            ps.setString(7, detalleSeguro);
            ps.executeUpdate();
        }
    }

    /**
     * D3: Inserta una fila inmutable en wallet_ledger dentro de la transacción activa.
     * Nunca UPDATE ni DELETE sobre esta tabla. // REVIEW-MONEY
     *
     * @param conn            conexión con transacción activa
     * @param userId          usuario afectado (0 para movimientos de sistema/admin como comisiones)
     * @param tipo            uno de TIPO_DEPOSITO, TIPO_RETIRO, TIPO_TORNEO, TIPO_PREMIO, TIPO_COMISION, TIPO_LIQUIDACION
     * @param monto           monto del movimiento (siempre positivo)
     * @param saldoAnterior   saldo del usuario antes del movimiento
     * @param saldoPosterior  saldo del usuario después del movimiento
     * @param referencia      contexto legible (motivo, "Match #42", etc.)
     */
    private void insertarLedger(Connection conn, int userId, String tipo, BigDecimal monto,
                                BigDecimal saldoAnterior, BigDecimal saldoPosterior,
                                String referencia) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO wallet_ledger (user_id, tipo, monto, saldo_anterior, saldo_posterior, referencia) " +
                "VALUES (?, ?, ?, ?, ?, ?)")) {
            ps.setInt(1, userId);
            ps.setString(2, tipo);
            ps.setBigDecimal(3, monto);
            ps.setBigDecimal(4, saldoAnterior);
            ps.setBigDecimal(5, saldoPosterior);
            ps.setString(6, referencia != null && referencia.length() > 200
                    ? referencia.substring(0, 200) : referencia);
            ps.executeUpdate();
        }
    }

    protected Connection abrirConexion() throws SQLException {
        return db.getConnection();
    }

    private void rollbackSilencioso(Connection conn) {
        if (conn != null) {
            try { conn.rollback(); } catch (SQLException ignored) {}
        }
    }

    private void cerrarConexion(Connection conn) {
        if (conn != null) {
            try {
                conn.setAutoCommit(true); // Restaurar para el pool
                conn.close();
            } catch (SQLException ignored) {}
        }
    }
}
