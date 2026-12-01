package com.torneosflash.servicio;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.torneosflash.config.AppConfig;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Aviso de expiración de bases Render: lógica de fechas, lectura de la respuesta de Render, un aviso por día y config. */
class ExpiracionBaseDatosServiceTest {

    private static final String ID = "dpg-abc123def456ghi789jk-a";
    private static final Instant CREADA = Instant.parse("2026-11-01T12:00:00Z");
    private static final Instant AHORA_BASE = Instant.parse("2026-11-29T12:00:00Z"); // día 28 de un plan de 30

    private static RenderApiCliente.InfoBaseDatos base(String plan, Instant creada, Instant expira) {
        return new RenderApiCliente.InfoBaseDatos(ID, "torneos-db", plan, "available", creada, expira, false);
    }

    /** Reloj que se puede adelantar entre revisiones para simular el paso de los días. */
    private static final class RelojManual extends Clock {
        private final AtomicReference<Instant> ahora;

        RelojManual(Instant inicio) {
            this.ahora = new AtomicReference<>(inicio);
        }

        void avanzar(Duration duracion) {
            ahora.updateAndGet(actual -> actual.plus(duracion));
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("America/Bogota");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return ahora.get();
        }
    }

    private record Envio(String destino, String asunto, String cuerpo) {}

    private static ExpiracionBaseDatosService servicio(RenderApiCliente.InfoBaseDatos info, RelojManual reloj,
                                                       List<Envio> enviados, boolean correoHabilitado) {
        return new ExpiracionBaseDatosService(List.of(ID), 2, "admin@ejemplo.com", "https://torneos.example/",
                true, id -> info, (destino, asunto, cuerpo) -> enviados.add(new Envio(destino, asunto, cuerpo)),
                correoHabilitado, reloj);
    }

    // ---------- Cálculo de la expiración ----------

    @Test
    void avisaCuandoFaltanDosDiasOMenosYNoAntes() {
        Instant expira = CREADA.plus(Duration.ofDays(30));

        ExpiracionBaseDatosService.Evaluacion tresDias =
                ExpiracionBaseDatosService.evaluar(base("free", CREADA, expira), expira.minus(Duration.ofDays(3)), 2);
        ExpiracionBaseDatosService.Evaluacion dosDias =
                ExpiracionBaseDatosService.evaluar(base("free", CREADA, expira), expira.minus(Duration.ofDays(2)), 2);
        ExpiracionBaseDatosService.Evaluacion casiDosDias =
                ExpiracionBaseDatosService.evaluar(base("free", CREADA, expira),
                        expira.minus(Duration.ofDays(2)).plus(Duration.ofHours(5)), 2);
        ExpiracionBaseDatosService.Evaluacion unDia =
                ExpiracionBaseDatosService.evaluar(base("free", CREADA, expira), expira.minus(Duration.ofDays(1)), 2);

        assertAll(
                () -> assertEquals(3, tresDias.diasRestantes()),
                () -> assertFalse(tresDias.debeAvisar()),
                () -> assertEquals(2, dosDias.diasRestantes()),
                () -> assertTrue(dosDias.debeAvisar()),
                // 1 día y 19 horas se redondea a 2: ya se avisa (equivale a ~28 días de un plan de 30)
                () -> assertEquals(2, casiDosDias.diasRestantes()),
                () -> assertTrue(casiDosDias.debeAvisar()),
                () -> assertEquals(1, unDia.diasRestantes()),
                () -> assertTrue(unDia.debeAvisar()),
                () -> assertFalse(unDia.expirada())
        );
    }

