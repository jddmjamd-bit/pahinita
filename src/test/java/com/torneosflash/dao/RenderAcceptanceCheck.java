package com.torneosflash.dao;

import com.google.gson.JsonParser;
import com.google.gson.JsonArray;
import com.google.gson.JsonPrimitive;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.torneosflash.config.AppConfig;
import com.torneosflash.config.Ejecutores;
import com.torneosflash.eventos.EventBus;
import com.torneosflash.eventos.Eventos;
import com.torneosflash.servicio.*;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.torneosflash.servidor.AdminMiddleware;
import com.torneosflash.servidor.AuthMiddleware;
import com.torneosflash.servidor.ManejadorErrores;
import com.torneosflash.servidor.RutasAdmin;
import com.torneosflash.servidor.RutasAuth;
import org.slf4j.LoggerFactory;
import com.torneosflash.servidor.RutasFinanzas;
import com.torneosflash.servidor.RutasReferidos;
import com.torneosflash.servidor.RutasVoz;
import com.torneosflash.servidor.RutasDbAdmin;
import com.torneosflash.servidor.RateLimitMiddleware;
import com.torneosflash.socketio.SocketIOServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import io.javalin.Javalin;
import io.javalin.json.JsonMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.flywaydb.core.api.FlywayException;
import org.mindrot.jbcrypt.BCrypt;

import java.math.BigDecimal;
import java.io.ByteArrayInputStream;
import java.lang.reflect.Type;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pruebas de aceptación de servicios contra un esquema efímero dentro de TEST_DATABASE_URL.
 * No usa DATABASE_URL, no contacta proveedores externos y elimina únicamente el esquema generado aquí.
 */
class RenderAcceptanceCheck {
    private static final String ALFABETO_TAG_PRUEBA = "0289PYLQGRJCUV";
    private static final String CLAVE = "test-only-jwt-secret-with-at-least-32-characters";
    private static final AtomicInteger CONTADOR_TELEFONOS_TEST = new AtomicInteger();
    private static ConexionDB conexion;
    private static GenericDAO dao;
    private static AppConfig config;
    private static WalletService wallet;
    private static FinanzasService finanzas;
    private static SorteoService sorteos;
    private static SoporteService soporte;
    private static EvidenciaPagoService evidencias;
    private static AuthService auth;
    private static AdminService admin;
    private static LeaderboardService leaderboard;
    private static SocketIOServer io;
    private static NotificadorUsuarios notificadorMudo;
    private static UsuarioDAO usuarios;
    private static EventBus eventos;
    private static Ejecutores ejecutores;
    private static int usuarioId;
    private static int otroUsuarioId;
    private static int adminId;
    private static int authUserId;
    private static String esquema;
    private static String esquemaPruebas;
    private static String urlBaseJdbc;
    private static ConexionDB.EnlaceBD enlaceBase;
    private static String sslMode;

    @BeforeAll
    static void prepararEsquemaAislado() throws Exception {
        String url = System.getenv("TEST_DATABASE_URL");
        assertNotNull(url, "TEST_DATABASE_URL debe apuntar a una base de pruebas separada.");
        assertFalse(url.isBlank(), "TEST_DATABASE_URL no puede estar vacía.");
        sslMode = System.getenv().getOrDefault("DB_SSLMODE", "require");
        enlaceBase = ConexionDB.EnlaceBD.desde(url, sslMode);
        String produccion = System.getenv("DATABASE_URL");
        if (produccion != null && !produccion.isBlank()) {
            ConexionDB.EnlaceBD enlaceProduccion = ConexionDB.EnlaceBD.desde(produccion, sslMode);
            assertFalse(mismaBase(enlaceProduccion, enlaceBase),
                    "TEST_DATABASE_URL y DATABASE_URL no pueden apuntar a la misma base.");
        }

        esquema = "tf_qa_" + UUID.randomUUID().toString().replace("-", "");
        esquemaPruebas = "tf_qap_" + UUID.randomUUID().toString().replace("-", "");
        urlBaseJdbc = enlaceBase.jdbcUrl;
        String urlEsquemaConCredenciales = conEsquema(url, esquema);
        String urlEsquemaPruebasConCredenciales = conEsquema(url, esquemaPruebas);
        try (HikariDataSource adminDb = crearPool(urlBaseJdbc, enlaceBase, "torneos-qa-bootstrap")) {
            try (Connection c = adminDb.getConnection(); PreparedStatement ps = c.prepareStatement(
                    "CREATE SCHEMA \"" + esquema + "\"")) {
                ps.execute();
            }
            String urlEsquema = conEsquema(urlBaseJdbc, esquema);
            try (HikariDataSource scoped = crearPool(urlEsquema, enlaceBase, "torneos-qa-migrations")) {
                Flyway.configure()
                        .dataSource(scoped)
                        .schemas(esquema)
                        .defaultSchema(esquema)
                        .createSchemas(true)
                        .locations("classpath:db/migration")
                        .validateOnMigrate(true)
                        .cleanDisabled(true)
                        .load()
                        .migrate();
            }

            Map<String, String> env = new HashMap<>();
            env.put("DATABASE_URL", urlEsquema);
            env.put("JWT_SECRET", CLAVE);
            env.put("APP_BASE_URL", "https://example.invalid");
            env.put("SOPORTE_MAX_ABIERTOS", "2");
            env.put("SOPORTE_MAX_TICKETS_DIA", "10");
            env.put("RATE_LIMIT_PROXY_HOPS", "0");
            env.put("CPU_POOL_THREADS", "2");
            env.put("CPU_POOL_QUEUE", "10");
            env.put("IO_POOL_THREADS", "1");
            env.put("PUSH_POOL_THREADS", "1");
            env.put("TIMER_POOL_THREADS", "1");
            config = new AppConfig(env);
            // EnlaceBD.jdbcUrl elimina usuario/clave intencionalmente. El singleton debe recibir
            // el URL original para volver a extraerlos sin guardarlos dentro del JDBC URL.
            conexion = ConexionDB.getInstancia(urlEsquemaConCredenciales, sslMode, 4);
            dao = new GenericDAO(conexion);
            eventos = new EventBus();
            ejecutores = new Ejecutores(config);
            usuarios = new UsuarioDAO(conexion);
            wallet = new WalletService(conexion, new ComisionService(), eventos);
            ValidadorMonto validador = new ValidadorMonto(config);
            io = new SocketIOServer(config, null);
            notificadorMudo = new NotificadorUsuarios(null, dao, null) {
                @Override
                public void notificarSaldo(int userId, String mensaje, BigDecimal saldo) { }
            };
            finanzas = new FinanzasService(dao, config, wallet, validador, notificadorMudo);
            sorteos = new SorteoService(dao, io, null, null, validador);
            soporte = new SoporteService(dao, eventos, config);
            evidencias = new EvidenciaPagoService(dao, eventos, config);
            admin = new AdminService(dao, usuarios, wallet, eventos, notificadorMudo, io);
            leaderboard = new LeaderboardService(dao, io, wallet);

            ClashApiServicio clashFalso = new ClashApiServicio("") {
                @Override
                public JsonObject verificarTag(String tag) {
                    JsonObject jugador = new JsonObject();
                    jugador.addProperty("tag", tag);
                    jugador.addProperty("name", "Jugador de prueba");
                    jugador.addProperty("trophies", 0);
                    return jugador;
                }
            };
            auth = new AuthService(usuarios, dao, clashFalso, ejecutores, config, eventos);

            String sufijo = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
            usuarioId = crearUsuario("qa_user_" + sufijo, "user", new BigDecimal("25000"));
            otroUsuarioId = crearUsuario("qa_other_" + sufijo, "user", new BigDecimal("0"));
            adminId = crearUsuario("qa_admin_" + sufijo, "admin", new BigDecimal("0"));
            authUserId = crearUsuario("qa_login_" + sufijo, "user", BigDecimal.ZERO);
            dao.update("UPDATE users SET password = ? WHERE id = ?",
                    BCrypt.hashpw("ClaveSegura!123", BCrypt.gensalt(4)), authUserId);
            conexion.configurarZonaPruebas(urlEsquemaPruebasConCredenciales, sslMode, 2);
        }
    }

    private static boolean mismaBase(ConexionDB.EnlaceBD a, ConexionDB.EnlaceBD b) {
        return a.hostProceso.equalsIgnoreCase(b.hostProceso)
                && a.puertoProceso.equals(b.puertoProceso)
                && a.nombreBase.equalsIgnoreCase(b.nombreBase);
    }

    @AfterAll
    static void eliminarEsquemaAislado() throws Exception {
        if (ejecutores != null) ejecutores.cerrar();
        if (conexion != null) conexion.cerrar();
        if (esquema == null || enlaceBase == null) return;
        // El nombre solo se compone del prefijo fijo y un UUID hex generado en este proceso.
        assertTrue(esquema.matches("tf_qa_[a-f0-9]{32}"));
        try (HikariDataSource adminDb = crearPool(urlBaseJdbc, enlaceBase, "torneos-qa-cleanup");
             Connection c = adminDb.getConnection()) {
            try (PreparedStatement ps = c.prepareStatement("DROP SCHEMA IF EXISTS \"" + esquema + "\" CASCADE")) {
                ps.execute();
            }
            if (esquemaPruebas != null && esquemaPruebas.matches("tf_qap_[a-f0-9]{32}")) {
                try (PreparedStatement psPruebas = c.prepareStatement("DROP SCHEMA IF EXISTS \"" + esquemaPruebas + "\" CASCADE")) {
                    psPruebas.execute();
                }
            }
        }
    }

    @Test
    void registroAceptaCuentaNuevaYOcultaLasColisionesDeIdentidad() {
        String aleatorio = UUID.randomUUID().toString().replace("-", "").substring(0, 6).toUpperCase(Locale.ROOT);
        String username = "alta_" + aleatorio;
        String email = "alta_" + aleatorio.toLowerCase(Locale.ROOT) + "@example.test";
        String tag = tagPruebaUnico();
        String telefono = "311" + String.format("%07d", Math.floorMod(UUID.randomUUID().hashCode(), 10_000_000));
        long antes = dao.queryOne("SELECT COUNT(*) AS total FROM users").get("total").getAsLong();
        auth.registrar(username, email, "ClaveSegura!123", tag, telefono,
                "token-falso-aceptado-solo-por-el-test", true);
        long despuesAlta = dao.queryOne("SELECT COUNT(*) AS total FROM users").get("total").getAsLong();
        assertEquals(antes + 1, despuesAlta);
        int id = dao.queryOne("SELECT id FROM users WHERE username = ?", username).get("id").getAsInt();
        assertEquals(2, dao.queryOne("SELECT COUNT(*) AS total FROM legal_acceptances WHERE user_id = ?", id)
                .get("total").getAsInt());

        assertDoesNotThrow(() -> auth.registrar(username, "otro_" + email, "ClaveSegura!123", tagPruebaUnico(),
                "3129999999", "token-falso", true));
        assertEquals(despuesAlta, dao.queryOne("SELECT COUNT(*) AS total FROM users").get("total").getAsLong());
        assertDoesNotThrow(() -> auth.registrar("tag_repetido_" + aleatorio, "tag_" + aleatorio.toLowerCase(Locale.ROOT)
                        + "@example.test", "ClaveSegura!123", tag, "3139999999", "token-falso", true));
        assertEquals(despuesAlta, dao.queryOne("SELECT COUNT(*) AS total FROM users").get("total").getAsLong());
        assertEquals(400, assertThrows(ServicioException.class,
                () -> auth.registrar("usuario_sin_token", "sin-token@example.test", "ClaveSegura!123",
                tagPruebaUnico(), "3128888888", "", true)).getStatus());
    }

    @Test
    void rutasHttpDeAuthYAdminValidanCookiesSesionRevocableYRespuestasGenericas() throws Exception {
        int idCuentaHttp = crearUsuario("qa_http_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8),
                "user", BigDecimal.ZERO);
        dao.update("UPDATE users SET password = ? WHERE id = ?",
                BCrypt.hashpw("ClaveSegura!123", BCrypt.gensalt(4)), idCuentaHttp);
        int port;
        try (ServerSocket reservador = new ServerSocket(0)) {
            port = reservador.getLocalPort();
        }

        Javalin servidor = crearJavalinConGson();
        ManejadorErrores.registrar(servidor);
        JwtServicio jwt = new JwtServicio(CLAVE, 3600);
        AuthMiddleware.register(servidor, jwt, config, usuarios);
        AdminMiddleware.register(servidor, admin);
        RutasAuth.register(servidor, auth);
        RutasAdmin.register(servidor, admin, config);
        RutasFinanzas.register(servidor, finanzas);
        RutasVoz.register(servidor, new VozDiscordService(dao, new DiscordApiCliente(config), config));
        RutasDbAdmin.register(servidor, new DbAdminService(dao, conexion, config), config);
        RutasReferidos.register(servidor, new ReferidosService(dao, usuarios));
        servidor.get("/api/admin/probe", ctx -> ctx.result("ok"));
        servidor.start("127.0.0.1", port);
        HttpClient cliente = HttpClient.newHttpClient();
        String base = "http://127.0.0.1:" + port;
        try {
            String random = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
            String tag = tagPruebaUnico();
            String telefono = "310" + String.format("%07d", Math.floorMod(UUID.randomUUID().hashCode(), 10_000_000));
            String registro = """
                    {"username":"http_reg_%s","email":"http_reg_%s@example.test","password":"ClaveSegura!123",
                    "playerTag":"%s","telefono":"%s","playerApiToken":"fake-token","aceptaTerminos":true}
                    """.formatted(random, random, tag, telefono);
            var alta = enviar(cliente, base, "POST", "/api/register", null, registro);
            var duplicado = enviar(cliente, base, "POST", "/api/register", null, registro);
            assertEquals(200, alta.statusCode());
            assertEquals(JsonParser.parseString(alta.body()).getAsJsonObject().get("message"),
                    JsonParser.parseString(duplicado.body()).getAsJsonObject().get("message"));
            assertTrue(alta.headers().allValues("set-cookie").isEmpty(), "El registro no inicia sesión.");

            var login = enviar(cliente, base, "POST", "/api/login", null,
                    "{\"email\":\"" + dao.queryOne("SELECT email FROM users WHERE id = ?", idCuentaHttp)
                            .get("email").getAsString() + "\",\"password\":\"ClaveSegura!123\"}");
            assertEquals(200, login.statusCode());
            JsonObject loginJson = JsonParser.parseString(login.body()).getAsJsonObject();
            assertFalse(loginJson.getAsJsonObject("user").has("password"));
            String tokenUno = cookieSession(login);
            assertNotNull(tokenUno);
            String jtiUno = jwt.verificar(tokenUno).jti();
            assertTrue(login.headers().allValues("set-cookie").stream()
                    .anyMatch(c -> c.startsWith("userId=;") && c.toLowerCase(Locale.ROOT).contains("max-age=0")),
                    "La cookie legacy userId solo debe borrarse; nunca debe contener la identidad.");

            var sesion = enviar(cliente, base, "GET", "/api/session", "session=" + tokenUno, null);
            assertEquals(200, sesion.statusCode());
            String tokenRenovado = cookieSession(sesion);
            assertNotNull(tokenRenovado);
            assertEquals(jtiUno, jwt.verificar(tokenRenovado).jti());

            var invalido = enviar(cliente, base, "GET", "/api/session",
                    "session=manipulado; userId=" + idCuentaHttp, null);
            assertEquals(401, invalido.statusCode());
            assertTrue(invalido.headers().allValues("set-cookie").stream()
                    .anyMatch(c -> c.startsWith("session=;")));

            var segundoLogin = enviar(cliente, base, "POST", "/api/login", null,
                    "{\"email\":\"" + dao.queryOne("SELECT email FROM users WHERE id = ?", idCuentaHttp)
                            .get("email").getAsString() + "\",\"password\":\"ClaveSegura!123\"}");
            String tokenDos = cookieSession(segundoLogin);
            assertNotNull(tokenDos);
            assertNotEquals(jtiUno, jwt.verificar(tokenDos).jti());

            assertEquals(401, enviar(cliente, base, "GET", "/api/voz/mi-canal", null, null).statusCode());
            var voz = enviar(cliente, base, "GET", "/api/voz/estado", "session=" + tokenDos, null);
            assertEquals(200, voz.statusCode());
            assertFalse(JsonParser.parseString(voz.body()).getAsJsonObject().get("disponible").getAsBoolean(),
                    "Sin las variables Discord, el chat de voz debe permanecer desactivado.");
            assertEquals(404, enviar(cliente, base, "GET", "/api/db-admin/tables", null, null).statusCode(),
                    "El panel de base de datos debe estar apagado sin DB_ADMIN_SECRET.");

            assertEquals(401, enviar(cliente, base, "GET", "/api/referidos/mio", null, null).statusCode());
            var mioHttp = enviar(cliente, base, "GET", "/api/referidos/mio", "session=" + tokenDos, null);
            assertEquals(200, mioHttp.statusCode());
            JsonObject mioJson = JsonParser.parseString(mioHttp.body()).getAsJsonObject();
            String codigoHttp = mioJson.get("codigoReferido").getAsString();
            assertFalse(codigoHttp.isBlank());
            var validarOkHttp = enviar(cliente, base, "GET", "/api/referidos/validar/" + codigoHttp, null, null);
            assertEquals(200, validarOkHttp.statusCode());
            assertTrue(JsonParser.parseString(validarOkHttp.body()).getAsJsonObject().get("valido").getAsBoolean());
            var validarMalHttp = enviar(cliente, base, "GET", "/api/referidos/validar/NO_EXISTE_999", null, null);
            assertEquals(200, validarMalHttp.statusCode());
            assertFalse(JsonParser.parseString(validarMalHttp.body()).getAsJsonObject().get("valido").getAsBoolean());

            String refHttp = "Carlos Http " + UUID.randomUUID().toString().substring(0, 6);
            var recarga = enviar(cliente, base, "POST", "/api/transaction/create", "session=" + tokenDos,
                    "{\"userId\":" + adminId + ",\"metodo\":\"breb_nequi\",\"referencia\":\"" + refHttp + "\",\"monto\":1000}");
            assertEquals(200, recarga.statusCode());
            assertTrue(JsonParser.parseString(recarga.body()).getAsJsonObject().get("success").getAsBoolean());
            assertEquals(idCuentaHttp, dao.queryOne("SELECT usuario_id FROM transactions WHERE referencia = ?", refHttp)
                    .get("usuario_id").getAsInt(), "El endpoint financiero debe ignorar el userId del body.");

            assertEquals(401, enviar(cliente, base, "GET", "/api/admin/probe", null, null).statusCode());
            assertEquals(401, enviar(cliente, base, "GET", "/api/admin/stats", null, null).statusCode());
            assertEquals(403, enviar(cliente, base, "GET", "/api/admin/probe", "session=" + tokenDos, null).statusCode());
            assertEquals(403, enviar(cliente, base, "GET", "/api/admin/stats", "session=" + tokenDos, null).statusCode());
            var tokenAdmin = jwt.generarToken(adminId, "free"); // El middleware debe consultar el rol real en la BD.
            usuarios.crearSesion(tokenAdmin.jti(), adminId, tokenAdmin.expiraEn());
            assertEquals(200, enviar(cliente, base, "GET", "/api/admin/probe",
                    "session=" + tokenAdmin.valor(), null).statusCode());
            var statsAdminHttp = enviar(cliente, base, "GET", "/api/admin/stats",
                    "session=" + tokenAdmin.valor(), null);
            assertEquals(200, statsAdminHttp.statusCode());
            JsonObject statsJson = JsonParser.parseString(statsAdminHttp.body()).getAsJsonObject();
            assertTrue(statsJson.has("gananciaBaseComisionesAdmin"));
            assertTrue(statsJson.has("gananciaInactivasAdmin"));
            assertTrue(statsJson.has("gananciaComisionesAdmin"));
            assertTrue(statsJson.has("gananciaAdminLeaderboard"));
            assertTrue(statsJson.has("gananciaTotalCombinadaAdmin"));
            assertTrue(statsJson.getAsJsonArray("listaUsuarios").size() > 0);
            JsonObject primerUsuarioStats = statsJson.getAsJsonArray("listaUsuarios").get(0).getAsJsonObject();
            assertTrue(primerUsuarioStats.has("gen_sorteos"));
            assertTrue(primerUsuarioStats.has("comision_total_aportada"));

            var estadoZonaAdminHttp = enviar(cliente, base, "GET", "/api/admin/test-zone",
                    "session=" + tokenAdmin.valor(), null);
            assertEquals(200, estadoZonaAdminHttp.statusCode());
            JsonObject estadoZonaJson = JsonParser.parseString(estadoZonaAdminHttp.body()).getAsJsonObject();
            assertTrue(estadoZonaJson.get("disponible").getAsBoolean());
            assertTrue(estadoZonaJson.has("resumen"));

            var cambiarSubHttp = enviar(cliente, base, "POST", "/api/admin/users/subscription",
                    "session=" + tokenAdmin.valor(),
                    "{\"userId\":" + idCuentaHttp + ",\"tipoSuscripcion\":\"prueba\"}");
            assertEquals(200, cambiarSubHttp.statusCode());
            var sesionEnPruebas = enviar(cliente, base, "GET", "/api/session", "session=" + tokenDos, null);
            assertEquals(200, sesionEnPruebas.statusCode());
            JsonObject userEnPruebas = JsonParser.parseString(sesionEnPruebas.body()).getAsJsonObject().getAsJsonObject("user");
            assertEquals("prueba", userEnPruebas.get("zona_activa").getAsString());
            assertTrue(userEnPruebas.get("en_zona_pruebas").getAsBoolean());

            var restaurarSubHttp = enviar(cliente, base, "POST", "/api/admin/users/subscription",
                    "session=" + tokenAdmin.valor(),
                    "{\"userId\":" + idCuentaHttp + ",\"tipoSuscripcion\":\"free\"}");
            assertEquals(200, restaurarSubHttp.statusCode());

            var logout = enviar(cliente, base, "POST", "/api/logout", "session=" + tokenRenovado, "{}");
            assertEquals(200, logout.statusCode());
            assertFalse(usuarios.sesionActiva(jtiUno, idCuentaHttp));
            assertEquals(401, enviar(cliente, base, "GET", "/api/session", "session=" + tokenUno, null).statusCode());
            assertEquals(200, enviar(cliente, base, "GET", "/api/session", "session=" + tokenDos, null).statusCode());

            final Eventos.PasswordResetSolicitado[] pedido = new Eventos.PasswordResetSolicitado[1];
            eventos.on(Eventos.PASSWORD_RESET_REQUESTED, "render-http-reset-" + random, e ->
                    pedido[0] = e.datos(Eventos.PasswordResetSolicitado.class));
            String email = dao.queryOne("SELECT email FROM users WHERE id = ?", idCuentaHttp).get("email").getAsString();
            var olvidada = enviar(cliente, base, "POST", "/api/password/forgot", null,
                    "{\"email\":\"" + email + "\"}");
            var desconocida = enviar(cliente, base, "POST", "/api/password/forgot", null,
                    "{\"email\":\"desconocido-" + random + "@example.test\"}");
            assertEquals(olvidada.body(), desconocida.body());
            assertNotNull(pedido[0]);
            String tokenRecuperacion = pedido[0].enlace().substring(pedido[0].enlace().indexOf("#reset=") + 7);
            var reset = enviar(cliente, base, "POST", "/api/password/reset", null,
                    "{\"token\":\"" + tokenRecuperacion + "\",\"password\":\"NuevaClaveSegura!456\"}");
            assertEquals(200, reset.statusCode());
            assertTrue(reset.headers().allValues("set-cookie").stream().anyMatch(c -> c.startsWith("session=;")));
            assertEquals(401, enviar(cliente, base, "GET", "/api/session", "session=" + tokenDos, null).statusCode());
            assertEquals(400, enviar(cliente, base, "POST", "/api/password/reset", null,
                    "{\"token\":\"" + tokenRecuperacion + "\",\"password\":\"OtraClaveSegura!789\"}").statusCode());
        } finally {
            servidor.stop();
        }
    }

