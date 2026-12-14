# Regla: Convenciones del proyecto (UltimateClash / TorneosFlash)

> **Estado del proyecto:** la **Fase 0 del roadmap está COMPLETADA** (S1–S10, D1–D5, A1–A8, F1–F6, L1–L3). El proyecto avanza en **Fase 1 (funcionalidades)** en un entorno cerrado de pruebas, sin clientes reales todavía.
> **Objetivo de todo agente:** construir funcionalidades nuevas con **cero deuda técnica nueva**, **cero retrabajo** y **sin reintroducir ningún problema que la Fase 0 ya resolvió**.
> **Documentos de referencia:** [`ARCHITECTURE.md`](../../ARCHITECTURE.md) · [`analisis_y_roadmap.md`](../../analisis_y_roadmap.md) · [`GUIA_PRUEBAS_Y_VARIABLES.md`](../../GUIA_PRUEBAS_Y_VARIABLES.md) · [`CHANGELOG.md`](../../CHANGELOG.md)
> **Cierre obligatorio de cada tarea (sección 20):** verificar cero errores, registrar en `CHANGELOG.md`, redactar/encolar mensaje para `📢 Anuncios` y el grupo de WhatsApp si el cambio impacta a los jugadores (20.1), ejecutar `actualizar-txt.bat` y hacer **auto-push directo a `main` sin pedir confirmación** (20.2).

---

## 0. Prioridades y forma de trabajar

1. **Orden de prioridad ante un conflicto:** seguridad del dinero > seguridad de cuentas y datos personales > integridad de la BD > lo que pide la tarea > estilo/comodidad.
2. **Si una petición obliga a romper una regla de seguridad o de dinero:** no la implementes en silencio. Avisa al usuario del riesgo, propone la alternativa segura y espera confirmación explícita. Nunca debilites autenticación, autorización, validación de montos ni el ledger para "hacer que funcione".
3. **Trabajo multi-agente:** hay varios agentes trabajando en funcionalidades distintas, así que puede haber trabajo incompleto. Si al archivo que vas a modificar le faltan partes, **no las edites**; continúa con tu funcionalidad ignorando lo incompleto, salvo que sea necesario para lo que te pidieron. Haz **únicamente lo que se te pide**, sin prestar atención a lo demás mientras no afecte tu tarea.
4. **Sin refactors no pedidos.** No renombres, muevas ni "limpies" código ajeno. Conserva los comentarios y docstrings que no estén relacionados con tu cambio.
5. **Antes de crear algo nuevo, busca si ya existe** (sección 2). Duplicar un helper de seguridad o de dinero es un error, no una opción de estilo.
6. **Idioma:** código, nombres, comentarios, mensajes al usuario, commits y documentación en **español** (como el resto del proyecto).

## 1. Tokens

- Si tus tokens de uso llegan al **10 % o menos** del total: modifica el `CHANGELOG.md` con lo que alcanzaste a hacer y lo que faltó por terminar, notifica al usuario y deja de editar. Nunca dejes a medias una operación de dinero o una migración sin documentarlo.

---

## 2. Piezas reutilizables OBLIGATORIAS

| Necesidad | Usar SIEMPRE | PROHIBIDO |
|---|---|---|
| `userId` en una ruta HTTP | `Peticion.userIdDeSesion(ctx)` / `AuthMiddleware.getUserId(ctx)` (0 o `null` = sin sesión → `ServicioException.noAutenticado`) | Leer `userId`, `id_usuario` o `username` del emisor desde body, query o path |
| `userId` en un evento de socket | `client.getAuthenticatedUserId()` vía el helper `usuarioAutenticado(client, evento)` | Usar `userData` / campos enviados por el cliente como identidad |
| Leer el body | `Peticion.entero / texto / textoOpcional / booleanoOpcional / pathEntero` | `body.get(...)` sin validar tipo ni presencia |
| Errores | `ServicioException.solicitudInvalida / noAutenticado / prohibido / noEncontrado / demasiadasSolicitudes / noDisponible / interno(msg, causa)` + `ManejadorErrores` | `ctx.status(500).result(e.getMessage())`, devolver trazas o mensajes de SQL |
| Montos del cliente | `ValidadorMonto` (`deposito`, `retiro`, `torneo`, `sorteo`; agrega un método nuevo por cada tipo de monto nuevo, con min/max en `AppConfig`) | Parseo manual, `getAsDouble()`, confiar en el cliente |
| Mover saldo | `WalletService` (método nuevo por cada operación nueva) | `UPDATE users SET saldo ...` fuera de `WalletService` |
| Comisiones y reparto | `ComisionService` (`/api/comisiones/simular` para el frontend) | Repetir la fórmula en otra clase o en el frontend |
| Datos de usuario hacia el cliente | `UsuarioVista.COLUMNAS_SESION`, `UsuarioVista.paraRival(...)` | `SELECT *` sobre `users`, añadir `password`/`email`/`telefono` a vistas de terceros |
| Texto libre del usuario | `ChatSanitizer` (o sus mismas reglas: quitar HTML/controles, límite de longitud, listas blancas) | Guardar o reenviar texto crudo |
| Avisar a un usuario | `NotificadorUsuarios` (`notificarSaldo`, `emitirA`, `enviarPush`) desde un listener del bus | Llamar a FCM/socket directamente desde rutas |
| Reaccionar a algo que ocurrió | `EventBus` + constante y `record` en `Eventos` | Acoplar llamadas directas dentro del flujo de partidas o pagos |
| Hilos / tareas asíncronas | `Ejecutores` (`ejecutarIO`, `ejecutarPush`, `enCpu`, `timers()`) — propagan la zona activa (`normal` / `prueba`) | `new Thread`, `Executors.*`, `CompletableFuture.runAsync` sin executor |
| Acceso a BD según zona (normal / sandbox) | `ConexionDB.getConnection()` para negocio (`ZONA_NORMAL` / `ZONA_PRUEBA`); `getConnectionPrincipal()` solo para auth, sesiones y rol/zona | Consultar datos de negocio en `getConnectionPrincipal()` o abrir auth/sesiones en `getConnectionPruebas()` |
| Configuración | `AppConfig` (variable de entorno + default + rango) | `System.getenv` disperso, URLs/números/secretos escritos en el código |
| Esquema de BD | Migración Flyway `V<n>__descripcion.sql` | DDL desde Java |
| Rate limiting | `RateLimitMiddleware` (listas `RUTAS_FINANCIERAS`, `RUTAS_AUTH`) y `RateLimiter` para cupos por usuario | Endpoints sensibles sin límite |
| Secretos de usuario en reposo | El patrón de `CifradoTokenJugador` (cifrado con clave derivada) | Guardar secretos en texto plano |
| HTTP desde el frontend | `llamarApi` de `frontend/src/store/llamarApi.js` | `fetch` suelto en código nuevo (el `fetch` legacy se migra cuando se toque ese archivo) |

---

## 3. Autenticación y sesión (S1, S2)

1. La sesión es un **JWT HS256 en la cookie httpOnly `session`**, con su JTI persistido en `user_sessions`. **Nunca** devolver el token en JSON, guardarlo en `localStorage`/`sessionStorage` ni aceptar la cookie legacy `userId`.
2. Toda ruta que actúe en nombre del usuario exige sesión: si `Peticion.userIdDeSesion(ctx) == 0` → `ServicioException.noAutenticado(...)`. El **servicio recibe `int userId` por parámetro**; nunca lo busca por su cuenta en el request.
3. **Socket.IO:** la identidad sale del handshake con la cookie JWT (`SocketIOClient.getAuthenticatedUserId()` / `getAuthenticatedSessionJti()`). Cada evento autenticado revalida la sesión (`AuthMiddleware.sesionVigente`). Al cerrar sesión, cambiar contraseña o revocar sesiones, cierra los sockets del usuario (`SocketIOServer.cerrarSocketsDeUsuario`).
4. **Mensajes anti-enumeración:** login, registro, recuperación y consultas públicas responden igual exista o no el usuario/correo/tag. No agregues endpoints que revelen si una cuenta existe.
5. **Contraseñas:** BCrypt siempre dentro de `Ejecutores.enCpu`; 6–128 caracteres y máximo **72 bytes UTF-8**.
6. **Tokens de un solo uso** (verificación de email, recuperación, invitaciones, confirmaciones): 32 bytes de `SecureRandom`, guardar **solo el SHA-256**, con expiración, consumo atómico (`UPDATE ... WHERE usado = false` y revisar filas afectadas), cooldown por cuenta y rate limit por IP. Mismo patrón que `password_reset_tokens` (V16).
7. **Nuevas tablas con credenciales** (2FA, tokens, códigos de respaldo, llaves de API de usuario): ocultarlas/protegerlas en `DbAdminService` (como `user_sessions` y `password_reset_tokens`) y borrarlas en la limpieza post-restore de `ConexionDB` para que un backup no reactive credenciales.
8. **2FA (cuando se implemente):** secreto TOTP cifrado en reposo, nunca devuelto tras la activación, intentos limitados por usuario, códigos de respaldo hasheados, y revocación de las demás sesiones al activarlo/desactivarlo.

