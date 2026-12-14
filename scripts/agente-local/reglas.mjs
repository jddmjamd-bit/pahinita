import fs from 'node:fs';
import { RUTA_REGLAS_DEFECTO } from './config.mjs';

export const MAX_CARACTERES_WHATSAPP = 700;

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

function anchoGrafemaEstimado(grafema) {
  if (REGEX_TIENE_EMOJI.test(grafema)) return 2.35;
  if (/^[ \t.,:;¡!'"()¿?|\-_/]$/.test(grafema)) return 0.55;
  if (/^[ilíjI]$/.test(grafema)) return 0.55;
  if (/^[tfr]$/.test(grafema)) return 0.72;
  if (/^[mw]$/.test(grafema)) return 1.42;
  if (/^[MW]$/.test(grafema)) return 1.6;
  if (/^[A-ZÁÉÍÓÚÜÑ]$/.test(grafema)) return 1.18;
  return 1.0;
}

function tokenizarParaSimulacionMovil(linea) {
  const sinMarcadores = String(linea ?? '').replace(/@\{([^}\n]+)\}/g, '@$1');
  const tokens = [];
  let actual = '';

  for (const seg of SEGMENTADOR_GRAFEMAS.segment(sinMarcadores)) {
    const g = seg.segment;
    if (/\s/.test(g)) {
      if (actual) {
        tokens.push({ texto: actual, esEmoji: false });
        actual = '';
      }
      tokens.push({ texto: ' ', esEmoji: false, esEspacio: true });
    } else if (REGEX_TIENE_EMOJI.test(g)) {
      if (actual) {
        tokens.push({ texto: actual, esEmoji: false });
        actual = '';
      }
      tokens.push({ texto: g, esEmoji: true });
    } else {
      actual += g;
    }
  }
  if (actual) tokens.push({ texto: actual, esEmoji: false });
  return tokens;
}

function simularLineasEnAncho(linea, anchoMaximo) {
  const tokens = tokenizarParaSimulacionMovil(linea);
  if (tokens.length === 0) return [''];

  const lineas = [];
  let actualTexto = '';
  let actualAncho = 0;

  for (const tok of tokens) {
    if (tok.esEspacio && !actualTexto) continue;

    let anchoTok = 0;
    for (const seg of SEGMENTADOR_GRAFEMAS.segment(tok.texto)) {
      anchoTok += anchoGrafemaEstimado(seg.segment);
    }

    if (actualTexto && actualAncho + anchoTok > anchoMaximo) {
      lineas.push(actualTexto.trimEnd());
      if (tok.esEspacio) {
        actualTexto = '';
        actualAncho = 0;
      } else {
        actualTexto = tok.texto;
        actualAncho = anchoTok;
      }
    } else {
      actualTexto += tok.texto;
      actualAncho += anchoTok;
    }
  }
  if (actualTexto.trim()) {
    lineas.push(actualTexto.trimEnd());
  }
  return lineas;
}

/**
 * Verifica si algún párrafo o línea del mensaje deja un emoji solo (huérfano) al saltar a una línea nueva
 * en pantalla móvil (evaluando anchos típicos de WhatsApp celular).
 */
export function detectarLineasConEmojiHuerfano(textoCrudo, opciones = {}) {
  const anchos = Array.isArray(opciones.anchos)
    ? opciones.anchos
    : [21.0, 21.5, 22.0, 22.5, 23.0, 23.5, 24.0, 24.5, 25.0, 25.5, 26.0, 26.5];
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
