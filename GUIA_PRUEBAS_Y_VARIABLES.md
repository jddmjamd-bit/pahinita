# Guía de Pruebas Manuales y Variables de Entorno

> Actualizada el 12 de diciembre de 2026. Esta guía separa las pruebas JUnit que bloquean el arranque de los recorridos manuales que dependen de usuarios, navegador o servicios externos.

---

## Parte 1: Variables de Entorno

### 🔴 Obligatorias en producción (Render detiene el arranque si falta alguna)

| Variable | Default | Descripción |
|----------|---------|-------------|
| `DATABASE_URL` | *(vacío)* | URL de PostgreSQL (formato Render `postgres://user:pass@host/db` o JDBC). |
| `JWT_SECRET` | *(sin default aceptado en Render)* | Secreto HMAC-SHA256 para firmar JWT. **Mínimo 32 caracteres.** En desarrollo local puede generarse uno temporal; en Render el proceso falla antes de iniciar si falta o es corto. |
| `CLASH_ROYALE_API_TOKEN` | *(vacío)* | Token de la API de Clash Royale. Sin él no se puede verificar Player Tags ni buscar resultados de partidas. |

### 🟡 Recomendadas (funciona sin ellas pero pierde funcionalidad importante)

| Variable | Default | Descripción |
|----------|---------|-------------|
| `APP_BASE_URL` | `https://torneos-beta.onrender.com` | URL pública del sitio. Usado en push, CORS, HSTS, recovery links. |
| `TEST_DATABASE_URL` | *(vacío; requerido en Render)* | URL interna de una segunda base PostgreSQL para la aceptación JUnit y la Copia Temporal de Pruebas. Debe ser distinta de `DATABASE_URL`; si falta o apunta a producción, el backend no inicia. |
| `BREVO_API_KEY` | *(vacío)* | API key de Brevo. Sin ella no se envían correos (alta de cuenta, ganador de sorteo, recuperación de contraseña, soporte, chatbot). |
| `BREVO_SENDER_EMAIL` | *(vacío)* | Email remitente de Brevo. |
| `FIREBASE_SERVICE_ACCOUNT` | *(vacío)* | JSON privado de service account de Firebase. Necesario para enviar push desde el servidor; no publicarlo en el frontend. |
| `FIREBASE_WEB_CONFIG` | *(vacío)* | JSON público de configuración de la app web en Firebase Console. Se entrega desde `/api/push/config`; no es la cuenta de servicio. |
| `FIREBASE_VAPID_KEY` | *(vacío)* | Clave pública Web Push de Firebase Console → Cloud Messaging → Web Push certificates. |
| `DB_ADMIN_SECRET` | *(vacío)* | Secreto para acceder al panel `/admin-db`. **Sin él, el panel queda deshabilitado.** |
| `CORS_ALLOWED_ORIGINS` | *(vacío)* | Orígenes extra para CORS separados por coma. Ya incluye `APP_BASE_URL`, localhost y capacitor. |
| `RATE_LIMIT_PROXY_HOPS` | `0` | Saltos de proxy confiables en `X-Forwarded-For`. **En Render debe ser `1`.** Con `0` ignora XFF y usa IP directa. Rango: 0-10. |

### 🟢 Opcionales con defaults seguros

#### Servidor y red

| Variable | Default | Rango | Descripción |
|----------|---------|-------|-------------|
| `PORT` | `5000` | 1-65535 | Puerto HTTP principal. Un valor inválido vuelve a `5000`. |
| `BIND_HOST` | `0.0.0.0` | — | Interfaz de escucha. |
| `SOCKET_IO_PORT` | `9092` | 0-65535 | Puerto interno de netty-socketio. |
| `WS_MAX_MESSAGE_BYTES` | `8000000` | 1KB-50MB | Tamaño máximo de mensaje WebSocket. |
| `DB_SSLMODE` | `require` | require/verify-ca/verify-full | Modo SSL de la conexión a PostgreSQL. |

#### Sesión y cookies

| Variable | Default | Rango | Descripción |
|----------|---------|-------|-------------|
| `JWT_EXPIRATION_DAYS` | `30` | 1-3650 | Días de validez del JWT. Un valor inválido vuelve a `30`. |
| `COOKIE_SECURE` | `true` | true/false | Flag `Secure` en la cookie de sesión. Un valor inválido vuelve a `true`; `COOKIE_SAMESITE=None` siempre fuerza `Secure`. |
| `COOKIE_SAMESITE` | `Lax` | Strict/Lax/None | Política SameSite de la cookie. |
| `PASSWORD_RESET_TOKEN_MINUTES` | `15` | 5-60 | Minutos de validez del enlace de recuperación. |
| `PASSWORD_RESET_COOLDOWN_SECONDS` | `60` | 30-600 | Cooldown entre solicitudes de recuperación por cuenta. |

#### Límites de montos (COP, pesos enteros)

| Variable | Default | Descripción |
|----------|---------|-------------|
| `MONTO_MIN_DEPOSITO` | `1000` | Mínimo para recargar. |
| `MONTO_MAX_DEPOSITO` | `5000000` | Máximo para recargar. |
| `MONTO_MIN_RETIRO` | `10000` | Mínimo para retirar. |
| `MONTO_MAX_RETIRO` | `5000000` | Máximo para retirar. |
| `MONTO_MIN_TORNEO` | `1000` | Mínimo de apuesta por partida. |
| `MONTO_MAX_TORNEO` | `10000` | Máximo de apuesta por partida. |
| `MONTO_MIN_SORTEO` | `1000` | Precio mínimo de un sorteo. |
| `MONTO_MAX_SORTEO` | `100000000` | Precio máximo de un sorteo. |

#### Rate limiting

| Variable | Default | Rango | Descripción |
|----------|---------|-------|-------------|
| `RATE_LIMIT_ENABLED` | `true` | true/false | Habilitar/deshabilitar rate limiting. Un valor inválido vuelve a `true`. |
| `RATE_LIMIT_GENERAL_PER_MIN` | `60` | ≥1 | Límite general por IP/min. |
| `RATE_LIMIT_FINANCIAL_PER_MIN` | `10` | ≥1 | Límite financiero por IP/min. |
| `RATE_LIMIT_AUTH_PER_MIN` | `10` | ≥1 | Límite de autenticación por IP/min. |
| `RATE_LIMIT_MEDIA_PER_MIN` | `30` | ≥1 | Límite de media por IP/min. |
| `RATE_LIMIT_CHATBOT_PER_MIN` | `10` | ≥1 | Límite del chatbot por IP/min. |

#### Pools de hilos (A8)

| Variable | Default | Rango | Descripción |
|----------|---------|-------|-------------|
| `HTTP_MAX_THREADS` | `64` | ≥16 | Hilos máximos de Jetty. |
| `HTTP_MIN_THREADS` | `8` | ≥1 | Hilos mínimos de Jetty. |
| `HTTP_IDLE_TIMEOUT_MS` | `60000` | ≥1000 | Timeout de hilo ocioso. |
| `SOCKET_IO_POLLING_MAX_CONCURRENT` | `mitad de HTTP_MAX_THREADS` (mínimo 2) | 2 a la mitad de `HTTP_MAX_THREADS` | Máximo de solicitudes largas de polling de Socket.IO; un valor inválido vuelve al default calculado. |
| `IO_POOL_THREADS` | `16` | ≥1 | Hilos del pool de IO (correos, Clash API). |
| `IO_POOL_QUEUE` | `500` | ≥1 | Cola del pool de IO. |
| `PUSH_POOL_THREADS` | `4` | 1-32 | Hilos del pool de push FCM. |
| `PUSH_POOL_QUEUE` | `200` | 1-10000 | Cola del pool de push. |
| `PUSH_MAX_PER_USER_PER_MIN` | `10` | 1-1000 | Máximo push por usuario/min. |
| `CPU_POOL_THREADS` | *(núcleos)* | ≥1 | Hilos del pool de CPU (BCrypt). |
| `CPU_POOL_QUEUE` | `100` | ≥1 | Cola del pool de CPU. |
| `TIMER_POOL_THREADS` | `4` | ≥1 | Hilos del pool de temporizadores. |
| `DB_POOL_MAX_SIZE` | `20` | ≥2 | Conexiones máximas de HikariCP. |

#### Aviso de expiración de bases Render (plan gratuito)

Sin `RENDER_API_KEY` y `RENDER_DB_IDS` el monitoreo queda desactivado y el resto de la app no cambia. El aviso se envía por Brevo (`BREVO_API_KEY` + `BREVO_SENDER_EMAIL` deben estar configurados).