    @Test
    void rateLimitHttpResponde429EnAuthYFinanzasIgnoraXffYEximeWebhook() throws Exception {
        AppConfig rateConfig = new AppConfig(Map.of(
                "JWT_SECRET", CLAVE,
                "RATE_LIMIT_GENERAL_PER_MIN", "4",
                "RATE_LIMIT_FINANCIAL_PER_MIN", "1",
                "RATE_LIMIT_AUTH_PER_MIN", "1",
                "RATE_LIMIT_PROXY_HOPS", "0"));
        Javalin servidor = crearJavalinConGson();
        RateLimitMiddleware.register(servidor, rateConfig, new RateLimiter());
        servidor.post("/api/login", ctx -> ctx.result("login"));
        servidor.post("/api/transaction/create", ctx -> ctx.result("finanzas"));
        servidor.get("/api/probe", ctx -> ctx.result("general"));
        int port;
        try (ServerSocket reservador = new ServerSocket(0)) {
            port = reservador.getLocalPort();
        }
        servidor.start("127.0.0.1", port);
        HttpClient cliente = HttpClient.newHttpClient();
        String base = "http://127.0.0.1:" + port;
        try {
            var authPrimera = enviarConXff(cliente, base, "/api/login", "198.51.100.10");
            var authSegunda = enviarConXff(cliente, base, "/api/login", "203.0.113.20");
            assertEquals(200, authPrimera.statusCode());
            assertEquals(429, authSegunda.statusCode(), "Con cero proxies confiables, cambiar XFF no evade el límite.");

            assertEquals(200, enviar(cliente, base, "POST", "/api/transaction/create", null, "{}").statusCode());
            assertEquals(429, enviar(cliente, base, "POST", "/api/transaction/create", null, "{}").statusCode());
            assertEquals(429, enviar(cliente, base, "GET", "/api/probe", null, null).statusCode());
        } finally {
            servidor.stop();
        }
    }

    @Test
    void loginEsGenericoYRecuperacionConsumeTokenRevocaSesionesYAplicaCooldown() throws Exception {
        var login = auth.login(" " + dao.queryOne("SELECT email FROM users WHERE id = ?", authUserId)
                .get("email").getAsString().toUpperCase(Locale.ROOT) + " ", "ClaveSegura!123");
        assertEquals(authUserId, login.userId());
        assertFalse(login.user().has("password"));
        String errorExistente = assertThrows(ServicioException.class,
                () -> auth.login("qa-login-invalid@example.test", "incorrecta")).getMessage();
        String errorDesconocido = assertThrows(ServicioException.class,
                () -> auth.login("inexistente@example.test", "incorrecta")).getMessage();
        assertEquals(errorExistente, errorDesconocido);

        JwtServicio jwt = new JwtServicio(CLAVE, 3600);
        var sesionUno = jwt.generarToken(authUserId, "free", "qa-device-one-" + UUID.randomUUID());
        var sesionDos = jwt.generarToken(authUserId, "free", "qa-device-two-" + UUID.randomUUID());
        usuarios.crearSesion(sesionUno.jti(), authUserId, sesionUno.expiraEn());
        usuarios.crearSesion(sesionDos.jti(), authUserId, sesionDos.expiraEn());
        assertTrue(usuarios.sesionActiva(sesionUno.jti(), authUserId));
        assertTrue(usuarios.sesionActiva(sesionDos.jti(), authUserId));
        assertTrue(usuarios.renovarSesion(sesionDos.jti(), authUserId,
                java.time.Instant.now().plusSeconds(7200)));
        assertTrue(usuarios.revocarSesion(sesionUno.jti(), authUserId));
        assertFalse(usuarios.sesionActiva(sesionUno.jti(), authUserId));
        assertTrue(usuarios.sesionActiva(sesionDos.jti(), authUserId));

        final Eventos.PasswordResetSolicitado[] pedido = new Eventos.PasswordResetSolicitado[1];
        eventos.on(Eventos.PASSWORD_RESET_REQUESTED, "render-acceptance-reset", e ->
                pedido[0] = e.datos(Eventos.PasswordResetSolicitado.class));
        String email = dao.queryOne("SELECT email FROM users WHERE id = ?", authUserId).get("email").getAsString();
        auth.solicitarRecuperacionPassword(email);
        assertNotNull(pedido[0]);
        assertTrue(pedido[0].enlace().contains("#reset="));
        long tokens = dao.queryOne("SELECT COUNT(*) AS total FROM password_reset_tokens WHERE user_id = ?", authUserId)
                .get("total").getAsLong();
        assertEquals(1, tokens);
        auth.solicitarRecuperacionPassword(email);
        auth.solicitarRecuperacionPassword("nadie@example.test");
        assertEquals(tokens, dao.queryOne("SELECT COUNT(*) AS total FROM password_reset_tokens WHERE user_id = ?", authUserId)
                .get("total").getAsLong());

        String token = pedido[0].enlace().substring(pedido[0].enlace().indexOf("#reset=") + 7);
        String jti = sesionDos.jti();
        assertTrue(usuarios.sesionActiva(jti, authUserId));
        auth.restablecerPassword(token, "NuevaClaveSegura!456");
        assertFalse(usuarios.sesionActiva(jti, authUserId));
        assertEquals(authUserId, auth.login(email, "NuevaClaveSegura!456").userId());
        assertEquals(400, assertThrows(ServicioException.class,
                () -> auth.restablecerPassword(token, "OtraClaveSegura!789")).getStatus());
    }

    @Test
    void solicitudRecargaBrebValidaMontosTitularYRechazaMetodosAntiguos() {
        String titularOk = "Carlos Ruiz " + System.nanoTime();
        finanzas.crearSolicitudRecarga(usuarioId, "breb_nequi", titularOk, JsonParser.parseString("1000"));
        JsonObject tx = dao.queryOne(
                "SELECT metodo, estado FROM transactions WHERE usuario_id = ? AND referencia = ? ORDER BY id DESC LIMIT 1",
                usuarioId, titularOk);
        assertNotNull(tx);
        assertEquals("breb_nequi", tx.get("metodo").getAsString());
        assertEquals("pendiente", tx.get("estado").getAsString());

        assertEquals(400, assertThrows(ServicioException.class,
                () -> finanzas.crearSolicitudRecarga(usuarioId, "breb_nequi", titularOk + " B", JsonParser.parseString("999"))).getStatus());
        assertEquals(400, assertThrows(ServicioException.class,
                () -> finanzas.crearSolicitudRecarga(usuarioId, "breb_nequi", titularOk + " C", JsonParser.parseString("1000.5"))).getStatus());
        assertEquals(400, assertThrows(ServicioException.class,
                () -> finanzas.crearSolicitudRecarga(usuarioId, "breb_nequi", "J", JsonParser.parseString("2000"))).getStatus());
        assertEquals(400, assertThrows(ServicioException.class,
                () -> finanzas.crearSolicitudRecarga(usuarioId, "breb_nequi", "123456", JsonParser.parseString("2000"))).getStatus());
        assertEquals(400, assertThrows(ServicioException.class,
                () -> finanzas.crearSolicitudRecarga(usuarioId, "wompi", titularOk, JsonParser.parseString("2000"))).getStatus());
        assertEquals(400, assertThrows(ServicioException.class,
                () -> finanzas.crearSolicitudRecarga(usuarioId, "manual_nequi", titularOk, JsonParser.parseString("2000"))).getStatus());
        assertEquals(400, assertThrows(ServicioException.class,
                () -> finanzas.crearSolicitudRecarga(usuarioId, "nequi", titularOk, JsonParser.parseString("2000"))).getStatus());
    }

    @Test
    void aprobacionManualDeRecargaBrebEsAtomicaYNoDuplicaSaldoNiLedger() {
        int idUsuario = usuarioConSaldo(BigDecimal.ZERO);
        String titular = "Ana Respaldo " + System.nanoTime();
        finanzas.crearSolicitudRecarga(idUsuario, "breb_nequi", titular, JsonParser.parseString("2000"));
        int txId = dao.queryOne(
                "SELECT id FROM transactions WHERE usuario_id = ? AND referencia = ? ORDER BY id DESC LIMIT 1",
                idUsuario, titular).get("id").getAsInt();

        assertEquals("Aprobada", admin.procesarTransaccion(adminId, txId, "approve"));
        assertMonto(new BigDecimal("2000.00"), wallet.obtenerSaldo(idUsuario));

        assertThrows(ServicioException.class, () -> admin.procesarTransaccion(adminId, txId, "approve"),
                "Una segunda aprobación sobre la misma recarga no debe volver a acreditar saldo.");
        assertMonto(new BigDecimal("2000.00"), wallet.obtenerSaldo(idUsuario));
        assertEquals(1, dao.queryOne("SELECT COUNT(*) AS total FROM wallet_ledger WHERE user_id = ? AND referencia = ?",
                idUsuario, "Depósito aprobado por admin #" + txId).get("total").getAsInt());
    }

    @Test
    void retiroDescuentaEnUnaTransaccionYConservaLaEcuacionDelLedger() {
        int idUsuario = usuarioConSaldo(new BigDecimal("25000"));
        BigDecimal saldoNuevo = finanzas.solicitarRetiro(idUsuario, "nequi", "destino de prueba",
                JsonParser.parseString("10000"));
        assertMonto(new BigDecimal("15000.00"), saldoNuevo);
        var fila = dao.queryOne("SELECT saldo_anterior, monto, saldo_posterior FROM wallet_ledger "
                + "WHERE user_id = ? AND tipo = 'retiro' ORDER BY id DESC LIMIT 1", idUsuario);
        assertNotNull(fila);
        assertEquals(0, fila.get("saldo_anterior").getAsBigDecimal()
                .subtract(fila.get("monto").getAsBigDecimal())
                .compareTo(fila.get("saldo_posterior").getAsBigDecimal()));
        assertEquals(400, assertThrows(ServicioException.class,
                () -> finanzas.solicitarRetiro(idUsuario, "nequi", "destino", JsonParser.parseString("20000")))
                .getStatus(), "Un retiro superior al saldo debe responder HTTP 400 (saldo insuficiente).");
        assertMonto(new BigDecimal("15000.00"), wallet.obtenerSaldo(idUsuario));
    }

    @Test
    void adminApruebaRetiroSinDescontarElSaldoDosVecesYLeeRolDesdeLaBase() {
        int idUsuario = usuarioConSaldo(new BigDecimal("25000"));
        String referencia = "QA-ADMIN-" + UUID.randomUUID();
        finanzas.solicitarRetiro(idUsuario, "nequi", referencia,
                JsonParser.parseString("10000"));
        int transaccionId = dao.queryOne("SELECT id FROM transactions WHERE usuario_id = ? AND tipo = 'retiro' "
                + "AND referencia = ? AND estado = 'pendiente'", idUsuario, referencia).get("id").getAsInt();
        BigDecimal saldoAntesDeAprobar = wallet.obtenerSaldo(idUsuario);
        assertTrue(admin.esAdmin(adminId));
        assertFalse(admin.esAdmin(idUsuario));
        assertEquals("Aprobada", admin.procesarTransaccion(transaccionId, "approve"));
        assertEquals(saldoAntesDeAprobar, wallet.obtenerSaldo(idUsuario));
        assertEquals("completado", dao.queryOne("SELECT estado FROM transactions WHERE id = ?", transaccionId)
                .get("estado").getAsString());
    }

    @Test
    void adminResuelveDisputaYUnSegundoIntentoNoLiquidaDosVeces() {
        int ganador = usuarioConSaldo(new BigDecimal("9000"));
        int perdedor = usuarioConSaldo(new BigDecimal("9000"));
        String nombreGanador = dao.queryOne("SELECT username FROM users WHERE id = ?", ganador)
                .get("username").getAsString();
        String nombrePerdedor = dao.queryOne("SELECT username FROM users WHERE id = ?", perdedor)
                .get("username").getAsString();
        int matchId = dao.insertReturningId("INSERT INTO matches "
                + "(jugador1, jugador2, modo, monto, estado, fecha) "
                + "VALUES (?, ?, 'friendly', 1000, 'disputa', CURRENT_TIMESTAMP) RETURNING id",
                nombreGanador, nombrePerdedor);

        admin.resolverDisputa(matchId, nombreGanador, nombrePerdedor);

        assertEquals("finalizada", dao.queryOne("SELECT estado FROM matches WHERE id = ?", matchId)
                .get("estado").getAsString());
        assertTrue(wallet.obtenerSaldo(ganador).compareTo(new BigDecimal("9000")) > 0);
        assertMonto(new BigDecimal("9000.00"), wallet.obtenerSaldo(perdedor));
        assertEquals(1, dao.queryOne("SELECT total_victorias FROM users WHERE id = ?", ganador)
                .get("total_victorias").getAsInt());
        assertEquals(1, dao.queryOne("SELECT COUNT(*) AS total FROM wallet_ledger "
                + "WHERE user_id = ? AND tipo = 'liquidacion' AND referencia = ?", ganador,
                "Match #" + matchId).get("total").getAsInt());
        assertThrows(ServicioException.class, () -> admin.resolverDisputa(matchId, nombreGanador, nombrePerdedor));
        assertEquals(1, dao.queryOne("SELECT total_victorias FROM users WHERE id = ?", ganador)
                .get("total_victorias").getAsInt());

        // Verificar que la resolución registró en clash_logs ganador y culpable (porque sí hubo culpable)
        JsonObject logInicial = dao.queryOne(
                "SELECT texto FROM messages WHERE canal = 'clash_logs' AND texto LIKE ? ORDER BY id DESC LIMIT 1",
                "%DISPUTA #" + matchId + "%");
        assertNotNull(logInicial);
        assertEquals("🏆 DISPUTA #" + matchId + " — Ganador: " + nombreGanador + " | Culpable: " + nombrePerdedor,
                logInicial.get("texto").getAsString());
    }

