package com.torneosflash.servicio;

import com.torneosflash.eventos.EventBus;
import com.torneosflash.eventos.Eventos;

import java.math.BigDecimal;
import java.text.NumberFormat;
import java.util.Locale;

/**
 * Listener del {@link EventBus} que dispara un correo con la nueva distribución actual
 * cada vez que cambia un saldo o pozo en la plataforma.
 */
public final class DistribucionCorreoListener {
    private final DistribucionCorreoService servicio;

    public DistribucionCorreoListener(DistribucionCorreoService servicio) {
        this.servicio = servicio;
    }

    public void registrar(EventBus bus) {
        if (bus == null || servicio == null) return;
        bus.on(Eventos.MATCH_FINISHED, "correo-dist-match", this::alFinalizarPartida);
        bus.on(Eventos.LEADERBOARD_CUT_COMPLETED, "correo-dist-ranking", this::alCerrarRanking);
        bus.on(Eventos.RAFFLE_CREATED, "correo-dist-sorteo-creado", this::alCrearSorteo);
        bus.on(Eventos.RAFFLE_FINISHED, "correo-dist-sorteo-fin", this::alFinalizarSorteo);
        bus.on(Eventos.RAFFLE_CANCELLED, "correo-dist-sorteo-cancelado", this::alCancelarSorteo);
        bus.on(Eventos.ADMIN_PROFIT_WITHDRAWN, "correo-dist-retiro-admin", this::alRetirarGananciaAdmin);
        bus.on(Eventos.WALLET_DEPOSITED, "correo-dist-deposito", this::alDepositar);
        bus.on(Eventos.TRANSACCION_PROCESADA, "correo-dist-retiro-usuario", this::alProcesarTransaccion);
    }

    private void alFinalizarPartida(EventBus.Evento evento) {
        Eventos.PartidaFinalizada p = evento.datos(Eventos.PartidaFinalizada.class);
        if (p == null) return;
        servicio.enviarNuevaDistribucionAsync("Partida #" + p.matchId() + " finalizada");
    }

    private void alCerrarRanking(EventBus.Evento evento) {
        Eventos.CorteLeaderboard c = evento.datos(Eventos.CorteLeaderboard.class);
        if (c == null) return;
        servicio.enviarNuevaDistribucionAsync("Corte de ranking (" + c.periodo() + ")");
    }

    private void alCrearSorteo(EventBus.Evento evento) {
        Eventos.SorteoCreado s = evento.datos(Eventos.SorteoCreado.class);
        if (s == null) return;
        servicio.enviarNuevaDistribucionAsync("Sorteo creado (" + s.nombre() + ")");
    }

    private void alFinalizarSorteo(EventBus.Evento evento) {
        Eventos.SorteoFinalizado s = evento.datos(Eventos.SorteoFinalizado.class);
        if (s == null) return;
        servicio.enviarNuevaDistribucionAsync("Sorteo finalizado (" + s.nombre() + ")");
    }

    private void alCancelarSorteo(EventBus.Evento evento) {
        Eventos.SorteoCancelado s = evento.datos(Eventos.SorteoCancelado.class);
        if (s == null) return;
        servicio.enviarNuevaDistribucionAsync("Sorteo cancelado (" + s.nombre() + ")");
    }

    private void alRetirarGananciaAdmin(EventBus.Evento evento) {
        Eventos.RetiroGananciaAdmin r = evento.datos(Eventos.RetiroGananciaAdmin.class);
        if (r == null) return;
        servicio.enviarNuevaDistribucionAsync("Retiro de ganancias admin ($" + formatoCop(r.monto()) + ")");
    }

    private void alDepositar(EventBus.Evento evento) {
        Eventos.MovimientoWallet mov = evento.datos(Eventos.MovimientoWallet.class);
        if (mov == null || mov.tipo() != Eventos.TipoMovimiento.DEPOSITO) return;
        servicio.enviarNuevaDistribucionAsync("Recarga acreditada ($" + formatoCop(mov.monto()) + ")");
    }

    private void alProcesarTransaccion(EventBus.Evento evento) {
        Eventos.TransaccionProcesada tx = evento.datos(Eventos.TransaccionProcesada.class);
        if (tx == null) return;
        if ("retiro".equalsIgnoreCase(tx.tipo()) && "completado".equalsIgnoreCase(tx.accion())) {
            servicio.enviarNuevaDistribucionAsync("Retiro enviado a jugador ($" + formatoCop(tx.monto()) + ")");
        }
    }

    private static String formatoCop(BigDecimal m) {
        if (m == null) return "0";
        NumberFormat nf = NumberFormat.getNumberInstance(Locale.forLanguageTag("es-CO"));
        nf.setMinimumFractionDigits(0);
        nf.setMaximumFractionDigits(2);
        return nf.format(m);
    }
}
