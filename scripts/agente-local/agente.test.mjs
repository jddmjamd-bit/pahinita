import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';

import { cargarConfiguracion, resumenConfiguracionSegura } from './config.mjs';
import { ColaAntigravity } from './cola-antigravity.mjs';
import {
  MAX_CARACTERES_WHATSAPP,
  cargarTextoReglas,
  construirContextoPorHilo,
  detectarLineasConEmojiHuerfano,
  dividirLineasParaTeclado,
  estimarRenderMovilWhatsapp,
  evaluarPreFiltroWhatsapp,
  extraerSegmentosConMenciones,
  normalizarMensajeParaWhatsappMovil,
} from './reglas.mjs';
import { crearServidorPanelControl } from './panel-control.mjs';
import {
  cargarPlaywrightCore,
  configurarVistaCelular,
  extraerGrafemasParaTeclado,
  extraerNombresDeAvisoIngreso,
} from './whatsapp-web.mjs';
import { decodificarSaltosCli } from './agente.mjs';

function crearDirTemporal() {
  return fs.mkdtempSync(path.join(os.tmpdir(), 'tf-agente-test-'));
}

test('config: lee .env y aplica rangos seguros', () => {
  const dir = crearDirTemporal();
  const rutaEnv = path.join(dir, '.env');
  fs.writeFileSync(
    rutaEnv,
    [
      `AGENTE_DATA_DIR=${dir}`,
      'WHATSAPP_DEBOUNCE_MS=999999',
      'WHATSAPP_GRUPO_OBJETIVO=Torneos Clash Colombia',
      'WHATSAPP_VISTA_CELULAR=true',
    ].join('\n'),
    'utf8'
  );

  const cfg = cargarConfiguracion(null, { rutaEnv, ignorarProcessEnv: true });
  assert.equal(cfg.whatsappDebounceMs, 4500);
  assert.equal(cfg.whatsappGrupoObjetivo, 'Torneos Clash Colombia');
  assert.equal(cfg.whatsappVistaCelular, true);
  assert.equal(cfg.whatsappViewportAncho, 300);
  assert.equal(cfg.whatsappViewportAlto, 795);

  const cfgAltoPersonalizado = cargarConfiguracion(
    { WHATSAPP_VIEWPORT_ALTO: '1000' },
    { rutaEnv, ignorarProcessEnv: true }
  );
  assert.equal(cfgAltoPersonalizado.whatsappViewportAlto, 1000);

  const resumen = resumenConfiguracionSegura(cfg);
  assert.equal(resumen.whatsappGrupoObjetivo, 'Torneos Clash Colombia');
  assert.equal('imapConfigurado' in resumen, false);
  assert.equal('imapUsuario' in resumen, false);

  fs.rmSync(dir, { recursive: true, force: true });
});

test('reglas: pre-filtro evita bucles propios y sanitizador aplica formato movil y regla F5', () => {
  const reglasTexto = cargarTextoReglas();
  assert.ok(reglasTexto.includes('un solo asterisco'));

  assert.equal(
    evaluarPreFiltroWhatsapp([{ esPropio: true, tipo: 'mensaje', texto: '¿Cómo funciona?' }]).despertarIa,
    false
  );
  assert.equal(
    evaluarPreFiltroWhatsapp([{ esPropio: false, tipo: 'mensaje', texto: 'jajaja xd' }]).despertarIa,
    false
  );
  assert.equal(
    evaluarPreFiltroWhatsapp([{ esPropio: false, tipo: 'ingreso_miembro', texto: 'Juan se unió usando el enlace' }]).despertarIa,
    true
  );
  assert.equal(
    evaluarPreFiltroWhatsapp([{ esPropio: false, tipo: 'mensaje', texto: 'Como recargo por llave bre-b' }]).despertarIa,
    true
  );

  const limpio = normalizarMensajeParaWhatsappMovil(
    decodificarSaltosCli('<b>Hola</b> **Crack**\\n\\n\\nReto de $5.000 listo!')
  );
  assert.equal(limpio, 'Hola *Crack*\n\nReto de $5.000 listo!');
  assert.deepEqual(dividirLineasParaTeclado(limpio), ['Hola *Crack*', '', 'Reto de $5.000 listo!']);

  assert.throws(
    () => normalizarMensajeParaWhatsappMovil('Vamos por una apuesta de $5.000'),
    /vocabulario prohibido/i
  );
});