    @Test
    void invertirDisputaTransfiereSoloElPremioYNoAlteraComisionesNiPozos() {
        int jugador1 = usuarioConSaldo(new BigDecimal("10000"));
        int jugador2 = usuarioConSaldo(new BigDecimal("10000"));
        String nombre1 = dao.queryOne("SELECT username FROM users WHERE id = ?", jugador1)
                .get("username").getAsString();
        String nombre2 = dao.queryOne("SELECT username FROM users WHERE id = ?", jugador2)
                .get("username").getAsString();

        int matchId = dao.insertReturningId("INSERT INTO matches "
                + "(jugador1, jugador2, modo, monto, estado, fecha) "
                + "VALUES (?, ?, 'Elección', 2000, 'disputa', CURRENT_TIMESTAMP) RETURNING id",
                nombre1, nombre2);

        // Resolver inicialmente a favor de jugador1 y sin culpable ('nadie')
        admin.resolverDisputa(matchId, nombre1, "nadie");

        JsonObject logSinCulpable = dao.queryOne(
                "SELECT texto FROM messages WHERE canal = 'clash_logs' AND texto LIKE ? ORDER BY id DESC LIMIT 1",
                "%DISPUTA #" + matchId + "%");
        assertNotNull(logSinCulpable);
        assertEquals("🏆 DISPUTA #" + matchId + " — Ganador: " + nombre1,
                logSinCulpable.get("texto").getAsString());
        assertFalse(logSinCulpable.get("texto").getAsString().contains("Culpable"));

        BigDecimal saldo1TrasResolucion = wallet.obtenerSaldo(jugador1);
        BigDecimal saldo2TrasResolucion = wallet.obtenerSaldo(jugador2);
        BigDecimal premioEsperado = saldo1TrasResolucion.subtract(new BigDecimal("10000"));
        assertTrue(premioEsperado.compareTo(BigDecimal.ZERO) > 0);

        // Snapshot de comisiones, pozos y tickets antes de invertir
        BigDecimal adminWalletTotalAntes = dao.queryOne("SELECT COALESCE(SUM(monto), 0) AS total FROM admin_wallet")
                .get("total").getAsBigDecimal();
        int adminWalletFilasAntes = dao.queryOne("SELECT COUNT(*) AS total FROM admin_wallet")
                .get("total").getAsInt();
        BigDecimal pozoSorteosAntes = dao.queryOne("SELECT COALESCE(SUM(monto), 0) AS total FROM raffle_pool WHERE id = 1")
                .get("total").getAsBigDecimal();
        BigDecimal pozoLbDiaAntes = dao.queryOne("SELECT COALESCE(SUM(dia), 0) AS total FROM leaderboard_pools WHERE id = 1")
                .get("total").getAsBigDecimal();
        int tickets1Antes = dao.queryOne("SELECT COALESCE(SUM(cantidad), 0) AS c FROM user_tickets WHERE user_id = ?", jugador1)
                .get("c").getAsInt();
        int tickets2Antes = dao.queryOne("SELECT COALESCE(SUM(cantidad), 0) AS c FROM user_tickets WHERE user_id = ?", jugador2)
                .get("c").getAsInt();

        // Debe aparecer en disputas resueltas
        assertTrue(admin.disputasResueltas().stream()
                .anyMatch(d -> d.get("id").getAsInt() == matchId
                        && nombre2.equals(d.get("nuevoGanador").getAsString())
                        && d.get("puedeInvertir").getAsBoolean()));

        // Invertir resultado hacia jugador2 asignando culpable a jugador1
        JsonObject inv = admin.invertirDisputa(matchId, nombre2, nombre1);
        assertTrue(inv.get("success").getAsBoolean());
        assertEquals(nombre2, inv.get("nuevoGanador").getAsString());

        // Verificar transferencia exacta del premio y actualización de estadísticas
        assertMonto(new BigDecimal("10000.00"), wallet.obtenerSaldo(jugador1));
        assertMonto(saldo2TrasResolucion.add(premioEsperado), wallet.obtenerSaldo(jugador2));

        JsonObject matchActual = dao.queryOne("SELECT ganador, culpable, veces_invertida FROM matches WHERE id = ?", matchId);
        assertEquals(nombre2, matchActual.get("ganador").getAsString());
        assertEquals(nombre1, matchActual.get("culpable").getAsString());
        assertEquals(1, matchActual.get("veces_invertida").getAsInt());

        JsonObject u1 = dao.queryOne("SELECT total_victorias, victorias_disputa, total_derrotas, derrotas_disputa, faltas FROM users WHERE id = ?", jugador1);
        JsonObject u2 = dao.queryOne("SELECT total_victorias, victorias_disputa, total_derrotas, derrotas_disputa, faltas FROM users WHERE id = ?", jugador2);
        assertEquals(0, u1.get("total_victorias").getAsInt());
        assertEquals(0, u1.get("victorias_disputa").getAsInt());
        assertEquals(1, u1.get("total_derrotas").getAsInt());
        assertEquals(1, u1.get("derrotas_disputa").getAsInt());
        assertEquals(1, u1.get("faltas").getAsInt());
        assertEquals(1, u2.get("total_victorias").getAsInt());
        assertEquals(1, u2.get("victorias_disputa").getAsInt());
        assertEquals(0, u2.get("total_derrotas").getAsInt());
        assertEquals(0, u2.get("derrotas_disputa").getAsInt());
        assertEquals(0, u2.get("faltas").getAsInt());

        // Comisiones, pozos y tickets deben permanecer intactos
        assertMonto(adminWalletTotalAntes,
                dao.queryOne("SELECT COALESCE(SUM(monto), 0) AS total FROM admin_wallet").get("total").getAsBigDecimal());
        assertEquals(adminWalletFilasAntes,
                dao.queryOne("SELECT COUNT(*) AS total FROM admin_wallet").get("total").getAsInt());
        assertMonto(pozoSorteosAntes,
                dao.queryOne("SELECT COALESCE(SUM(monto), 0) AS total FROM raffle_pool WHERE id = 1").get("total").getAsBigDecimal());
        assertMonto(pozoLbDiaAntes,
                dao.queryOne("SELECT COALESCE(SUM(dia), 0) AS total FROM leaderboard_pools WHERE id = 1").get("total").getAsBigDecimal());
        assertEquals(tickets1Antes,
                dao.queryOne("SELECT COALESCE(SUM(cantidad), 0) AS c FROM user_tickets WHERE user_id = ?", jugador1).get("c").getAsInt());
        assertEquals(tickets2Antes,
                dao.queryOne("SELECT COALESCE(SUM(cantidad), 0) AS c FROM user_tickets WHERE user_id = ?", jugador2).get("c").getAsInt());

        // Deben existir ambas entradas en wallet_ledger
        assertEquals(1, dao.queryOne(
                "SELECT COUNT(*) AS total FROM wallet_ledger WHERE user_id = ? AND tipo = 'reversion_disputa'", jugador1)
                .get("total").getAsInt());
        assertEquals(1, dao.queryOne(
                "SELECT COUNT(*) AS total FROM wallet_ledger WHERE user_id = ? AND tipo = 'inversion_disputa'", jugador2)
                .get("total").getAsInt());

        // Doble clic con mismo nuevoGanadorEsperado falla sin modificar saldos
        assertThrows(ServicioException.class, () -> admin.invertirDisputa(matchId, nombre2, "nadie"));

        // Log de inversión registrado con el nuevo ganador y culpable
        JsonObject logInvertida = dao.queryOne(
                "SELECT texto FROM messages WHERE canal = 'clash_logs' AND texto LIKE ? ORDER BY id DESC LIMIT 1",
                "%DISPUTA #" + matchId + " (invertida)%");
        assertNotNull(logInvertida);
        assertEquals("🔄 DISPUTA #" + matchId + " (invertida) — Ganador: " + nombre2 + " | Culpable: " + nombre1,
                logInvertida.get("texto").getAsString());

        // Si el ganador actual retira/pierde su saldo y queda por debajo del premio, no permite invertir
        assertTrue(wallet.retirar(jugador2, new BigDecimal("12000"), "Retiro prueba").isSuccess());
        assertThrows(ServicioException.class, () -> admin.invertirDisputa(matchId, nombre1, "nadie"));
    }

    @Test
    void soporteAplicaCuotasFiltraPorUsuarioYSoloElAdminPuedeResponder() {
        var primero = soporte.crear(usuarioId, SoporteService.CATEGORIA_PREGUNTA, "<b>Ayuda</b>", "No puedo entrar");
        soporte.crear(usuarioId, SoporteService.CATEGORIA_BUG, "Error", "Se cierra la pantalla");
        assertEquals(429, assertThrows(ServicioException.class,
                () -> soporte.crear(usuarioId, SoporteService.CATEGORIA_OTRO, "Tercero", "Texto")).getStatus());
        int ticketId = primero.getAsJsonObject("ticket").get("id").getAsInt();
        assertEquals(2, soporte.misTickets(usuarioId).size());
        assertTrue(soporte.misTickets(otroUsuarioId).isEmpty());
        assertEquals(403, assertThrows(ServicioException.class,
                () -> soporte.responder(usuarioId, ticketId, "Respuesta")).getStatus());
        soporte.responder(adminId, ticketId, "<script>Resuelto</script>");
        int otroTicketId = soporte.misTickets(usuarioId).stream()
                .filter(t -> t.get("id").getAsInt() != ticketId).findFirst().orElseThrow().get("id").getAsInt();
        soporte.responder(adminId, otroTicketId, "También resuelto");
        assertEquals("Resuelto", soporte.misTickets(usuarioId).stream()
                .filter(t -> t.get("id").getAsInt() == ticketId).findFirst().orElseThrow()
                .get("respuesta").getAsString());
        assertEquals(400, assertThrows(ServicioException.class,
                () -> soporte.responder(adminId, ticketId, "Doble respuesta")).getStatus());
        for (int numero = 2; numero < 10; numero++) {
            JsonObject ticketDiario = soporte.crear(usuarioId, SoporteService.CATEGORIA_OTRO,
                    "Cuota diaria " + numero, "Texto de prueba " + numero);
            int ticketDiarioId = ticketDiario.getAsJsonObject("ticket").get("id").getAsInt();
            soporte.responder(adminId, ticketDiarioId, "Respuesta de prueba " + numero);
        }
        assertEquals(429, assertThrows(ServicioException.class,
                () -> soporte.crear(usuarioId, SoporteService.CATEGORIA_OTRO, "Cuota diaria", "Texto")).getStatus());
    }

    @Test
    void chatbotDesactivadoEsSeguroYConProveedorFalsoAplicaLimitesPorMinutoYDia() {
        AppConfig configSinChatbot = new AppConfig(Map.of("JWT_SECRET", CLAVE));
        ChatbotService desactivado = new ChatbotService(dao, new ChatbotIaCliente(configSinChatbot),
                eventos, configSinChatbot, new RateLimiter());
        assertFalse(desactivado.estado(usuarioId).get("disponible").getAsBoolean());
        assertEquals(503, assertThrows(ServicioException.class,
                () -> desactivado.responder(usuarioId, "¿Cómo recargo?")).getStatus());

        AppConfig chatbotConfig = new AppConfig(Map.of(
                "JWT_SECRET", CLAVE,
                "CHATBOT_API_KEY", "fake-only-never-used",
                "CHATBOT_MAX_MENSAJES_POR_MIN", "1",
                "CHATBOT_MAX_MENSAJES_DIA", "2"));
        ChatbotIaCliente proveedorFalso = new ChatbotIaCliente(chatbotConfig) {
            @Override public boolean isDisponible() { return true; }
            @Override public String generar(String instrucciones, String datos, List<Mensaje> conversacion) {
                return "[RESUELTA] Respuesta simulada para aceptación.";
            }
        };
        int usuarioMinuto = usuarioConSaldo(BigDecimal.ZERO);
        ChatbotService porMinuto = new ChatbotService(dao, proveedorFalso, eventos,
                chatbotConfig, new RateLimiter());
        assertTrue(porMinuto.responder(usuarioMinuto, "Primera pregunta de prueba").get("resuelta").getAsBoolean());
        assertEquals(429, assertThrows(ServicioException.class,
                () -> porMinuto.responder(usuarioMinuto, "Segunda pregunta de prueba")).getStatus());

        AppConfig limiteDiario = new AppConfig(Map.of(
                "JWT_SECRET", CLAVE,
                "CHATBOT_API_KEY", "fake-only-never-used",
                "CHATBOT_MAX_MENSAJES_POR_MIN", "5",
                "CHATBOT_MAX_MENSAJES_DIA", "1"));
        ChatbotService porDia = new ChatbotService(dao, proveedorFalso, eventos,
                limiteDiario, new RateLimiter());
        int usuarioDiario = usuarioConSaldo(BigDecimal.ZERO);
        assertTrue(porDia.responder(usuarioDiario, "Pregunta permitida de prueba").get("resuelta").getAsBoolean());
        assertEquals(429, assertThrows(ServicioException.class,
                () -> porDia.responder(usuarioDiario, "Pregunta que supera el día")).getStatus());
    }

    @Test
    void corteLeaderboardPersisteSnapshotPagaJugadoresYAdminsYEsIdempotente() {
        int jugador = usuarioConSaldo(BigDecimal.ZERO);
        dao.update("UPDATE users SET victorias_dia = 0");
        dao.update("UPDATE users SET victorias_dia = 1 WHERE id = ?", jugador);
        BigDecimal saldoAdminAntes = wallet.obtenerSaldo(adminId);
        BigDecimal sobrantesAdminAntes = admin.estadisticas(adminId).get("gananciaAdminLeaderboard").getAsBigDecimal();
        dao.update("UPDATE leaderboard_pools SET dia = 1000 WHERE id = 1");
        String claveCorte = "qa-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);

        leaderboard.premiarYResetear("dia", "victorias_dia", claveCorte);

        var corte = dao.queryOne("SELECT id, estado FROM leaderboard_cuts WHERE periodo = 'dia' AND clave_corte = ?",
                claveCorte);
        assertNotNull(corte);
        long corteId = corte.get("id").getAsLong();
        assertEquals("completado", corte.get("estado").getAsString());
        assertMonto(BigDecimal.ZERO, dao.queryOne("SELECT dia FROM leaderboard_pools WHERE id = 1")
                .get("dia").getAsBigDecimal());
        assertEquals(0, dao.queryOne("SELECT victorias_dia FROM users WHERE id = ?", jugador)
                .get("victorias_dia").getAsInt());
        assertMonto(new BigDecimal("625.00"), wallet.obtenerSaldo(jugador));
        assertMonto(saldoAdminAntes, wallet.obtenerSaldo(adminId));
        assertMonto(sobrantesAdminAntes.add(new BigDecimal("375.00")),
                admin.estadisticas(adminId).get("gananciaAdminLeaderboard").getAsBigDecimal());
        assertEquals(2, dao.queryOne("SELECT COUNT(*) AS total FROM leaderboard_cut_payments WHERE corte_id = ? "
                + "AND estado = 'pagado'", corteId).get("total").getAsInt());
        assertEquals(1, dao.queryOne("SELECT COUNT(*) AS total FROM leaderboard_history "
                + "WHERE user_id = ? AND corte_pago_id IN (SELECT id FROM leaderboard_cut_payments WHERE corte_id = ?)",
                jugador, corteId).get("total").getAsInt());

        leaderboard.premiarYResetear("dia", "victorias_dia", claveCorte);
        assertMonto(new BigDecimal("625.00"), wallet.obtenerSaldo(jugador));
        assertMonto(saldoAdminAntes, wallet.obtenerSaldo(adminId));
        assertMonto(sobrantesAdminAntes.add(new BigDecimal("375.00")),
                admin.estadisticas(adminId).get("gananciaAdminLeaderboard").getAsBigDecimal());
        assertEquals(1, dao.queryOne("SELECT COUNT(*) AS total FROM leaderboard_cuts WHERE periodo = 'dia' "
                + "AND clave_corte = ?", claveCorte).get("total").getAsInt());
    }

