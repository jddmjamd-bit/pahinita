package com.torneosflash.servicio;

import com.torneosflash.config.AppConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Cliente IMAP sobre TLS estricto (puerto 993) en Java 17 puro, sin dependencias externas.
 * Lee el buzón en modo solo lectura ({@code EXAMINE} + {@code BODY.PEEK[]}) para no alterar el estado
 * de los correos personales del administrador, verifica remitente + cabeceras {@code DKIM/SPF} y extrae
 * transferencias entrantes de Nequi / Bre-B / Bancolombia.
 */
public class ImapBrebCliente implements ProveedorCorreosBreb {
    private static final Logger logger = LoggerFactory.getLogger(ImapBrebCliente.class);

    private static final int CONEXION_TIMEOUT_MS = 10_000;
    private static final int LECTURA_TIMEOUT_MS = 15_000;
    private static final int MAX_LITERAL_BYTES = 2 * 1024 * 1024;
    private static final int MAX_CORREOS_POR_CICLO = 25;
    private static final int MAX_UIDS_MEMORIA = 2_000;
    private static final String[] MESES_IMAP = {
            "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"
    };

    private static final Pattern PATRON_LITERAL_IMAP = Pattern.compile("\\{(\\d+)}$");
    private static final Pattern PATRON_UIDVALIDITY = Pattern.compile("UIDVALIDITY\\s+(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern PATRON_RFC2047 = Pattern.compile("=\\?([^?]+)\\?([BQbq])\\?([^?]*)\\?=");
    private static final Pattern PATRON_EMAIL_ANGULOS = Pattern.compile("<([^<>\\s]+@[^<>\\s]+)>");
    private static final Pattern PATRON_EMAIL_SUELTO = Pattern.compile("([A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,})");
    private static final Pattern PATRON_DKIM_PASS = Pattern.compile("\\bdkim=pass\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern PATRON_SPF_PASS = Pattern.compile("\\bspf=pass\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern PATRON_DKIM_FAIL = Pattern.compile("\\bdkim=(fail|permerror|temperror)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern PATRON_SALIDA = Pattern.compile(
            "\\b(enviaste|transferiste|realizaste una transferencia|pago exitoso realizado|retiraste|retiro exitoso|compra aprobada|pagaste|debitamos)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PATRON_ENTRADA = Pattern.compile(
            "\\b(recibiste|te transfiri(?:eron|[oó])|transferencia recibida|abono recibido|abono a tu cuenta|pago recibido|ingreso a tu cuenta)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PATRON_MONTO_NEQUI_RECIBISTE = Pattern.compile(
            "\\brecibiste\\s+(?:\\$|cop\\s*)?\\s*([0-9][0-9.,]*)\\s+de\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern PATRON_MONTO_SIGNO = Pattern.compile(
            "(?:\\$|cop)\\s*([0-9][0-9.,]*)", Pattern.CASE_INSENSITIVE);
    private static final Pattern PATRON_MONTO_SUFIJO_COP = Pattern.compile(
            "([0-9][0-9.,]*)\\s*cop\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern PATRON_MONTO_GENERICO = Pattern.compile(
            "\\b(?:valor|monto|por)\\s*(?:de\\s*)?(?:\\$|cop\\s*)?\\s*([0-9][0-9.,]*)", Pattern.CASE_INSENSITIVE);
    private static final Pattern PATRON_PAGADOR_NEQUI = Pattern.compile(
            "\\brecibiste\\s+(?:\\$|cop\\s*)?\\s*[0-9][0-9.,]*\\s+de\\s+([A-ZÁÉÍÓÚÑa-záéíóúñ][A-Za-zÁÉÍÓÚÑáéíóúñ\\s]{2,60}?)(?=\\s+(?:el\\s+\\d|por\\b|a\\s+tu\\b|desde\\b|con\\s+llave|,|\\.|$))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PATRON_PAGADOR_BANCO_MONTO_ANTES = Pattern.compile(
            "\\b(?:recibiste|transferencia recibida|abono recibido|pago recibido)(?:\\s+[A-Za-zÁÉÍÓÚÑáéíóúñ-]+){0,4}\\s+por\\s+(?:valor\\s+de\\s+)?(?:\\$|cop\\s*)?\\s*[0-9][0-9.,]*(?:\\s*cop)?\\s+(?:de|desde)\\s+([A-ZÁÉÍÓÚÑa-záéíóúñ][A-Za-zÁÉÍÓÚÑáéíóúñ\\s]{2,55}?)(?=\\s+(?:a\\s+tu\\b|en\\s+tu\\b|con\\s+llave|desde\\s+el\\s+banco|el\\s+\\d|,|\\.|$))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PATRON_PAGADOR_BANCO = Pattern.compile(
            "\\b(?:recibiste|te transfiri[oó]|transferencia recibida|pago recibido)(?:\\s+una?\\s+\\w+)*?(?:\\s+de|\\s+desde)\\s+([A-ZÁÉÍÓÚÑa-záéíóúñ][A-Za-zÁÉÍÓÚÑáéíóúñ\\s]{2,55}?)(?=\\s+(?:por|a\\s+tu|en\\s+tu|con\\s+llave|el\\s+\\d|,|\\.|$))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PATRON_BANCO_ORIGEN = Pattern.compile(
            "\\bdesde el banco\\s+([A-Za-zÁÉÍÓÚÑáéíóúñ0-9\\s]{2,40}?)(?=[.,;\\n]|$)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PATRON_HTML_ENTIDAD_DEC = Pattern.compile("&#(\\d+);");
    private static final Pattern PATRON_HTML_ENTIDAD_HEX = Pattern.compile("&#x([0-9a-fA-F]+);");

    /** Transferencia entrante verificada criptográficamente por DKIM/SPF desde el buzón IMAP. */
    public record CorreoTransferenciaBreb(
            long uid,
            String messageId,
            String remitente,
            String pagadorNombre,
            String bancoOrigen,
            String canalPago,
            BigDecimal monto,
            Instant fechaCorreo
    ) {}

    private final AppConfig config;
    private final Set<String> uidsRevisadosEnProceso = ConcurrentHashMap.newKeySet();
    private final Map<Long, String> uidValidityPendientes = new ConcurrentHashMap<>();
    private volatile String ultimoUidValidity = "0";

    public ImapBrebCliente(AppConfig config) {
        this.config = config;
        if (isDisponible()) {
            logger.info("📧 Lector automático Bre-B por IMAP configurado (host: {}, buzón: {})",
                    config.getBrebImapHost(), config.getBrebImapMailbox());
        } else {
            logger.info("⚠️ Lector automático Bre-B por IMAP desactivado: define BREB_IMAP_USER y BREB_IMAP_PASS");
        }
    }

    @Override
    public boolean isDisponible() {
        return config != null && config.hasBrebImap();
    }

    @Override
    public List<CorreoTransferenciaBreb> leerTransferenciasRecientes(Instant desde) throws IOException {
        if (!isDisponible()) {
            return List.of();
        }

        List<CorreoTransferenciaBreb> resultados = new ArrayList<>();
        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        try (SSLSocket socket = (SSLSocket) factory.createSocket()) {
            socket.connect(new InetSocketAddress(config.getBrebImapHost(), config.getBrebImapPort()), CONEXION_TIMEOUT_MS);
            socket.setSoTimeout(LECTURA_TIMEOUT_MS);
            SSLParameters sslParams = socket.getSSLParameters();
            sslParams.setEndpointIdentificationAlgorithm("HTTPS");
            socket.setSSLParameters(sslParams);
            socket.startHandshake();

            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();

            int tagSeq = 0;
            String saludo = leerLineaAscii(in);
            if (saludo == null || (!saludo.toUpperCase(Locale.ROOT).startsWith("* OK")
                    && !saludo.toUpperCase(Locale.ROOT).startsWith("* PREAUTH"))) {
                throw new IOException("Servidor IMAP no envió saludo válido");
            }

            try {
                ejecutarComando(out, in, ++tagSeq,
                        "LOGIN " + escaparImap(config.getBrebImapUser()) + " " + escaparImap(config.getBrebImapPass()));
                RespuestaImap examine = ejecutarComando(out, in, ++tagSeq,
                        "EXAMINE " + escaparImap(config.getBrebImapMailbox()));
                String uidValidity = extraerUidValidity(examine.lineas);
                if (!uidValidity.equals(ultimoUidValidity)) {
                    uidsRevisadosEnProceso.clear();
                    uidValidityPendientes.clear();
                    ultimoUidValidity = uidValidity;
                }

                String fechaImap = formatearFechaImap(desde);
                RespuestaImap search = ejecutarComando(out, in, ++tagSeq, "UID SEARCH SINCE " + fechaImap);
                List<Long> uids = extraerUidsSearch(search.lineas);
                List<Long> pendientes = new ArrayList<>();
                for (Long uid : uids) {
                    if (!uidsRevisadosEnProceso.contains(uidValidity + ":" + uid)) {
                        pendientes.add(uid);
                    }
                }
                if (pendientes.size() > MAX_CORREOS_POR_CICLO) {
                    pendientes = pendientes.subList(pendientes.size() - MAX_CORREOS_POR_CICLO, pendientes.size());
                }

                for (Long uid : pendientes) {
                    RespuestaImap fetch = ejecutarComando(out, in, ++tagSeq,
                            "UID FETCH " + uid + " (BODY.PEEK[])");
                    if (fetch.literales.isEmpty()) {
                        continue;
                    }
                    CorreoTransferenciaBreb correo = parsearYAnalizarCorreo(
                            uid,
                            fetch.literales.get(0),
                            config.getBrebImapAllowedSenders(),
                            config.isBrebImapRequireDkimSpf());
                    if (correo != null) {
                        resultados.add(correo);
                        if (uid != null && uid > 0) {
                            if (uidValidityPendientes.size() >= MAX_UIDS_MEMORIA) {
                                uidValidityPendientes.clear();
                            }
                            uidValidityPendientes.put(uid, uidValidity);
                        }
                    } else {
                        registrarUidRevisado(uidValidity + ":" + uid);
                    }
                }
            } finally {
                try {
                    ejecutarComando(out, in, ++tagSeq, "LOGOUT");
                } catch (Exception ignored) {
                    // Cierre silencioso
                }
            }
        }
        return resultados;
    }

    @Override
    public void confirmarPersistidos(List<CorreoTransferenciaBreb> persistidos) {
        if (persistidos == null || persistidos.isEmpty()) {
            return;
        }
        for (CorreoTransferenciaBreb c : persistidos) {
            if (c == null || c.uid() <= 0) continue;
            String uv = uidValidityPendientes.remove(c.uid());
            if (uv == null || uv.isBlank()) {
                uv = ultimoUidValidity;
            }
            registrarUidRevisado(uv + ":" + c.uid());
        }
    }

    private void registrarUidRevisado(String clave) {
        if (uidsRevisadosEnProceso.size() >= MAX_UIDS_MEMORIA) {
            uidsRevisadosEnProceso.clear();
        }
        uidsRevisadosEnProceso.add(clave);
    }

    private record RespuestaImap(List<String> lineas, List<byte[]> literales) {}

    private static RespuestaImap ejecutarComando(OutputStream out, BufferedInputStream in, int tagNum, String cmd)
            throws IOException {
        String tag = String.format(Locale.ROOT, "A%04d", tagNum);
        out.write((tag + " " + cmd + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();

        List<String> lineas = new ArrayList<>();
        List<byte[]> literales = new ArrayList<>();
        while (true) {
            String linea = leerLineaAscii(in);
            if (linea == null) {
                throw new IOException("La conexión IMAP se cerró inesperadamente");
            }
            lineas.add(linea);
            Matcher mLit = PATRON_LITERAL_IMAP.matcher(linea);
            if (mLit.find() && !linea.startsWith(tag + " ")) {
                int len = Integer.parseInt(mLit.group(1));
                if (len < 0 || len > MAX_LITERAL_BYTES) {
                    throw new IOException("Literal IMAP excede el límite seguro (" + len + " bytes)");
                }
                literales.add(leerExactamenteBytes(in, len));
                continue;
            }
            if (linea.startsWith(tag + " ")) {
                String estado = linea.substring(tag.length() + 1).trim();
                if (!estado.toUpperCase(Locale.ROOT).startsWith("OK")) {
                    throw new IOException("Comando IMAP rechazado: " + estado);
                }
                return new RespuestaImap(lineas, literales);
            }
        }
    }

    private static String leerLineaAscii(BufferedInputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b == -1) {
                return baos.size() == 0 ? null : baos.toString(StandardCharsets.ISO_8859_1);
            }
            if (b == '\n') {
                byte[] arr = baos.toByteArray();
                int len = (prev == '\r' && arr.length > 0) ? arr.length - 1 : arr.length;
                return new String(arr, 0, len, StandardCharsets.ISO_8859_1);
            }
            baos.write(b);
            prev = b;
            if (baos.size() > 64 * 1024) {
                throw new IOException("Línea IMAP demasiado larga");
            }
        }
    }

    private static byte[] leerExactamenteBytes(BufferedInputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) {
                throw new IOException("Fin de flujo leyendo literal IMAP");
            }
            off += n;
        }
        return buf;
    }

    private static String escaparImap(String valor) {
        String s = valor == null ? "" : valor;
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    public static String formatearFechaImap(Instant instant) {
        ZonedDateTime utc = instant.atZone(ZoneOffset.UTC);
        return String.format(Locale.ROOT, "%02d-%s-%04d",
                utc.getDayOfMonth(), MESES_IMAP[utc.getMonthValue() - 1], utc.getYear());
    }

    private static String extraerUidValidity(List<String> lineas) {
        for (String l : lineas) {
            Matcher m = PATRON_UIDVALIDITY.matcher(l);
            if (m.find()) return m.group(1);
        }
        return "0";
    }

    private static List<Long> extraerUidsSearch(List<String> lineas) {
        List<Long> uids = new ArrayList<>();
        for (String l : lineas) {
            if (l.toUpperCase(Locale.ROOT).startsWith("* SEARCH")) {
                String resto = l.substring("* SEARCH".length()).trim();
                if (resto.isEmpty()) continue;
                for (String tok : resto.split("\\s+")) {
                    try {
                        long uid = Long.parseLong(tok);
                        if (uid > 0) uids.add(uid);
                    } catch (NumberFormatException ignored) {
                        // ignorar tokens inválidos
                    }
                }
            }
        }
        return uids;
    }

    // =========================================================================
    // Parseo RFC 5322 / MIME y análisis determinista de transferencia entrante
    // =========================================================================

    /**
     * Parsea y valida un correo crudo RFC 5322/MIME. Devuelve {@code null} si no es un ingreso
     * bancario válido, si falla el remitente permitido o si falla la verificación {@code DKIM/SPF}.
     */
    public static CorreoTransferenciaBreb parsearYAnalizarCorreo(
            long uid,
            byte[] rawBytes,
            List<String> remitentesPermitidos,
            boolean exigirDkimSpf) {
        if (rawBytes == null || rawBytes.length == 0) return null;

        String crudo = new String(rawBytes, StandardCharsets.ISO_8859_1);
        int[] sep = buscarSeparadorCabeceras(crudo);
        String bloqueCabeceras = sep[0] >= 0 ? crudo.substring(0, sep[0]) : crudo;
        Map<String, List<String>> cabeceras = parsearCabeceras(bloqueCabeceras);

        String fromRaw = decodificarRfc2047(primeraCabecera(cabeceras, "from"));
        String remitente = extraerEmailDeFrom(fromRaw);
        if (remitente.isEmpty() || !esRemitentePermitido(remitente, remitentesPermitidos)) {
            return null;
        }

        if (exigirDkimSpf && !verificarDkimSpf(cabeceras)) {
            logger.warn("🛡️ Correo de {} rechazado por no pasar verificación DKIM/SPF", remitente);
            return null;
        }

        List<String> planos = new ArrayList<>();
        List<String> htmls = new ArrayList<>();
        recolectarPartesMime(crudo, planos, htmls);

        String textoPlano = !planos.isEmpty()
                ? String.join("\n\n", planos).trim()
                : limpiarHtmlATexto(String.join("\n\n", htmls));
        String subject = decodificarRfc2047(primeraCabecera(cabeceras, "subject"));
        String textoCompleto = subject + "\n" + textoPlano;

        if (!PATRON_ENTRADA.matcher(textoCompleto).find() || PATRON_SALIDA.matcher(textoCompleto).find()) {
            return null;
        }

        BigDecimal monto = extraerMontoCop(textoCompleto);
        if (monto == null || monto.signum() <= 0) {
            return null;
        }

        String pagadorNombre = extraerPagador(textoCompleto);
        String bancoOrigen = extraerBancoOrigen(textoCompleto);
        String canalPago = detectarCanal(textoCompleto);
        String dateRaw = primeraCabecera(cabeceras, "date");
        Instant fechaCorreo = parsearFechaCorreo(dateRaw);
        String msgIdRaw = primeraCabecera(cabeceras, "message-id").replace("<", "").replace(">", "").trim();
        String messageId = !msgIdRaw.isEmpty()
                ? (msgIdRaw.length() > 240 ? msgIdRaw.substring(0, 240) : msgIdRaw)
                : "sha256:" + sha256Hex(remitente + "|" + dateRaw + "|" + subject + "|" + monto.toPlainString());

        return new CorreoTransferenciaBreb(
                uid, messageId, remitente, pagadorNombre, bancoOrigen, canalPago, monto, fechaCorreo);
    }

    private static boolean esRemitentePermitido(String remitente, List<String> permitidos) {
        if (permitidos == null || permitidos.isEmpty()) return false;
        String lower = remitente.toLowerCase(Locale.ROOT);
        for (String p : permitidos) {
            if (p != null && lower.equals(p.trim().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static boolean verificarDkimSpf(Map<String, List<String>> cabeceras) {
        StringBuilder sb = new StringBuilder();
        for (String v : cabeceras.getOrDefault("authentication-results", Collections.emptyList())) {
            sb.append(v).append('\n');
        }
        for (String v : cabeceras.getOrDefault("arc-authentication-results", Collections.emptyList())) {
            sb.append(v).append('\n');
        }
        String auth = sb.toString();
        boolean dkimPass = PATRON_DKIM_PASS.matcher(auth).find();
        boolean spfPass = PATRON_SPF_PASS.matcher(auth).find();
        boolean dkimFail = PATRON_DKIM_FAIL.matcher(auth).find();
        return dkimPass || (spfPass && !dkimFail);
    }

    private static int[] buscarSeparadorCabeceras(String crudo) {
        int crlf = crudo.indexOf("\r\n\r\n");
        int lf = crudo.indexOf("\n\n");
        if (crlf >= 0 && (lf < 0 || crlf <= lf)) return new int[]{crlf, 4};
        if (lf >= 0) return new int[]{lf, 2};
        return new int[]{-1, 0};
    }

    private static Map<String, List<String>> parsearCabeceras(String bloque) {
        String desplegado = bloque.replaceAll("\\r?\\n[ \\t]+", " ");
        Map<String, List<String>> map = new LinkedHashMap<>();
        for (String linea : desplegado.split("\\r?\\n")) {
            int idx = linea.indexOf(':');
            if (idx <= 0) continue;
            String k = linea.substring(0, idx).trim().toLowerCase(Locale.ROOT);
            String v = linea.substring(idx + 1).trim();
            map.computeIfAbsent(k, ignored -> new ArrayList<>()).add(v);
        }
        return map;
    }

    private static String primeraCabecera(Map<String, List<String>> cabeceras, String nombre) {
        List<String> vals = cabeceras.get(nombre);
        return (vals == null || vals.isEmpty()) ? "" : vals.get(0);
    }

    private static void recolectarPartesMime(String bloqueRaw, List<String> planos, List<String> htmls) {
        int[] sep = buscarSeparadorCabeceras(bloqueRaw);
        String bloqueCab = sep[0] >= 0 ? bloqueRaw.substring(0, sep[0]) : "";
        String cuerpo = sep[0] >= 0 ? bloqueRaw.substring(sep[0] + sep[1]) : bloqueRaw;
        Map<String, List<String>> cab = parsearCabeceras(bloqueCab);

        String ctRaw = primeraCabecera(cab, "content-type");
        String ctLower = ctRaw.isEmpty() ? "text/plain; charset=utf-8" : ctRaw.toLowerCase(Locale.ROOT);
        String cte = primeraCabecera(cab, "content-transfer-encoding");
        String boundary = extraerParametroMime(ctRaw, "boundary");

        if (ctLower.contains("multipart/") && !boundary.isEmpty()) {
            String marcador = "--" + boundary;
            String[] partes = cuerpo.split(Pattern.quote(marcador), -1);
            for (int i = 1; i < partes.length; i++) {
                String p = partes[i];
                if (p.startsWith("--")) break;
                p = p.replaceFirst("^\\r?\\n", "").replaceFirst("\\r?\\n$", "");
                if (!p.isBlank()) {
                    recolectarPartesMime(p, planos, htmls);
                }
            }
            return;
        }

        if (ctLower.contains("text/plain")) {
            planos.add(decodificarCuerpoMime(cuerpo, ctRaw, cte));
        } else if (ctLower.contains("text/html")) {
            htmls.add(decodificarCuerpoMime(cuerpo, ctRaw, cte));
        }
    }

    private static String extraerParametroMime(String cabecera, String param) {
        if (cabecera == null || cabecera.isEmpty()) return "";
        Pattern p = Pattern.compile(Pattern.quote(param) + "\\s*=\\s*(?:\"([^\"]+)\"|([^;\\s]+))", Pattern.CASE_INSENSITIVE);
        Matcher m = p.matcher(cabecera);
        if (!m.find()) return "";
        return (m.group(1) != null ? m.group(1) : m.group(2)).trim();
    }

    private static String decodificarCuerpoMime(String cuerpoRaw, String contentType, String cte) {
        String enc = cte == null ? "" : cte.trim().toLowerCase(Locale.ROOT);
        String charsetName = extraerParametroMime(contentType, "charset");
        Charset cs = resolverCharset(charsetName);
        if ("base64".equals(enc)) {
            String limpio = cuerpoRaw.replaceAll("\\s+", "");
            try {
                return decodificarBytesConCharset(Base64.getDecoder().decode(limpio), cs);
            } catch (IllegalArgumentException e) {
                return decodificarBytesConCharset(cuerpoRaw.getBytes(StandardCharsets.ISO_8859_1), cs);
            }
        }
        if ("quoted-printable".equals(enc)) {
            return decodificarQuotedPrintable(cuerpoRaw, cs);
        }
        return decodificarBytesConCharset(cuerpoRaw.getBytes(StandardCharsets.ISO_8859_1), cs);
    }

    private static String decodificarBytesConCharset(byte[] bytes, Charset cs) {
        if (bytes == null || bytes.length == 0) return "";
        if (StandardCharsets.UTF_8.equals(cs)) {
            try {
                return cs.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes))
                        .toString();
            } catch (CharacterCodingException e) {
                return new String(bytes, StandardCharsets.ISO_8859_1);
            }
        }
        return new String(bytes, cs);
    }

    private static Charset resolverCharset(String nombre) {
        if (nombre == null || nombre.isBlank()) return StandardCharsets.UTF_8;
        String n = nombre.trim().toLowerCase(Locale.ROOT);
        if ("latin1".equals(n) || "iso-8859-1".equals(n) || "windows-1252".equals(n)) {
            return StandardCharsets.ISO_8859_1;
        }
        try {
            return Charset.forName(nombre.trim());
        } catch (Exception e) {
            return StandardCharsets.UTF_8;
        }
    }

    private static String decodificarQuotedPrintable(String texto, Charset cs) {
        String limpio = texto.replaceAll("=\\r?\\n", "");
        ByteArrayOutputStream out = new ByteArrayOutputStream(limpio.length());
        for (int i = 0; i < limpio.length(); i++) {
            char ch = limpio.charAt(i);
            if (ch == '=' && i + 2 < limpio.length()) {
                String hex = limpio.substring(i + 1, i + 3);
                if (hex.matches("[0-9A-Fa-f]{2}")) {
                    out.write(Integer.parseInt(hex, 16));
                    i += 2;
                    continue;
                }
            }
            out.write(ch & 0xFF);
        }
        return decodificarBytesConCharset(out.toByteArray(), cs);
    }

    public static String decodificarRfc2047(String texto) {
        if (texto == null || texto.isEmpty()) return "";
        Matcher m = PATRON_RFC2047.matcher(texto);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String reemplazo = m.group(3);
            try {
                Charset cs = resolverCharset(m.group(1));
                if ("B".equalsIgnoreCase(m.group(2))) {
                    reemplazo = new String(Base64.getDecoder().decode(m.group(3)), cs);
                } else {
                    reemplazo = decodificarQuotedPrintable(m.group(3).replace('_', ' '), cs);
                }
            } catch (Exception ignored) {
                // conservar texto original
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(reemplazo));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String limpiarHtmlATexto(String html) {
        if (html == null || html.isEmpty()) return "";
        String texto = html
                .replaceAll("(?is)<style[^>]*>.*?</style>", " ")
                .replaceAll("(?is)<script[^>]*>.*?</script>", " ")
                .replaceAll("(?i)<(br|/p|/div|/tr|/li|/h[1-6])\\b[^>]*>", "\n")
                .replaceAll("<[^>]+>", " ")
                .replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"");
        texto = reemplazarEntidadesNumericas(texto, PATRON_HTML_ENTIDAD_DEC, 10);
        texto = reemplazarEntidadesNumericas(texto, PATRON_HTML_ENTIDAD_HEX, 16);
        return texto.replaceAll("[ \\t]+\\n", "\n").replaceAll("\\n{3,}", "\n\n").trim();
    }

    private static String reemplazarEntidadesNumericas(String texto, Pattern patron, int base) {
        Matcher m = patron.matcher(texto);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            int cp = Integer.parseInt(m.group(1), base);
            String rep = Character.isValidCodePoint(cp) ? new String(Character.toChars(cp)) : "";
            m.appendReplacement(sb, Matcher.quoteReplacement(rep));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String extraerEmailDeFrom(String from) {
        Matcher ang = PATRON_EMAIL_ANGULOS.matcher(from);
        if (ang.find()) return ang.group(1).trim().toLowerCase(Locale.ROOT);
        Matcher suelto = PATRON_EMAIL_SUELTO.matcher(from);
        if (suelto.find()) return suelto.group(1).trim().toLowerCase(Locale.ROOT);
        return "";
    }

    public static BigDecimal extraerMontoCop(String texto) {
        if (texto == null || texto.isEmpty()) return null;
        Pattern[] patrones = {
                PATRON_MONTO_NEQUI_RECIBISTE,
                PATRON_MONTO_SIGNO,
                PATRON_MONTO_SUFIJO_COP,
                PATRON_MONTO_GENERICO
        };
        long[] minimos = {1L, 1L, 1L, 100L};
        for (int i = 0; i < patrones.length; i++) {
            Matcher m = patrones[i].matcher(texto);
            while (m.find()) {
                BigDecimal monto = normalizarTokenCop(m.group(1), minimos[i]);
                if (monto != null) return monto;
            }
        }
        return null;
    }

    private static BigDecimal normalizarTokenCop(String token, long minimo) {
        String limpio = token == null ? "" : token.replaceAll("\\s+", "");
        if (limpio.isEmpty()) return null;

        String entero = null;
        if (limpio.matches("^\\d{1,3}(?:\\.\\d{3})+,00$") || limpio.matches("^\\d+,00$")) {
            entero = limpio.substring(0, limpio.length() - 3).replace(".", "");
        } else if (limpio.matches("^\\d{1,3}(?:,\\d{3})+\\.00$") || limpio.matches("^\\d+\\.00$")) {
            entero = limpio.substring(0, limpio.length() - 3).replace(",", "");
        } else if (limpio.matches("^\\d{1,3}(?:\\.\\d{3})+$")) {
            entero = limpio.replace(".", "");
        } else if (limpio.matches("^\\d{1,3}(?:,\\d{3})+$")) {
            entero = limpio.replace(",", "");
        } else if (limpio.matches("^\\d{1,9}$")) {
            entero = limpio;
        }
        if (entero == null) return null;

        try {
            long val = Long.parseLong(entero);
            if (val < minimo || val > 100_000_000L) return null;
            return BigDecimal.valueOf(val);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String extraerPagador(String texto) {
        String plano = texto.replaceAll("\\s+", " ");
        Pattern[] patrones = {
                PATRON_PAGADOR_NEQUI,
                PATRON_PAGADOR_BANCO_MONTO_ANTES,
                PATRON_PAGADOR_BANCO
        };
        for (Pattern patron : patrones) {
            Matcher m = patron.matcher(plano);
            while (m.find()) {
                String limpio = limpiarPagadorCandidato(m.group(1));
                if (!limpio.isEmpty()) return limpio;
            }
        }
        return "";
    }

    private static String limpiarPagadorCandidato(String crudo) {
        if (crudo == null) return "";
        String limpio = crudo.trim().replaceAll("\\s+", " ");
        String lower = limpio.toLowerCase(Locale.ROOT);
        if (lower.length() < 2
                || lower.startsWith("tu cuenta")
                || lower.startsWith("cuenta ")
                || lower.equals("cuenta")
                || lower.equals("ahorros")
                || lower.equals("corriente")
                || lower.startsWith("llave ")) {
            return "";
        }
        return limpio;
    }

    private static String extraerBancoOrigen(String texto) {
        String plano = texto.replaceAll("\\s+", " ");
        Matcher m = PATRON_BANCO_ORIGEN.matcher(plano);
        return m.find() ? m.group(1).trim() : "";
    }

    private static String detectarCanal(String texto) {
        String lower = texto.toLowerCase(Locale.ROOT);
        if (lower.contains("bre-b") || lower.contains("breb") || lower.contains("llave")) return "bre-b";
        if (lower.matches("(?s).*\\bqr\\b.*")) return "qr";
        if (lower.contains("nequi")) return "nequi";
        return "transferencia_bancaria";
    }

    private static Instant parsearFechaCorreo(String dateRaw) {
        if (dateRaw == null || dateRaw.isBlank()) return Instant.now();
        String limpia = dateRaw.replaceAll("\\s*\\([^)]*\\)\\s*$", "").trim();
        try {
            return ZonedDateTime.parse(limpia, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (Exception ignored) {
            // intenta otros formatos comunes
        }
        try {
            return Instant.parse(limpia);
        } catch (Exception ignored) {
            return Instant.now();
        }
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] bytes = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : bytes) sb.append(String.format(Locale.ROOT, "%02x", b));
            return sb.toString().substring(0, 24);
        } catch (Exception e) {
            return String.valueOf(input.hashCode());
        }
    }
}
