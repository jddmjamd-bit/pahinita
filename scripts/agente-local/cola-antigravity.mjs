import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import {
  MAX_CARACTERES_WHATSAPP,
  estimarRenderMovilWhatsapp,
  normalizarMensajeParaWhatsappMovil,
} from './reglas.mjs';

const MAX_IDS_PROCESADOS = 2000;
const MAX_CORREOS_HISTORIAL = 500;
const MAX_RECHAZADOS_HISTORIAL = 200;
const MAX_HISTORIAL_WHATSAPP = 300;

function asegurarDirectorio(dirPath) {
  fs.mkdirSync(dirPath, { recursive: true });
}

function leerJsonSeguro(filePath, defecto) {
  try {
    if (!fs.existsSync(filePath)) return structuredClone(defecto);
    const contenido = fs.readFileSync(filePath, 'utf8').trim();
    if (!contenido) return structuredClone(defecto);
    return JSON.parse(contenido);
  } catch {
    return structuredClone(defecto);
  }
}

function escribirJsonAtomico(filePath, data) {
  asegurarDirectorio(path.dirname(filePath));
  const tmpPath = `${filePath}.${process.pid}.${crypto.randomBytes(4).toString('hex')}.tmp`;
  const contenido = `${JSON.stringify(data, null, 2)}\n`;
  fs.writeFileSync(tmpPath, contenido, 'utf8');
  try {
    fs.renameSync(tmpPath, filePath);
  } catch (err) {
    if (err && (err.code === 'EPERM' || err.code === 'EBUSY')) {
      fs.copyFileSync(tmpPath, filePath);
      fs.unlinkSync(tmpPath);
    } else {
      try { fs.unlinkSync(tmpPath); } catch { /* noop */ }
      throw err;
    }
  }
}

function estadoInicial() {
  return {
    uidsCorreoProcesados: [],
    mensajesWhatsappProcesados: [],
    ultimoEnvioWhatsappEpochMs: 0,
    estadoConexion: {
      correo: { ok: null, ultimaRevision: null, ultimoError: null },
      whatsapp: { conectado: false, grupo: '', ultimoLatido: null, ultimoError: null },
    },
  };
}

/**
 * Cola local atómica en JSON para coordinar IMAP, WhatsApp Web y Antigravity sin APIs externas.
 */
export class ColaAntigravity {
  constructor(runtimeDir) {
    this.runtimeDir = runtimeDir;
    this.rutaEstado = path.join(runtimeDir, 'estado.json');
    this.rutaCorreos = path.join(runtimeDir, 'bandeja-correos.json');
    this.rutaPendientes = path.join(runtimeDir, 'pendientes-ia.json');
    this.rutaRespuestas = path.join(runtimeDir, 'respuestas-ia.json');
    this.rutaAnuncios = path.join(runtimeDir, 'cola-anuncios.json');
    this.rutaHistorialWhatsapp = path.join(runtimeDir, 'historial-whatsapp.json');
    asegurarDirectorio(runtimeDir);
  }

  leerEstado() {
    const base = estadoInicial();
    const actual = leerJsonSeguro(this.rutaEstado, base);
    return {
      ...base,
      ...actual,
      estadoConexion: {
        correo: { ...base.estadoConexion.correo, ...(actual.estadoConexion?.correo || {}) },
        whatsapp: { ...base.estadoConexion.whatsapp, ...(actual.estadoConexion?.whatsapp || {}) },
      },
    };
  }

  actualizarEstado(mutador) {
    const estado = this.leerEstado();
    const actualizado = mutador(estado) || estado;
    if (Array.isArray(actualizado.uidsCorreoProcesados) && actualizado.uidsCorreoProcesados.length > MAX_IDS_PROCESADOS) {
      actualizado.uidsCorreoProcesados = actualizado.uidsCorreoProcesados.slice(-MAX_IDS_PROCESADOS);
    }
    if (Array.isArray(actualizado.mensajesWhatsappProcesados) && actualizado.mensajesWhatsappProcesados.length > MAX_IDS_PROCESADOS) {
      actualizado.mensajesWhatsappProcesados = actualizado.mensajesWhatsappProcesados.slice(-MAX_IDS_PROCESADOS);
    }
    escribirJsonAtomico(this.rutaEstado, actualizado);
    return actualizado;
  }