    @Test
    void estadisticasAdminSeparaYSumaGananciasYExponeAportePorJugador() {
        JsonObject antes = admin.estadisticas(adminId);
        BigDecimal gananciaBaseAntes = antes.getAsJsonObject("desglose").get("ganancia").getAsBigDecimal();
        BigDecimal gananciaInactivasAntes = antes.get("gananciaInactivasAdmin").getAsBigDecimal();
        BigDecimal gananciaComisionesAntes = antes.get("gananciaComisionesAdmin").getAsBigDecimal();
        BigDecimal sobrantesAntes = antes.get("gananciaAdminLeaderboard").getAsBigDecimal();

        int p1 = usuarioConSaldo(new BigDecimal("10000"));
        int p2 = usuarioConSaldo(new BigDecimal("10000"));
        String nombre1 = dao.queryOne("SELECT username FROM users WHERE id = ?", p1).get("username").getAsString();
        String nombre2 = dao.queryOne("SELECT username FROM users WHERE id = ?", p2).get("username").getAsString();
        String sala = "qa-stats-" + UUID.randomUUID();
        dao.update("INSERT INTO active_matches (sala_id, player1_id, player1_username, player2_id, player2_username, "
                + "last_modo, last_dinero) VALUES (?, ?, ?, ?, ?, 'friendly', '10000')",
                sala, p1, nombre1, p2, nombre2);

        var inicio = wallet.iniciarPartidaTorneo(p1, nombre1, p2, nombre2, sala, "friendly",
                new BigDecimal("10000"), "#PQL123", "#PQL124", "2026-10-22T00:00:00Z");
        assertTrue(inicio.success);
        var liq = wallet.liquidar(p1, p2, new BigDecimal("10000"), inicio.matchId,
                "comision_match", "en_curso", nombre1, null);
        assertTrue(liq.success);
        dao.update("DELETE FROM active_matches WHERE sala_id = ?", sala);
        dao.update("UPDATE users SET estado = 'normal', sala_actual = NULL, paso_juego = 0 WHERE id IN (?, ?)", p1, p2);

        dao.update("UPDATE users SET victorias_dia = 0");
        dao.update("UPDATE users SET victorias_dia = 1 WHERE id = ?", p1);
        dao.update("UPDATE leaderboard_pools SET dia = 1000 WHERE id = 1");
        String claveCorteStats = "qa-st-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        assertTrue(claveCorteStats.length() <= 20);
        leaderboard.premiarYResetear("dia", "victorias_dia", claveCorteStats);

        JsonObject despues = admin.estadisticas(adminId);
        BigDecimal gananciaBaseEsperada = gananciaBaseAntes.add(new BigDecimal("500.00"));
        BigDecimal gananciaInactivasEsperada = gananciaInactivasAntes.add(new BigDecimal("600.00"));
        BigDecimal gananciaEsperada = gananciaComisionesAntes.add(new BigDecimal("1100.00"));
        BigDecimal sobrantesEsperados = sobrantesAntes.add(new BigDecimal("375.00"));

        assertMonto(gananciaBaseEsperada, despues.getAsJsonObject("desglose").get("ganancia").getAsBigDecimal());
        assertMonto(gananciaBaseEsperada, despues.get("gananciaBaseComisionesAdmin").getAsBigDecimal());
        assertMonto(gananciaInactivasEsperada, despues.get("gananciaInactivasAdmin").getAsBigDecimal());
        assertMonto(gananciaEsperada, despues.get("gananciaComisionesAdmin").getAsBigDecimal());
        assertMonto(sobrantesEsperados, despues.get("gananciaAdminLeaderboard").getAsBigDecimal());
        assertMonto(gananciaEsperada.add(sobrantesEsperados), despues.get("gananciaTotalCombinadaAdmin").getAsBigDecimal());

        JsonObject actualDespues = despues.getAsJsonObject("desgloseActual");
        JsonObject historicoDespues = despues.getAsJsonObject("desgloseHistorico");
        JsonObject descontadoDespues = despues.getAsJsonObject("desgloseDescontado");
        assertNotNull(actualDespues);
        assertNotNull(historicoDespues);
        assertNotNull(descontadoDespues);
        assertMonto(BigDecimal.ZERO, actualDespues.get("misiones").getAsBigDecimal());
        assertMonto(BigDecimal.ZERO, actualDespues.get("logros").getAsBigDecimal());
        assertMonto(BigDecimal.ZERO, actualDespues.get("devolucion").getAsBigDecimal());
        assertMonto(BigDecimal.ZERO, actualDespues.get("referidos").getAsBigDecimal());
        JsonObject poolsVivos = dao.queryOne(
                "SELECT (COALESCE(dia, 0) + COALESCE(semana, 0) + COALESCE(mes, 0) + COALESCE(ano, 0)) AS total FROM leaderboard_pools WHERE id = 1");
        assertMonto(poolsVivos.get("total").getAsBigDecimal(), actualDespues.get("leaderboard").getAsBigDecimal());
        assertTrue(descontadoDespues.get("leaderboard").getAsBigDecimal().compareTo(BigDecimal.ZERO) > 0,
                "Después de ejecutar cortes del ranking, desgloseActual debe descontar lo pagado/transferido.");
        JsonObject pozoSorteoVivo = dao.queryOne("SELECT monto AS total FROM raffle_pool WHERE id = 1");
        assertMonto(pozoSorteoVivo.get("total").getAsBigDecimal(), actualDespues.get("sorteos").getAsBigDecimal());

        // Verificar aislamiento en Zona de Pruebas (desgloseActual vs desgloseHistorico)
        admin.reiniciarZonaPruebas(adminId);
        int zp1 = usuarioConSaldo(BigDecimal.ZERO);
        int zp2 = usuarioConSaldo(BigDecimal.ZERO);
        String nombreZp1 = dao.queryOne("SELECT username FROM users WHERE id = ?", zp1).get("username").getAsString();
        String nombreZp2 = dao.queryOne("SELECT username FROM users WHERE id = ?", zp2).get("username").getAsString();
        admin.cambiarSuscripcionUsuario(adminId, zp1, "prueba");
        admin.cambiarSuscripcionUsuario(adminId, zp2, "prueba");
        ConexionDB.ejecutarEnZona(ConexionDB.ZONA_PRUEBA, () -> {
            assertTrue(wallet.depositar(zp1, new BigDecimal("10000"), "QA Zona Prueba Stats").isSuccess());
            assertTrue(wallet.depositar(zp2, new BigDecimal("10000"), "QA Zona Prueba Stats").isSuccess());
            String salaPrueba = "qa-zp-" + UUID.randomUUID();
            dao.update("INSERT INTO active_matches (sala_id, player1_id, player1_username, player2_id, player2_username, "
                    + "last_modo, last_dinero) VALUES (?, ?, ?, ?, ?, 'friendly', '10000')",
                    salaPrueba, zp1, nombreZp1, zp2, nombreZp2);
            var iniZp = wallet.iniciarPartidaTorneo(zp1, nombreZp1, zp2, nombreZp2, salaPrueba, "friendly",
                    new BigDecimal("10000"), "#PQL125", "#PQL126", "2026-10-22T00:00:00Z");
            assertTrue(iniZp.success);
            assertTrue(wallet.liquidar(zp1, zp2, new BigDecimal("10000"), iniZp.matchId,
                    "comision_match", "en_curso", nombreZp1, null).success);
            dao.update("DELETE FROM active_matches WHERE sala_id = ?", salaPrueba);
            dao.update("UPDATE users SET estado = 'normal', sala_actual = NULL, paso_juego = 0 WHERE id IN (?, ?)", zp1, zp2);
            JsonObject statsZpAntesCorte = admin.estadisticas(adminId);
            assertMonto(new BigDecimal("300.00"), statsZpAntesCorte.getAsJsonObject("desgloseActual").get("leaderboard").getAsBigDecimal());
            assertMonto(new BigDecimal("400.00"), statsZpAntesCorte.getAsJsonObject("desgloseActual").get("sorteos").getAsBigDecimal());
            assertMonto(BigDecimal.ZERO, statsZpAntesCorte.getAsJsonObject("desgloseActual").get("referidos").getAsBigDecimal());

            leaderboard.premiarYResetear("dia", "victorias_dia", "qa-zp-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10));
            JsonObject statsZpTrasCorte = admin.estadisticas(adminId);
            assertMonto(new BigDecimal("225.00"), statsZpTrasCorte.getAsJsonObject("desgloseActual").get("leaderboard").getAsBigDecimal());
            assertMonto(new BigDecimal("300.00"), statsZpTrasCorte.getAsJsonObject("desgloseHistorico").get("leaderboard").getAsBigDecimal());
            assertMonto(new BigDecimal("75.00"), statsZpTrasCorte.getAsJsonObject("desgloseDescontado").get("leaderboard").getAsBigDecimal());
        });
        admin.reiniciarZonaPruebas(adminId);
        ConexionDB.ejecutarEnZona(ConexionDB.ZONA_PRUEBA, () -> {
            JsonObject statsZpReset = admin.estadisticas(adminId);
            assertMonto(BigDecimal.ZERO, statsZpReset.getAsJsonObject("desgloseActual").get("leaderboard").getAsBigDecimal());
            assertMonto(BigDecimal.ZERO, statsZpReset.getAsJsonObject("desgloseHistorico").get("leaderboard").getAsBigDecimal());
        });
        admin.cambiarSuscripcionUsuario(adminId, zp1, "free");
        admin.cambiarSuscripcionUsuario(adminId, zp2, "free");

        JsonObject filaJugador = null;
        for (var elem : despues.getAsJsonArray("listaUsuarios")) {
            JsonObject u = elem.getAsJsonObject();
            if (u.get("id").getAsInt() == p1) {
                filaJugador = u;
                break;
            }
        }
        assertNotNull(filaJugador);
        assertMonto(new BigDecimal("250.00"), filaJugador.get("ganancia_generada").getAsBigDecimal());
        assertMonto(new BigDecimal("200.00"), filaJugador.get("gen_sorteos").getAsBigDecimal());
        assertMonto(new BigDecimal("100.00"), filaJugador.get("gen_misiones").getAsBigDecimal());
        assertMonto(new BigDecimal("50.00"), filaJugador.get("gen_logros").getAsBigDecimal());
        assertMonto(new BigDecimal("150.00"), filaJugador.get("gen_leaderboard").getAsBigDecimal());
        assertMonto(new BigDecimal("150.00"), filaJugador.get("gen_devolucion").getAsBigDecimal());
        assertMonto(new BigDecimal("100.00"), filaJugador.get("gen_referidos").getAsBigDecimal());
        assertMonto(new BigDecimal("300.00"), filaJugador.get("ganancia_inactivas_admin").getAsBigDecimal());
        assertMonto(new BigDecimal("550.00"), filaJugador.get("ganancia_efectiva_admin").getAsBigDecimal());
        assertMonto(new BigDecimal("1000.00"), filaJugador.get("comision_total_aportada").getAsBigDecimal());
    }

    @Test
    void sorteoAceptaTicketsDentroDelLimiteYDevuelveLosTicketsAlEliminarlo() {
        establecerPozoSorteos(new BigDecimal("10000"));
        dao.update("INSERT INTO user_tickets (user_id, cantidad, acumulado) VALUES (?, 3, 0) "
                + "ON CONFLICT (user_id) DO UPDATE SET cantidad = 3, acumulado = 0", usuarioId);
        var sorteo = sorteos.crear("Sorteo QA " + UUID.randomUUID(), "gemas",
                JsonParser.parseString("2000"), JsonParser.parseString("10"));
        int sorteoId = sorteo.getAsJsonObject("sorteo").get("id").getAsInt();
        assertMonto(new BigDecimal("8000"), sorteos.pozo().get("pool").getAsBigDecimal());
        var participacion = sorteos.participar(usuarioId, sorteoId, 1);
        assertEquals(1, participacion.get("misTicketsEnSorteo").getAsInt());
        assertEquals(2, sorteos.ticketsDeUsuario(usuarioId).get("tickets").getAsInt());
        assertTrue(sorteos.eliminar(sorteoId).contains("tickets devueltos"));
        assertEquals(3, sorteos.ticketsDeUsuario(usuarioId).get("tickets").getAsInt());
        assertMonto(new BigDecimal("10000"), sorteos.pozo().get("pool").getAsBigDecimal());

        // Encuesta: votar registra, cambiar actualiza y volver a votar la misma categoría elimina el voto
        assertFalse(sorteos.votar(usuarioId, "gemas"));
        assertEquals("gemas", sorteos.encuesta(usuarioId).get("miVoto").getAsString());
        assertFalse(sorteos.votar(usuarioId, "pass"));
        assertEquals("pass", sorteos.encuesta(usuarioId).get("miVoto").getAsString());
        assertTrue(sorteos.votar(usuarioId, "pass"));
        assertTrue(sorteos.encuesta(usuarioId).get("miVoto").isJsonNull());
    }

    @Test
    void sorteoVencidoNoAceptaParticipacion() {
        establecerPozoSorteos(new BigDecimal("10000"));
        dao.update("INSERT INTO user_tickets (user_id, cantidad, acumulado) VALUES (?, 2, 0) "
                + "ON CONFLICT (user_id) DO UPDATE SET cantidad = 2", otroUsuarioId);
        int id = sorteos.crear("Sorteo vencido " + UUID.randomUUID(), "pass",
                JsonParser.parseString("1000"), JsonParser.parseString("10"))
                .getAsJsonObject("sorteo").get("id").getAsInt();
        dao.update("UPDATE raffles SET fecha_limite = NOW() - INTERVAL '1 minute' WHERE id = ?", id);
        assertEquals(400, assertThrows(ServicioException.class,
                () -> sorteos.participar(otroUsuarioId, id, 1)).getStatus());
        assertEquals(2, sorteos.ticketsDeUsuario(otroUsuarioId).get("tickets").getAsInt());
        assertTrue(sorteos.eliminar(id).contains("tickets devueltos"));
        assertMonto(new BigDecimal("10000"), sorteos.pozo().get("pool").getAsBigDecimal());
    }

    private static void establecerPozoSorteos(BigDecimal monto) {
        assertEquals(1, dao.update("UPDATE raffle_pool SET monto = ?, actualizado_en = CURRENT_TIMESTAMP WHERE id = 1", monto));
    }

    @Test
    void inicioConcurrenteDeLaMismaSalaCobraUnaSolaVez() throws Exception {
        int p1 = usuarioConSaldo(new BigDecimal("10000"));
        int p2 = usuarioConSaldo(new BigDecimal("10000"));
        String nombre1 = dao.queryOne("SELECT username FROM users WHERE id = ?", p1).get("username").getAsString();
        String nombre2 = dao.queryOne("SELECT username FROM users WHERE id = ?", p2).get("username").getAsString();
        String sala = "qa-race-" + UUID.randomUUID();
        dao.update("INSERT INTO active_matches (sala_id, player1_id, player1_username, player2_id, player2_username, "
                + "last_modo, last_dinero) VALUES (?, ?, ?, ?, ?, 'friendly', '1000')",
                sala, p1, nombre1, p2, nombre2);

        CountDownLatch salida = new CountDownLatch(1);
        ExecutorService dosSolicitudes = Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<WalletService.InicioPartidaResult> tarea = () -> {
                salida.await();
                return wallet.iniciarPartidaTorneo(p1, nombre1, p2, nombre2, sala, "friendly",
                        new BigDecimal("1000"), "#PQL123", "#PQL124", "2026-10-22T00:00:00Z");
            };
            Future<WalletService.InicioPartidaResult> a = dosSolicitudes.submit(tarea);
            Future<WalletService.InicioPartidaResult> b = dosSolicitudes.submit(tarea);
            salida.countDown();
            var resultadoA = a.get(15, TimeUnit.SECONDS);
            var resultadoB = b.get(15, TimeUnit.SECONDS);
            assertTrue(resultadoA.success);
            assertTrue(resultadoB.success);
            assertEquals(resultadoA.matchId, resultadoB.matchId);
            assertEquals(1, (resultadoA.nuevoInicio ? 1 : 0) + (resultadoB.nuevoInicio ? 1 : 0));
            assertMonto(new BigDecimal("9000.00"), wallet.obtenerSaldo(p1));
            assertMonto(new BigDecimal("9000.00"), wallet.obtenerSaldo(p2));
            assertEquals(1, dao.queryOne("SELECT COUNT(*) AS total FROM matches WHERE sala_id = ?", sala)
                    .get("total").getAsInt());
        } finally {
            dosSolicitudes.shutdownNow();
        }
    }

    @Test
    void inicioDePartidaConSaldoInsuficienteRevierteAmbosSaldos() {
        int p1 = usuarioConSaldo(new BigDecimal("10000"));
        int p2 = usuarioConSaldo(new BigDecimal("500"));
        String nombre1 = dao.queryOne("SELECT username FROM users WHERE id = ?", p1).get("username").getAsString();
        String nombre2 = dao.queryOne("SELECT username FROM users WHERE id = ?", p2).get("username").getAsString();
        String sala = "qa-insufficient-" + UUID.randomUUID();
        dao.update("INSERT INTO active_matches (sala_id, player1_id, player1_username, player2_id, player2_username, "
                + "last_modo, last_dinero) VALUES (?, ?, ?, ?, ?, 'friendly', '1000')",
                sala, p1, nombre1, p2, nombre2);
        var resultado = wallet.iniciarPartidaTorneo(p1, nombre1, p2, nombre2, sala, "friendly",
                new BigDecimal("1000"), "#PQL123", "#PQL124", "2026-10-22T00:00:00Z");
        assertFalse(resultado.success);
        assertMonto(new BigDecimal("10000.00"), wallet.obtenerSaldo(p1));
        assertMonto(new BigDecimal("500.00"), wallet.obtenerSaldo(p2));
        assertEquals(0, dao.queryOne("SELECT COUNT(*) AS total FROM matches WHERE sala_id = ?", sala)
                .get("total").getAsInt());
    }

    @Test
    void inicioDePartidaLegadoSeReconciliaAlReiniciarSinVolverACobrar() {
        int p1 = usuarioConSaldo(new BigDecimal("9000"));
        int p2 = usuarioConSaldo(new BigDecimal("9000"));
        String nombre1 = dao.queryOne("SELECT username FROM users WHERE id = ?", p1).get("username").getAsString();
        String nombre2 = dao.queryOne("SELECT username FROM users WHERE id = ?", p2).get("username").getAsString();
        String sala = "qa-recovery-" + UUID.randomUUID();
        int matchId = dao.insertReturningId("INSERT INTO matches (jugador1, jugador2, modo, monto, estado, fecha) "
                + "VALUES (?, ?, 'friendly', 1000, 'en_curso', CURRENT_TIMESTAMP) RETURNING id", nombre1, nombre2);
        assertTrue(matchId > 0);
        String ref = "Torneo Match #" + matchId;
        dao.update("INSERT INTO wallet_ledger (user_id, tipo, monto, saldo_anterior, saldo_posterior, referencia) "
                + "VALUES (?, 'torneo', 1000, 10000, 9000, ?), (?, 'torneo', 1000, 10000, 9000, ?)",
                p1, ref, p2, ref);
        dao.update("INSERT INTO active_matches (sala_id, player1_id, player1_username, player2_id, player2_username, "
                + "iniciado, match_db_id, player_tag1, player_tag2, last_modo, last_dinero, actualizado_en) "
                + "VALUES (?, ?, ?, ?, ?, FALSE, 0, '#PQL123', '#PQL124', 'friendly', '1000', "
                + "CURRENT_TIMESTAMP - INTERVAL '1 minute')", sala, p1, nombre1, p2, nombre2);

        var reparadas = wallet.reconciliarPartidasTorneoAlReiniciar();
        assertTrue(reparadas.stream().anyMatch(partida -> partida.matchId() == matchId));
        assertEquals(sala, dao.queryOne("SELECT sala_id FROM matches WHERE id = ?", matchId).get("sala_id").getAsString());
        assertMonto(new BigDecimal("9000.00"), wallet.obtenerSaldo(p1));
        assertMonto(new BigDecimal("9000.00"), wallet.obtenerSaldo(p2));
    }

    @Test
    void evidenciaDePagoSoloLaPublicaAdminUnaVezYElUsuarioVeSuHistorial() {
        int transactionId = dao.insertReturningId("INSERT INTO transactions "
                + "(usuario_id, usuario_nombre, tipo, metodo, monto, referencia, estado) "
                + "VALUES (?, 'qa', 'retiro', 'nequi', 10000, ?, 'completado') RETURNING id",
                usuarioId, "qa-evidence-" + UUID.randomUUID());
        assertTrue(transactionId > 0);
        String imagen = "data:image/png;base64,AAAA";
        assertEquals(403, assertThrows(ServicioException.class,
                () -> evidencias.publicar(usuarioId, transactionId, imagen, "Comprobante")).getStatus());
        assertTrue(evidencias.publicar(adminId, transactionId, imagen, "<b>pagado</b>").get("success").getAsBoolean());
        assertEquals(400, assertThrows(ServicioException.class,
                () -> evidencias.publicar(adminId, transactionId, imagen, "Duplicado")).getStatus());
        var historial = evidencias.historial(usuarioId);
        assertEquals(1, historial.size());
        assertEquals(EvidenciaPagoService.CANAL, historial.get(0).get("canal").getAsString());
        assertEquals(1, evidencias.historial(adminId).size());
    }

    @Test
    void panelDbOcultaCredencialesYProtegeLosCambiosDeSaldoYLedger() {
        DbAdminService panelDb = new DbAdminService(dao, conexion, config);
        Set<String> tablas = new HashSet<>();
        panelDb.listarTablas().forEach(tabla -> tablas.add(tabla.getAsJsonObject().get("name").getAsString()));
        assertTrue(tablas.contains("users"));
        assertFalse(tablas.contains("user_sessions"));
        assertFalse(tablas.contains("password_reset_tokens"));
        assertFalse(tablas.contains("flyway_schema_history"));

        int idTemporal = usuarioConSaldo(BigDecimal.ZERO);
        JsonArray filasUsuario = panelDb.datosTabla("users").getAsJsonArray("rows");
        JsonObject filaTemporal = null;
        for (var elemento : filasUsuario) {
            JsonObject fila = elemento.getAsJsonObject();
            if (fila.get("id").getAsInt() == idTemporal) filaTemporal = fila;
        }
        assertNotNull(filaTemporal);
        assertEquals("[HASH_PROTEGIDO]", filaTemporal.get("password").getAsString());

        String usernameTemporal = "qa_editado_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        panelDb.actualizarCelda("users", idTemporal, "username", usernameTemporal);
        assertEquals(usernameTemporal, dao.queryOne("SELECT username FROM users WHERE id = ?", idTemporal)
                .get("username").getAsString());

        JsonObject filtradoDb = panelDb.datosTabla("users", usernameTemporal, "username", true, "username", "asc", "texto");
        assertEquals(1, filtradoDb.get("filteredCount").getAsInt());
        assertEquals(usernameTemporal, filtradoDb.getAsJsonArray("rows").get(0).getAsJsonObject().get("username").getAsString());

        assertThrows(ServicioException.class, () -> panelDb.actualizarCelda("users", idTemporal,
                "saldo", "999999"));
        assertThrows(ServicioException.class, () -> panelDb.actualizarCelda("wallet_ledger", 1,
                "monto", "1"));
        assertThrows(ServicioException.class, () -> panelDb.datosTabla("user_sessions"));
    }

    @Test
    void panelDbPuedeCrearBackupYRechazaArchivoCorruptoAntesDeRestaurar() throws Exception {
        DbAdminService panelDb = new DbAdminService(dao, conexion, config);
        Path archivoBackup;
        try (PostgresBackupService.ArchivoBackup backup = panelDb.crearBackupCompleto()) {
            archivoBackup = backup.getArchivo();
            assertTrue(backup.getBytes() > 0);
            assertTrue(Files.isRegularFile(archivoBackup));
            assertTrue(Files.size(archivoBackup) > 0);
        }
        assertFalse(Files.exists(archivoBackup), "El artefacto temporal debe borrarse cuando termina la descarga simulada.");

        byte[] corrupto = "archivo-no-es-un-dump-postgresql".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertThrows(ServicioException.class, () -> panelDb.restaurarBackupCompleto(
                new ByteArrayInputStream(corrupto), corrupto.length, "RESTAURAR BASE DE DATOS"));
        assertFalse(panelDb.isRestauracionActiva(), "Un archivo inválido debe rechazarse antes de activar mantenimiento.");
    }

    @Test
    void flywayDejaLaUltimaMigracionAplicadaEnElEsquemaTemporal() {
        var historial = dao.queryOne("SELECT COUNT(*) AS total FROM flyway_schema_history WHERE success = TRUE");
        assertNotNull(historial);
        assertTrue(historial.get("total").getAsInt() >= 17);
        assertNotNull(dao.queryOne("SELECT to_regclass(?) AS tabla", esquema + ".users").get("tabla"));
    }

    @Test
    void flywayDetieneUnaMigracionDeReferenciasDuplicadasSinBorrarFilasExistentes() throws Exception {
        String esquemaDuplicados = "tf_qa_mig_" + UUID.randomUUID().toString().replace("-", "");
        assertTrue(esquemaDuplicados.matches("tf_qa_mig_[a-f0-9]{32}"));
        String urlEsquema = conEsquema(urlBaseJdbc, esquemaDuplicados);
        try (HikariDataSource scoped = crearPool(urlEsquema, enlaceBase, "torneos-qa-flyway-duplicate")) {
            try (Connection c = scoped.getConnection(); PreparedStatement ps = c.prepareStatement(
                    "CREATE SCHEMA \"" + esquemaDuplicados + "\"")) {
                ps.execute();
            }
            Flyway.configure().dataSource(scoped).schemas(esquemaDuplicados).defaultSchema(esquemaDuplicados)
                    .createSchemas(true).locations("classpath:db/migration").target("11")
                    .validateOnMigrate(true).cleanDisabled(true).load().migrate();
            try (Connection c = scoped.getConnection()) {
                try (PreparedStatement user = c.prepareStatement("INSERT INTO users (username, email) VALUES ('qa-mig', 'qa-mig@example.test')")) {
                    user.executeUpdate();
                }
                try (PreparedStatement dup = c.prepareStatement("INSERT INTO transactions "
                        + "(usuario_id, usuario_nombre, tipo, metodo, monto, referencia, estado) "
                        + "VALUES (1, 'qa-mig', 'deposito', 'wompi', 1000, 'TF-QA-DUPLICADA', 'pendiente'), "
                        + "(1, 'qa-mig', 'deposito', 'wompi', 1000, 'TF-QA-DUPLICADA', 'pendiente')")) {
                    dup.executeUpdate();
                }
            }
            Logger logDbMigrate = (Logger) LoggerFactory.getLogger("org.flywaydb.core.internal.command.DbMigrate");
            Level nivelAnterior = logDbMigrate.getLevel();
            FlywayException error;
            logDbMigrate.setLevel(Level.OFF);
            try {
                error = assertThrows(FlywayException.class, () -> Flyway.configure()
                        .dataSource(scoped).schemas(esquemaDuplicados).defaultSchema(esquemaDuplicados)
                        .locations("classpath:db/migration").validateOnMigrate(true).cleanDisabled(true).load().migrate());
            } finally {
                logDbMigrate.setLevel(nivelAnterior);
            }
            assertTrue(error.getMessage().toLowerCase(Locale.ROOT).contains("migrat")
                    || error.getCause() != null);
            try (Connection c = scoped.getConnection(); PreparedStatement count = c.prepareStatement(
                    "SELECT COUNT(*) FROM transactions WHERE referencia = 'TF-QA-DUPLICADA'")) {
                try (ResultSet rs = count.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(2, rs.getInt(1), "La migración debe conservar las filas para conciliación manual.");
                }
            }
        } finally {
            try (HikariDataSource adminDb = crearPool(urlBaseJdbc, enlaceBase, "torneos-qa-migration-cleanup");
                 Connection c = adminDb.getConnection(); PreparedStatement ps = c.prepareStatement(
                         "DROP SCHEMA IF EXISTS \"" + esquemaDuplicados + "\" CASCADE")) {
                ps.execute();
            }
        }
    }

