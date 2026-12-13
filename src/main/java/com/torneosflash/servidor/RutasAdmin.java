package com.torneosflash.servidor;

import com.google.gson.*;
import com.torneosflash.config.AppConfig;
import com.torneosflash.servicio.AdminService;
import com.torneosflash.servicio.DistribucionCorreoService;
import com.torneosflash.servicio.RecargaBrebAutoService;
import com.torneosflash.servicio.ServicioException;
import io.javalin.Javalin;

import static com.torneosflash.servidor.RutasAuth.*;

/**
 * Rutas de administración: transacciones, disputas, stats, fix-status y control de la zona de pruebas.
 *
 * A3: solo parsean el request y llaman a {@link AdminService}.
 *
 * S3: el acceso lo controla {@link AdminMiddleware} (sesión JWT + rol admin leído de la BD) para todo
 * {@code /api/admin/*}, {@code /api/deposit}, {@code /api/upload} y {@code /check-ip}.
 * La ruta {@code /secret-admin/{username}} y la ruta GET {@code /admin-fix-status/...} (vulnerable a CSRF por ser GET)
 * fueron eliminadas: para resetear el estado de un jugador se usa {@code POST /api/admin/fix-status}.
 */
public class RutasAdmin {

    public static void register(Javalin app, AdminService admin, AppConfig config) {
        register(app, admin, config, null, null);
    }

    public static void register(Javalin app, AdminService admin, AppConfig config,
                                DistribucionCorreoService distribucionCorreo) {
        register(app, admin, config, distribucionCorreo, null);
    }

