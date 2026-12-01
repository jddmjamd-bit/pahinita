package com.torneosflash.servicio;

import com.torneosflash.config.AppConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;

/**
 * Avisa por correo cuando una base PostgreSQL del plan gratuito de Render está por expirar.
 *
 * <p>Consulta la API de Render ({@link RenderApiCliente}) con los ids de {@code RENDER_DB_IDS}, calcula cuántos días
 * faltan para {@code expiresAt} y, cuando faltan {@code RENDER_DB_AVISO_DIAS} (default 2) o menos —o ya expiró—,
 * manda un correo al administrador con {@link CorreoServicio}. Equivale a avisar a los 28 días de un plan de 30.
 *
 * <ul>
 *   <li><b>Una vez al día por base:</b> mientras la base siga en riesgo se repite el aviso como máximo una vez por
 *       día calendario (hora de Colombia). El control es en memoria: tras un reinicio podría repetirse un aviso ese
 *       mismo día; es preferible a no avisar.</li>
 *   <li><b>No depende de la zona de pruebas:</b> vigila infraestructura, no datos de negocio, así que se ejecuta una
 *       sola vez (hacerlo también en {@code ZONA_PRUEBA} duplicaría los correos). Para vigilar también la base de
 *       pruebas basta agregar su id a {@code RENDER_DB_IDS}.</li>
 *   <li><b>Sin datos personales:</b> el correo identifica la base por nombre e id de Render; nunca incluye
 *       credenciales ni URLs de conexión.</li>
 * </ul>
 */
public class ExpiracionBaseDatosService {
    private static final Logger logger = LoggerFactory.getLogger(ExpiracionBaseDatosService.class);

