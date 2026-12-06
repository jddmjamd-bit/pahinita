import React, { useState, useEffect, useCallback } from 'react';
import { Outlet, useNavigate, useLocation } from 'react-router-dom';
import { useAppStore } from '../store/useAppStore';
import {
    obtenerPermisoNotificacionesNavegador,
    registrarPushNavegador,
    solicitarPermisoYRegistrarPush,
    cerrarPushBusqueda
} from '../services/browserPush';
import {
    calcularRestanteSegundos,
    formatearTiempoReloj,
    parsearDatosAviso
} from '../utils/tiempoMatchmaking';
import './Lobby.css';

const formatearHoraAviso = (valor) => {
    if (!valor) return '';
    const fecha = typeof valor === 'number' ? new Date(valor) : new Date(valor);
    if (Number.isNaN(fecha.getTime())) return '';
    return fecha.toLocaleTimeString('es-CO', { hour: '2-digit', minute: '2-digit' });
};

const esAvisoAnuncios = (aviso) => {
    if (!aviso) return false;
    const datos = parsearDatosAviso(aviso.datos);
    if (typeof datos?.canal === 'string' && datos.canal.trim().toLowerCase() === 'anuncios') {
        return true;
    }
    return typeof aviso.ruta === 'string' && /[?&]canal=anuncios\b/i.test(aviso.ruta);
};

// Solo la notificación que está encima (activa) muestra y corre el temporizador de 5 s (8 s en anuncios).
// Las demás esperan sin contador; al quedar encima retoman con los segundos que les quedaban.
function NotificacionEnVivo({ aviso, activa, esAnuncio = false, onExpire, onOpen, onDismiss }) {
    const [restantes, setRestantes] = useState(() => (esAnuncio ? 8 : 5));
    const [ahoraMs, setAhoraMs] = useState(() => Date.now());
    const datosAviso = parsearDatosAviso(aviso?.datos);
    const estadoVisual = typeof datosAviso.estadoVisual === 'string' ? datosAviso.estadoVisual : '';
    const claseVisual = estadoVisual === 'pendiente' || estadoVisual === 'positivo' || estadoVisual === 'negativo'
        ? `is-mov-${estadoVisual}`
        : (esAnuncio ? 'is-anuncio' : '');
    const origenMovimiento = typeof datosAviso.origen === 'string' ? datosAviso.origen : '';
    const horaAviso = formatearHoraAviso(aviso?.creada_en || aviso?.recibidoEn);
    const segAceptarTotal = Number(datosAviso.segundosRestantesAceptar ?? datosAviso.expiraEnSegundos ?? 0);
    const tiempoAceptar = aviso?.categoria === 'partida' && (segAceptarTotal > 0 || Number(datosAviso.expiraEnEpochMs) > 0)
        ? calcularRestanteSegundos(segAceptarTotal, aviso?.recibidoEn, ahoraMs, datosAviso.expiraEnEpochMs)
        : 0;

    useEffect(() => {
        if (!activa) return undefined;
        const timer = setInterval(() => {
            setRestantes(actual => Math.max(0, actual - 1));
            setAhoraMs(Date.now());
        }, 1000);
        return () => clearInterval(timer);
    }, [activa]);

    useEffect(() => {
        if (activa && restantes <= 0) onExpire(aviso);
    }, [activa, restantes, aviso, onExpire]);

    return (
        <article className={`live-notification ${claseVisual}`.trim()} key={aviso.id}>
            <button className="live-notification-open" onClick={() => onOpen(aviso)}>
                <div className="live-notification-head">
                    <strong>{aviso.titulo}</strong>
                    {horaAviso && <small className="live-notification-time">{horaAviso}</small>}
                </div>
                <span>{aviso.mensaje}</span>
                {origenMovimiento && (
                    <small className="live-notification-origin">Origen: {origenMovimiento}</small>
                )}
                {tiempoAceptar > 0 && (
                    <small className="live-notification-accept-left">
                        ⏱ Te quedan {formatearTiempoReloj(tiempoAceptar)} para aceptar
                    </small>
                )}
            </button>
            {activa && (
                <span className="live-notification-countdown" aria-label={`Se oculta en ${restantes} segundos`}>
                    {restantes}s
                </span>
            )}
            <button className="live-notification-dismiss" onClick={() => onDismiss(aviso)}
                aria-label="Eliminar aviso">×</button>
        </article>
    );
}