| Variable | Default | Rango | Descripción |
|----------|---------|-------|-------------|
| `RENDER_API_KEY` | *(vacío)* | — | API key de Render (Account Settings → API Keys). **Secreto: la clave da acceso a toda la cuenta de Render (no existe una clave de solo lectura); definirla solo como variable de entorno, nunca en el código ni en el repositorio.** El código solo hace `GET` de la base. |
| `RENDER_DB_IDS` | *(vacío)* | ids `dpg-...` separados por coma | Bases a vigilar (visible en la URL del dashboard de cada base). Los ids con formato inválido se ignoran. Para vigilar también la base de pruebas, agrega su id. |
| `RENDER_DB_AVISO_DIAS` | `2` | 1-14 | Se avisa cuando faltan estos días o menos para la expiración (con 2 y un plan de 30 días, a los ~28 días). |
| `RENDER_DB_REVISION_HORAS` | `6` | 1-24 | Cada cuántas horas se consulta la API de Render (la primera revisión corre 1 minuto después de arrancar). |
| `RENDER_DB_ALERTA_EMAIL` | *(vacío → `SOPORTE_ADMIN_EMAIL` → remitente de Brevo)* | — | Correo que recibe el aviso. Se envía como máximo una vez al día por base mientras siga en riesgo. |

La API de Render no se conecta a la base: funciona aunque esté suspendida. Si el servicio web gratuito se duerme por inactividad, la revisión se ejecuta al despertar; para garantizar el aviso diario conviene mantener el servicio activo.

#### Temporizadores de partidas

| Variable | Default | Rango | Descripción |
|----------|---------|-------|-------------|
| `BUSQUEDA_TIMEOUT_MINUTOS` | `10` | 1-1440 | Tiempo máximo de búsqueda de rival. |
| `MATCHMAKING_MARGEN_FINAL_SEGUNDOS` | `120` | 0-1800 | Segundos mínimos antes del timeout en que llega la última oleada (grupo 5). |
| `MATCHMAKING_CLASH_CACHE_MINUTOS` | `30` | 1-1440 | Minutos de caché de métricas Clash antes de refrescar en segundo plano. |
| `MATCHMAKING_RETO_EXPIRACION_SEGUNDOS` | `90` | 15-600 | Tiempo para que el buscador confirme o rechace a un rival superior. |
| `NEGOCIACION_GRACIA_DESCONEXION_SEGUNDOS` | `30` | 1-600 | Segundos de gracia tras desconexión en negociación antes de iniciar el conteo de abandono. |
| `NEGOCIACION_DESCONEXION_SEGUNDOS` | `90` | 1-3600 | Timer de abandono por desconexión en negociación (corre pasado el margen de gracia). |
| `NEGOCIACION_TIMER_ACCION_SEGUNDOS` | `150` | 2-3600 | Duración individual (2:30 por defecto) del temporizador opcional de acción en sala privada. |
| `POLLING_INTERVALO_SEGUNDOS` | `5` | 2-60 | Intervalo de sondeo a la API de Clash. |
| `POLLING_MAX_INTENTOS` | `120` | 1-10000 | Intentos máximos de sondeo (120 × 5s = 10 min). |
| `CHAT_HISTORIAL_LIMITE` | `50` | 1-500 | Mensajes de historial cargados al conectar. |

#### Chatbot IA (roadmap 20)

| Variable | Default | Descripción |
|----------|---------|-------------|
| `CHATBOT_API_KEY` | *(vacío)* | Sin ella el chatbot queda desactivado. |
| `CHATBOT_PROVIDER` | `gemini` | `gemini` o `openai`. |
| `CHATBOT_MODEL` | `gemini-flash-latest` | Modelo de IA. |
| `CHATBOT_ADMIN_EMAIL` | *(vacío)* | Correo al que llegan alertas del chatbot. |
| `CHATBOT_MAX_MENSAJES_POR_MIN` | `6` | 1-120 |
| `CHATBOT_MAX_MENSAJES_DIA` | `100` | 1-10000 |
| `CHATBOT_MAX_CONCURRENTES` | `8` | 1-100 |
| `CHATBOT_MAX_CORREOS_HORA` | `10` | 1-1000 |
| `CHATBOT_TIMEOUT_SEGUNDOS` | `25` | 5-120 |
| `CHATBOT_CONTEXTO_MENSAJES` | `8` | 0-30 |
| `CHATBOT_MAX_TOKENS` | `1024` | 64-8192 |

#### Soporte (roadmap 24.5)

| Variable | Default | Descripción |
|----------|---------|-------------|
| `SOPORTE_ADMIN_EMAIL` | `CHATBOT_ADMIN_EMAIL` o `BREVO_SENDER_EMAIL` | Correo de tickets de soporte; se ignoran direcciones inválidas. |
| `SOPORTE_MAX_ABIERTOS` | `5` | 1-100 |
| `SOPORTE_MAX_TICKETS_DIA` | `10` | 1-1000 |
| `SOPORTE_MAX_CORREOS_HORA` | `10` | 1-1000 |

#### Recargas automáticas Bre-B y correos de distribución (V29–V30)

Sin `BREB_IMAP_USER` y `BREB_IMAP_PASS`, la conciliación automática de recargas queda desactivada y se puede seguir usando el flujo manual. Para saldos por correo también se requieren `BREVO_API_KEY` y `BREVO_SENDER_EMAIL`.

| Variable | Default | Rango | Descripción |
|----------|---------|-------|-------------|
| `NEQUI_BREB_LLAVE` | `3126655995` | hasta 80 caracteres | Llave Bre-B mostrada en `/finance` para acreditar recargas automáticamente (sin Nequi normal). |
| `NEQUI_BREB_TITULAR` | *(vacío)* | hasta 80 caracteres | Titular que se muestra junto a la llave. |
| `BREB_IMAP_HOST` | `imap.gmail.com` | — | Servidor IMAP con TLS. |
| `BREB_IMAP_PORT` | `993` | 1-65535 | Puerto IMAP sobre TLS. |
| `BREB_IMAP_USER` | *(vacío)* | — | Cuenta de correo que recibe notificaciones bancarias. |
| `BREB_IMAP_PASS` | *(vacío)* | — | Contraseña de aplicación del buzón; guardar como secreto de Render. |
| `BREB_IMAP_MAILBOX` | `INBOX` | — | Carpeta que se lee en modo de solo lectura. |
| `BREB_IMAP_REQUIRE_DKIM_SPF` | `true` | true/false | Exige autenticación DKIM o SPF para aceptar una notificación. |
| `BREB_IMAP_ALLOWED_SENDERS` | lista interna de remitentes bancarios | — | Lista opcional, separada por coma, para restringir remitentes permitidos. |
| `BREB_IMAP_POLL_SEGUNDOS` | `15` | 5-300 | Intervalo de consulta del buzón. |
| `BREB_VENTANA_ANTES_MINUTOS` | `15` | 1-120 | Cuánto antes de crear la solicitud puede haberse recibido el correo. |
| `BREB_VENTANA_DESPUES_MINUTOS` | `20` | 1-180 | Cuánto después de crear la solicitud puede haberse recibido el correo; al vencer sin acreditar, envía 1 alerta única al admin. |
| `ADMIN_DISTRIBUCION_EMAIL` | *(vacío → `SOPORTE_ADMIN_EMAIL`)* | — | Destinatario de correos de distribución, coincidencias y alertas por ventana vencida. |

La conciliación solo acredita una solicitud si encuentra un único cruce 1:1 con el monto exacto, dentro de la ventana y con al menos una palabra completa coincidente entre el nombre indicado al crear la solicitud y el nombre del pagador. Los UIDs de correos de transferencia en IMAP solo se cachean después de confirmarse su guardado en PostgreSQL (`confirmarPersistidos`). Si hay coincidencia entre 2+ solicitudes o 2+ correos bancarios libres (incluyendo depósitos aprobados manualmente recientemente en ventana sin correo vinculado), o si vence `BREB_VENTANA_DESPUES_MINUTOS` sin acreditar, bloquea o deja pendiente la solicitud, envía exactamente una alerta al correo `ADMIN_DISTRIBUCION_EMAIL` (`breb_coincidence_alerts`, V30, indicando enlace a `/admin` y advirtiendo si hubo otro depósito reciente del mismo monto) y deja la decisión en revisión manual de respaldo; al aprobar una solicitud manualmente se consume su correo compatible asociado y las recargas seguidas del mismo monto con distinto `message_id` se acreditan normalmente. Los periodos de los reportes se calculan con hora `America/Bogota`.

#### Evidencias de pago (roadmap 7)

| Variable | Default | Descripción |
|----------|---------|-------------|
| `PAGOS_MAX_IMAGEN_CHARS` | `800000` | 50K-900K. Tope de la imagen base64. |
| `PAGOS_HISTORIAL_LIMITE` | `20` | 1-100 |

#### Discord chat de voz (roadmap 84)

| Variable | Default | Descripción |
|----------|---------|-------------|
| `DISCORD_CLIENT_ID` | *(vacío)* | Sin las 4 primeras el chat de voz queda desactivado. |
| `DISCORD_CLIENT_SECRET` | *(vacío)* | |
| `DISCORD_BOT_TOKEN` | *(vacío)* | |
| `DISCORD_GUILD_ID` | *(vacío)* | |
| `DISCORD_REDIRECT_URI` | `APP_BASE_URL/api/voz/discord/callback` | Debe coincidir con Developer Portal. |
| `DISCORD_VOICE_CATEGORY_ID` | *(vacío)* | Categoría para canales de voz. |
| `DISCORD_INVITE_URL` | *(vacío)* | Enlace de invitación al servidor. |
| `DISCORD_VOICE_MAX_MINUTOS` | `90` | 5-1440 |

