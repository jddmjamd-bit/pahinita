package com.torneosflash.eventos;

import com.torneosflash.servicio.ComisionService;
import com.torneosflash.servicio.MatchmakingPuntaje;

import java.math.BigDecimal;
import java.util.List;

/**
 * Catálogo de eventos del {@link EventBus} (A4): el nombre de cada evento y la clase de sus datos.
 * Para añadir un evento nuevo: una constante aquí, un {@code record} con sus datos y, en el emisor,
 * {@code eventBus.emit(Eventos.NOMBRE, new Datos(...))}. Los nombres siguen el formato {@code entidad.accion}
 * en pasado ({@code match.finished}): el evento cuenta algo que YA ocurrió.
 */
public final class Eventos {
    private Eventos() {}

    /** Se emitió un token de recuperación de contraseña y se puede enviar el correo sin acoplar AuthService a Brevo. */
    public static final String PASSWORD_RESET_REQUESTED = "password.reset_requested";

    /** Datos necesarios para enviar por correo el enlace de un solo uso. */
    public record PasswordResetSolicitado(String email, String username, String enlace, int minutosVigencia) {}

    /** La contraseña se cambió y todas las sesiones anteriores fueron revocadas. */
    public static final String PASSWORD_RESET_COMPLETED = "password.reset_completed";

    public record PasswordResetCompletado(int userId) {}

    /**
     * Se creó una cuenta nueva en la BD.
     * Datos: {@link UsuarioRegistrado}. Nunca lleva email, teléfono ni secretos (S6, A4);
     * {@code CuentaRegistradaListener} consulta la BD para avisar al usuario y al administrador.
     */
    public static final String USER_REGISTERED = "user.registered";

    /**
     * Datos de {@link #USER_REGISTERED}.
     *
     * @param userId      id de la cuenta creada en {@code users}
     * @param username    nombre de usuario registrado
     * @param nombreClash nombre público del perfil en Clash Royale (puede ser vacío)
     * @param datosClash  snapshot inicial de trofeos/Path of Legends si ya se consultó al registrar (puede ser null)
     */
    public record UsuarioRegistrado(int userId, String username, String nombreClash, MatchmakingPuntaje.DatosClash datosClash) {
        public UsuarioRegistrado(int userId, String username, String nombreClash) {
            this(userId, username, nombreClash, null);
        }
    }

    /**
     * Una partida terminó y ya se liquidó (el dinero ya se movió y el match quedó {@code finalizada} en la BD).
     * Datos: {@link PartidaFinalizada}. Lo emiten {@code SocketHandler} (resultado automático por la API de Clash)
     * y {@code AdminService.resolverDisputa} (resultado decidido por un admin).
     */
    public static final String MATCH_FINISHED = "match.finished";

    /** Una partida pasó a estado de disputa y queda pendiente de revisión administrativa. */
    public static final String MATCH_DISPUTE_CREATED = "match.dispute_created";
    public record DisputaCreada(int matchId, String jugador1, String jugador2,
                                BigDecimal monto, String motivo) {}

    /** Alguien empezó a buscar partida. Se elimina al emparejar, cancelar o vencer la búsqueda. */
    public static final String MATCH_SEARCH_STARTED = "match.search_started";
    public static final String MATCH_SEARCH_ENDED = "match.search_ended";
    public record BusquedaMatch(int userId, String username) {}

    /** Mensaje guardado en un canal público, excepto el registro técnico de partidas. */
    public static final String CHAT_MESSAGE_PUBLISHED = "chat.message_published";
    public record MensajeChatPublicado(int messageId, int emisorId, String username,
                                       String canal, String preview) {}

    /** Mensaje privado de la sala de negociación; el push solo se muestra fuera de la sala. */
    public static final String PRIVATE_MESSAGE_PUBLISHED = "match.private_message_published";
    public record MensajePrivadoPublicado(int messageId, int destinatarioId, String username,
                                          String preview, String salaId) {}

    /** Corte completado y pagado del ranking. */
    public static final String LEADERBOARD_CUT_COMPLETED = "leaderboard.cut_completed";
    public record CorteLeaderboard(long corteId, String periodo) {}

    /** Ciclo de vida de sorteos, con todos los participantes para avisar también a los perdedores. */
    public static final String RAFFLE_CREATED = "raffle.created";
    public static final String RAFFLE_FINISHED = "raffle.finished";
    public static final String RAFFLE_CANCELLED = "raffle.cancelled";
    public static final String RAFFLE_POLL_RESET = "raffle.poll_reset";
    public record SorteoCreado(int raffleId, String nombre) {}
    public record SorteoFinalizado(int raffleId, String nombre, int ganadorId,
                                   String ganadorNombre, List<Integer> participantes, String motivo) {
        public SorteoFinalizado { participantes = List.copyOf(participantes); }
    }
    public record SorteoCancelado(int raffleId, String nombre, List<Integer> participantes) {
        public SorteoCancelado { participantes = List.copyOf(participantes); }
    }
    public record EncuestaSorteosReiniciada() {}

