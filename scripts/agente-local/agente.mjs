import path from 'node:path';
import { pathToFileURL } from 'node:url';
import { cargarConfiguracion, resumenConfiguracionSegura } from './config.mjs';
import { ColaAntigravity } from './cola-antigravity.mjs';
import { iniciarPanelControl } from './panel-control.mjs';
import {
  MAX_CARACTERES_WHATSAPP,
  estimarRenderMovilWhatsapp,
  normalizarMensajeParaWhatsappMovil,
} from './reglas.mjs';
import { ControladorWhatsappWeb } from './whatsapp-web.mjs';

export function decodificarSaltosCli(texto) {
  return String(texto ?? '').replace(/\\n/g, '\n');
}

function imprimirJson(obj) {
  console.log(JSON.stringify(obj, null, 2));
}

function mostrarAyuda() {
  console.log(`
Uso: node scripts/agente-local/agente.mjs <comando> [opciones]

Comandos:
  iniciar [--solo-whatsapp]                   Inicia el vigilante local de WhatsApp Web
  estado                                      Muestra estado seguro de configuración y colas locales
  pendientes                                  Lista mensajes de WhatsApp pendientes para Antigravity
  historial [--limite 30]                     Muestra los mensajes detectados, pendientes y respuestas
  limpiar-pendientes                          Descarta todos los pendientes actuales de prueba
  panel [--puerto 4321]                       Abre un panel web local (127.0.0.1) para ver chats y control
  previsualizar "<mensaje>"                   Estima líneas, huérfanos y % de pantalla móvil en WhatsApp
  responder <pendienteId> "<mensaje>"         Aprueba y encola una respuesta de Antigravity
  ignorar <pendienteId> "[motivo]"            Descarta un pendiente sin escribir en el grupo
  anunciar "<mensaje>"                        Encola un anuncio oficial para escribirse en WhatsApp
`.trim());
}

async function ejecutarIniciar(config, cola) {
  if (!config.whatsappGrupoObjetivo || !config.chromeBin) {
    throw new Error(
      'Falta WHATSAPP_GRUPO_OBJETIVO o un navegador Chrome/Edge detectable en scripts/agente-local/.env.'
    );
  }

  let controladorWa = null;
  let cerrando = false;

  const apagar = async () => {
    if (cerrando) return;
    cerrando = true;
    console.log('\n🛑 Cerrando agente local...');
    if (controladorWa) await controladorWa.cerrar();
    process.exit(0);
  };

  process.on('SIGINT', apagar);
  process.on('SIGTERM', apagar);

  controladorWa = new ControladorWhatsappWeb(config, cola);
  await controladorWa.iniciar();
}

export async function ejecutarCli(argv = process.argv.slice(2)) {
  const [comando, ...resto] = argv;
  if (!comando || comando === '--help' || comando === '-h') {
    mostrarAyuda();
    return 0;
  }

  const config = cargarConfiguracion();
  const cola = new ColaAntigravity(config.runtimeDir);

  if (comando === 'estado') {
    imprimirJson({
      configuracion: resumenConfiguracionSegura(config),
      cola: cola.resumen(),
    });
    return 0;
  }

  if (comando === 'pendientes') {
    const pendientes = cola.listarPendientes(true);
    imprimirJson({
      rutaReglas: config.rutaReglas,
      totalPendientes: pendientes.length,
      pendientes,
    });
    return 0;
  }

  if (comando === 'historial') {
    const idxLimite = resto.indexOf('--limite');
    const limite = idxLimite !== -1 && resto[idxLimite + 1]
      ? Number.parseInt(resto[idxLimite + 1], 10)
      : 30;
    imprimirJson(cola.obtenerVistaControl(Number.isFinite(limite) ? limite : 30));
    return 0;
  }

  if (comando === 'limpiar-pendientes') {
    const res = cola.limpiarPendientes('limpiado_desde_cli');
    imprimirJson({ ok: true, ...res });
    return 0;
  }

  if (comando === 'panel') {
    const idxPuerto = resto.indexOf('--puerto');
    const puerto = idxPuerto !== -1 && resto[idxPuerto + 1]
      ? Number.parseInt(resto[idxPuerto + 1], 10)
      : 4321;
    const panel = await iniciarPanelControl(config, cola, Number.isFinite(puerto) ? puerto : 4321);
    console.log(`🖥️ Panel de control local activo en: ${panel.url}`);
    console.log('   (Presiona Ctrl+C para cerrar)');
    const cerrarPanel = () => {
      panel.server.close(() => process.exit(0));
    };
    process.on('SIGINT', cerrarPanel);
    process.on('SIGTERM', cerrarPanel);
    return null;
  }

  if (comando === 'previsualizar') {
    const mensajeCrudo = resto.join(' ');
    if (!mensajeCrudo.trim()) {
      throw new Error('Uso: previsualizar "<mensaje>"');
    }
    const normalizado = normalizarMensajeParaWhatsappMovil(decodificarSaltosCli(mensajeCrudo), {
      maxCaracteres: MAX_CARACTERES_WHATSAPP,
    });
    imprimirJson({
      ok: true,
      mensajeNormalizado: normalizado,
      ...estimarRenderMovilWhatsapp(normalizado),
    });
    return 0;
  }

  if (comando === 'responder') {
    const permitirMensajeAlto = resto.includes('--permitir-alto');
    const argsSinAlto = resto.filter((a) => a !== '--permitir-alto');
    const [pendienteId, mensajeCrudo, ...extras] = argsSinAlto;
    if (!pendienteId || !mensajeCrudo) {
      throw new Error('Uso: responder <pendienteId> "<mensaje>" [--permitir-alto]');
    }
    let motivo = '';
    const idxMotivo = extras.indexOf('--motivo');
    if (idxMotivo !== -1 && extras[idxMotivo + 1]) {
      motivo = extras[idxMotivo + 1];
    }
    const resp = cola.registrarDecisionIa(pendienteId, 'responder', decodificarSaltosCli(mensajeCrudo), motivo, {
      permitirMensajeAlto,
    });
    imprimirJson({ ok: true, respuesta: resp });
    return 0;
  }

  if (comando === 'ignorar') {
    const [pendienteId, motivo = ''] = resto;
    if (!pendienteId) {
      throw new Error('Uso: ignorar <pendienteId> "[motivo]"');
    }
    const resp = cola.registrarDecisionIa(pendienteId, 'ignorar', '', motivo);
    imprimirJson({ ok: true, respuesta: resp });
    return 0;
  }

  if (comando === 'anunciar') {
    const permitirMensajeAlto = resto.includes('--permitir-alto');
    const mensajeCrudo = resto.filter((a) => a !== '--permitir-alto').join(' ');
    if (!mensajeCrudo.trim()) {
      throw new Error('Uso: anunciar "<mensaje>" [--permitir-alto]');
    }
    const item = cola.encolarAnuncio(decodificarSaltosCli(mensajeCrudo), 'cli', {
      permitirMensajeAlto,
    });
    imprimirJson({ ok: true, anuncio: item });
    return 0;
  }

  if (comando === 'iniciar') {
    await ejecutarIniciar(config, cola);
    return null;
  }

  throw new Error(`Comando desconocido: "${comando}". Usa --help para ver opciones.`);
}

const esEjecucionDirecta =
  Boolean(process.argv[1]) && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href;

if (esEjecucionDirecta) {
  ejecutarCli().then((codigo) => {
    if (codigo !== null) process.exit(codigo);
  }).catch((err) => {
    console.error(`❌ ${err.message}`);
    process.exit(1);
  });
}