    public static void register(Javalin app, AdminService admin, AppConfig config,
                                DistribucionCorreoService distribucionCorreo,
                                RecargaBrebAutoService recargaBrebAuto) {

        // GET /api/admin/transactions (solo pendientes, filtradas según rol)
        app.get("/api/admin/transactions", ctx -> ctx.json(admin.transaccionesPendientes(Peticion.userIdDeSesion(ctx))));

        // GET /api/admin/disputes
        app.get("/api/admin/disputes", ctx -> ctx.json(admin.disputas()));

        // GET /api/admin/disputes/resolved
        app.get("/api/admin/disputes/resolved", ctx -> ctx.json(admin.disputasResueltas()));

        // GET /api/admin/stats
        app.get("/api/admin/stats", ctx -> ctx.json(admin.estadisticas(Peticion.userIdDeSesion(ctx))));

        // GET /api/admin/movements
        app.get("/api/admin/movements", ctx -> ctx.json(admin.obtenerMovimientosAdmin(Peticion.userIdDeSesion(ctx))));

        // GET /api/admin/test-zone (estado de la zona de pruebas, resumen de tablas y lista de suscripciones)
        app.get("/api/admin/test-zone", ctx -> ctx.json(admin.estadoZonaPruebas(Peticion.userIdDeSesion(ctx))));

        // POST /api/admin/users/subscription (cambiar tipo_suscripcion entre 'free' y 'prueba', exclusivo del admin)
        app.post("/api/admin/users/subscription", ctx -> {
            JsonObject body = parseBody(ctx);
            String tipo = body.has("tipoSuscripcion") && !body.get("tipoSuscripcion").isJsonNull()
                    ? Peticion.texto(body, "tipoSuscripcion")
                    : Peticion.texto(body, "tipo_suscripcion");
            ctx.json(admin.cambiarSuscripcionUsuario(
                    Peticion.userIdDeSesion(ctx),
                    Peticion.entero(body, "userId"),
                    tipo));
        });

        // POST /api/admin/test-zone/switch (alternar zona activa del admin entre 'normal' y 'prueba')
        app.post("/api/admin/test-zone/switch", ctx -> {
            JsonObject body = parseBody(ctx);
            ctx.json(admin.cambiarZonaAdmin(
                    Peticion.userIdDeSesion(ctx),
                    Peticion.texto(body, "zona")));
        });

        // POST /api/admin/test-zone/reset (borrar y reiniciar todos los datos de la zona de pruebas)
        app.post("/api/admin/test-zone/reset", ctx -> {
            ctx.json(admin.reiniciarZonaPruebas(Peticion.userIdDeSesion(ctx)));
        });

        // POST /api/admin/test-zone/breb/simulate (solo simula el correo dentro de TEST_DATABASE_URL)
        app.post("/api/admin/test-zone/breb/simulate", ctx -> {
            int adminId = Peticion.userIdDeSesion(ctx);
            if (!admin.esAdmin(adminId)) {
                throw ServicioException.prohibido("Solo el administrador principal puede simular pagos Bre-B");
            }
            if (recargaBrebAuto == null) {
                throw ServicioException.noDisponible("La simulación Bre-B no está disponible");
            }
            JsonObject body = parseBody(ctx);
            ctx.json(recargaBrebAuto.simularCorreoBrebEnZonaPruebas(Peticion.entero(body, "transaccionId")));
        });

        // GET /api/admin/clash-verifications (token visible solo para administradores)
        app.get("/api/admin/clash-verifications", ctx -> ctx.json(admin.verificacionesClashPendientes()));

        // POST /api/admin/clash-verifications/confirm (el admin confirma tras revisar el token en Discord)
        app.post("/api/admin/clash-verifications/confirm", ctx -> {
            JsonObject body = parseBody(ctx);
            admin.confirmarVerificacionClash(Peticion.entero(body, "userId"), Peticion.userIdDeSesion(ctx));
            ctx.json(successJson("Cuenta verificada y token eliminado", 0));
        });

        // POST /api/admin/transaction/process (approve/reject)
        app.post("/api/admin/transaction/process", ctx -> {
            JsonObject body = parseBody(ctx);
            String mensaje = admin.procesarTransaccion(
                    Peticion.userIdDeSesion(ctx),
                    Peticion.entero(body, "transId"),
                    Peticion.texto(body, "action"));
            ctx.json(successJson(mensaje, 0));
        });

        // GET /api/admin/nequis (listado de números Nequi del moderador)
        app.get("/api/admin/nequis", ctx -> {
            JsonObject resp = new JsonObject();
            JsonArray arr = new JsonArray();
            admin.listarNequisModerador(Peticion.userIdDeSesion(ctx)).forEach(arr::add);
            resp.addProperty("success", true);
            resp.add("nequis", arr);
            ctx.json(resp);
        });

        // POST /api/admin/nequis (agregar número Nequi del moderador)
        app.post("/api/admin/nequis", ctx -> {
            JsonObject body = parseBody(ctx);
            JsonObject resp = new JsonObject();
            JsonArray arr = new JsonArray();
            admin.agregarNequiModerador(
                    Peticion.userIdDeSesion(ctx),
                    Peticion.texto(body, "numero"),
                    Peticion.textoOpcional(body, "titular", ""))
                    .forEach(arr::add);
            resp.addProperty("success", true);
            resp.add("nequis", arr);
            ctx.json(resp);
        });

        // DELETE /api/admin/nequis/{id} (eliminar número Nequi del moderador)
        app.delete("/api/admin/nequis/{id}", ctx -> {
            JsonObject resp = new JsonObject();
            JsonArray arr = new JsonArray();
            admin.eliminarNequiModerador(
                    Peticion.userIdDeSesion(ctx),
                    Peticion.pathEntero(ctx, "id"))
                    .forEach(arr::add);
            resp.addProperty("success", true);
            resp.add("nequis", arr);
            ctx.json(resp);
        });

        // POST /api/admin/resolve-dispute
        app.post("/api/admin/resolve-dispute", ctx -> {
            JsonObject body = parseBody(ctx);
            admin.resolverDisputa(
                    Peticion.entero(body, "matchId"),
                    Peticion.texto(body, "ganadorNombre"),
                    Peticion.textoOpcional(body, "culpableNombre", "nadie"));
            ctx.json(successJson("Disputa resuelta", 0));
        });

        // POST /api/admin/reverse-dispute
        app.post("/api/admin/reverse-dispute", ctx -> {
            JsonObject body = parseBody(ctx);
            String culpable = body.has("culpableNombre") && !body.get("culpableNombre").isJsonNull()
                    ? Peticion.textoOpcional(body, "culpableNombre", "")
                    : null;
            ctx.json(admin.invertirDisputa(
                    Peticion.entero(body, "matchId"),
                    Peticion.textoOpcional(body, "nuevoGanadorNombre", ""),
                    culpable));
        });

        // POST /api/admin/fix-status (ruta segura contra CSRF para resetear el estado de un jugador)
        app.post("/api/admin/fix-status", ctx -> {
            JsonObject body = parseBody(ctx);
            String targetUser = Peticion.texto(body, "targetUser");
            admin.resetearEstado(targetUser);
            ctx.json(successJson("Estado de " + targetUser + " reseteado a normal", 0));
        });

        // GET /api/admin/profit/withdrawals (historial de retiros de ganancias admin)
        app.get("/api/admin/profit/withdrawals", ctx ->
                ctx.json(admin.listarRetirosGananciaAdmin(Peticion.userIdDeSesion(ctx))));

        // POST /api/admin/profit/withdraw (descuenta ganancia disponible sin tocar el histórico)
        app.post("/api/admin/profit/withdraw", ctx -> {
            JsonObject body = parseBody(ctx);
            ctx.json(admin.retirarGananciaAdmin(
                    Peticion.userIdDeSesion(ctx),
                    body != null ? body.get("monto") : null,
                    Peticion.booleanoOpcional(body, "retirarTodo", false),
                    Peticion.textoOpcional(body, "nota", ""),
                    Peticion.textoOpcional(body, "referenciaIdempotencia", "")));
        });

        // POST /api/admin/distributions/send-email (envío manual de distribución actual al correo admin)
        app.post("/api/admin/distributions/send-email", ctx -> {
            if (distribucionCorreo == null) {
                throw ServicioException.noDisponible("Servicio de correo de distribuciones no disponible");
            }
            ctx.json(distribucionCorreo.enviarDistribucionActualManual(Peticion.userIdDeSesion(ctx)));
        });

        // GET /check-ip (diagnóstico de IP efectiva y cadena XFF; protegida por AdminMiddleware)
        app.get("/check-ip", ctx -> {
            int saltosProxy = config.getRateLimitProxyHops();
            String ipEfectiva = RateLimitMiddleware.ipCliente(ctx, saltosProxy);
            String xffNoConfiable = ctx.header("X-Forwarded-For");
            if (xffNoConfiable == null || xffNoConfiable.isBlank()) xffNoConfiable = "(ausente)";
            if (xffNoConfiable.length() > 512) xffNoConfiable = xffNoConfiable.substring(0, 512) + "…";

            ctx.result("IP usada por el rate limit: " + ipEfectiva
                    + "\nRATE_LIMIT_PROXY_HOPS: " + saltosProxy
                    + "\nX-Forwarded-For recibido (dato no confiable): " + xffNoConfiable
                    + "\nIP Pública del Servidor: " + admin.ipPublicaServidor());
        });
    }
}