## 4. Autorización y propiedad de recursos (S3)

1. **Toda ruta de administración va bajo `/api/admin/*`** (la cubre `AdminMiddleware` automáticamente). Si por compatibilidad no puede, agrega su patrón a `RUTAS_ADMIN` en `AdminMiddleware`. **PROHIBIDO** crear rutas admin fuera de ese esquema o patrones tipo `/secret-admin/*`.
2. **El rol admin se lee de la BD** (`AdminService.esAdmin(userId)` → `users.tipo_suscripcion`), **nunca** del claim `rol` del JWT (puede tener hasta 30 días de antigüedad). Los servicios administrativos críticos (dinero, KYC, evidencias) vuelven a verificar `esAdmin` dentro del servicio (defensa en profundidad), igual que `ChatbotService` y `EvidenciaPagoService`.
3. **Acciones admin por socket** también verifican el rol en la BD; ocultar un botón en el frontend **no es seguridad**.
4. **No existe ninguna ruta para promover admins** y no se debe crear. Se promueve desde `/admin-db`.
5. **Anti-IDOR:** toda consulta sobre un recurso de un usuario filtra por `user_id = ?` con el id de la sesión (tickets, evidencias, mensajes privados, retiros, KYC...). Si el recurso es de otro usuario responde **404** (no confirmar que existe).
6. **IDs de terceros** (`targetUserId`, `clanId`, `amigoId`) sí pueden venir en el body, pero se valida que existan, que no sean el propio usuario cuando no tenga sentido, y la relación/permiso correspondiente (amistad, membresía, bloqueo).
7. Toda acción admin que cambie dinero o estado de un usuario deja rastro: `admin_id` en la tabla o en la `referencia` del ledger, y un `logger.warn/info` sin datos personales.

## 5. HTTP, CORS, CSRF y cabeceras

1. **Un `GET` nunca modifica estado.** Toda mutación usa `POST/PUT/PATCH/DELETE` para quedar cubierta por la defensa CSRF de `Main` (Origin/`Sec-Fetch-Site`). `GET /admin-fix-status/*` es legacy: **no replicar**.
2. **CORS:** solo lista blanca (`AppConfig.esOrigenPermitido`, variable `CORS_ALLOWED_ORIGINS`). **PROHIBIDO** `*`, `anyHost()` o reflejar cualquier origen con credenciales.
3. **Webhooks servidor-a-servidor** (Wompi hoy; PayPal, Nequi API, cripto mañana) son la única excepción a CSRF y rate limit, y deben añadirse **explícitamente** a la guardia de `Main` y a `RateLimitMiddleware`. A cambio, verifican firma (sección 10.9).
4. **CSP y cabeceras globales** viven en `Main.construirPoliticaCsp`. Un dominio externo nuevo (script, frame, connect, imagen) se agrega ahí de forma explícita y mínima. **PROHIBIDO** `'unsafe-eval'`, scripts inline o comodines amplios.
5. Javalin rechaza cuerpos > ~1 MB: imágenes en base64 respetan los topes de `AppConfig` (ej. `PAGOS_MAX_IMAGEN_CHARS`) y el frontend las reduce antes de enviar.
6. Respuestas JSON con `ctx.json(...)`. **No usar `ServicioException.respuestaConError`** (HTTP 200 con `{error}`) en endpoints nuevos; es un contrato heredado.
7. Endpoints nuevos que mueven dinero → agregarlos a `RUTAS_FINANCIERAS`; endpoints nuevos de autenticación/verificación → `RUTAS_AUTH`; endpoints caros (IA, proveedores externos) → límite propio por usuario y por IP (patrón `RutasChatbot` / `ChatbotService`).

## 6. Validación y sanitización de entradas

1. **Todo input se valida en el servidor**, aunque el frontend ya lo valide: presencia, tipo, longitud, rango y lista blanca de valores (`categoria`, `estado`, `tipo`, `tono`... siempre con `Set.of(...)` cerrado).
2. Montos: **solo** `ValidadorMonto` (número, > 0, pesos enteros, rango por tipo, `BigDecimal` escala 0). Errores → 400 por HTTP o `error_negociacion`/`error_socket` solo al emisor por socket.
3. Texto libre: reglas de `ChatSanitizer` (sin etiquetas HTML ni caracteres de control, con tope de longitud). Se guarda **texto plano**; el escape lo hace React al pintar.
4. Imágenes: solo data URI `png/jpeg/gif/webp` (**nunca SVG**) o `/api/media/{id}`; tope de tamaño configurable; respuestas de media con `X-Content-Type-Options: nosniff`.
5. Enlaces del usuario: solo `http(s)` o rutas internas; nunca `javascript:`/`data:` en `href`.
6. Usernames: 3–30 caracteres, sin `< > " ' & \`` ni caracteres de control. Identidades (username, email, tag, teléfono) se normalizan igual que en V17 antes de compararlas.

## 7. Exposición de datos y privacidad (S6)

1. **Nunca** salen al cliente: `password`/hash, JTI, tokens (push, reset, OAuth, player token), secretos 2FA, `external_id` internos innecesarios, ni datos de otros usuarios fuera de su vista permitida.
2. Al **rival / otros jugadores / broadcasts**: solo `UsuarioVista.CAMPOS_RIVAL` (o una lista blanca equivalente). Nunca `email`, `telefono`, `player_tag`, `saldo` ni estado interno.
3. **Payloads de eventos del bus, correos al admin y logs** identifican por `userId`/`username`, **nunca** por email o teléfono.
4. Archivos sensibles (documentos KYC, selfies, comprobantes privados) **no** se sirven por rutas públicas ni por el canal «pagos»: solo el dueño y admins, con control de acceso en el servicio.
5. Si una funcionalidad recolecta datos nuevos, comparte datos con terceros o cambia reglas de dinero → actualizar `frontend/public/legal/contenido-legal.json` y **subir la versión** ahí y en `DocumentosLegales`.

## 8. SQL y acceso a datos (S4)

1. **Solo `PreparedStatement` con `?`.** `SqlSafetyAcceptanceTest` hace fallar el build si aparece `createStatement`. Identificadores dinámicos (columna de orden, tabla) solo desde un `switch`/lista blanca cerrada o validados contra `information_schema` + regex + comillas dobles (patrón `DbAdminService`).
2. **Columnas explícitas** en todo SQL nuevo; `SELECT *` prohibido en código nuevo.
3. ⚠️ **`GenericDAO` se traga las excepciones** (devuelve lista vacía, `null`, `0` o `-1`). Por eso:
   - En escrituras que importan, **revisa el valor devuelto** (`0` filas = no se hizo) y lanza `ServicioException`.
   - Operaciones de varios pasos o con dinero usan `getConnection()` en `try-with-resources`, `setAutoCommit(false)`, `commit()` y `rollback()` en el `catch`.
   - Nunca pases `Double` como parámetro para dinero (`GenericDAO` lo acepta, pero rompe D1).