    @Test
    void marcaComoExpiradaYSigueAvisando() {
        Instant expira = CREADA.plus(Duration.ofDays(30));

        ExpiracionBaseDatosService.Evaluacion justoAhora =
                ExpiracionBaseDatosService.evaluar(base("free", CREADA, expira), expira, 2);
        ExpiracionBaseDatosService.Evaluacion hace3Dias =
                ExpiracionBaseDatosService.evaluar(base("free", CREADA, expira), expira.plus(Duration.ofDays(3)), 2);

        assertAll(
                () -> assertTrue(justoAhora.expirada()),
                () -> assertTrue(justoAhora.debeAvisar()),
                () -> assertTrue(hace3Dias.expirada()),
                () -> assertTrue(hace3Dias.debeAvisar()),
                () -> assertEquals(-3, hace3Dias.diasRestantes())
        );
    }

    @Test
    void sinExpiresAtEstimaCreacionMasTreintaDiasSoloEnPlanGratis() {
        ExpiracionBaseDatosService.Evaluacion gratis =
                ExpiracionBaseDatosService.evaluar(base("free", CREADA, null), AHORA_BASE, 2);
        ExpiracionBaseDatosService.Evaluacion deLaApi =
                ExpiracionBaseDatosService.evaluar(base("free", CREADA, CREADA.plus(Duration.ofDays(45))), AHORA_BASE, 2);

        assertAll(
                () -> assertNotNull(gratis),
                () -> assertEquals(CREADA.plus(Duration.ofDays(30)), gratis.expiraEn()),
                () -> assertEquals(2, gratis.diasRestantes()),
                () -> assertTrue(gratis.debeAvisar()),
                // La fecha que informa Render manda sobre la estimación
                () -> assertEquals(CREADA.plus(Duration.ofDays(45)), deLaApi.expiraEn()),
                () -> assertFalse(deLaApi.debeAvisar())
        );
    }

    @Test
    void unaBaseDePagoSinFechaDeExpiracionNoGeneraAvisosFalsos() {
        assertAll(
                () -> assertNull(ExpiracionBaseDatosService.evaluar(base("basic_256mb", CREADA, null), AHORA_BASE, 2)),
                () -> assertNull(ExpiracionBaseDatosService.evaluar(base("", CREADA, null), AHORA_BASE, 2)),
                () -> assertNull(ExpiracionBaseDatosService.evaluar(base("free", null, null), AHORA_BASE, 2))
        );
    }

    // ---------- Lectura de la respuesta de Render ----------

    @Test
    void interpretaLaRespuestaPlanaDeRender() {
        JsonObject json = JsonParser.parseString("""
                {"id":"dpg-abc123def456ghi789jk-a","name":"torneos-db","plan":"free","status":"available",
                 "suspended":"not_suspended","createdAt":"2026-11-01T12:00:00.123456Z",
                 "expiresAt":"2026-12-01T12:00:00Z"}""").getAsJsonObject();

        RenderApiCliente.InfoBaseDatos info = RenderApiCliente.interpretar(ID, json);

        assertAll(
                () -> assertEquals("torneos-db", info.nombre()),
                () -> assertEquals("free", info.plan()),
                () -> assertEquals("available", info.estado()),
                () -> assertFalse(info.suspendida()),
                () -> assertEquals(Instant.parse("2026-11-01T12:00:00.123456Z"), info.creadaEn()),
                () -> assertEquals(Instant.parse("2026-12-01T12:00:00Z"), info.expiraEn())
        );
    }

    @Test
    void interpretaLaRespuestaEnvueltaEnPostgresYFechasConOffset() {
        JsonObject json = JsonParser.parseString("""
                {"postgres":{"name":"otra-db","plan":"free","suspended":"suspended",
                 "createdAt":"2026-11-01T07:00:00-05:00","expiresAt":"2026-12-01T07:00:00-05:00"},
                 "cursor":"x"}""").getAsJsonObject();

        RenderApiCliente.InfoBaseDatos info = RenderApiCliente.interpretar(ID, json);

        assertAll(
                () -> assertEquals("otra-db", info.nombre()),
                () -> assertTrue(info.suspendida()),
                () -> assertEquals(Instant.parse("2026-11-01T12:00:00Z"), info.creadaEn()),
                () -> assertEquals(Instant.parse("2026-12-01T12:00:00Z"), info.expiraEn())
        );
    }