  registrarUidsCorreoProcesados(uids) {
    const lista = Array.isArray(uids) ? uids : [];
    if (lista.length === 0) return;
    this.actualizarEstado((est) => {
      const conjunto = new Set(est.uidsCorreoProcesados);
      for (const uid of lista) conjunto.add(uid);
      est.uidsCorreoProcesados = [...conjunto];
    });
  }

  registrarIdWhatsappProcesado(idMensaje) {
    if (!idMensaje) return;
    this.actualizarEstado((est) => {
      if (!est.mensajesWhatsappProcesados.includes(idMensaje)) {
        est.mensajesWhatsappProcesados.push(idMensaje);
      }
    });
  }

  actualizarEstadoCorreo(info) {
    this.actualizarEstado((est) => {
      est.estadoConexion.correo = {
        ...est.estadoConexion.correo,
        ...info,
      };
    });
  }

  actualizarEstadoWhatsapp(info) {
    this.actualizarEstado((est) => {
      est.estadoConexion.whatsapp = {
        ...est.estadoConexion.whatsapp,
        ...info,
      };
    });
  }

  leerBandejaCorreos() {
    return leerJsonSeguro(this.rutaCorreos, { movimientos: [], rechazados: [] });
  }

  registrarMovimientoCorreo(movimiento) {
    const bandeja = this.leerBandejaCorreos();
    const yaExiste = bandeja.movimientos.some((m) => m.idMovimiento === movimiento.idMovimiento);
    if (yaExiste) return false;

    bandeja.movimientos.push({
      ...movimiento,
      procesadoEnPlataforma: Boolean(movimiento.procesadoEnPlataforma),
    });
    if (bandeja.movimientos.length > MAX_CORREOS_HISTORIAL) {
      bandeja.movimientos = bandeja.movimientos.slice(-MAX_CORREOS_HISTORIAL);
    }
    escribirJsonAtomico(this.rutaCorreos, bandeja);
    return true;
  }

  registrarCorreoRechazado(rechazo) {
    const bandeja = this.leerBandejaCorreos();
    const clave = `${rechazo.uid || ''}|${rechazo.motivoRechazo || ''}|${rechazo.asunto || ''}`;
    const yaExiste = bandeja.rechazados.some(
      (r) => `${r.uid || ''}|${r.motivoRechazo || ''}|${r.asunto || ''}` === clave
    );
    if (yaExiste) return false;

    bandeja.rechazados.push({
      ...rechazo,
      registradoEn: new Date().toISOString(),
    });
    if (bandeja.rechazados.length > MAX_RECHAZADOS_HISTORIAL) {
      bandeja.rechazados = bandeja.rechazados.slice(-MAX_RECHAZADOS_HISTORIAL);
    }
    escribirJsonAtomico(this.rutaCorreos, bandeja);
    return true;
  }

  leerPendientes() {
    return leerJsonSeguro(this.rutaPendientes, { items: [] });
  }

  leerHistorialWhatsapp() {
    return leerJsonSeguro(this.rutaHistorialWhatsapp, { items: [] });
  }