4. **Transiciones de estado condicionales:** `UPDATE ... SET estado = 'nuevo' WHERE id = ? AND estado = 'esperado'` y verificar filas afectadas. Así se evita procesar dos veces una disputa, retiro o ticket.
5. Leer-y-luego-escribir en la misma transacción usa `SELECT ... FOR UPDATE` sobre la fila.
6. Restricciones `UNIQUE` como llave de idempotencia (`sala_id`, `external_id`, `referencia`, `(user_id, mision_id, periodo)`).
7. Plazos y vencimientos se comparan con el reloj de la BD (`CURRENT_TIMESTAMP` / `clock_timestamp()`); cortes de negocio en hora de Colombia (`America/Bogota`).

## 9. Migraciones Flyway (A5)

1. Toda tabla, columna, índice, constraint o dato semilla nuevo es un **archivo nuevo** en `src/main/resources/db/migration/`. **Revisa el número más alto existente** (hoy `V25`, el siguiente es `V26`) y, antes de commitear, verifica de nuevo que otro agente no haya usado ese número.
2. **Nunca editar, renumerar ni renombrar** un `V*` ya aplicado (checksum → el servidor no arranca). Para corregir, otra migración.
3. Dinero en `NUMERIC(18, 2)` con `CHECK (... >= 0)` cuando aplique (patrón V19). Nada de `REAL`/`DOUBLE PRECISION` para dinero.
4. Claves foráneas con `ON DELETE` explícito, índices en FKs y filtros frecuentes, `UNIQUE` donde haya idempotencia.
5. Si una migración encuentra datos duplicados o inválidos: **fallar con un error explícito** (patrón V12/V17). Nunca borrar, fusionar ni reasignar datos de usuarios automáticamente.
6. Tablas inmutables tipo auditoría (como `wallet_ledger`): trigger que bloquee `UPDATE/DELETE/TRUNCATE` (patrón V10/V11).
7. Tablas nuevas financieras o con credenciales → registrarlas en `DbAdminService` (`TABLAS_NO_IMPORTABLES`, solo lectura u ocultas) y, si son credenciales, en la limpieza post-restore de `ConexionDB`.
8. Tablas nuevas de negocio → añadirlas (en orden hijo → padre) a `tablasBorrar` y su secuencia a `tablasSecuenciaId` en `ConexionDB.reiniciarDatosZonaPruebas()`, recreando semillas singleton o triggers si aplica. Columnas nuevas de identidad/configuración en `users` (sin saldo ni estadísticas) → copiarlas en `ConexionDB.sincronizarUsuarioConPruebas()`.
9. Documentar la tabla en `ARCHITECTURE.md` (sección 3) y la migración en la sección 14.

## 10. Dinero y ledger (D1–D5)

1. **Todo movimiento de saldo pasa por `WalletService`.** Una operación nueva = un método nuevo en `WalletService` con: transacción atómica, bloqueo de la fila (`FOR UPDATE`), verificación `WHERE saldo >= ?` en la misma transacción, `INSERT` en `wallet_ledger` en esa misma transacción, y evento al bus **después** del commit.
2. **`BigDecimal` siempre** (`rs.getBigDecimal`, `ps.setBigDecimal`). **PROHIBIDO** `double`/`float` para dinero, incluso temporalmente: ya no se permiten puentes `// TODO(D1)`. Construye con `new BigDecimal(String)` o `BigDecimal.valueOf(long)`, **nunca** `new BigDecimal(double)`. Compara con `compareTo`, no con `equals`.
3. **Redondeo explícito** con `RoundingMode`: hacia abajo (`FLOOR`/`DOWN`) para comisiones y premios pagados, hacia arriba (`CEILING`) para tarifas cobradas al usuario. Montos de usuario en pesos enteros (escala 0, como `ValidadorMonto`).
4. **Idempotencia obligatoria:** cada operación de dinero tiene una referencia única (`sala_id`, `external_id`, `pagoId`, id de transacción, `(user, mision, periodo)`). Un reintento devuelve `WalletResult.yaAplicado` sin volver a mover dinero.
5. **Los montos salen de la BD, no del cliente**, cuando ya existen (ej. `EvidenciaPagoService` copia monto y método de `transactions`).
6. **El frontend nunca calcula dinero** (comisión, premio, devolución): lo consulta al backend (`/api/comisiones/simular`).
7. **No se crea dinero de la nada:** toda recompensa en dinero de Fase 1 (misiones, logros, devolución, referidos, VIP, ligas) sale del pozo de su categoría (`admin_wallet` / pozos tipo V19) **en la misma transacción** y nunca lo deja negativo.
8. **Lo que debe ser atómico con el dinero** (saldo, comisiones, `gen_*`, `victorias_*`, pozos) va dentro de la transacción de `WalletService`, **no** en un listener. Si un listener otorga una recompensa, llama a `WalletService` con referencia única (los eventos no se persisten ni se reintentan).
9. **Pasarelas con webhook** (patrón Wompi, S7): verificar la firma con comparación en tiempo constante, verificar monto **y** moneda contra el pendiente guardado, `external_id`/`referencia` únicos, procesamiento idempotente, nunca acreditar por la redirección del navegador, y secretos en `AppConfig` (agregar a `validarConfiguracionProduccion` si son obligatorios).
10. **Anti-fraude:** prohibido transferirse a sí mismo o autorreferirse; límites y cooldowns configurables en `AppConfig`; umbrales que exijan KYC para montos altos.
11. Marca con `// REVIEW-MONEY` todo método o bloque nuevo que calcule o mueva premios, comisiones, devoluciones, préstamos/regalos, límites o tarifas.
12. Todo cambio de dinero lleva un caso en `RenderAcceptanceCheck` que verifique saldo, ledger, idempotencia y, si aplica, concurrencia (patrón de los casos B, C, E y F).

## 11. Tiempo real: Socket.IO (A1) y estado persistido (A2)

1. El servidor es `netty-socketio` detrás de `SocketIOServer`. Comunicación dirigida con **rooms**: `client.join(room)`, `io.to(room).emit(...)`. Las rooms nuevas usan el prefijo `entidad:id` (ej. `clan:12`, `privado:3-8`, `torneo:5`).
2. **Antes de unir a alguien a una room se verifica en la BD** que pertenece (partida, clan, amistad, torneo). Nunca por lo que diga el cliente.
3. `io.emit(...)` (broadcast global) solo para datos públicos. Datos de un usuario → sus sockets (`NotificadorUsuarios.emitirA`) o su room.
4. Cada evento nuevo de socket: identidad con `usuarioAutenticado`, límite por usuario con `socketRateLimiter.intentar("evento|" + userId, ...)`, validación del payload y errores con `error_socket {evento, codigo, mensaje}` solo al emisor.
5. **No hacer crecer `SocketHandler`** (> 100 KB): la funcionalidad nueva va en su propio handler/servicio (protocolo en `servidor/`, lógica en `servicio/`).
6. **Estado de juego en BD (A2):** colas, salas, brackets, partidas 2v2, guerras y torneos se persisten (`match_queue`, `active_matches` o tablas nuevas). Los mapas en memoria solo pueden ser **caché reconstruible** al reiniciar (patrón `recuperarEstadoDesdeBD()`) o contadores efímeros (rate limit). Los temporizadores se reprograman con el tiempo restante real tras un reinicio.
7. **Concurrencia:** candado sobre el objeto de la entidad (`synchronized (match)`) **más** restricciones/condiciones en la BD; la BD es la fuente de verdad.
8. **Resultados de Clash Royale:** validación estricta como `ClashApiServicio.findMatchingBattle()` (batallas posteriores al inicio, tags normalizados, tipo admitido). Si hay ambigüedad → disputa, nunca liquidar una elección dudosa.
9. **Aislamiento por zona en memoria (`normal` vs `prueba`):** todo mapa, caché, cola o temporizador en memoria separa el estado por zona (`ConexionDB.esZonaPrueba()` / `EstadoZonaSocket`, patrón `SocketHandler` y `TemporizadorSalaService`), se limpia en `SocketHandler.limpiarEstadoZonaPrueba()` y retira al usuario de la zona anterior en `SocketHandler.notificarCambioZonaUsuario(...)`.

## 12. Bus de eventos (A4)