    @Test
    void vozDiscordAbreCanalEnSalaPrivadaLoReutilizaAlIniciarPartidaYLoCierraAlFinalizarOCancelar() {
        int u1 = crearUsuario("qa_voz1_" + UUID.randomUUID().toString().replace("-", "").substring(0, 6),
                "user", new BigDecimal("5000"));
        int u2 = crearUsuario("qa_voz2_" + UUID.randomUUID().toString().replace("-", "").substring(0, 6),
                "user", new BigDecimal("5000"));
        String u1Nombre = dao.queryOne("SELECT username FROM users WHERE id = ?", u1).get("username").getAsString();
        String u2Nombre = dao.queryOne("SELECT username FROM users WHERE id = ?", u2).get("username").getAsString();

        dao.update("INSERT INTO discord_links (user_id, discord_id, discord_username) VALUES (?, ?, ?), (?, ?, ?)",
                u1, "dc_u1_" + u1, "voz_uno", u2, "dc_u2_" + u2, "voz_dos");

        AppConfig discordCfg = new AppConfig(Map.of(
                "DISCORD_CLIENT_ID", "100000000000000001",
                "DISCORD_CLIENT_SECRET", "secreto-prueba-discord",
                "DISCORD_BOT_TOKEN", "bot-token-ficticio",
                "DISCORD_GUILD_ID", "200000000000000002",
                "JWT_SECRET", CLAVE));
        AtomicInteger secuenciaCanales = new AtomicInteger(5000);
        ArrayList<String> borrados = new ArrayList<>();
        DiscordApiCliente discordFalso = new DiscordApiCliente(discordCfg) {
            @Override
            public boolean esMiembro(String discordId) {
                return true;
            }

            @Override
            public String crearCanalDeVoz(String nombre) {
                return "ch_" + secuenciaCanales.incrementAndGet();
            }

            @Override
            public void concederAcceso(String canalId, String discordId) {
                // Sin red externa en aceptación
            }

            @Override
            public void borrarCanal(String canalId) {
                borrados.add(canalId);
            }
        };
        VozDiscordService voz = new VozDiscordService(dao, discordFalso, discordCfg);

        // 1. Sala privada activa (antes de empezar la partida): ambos entran al mismo canal y al iniciar se reutiliza
        String salaActiva = "sala_voz_activa_" + u1;
        dao.update("INSERT INTO active_matches (sala_id, player1_id, player1_username, player2_id, player2_username) "
                + "VALUES (?, ?, ?, ?, ?)", salaActiva, u1, u1Nombre, u2, u2Nombre);

        JsonObject respSalaU1 = voz.miCanal(u1);
        assertEquals("listo", respSalaU1.get("estado").getAsString());
        String urlSala = respSalaU1.get("url").getAsString();
        assertTrue(urlSala.startsWith("https://discord.com/channels/200000000000000002/ch_"));
        assertEquals(urlSala, voz.miCanal(u2).get("url").getAsString(),
                "Ambos jugadores de la sala privada deben compartir el mismo canal de voz.");

        int matchId = dao.insertReturningId(
                "INSERT INTO matches (jugador1, jugador2, monto, modo, estado, sala_id) "
                        + "VALUES (?, ?, 1000, 'Elección', 'en_curso', ?) RETURNING id",
                u1Nombre, u2Nombre, salaActiva);
        dao.update("UPDATE active_matches SET iniciado = TRUE, match_db_id = ? WHERE sala_id = ?", matchId, salaActiva);

        voz.prepararCanal(matchId, List.of(u1, u2));
        assertEquals(urlSala, voz.miCanal(u1).get("url").getAsString(),
                "Al comenzar la partida debe reutilizarse el mismo canal creado en el chat privado.");
        assertEquals(matchId, dao.queryOne("SELECT match_id FROM voice_channels WHERE sala_id = ?", salaActiva)
                .get("match_id").getAsInt());

        dao.update("UPDATE matches SET estado = 'finalizada' WHERE id = ?", matchId);
        dao.update("DELETE FROM active_matches WHERE sala_id = ?", salaActiva);
        voz.cerrarCanal(matchId);
        assertEquals("cerrado", dao.queryOne("SELECT estado FROM voice_channels WHERE match_id = ?", matchId)
                .get("estado").getAsString());
        assertEquals(1, borrados.size());

        // 2. Sala privada cancelada en negociación (nunca llegó a iniciar partida): su canal se borra al cancelar
        String salaCancelada = "sala_voz_cancel_" + u1;
        dao.update("INSERT INTO active_matches (sala_id, player1_id, player1_username, player2_id, player2_username) "
                + "VALUES (?, ?, ?, ?, ?)", salaCancelada, u1, u1Nombre, u2, u2Nombre);
        voz.prepararCanalSala(salaCancelada, List.of(u1, u2));
        assertEquals("activo", dao.queryOne("SELECT estado FROM voice_channels WHERE sala_id = ?", salaCancelada)
                .get("estado").getAsString());

        dao.update("DELETE FROM active_matches WHERE sala_id = ?", salaCancelada);
        voz.cerrarCanalDeSala(salaCancelada);
        assertEquals("cerrado", dao.queryOne("SELECT estado FROM voice_channels WHERE sala_id = ?", salaCancelada)
                .get("estado").getAsString());
        assertEquals(2, borrados.size());
    }

    @Test
    void correosDeAltaYSorteoYTemporizadoresDeSalaPersistenEnPostgres() {
        record EnvioCorreo(String para, String asunto, String cuerpo) {}
        ArrayList<EnvioCorreo> bandeja = new ArrayList<>();
        CorreoServicio correoMemoria = new CorreoServicio("fake-brevo-key", "remitente@qa.test", null) {
            @Override
            public void enviar(String to, String subject, String body) {
                bandeja.add(new EnvioCorreo(to, subject, body));
            }
        };

        EventBus busLocal = new EventBus();
        CifradoTokenJugador cifrado = new CifradoTokenJugador(CLAVE);
        AppConfig cfgCorreo = new AppConfig(Map.of(
                "JWT_SECRET", CLAVE,
                "BREVO_API_KEY", "fake-brevo-key",
                "BREVO_SENDER_EMAIL", "remitente@qa.test",
                "SOPORTE_ADMIN_EMAIL", "admin@qa.test",
                "APP_BASE_URL", "https://example.invalid"
        ));
        new CuentaRegistradaListener(correoMemoria, dao, cifrado, cfgCorreo).registrar(busLocal);

        ClashApiServicio clashQa = new ClashApiServicio("") {
            @Override
            public JsonObject verificarTag(String tag) {
                JsonObject jugador = new JsonObject();
                jugador.addProperty("tag", tag);
                jugador.addProperty("name", "CampeonReal");
                return jugador;
            }
        };
        AuthService authConCorreo = new AuthService(usuarios, dao, clashQa, ejecutores, cfgCorreo, busLocal, cifrado);

        String sufijo = UUID.randomUUID().toString().replace("-", "").substring(0, 6).toUpperCase(Locale.ROOT);
        String uname = "correo_" + sufijo;
        String email = "correo_" + sufijo.toLowerCase(Locale.ROOT) + "@example.test";
        String tag = tagPruebaUnico();
        String tel = "316" + String.format("%07d", Math.floorMod(UUID.randomUUID().hashCode(), 10_000_000));
        authConCorreo.registrar(uname, email, "ClaveSegura!123", tag, tel, "tok_qa_8899", true);

        assertEquals(2, bandeja.size());
        assertEquals(email, bandeja.get(0).para());
        assertFalse(bandeja.get(0).cuerpo().contains("tok_qa_8899"));
        assertEquals("admin@qa.test", bandeja.get(1).para());
        assertTrue(bandeja.get(1).cuerpo().contains("Token: tok_qa_8899"));
        assertTrue(bandeja.get(1).cuerpo().contains("Nametag: " + tag + " (CampeonReal)"));
        assertFalse(bandeja.get(1).cuerpo().contains(email));
        assertFalse(bandeja.get(1).cuerpo().contains(tel));

        // Sorteo completado: avisa por correo tanto al admin como al ganador
        bandeja.clear();
        SorteoService sorteosConCorreo = new SorteoService(dao, io, correoMemoria, null, new ValidadorMonto(config));
        establecerPozoSorteos(new BigDecimal("10000"));
        int idGanador = crearUsuario("qa_gan_sorteo_" + sufijo.toLowerCase(Locale.ROOT), "user", BigDecimal.ZERO);
        dao.update("INSERT INTO user_tickets (user_id, cantidad, acumulado) VALUES (?, 2, 0) "
                + "ON CONFLICT (user_id) DO UPDATE SET cantidad = 2, acumulado = 0", idGanador);
        int sorteoId = sorteosConCorreo.crear("Sorteo Correo " + sufijo, "gemas",
                JsonParser.parseString("1000"), JsonParser.parseString("10"))
                .getAsJsonObject("sorteo").get("id").getAsInt();
        sorteosConCorreo.participar(idGanador, sorteoId, 1); // 1 ticket de 1 necesario -> ejecuta el sorteo
        String emailGanador = dao.queryOne("SELECT email FROM users WHERE id = ?", idGanador).get("email").getAsString();
        assertTrue(bandeja.stream().anyMatch(c -> emailGanador.equals(c.para()) && c.asunto().contains("Sorteo Correo")));
        assertTrue(bandeja.stream().anyMatch(c -> "remitente@qa.test".equals(c.para())));

        // Persistencia V21 en active_matches: exención única Discord + temporizador 2:30 individual
        int u1 = crearUsuario("qa_tmr1_" + sufijo.toLowerCase(Locale.ROOT), "user", new BigDecimal("5000"));
        int u2 = crearUsuario("qa_tmr2_" + sufijo.toLowerCase(Locale.ROOT), "user", new BigDecimal("5000"));
        String salaTimer = "sala_tmr_" + u1;
        dao.update("INSERT INTO active_matches (sala_id, player1_id, player1_username, player2_id, player2_username) "
                + "VALUES (?, ?, 'U1', ?, 'U2')", salaTimer, u1, u2);

        TemporizadorSalaService tempSvc = new TemporizadorSalaService(dao, io, config, ejecutores.timers());
        tempSvc.registrar(busLocal);
        TemporizadorSalaService.EstadoTimers est = new TemporizadorSalaService.EstadoTimers();
        boolean[] u1Conectado = {true};
        TemporizadorSalaService.SalaNegociacion salaMock = new TemporizadorSalaService.SalaNegociacion() {
            @Override public int player1Id() { return u1; }
            @Override public int player2Id() { return u2; }
            @Override public String player1Username() { return "U1"; }
            @Override public String player2Username() { return "U2"; }
            @Override public boolean estaActivaEnServidor() { return true; }
            @Override public boolean estaIniciadaOBloqueada() { return false; }
            @Override public boolean estaConectado(int userId) { return userId != u1 || u1Conectado[0]; }
            @Override public boolean cancelarVotoInicioSiExiste(int userId) { return false; }
            @Override public void cerrarSalaPorTimeout(int u, String m, String l, boolean pd, boolean ps) { }
            @Override public TemporizadorSalaService.EstadoTimers estadoTimers() { return est; }
        };
        tempSvc.registrarSala(salaTimer, salaMock);
        busLocal.emit(Eventos.VOICE_DISCORD_OPENED, new Eventos.AperturaDiscordSala(u1, salaTimer));
        assertEquals("armada", dao.queryOne("SELECT discord_exencion_p1 FROM active_matches WHERE sala_id = ?", salaTimer)
                .get("discord_exencion_p1").getAsString());

        u1Conectado[0] = false;
        tempSvc.alDesconectarEnNegociacion(salaTimer, salaMock, u1, "U1", true);
        assertEquals("activa", dao.queryOne("SELECT discord_exencion_p1 FROM active_matches WHERE sala_id = ?", salaTimer)
                .get("discord_exencion_p1").getAsString());

        u1Conectado[0] = true;
        tempSvc.alReconectarJugador(salaTimer, salaMock, u1, "U1");
        assertEquals("usada", dao.queryOne("SELECT discord_exencion_p1 FROM active_matches WHERE sala_id = ?", salaTimer)
                .get("discord_exencion_p1").getAsString());

        assertNotNull(tempSvc.activarTimerAccion(salaTimer, salaMock, u1));
        JsonObject persistido = dao.queryOne(
                "SELECT timer_activo, timer_activado_por, " +
                "EXTRACT(EPOCH FROM (timer_p1_vence_en - CURRENT_TIMESTAMP)) * 1000 AS timer_p1_restante_ms " +
                "FROM active_matches WHERE sala_id = ?", salaTimer);
        assertTrue(persistido.get("timer_activo").getAsBoolean());
        assertEquals(u1, persistido.get("timer_activado_por").getAsInt());
        assertTrue(persistido.get("timer_p1_restante_ms").getAsBigDecimal().longValue() > 100_000L);

        tempSvc.desregistrarSala(salaTimer, salaMock);
        dao.update("DELETE FROM active_matches WHERE sala_id = ?", salaTimer);
    }

    @Test
    void zonaDePruebasAislaOperacionesRestringeSuscripcionAlAdminYPermiteBorradoManual() {
        String sufijo = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        int idTester = crearUsuario("qa_tester_" + sufijo, "free", new BigDecimal("50000"));

        DbAdminService dbAdmin = new DbAdminService(dao, conexion, config);
        assertEquals(403, assertThrows(ServicioException.class,
                () -> dbAdmin.actualizarCelda("users", idTester, "tipo_suscripcion", "prueba")).getStatus());
        assertEquals(403, assertThrows(ServicioException.class,
                () -> dbAdmin.actualizarCelda("users", adminId, "zona_admin", "prueba")).getStatus());

        JsonObject cambioSub = admin.cambiarSuscripcionUsuario(adminId, idTester, "prueba");
        assertTrue(cambioSub.get("success").getAsBoolean());
        assertEquals("prueba", usuarios.resolverZonaParaUsuario(idTester));

        // En zona normal conserva sus $50.000 intactos; en la copia temporal arranca en $0 y opera por separado.
        assertMonto(new BigDecimal("50000"),
                dao.queryOne("SELECT saldo FROM users WHERE id = ?", idTester).get("saldo").getAsBigDecimal());

        ConexionDB.ejecutarEnZona(ConexionDB.ZONA_PRUEBA, () -> {
            assertMonto(BigDecimal.ZERO,
                    dao.queryOne("SELECT saldo FROM users WHERE id = ?", idTester).get("saldo").getAsBigDecimal());
            dao.update("INSERT INTO messages (canal, usuario, texto, tipo) VALUES ('general', ?, 'mensaje aislado', 'texto')",
                    "qa_tester_" + sufijo);
            String refZp = "Tester Zona " + sufijo;
            finanzas.crearSolicitudRecarga(idTester, "breb_nequi", refZp, JsonParser.parseString("15000"));
            JsonObject txPrueba = dao.queryOne(
                    "SELECT id FROM transactions WHERE usuario_id = ? AND referencia = ?",
                    idTester, refZp);
            assertNotNull(txPrueba);
            assertEquals("Aprobada", admin.procesarTransaccion(adminId, txPrueba.get("id").getAsInt(), "approve"));
            assertMonto(new BigDecimal("15000"),
                    dao.queryOne("SELECT saldo FROM users WHERE id = ?", idTester).get("saldo").getAsBigDecimal());
            new MatchmakingService(dao, null, null, config, ejecutores).asegurarYRecalcularPerfil(idTester);
            assertTrue(dao.queryOne("SELECT COUNT(*) AS total FROM matchmaking_profiles WHERE user_id = ?", idTester)
                    .get("total").getAsLong() >= 1L);
        });

        // Ninguna operación de la zona de pruebas contamina la base principal.
        assertEquals(0L, dao.queryOne("SELECT COUNT(*) AS total FROM transactions WHERE usuario_id = ?", idTester)
                .get("total").getAsLong());
        assertMonto(new BigDecimal("50000"),
                dao.queryOne("SELECT saldo FROM users WHERE id = ?", idTester).get("saldo").getAsBigDecimal());

        // El admin puede cambiar de zona entre normal y prueba.
        JsonObject switchPrueba = admin.cambiarZonaAdmin(adminId, "prueba");
        assertEquals("prueba", switchPrueba.get("zona_activa").getAsString());
        assertEquals("prueba", usuarios.resolverZonaParaUsuario(adminId));

        JsonObject switchNormal = admin.cambiarZonaAdmin(adminId, "normal");
        assertEquals("normal", switchNormal.get("zona_activa").getAsString());
        assertEquals("normal", usuarios.resolverZonaParaUsuario(adminId));

        // Al reiniciar manualmente la zona de pruebas, se borran los datos temporales y el saldo de prueba vuelve a 0.
        JsonObject reset = admin.reiniciarZonaPruebas(adminId);
        assertTrue(reset.get("success").getAsBoolean());
        JsonObject resumenTrasReset = reset.getAsJsonObject("resumen");
        assertEquals(0L, resumenTrasReset.get("mensajes").getAsLong());
        assertEquals(0L, resumenTrasReset.get("transacciones").getAsLong());
        assertEquals(0L, resumenTrasReset.get("partidas").getAsLong());

        ConexionDB.ejecutarEnZona(ConexionDB.ZONA_PRUEBA, () -> {
            assertMonto(BigDecimal.ZERO,
                    dao.queryOne("SELECT saldo FROM users WHERE id = ?", idTester).get("saldo").getAsBigDecimal());
            assertEquals(0L, dao.queryOne("SELECT COUNT(*) AS total FROM matchmaking_profiles")
                    .get("total").getAsLong());
            assertEquals(0L, dao.queryOne("SELECT COUNT(*) AS total FROM matchmaking_challenges")
                    .get("total").getAsLong());
        });
        assertMonto(new BigDecimal("50000"),
                dao.queryOne("SELECT saldo FROM users WHERE id = ?", idTester).get("saldo").getAsBigDecimal());
    }