  registrarEventoHistorialWhatsapp(evento) {
    if (!evento || !evento.id) return false;
    const data = this.leerHistorialWhatsapp();
    if (data.items.some((it) => it.id === evento.id)) {
      return false;
    }
    data.items.push({
      id: evento.id,
      fechaDetectado: evento.fechaDetectado || new Date().toISOString(),
      grupo: evento.grupo || '',
      autor: evento.autor || '',
      esPropio: Boolean(evento.esPropio),
      tipo: evento.tipo || 'mensaje',
      hora: evento.hora || '',
      texto: evento.texto || '',
      respuestaA: evento.respuestaA || null,
      origen: evento.origen || 'tiempo_real',
      accionFiltro: evento.accionFiltro || '',
    });
    if (data.items.length > MAX_HISTORIAL_WHATSAPP) {
      data.items = data.items.slice(-MAX_HISTORIAL_WHATSAPP);
    }
    escribirJsonAtomico(this.rutaHistorialWhatsapp, data);
    return true;
  }

  limpiarPendientes(motivo = 'limpiado_manual') {
    const pendientesData = this.leerPendientes();
    const ahora = new Date().toISOString();
    let descartados = 0;
    for (const item of pendientesData.items) {
      if (item.estado === 'pendiente') {
        item.estado = 'descartado';
        item.motivo = motivo;
        item.actualizadoEn = ahora;
        descartados += 1;
      }
    }
    if (descartados > 0) {
      escribirJsonAtomico(this.rutaPendientes, pendientesData);
    }
    return { descartados, totalRestantesPendientes: 0 };
  }

  listarPendientes(soloPendientes = true) {
    const data = this.leerPendientes();
    return soloPendientes
      ? data.items.filter((item) => item.estado === 'pendiente')
      : data.items;
  }

  encolarPendiente({
    tipo,
    grupo,
    razonPreFiltro,
    modoContexto = 'desde_cero',
    eventos,
    hiloConversacion,
    contextoReciente,
    autoresRecienUnidos = [],
    incluyeSticker = false,
    rutaReglas,
  }) {
    const data = this.leerPendientes();
    const hilo = Array.isArray(hiloConversacion)
      ? hiloConversacion
      : (Array.isArray(contextoReciente) ? contextoReciente : []);
    const item = {
      id: `wa-${Date.now()}-${crypto.randomBytes(3).toString('hex')}`,
      tipo: tipo || 'whatsapp_mensajes',
      grupo: grupo || '',
      razonPreFiltro: razonPreFiltro || '',
      modoContexto,
      incluyeSticker: Boolean(incluyeSticker),
      autoresRecienUnidos: Array.isArray(autoresRecienUnidos) ? autoresRecienUnidos : [],
      eventos: Array.isArray(eventos) ? eventos : [],
      hiloConversacion: hilo,
      contextoReciente: Array.isArray(contextoReciente) ? contextoReciente : hilo,
      rutaReglas: rutaReglas || '',
      estado: 'pendiente',
      creadoEn: new Date().toISOString(),
    };
    data.items.push(item);
    escribirJsonAtomico(this.rutaPendientes, data);
    return item;
  }

  leerRespuestas() {
    return leerJsonSeguro(this.rutaRespuestas, { items: [] });
  }