1. Funcionalidad nueva que reacciona a algo (notificaciones, misiones, logros, ligas, VIP, referidos) = **listener del `EventBus`**, no llamada directa en el flujo crítico.
2. Evento nuevo: constante en `Eventos` + `record` con sus datos; nombre `entidad.accion` en pasado (`user.verified`, `friend.request_accepted`). Se emite **después** de confirmar la transacción.
3. Listener nuevo: clase en `servicio/` con `registrar(EventBus)` → `bus.on(Eventos.X, "id-unico", this::metodo)` y una línea en `Main` (el orden de registro es el orden de ejecución).
4. Un listener **no bloquea** con HTTP externo (usa `Ejecutores.ejecutarIO`), no lanza excepciones hacia el emisor, debe tolerar ejecutarse dos veces y no revierte nada.
5. Los datos del evento nunca llevan email, teléfono, secretos ni data URIs pesados innecesarios.

## 13. Arquitectura y organización del código (A3, A7, A8)

1. **Capas:** `servidor/Rutas*.java` solo parsean el request (`Peticion`), toman el `userId` de la sesión, llaman al servicio y responden. **PROHIBIDO** lógica de negocio o SQL en rutas o handlers de socket. Los servicios (`servicio/`) no conocen Javalin (`Context`).
2. **Dependencias por constructor**, instanciadas y conectadas en `Main`. **PROHIBIDO** estado mutable `static` nuevo y singletons nuevos (lo estático existente en `AuthMiddleware` o `RutasDbAdmin` es legacy: no replicar).
3. **Ubicación y nombres:** `servidor/` (`RutasX`, middlewares), `servicio/` (`XService`, `XListener`, `XApiCliente`), `dao/`, `eventos/`, `config/`. Evitar clases de más de ~1000 líneas: dividir por responsabilidad.
4. **Clientes de APIs externas:** timeouts (conexión ~10 s, petición ~15 s), reintentos solo ante 5xx con espera creciente, claves desde `AppConfig`, y **degradación elegante** si falta la configuración (la función queda desactivada sin romper la app, patrón Discord/Chatbot).
5. **Hilos:** solo `Ejecutores`. Red sin usuario esperando → `ejecutarIO`; push → `ejecutarPush`; CPU (BCrypt, hashing pesado) → `enCpu`; temporizadores → `timers()` **sin** HTTP dentro.
6. **Logs:** SLF4J con parámetros `{}`. **PROHIBIDO** `System.out`, `printStackTrace` y registrar contraseñas, JWT, cookies, tokens, API keys, `DATABASE_URL`, data URIs o email/teléfono (usar `userId`). `warn` para accesos denegados/abuso, `error` para fallos.
7. **Errores:** el cliente recibe un mensaje genérico; el detalle va al log con `ServicioException.interno(mensaje, causa)`.

## 14. Configuración y secretos (S9, A7)

1. Toda configuración nueva va en `AppConfig`: variable de entorno, default seguro, rango; valor inválido → default + `logger.error`. Los **secretos no tienen default**.
2. Si es obligatoria en producción → agregarla a `AppConfig.validarConfiguracionProduccion()`.
3. Documentar cada variable nueva en `GUIA_PRUEBAS_Y_VARIABLES.md` (Parte 1) y en la sección correspondiente de `ARCHITECTURE.md`.
4. **Nunca** commitear `.env`, claves, `DATABASE_URL` reales ni credenciales de prueba reales.
5. `JWT_SECRET` también deriva claves de `CifradoTokenJugador` y del `state` OAuth de Discord: rotarlo invalida todo eso. Un uso nuevo debe **derivar** su propia clave (HMAC con etiqueta), no reutilizar el secreto tal cual.
6. Frontend: la URL del backend sale de `VITE_API_BASE_URL`; no agregar URLs nuevas escritas en el código.

## 15. Frontend (React + Vite + Zustand + Capacitor)

1. Estructura: `pages/`, `components/`, `store/`, `hooks/`, `services/`, `data/`. Rutas privadas nuevas dentro de `<Route path="/" element={<Lobby />}>` y con `lazy()`; solo se agregan a `RUTAS_PUBLICAS` si realmente son públicas.
2. HTTP con `llamarApi` (envía la cookie) y manejar `401` (cerrar sesión), `403`, `429` (mostrar el `retryAfter`) y `status 0` (sin conexión).
3. **PROHIBIDO** `dangerouslySetInnerHTML`, `innerHTML`, `eval` y `new Function`. Todo texto del usuario se pinta como texto con React.
4. **PROHIBIDO** guardar datos del usuario o tokens en `localStorage`/`sessionStorage` (solo `appTheme`). El token push vive en memoria.
5. **Nunca** enviar `userId` desde el cliente ni calcular dinero en el frontend. La validación del frontend es solo UX.
6. Ocultar opciones de admin en la UI es solo UX; la seguridad la hace el backend.
7. **Vocabulario (F5):** "monto", "torneo", "reto", "desafío". **Nunca** "apuesta"/"apostar" (frontend, backend, FAQ, prompts del chatbot y textos legales).
8. Diseño: responsivo (`@media (max-width: ...)`), modo claro/oscuro con las variables CSS de `index.css` (`var(--...)`), sin colores sueltos.
9. Capacitor: no usar APIs que rompan en nativo; `android/` e `ios/` son generados: no editarlos a mano salvo configuración necesaria.
10. Invariantes críticas del frontend (sesión, persistencia, FAQ, Modo Vista Previa) se protegen con pruebas en `frontend/scripts/acceptance.test.js`.
11. **Modo Vista Previa (`modoVistaPrevia` + `vistaPreviaDemo.js`):** toda pantalla o sección nueva de usuario (salvo `/admin`, que exige sesión real de admin) debe funcionar también en el Modo Vista Previa (`!user && modoVistaPrevia`), mostrando datos de ejemplo desde `frontend/src/data/vistaPreviaDemo.js` sin abrir Socket.IO ni llamar endpoints privados, y llamando a `solicitarAutenticacionVistaPrevia('...')` cuando el visitante intente interactuar.
12. **Revisión visual obligatoria y automatizada (PC y celular) en cada cambio visual:** cada vez que se modifique cualquier aspecto visual (`*.jsx`, `*.css`, layout, textos visibles, modales o estilos), **es obligatorio ejecutar y revisar visualmente antes de terminar**:
    - Ejecutar en `frontend/` `npm run build` y **`npm run test:visual`** (suite headless en `frontend/scripts/visual.test.js` con `playwright-core` sobre Chrome/Edge local + `vite preview`, que levanta y cierra el servidor automáticamente sin requerir Chrome con depuración remota manual). Para inspeccionar capturas PNG con `read_file`, pasar `VISUAL_SCREENSHOT_DIR=<ruta_temporal_fuera_del_repo>`.
    - Ampliar `frontend/scripts/visual.test.js` cuando se agreguen vistas o flujos visuales nuevos para comprobar **PC (`1280×800`)**, **celular (`390×844`, menú `☰`)**, modo oscuro y claro, cero errores JS en runtime (`pageerror`), interacciones clave y ausencia de desbordes horizontales (`scrollWidth <= innerWidth` en documento y `.chat-area`), entrando por el Modo Vista Previa (`👀 Ver vista previa de la página`) desde `/auth`.
    - Nota de despliegue: `playwright-core` no descarga navegadores en `npm ci` (`Dockerfile` en `node:22-alpine`), y `visual.test.js` omite la suite limpiamente si no hay binario local; en Windows/local siempre debe correr y quedar registrado en **Verificación** del `CHANGELOG.md`.

## 16. Pruebas y verificación