export default function Lobby() {
    const navigate = useNavigate();
    const location = useLocation();
    
    const user = useAppStore(state => state.user);
    const modoVistaPrevia = useAppStore(state => state.modoVistaPrevia);
    const salirVistaPrevia = useAppStore(state => state.salirVistaPrevia);
    const avisoAccionVistaPrevia = useAppStore(state => state.avisoAccionVistaPrevia);
    const cerrarAvisoVistaPrevia = useAppStore(state => state.cerrarAvisoVistaPrevia);
    const esVistaPrevia = !user && modoVistaPrevia;
    const currentUser = user || { username: esVistaPrevia ? 'Visitante' : 'Usuario', saldo: 0, estado: 'normal' };
    const logout = useAppStore(state => state.logout);
    const connectSocket = useAppStore(state => state.connectSocket);
    const disconnectSocket = useAppStore(state => state.disconnectSocket);
    const matchState = useAppStore(state => state.matchState);
    const socket = useAppStore(state => state.socket);
    const notificaciones = useAppStore(state => state.notificaciones);
    const notificacionesSinLeer = useAppStore(state => state.notificacionesSinLeer);
    const usuariosOnline = useAppStore(state => state.usuariosOnline);
    const retoRecibido = useAppStore(state => state.retoRecibido);
    const setRetoRecibido = useAppStore(state => state.setRetoRecibido);
    const cargarNotificaciones = useAppStore(state => state.cargarNotificaciones);
    const cargarEstadoMatchmaking = useAppStore(state => state.cargarEstadoMatchmaking);
    const marcarCategoriaLeida = useAppStore(state => state.marcarCategoriaLeida);
    const marcarNotificacionLeida = useAppStore(state => state.marcarNotificacionLeida);
    const descartarNotificacion = useAppStore(state => state.descartarNotificacion);
    const setPushToken = useAppStore(state => state.setPushToken);
    const inMatch = matchState.inMatch;
    const enZonaPruebas = Boolean(
        currentUser?.en_zona_pruebas
        || currentUser?.zona_activa === 'prueba'
        || currentUser?.tipo_suscripcion === 'prueba'
    );
    const esNavegadorWeb = !window.Capacitor?.isNativePlatform?.()
        && window.location?.protocol !== 'capacitor:';

    // Al encontrar partida (o restaurarla) el usuario va a la sala, esté donde esté. Solo al cambiar a "en partida":
    // después puede moverse libremente por la app.
    useEffect(() => {
        if (inMatch && location.pathname !== '/match') navigate('/match');
        // eslint-disable-next-line react-hooks/exhaustive-deps
    }, [inMatch]);

    useEffect(() => {
        if (user && user.id) {
            connectSocket();
        } else {
            disconnectSocket();
        }
    }, [user, connectSocket, disconnectSocket]);

    const [isMobileMenuOpen, setMobileMenuOpen] = useState(false);
    const [avisosOcultos, setAvisosOcultos] = useState(() => new Set());
    const [retoAhoraMs, setRetoAhoraMs] = useState(() => Date.now());
    const [permisoNotifWeb, setPermisoNotifWeb] = useState(() => obtenerPermisoNotificacionesNavegador());
    const [avisoNotifCerrado, setAvisoNotifCerrado] = useState(false);

    useEffect(() => {
        setAvisosOcultos(new Set());
    }, [user?.id, enZonaPruebas]);

    useEffect(() => {
        if (!retoRecibido) return undefined;
        const timer = setInterval(() => setRetoAhoraMs(Date.now()), 1000);
        return () => clearInterval(timer);
    }, [retoRecibido]);

    const retoRestanteSeg = retoRecibido
        ? calcularRestanteSegundos(
            retoRecibido.expiraEnSegundos ?? retoRecibido.segundosRestantesAceptar ?? 90,
            retoRecibido.recibidoEn,
            retoAhoraMs,
            retoRecibido.expiraEnEpochMs
        )
        : 0;

    const activarPushWeb = useCallback(async () => {
        if (!currentUser?.id || !esNavegadorWeb) return;
        const resultado = await solicitarPermisoYRegistrarPush(currentUser.id);
        if (resultado?.permiso) {
            setPermisoNotifWeb(resultado.permiso);
        } else {
            setPermisoNotifWeb(obtenerPermisoNotificacionesNavegador());
        }
        if (resultado?.token) {
            setPushToken(resultado.token);
        }
    }, [currentUser?.id, esNavegadorWeb, setPushToken]);

    useEffect(() => {
        if (!currentUser?.id) return undefined;
        void cargarNotificaciones();
        void cargarEstadoMatchmaking();
        if (!esNavegadorWeb || typeof Notification === 'undefined') return undefined;

        const permisoActual = obtenerPermisoNotificacionesNavegador();
        setPermisoNotifWeb(permisoActual);
        if (permisoActual === 'granted') {
            void registrarPushNavegador(currentUser.id).then(resultado => {
                if (resultado.token) setPushToken(resultado.token);
            });
            return undefined;
        }
        if (permisoActual !== 'default') return undefined;

        void activarPushWeb();
        let resuelto = false;
        const alPrimerGesto = () => {
            if (resuelto) return;
            resuelto = true;
            if (obtenerPermisoNotificacionesNavegador() === 'default') {
                void activarPushWeb();
            }
        };
        window.addEventListener('pointerdown', alPrimerGesto, { once: true, capture: true });
        window.addEventListener('click', alPrimerGesto, { once: true, capture: true });
        window.addEventListener('keydown', alPrimerGesto, { once: true, capture: true });
        return () => {
            resuelto = true;
            window.removeEventListener('pointerdown', alPrimerGesto, { capture: true });
            window.removeEventListener('click', alPrimerGesto, { capture: true });
            window.removeEventListener('keydown', alPrimerGesto, { capture: true });
        };
    }, [currentUser?.id, cargarNotificaciones, cargarEstadoMatchmaking, esNavegadorWeb, setPushToken, activarPushWeb]);

    useEffect(() => {
        if (!currentUser?.id) return;
        const categoria = location.pathname === '/soporte' ? 'soporte'
            : location.pathname === '/chatbot' ? 'asistente'
                : location.pathname === '/leaderboard' ? 'ranking'
                    : location.pathname === '/sorteos' ? 'sorteos'
                        : location.pathname === '/match' ? 'partida'
                            : (location.pathname === '/finance' || location.pathname === '/admin') ? 'finanzas' : '';
        if (categoria) void marcarCategoriaLeida(categoria);
    }, [location.pathname, currentUser?.id, marcarCategoriaLeida]);

    useEffect(() => {
        if (!socket || !esNavegadorWeb) return undefined;
        const alEliminar = datos => {
            if (datos?.eventoClave) void cerrarPushBusqueda(datos.eventoClave);
        };
        socket.on('notificacion_eliminada', alEliminar);
        return () => socket.off('notificacion_eliminada', alEliminar);
    }, [esNavegadorWeb, socket]);

    const ocultarAvisosAnunciosActuales = useCallback(() => {
        setAvisosOcultos(actuales => {
            const siguiente = new Set(actuales);
            for (const item of notificaciones) {
                if (esAvisoAnuncios(item)) siguiente.add(Number(item.id));
            }
            return siguiente;
        });
    }, [notificaciones]);

    const notificacionAbierta = (aviso) => {
        if (esAvisoAnuncios(aviso)) {
            ocultarAvisosAnunciosActuales();
            void marcarCategoriaLeida('chat', 'anuncios');
            navigate('/chat?canal=anuncios');
            return;
        }
        void marcarNotificacionLeida(aviso.id);
        navigate(aviso.ruta || '/chat');
    };

    const expirarNotificacion = useCallback((aviso) => {
        if (!aviso) return;
        if (esAvisoAnuncios(aviso)) {
            // Oculta el cuadro emergente sin marcar leído ni descartar: conserva el puntito rojo hasta entrar a Anuncios.
            ocultarAvisosAnunciosActuales();
            return;
        }
        setAvisosOcultos(actuales => new Set(actuales).add(Number(aviso.id)));
        void descartarNotificacion(aviso.id);
    }, [descartarNotificacion, ocultarAvisosAnunciosActuales]);

    const descartarAvisoEnVivo = useCallback((aviso) => {
        if (!aviso) return;
        if (esAvisoAnuncios(aviso)) {
            ocultarAvisosAnunciosActuales();
            return;
        }
        setAvisosOcultos(actuales => new Set(actuales).add(Number(aviso.id)));
        void descartarNotificacion(aviso.id);
    }, [descartarNotificacion, ocultarAvisosAnunciosActuales]);

    let anuncioIncluido = false;
    const avisosEnVivo = notificaciones
        .filter(aviso => {
            if (aviso.leida_en || avisosOcultos.has(Number(aviso.id))) return false;
            if (esAvisoAnuncios(aviso)) {
                if (anuncioIncluido) return false;
                anuncioIncluido = true;
                return true;
            }
            return aviso.categoria !== 'chat';
        })
        .slice(0, 6);

    const punto = (categoria) => Number(notificacionesSinLeer[categoria] || 0) > 0
        ? <span className="notification-dot" aria-label={`${notificacionesSinLeer[categoria]} avisos nuevos`} />
        : null;
    const handleLogout = async () => {
        logout();
        navigate('/auth');
    };

    const irAAuth = (modo = 'login') => {
        salirVistaPrevia();
        navigate('/auth', { state: { modo } });
    };

    const isActive = (path) => location.pathname === path ? 'active' : '';

    const handleNavigation = (path) => {
        navigate(path);
        setMobileMenuOpen(false);
    };

    return (
        <div className="discord-layout">
            <button className="mobile-menu-btn" onClick={() => setMobileMenuOpen(!isMobileMenuOpen)}>
                ☰
            </button>
            
            {isMobileMenuOpen && (
                <div className="mobile-overlay" onClick={() => setMobileMenuOpen(false)}></div>
            )}

            <aside className={`sidebar ${isMobileMenuOpen ? 'open' : ''}`}>
                <div className="profile-box">
                    <h3>{currentUser.username}</h3>
                    {esVistaPrevia && (
                        <div className="zone-badge is-preview">
                            👀 Vista Previa
                        </div>
                    )}
                    {(enZonaPruebas || currentUser.tipo_suscripcion === 'admin') && (
                        <div className={`zone-badge ${enZonaPruebas ? 'is-test' : 'is-normal'}`}>
                            {enZonaPruebas ? '🧪 Zona de Pruebas' : '🟢 Zona Normal'}
                        </div>
                    )}
                    <div className="status-indicator">
                        <span className="status-dot"></span>
                        <span>{esVistaPrevia
                            ? 'Solo lectura · Demo'
                            : matchState.status === 'searching'
                                ? 'Buscando partida'
                                : matchState.inMatch && matchState.status === 'playing'
                                    ? 'Jugando'
                                    : matchState.inMatch
                                        ? 'En sala'
                                        : currentUser.estado === 'normal' ? 'Libre' : 'Disponible'}</span>
                    </div>
                    <p className="money">${currentUser.saldo.toLocaleString()}</p>

                    <button
                        type="button"
                        className={`mini-btn finance-btn ${isActive('/finance')}`}
                        onClick={() => handleNavigation('/finance')}
                    >
                        <span>💰 Finanzas / Movimientos</span>{punto('finanzas')}
                    </button>
                    {(currentUser.tipo_suscripcion === 'admin' || currentUser.tipo_suscripcion === 'moderador') && (
                        <button className="mini-btn admin-btn" onClick={() => handleNavigation('/admin')} style={{marginTop: 5}}>
                            <span>👑 Admin</span>{punto('finanzas')}
                        </button>
                    )}
                </div>
                
                <div className="channels-list">
                    <div className={`channel ${isActive('/chat')}`} onClick={() => handleNavigation('/chat')}>
                        <span># 💬 Chat / Anuncios</span>{punto('chat')}
                    </div>
                    <div className={`channel ${isActive('/match')}`} onClick={() => handleNavigation('/match')}>
                        <span>⚔️ Jugar / Privada</span>{punto('partida')}
                    </div>
                    <div className={`channel ${isActive('/sorteos')}`} onClick={() => handleNavigation('/sorteos')}>
                        <span>🎁 Sorteos</span>{punto('sorteos')}
                    </div>
                    <div className={`channel ${isActive('/leaderboard')}`} onClick={() => handleNavigation('/leaderboard')}>
                        <span>🏆 Rankings</span>{punto('ranking')}
                    </div>
                    <div className={`channel ${isActive('/referidos')}`} onClick={() => handleNavigation('/referidos')}>
                        <span>👥 Referidos</span>
                    </div>
                    <div className={`channel ${isActive('/chatbot')}`} onClick={() => handleNavigation('/chatbot')}>
                        <span>🤖 Asistente</span>{punto('asistente')}
                    </div>
                    <div className={`channel ${isActive('/faq')}`} onClick={() => handleNavigation('/faq')}>❓ Ayuda / FAQ</div>
                    <div className={`channel ${isActive('/soporte')}`} onClick={() => handleNavigation('/soporte')}>
                        <span>✉️ Hablar con el admin</span>{punto('soporte')}
                    </div>
                </div>

                <div className="online-count">
                    <span className="status-dot" />
                    {esVistaPrevia ? 'Vista previa (datos de ejemplo)' : `${usuariosOnline} usuarios en línea`}
                </div>
                
                {esVistaPrevia ? (
                    <button className="logout-btn preview-login-btn" onClick={() => irAAuth('login')}>
                        🔑 Iniciar sesión / Crear cuenta
                    </button>
                ) : (
                    <button className="logout-btn" onClick={handleLogout}>Salir</button>
                )}
            </aside>

            <main className="chat-area">
                {esVistaPrevia && (
                    <div className="preview-mode-banner" role="status">
                        <span>
                            👀 <strong>Modo Vista Previa (solo lectura)</strong> — Estás viendo datos de demostración. Inicia sesión para ver datos reales e interactuar.
                        </span>
                        <div className="preview-mode-banner-actions">
                            <button type="button" className="preview-banner-btn primary" onClick={() => irAAuth('login')}>
                                Iniciar sesión
                            </button>
                            <button type="button" className="preview-banner-btn" onClick={() => irAAuth('registro')}>
                                Crear cuenta
                            </button>
                        </div>
                    </div>
                )}
                {enZonaPruebas && (
                    <div className="test-zone-banner" role="status">
                        <span>
                            🧪 <strong>Copia Temporal de Pruebas</strong> — Historial, saldo y partidas aislados en la base de pruebas.
                        </span>
                        {currentUser.tipo_suscripcion === 'admin' && location.pathname !== '/admin' && (
                            <button type="button" className="test-zone-banner-btn" onClick={() => handleNavigation('/admin')}>
                                Gestionar zona
                            </button>
                        )}
                    </div>
                )}
                {!esVistaPrevia && currentUser?.id && esNavegadorWeb && permisoNotifWeb === 'default' && !avisoNotifCerrado && (
                    <div className="notif-permission-banner" role="status">
                        <span>
                            🔔 <strong>Activa las notificaciones del navegador</strong> para recibir avisos cuando alguien busque partida o te envíen mensajes.
                        </span>
                        <div className="notif-permission-actions">
                            <button type="button" className="notif-permission-btn" onClick={() => void activarPushWeb()}>
                                🔔 Activar notificaciones
                            </button>
                            <button
                                type="button"
                                className="notif-permission-close"
                                aria-label="Cerrar recordatorio de notificaciones"
                                onClick={() => setAvisoNotifCerrado(true)}
                            >
                                ×
                            </button>
                        </div>
                    </div>
                )}
                <Outlet />
            </main>

            {avisoAccionVistaPrevia && (
                <div className="mm-challenge-modal-backdrop" role="dialog" aria-modal="true" aria-labelledby="preview-auth-titulo" onClick={cerrarAvisoVistaPrevia}>
                    <div className="mm-challenge-modal preview-auth-modal" onClick={e => e.stopPropagation()}>
                        <h3 id="preview-auth-titulo">🔒 Inicia sesión para interactuar</h3>
                        <p>
                            Estás explorando el <strong>modo vista previa</strong> con datos de ejemplo y sin conexión activa.
                        </p>
                        <p className="mm-challenge-question">
                            Para <strong>{avisoAccionVistaPrevia}</strong> y ver los datos reales de la plataforma, inicia sesión o crea tu cuenta.
                        </p>
                        <div className="mm-challenge-actions">
                            <button type="button" className="mm-challenge-accept" onClick={() => irAAuth('login')}>
                                🔑 Iniciar sesión
                            </button>
                            <button type="button" className="mm-challenge-decline" onClick={() => irAAuth('registro')}>
                                ✨ Crear cuenta
                            </button>
                            <button type="button" className="mm-challenge-decline" onClick={cerrarAvisoVistaPrevia}>
                                Seguir viendo
                            </button>
                        </div>
                    </div>
                </div>
            )}

            {retoRecibido && (
                <div className="mm-challenge-modal-backdrop" role="dialog" aria-modal="true" aria-labelledby="mm-reto-titulo">
                    <div className="mm-challenge-modal">
                        <h3 id="mm-reto-titulo">
                            {retoRecibido.esAutomatico ? '⚠️ Emparejamiento con rival superior' : '⚠️ Rival superior quiere jugar contra ti'}
                        </h3>
                        <p>
                            <strong>{retoRecibido.retadorUsername}</strong> es mejor que tú
                            {retoRecibido.etiquetaNivel ? ` (${retoRecibido.etiquetaNivel})` : ''}.
                        </p>
                        <p className="mm-challenge-question">¿Aun así quieres jugar contra él?</p>
                        <p className="mm-challenge-countdown">
                            ⏳ Tiempo para aceptar: <strong>{formatearTiempoReloj(retoRestanteSeg)}</strong>
                        </p>
                        <div className="mm-challenge-actions">
                            <button
                                type="button"
                                className="mm-challenge-accept"
                                onClick={() => {
                                    socket?.emit('responder_reto_matchmaking', {
                                        challengeId: retoRecibido.challengeId,
                                        acepta: true
                                    });
                                    setRetoRecibido(null);
                                }}
                            >
                                ✅ Sí, jugar igual
                            </button>
                            <button
                                type="button"
                                className="mm-challenge-decline"
                                onClick={() => {
                                    socket?.emit('responder_reto_matchmaking', {
                                        challengeId: retoRecibido.challengeId,
                                        acepta: false
                                    });
                                    setRetoRecibido(null);
                                }}
                            >
                                ❌ No, seguir buscando
                            </button>
                        </div>
                    </div>
                </div>
            )}

            {avisosEnVivo.length > 0 && (
                <section className="live-notifications" aria-label="Avisos nuevos" aria-live="polite">
                    {avisosEnVivo.map((aviso, indice) => (
                        <NotificacionEnVivo
                            key={aviso.id}
                            aviso={aviso}
                            activa={indice === 0}
                            esAnuncio={esAvisoAnuncios(aviso)}
                            onExpire={expirarNotificacion}
                            onOpen={notificacionAbierta}
                            onDismiss={descartarAvisoEnVivo}
                        />
                    ))}
                </section>
            )}
        </div>
    );
}