  registrarDecisionIa(pendienteId, accion, mensaje = '', motivo = '', opciones = {}) {
    const accionNorm = String(accion || '').trim().toLowerCase();
    if (accionNorm !== 'responder' && accionNorm !== 'ignorar') {
      throw new Error(`Acción inválida "${accion}". Usa "responder" o "ignorar".`);
    }

    const pendientesData = this.leerPendientes();
    const pendiente = pendientesData.items.find((it) => it.id === pendienteId);
    if (!pendiente) {
      throw new Error(`No existe ningún pendiente con id "${pendienteId}".`);
    }
    if (pendiente.estado !== 'pendiente') {
      throw new Error(`El pendiente "${pendienteId}" ya está en estado "${pendiente.estado}".`);
    }

    let mensajeLimpio = '';
    let estimacionMovil = null;
    if (accionNorm === 'responder') {
      mensajeLimpio = normalizarMensajeParaWhatsappMovil(mensaje, {
        maxCaracteres: MAX_CARACTERES_WHATSAPP,
        validarAlturaMovil: !opciones.permitirMensajeAlto,
        validarEmojisHuerfanos: !opciones.permitirEmojiHuerfano,
      });
      const est = estimarRenderMovilWhatsapp(mensajeLimpio);
      estimacionMovil = {
        porcentajePantallaMovil: est.porcentajePantallaMovil,
        lineasTexto: est.lineasTexto,
        incluyeEnlace: est.incluyeEnlace,
        altoBurbujaPx: est.altoBurbujaPx,
      };
    }

    const respuestasData = this.leerRespuestas();
    const respuesta = {
      id: `resp-${Date.now()}-${crypto.randomBytes(3).toString('hex')}`,
      pendienteId,
      accion: accionNorm,
      mensaje: mensajeLimpio,
      ...(estimacionMovil ? { estimacionMovil } : {}),
      motivo: String(motivo || '').trim(),
      estado: accionNorm === 'responder' ? 'pendiente_envio' : 'aplicada',
      creadoEn: new Date().toISOString(),
    };
    respuestasData.items.push(respuesta);
    escribirJsonAtomico(this.rutaRespuestas, respuestasData);

    pendiente.estado = accionNorm === 'responder' ? 'aprobado_para_envio' : 'ignorado';
    pendiente.actualizadoEn = new Date().toISOString();
    if (respuesta.motivo) pendiente.motivo = respuesta.motivo;
    escribirJsonAtomico(this.rutaPendientes, pendientesData);

    return respuesta;
  }

  leerAnuncios() {
    return leerJsonSeguro(this.rutaAnuncios, { items: [] });
  }

  encolarAnuncio(mensaje, origen = 'cli', opciones = {}) {
    const mensajeLimpio = normalizarMensajeParaWhatsappMovil(mensaje, {
      maxCaracteres: MAX_CARACTERES_WHATSAPP,
      validarAlturaMovil: !opciones.permitirMensajeAlto,
      validarEmojisHuerfanos: !opciones.permitirEmojiHuerfano,
    });
    const est = estimarRenderMovilWhatsapp(mensajeLimpio);
    const data = this.leerAnuncios();
    const item = {
      id: `anu-${Date.now()}-${crypto.randomBytes(3).toString('hex')}`,
      mensaje: mensajeLimpio,
      estimacionMovil: {
        porcentajePantallaMovil: est.porcentajePantallaMovil,
        lineasTexto: est.lineasTexto,
        incluyeEnlace: est.incluyeEnlace,
        altoBurbujaPx: est.altoBurbujaPx,
      },
      origen,
      estado: 'pendiente_envio',
      creadoEn: new Date().toISOString(),
    };
    data.items.push(item);
    escribirJsonAtomico(this.rutaAnuncios, data);
    return item;
  }

  obtenerPendientesDeEnvio() {
    const respuestas = this.leerRespuestas().items.filter(
      (r) => r.accion === 'responder' && r.estado === 'pendiente_envio'
    );
    const anuncios = this.leerAnuncios().items.filter((a) => a.estado === 'pendiente_envio');
    return { respuestas, anuncios };
  }

  marcarRespuestaEnviada(respuestaId) {
    const respuestasData = this.leerRespuestas();
    const resp = respuestasData.items.find((r) => r.id === respuestaId);
    if (!resp) return;
    resp.estado = 'enviada';
    resp.enviadaEn = new Date().toISOString();
    escribirJsonAtomico(this.rutaRespuestas, respuestasData);

    const pendientesData = this.leerPendientes();
    const pendiente = pendientesData.items.find((p) => p.id === resp.pendienteId);
    if (pendiente) {
      pendiente.estado = 'respondido';
      pendiente.actualizadoEn = resp.enviadaEn;
      escribirJsonAtomico(this.rutaPendientes, pendientesData);
    }

    this.actualizarEstado((est) => {
      est.ultimoEnvioWhatsappEpochMs = Date.now();
    });
  }