#### Panel de BD

| Variable | Default | Descripción |
|----------|---------|-------------|
| `DB_ADMIN_MAX_BACKUP_BYTES` | `1073741824` (1 GiB) | 1MiB - 10GiB |

#### Agente local de Correo y WhatsApp Web (`scripts/agente-local/.env`, solo en el PC del admin)

| Variable | Default | Descripción |
|----------|---------|-------------|
| `AGENTE_DATA_DIR` | `%LOCALAPPDATA%\TorneosFlash\agente-local` | Carpeta local fuera del repo para sesión de navegador y colas JSON. |
| `IMAP_HOST` / `IMAP_PORT` | `imap.gmail.com` / `993` | Servidor IMAP sobre TLS. |
| `IMAP_USER` / `IMAP_PASS` | *(vacío)* | Correo y contraseña de aplicación para lectura de alertas bancarias. |
| `IMAP_MAILBOX` | `INBOX` | Bandeja consultada en modo solo lectura (`EXAMINE` + `BODY.PEEK[]`). |
| `IMAP_POLL_SEGUNDOS` | `20` | 5-3600. Intervalo de revisión de correos nuevos. |
| `IMAP_REQUIRE_DKIM_SPF` | `true` | Exige `dkim=pass` o `spf=pass` para aceptar alertas de pago. |
| `IMAP_USE_SYSTEM_CA` | `true` | Carga CAs raíz del almacén de Windows (compatibilidad con escudos SSL de antivirus manteniendo TLS estricto). |
| `IMAP_ALLOWED_SENDERS` | *(remitentes Nequi / Bancolombia)* | Lista blanca de correos bancarios permitidos (separados por coma). |
| `WHATSAPP_GRUPO_OBJETIVO` | *(vacío)* | Nombre exacto o parcial del grupo objetivo en WhatsApp Web. |
| `WHATSAPP_NOMBRE_PROPIO` | *(vacío)* | Nombre visible opcional de tu cuenta en el grupo para reforzar exclusión de mensajes propios. |
| `WHATSAPP_VISTA_CELULAR` | `true` | Oculta barras laterales y calibra la conversación a vista móvil (`300×820`) con botón flotante y auto-escala vertical para alternar vista. |
| `WHATSAPP_VIEWPORT_ANCHO` / `ALTO` | `300` / `820` | Dimensiones deseadas de la ventana en vista móvil (`ANCHO` `280–900`, `ALTO` `420–1600`; ajusta la ventana real y escala si supera el alto del monitor). |
| `WHATSAPP_DEBOUNCE_MS` | `4500` | 500-60000. Espera para agrupar mensajes seguidos antes de encolar a Antigravity. |
| `WHATSAPP_COOLDOWN_SEGUNDOS` | `12` | 1-3600. Pausa mínima entre mensajes enviados por el bot en el grupo. |
| `WHATSAPP_TECLA_MIN_MS` / `MAX_MS` | `55` / `140` | Rango de pausa por carácter al escribir en WhatsApp Web. |
| `WHATSAPP_CONTEXTO_MAX` | `15` | 1-50. Mensajes recientes incluidos como contexto. |
| `WHATSAPP_SOLO_LECTURA` | `false` | `true` lee y encola pendientes sin escribir en el grupo. |
| `CHROME_BIN` | *(autodetección)* | Ruta opcional de Chrome o Edge local. |

---

## Configuración y recorrido manual de avisos

Configura `FIREBASE_SERVICE_ACCOUNT`, `FIREBASE_WEB_CONFIG` y `FIREBASE_VAPID_KEY` para push web. El navegador debe abrir el sitio por HTTPS (localhost sirve para desarrollo); si su permiso está concedido, la web registra el token automáticamente. No hay un control de activación dentro de la aplicación. La configuración web y la VAPID key son públicas; el JSON de service account es privado. No se necesitan variables `VITE_*`: el frontend consulta `/api/push/config` al registrar el token.

1. Entra en dos cuentas y confirma que el número de usuarios conectados cuente personas/cuentas, no sockets abiertos.
2. Envía mensajes por General, Clash, Anuncios, Pagos, asistente y chat privado; comprueba los puntos del menú, los puntos por cada pestaña de chat, el desplazamiento horizontal de pestañas en móvil y que Registro no genere avisos.
3. Con una cuenta sin sesión web activa, recibe una búsqueda push; cancélala, emparéjala y deja vencer una búsqueda para comprobar que el aviso desaparezca en cada caso.
4. Comprueba tarjetas por resultado de partida, corte/ganador de ranking, resultado/cancelación de sorteo y reinicio de encuesta; el contador las descarta a los cinco segundos, X las descarta antes y pulsar abre la sección y marca leído. Los mensajes públicos de chat no crean tarjetas.
5. Revisa respuesta de soporte y aprobación/rechazo de recarga y retiro en línea y con el navegador cerrado. Al volver al sitio, las alertas del sistema deben limpiarse.
6. En Rankings, comprueba la flecha y cantidad de puestos, el puesto propio fuera del top 50 y el historial después de un corte real completado.

Estos recorridos dependen del permiso del navegador, FCM y actividad con cuentas; no los cubren las pruebas automáticas de la imagen.

## Pruebas automatizadas y arranque en Render

### Qué se ejecuta y cuándo

| Etapa | Prueba | Si falla |
|---|---|---|
| Construcción Docker | `npm run build`, contratos automáticos del frontend y `mvn clean verify`: JUnit ejecuta validaciones de configuración, JWT, SQL parametrizado, chat, rate limiting, URLs y montos. | La imagen no se construye y Render conserva el deploy anterior. |
| Inicio de cada instancia | `scripts/run-deploy-tests.sh` ejecuta `RenderDeploymentDatabaseCheck` y `RenderAcceptanceCheck` con JUnit antes del backend. | El proceso termina con error y el servidor no abre el puerto. |
| Inicio del backend en Render | `Main` comprueba las variables obligatorias cuando `RENDER=true`. | El proceso termina antes de crear pools, conectar a la BD o aceptar tráfico. |

Las pruebas de configuración construyen `AppConfig` con mapas de valores temporales. No cambian las variables del proceso. Las pruebas de aceptación usan credenciales ficticias y no llaman a Clash Royale, Brevo, Firebase, Discord ni proveedores de IA. La suite que se conecta a PostgreSQL usa solo `TEST_DATABASE_URL`.

El runner usa el detalle `verbose` de JUnit: si falla una prueba, los logs de Render muestran el identificador/nombre del test y la excepción con su mensaje y traza. Al final aparece `[deploy-tests] ERROR` y el código de salida; el proceso conserva el fallo para impedir que arranque el backend. Si pasa todo, aparece `[deploy-tests] Todas las pruebas de arranque pasaron.`

La guía A–Q sigue siendo el inventario completo de aceptación. La tabla siguiente marca qué comprobaciones ya están automatizadas, con sus límites. “Parcial” significa que se cubre la lógica del servicio o un contrato de código, pero todavía falta validar la ruta HTTP, el navegador, el socket o el servicio externo indicado en el caso.

### Cobertura automatizada de A–Q