    /** Cómo se decidió el resultado de la partida. */
    public enum Origen {
        /** El sondeo a la API de Clash Royale encontró la batalla. */
        API,
        /** Un admin resolvió la disputa a mano. */
        DISPUTA
    }

    /**
     * Datos de {@link #MATCH_FINISHED}. Todos los montos son los de la liquidación ya confirmada. // REVIEW-MONEY
     *
     * @param matchId           id de la partida en la tabla {@code matches}
     * @param origen            cómo se decidió el resultado
     * @param participantes     ids de los jugadores que jugaron (ganador y perdedor; un id <= 0 significa "no
     *                          encontrado" y los listeners lo saltan). Lista inmutable
     * @param ganadorId         id del ganador
     * @param ganadorNombre     username del ganador
     * @param monto             lo que puso cada jugador
     * @param premio            lo que recibió el ganador (pozo - comisión)
     * @param nuevoSaldoGanador saldo del ganador después de cobrar el premio
     * @param desglose          comisión de la partida y su reparto por categoría ({@link ComisionService})
     */
    public record PartidaFinalizada(
            int matchId,
            Origen origen,
            List<Integer> participantes,
            int ganadorId,
            String ganadorNombre,
            BigDecimal monto,
            BigDecimal premio,
            BigDecimal nuevoSaldoGanador,
            ComisionService.Desglose desglose) {

        public PartidaFinalizada {
            participantes = List.copyOf(participantes);
        }
    }

    /**
     * El chatbot no supo resolver la duda de un usuario y quedó guardada como pendiente (roadmap parte 20).
     * Datos: {@link DudaSinRespuesta}. Lo emite {@code ChatbotService} DESPUÉS de guardar la duda; el listener
     * {@code ChatbotListener} le manda el correo al admin.
     */
    public static final String CHATBOT_DUDA_SIN_RESPUESTA = "chatbot.duda_sin_respuesta";

    /**
     * El admin respondió una duda pendiente y la respuesta ya es parte de la base de conocimiento del bot.
     * Datos: {@link DudaRespondida}. Lo emite {@code ChatbotService}; el listener {@code ChatbotListener} se la
     * entrega a los usuarios que la hicieron (historial del chat + socket + push).
     */
    public static final String CHATBOT_DUDA_RESPONDIDA = "chatbot.duda_respondida";

    /**
     * Datos de {@link #CHATBOT_DUDA_SIN_RESPUESTA}.
     *
     * @param dudaId   id de la fila en {@code chatbot_conocimiento}
     * @param userId   usuario que hizo esta pregunta ahora
     * @param username su nombre (el correo al admin nunca lleva email ni teléfono)
     * @param pregunta texto de la pregunta, ya limpio
     * @param nueva    true si es una duda nueva; false si es la misma duda pendiente que se repitió (no se vuelve a avisar)
     * @param veces    cuántas veces se ha hecho esta duda mientras está pendiente
     */
    public record DudaSinRespuesta(int dudaId, int userId, String username, String pregunta, boolean nueva, int veces) {}

    // ═══════════════════════════════════════════
    // EVENTOS DE WALLET (D2)
    // ═══════════════════════════════════════════

    /**
     * Se depositó dinero en la cuenta de un usuario (recarga Wompi, manual, retiro rechazado, etc.).
     * Datos: {@link MovimientoWallet}. Lo emite {@code WalletService.depositar()} DESPUÉS de confirmar la transacción.
     */
    public static final String WALLET_DEPOSITED = "wallet.deposited";

    /**
     * Se retiró dinero de la cuenta de un usuario (solicitud de retiro aprobada).
     * Datos: {@link MovimientoWallet}. Lo emite {@code WalletService.retirar()}.
     */
    public static final String WALLET_WITHDRAWN = "wallet.withdrawn";

    /**
     * Se descontó el monto de un torneo al iniciar una partida.
     * Datos: {@link MovimientoWallet}. Lo emite {@code WalletService.realizarTorneo()}.
     */
    public static final String WALLET_BET = "wallet.torneo";

    /**
     * Se premió a un usuario (leaderboard, sorteo, etc.).
     * Datos: {@link MovimientoWallet}. Lo emite {@code WalletService.premiar()}.
     */
    public static final String WALLET_AWARDED = "wallet.awarded";

