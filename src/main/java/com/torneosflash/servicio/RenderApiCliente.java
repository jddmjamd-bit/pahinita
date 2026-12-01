package com.torneosflash.servicio;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.torneosflash.config.AppConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;

/**
 * Cliente HTTP de solo lectura de la API de Render, usado únicamente para consultar cuándo se creó y cuándo expira
 * una base PostgreSQL (plan gratuito). Consulta el panel de administración de Render, no la base en sí, así que
 * funciona aunque la base esté suspendida.
 *
 * <ul>
 *   <li><b>Degradación elegante:</b> sin {@code RENDER_API_KEY} queda desactivado y el resto de la app no cambia.</li>
 *   <li><b>Acotado:</b> timeout de conexión de 10 s y de petición de 15 s; reintenta solo ante 5xx, con espera creciente.</li>
 *   <li><b>Clave segura:</b> la API key va en la cabecera {@code Authorization} y nunca se escribe en el log.
 *       Los ids de base ya vienen validados por {@link AppConfig} (lista blanca {@code dpg-...}), por eso es seguro
 *       concatenarlos en la URL.</li>
 * </ul>
 */
public class RenderApiCliente {
    private static final Logger logger = LoggerFactory.getLogger(RenderApiCliente.class);

    private static final String URL_BASES_POSTGRES = "https://api.render.com/v1/postgres/";
    private static final Duration TIMEOUT_CONEXION = Duration.ofSeconds(10);
    private static final Duration TIMEOUT_PETICION = Duration.ofSeconds(15);
    /** Intentos totales ante un fallo transitorio (5xx o red). */
    private static final int MAX_INTENTOS = 3;
    /** Espera antes del reintento n = n x esto (1 s, luego 2 s). */
    private static final long ESPERA_REINTENTO_MS = 1000;

    /**
     * Datos de una base que interesan para el aviso. {@code expiraEn} es {@code null} cuando Render no informa
     * expiración (por ejemplo, una base de pago).
     */
    public record InfoBaseDatos(String id, String nombre, String plan, String estado,
                                Instant creadaEn, Instant expiraEn, boolean suspendida) {}

    /** Fallo al consultar Render. El mensaje es seguro de escribir en el log (no contiene la API key). */
    public static class RenderException extends Exception {
        public RenderException(String mensaje) {
            super(mensaje);
        }
    }

    private final HttpClient http;
    private final String apiKey;
    private final boolean disponible;

    public RenderApiCliente(AppConfig config) {
        this.apiKey = config.getRenderApiKey();
        this.http = HttpClient.newBuilder().connectTimeout(TIMEOUT_CONEXION).build();
        this.disponible = !apiKey.isEmpty();
        if (!disponible) {
            logger.info("⚠️ Cliente de la API de Render desactivado: define RENDER_API_KEY y RENDER_DB_IDS para recibir avisos de expiración de la base");
        }
    }

    /** false si falta la API key: el monitoreo queda desactivado sin afectar al resto de la app. */
    public boolean isDisponible() {
        return disponible;
    }

    /**
     * Consulta una base por su id ({@code dpg-...}).
     *
     * @throws RenderException si no hay API key, Render rechaza la clave, la base no existe, hay un fallo de red
     *                         tras los reintentos o la respuesta no se puede interpretar
     */
    public InfoBaseDatos consultarBaseDatos(String id) throws RenderException {
        if (!disponible) {
            throw new RenderException("RENDER_API_KEY no está configurada");
        }
        HttpRequest peticion = HttpRequest.newBuilder()
                .uri(URI.create(URL_BASES_POSTGRES + id))
                .timeout(TIMEOUT_PETICION)
                .header("Authorization", "Bearer " + apiKey)
                .header("Accept", "application/json")
                .GET()
                .build();

        HttpResponse<String> respuesta = null;
        for (int intento = 1; intento <= MAX_INTENTOS; intento++) {
            try {
                respuesta = http.send(peticion, HttpResponse.BodyHandlers.ofString());
            } catch (IOException e) {
                if (intento == MAX_INTENTOS) {
                    throw new RenderException("Fallo de red consultando la API de Render ("
                            + e.getClass().getSimpleName() + ")");
                }
                esperarReintento(intento);
                continue;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RenderException("Consulta a la API de Render interrumpida");
            }
            if (respuesta.statusCode() >= 500 && intento < MAX_INTENTOS) {
                esperarReintento(intento);
                continue;
            }
            break;
        }

        int estado = respuesta.statusCode();
        if (estado == 401 || estado == 403) {
            throw new RenderException("Render rechazó la API key (HTTP " + estado + "); revisa RENDER_API_KEY");
        }
        if (estado == 404) {
            throw new RenderException("Render no encontró la base " + id
                    + " (HTTP 404); revisa RENDER_DB_IDS o si ya fue eliminada");
        }
        if (estado != 200) {
            throw new RenderException("Render respondió HTTP " + estado);
        }
        try {
            JsonElement raiz = JsonParser.parseString(respuesta.body());
            if (!raiz.isJsonObject()) {
                throw new RenderException("Respuesta inesperada de Render (no es un objeto JSON)");
            }
            return interpretar(id, raiz.getAsJsonObject());
        } catch (JsonParseException e) {
            throw new RenderException("Respuesta de Render ilegible (JSON inválido)");
        }
    }

    /**
     * Extrae los datos de la respuesta de Render. Acepta el objeto plano ({@code GET /postgres/{id}}) y el envuelto
     * en {@code "postgres"} (forma del listado), y tolera campos ausentes.
     */
    static InfoBaseDatos interpretar(String id, JsonObject raiz) {
        JsonObject datos = raiz.has("postgres") && raiz.get("postgres").isJsonObject()
                ? raiz.getAsJsonObject("postgres")
                : raiz;
        return new InfoBaseDatos(
                id,
                texto(datos, "name"),
                texto(datos, "plan"),
                texto(datos, "status"),
                instante(datos, "createdAt"),
                instante(datos, "expiresAt"),
                suspendida(datos));
    }

    private static String texto(JsonObject datos, String campo) {
        JsonElement valor = datos.get(campo);
        if (valor == null || !valor.isJsonPrimitive()) return "";
        return valor.getAsString().trim();
    }

    /** Fecha RFC 3339 de Render ({@code 2026-11-01T12:00:00.123Z}); {@code null} si falta o es ilegible. */
    private static Instant instante(JsonObject datos, String campo) {
        String valor = texto(datos, campo);
        if (valor.isEmpty()) return null;
        try {
            return OffsetDateTime.parse(valor).toInstant();
        } catch (DateTimeParseException e) {
            logger.warn("Fecha ilegible en el campo {} de la respuesta de Render", campo);
            return null;
        }
    }

    /** Render informa {@code "suspended"} / {@code "not_suspended"}; se tolera también un booleano. */
    private static boolean suspendida(JsonObject datos) {
        JsonElement valor = datos.get("suspended");
        if (valor == null || !valor.isJsonPrimitive()) return false;
        if (valor.getAsJsonPrimitive().isBoolean()) return valor.getAsBoolean();
        return "suspended".equalsIgnoreCase(valor.getAsString().trim());
    }

    private static void esperarReintento(int intento) throws RenderException {
        try {
            Thread.sleep(ESPERA_REINTENTO_MS * intento);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RenderException("Consulta a la API de Render interrumpida");
        }
    }
}
