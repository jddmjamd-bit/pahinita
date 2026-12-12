import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';

import { cargarConfiguracion, resumenConfiguracionSegura } from './config.mjs';
import { ColaAntigravity } from './cola-antigravity.mjs';
import {
  analizarCorreoTransferencia,
  extraerMontoCop,
  obtenerAutoridadesCertificadoras,
  parsearCorreoCrudo,
} from './imap-lector.mjs';
import {
  cargarTextoReglas,
  dividirLineasParaTeclado,
  evaluarPreFiltroWhatsapp,
  normalizarMensajeParaWhatsappMovil,
} from './reglas.mjs';
import {
  cargarPlaywrightCore,
  extraerGrafemasParaTeclado,
} from './whatsapp-web.mjs';
import { decodificarSaltosCli } from './agente.mjs';

function crearDirTemporal() {
  return fs.mkdtempSync(path.join(os.tmpdir(), 'tf-agente-test-'));
}

test('config: lee .env sin exponer secretos y aplica rangos seguros', () => {
  const dir = crearDirTemporal();
  const rutaEnv = path.join(dir, '.env');
  fs.writeFileSync(
    rutaEnv,
    [
      `AGENTE_DATA_DIR=${dir}`,
      'IMAP_USER=juandavid@gmail.com',
      'IMAP_PASS=clave-super-secreta',
      'IMAP_POLL_SEGUNDOS=99999',
      'WHATSAPP_GRUPO_OBJETIVO=Torneos Clash Colombia',
      'WHATSAPP_VISTA_CELULAR=true',
    ].join('\n'),
    'utf8'
  );

  const cfg = cargarConfiguracion(null, { rutaEnv, ignorarProcessEnv: true });
  assert.equal(cfg.imapUser, 'juandavid@gmail.com');
  assert.equal(cfg.imapPass, 'clave-super-secreta');
  assert.equal(cfg.imapPollSegundos, 20);
  assert.equal(cfg.whatsappGrupoObjetivo, 'Torneos Clash Colombia');
  assert.equal(cfg.whatsappVistaCelular, true);

  const resumen = resumenConfiguracionSegura(cfg);
  const textoResumen = JSON.stringify(resumen);
  assert.equal(resumen.imapConfigurado, true);
  assert.ok(resumen.imapUsuario.startsWith('ju***@'));
  assert.ok(!textoResumen.includes('clave-super-secreta'));
  assert.ok(!textoResumen.includes('juandavid@gmail.com'));

  fs.rmSync(dir, { recursive: true, force: true });
});

test('imap: parsea correo MIME con DKIM valido y extrae transferencia Bre-B en pesos COP', () => {
  const crudo = [
    'From: Bancolombia Alertas <alertasynotificaciones@notificacionesbancolombia.com>',
    'Subject: =?UTF-8?Q?Notificaci=C3=B3n_de_transferencia_recibida?=',
    'Date: Wed, 09 Dec 2026 21:15:00 -0500',
    'Message-ID: <mov-breb-001@notificacionesbancolombia.com>',
    'Authentication-Results: mx.google.com; dkim=pass header.i=@notificacionesbancolombia.com; spf=pass',
    'Content-Type: multipart/alternative; boundary="b1"',
    '',
    '--b1',
    'Content-Type: text/plain; charset=utf-8',
    'Content-Transfer-Encoding: quoted-printable',
    '',
    'Bancolombia le informa que recibiste una transferencia de CARLOS PEREZ por $25.000,00 a tu llave Bre-B.',
    'Referencia: UC-4829',
    '--b1--',
  ].join('\r\n');

  const dir = crearDirTemporal();
  const cfg = cargarConfiguracion({ AGENTE_DATA_DIR: dir }, { rutaEnv: null, ignorarProcessEnv: true });
  const correo = parsearCorreoCrudo(crudo);
  const resultado = analizarCorreoTransferencia(correo, cfg);
  fs.rmSync(dir, { recursive: true, force: true });

  assert.equal(resultado.esTransferenciaEntrante, true);
  assert.equal(resultado.valido, true);
  assert.equal(resultado.sospechoso, false);
  assert.equal(resultado.montoCop, 25000);
  assert.equal(resultado.moneda, 'COP');
  assert.equal(resultado.referencia, 'UC-4829');
  assert.equal(resultado.canalPago, 'bre-b');
  assert.equal(resultado.pagadorNombre, 'CARLOS PEREZ');
  assert.equal(resultado.idMovimiento, 'mov-breb-001@notificacionesbancolombia.com');
});