    /** Duración del plan gratuito de PostgreSQL en Render; solo se usa si la API no devuelve {@code expiresAt}. */
    static final int PLAZO_PLAN_GRATIS_DIAS = 30;
    /** Los cortes de negocio del proyecto se calculan en hora de Colombia. */
    private static final ZoneId ZONA_NEGOCIO = ZoneId.of("America/Bogota");
    private static final DateTimeFormatter FORMATO_FECHA =
            DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ZONA_NEGOCIO);
    private static final long SEGUNDOS_DIA = 86_400L;

    /** Consulta una base en Render (se sustituye en las pruebas). */
    @FunctionalInterface
    interface ConsultaBaseDatos {
        RenderApiCliente.InfoBaseDatos consultar(String id) throws RenderApiCliente.RenderException;
    }

    /** Envía un correo (se sustituye en las pruebas). */
    @FunctionalInterface
    interface EnvioCorreo {
        void enviar(String destino, String asunto, String cuerpo);
    }

    /**
     * Resultado de evaluar una base. {@code diasRestantes} se redondea hacia arriba (2 días y 3 horas = 3 días) y es
     * {@code <= 0} cuando ya expiró.
     */
    record Evaluacion(Instant expiraEn, long diasRestantes, boolean expirada, boolean debeAvisar) {}

    private final List<String> ids;
    private final int diasAviso;
    private final String destino;
    private final String appBaseUrl;
    private final boolean habilitado;
    private final ConsultaBaseDatos consulta;
    private final EnvioCorreo envio;
    private final boolean envioHabilitado;
    private final Clock reloj;
    /** Último día (hora de Colombia) en que se avisó de cada base; solo evita repetir el correo el mismo día. */
    private final Map<String, LocalDate> ultimoAviso = new ConcurrentHashMap<>();

    public ExpiracionBaseDatosService(AppConfig config, RenderApiCliente cliente, CorreoServicio correo) {
        this(config.getRenderDbIds(), config.getRenderDbAvisoDias(), config.getRenderDbAlertaEmail(),
                config.getAppBaseUrl(), config.hasRenderDbMonitor() && cliente.isDisponible(),
                cliente::consultarBaseDatos, correo::enviar, correo.isHabilitado(), Clock.system(ZONA_NEGOCIO));
    }

    ExpiracionBaseDatosService(List<String> ids, int diasAviso, String destino, String appBaseUrl,
                               boolean habilitado, ConsultaBaseDatos consulta, EnvioCorreo envio,
                               boolean envioHabilitado, Clock reloj) {
        this.ids = List.copyOf(ids);
        this.diasAviso = diasAviso;
        this.destino = destino == null ? "" : destino;
        this.appBaseUrl = appBaseUrl == null ? "" : appBaseUrl.replaceAll("/+$", "");
        this.habilitado = habilitado;
        this.consulta = consulta;
        this.envio = envio;
        this.envioHabilitado = envioHabilitado;
        this.reloj = reloj;

        if (habilitado) {
            logger.info("🗓️ Monitoreo de expiración de bases Render activo ({} base(s), aviso con {} día(s) o menos)",
                    this.ids.size(), diasAviso);
            if (!envioHabilitado || this.destino.isEmpty()) {
                logger.warn("⚠️ El monitoreo de bases Render no podrá enviar correos: configura BREVO_API_KEY y BREVO_SENDER_EMAIL");
            }
        } else {
            logger.info("⚠️ Monitoreo de expiración de bases Render desactivado: define RENDER_API_KEY y RENDER_DB_IDS");
        }
    }

    public boolean isHabilitado() {
        return habilitado;
    }

    /**
     * Revisa todas las bases configuradas. Hace HTTP externo: debe llamarse desde el pool de IO
     * ({@code Ejecutores.ejecutarIO}), nunca desde un temporizador. Nunca lanza.
     */
    public synchronized void revisarTodas() {
        if (!habilitado) return;
        for (String id : ids) {
            try {
                revisarUna(id);
            } catch (RuntimeException e) {
                logger.error("Error inesperado revisando la expiración de la base {}: {}", id, e.toString());
            }
        }
    }

    void revisarUna(String id) {
        RenderApiCliente.InfoBaseDatos info;
        try {
            info = consulta.consultar(id);
        } catch (RenderApiCliente.RenderException e) {
            logger.warn("No se pudo consultar la base {} en Render: {}", id, e.getMessage());
            return;
        }

        Evaluacion evaluacion = evaluar(info, reloj.instant(), diasAviso);
        if (evaluacion == null) {
            logger.info("Base Render '{}' ({}): plan '{}' sin fecha de expiración; no requiere aviso.",
                    info.nombre(), id, info.plan());
            return;
        }
        logger.info("Base Render '{}' ({}): expira el {} (faltan {} día(s)).",
                info.nombre(), id, FORMATO_FECHA.format(evaluacion.expiraEn()), evaluacion.diasRestantes());

        if (!evaluacion.debeAvisar()) {
            // Si el plan cambió o la fecha se alejó, un riesgo futuro vuelve a avisar desde cero.
            ultimoAviso.remove(id);
            return;
        }

        LocalDate hoy = LocalDate.now(reloj);
        if (hoy.equals(ultimoAviso.get(id))) return;
        if (!envioHabilitado || destino.isEmpty()) {
            logger.warn("La base Render '{}' ({}) expira en {} día(s) pero no hay correo configurado para avisar.",
                    info.nombre(), id, evaluacion.diasRestantes());
            return;
        }

        envio.enviar(destino, construirAsunto(info, evaluacion), construirCuerpo(info, evaluacion));
        ultimoAviso.put(id, hoy);
        logger.warn("Aviso de expiración enviado: base Render '{}' ({}), faltan {} día(s).",
                info.nombre(), id, evaluacion.diasRestantes());
    }

    /**
     * Calcula la expiración de una base. Usa {@code expiresAt} de Render; si no viene y el plan es {@code free},
     * estima creación + 30 días. Devuelve {@code null} si la base no expira (por ejemplo, plan de pago) o si no hay
     * fechas suficientes: nunca se adivina para no mandar avisos falsos.
     */
    static Evaluacion evaluar(RenderApiCliente.InfoBaseDatos info, Instant ahora, int diasAviso) {
        Instant expiraEn = info.expiraEn();
        if (expiraEn == null && "free".equalsIgnoreCase(info.plan()) && info.creadaEn() != null) {
            expiraEn = info.creadaEn().plus(Duration.ofDays(PLAZO_PLAN_GRATIS_DIAS));
        }
        if (expiraEn == null) return null;

        long segundos = Duration.between(ahora, expiraEn).getSeconds();
        // Techo de segundos / día, correcto también para valores negativos (ya expiró).
        long diasRestantes = Math.floorDiv(segundos + SEGUNDOS_DIA - 1, SEGUNDOS_DIA);
        boolean expirada = segundos <= 0;
        return new Evaluacion(expiraEn, diasRestantes, expirada, diasRestantes <= diasAviso);
    }

    private String construirAsunto(RenderApiCliente.InfoBaseDatos info, Evaluacion evaluacion) {
        String nombre = nombreVisible(info);
        if (evaluacion.expirada()) {
            return "⚠️ La base de datos '" + nombre + "' de Render ya expiró";
        }
        return "⚠️ La base de datos '" + nombre + "' de Render expira en " + evaluacion.diasRestantes() + " día(s)";
    }

    private String construirCuerpo(RenderApiCliente.InfoBaseDatos info, Evaluacion evaluacion) {
        StringBuilder cuerpo = new StringBuilder();
        cuerpo.append(evaluacion.expirada()
                ? "Tu base de datos gratuita de Render ya expiró.\n\n"
                : "Tu base de datos gratuita de Render está por expirar.\n\n");
        cuerpo.append("Base: ").append(nombreVisible(info)).append(" (").append(info.id()).append(")\n");
        cuerpo.append("Plan: ").append(vacioComoNoDisponible(info.plan())).append("\n");
        cuerpo.append("Estado: ").append(vacioComoNoDisponible(info.estado()))
                .append(info.suspendida() ? " (suspendida)" : "").append("\n");
        if (info.creadaEn() != null) {
            cuerpo.append("Creada: ").append(FORMATO_FECHA.format(info.creadaEn())).append("\n");
        }
        cuerpo.append("Expira: ").append(FORMATO_FECHA.format(evaluacion.expiraEn())).append(" (hora de Colombia)\n");
        cuerpo.append("Días restantes: ").append(Math.max(0, evaluacion.diasRestantes())).append("\n\n");

        cuerpo.append("Qué hacer:\n");
        cuerpo.append("1. Descarga un backup completo desde el panel ").append(appBaseUrl)
                .append("/admin-db mientras la base siga activa.\n");
        cuerpo.append("2. Sube la base a un plan de pago desde el dashboard de Render, o crea una base nueva y restaura el backup.\n");
        cuerpo.append("3. Si ya expiró, entra cuanto antes al dashboard de Render: la base suspendida se conserva solo durante un periodo de gracia limitado y después se elimina.\n\n");
        cuerpo.append("Este aviso se repite una vez al día hasta que la base deje de estar en riesgo.");
        return cuerpo.toString();
    }

    private static String nombreVisible(RenderApiCliente.InfoBaseDatos info) {
        return info.nombre().isEmpty() ? info.id() : info.nombre();
    }

    private static String vacioComoNoDisponible(String valor) {
        return valor == null || valor.isBlank() ? "No disponible" : valor;
    }
}