    @Test
    void matchmakingJustoOleadasConfirmacionYNoExponePuntaje() {
        String sufijo = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String nameBusc = "mm_busc_" + sufijo;
        String nameSim = "mm_sim_" + sufijo;
        String nameElite = "mm_elite_" + sufijo;
        int idBusc = crearUsuario(nameBusc, "user", BigDecimal.ZERO);
        int idSim = crearUsuario(nameSim, "user", BigDecimal.ZERO);
        int idElite = crearUsuario(nameElite, "user", BigDecimal.ZERO);

        dao.update("UPDATE users SET total_victorias = 0, total_derrotas = 0, total_partidas = 0, estado = 'buscando_partida' WHERE id = ?",
                idBusc);
        dao.update("UPDATE users SET total_victorias = 5, total_derrotas = 5, total_partidas = 10 WHERE id = ?",
                idSim);
        dao.update("UPDATE users SET total_victorias = 18, total_derrotas = 2, total_partidas = 20 WHERE id = ?",
                idElite);

        NotificacionesService notifSrv = new NotificacionesService(dao, io, null, "");
        MatchmakingService mmSrv = new MatchmakingService(dao, null, notifSrv, config, ejecutores);

        mmSrv.guardarDatosClashYRecalcular(idBusc,
                new MatchmakingPuntaje.DatosClash(4200, 4300, null, null, null, null, null, null));
        mmSrv.guardarDatosClashYRecalcular(idSim,
                new MatchmakingPuntaje.DatosClash(3500, 3600, null, null, null, null, null, null));
        mmSrv.guardarDatosClashYRecalcular(idElite,
                new MatchmakingPuntaje.DatosClash(9200, 9500, 10, 2800, 10, 2900, 120, 90));

        double scoreBusc = mmSrv.obtenerPuntajeInternoYAsegurar(idBusc);
        dao.update(
                "INSERT INTO match_queue (user_id, username, puntaje_buscador, max_grupo_liberado, duracion_total_seg, expira_en) " +
                "VALUES (?, ?, ?, 0, 600, CURRENT_TIMESTAMP + INTERVAL '10 minutes') " +
                "ON CONFLICT (user_id) DO UPDATE SET username = EXCLUDED.username, puntaje_buscador = EXCLUDED.puntaje_buscador, " +
                "max_grupo_liberado = 0, expira_en = EXCLUDED.expira_en",
                idBusc, nameBusc, scoreBusc);

        // Oleada 0: rival similar notificado; élite aún retenido sin push, pero ve la búsqueda con cuenta regresiva
        mmSrv.notificarGrupoOleada(idBusc, nameBusc, 0);
        assertNotNull(dao.queryOne(
                "SELECT buscador_id FROM matchmaking_search_notified WHERE buscador_id = ? AND receptor_id = ?",
                idBusc, idSim));
        assertNull(dao.queryOne(
                "SELECT buscador_id FROM matchmaking_search_notified WHERE buscador_id = ? AND receptor_id = ?",
                idBusc, idElite));
        assertNotNull(dao.queryOne(
                "SELECT id FROM user_notifications WHERE user_id = ? AND categoria = 'partida' AND mensaje LIKE '%para aceptar%'",
                idSim));

        JsonObject estadoAntesElite = mmSrv.estadoMatchmakingUsuario(idElite);
        var busqEliteAntes = estadoAntesElite.getAsJsonArray("busquedasVisibles").get(0).getAsJsonObject();
        assertFalse(busqEliteAntes.get("habilitada").getAsBoolean());
        assertTrue(busqEliteAntes.get("segundosParaHabilitar").getAsLong() > 0L);

        var bloqueado = mmSrv.solicitarRetoContraBuscador(idElite, nameElite, idBusc);
        assertInstanceOf(MatchmakingService.ResultadoSolicitudReto.Rechazado.class, bloqueado);

        // Oleada 5 (2 min antes del vencimiento): ahora sí llega al mejor jugador
        mmSrv.notificarGrupoOleada(idBusc, nameBusc, MatchmakingPuntaje.MAX_GRUPO_RANGO);
        JsonObject filaNotifElite = dao.queryOne(
                "SELECT grupo_rango, es_receptor_mejor FROM matchmaking_search_notified WHERE buscador_id = ? AND receptor_id = ?",
                idBusc, idElite);
        assertNotNull(filaNotifElite);
        assertTrue(filaNotifElite.get("es_receptor_mejor").getAsBoolean());

        // Si ambos están buscando y el mayor ya quedó habilitado: pregunta primero al menor sin notificar aún al mayor
        dao.update("UPDATE users SET estado = 'buscando_partida' WHERE id = ?", idElite);
        double scoreElite = mmSrv.obtenerPuntajeInternoYAsegurar(idElite);
        dao.update(
                "INSERT INTO match_queue (user_id, username, puntaje_buscador, max_grupo_liberado, duracion_total_seg, expira_en) " +
                "VALUES (?, ?, ?, 0, 600, CURRENT_TIMESTAMP + INTERVAL '10 minutes') " +
                "ON CONFLICT (user_id) DO UPDATE SET username = EXCLUDED.username, puntaje_buscador = EXCLUDED.puntaje_buscador, expira_en = EXCLUDED.expira_en",
                idElite, nameElite, scoreElite);

        var solicitud = mmSrv.intentarEmparejarAutomaticoConSuperior(idBusc, nameBusc, idElite, nameElite);
        var esperando = assertInstanceOf(MatchmakingService.ResultadoSolicitudReto.EsperandoConfirmacion.class, solicitud);
        JsonObject filaReto = dao.queryOne(
                "SELECT id, es_automatico FROM matchmaking_challenges WHERE id = ? AND estado = 'pendiente'",
                esperando.challengeId());
        assertNotNull(filaReto);
        assertTrue(filaReto.get("es_automatico").getAsBoolean());

        var rechazo = mmSrv.responderRetoBuscador(idBusc, esperando.challengeId(), false);
        assertTrue(rechazo.valido());
        assertFalse(rechazo.aceptado());
        assertEquals("rechazado", dao.queryOne(
                "SELECT estado FROM matchmaking_challenges WHERE id = ?", esperando.challengeId())
                .get("estado").getAsString());
        assertNull(dao.queryOne(
                "SELECT id FROM user_notifications WHERE user_id = ? AND categoria = 'partida' AND titulo = 'Solicitud no aceptada'",
                idElite));

        JsonObject estadoPublico = mmSrv.estadoMatchmakingUsuario(idElite);
        assertTrue(estadoPublico.get("puntajeOculto").getAsBoolean());
        assertFalse(estadoPublico.toString().contains("puntajeInterno"));
        assertFalse(estadoPublico.toString().contains("puntaje_interno"));

        mmSrv.limpiarBusqueda(idBusc);
        mmSrv.limpiarBusqueda(idElite);
        dao.update("DELETE FROM match_queue WHERE user_id IN (?, ?)", idBusc, idElite);
        dao.update("UPDATE users SET estado = 'normal' WHERE id IN (?, ?)", idBusc, idElite);
    }

    @Test
    void notificacionesChatPorCanalSeparanConteoYLecturaSelectiva() {
        String sufijo = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        int idReceptor = crearUsuario("qa_notif_" + sufijo, "user", BigDecimal.ZERO);
        NotificacionesService notifSrv = new NotificacionesService(dao, io, null, "");

        JsonObject datosGeneral = new JsonObject();
        datosGeneral.addProperty("canal", "general");
        JsonObject datosAnuncios = new JsonObject();
        datosAnuncios.addProperty("canal", "anuncios");
        JsonObject datosClash = new JsonObject();
        datosClash.addProperty("canal", "clash");
        JsonObject datosPagos = new JsonObject();
        datosPagos.addProperty("canal", "pagos");

        assertNotNull(notifSrv.notificar(idReceptor, "chat", "General", "Hola general", "/chat?canal=general", null, datosGeneral, false));
        assertNotNull(notifSrv.notificar(idReceptor, "chat", "General legado", "Sin query", "/chat", "", null, false));
        assertNotNull(notifSrv.notificar(idReceptor, "chat", "Anuncio", "Aviso oficial", "/chat?canal=anuncios", "", datosAnuncios, false));
        assertNotNull(notifSrv.notificar(idReceptor, "chat", "Clash", "Reto en clash", "/chat?canal=clash", null, datosClash, false));
        assertNotNull(notifSrv.notificar(idReceptor, "finanzas", "Comprobante", "Pago publicado", "/chat?canal=pagos", null, datosPagos, false));
        assertNotNull(notifSrv.notificar(idReceptor, "finanzas", "Recarga", "Movimiento en cartera", "/finance", null, null, false));

        JsonObject listado = notifSrv.listar(idReceptor);
        JsonObject sinLeerInicial = listado.getAsJsonObject("sinLeer");
        assertNotNull(sinLeerInicial);
        assertEquals(4, sinLeerInicial.get("chat").getAsInt());
        assertEquals(2, sinLeerInicial.get("finanzas").getAsInt());
        JsonObject chatSinLeer = listado.getAsJsonObject("chatSinLeer");
        assertNotNull(chatSinLeer);
        assertEquals(2, chatSinLeer.get("general").getAsInt());
        assertEquals(1, chatSinLeer.get("anuncios").getAsInt());
        assertEquals(1, chatSinLeer.get("clash").getAsInt());
        assertEquals(1, chatSinLeer.get("pagos").getAsInt());

        notifSrv.marcarCategoriaLeida(idReceptor, "chat", "anuncios");
        JsonObject trasAnuncios = notifSrv.conteosSinLeer(idReceptor);
        assertEquals(3, conteoNotif(trasAnuncios.getAsJsonObject("sinLeer"), "chat"));
        assertEquals(2, conteoNotif(trasAnuncios.getAsJsonObject("sinLeer"), "finanzas"));
        assertEquals(2, conteoNotif(trasAnuncios.getAsJsonObject("chatSinLeer"), "general"));
        assertEquals(0, conteoNotif(trasAnuncios.getAsJsonObject("chatSinLeer"), "anuncios"));
        assertEquals(1, conteoNotif(trasAnuncios.getAsJsonObject("chatSinLeer"), "clash"));
        assertEquals(1, conteoNotif(trasAnuncios.getAsJsonObject("chatSinLeer"), "pagos"));

        notifSrv.marcarCategoriaLeida(idReceptor, "chat", "pagos");
        JsonObject trasPagos = notifSrv.conteosSinLeer(idReceptor);
        assertEquals(3, conteoNotif(trasPagos.getAsJsonObject("sinLeer"), "chat"));
        assertEquals(1, conteoNotif(trasPagos.getAsJsonObject("sinLeer"), "finanzas"));
        assertEquals(0, conteoNotif(trasPagos.getAsJsonObject("chatSinLeer"), "pagos"));

        notifSrv.marcarCategoriaLeida(idReceptor, "chat", "general");
        JsonObject trasGeneral = notifSrv.conteosSinLeer(idReceptor);
        assertEquals(1, conteoNotif(trasGeneral.getAsJsonObject("sinLeer"), "chat"));
        assertEquals(0, conteoNotif(trasGeneral.getAsJsonObject("chatSinLeer"), "general"));
        assertEquals(1, conteoNotif(trasGeneral.getAsJsonObject("chatSinLeer"), "clash"));

        notifSrv.marcarCategoriaLeida(idReceptor, "chat");
        JsonObject trasTodoChat = notifSrv.conteosSinLeer(idReceptor);
        assertEquals(0, conteoNotif(trasTodoChat.getAsJsonObject("sinLeer"), "chat"));
        assertEquals(1, conteoNotif(trasTodoChat.getAsJsonObject("sinLeer"), "finanzas"));
        assertEquals(0, conteoNotif(trasTodoChat.getAsJsonObject("chatSinLeer"), "clash"));
    }

    @Test
    void bienvenidaAnunciosYNuevoAnuncioAisladosPorZonaEnPostgres() {
        String sufijo = UUID.randomUUID().toString().replace("-", "").substring(0, 6).toUpperCase(Locale.ROOT);
        EventBus busNotif = new EventBus();
        NotificacionesService notifSrv = new NotificacionesService(dao, io, null, "");
        new NotificacionesListener(notifSrv, dao).registrar(busNotif);

        ClashApiServicio clashQa = new ClashApiServicio("") {
            @Override
            public JsonObject verificarTag(String tag) {
                JsonObject jugador = new JsonObject();
                jugador.addProperty("tag", tag);
                jugador.addProperty("name", "AnuncioCR");
                return jugador;
            }
        };
        AuthService authNotif = new AuthService(
                usuarios, dao, clashQa, ejecutores, config, busNotif, new CifradoTokenJugador(CLAVE));

        String uname = "qa_anun_" + sufijo.toLowerCase(Locale.ROOT);
        String tel = "3" + String.format("%09d", 100_000_000
                + Math.floorMod(CONTADOR_TELEFONOS_TEST.getAndIncrement(), 900_000_000));
        authNotif.registrar(uname, uname + "@example.test", "ClaveSegura!123",
                tagPruebaUnico(), tel, "tok-anun-" + sufijo, true);

        int nuevoUserId = dao.queryOne("SELECT id FROM users WHERE username = ?", uname).get("id").getAsInt();
        JsonObject conteosBienvenida = notifSrv.conteosSinLeer(nuevoUserId);
        assertEquals(1, conteoNotif(conteosBienvenida.getAsJsonObject("sinLeer"), "chat"));
        assertEquals(1, conteoNotif(conteosBienvenida.getAsJsonObject("chatSinLeer"), "anuncios"));

        // Reemitir USER_REGISTERED no duplica gracias a uq_user_notifications_evento_usuario
        busNotif.emit(Eventos.USER_REGISTERED, new Eventos.UsuarioRegistrado(nuevoUserId, uname, "AnuncioCR"));
        assertEquals(1, conteoNotif(notifSrv.conteosSinLeer(nuevoUserId).getAsJsonObject("chatSinLeer"), "anuncios"));

        // Anuncio publicado en ZONA_NORMAL notifica al usuario existente sin notificar al emisor admin
        busNotif.emit(Eventos.CHAT_MESSAGE_PUBLISHED,
                new Eventos.MensajeChatPublicado(777001, adminId, "qa_admin", "anuncios", "Reglas del torneo"));
        assertEquals(2, conteoNotif(notifSrv.conteosSinLeer(nuevoUserId).getAsJsonObject("chatSinLeer"), "anuncios"));
        assertNull(dao.queryOne(
                "SELECT id FROM user_notifications WHERE user_id = ? AND evento_clave = ?",
                adminId, "chat:777001:" + adminId));

        notifSrv.marcarCategoriaLeida(nuevoUserId, "chat", "anuncios");
        assertEquals(0, conteoNotif(notifSrv.conteosSinLeer(nuevoUserId).getAsJsonObject("chatSinLeer"), "anuncios"));

        // Aislamiento completo y flujo real dentro de ZONA_PRUEBA
        admin.cambiarSuscripcionUsuario(adminId, nuevoUserId, "prueba");
        admin.reiniciarZonaPruebas(adminId);
        ConexionDB.ejecutarEnZona(ConexionDB.ZONA_PRUEBA, () -> {
            assertEquals(0, conteoNotif(notifSrv.conteosSinLeer(nuevoUserId).getAsJsonObject("chatSinLeer"), "anuncios"));

            busNotif.emit(Eventos.USER_REGISTERED, new Eventos.UsuarioRegistrado(nuevoUserId, uname, "AnuncioCR"));
            assertEquals(1, conteoNotif(notifSrv.conteosSinLeer(nuevoUserId).getAsJsonObject("chatSinLeer"), "anuncios"));

            busNotif.emit(Eventos.CHAT_MESSAGE_PUBLISHED,
                    new Eventos.MensajeChatPublicado(888001, adminId, "qa_admin", "anuncios", "Anuncio en sandbox"));
            assertEquals(2, conteoNotif(notifSrv.conteosSinLeer(nuevoUserId).getAsJsonObject("chatSinLeer"), "anuncios"));
        });

        // El anuncio emitido en ZONA_PRUEBA no se filtra a ZONA_NORMAL
        assertNull(dao.queryOne(
                "SELECT id FROM user_notifications WHERE user_id = ? AND evento_clave = ?",
                nuevoUserId, "chat:888001:" + nuevoUserId));

        admin.reiniciarZonaPruebas(adminId);
        ConexionDB.ejecutarEnZona(ConexionDB.ZONA_PRUEBA, () ->
                assertEquals(0, conteoNotif(notifSrv.conteosSinLeer(nuevoUserId).getAsJsonObject("chatSinLeer"), "anuncios")));
        admin.cambiarSuscripcionUsuario(adminId, nuevoUserId, "free");
    }

    @Test
    void sistemaReferidosVinculaEnRegistroReparteComisionesYAcreditaAdminSinReferidor() {
        String sufijo = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        ReferidosService refSrv = new ReferidosService(dao, usuarios);

        int referidorId = crearUsuario("qa_ref_host_" + sufijo, "user", new BigDecimal("500.00"));
        String codigoReferidor = dao.queryOne("SELECT codigo_referido FROM users WHERE id = ?", referidorId)
                .get("codigo_referido").getAsString();
        assertFalse(codigoReferidor.isBlank(), "El trigger debe asignar un codigo_referido único al crear usuario.");

        JsonObject validacionAntes = refSrv.validarCodigoPublico(codigoReferidor);
        assertTrue(validacionAntes.get("valido").getAsBoolean());
        assertMonto(BigDecimal.ZERO, validacionAntes.get("porcentajeCompartido").getAsBigDecimal());

        JsonObject configGuardada = refSrv.actualizarConfiguracion(
                referidorId, new BigDecimal("25"), "¡Únete a mi torneo!", false);
        assertMonto(new BigDecimal("25.00"), configGuardada.get("porcentajeCompartidoGeneral").getAsBigDecimal());
        assertEquals("¡Únete a mi torneo!", configGuardada.get("mensajeCorto").getAsString());

        JsonObject validacionDespues = refSrv.validarCodigoPublico(codigoReferidor);
        assertMonto(new BigDecimal("25.00"), validacionDespues.get("porcentajeCompartido").getAsBigDecimal());

        String refInvUsername = "qa_ref_inv_" + sufijo;
        String telefonoRef = "3" + String.format("%09d", 100_000_000
                + Math.floorMod(CONTADOR_TELEFONOS_TEST.getAndIncrement(), 900_000_000));
        auth.registrar(refInvUsername, refInvUsername + "@example.test", "ClaveSegura!123",
                tagPruebaUnico(), telefonoRef, "token-ref", true, codigoReferidor);

        assertEquals(400, assertThrows(ServicioException.class, () ->
                auth.registrar("qa_ref_mal_" + sufijo, "mal-" + sufijo + "@example.test",
                        "ClaveSegura!123", tagPruebaUnico(), telefonoRef, "token-ref", true, "NOEXISTE999"))
                .getStatus());

        JsonObject referidoDb = dao.queryOne(
                "SELECT id, referido_por_id, codigo_referido FROM users WHERE username = ?", refInvUsername);
        assertNotNull(referidoDb);
        int referidoId = referidoDb.get("id").getAsInt();
        assertEquals(referidorId, referidoDb.get("referido_por_id").getAsInt());
        assertNotEquals(codigoReferidor, referidoDb.get("codigo_referido").getAsString());

        int sinReferidorId = usuarioConSaldo(new BigDecimal("10000.00"));
        String nombreSinRef = dao.queryOne("SELECT username FROM users WHERE id = ?", sinReferidorId)
                .get("username").getAsString();
        dao.update("UPDATE users SET saldo = ? WHERE id = ?", new BigDecimal("10000.00"), referidoId);

        BigDecimal adminSaldoAntes = dao.queryOne(
                        "SELECT COALESCE(SUM(saldo), 0) AS total FROM users WHERE tipo_suscripcion = 'admin'")
                .get("total").getAsBigDecimal();
        BigDecimal adminRefStatsAntes = admin.estadisticas(adminId).get("gananciaAdminReferidos").getAsBigDecimal();

        String sala = "qa-ref-" + UUID.randomUUID();
        dao.update("INSERT INTO active_matches (sala_id, player1_id, player1_username, player2_id, player2_username, "
                        + "last_modo, last_dinero) VALUES (?, ?, ?, ?, ?, 'friendly', '10000')",
                sala, sinReferidorId, nombreSinRef, referidoId, refInvUsername);
        var inicio = wallet.iniciarPartidaTorneo(sinReferidorId, nombreSinRef, referidoId, refInvUsername,
                sala, "friendly", new BigDecimal("10000"), "#PQL201", "#PQL202", "2026-10-22T00:00:00Z");
        assertTrue(inicio.success);
        var liq = wallet.liquidar(sinReferidorId, referidoId, new BigDecimal("10000"), inicio.matchId,
                "comision_match", "en_curso", nombreSinRef, null);
        assertTrue(liq.success);

        // Pozo = 20000 -> comisión 10% = 2000 -> REFERIDOS 10% = 200 -> porJugador = 100.00.
        // referidoId (25% compartido): 75.00 referidor + 25.00 devolución referido.
        // sinReferidorId: 100.00 registrado solo en el panel admin (sin sumar a users.saldo del admin).
        assertMonto(new BigDecimal("575.00"),
                dao.queryOne("SELECT saldo FROM users WHERE id = ?", referidorId).get("saldo").getAsBigDecimal());
        assertMonto(new BigDecimal("25.00"),
                dao.queryOne("SELECT saldo FROM users WHERE id = ?", referidoId).get("saldo").getAsBigDecimal());
        BigDecimal adminSaldoDespues = dao.queryOne(
                        "SELECT COALESCE(SUM(saldo), 0) AS total FROM users WHERE tipo_suscripcion = 'admin'")
                .get("total").getAsBigDecimal();
        assertMonto(adminSaldoAntes, adminSaldoDespues);

        BigDecimal adminRefStatsDespues = admin.estadisticas(adminId).get("gananciaAdminReferidos").getAsBigDecimal();
        assertMonto(adminRefStatsAntes.add(new BigDecimal("100.00")), adminRefStatsDespues);

        JsonObject resumenReferidor = refSrv.obtenerResumenUsuario(referidorId);
        JsonObject statsRef = resumenReferidor.getAsJsonObject("estadisticas");
        assertEquals(1, statsRef.get("totalReferidos").getAsInt());
        assertEquals(1, statsRef.get("referidosActivos").getAsInt());
        assertEquals(1, statsRef.get("totalPartidasReferidos").getAsInt());
        assertMonto(new BigDecimal("100.00"), statsRef.get("totalComisionGenerada").getAsBigDecimal());
        assertMonto(new BigDecimal("75.00"), statsRef.get("totalGanadoReferidor").getAsBigDecimal());
        assertMonto(new BigDecimal("25.00"), statsRef.get("totalDevueltoReferidos").getAsBigDecimal());

        JsonObject resumenReferido = refSrv.obtenerResumenUsuario(referidoId);
        assertFalse(resumenReferido.get("miReferidor").isJsonNull());
        assertMonto(new BigDecimal("25.00"),
                resumenReferido.getAsJsonObject("miReferidor").get("totalRecibidoDevolucion").getAsBigDecimal());

        JsonObject trasPersonalizar = refSrv.actualizarPorcentajeReferidoIndividual(
                referidorId, referidoId, new BigDecimal("100"));
        JsonObject itemReferido = trasPersonalizar.getAsJsonArray("referidos").get(0).getAsJsonObject();
        assertTrue(itemReferido.get("usaPorcentajePersonalizado").getAsBoolean());
        assertMonto(new BigDecimal("100.00"), itemReferido.get("porcentajeCompartido").getAsBigDecimal());

        // Zona de Pruebas: sincroniza referidos de cuentas 'prueba'/'admin' sin mezclar saldos ni métricas reales.
        admin.cambiarSuscripcionUsuario(adminId, referidorId, "prueba");
        ConexionDB.ejecutarEnZona(ConexionDB.ZONA_PRUEBA, () -> {
            JsonObject resumenPruebaAntes = refSrv.obtenerResumenUsuario(referidorId);
            JsonObject statsPruebaAntes = resumenPruebaAntes.getAsJsonObject("estadisticas");
            assertEquals(1, statsPruebaAntes.get("totalReferidos").getAsInt());
            assertEquals(0, statsPruebaAntes.get("referidosActivos").getAsInt());
            assertEquals(0, statsPruebaAntes.get("totalPartidasReferidos").getAsInt());
            assertMonto(BigDecimal.ZERO, statsPruebaAntes.get("totalGanadoReferidor").getAsBigDecimal());
            JsonObject itemPrueba = resumenPruebaAntes.getAsJsonArray("referidos").get(0).getAsJsonObject();
            assertEquals(refInvUsername, itemPrueba.get("username").getAsString());
            assertEquals("free", itemPrueba.get("tipoSuscripcion").getAsString());
        });

        // Nuevo registro con código de cuenta 'prueba' queda sincronizado de inmediato en Zona de Pruebas.
        String refInvPruebaUsername = "qa_ref_prb_" + sufijo;
        String telefonoRefPrueba = "3" + String.format("%09d", 100_000_000
                + Math.floorMod(CONTADOR_TELEFONOS_TEST.getAndIncrement(), 900_000_000));
        auth.registrar(refInvPruebaUsername, refInvPruebaUsername + "@example.test", "ClaveSegura!123",
                tagPruebaUnico(), telefonoRefPrueba, "token-ref-prueba", true, codigoReferidor);

        ConexionDB.ejecutarEnZona(ConexionDB.ZONA_PRUEBA, () -> {
            JsonObject vinculoDirecto = dao.queryOne(
                    "SELECT r.referrer_user_id FROM referrals r "
                            + "JOIN users u ON u.id = r.referred_user_id WHERE u.username = ?",
                    refInvPruebaUsername);
            assertNotNull(vinculoDirecto,
                    "Registrar con código de cuenta 'prueba' debe sincronizar el vínculo de referido al instante en Zona de Pruebas.");
            assertEquals(referidorId, vinculoDirecto.get("referrer_user_id").getAsInt());

            JsonObject resumenPruebaDespues = refSrv.obtenerResumenUsuario(referidorId);
            JsonObject statsPruebaDespues = resumenPruebaDespues.getAsJsonObject("estadisticas");
            assertEquals(2, statsPruebaDespues.get("totalReferidos").getAsInt());
            assertMonto(BigDecimal.ZERO, statsPruebaDespues.get("totalGanadoReferidor").getAsBigDecimal());
        });

        JsonObject estadoZona = admin.estadoZonaPruebas(adminId);
        JsonObject filaNuevoReferido = null;
        for (var el : estadoZona.getAsJsonArray("usuarios")) {
            JsonObject u = el.getAsJsonObject();
            if (refInvPruebaUsername.equals(u.get("username").getAsString())) {
                filaNuevoReferido = u;
                break;
            }
        }
        assertNotNull(filaNuevoReferido);
        assertFalse(filaNuevoReferido.get("codigo_referido").getAsString().isBlank());
        assertEquals("qa_ref_host_" + sufijo, filaNuevoReferido.get("referido_por_username").getAsString());

        // Reiniciar Zona de Pruebas conserva el vínculo de referidos sincronizado con métricas en cero.
        admin.reiniciarZonaPruebas(adminId);
        ConexionDB.ejecutarEnZona(ConexionDB.ZONA_PRUEBA, () -> {
            JsonObject resumenTrasReset = refSrv.obtenerResumenUsuario(referidorId);
            JsonObject statsTrasReset = resumenTrasReset.getAsJsonObject("estadisticas");
            assertEquals(2, statsTrasReset.get("totalReferidos").getAsInt());
            assertEquals(0, statsTrasReset.get("referidosActivos").getAsInt());
            assertEquals(0, statsTrasReset.get("totalPartidasReferidos").getAsInt());
            assertMonto(BigDecimal.ZERO, statsTrasReset.get("totalGanadoReferidor").getAsBigDecimal());
        });
    }

