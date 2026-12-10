import { execFileSync } from 'node:child_process';
import crypto from 'node:crypto';
import tls from 'node:tls';

const MESES_IMAP = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
const MAX_CORREO_BYTES = 2 * 1024 * 1024;
const TIMEOUT_IMAP_MS = 15000;
let cacheCertificadosWindows = null;

/**
 * Carga certificados raíz vigentes del almacén oficial de Windows (una sola vez por proceso)
 * para compatibilidad con escudos SSL locales (p. ej. Avast Mail Shield) manteniendo TLS estricto.
 */
export function obtenerCertificadosRaizWindows() {
  if (cacheCertificadosWindows !== null) {
    return cacheCertificadosWindows;
  }
  if (process.platform !== 'win32') {
    cacheCertificadosWindows = [];
    return cacheCertificadosWindows;
  }
  try {
    const ps = [
      'Get-ChildItem Cert:\\LocalMachine\\Root, Cert:\\CurrentUser\\Root -ErrorAction SilentlyContinue',
      '| Where-Object { $_.NotAfter -gt (Get-Date) }',
      '| Sort-Object Thumbprint -Unique',
      '| ForEach-Object { "-----BEGIN CERTIFICATE-----`n" + [Convert]::ToBase64String($_.RawData, [Base64FormattingOptions]::InsertLineBreaks) + "`n-----END CERTIFICATE-----" }',
    ].join(' ');
    const salida = execFileSync('powershell.exe', ['-NoProfile', '-NonInteractive', '-Command', ps], {
      encoding: 'utf8',
      maxBuffer: 10 * 1024 * 1024,
      timeout: 10000,
    });
    cacheCertificadosWindows = salida.match(/-----BEGIN CERTIFICATE-----[\s\S]+?-----END CERTIFICATE-----/g) || [];
  } catch {
    cacheCertificadosWindows = [];
  }
  return cacheCertificadosWindows;
}

export function obtenerAutoridadesCertificadoras(usarCaSistema = true) {
  if (!usarCaSistema) {
    return undefined;
  }
  const casWindows = obtenerCertificadosRaizWindows();
  if (casWindows.length === 0) {
    return undefined;
  }
  return [...tls.rootCertificates, ...casWindows];
}

function escaparCadenaImap(valor) {
  return `"${String(valor ?? '').replace(/\\/g, '\\\\').replace(/"/g, '\\"')}"`;
}

export function formatearFechaImap(fecha) {
  const f = fecha instanceof Date ? fecha : new Date(fecha);
  const dia = String(f.getUTCDate()).padStart(2, '0');
  const mes = MESES_IMAP[f.getUTCMonth()];
  const anio = f.getUTCFullYear();
  return `${dia}-${mes}-${anio}`;
}

/**
 * Cliente IMAP mínimo sobre TLS (puerto 993).
 * Usa Buffer de bytes reales para literales `{N}\r\n` y `BODY.PEEK[]` para no marcar correos como leídos.
 */
export class ClienteImapTls {
  constructor(opciones) {
    this.host = opciones.host;
    this.port = opciones.port || 993;
    this.usuario = opciones.usuario;
    this.contrasena = opciones.contrasena;
    this.timeoutMs = opciones.timeoutMs || TIMEOUT_IMAP_MS;
    this.usarCaSistema = opciones.usarCaSistema !== false;
    this.socket = null;
    this.buffer = Buffer.alloc(0);
    this.esperando = null;
    this.contadorTag = 0;
  }

