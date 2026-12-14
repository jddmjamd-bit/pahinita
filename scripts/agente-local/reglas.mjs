import fs from 'node:fs';
import { RUTA_REGLAS_DEFECTO } from './config.mjs';

export const MAX_CARACTERES_WHATSAPP = 700;
export const ANCHO_INTERIOR_BURBUJA_MOVIL_PX = 216;
export const ALTO_UTIL_CHAT_MOVIL_PX = 673;
export const MAX_PORCENTAJE_PANTALLA_MOVIL = 85;

const PALABRAS_CLAVE_PLATAFORMA = [
  'recarga',
  'recargar',
  'deposito',
  'depósito',
  'nequi',
  'bre-b',
  'breb',
  'llave',
  'retiro',
  'retirar',
  'torneo',
  'reto',
  'partida',
  '1v1',
  '1vs1',
  'rival',
  'revancha',
  'desquite',
  'busco',
  'jugar',
  'quien juega',
  'quién juega',
  'quien pa',
  'quién pa',
  'alguien pa',
  'gane',
  'gané',
  'perdi',
  'perdí',
  'gg',
  '@todos',
  '@all',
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
const REGEX_CONFIRMACION_CORTA = /^(?:yo|dale|acepto|de una|vamos|juguemos|listo|va|s[ií]|me le mido|jalo|entro|entremos|manda|mande|env[ií]a)$/i;

/**
 * Lee el archivo de reglas desde disco cada vez para reflejar ediciones sin reiniciar.
 */
export function cargarTextoReglas(rutaReglas = RUTA_REGLAS_DEFECTO) {
  if (!rutaReglas || !fs.existsSync(rutaReglas)) {
    return '';
  }
  return fs.readFileSync(rutaReglas, 'utf8');
}

export function esTextoDeRetoOPlataforma(textoCrudo) {
  const texto = String(textoCrudo ?? '').trim();
  if (!texto) return false;
  if (texto.includes('?') || texto.includes('¿')) return true;
  const lower = texto.toLowerCase();
  return PALABRAS_CLAVE_PLATAFORMA.some((palabra) => lower.includes(palabra));
}

function citaApuntaABotOPlataforma(respuestaA) {
  if (!respuestaA) return false;
  if (respuestaA.esPropio === true) return true;
  const autor = String(respuestaA.autorCitado || '').toLowerCase();
  if (/\b(yo|t[uú]|you|bot|admin|ultimate)\b/.test(autor)) return true;
  return esTextoDeRetoOPlataforma(respuestaA.textoCitado || '');
}

/**
 * Filtro determinista previo (sin IA) para despertar a Antigravity solo cuando el lote
 * del grupo amerita análisis contextual, evitando consumir cuota en stickers sueltos, ruido o mensajes propios.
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
    const esSticker = ev.tipo === 'sticker' || Boolean(ev.esSticker);
    const texto = String(ev.texto || '').trim();

    if ((esSticker || REGEX_CONFIRMACION_CORTA.test(texto)) && citaApuntaABotOPlataforma(ev.respuestaA)) {
      return { despertarIa: true, razon: 'respuesta_en_hilo_activo' };
    }

    if (esSticker || !texto) continue;

    if (texto.includes('?') || texto.includes('¿')) {
      return { despertarIa: true, razon: 'pregunta_detectada' };
    }

    const textoLower = texto.toLowerCase();
    for (const palabra of PALABRAS_CLAVE_PLATAFORMA) {
      if (textoLower.includes(palabra)) {
        return { despertarIa: true, razon: `palabra_clave:${palabra}` };
      }
    }

    if (ev.respuestaA && citaApuntaABotOPlataforma(ev.respuestaA)) {
      return { despertarIa: true, razon: 'respuesta_en_hilo_activo' };
    }
  }

  if (eventosAjenos.every((ev) => ev.tipo === 'sticker' || Boolean(ev.esSticker))) {
    return { despertarIa: false, razon: 'sticker_suelto_sin_contexto' };
  }

  return { despertarIa: false, razon: 'charla_casual_sin_trigger' };
}

function normalizarParaComparar(texto) {
  return String(texto ?? '')
    .toLowerCase()
    .replace(/\s+/g, ' ')
    .trim();
}

function coincideCitaConMensaje(respuestaA, candidato) {
  if (!respuestaA || !candidato) return false;
  const textoCita = normalizarParaComparar(respuestaA.textoCitado);
  const textoCand = normalizarParaComparar(candidato.texto);
  if (!textoCita || !textoCand) return false;

  const coincideTexto =
    textoCand === textoCita ||
    textoCand.startsWith(textoCita) ||
    (textoCita.length >= 16 && textoCand.includes(textoCita));
  if (!coincideTexto) return false;

  const autorCita = normalizarParaComparar(respuestaA.autorCitado);
  if (!autorCita) return true;
  if (candidato.esPropio && /\b(yo|t[uú]|you|bot|admin)\b/.test(autorCita)) return true;
  const autorCand = normalizarParaComparar(candidato.autor);
  return !autorCand || autorCand.includes(autorCita) || autorCita.includes(autorCand);
}

/**
 * Reconstruye únicamente la cadena de mensajes citados cuando algún evento responde a otro,
 * o devuelve `modoContexto: 'desde_cero'` cuando inicia un mensaje sin cita previa.
 */
export function construirContextoPorHilo(eventosLote, historialVisible = [], miembrosRecientes = []) {
  const lote = (Array.isArray(eventosLote) ? eventosLote : []).filter((ev) => ev && !ev.esPropio);
  const historial = Array.isArray(historialVisible) ? historialVisible : [];
  const recientes = (Array.isArray(miembrosRecientes) ? miembrosRecientes : [])
    .map((m) => String(m || '').trim())
    .filter(Boolean);

  const incluyeSticker = lote.some((ev) => ev.tipo === 'sticker' || Boolean(ev.esSticker));
  const autoresRecienUnidos = [];
  for (const ev of lote) {
    const autor = String(ev.autor || '').trim();
    if (!autor) continue;
    const autorNorm = normalizarParaComparar(autor);
    const esReciente = recientes.some((m) => {
      const mNorm = normalizarParaComparar(m);
      return mNorm && (autorNorm.includes(mNorm) || mNorm.includes(autorNorm));
    });
    if (esReciente && !autoresRecienUnidos.includes(autor)) {
      autoresRecienUnidos.push(autor);
    }
  }

  const eventosConCita = lote.filter(
    (ev) => ev.respuestaA && (ev.respuestaA.textoCitado || ev.respuestaA.autorCitado)
  );
  if (eventosConCita.length === 0) {
    return {
      modoContexto: 'desde_cero',
      hiloConversacion: [],
      autoresRecienUnidos,
      incluyeSticker,
    };
  }

  const nodosHilo = [];
  const clavesUsadas = new Set();
  const idsLote = new Set(lote.map((e) => e.id).filter(Boolean));

  for (const ev of eventosConCita) {
    const cadena = [];
    const indicesVisitados = new Set();
    let idxLimite = historial.length;
    if (ev.id) {
      const posActual = historial.findIndex((item) => item && item.id === ev.id);
      if (posActual !== -1) idxLimite = posActual;
    }

    let citaActual = ev.respuestaA;
    for (let salto = 0; salto < 8 && citaActual; salto += 1) {
      let idxHallado = -1;
      for (let i = idxLimite - 1; i >= 0; i -= 1) {
        if (indicesVisitados.has(i)) continue;
        const cand = historial[i];
        if (!cand || (cand.id && idsLote.has(cand.id))) continue;
        if (coincideCitaConMensaje(citaActual, cand)) {
          idxHallado = i;
          break;
        }
      }

      if (idxHallado === -1) {
        if (citaActual.textoCitado || citaActual.autorCitado) {
          cadena.unshift({
            autor: citaActual.autorCitado || 'Mensaje citado',
            esPropio: Boolean(citaActual.esPropio),
            tipo: 'mensaje_citado',
            hora: '',
            texto: citaActual.textoCitado || '',
            origenCita: true,
          });
        }
        break;
      }

      indicesVisitados.add(idxHallado);
      const encontrado = historial[idxHallado];
      cadena.unshift({
        id: encontrado.id || null,
        autor: encontrado.autor,
        esPropio: Boolean(encontrado.esPropio),
        tipo: encontrado.tipo || 'mensaje',
        hora: encontrado.hora || '',
        texto: encontrado.texto || '',
        origenCita: false,
      });
      idxLimite = idxHallado;
      citaActual = encontrado.respuestaA || null;
    }

    for (const nodo of cadena) {
      const clave = nodo.id ? `id:${nodo.id}` : `tx:${nodo.autor}|${nodo.texto}`;
      if (!clavesUsadas.has(clave)) {
        clavesUsadas.add(clave);
        nodosHilo.push(nodo);
      }
    }
  }

  return {
    modoContexto: 'hilo_respuesta',
    hiloConversacion: nodosHilo,
    autoresRecienUnidos,
    incluyeSticker,
  };
}

/**
 * Convierte y valida un mensaje para que cumpla formato móvil de WhatsApp (máx. 700 chars) y vocabulario F5.
 * Conserva marcadores @{Nombre} para que WhatsApp Web pueda abrir el popup de mención y calcula el largo visible.
 */
export function normalizarMensajeParaWhatsappMovil(textoCrudo, opciones = {}) {
  const maxCaracteres = Number.isInteger(opciones.maxCaracteres)
    ? opciones.maxCaracteres
    : MAX_CARACTERES_WHATSAPP;
  let texto = String(textoCrudo ?? '')
    .replace(/\r\n/g, '\n')
    .replace(/\r/g, '\n')
    .replace(/<[^>]+>/g, '')
    .replace(/[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]/g, '')
    .replace(/@\{\s*\}/g, '')
    .replace(/\*\*([^*\n]+)\*\*/g, '*$1*')
    .replace(/[ \t]+\n/g, '\n')
    .replace(/\n{3,}/g, '\n\n')
    .trim();

  if (!texto) {
    throw new Error('El mensaje para WhatsApp está vacío tras sanitizar.');
  }

  if (REGEX_VOCABULARIO_PROHIBIDO.test(texto)) {
    throw new Error('El mensaje contiene vocabulario prohibido (apuesta/apostar). Usa reto, partida, torneo o monto.');
  }

  const textoVisible = texto.replace(/@\{([^}\n]+)\}/g, '@$1');
  if (textoVisible.length > maxCaracteres) {
    throw new Error(
      `El mensaje excede el límite móvil de ${maxCaracteres} caracteres (tiene ${textoVisible.length}).`
    );
  }

  if (opciones.validarAlturaMovil) {
    const estimacion = estimarRenderMovilWhatsapp(texto, {
      maxPorcentajePantalla: opciones.maxPorcentajePantalla,
      anchoInteriorPx: opciones.anchoInteriorPx,
    });
    if (estimacion.excedePantallaMovil) {
      throw new Error(
        `El mensaje ocuparía ~${estimacion.porcentajePantallaMovil}% de la pantalla móvil ` +
        `(${estimacion.lineasTexto} líneas de texto${estimacion.incluyeEnlace ? ' + cuadro del enlace' : ''}, máx. permitido ${estimacion.maxPorcentajePantalla}%). ` +
        'Acorta párrafos u omite el enlace para no llenar la pantalla de los usuarios.'
      );
    }
  }

  if (opciones.validarEmojisHuerfanos) {
    const huerfanos = detectarLineasConEmojiHuerfano(texto);
    if (huerfanos.tieneHuerfanos) {
      const detalle = huerfanos.detalles[0];
      throw new Error(
        `El mensaje deja el emoji huérfano "${detalle.emojiHuerfano}" solo en una línea nueva. Muévelo al inicio del párrafo o acorta la frase.`
      );
    }
  }

  return texto;
}

