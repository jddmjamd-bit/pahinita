package com.torneosflash.servidor;

import com.google.gson.*;
import com.torneosflash.servicio.FinanzasService;
import com.torneosflash.servicio.ServicioException;
import io.javalin.Javalin;

import java.math.BigDecimal;

import static com.torneosflash.servidor.RutasAuth.*;

/**
 * Rutas de finanzas: solicitudes de recarga Bre-B, retiros, movimientos y destinos Nequi / Bre-B.
 *
 * A3: solo parsean el request y llaman a {@link FinanzasService}. La validación de montos, los
 * movimientos de dinero y las notificaciones viven en el servicio.
 * S2: el userId y el username salen siempre de la sesión JWT (nunca del body).
 * D1: los saldos y montos se manejan como {@link BigDecimal}.
 */
public class RutasFinanzas {

    public static void register(Javalin app, FinanzasService finanzas) {

        // POST /api/transaction/create (crear solicitud de recarga Nequi / Llave Bre-B) — S2: userId y username de sesión
        app.post("/api/transaction/create", ctx -> {
            JsonObject body = parseBody(ctx);
            int userId = Peticion.userIdDeSesion(ctx);
            if (userId <= 0) throw ServicioException.noAutenticado("Inicia sesión");
            finanzas.crearSolicitudRecarga(
                    userId,
                    Peticion.textoOpcional(body, "metodo", "breb_nequi"),
                    Peticion.textoOpcional(body, "referencia", ""),
                    body.get("monto"));
            ctx.json(successJson("Solicitud creada", 0));
        });

        // POST /api/transaction/withdraw (solicitar retiro) — S2: userId y username de sesión
        app.post("/api/transaction/withdraw", ctx -> {
            JsonObject body = parseBody(ctx);
            int userId = Peticion.userIdDeSesion(ctx);
            if (userId <= 0) throw ServicioException.noAutenticado("Inicia sesión");
            String refCuenta = Peticion.textoOpcional(body, "datosCuenta",
                    Peticion.textoOpcional(body, "referencia", ""));
            BigDecimal nuevoSaldo = finanzas.solicitarRetiro(
                    userId,
                    Peticion.textoOpcional(body, "metodo", "nequi_retiro"),
                    refCuenta,
                    body.get("monto"));

            // newBalance en la respuesta para que el frontend actualice el saldo de inmediato
            JsonObject response = new JsonObject();
            response.addProperty("success", true);
            response.addProperty("message", "Retiro solicitado");
            response.addProperty("newBalance", nuevoSaldo);
            ctx.json(response);
        });

        app.get("/api/finance/movements", ctx -> {
            int userId = Peticion.userIdDeSesion(ctx);
            if (userId <= 0) throw ServicioException.noAutenticado("Inicia sesi\u00f3n");
            ctx.json(finanzas.obtenerMovimientos(userId));
        });

        app.get("/api/finance/nequi-info", ctx -> {
            int userId = Peticion.userIdDeSesion(ctx);
            if (userId <= 0) throw ServicioException.noAutenticado("Inicia sesi\u00f3n");
            ctx.json(finanzas.obtenerNequisParaRecarga(userId));
        });
    }
}