| Casos | Estado | Alcance de la automatización |
|---|---|---|
| A1–A14, A16–A17 | Docker runtime | JUnit prueba rutas HTTP de registro, login, cookies, sesión deslizante, JWT manipulado, sesiones simultáneas, logout/revocación, respuestas de recuperación genéricas, reset de un uso, cooldown y los 2 correos de alta (bienvenida simple al usuario y token + nametag inmediato al admin sin email/teléfono del jugador, con 0 correos en duplicados); verifica además colisiones de username/tag en PostgreSQL. Clash se simula. La entrega real por Brevo sigue manual. |
| A15 | Manual / parcial | El alta normal confirma el flujo del tag con un proveedor Clash falso. La respuesta de Supercell y la API key real requieren una prueba manual o sandbox externo. |
| B1–B2, B4–B10 | Docker runtime | Solicitud `breb_nequi`, rechazo de métodos retirados (`wompi`, `manual_nequi`), rangos enteros COP, titular obligatorio, aprobación manual atómica de respaldo sin doble crédito, retiro Nequi, rechazo por saldo y ledger con DB real. |
| B3, B6 | Docker runtime | Conciliación Bre-B 1:1 con ventana antes/después, prevención de doble acreditación ante reintentos/coincidencias y alerta idempotente tras vencer `BREB_VENTANA_DESPUES_MINUTOS`. La lectura IMAP en vivo del buzón Gmail sigue manual/entorno real. |
| C8–C9, C14, C16, C18–C19 | Parcial, build + Docker runtime | Inicio de partida contra PostgreSQL, rollback por saldo insuficiente y dos confirmaciones concurrentes sin doble cobro; `TemporizadorSalaServiceTest` y `RenderAcceptanceCheck` validan gracia de 30s, exención única por Discord (segunda desconexión sí cuenta) y temporizador opcional individual de 2:30 con reinicio independiente por jugador y persistencia `V21`. Emparejamiento en vivo por socket y resultado de Clash siguen manuales. |
| D1–D2, D5, D7, M6 | Parcial, build | Sanitización de HTML, mensajes privados, canales no permitidos, SVG y rutas multimedia. Emisión/persistencia por socket y permisos de sala siguen manuales. |
| E1–E2, E4 | Docker runtime | Crea un corte con pozo y victorias sintéticos, verifica snapshot, reset de contador/pozo, distribución a jugador/admin, ledger, historial e idempotencia. Invoca la misma operación del servicio, sin esperar al cron. |
| E3 | Parcial, Docker runtime | Repetir un corte persistido no duplica pagos. No mata el proceso en mitad de una transacción ni simula una indisponibilidad de PostgreSQL. |
| F1–F4, F6 | Docker runtime | Crear sorteo, participación, vencimiento, envío de correo al ganador al completarse y reembolso de tickets al eliminar con PostgreSQL real. La entrega real por Brevo sigue manual. |
| G1–G4 | Parcial, Docker runtime | Alta, cuotas abiertas y diarias, privacidad, rol admin y respuesta. El envío de correo/push queda fuera. |
| H1–H4 | Docker runtime | JUnit confirma desactivación sin clave, ejecuta el servicio con un proveedor IA falso y valida respuesta, límite por minuto y límite diario en PostgreSQL. La conexión y calidad de respuesta de Gemini/OpenAI se siguen verificando manualmente. |
| I1, I6 | Docker runtime | Sin credenciales Discord, la ruta autenticada informa que voz está desactivada y `/api/voz/mi-canal` rechaza solicitudes sin sesión. |
| I2–I5 | Manual | OAuth, permisos y creación/borrado de canales requieren Discord configurado y llamadas externas. |
| J1–J6 | Parcial, Docker runtime | Rutas HTTP comprueban 401 sin sesión y 403 con sesión de usuario; PostgreSQL valida rol real, aprobación de retiro sin doble descuento, liquidación idempotente de disputa y aislamiento completo de la Zona de Pruebas (`tipo_suscripcion = 'prueba'` exclusivo de `/admin`, selector de zona del admin y borrado manual sin afectar producción). La IP del proxy real sigue manual. |
| K1–K4, K6 | Docker runtime | Comprueba que el panel está deshabilitado sin secreto, oculta sesiones/tokens y enmascara contraseñas; cambia una celda sintética, protege saldo/ledger, crea y limpia un backup temporal, y rechaza un dump corrupto antes de activar mantenimiento. Usa solo la base aislada. |
| K5 | Manual | Restaurar un backup válido reemplaza la base completa; requiere una operación dedicada, copia revisada y confirmación administrativa. No se ejecuta en cada arranque. |
| L1–L4 | Parcial, Docker runtime | Autorización del servicio, unicidad, almacenamiento e historial con DB real. Emisión socket y push quedan manuales. |
| M1–M2 | Manual | Requieren probar los hooks globales de `Main` con el servidor completo y un origen HTTP; la prueba Javalin aislada no los duplica. |
| M5 | Docker runtime | `POST /api/transaction/create` recibe un `userId` falso en el body y la suite verifica que la recarga se vincula al usuario de la sesión. |
| M3–M4 | Parcial, build + Docker runtime | Escaneo impide `createStatement` en fuentes productivas y login verifica que no se devuelva `password`; `userData` de socket aún requiere inspección de integración. |
| N1–N3, N5 | Parcial, Docker runtime | JUnit arranca Javalin con el middleware real y límites temporales: valida respuestas 429 en auth/finanzas/general y comprueba que `X-Forwarded-For` no evade el límite con cero saltos confiables. N5 queda cubierto para ese caso; no inspecciona la conexión de Render. |
| N4 | Manual | La IP que Render entrega y el número correcto de saltos confiables solo se confirman desde una instancia detrás de su proxy. |
| O5 | Docker runtime | La reconciliación de un inicio legado verifica el vínculo sin volver a cobrar. O1–O4 necesitan reiniciar el servidor con sockets, colas y timers vivos. |
| P1 | Docker build | `npm run build` se ejecuta en la imagen. |
| P2–P14 | Parcial, Docker build | Pruebas de contrato sobre rutas privadas, Modo Vista Previa de solo lectura desde `/auth` (`vistaPreviaDemo.js`, `useAppStore.js`, `Auth.jsx`, `Lobby.jsx`), persistencia en memoria, credenciales cookie (`llamarApi`), contenido FAQ, media queries, tema, controles/relojes del temporizador 2:30 en `Match.jsx`, gestión de la Zona de Pruebas en `Admin.jsx`/`Lobby.jsx`, sidebar directo sin desplegable de juego único, pestañas de chat desplazables con punto por canal (`Chat.jsx`, `useAppStore.js`) y recuperación/recarga móvil al reconectar socket (`App.jsx`, `index.css`). No reemplazan verificar dispositivos reales. |
| Q1–Q2 | Docker runtime | Se validan las migraciones de la base de prueba y se aplican todas en un esquema vacío aislado. |
| Q3 | Docker runtime | Se verifica que la migración histórica `V12` rechace duplicados previos sin alterarlos (manteniendo compatibilidad de esquema existente). |

Los casos marcados como manuales se dejan así porque incluyen estado visual/gestos, servicios de terceros, red real o restauración destructiva. Ejecutarlos automáticamente en cada deploy podría cargar credenciales productivas, enviar correos o tocar datos externos.

### Base de datos exclusiva de pruebas

Configura `TEST_DATABASE_URL` en el entorno del servicio Render con la URL interna de una segunda base PostgreSQL. **No uses `DATABASE_URL` como valor de esta variable.** El nombre de la base puede ser cualquiera; la validación compara host, puerto y nombre para rechazar si apunta a la misma base que `DATABASE_URL`.

Antes de iniciar el backend, JUnit aplica y valida Flyway en esa base, confirma que haya al menos 17 migraciones exitosas y que exista `public.users`. Luego crea esquemas con nombre aleatorio `tf_qa_*` y `tf_qap_*`, aplica allí las migraciones desde cero y ejecuta 33 pruebas de aceptación con usuarios sintéticos; algunas levantan un servidor HTTP en un puerto temporal y todas las conexiones de negocio apuntan al esquema aislado. Al terminar, cierra servidores y pools y elimina solo los esquemas con UUID generados por esa ejecución, sin tocar los datos persistentes de la Copia Temporal de Pruebas que el administrador mantenga en `public` de `TEST_DATABASE_URL`. Las operaciones nunca apuntan a `DATABASE_URL`. Flyway tiene `cleanDisabled=true`.

`TEST_DATABASE_URL` debe estar disponible como variable de entorno en tiempo de ejecución de Render. Si falta, la conexión falla, apunta a la misma base que `DATABASE_URL` o Flyway detecta un error, el backend no inicia. Mantén `DATABASE_URL` conectada a la base normal de la aplicación.

Render proporciona `RENDER=true`; no hace falta crear esa variable. En previews de pull request (`IS_PULL_REQUEST=true`) no se exige el conjunto de secretos de producción. Para iniciar en una instancia de producción deben existir `DATABASE_URL`, `JWT_SECRET` de al menos 32 caracteres y `CLASH_ROYALE_API_TOKEN` (las variables de Wompi ya no son necesarias y pueden eliminarse de Render). El error enumera nombres de variables, nunca sus valores.

En Settings de Render, deja Docker Command vacío para que se use el `CMD` del Dockerfile. Un comando personalizado podría saltarse la prueba previa al arranque. La prueba corre en cada inicio de instancia (deploy, reinicio o escalado).

### Ejecutar pruebas localmente

- Windows: `mvnw.cmd clean verify`
- Linux/macOS: `./mvnw clean verify`
- Agente local (Correo IMAP + WhatsApp Web): `node --test scripts/agente-local/agente.test.mjs`
- En Render: Docker ejecuta build, los contratos del frontend y `mvn clean verify`; el runner de JUnit revisa PostgreSQL y ejecuta la suite sobre el esquema aislado antes de iniciar cada instancia.

La suite de servicio de PostgreSQL no se ejecuta durante la compilación Docker; corre en runtime para usar `TEST_DATABASE_URL`. No configures esa variable con la URL de producción. `npm run test:acceptance` en `frontend/` ejecuta los contratos frontend sin navegador; `mvnw.cmd clean verify` ejecuta las pruebas JUnit locales sin conectarse a PostgreSQL.

## Parte 2: Pruebas Manuales

Los casos A–Q a continuación contienen los recorridos de aceptación completos; la cobertura automatizada parcial está especificada en la matriz anterior. Ejecuta los pasos que faltan con sandbox/usuarios de prueba para pagos, recuperación de correo, restore y servicios externos.

