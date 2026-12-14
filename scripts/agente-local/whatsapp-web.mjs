import fs from 'node:fs';
import { createRequire } from 'node:module';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  MAX_CARACTERES_WHATSAPP,
  construirContextoPorHilo,
  dividirLineasParaTeclado,
  evaluarPreFiltroWhatsapp,
  extraerSegmentosConMenciones,
  normalizarMensajeParaWhatsappMovil,
} from './reglas.mjs';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

const REGEX_INGRESO_SISTEMA = /(?:se uni[oó] usando|a[ñn]adi[oó] a|joined using|was added|\badded\b)/i;
const SEGMENTADOR_GRAFEMAS = new Intl.Segmenter('es', { granularity: 'grapheme' });

function esperar(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function enteroAleatorio(min, max) {
  if (max <= min) return min;
  return Math.floor(Math.random() * (max - min + 1)) + min;
}

export function cargarPlaywrightCore() {
  const pkgFrontend = path.resolve(__dirname, '../../frontend/package.json');
  if (!fs.existsSync(pkgFrontend)) {
    throw new Error('No se encontró frontend/package.json para resolver playwright-core.');
  }
  const requireDesdeFrontend = createRequire(pkgFrontend);
  return requireDesdeFrontend('playwright-core');
}

export function extraerGrafemasParaTeclado(texto) {
  return Array.from(SEGMENTADOR_GRAFEMAS.segment(String(texto ?? '')), (seg) => seg.segment);
}

export function extraerNombresDeAvisoIngreso(textoSistema) {
  const texto = String(textoSistema ?? '').replace(/\s+/g, ' ').trim();
  if (!texto) return [];

  let bruto = '';
  const mUnio = /^(.+?)\s+(?:se uni[oó]\b|joined\b)/i.exec(texto);
  if (mUnio) {
    bruto = mUnio[1];
  } else {
    const mAnadio = /\b(?:a[ñn]adi[oó] a|added)\s+(.+?)(?:\s+al grupo|\s+to the group|$)/i.exec(texto);
    if (mAnadio) bruto = mAnadio[1];
  }

  if (!bruto) return [];
  return bruto
    .split(/\s*(?:,|\by\b|\band\b)\s*/i)
    .map((s) => s.replace(/^a\s+/i, '').trim())
    .filter((s) => s.length >= 2 && s.length <= 60);
}

async function escribirTextoHumano(page, texto, minMs, maxMs) {
  const grafemas = extraerGrafemasParaTeclado(texto);
  for (const grafema of grafemas) {
    const cp = grafema.codePointAt(0) || 0;
    if (grafema.length === 1 && cp < 0x10000) {
      await page.keyboard.type(grafema, { delay: 0 });
    } else {
      await page.keyboard.insertText(grafema);
    }

    let pausa = enteroAleatorio(minMs, maxMs);
    if (/[.,!?;:]/.test(grafema)) {
      pausa += enteroAleatorio(80, 190);
    }
    await esperar(pausa);
  }
}

async function intentarSeleccionarMencionPopup(page, consulta) {
  await esperar(enteroAleatorio(320, 450));
  return page.evaluate((objetivo) => {
    const norm = (str) =>
      String(str || '')
        .normalize('NFD')
        .replace(/[\u0300-\u036f]/g, '')
        .toLowerCase()
        .trim();

    const meta = norm(objetivo);
    if (!meta) return false;

    const contenedores = document.querySelectorAll(
      'div[role="listbox"], [data-testid*="mention" i], [data-testid="mentions-list"]'
    );
    const opciones = [];
    for (const cont of contenedores) {
      const style = window.getComputedStyle(cont);
      if (style.display === 'none' || style.visibility === 'hidden') continue;
      for (const item of cont.querySelectorAll('[role="option"], [role="listitem"], button, li')) {
        const rect = item.getBoundingClientRect();
        if (rect.width > 0 && rect.height > 0) {
          opciones.push(item);
        }
      }
    }
    if (opciones.length === 0) return false;

    const esTodos = meta === 'todos' || meta === 'all' || meta === 'everyone';
    let elegido = null;
    for (const op of opciones) {
      const txt = norm(op.innerText || op.textContent);
      if (!txt) continue;
      if (esTodos && (txt.includes('todos') || txt.includes('everyone') || txt.startsWith('all'))) {
        elegido = op;
        break;
      }
      if (!esTodos && (txt === meta || txt.startsWith(meta) || txt.includes(meta))) {
        elegido = op;
        break;
      }
    }

    if (!elegido) return false;
    elegido.click();
    return true;
  }, consulta);
}

/**
 * Redimensiona la ventana real del navegador (desmaximizándola si quedó maximizada en Preferences)
 * para ajustarla al alto pedido sin salirse del área visible del monitor ni ocultar el pie del chat.
 */
export async function ajustarVentanaNavegador(contexto, page, { ancho = 300, alto = 820 } = {}) {
  let cdp = null;
  try {
    cdp = await contexto.newCDPSession(page);
    const { windowId, bounds } = await cdp.send('Browser.getWindowForTarget');
    if (!windowId) return null;

    if (bounds?.windowState && bounds.windowState !== 'normal') {
      await cdp.send('Browser.setWindowBounds', {
        windowId,
        bounds: { windowState: 'normal' },
      });
      await esperar(90);
    }

    const metricas = await page.evaluate(() => ({
      availW: window.screen?.availWidth || 1536,
      availH: window.screen?.availHeight || 816,
      availLeft: window.screen?.availLeft || 0,
      availTop: window.screen?.availTop || 0,
      outerW: window.outerWidth || 0,
      innerW: window.innerWidth || 0,
      outerH: window.outerHeight || 0,
      innerH: window.innerHeight || 0,
    }));

    const anchoNum = Number.isFinite(ancho) ? ancho : 300;
    const altoNum = Number.isFinite(alto) ? alto : 820;
    const frameW = metricas.outerW > metricas.innerW ? metricas.outerW - metricas.innerW : 16;
    const frameH = metricas.outerH > metricas.innerH ? metricas.outerH - metricas.innerH : 94;
    const maxInnerH = Math.max(360, metricas.availH - frameH);
    const escala = altoNum > maxInnerH ? maxInnerH / altoNum : 1;

    const outerWidth = Math.min(metricas.availW, Math.max(380, Math.round(anchoNum * escala) + frameW));
    const outerHeight = Math.min(metricas.availH, Math.max(420, Math.min(altoNum, maxInnerH) + frameH));

    const leftBase = Number.isFinite(bounds?.left) ? bounds.left : metricas.availLeft + 24;
    const topBase = Number.isFinite(bounds?.top) ? bounds.top : metricas.availTop + 12;
    const maxLeft = metricas.availLeft + Math.max(0, metricas.availW - outerWidth);
    const maxTop = metricas.availTop + Math.max(0, metricas.availH - outerHeight);
    const left = Math.min(Math.max(metricas.availLeft, leftBase), maxLeft);
    const top = Math.min(Math.max(metricas.availTop, topBase), maxTop);

    await cdp.send('Browser.setWindowBounds', {
      windowId,
      bounds: { left, top, width: outerWidth, height: outerHeight, windowState: 'normal' },
    });
    await esperar(60);
    return { left, top, outerWidth, outerHeight, escala };
  } catch {
    return null;
  } finally {
    if (cdp) {
      await cdp.detach().catch(() => { });
    }
  }
}

/**
 * Inyecta CSS local y auto-escala vertical en WhatsApp Web para ver la conversación con vista móvil
 * calibrada (300x820 por defecto, adaptándose al alto disponible sin recortar la caja de texto inferior).
 */
export async function configurarVistaCelular(page, activarPorDefecto = true, opciones = {}) {
  const anchoChat = Number.isInteger(opciones.anchoChat) ? opciones.anchoChat : 480;
  const altoObjetivo = Number.isInteger(opciones.altoObjetivo) ? opciones.altoObjetivo : 820;
  await page.evaluate(({ activar, maxAnchoChat, targetAlto }) => {
    const STYLE_ID = 'tf-vista-celular-style';
    const FONT_ID = 'tf-roboto-font';
    const BTN_ID = 'tf-vista-celular-btn';

    window.__tfConfigVistaCelular = { maxAnchoChat, altoObjetivo: targetAlto };

    if (!document.getElementById(FONT_ID)) {
      const link = document.createElement('link');
      link.id = FONT_ID;
      link.rel = 'stylesheet';
      link.href = 'https://fonts.googleapis.com/css2?family=Roboto:wght@400;500;700&display=swap';
      document.head.appendChild(link);
    }

    if (!document.getElementById(STYLE_ID)) {
      const style = document.createElement('style');
      style.id = STYLE_ID;
      style.textContent = `
        html.tf-vista-celular,
        html.tf-vista-celular body,
        html.tf-vista-celular #app,
        html.tf-vista-celular #app div:has(#main),
        html.tf-vista-celular #main {
          height: 100% !important;
          max-height: 100% !important;
          width: 100% !important;
          max-width: 100% !important;
          min-width: 0 !important;
          margin: 0 !important;
          overflow-x: hidden !important;
        }
        html.tf-vista-celular .tf-ocultar-lateral,
        html.tf-vista-celular #app:has(#main) #side,
        html.tf-vista-celular #app:has(#main) #pane-side,
        html.tf-vista-celular #app:has(#main) [aria-label="Lista de chats"],
        html.tf-vista-celular #app:has(#main) [aria-label="Chat list"] {
          display: none !important;
        }
        html.tf-vista-celular #main .copyable-text,
        html.tf-vista-celular #main .selectable-text {
          font-family: "Roboto Variable", Roboto, system-ui, -apple-system, sans-serif !important;
          font-size: 16px !important;
          line-height: 1.36 !important;
        }
        html.tf-vista-celular #main div:has(> div.copyable-text),
        html.tf-vista-celular #main .message-in > div,
        html.tf-vista-celular #main .message-out > div,
        html.tf-vista-celular #main [data-testid="msg-container"] {
          max-width: 233px !important;
          box-sizing: border-box !important;
        }
        html.tf-vista-celular #main div.copyable-text {
          max-width: 216px !important;
        }
        html.tf-vista-celular #main .tf-mencion-all-palabra {
          font-size: 0 !important;
        }
        html.tf-vista-celular #main .tf-mencion-all-palabra::after {
          content: 'todos';
          font-size: 16px !important;
        }
        html.tf-vista-celular #main .tf-mencion-all {
          font-size: 0 !important;
        }
        html.tf-vista-celular #main .tf-mencion-all::after {
          content: '@todos';
          font-size: 16px !important;
        }
        #${BTN_ID} {
          position: fixed;
          top: 64px;
          right: 10px;
          z-index: 999999;
          background: rgba(17, 27, 33, 0.86);
          color: #e9edef;
          border: 1px solid rgba(134, 150, 160, 0.35);
          border-radius: 999px;
          padding: 3px 9px;
          font-size: 11px;
          font-family: system-ui, sans-serif;
          cursor: pointer;
          opacity: 0.78;
        }
        #${BTN_ID}:hover {
          opacity: 1;
        }
      `;
      document.head.appendChild(style);
    }

    const marcarLaterales = () => {
      const main = document.querySelector('#main');
      if (!main) return;
      let cursor = main;
      for (let i = 0; i < 6 && cursor && cursor.id !== 'app'; i += 1) {
        let prev = cursor.previousElementSibling;
        while (prev) {
          prev.classList.add('tf-ocultar-lateral');
          prev = prev.previousElementSibling;
        }
        cursor = cursor.parentElement;
      }
    };

    const marcarMencionesTodos = () => {
      const main = document.querySelector('#main');
      if (!main) return;
      const limpiarBidi = (s) =>
        String(s || '')
          .replace(/[\u200B-\u200F\u202A-\u202E\u2066-\u2069]/g, '')
          .trim()
          .toLowerCase();
      const spans = main.querySelectorAll('.selectable-text span, .copyable-text span');
      for (const el of spans) {
        if (el.children.length > 0) continue;
        const txt = limpiarBidi(el.textContent);
        const parentTxt = limpiarBidi(el.parentElement?.textContent);
        const esPalabraAll = txt === 'all' && parentTxt === '@all';
        const esMencionCompleta = txt === '@all';
        el.classList.toggle('tf-mencion-all-palabra', esPalabraAll);
        el.classList.toggle('tf-mencion-all', esMencionCompleta);
      }
    };

    const aplicarEscalaAltura = () => {
      if (!document.documentElement.classList.contains('tf-vista-celular')) {
        document.documentElement.style.zoom = '';
        return;
      }
      const cfg = window.__tfConfigVistaCelular || { altoObjetivo: 820 };
      const innerH = window.innerHeight || cfg.altoObjetivo;
      if (cfg.altoObjetivo > innerH + 2) {
        const z = Math.max(0.45, Math.min(1, innerH / cfg.altoObjetivo));
        document.documentElement.style.zoom = z.toFixed(4);
      } else {
        document.documentElement.style.zoom = '';
      }
    };

    const actualizarClase = (activo) => {
      document.documentElement.classList.toggle('tf-vista-celular', Boolean(activo));
      if (activo) {
        marcarLaterales();
        marcarMencionesTodos();
      }
      aplicarEscalaAltura();
      const btn = document.getElementById(BTN_ID);
      if (btn) {
        btn.textContent = activo ? '📱 Vista celular' : '💻 Vista PC';
      }
    };

    if (!window.__tfResizeVistaCelularInstalado) {
      window.addEventListener('resize', aplicarEscalaAltura);
      window.__tfResizeVistaCelularInstalado = true;
    }

    if (!window.__tfObserverVistaCelularInstalado) {
      window.__tfObserverVistaCelularInstalado = true;
      let rafPendiente = 0;
      const obs = new MutationObserver(() => {
        if (!document.documentElement.classList.contains('tf-vista-celular')) return;
        if (rafPendiente) return;
        rafPendiente = window.requestAnimationFrame(() => {
          rafPendiente = 0;
          marcarLaterales();
          marcarMencionesTodos();
        });
      });
      if (document.body) {
        obs.observe(document.body, { childList: true, subtree: true });
      }
    }

    if (!document.getElementById(BTN_ID)) {
      const btn = document.createElement('button');
      btn.id = BTN_ID;
      btn.type = 'button';
      btn.title = 'Alternar vista celular o escritorio en esta ventana';
      btn.addEventListener('click', () => {
        const nuevo = !document.documentElement.classList.contains('tf-vista-celular');
        actualizarClase(nuevo);
      });
      document.body.appendChild(btn);
    }

    actualizarClase(activar);
  }, { activar: activarPorDefecto, maxAnchoChat: anchoChat, targetAlto: altoObjetivo });
}

/**
 * Escribe y envía un mensaje en la caja activa de WhatsApp Web carácter por carácter,
 * soportando menciones (@todos / @Nombre), Shift+Enter entre líneas y espera de Link Preview.
 */
export async function escribirYEnviarCaracterPorCaracter(page, textoCrudo, config) {
  const textoLimpio = normalizarMensajeParaWhatsappMovil(textoCrudo, {
    maxCaracteres: MAX_CARACTERES_WHATSAPP,
  });
  const selectoresCaja = [
    '#main footer div[contenteditable="true"][role="textbox"]',
    '#main footer div[contenteditable="true"][data-tab]',
    '#main footer div[contenteditable="true"]',
  ];

  let caja = null;
  for (const selector of selectoresCaja) {
    const loc = page.locator(selector).last();
    if ((await loc.count()) > 0 && (await loc.isVisible())) {
      caja = loc;
      break;
    }
  }
  if (!caja) {
    throw new Error('No se encontró la caja de escritura del grupo en WhatsApp Web.');
  }

  await caja.click();
  await esperar(enteroAleatorio(120, 260));

  const minMs = config?.whatsappTeclaMinMs ?? 55;
  const maxMs = config?.whatsappTeclaMaxMs ?? 140;
  const lineas = dividirLineasParaTeclado(textoLimpio);

  for (let i = 0; i < lineas.length; i += 1) {
    const segmentos = extraerSegmentosConMenciones(lineas[i]);
    let omitirEspacioInicial = false;

    for (const seg of segmentos) {
      if (seg.tipo === 'mencion') {
        await escribirTextoHumano(page, `@${seg.consulta}`, minMs, maxMs);
        const seleccionado = await intentarSeleccionarMencionPopup(page, seg.consulta);
        omitirEspacioInicial = Boolean(seleccionado);
        await esperar(enteroAleatorio(120, 220));
      } else {
        let valor = seg.valor;
        if (omitirEspacioInicial && valor.startsWith(' ')) {
          valor = valor.slice(1);
        }
        omitirEspacioInicial = false;
        if (valor) {
          await escribirTextoHumano(page, valor, minMs, maxMs);
        }
      }
    }

    if (i < lineas.length - 1) {
      await page.keyboard.down('Shift');
      await page.keyboard.press('Enter');
      await page.keyboard.up('Shift');
      await esperar(enteroAleatorio(130, 260));
    }
  }

  if (/https?:\/\//i.test(textoLimpio)) {
    await esperar(enteroAleatorio(950, 1300));
  } else {
    await esperar(enteroAleatorio(220, 420));
  }
  await page.keyboard.press('Enter');
}

/**
 * Extrae el estado actual de mensajes visibles, citas, stickers, scroll e ingresos en el chat #main abierto.
 */
async function leerSnapshotChat(page, nombrePropioConfig = '') {
  return page.evaluate(({ patronIngresoSource, nombrePropio }) => {
    const main = document.querySelector('#main');
    if (!main) return { chatAbierto: false, titulo: '', cercaDelFinal: true, items: [] };

    const extraerTextoConEmojis = (raiz) => {
      if (!raiz) return '';
      let out = '';
      const walk = (node) => {
        if (!node) return;
        if (node.nodeType === Node.TEXT_NODE) {
          out += node.nodeValue || '';
          return;
        }
        if (node.nodeType !== Node.ELEMENT_NODE) return;
        if (node.tagName === 'BR') {
          out += '\n';
          return;
        }
        if (node.tagName === 'IMG') {
          const alt = node.getAttribute('alt');
          if (alt) out += alt;
          return;
        }
        for (const child of node.childNodes) {
          walk(child);
        }
      };
      walk(raiz);
      return out.replace(/[ \t]+\n/g, '\n').trim();
    };

    const patronIngreso = new RegExp(patronIngresoSource, 'i');
    let titulo = '';
    const candidatosTitulo = main.querySelectorAll('header span[title], header span[dir="auto"]');
    for (const el of candidatosTitulo) {
      const candidato = (el.getAttribute('title') || el.textContent || '').trim();
      if (!candidato) continue;
      if (/haz clic aqu[ií]|click here for|toca para ver|tap here/i.test(candidato)) continue;
      if (candidato.includes(',') && /\+?\d/.test(candidato)) continue;
      titulo = candidato;
      break;
    }

    let cercaDelFinal = true;
    const scrollers = main.querySelectorAll('div[tabindex="-1"], div[role="application"], div');
    for (const sc of scrollers) {
      if (sc.clientHeight > 120 && sc.scrollHeight > sc.clientHeight + 20) {
        const cs = window.getComputedStyle(sc);
        if (cs.overflowY === 'auto' || cs.overflowY === 'scroll') {
          cercaDelFinal = sc.scrollHeight - sc.scrollTop - sc.clientHeight <= 180;
          break;
        }
      }
    }

    const mainRect = main.getBoundingClientRect();
    const nombrePropioNorm = (nombrePropio || '').trim().toLowerCase();

    const items = [];
    let ultimoIdReal = 'inicio';

    const filas = main.querySelectorAll('div[role="row"], div[data-id]');
    const nodosProcesados = new Set();

    for (const nodo of filas) {
      if (nodosProcesados.has(nodo)) continue;
      const conDataId = nodo.hasAttribute('data-id') ? nodo : nodo.querySelector('[data-id]');

      if (conDataId) {
        if (nodosProcesados.has(conDataId)) continue;
        nodosProcesados.add(nodo);
        nodosProcesados.add(conDataId);

        const dataId = conDataId.getAttribute('data-id') || '';
        if (!dataId) continue;
        ultimoIdReal = dataId;

        const bloqueCita =
          conDataId.querySelector(
            '[data-testid="quoted-message"], [aria-label*="Mensaje citado" i], [aria-label*="Quoted message" i]'
          ) ||
          conDataId.querySelector('.quoted-mention')?.closest('div[role="button"], div[tabindex]') ||
          conDataId.querySelector('.quoted-mention');

        let respuestaA = null;
        if (bloqueCita) {
          const textosCita = Array.from(
            bloqueCita.querySelectorAll('.selectable-text, .quoted-mention, span[dir="auto"]')
          )
            .map((el) => extraerTextoConEmojis(el))
            .filter(Boolean);

          const unicos = [];
          for (const t of textosCita) {
            if (!unicos.includes(t)) unicos.push(t);
          }

          let autorCitado = '';
          let textoCitado = '';
          if (unicos.length >= 2) {
            autorCitado = unicos[0];
            textoCitado = unicos.slice(1).join(' ').trim();
          } else if (unicos.length === 1) {
            textoCitado = unicos[0];
          }
          if (!textoCitado && bloqueCita.querySelector('img[alt*="Sticker" i], [data-testid*="sticker" i]')) {
            textoCitado = '[Sticker]';
          }
          if (textoCitado || autorCitado) {
            respuestaA = { autorCitado, textoCitado };
          }
        }

        const seleccionables = Array.from(
          conDataId.querySelectorAll('.copyable-text .selectable-text, .selectable-text')
        );
        const texto = seleccionables
          .filter((el) => {
            if (bloqueCita && bloqueCita.contains(el)) return false;
            if (el.closest('[data-testid*="link-preview" i], [aria-label*="Vista previa" i]')) return false;
            if (seleccionables.some((otro) => otro !== el && otro.contains(el))) return false;
            return true;
          })
          .map((el) => extraerTextoConEmojis(el))
          .filter(Boolean)
          .join('\n')
          .trim();

        const preEl = conDataId.querySelector('[data-pre-plain-text]');
        const prePlain = preEl?.getAttribute('data-pre-plain-text') || '';
        let autor = '';
        let hora = '';
        const matchPre = /^\[([^,\]]+)(?:,\s*[^\]]+)?\]\s*([^:]+):/.exec(prePlain);
        if (matchPre) {
          hora = matchPre[1].trim();
          autor = matchPre[2].trim();
        }
        if (!autor) {
          const autorEl = conDataId.querySelector('span[dir="auto"][aria-label], div[role="button"] span[dir="auto"]');
          if (autorEl && !(bloqueCita && bloqueCita.contains(autorEl))) {
            autor = (autorEl.textContent || '').trim();
          }
        }

        const bubbleEl =
          conDataId.querySelector('[data-testid="msg-container"], .message-in > div, .message-out > div') ||
          conDataId.querySelector('.copyable-text')?.parentElement;
        const bubbleRect = bubbleEl ? bubbleEl.getBoundingClientRect() : null;
        const alineadoDerecha = Boolean(
          bubbleRect &&
          mainRect.width > 0 &&
          bubbleRect.width > 0 &&
          bubbleRect.width < mainRect.width * 0.86 &&
          (mainRect.right - bubbleRect.right) + 12 < (bubbleRect.left - mainRect.left)
        );
        const tieneIconoEstadoPropio = Boolean(
          conDataId.querySelector(
            '[data-icon="msg-dblcheck"], [data-icon="msg-check"], [data-icon="msg-time"], [aria-label*="Leído" i], [aria-label*="Entregado" i], [aria-label*="Enviado" i], [aria-label*="Read" i], [aria-label*="Delivered" i], [aria-label*="Sent" i]'
          )
        );
        const coincideNombrePropio = Boolean(
          nombrePropioNorm && autor && autor.toLowerCase().includes(nombrePropioNorm)
        );
        const esPropio =
          dataId.startsWith('true_') ||
          Boolean(conDataId.closest('.message-out')) ||
          Boolean(conDataId.querySelector('.message-out')) ||
          conDataId.classList.contains('message-out') ||
          tieneIconoEstadoPropio ||
          alineadoDerecha ||
          coincideNombrePropio;

        const stickerEl = conDataId.querySelector(
          'img[alt*="Sticker" i], [data-testid*="sticker" i], [aria-label*="Sticker" i]'
        );
        const esStickerSinTexto = Boolean(stickerEl && !(bloqueCita && bloqueCita.contains(stickerEl)) && !texto);

        if (!texto && !esStickerSinTexto) continue;

        let textoFinal = texto;
        if (esStickerSinTexto) {
          const desc = (stickerEl.getAttribute('alt') || stickerEl.getAttribute('aria-label') || '').trim();
          textoFinal = desc && !/^sticker$/i.test(desc) ? `[Sticker: ${desc}]` : '[Sticker]';
        }

        items.push({
          id: dataId,
          tipo: esStickerSinTexto ? 'sticker' : 'mensaje',
          esSticker: esStickerSinTexto,
          esPropio,
          autor: esPropio ? 'Yo (Bot/Admin)' : autor || 'Miembro',
          hora,
          texto: textoFinal,
          respuestaA,
        });
      } else {
        nodosProcesados.add(nodo);
        const tieneBurbuja = nodo.querySelector('.message-in, .message-out, [data-id]');
        if (tieneBurbuja) continue;

        const textoSistema = (nodo.innerText || nodo.textContent || '').replace(/\s+/g, ' ').trim();
        if (!textoSistema || textoSistema.length > 220) continue;
        if (!patronIngreso.test(textoSistema)) continue;

        const idSistema = `sys:${ultimoIdReal}:${textoSistema}`;
        items.push({
          id: idSistema,
          tipo: 'ingreso_miembro',
          esPropio: false,
          autor: 'Sistema',
          hora: '',
          texto: textoSistema,
        });
      }
    }

    return { chatAbierto: true, titulo, cercaDelFinal, items };
  }, { patronIngresoSource: REGEX_INGRESO_SISTEMA.source, nombrePropio: nombrePropioConfig });
}