test('cola-antigravity: ciclo completo idempotente de pendientes, respuestas y anuncios', () => {
  const dir = crearDirTemporal();
  const cola = new ColaAntigravity(dir);

  const pend1 = cola.encolarPendiente({
    tipo: 'whatsapp_mensajes',
    grupo: 'Grupo Prueba',
    razonPreFiltro: 'pregunta_detectada',
    modoContexto: 'hilo_respuesta',
    eventos: [{ autor: 'Luis', texto: '¿Cómo recargo con Bre-B?' }],
    hiloConversacion: [{ autor: 'Carlos', texto: 'Busco rival' }],
    contextoReciente: [{ autor: 'Carlos', texto: 'Busco rival' }],
  });
  const pend2 = cola.encolarPendiente({
    tipo: 'whatsapp_mensajes',
    grupo: 'Grupo Prueba',
    razonPreFiltro: 'palabra_clave:reto',
    eventos: [{ autor: 'Ana', texto: 'jaja reto perdido' }],
    contextoReciente: [],
  });

  assert.equal(cola.listarPendientes(true).length, 2);
  assert.equal(cola.listarPendientes(true)[0].modoContexto, 'hilo_respuesta');

  const resp1 = cola.registrarDecisionIa(pend1.id, 'responder', 'Hola 👋\n\nEntra a *Finanzas* para recargar por *Llave Bre-B*.');
  cola.registrarDecisionIa(pend2.id, 'ignorar', '', 'charla sin necesidad');
  const anu1 = cola.encolarAnuncio('📢 *Nueva actualización*\n\nYa puedes revisar tus movimientos.');

  assert.equal(cola.listarPendientes(true).length, 0);

  const porEnviar = cola.obtenerPendientesDeEnvio();
  assert.equal(porEnviar.respuestas.length, 1);
  assert.equal(porEnviar.anuncios.length, 1);

  cola.marcarRespuestaEnviada(resp1.id);
  cola.marcarAnuncioEnviado(anu1.id);

  const resumen = cola.resumen();
  assert.equal('correos' in resumen, false);
  assert.equal(resumen.whatsapp.pendientesParaIa, 0);
  assert.equal(resumen.whatsapp.respuestasPorEnviar, 0);
  assert.equal(resumen.whatsapp.anunciosPorEnviar, 0);
  assert.equal(resumen.whatsapp.anunciosEnviados, 1);
  assert.ok(resumen.ultimoEnvioWhatsapp);

  fs.rmSync(dir, { recursive: true, force: true });
});

test('whatsapp-web: resuelve playwright-core y preserva emojis compuestos como grafemas', () => {
  const pw = cargarPlaywrightCore();
  assert.equal(typeof pw.chromium?.launchPersistentContext, 'function');

  const grafemas = extraerGrafemasParaTeclado('Hola ⚔️');
  assert.deepEqual(grafemas, ['H', 'o', 'l', 'a', ' ', '⚔️']);
});