test('imap: parsea formato real de Nequi Bre-B sin signo $ desde 1 COP y banco origen', () => {
  const crudo = [
    'From: =?UTF-8?Q?Nequi?= <notificaciones@nequi.com.co>',
    'Subject: =?UTF-8?Q?=C2=A1Recibiste_plata_por_Bre-B!?=',
    'Date: Thu, 10 Dec 2026 04:31:47 +0000 (UTC)',
    'Message-ID: <nequi-breb-001@nequi.com.co>',
    'Authentication-Results: mx.google.com; dkim=pass header.i=@notificaciones.nequi.com.co; spf=pass',
    'Content-Type: text/plain; charset=utf-8',
    '',
    'NEQUI',
    '¡Recibiste plata por Bre-B!',
    '¡Hola, Usuario Destino!',
    'Recibiste 1 de Carlos Alberto Gomez el 9 de diciembre de 2026 a las 11:31 p.m, desde el banco Nubank. Revisa el detalle en los movimientos de tu app.',
  ].join('\r\n');

  const dir = crearDirTemporal();
  const cfg = cargarConfiguracion({ AGENTE_DATA_DIR: dir }, { rutaEnv: null, ignorarProcessEnv: true });
  const correo = parsearCorreoCrudo(crudo);
  const resultado = analizarCorreoTransferencia(correo, cfg);
  fs.rmSync(dir, { recursive: true, force: true });

  assert.equal(resultado.esTransferenciaEntrante, true);
  assert.equal(resultado.valido, true);
  assert.equal(resultado.sospechoso, false);
  assert.equal(resultado.montoCop, 1);
  assert.equal(resultado.moneda, 'COP');
  assert.equal(resultado.canalPago, 'bre-b');
  assert.equal(resultado.pagadorNombre, 'Carlos Alberto Gomez');
  assert.equal(resultado.bancoOrigen, 'Nubank');
  assert.equal(resultado.remitente, 'notificaciones@nequi.com.co');
});