    /**
     * Se liquidó una partida: el ganador recibió su premio y las comisiones se distribuyeron.
     * Datos: {@link PartidaFinalizada}. Nota: este evento NO se emite desde WalletService;
     * la liquidación ya dispara {@link #MATCH_FINISHED} desde SocketHandler/AdminService.
     */
    // (wallet.settled se documenta aquí pero no se agrega como constante: la liquidación
    //  ya tiene MATCH_FINISHED y duplicar el evento generaría confusión)

    /** Tipo de movimiento de wallet. */
    public enum TipoMovimiento {
        DEPOSITO, RETIRO, REEMBOLSO, TORNEO, PREMIO
    }

    /**
     * Datos genéricos de un movimiento de wallet (D2). Se emite DESPUÉS de confirmar la transacción SQL.
     * Los listeners no deben revertir nada: el dinero ya se movió.
     *
     * @param tipo         tipo de operación
     * @param userId       id del usuario afectado
     * @param monto        monto de la operación (siempre positivo)
     * @param nuevoSaldo   saldo del usuario después de la operación
     * @param motivo       descripción legible (ej: "Recarga Wompi", "Retiro Nequi")
     */
    // REVIEW-MONEY
    public record MovimientoWallet(
            TipoMovimiento tipo,
            int userId,
            BigDecimal monto,
            BigDecimal nuevoSaldo,
            String motivo) {}

    // ═══════════════════════════════════════════
    // EVENTOS DE CHATBOT
    // ═══════════════════════════════════════════

    /**
     * Datos de {@link #CHATBOT_DUDA_RESPONDIDA}.
     *
     * @param dudaId   id de la fila en {@code chatbot_conocimiento}
     * @param pregunta la pregunta original
     * @param respuesta lo que respondió el admin
     * @param usuarios ids de los usuarios que hicieron esa duda (lista inmutable; puede estar vacía si era una pregunta de la IA)
     */
    public record DudaRespondida(int dudaId, String pregunta, String respuesta, List<Integer> usuarios) {
        public DudaRespondida {
            usuarios = List.copyOf(usuarios);
        }
    }

    // ═════════════════════════════════════════════
    // EVENTOS DE SOPORTE (roadmap 24.5)
    // ═════════════════════════════════════════════

    /**
     * Un usuario abrió un ticket de soporte ("Hablar con el admin").
     * Datos: {@link TicketCreado}. Lo emite {@code SoporteService.crear} DESPUÉS de guardar el ticket; el listener
     * {@code SoporteListener} le manda el correo al admin.
     */
    public static final String SOPORTE_TICKET_CREADO = "soporte.ticket_creado";

    /**
     * El admin respondió un ticket y quedó {@code resuelto}.
     * Datos: {@link TicketRespondido}. Lo emite {@code SoporteService.responder}; el listener {@code SoporteListener}
     * avisa al usuario (socket + push) y le envía la respuesta a su correo.
     */
    public static final String SOPORTE_TICKET_RESPONDIDO = "soporte.ticket_respondido";

    /**
     * Datos de {@link #SOPORTE_TICKET_CREADO}. Nunca lleva email ni teléfono del usuario.
     *
     * @param ticketId  id de la fila en {@code support_tickets}
     * @param userId    usuario que escribió
     * @param username  su nombre de usuario
     * @param categoria pregunta | sugerencia | bug | cuenta | otro
     * @param asunto    asunto ya limpio
     * @param mensaje   mensaje ya limpio
     */
    public record TicketCreado(int ticketId, int userId, String username, String categoria, String asunto, String mensaje) {}

    /**
     * Datos de {@link #SOPORTE_TICKET_RESPONDIDO}.
     *
     * @param ticketId  id de la fila en {@code support_tickets}
     * @param userId    usuario que abrió el ticket (a quien se le avisa)
     * @param username  su nombre de usuario (saludo del correo)
     * @param categoria categoría del ticket
     * @param asunto    asunto original
     * @param respuesta lo que respondió el admin
     */
    public record TicketRespondido(int ticketId, int userId, String username, String categoria, String asunto, String respuesta) {}

    // ═════════════════════════════════════════════
    // EVENTOS DE EVIDENCIAS DE PAGO (roadmap 7)
    // ═════════════════════════════════════════════

    /**
     * Un admin publicó la evidencia (comprobante) de un retiro pagado.
     * Datos: {@link EvidenciaPublicada}. Lo emite {@code EvidenciaPagoService.publicar} DESPUÉS de guardarla; el
     * listener {@code EvidenciaPagoListener} la reparte a todos los conectados (canal «pagos» del chat) y le avisa
     * por push a quien recibió el pago.
     */
    public static final String PAGOS_EVIDENCIA_PUBLICADA = "pagos.evidencia_publicada";