  async conectar() {
    await new Promise((resolve, reject) => {
      const opcionesTls = {
        host: this.host,
        port: this.port,
        servername: this.host,
        rejectUnauthorized: true,
      };
      const cas = obtenerAutoridadesCertificadoras(this.usarCaSistema);
      if (cas) {
        opcionesTls.ca = cas;
      }
      const sock = tls.connect(opcionesTls);
      this.socket = sock;

      const timer = setTimeout(() => {
        sock.destroy(new Error('Tiempo de espera agotado conectando por IMAP TLS'));
      }, this.timeoutMs);

      sock.once('error', (err) => {
        clearTimeout(timer);
        if (this.esperando) {
          const { reject: rej, timer: cmdTimer } = this.esperando;
          this.esperando = null;
          clearTimeout(cmdTimer);
          rej(err);
        } else {
          reject(err);
        }
      });

      sock.on('data', (chunk) => {
        this.buffer = Buffer.concat([this.buffer, chunk]);
        if (this.buffer.length > MAX_CORREO_BYTES * 2) {
          sock.destroy(new Error('Respuesta IMAP excede el límite seguro de memoria'));
          return;
        }
        this.#procesarBuffer();
      });

      sock.once('close', () => {
        if (this.esperando) {
          const { reject: rej, timer: cmdTimer } = this.esperando;
          this.esperando = null;
          clearTimeout(cmdTimer);
          rej(new Error('La conexión IMAP se cerró inesperadamente'));
        }
      });

      sock.once('secureConnect', () => {
        clearTimeout(timer);
        this.#esperarSaludo()
          .then(resolve)
          .catch(reject);
      });
    });

    if (!this.usuario || !this.contrasena) {
      throw new Error('Faltan credenciales IMAP (IMAP_USER / IMAP_PASS)');
    }
    await this.comando(`LOGIN ${escaparCadenaImap(this.usuario)} ${escaparCadenaImap(this.contrasena)}`);
  }

  async #esperarSaludo() {
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.esperando = null;
        reject(new Error('El servidor IMAP no envió saludo inicial'));
      }, this.timeoutMs);
      this.esperando = {
        tipo: 'saludo',
        lineas: [],
        literales: [],
        resolve,
        reject,
        timer,
      };
      this.#procesarBuffer();
    });
  }

  async comando(textoComando) {
    if (!this.socket || this.socket.destroyed) {
      throw new Error('Cliente IMAP no conectado');
    }
    this.contadorTag += 1;
    const tag = `A${String(this.contadorTag).padStart(4, '0')}`;
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.esperando = null;
        reject(new Error(`Timeout esperando respuesta IMAP para ${tag}`));
      }, this.timeoutMs);
      this.esperando = {
        tipo: 'comando',
        tag,
        lineas: [],
        literales: [],
        resolve,
        reject,
        timer,
      };
      this.socket.write(`${tag} ${textoComando}\r\n`, 'utf8');
    });
  }

  #procesarBuffer() {
    if (!this.esperando) return;

    while (this.esperando) {
      const estado = this.esperando;
      const idxCrlf = this.buffer.indexOf('\r\n');
      if (idxCrlf === -1) return;

      const lineaSinCrlf = this.buffer.subarray(0, idxCrlf).toString('latin1');
      const matchLiteral = /\{(\d+)\}$/.exec(lineaSinCrlf);

      if (matchLiteral && estado.tipo === 'comando' && !lineaSinCrlf.startsWith(`${estado.tag} `)) {
        const bytesLiteral = Number.parseInt(matchLiteral[1], 10);
        if (bytesLiteral > MAX_CORREO_BYTES) {
          const { reject, timer } = estado;
          this.esperando = null;
          clearTimeout(timer);
          reject(new Error(`Literal IMAP demasiado grande (${bytesLiteral} bytes)`));
          return;
        }
        const inicioLiteral = idxCrlf + 2;
        const finLiteral = inicioLiteral + bytesLiteral;
        if (this.buffer.length < finLiteral) {
          return;
        }
        const literalBuf = Buffer.from(this.buffer.subarray(inicioLiteral, finLiteral));
        estado.lineas.push(lineaSinCrlf);
        estado.literales.push(literalBuf);
        this.buffer = this.buffer.subarray(finLiteral);
        continue;
      }

      this.buffer = this.buffer.subarray(idxCrlf + 2);
      estado.lineas.push(lineaSinCrlf);

      if (estado.tipo === 'saludo') {
        if (/^\*\s+(OK|PREAUTH)\b/i.test(lineaSinCrlf)) {
          this.esperando = null;
          clearTimeout(estado.timer);
          estado.resolve({ lineas: estado.lineas, literales: estado.literales });
          return;
        }
        if (/^\*\s+(BYE|NO|BAD)\b/i.test(lineaSinCrlf)) {
          this.esperando = null;
          clearTimeout(estado.timer);
          estado.reject(new Error(`Servidor IMAP rechazó conexión: ${lineaSinCrlf}`));
          return;
        }
      } else if (estado.tipo === 'comando' && lineaSinCrlf.startsWith(`${estado.tag} `)) {
        this.esperando = null;
        clearTimeout(estado.timer);
        const resto = lineaSinCrlf.slice(estado.tag.length + 1);
        if (/^OK\b/i.test(resto)) {
          estado.resolve({ lineas: estado.lineas, literales: estado.literales, estadoLinea: resto });
        } else {
          estado.reject(new Error(`Comando IMAP falló: ${resto}`));
        }
        return;
      }
    }
  }

  async seleccionarBandejaSoloLectura(mailbox = 'INBOX') {
    await this.comando(`EXAMINE ${escaparCadenaImap(mailbox)}`);
  }

  async buscarUidsDesde(fechaDesde) {
    const fechaImap = formatearFechaImap(fechaDesde);
    const resp = await this.comando(`UID SEARCH SINCE ${fechaImap}`);
    const uids = [];
    for (const linea of resp.lineas) {
      const m = /^\*\s+SEARCH\s*(.*)$/i.exec(linea);
      if (m && m[1].trim()) {
        for (const token of m[1].trim().split(/\s+/)) {
          const uid = Number.parseInt(token, 10);
          if (Number.isFinite(uid) && uid > 0) uids.push(uid);
        }
      }
    }
    return uids;
  }

  async obtenerCorreoCrudoPorUid(uid) {
    const resp = await this.comando(`UID FETCH ${uid} (BODY.PEEK[])`);
    if (resp.literales.length > 0) {
      return resp.literales[0];
    }
    return Buffer.alloc(0);
  }

  async cerrar() {
    if (!this.socket || this.socket.destroyed) return;
    try {
      await this.comando('LOGOUT');
    } catch {
      // Ignorar errores al cerrar
    } finally {
      this.socket.destroy();
    }
  }
}

