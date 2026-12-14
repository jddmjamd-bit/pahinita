import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

export const RUTA_AGENTE_DIR = __dirname;
export const RUTA_ENV_LOCAL = path.join(__dirname, '.env');
export const RUTA_REGLAS_DEFECTO = path.join(__dirname, 'reglas-mensajes.md');

export const REMITENTES_IMAP_DEFECTO = [
  'notificaciones@nequi.com.co',
  'alertasynotificaciones@notificacionesbancolombia.com',
  'alertasynotificaciones@an.notificacionesbancolombia.com',
  'alertasynotificaciones@bancolombia.com.co',
  'notificaciones@bancolombia.com.co',
];

const CANDIDATOS_NAVEGADOR = [
  'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe',
  'C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe',
  'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe',
  'C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe',
  '/usr/bin/google-chrome',
  '/usr/bin/chromium',
  '/usr/bin/chromium-browser',
];

/**
 * Parsea un archivo .env simple (KEY=VALUE, comillas simples o dobles, comentarios #)
 * sin ejecutar código ni depender de librerías externas.
 */
export function parsearContenidoEnv(contenido) {
  const resultado = {};
  if (!contenido) return resultado;

  for (const lineaCruda of contenido.split(/\r?\n/)) {
    const linea = lineaCruda.trim();
    if (!linea || linea.startsWith('#')) continue;
    const indiceIgual = linea.indexOf('=');
    if (indiceIgual <= 0) continue;

    const clave = linea.slice(0, indiceIgual).trim();
    let valor = linea.slice(indiceIgual + 1).trim();
    if (
      (valor.startsWith('"') && valor.endsWith('"') && valor.length >= 2) ||
      (valor.startsWith("'") && valor.endsWith("'") && valor.length >= 2)
    ) {
      valor = valor.slice(1, -1);
    }
    resultado[clave] = valor;
  }
  return resultado;
}

function leerEnteroEnRango(valorCrudo, defecto, min, max) {
  if (valorCrudo === undefined || valorCrudo === null || String(valorCrudo).trim() === '') {
    return defecto;
  }
  const numero = Number.parseInt(String(valorCrudo).trim(), 10);
  if (!Number.isFinite(numero) || numero < min || numero > max) {
    return defecto;
  }
  return numero;
}

function leerBooleano(valorCrudo, defecto) {
  if (valorCrudo === undefined || valorCrudo === null || String(valorCrudo).trim() === '') {
    return defecto;
  }
  const norm = String(valorCrudo).trim().toLowerCase();
  if (norm === 'true' || norm === '1' || norm === 'si' || norm === 'sí') return true;
  if (norm === 'false' || norm === '0' || norm === 'no') return false;
  return defecto;
}

function resolverNavegador(chromeBinConfigurado) {
  const candidatos = [chromeBinConfigurado, ...CANDIDATOS_NAVEGADOR].filter(Boolean);
  for (const candidato of candidatos) {
    try {
      if (fs.existsSync(candidato)) {
        return candidato;
      }
    } catch {
      // Ignorar ruta inaccesible
    }
  }
  return '';
}

function resolverDataDir(dataDirConfigurado) {
  if (dataDirConfigurado && dataDirConfigurado.trim()) {
    return path.resolve(dataDirConfigurado.trim());
  }
  if (process.platform === 'win32') {
    const baseLocal = process.env.LOCALAPPDATA || path.join(os.homedir(), 'AppData', 'Local');
    return path.join(baseLocal, 'TorneosFlash', 'agente-local');
  }
  return path.join(os.homedir(), '.torneosflash', 'agente-local');
}

function parsearListaRemitentes(valorCrudo) {
  if (!valorCrudo || !String(valorCrudo).trim()) {
    return [...REMITENTES_IMAP_DEFECTO];
  }
  const lista = String(valorCrudo)
    .split(',')
    .map((item) => item.trim().toLowerCase())
    .filter((item) => item.includes('@'));
  return lista.length > 0 ? [...new Set(lista)] : [...REMITENTES_IMAP_DEFECTO];
}

function normalizarImapPass(imapHost, imapPassCruda) {
  const pass = String(imapPassCruda ?? '');
  if (!pass) return '';
  if (
    String(imapHost || '').trim().toLowerCase().endsWith('gmail.com') &&
    /^[A-Za-z0-9]{4}(?:\s+[A-Za-z0-9]{4}){3}$/.test(pass.trim())
  ) {
    return pass.replace(/\s+/g, '');
  }
  return pass;
}

/**
 * Carga y valida toda la configuración del agente local.
 * Prioridad: envOverrides > process.env > archivo .env local > defaults seguros.
 */