/**
 * Controlador de WhatsApp Web basado en Playwright + Chromium local y cola atómica con Antigravity.
 */
export class ControladorWhatsappWeb {
  constructor(config, cola, log = console.log) {
    this.config = config;
    this.cola = cola;
    this.log = log;
    this.contexto = null;
    this.page = null;
    this.detenido = false;
    this.idsVistos = new Set(cola.leerEstado().mensajesWhatsappProcesados || []);
    this.bufferDebounce = [];
    this.timerDebounce = null;
    this.grupoActual = '';
    this.sesionSembrada = false;
    this.miembrosRecienUnidos = new Map();
  }

  #dimensionesVentana() {
    return this.config.whatsappVistaCelular
      ? {
        ancho: this.config.whatsappViewportAncho || 300,
        alto: this.config.whatsappViewportAlto || 820,
      }
      : { ancho: 1200, alto: 860 };
  }

  async iniciar() {
    if (!this.config.chromeBin) {
      throw new Error('No se encontró Chrome o Edge instalado. Define CHROME_BIN en scripts/agente-local/.env.');
    }
    if (!this.config.whatsappGrupoObjetivo) {
      throw new Error('Falta WHATSAPP_GRUPO_OBJETIVO en scripts/agente-local/.env.');
    }

    const { chromium } = cargarPlaywrightCore();
    fs.mkdirSync(this.config.sesionWhatsappDir, { recursive: true });

    const dimensionesVentana = this.#dimensionesVentana();

    this.log(`🌐 Abriendo navegador local (${path.basename(this.config.chromeBin)}) con sesión persistente...`);
    this.contexto = await chromium.launchPersistentContext(this.config.sesionWhatsappDir, {
      executablePath: this.config.chromeBin,
      headless: false,
      viewport: null,
      args: ['--disable-blink-features=AutomationControlled'],
    });

    this.page = this.contexto.pages()[0] || (await this.contexto.newPage());
    await ajustarVentanaNavegador(this.contexto, this.page, dimensionesVentana);
    await this.page.goto('https://web.whatsapp.com', { waitUntil: 'domcontentloaded' });

    this.log('📱 Esperando sesión de WhatsApp Web (escanea el código QR si es la primera vez)...');
    await this.page.waitForSelector('#pane-side, div[role="textbox"]', { timeout: 0 });
    await configurarVistaCelular(this.page, this.config.whatsappVistaCelular, {
      altoObjetivo: dimensionesVentana.alto,
    });

    await this.#abrirGrupoObjetivo();
    await this.#instalarObservadorDom();

    const snapshotInicial = await leerSnapshotChat(this.page, this.config.whatsappNombrePropio);
    for (const item of snapshotInicial.items) {
      this.idsVistos.add(item.id);
      this.cola.registrarIdWhatsappProcesado(item.id);
      this.cola.registrarEventoHistorialWhatsapp({
        ...item,
        grupo: snapshotInicial.titulo || this.config.whatsappGrupoObjetivo,
        origen: 'historial_inicial',
        accionFiltro: item.esPropio ? 'propio' : 'historial_inicial',
      });
    }
    this.sesionSembrada = true;
    this.grupoActual = snapshotInicial.titulo || this.config.whatsappGrupoObjetivo;

    this.cola.actualizarEstadoWhatsapp({
      conectado: true,
      grupo: this.grupoActual,
      ultimoLatido: new Date().toISOString(),
      ultimoError: null,
    });
    this.log(`✅ WhatsApp Web conectado al grupo "${this.grupoActual}" (${snapshotInicial.items.length} mensajes previos indexados).`);

    this.#iniciarBucleTrabajo().catch((err) => {
      if (!this.detenido) {
        this.log(`❌ Error en bucle de WhatsApp Web: ${err.message}`);
        this.cola.actualizarEstadoWhatsapp({ conectado: false, ultimoError: err.message });
      }
    });
  }

  async #abrirGrupoObjetivo() {
    const objetivo = this.config.whatsappGrupoObjetivo;
    const escapado = objetivo.replace(/"/g, '\\"');
    const chatDirecto = this.page.locator(`#pane-side span[title="${escapado}"]`).first();
    if ((await chatDirecto.count()) > 0) {
      await chatDirecto.click();
    } else {
      const buscador = this.page.locator('#side div[contenteditable="true"][role="textbox"]').first();
      await buscador.waitFor({ state: 'visible', timeout: 30000 });
      await buscador.click();
      await buscador.fill(objetivo);
      await esperar(1200);

      const exactoTrasBuscar = this.page.locator(`#pane-side span[title="${escapado}"]`).first();
      if ((await exactoTrasBuscar.count()) > 0) {
        await exactoTrasBuscar.waitFor({ state: 'visible', timeout: 20000 });
        await exactoTrasBuscar.click();
      } else {
        const coincidenciaParcial = this.page.locator(`#pane-side span[title*="${escapado}"]`).first();
        await coincidenciaParcial.waitFor({ state: 'visible', timeout: 20000 });
        await coincidenciaParcial.click();
      }
    }

    await this.page.waitForSelector('#main', { timeout: 30000 });
    await configurarVistaCelular(this.page, this.config.whatsappVistaCelular, {
      altoObjetivo: this.#dimensionesVentana().alto,
    });
  }

  async #instalarObservadorDom() {
    try {
      await this.page.exposeFunction('__tfNotificarCambioChat', () => {
        if (!this.detenido) {
          this.#revisarNuevosMensajes().catch(() => { });
        }
      });
    } catch {
      // La función ya pudo quedar expuesta en la página
    }

    await this.page.evaluate(() => {
      const main = document.querySelector('#main');
      if (!main || main.dataset.tfObservado === '1') return;
      main.dataset.tfObservado = '1';

      const obs = new MutationObserver(() => {
        if (typeof window.__tfNotificarCambioChat === 'function') {
          window.__tfNotificarCambioChat();
        }
      });
      obs.observe(main, { childList: true, subtree: true });
    });
  }

  async #revisarNuevosMensajes() {
    if (!this.sesionSembrada || this.detenido || !this.page || this.page.isClosed()) return;
    const snapshot = await leerSnapshotChat(this.page, this.config.whatsappNombrePropio);
    if (!snapshot.chatAbierto) return;

    let ultimoIdxConocido = -1;
    for (let i = snapshot.items.length - 1; i >= 0; i -= 1) {
      if (this.idsVistos.has(snapshot.items[i].id)) {
        ultimoIdxConocido = i;
        break;
      }
    }

    const nuevos = [];
    const ahora = Date.now();
    for (let i = 0; i < snapshot.items.length; i += 1) {
      const item = snapshot.items[i];
      if (this.idsVistos.has(item.id)) continue;
      this.idsVistos.add(item.id);
      this.cola.registrarIdWhatsappProcesado(item.id);

      const esHistorialAntiguo =
        (ultimoIdxConocido !== -1 && i < ultimoIdxConocido) ||
        (ultimoIdxConocido === -1 && this.sesionSembrada && !snapshot.cercaDelFinal);

      this.cola.registrarEventoHistorialWhatsapp({
        ...item,
        grupo: this.grupoActual || snapshot.titulo || this.config.whatsappGrupoObjetivo,
        origen: esHistorialAntiguo ? 'historial_scroll' : 'tiempo_real',
        accionFiltro: item.esPropio
          ? 'propio'
          : (esHistorialAntiguo ? 'ignorado_scroll_antiguo' : 'en_evaluacion'),
      });

      if (esHistorialAntiguo) continue;

      if (item.tipo === 'ingreso_miembro') {
        for (const nombre of extraerNombresDeAvisoIngreso(item.texto)) {
          this.miembrosRecienUnidos.set(nombre, ahora);
        }
      }
      nuevos.push(item);
    }

    if (nuevos.length === 0) return;

    this.bufferDebounce.push(...nuevos);
    if (this.timerDebounce) clearTimeout(this.timerDebounce);
    this.timerDebounce = setTimeout(() => {
      this.#procesarLoteDebounce(snapshot.items).catch((err) => {
        this.log(`⚠️ Error procesando lote de WhatsApp: ${err.message}`);
      });
    }, this.config.whatsappDebounceMs);
  }

  async #procesarLoteDebounce(ultimosDelChat) {
    const lote = this.bufferDebounce.splice(0, this.bufferDebounce.length);
    if (lote.length === 0) return;

    const filtro = evaluarPreFiltroWhatsapp(lote);
    if (!filtro.despertarIa) {
      return;
    }

    const expiracionMs = 45 * 60 * 1000;
    const ahora = Date.now();
    for (const [nombre, ts] of this.miembrosRecienUnidos.entries()) {
      if (ahora - ts > expiracionMs) {
        this.miembrosRecienUnidos.delete(nombre);
      }
    }

    const contexto = construirContextoPorHilo(
      lote,
      ultimosDelChat || [],
      [...this.miembrosRecienUnidos.keys()]
    );

    const pendiente = this.cola.encolarPendiente({
      tipo: lote.some((e) => e.tipo === 'ingreso_miembro') ? 'whatsapp_ingreso' : 'whatsapp_mensajes',
      grupo: this.grupoActual || this.config.whatsappGrupoObjetivo,
      razonPreFiltro: filtro.razon,
      modoContexto: contexto.modoContexto,
      incluyeSticker: contexto.incluyeSticker,
      autoresRecienUnidos: contexto.autoresRecienUnidos,
      eventos: lote,
      hiloConversacion: contexto.hiloConversacion,
      contextoReciente: contexto.hiloConversacion,
      rutaReglas: this.config.rutaReglas,
    });

    this.log(
      `🔔 Nuevo pendiente para Antigravity [${pendiente.id}] (${filtro.razon} | ${contexto.modoContexto})`
    );
  }

  async #iniciarBucleTrabajo() {
    let ticks = 0;
    while (!this.detenido) {
      if (!this.page || this.page.isClosed()) {
        throw new Error('La ventana de WhatsApp Web fue cerrada.');
      }

      ticks += 1;
      // Barrido periódico de respaldo además del MutationObserver
      await this.#revisarNuevosMensajes();

      if (ticks % 15 === 0) {
        this.cola.actualizarEstadoWhatsapp({
          conectado: true,
          grupo: this.grupoActual,
          ultimoLatido: new Date().toISOString(),
        });
      }

      await this.#despacharColaEnvio();
      await esperar(1000);
    }
  }

  async #despacharColaEnvio() {
    const { respuestas, anuncios } = this.cola.obtenerPendientesDeEnvio();
    if (respuestas.length === 0 && anuncios.length === 0) return;

    if (this.config.whatsappSoloLectura) {
      return;
    }

    const estado = this.cola.leerEstado();
    const transcurridoMs = Date.now() - (estado.ultimoEnvioWhatsappEpochMs || 0);
    const cooldownMs = this.config.whatsappCooldownSegundos * 1000;
    if (transcurridoMs < cooldownMs) {
      return;
    }

    // Priorizar anuncios oficiales o la primera respuesta aprobada
    if (anuncios.length > 0) {
      const anuncio = anuncios[0];
      try {
        this.log(`📢 Escribiendo anuncio en grupo WhatsApp (${anuncio.id})...`);
        await escribirYEnviarCaracterPorCaracter(this.page, anuncio.mensaje, this.config);
        this.cola.marcarAnuncioEnviado(anuncio.id);
        this.log(`✅ Anuncio enviado a WhatsApp (${anuncio.id}).`);
      } catch (err) {
        this.cola.marcarAnuncioError(anuncio.id, err.message);
        this.log(`❌ Error enviando anuncio (${anuncio.id}): ${err.message}`);
      }
      return;
    }

    if (respuestas.length > 0) {
      const resp = respuestas[0];
      try {
        this.log(`✍️ Escribiendo respuesta de Antigravity en WhatsApp (${resp.id})...`);
        await escribirYEnviarCaracterPorCaracter(this.page, resp.mensaje, this.config);
        this.cola.marcarRespuestaEnviada(resp.id);
        this.log(`✅ Respuesta enviada a WhatsApp (${resp.id}).`);
      } catch (err) {
        this.cola.marcarRespuestaError(resp.id, err.message);
        this.log(`❌ Error enviando respuesta (${resp.id}): ${err.message}`);
      }
    }
  }

  async cerrar() {
    this.detenido = true;
    if (this.timerDebounce) clearTimeout(this.timerDebounce);
    this.cola.actualizarEstadoWhatsapp({ conectado: false });
    if (this.contexto) {
      try {
        await this.contexto.close();
      } catch {
        // Ignorar errores al cerrar navegador
      }
    }
  }
}