### 🔐 A — Autenticación y Sesiones

| # | Prueba | Resultado esperado |
|---|--------|-------------------|
| A1 | Registrar cuenta nueva con username, email, password, playerTag y telefono | Respuesta genérica "Solicitud recibida...". No inicia sesión automáticamente. |
| A2 | Registrar con username/email que ya existe | **Misma** respuesta genérica (no revela que ya existe). |
| A3 | Login con credenciales válidas | 200 + cookie `session` httpOnly + datos del usuario. Verificar que NO hay cookie `userId`. |
| A4 | Login con email inexistente o password incorrecto | Mismo error genérico en ambos casos (no revela cuál falló). |
| A5 | `GET /api/session` con cookie válida | 200 + datos del usuario. La cookie se renueva (sesión deslizante). |
| A6 | `GET /api/session` sin cookie o con JWT expirado/manipulado | 401 + cookie borrada. |
| A7 | `POST /api/logout` | Cookie borrada. Verificar que la sesión queda revocada en `user_sessions`. |
| A8 | Después de logout, usar el JWT anterior para otro request | Debe rechazarse (JWT revocado en BD). |
| A9 | Login en dos navegadores distintos | Ambas sesiones activas (JTI distintos). Logout en uno NO cierra la otra. |
| A10 | Solicitar recuperación de contraseña (`POST /api/password/forgot`) con email válido | Respuesta genérica. Verificar que llega correo con enlace (requiere Brevo configurado). |
| A11 | Solicitar con email inexistente | **Misma** respuesta genérica. |
| A12 | Usar enlace de recuperación (`POST /api/password/reset`) | Contraseña cambiada. Todas las sesiones del usuario revocadas. Token consumido (un solo uso). |
| A13 | Usar el mismo enlace otra vez | Rechazado ("Token inválido o expirado"). |
| A14 | Solicitar recuperación dos veces rápido | Segunda solicitud rechazada por cooldown. |
| A15 | Registro con Player Tag + API token del juego | Tag verificado contra API de Supercell. Sin API key válida → fallo cerrado. |
| A16 | Registro con Player Tag ya vinculado a otra cuenta | Respuesta genérica (no revela que está en uso). |
| A17 | Correos al registrar cuenta nueva *(lógica automatizada en `CuentaRegistradaYSorteoCorreoTest` y `RenderAcceptanceCheck`; entrega Brevo manual)* | El usuario recibe únicamente que su cuenta fue creada (sin token ni tag); el admin recibe de inmediato el token de API descifrado y el nametag `#TAG (NombreClash)` sin email ni teléfono del jugador. |

### 💰 B — Finanzas, Recargas por Llave Bre-B y Retiros

| # | Prueba | Resultado esperado |
|---|--------|-------------------|
| B1 | Solicitar recarga por Llave Bre-B (`breb_nequi`) con monto válido ($1000-$5000000) y nombre/apellido | Transacción `pendiente` en BD con método `breb_nequi`; en UI se indica usar únicamente `Bre-B / Llaves` y se advierte no enviar por Nequi normal. |
| B2 | Solicitar con monto inválido, sin nombre/apellido válido o enviando métodos retirados (`wompi`, `manual_nequi`) | Rechazado con HTTP 400 y mensaje descriptivo. |
| B3 | Recibir transferencia por Bre-B / Nequi dentro de la ventana antes/después | `RecargaBrebAutoService` concilia 1:1, acredita saldo, vincula `external_id = 'breb:...'` e inserta en `wallet_ledger`. |
| B4 | Llega correo con spoofing sin DKIM/SPF o falla la BD antes de persistir el correo | Correo sin DKIM/SPF es descartado; si falla BD al insertar en `breb_email_notifications`, el UID **no** queda cacheado en memoria y se reintenta en el siguiente ciclo. |
| B5 | Vence `BREB_VENTANA_DESPUES_MINUTOS` sin acreditar la recarga | Llega 1 correo único de alerta al admin (`ventana-vencida:tx=...`) con enlace a `/admin` y aviso si ya existe otro depósito completado reciente del mismo monto. |
| B6 | Aprobación manual de respaldo en `/admin` sobre recarga Bre-B | Acredita una sola vez (`Depósito aprobado por admin #<id>`); un segundo intento o sondeo posterior no duplica saldo ni `wallet_ledger`. |
| B7 | Solicitar retiro con saldo suficiente | Transacción pendiente, saldo descontado, fila en `wallet_ledger`. |
| B8 | Solicitar retiro con saldo insuficiente | Rechazado. |
| B9 | Solicitar retiro con monto fuera de rango | Rechazado. |
| B10 | Verificar `wallet_ledger` después de cada operación | `saldo_anterior` + `monto` = `saldo_posterior` para depósitos/premios. Cadena continua por usuario. |

### ⚔️ C — Partidas y Matchmaking

| # | Prueba | Resultado esperado |
|---|--------|-------------------|
| C1 | Buscar partida con sesión y estado `normal` | Estado → `buscando_partida`, fila en `match_queue`. |
| C2 | Buscar partida sin sesión o con `estado ≠ normal` | Rechazado. |
| C3 | Que dos jugadores se emparejen | Ambos reciben `partida_encontrada` con datos del rival (solo campos de `CAMPOS_RIVAL`, sin email/teléfono/saldo). Fila en `active_matches`. |
| C4 | Timeout de búsqueda (10 min default) | `busqueda_timeout` emitido, fila eliminada de `match_queue`, estado → `normal`. |
| C5 | Cancelar búsqueda manualmente | Fila eliminada, estado → `normal`. |
| C6 | Negociación: ambos votan mismo monto y modo | Modal de confirmación emitido a ambos. |
| C7 | Negociación: votan montos distintos | Error "Montos distintos". |
| C8 | Ambos confirman partida | Saldo descontado a ambos, `matches` creado con `estado='en_curso'`, polling de API inicia. |
| C9 | Confirmar con saldo insuficiente | Error, no se cobra, sala se preserva. |
| C10 | Confirmar partida + resultado encontrado en API de Clash | Ganador recibe premio, estadísticas actualizadas, comisiones distribuidas en `admin_wallet`, `matches.estado='finalizada'`. |
| C11 | Polling agota intentos sin resultado | `matches.estado='disputa'` (verificar que incluye `AND estado = 'en_curso'` — **Bug 4 fix**). |
| C12 | Cancelar partida en negociación | `salidas_chat` +1, sala limpiada, ambos liberados. |
| C13 | Cancelar partida ya iniciada | Rechazado ("La partida ya inició"). |
| C14 | Desconexión en negociación *(lógica automatizada en `TemporizadorSalaServiceTest`)* | Espera 30s de gracia; si sigue desconectado inicia el conteo de 90s y limpia votos. Reconectar antes de 30s cancela en silencio; agotar los 90s cancela la sala con `salidas_desconexion`. |
| C15 | Desconexión durante partida activa | Sin timer (espera indefinida). La API resuelve sin importar la conexión. |
| C16 | Doble confirmación simultánea (race condition) | Solo se cobra una vez (`synchronized(match)` + `FOR UPDATE` + `WHERE estado`) — **Bug 2 fix**. |
| C17 | `negociacion_live` después de que ambos votaron | Bloqueado si ya hay 2 votos — **Bug 3 fix**. |
| C18 | Exención única de desconexión al entrar a Discord desde sala privada *(lógica automatizada en `TemporizadorSalaServiceTest` y `RenderAcceptanceCheck`)* | Al abrir voz/bot de Discord en sala privada, esa primera desconexión no cuenta tiempo; si se desconecta una segunda vez en la misma sala sí aplica 30s de gracia + 90s de desconexión. |
| C19 | Temporizador opcional individual de 2:30 en negociación *(lógica automatizada en `TemporizadorSalaServiceTest` y `RenderAcceptanceCheck`)* | Cualquiera de los dos puede activarlo en cualquier momento; enviar mensaje privado, cambiar modo/monto o presionar Comenzar/confirmar reinicia solo el propio reloj a 2:30 sin aumentar el del rival; llegar a 0 cancela la sala (`salidas_chat` +1). |
| C20 | Matchmaking justo: oleadas progresivas, visibilidad previa y tiempos de aceptación *(lógica automatizada en `MatchmakingPuntajeTest`, `MatchmakingServiceTest`, `RenderAcceptanceCheck` y contrato P12)* | Jugadores de igual o menor puntaje reciben aviso inmediato (Web/App/PC); los mejores (grupos 1..5) ven la búsqueda en lista con su cuenta regresiva (`segundosParaHabilitar`) y reciben la notificación escalonadamente dejando al grupo más alto 2 min antes de expirar (`480s`). Cada notificación incluye cuánto tiempo falta para aceptar; el nivel junto al título de Buscar partida abre opcionalmente el detalle de variables al oprimirlo. |
| C21 | Emparejamiento automático y confirmación ante rival superior *(lógica automatizada en `MatchmakingServiceTest`, `RenderAcceptanceCheck` y contrato P12)* | Si un jugador superior y uno inferior buscan partida al mismo tiempo, al habilitarse la oleada se emparejan preguntando primero al de menor nivel (*"¿Quieres jugar contra él? Te quedan X para aceptar"*); el jugador superior no recibe notificación hasta que el menor acepte. Al aceptar, se crea sala atómica y se notifica al mayor con el tiempo límite de respuesta; rechazar deja silenciosamente al superior en cola. |