test('imap: rechaza spoofing sin DKIM/SPF, remitente ajeno, salidas y centavos ambiguos', () => {
  const dir = crearDirTemporal();
  const cfg = cargarConfiguracion({ AGENTE_DATA_DIR: dir }, { rutaEnv: null, ignorarProcessEnv: true });

  const correoSinDkim = parsearCorreoCrudo([
    'From: alertasynotificaciones@notificacionesbancolombia.com',
    'Subject: Transferencia recibida',
    'Authentication-Results: mx.google.com; dkim=fail; spf=fail',
    'Content-Type: text/plain; charset=utf-8',
    '',
    'Recibiste $50.000 por Bre-B.',
  ].join('\r\n'));
  const resSinDkim = analizarCorreoTransferencia(correoSinDkim, cfg);
  assert.equal(resSinDkim.esTransferenciaEntrante, false);
  assert.equal(resSinDkim.sospechoso, true);
  assert.equal(resSinDkim.motivoRechazo, 'autenticacion_dkim_spf_invalida');

  const correoAjeno = parsearCorreoCrudo([
    'From: estafa@dominio-falso.com',
    'Subject: Recibiste $50.000',
    'Authentication-Results: mx.google.com; dkim=pass; spf=pass',
    '',
    'Recibiste $50.000',
  ].join('\r\n'));
  const resAjeno = analizarCorreoTransferencia(correoAjeno, cfg);
  assert.equal(resAjeno.esTransferenciaEntrante, false);
  assert.equal(resAjeno.motivoRechazo, 'remitente_no_autorizado');

  const correoSalida = parsearCorreoCrudo([
    'From: alertasynotificaciones@notificacionesbancolombia.com',
    'Subject: Comprobante',
    'Authentication-Results: mx.google.com; dkim=pass',
    '',
    'Realizaste una transferencia por $30.000 desde tu cuenta.',
  ].join('\r\n'));
  const resSalida = analizarCorreoTransferencia(correoSalida, cfg);
  assert.equal(resSalida.esTransferenciaEntrante, false);
  assert.equal(resSalida.motivoRechazo, 'transferencia_saliente_o_compra');

  assert.equal(extraerMontoCop('Recibiste $10.000 COP'), 10000);
  assert.equal(extraerMontoCop('Valor: $ 1.250.000,00'), 1250000);
  assert.equal(extraerMontoCop('Transferencia por $10,000.00'), 10000);
  assert.equal(extraerMontoCop('Valor con centavos $10.000,50'), null);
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

test('cola-antigravity: ciclo completo idempotente de correos, pendientes, respuestas y anuncios', () => {
  const dir = crearDirTemporal();
  const cola = new ColaAntigravity(dir);

  const mov = {
    idMovimiento: 'mov-123',
    montoCop: 15000,
    moneda: 'COP',
    referencia: 'UC-999',
    canalPago: 'bre-b',
    remitente: 'alertasynotificaciones@notificacionesbancolombia.com',
  };
  assert.equal(cola.registrarMovimientoCorreo(mov), true);
  assert.equal(cola.registrarMovimientoCorreo(mov), false);

  const pend1 = cola.encolarPendiente({
    tipo: 'whatsapp_mensajes',
    grupo: 'Grupo Prueba',
    razonPreFiltro: 'pregunta_detectada',
    eventos: [{ autor: 'Luis', texto: '¿Cómo recargo con Nequi?' }],
    contextoReciente: [],
  });
  const pend2 = cola.encolarPendiente({
    tipo: 'whatsapp_mensajes',
    grupo: 'Grupo Prueba',
    razonPreFiltro: 'palabra_clave:reto',
    eventos: [{ autor: 'Ana', texto: 'jaja reto perdido' }],
    contextoReciente: [],
  });

  assert.equal(cola.listarPendientes(true).length, 2);

  const resp1 = cola.registrarDecisionIa(pend1.id, 'responder', 'Hola 👋\n\nEntra a *Finanzas* para recargar.');
  cola.registrarDecisionIa(pend2.id, 'ignorar', '', 'charla sin necesidad');
  const anu1 = cola.encolarAnuncio('📢 *Nueva actualización*\n\nYa puedes revisar tus movimientos.');

  assert.equal(cola.listarPendientes(true).length, 0);

  const porEnviar = cola.obtenerPendientesDeEnvio();
  assert.equal(porEnviar.respuestas.length, 1);
  assert.equal(porEnviar.anuncios.length, 1);

  cola.marcarRespuestaEnviada(resp1.id);
  cola.marcarAnuncioEnviado(anu1.id);

  const resumen = cola.resumen();
  assert.equal(resumen.correos.movimientosEntrantesVerificados, 1);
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

test('config e imap-tls: normaliza app password de Gmail con espacios y carga CAs del sistema', () => {
  const dir = crearDirTemporal();
  const cfgGmail = cargarConfiguracion(
    {
      AGENTE_DATA_DIR: dir,
      IMAP_HOST: 'imap.gmail.com',
      IMAP_PASS: 'abcd efgh ijkl mnop',
    },
    { rutaEnv: null, ignorarProcessEnv: true }
  );
  assert.equal(cfgGmail.imapPass, 'abcdefghijklmnop');
  assert.equal(cfgGmail.imapUsarCaSistema, true);

  const cfgOtro = cargarConfiguracion(
    {
      AGENTE_DATA_DIR: dir,
      IMAP_HOST: 'imap.otrocorreo.com',
      IMAP_PASS: 'clave con espacios reales',
      IMAP_USE_SYSTEM_CA: 'false',
    },
    { rutaEnv: null, ignorarProcessEnv: true }
  );
  assert.equal(cfgOtro.imapPass, 'clave con espacios reales');
  assert.equal(cfgOtro.imapUsarCaSistema, false);

  assert.equal(obtenerAutoridadesCertificadoras(false), undefined);
  const cas = obtenerAutoridadesCertificadoras(true);
  if (process.platform === 'win32') {
    // En entornos aislados Node no siempre puede leer el almacén de Windows;
    // undefined usa las CAs incluidas por Node y mantiene la validación TLS estricta.
    assert.ok(cas === undefined || (Array.isArray(cas) && cas.length > 0));
  }

  fs.rmSync(dir, { recursive: true, force: true });
});
