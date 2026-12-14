import http from 'node:http';
import { resumenConfiguracionSegura } from './config.mjs';

const HTML_PANEL = `<!doctype html>
<html lang="es">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>Control Agente WhatsApp y Correo — TorneosFlash</title>
  <style>
    :root {
      --bg: #0e141b;
      --card: #16202a;
      --border: #253341;
      --text: #e7edf3;
      --muted: #8b9bb0;
      --accent: #38bdf8;
      --ok: #22c55e;
      --warn: #f59e0b;
      --danger: #ef4444;
    }
    * { box-sizing: border-box; }
    body {
      margin: 0;
      padding: 18px;
      background: var(--bg);
      color: var(--text);
      font-family: system-ui, -apple-system, sans-serif;
      line-height: 1.45;
    }
    header {
      display: flex;
      flex-wrap: wrap;
      justify-content: space-between;
      align-items: center;
      gap: 12px;
      margin-bottom: 16px;
      padding-bottom: 12px;
      border-bottom: 1px solid var(--border);
    }
    h1 { margin: 0; font-size: 1.15rem; }
    .sub { color: var(--muted); font-size: 0.85rem; }
    .actions { display: flex; gap: 8px; flex-wrap: wrap; }
    button {
      background: #1f2d3a;
      color: var(--text);
      border: 1px solid var(--border);
      border-radius: 8px;
      padding: 7px 12px;
      cursor: pointer;
      font-size: 0.85rem;
    }
    button:hover { border-color: var(--accent); }
    button.danger { border-color: rgba(239, 68, 68, 0.5); color: #fca5a5; }
    .grid {
      display: grid;
      grid-template-columns: repeat(auto-fit, minmax(260px, 1fr));
      gap: 14px;
      margin-bottom: 16px;
    }
    .card {
      background: var(--card);
      border: 1px solid var(--border);
      border-radius: 10px;
      padding: 14px;
    }
    .card h2 {
      margin: 0 0 10px;
      font-size: 0.95rem;
      display: flex;
      justify-content: space-between;
      align-items: center;
    }
    .badge {
      display: inline-block;
      padding: 2px 8px;
      border-radius: 999px;
      font-size: 0.72rem;
      font-weight: 600;
      background: #1e293b;
      color: var(--muted);
    }
    .badge.ok { background: rgba(34, 197, 94, 0.16); color: #86efac; }
    .badge.warn { background: rgba(245, 158, 11, 0.16); color: #fcd34d; }
    .badge.own { background: rgba(56, 189, 248, 0.18); color: #7dd3fc; }
    .badge.err { background: rgba(239, 68, 68, 0.16); color: #fca5a5; }
    .lista { display: flex; flex-direction: column; gap: 10px; max-height: 460px; overflow-y: auto; }
    .item {
      border: 1px solid var(--border);
      background: rgba(14, 20, 27, 0.55);
      border-radius: 8px;
      padding: 10px;
      font-size: 0.85rem;
    }
    .meta {
      display: flex;
      flex-wrap: wrap;
      gap: 6px;
      align-items: center;
      margin-bottom: 6px;
      color: var(--muted);
      font-size: 0.78rem;
    }
    .texto { white-space: pre-wrap; word-break: break-word; }
    .cita {
      border-left: 3px solid var(--accent);
      padding-left: 8px;
      margin-bottom: 6px;
      color: var(--muted);
      font-size: 0.78rem;
    }
    .vacio { color: var(--muted); font-size: 0.85rem; font-style: italic; }
  </style>
</head>
<body>
  <header>
    <div>
      <h1>📱 Control Local — WhatsApp Web y Correo</h1>
      <div class="sub" id="ruta-runtime">Cargando...</div>
    </div>
    <div class="actions">
      <button type="button" id="btn-refrescar">🔄 Actualizar</button>
      <button type="button" class="danger" id="btn-limpiar">🧹 Limpiar pendientes</button>
    </div>
  </header>

  <section class="grid">
    <div class="card">
      <h2>Estado WhatsApp <span class="badge" id="wa-badge">—</span></h2>
      <div class="sub" id="wa-info"></div>
    </div>
    <div class="card">
      <h2>Estado Correo IMAP <span class="badge" id="mail-badge">—</span></h2>
      <div class="sub" id="mail-info"></div>
    </div>
  </section>

  <section class="grid">
    <div class="card">
      <h2>🔔 Pendientes para Antigravity <span class="badge" id="pend-count">0</span></h2>
      <div class="lista" id="lista-pendientes"></div>
    </div>
    <div class="card">
      <h2>💬 Mensajes vistos en el grupo <span class="badge" id="hist-count">0</span></h2>
      <div class="lista" id="lista-historial"></div>
    </div>
  </section>

  <section class="card">
    <h2>📤 Respuestas y Anuncios</h2>
    <div class="lista" id="lista-salidas"></div>
  </section>

  <script>
    function crearBadge(texto, clase) {
      const span = document.createElement('span');
      span.className = 'badge' + (clase ? ' ' + clase : '');
      span.textContent = texto;
      return span;
    }

    async function descartarPendiente(id) {
      await fetch('/api/pendientes/descartar', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ id, motivo: 'descartado_en_panel' }),
      });
      await cargar();
    }

    function pintarListaVacia(cont, msg) {
      cont.replaceChildren();
      const div = document.createElement('div');
      div.className = 'vacio';
      div.textContent = msg;
      cont.appendChild(div);
    }

    async function cargar() {
      const res = await fetch('/api/estado');
      if (!res.ok) return;
      const data = await res.json();

      document.getElementById('ruta-runtime').textContent = 'Runtime: ' + (data.rutas?.runtimeDir || '');

      const wa = data.resumen?.estadoConexion?.whatsapp || {};
      const waBadge = document.getElementById('wa-badge');
      waBadge.textContent = wa.conectado ? 'Conectado' : 'Inactivo';
      waBadge.className = 'badge ' + (wa.conectado ? 'ok' : 'warn');
      document.getElementById('wa-info').textContent =
        'Grupo: ' + (wa.grupo || data.configuracion?.whatsappGrupoObjetivo || '—') +
        ' | Vista: ' + (data.configuracion?.whatsappViewport || '—') +
        (wa.ultimoLatido ? ' | Latido: ' + wa.ultimoLatido : '') +
        (wa.ultimoError ? ' | Error: ' + wa.ultimoError : '');

      const mail = data.resumen?.estadoConexion?.correo || {};
      const mailBadge = document.getElementById('mail-badge');
      mailBadge.textContent = mail.ok === true ? 'OK' : (mail.ok === false ? 'Error' : 'Sin revisar');
      mailBadge.className = 'badge ' + (mail.ok === true ? 'ok' : (mail.ok === false ? 'err' : ''));
      document.getElementById('mail-info').textContent =
        'Usuario: ' + (data.configuracion?.imapUsuario || '—') +
        ' | Verificados: ' + (data.resumen?.correos?.movimientosEntrantesVerificados ?? 0) +
        (mail.ultimaRevision ? ' | Última: ' + mail.ultimaRevision : '');

      const pendCont = document.getElementById('lista-pendientes');
      const pendientes = data.pendientesActivos || [];
      document.getElementById('pend-count').textContent = String(pendientes.length);
      if (pendientes.length === 0) {
        pintarListaVacia(pendCont, 'No hay mensajes pendientes para Antigravity.');
      } else {
        pendCont.replaceChildren();
        for (const p of pendientes) {
          const card = document.createElement('div');
          card.className = 'item';
          const meta = document.createElement('div');
          meta.className = 'meta';
          meta.appendChild(crearBadge(p.modoContexto || 'desde_cero', p.modoContexto === 'hilo_respuesta' ? 'ok' : ''));
          meta.appendChild(crearBadge(p.razonPreFiltro || p.tipo, 'warn'));
          const idTxt = document.createElement('span');
          idTxt.textContent = p.id + ' · ' + (p.creadoEn || '');
          meta.appendChild(idTxt);
          const btn = document.createElement('button');
          btn.type = 'button';
          btn.className = 'danger';
          btn.textContent = 'Descartar';
          btn.addEventListener('click', () => descartarPendiente(p.id));
          meta.appendChild(btn);
          card.appendChild(meta);

          for (const ev of (p.eventos || [])) {
            const linea = document.createElement('div');
            linea.className = 'texto';
            linea.textContent = '[' + (ev.hora || '?') + '] ' + (ev.autor || 'Miembro') + ': ' + (ev.texto || '');
            card.appendChild(linea);
          }
          pendCont.appendChild(card);
        }
      }

      const histCont = document.getElementById('lista-historial');
      const historial = (data.historialWhatsapp || []).slice().reverse();
      document.getElementById('hist-count').textContent = String(historial.length);
      if (historial.length === 0) {
        pintarListaVacia(histCont, 'Aún no hay mensajes registrados desde que arrancó el historial.');
      } else {
        histCont.replaceChildren();
        for (const m of historial) {
          const card = document.createElement('div');
          card.className = 'item';
          const meta = document.createElement('div');
          meta.className = 'meta';
          meta.appendChild(crearBadge(m.esPropio ? 'YO (Propio)' : (m.autor || 'Miembro'), m.esPropio ? 'own' : ''));
          if (m.origen) meta.appendChild(crearBadge(m.origen, m.origen === 'historial_scroll' ? 'warn' : 'ok'));
          if (m.accionFiltro) meta.appendChild(crearBadge(m.accionFiltro, ''));
          const hora = document.createElement('span');
          hora.textContent = (m.hora || '') + ' · ' + (m.fechaDetectado || '');
          meta.appendChild(hora);
          card.appendChild(meta);

          if (m.respuestaA && m.respuestaA.textoCitado) {
            const cita = document.createElement('div');
            cita.className = 'cita';
            cita.textContent = 'Responde a ' + (m.respuestaA.autorCitado || 'mensaje') + ': ' + m.respuestaA.textoCitado;
            card.appendChild(cita);
          }

          const txt = document.createElement('div');
          txt.className = 'texto';
          txt.textContent = m.texto || '';
          card.appendChild(txt);
          histCont.appendChild(card);
        }
      }

      const salCont = document.getElementById('lista-salidas');
      const salidas = [
        ...(data.anuncios || []).map((a) => ({ kind: 'Anuncio', estado: a.estado, texto: a.mensaje, fecha: a.enviadoEn || a.creadoEn })),
        ...(data.respuestas || []).map((r) => ({ kind: 'IA (' + r.accion + ')', estado: r.estado, texto: r.mensaje || ('[' + r.motivo + ']'), fecha: r.enviadaEn || r.creadoEn })),
      ].sort((a, b) => String(b.fecha || '').localeCompare(String(a.fecha || '')));

      if (salidas.length === 0) {
        pintarListaVacia(salCont, 'Sin respuestas ni anuncios registrados todavía.');
      } else {
        salCont.replaceChildren();
        for (const s of salidas.slice(0, 30)) {
          const card = document.createElement('div');
          card.className = 'item';
          const meta = document.createElement('div');
          meta.className = 'meta';
          meta.appendChild(crearBadge(s.kind, 'own'));
          meta.appendChild(crearBadge(s.estado, s.estado === 'enviada' || s.estado === 'enviado' ? 'ok' : (s.estado === 'error' ? 'err' : 'warn')));
          const fecha = document.createElement('span');
          fecha.textContent = s.fecha || '';
          meta.appendChild(fecha);
          card.appendChild(meta);
          const txt = document.createElement('div');
          txt.className = 'texto';
          txt.textContent = s.texto || '';
          card.appendChild(txt);
          salCont.appendChild(card);
        }
      }
    }

    document.getElementById('btn-refrescar').addEventListener('click', cargar);
    document.getElementById('btn-limpiar').addEventListener('click', async () => {
      await fetch('/api/pendientes/limpiar', { method: 'POST' });
      await cargar();
    });

    cargar();
    setInterval(cargar, 3000);
  </script>
</body>
</html>`;

