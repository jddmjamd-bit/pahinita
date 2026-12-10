import fs from 'node:fs';
import { createRequire } from 'node:module';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  dividirLineasParaTeclado,
  evaluarPreFiltroWhatsapp,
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

/**
 * Inyecta CSS local en WhatsApp Web para ver la conversación con ancho móvil (~390px)
 * sin alterar el User-Agent de escritorio ni desconectar el celular.
 */
export async function configurarVistaCelular(page, activarPorDefecto = true) {
  await page.evaluate((activar) => {
    const STYLE_ID = 'tf-vista-celular-style';
    const BTN_ID = 'tf-vista-celular-btn';

    if (!document.getElementById(STYLE_ID)) {
      const style = document.createElement('style');
      style.id = STYLE_ID;
      style.textContent = `
        html.tf-vista-celular #app:has(#main) #side,
        html.tf-vista-celular #app:has(#main) #pane-side,
        html.tf-vista-celular #app:has(#main) [aria-label="Lista de chats"],
        html.tf-vista-celular #app:has(#main) [aria-label="Chat list"] {
          display: none !important;
        }
        html.tf-vista-celular #app:has(#main) #main {
          max-width: 390px !important;
          width: 100% !important;
          margin: 0 auto !important;
          border-left: 1px solid rgba(134, 150, 160, 0.25) !important;
          border-right: 1px solid rgba(134, 150, 160, 0.25) !important;
          box-shadow: 0 0 24px rgba(0, 0, 0, 0.35) !important;
        }
        #${BTN_ID} {
          position: fixed;
          top: 8px;
          right: 10px;
          z-index: 999999;
          background: rgba(17, 27, 33, 0.88);
          color: #e9edef;
          border: 1px solid rgba(134, 150, 160, 0.35);
          border-radius: 999px;
          padding: 4px 10px;
          font-size: 12px;
          font-family: system-ui, sans-serif;
          cursor: pointer;
          opacity: 0.85;
        }
        #${BTN_ID}:hover {
          opacity: 1;
        }
      `;
      document.head.appendChild(style);
    }

    const actualizarClase = (activo) => {
      document.documentElement.classList.toggle('tf-vista-celular', Boolean(activo));
      const btn = document.getElementById(BTN_ID);
      if (btn) {
        btn.textContent = activo ? '📱 Celular (390px)' : '💻 Vista PC';
      }
    };

    if (!document.getElementById(BTN_ID)) {
      const btn = document.createElement('button');
      btn.id = BTN_ID;
      btn.type = 'button';
      btn.title = 'Alternar vista celular (390px) o escritorio en esta ventana';
      btn.addEventListener('click', () => {
        const nuevo = !document.documentElement.classList.contains('tf-vista-celular');
        actualizarClase(nuevo);
      });
      document.body.appendChild(btn);
    }

    actualizarClase(activar);
  }, activarPorDefecto);
}

/**
 * Escribe y envía un mensaje en la caja activa de WhatsApp Web carácter por carácter,
 * usando Shift+Enter para saltos de línea y pausas humanas aleatorias.
 */
export async function escribirYEnviarCaracterPorCaracter(page, textoCrudo, config) {
  const textoLimpio = normalizarMensajeParaWhatsappMovil(textoCrudo, { maxCaracteres: 650 });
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
    const grafemas = extraerGrafemasParaTeclado(lineas[i]);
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

    if (i < lineas.length - 1) {
      await page.keyboard.down('Shift');
      await page.keyboard.press('Enter');
      await page.keyboard.up('Shift');
      await esperar(enteroAleatorio(130, 260));
    }
  }

  await esperar(enteroAleatorio(220, 420));
  await page.keyboard.press('Enter');
}

/**
 * Extrae el estado actual de mensajes visibles e ingresos en el chat #main abierto.
 */