/**
 * Separa una línea en segmentos de texto plano y menciones (@todos, @Nombre, @{Nombre Completo})
 * sin confundir direcciones de correo electrónico ni rutas con @ en medio de una palabra.
 */
export function extraerSegmentosConMenciones(linea) {
  const texto = String(linea ?? '');
  if (!texto) return [];

  const regex = /(^|[\s([{"'¿¡*_,;:])@(?:(\{([^}\n]+)\})|([A-Za-zÁÉÍÓÚÜÑáéíóúüñ0-9_+][A-Za-zÁÉÍÓÚÜÑáéíóúüñ0-9_+]{0,40}))/g;
  const segmentos = [];
  let ultimoIndice = 0;
  let match;

  while ((match = regex.exec(texto)) !== null) {
    const prefijo = match[1] || '';
    const inicioMencion = match.index + prefijo.length;

    if (inicioMencion > ultimoIndice) {
      segmentos.push({ tipo: 'texto', valor: texto.slice(ultimoIndice, inicioMencion) });
    }

    const consulta = (match[3] || match[4] || '').trim();
    if (consulta) {
      segmentos.push({
        tipo: 'mencion',
        consulta,
        textoFallback: `@${consulta}`,
      });
    } else {
      segmentos.push({ tipo: 'texto', valor: texto.slice(inicioMencion, regex.lastIndex) });
    }
    ultimoIndice = regex.lastIndex;
  }

  if (ultimoIndice < texto.length) {
    segmentos.push({ tipo: 'texto', valor: texto.slice(ultimoIndice) });
  }

  return segmentos;
}

/**
 * Divide un mensaje normalizado en líneas para escribirlas con Shift+Enter entre párrafos.
 */
export function dividirLineasParaTeclado(textoNormalizado) {
  return String(textoNormalizado ?? '').split('\n');
}

const SEGMENTADOR_GRAFEMAS = new Intl.Segmenter('es', { granularity: 'grapheme' });
const REGEX_SOLO_EMOJI_O_ESPACIO = /^[\s\p{Extended_Pictographic}\uFE0F\u200D\u20E30-9#*]+$/u;
const REGEX_TIENE_EMOJI = /[\p{Extended_Pictographic}\u20E3]/u;
const REGEX_TIENE_LETRA_O_DIGITO = /[A-Za-zÁÉÍÓÚÜÑáéíóúüñ0-9]/;
const ALTO_LINEA_ROBOTO_PX = 16 * 1.36;
const ALTO_PREVIEW_ENLACE_PX = 64;
const PADDING_BURBUJA_VERTICAL_PX = 26;
const ANCHOS_SIMULACION_MOVIL_DEFECTO = [200, 204, 208, 212, 216, 220, 224, 228];

const ANCHOS_ROBOTO_16PX = {
  ' ': 3.97, '.': 4.22, ',': 3.15, ':': 3.88, ';': 3.38, '!': 4.13, '¡': 3.91,
  '?': 7.56, '¿': 7.58, '(': 5.48, ')': 5.57, '"': 5.13, "'": 2.8, '-': 4.42,
  '_': 7.22, '/': 6.6, '|': 3.91, '$': 8.99, '@': 14.37, '%': 11.72, '*': 6.89,
  '+': 9.08, '#': 9.85,
  a: 8.7, b: 8.98, c: 8.38, d: 9.02, e: 8.48, f: 5.56, g: 8.98, h: 8.81,
  i: 3.89, j: 3.83, k: 8.11, l: 3.89, m: 14.03, n: 8.84, o: 9.13, p: 8.98,
  q: 9.09, r: 5.42, s: 8.26, t: 5.23, u: 8.82, v: 7.75, w: 12.02, x: 7.94,
  y: 7.57, z: 7.94, 'á': 8.7, 'é': 8.48, 'í': 3.96, 'ó': 9.13, 'ú': 8.82,
  'ü': 8.82, 'ñ': 8.84,
  A: 10.44, B: 9.97, C: 10.41, D: 10.5, E: 9.09, F: 8.84, G: 10.9, H: 11.41,
  I: 4.35, J: 8.83, K: 10.04, L: 8.62, M: 13.97, N: 11.41, O: 11.01, P: 10.09,
  Q: 11.01, R: 9.86, S: 9.5, T: 9.55, U: 10.38, V: 10.19, W: 14.2, X: 10.03,
  Y: 9.61, Z: 9.59, 'Á': 10.44, 'É': 9.09, 'Í': 4.35, 'Ó': 11.01, 'Ú': 10.38,
  'Ü': 10.38, 'Ñ': 11.41,
};

function anchoGrafemaRobotoPx(grafema, enNegrita = false) {
  if (REGEX_TIENE_EMOJI.test(grafema)) return 20.0;
  let base = ANCHOS_ROBOTO_16PX[grafema];
  if (base === undefined) {
    base = /^[0-9]$/.test(grafema) ? 8.99 : (/^[A-ZÁÉÍÓÚÜÑ]$/.test(grafema) ? 10.4 : 8.7);
  }
  return enNegrita ? base * 1.02 : base;
}

function preprocesarLineaMovil(linea) {
  return String(linea ?? '')
    .replace(/@\{([^}\n]+)\}/g, '@$1')
    .replace(/(^|[\s([{"'¿¡*_,;:])@all\b/gi, '$1@todos');
}

function parsearGrafemasConEstilo(linea) {
  const pre = preprocesarLineaMovil(linea);
  const tramos = pre.split(/(\*[^*\n]+\*)/g);
  const salida = [];

  for (const tramo of tramos) {
    if (!tramo) continue;
    const esNegrita = tramo.length >= 3 && tramo.startsWith('*') && tramo.endsWith('*');
    const contenido = esNegrita ? tramo.slice(1, -1) : tramo;
    for (const seg of SEGMENTADOR_GRAFEMAS.segment(contenido)) {
      const g = seg.segment;
      salida.push({
        grafema: g,
        enNegrita: esNegrita && !REGEX_TIENE_EMOJI.test(g),
        esEmoji: REGEX_TIENE_EMOJI.test(g),
        esEspacio: /\s/.test(g),
        anchoPx: anchoGrafemaRobotoPx(g, esNegrita),
      });
    }
  }
  return salida;
}

function tokenizarParaSimulacionMovil(linea) {
  const grafemas = parsearGrafemasConEstilo(linea);
  const tokens = [];
  let actualTexto = '';
  let actualUnidades = [];

  const vaciarPalabra = () => {
    if (!actualTexto) return;
    tokens.push({ texto: actualTexto, unidades: actualUnidades, esEmoji: false, esEspacio: false });
    actualTexto = '';
    actualUnidades = [];
  };

  for (let i = 0; i < grafemas.length; i += 1) {
    const item = grafemas[i];
    if (item.esEspacio) {
      vaciarPalabra();
      tokens.push({ texto: ' ', unidades: [item], esEmoji: false, esEspacio: true });
      continue;
    }
    if (item.esEmoji) {
      vaciarPalabra();
      tokens.push({ texto: item.grafema, unidades: [item], esEmoji: true, esEspacio: false });
      continue;
    }

    actualTexto += item.grafema;
    actualUnidades.push(item);

    const siguiente = grafemas[i + 1];
    const siguePalabra = Boolean(siguiente && !siguiente.esEspacio && !siguiente.esEmoji);
    if (
      siguePalabra &&
      (item.grafema === '-' || (item.grafema === '/' && siguiente.grafema !== '/'))
    ) {
      vaciarPalabra();
    }
  }
  vaciarPalabra();
  return tokens;
}

function dividirTokenSiExcede(tok, anchoMaxPx) {
  const anchoTotal = tok.unidades.reduce((acc, u) => acc + u.anchoPx, 0);
  if (anchoTotal <= anchoMaxPx || tok.unidades.length <= 1) {
    return [{ texto: tok.texto, anchoPx: anchoTotal, esEmoji: tok.esEmoji, esEspacio: tok.esEspacio }];
  }

  const piezas = [];
  let segTexto = '';
  let segAncho = 0;
  for (const u of tok.unidades) {
    if (segTexto && segAncho + u.anchoPx > anchoMaxPx) {
      piezas.push({ texto: segTexto, anchoPx: segAncho, esEmoji: false, esEspacio: false });
      segTexto = u.grafema;
      segAncho = u.anchoPx;
    } else {
      segTexto += u.grafema;
      segAncho += u.anchoPx;
    }
  }
  if (segTexto) {
    piezas.push({ texto: segTexto, anchoPx: segAncho, esEmoji: false, esEspacio: false });
  }
  return piezas;
}

function simularLineasEnAncho(linea, anchoMaximoPx) {
  const tokens = tokenizarParaSimulacionMovil(linea);
  if (tokens.length === 0) return [''];

  const piezas = [];
  for (const tok of tokens) {
    if (tok.esEspacio) {
      const ancho = tok.unidades.reduce((acc, u) => acc + u.anchoPx, 0);
      piezas.push({ texto: ' ', anchoPx: ancho, esEmoji: false, esEspacio: true });
    } else {
      piezas.push(...dividirTokenSiExcede(tok, anchoMaximoPx));
    }
  }

  const lineas = [];
  let actualTexto = '';
  let actualAncho = 0;

  for (const pieza of piezas) {
    if (pieza.esEspacio && !actualTexto) continue;

    if (actualTexto && actualAncho + pieza.anchoPx > anchoMaximoPx) {
      lineas.push(actualTexto.trimEnd());
      if (pieza.esEspacio) {
        actualTexto = '';
        actualAncho = 0;
      } else {
        actualTexto = pieza.texto;
        actualAncho = pieza.anchoPx;
      }
    } else {
      actualTexto += pieza.texto;
      actualAncho += pieza.anchoPx;
    }
  }
  if (actualTexto.trim()) {
    lineas.push(actualTexto.trimEnd());
  }
  return lineas.length > 0 ? lineas : [''];
}

/**
 * Simula el render real en WhatsApp móvil (Roboto 16px, emojis 19.5px, burbuja interior 212px
 * y tarjeta superior del enlace si existe URL) para estimar líneas y % de pantalla ocupado.
 */
export function estimarRenderMovilWhatsapp(textoCrudo, opciones = {}) {
  const anchoInteriorPx = Number.isFinite(opciones.anchoInteriorPx) && opciones.anchoInteriorPx > 80
    ? opciones.anchoInteriorPx
    : ANCHO_INTERIOR_BURBUJA_MOVIL_PX;
  const maxPorcentajePantalla = Number.isInteger(opciones.maxPorcentajePantalla)
    ? opciones.maxPorcentajePantalla
    : MAX_PORCENTAJE_PANTALLA_MOVIL;

  const texto = String(textoCrudo ?? '')
    .replace(/\r\n/g, '\n')
    .replace(/\r/g, '\n')
    .trim();
  const textoVisible = texto.replace(/@\{([^}\n]+)\}/g, '@$1');
  const incluyeEnlace = /https?:\/\//i.test(textoVisible);

  const lineasRenderizadas = [];
  if (texto) {
    for (const linea of texto.split('\n')) {
      const limpio = linea.trim();
      if (!limpio) {
        lineasRenderizadas.push('');
      } else {
        lineasRenderizadas.push(...simularLineasEnAncho(limpio, anchoInteriorPx));
      }
    }
  }

  const lineasTexto = lineasRenderizadas.length;
  const lineasEquivalentesEnlace = incluyeEnlace ? 3 : 0;
  const lineasVisualesTotales = lineasTexto + lineasEquivalentesEnlace + 1;
  const altoBurbujaPx = texto
    ? Math.round(
      lineasTexto * ALTO_LINEA_ROBOTO_PX +
      (incluyeEnlace ? ALTO_PREVIEW_ENLACE_PX : 0) +
      PADDING_BURBUJA_VERTICAL_PX
    )
    : 0;
  const porcentajePantallaMovil = Math.round((altoBurbujaPx / ALTO_UTIL_CHAT_MOVIL_PX) * 100);

  return {
    caracteresVisibles: textoVisible.length,
    anchoInteriorPx,
    incluyeEnlace,
    lineasTexto,
    lineasEquivalentesEnlace,
    lineasVisualesTotales,
    altoBurbujaPx,
    porcentajePantallaMovil,
    maxPorcentajePantalla,
    excedePantallaMovil: porcentajePantallaMovil > maxPorcentajePantalla,
    emojisHuerfanos: detectarLineasConEmojiHuerfano(texto),
    lineasRenderizadas,
  };
}

/**
 * Verifica si algún párrafo o línea del mensaje deja un emoji solo (huérfano) al saltar a una línea nueva
 * en pantalla móvil (evaluando anchos reales en píxeles de WhatsApp Roboto celular).
 */
export function detectarLineasConEmojiHuerfano(textoCrudo, opciones = {}) {
  const anchos = Array.isArray(opciones.anchos)
    ? opciones.anchos.map((a) => (a < 60 ? Math.round(a * 8.8) : a))
    : ANCHOS_SIMULACION_MOVIL_DEFECTO;
  const lineasEntrada = String(textoCrudo ?? '').split(/\r?\n/);
  const detalles = [];
  const vistas = new Set();

  for (const parrafo of lineasEntrada) {
    const limpio = parrafo.trim();
    if (!limpio) continue;
    // Ignorar líneas que intencionalmente solo son divisores o texto sin emojis
    if (!REGEX_TIENE_EMOJI.test(limpio) || !REGEX_TIENE_LETRA_O_DIGITO.test(limpio)) continue;

    for (const ancho of anchos) {
      const envueltas = simularLineasEnAncho(limpio, ancho);
      if (envueltas.length < 2) continue;
      const ultima = envueltas[envueltas.length - 1].trim();
      if (ultima && REGEX_TIENE_EMOJI.test(ultima) && !REGEX_TIENE_LETRA_O_DIGITO.test(ultima) && REGEX_SOLO_EMOJI_O_ESPACIO.test(ultima)) {
        const clave = `${limpio}|${ultima}`;
        if (!vistas.has(clave)) {
          vistas.add(clave);
          detalles.push({
            parrafo: limpio,
            emojiHuerfano: ultima,
            lineasEstimadas: envueltas.length,
            anchoDetectado: ancho,
          });
        }
        break;
      }
    }
  }

  return {
    tieneHuerfanos: detalles.length > 0,
    detalles,
  };
}