function decodificarCharset(bytes, charset = 'utf-8') {
  const norm = String(charset || 'utf-8').trim().toLowerCase();
  if (norm === 'iso-8859-1' || norm === 'latin1' || norm === 'windows-1252') {
    return Buffer.from(bytes).toString('latin1');
  }
  return Buffer.from(bytes).toString('utf8');
}

export function decodificarQuotedPrintable(texto, charset = 'utf-8') {
  const sinSaltosBlandos = String(texto || '').replace(/=\r?\n/g, '');
  const bytes = [];
  for (let i = 0; i < sinSaltosBlandos.length; i += 1) {
    const ch = sinSaltosBlandos[i];
    if (ch === '=' && i + 2 < sinSaltosBlandos.length) {
      const hex = sinSaltosBlandos.slice(i + 1, i + 3);
      if (/^[0-9A-Fa-f]{2}$/.test(hex)) {
        bytes.push(Number.parseInt(hex, 16));
        i += 2;
        continue;
      }
    }
    bytes.push(sinSaltosBlandos.charCodeAt(i) & 0xff);
  }
  return decodificarCharset(bytes, charset);
}

export function decodificarPalabrasRfc2047(texto) {
  if (!texto) return '';
  return String(texto).replace(/=\?([^?]+)\?([BQbq])\?([^?]*)\?=/g, (_, charset, codificacion, contenido) => {
    try {
      if (codificacion.toUpperCase() === 'B') {
        const bytes = Buffer.from(contenido, 'base64');
        return decodificarCharset(bytes, charset);
      }
      const conEspacios = contenido.replace(/_/g, ' ');
      return decodificarQuotedPrintable(conEspacios, charset);
    } catch {
      return contenido;
    }
  });
}

function parsearCabeceras(bloqueCabeceras) {
  const desplegado = bloqueCabeceras.replace(/\r?\n[ \t]+/g, ' ');
  const mapa = {};
  for (const linea of desplegado.split(/\r?\n/)) {
    const idx = linea.indexOf(':');
    if (idx <= 0) continue;
    const nombre = linea.slice(0, idx).trim().toLowerCase();
    const valor = linea.slice(idx + 1).trim();
    if (!mapa[nombre]) mapa[nombre] = [];
    mapa[nombre].push(valor);
  }
  return mapa;
}