    @Test
    void toleraCamposAusentesOFechasIlegiblesSinFallar() {
        JsonObject json = JsonParser.parseString("""
                {"name":"solo-nombre","createdAt":"no es una fecha","expiresAt":null}""").getAsJsonObject();

        RenderApiCliente.InfoBaseDatos info = RenderApiCliente.interpretar(ID, json);

        assertAll(
                () -> assertEquals("solo-nombre", info.nombre()),
                () -> assertEquals("", info.plan()),
                () -> assertNull(info.creadaEn()),
                () -> assertNull(info.expiraEn()),
                () -> assertFalse(info.suspendida())
        );
    }

    // ---------- Envío del aviso ----------

    @Test
    void enviaUnSoloCorreoPorDiaYVuelveAAvisarAlDiaSiguiente() {
        List<Envio> enviados = new ArrayList<>();
        RelojManual reloj = new RelojManual(AHORA_BASE);
        ExpiracionBaseDatosService servicio =
                servicio(base("free", CREADA, CREADA.plus(Duration.ofDays(30))), reloj, enviados, true);

        servicio.revisarTodas();
        servicio.revisarTodas(); // mismo día: no repite
        assertEquals(1, enviados.size());

        reloj.avanzar(Duration.ofDays(1));
        servicio.revisarTodas(); // día siguiente: recordatorio
        assertEquals(2, enviados.size());

        Envio primero = enviados.get(0);
        assertAll(
                () -> assertEquals("admin@ejemplo.com", primero.destino()),
                () -> assertTrue(primero.asunto().contains("torneos-db")),
                () -> assertTrue(primero.asunto().contains("expira en 2 día(s)")),
                () -> assertTrue(primero.cuerpo().contains(ID)),
                () -> assertTrue(primero.cuerpo().contains("https://torneos.example/admin-db")),
                // No se filtra ninguna credencial ni URL de conexión
                () -> assertFalse(primero.cuerpo().contains("postgres://"))
        );
    }

    @Test
    void noEnviaNadaMientrasFalteMasDeLoConfigurado() {
        List<Envio> enviados = new ArrayList<>();
        RelojManual reloj = new RelojManual(CREADA.plus(Duration.ofDays(10)));
        ExpiracionBaseDatosService servicio =
                servicio(base("free", CREADA, CREADA.plus(Duration.ofDays(30))), reloj, enviados, true);

        servicio.revisarTodas();

        assertTrue(enviados.isEmpty());
    }

    @Test
    void siYaExpiroElAsuntoLoDiceYSigueAvisando() {
        List<Envio> enviados = new ArrayList<>();
        RelojManual reloj = new RelojManual(CREADA.plus(Duration.ofDays(32)));
        ExpiracionBaseDatosService servicio =
                servicio(base("free", CREADA, CREADA.plus(Duration.ofDays(30))), reloj, enviados, true);

        servicio.revisarTodas();

        assertEquals(1, enviados.size());
        assertAll(
                () -> assertTrue(enviados.get(0).asunto().contains("ya expiró")),
                () -> assertTrue(enviados.get(0).cuerpo().contains("Días restantes: 0"))
        );
    }

    @Test
    void sinCorreoConfiguradoNoEnvia() {
        List<Envio> enviados = new ArrayList<>();
        RelojManual reloj = new RelojManual(AHORA_BASE);
        ExpiracionBaseDatosService sinCorreo =
                servicio(base("free", CREADA, CREADA.plus(Duration.ofDays(30))), reloj, enviados, false);

        sinCorreo.revisarTodas();

        assertTrue(enviados.isEmpty());
    }