  marcarRespuestaError(respuestaId, mensajeError) {
    const respuestasData = this.leerRespuestas();
    const resp = respuestasData.items.find((r) => r.id === respuestaId);
    if (!resp) return;
    resp.estado = 'error';
    resp.error = String(mensajeError || 'Error enviando mensaje');
    resp.actualizadoEn = new Date().toISOString();
    escribirJsonAtomico(this.rutaRespuestas, respuestasData);
  }

  marcarAnuncioEnviado(anuncioId) {
    const data = this.leerAnuncios();
    const anuncio = data.items.find((a) => a.id === anuncioId);
    if (!anuncio) return;
    anuncio.estado = 'enviado';
    anuncio.enviadoEn = new Date().toISOString();
    escribirJsonAtomico(this.rutaAnuncios, data);

    this.actualizarEstado((est) => {
      est.ultimoEnvioWhatsappEpochMs = Date.now();
    });
  }

  marcarAnuncioError(anuncioId, mensajeError) {
    const data = this.leerAnuncios();
    const anuncio = data.items.find((a) => a.id === anuncioId);
    if (!anuncio) return;
    anuncio.estado = 'error';
    anuncio.error = String(mensajeError || 'Error enviando anuncio');
    anuncio.actualizadoEn = new Date().toISOString();
    escribirJsonAtomico(this.rutaAnuncios, data);
  }

  resumen() {
    const estado = this.leerEstado();
    const bandeja = this.leerBandejaCorreos();
    const pendientes = this.leerPendientes().items;
    const respuestas = this.leerRespuestas().items;
    const anuncios = this.leerAnuncios().items;

    const historial = this.leerHistorialWhatsapp().items;

    return {
      estadoConexion: estado.estadoConexion,
      ultimoEnvioWhatsapp: estado.ultimoEnvioWhatsappEpochMs
        ? new Date(estado.ultimoEnvioWhatsappEpochMs).toISOString()
        : null,
      correos: {
        uidsRevisados: estado.uidsCorreoProcesados.length,
        movimientosEntrantesVerificados: bandeja.movimientos.length,
        pendientesEnPlataforma: bandeja.movimientos.filter((m) => !m.procesadoEnPlataforma).length,
        rechazadosSeguridad: bandeja.rechazados.length,
      },
      whatsapp: {
        mensajesEnHistorial: historial.length,
        pendientesParaIa: pendientes.filter((p) => p.estado === 'pendiente').length,
        respuestasPorEnviar: respuestas.filter((r) => r.accion === 'responder' && r.estado === 'pendiente_envio').length,
        anunciosPorEnviar: anuncios.filter((a) => a.estado === 'pendiente_envio').length,
        anunciosEnviados: anuncios.filter((a) => a.estado === 'enviado').length,
      },
    };
  }

  obtenerVistaControl(limiteHistorial = 50) {
    const tope = Math.max(1, Math.min(300, Number(limiteHistorial) || 50));
    const historial = this.leerHistorialWhatsapp().items.slice(-tope);
    const pendientes = this.leerPendientes().items;
    const respuestas = this.leerRespuestas().items.slice(-30);
    const anuncios = this.leerAnuncios().items.slice(-30);
    const bandeja = this.leerBandejaCorreos();

    return {
      rutas: {
        runtimeDir: this.runtimeDir,
        historialWhatsapp: this.rutaHistorialWhatsapp,
        pendientes: this.rutaPendientes,
        respuestas: this.rutaRespuestas,
        anuncios: this.rutaAnuncios,
      },
      resumen: this.resumen(),
      historialWhatsapp: historial,
      pendientesActivos: pendientes.filter((p) => p.estado === 'pendiente'),
      ultimosPendientesResueltos: pendientes.filter((p) => p.estado !== 'pendiente').slice(-20),
      respuestas,
      anuncios,
      ultimosCorreos: bandeja.movimientos.slice(-15),
    };
  }
}