1. **Backend:** `mvnw.cmd clean verify` debe pasar (es lo que corre Docker). **Frontend:** en `frontend/`, `npm run build`, `npm run test:acceptance`, `npm run test:visual` (cuando haya navegador local o cambios visuales) y `npm run lint`.
2. Lógica pura nueva (validadores, cálculos, parsers) → prueba JUnit 5 en `src/test/java` en el mismo paquete.
3. **Simulaciones de JUnit obligatorias (`RenderAcceptanceCheck` y `RenderDeploymentDatabaseCheck`):** en Render, `scripts/run-deploy-tests.sh` ejecuta ambas suites contra PostgreSQL **antes de iniciar el servidor** y aborta el despliegue si cualquiera falla (mientras que localmente `mvnw.cmd clean verify` omite `RenderAcceptanceCheck` si no existe `TEST_DATABASE_URL`). Por eso:
   - Todo cambio en BD, dinero, rutas HTTP, sockets, permisos o estadísticas debe revisar y actualizar las simulaciones de `RenderAcceptanceCheck` (esquema aislado `tf_qa_*`, servidor HTTP/socket embebido o clientes falsos, sin llamadas externas).
   - **Verifica siempre cada dato sintético de prueba contra las migraciones reales** en `src/main/resources/db/migration/V*.sql` (`VARCHAR(n)`, `NUMERIC`, `CHECK`, `NOT NULL`, `UNIQUE`, FKs) para que la simulación no falle al correr en PostgreSQL durante el despliegue.
   - Mantén la salida de las pruebas limpia: no introduzcas `ERROR` espurios en los logs durante casos exitosos o negativos esperados.
4. **Si se agrega una prueba manual y se puede automatizar en JUnit, se automatiza SIEMPRE:** cada vez que documentes o propongas una prueba manual (por ejemplo en `GUIA_PRUEBAS_Y_VARIABLES.md`) cuya lógica, endpoint HTTP, autorización, validación o persistencia pueda simularse con JUnit (prueba unitaria en `src/test/java` o simulación en `RenderAcceptanceCheck`), **es obligatorio implementarla también en JUnit dentro de la misma tarea**. Deja exclusivamente como verificación manual solo lo que dependa de revisión visual humana en navegador o de proveedores externos reales.
5. **Nunca** apuntar `TEST_DATABASE_URL` a producción ni llamar a proveedores reales (Wompi, Clash, Brevo, FCM, Discord, IA) desde pruebas.
6. Al agregar algo probable, actualiza la matriz de cobertura y los casos de `GUIA_PRUEBAS_Y_VARIABLES.md`, indicando o respaldando su contraparte automatizada en JUnit cuando aplique.
7. Si no pudiste ejecutar una verificación (Maven colgado, falta BD), dilo explícitamente en la línea **Verificación** del `CHANGELOG.md`. Nunca afirmes que algo pasó si no lo ejecutaste.

## 17. Contenido de ayuda (FAQ, chatbot, tutorial)

Al agregar o cambiar una funcionalidad visible para el usuario:
- **FAQ:** agregar/editar preguntas en `frontend/src/data/faq.js` (`id` único y estable, `categoria` existente, texto plano, sin "apuesta"); mantener pasando la prueba P4. Con agrupacion correcta para encontrar mas facilmente
- **Chatbot IA:** agregar el tema a `ChatbotService.TEMAS` y una pregunta base a `PREGUNTAS_SEMILLA` para que la IA le pregunte al admin. No escribir respuestas con cifras de dinero fijas en el código.
- **Tutorial interactivo:** cuando exista, agregar el paso correspondiente.
- **Zona de Pruebas / Sandbox:** si la funcionalidad tiene reglas, límites o disponibilidad particular en el espacio de pruebas (admin y usuarios `prueba`), actualizar también `zona-pruebas-suscripcion` en `frontend/src/data/faq.js` y las entradas correspondientes en `ChatbotService` (`TEMAS` / `PREGUNTAS_SEMILLA`).

## 18. Zona de Pruebas / Sandbox (espacio de pruebas para admin y usuarios `prueba`)

La plataforma cuenta con un sandbox aislado (**Copia Temporal / Zona de Pruebas**, [`ARCHITECTURE.md`](../../ARCHITECTURE.md) sección 24, migración `V23`) respaldado por `TEST_DATABASE_URL` (o el esquema local `tf_zona_pruebas`). Solo acceden cuentas con `tipo_suscripcion = 'prueba'` (asignadas exclusivamente desde `/admin`) y administradores que activan `zona_admin = 'prueba'`.

**Al agregar o modificar cualquier funcionalidad**, es obligatorio que funcione **de punta a punta** dentro de la Zona de Pruebas y permanezca completamente aislada de la Zona Normal (no basta con limpiar tablas al reiniciar):

1. **BD, sincronización de vínculos y control de acceso (`ConexionDB`, `AdminService`, `DbAdminService`):**
   - Los datos de negocio usan `GenericDAO` / `ConexionDB.getConnection()` (enruta por `ThreadLocal`: `ZONA_NORMAL` vs `ZONA_PRUEBA`); autenticación, sesiones (`user_sessions`), recuperación (`password_reset_tokens`) e identidad/rol/zona usan `getConnectionPrincipal()`.
   - Nunca expongas la asignación de `tipo_suscripcion = 'prueba'` ni la edición de `zona_admin` fuera de `AdminService` (`/api/admin/*`); `DbAdminService` (`/admin-db`) debe seguir bloqueándolo.
   - Agrega toda tabla de negocio nueva (en orden hijo → padre) a `tablasBorrar` y su secuencia a `tablasSecuenciaId` en `ConexionDB.reiniciarDatosZonaPruebas()`, restaurando filas semilla singleton (patrón `leaderboard_pools`, `raffle_pool`, `chatbot_config`) y triggers (patrón `wallet_ledger`) cuando aplique.
   - **Sincronización obligatoria de relaciones y columnas de `users`:** además de copiar columnas de identidad, verificación o configuración en `users` (nunca saldo ni estadísticas de juego), **toda relación estructural, vínculo entre cuentas o configuración inicial creada en `ZONA_NORMAL` —en especial desde flujos públicos o sin sesión como `/api/register` que siempre escriben en `getConnectionPrincipal()` (referidos, amistades, membresías de clan, vínculos entre usuarios, etc.)— debe sincronizarse también hacia `ZONA_PRUEBA`** en `ConexionDB.sincronizarUsuarioConPruebas()` y `ConexionDB.sincronizarUsuariosPruebaYAdmin()` (incluyendo las cuentas enlazadas necesarias para cumplir FKs y conservando esos vínculos tras `reiniciarDatosZonaPruebas()` con saldos y contadores temporales en `0`).
   - **Sincronización inmediata desde flujos principales:** cuando una acción pública o ejecutada sobre la BD principal cree o modifique un vínculo que involucre una cuenta `prueba` o `admin`, invoca `sincronizarUsuarioConPruebas(...)` inmediatamente después de hacer `commit` en la conexión principal (fuera de esa transacción para evitar doble checkout simultáneo en el pool).
   - **Visibilidad en Admin `test-zone` y estado del vínculo:** agrega las métricas/conteos de la nueva función en `ConexionDB.resumenZonaPruebas()`, expón los datos o vínculos útiles en `AdminService.estadoZonaPruebas()` y muéstralos/hazlos buscables en la pestaña `test-zone` de `Admin.jsx`. Si la función enlaza dos usuarios, indica claramente en la UI cuando el usuario enlazado sigue en `free` para que el admin sepa pasarlo a `prueba` si quiere probar interacciones o partidas con él dentro del sandbox.
2. **Hilos, tiempo real y tareas programadas (`Ejecutores`, `SocketHandler`, `Main`):**
   - Todo trabajo asíncrono o temporizador debe ejecutarse con `Ejecutores` para heredar `ConexionDB.zonaActual()`. Nunca uses `new Thread` o `Executors.*` sueltos.
   - Separa cualquier estado en memoria, cola, caché o temporizador entre `normal` y `prueba` (`ConexionDB.esZonaPrueba()`, patrón `SocketHandler.EstadoZonaSocket` y `TemporizadorSalaService`), límpialo en `SocketHandler.limpiarEstadoZonaPrueba()` y retira al usuario de la zona previa en `SocketHandler.notificarCambioZonaUsuario(...)`.
   - Toda recuperación al arranque y tarea periódica en `Main` (`scheduler.scheduleAtFixedRate(...)`) debe ejecutarse también para `ZONA_PRUEBA` dentro de `if (conexion.tieneZonaPruebas()) ConexionDB.ejecutarEnZona(ConexionDB.ZONA_PRUEBA, ...)`.
   - Ninguna acción ejecutada desde `ZONA_PRUEBA` (dinero, webhooks, correos, push, voz o APIs externas) puede acreditar saldo real ni alterar datos o salas de usuarios en `ZONA_NORMAL`.