test('reglas: limite de 700 chars, menciones (@todos / @{Nombre}), stickers y contexto por hilo vs desde cero', () => {
  assert.equal(MAX_CARACTERES_WHATSAPP, 700);

  const texto695 = 'a'.repeat(695);
  assert.equal(normalizarMensajeParaWhatsappMovil(texto695).length, 695);
  assert.throws(() => normalizarMensajeParaWhatsappMovil('a'.repeat(705)), /700 caracteres/);

  // Las llaves de @{Nombre Completo} no penalizan la longitud visible
  const conMencionLarga = `Hola @{${'X'.repeat(20)}} ${'a'.repeat(670)}`;
  assert.equal(normalizarMensajeParaWhatsappMovil(conMencionLarga), conMencionLarga);

  assert.deepEqual(extraerSegmentosConMenciones('¿@todos quién contra @{Juan David}?'), [
    { tipo: 'texto', valor: '¿' },
    { tipo: 'mencion', consulta: 'todos', textoFallback: '@todos' },
    { tipo: 'texto', valor: ' quién contra ' },
    { tipo: 'mencion', consulta: 'Juan David', textoFallback: '@Juan David' },
    { tipo: 'texto', valor: '?' },
  ]);

  assert.deepEqual(
    extraerSegmentosConMenciones('Escribe a soporte@correo.com o a @Carlos, listo'),
    [
      { tipo: 'texto', valor: 'Escribe a soporte@correo.com o a ' },
      { tipo: 'mencion', consulta: 'Carlos', textoFallback: '@Carlos' },
      { tipo: 'texto', valor: ', listo' },
    ]
  );

  // Stickers: suelto se ignora; citando un reto despierta
  assert.deepEqual(
    evaluarPreFiltroWhatsapp([{ esPropio: false, tipo: 'sticker', esSticker: true, texto: '[Sticker]' }]),
    { despertarIa: false, razon: 'sticker_suelto_sin_contexto' }
  );
  assert.deepEqual(
    evaluarPreFiltroWhatsapp([
      {
        esPropio: false,
        tipo: 'sticker',
        esSticker: true,
        texto: '[Sticker]',
        respuestaA: { autorCitado: 'Yo (Bot/Admin)', textoCitado: '¡ATENCIÓN @todos! ¡RIVAL BUSCANDO PARTIDA!' },
      },
    ]),
    { despertarIa: true, razon: 'respuesta_en_hilo_activo' }
  );
  assert.deepEqual(
    evaluarPreFiltroWhatsapp([
      {
        esPropio: false,
        tipo: 'mensaje',
        texto: 'yo',
        respuestaA: { autorCitado: 'Carlos', textoCitado: '¿Quién pa un 1v1 de 5k?' },
      },
    ]),
    { despertarIa: true, razon: 'respuesta_en_hilo_activo' }
  );

  // Contexto: sin cita comienza desde cero; con cita reconstruye únicamente ese hilo
  const historial = [
    { id: 'm1', autor: 'Pedro', esPropio: false, tipo: 'mensaje', hora: '18:00', texto: 'Hola gente, almorzando' },
    { id: 'm2', autor: 'Carlos', esPropio: false, tipo: 'mensaje', hora: '18:01', texto: 'Busco rival de $5.000' },
    {
      id: 'm3',
      autor: 'Yo (Bot/Admin)',
      esPropio: true,
      tipo: 'mensaje',
      hora: '18:02',
      texto: '⚔️ ¡RIVAL BUSCANDO PARTIDA! @Carlos',
      respuestaA: { autorCitado: 'Carlos', textoCitado: 'Busco rival de $5.000' },
    },
    { id: 'm4', autor: 'Ana', esPropio: false, tipo: 'mensaje', hora: '18:03', texto: 'Jaja buen meme' },
  ];

  const desdeCero = construirContextoPorHilo(
    [{ id: 'm5', autor: 'Luis', esPropio: false, tipo: 'mensaje', texto: '¿Cómo recargo por Bre-B?' }],
    historial,
    ['Luis']
  );
  assert.equal(desdeCero.modoContexto, 'desde_cero');
  assert.equal(desdeCero.hiloConversacion.length, 0);
  assert.deepEqual(desdeCero.autoresRecienUnidos, ['Luis']);

  const enHilo = construirContextoPorHilo(
    [
      {
        id: 'm6',
        autor: 'Luis',
        esPropio: false,
        tipo: 'sticker',
        esSticker: true,
        texto: '[Sticker]',
        respuestaA: { autorCitado: 'Yo (Bot/Admin)', textoCitado: '⚔️ ¡RIVAL BUSCANDO PARTIDA! @Carlos' },
      },
    ],
    historial,
    []
  );
  assert.equal(enHilo.modoContexto, 'hilo_respuesta');
  assert.equal(enHilo.incluyeSticker, true);
  assert.deepEqual(
    enHilo.hiloConversacion.map((n) => n.id),
    ['m2', 'm3']
  );

  const citaFueraDom = construirContextoPorHilo(
    [
      {
        id: 'm7',
        autor: 'Sofi',
        esPropio: false,
        tipo: 'mensaje',
        texto: 'dale',
        respuestaA: { autorCitado: 'Mateo', textoCitado: 'Quiero revancha de ayer' },
      },
    ],
    historial
  );
  assert.equal(citaFueraDom.modoContexto, 'hilo_respuesta');
  assert.equal(citaFueraDom.hiloConversacion[0].origenCita, true);
  assert.equal(citaFueraDom.hiloConversacion[0].autor, 'Mateo');

  assert.deepEqual(
    extraerNombresDeAvisoIngreso('Admin añadió a Juan David y a +57 321 7363052'),
    ['Juan David', '+57 321 7363052']
  );
});