### 💬 D — Chat

| # | Prueba | Resultado esperado |
|---|--------|-------------------|
| D1 | Enviar mensaje en canal `general` | Sanitizado (sin HTML), guardado en `messages`, emitido a todos. |
| D2 | Enviar `<script>alert(1)</script>` | Etiquetas eliminadas, texto plano guardado. |
| D3 | Enviar mensaje en `anuncios` como usuario normal | Rechazado (solo admins, verificado en BD). |
| D4 | Enviar mensaje en `anuncios` como admin | Aceptado. Imagen/video permitidos con validación. |
| D5 | Enviar mensaje privado en sala de partida | Sanitizado, guardado, emitido solo a la sala. |
| D6 | Enviar mensaje privado a sala ajena | Rechazado con log de warning. |
| D7 | Enviar imagen con data URI SVG | Rechazado (solo png/jpeg/gif/webp). |
| D8 | Verificar `clash_logs` con una cuenta normal | Recibe el historial y los eventos públicos de búsqueda/cancelación; el canal sigue siendo de solo lectura. |
| D9 | Rate limiting de chat (por socket) | Mensajes excesivos silenciosamente descartados. |

### 🏆 E — Leaderboard

| # | Prueba | Resultado esperado |
|---|--------|-------------------|
| E1 | Ganar partidas y verificar que `victorias_dia/semana/mes/ano` suben | Contadores actualizados en la misma transacción de liquidación. |
| E2 | Corte de leaderboard (ejecutar manualmente o esperar el cron) | Pozo leído y reseteado en la misma transacción. Pagos persistidos en `leaderboard_cut_payments`. |
| E3 | Reiniciar el servidor a mitad de un corte | Los pagos `pendiente` se reintentan automáticamente cada minuto. |
| E4 | Verificar que el sobrante se reparte mitad jugadores / mitad admins | Calcular manualmente y comparar con BD. |

### 🎰 F — Sorteos

| # | Prueba | Resultado esperado |
|---|--------|-------------------|
| F1 | Admin crea sorteo con nombre y precio válidos | Se crea si alcanza el pozo y el premio queda reservado de inmediato. |
| F2 | Usuario participa con tickets suficientes | Participación registrada bajo bloqueo transaccional. |
| F3 | Participar después de `fecha_limite` | Rechazado. |
| F4 | Cancelar sorteo con participantes | Se devuelven tickets y el premio completo al pozo en la misma transacción. |
| F5 | Admin gana un sorteo | La mitad del premio vuelve al pozo y la otra mitad se registra como ganancia admin. |
| F6 | Usuario gana un sorteo *(lógica automatizada en `CuentaRegistradaYSorteoCorreoTest` y `RenderAcceptanceCheck`; entrega Brevo manual)* | Además del aviso en la plataforma y al admin, el ganador recibe correo electrónico de felicitación con el nombre y monto del sorteo. |

### 🎫 G — Soporte (tickets)

| # | Prueba | Resultado esperado |
|---|--------|-------------------|
| G1 | Crear ticket de soporte con sesión | Ticket creado, correo enviado al admin (si Brevo configurado). |
| G2 | Exceder `SOPORTE_MAX_ABIERTOS` | Rechazado. |
| G3 | Exceder `SOPORTE_MAX_TICKETS_DIA` | Rechazado. |
| G4 | Admin responde ticket | Respuesta guardada, usuario notificado. |

### 🤖 H — Chatbot IA

| # | Prueba | Resultado esperado |
|---|--------|-------------------|
| H1 | Sin `CHATBOT_API_KEY` configurada | Chatbot desactivado, respuesta informativa. |
| H2 | Con API key, enviar mensaje | Respuesta del modelo IA con contexto de la plataforma. |
| H3 | Exceder `CHATBOT_MAX_MENSAJES_POR_MIN` | Rate limited. |
| H4 | Exceder `CHATBOT_MAX_MENSAJES_DIA` | Bloqueado hasta el día siguiente. |

### 🎤 I — Discord (chat de voz)

| # | Prueba | Resultado esperado |
|---|--------|-------------------|
| I1 | Sin variables `DISCORD_*` | `GET /api/voz/estado` → `{disponible:false}`. No se muestra nada en el frontend. |
| I2 | Vincular cuenta Discord (OAuth2) | Redirige a Discord, vuelve con `?discord=ok`, registro en `discord_links`. |
| I3 | Vincular la misma cuenta Discord desde otro usuario | Rechazado ("ya está vinculada"). |
| I4 | Sala privada / partida con ambos vinculados | Canal `sala-<sufijo>` creado en Discord desde la sala privada, reutilizado al comenzar la partida y privado para solo los 2 jugadores. |
| I5 | Sala cancelada, partida termina o se resuelve disputa | Canal de voz borrado automáticamente. Verificar `voice_channels.estado = 'cerrado'`. |
| I6 | `GET /api/voz/mi-canal` sin sesión | 401. |

### 🔧 J — Panel Admin

| # | Prueba | Resultado esperado |
|---|--------|-------------------|
| J1 | Acceder a `/api/admin/*` sin sesión | 401. |
| J2 | Acceder a `/api/admin/*` como usuario normal | 403 (verificado en BD, no en JWT claim). |
| J3 | Aprobar retiro desde panel admin | Saldo no cambia (ya descontado), transacción → `completado`. |
| J4 | Resolver disputa: asignar ganador | Liquidación atómica, comisiones distribuidas, estadísticas actualizadas. |
| J5 | Resolver disputa de partida ya finalizada | Rechazado (idempotencia `WHERE estado = 'disputa'`). |
| J6 | `GET /api/admin/check-ip` | Muestra IP efectiva del rate limit, configuración de hops y XFF recibido. |
| J7 | Revisar pestaña `Finanzas` en `/admin` *(backend/HTTP automatizado en `AdminServiceTest` y `RenderAcceptanceCheck`)* | Muestra la zona combinada `Ganancia por Partidas (55% = 25% Base + 30% Inactivas) + Sobrantes de Rankings = Total Combinado Admin` sin alterar cada apartado individual en `admin_wallet`; en `Desglose de Comisiones`, `Histórico` mantiene el acumulado y `Actual` descuenta cortes/pagos en `Leaderboard` (`leaderboard_pools`) y reservas en `Sorteos` (`raffle_pool`), dejando en `$0` `Misiones`, `Logros`, `Devolución` y `Referidos`. En cada usuario muestra el aporte dividido entre 2 de las 7 categorías (`ganancia`, `sorteos`, `misiones`, `logros`, `leaderboard`, `devolucion`, `referidos`). |

### 🗄️ K — Panel de Base de Datos (`/admin-db`)

| # | Prueba | Resultado esperado |
|---|--------|-------------------|
| K1 | Acceder sin `DB_ADMIN_SECRET` configurado | Panel deshabilitado. |
| K2 | Listar tablas | Todas las tablas visibles excepto las protegidas (`user_sessions`, `password_reset_tokens`). |
| K3 | Editar celda de una tabla | Cambio guardado con `PreparedStatement`. |
| K4 | Backup completo | Archivo `pg_dump` descargado. |
| K5 | Restore con frase de confirmación | Tráfico pausado → `pg_restore --single-transaction` → Flyway migrations → tráfico reanudado. Sesiones anteriores revocadas. |
| K6 | Restore con archivo corrupto o sin tablas financieras | Rechazado antes de tocar la BD. |
| K7 | Filtros, búsqueda por palabras parecidas y ordenamiento en `/admin-db` *(lógica automatizada en `DbAdminServiceTest` y `RenderAcceptanceCheck`; UI en `P20`)* | Permite buscar por múltiples palabras, sin tildes o con errores tipográficos (`fuzzy`), filtrar por columna o valores vacíos/con valor, y ordenar tablas y filas alfabéticamente (A→Z / Z→A), numéricamente o por fecha dejando nulos al final. |

### 🧾 L — Evidencias de Pago

| # | Prueba | Resultado esperado |
|---|--------|-------------------|
| L1 | Admin publica evidencia de retiro aprobado | Imagen guardada, emitida por socket a canal `pagos`, push al usuario. |
| L2 | Publicar evidencia del mismo retiro dos veces | Idempotente (`ON CONFLICT DO NOTHING`). |
| L3 | Usuario normal intenta publicar evidencia | Rechazado (middleware admin). |
| L4 | Usuario ve historial de evidencias | Solo lectura, imágenes válidas. |

### 🛡️ M — Seguridad General