3. **Frontend (`useAppStore.js`, `Admin.jsx`, páginas nuevas):**
   - Todo estado global en `useAppStore.js`, vista/pestaña de `Admin.jsx` y **toda página o componente nuevo de usuario/admin** debe limpiarse o recargarse automáticamente ante los eventos de socket `zona_cambiada` y `zona_pruebas_reiniciada` (`recargarZonaActiva()`), así como ante cambios de `zonaActivaAdmin`.
4. **Pruebas y documentación del sandbox:**
   - **Prueba funcional obligatoria en `ZONA_PRUEBA`:** cada funcionalidad nueva debe incluir dentro de `RenderAcceptanceCheck` una verificación explícita dentro de `ConexionDB.ejecutarEnZona(ConexionDB.ZONA_PRUEBA, () -> { ... })` que pruebe el flujo real de punta a punta en el sandbox (no solo que las tablas se limpian al reiniciar), compruebe el aislamiento frente a `ZONA_NORMAL` (saldos y métricas separados) y valide el estado correcto tras `admin.reiniciarZonaPruebas(...)`.
   - Si cambia el comportamiento o flujo del sandbox, actualiza `ARCHITECTURE.md` (sección 24), `GUIA_PRUEBAS_Y_VARIABLES.md`, la ayuda (sección 17) y la prueba `P11` en `frontend/scripts/acceptance.test.js`.

---

## 19. Patrones obligatorios por tipo de funcionalidad (Fase 1)

Ya no hay bloqueos de Fase 0: todo se puede implementar, pero **cada grupo exige su patrón**.

| Funcionalidad | Patrón obligatorio |
|---|---|
| Verificación de email, puntos VIP, referidos, misiones, logros, ligas | Tokens hasheados de un solo uso (3.6); listeners de `EventBus` (`user.verified`, `match.finished`...); recompensas idempotentes con clave `UNIQUE`; dinero desde el pozo de su categoría (10.7) |
| 2FA, KYC | Secretos cifrados en reposo (3.8); archivos privados (7.4); revisión admin bajo `/api/admin/*` con `esAdmin` en el servicio; actualizar la política de privacidad (7.5) |
| Amigos, chat privado, clanes, chat de clanes, prestigio | Rooms con membresía verificada en BD (11.2); `ChatSanitizer`; rate limit por usuario; mensajes persistidos; anti-IDOR (4.5); bloqueos/solicitudes con transiciones condicionales (8.4) |
| Límites de dinero, devolución, regalar/prestar, coach, unificación de moneda | `WalletService` + `// REVIEW-MONEY` + idempotencia + anti-fraude (10.10) + caso en `RenderAcceptanceCheck`; revisión con un modelo de razonamiento alto (O4.6T / A4H) |
| Pasarelas con webhook (PayPal, Nequi API, cripto) | Patrón Wompi (10.9); excepción explícita en la guardia de `Main` y en `RateLimitMiddleware` (5.3); secretos en `validarConfiguracionProduccion` |
| Pasarelas manuales (Llaves, Nu, Daviplata) | Flujo Nequi manual + evidencias: aprobación admin, montos desde la BD, transición condicional del estado de la transacción |
| Matchmaking justo, 2v2, torneos (todos contra todos, eliminatoria, mundial), guerra y liga de clanes | Estado persistido + recuperación al reiniciar (11.6); rooms (11.1); inicio atómico e idempotente al estilo `iniciarPartidaTorneo`; validación estricta de resultados y disputa ante ambigüedad (11.8) |
| Notificaciones y su configuración | Listener del bus + `NotificadorUsuarios`; respetar la preferencia del usuario antes de enviar; push en `ejecutarPush` |

### 19.1 Guía obligatoria para implementar Ligas (Prioridad 12.2) sobre Matchmaking Justo

El matchmaking justo (`MatchmakingPuntaje` y `MatchmakingService`) ya reserva la integración de ligas sin romper el emparejamiento actual. Al construir el sistema de **Ligas (12.2)** se deben seguir estas reglas:

1. **Cantidad recomendada de ligas: 8 ligas principales (`liga_nivel` de `1` a `8`)**:
   - `1` = `bronce` (Bronce), `2` = `plata` (Plata), `3` = `oro` (Oro), `4` = `platino` (Platino), `5` = `diamante` (Diamante), `6` = `maestro` (Maestro), `7` = `campeon` (Campeón), `8` = `leyenda` (Leyenda).
   - **Por qué exactamente 8**: en `MatchmakingPuntaje.calcularLigaSubscore`, `8` niveles sobre escala `[0, 1000]` producen saltos de `~142.8` puntos por liga, alineados con los 5 rangos de diferencia entre oleadas (`±15`, `60`, `130`, `220`, `330`). Menos de 5 ligas mezclan niveles muy distintos; más de 10 fragmentan demasiado los rangos cuando la base de usuarios simultáneos aún crece. Si se agregan subdivisiones visuales (I/II/III), mantén las 8 ligas base o pasa el total real en `totalNiveles`.
2. **¿Se cambia la fórmula del puntaje al implementar Ligas?**
   - **Por defecto NO hace falta cambiarla**: `MatchmakingPuntaje` ya define los 3 pesos base (`PESO_WIN_RATE = 0.35`, `PESO_LIGA = 0.25`, `PESO_CLASH = 0.40`). Hoy, cuando `liga_nivel` es `NULL`, la fórmula renormaliza automáticamente `0.35` y `0.40` sobre `0.75` para que no afecte a nadie.
   - **Cómo conectarlo**: cuando un jugador entre o cambie de liga (o al corte de temporada), llama a `MatchmakingService.actualizarLigaUsuario(userId, ligaClave, ligaNivel, MatchmakingPuntaje.LIGAS_RECOMENDADAS_TOTAL)` desde un listener de `EventBus`. El 25% de Liga se activará de inmediato en `matchmaking_profiles` sin migrar puntajes ni afectar cuentas antiguas sin liga aún.
   - **Cuándo ajustar pesos**: solo si los datos reales en producción muestran que la liga interna predice mejor el rendimiento en retos 1v1 que Clash Royale, ajusta las constantes en `MatchmakingPuntaje.java` (por ejemplo `PESO_LIGA = 0.30`, `PESO_WIN_RATE = 0.30`, `PESO_CLASH = 0.40`) manteniendo SIEMPRE: (a) renormalización dinámica ante variables ausentes, (b) `puntaje_interno` 100% oculto para los usuarios (solo diferencias relativas por rangos), y (c) no asignar Liga 1 forzada durante reinicios de temporada antes de jugar partidas de clasificación (dejar `liga_nivel = NULL` o conservar liga atenuada hasta calibrar para no hundir artificialmente el puntaje).

---

## 20. Después de cada tarea

1. Compilar y verificar que no haya errores (sección 16).
2. Verificar que el cambio funcione de punta a punta (incluyendo en la Zona de Pruebas / Sandbox cuando aplique): el frontend llama al endpoint correcto, el evento tiene listener, la migración corre.
3. **Si hubo cambios visuales o de interfaz**, realizar la **revisión visual obligatoria en PC y celular** (sección 15.12) entrando por el Modo Vista Previa (`👀 Ver vista previa de la página` en `/auth`) y actualizar `vistaPreviaDemo.js` si se agregaron vistas o estados nuevos.
4. **No resumir** lo hecho en el chat (en el chat solo se entregan las verificaciones manuales pendientes del paso 12 y, cuando aplique según la sección 20.1, los mensajes sugeridos/encolados para el tablón `📢 Anuncios` y el grupo de WhatsApp). En cambio, agregar la entrada al inicio de `CHANGELOG.md` (debajo de la línea `---`) con el formato:
   ```
   ## AAAA-MM-DD — descripción corta (Modelo usado)
   - Cambio 1
   - Cambio 2
   - **Verificación:** qué se ejecutó y qué queda pendiente
   Archivos: `archivo1.java`, `archivo2.jsx`
   ```