function leerJsonBody(req) {
  return new Promise((resolve, reject) => {
    let raw = '';
    req.on('data', (chunk) => {
      raw += chunk;
      if (raw.length > 64 * 1024) reject(new Error('Body demasiado grande'));
    });
    req.on('end', () => {
      if (!raw.trim()) return resolve({});
      try {
        resolve(JSON.parse(raw));
      } catch {
        reject(new Error('JSON inválido'));
      }
    });
    req.on('error', reject);
  });
}

function esOrigenLocalPermitido(req) {
  const origin = req.headers.origin;
  if (!origin) return true;
  return /^https?:\/\/(127\.0\.0\.1|localhost)(:\d+)?$/i.test(origin);
}

/**
 * Crea el servidor HTTP de control local en 127.0.0.1 para revisar chats detectados y pendientes.
 */
export function crearServidorPanelControl(config, cola) {
  return http.createServer(async (req, res) => {
    const url = new URL(req.url || '/', 'http://127.0.0.1');

    if (req.method === 'GET' && url.pathname === '/') {
      res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' });
      res.end(HTML_PANEL);
      return;
    }

    if (req.method === 'GET' && url.pathname === '/api/estado') {
      const limite = url.searchParams.get('limite') || '80';
      const payload = {
        configuracion: resumenConfiguracionSegura(config),
        ...cola.obtenerVistaControl(Number.parseInt(limite, 10) || 80),
      };
      res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
      res.end(JSON.stringify(payload));
      return;
    }

    if (req.method === 'POST' && !esOrigenLocalPermitido(req)) {
      res.writeHead(403, { 'Content-Type': 'application/json; charset=utf-8' });
      res.end(JSON.stringify({ error: 'Origen no permitido' }));
      return;
    }

    if (req.method === 'POST' && url.pathname === '/api/pendientes/limpiar') {
      const r = cola.limpiarPendientes('limpiado_desde_panel');
      res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
      res.end(JSON.stringify({ ok: true, ...r }));
      return;
    }

    if (req.method === 'POST' && url.pathname === '/api/pendientes/descartar') {
      try {
        const body = await leerJsonBody(req);
        const r = cola.registrarDecisionIa(
          String(body.id || ''),
          'ignorar',
          '',
          String(body.motivo || 'descartado_desde_panel')
        );
        res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
        res.end(JSON.stringify({ ok: true, respuesta: r }));
      } catch (err) {
        res.writeHead(400, { 'Content-Type': 'application/json; charset=utf-8' });
        res.end(JSON.stringify({ error: err.message }));
      }
      return;
    }

    res.writeHead(404, { 'Content-Type': 'application/json; charset=utf-8' });
    res.end(JSON.stringify({ error: 'Ruta no encontrada' }));
  });
}

export function iniciarPanelControl(config, cola, puerto = 4321) {
  const server = crearServidorPanelControl(config, cola);
  return new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(puerto, '127.0.0.1', () => {
      const addr = server.address();
      const puertoReal = typeof addr === 'object' && addr ? addr.port : puerto;
      resolve({ server, puerto: puertoReal, url: `http://127.0.0.1:${puertoReal}` });
    });
  });
}