function extraerParametroMime(cabecera, parametro) {
  const regex = new RegExp(`${parametro}\\s*=\\s*(?:"([^"]+)"|([^;\\s]+))`, 'i');
  const m = regex.exec(cabecera || '');
  return m ? (m[1] || m[2] || '').trim() : '';
}

function decodificarCuerpoMime(cuerpoRaw, contentType, transferEncoding) {
  const encoding = String(transferEncoding || '').trim().toLowerCase();
  const charset = extraerParametroMime(contentType, 'charset') || 'utf-8';
  if (encoding === 'base64') {
    const limpio = String(cuerpoRaw || '').replace(/\s+/g, '');
    return decodificarCharset(Buffer.from(limpio, 'base64'), charset);
  }
  if (encoding === 'quoted-printable') {
    return decodificarQuotedPrintable(cuerpoRaw, charset);
  }
  return decodificarCharset(Buffer.from(cuerpoRaw, 'latin1'), charset);
}

function limpiarHtmlATexto(html) {
  return String(html || '')
    .replace(/<style[\s\S]*?<\/style>/gi, ' ')
    .replace(/<script[\s\S]*?<\/script>/gi, ' ')
    .replace(/<(br|\/p|\/div|\/tr|\/li|\/h[1-6])\b[^>]*>/gi, '\n')
    .replace(/<[^>]+>/g, ' ')
    .replace(/&nbsp;/gi, ' ')
    .replace(/&amp;/gi, '&')
    .replace(/&lt;/gi, '<')
    .replace(/&gt;/gi, '>')
    .replace(/&quot;/gi, '"')
    .replace(/&#(\d+);/g, (_, num) => String.fromCharCode(Number.parseInt(num, 10)))
    .replace(/&#x([0-9a-f]+);/gi, (_, hex) => String.fromCharCode(Number.parseInt(hex, 16)))
    .replace(/[ \t]+\n/g, '\n')
    .replace(/\n{3,}/g, '\n\n')
    .trim();
}

function recolectarPartesMime(bloqueRaw, salida) {
  const sepCrlf = bloqueRaw.indexOf('\r\n\r\n');
  const sepLf = bloqueRaw.indexOf('\n\n');
  let sepIdx = -1;
  let sepLen = 0;

  if (sepCrlf !== -1 && (sepLf === -1 || sepCrlf <= sepLf)) {
    sepIdx = sepCrlf;
    sepLen = 4;
  } else if (sepLf !== -1) {
    sepIdx = sepLf;
    sepLen = 2;
  }

  const cabecerasTexto = sepIdx >= 0 ? bloqueRaw.slice(0, sepIdx) : '';
  const cuerpo = sepIdx >= 0 ? bloqueRaw.slice(sepIdx + sepLen) : bloqueRaw;
  const cabeceras = parsearCabeceras(cabecerasTexto);

  const contentType = (cabeceras['content-type']?.[0] || 'text/plain; charset=utf-8').toLowerCase();
  const transferEncoding = cabeceras['content-transfer-encoding']?.[0] || '';
  const boundary = extraerParametroMime(cabeceras['content-type']?.[0] || '', 'boundary');

  if (contentType.includes('multipart/') && boundary) {
    const marcador = `--${boundary}`;
    const fragmentos = cuerpo.split(marcador);
    for (let i = 1; i < fragmentos.length; i += 1) {
      let parte = fragmentos[i];
      if (parte.startsWith('--')) break;
      parte = parte.replace(/^\r?\n/, '').replace(/\r?\n$/, '');
      if (parte.trim()) {
        recolectarPartesMime(parte, salida);
      }
    }
    return;
  }

  if (contentType.includes('text/plain')) {
    salida.planos.push(decodificarCuerpoMime(cuerpo, contentType, transferEncoding));
  } else if (contentType.includes('text/html')) {
    salida.htmls.push(decodificarCuerpoMime(cuerpo, contentType, transferEncoding));
  }
}

export function extraerCorreoDeCabeceraFrom(fromHeader) {
  const texto = decodificarPalabrasRfc2047(fromHeader || '');
  const conAngulos = /<([^<>\s]+@[^<>\s]+)>/.exec(texto);
  if (conAngulos) return conAngulos[1].trim().toLowerCase();
  const suelto = /([A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,})/.exec(texto);
  return suelto ? suelto[1].trim().toLowerCase() : '';
}

/**
 * Parsea un mensaje RFC 5322/MIME crudo (Buffer o string) en cabeceras normalizadas y texto plano.
 */
export function parsearCorreoCrudo(raw) {
  const crudo = Buffer.isBuffer(raw) ? raw.toString('latin1') : Buffer.from(String(raw ?? ''), 'utf8').toString('latin1');
  const sepCrlf = crudo.indexOf('\r\n\r\n');
  const sepLf = crudo.indexOf('\n\n');
  let sepIdx = -1;
  if (sepCrlf !== -1 && (sepLf === -1 || sepCrlf <= sepLf)) sepIdx = sepCrlf;
  else if (sepLf !== -1) sepIdx = sepLf;

  const bloqueCabeceras = sepIdx >= 0 ? crudo.slice(0, sepIdx) : crudo;
  const cabeceras = parsearCabeceras(bloqueCabeceras);

  const salida = { planos: [], htmls: [] };
  recolectarPartesMime(crudo, salida);

  const textoPlano = salida.planos.length > 0
    ? salida.planos.join('\n\n').trim()
    : limpiarHtmlATexto(salida.htmls.join('\n\n'));

  const from = decodificarPalabrasRfc2047(cabeceras.from?.[0] || '');
  const subject = decodificarPalabrasRfc2047(cabeceras.subject?.[0] || '');
  const date = cabeceras.date?.[0] || '';
  const messageId = (cabeceras['message-id']?.[0] || '').trim();
  const authResults = [
    ...(cabeceras['authentication-results'] || []),
    ...(cabeceras['arc-authentication-results'] || []),
  ];

  return {
    from,
    remitenteEmail: extraerCorreoDeCabeceraFrom(from),
    subject,
    date,
    messageId,
    authResults,
    cabeceras,
    textoPlano,
  };
}

function normalizarTokenMonetarioCop(token, montoMinimo = 1) {
  const limpio = String(token || '').replace(/\s+/g, '');
  if (!limpio) return null;

  let enteroStr = null;
  if (/^\d{1,3}(?:\.\d{3})+,00$/.test(limpio) || /^\d+,00$/.test(limpio)) {
    enteroStr = limpio.slice(0, -3).replace(/\./g, '');
  } else if (/^\d{1,3}(?:,\d{3})+\.00$/.test(limpio) || /^\d+\.00$/.test(limpio)) {
    enteroStr = limpio.slice(0, -3).replace(/,/g, '');
  } else if (/^\d{1,3}(?:\.\d{3})+$/.test(limpio)) {
    enteroStr = limpio.replace(/\./g, '');
  } else if (/^\d{1,3}(?:,\d{3})+$/.test(limpio)) {
    enteroStr = limpio.replace(/,/g, '');
  } else if (/^\d{1,9}$/.test(limpio)) {
    enteroStr = limpio;
  }

  if (!enteroStr) return null;
  const monto = Number.parseInt(enteroStr, 10);
  if (!Number.isSafeInteger(monto) || monto < montoMinimo || monto > 100_000_000) {
    return null;
  }
  return monto;
}

/**
 * Extrae el monto en pesos enteros COP de textos bancarios colombianos.
 * Rechaza decimales con centavos distintos de .00 / ,00 para evitar ambigüedades financieras.
 */
export function extraerMontoCop(texto) {
  const fuente = String(texto || '');
  const patrones = [
    { regex: /\brecibiste\s+(?:\$|cop\s*)?\s*([0-9][0-9.,]*)\s+de\b/gi, min: 1 },
    { regex: /(?:\$|cop)\s*([0-9][0-9.,]*)/gi, min: 1 },
    { regex: /([0-9][0-9.,]*)\s*cop\b/gi, min: 1 },
    { regex: /\b(?:valor|monto|por)\s*(?:de\s*)?(?:\$|cop\s*)?\s*([0-9][0-9.,]*)/gi, min: 100 },
  ];

  for (const { regex, min } of patrones) {
    let match;
    while ((match = regex.exec(fuente)) !== null) {
      const monto = normalizarTokenMonetarioCop(match[1], min);
      if (monto !== null) return monto;
    }
  }
  return null;
}

function extraerReferencia(texto) {
  const fuente = String(texto || '');
  const codigoApp = /\b((?:UC|TF)-[A-Z0-9-]{3,24})\b/i.exec(fuente);
  if (codigoApp) return codigoApp[1].toUpperCase();

  const refBanco = /\b(?:referencia|comprobante|cus|aprobaci[oó]n)\s*(?:n[°ºo.]?\s*)?[:#]?\s*([A-Z0-9-]{4,32})/i.exec(fuente);
  if (refBanco) return refBanco[1];

  return '';
}

function extraerPagador(texto) {
  const fuente = String(texto || '').replace(/\s+/g, ' ');
  const nequiBreB = /\brecibiste\s+(?:\$|cop\s*)?\s*[0-9][0-9.,]*\s+de\s+([A-ZÁÉÍÓÚÑa-záéíóúñ][A-Za-zÁÉÍÓÚÑáéíóúñ\s]{2,60}?)(?=\s+(?:el\s+\d|por\b|a\s+tu\b|desde\b|con\s+llave|,|\.|$))/i.exec(fuente);
  if (nequiBreB) return nequiBreB[1].trim();

  const m = /\b(?:recibiste|te transfiri[oó]|pago recibido)(?:\s+una?\s+\w+)*?(?:\s+de|\s+desde)\s+([A-ZÁÉÍÓÚÑ][A-Za-zÁÉÍÓÚÑáéíóúñ\s]{2,45}?)(?=\s+(?:por|a\s+tu|con\s+llave|el\s+\d|,|\.|$))/i.exec(fuente);
  return m ? m[1].trim() : '';
}

function extraerBancoOrigen(texto) {
  const fuente = String(texto || '').replace(/\s+/g, ' ');
  const m = /\bdesde el banco\s+([A-Za-zÁÉÍÓÚÑáéíóúñ0-9\s]{2,40}?)(?=[.,;\n]|$)/i.exec(fuente);
  return m ? m[1].trim() : '';
}

function detectarCanal(texto) {
  const lower = String(texto || '').toLowerCase();
  if (/bre-?b|llave/.test(lower)) return 'bre-b';
  if (/\bqr\b/.test(lower)) return 'qr';
  if (/\bnequi\b/.test(lower)) return 'nequi';
  return 'transferencia_bancaria';
}

function verificarDkimSpf(authResults) {
  const combinado = (authResults || []).join('\n').toLowerCase();
  const dkimPass = /\bdkim=pass\b/.test(combinado);
  const spfPass = /\bspf=pass\b/.test(combinado);
  const dkimFail = /\bdkim=(fail|permerror|temperror)\b/.test(combinado);
  return dkimPass || (spfPass && !dkimFail);
}

/**
 * Analiza determinísticamente un correo ya parseado para decidir si es un ingreso bancario auténtico.
 */
export function analizarCorreoTransferencia(correoParseado, config) {
  const remitente = (correoParseado?.remitenteEmail || '').toLowerCase();
  const permitidos = new Set((config?.imapRemitentesPermitidos || []).map((r) => r.toLowerCase()));
  if (!remitente || !permitidos.has(remitente)) {
    return {
      esTransferenciaEntrante: false,
      valido: false,
      sospechoso: false,
      motivoRechazo: 'remitente_no_autorizado',
      remitente,
    };
  }

  if (config?.imapExigirDkimSpf !== false && !verificarDkimSpf(correoParseado.authResults)) {
    return {
      esTransferenciaEntrante: false,
      valido: false,
      sospechoso: true,
      motivoRechazo: 'autenticacion_dkim_spf_invalida',
      remitente,
      asunto: correoParseado.subject || '',
    };
  }

  const textoCompleto = `${correoParseado.subject || ''}\n${correoParseado.textoPlano || ''}`;
  const esSalida = /\b(enviaste|transferiste|realizaste una transferencia|pago exitoso realizado|retiraste|retiro exitoso|compra aprobada|pagaste|debitamos)\b/i.test(textoCompleto);
  const esEntrada = /\b(recibiste|te transfiri(?:eron|[oó])|transferencia recibida|abono recibido|abono a tu cuenta|pago recibido|ingreso a tu cuenta)\b/i.test(textoCompleto);

  if (!esEntrada || esSalida) {
    return {
      esTransferenciaEntrante: false,
      valido: true,
      sospechoso: false,
      motivoRechazo: esSalida ? 'transferencia_saliente_o_compra' : 'no_es_transferencia_entrante',
      remitente,
      asunto: correoParseado.subject || '',
    };
  }

  const montoCop = extraerMontoCop(textoCompleto);
  if (montoCop === null) {
    return {
      esTransferenciaEntrante: false,
      valido: false,
      sospechoso: false,
      motivoRechazo: 'monto_no_identificado',
      remitente,
      asunto: correoParseado.subject || '',
    };
  }

  const huellaBase = `${remitente}|${correoParseado.date || ''}|${correoParseado.subject || ''}|${montoCop}|${textoCompleto.slice(0, 300)}`;
  const idMovimiento = correoParseado.messageId
    ? correoParseado.messageId.replace(/[<>]/g, '').trim()
    : `sha256:${crypto.createHash('sha256').update(huellaBase).digest('hex').slice(0, 24)}`;

  return {
    esTransferenciaEntrante: true,
    valido: true,
    sospechoso: false,
    idMovimiento,
    montoCop,
    moneda: 'COP',
    referencia: extraerReferencia(textoCompleto),
    canalPago: detectarCanal(textoCompleto),
    pagadorNombre: extraerPagador(textoCompleto),
    bancoOrigen: extraerBancoOrigen(textoCompleto),
    remitente,
    asunto: correoParseado.subject || '',
    fechaCorreo: correoParseado.date || '',
    detectadoEn: new Date().toISOString(),
    procesadoEnPlataforma: false,
  };
}

/**
 * Ejecuta una lectura IMAP segura (sin marcar como leídos) de los correos recientes y los analiza.
 */
export async function consultarCorreosRecientes(config, opciones = {}) {
  const diasAtras = Number.isInteger(opciones.diasAtras) ? opciones.diasAtras : 2;
  const maxCorreos = Number.isInteger(opciones.maxCorreos) ? opciones.maxCorreos : 25;
  const uidsIgnorar = opciones.uidsIgnorar instanceof Set ? opciones.uidsIgnorar : new Set();

  const cliente = new ClienteImapTls({
    host: config.imapHost,
    port: config.imapPort,
    usuario: config.imapUser,
    contrasena: config.imapPass,
    usarCaSistema: config.imapUsarCaSistema !== false,
  });

  await cliente.conectar();
  try {
    await cliente.seleccionarBandejaSoloLectura(config.imapMailbox);
    const desde = new Date(Date.now() - diasAtras * 24 * 60 * 60 * 1000);
    const todosUids = await cliente.buscarUidsDesde(desde);
    const pendientes = todosUids.filter((uid) => !uidsIgnorar.has(uid)).slice(-maxCorreos);

    const movimientos = [];
    const rechazados = [];
    const uidsLeidos = [];

    for (const uid of pendientes) {
      const crudo = await cliente.obtenerCorreoCrudoPorUid(uid);
      const correo = parsearCorreoCrudo(crudo);
      const analisis = analizarCorreoTransferencia(correo, config);
      uidsLeidos.push(uid);

      if (analisis.esTransferenciaEntrante && analisis.valido) {
        movimientos.push({ uid, ...analisis });
      } else if (analisis.sospechoso) {
        rechazados.push({ uid, ...analisis });
      }
    }

    return {
      totalEnBandejaDesde: todosUids.length,
      revisadosAhora: pendientes.length,
      uidsLeidos,
      movimientos,
      rechazados,
    };
  } finally {
    await cliente.cerrar();
  }
}