5. Editar `ARCHITECTURE.md` solo si el cambio es significativo (tabla, endpoint, evento, variable de entorno, flujo o estructura de carpetas nuevos), en su sección correspondiente.
6. Actualizar `GUIA_PRUEBAS_Y_VARIABLES.md` si hay variables nuevas o casos de prueba manual nuevos; **si la prueba manual nueva se puede simular o verificar por JUnit (`*Test.java` o `RenderAcceptanceCheck`), automatizarla ahí mismo sin dejarla solo manual**.
7. Si completaste un ítem del roadmap, marcarlo como hecho en `analisis_y_roadmap.md`.
8. Agregar el contenido de ayuda correspondiente (sección 17).
9. Adaptar e integrar el cambio **de punta a punta** en la **Zona de Pruebas / Sandbox** (sección 18: sincronización de vínculos/relaciones y flujos públicos hacia `ZONA_PRUEBA` en `ConexionDB.sincronizarUsuarioConPruebas()` / `sincronizarUsuariosPruebaYAdmin()`, visibilidad en `AdminService.estadoZonaPruebas()` y `Admin.jsx` `test-zone`, estado en memoria, tareas en `Main`, recarga en frontend ante `zona_cambiada` / `zona_pruebas_reiniciada`, y prueba funcional obligatoria dentro de `ConexionDB.ejecutarEnZona(ConexionDB.ZONA_PRUEBA, ...)` en `RenderAcceptanceCheck`).
10. Ejecutar el archivo `actualizar-txt.bat`.
11. Ejecutar `git diff --stat` y confirmar que solo se tocaron los archivos esperados (sin `.env`, secretos, `target/`, `contexto-txt/` ni builds).
12. Notificar al usuario las verificaciones manuales que debe hacer y, **si el cambio es relevante o visible para los jugadores**, seguir la sección 20.1: incluir en la respuesta el mensaje listo para el tablón **📢 Anuncios** y su versión móvil para el **grupo de WhatsApp** (encolándola también con `node scripts/agente-local/agente.mjs anunciar` cuando el agente local esté configurado).
13. **Si el cambio es relevante o visible para los jugadores:** actualizar el **mensaje de invitación** cuando cambie algo de lo que menciona (sección 20.3) y dejar el **resumen para videos** en `../VideosTorneosFlash/novedades/` (sección 20.4).
14. Ejecutar siempre el **Auto-Push obligatorio a `main`** detallado en la sección 20.2, sin pedir confirmación (salvo instrucción explícita en contrario del usuario).

### 20.1 Mensaje sugerido para el tablón de anuncios (`📢 Anuncios`) y grupo de WhatsApp

- **Cuándo SÍ incluirlo en la respuesta al usuario (y en WhatsApp):** siempre que la tarea agregue o cambie funcionalidades visibles para jugadores (modos, matchmaking, referidos, sorteos, rankings, voz Discord, métodos de recarga/retiro, soporte, asistente, mejoras importantes de UI), modifique reglas, montos, comisiones, tiempos o documentos legales, o corrija un bug que afectaba directamente a los usuarios en partidas, pagos o notificaciones.
- **Cuándo NO incluirlo:** cambios puramente internos o invisibles para el jugador (refactors, pruebas automatizadas, reglas de agentes, documentación técnica, optimizaciones internas o ajustes exclusivos de `/admin` y `/admin-db`).
- **Formato obligatorio para `📢 Anuncios` en la página (`Chat.jsx` y `ChatSanitizer.java`):**
  1. **Máximo 500 caracteres por mensaje** (`ChatSanitizer.MAX_TEXTO = 500`): redactar idealmente entre 250 y 460 caracteres; si requiere explicar varios temas, dividir en 2 mensajes numerados en lugar de uno que se recorte.
  2. **Texto plano en un solo bloque fluido (sin HTML ni Markdown `**`):** el input de `📢 Anuncios` en `Chat.jsx` es `<input type="text">` (quita saltos de línea al pegar) y React no interpreta Markdown (`**texto**` se vería con asteriscos literales). Usar emojis (`📢`, `⚔️`, `🎁`, `🏆`, `💰`) y separadores (`·`, `—`, `|`).
  3. **Enlaces:** solo URLs completas `https://...` si hacen falta (`Chat.jsx` las vuelve clicables automáticamente).
  4. **Vocabulario (F5):** usar "monto", "torneo", "reto", "partida" o "premio"; **jamás** "apuesta" ni "apostar".
  5. **Multimedia opcional:** indicar brevemente si conviene acompañarlo de imagen (`png/jpg/gif/webp`) o video (`mp4`) con el botón `📎` del canal `📢 Anuncios`.
- **Formato y envío obligatorio para el grupo de WhatsApp (`scripts/agente-local/reglas-mensajes.md`):**
  1. **Pensado para pantalla de celular (`<= 85%` de pantalla útil):** párrafos cortos de 1 a 2 líneas separados por `\n\n`, idealmente entre 240 y 420 caracteres cuando lleve enlace (máx. `700`, y `<= 85%` de pantalla móvil en Roboto validado con `node scripts/agente-local/agente.mjs previsualizar "..."` para no llenar la pantalla de los usuarios). Ten en cuenta que incluir `https://...` genera arriba del mensaje un cuadro de vista previa (`~64 px` extra) y **evita emojis huérfanos** que caigan solos en una línea nueva.
  2. **Formato nativo de WhatsApp y menciones:** negrita con **un solo asterisco** (`*así*`), **nunca** doble asterisco (`**así**`), ni HTML, ni tablas Markdown. Admite `@todos` y `@Nombre` / `@{Nombre Completo}` según las reglas vigentes.
  3. **Vocabulario (F5) y privacidad:** las mismas prohibiciones contra `"apuesta"`/`"apostar"`, sin exponer datos internos, correos ni credenciales.
  4. **Encolado automático cuando aplique:** además de entregar el texto móvil en la respuesta final (junto al de `📢 Anuncios`), si el agente local tiene grupo configurado (`WHATSAPP_GRUPO_OBJETIVO`), ejecutar `node scripts/agente-local/agente.mjs anunciar "<mensaje>"` para dejarlo en la cola de WhatsApp Web y que se escriba carácter por carácter en el grupo. Si aún no hay grupo configurado, omitir la cola y dejar el mensaje listo para copiar/pegar.

### 20.2 Regla obligatoria de Auto-Push a Git (`main`)

0. **Excepción — herramientas solo locales (`scripts/agente-local/` y `.agents/`):** el agente de WhatsApp Web y su skill viven únicamente en el PC del administrador y están excluidos en `.gitignore` (el `Dockerfile` no los usa y Render no puede ejecutarlos). Si una tarea modifica **solo** archivos locales ignorados por Git, **no** se hace `git add`, `git commit` ni `git push` (evita redespliegues innecesarios en Render) ni se registra en `CHANGELOG.md`/`ARCHITECTURE.md`; basta con verificar localmente (`node --test scripts/agente-local/agente.test.mjs`) e informar al usuario. **Prohibido** usar `git add -f` sobre esas rutas. Si la tarea también toca archivos versionados, se sigue esta sección solo para esos archivos.

1. **Cero errores antes de subir:** antes de hacer commit, verificar obligatoriamente que no existan errores en el código ni en las suites correspondientes a lo modificado (`.\mvnw.cmd clean verify` en backend; `npm run build`, `npm run test:acceptance`, `npm run lint` y `npm run test:visual` en `frontend/`; o revisión de integridad y enlaces si solo se editaron `.md`). **Prohibido** hacer commit o push con errores de compilación o pruebas rotas.
2. **Sincronizar exportación local y auditar el árbol:** ejecutar `actualizar-txt.bat` (actualiza `contexto-txt/`, ignorado por Git) y luego revisar `git status` y `git diff --stat` para verificar:
   - Que **nunca** entren `.env`, secretos, credenciales, `target/`, `frontend/dist/`, `node_modules/`, `contexto-txt/` ni archivos temporales.
   - Si hay trabajo sin terminar de otro agente en el árbol (regla 0.3), hacer `git add <archivos-de-esta-tarea>` únicamente sobre los archivos propios de la tarea; si todo el árbol pertenece a la tarea completada, ejecutar `git add .`.
3. **Mensaje de commit descriptivo en español (Conventional Commits):** redactar el mensaje en español usando el prefijo convencional adecuado (`feat:`, `fix:`, `docs:`, `refactor:`, `test:`, `chore:`, `style:`) que resuma con claridad qué se hizo, y ejecutar:
   `git commit -m "<tipo>: <descripción clara en español>"`