| # | Prueba | Resultado esperado |
|---|--------|-------------------|
| M1 | Verificar headers de respuesta HTTP | `Content-Security-Policy`, `Strict-Transport-Security`, `X-Content-Type-Options: nosniff`, `X-Frame-Options`. |
| M2 | Request desde origen no permitido (CORS) | Bloqueado. |
| M3 | `git grep "createStatement" src/main/java` | 0 resultados (todo PreparedStatement). |
| M4 | Verificar que `password` nunca aparece en respuestas JSON al frontend | Revisar `GET /api/session` y datos de socket `userData`. |
| M5 | Enviar userId falso en el body de un endpoint financiero | Ignorado (userId siempre viene del JWT). |
| M6 | Intentar escribir en `clash_logs` como usuario normal | Rechazado por `ChatSanitizer` (no está en `CANALES_PUBLICOS`). |

### ⏱️ N — Rate Limiting

| # | Prueba | Resultado esperado |
|---|--------|-------------------|
| N1 | Más de 60 requests/min a rutas generales | 429 Too Many Requests. |
| N2 | Más de 10 requests/min a rutas financieras | 429. |
| N3 | Más de 10 requests/min a rutas de auth | 429. |
| N4 | Con `RATE_LIMIT_PROXY_HOPS=1` en Render, verificar que la IP es la del cliente real | `GET /api/admin/check-ip` debe mostrar la IP del usuario, no la del proxy. |
| N5 | Con `RATE_LIMIT_PROXY_HOPS=0`, verificar que `X-Forwarded-For` se ignora | Usa IP directa de la conexión TCP. |

### ♻️ O — Recuperación tras Reinicio (A2)

| # | Prueba | Resultado esperado |
|---|--------|-------------------|
| O1 | Reiniciar servidor con partida en negociación | Sala restaurada de `active_matches`. Timer de reconexión programado. |
| O2 | Reiniciar servidor con partida en curso (polling activo) | Sala restaurada. Polling reanudado desde `poll_count` actual. |
| O3 | Reiniciar servidor con búsquedas en cola | Búsquedas restauradas de `match_queue` con segundos restantes. Las expiradas se limpian. |
| O4 | Verificar que estados huérfanos se limpian | `users` con `estado ≠ normal` pero sin fila en `match_queue` ni `active_matches` → reseteados a `normal`. |
| O5 | Partida con cobro previo al reinicio | `reconciliarPartidasTorneoAlReiniciar` busca matches compatibles y vincula. Casos ambiguos → `inicio_revision` (revisión manual). |

### 🌐 P — Frontend React

| # | Prueba | Resultado esperado |
|---|--------|-------------------|
| P1 | `npm run build` en `frontend/` | Build exitoso sin errores. |
| P2 | Navegar a rutas privadas sin sesión (`/chat`, `/match`) y a `/faq` sin sesión | Rutas privadas redirigen a `/auth`; `/faq`, `/terminos` y `/privacidad` abren sin sesión. Solo el tema persiste en `localStorage`. |
| P3 | Login → verificar que `currentUser` NO se guarda en localStorage | Solo en memoria (store). |
| P4 | Verificar que la FAQ tiene las preguntas de: pagos, Discord, sorteos, recuperación | Todas presentes. |
| P5 | Responsive en móvil | Layout adaptable. |
| P6 | Dark mode | Toggle funcional, tema persistido en localStorage. |
| P14 | Modo Vista Previa desde `/auth` | Al entrar sin sesión siempre redirige a `/auth`; al oprimir `👀 Ver vista previa de la página` se recorre el lobby (`/chat`, `/match`, `/sorteos`, `/leaderboard`, `/chatbot`, `/soporte`, `/finance`, `/referidos`, `/faq`) con datos de ejemplo sin conectar sockets ni APIs privadas, mostrando el modal de inicio de sesión ante cualquier acción interactiva y bloqueando `/admin`. |
| P15 | Sistema de referidos en frontend (`/auth?ref=` y `/referidos`) | Entrar por `/auth?ref=CODIGO` abre automáticamente el formulario de registro con el código prellenado y opcional; `/referidos` permite copiar link solo o con mensaje corto editable, configurar comisión compartida (`0%`–`100%`) general o por referido y ver estadísticas/pagos usando `llamarApi` y `DEMO_REFERIDOS` en vista previa. |
| P16 | Notificaciones en vivo e historial de movimientos (`/finance` y `/admin`) | Cada notificación de movimiento y tarjeta de `📋 Movimientos` muestra estado **gris** (`Pendiente` / `En curso`), **verde** (`+$` ingreso) o **rojo** (`-$` salida/rechazo), hora exacta y origen detallado (`Llave Bre-B`, `Retiro Nequi`, `Partida vs rival`, `Referidos`, `Rankings` o `Abonos`), actualizándose en vivo con `movimiento_actualizado`. |
| P17 | Panel del rol moderador y Nequis dinámicos (`/admin` y `/finance`) | Entra con el botón `👑 Admin` (sin mostrar la palabra "Moderador"), ve solo 4 pestañas (`Pagos`, `Movimientos`, `Finanzas`, `Nequi`), puede publicar evidencias en `pagos` de sus usuarios (bloqueado en `anuncios`) y en `/finance` sus referidos ven únicamente los Nequis registrados por ese moderador. |
| P19 | Espera de 5 s y redirección a Clash Royale al aceptar ambos (`/match`) | Al emitirse `juego_iniciado`, muestra durante 5 s el aviso de búsqueda en API y redirige a `https://link.clashroyale.com` (con botón directo, opción para quedarse y vista previa en `Partida en curso`, sin repetir en reconexiones). |
| P22 | Aviso de `📢 Anuncios` (cuentas nuevas y anuncios nuevos) y separadores por día en chats | Al registrar cuenta o publicar en `anuncios`, aparece cuadro emergente (8 s) y punto rojo en Chat y pestaña `📢 Anuncios` (si se cierra o expira el cuadro, el punto rojo sigue hasta entrar a `📢 Anuncios`). Todos los canales de `/chat` (`general`, `anuncios`, `clash`, `clash_logs`, `pagos`) y `/chatbot` muestran separadores por día (`Hoy`, `Ayer`, fecha), sin afectar el chat privado de `/match`. Automatizado en `NotificacionesServiceTest`, `RenderAcceptanceCheck`, `acceptance.test.js` (`P22`) y `visual.test.js`. |

### 🔗 R — Sistema de Referidos (Prioridad 6.5)

| # | Prueba | Resultado esperado |
|---|--------|-------------------|
| R1 | Abrir link `/auth?ref=CODIGO` | Abre automáticamente la pestaña de registro y prellena el campo opcional `Código de referido`. |
| R2 | Registro manual sin código / con código inválido / con código válido | Sin código registra normalmente (`referido_por_id = NULL`); código inexistente devuelve 400; código válido vincula `referido_por_id` y crea fila en `referrals`. |
| R3 | Configurar porcentaje compartido (`0%` a `100%`) y mensaje corto en `/referidos` | Sin mínimos ni máximos adicionales; `GET /api/referidos/validar/{codigo}` refleja el nuevo porcentaje público para nuevos invitados. |
| R4 | Liquidar partida de jugador referido (`REFERIDOS` 10% ÷ 2 por jugador) | Se acredita `(base - floor(base * % / 100))` al referidor y el resto al jugador referido, registrando `wallet_ledger` y `referral_payouts` de forma idempotente. |
| R5 | Liquidar partida de jugador **sin referidor** | La mitad de `REFERIDOS` de ese jugador se acredita automáticamente a cuentas `admin` (`wallet_ledger` + `referral_payouts.monto_admin`), reflejándose en `gananciaAdminReferidos` de `/admin`. |
| R6 | `ReferidosServiceTest` (3 pruebas) y `RenderAcceptanceCheck.sistemaReferidos...` | `ReferidosServiceTest` valida reparto exacto con `BigDecimal` y centavos impares; `RenderAcceptanceCheck` cubre registro, reparto y admin sin referidor contra BD de pruebas. |

### 💸 S — Notificaciones y Movimientos de Dinero (Prioridad 1)