test('reglas-mensajes.md: todas las plantillas base cumplen limite <= 700 chars, F5 y cero emojis huerfanos', () => {
  // Confirmar que el detector sí atrapa ambos casos reales reportados en captura
  const casoTitulo = detectarLineasConEmojiHuerfano(
    '⚔️🔥 ¡ATENCIÓN @all! ¡HAY RIVAL BUSCANDO PARTIDA AHORA MISMO! 🔥⚔️'
  );
  assert.equal(casoTitulo.tieneHuerfanos, true);
  assert.ok(casoTitulo.detalles[0].emojiHuerfano.includes('⚔️'));

  const casoParrafo = detectarLineasConEmojiHuerfano(
    '💬 Al emparejar en la web se les abre la Sala Privada para cuadrar monto y modo, y la API verifica al ganador sola al instante (cero capturas) 🤖🏆'
  );
  assert.equal(casoParrafo.tieneHuerfanos, true);
  assert.ok(casoParrafo.detalles[0].emojiHuerfano.includes('🏆'));

  const reglasTexto = cargarTextoReglas();
  assert.ok(reglasTexto.includes('anti-emoji huérfano'));
  const bloques = Array.from(reglasTexto.matchAll(/```text\r?\n([\s\S]*?)```/g), (m) => m[1]);
  assert.equal(bloques.length, 9);

  for (const plantilla of bloques) {
    const rellena = plantilla
      .replace(/\{usuario1\}/g, 'Juan David CR')
      .replace(/\{usuario2\}/g, 'Carlos_Pro99')
      .replace(/\{usuario\}/g, 'Juan David CR')
      .replace(/\{nuevo\}/g, '3125595370')
      .replace(/\{jugador1\}/g, 'Juan David CR')
      .replace(/\{jugador2\}/g, '3125595370')
      .replace(/\{jugador\}/g, '3125595370')
      .replace(/\{ganador\}/g, 'Juan David CR')
      .replace(/\{perdedor\}/g, 'Carlos_Pro99');

    const normalizado = normalizarMensajeParaWhatsappMovil(rellena);
    assert.ok(normalizado.length > 0);
    const huerfanos = detectarLineasConEmojiHuerfano(normalizado);
    assert.equal(
      huerfanos.tieneHuerfanos,
      false,
      `Plantilla dejó emoji huérfano: ${JSON.stringify(huerfanos.detalles)}`
    );
    const est = estimarRenderMovilWhatsapp(normalizado);
    assert.equal(
      est.excedePantallaMovil,
      false,
      `Plantilla supera 85% de pantalla móvil (${est.porcentajePantallaMovil}%): ${normalizado}`
    );

    const dirTmp = crearDirTemporal();
    const colaTmp = new ColaAntigravity(dirTmp);
    const anuncio = colaTmp.encolarAnuncio(rellena, 'test');
    assert.ok(anuncio.estimacionMovil.porcentajePantallaMovil <= 85);
    fs.rmSync(dirTmp, { recursive: true, force: true });
  }

  // Mensaje demasiado alto (>85% pantalla móvil) se rechaza por defecto salvo --permitir-alto
  const mensajeAlto = Array.from({ length: 28 }, (_, i) => `Línea ${i + 1} de prueba móvil`).join('\n');
  const dirAlto = crearDirTemporal();
  const colaAlto = new ColaAntigravity(dirAlto);
  assert.throws(() => colaAlto.encolarAnuncio(mensajeAlto, 'test'), /pantalla móvil/i);
  const permitido = colaAlto.encolarAnuncio(mensajeAlto, 'test', { permitirMensajeAlto: true });
  assert.ok(permitido.estimacionMovil.porcentajePantallaMovil > 85);
  fs.rmSync(dirAlto, { recursive: true, force: true });
});

