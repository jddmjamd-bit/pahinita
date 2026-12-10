import fs from 'node:fs';
import { RUTA_REGLAS_DEFECTO } from './config.mjs';

const PALABRAS_CLAVE_PLATAFORMA = [
  'recarga',
  'recargar',
  'deposito',
  'depósito',
  'nequi',
  'bre-b',
  'breb',
  'llave',
  'wompi',
  'retiro',
  'retirar',
  'torneo',
  'reto',
  'partida',
  'jugar',
  'quien juega',
  'quién juega',
  'alguien pa',
  'como funciona',
  'cómo funciona',
  'registro',
  'registrar',
  'player tag',
  'tag',
  'token',
  'discord',
  'sorteo',
  'ranking',
  'leaderboard',
  'disputa',
  'admin',
  'bot',
  'ia',
  'asistente',
  'pagina',
  'página',
  'link',
  'enlace',
  'comision',
  'comisión',
  'premio',
  'referido',
  'clash',
];

const REGEX_VOCABULARIO_PROHIBIDO = /\b(apuesta\w*|apostar\w*|apostando|apostemos|apuesten)\b/i;

/**
 * Lee el archivo de reglas desde disco cada vez para reflejar ediciones sin reiniciar.
 */
export function cargarTextoReglas(rutaReglas = RUTA_REGLAS_DEFECTO) {
  if (!rutaReglas || !fs.existsSync(rutaReglas)) {
    return '';
  }
  return fs.readFileSync(rutaReglas, 'utf8');
}

/**
 * Filtro determinista previo (sin IA) para despertar a Antigravity solo cuando el lote
 * del grupo amerita análisis contextual, evitando consumir cuota en ruido o mensajes propios.
 */
export function evaluarPreFiltroWhatsapp(eventosNuevos) {
  const lista = Array.isArray(eventosNuevos) ? eventosNuevos : [];
  const eventosAjenos = lista.filter((ev) => ev && !ev.esPropio);
  if (eventosAjenos.length === 0) {
    return { despertarIa: false, razon: 'solo_mensajes_propios_o_vacio' };
  }

  if (eventosAjenos.some((ev) => ev.tipo === 'ingreso_miembro')) {
    return { despertarIa: true, razon: 'nuevo_miembro_en_grupo' };
  }

  for (const ev of eventosAjenos) {
    const texto = String(ev.texto || '').trim();
    if (!texto) continue;

    if (texto.includes('?') || texto.includes('¿')) {
      return { despertarIa: true, razon: 'pregunta_detectada' };
    }

    const textoLower = texto.toLowerCase();
    for (const palabra of PALABRAS_CLAVE_PLATAFORMA) {
      if (textoLower.includes(palabra)) {
        return { despertarIa: true, razon: `palabra_clave:${palabra}` };
      }
    }
  }

  return { despertarIa: false, razon: 'charla_casual_sin_trigger' };
}

/**
 * Convierte y valida un mensaje para que cumpla formato móvil de WhatsApp y vocabulario F5.
 */
export function normalizarMensajeParaWhatsappMovil(textoCrudo, opciones = {}) {
  const maxCaracteres = Number.isInteger(opciones.maxCaracteres) ? opciones.maxCaracteres : 650;
  let texto = String(textoCrudo ?? '')
    .replace(/\r\n/g, '\n')
    .replace(/\r/g, '\n')
    // Quitar etiquetas HTML pero conservar texto interior
    .replace(/<[^>]+>/g, '')
    // Quitar caracteres de control excepto \n y \t
    .replace(/[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]/g, '')
    // Convertir **negrita** Markdown a *negrita* nativo de WhatsApp
    .replace(/\*\*([^*\n]+)\*\*/g, '*$1*')
    // Limpiar espacios al final de cada línea
    .replace(/[ \t]+\n/g, '\n')
    // Evitar más de una línea en blanco seguida
    .replace(/\n{3,}/g, '\n\n')
    .trim();

  if (!texto) {
    throw new Error('El mensaje para WhatsApp está vacío tras sanitizar.');
  }

  if (REGEX_VOCABULARIO_PROHIBIDO.test(texto)) {
    throw new Error('El mensaje contiene vocabulario prohibido (apuesta/apostar). Usa reto, partida, torneo o monto.');
  }

  if (texto.length > maxCaracteres) {
    throw new Error(`El mensaje excede el límite móvil de ${maxCaracteres} caracteres (tiene ${texto.length}).`);
  }

  return texto;
}

/**
 * Divide un mensaje normalizado en líneas para escribirlas con Shift+Enter entre párrafos.
 */
export function dividirLineasParaTeclado(textoNormalizado) {
  return String(textoNormalizado ?? '').split('\n');
}