export function cargarConfiguracion(envOverrides = null, opciones = {}) {
  const rutaEnv = opciones.rutaEnv === undefined ? RUTA_ENV_LOCAL : opciones.rutaEnv;
  let desdeArchivo = {};
  if (rutaEnv && fs.existsSync(rutaEnv)) {
    desdeArchivo = parsearContenidoEnv(fs.readFileSync(rutaEnv, 'utf8'));
  }

  const combinado = {
    ...desdeArchivo,
    ...(opciones.ignorarProcessEnv ? {} : process.env),
    ...(envOverrides || {}),
  };

  const agenteDataDir = resolverDataDir(combinado.AGENTE_DATA_DIR);
  const runtimeDir = path.join(agenteDataDir, 'runtime');
  const sesionWhatsappDir = path.join(agenteDataDir, 'sesion-whatsapp');

  const teclaMinMs = leerEnteroEnRango(combinado.WHATSAPP_TECLA_MIN_MS, 55, 10, 1000);
  const teclaMaxBruto = leerEnteroEnRango(combinado.WHATSAPP_TECLA_MAX_MS, 140, 10, 2000);
  const teclaMaxMs = Math.max(teclaMinMs, teclaMaxBruto);

  const rutaReglas = combinado.AGENTE_REGLAS_PATH && combinado.AGENTE_REGLAS_PATH.trim()
    ? path.resolve(combinado.AGENTE_REGLAS_PATH.trim())
    : RUTA_REGLAS_DEFECTO;

  const imapHost = (combinado.IMAP_HOST || 'imap.gmail.com').trim();

  return {
    agenteDataDir,
    runtimeDir,
    sesionWhatsappDir,
    rutaReglas,
    imapHost,
    imapPort: leerEnteroEnRango(combinado.IMAP_PORT, 993, 1, 65535),
    imapUser: (combinado.IMAP_USER || '').trim(),
    imapPass: normalizarImapPass(imapHost, combinado.IMAP_PASS),
    imapMailbox: (combinado.IMAP_MAILBOX || 'INBOX').trim() || 'INBOX',
    imapPollSegundos: leerEnteroEnRango(combinado.IMAP_POLL_SEGUNDOS, 20, 5, 3600),
    imapExigirDkimSpf: leerBooleano(combinado.IMAP_REQUIRE_DKIM_SPF, true),
    imapUsarCaSistema: leerBooleano(combinado.IMAP_USE_SYSTEM_CA, true),
    imapRemitentesPermitidos: parsearListaRemitentes(combinado.IMAP_ALLOWED_SENDERS),
    whatsappGrupoObjetivo: (combinado.WHATSAPP_GRUPO_OBJETIVO || '').trim(),
    whatsappNombrePropio: (combinado.WHATSAPP_NOMBRE_PROPIO || '').trim(),
    whatsappVistaCelular: leerBooleano(combinado.WHATSAPP_VISTA_CELULAR, true),
    whatsappViewportAncho: leerEnteroEnRango(combinado.WHATSAPP_VIEWPORT_ANCHO, 500, 360, 900),
    whatsappViewportAlto: leerEnteroEnRango(combinado.WHATSAPP_VIEWPORT_ALTO, 740, 420, 1600),
    whatsappDebounceMs: leerEnteroEnRango(combinado.WHATSAPP_DEBOUNCE_MS, 4500, 500, 60000),
    whatsappCooldownSegundos: leerEnteroEnRango(combinado.WHATSAPP_COOLDOWN_SEGUNDOS, 12, 1, 3600),
    whatsappTeclaMinMs: teclaMinMs,
    whatsappTeclaMaxMs: teclaMaxMs,
    whatsappContextoMaxMensajes: leerEnteroEnRango(combinado.WHATSAPP_CONTEXTO_MAX, 15, 1, 50),
    whatsappSoloLectura: leerBooleano(combinado.WHATSAPP_SOLO_LECTURA, false),
    chromeBin: resolverNavegador((combinado.CHROME_BIN || '').trim()),
  };
}

export function enmascararCorreo(correo) {
  if (!correo || !correo.includes('@')) return '(no configurado)';
  const [local, dominio] = correo.split('@');
  if (local.length <= 2) return `${local[0] || '*'}***@${dominio}`;
  return `${local.slice(0, 2)}***@${dominio}`;
}

/**
 * Devuelve un resumen seguro para consola o diagnóstico (nunca expone contraseñas ni correo completo).
 */
export function resumenConfiguracionSegura(config) {
  return {
    imapConfigurado: Boolean(config.imapUser && config.imapPass),
    imapHost: config.imapHost,
    imapPort: config.imapPort,
    imapMailbox: config.imapMailbox,
    imapUsuario: enmascararCorreo(config.imapUser),
    imapPollSegundos: config.imapPollSegundos,
    imapExigirDkimSpf: config.imapExigirDkimSpf,
    imapUsarCaSistema: config.imapUsarCaSistema,
    imapRemitentesPermitidos: config.imapRemitentesPermitidos,
    whatsappGrupoObjetivo: config.whatsappGrupoObjetivo || '(sin definir)',
    whatsappNombrePropio: config.whatsappNombrePropio || '(autodetección)',
    whatsappVistaCelular: config.whatsappVistaCelular,
    whatsappViewport: `${config.whatsappViewportAncho}x${config.whatsappViewportAlto}`,
    whatsappDebounceMs: config.whatsappDebounceMs,
    whatsappCooldownSegundos: config.whatsappCooldownSegundos,
    whatsappTeclaRangoMs: `${config.whatsappTeclaMinMs}-${config.whatsappTeclaMaxMs}`,
    whatsappContextoMaxMensajes: config.whatsappContextoMaxMensajes,
    whatsappSoloLectura: config.whatsappSoloLectura,
    chromeDetectado: Boolean(config.chromeBin),
    chromeBin: config.chromeBin || '(no encontrado)',
    rutaReglas: config.rutaReglas,
    runtimeDir: config.runtimeDir,
    sesionWhatsappDir: config.sesionWhatsappDir,
  };
}