    private static int conteoNotif(JsonObject mapa, String clave) {
        return mapa != null && mapa.has(clave) && !mapa.get(clave).isJsonNull()
                ? mapa.get(clave).getAsInt()
                : 0;
    }

    private static String tagPruebaUnico() {
        StringBuilder tag = new StringBuilder("#");
        for (int i = 0; i < 8; i++) {
            tag.append(ALFABETO_TAG_PRUEBA.charAt(ThreadLocalRandom.current().nextInt(ALFABETO_TAG_PRUEBA.length())));
        }
        return tag.toString();
    }

    private static Javalin crearJavalinConGson() {
        Gson gson = new GsonBuilder().create();
        return Javalin.create(javalinConfig -> javalinConfig.jsonMapper(new JsonMapper() {
            @Override
            public String toJsonString(Object obj, Type type) {
                if (obj instanceof com.google.gson.JsonElement) {
                    return gson.toJson((com.google.gson.JsonElement) obj);
                }
                return gson.toJson(obj);
            }

            @Override
            public <T> T fromJsonString(String json, Type targetType) {
                return gson.fromJson(json, targetType);
            }
        }));
    }

    private static void assertMonto(BigDecimal esperado, BigDecimal actual) {
        assertNotNull(actual, "El valor monetario no debe ser nulo.");
        assertEquals(0, esperado.compareTo(actual), "El monto no coincide.");
    }

    private static int crearUsuario(String username, String tipo, BigDecimal saldo) {
        String telefono = "3" + String.format("%09d", 100_000_000
                + Math.floorMod(CONTADOR_TELEFONOS_TEST.getAndIncrement(), 900_000_000));
        int id = dao.insertReturningId("INSERT INTO users "
                + "(username, email, password, player_tag, telefono, tipo_suscripcion, saldo) "
                + "VALUES (?, ?, 'qa-hash-no-login', ?, ?, ?, ?) RETURNING id",
                username, username + "@example.test", "#" + username.toUpperCase(Locale.ROOT), telefono, tipo, saldo);
        assertTrue(id > 0, "No se pudo crear el usuario de aceptación.");
        return id;
    }

    private static int usuarioConSaldo(BigDecimal saldo) {
        String sufijo = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        return crearUsuario("qa_fin_" + sufijo, "user", saldo);
    }