| # | Prueba | Resultado esperado |
|---|--------|-------------------|
| S1 | Crear recarga Bre-B o solicitar retiro | Emite `TRANSACCION_PENDIENTE_CREADA`, muestra notificación **gris** al usuario y al admin, y aparece en `📋 Movimientos` como `Pendiente` con hora y método `Llave Bre-B` o `Retiro Nequi`. |
| S2 | Acreditación Bre-B automática o aprobación manual de respaldo / retiro desde `/admin` | Se elimina la notificación gris pendiente, llega notificación **verde** (recarga) o **roja** (retiro enviado), se emite `movimiento_actualizado` y el historial se actualiza automáticamente. |
| S3 | Rechazar recarga o retiro desde `/admin` | Recarga rechazada pasa a **rojo** (`Rechazada`); retiro rechazado pasa a **verde** (`Rechazado · Devuelto`) indicando la devolución al saldo disponible. |
| S4 | Iniciar y finalizar partida | Al iniciar aparece en **gris** (`En curso`, con `@rival` para jugador y `@j1 vs @j2` para admin); al terminar pasa a **verde** para ganador y admin (utilidad efectiva 55%: `GANANCIA` 25% base + 30% divisiones inactivas `misiones`, `logros`, `devolucion`) o **rojo** para perdedor. |
| S5 | Liquidar partida con referido y sin referidor | En `📋 Movimientos` del usuario aparece el ingreso en **verde** indicando `Comisión de referido por @invitado` o `Devolución de referido (@referidor)`; en `/admin` aparece además el ingreso sin referidor acreditado al admin. |
| S6 | `MovimientosFinanzasAdminTest` (3 pruebas) | Verifica `FinanzasService.obtenerMovimientos` (14 escenarios sin duplicados), `AdminService.obtenerMovimientosAdmin` (8 fuentes y métricas) y `NotificacionesListener` (gris→verde/rojo, limpieza de pendientes, referidos y `movimiento_actualizado`). |

### 🛂 T — Rol Moderador (Billetera Independiente y Nequis Múltiples · V27)

| # | Prueba | Resultado esperado |
|---|--------|-------------------|
| T1 | Activar `tipo_suscripcion = 'moderador'` en BD y abrir sesión | En el sidebar aparece `👑 Admin` (sin texto "Moderador"); al abrir `/admin` solo carga `Pagos`, `Movimientos`, `Finanzas` y `Nequi`. |
| T2 | Intentar acceder como moderador a disputas, Clash, zona de pruebas, soporte o chatbot | `AdminMiddleware` / `AdminService` devuelven `403 Forbidden`. |
| T3 | Registrar jugadores con `?ref=` de Mod A, Mod B y sin referido | `Mod A` solo ve/aprueba recargas, retiros y evidencias de sus jugadores (`Mod B` y `admin` reciben `403` sobre usuarios de `Mod A`). |
| T4 | Liquidar partida entre jugador de `Mod A` y jugador sin moderador | La mitad de `GANANCIA` (25%) del jugador de `Mod A` y su comisión `REFERIDOS` (10%, descontando cashback) van a `moderator_wallet` de `Mod A` sin alterar `users.saldo` ni mezclarse con `/finance`; el admin recibe su mitad base más inactivas y sobrantes. |
| T5 | Configurar múltiples Nequis en `/admin` (`📱 Nequi`) | Los usuarios de `Mod A` ven esos Nequis en `GET /api/finance/nequi-info` / `/finance`; usuarios sin moderador ven `3126655995` (`Llave Bre-B`). |
| T6 | Pasar cuenta `moderador` a Zona de Pruebas desde `/admin` (como Admin) | El Admin puede alternar cuentas `moderador` entre `normal` (`free`) y `prueba` conservando `tipo_suscripcion = 'moderador'`; al iniciar sesión entra a `TEST_DATABASE_URL` como un usuario en pruebas y mantiene bloqueado el selector propio de zona (`403`). |

### 📋 Q — Flyway Migrations

| # | Prueba | Resultado esperado |
|---|--------|-------------------|
| Q1 | Verificar `SELECT version, success FROM flyway_schema_history ORDER BY installed_rank` | V1 a V30, todas con `success = true`. |
| Q2 | Arrancar con BD vacía | Flyway aplica las migraciones actuales (V1–V30) automáticamente. |
| Q3 | V17 con duplicados existentes | Migración aborta con mensaje explicativo (no borra datos). |
| Q4 | Revisar objetos de V29–V30 después de migrar | Existe `transactions.creado_en_tz` y las tablas `breb_email_notifications`, `breb_coincidence_alerts`, `admin_profit_withdrawals` y `admin_distribution_reports`. |

### 🤖 U — Agente Local de Correo (IMAP/Bre-B) y WhatsApp Web (`scripts/agente-local/`)

| # | Prueba | Resultado esperado |
|---|--------|-------------------|
| U1 | Suite unitaria `node --test scripts/agente-local/agente.test.mjs` *(automatizada)* | Valida lectura de `.env` sin exponer secretos, parseo MIME, rechazo de spoofing sin DKIM/SPF y transferencias salientes, montos COP enteros, pre-filtro anti-bucle y de stickers, reconstrucción de contexto por hilo citado vs. desde cero, menciones (`@todos` / `@{Nombre}`), simulador móvil Roboto (`estimarRenderMovilWhatsapp` `<= 85%` de pantalla móvil) y detector anti-emoji huérfano (`detectarLineasConEmojiHuerfano`), paridad visual `@all → @todos` en Chromium, sanitización móvil (`<= 700` chars, `*negrita*`, F5), las 9 plantillas base compactas de `reglas-mensajes.md`, panel local (`127.0.0.1`) y cola atómica con Antigravity. |
| U2 | `node scripts/agente-local/agente.mjs estado`, `historial` y `previsualizar` *(automatizada)* | Imprime configuración segura (contraseña oculta y correo enmascarado), rutas fuera del repositorio, bitácora de control y simulación exacta de líneas y porcentaje de pantalla móvil por mensaje. |
| U3 | Configurar `scripts/agente-local/.env` con correo IMAP y ejecutar `node scripts/agente-local/agente.mjs probar-correo` *(manual, proveedor real)* | Lee correos bancarios recientes sin marcarlos como leídos y lista únicamente transferencias entrantes verificadas. |
| U4 | Configurar `WHATSAPP_GRUPO_OBJETIVO`, ejecutar `node scripts/agente-local/agente.mjs iniciar --solo-whatsapp` y probar `panel` / `pendientes` / `previsualizar` / `responder` / `anunciar` *(manual, navegador y sesión QR)* | Abre el grupo en vista móvil calibrada (fuente Roboto Android, burbuja `228px`, `@all → @todos` visual y auto-escala vertical sin cortar pie ni scroll), detecta mensajes nuevos e ingresos sin dispararse por mensajes propios ni al subir el scroll, permite supervisar en vivo desde `panel` (`127.0.0.1:4321`) y teclea carácter por carácter respetando saltos `Shift+Enter`. |

### 💰 V — Recargas Bre-B, retiro de ganancias Admin y correos de distribución (V29–V30)

| # | Prueba | Resultado esperado |
|---|--------|-------------------|
| V1 | Migrar una BD de pruebas vacía y revisar `flyway_schema_history` *(automatizada con `clean verify`)* | V29 y V30 terminan con `success = true`; quedan creadas las tablas y columnas de V29–V30. |
| V2 | Configurar IMAP en Render y crear una recarga con monto exacto y nombre/apellido del pagador; enviar la transferencia dentro de la ventana | La recarga se acredita una sola vez y se registra el correo asociado a su transacción. Repetir el sondeo no duplica el saldo. |
| V3 | Probar llegada del correo antes de crear la solicitud, un nombre sin coincidencia, un monto distinto, un correo fuera de ventana y dos candidatos posibles | La solicitud solo se acredita con una coincidencia única válida; el resto sigue pendiente para revisión manual. |
| V4 | En `/admin`, retirar parte y luego el total del saldo de ganancia disponible | Rechaza un monto mayor al disponible, reduce el saldo disponible al completar el retiro y agrega el registro al historial sin borrar partidas ni movimientos anteriores. |
| V5 | Pulsar el envío manual del correo y comprobar los cierres diario/semanal/mensual | El correo muestra la distribución actual y los periodos cerrados usan hora Colombia; reintentar el chequeo no repite el mismo reporte. Requiere Brevo configurado. |
| V6 | Cambiar a Zona de Pruebas, crear una solicitud Bre-B y usar `🧪 Simular correo Bre-B` en `/admin` | La misma conciliación acredita solo el saldo de `TEST_DATABASE_URL`; no lee IMAP, no envía correos externos ni mueve dinero real. La distribución muestra una vista previa construida con saldos de prueba sin enviar correo real. |
| V7 | Crear 2 solicitudes coincidentes para un mismo pago (o recibir 2 correos bancarios para 1 solicitud) y aprobar manualmente la primera en `/admin` *(automatizada en `RecargaBrebYDistribucionTest` y `RenderAcceptanceCheck`)* | No se acredita ninguna automáticamente; llega 1 correo de alerta único al admin (sin spam cada 15 s). Al aprobar manualmente la primera, el correo bancario queda consumido y el ciclo automático posterior **no** acredita la segunda solicitud. |
| V8 | Dejar una solicitud Bre-B pendiente sin correo tras vencer `BREB_VENTANA_DESPUES_MINUTOS` (incluyendo escenario con depósito previo reciente del mismo monto) y simular fallo SQL al guardar el correo IMAP *(automatizada en `RecargaBrebYDistribucionTest` y `RenderAcceptanceCheck`)* | El scheduler envía exactamente 1 alerta idempotente al admin (`ventana-vencida:tx=<id>`) con enlace a `/admin` y aviso de depósito previo compatible si aplica; ante fallo de BD, el UID IMAP no se cachea hasta persistirse correctamente. |