    /**
     * Datos de {@link #PAGOS_EVIDENCIA_PUBLICADA}. // REVIEW-MONEY (el monto es el de la transacción, no el del cliente)
     *
     * @param evidenciaId   id de la fila en {@code payment_evidences}
     * @param transaccionId retiro al que corresponde (tabla {@code transactions})
     * @param userId        a quien se le pagó
     * @param username      su nombre de usuario
     * @param adminUsername admin que subió la imagen
     * @param monto         monto del retiro
     * @param metodo        método del retiro (nequi, etc.)
     * @param nota          nota opcional del admin, ya limpia (puede ser "")
     * @param imagen        data URI base64 ya validada
     * @param fecha         fecha de publicación (ISO-8601)
     */
    public record EvidenciaPublicada(int evidenciaId, int transaccionId, int userId, String username,
                                     String adminUsername, java.math.BigDecimal monto, String metodo, String nota,
                                     String imagen, String fecha) {}

    // ═════════════════════════════════════════════
    // EVENTOS DE CHAT DE VOZ (roadmap 84)
    // ═════════════════════════════════════════════

    /**
     * Se creó una sala privada al emparejar a dos jugadores (antes de comenzar la partida).
     * Datos: {@link SalaPartidaCreada}. Lo emite {@code SocketHandler} justo después de avisar
     * {@code partida_encontrada}; {@code VozListener} prepara el canal de voz de Discord si algún jugador vinculó su
     * cuenta para que puedan hablar también durante el chat privado de negociación.
     */
    public static final String MATCH_ROOM_CREATED = "match.room_created";

    /**
     * Datos de {@link #MATCH_ROOM_CREATED}.
     *
     * @param salaId        identificador de la sala en {@code active_matches}
     * @param participantes ids de los dos jugadores. Lista inmutable
     */
    public record SalaPartidaCreada(String salaId, List<Integer> participantes) {
        public SalaPartidaCreada {
            participantes = List.copyOf(participantes);
        }
    }

    /**
     * Una sala privada se canceló antes de comenzar la partida (botón salir o abandono en negociación).
     * Datos: {@link SalaPartidaCancelada}. {@code VozListener} cierra el canal de voz si se había creado.
     */
    public static final String MATCH_ROOM_CANCELLED = "match.room_cancelled";

    public record SalaPartidaCancelada(String salaId) {}

    /**
     * Una partida empezó: los dos jugadores aceptaron, ya se cobró el monto y la fila de {@code matches} existe.
     * Datos: {@link PartidaIniciada}. Lo emite {@code SocketHandler} justo después de avisar {@code juego_iniciado};
     * el listener {@code VozListener} reutiliza el canal de voz de la sala privada o lo prepara si aún no existía.
     * El canal se borra con {@link #MATCH_FINISHED} (o, si la partida termina en disputa o se alarga, con la limpieza
     * periódica de {@code VozDiscordService}).
     */
    public static final String MATCH_STARTED = "match.started";

    /**
     * Datos de {@link #MATCH_STARTED}.
     *
     * @param matchId       id de la partida en la tabla {@code matches}
     * @param participantes ids de los dos jugadores. Lista inmutable
     */
    public record PartidaIniciada(int matchId, List<Integer> participantes) {
        public PartidaIniciada {
            participantes = List.copyOf(participantes);
        }
    }

    /**
     * Un jugador pidió abrir o vincular Discord mientras está en una sala privada de negociación.
     * Datos: {@link AperturaDiscordSala}. {@code TemporizadorSalaService} activa su exención única de desconexión.
     */
    public static final String VOICE_DISCORD_OPENED = "voice.discord_opened";

    public record AperturaDiscordSala(int userId, String salaId) {}

    /**
     * Se registró una solicitud de recarga o retiro pendiente de aprobación o pago.
     * Datos: {@link TransaccionPendiente}.
     */
    public static final String TRANSACCION_PENDIENTE_CREADA = "finance.transaction_pending";

    public record TransaccionPendiente(
            int transactionId,
            int userId,
            String username,
            String tipo,
            String metodo,
            BigDecimal monto,
            String referencia
    ) {}

    /**
     * Una transacción financiera (recarga o retiro) fue aprobada, completada o rechazada.
     * Datos: {@link TransaccionProcesada}.
     */
    public static final String TRANSACCION_PROCESADA = "finance.transaction_processed";

    public record TransaccionProcesada(
            int transactionId,
            int userId,
            String username,
            String tipo,
            String metodo,
            BigDecimal monto,
            String accion,
            String referencia
    ) {}

    /**
     * El administrador principal registró un retiro de sus ganancias acumuladas disponibles.
     * Datos: {@link RetiroGananciaAdmin}.
     */
    public static final String ADMIN_PROFIT_WITHDRAWN = "admin.profit_withdrawn";

    // REVIEW-MONEY
    public record RetiroGananciaAdmin(
            int retiroId,
            int adminId,
            BigDecimal monto,
            BigDecimal disponibleRestante,
            String nota
    ) {}
}