test('cola-antigravity y panel-control: historial WhatsApp, limpiar pendientes y endpoints HTTP locales', async () => {
  const dir = crearDirTemporal();
  const cola = new ColaAntigravity(dir);
  const cfg = cargarConfiguracion({ AGENTE_DATA_DIR: dir }, { rutaEnv: null, ignorarProcessEnv: true });

  assert.equal(
    cola.registrarEventoHistorialWhatsapp({
      id: 'ev-1',
      grupo: 'Ultimate Clash',
      autor: 'Yo (Bot/Admin)',
      esPropio: true,
      tipo: 'mensaje',
      hora: '1:56 PM',
      texto: 'Mensaje propio del admin',
      origen: 'historial_scroll',
      accionFiltro: 'propio',
    }),
    true
  );
  // Idempotente por ID
  assert.equal(
    cola.registrarEventoHistorialWhatsapp({ id: 'ev-1', texto: 'duplicado' }),
    false
  );

  const p1 = cola.encolarPendiente({
    tipo: 'whatsapp_mensajes',
    grupo: 'Ultimate Clash',
    razonPreFiltro: 'pregunta_detectada',
    eventos: [{ id: 'ev-2', autor: '3125595370', esPropio: false, tipo: 'mensaje', hora: '1:53 PM', texto: 'Quien juega?' }],
  });
  assert.equal(cola.listarPendientes(true).length, 1);

  const server = crearServidorPanelControl(cfg, cola);
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  const baseUrl = `http://127.0.0.1:${port}`;

  try {
    const htmlRes = await fetch(`${baseUrl}/`);
    assert.equal(htmlRes.status, 200);
    const htmlText = await htmlRes.text();
    assert.ok(htmlText.includes('Control Local'));

    const estadoRes = await fetch(`${baseUrl}/api/estado`);
    assert.equal(estadoRes.status, 200);
    const estadoJson = await estadoRes.json();
    assert.equal(estadoJson.historialWhatsapp.length, 1);
    assert.equal(estadoJson.pendientesActivos.length, 1);
    assert.equal(estadoJson.configuracion.whatsappViewport, '300x795');

    // Bloqueo CSRF desde orígenes externos
    const csrfRes = await fetch(`${baseUrl}/api/pendientes/limpiar`, {
      method: 'POST',
      headers: { Origin: 'https://atacante.ejemplo' },
    });
    assert.equal(csrfRes.status, 403);

    const descartarRes = await fetch(`${baseUrl}/api/pendientes/descartar`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ id: p1.id, motivo: 'prueba_panel' }),
    });
    assert.equal(descartarRes.status, 200);
    assert.equal(cola.listarPendientes(true).length, 0);

    cola.encolarPendiente({
      tipo: 'whatsapp_mensajes',
      grupo: 'Ultimate Clash',
      razonPreFiltro: 'pregunta_detectada',
      eventos: [{ id: 'ev-3', autor: 'Luis', texto: 'Hola?' }],
    });
    const limpiarRes = await fetch(`${baseUrl}/api/pendientes/limpiar`, { method: 'POST' });
    assert.equal(limpiarRes.status, 200);
    const limpiarJson = await limpiarRes.json();
    assert.equal(limpiarJson.descartados, 1);
    assert.equal(cola.listarPendientes(true).length, 0);
  } finally {
    await new Promise((resolve) => server.close(resolve));
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('whatsapp-web: vista celular ajusta alto logico y evita recorte de pie o bloqueo de scroll', async (t) => {
  const cfg = cargarConfiguracion({}, { rutaEnv: null, ignorarProcessEnv: true });
  if (!cfg.chromeBin) {
    t.skip('Chrome/Edge no encontrado en el entorno');
    return;
  }

  const { chromium } = cargarPlaywrightCore();
  const browser = await chromium.launch({
    executablePath: cfg.chromeBin,
    headless: true,
  });

  try {
    const page = await browser.newPage({ viewport: { width: 502, height: 728 } });
    const gif = 'data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7';
    await page.setContent(`<!doctype html><html><head><meta charset='utf-8'><style>
      html, body { margin: 0; padding: 0; width: 100%; height: 100%; overflow: hidden; font-family: 'Segoe UI', Helvetica, Arial, sans-serif; }
      .app-wrapper-web { width: 100vw; height: 100vh; overflow: hidden; }
      .two { width: 100%; height: 100vh; display: flex; min-width: 620px; }
      #side { width: 320px; height: 100%; }
      #main { flex: 1; height: 100%; display: flex; flex-direction: column; }
      header { height: 60px; flex-shrink: 0; background: #f0f2f5; }
      #scroller { flex: 1; overflow-y: auto; padding: 12px 16px; box-sizing: border-box; background: #efeae2; }
      footer { height: 62px; flex-shrink: 0; background: #f0f2f5; }
      .message-out { display: flex; justify-content: flex-end; }
      .message-out > div { background: #d9fdd3; border-radius: 8px; }
      .bubble-pad { padding: 6px 8px 8px 9px; }
      .preview { background: rgba(0, 0, 0, 0.05); border-radius: 6px; padding: 8px 10px; margin-bottom: 6px; font-size: 13px; line-height: 1.35; }
      .copyable-text { color: #111b21; white-space: pre-wrap; word-wrap: break-word; }
      .meta { font-size: 11px; color: #667781; text-align: right; margin-top: 2px; }
      img.emoji { display: inline-block; width: 20px; height: 20px; }
    </style></head><body>
      <div id='app'>
        <div class='app-wrapper-web'>
          <div class='two'>
            <div id='side'>Chats</div>
            <div id='main'>
              <header>Header</header>
              <div id='scroller'>
                <div style='height: 600px'>Mensajes previos</div>
                <div class='message-out'><div data-testid='msg-container'><div class='bubble-pad'>
                  <div class='preview'><b>Torneos Flash</b><br>torneos-beta.onrender.com</div>
                  <div class='copyable-text'><span class='selectable-text copyable-text'><span id='p1'><img class='emoji' src='${gif}' alt='⚔️'><img class='emoji' src='${gif}' alt='🔥'> ¡ATENCIÓN <span class='x87ps6o'><span dir='auto'>@<span id='mencionAll' dir='ltr'>all</span></span></span>! ¡HAY RIVAL BUSCANDO PARTIDA AHORA MISMO! <img class='emoji' id='f1' src='${gif}' alt='🔥'><img class='emoji' id='s1' src='${gif}' alt='⚔️'></span>

Hay un jugador listo para entrar a la arena (@3125595370). ¿Quién se le mide a un 1v1? <img class='emoji' src='${gif}' alt='👀'><img class='emoji' src='${gif}' alt='👑'>

<img class='emoji' src='${gif}' alt='👉'> Respóndanle aquí en el chat para coordinar o entren directo a "Buscar partida" en la página (desde $1.000 COP por Nequi o tarjeta):
<img class='emoji' src='${gif}' alt='🌐'> https://torneos-beta.onrender.com

<span id='p4'><img class='emoji' src='${gif}' alt='💬'> Al emparejar en la web se les abre la Sala Privada para cuadrar monto y modo, y la API verifica al ganador sola al instante (cero capturas) <img class='emoji' id='r4' src='${gif}' alt='🤖'><img class='emoji' id='t4' src='${gif}' alt='🏆'></span>

<img class='emoji' src='${gif}' alt='❓'> Si tienen preguntas, háganlas aquí en el grupo para que todos vean las respuestas. ¡El primero que confirme juega! <img class='emoji' src='${gif}' alt='💸'><img class='emoji' src='${gif}' alt='👇'></span></div>
                  <div class='meta'>6:21 p. m. ✓✓</div>
                </div></div></div>
                <div id='last'>FIN</div>
              </div>
              <footer><div contenteditable='true' role='textbox'></div></footer>
            </div>
          </div>
        </div>
      </div>
    </body></html>`);

    const medirGeometria = () => page.evaluate(() => {
      const sc = document.getElementById('scroller');
      sc.scrollTop = sc.scrollHeight;
      const scRect = sc.getBoundingClientRect();
      const mainEl = document.getElementById('main');
      const mainRect = mainEl.getBoundingClientRect();
      const footRect = document.querySelector('footer').getBoundingClientRect();
      const lastRect = document.getElementById('last').getBoundingClientRect();
      const p1 = document.getElementById('p1');
      const p1Rect = p1.getBoundingClientRect();
      const p4Rect = document.getElementById('p4').getBoundingClientRect();
      const z = parseFloat(document.documentElement.style.zoom || '1') || 1;
      const lh = 16 * 1.36 * z;
      const f1Rect = document.getElementById('f1').getBoundingClientRect();
      const s1Rect = document.getElementById('s1').getBoundingClientRect();
      const r4Rect = document.getElementById('r4').getBoundingClientRect();
      const t4Rect = document.getElementById('t4').getBoundingClientRect();
      const mencion = document.getElementById('mencionAll');

      return {
        winW: window.innerWidth,
        winH: window.innerHeight,
        mainLeft: Math.round(mainRect.left),
        mainWidth: Math.round(mainRect.width),
        mainClientH: mainEl.clientHeight,
        footBottom: Math.round(footRect.bottom),
        footTop: Math.round(footRect.top),
        lastBottom: Math.round(lastRect.bottom),
        scrollRestante: Math.round(sc.scrollHeight - sc.scrollTop - sc.clientHeight),
        robotoCargado: Array.from(document.fonts).some(
          (f) => f.family.replace(/["']/g, '') === 'Roboto' && f.status === 'loaded'
        ),
        mencionTextoReal: mencion.textContent,
        mencionClaseTodos: mencion.classList.contains('tf-mencion-all-palabra'),
        p1_fireLine: Math.round((f1Rect.top - p1Rect.top) / lh) + 1,
        p1_swordLine: Math.round((s1Rect.top - p1Rect.top) / lh) + 1,
        p4_robotLine: Math.round((r4Rect.top - p4Rect.top) / lh) + 1,
        p4_trophyLine: Math.round((t4Rect.top - p4Rect.top) / lh) + 1,
        t4RightUnzoomed: Math.round((t4Rect.right - p4Rect.left) / z),
        p1CompletaArriba: p1Rect.top >= scRect.top - 1,
      };
    });

    await configurarVistaCelular(page, true, { altoObjetivo: 795 });
    await page.evaluate(async () => {
      const link = document.getElementById('tf-roboto-font');
      if (link && !link.sheet) {
        await Promise.race([
          new Promise((resolve) => {
            link.addEventListener('load', resolve, { once: true });
            link.addEventListener('error', resolve, { once: true });
          }),
          new Promise((resolve) => setTimeout(resolve, 2500)),
        ]);
      }
      if (link?.sheet) {
        await Promise.race([
          Promise.all([
            document.fonts.load('400 16px Roboto'),
            document.fonts.load('700 16px Roboto'),
          ]),
          new Promise((resolve) => setTimeout(resolve, 2500)),
        ]);
      }
    });
    const g795 = await medirGeometria();
    assert.equal(g795.mainLeft, 0);
    assert.equal(g795.mainWidth, g795.winW);
    assert.equal(g795.mencionTextoReal, 'all');
    assert.equal(g795.mencionClaseTodos, true);
    if (g795.robotoCargado) {
      assert.equal(g795.p1_fireLine, 3);
      assert.equal(g795.p1_swordLine, 4);
      assert.equal(g795.p4_robotLine, 5);
      // En about:blank carga Roboto estático de Google (~2px más estrecho que "Roboto Variable" nativo de WhatsApp Web)
      assert.ok(
        g795.p4_trophyLine === 6 || (g795.p4_trophyLine === 5 && g795.t4RightUnzoomed >= 210),
        `Posición inesperada de trofeo en Roboto estático: ${JSON.stringify(g795)}`
      );
    }
    assert.ok(g795.footBottom <= g795.winH + 2, `Footer recortado en 795: ${JSON.stringify(g795)}`);
    assert.ok(g795.scrollRestante <= 2, `Scroll bloqueado en 795: ${JSON.stringify(g795)}`);
    assert.ok(g795.lastBottom <= g795.footTop + 2);
    assert.equal(g795.p1CompletaArriba, false);

    await configurarVistaCelular(page, true, { altoObjetivo: 1000 });
    const g1000 = await medirGeometria();
    assert.ok(g1000.mainClientH >= 995, `Se esperaba #main ~1000px logicos: ${JSON.stringify(g1000)}`);
    assert.ok(g1000.footBottom <= g1000.winH + 2, `Footer recortado en 1000: ${JSON.stringify(g1000)}`);
    assert.ok(g1000.scrollRestante <= 2, `Scroll bloqueado en 1000: ${JSON.stringify(g1000)}`);
    assert.ok(g1000.lastBottom <= g1000.footTop + 2);

    await page.click('#tf-vista-celular-btn');
    const estadoPc = await page.evaluate(() => ({
      activaVistaCelular: document.documentElement.classList.contains('tf-vista-celular'),
      zoom: document.documentElement.style.zoom,
    }));
    assert.equal(estadoPc.activaVistaCelular, false);
    assert.equal(estadoPc.zoom, '');
  } finally {
    await browser.close();
  }
});