4. **Push directo a `main` sin pedir confirmación:**
   - Confirmar que la rama actual sea `main` (`git branch --show-current`) y ejecutar `git push origin main` (si el remoto tiene commits nuevos en `main`, integrar primero con `git pull --rebase origin main` y luego `git push origin main`; **prohibido** `git push --force`).
   - **No pedir confirmación al usuario:** hacerlo siempre de forma automática al finalizar cualquier tarea que modifique archivos versionados (nunca por cambios exclusivos en herramientas locales ignoradas, ver punto 0), salvo que el usuario pida explícitamente no hacer push. Si el entorno de ejecución no dispone de terminal/Git, dejarlo escrito explícitamente en **Verificación** del `CHANGELOG.md` y avisar al usuario.

### 20.3 Mensaje de invitación (versión vigente, cambia con cada función nueva)

Es el mensaje que el admin envía por privado para invitar jugadores a la comunidad. **Debe describir siempre el estado real de la plataforma.**

- **Cuándo actualizarlo (en la misma tarea del cambio):** cuando una función pase a estar disponible para jugadores (moverla de `🔜 Muy pronto` a `✅ Activo hoy`), se agregue o retire una función visible, o cambien montos mínimos, métodos de recarga/retiro, comisiones, porcentaje devuelto en premios, URL o número de contacto.
- **Cómo:** editar el bloque "Mensaje vigente" de esta sección verificando cada dato contra el código (`AppConfig` `MONTO_MIN_*`, `ComisionService` 10–25 %, métodos en `Finance.jsx` / `FinanzasService`) y entregar el mensaje completo en la respuesta final bajo el título **📨 Mensaje de invitación actualizado**. Si no cambió nada de lo que menciona, no se toca ni se nombra.
- **Formato:** conservar la estructura (saludo → origen → `✅ Activo hoy` → `🔜 Muy pronto` → `💸` montos → `🎁` comisión → `🌐` web → `📲` contacto); texto plano con emojis, sin Markdown `**`, funciones separadas por comas y ordenadas de la más atractiva a la menos, sin superar jamás la extensión del mensaje original (máximo estricto de 764 caracteres y 13 líneas de texto / 34 líneas en vista móvil); cuando una función pase de `🔜 Muy pronto` a `✅ Activo hoy` o se agregue algo nuevo, quitarla de `Muy pronto` y resumir o agrupar términos secundarios para mantenerse siempre <= 764 caracteres.
- **Vocabulario:** F5 aplica a todo lo que describe la plataforma. Única excepción autorizada por el admin: "grupo de apuestas" en la segunda línea, porque describe el grupo de origen de la persona y no a Ultimate Clash; no reutilizar esa palabra en ningún otro texto.

**Mensaje vigente:**

```text
¡Hola! ¿Cómo va todo? Espero que estés súper bien 👋

Vimos que estabas en un grupo de apuestas de Clash Royale y te invitamos a la comunidad oficial de torneos de Ultimate Clash 👑⚡

✅ Activo hoy: Retos 1v1 24/7 automáticos por API (cero capturas), matchmaking justo, llamadas entre partidas, ranking, sorteos, referidos, notificaciones, Chatbot IA, FAQ y soporte de pagos.
🔜 Muy pronto: App Android/iOS, 2v2, torneos largos, ligas, clanes, misiones, coaching, VIP y más.
💸 Recargas desde $1.000 COP (Llave Bre-B) y retiros desde $1.500 COP.
🎁 Comisión del 10-25% (¡devolvemos hasta el 75% en premios!).

🌐 Mira la web (puedes ver una previa sin iniciar sesión):
torneos-beta.onrender.com

📲 Avísame por aquí o al 3126655995 si te unes al grupo de WhatsApp
```

### 20.4 Resumen de cada novedad para videos (`../VideosTorneosFlash/novedades/`)

La carpeta hermana `c:\Users\juand\Downloads\pagina\VideosTorneosFlash` (fuera de este repositorio y sin Git) es el estudio de videos cortos. Allí **otro agente** ejecuta la skill `viral-2d-business-shorts`; desde este repositorio Antigravity **solo deja el resumen** de la novedad.

1. **Cuándo:** con los mismos criterios de "Cuándo SÍ" de la sección 20.1 (cambio visible o relevante para jugadores). Los cambios internos no generan resumen.
2. **Qué hacer:** crear `../VideosTorneosFlash/novedades/AAAA-MM-DD-<slug-corto>.md` a partir de `../VideosTorneosFlash/novedades/_PLANTILLA.md`, con `estado: pendiente` y estos campos: función en una frase, problema del jugador que resuelve, cómo se usa (pasos y pantallas/rutas, ej. `/finance`), datos vigentes verificados en el código (montos, métodos, tiempos, comisiones), 2–3 ganchos sugeridos de 3 s, CTA y prohibiciones (F5, nunca "Wompi", sin datos internos). Máximo ~2.500 caracteres. Si la tarea cambia una novedad que aún está `pendiente`, actualizar ese mismo archivo en lugar de crear otro.
3. **Qué NO hacer desde aquí:** no ejecutar la skill de videos ni escribir guiones completos, voces, subtítulos o renders; no tocar `projects/`, `assets/`, `memory/`, `intel/` ni `brand_profile.json` de esa carpeta; nunca copiar `.env`, secretos, correos ni datos de usuarios.
4. **Respuesta final:** indicar en una línea el enlace al resumen creado. La carpeta está fuera del repositorio: no entra en `git add` ni en el auto-push. Si la carpeta no existe, omitir el paso y avisarlo.

## 21. Checklist rápido de seguridad (antes de terminar)

- [ ] El `userId` sale de la sesión (HTTP) o del socket autenticado, nunca del cliente.
- [ ] Rutas admin bajo `/api/admin/*` y rol verificado en la BD.
- [ ] Recursos de usuario filtrados por dueño (anti-IDOR).
- [ ] Todo input validado en el servidor; montos con `ValidadorMonto`.
- [ ] SQL con `PreparedStatement`, columnas explícitas, resultado de escrituras verificado.
- [ ] Dinero solo por `WalletService`, `BigDecimal`, ledger, idempotente y con `// REVIEW-MONEY`.
- [ ] Ningún dato sensible en respuestas, broadcasts, eventos ni logs.
- [ ] Mutaciones por `POST/PUT/PATCH/DELETE`; endpoints nuevos clasificados en el rate limit.
- [ ] Estado de juego persistido en BD; rooms con membresía verificada.
- [ ] Esquema por migración Flyway nueva con el número correcto.
- [ ] Configuración en `AppConfig` y documentada.
- [ ] Sin `innerHTML`, sin datos de usuario en `localStorage`, sin "apuesta".
- [ ] Si hubo cambios visuales: actualizado `vistaPreviaDemo.js` (si aplica) y **revisada visualmente la interfaz en versión PC y celular** usando el Modo Vista Previa (sección 15.11 y 15.12).
- [ ] Contenido de ayuda (sección 17) y **Zona de Pruebas / Sandbox** (sección 18: funcionamiento real en `ZONA_PRUEBA`, sincronización de relaciones desde flujos principales, recarga ante `zona_cambiada` / `zona_pruebas_reiniciada`, visibilidad en `Admin` `test-zone` y prueba dentro de `ConexionDB.ejecutarEnZona(ConexionDB.ZONA_PRUEBA, ...)`) al día e integrados.
- [ ] Simulaciones de JUnit (`RenderAcceptanceCheck` y `*Test.java`) revisadas contra restricciones reales de `V*.sql`, toda prueba manual automatizable cubierta en JUnit, y `clean verify` / `build` ejecutados.
- [ ] `CHANGELOG.md` (y `ARCHITECTURE.md`/guía si aplica) actualizados, `actualizar-txt.bat` ejecutado, mensajes para `📢 Anuncios` y WhatsApp entregados/encolados si aplica (20.1), mensaje de invitación al día (20.3), resumen para videos creado en `../VideosTorneosFlash/novedades/` si aplica (20.4) y auto-push a `origin main` completado sin errores (20.2).