async function leerSnapshotChat(page) {
  return page.evaluate((patronIngresoSource) => {
    const main = document.querySelector('#main');
    if (!main) return { chatAbierto: false, titulo: '', items: [] };

    const patronIngreso = new RegExp(patronIngresoSource, 'i');
    const tituloEl =
      main.querySelector('header span[title]') ||
      main.querySelector('header [dir="auto"]');
    const titulo = (tituloEl?.getAttribute('title') || tituloEl?.textContent || '').trim();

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

        const esPropio =
          dataId.startsWith('true_') ||
          Boolean(conDataId.closest('.message-out')) ||
          Boolean(conDataId.querySelector('.message-out')) ||
          conDataId.classList.contains('message-out');

        const bloquesTexto = conDataId.querySelectorAll('.copyable-text .selectable-text, .selectable-text');
        const texto = Array.from(bloquesTexto)
          .map((el) => (el.innerText || el.textContent || '').trim())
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
        if (!autor && !esPropio) {
          const autorEl = conDataId.querySelector('span[dir="auto"][aria-label], div[role="button"] span[dir="auto"]');
          if (autorEl) autor = (autorEl.textContent || '').trim();
        }

        if (!texto) continue;

        items.push({
          id: dataId,
          tipo: 'mensaje',
          esPropio,
          autor: esPropio ? 'Yo (Bot/Admin)' : autor || 'Miembro',
          hora,
          texto,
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

    return { chatAbierto: true, titulo, items };
  }, REGEX_INGRESO_SISTEMA.source);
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

    const viewport = this.config.whatsappVistaCelular
      ? { width: 430, height: 860 }
      : { width: 1200, height: 860 };

    this.log(`🌐 Abriendo navegador local (${path.basename(this.config.chromeBin)}) con sesión persistente...`);
    this.contexto = await chromium.launchPersistentContext(this.config.sesionWhatsappDir, {
      executablePath: this.config.chromeBin,
      headless: false,
      viewport,
      args: ['--disable-blink-features=AutomationControlled'],
    });

    this.page = this.contexto.pages()[0] || (await this.contexto.newPage());
    await this.page.goto('https://web.whatsapp.com', { waitUntil: 'domcontentloaded' });

    this.log('📱 Esperando sesión de WhatsApp Web (escanea el código QR si es la primera vez)...');
    await this.page.waitForSelector('#pane-side, div[role="textbox"]', { timeout: 0 });
    await configurarVistaCelular(this.page, this.config.whatsappVistaCelular);

    await this.#abrirGrupoObjetivo();
    await this.#instalarObservadorDom();

    const snapshotInicial = await leerSnapshotChat(this.page);
    for (const item of snapshotInicial.items) {
      this.idsVistos.add(item.id);
      this.cola.registrarIdWhatsappProcesado(item.id);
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
    const chatDirecto = this.page.locator(`#pane-side span[title="${objetivo.replace(/"/g, '\\"')}"]`).first();
    if ((await chatDirecto.count()) > 0) {
      await chatDirecto.click();
    } else {
      const buscador = this.page.locator('#side div[contenteditable="true"][role="textbox"]').first();
      await buscador.waitFor({ state: 'visible', timeout: 30000 });
      await buscador.click();
      await buscador.fill(objetivo);
      await esperar(1200);

      const coincidenciaExacta = this.page.locator(`#pane-side span[title*="${objetivo.replace(/"/g, '\\"')}"]`).first();
      await coincidenciaExacta.waitFor({ state: 'visible', timeout: 20000 });
      await coincidenciaExacta.click();
    }

    await this.page.waitForSelector('#main', { timeout: 30000 });
    await configurarVistaCelular(this.page, this.config.whatsappVistaCelular);
  }

  async #instalarObservadorDom() {
    try {
      await this.page.exposeFunction('__tfNotificarCambioChat', () => {
        if (!this.detenido) {
          this.#revisarNuevosMensajes().catch(() => {});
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
    const snapshot = await leerSnapshotChat(this.page);
    if (!snapshot.chatAbierto) return;

    const nuevos = [];
    for (const item of snapshot.items) {
      if (this.idsVistos.has(item.id)) continue;
      this.idsVistos.add(item.id);
      this.cola.registrarIdWhatsappProcesado(item.id);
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

    const contextoReciente = (ultimosDelChat || [])
      .slice(-this.config.whatsappContextoMaxMensajes)
      .map((m) => ({
        autor: m.autor,
        esPropio: m.esPropio,
        tipo: m.tipo,
        hora: m.hora,
        texto: m.texto,
      }));

    const pendiente = this.cola.encolarPendiente({
      tipo: lote.some((e) => e.tipo === 'ingreso_miembro') ? 'whatsapp_ingreso' : 'whatsapp_mensajes',
      grupo: this.grupoActual || this.config.whatsappGrupoObjetivo,
      razonPreFiltro: filtro.razon,
      eventos: lote,
      contextoReciente,
      rutaReglas: this.config.rutaReglas,
    });

    this.log(`🔔 Nuevo pendiente para Antigravity [${pendiente.id}] (${filtro.razon})`);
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