    private static HttpResponse<String> enviar(HttpClient cliente, String base, String metodo, String ruta,
                                                String cookie, String cuerpo) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + ruta))
                .timeout(java.time.Duration.ofSeconds(5));
        if (cookie != null) request.header("Cookie", cookie);
        if (cuerpo != null) request.header("Content-Type", "application/json");
        request.method(metodo, cuerpo == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(cuerpo));
        return cliente.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> enviarConXff(HttpClient cliente, String base, String ruta, String xff)
            throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + ruta))
                .timeout(java.time.Duration.ofSeconds(5))
                .header("X-Forwarded-For", xff)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        return cliente.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static String cookieSession(HttpResponse<?> respuesta) {
        return respuesta.headers().allValues("set-cookie").stream()
                .filter(cookie -> cookie.startsWith("session="))
                .map(cookie -> {
                    int fin = cookie.indexOf(';');
                    return cookie.substring("session=".length(), fin >= 0 ? fin : cookie.length());
                })
                .filter(token -> !token.isBlank())
                .findFirst().orElse(null);
    }

    private static HikariDataSource crearPool(String jdbcUrl, ConexionDB.EnlaceBD enlace, String nombre) {
        HikariConfig configPool = new HikariConfig();
        configPool.setPoolName(nombre);
        configPool.setJdbcUrl(jdbcUrl);
        if (enlace.usuario != null) configPool.setUsername(enlace.usuario);
        if (enlace.password != null) configPool.setPassword(enlace.password);
        configPool.setMaximumPoolSize(2);
        configPool.setMinimumIdle(0);
        configPool.setConnectionTimeout(10_000);
        return new HikariDataSource(configPool);
    }

    private static String conEsquema(String jdbcUrl, String schema) {
        String sinEsquema = jdbcUrl.replaceAll("(?i)([?&])currentschema=[^&]*", "");
        sinEsquema = sinEsquema.replaceAll("[?&]$", "");
        return sinEsquema + (sinEsquema.contains("?") ? "&" : "?") + "currentSchema=" + schema;
    }

    @Test
    void moderadoresIndependientesAislanUsuariosComisionesNequisYEvidencias() {
        String sufijo = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        ReferidosService refSrv = new ReferidosService(dao, usuarios);

        int modAId = crearUsuario("qa_mod_a_" + sufijo, "moderador", BigDecimal.ZERO);
        int modBId = crearUsuario("qa_mod_b_" + sufijo, "moderador", BigDecimal.ZERO);
        String codigoModA = dao.queryOne("SELECT codigo_referido FROM users WHERE id = ?", modAId)
                .get("codigo_referido").getAsString();
        String codigoModB = dao.queryOne("SELECT codigo_referido FROM users WHERE id = ?", modBId)
                .get("codigo_referido").getAsString();
        assertFalse(codigoModA.isBlank());
        assertFalse(codigoModB.isBlank());

        refSrv.actualizarConfiguracion(modAId, new BigDecimal("20"), null, false);

        String userAUsername = "qa_ma_u_" + sufijo;
        String userBUsername = "qa_mb_u_" + sufijo;
        String telA = "3" + String.format("%09d", 100_000_000
                + Math.floorMod(CONTADOR_TELEFONOS_TEST.getAndIncrement(), 900_000_000));
        String telB = "3" + String.format("%09d", 100_000_000
                + Math.floorMod(CONTADOR_TELEFONOS_TEST.getAndIncrement(), 900_000_000));
        auth.registrar(userAUsername, userAUsername + "@example.test", "ClaveSegura!123",
                tagPruebaUnico(), telA, "tok-ma", true, codigoModA);
        auth.registrar(userBUsername, userBUsername + "@example.test", "ClaveSegura!123",
                tagPruebaUnico(), telB, "tok-mb", true, codigoModB);

        int userAId = dao.queryOne("SELECT id FROM users WHERE username = ?", userAUsername).get("id").getAsInt();
        int userBId = dao.queryOne("SELECT id FROM users WHERE username = ?", userBUsername).get("id").getAsInt();
        int userLibreId = usuarioConSaldo(new BigDecimal("10000.00"));
        String userLibreUsername = dao.queryOne("SELECT username FROM users WHERE id = ?", userLibreId)
                .get("username").getAsString();

        // Nequis múltiples aislados por moderador y separados del Admin
        admin.agregarNequiModerador(modAId, "300 111 2233", "Mod A Uno");
        admin.agregarNequiModerador(modAId, "3004445566", "Mod A Dos");
        admin.agregarNequiModerador(modBId, "3117778899", "Mod B");

        JsonObject nequiUserA = finanzas.obtenerNequisParaRecarga(userAId);
        assertTrue(nequiUserA.get("esDeModerador").getAsBoolean());
        assertEquals(2, nequiUserA.getAsJsonArray("nequis").size());
        assertEquals("3001112233", nequiUserA.getAsJsonArray("nequis").get(0).getAsJsonObject().get("numero").getAsString());
        assertEquals("3004445566", nequiUserA.getAsJsonArray("nequis").get(1).getAsJsonObject().get("numero").getAsString());

        JsonObject nequiUserB = finanzas.obtenerNequisParaRecarga(userBId);
        assertTrue(nequiUserB.get("esDeModerador").getAsBoolean());
        assertEquals(1, nequiUserB.getAsJsonArray("nequis").size());
        assertEquals("3117778899", nequiUserB.getAsJsonArray("nequis").get(0).getAsJsonObject().get("numero").getAsString());

        JsonObject nequiUserLibre = finanzas.obtenerNequisParaRecarga(userLibreId);
        assertFalse(nequiUserLibre.get("esDeModerador").getAsBoolean());
        assertEquals("3126655995", nequiUserLibre.getAsJsonArray("nequis").get(0).getAsJsonObject().get("numero").getAsString());

        // Permisos restringidos para moderadores
        assertEquals(403, assertThrows(ServicioException.class, () -> admin.estadoZonaPruebas(modAId)).getStatus());
        assertEquals(403, assertThrows(ServicioException.class, () -> admin.cambiarZonaAdmin(modAId, "prueba")).getStatus());
        assertEquals(403, assertThrows(ServicioException.class, () -> admin.confirmarVerificacionClash(userAId, modAId)).getStatus());

        // Recarga manual de userA solo visible y aprobable por modA
        String refA = "MODA-" + sufijo;
        finanzas.crearSolicitudRecarga(userAId, "breb_nequi", refA, new JsonPrimitive(10000));
        int txAId = dao.queryOne("SELECT id FROM transactions WHERE usuario_id = ? AND referencia = ?",
                userAId, refA).get("id").getAsInt();

        assertTrue(admin.transaccionesPendientes(modAId).stream().anyMatch(t -> t.get("id").getAsInt() == txAId));
        assertTrue(admin.transaccionesPendientes(modBId).stream().noneMatch(t -> t.get("id").getAsInt() == txAId));
        assertTrue(admin.transaccionesPendientes(adminId).stream().noneMatch(t -> t.get("id").getAsInt() == txAId));
        assertEquals(403, assertThrows(ServicioException.class,
                () -> admin.procesarTransaccion(modBId, txAId, "approve")).getStatus());
        assertEquals(403, assertThrows(ServicioException.class,
                () -> admin.procesarTransaccion(adminId, txAId, "approve")).getStatus());
        assertEquals("Aprobada", admin.procesarTransaccion(modAId, txAId, "approve"));

        // Partida entre jugador de modA (ganador) y jugador del Admin (perdedor)
        String sala = "qa-mod-" + UUID.randomUUID();
        dao.update("INSERT INTO active_matches (sala_id, player1_id, player1_username, player2_id, player2_username, "
                        + "last_modo, last_dinero) VALUES (?, ?, ?, ?, ?, 'friendly', '10000')",
                sala, userAId, userAUsername, userLibreId, userLibreUsername);
        var inicio = wallet.iniciarPartidaTorneo(userAId, userAUsername, userLibreId, userLibreUsername,
                sala, "friendly", new BigDecimal("10000"), "#MODA01", "#LIBR01", "2026-11-17T10:00:00Z");
        assertTrue(inicio.success);
        var liq = wallet.liquidar(userAId, userLibreId, new BigDecimal("10000"), inicio.matchId,
                "comision_match", "en_curso", userAUsername, null);
        assertTrue(liq.success);

        // Billetera del moderador: 250 ganancia partida (solo jugador modA) + 80 referidos (80% de 100) = 330
        // La cuenta personal (users.saldo) de modA NO recibe el dinero de referidos.
        assertMonto(new BigDecimal("250.00"), dao.queryOne(
                "SELECT COALESCE(SUM(monto), 0) AS total FROM moderator_wallet "
                        + "WHERE match_id = ? AND moderator_id = ? AND categoria = 'ganancia'",
                inicio.matchId, modAId).get("total").getAsBigDecimal());
        assertMonto(new BigDecimal("80.00"), dao.queryOne(
                "SELECT COALESCE(SUM(monto), 0) AS total FROM moderator_wallet "
                        + "WHERE match_id = ? AND moderator_id = ? AND categoria = 'referidos'",
                inicio.matchId, modAId).get("total").getAsBigDecimal());
        assertMonto(BigDecimal.ZERO, wallet.obtenerSaldo(modAId));
        assertMonto(new BigDecimal("18020.00"), wallet.obtenerSaldo(userAId));

        // Admin solo recibe la mitad base de userLibre (250) + todas las categorías inactivas (600) + sobrantes (700)
        String detalleMatch = "Match #" + inicio.matchId;
        Map<String, String> esperadoAdmin = Map.of(
                "ganancia", "250.00",
                "misiones", "200.00",
                "logros", "100.00",
                "devolucion", "300.00",
                "leaderboard", "300.00",
                "sorteos", "400.00"
        );
        for (Map.Entry<String, String> entry : esperadoAdmin.entrySet()) {
            assertMonto(new BigDecimal(entry.getValue()), dao.queryOne(
                    "SELECT COALESCE(SUM(monto), 0) AS total FROM admin_wallet WHERE detalle = ? AND categoria = ?",
                    detalleMatch, entry.getKey()).get("total").getAsBigDecimal());
        }
        assertEquals("moderador", dao.queryOne(
                "SELECT destino_tipo FROM referral_payouts WHERE match_id = ? AND jugador_id = ?",
                inicio.matchId, userAId).get("destino_tipo").getAsString());

        // Panel estadísticas y movimientos del moderador
        JsonObject statsModA = admin.estadisticas(modAId);
        assertTrue(statsModA.get("esModerador").getAsBoolean());
        assertMonto(new BigDecimal("250.00"), statsModA.get("gananciaComisionesModerador").getAsBigDecimal());
        assertMonto(new BigDecimal("80.00"), statsModA.get("gananciaReferidosModerador").getAsBigDecimal());
        assertMonto(new BigDecimal("330.00"), statsModA.get("gananciaTotalModerador").getAsBigDecimal());
        assertEquals(1, statsModA.getAsJsonArray("listaUsuarios").size());
        assertEquals(userAUsername, statsModA.getAsJsonArray("listaUsuarios").get(0).getAsJsonObject()
                .get("username").getAsString());

        // Billetera personal de jugador del moderador NO mezcla lo de moderator_wallet
        assertMonto(BigDecimal.ZERO, finanzas.obtenerMovimientos(modAId)
                .getAsJsonObject("resumen").get("totalReferidos").getAsBigDecimal());

        JsonObject movsModA = admin.obtenerMovimientosAdmin(modAId);
        assertTrue(movsModA.get("esModerador").getAsBoolean());
        assertMonto(new BigDecimal("330.00"), movsModA.getAsJsonObject("resumen")
                .get("gananciaTotalModerador").getAsBigDecimal());

        // Retiro + Evidencia de pago aislada
        dao.update("UPDATE users SET player_tag_verificado = TRUE WHERE id = ?", userAId);
        finanzas.solicitarRetiro(userAId, "nequi_retiro", "3001112233", new JsonPrimitive(10000));
        int txRetId = dao.queryOne(
                "SELECT id FROM transactions WHERE usuario_id = ? AND tipo = 'retiro' ORDER BY id DESC LIMIT 1",
                userAId).get("id").getAsInt();
        admin.procesarTransaccion(modAId, txRetId, "approve");

        assertTrue(evidencias.retirosSinEvidencia(modAId).stream().anyMatch(t -> t.get("id").getAsInt() == txRetId));
        assertTrue(evidencias.retirosSinEvidencia(modBId).stream().noneMatch(t -> t.get("id").getAsInt() == txRetId));
        assertTrue(evidencias.retirosSinEvidencia(adminId).stream().noneMatch(t -> t.get("id").getAsInt() == txRetId));
        assertEquals(403, assertThrows(ServicioException.class,
                () -> evidencias.publicar(modBId, txRetId, "data:image/png;base64,AAAA", "No")).getStatus());
        assertEquals(403, assertThrows(ServicioException.class,
                () -> evidencias.publicar(adminId, txRetId, "data:image/png;base64,AAAA", "No")).getStatus());
        assertTrue(evidencias.publicar(modAId, txRetId, "data:image/png;base64,AAAA", "Pago Mod A")
                .get("success").getAsBoolean());
        assertEquals(1, evidencias.historial(modAId).size());
        assertEquals(0, evidencias.historial(modBId).size());

        // El admin puede enviar un moderador a Zona de Pruebas y regresarlo a Normal conservando su rol
        JsonObject modEnPrueba = admin.cambiarSuscripcionUsuario(adminId, modAId, "prueba");
        assertEquals("moderador", modEnPrueba.get("tipoSuscripcion").getAsString());
        assertEquals("prueba", modEnPrueba.get("zonaAsignada").getAsString());
        assertEquals(ConexionDB.ZONA_PRUEBA, conexion.resolverZonaUsuario(modAId));
        assertTrue(admin.esModerador(modAId));
        assertEquals(403, assertThrows(ServicioException.class,
                () -> admin.cambiarZonaAdmin(modAId, "normal")).getStatus());

        JsonObject modEnNormal = admin.cambiarSuscripcionUsuario(adminId, modAId, "free");
        assertEquals("moderador", modEnNormal.get("tipoSuscripcion").getAsString());
        assertEquals("normal", modEnNormal.get("zonaAsignada").getAsString());
        assertEquals(ConexionDB.ZONA_NORMAL, conexion.resolverZonaUsuario(modAId));
        assertTrue(admin.esModerador(modAId));
    }

    @Test
    void recargaBrebAutomaticaRetiroGananciaAdminYResumenesAislanZonaPruebas() throws Exception {
        java.time.Instant ahora = java.time.Instant.now();
        Map<String, String> envCorreo = new HashMap<>();
        envCorreo.put("DATABASE_URL", config.getDatabaseUrl());
        envCorreo.put("JWT_SECRET", CLAVE);
        envCorreo.put("APP_BASE_URL", "https://example.invalid");
        envCorreo.put("BREVO_API_KEY", "test-key");
        envCorreo.put("BREVO_SENDER_EMAIL", "admin@example.invalid");
        envCorreo.put("ADMIN_DISTRIBUCION_EMAIL", "destino-admin@example.invalid");
        AppConfig cfgCorreo = new AppConfig(envCorreo);
        List<String> asuntosEnviados = new ArrayList<>();
        CorreoServicio correoEspia = new CorreoServicio("test-key", "admin@example.invalid", ejecutores) {
            @Override
            public boolean isHabilitado() {
                return true;
            }

            @Override
            public void enviar(String to, String subject, String body) {
                asuntosEnviados.add(subject);
            }
        };

        List<ImapBrebCliente.CorreoTransferenciaBreb> bandeja = new ArrayList<>();
        ProveedorCorreosBreb proveedorFalso = new ProveedorCorreosBreb() {
            @Override
            public boolean isDisponible() {
                return true;
            }

            @Override
            public List<ImapBrebCliente.CorreoTransferenciaBreb> leerTransferenciasRecientes(java.time.Instant desde) {
                return new ArrayList<>(bandeja);
            }
        };
        RecargaBrebAutoService recargaAuto = new RecargaBrebAutoService(
                dao, cfgCorreo, wallet, notificadorMudo, ejecutores, proveedorFalso, correoEspia);

        // 1. Pago llegó ANTES que la solicitud (ventana antes de crearla)
        int u1 = usuarioConSaldo(BigDecimal.ZERO);
        String msgPre = "qa-breb-pre-" + UUID.randomUUID();
        bandeja.add(new ImapBrebCliente.CorreoTransferenciaBreb(
                9001L, msgPre, "notificaciones@nequi.com.co",
                "MARIA FERNANDA GOMEZ", "Bancolombia", "bre-b",
                new BigDecimal("17321"), ahora.minus(java.time.Duration.ofMinutes(8))));
        finanzas.crearSolicitudRecarga(u1, "breb_nequi", "Gomez",
                new JsonPrimitive(17321));
        assertTrue(recargaAuto.conciliarEnZonaNormal() >= 1);
        assertMonto(new BigDecimal("17321.00"), wallet.obtenerSaldo(u1));
        assertEquals("breb:" + msgPre, dao.queryOne(
                "SELECT external_id FROM transactions WHERE usuario_id = ? AND tipo = 'deposito' ORDER BY id DESC LIMIT 1",
                u1).get("external_id").getAsString());
        // Segunda conciliación es idempotente
        assertEquals(0, recargaAuto.conciliarEnZonaNormal());

        // 2. Solicitud creada ANTES de que llegue el correo bancario
        int u2 = usuarioConSaldo(BigDecimal.ZERO);
        finanzas.crearSolicitudRecarga(u2, "breb_nequi", "Carlos",
                new JsonPrimitive(19450));
        assertEquals(0, recargaAuto.conciliarEnZonaNormal());
        assertMonto(BigDecimal.ZERO, wallet.obtenerSaldo(u2));

        String msgPost = "qa-breb-post-" + UUID.randomUUID();
        bandeja.add(new ImapBrebCliente.CorreoTransferenciaBreb(
                9002L, msgPost, "notificaciones@nequi.com.co",
                "CARLOS ANDRES RUIZ", "Nequi", "bre-b",
                new BigDecimal("19450"), ahora.plus(java.time.Duration.ofMinutes(2))));
        assertEquals(1, recargaAuto.conciliarEnZonaNormal());
        assertMonto(new BigDecimal("19450.00"), wallet.obtenerSaldo(u2));

        // 2b. Segunda recarga consecutiva del mismo usuario, mismo monto y titular pero distinto Message-ID
        //     debe acreditarse automáticamente sin disparar falsa alerta de duplicado.
        int correosAntesSeg = asuntosEnviados.size();
        finanzas.crearSolicitudRecarga(u2, "breb_nequi", "Carlos",
                new JsonPrimitive(19450));
        String msgPost2 = "qa-breb-post2-" + UUID.randomUUID();
        bandeja.add(new ImapBrebCliente.CorreoTransferenciaBreb(
                90021L, msgPost2, "notificaciones@nequi.com.co",
                "CARLOS ANDRES RUIZ", "Nequi", "bre-b",
                new BigDecimal("19450"), ahora.plus(java.time.Duration.ofMinutes(3))));
        assertEquals(1, recargaAuto.conciliarEnZonaNormal());
        assertMonto(new BigDecimal("38900.00"), wallet.obtenerSaldo(u2));
        assertEquals(correosAntesSeg, asuntosEnviados.size());

        // 3. Anti-cruce + alerta única por correo + aprobación manual consume el correo (sin doble acreditación)
        int u3 = usuarioConSaldo(BigDecimal.ZERO);
        int u4 = usuarioConSaldo(BigDecimal.ZERO);
        finanzas.crearSolicitudRecarga(u3, "breb_nequi", "Juan",
                new JsonPrimitive(22880));
        finanzas.crearSolicitudRecarga(u4, "breb_nequi", "Juan Perez",
                new JsonPrimitive(22880));
        String msgAmb = "qa-breb-amb-" + UUID.randomUUID();
        bandeja.add(new ImapBrebCliente.CorreoTransferenciaBreb(
                9003L, msgAmb, "notificaciones@nequi.com.co",
                "JUAN PEREZ", "Bancolombia", "bre-b",
                new BigDecimal("22880"), ahora));
        int correosAntesAmb = asuntosEnviados.size();
        assertEquals(0, recargaAuto.conciliarEnZonaNormal());
        assertEquals(correosAntesAmb + 1, asuntosEnviados.size());
        assertEquals(0, recargaAuto.conciliarEnZonaNormal());
        assertEquals(correosAntesAmb + 1, asuntosEnviados.size());
        assertMonto(BigDecimal.ZERO, wallet.obtenerSaldo(u3));
        assertMonto(BigDecimal.ZERO, wallet.obtenerSaldo(u4));

        int txU3 = dao.queryOne(
                "SELECT id FROM transactions WHERE usuario_id = ? AND tipo = 'deposito' ORDER BY id DESC LIMIT 1",
                u3).get("id").getAsInt();
        admin.procesarTransaccion(adminId, txU3, "approve");
        assertMonto(new BigDecimal("22880.00"), wallet.obtenerSaldo(u3));
        assertEquals(txU3, dao.queryOne(
                "SELECT matched_transaction_id FROM breb_email_notifications WHERE message_id = ?",
                msgAmb).get("matched_transaction_id").getAsInt());
        assertEquals(0, recargaAuto.conciliarEnZonaNormal());
        assertMonto(BigDecimal.ZERO, wallet.obtenerSaldo(u4));

        // 3b. Coincidencia de 2 correos bancarios para 1 solicitud pendiente: bloquea y envía 1 alerta idempotente
        int u5 = usuarioConSaldo(BigDecimal.ZERO);
        finanzas.crearSolicitudRecarga(u5, "breb_nequi", "Andrea", new JsonPrimitive(24100));
        String msgDup1 = "qa-breb-dup1-" + UUID.randomUUID();
        String msgDup2 = "qa-breb-dup2-" + UUID.randomUUID();
        bandeja.add(new ImapBrebCliente.CorreoTransferenciaBreb(
                9004L, msgDup1, "notificaciones@nequi.com.co",
                "ANDREA LOPEZ", "Bancolombia", "bre-b",
                new BigDecimal("24100"), ahora));
        bandeja.add(new ImapBrebCliente.CorreoTransferenciaBreb(
                9005L, msgDup2, "alertasynotificaciones@notificacionesbancolombia.com",
                "Andrea López", "Bancolombia", "transferencia_bancaria",
                new BigDecimal("24100"), ahora.plusSeconds(10)));
        int correosAntesDup = asuntosEnviados.size();
        assertEquals(0, recargaAuto.conciliarEnZonaNormal());
        assertEquals(correosAntesDup + 1, asuntosEnviados.size());
        assertEquals(0, recargaAuto.conciliarEnZonaNormal());
        assertEquals(correosAntesDup + 1, asuntosEnviados.size());
        assertMonto(BigDecimal.ZERO, wallet.obtenerSaldo(u5));

        // 3c. Si vence la ventana posterior sin acreditar, envía 1 única alerta idempotente al admin
        int uVenc = usuarioConSaldo(BigDecimal.ZERO);
        String refVenc = "Laura Vencida";
        finanzas.crearSolicitudRecarga(uVenc, "breb_nequi", refVenc, new JsonPrimitive(18550));
        int txVenc = dao.queryOne(
                "SELECT id FROM transactions WHERE usuario_id = ? AND referencia = ? ORDER BY id DESC LIMIT 1",
                uVenc, refVenc).get("id").getAsInt();
        dao.update("UPDATE transactions SET creado_en_tz = NOW() - INTERVAL '25 minutes' WHERE id = ?", txVenc);
        int correosAntesVenc = asuntosEnviados.size();
        assertEquals(1, recargaAuto.verificarYAlertarPendientesVencidos());
        assertEquals(correosAntesVenc + 1, asuntosEnviados.size());
        assertEquals(1L, dao.queryOne(
                "SELECT COUNT(*) AS total FROM breb_coincidence_alerts WHERE clave_coincidencia = ?",
                "ventana-vencida:tx=" + txVenc).get("total").getAsLong());
        assertEquals(0, recargaAuto.verificarYAlertarPendientesVencidos());
        assertEquals(correosAntesVenc + 1, asuntosEnviados.size());

        // Limpiar pendientes ambiguos y vencidos para no afectar otras aserciones
        dao.update("DELETE FROM breb_coincidence_alerts WHERE clave_coincidencia = ?",
                "ventana-vencida:tx=" + txVenc);
        dao.update("DELETE FROM breb_email_notifications WHERE message_id IN (?, ?, ?)", msgAmb, msgDup1, msgDup2);
        dao.update("DELETE FROM transactions WHERE usuario_id IN (?, ?, ?, ?)", u3, u4, u5, uVenc);
        dao.update("DELETE FROM users WHERE id IN (?, ?, ?, ?)", u3, u4, u5, uVenc);

        // 4. Retiro de ganancia admin (parcial + idempotente + retirar todo) sin alterar histórico
        dao.update("INSERT INTO admin_wallet (monto, categoria, detalle) VALUES (5000.00, 'ganancia', 'QA Retiro Ganancia')");
        JsonObject statsAntes = admin.estadisticas(adminId);
        BigDecimal historico = statsAntes.get("gananciaTotalConReferidosAdmin").getAsBigDecimal();
        BigDecimal disponibleAntes = statsAntes.get("gananciaDisponibleAdmin").getAsBigDecimal();
        assertTrue(disponibleAntes.compareTo(new BigDecimal("5000.00")) >= 0);

        String refIdemp = "qa-wd-idemp-" + UUID.randomUUID();
        JsonObject wd1 = admin.retirarGananciaAdmin(adminId, new JsonPrimitive(2000), false, "Bolsillo QA", refIdemp);
        assertTrue(wd1.get("success").getAsBoolean());
        assertFalse(wd1.get("duplicado").getAsBoolean());
        assertMonto(disponibleAntes.subtract(new BigDecimal("2000.00")),
                wd1.get("gananciaDisponibleAdmin").getAsBigDecimal());

        // Reintento idempotente con misma clave no descuenta dos veces
        JsonObject wdDup = admin.retirarGananciaAdmin(adminId, new JsonPrimitive(2000), false, "Bolsillo QA", refIdemp);
        assertTrue(wdDup.get("duplicado").getAsBoolean());
        assertMonto(wd1.get("gananciaDisponibleAdmin").getAsBigDecimal(),
                admin.estadisticas(adminId).get("gananciaDisponibleAdmin").getAsBigDecimal());

        // No permite retirar más del disponible
        BigDecimal exceso = admin.estadisticas(adminId).get("gananciaDisponibleAdmin").getAsBigDecimal()
                .add(new BigDecimal("1000"));
        assertEquals(400, assertThrows(ServicioException.class,
                () -> admin.retirarGananciaAdmin(adminId, new JsonPrimitive(exceso), false, "", "")).getStatus());

        // Movimientos admin incluye profit-wd-*
        JsonObject movsAdmin = admin.obtenerMovimientosAdmin(adminId);
        boolean encontroRetiroEnMovs = false;
        for (var el : movsAdmin.getAsJsonArray("movimientos")) {
            JsonObject m = el.getAsJsonObject();
            if ("ganancia_retiro".equals(m.get("categoriaMovimiento").getAsString())
                    && "Bolsillo QA".equals(m.get("detalle").getAsString())) {
                encontroRetiroEnMovs = true;
                break;
            }
        }
        assertTrue(encontroRetiroEnMovs);

        // Retirar todo deja disponible en 0 sin alterar el histórico
        JsonObject wdTodo = admin.retirarGananciaAdmin(adminId, null, true, "Vaciar QA", "qa-wd-all-" + UUID.randomUUID());
        assertMonto(BigDecimal.ZERO, wdTodo.get("gananciaDisponibleAdmin").getAsBigDecimal());
        JsonObject statsDespues = admin.estadisticas(adminId);
        assertMonto(BigDecimal.ZERO, statsDespues.get("gananciaDisponibleAdmin").getAsBigDecimal());
        assertMonto(historico, statsDespues.get("gananciaTotalConReferidosAdmin").getAsBigDecimal());

        // 5. Resúmenes periódicos idempotentes + aislamiento en Zona de Pruebas
        java.time.ZonedDateTime ayerMediodiaBogota = java.time.ZonedDateTime.now(DistribucionCorreoService.ZONA_COLOMBIA)
                .minusDays(1).withHour(12).withMinute(0).withSecond(0).withNano(0);
        dao.update("INSERT INTO admin_profit_withdrawals (admin_id, monto, nota, creado_en_tz) VALUES (?, 1.00, 'QA Resumen Ayer', ?)",
                adminId, java.sql.Timestamp.from(ayerMediodiaBogota.toInstant()));
        int correosAntesResumen = asuntosEnviados.size();
        DistribucionCorreoService distSrv = new DistribucionCorreoService(dao, usuarios, cfgCorreo, correoEspia, ejecutores);
        int resEnviados = distSrv.verificarYEnviarResumenesPeriodicos();
        assertTrue(resEnviados >= 1);
        assertEquals(correosAntesResumen + resEnviados, asuntosEnviados.size());
        assertEquals(0, distSrv.verificarYEnviarResumenesPeriodicos());

        int retirosNormalesAntes = dao.queryOne("SELECT COUNT(*) AS total FROM admin_profit_withdrawals")
                .get("total").getAsInt();
        ConexionDB.ejecutarEnZona(ConexionDB.ZONA_PRUEBA, () -> {
            int correosAntesZp = asuntosEnviados.size();
            int jugadorPrueba = usuarioConSaldo(BigDecimal.ZERO);
            int jugadorPrueba2 = usuarioConSaldo(BigDecimal.ZERO);
            finanzas.crearSolicitudRecarga(jugadorPrueba, "breb_nequi", "Luis",
                    new JsonPrimitive(6400));
            finanzas.crearSolicitudRecarga(jugadorPrueba2, "breb_nequi", "Luis Perez",
                    new JsonPrimitive(6400));
            int transaccionBrebPrueba = dao.queryOne(
                    "SELECT id FROM transactions WHERE usuario_id = ? AND metodo = 'breb_nequi' " +
                            "AND estado = 'pendiente' ORDER BY id DESC LIMIT 1", jugadorPrueba)
                    .get("id").getAsInt();
            assertEquals(0, recargaAuto.conciliarEnZonaNormal());
            JsonObject brebSimulado = recargaAuto.simularCorreoBrebEnZonaPruebas(transaccionBrebPrueba);
            assertTrue(brebSimulado.get("simuladoEnPruebas").getAsBoolean());
            assertFalse(brebSimulado.get("acreditada").getAsBoolean(),
                    "Con dos solicitudes coincidentes en Zona de Pruebas tampoco debe acreditar automáticamente");
            assertEquals(correosAntesZp, asuntosEnviados.size(),
                    "Zona de Pruebas nunca debe enviar correos reales por coincidencias");

            dao.update("UPDATE transactions SET creado_en_tz = NOW() - INTERVAL '25 minutes' WHERE id = ?",
                    transaccionBrebPrueba);
            assertEquals(0, recargaAuto.verificarYAlertarPendientesVencidos(),
                    "Zona de Pruebas nunca debe enviar alertas por ventana vencida");
            assertEquals(correosAntesZp, asuntosEnviados.size());

            int jugadorPruebaUnico = usuarioConSaldo(BigDecimal.ZERO);
            finanzas.crearSolicitudRecarga(jugadorPruebaUnico, "breb_nequi", "Sofia",
                    new JsonPrimitive(7500));
            int txUnicoZp = dao.queryOne(
                    "SELECT id FROM transactions WHERE usuario_id = ? AND metodo = 'breb_nequi' " +
                            "AND estado = 'pendiente' ORDER BY id DESC LIMIT 1", jugadorPruebaUnico)
                    .get("id").getAsInt();
            JsonObject simUnico = recargaAuto.simularCorreoBrebEnZonaPruebas(txUnicoZp);
            assertTrue(simUnico.get("acreditada").getAsBoolean());
            assertEquals("prueba", simUnico.get("zonaActiva").getAsString());
            assertMonto(new BigDecimal("7500.00"), wallet.obtenerSaldo(jugadorPruebaUnico));
            assertEquals(400, assertThrows(ServicioException.class,
                    () -> finanzas.solicitarRetiro(jugadorPruebaUnico, "nequi", "3001234567 - Sofia",
                            new JsonPrimitive(1499)))
                    .getStatus(), "Un retiro menor a 1500 en Zona de Pruebas debe responder HTTP 400");
            assertMonto(new BigDecimal("6000.00"),
                    finanzas.solicitarRetiro(jugadorPruebaUnico, "nequi", "3001234567 - Sofia",
                            new JsonPrimitive(1500)));

            assertEquals(0, distSrv.verificarYEnviarResumenesPeriodicos());
            JsonObject vistaDistribucionPrueba = distSrv.enviarDistribucionActualManual(adminId);
            assertTrue(vistaDistribucionPrueba.get("simuladoEnPruebas").getAsBoolean());
            assertTrue(vistaDistribucionPrueba.get("previsualizacion").getAsString()
                    .contains("Ganancia Admin disponible (actual)"));
            assertEquals(correosAntesZp, asuntosEnviados.size(), "La vista previa ni la Zona de Pruebas deben enviar correos externos");

            dao.update("INSERT INTO admin_wallet (monto, categoria, detalle) VALUES (3000.00, 'ganancia', 'QA ZP Ganancia')");
            JsonObject wdZp = admin.retirarGananciaAdmin(adminId, new JsonPrimitive(1500), false, "ZP Retiro", "zp-wd-" + UUID.randomUUID());
            assertTrue(wdZp.get("success").getAsBoolean());
            assertEquals("prueba", wdZp.get("zonaActiva").getAsString());
        });
        assertTrue(conexion.resumenZonaPruebas().get("retirosGananciaAdmin").getAsInt() >= 1);
        assertEquals(retirosNormalesAntes,
                dao.queryOne("SELECT COUNT(*) AS total FROM admin_profit_withdrawals").get("total").getAsInt());

        admin.reiniciarZonaPruebas(adminId);
        assertEquals(0, conexion.resumenZonaPruebas().get("retirosGananciaAdmin").getAsInt());
        assertEquals(0, conexion.resumenZonaPruebas().get("alertasCoincidenciaBreb").getAsInt());
        assertEquals(retirosNormalesAntes,
                dao.queryOne("SELECT COUNT(*) AS total FROM admin_profit_withdrawals").get("total").getAsInt());
    }
}