    @Test
    void siRenderFallaNoLanzaNiEnviaNada() {
        List<Envio> enviados = new ArrayList<>();
        ExpiracionBaseDatosService servicio = new ExpiracionBaseDatosService(List.of(ID), 2, "admin@ejemplo.com",
                "https://torneos.example", true,
                id -> { throw new RenderApiCliente.RenderException("Render respondió HTTP 503"); },
                (destino, asunto, cuerpo) -> enviados.add(new Envio(destino, asunto, cuerpo)),
                true, new RelojManual(AHORA_BASE));

        servicio.revisarTodas();

        assertTrue(enviados.isEmpty());
    }

    @Test
    void desactivadoNoConsultaNada() {
        List<Envio> enviados = new ArrayList<>();
        ExpiracionBaseDatosService servicio = new ExpiracionBaseDatosService(List.of(ID), 2, "admin@ejemplo.com",
                "https://torneos.example", false,
                id -> { throw new AssertionError("no debe consultar Render si está desactivado"); },
                (destino, asunto, cuerpo) -> enviados.add(new Envio(destino, asunto, cuerpo)),
                true, new RelojManual(AHORA_BASE));

        servicio.revisarTodas();

        assertAll(() -> assertFalse(servicio.isHabilitado()), () -> assertTrue(enviados.isEmpty()));
    }

    // ---------- Configuración (AppConfig) ----------

    @Test
    void configuracionPorDefectoDejaElMonitoreoDesactivado() {
        AppConfig config = new AppConfig(Map.of());

        assertAll(
                () -> assertEquals("", config.getRenderApiKey()),
                () -> assertTrue(config.getRenderDbIds().isEmpty()),
                () -> assertEquals(2, config.getRenderDbAvisoDias()),
                () -> assertEquals(6, config.getRenderDbRevisionHoras()),
                () -> assertFalse(config.hasRenderDbMonitor())
        );
    }

    @Test
    void configuracionValidaIdsDeBaseYUsaElCorreoDeSoporteComoRespaldo() {
        Logger logAppConfig = (Logger) LoggerFactory.getLogger(AppConfig.class);
        Level nivelAnterior = logAppConfig.getLevel();
        logAppConfig.setLevel(Level.OFF); // los errores de validación son esperados en esta prueba
        try {
            AppConfig config = new AppConfig(Map.of(
                    "RENDER_API_KEY", "  rnd_clave_de_prueba  ",
                    "RENDER_DB_IDS", ID + ", dpg-otra1234567890abcdef-a, ../secreto, " + ID + ",,",
                    "RENDER_DB_AVISO_DIAS", "5",
                    "RENDER_DB_REVISION_HORAS", "99", // fuera de rango: vuelve al default
                    "SOPORTE_ADMIN_EMAIL", "soporte@ejemplo.com"));

            AppConfig conAlerta = new AppConfig(Map.of(
                    "RENDER_DB_ALERTA_EMAIL", "alertas@ejemplo.com",
                    "SOPORTE_ADMIN_EMAIL", "soporte@ejemplo.com"));

            assertAll(
                    () -> assertEquals("rnd_clave_de_prueba", config.getRenderApiKey()),
                    // Se descartan el id con ruta, el repetido y los vacíos
                    () -> assertEquals(List.of(ID, "dpg-otra1234567890abcdef-a"), config.getRenderDbIds()),
                    () -> assertEquals(5, config.getRenderDbAvisoDias()),
                    () -> assertEquals(6, config.getRenderDbRevisionHoras()),
                    () -> assertEquals("soporte@ejemplo.com", config.getRenderDbAlertaEmail()),
                    () -> assertTrue(config.hasRenderDbMonitor()),
                    () -> assertEquals("alertas@ejemplo.com", conAlerta.getRenderDbAlertaEmail()),
                    // Sin API key o sin ids válidos no hay monitoreo
                    () -> assertFalse(new AppConfig(Map.of("RENDER_API_KEY", "rnd_x")).hasRenderDbMonitor()),
                    () -> assertFalse(new AppConfig(Map.of("RENDER_DB_IDS", ID)).hasRenderDbMonitor())
            );
        } finally {
            logAppConfig.setLevel(nivelAnterior);
        }
    }
}
