import React, { useState, useEffect } from 'react';
import { useAppStore } from '../store/useAppStore';
import { llamarApi } from '../store/llamarApi';
import AdminChatbot from './AdminChatbot';
import AdminSoporte from './AdminSoporte';
import './Admin.css';

const CATEGORIAS_COMISION = [
    { clave: 'ganancia', campoUsuario: 'ganancia_generada', icono: '💰', nombre: 'Ganancia', activa: true },
    { clave: 'sorteos', campoUsuario: 'gen_sorteos', icono: '🎰', nombre: 'Sorteos', activa: true },
    { clave: 'misiones', campoUsuario: 'gen_misiones', icono: '📋', nombre: 'Misiones', activa: false },
    { clave: 'logros', campoUsuario: 'gen_logros', icono: '🏅', nombre: 'Logros', activa: false },
    { clave: 'leaderboard', campoUsuario: 'gen_leaderboard', icono: '🏆', nombre: 'Leaderboard', activa: true },
    { clave: 'devolucion', campoUsuario: 'gen_devolucion', icono: '🔄', nombre: 'Devolución', activa: false },
    { clave: 'referidos', campoUsuario: 'gen_referidos', icono: '👥', nombre: 'Referidos', activa: true }
];

const formatearMonto = (valor) => Number(valor ?? 0).toLocaleString('es-CO', {
    minimumFractionDigits: 0,
    maximumFractionDigits: 2
});

const formatearFechaHoraAdmin = (fechaIso) => {
    if (!fechaIso) return '—';
    const d = new Date(fechaIso);
    if (Number.isNaN(d.getTime())) return '—';
    return d.toLocaleString('es-CO', {
        day: '2-digit',
        month: 'short',
        year: 'numeric',
        hour: '2-digit',
        minute: '2-digit',
        second: '2-digit'
    });
};

const FILTROS_ADMIN_MOVIMIENTOS = [
    { id: 'todos', label: 'Todos' },
    { id: 'pendiente', label: '⏳ Pendientes / En curso' },
    { id: 'positivo', label: '🟢 Ingresos / Comisiones' },
    { id: 'negativo', label: '🔴 Salidas / Premios' },
    { id: 'partida', label: '⚔️ Partidas' },
    { id: 'referido', label: '🤝 Referidos' },
    { id: 'recargas_retiros', label: '💳 Recargas y Retiros' },
    { id: 'ganancia_retiro', label: '💸 Retiros Ganancia' },
    { id: 'ranking_sorteos', label: '🏆 Ranking y Sorteos' }
];

const FILTROS_MODERADOR_MOVIMIENTOS = FILTROS_ADMIN_MOVIMIENTOS.filter(
    f => f.id !== 'ranking_sorteos' && f.id !== 'ganancia_retiro'
);

export default function Admin() {
    const [view, setView] = useState('transactions'); // 'transactions', 'movements', 'stats', 'nequis', 'chatbot', 'soporte' o 'clash-verifications'
    
    // Transactions & Disputes
    const [transactions, setTransactions] = useState([]);
    const [disputes, setDisputes] = useState([]);
    const [resolvedDisputes, setResolvedDisputes] = useState([]);
    const [loadingTx, setLoadingTx] = useState(false);

    // Movimientos unificados de plataforma
    const [adminMovementsData, setAdminMovementsData] = useState({ movimientos: [], resumen: null });
    const [loadingAdminMovements, setLoadingAdminMovements] = useState(false);
    const [filtroAdminMov, setFiltroAdminMov] = useState('todos');
    
    // Stats
    const [stats, setStats] = useState(null);
    const [loadingStats, setLoadingStats] = useState(false);
    // D4: porcentaje de la comisión por categoría, tal como lo define el servidor (ComisionService)
    const [distribucion, setDistribucion] = useState({});
    const [distribucionMeta, setDistribucionMeta] = useState({
        activas: {},
        porcentajeInactivasAdmin: undefined,
        porcentajeGananciaEfectivaAdmin: undefined
    });

    // Retiros de ganancia disponible y correo de distribución admin
    const [retirosGanancia, setRetirosGanancia] = useState([]);
    const [loadingRetirosGanancia, setLoadingRetirosGanancia] = useState(false);
    const [montoRetiroGanancia, setMontoRetiroGanancia] = useState('');
    const [notaRetiroGanancia, setNotaRetiroGanancia] = useState('');
    const [retirandoGanancia, setRetirandoGanancia] = useState(false);
    const [mensajeRetiroGanancia, setMensajeRetiroGanancia] = useState('');
    const [errorRetiroGanancia, setErrorRetiroGanancia] = useState('');
    const [enviandoCorreoDist, setEnviandoCorreoDist] = useState(false);
    const [mensajeCorreoDist, setMensajeCorreoDist] = useState('');
    const [vistaPreviaCorreoDist, setVistaPreviaCorreoDist] = useState('');
    const [simulandoBrebId, setSimulandoBrebId] = useState(null);
    const [mensajeSimulacionBreb, setMensajeSimulacionBreb] = useState('');
    const [procesandoTxId, setProcesandoTxId] = useState(null);

    // Form inputs for disputes
    const [disputeResolutions, setDisputeResolutions] = useState({});
    const [reverseResolutions, setReverseResolutions] = useState({});
    const [reversingMatchId, setReversingMatchId] = useState(null);

    // Verificación manual de tags Clash Royale
    const [verificacionesClash, setVerificacionesClash] = useState([]);
    const [loadingVerificacionesClash, setLoadingVerificacionesClash] = useState(false);

    // Zona de pruebas (copia temporal respaldada por TEST_DATABASE_URL)
    const [testZoneData, setTestZoneData] = useState(null);
    const [loadingTestZone, setLoadingTestZone] = useState(false);
    const [switchingZone, setSwitchingZone] = useState(false);
    const [resettingTestZone, setResettingTestZone] = useState(false);
    const [updatingSubUserId, setUpdatingSubUserId] = useState(null);
    const [filtroUsuariosPrueba, setFiltroUsuariosPrueba] = useState('');

    // Nequis del panel de referidos
    const [nequisModerador, setNequisModerador] = useState([]);
    const [loadingNequis, setLoadingNequis] = useState(false);
    const [nuevoNequiNumero, setNuevoNequiNumero] = useState('');
    const [nuevoNequiTitular, setNuevoNequiTitular] = useState('');
    const [guardandoNequi, setGuardandoNequi] = useState(false);
    const [errorNequi, setErrorNequi] = useState('');
    const [linkRefCopiado, setLinkRefCopiado] = useState(false);

    const currentUser = useAppStore(state => state.user);
    const rolUsuario = (currentUser?.tipo_suscripcion || '').toLowerCase();
    const esAdminReal = rolUsuario === 'admin';
    const esModerador = rolUsuario === 'moderador';
    const puedeEntrarAdmin = esAdminReal || esModerador;
    const movimientoRevision = useAppStore(state => state.movimientoRevision);
    const socket = useAppStore(state => state.socket);
    const recargarZonaActiva = useAppStore(state => state.recargarZonaActiva);
    const zonaActivaAdmin = currentUser?.zona_activa
        || (currentUser?.en_zona_pruebas ? 'prueba' : (currentUser?.zona_admin || 'normal'));
    const enZonaPruebasAdmin = zonaActivaAdmin === 'prueba';

    const cargarMovimientosAdmin = async () => {
        setLoadingAdminMovements(true);
        try {
            const { ok, data } = await llamarApi('/api/admin/movements');
            if (!ok || !data?.success) {
                console.error(data?.error || 'No se pudieron cargar los movimientos');
                return;
            }
            setAdminMovementsData({
                movimientos: Array.isArray(data.movimientos) ? data.movimientos : [],
                resumen: data.resumen || null
            });
        } catch (e) {
            console.error(e);
        } finally {
            setLoadingAdminMovements(false);
        }
    };

    const cargarNequisModerador = async () => {
        setLoadingNequis(true);
        setErrorNequi('');
        try {
            const { ok, data } = await llamarApi('/api/admin/nequis');
            if (!ok || !data?.success) {
                setErrorNequi(data?.error || 'No se pudieron cargar los números Nequi');
                return;
            }
            setNequisModerador(Array.isArray(data.nequis) ? data.nequis : []);
        } catch (e) {
            console.error(e);
            setErrorNequi('Error de conexión al cargar los números Nequi');
        } finally {
            setLoadingNequis(false);
        }
    };

    useEffect(() => {
        if (!puedeEntrarAdmin) return;
        if (esModerador && !['transactions', 'movements', 'stats', 'nequis'].includes(view)) {
            setView('transactions');
            return;
        }
        if (view === 'transactions') {
            cargarTransaccionesAdmin();
            if (esAdminReal) {
                cargarDisputasAdmin();
                cargarDisputasResueltasAdmin();
            }
            cargarMovimientosAdmin();
        } else if (view === 'movements') {
            cargarMovimientosAdmin();
            if (esAdminReal) cargarDistribucionComisiones();
        } else if (view === 'stats') {
            cargarEstadisticasAdmin();
        } else if (view === 'nequis' && esModerador) {
            cargarNequisModerador();
        } else if (view === 'clash-verifications' && esAdminReal) {
            cargarVerificacionesClash();
        } else if (view === 'test-zone' && esAdminReal) {
            cargarZonaPruebasAdmin();
        } else {
            setVerificacionesClash([]);
        }
    }, [view, zonaActivaAdmin, rolUsuario]);

    useEffect(() => {
        if (!puedeEntrarAdmin || movimientoRevision === 0) return;
        cargarMovimientosAdmin();
        if (view === 'transactions') {
            cargarTransaccionesAdmin();
            if (esAdminReal) {
                cargarDisputasAdmin();
                cargarDisputasResueltasAdmin();
            }
        } else if (view === 'stats') {
            cargarEstadisticasAdmin();
        }
    }, [movimientoRevision]);

    useEffect(() => {
        if (!socket || !puedeEntrarAdmin) return undefined;
        const refrescarZona = () => {
            cargarMovimientosAdmin();
            if (view === 'transactions') {
                cargarTransaccionesAdmin();
                if (esAdminReal) {
                    cargarDisputasAdmin();
                    cargarDisputasResueltasAdmin();
                }
            } else if (view === 'stats') {
                cargarEstadisticasAdmin();
            } else if (view === 'nequis' && esModerador) {
                cargarNequisModerador();
            } else if (view === 'test-zone' && esAdminReal) {
                cargarZonaPruebasAdmin();
            }
        };
        socket.on('zona_cambiada', refrescarZona);
        socket.on('zona_pruebas_reiniciada', refrescarZona);
        return () => {
            socket.off('zona_cambiada', refrescarZona);
            socket.off('zona_pruebas_reiniciada', refrescarZona);
        };
    }, [socket, currentUser?.tipo_suscripcion, view]);

    if (!currentUser || !puedeEntrarAdmin) {
        return <div style={{padding: 20, color: 'white', textAlign: 'center'}}>Acceso denegado.</div>;
    }

    // S3: las rutas /api/admin/* exigen la sesión (cookie httpOnly). llamarApi siempre envía la cookie y no lanza;
    // un 401/403 llega como { ok: false, data: { error } } y no se confunde con una lista vacía.
    const cargarTransaccionesAdmin = async () => {
        setLoadingTx(true);
        try {
            const { ok, data } = await llamarApi('/api/admin/transactions');
            if (!ok || !Array.isArray(data)) {
                console.error(data?.error || 'No se pudieron cargar las transacciones');
                setTransactions([]);
                return;
            }
            setTransactions(data);
        } catch (e) {
            console.error(e);
        } finally {
            setLoadingTx(false);
        }
    };

    const cargarDisputasAdmin = async () => {
        try {
            const { ok, data } = await llamarApi('/api/admin/disputes');
            if (!ok || !Array.isArray(data)) {
                console.error(data?.error || 'No se pudieron cargar las disputas');
                setDisputes([]);
                return;
            }
            setDisputes(data);
            
            // Init resolution state
            const initialRes = {};
            data.forEach(d => {
                initialRes[d.id] = { ganador: d.jugador1, culpable: 'nadie' };
            });
            setDisputeResolutions(initialRes);
        } catch (e) {
            console.error(e);
        }
    };

    const cargarDisputasResueltasAdmin = async () => {
        try {
            const { ok, data } = await llamarApi('/api/admin/disputes/resolved');
            if (!ok || !Array.isArray(data)) {
                console.error(data?.error || 'No se pudieron cargar las disputas resueltas');
                setResolvedDisputes([]);
                return;
            }
            setResolvedDisputes(data);
            setReverseResolutions(prev => {
                const next = {};
                data.forEach(d => {
                    const previo = prev[d.id]?.culpable;
                    const porDefecto = d.culpable && d.culpable !== d.nuevoGanador ? d.culpable : 'nadie';
                    next[d.id] = { culpable: previo || porDefecto };
                });
                return next;
            });
        } catch (e) {
            console.error(e);
        }
    };

    const procesarTransaccionAdmin = async (id, act) => {
        if (procesandoTxId !== null) return;
        if (!window.confirm(`¿${act === 'approve' ? 'Aprobar' : 'Rechazar'} esta solicitud?`)) return;
        setProcesandoTxId(id);
        try {
            const { ok, data: d } = await llamarApi('/api/admin/transaction/process', {
                method: 'POST',
                body: JSON.stringify({ transId: id, action: act })
            });
            if (!ok || !d || d.error) return alert('Error: ' + (d?.error || 'No se pudo procesar'));
            
            setTransactions(prev => prev.filter(t => t.id !== id));
            void cargarMovimientosAdmin();
            void cargarEstadisticasAdmin();
        } catch (e) {
            alert('Error de conexión');
        } finally {
            setProcesandoTxId(null);
        }
    };

    const resolverDisputa = async (matchId) => {
        const resolution = disputeResolutions[matchId];
        if (!resolution) return;

        if (!window.confirm(`SENTENCIA:\n\n🏆 Gana: ${resolution.ganador}\n💀 Culpable: ${resolution.culpable}\n\n¿Confirmar?`)) return;

        try {
            const { ok, data: d } = await llamarApi('/api/admin/resolve-dispute', {
                method: 'POST', 
                body: JSON.stringify({
                    matchId,
                    ganadorNombre: resolution.ganador,
                    culpableNombre: resolution.culpable
                })
            });
            if (!ok || !d || d.error) return alert('Error: ' + (d?.error || 'No se pudo aplicar la sentencia'));
            alert("Sentencia aplicada.");
            cargarDisputasAdmin();
            cargarDisputasResueltasAdmin();
            void cargarMovimientosAdmin();
        } catch (e) {
            console.error(e);
            alert("Error");
        }
    };

    const invertirDisputaAdmin = async (disputa) => {
        if (!disputa?.id || reversingMatchId === disputa.id) return;
        const culpable = reverseResolutions[disputa.id]?.culpable || 'nadie';
        const textoConfirm = `INVERTIR DISPUTA #${disputa.id}:\n\n`
            + `➖ Se descuenta el premio ($${formatearMonto(disputa.premio)}) a: ${disputa.ganador}\n`
            + `🏆 Se entrega el premio a: ${disputa.nuevoGanador}\n`
            + `💀 Culpable (falta): ${culpable}\n\n`
            + `Las comisiones ya calculadas, pozos y referidos NO se modificarán.\n\n¿Confirmar?`;
        if (!window.confirm(textoConfirm)) return;

        setReversingMatchId(disputa.id);
        try {
            const { ok, data: d } = await llamarApi('/api/admin/reverse-dispute', {
                method: 'POST',
                body: JSON.stringify({
                    matchId: disputa.id,
                    nuevoGanadorNombre: disputa.nuevoGanador,
                    culpableNombre: culpable
                })
            });
            if (!ok || !d || d.error) {
                return alert('Error: ' + (d?.error || 'No se pudo invertir el resultado de la disputa'));
            }
            alert(`Resultado invertido: ahora ganó ${d.nuevoGanador}.`);
            await Promise.all([
                cargarDisputasResueltasAdmin(),
                cargarDisputasAdmin(),
                cargarMovimientosAdmin()
            ]);
        } catch (e) {
            console.error(e);
            alert('Error de conexión al invertir la disputa');
        } finally {
            setReversingMatchId(null);
        }
    };

    const handleReverseDisputeChange = (matchId, value) => {
        setReverseResolutions(prev => ({
            ...prev,
            [matchId]: { ...prev[matchId], culpable: value }
        }));
    };

    const handleDisputeChange = (matchId, field, value) => {
        setDisputeResolutions(prev => ({
            ...prev,
            [matchId]: { ...prev[matchId], [field]: value }
        }));
    };

    const cargarDistribucionComisiones = async () => {
        const { ok, data } = await llamarApi('/api/comisiones/distribucion');
        if (ok && data?.success) {
            setDistribucion(data.distribucion || {});
            setDistribucionMeta({
                activas: data.activas || {},
                porcentajeInactivasAdmin: data.porcentajeInactivasAdmin,
                porcentajeGananciaEfectivaAdmin: data.porcentajeGananciaEfectivaAdmin
            });
        }
    };

    const cargarRetirosGananciaAdmin = async () => {
        if (!esAdminReal) return;
        setLoadingRetirosGanancia(true);
        try {
            const { ok, data } = await llamarApi('/api/admin/profit/withdrawals');
            if (ok && data?.success) {
                setRetirosGanancia(Array.isArray(data.retiros) ? data.retiros : []);
            }
        } catch (e) {
            console.error(e);
        } finally {
            setLoadingRetirosGanancia(false);
        }
    };

    const cargarEstadisticasAdmin = async () => {
        setLoadingStats(true);
        try {
            const { ok, data } = await llamarApi('/api/admin/stats');
            if (!ok || !data || data.error) {
                console.error(data?.error || 'No se pudieron cargar las estadísticas');
                return;
            }
            setStats(data);
            if (esAdminReal) {
                cargarDistribucionComisiones();
                void cargarRetirosGananciaAdmin();
            }
        } catch (e) {
            console.error(e);
        } finally {
            setLoadingStats(false);
        }
    };

    const retirarGananciaAdminHandler = async (retirarTodo) => {
        if (!esAdminReal || retirandoGanancia) return;
        setMensajeRetiroGanancia('');
        setErrorRetiroGanancia('');

        const disponibleActual = Number(stats?.gananciaDisponibleAdmin ?? 0);
        const montoSolicitado = Number(montoRetiroGanancia);
        if (retirarTodo) {
            if (disponibleActual <= 0) {
                setErrorRetiroGanancia('No tienes ganancias disponibles para retirar en este momento.');
                return;
            }
        } else if (!Number.isFinite(montoSolicitado) || montoSolicitado <= 0) {
            setErrorRetiroGanancia('Ingresa un monto válido mayor a cero para descontar.');
            return;
        }

        const textoConfirm = retirarTodo
            ? `¿Registrar el retiro de TODA la ganancia disponible ($${formatearMonto(disponibleActual)})?\n\nLos totales históricos acumulados NO se alterarán.`
            : `¿Registrar un retiro de ganancia de $${formatearMonto(montoSolicitado)}?\n\nSe descontará únicamente del saldo disponible actual (el histórico se conserva intacto).`;
        if (!window.confirm(textoConfirm)) return;

        setRetirandoGanancia(true);
        try {
            const referenciaIdempotencia = `adm-wd-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
            const { ok, data } = await llamarApi('/api/admin/profit/withdraw', {
                method: 'POST',
                body: JSON.stringify({
                    monto: retirarTodo ? null : montoSolicitado,
                    retirarTodo,
                    nota: notaRetiroGanancia.trim(),
                    referenciaIdempotencia
                })
            });
            if (!ok || !data?.success) {
                setErrorRetiroGanancia(data?.error || 'No se pudo registrar el retiro de ganancias.');
                return;
            }
            setMensajeRetiroGanancia(data.message || 'Retiro de ganancias registrado.');
            setMontoRetiroGanancia('');
            setNotaRetiroGanancia('');
            await Promise.all([
                cargarEstadisticasAdmin(),
                cargarRetirosGananciaAdmin(),
                cargarMovimientosAdmin()
            ]);
        } catch (e) {
            console.error(e);
            setErrorRetiroGanancia('Error de conexión al descontar ganancias.');
        } finally {
            setRetirandoGanancia(false);
        }
    };

    const enviarDistribucionCorreoHandler = async () => {
        if (!esAdminReal || enviandoCorreoDist) return;
        setEnviandoCorreoDist(true);
        setMensajeCorreoDist('');
        setVistaPreviaCorreoDist('');
        try {
            const { ok, data } = await llamarApi('/api/admin/distributions/send-email', {
                method: 'POST',
                body: JSON.stringify({})
            });
            setMensajeCorreoDist(ok && data?.success
                ? (data.message || 'Distribución actual enviada al correo.')
                : (data?.error || 'No se pudo enviar el correo de distribución.'));
            if (ok && data?.simuladoEnPruebas) {
                setVistaPreviaCorreoDist(data.previsualizacion || '');
            }
        } catch (e) {
            console.error(e);
            setMensajeCorreoDist('Error de conexión al enviar correo de distribución.');
        } finally {
            setEnviandoCorreoDist(false);
        }
    };

    const simularCorreoBrebEnPruebas = async (transaccionId) => {
        if (!esAdminReal || !enZonaPruebasAdmin || simulandoBrebId !== null) return;
        if (!window.confirm(
            'Simular el correo de confirmación Bre-B para esta recarga de prueba?\n\n'
            + 'Se aplicará únicamente al saldo de la Zona de Pruebas. No se consultará IMAP ni se moverá dinero real.'
        )) return;

        setSimulandoBrebId(transaccionId);
        setMensajeSimulacionBreb('');
        try {
            const { ok, data } = await llamarApi('/api/admin/test-zone/breb/simulate', {
                method: 'POST',
                body: JSON.stringify({ transaccionId })
            });
            if (!ok || !data?.success) {
                setMensajeSimulacionBreb(data?.error || 'No se pudo simular el correo Bre-B.');
                return;
            }
            setMensajeSimulacionBreb(data.message || 'Simulación Bre-B completada.');
            await Promise.all([cargarMovimientosAdmin(), cargarEstadisticasAdmin()]);
        } catch (e) {
            console.error(e);
            setMensajeSimulacionBreb('Error de conexión al simular el correo Bre-B.');
        } finally {
            setSimulandoBrebId(null);
        }
    };

    const handleAgregarNequi = async (e) => {
        e.preventDefault();
        if (guardandoNequi) return;
        setErrorNequi('');
        setGuardandoNequi(true);
        try {
            const { ok, data } = await llamarApi('/api/admin/nequis', {
                method: 'POST',
                body: JSON.stringify({
                    numero: nuevoNequiNumero,
                    titular: nuevoNequiTitular
                })
            });
            if (!ok || !data?.success) {
                setErrorNequi(data?.error || 'No se pudo guardar el número Nequi');
                return;
            }
            setNequisModerador(Array.isArray(data.nequis) ? data.nequis : []);
            setNuevoNequiNumero('');
            setNuevoNequiTitular('');
        } catch (err) {
            console.error(err);
            setErrorNequi('Error de conexión al guardar el número Nequi');
        } finally {
            setGuardandoNequi(false);
        }
    };

    const handleEliminarNequi = async (nequiId) => {
        if (!window.confirm('¿Eliminar este número Nequi de tu lista?')) return;
        setErrorNequi('');
        try {
            const { ok, data } = await llamarApi(`/api/admin/nequis/${nequiId}`, {
                method: 'DELETE'
            });
            if (!ok || !data?.success) {
                setErrorNequi(data?.error || 'No se pudo eliminar el número Nequi');
                return;
            }
            setNequisModerador(Array.isArray(data.nequis) ? data.nequis : []);
        } catch (err) {
            console.error(err);
            setErrorNequi('Error de conexión al eliminar el número Nequi');
        }
    };

    const copiarLinkReferido = async (codigo) => {
        if (!codigo) return;
        const url = `${window.location.origin}/auth?ref=${codigo}`;
        try {
            if (navigator.clipboard?.writeText) {
                await navigator.clipboard.writeText(url);
                setLinkRefCopiado(true);
                setTimeout(() => setLinkRefCopiado(false), 2200);
            }
        } catch {
            alert(`Copia tu enlace de referido:\n${url}`);
        }
    };

    const cargarVerificacionesClash = async () => {
        setLoadingVerificacionesClash(true);
        try {
            const { ok, data } = await llamarApi('/api/admin/clash-verifications');
            if (!ok || !Array.isArray(data)) {
                console.error(data?.error || 'No se pudieron cargar las verificaciones');
                setVerificacionesClash([]);
                return;
            }
            setVerificacionesClash(data);
        } catch (e) {
            console.error(e);
        } finally {
            setLoadingVerificacionesClash(false);
        }
    };

    // Comando listo para pegar en el bot de Discord de Clash Royale (una sola línea):
    // /cr verify player_tag: #20UQVGY8 api_token: wdn9a9w8
    const comandoVerificacionDiscord = (verificacion) => {
        const tag = String(verificacion?.player_tag || '').trim();
        const tagConHash = tag && !tag.startsWith('#') ? `#${tag}` : tag;
        return `/cr verify player_tag: ${tagConHash} api_token: ${String(verificacion?.token || '').trim()}`;
    };

    const copiarTokenVerificacion = async (verificacion) => {
        const comando = comandoVerificacionDiscord(verificacion);
        try {
            await navigator.clipboard.writeText(comando);
            alert('Comando copiado. Pégalo en el bot de Discord y envíalo.');
        } catch (e) {
            window.prompt('Copia el comando y pégalo en el bot de Discord:', comando);
        }
    };

    const marcarTagVerificado = async (verificacion) => {
        if (!window.confirm(`¿Ya comprobaste ${verificacion.player_tag} con el bot de Discord y quieres habilitar sus retiros?`)) return;
        try {
            const { ok, data } = await llamarApi('/api/admin/clash-verifications/confirm', {
                method: 'POST',
                body: JSON.stringify({ userId: verificacion.id })
            });
            if (!ok || data?.error) return alert('Error: ' + (data?.error || 'No se pudo confirmar la cuenta'));
            setVerificacionesClash(prev => prev.filter(item => item.id !== verificacion.id));
            alert('Cuenta verificada. El token fue eliminado.');
        } catch (e) {
            alert('Error de conexión');
        }
    };

    const cargarZonaPruebasAdmin = async () => {
        setLoadingTestZone(true);
        try {
            const { ok, data } = await llamarApi('/api/admin/test-zone');
            if (!ok || !data || data.error) {
                console.error(data?.error || 'No se pudo cargar la zona de pruebas');
                return;
            }
            setTestZoneData(data);
        } catch (e) {
            console.error(e);
        } finally {
            setLoadingTestZone(false);
        }
    };

    const cambiarZonaAdmin = async (nuevaZona) => {
        if (switchingZone || nuevaZona === zonaActivaAdmin) return;
        setSwitchingZone(true);
        try {
            const { ok, data } = await llamarApi('/api/admin/test-zone/switch', {
                method: 'POST',
                body: JSON.stringify({ zona: nuevaZona })
            });
            if (!ok || !data?.success) {
                alert('Error: ' + (data?.error || 'No se pudo cambiar de zona'));
                return;
            }
            await recargarZonaActiva();
            if (view === 'test-zone') {
                await cargarZonaPruebasAdmin();
            }
        } catch (e) {
            console.error(e);
            alert('Error de conexión al cambiar de zona');
        } finally {
            setSwitchingZone(false);
        }
    };

    const cambiarSuscripcionUsuario = async (usuario, nuevaSuscripcion) => {
        if (!usuario?.id || updatingSubUserId) return;
        const etiquetaDestino = nuevaSuscripcion === 'prueba' ? 'prueba (Copia Temporal)' : 'free (Zona Normal)';
        if (!window.confirm(`¿Cambiar la suscripción de ${usuario.username} a '${etiquetaDestino}'?`)) return;
        setUpdatingSubUserId(usuario.id);
        try {
            const { ok, data } = await llamarApi('/api/admin/users/subscription', {
                method: 'POST',
                body: JSON.stringify({
                    userId: usuario.id,
                    tipoSuscripcion: nuevaSuscripcion
                })
            });
            if (!ok || !data?.success) {
                alert('Error: ' + (data?.error || 'No se pudo actualizar la suscripción'));
                return;
            }
            const tipoRes = data.tipoSuscripcion
                || (usuario.tipo_suscripcion === 'moderador' ? 'moderador' : nuevaSuscripcion);
            const zonaRes = data.zonaAsignada || (nuevaSuscripcion === 'prueba' ? 'prueba' : 'normal');
            setTestZoneData(prev => prev ? {
                ...prev,
                usuarios: Array.isArray(prev.usuarios)
                    ? prev.usuarios.map(u => Number(u.id) === Number(usuario.id)
                        ? { ...u, tipo_suscripcion: tipoRes, zona_admin: zonaRes }
                        : u)
                    : []
            } : prev);
            setStats(prev => prev ? {
                ...prev,
                listaUsuarios: Array.isArray(prev.listaUsuarios)
                    ? prev.listaUsuarios.map(u => Number(u.id) === Number(usuario.id)
                        ? { ...u, tipo_suscripcion: tipoRes, zona_admin: zonaRes }
                        : u)
                    : []
            } : prev);
            if (view === 'test-zone') {
                await cargarZonaPruebasAdmin();
            }
        } catch (e) {
            console.error(e);
            alert('Error de conexión');
        } finally {
            setUpdatingSubUserId(null);
        }
    };

    const reiniciarDatosZonaPruebas = async () => {
        if (resettingTestZone) return;
        if (!window.confirm(
            '⚠️ ¿Borrar TODOS los datos de la Copia Temporal de Pruebas?\n\n'
            + '• Se vaciarán partidas, chat, recargas/retiros, sorteos, notificaciones y soporte de la base de pruebas.\n'
            + '• Los saldos y estadísticas de prueba volverán a $0.\n'
            + '• La base de datos principal (Zona Normal) NO se tocará.'
        )) return;
        setResettingTestZone(true);
        try {
            const { ok, data } = await llamarApi('/api/admin/test-zone/reset', {
                method: 'POST'
            });
            if (!ok || !data?.success) {
                alert('Error: ' + (data?.error || 'No se pudo reiniciar la zona de pruebas'));
                return;
            }
            if (data.resumen) {
                setTestZoneData(prev => prev ? { ...prev, resumen: data.resumen } : prev);
            }
            await recargarZonaActiva();
            await cargarZonaPruebasAdmin();
            if (enZonaPruebasAdmin && view === 'stats') {
                await cargarEstadisticasAdmin();
            }
            alert(data.mensaje || 'Datos de la zona de pruebas eliminados.');
        } catch (e) {
            console.error(e);
            alert('Error de conexión');
        } finally {
            setResettingTestZone(false);
        }
    };

    const usuariosFiltradosPrueba = (testZoneData?.usuarios || []).filter(u => {
        const q = filtroUsuariosPrueba.trim().toLowerCase();
        if (!q) return true;
        return (u.username || '').toLowerCase().includes(q)
            || (u.email || '').toLowerCase().includes(q)
            || (u.tipo_suscripcion || '').toLowerCase().includes(q)
            || (u.zona_admin || '').toLowerCase().includes(q)
            || (u.codigo_referido || '').toLowerCase().includes(q)
            || (u.referido_por_username || '').toLowerCase().includes(q);
    });

    const esCategoriaActiva = (clave) => {
        if (distribucionMeta.activas && Object.prototype.hasOwnProperty.call(distribucionMeta.activas, clave)) {
            return Boolean(distribucionMeta.activas[clave]);
        }
        const meta = CATEGORIAS_COMISION.find(c => c.clave === clave);
        return meta ? meta.activa !== false : true;
    };
    const porcentajeBaseGanancia = distribucion.ganancia ?? 25;
    const porcentajeInactivasAdmin = distribucionMeta.porcentajeInactivasAdmin ?? 30;
    const porcentajeEfectivoGanancia = distribucionMeta.porcentajeGananciaEfectivaAdmin
        ?? (Number(porcentajeBaseGanancia) + Number(porcentajeInactivasAdmin));

    const adminMovimientos = Array.isArray(adminMovementsData?.movimientos) ? adminMovementsData.movimientos : [];
    const resumenAdminMov = adminMovementsData?.resumen || {
        pendientesAccionCount: 0,
        partidasEnCursoCount: 0,
        comisionesPartidasTotal: 0,
        gananciaNetaAdminPartidas: 0,
        referidosSinReferidorTotal: 0,
        recargasAprobadasTotal: 0,
        retirosEnviadosTotal: 0,
        gananciaRetiradaTotal: 0
    };
    const badgeMovimientosAdmin = Number(resumenAdminMov.pendientesAccionCount || 0)
        + Number(resumenAdminMov.partidasEnCursoCount || 0);

    const adminMovsFiltrados = adminMovimientos.filter(m => {
        if (filtroAdminMov === 'todos') return true;
        if (filtroAdminMov === 'pendiente' || filtroAdminMov === 'positivo' || filtroAdminMov === 'negativo') {
            return m.estadoVisual === filtroAdminMov;
        }
        if (filtroAdminMov === 'recargas_retiros') {
            return m.categoriaMovimiento === 'recarga' || m.categoriaMovimiento === 'retiro';
        }
        if (filtroAdminMov === 'ranking_sorteos') {
            return m.categoriaMovimiento === 'ranking' || m.categoriaMovimiento === 'sorteos';
        }
        return m.categoriaMovimiento === filtroAdminMov;
    });

    const linkReferidoPanel = stats?.codigoReferido && typeof window !== 'undefined'
        ? `${window.location.origin}/auth?ref=${stats.codigoReferido}`
        : '';

    return (
        <div className="admin-container">
            <header className="admin-header">
                <h2>👑 Panel Admin</h2>
                <div className="admin-tabs">
                    <button className={`admin-tab ${view === 'transactions' ? 'active' : ''}`} onClick={() => setView('transactions')}>
                        {esModerador ? '💸 Pagos' : '💸 Pagos / Disputas'}
                    </button>
                    <button className={`admin-tab ${view === 'movements' ? 'active' : ''}`} onClick={() => setView('movements')}>
                        📋 Movimientos{badgeMovimientosAdmin > 0 ? ` (${badgeMovimientosAdmin})` : ''}
                    </button>
                    <button className={`admin-tab ${view === 'stats' ? 'active' : ''}`} onClick={() => setView('stats')}>📊 Finanzas</button>
                    {esModerador ? (
                        <button className={`admin-tab ${view === 'nequis' ? 'active' : ''}`} onClick={() => setView('nequis')}>📱 Nequi</button>
                    ) : (
                        <>
                            <button className={`admin-tab ${view === 'test-zone' ? 'active' : ''}`} onClick={() => setView('test-zone')}>🧪 Zona de Pruebas</button>
                            <button className={`admin-tab ${view === 'chatbot' ? 'active' : ''}`} onClick={() => setView('chatbot')}>🤖 Chatbot</button>
                            <button className={`admin-tab ${view === 'soporte' ? 'active' : ''}`} onClick={() => setView('soporte')}>🎫 Soporte</button>
                            <button className={`admin-tab ${view === 'clash-verifications' ? 'active' : ''}`} onClick={() => setView('clash-verifications')}>⚔️ Verificar Clash</button>
                        </>
                    )}
                </div>
            </header>

            {esAdminReal && (
                <section className={`admin-zone-bar ${enZonaPruebasAdmin ? 'is-test' : 'is-normal'}`} aria-label="Selector de zona del administrador">
                    <div className="admin-zone-info">
                        <span className="admin-zone-pill">
                            {enZonaPruebasAdmin ? '🧪 Operando en: ZONA DE PRUEBAS (Copia Temporal)' : '🟢 Operando en: ZONA NORMAL (Producción)'}
                        </span>
                        <small className="admin-zone-desc">
                            {enZonaPruebasAdmin
                                ? 'Todo lo que hagas o apruebes ahora usa la base de datos de pruebas JUnit (TEST_DATABASE_URL) y sus salas/chats aislados.'
                                : 'Estás viendo y operando sobre la base de datos principal de producción.'}
                        </small>
                    </div>
                    <div className="admin-zone-actions">
                        <button
                            type="button"
                            className={`zone-switch-btn ${!enZonaPruebasAdmin ? 'active-normal' : ''}`}
                            disabled={switchingZone || !enZonaPruebasAdmin}
                            onClick={() => cambiarZonaAdmin('normal')}
                        >
                            🟢 Zona Normal
                        </button>
                        <button
                            type="button"
                            className={`zone-switch-btn ${enZonaPruebasAdmin ? 'active-test' : ''}`}
                            disabled={switchingZone || enZonaPruebasAdmin}
                            onClick={() => cambiarZonaAdmin('prueba')}
                        >
                            🧪 Zona de Pruebas
                        </button>
                    </div>
                </section>
            )}

            {view === 'movements' && (
                <div className="admin-view">
                    <div className="admin-section">
                        <div className="section-header">
                            <h3>{esModerador ? '📋 Movimientos de tus usuarios y billetera' : '📋 Todos los movimientos de la plataforma'}</h3>
                            <button className="refresh-btn" onClick={cargarMovimientosAdmin} disabled={loadingAdminMovements}>
                                {loadingAdminMovements ? 'Actualizando…' : '🔄 Actualizar'}
                            </button>
                        </div>

                        {esModerador ? (
                            <div className="admin-mov-resumen-grid">
                                <div className="admin-mov-stat">
                                    <span>Pendientes por aprobar</span>
                                    <strong className="is-pendiente">{resumenAdminMov.pendientesAccionCount || 0}</strong>
                                </div>
                                <div className="admin-mov-stat">
                                    <span>Partidas en curso</span>
                                    <strong className="is-pendiente">{resumenAdminMov.partidasEnCursoCount || 0}</strong>
                                </div>
                                <div className="admin-mov-stat">
                                    <span>Comisión partidas (Billetera)</span>
                                    <strong className="is-positivo">${formatearMonto(resumenAdminMov.gananciaComisionesModerador)}</strong>
                                </div>
                                <div className="admin-mov-stat">
                                    <span>Comisión referidos (Billetera)</span>
                                    <strong className="is-positivo">${formatearMonto(resumenAdminMov.gananciaReferidosModerador)}</strong>
                                </div>
                                <div className="admin-mov-stat">
                                    <span>Total en billetera</span>
                                    <strong className="is-positivo">${formatearMonto(resumenAdminMov.gananciaTotalModerador)}</strong>
                                </div>
                                <div className="admin-mov-stat">
                                    <span>Recargas aprobadas</span>
                                    <strong className="is-positivo">${formatearMonto(resumenAdminMov.recargasAprobadasTotal)}</strong>
                                </div>
                                <div className="admin-mov-stat">
                                    <span>Retiros enviados</span>
                                    <strong className="is-negativo">${formatearMonto(resumenAdminMov.retirosEnviadosTotal)}</strong>
                                </div>
                            </div>
                        ) : (
                            <div className="admin-mov-resumen-grid">
                                <div className="admin-mov-stat">
                                    <span>Pendientes por aprobar</span>
                                    <strong className="is-pendiente">{resumenAdminMov.pendientesAccionCount || 0}</strong>
                                </div>
                                <div className="admin-mov-stat">
                                    <span>Partidas en curso / disputa</span>
                                    <strong className="is-pendiente">{resumenAdminMov.partidasEnCursoCount || 0}</strong>
                                </div>
                                <div className="admin-mov-stat">
                                    <span>Utilidad admin partidas{distribucion.ganancia !== undefined ? ` (${porcentajeEfectivoGanancia}%)` : ''}</span>
                                    <strong className="is-positivo">${formatearMonto(resumenAdminMov.gananciaNetaAdminPartidas)}</strong>
                                </div>
                                <div className="admin-mov-stat">
                                    <span>Referidos sin invitador (admin)</span>
                                    <strong className="is-positivo">${formatearMonto(resumenAdminMov.referidosSinReferidorTotal)}</strong>
                                </div>
                                <div className="admin-mov-stat">
                                    <span>Recargas aprobadas</span>
                                    <strong className="is-positivo">${formatearMonto(resumenAdminMov.recargasAprobadasTotal)}</strong>
                                </div>
                                <div className="admin-mov-stat">
                                    <span>Retiros enviados</span>
                                    <strong className="is-negativo">${formatearMonto(resumenAdminMov.retirosEnviadosTotal)}</strong>
                                </div>
                                <div className="admin-mov-stat">
                                    <span>Ganancias retiradas</span>
                                    <strong className="is-negativo">${formatearMonto(resumenAdminMov.gananciaRetiradaTotal)}</strong>
                                </div>
                            </div>
                        )}

                        <div className="admin-mov-filtros" role="tablist" aria-label="Filtrar movimientos admin">
                            {(esModerador ? FILTROS_MODERADOR_MOVIMIENTOS : FILTROS_ADMIN_MOVIMIENTOS).map(f => (
                                <button
                                    key={f.id}
                                    type="button"
                                    className={`admin-mov-filtro-btn ${filtroAdminMov === f.id ? 'active' : ''}`}
                                    onClick={() => setFiltroAdminMov(f.id)}
                                >
                                    {f.label}
                                </button>
                            ))}
                        </div>

                        {esAdminReal && enZonaPruebasAdmin && (
                            <div className="admin-test-finance-note">
                                <strong>🧪 Pruebas financieras aisladas</strong>
                                <span>Simula el correo Bre-B en una recarga pendiente. Los retiros se registran en la base de pruebas y las distribuciones se previsualizan sin enviar correos.</span>
                                {mensajeSimulacionBreb && <p className="admin-profit-feedback is-info">{mensajeSimulacionBreb}</p>}
                            </div>
                        )}

                        <div className="admin-movimientos-list">
                            {loadingAdminMovements && adminMovimientos.length === 0 ? (
                                <p>Cargando movimientos…</p>
                            ) : adminMovsFiltrados.length === 0 ? (
                                <p className="empty">No hay movimientos registrados para este filtro.</p>
                            ) : adminMovsFiltrados.map(m => {
                                const estadoVisual = m.estadoVisual || 'pendiente';
                                const signo = m.signo || '';
                                return (
                                    <article key={m.id} className={`admin-mov-card is-${estadoVisual}`}>
                                        <div className="admin-mov-top">
                                            <div className="admin-mov-title-wrap">
                                                <span className="admin-mov-title">{m.titulo}</span>
                                                <span className={`admin-mov-badge is-${estadoVisual}`}>
                                                    {m.estadoTexto || 'Pendiente'}
                                                </span>
                                            </div>
                                            <span className={`admin-mov-monto is-${estadoVisual}`}>
                                                {signo}${formatearMonto(m.monto)}
                                            </span>
                                        </div>
                                        <div className="admin-mov-meta">
                                            <span className="admin-mov-origen">📌 Origen: {m.origen || 'Plataforma'}</span>
                                            <span className="admin-mov-fecha">🕒 {formatearFechaHoraAdmin(m.fecha)}</span>
                                        </div>
                                        {m.detalle && <p className="admin-mov-detalle">{m.detalle}</p>}
                                        {m.puedeProcesar && m.transaccionId > 0 && (
                                            <div className="admin-mov-actions">
                                                {esAdminReal && enZonaPruebasAdmin
                                                    && m.categoriaMovimiento === 'recarga'
                                                    && m.metodo === 'breb_nequi'
                                                    && estadoVisual === 'pendiente' && (
                                                        <button
                                                            type="button"
                                                            className="btn-approve btn-simulate-breb"
                                                            disabled={simulandoBrebId !== null}
                                                            onClick={() => simularCorreoBrebEnPruebas(m.transaccionId)}
                                                        >
                                                            {simulandoBrebId === m.transaccionId ? 'Simulando…' : '🧪 Simular correo Bre-B'}
                                                        </button>
                                                    )}
                                                <button
                                                    type="button"
                                                    className="btn-approve"
                                                    disabled={procesandoTxId !== null}
                                                    onClick={() => procesarTransaccionAdmin(m.transaccionId, 'approve')}
                                                >
                                                    {procesandoTxId === m.transaccionId ? 'Procesando…' : '✅ Aprobar'}
                                                </button>
                                                <button
                                                    type="button"
                                                    className="btn-reject"
                                                    disabled={procesandoTxId !== null}
                                                    onClick={() => procesarTransaccionAdmin(m.transaccionId, 'reject')}
                                                >
                                                    ❌ Rechazar
                                                </button>
                                            </div>
                                        )}
                                    </article>
                                );
                            })}
                        </div>
                    </div>
                </div>
            )}

            {view === 'transactions' && (
                <div className="admin-view">
                    <div className="admin-section">
                        <div className="section-header">
                            <h3>👑 Transacciones (Recargas / Retiros)</h3>
                            <button className="refresh-btn" onClick={cargarTransaccionesAdmin}>🔄 Actualizar</button>
                        </div>
                        <div className="admin-list">
                            {loadingTx ? <p>Cargando...</p> : transactions.length === 0 ? <p className="empty">Nada pendiente.</p> : (
                                transactions.map(t => {
                                    const esRetiro = t.tipo === 'retiro';
                                    const color = esRetiro ? '#ed4245' : '#43b581';
                                    return (
                                        <div key={t.id} className="trans-item">
                                            <div className="trans-info">
                                                <strong style={{color}}>{esRetiro ? '💸 RETIRO' : '💰 RECARGA'}</strong><br/>
                                                Usuario: <strong>{t.usuario_nombre}</strong><br/>
                                                Monto: <span style={{color, fontSize:'1.1em'}}>${t.monto}</span><br/>
                                                <span style={{fontSize:'0.8em', color:'#bbb'}}>{t.referencia}</span>
                                            </div>
                                            <div className="trans-actions">
                                                <button className="btn-approve" disabled={procesandoTxId !== null} onClick={() => procesarTransaccionAdmin(t.id, 'approve')}>
                                                    {procesandoTxId === t.id ? '⏳' : '✅'}
                                                </button>
                                                <button className="btn-reject" disabled={procesandoTxId !== null} onClick={() => procesarTransaccionAdmin(t.id, 'reject')}>❌</button>
                                            </div>
                                        </div>
                                    );
                                })
                            )}
                        </div>
                    </div>

                    {esAdminReal && (
                        <div className="admin-section" style={{marginTop: 30}}>
                            <div className="section-header">
                                <h3>🚨 Disputas Activas</h3>
                                <button className="refresh-btn" onClick={cargarDisputasAdmin}>🔄 Actualizar</button>
                            </div>
                            <div className="admin-list">
                                {disputes.length === 0 ? <p className="empty">Sin disputas.</p> : (
                                    disputes.map(m => (
                                        <div key={m.id} className="dispute-item">
                                            <div className="dispute-info">
                                                <strong>Partida #{m.id}</strong>: <span style={{color:'#4ecca3'}}>{m.jugador1}</span> vs <span style={{color:'#ed4245'}}>{m.jugador2}</span><br/>
                                                Monto: ${m.monto}
                                            </div>
                                            <div className="dispute-controls">
                                                <div className="dispute-field">
                                                    <label>GANADOR (Recibe $):</label>
                                                    <select value={disputeResolutions[m.id]?.ganador || m.jugador1} onChange={e => handleDisputeChange(m.id, 'ganador', e.target.value)}>
                                                        <option value={m.jugador1}>{m.jugador1}</option>
                                                        <option value={m.jugador2}>{m.jugador2}</option>
                                                    </select>
                                                </div>
                                                <div className="dispute-field">
                                                    <label>CULPABLE (Falta):</label>
                                                    <select value={disputeResolutions[m.id]?.culpable || 'nadie'} onChange={e => handleDisputeChange(m.id, 'culpable', e.target.value)} style={{borderColor: '#ed4245'}}>
                                                        <option value="nadie">-- Nadie --</option>
                                                        <option value={m.jugador1}>{m.jugador1}</option>
                                                        <option value={m.jugador2}>{m.jugador2}</option>
                                                    </select>
                                                </div>
                                            </div>
                                             <button className="btn-resolve" onClick={() => resolverDisputa(m.id)}>⚖️ DICTAR SENTENCIA</button>
                                         </div>
                                     ))
                                 )}
                             </div>
                         </div>
                     )}

                    {esAdminReal && (
                        <div className="admin-section" style={{marginTop: 30}}>
                            <div className="section-header">
                                <h3>🔄 Disputas Resueltas (Invertir Resultado)</h3>
                                <button className="refresh-btn" onClick={cargarDisputasResueltasAdmin}>🔄 Actualizar</button>
                            </div>
                            <div className="admin-list">
                                {resolvedDisputes.length === 0 ? <p className="empty">No hay disputas resueltas recientes.</p> : (
                                    resolvedDisputes.map(m => (
                                        <div key={m.id} className="dispute-item">
                                            <div className="dispute-info">
                                                <strong>Partida #{m.id}</strong>: <span style={{color:'#4ecca3'}}>{m.jugador1}</span> vs <span style={{color:'#ed4245'}}>{m.jugador2}</span>
                                                {m.veces_invertida > 0 && (
                                                    <span className="dispute-reverse-badge">Invertida {m.veces_invertida}x</span>
                                                )}
                                                <br/>
                                                Entrada: ${formatearMonto(m.monto)} · Premio: <strong style={{color:'#43b581'}}>${formatearMonto(m.premio)}</strong>
                                            </div>
                                            <div className="dispute-reverse-meta">
                                                <span>🏆 Ganador actual: <strong>{m.ganador}</strong></span>
                                                <span>➡️ Nuevo ganador si inviertes: <strong style={{color:'#4ecca3'}}>{m.nuevoGanador}</strong></span>
                                                {m.culpable && m.culpable !== 'nadie' && (
                                                    <span>💀 Culpable actual: <strong style={{color:'#ed4245'}}>{m.culpable}</strong></span>
                                                )}
                                            </div>
                                            <div className="dispute-controls">
                                                <div className="dispute-field">
                                                    <label>CULPABLE (Falta):</label>
                                                    <select
                                                        value={reverseResolutions[m.id]?.culpable || 'nadie'}
                                                        onChange={e => handleReverseDisputeChange(m.id, e.target.value)}
                                                        style={{borderColor: '#ed4245'}}
                                                    >
                                                        <option value="nadie">-- Nadie --</option>
                                                        <option value={m.jugador1}>{m.jugador1}</option>
                                                        <option value={m.jugador2}>{m.jugador2}</option>
                                                    </select>
                                                </div>
                                            </div>
                                            {m.puedeInvertir === false && (
                                                <p className="dispute-reverse-warning">
                                                    ⚠️ @{m.ganador} solo tiene ${formatearMonto(m.saldoGanadorActual)} disponibles (se requieren ${formatearMonto(m.premio)} para invertir).
                                                </p>
                                            )}
                                            <button
                                                className="btn-resolve btn-reverse-dispute"
                                                disabled={!m.puedeInvertir || reversingMatchId === m.id}
                                                onClick={() => invertirDisputaAdmin(m)}
                                            >
                                                {reversingMatchId === m.id
                                                    ? '⏳ INVIRTIENDO...'
                                                    : `🔄 INVERTIR → PREMIAR A ${m.nuevoGanador}`}
                                            </button>
                                        </div>
                                    ))
                                )}
                            </div>
                        </div>
                    )}
                </div>
            )}

            {esAdminReal && view === 'chatbot' && <AdminChatbot />}
            {esAdminReal && view === 'soporte' && <AdminSoporte />}

            {esAdminReal && view === 'clash-verifications' && (
                <div className="admin-view">
                    <div className="section-header">
                        <h3>⚔️ Verificación manual de Clash Royale</h3>
                        <button className="refresh-btn" onClick={cargarVerificacionesClash}>🔄 Actualizar</button>
                    </div>
                    <p className="clash-verification-help">
                        Copia cada comando, pégalo en el bot de Discord y comprueba el resultado. Después de confirmar el resultado aquí, el token se elimina y se habilitan los retiros.
                    </p>
                    <div className="admin-list">
                        {loadingVerificacionesClash ? <p>Cargando...</p> : verificacionesClash.length === 0 ? (
                            <p className="empty">No hay cuentas pendientes.</p>
                        ) : verificacionesClash.map(verificacion => (
                            <div key={verificacion.id} className="clash-verification-item">
                                <div>
                                    <strong>{verificacion.username}</strong> · {verificacion.player_tag}
                                    <div className="clash-verification-token">{comandoVerificacionDiscord(verificacion)}</div>
                                </div>
                                <div className="clash-verification-actions">
                                    <button className="refresh-btn" onClick={() => copiarTokenVerificacion(verificacion)}>Copiar comando</button>
                                    <button className="btn-approve" onClick={() => marcarTagVerificado(verificacion)}>✅ Marcar verificada</button>
                                </div>
                            </div>
                        ))}
                    </div>
                </div>
            )}

            {view === 'stats' && (
                <div className="admin-view">
                    <div className="section-header">
                        <h3>{esModerador ? '📊 Finanzas y tus usuarios' : '📊 Contabilidad del Dueño'}</h3>
                        <button className="refresh-btn" onClick={cargarEstadisticasAdmin}>🔄 Actualizar</button>
                    </div>

                    {loadingStats || !stats ? <p>Cargando estadísticas...</p> : esModerador ? (
                        <>
                            <div className="stats-summary">
                                <div className="stat-box">
                                    <small>Dinero en Circulación (Tus Usuarios)</small>
                                    <h2 className="stat-amount-warning">${formatearMonto(stats.totalUsuarios)}</h2>
                                </div>
                                <div className="stat-box stat-box-success">
                                    <small>Comisión Partidas (Billetera)</small>
                                    <h2 className="stat-amount-success">+${formatearMonto(stats.gananciaComisionesModerador)}</h2>
                                </div>
                                <div className="stat-box stat-box-primary">
                                    <small>Comisión Referidos (Billetera)</small>
                                    <h2 className="stat-amount-primary">+${formatearMonto(stats.gananciaReferidosModerador)}</h2>
                                </div>
                                <div className="stat-box stat-box-success">
                                    <small>Total en tu Billetera</small>
                                    <h2 className="stat-amount-success">+${formatearMonto(stats.gananciaTotalModerador)}</h2>
                                </div>
                            </div>

                            <section className="mod-referral-box" aria-label="Tu enlace de referido">
                                <div className="mod-referral-info">
                                    <h4>🔗 Tu enlace de referido</h4>
                                    <p>
                                        Comparte este enlace con tus jugadores. Quien se registre desde él quedará asignado a tu panel y tus comisiones de partidas y referidos irán a tu billetera.
                                    </p>
                                    {stats.codigoReferido ? (
                                        <div className="mod-referral-link-row">
                                            <code>{linkReferidoPanel}</code>
                                            <button
                                                type="button"
                                                className="refresh-btn"
                                                onClick={() => copiarLinkReferido(stats.codigoReferido)}
                                            >
                                                {linkRefCopiado ? '✓ Copiado' : '📋 Copiar enlace'}
                                            </button>
                                        </div>
                                    ) : (
                                        <p className="empty">Aún no tienes un código de referido generado.</p>
                                    )}
                                </div>
                                <div className="mod-referral-badge">
                                    <span>Usuarios vinculados</span>
                                    <strong>{stats.resumenReferidos?.totalRelaciones ?? (stats.listaUsuarios?.length || 0)}</strong>
                                </div>
                            </section>

                            <h4 className="admin-subsection-title">Tus Usuarios y lo que te ha generado cada uno</h4>
                            <div className="admin-list users-list">
                                {!stats.listaUsuarios || stats.listaUsuarios.length === 0 ? (
                                    <p className="empty">Todavía no tienes usuarios registrados con tu enlace de referido.</p>
                                ) : stats.listaUsuarios.map(u => (
                                    <div key={u.id} className="user-card">
                                        <div className="user-header-row">
                                            <div className="user-basic">
                                                <span className="user-title-line">
                                                    👤 <strong>{u.username}</strong>
                                                </span>
                                                <span className="user-email">{u.email}</span>
                                            </div>
                                            <div className="user-financials">
                                                <div className="user-balance-line">Saldo usuario: <span className="val-green">${formatearMonto(u.saldo)}</span></div>
                                                <div className="user-total-contrib-line">Total generado: <span className="val-gold">+${formatearMonto(u.comision_total_aportada)}</span></div>
                                            </div>
                                        </div>
                                        <div className="user-contributions">
                                            <div className="user-contributions-grid">
                                                <div className="user-contrib-item is-ganancia">
                                                    <span className="user-contrib-name">💰 Comisión Partidas</span>
                                                    <strong className="user-contrib-amount">+${formatearMonto(u.ganancia_generada)}</strong>
                                                </div>
                                                <div className="user-contrib-item">
                                                    <span className="user-contrib-name">🤝 Referidos</span>
                                                    <strong className="user-contrib-amount">+${formatearMonto(u.gen_referidos)}</strong>
                                                    {Number(u.devuelto_referido || 0) > 0 && (
                                                        <small className="mod-cashback-note">Devuelto al jugador: ${formatearMonto(u.devuelto_referido)}</small>
                                                    )}
                                                </div>
                                                <div className="user-contrib-item">
                                                    <span className="user-contrib-name">💼 Total Billetera</span>
                                                    <strong className="user-contrib-amount">+${formatearMonto(u.comision_total_aportada)}</strong>
                                                </div>
                                            </div>
                                        </div>
                                        <div className="stats-grid">
                                            <div className="stat-item"><span className="stat-label">PARTIDAS</span><span className="stat-val">{u.total_partidas || 0}</span></div>
                                            <div className="stat-item"><span className="stat-label">VICTORIAS</span><span className="stat-val val-green">{u.total_victorias || 0}</span> <span className="stat-subdetail">({u.victorias_normales}/{u.victorias_disputa})</span></div>
                                            <div className="stat-item"><span className="stat-label">DERROTAS</span><span className="stat-val val-red">{u.total_derrotas || 0}</span> <span className="stat-subdetail">({u.derrotas_normales}/{u.derrotas_disputa})</span></div>
                                            <div className="stat-item"><span className="stat-label">FALTAS (JUEZ)</span><span className="stat-val val-red">{u.faltas || 0}</span></div>
                                            <div className="stat-item"><span className="stat-label">HUIDAS TOTALES</span><span className="stat-val val-gold">{u.salidas_chat || 0}</span></div>
                                        </div>
                                    </div>
                                ))}
                            </div>
                        </>
                    ) : (
                        <>
                            <div className="stats-summary">
                                <div className="stat-box">
                                    <small>Dinero en Circulación (Usuarios)</small>
                                    <h2 className="stat-amount-warning">${formatearMonto(stats.totalUsuarios)}</h2>
                                </div>
                                <div className="stat-box stat-box-success">
                                    <small>TOTAL HISTÓRICO (Comisiones · 7 categorías)</small>
                                    <h2 className="stat-amount-success">${formatearMonto(stats.totalGanancias)}</h2>
                                </div>
                                <div className="stat-box stat-box-primary">
                                    <small>GANANCIA ADMIN (Sobrantes de rankings)</small>
                                    <h2 className="stat-amount-primary">${formatearMonto(stats.gananciaAdminLeaderboard)}</h2>
                                </div>
                            </div>

                            <section className="admin-earnings-zone" aria-label="Resumen combinado de ganancias del admin">
                                <div className="admin-earnings-header">
                                    <div>
                                        <h4>💎 Ganancias del Admin (Separadas + Suma Total)</h4>
                                        <p className="admin-earnings-subtitle">
                                            Cada apartado mantiene su registro propio sin descontar ni alterar al otro.
                                        </p>
                                    </div>
                                    <span className="admin-earnings-badge">Cuentas independientes</span>
                                </div>
                                <div className="admin-earnings-grid">
                                    <div className="admin-earning-card">
                                        <span className="admin-earning-label">
                                            💰 Ganancia por Partidas{distribucion.ganancia !== undefined ? ` (${porcentajeEfectivoGanancia}%)` : ''}
                                        </span>
                                        <strong className="admin-earning-value val-green">
                                            ${formatearMonto(stats.gananciaComisionesAdmin ?? stats.desglose?.ganancia)}
                                        </strong>
                                        <small className="admin-earning-note">
                                            Base {porcentajeBaseGanancia}% (${formatearMonto(stats.gananciaBaseComisionesAdmin ?? stats.desglose?.ganancia)}) + Inactivas {porcentajeInactivasAdmin}% (${formatearMonto(stats.gananciaInactivasAdmin ?? 0)}: Misiones, Logros, Devolución)
                                        </small>
                                    </div>
                                    <div className="admin-earning-operator" aria-hidden="true">+</div>
                                    <div className="admin-earning-card">
                                        <span className="admin-earning-label">🏆 Sobrantes de Rankings</span>
                                        <strong className="admin-earning-value val-primary">
                                            ${formatearMonto(stats.gananciaAdminLeaderboard)}
                                        </strong>
                                        <small className="admin-earning-note">Registrados en el panel al cerrar rankings</small>
                                    </div>
                                    <div className="admin-earning-operator" aria-hidden="true">=</div>
                                    <div className="admin-earning-card is-total">
                                        <span className="admin-earning-label">👑 Total Combinado Admin</span>
                                        <strong className="admin-earning-value val-gold">
                                            ${formatearMonto(stats.gananciaTotalCombinadaAdmin)}
                                        </strong>
                                        <small className="admin-earning-note">Suma de ambas ganancias del dueño</small>
                                    </div>
                                </div>
                            </section>

                            <section className="admin-earnings-zone" aria-label="Resumen del sistema de referidos">
                                <div className="admin-earnings-header">
                                    <div>
                                        <h4>👥 Sistema de Referidos (Categoría Referidos)</h4>
                                        <p className="admin-earnings-subtitle">
                                            Jugadores sin referidor acreditan esta parte al admin; los referidos reparten entre referidor y cashback configurado.
                                        </p>
                                    </div>
                                    <span className="admin-earnings-badge">
                                        {stats.resumenReferidos?.totalRelaciones ?? 0} referidos vinculados
                                    </span>
                                </div>
                                <div className="admin-earnings-grid">
                                    <div className="admin-earning-card">
                                        <span className="admin-earning-label">🏦 Admin (Sin referidor)</span>
                                        <strong className="admin-earning-value val-green">
                                            ${formatearMonto(stats.gananciaAdminReferidos)}
                                        </strong>
                                        <small className="admin-earning-note">Registrado solo en el panel admin</small>
                                    </div>
                                    <div className="admin-earning-card">
                                        <span className="admin-earning-label">🤝 Pagado a Referidores</span>
                                        <strong className="admin-earning-value val-primary">
                                            ${formatearMonto(stats.resumenReferidos?.totalPagadoReferidores)}
                                        </strong>
                                        <small className="admin-earning-note">
                                            Devuelto a referidos: ${formatearMonto(stats.resumenReferidos?.totalDevueltoReferidos)}
                                        </small>
                                    </div>
                                    <div className="admin-earning-card is-total">
                                        <span className="admin-earning-label">💎 Total Admin con Referidos</span>
                                        <strong className="admin-earning-value val-gold">
                                            ${formatearMonto(stats.gananciaTotalConReferidosAdmin ?? stats.gananciaTotalCombinadaAdmin)}
                                        </strong>
                                        <small className="admin-earning-note">Comisiones + Rankings + Referidos sin referidor</small>
                                    </div>
                                </div>
                            </section>

                            <section className="admin-earnings-zone admin-profit-withdraw-zone" aria-label="Disponible y retiro de ganancias del administrador">
                                <div className="admin-earnings-header">
                                    <div>
                                        <h4>💸 Disponible y Retiro de Ganancias Admin</h4>
                                        <p className="admin-earnings-subtitle">
                                            Descuenta aquí las ganancias que retires a tus bolsillos. Los acumulados históricos de comisiones y rankings permanecen intactos.
                                        </p>
                                    </div>
                                    <button
                                        type="button"
                                        className="btn-send-dist-email"
                                        disabled={enviandoCorreoDist}
                                        onClick={enviarDistribucionCorreoHandler}
                                    >
                                        {enviandoCorreoDist
                                            ? (enZonaPruebasAdmin ? 'Preparando vista previa…' : 'Enviando correo…')
                                            : (enZonaPruebasAdmin ? '👁️ Previsualizar distribución de prueba' : '📧 Enviar distribución actual al correo')}
                                    </button>
                                </div>
                                {mensajeCorreoDist && (
                                    <p className="admin-profit-feedback is-info">{mensajeCorreoDist}</p>
                                )}
                                {vistaPreviaCorreoDist && (
                                    <pre className="admin-distribution-preview">
                                        <strong>{enZonaPruebasAdmin ? 'Vista previa · datos de prueba' : 'Vista previa del correo'}</strong>
                                        {'\n'}{vistaPreviaCorreoDist}
                                    </pre>
                                )}

                                <div className="admin-earnings-grid">
                                    <div className="admin-earning-card">
                                        <span className="admin-earning-label">🏛️ Histórico Total Admin</span>
                                        <strong className="admin-earning-value val-primary">
                                            ${formatearMonto(stats.gananciaTotalConReferidosAdmin ?? stats.gananciaTotalCombinadaAdmin)}
                                        </strong>
                                        <small className="admin-earning-note">Nunca se borra ni se reduce al retirar</small>
                                    </div>
                                    <div className="admin-earning-card">
                                        <span className="admin-earning-label">📤 Total Retirado</span>
                                        <strong className="admin-earning-value val-red">
                                            ${formatearMonto(stats.gananciaRetiradaAdmin ?? 0)}
                                        </strong>
                                        <small className="admin-earning-note">Suma auditable de retiros realizados</small>
                                    </div>
                                    <div className="admin-earning-card is-total">
                                        <span className="admin-earning-label">💰 Disponible para Retirar</span>
                                        <strong className="admin-earning-value val-green">
                                            ${formatearMonto(stats.gananciaDisponibleAdmin ?? 0)}
                                        </strong>
                                        <small className="admin-earning-note">Histórico Admin menos retiros registrados</small>
                                    </div>
                                </div>

                                <div className="admin-profit-controls">
                                    <input
                                        type="number"
                                        min="1"
                                        step="any"
                                        placeholder="Monto a descontar (COP)"
                                        value={montoRetiroGanancia}
                                        onChange={e => setMontoRetiroGanancia(e.target.value)}
                                    />
                                    <input
                                        type="text"
                                        maxLength={180}
                                        placeholder="Nota opcional (ej: Traslado a bolsillo Nequi)"
                                        value={notaRetiroGanancia}
                                        onChange={e => setNotaRetiroGanancia(e.target.value)}
                                    />
                                    <button
                                        type="button"
                                        className="btn-profit-withdraw"
                                        disabled={retirandoGanancia}
                                        onClick={() => retirarGananciaAdminHandler(false)}
                                    >
                                        {retirandoGanancia ? 'Registrando…' : '💸 Descontar ganancia'}
                                    </button>
                                    <button
                                        type="button"
                                        className="btn-profit-withdraw-all"
                                        disabled={retirandoGanancia || Number(stats.gananciaDisponibleAdmin ?? 0) <= 0}
                                        onClick={() => retirarGananciaAdminHandler(true)}
                                    >
                                        🧹 Retirar todo disponible
                                    </button>
                                </div>

                                {errorRetiroGanancia && (
                                    <p className="admin-profit-feedback is-error">{errorRetiroGanancia}</p>
                                )}
                                {mensajeRetiroGanancia && (
                                    <p className="admin-profit-feedback is-success">{mensajeRetiroGanancia}</p>
                                )}

                                <div className="admin-profit-history">
                                    <div className="admin-profit-history-header">
                                        <strong>Últimos retiros de ganancias</strong>
                                        {loadingRetirosGanancia && <span>Actualizando…</span>}
                                    </div>
                                    {retirosGanancia.length === 0 ? (
                                        <p className="admin-profit-empty">No se han registrado retiros de ganancias en esta zona todavía.</p>
                                    ) : (
                                        <div className="admin-profit-history-list">
                                            {retirosGanancia.slice(0, 8).map(r => (
                                                <div key={r.id} className="admin-profit-history-row">
                                                    <div>
                                                        <strong>-${formatearMonto(r.monto)}</strong>
                                                        <span> · @{r.admin_username || 'admin'}</span>
                                                        {r.nota && <small> · {r.nota}</small>}
                                                    </div>
                                                    <span className="admin-profit-history-date">{formatearFechaHoraAdmin(r.fecha)}</span>
                                                </div>
                                            ))}
                                        </div>
                                    )}
                                </div>
                            </section>

                            <h4 className="admin-subsection-title">Desglose de Comisiones</h4>
                            <div className="admin-category-breakdown">
                                {Object.entries(stats.desglose || {}).map(([cat, monto]) => {
                                    const meta = CATEGORIAS_COMISION.find(c => c.clave === cat);
                                    const icono = meta ? meta.icono : '📌';
                                    const nombre = meta ? meta.nombre : cat;
                                    const activa = esCategoriaActiva(cat);
                                    const montoHistorico = stats.desgloseHistorico?.[cat] ?? monto;
                                    const montoActual = stats.desgloseActual?.[cat]
                                        ?? (!activa || cat === 'referidos' ? 0 : montoHistorico);
                                    const montoDescontado = stats.desgloseDescontado?.[cat]
                                        ?? Math.max(0, Number(montoHistorico ?? 0) - Number(montoActual ?? 0));
                                    return (
                                        <div key={cat} className={`breakdown-box ${!activa ? 'is-inactive-admin' : ''} ${cat === 'ganancia' ? 'is-ganancia-admin' : ''}`}>
                                            <div className="bd-icon">{icono}</div>
                                            <div className="bd-title">{nombre + (distribucion[cat] !== undefined ? ` (${distribucion[cat]}%)` : '')}</div>
                                            <div className="bd-actual">Actual: ${formatearMonto(montoActual)}</div>
                                            <div className="bd-hist">Histórico: ${formatearMonto(montoHistorico)}</div>
                                            {!activa && (
                                                <div className="bd-admin-redirect">⚡ Inactiva → Suma a Ganancia Admin</div>
                                            )}
                                            {cat === 'referidos' && (
                                                <div className="bd-admin-redirect">🤝 Repartido a referidores / Admin</div>
                                            )}
                                            {(cat === 'leaderboard' || cat === 'sorteos') && Number(montoDescontado) > 0 && (
                                                <div className="bd-deducted">Descontado: -${formatearMonto(montoDescontado)}</div>
                                            )}
                                            {cat === 'ganancia' && (
                                                <div className="bd-admin-effective">
                                                    Efectivo con inactivas: ${formatearMonto(stats.gananciaComisionesAdmin ?? montoHistorico)}
                                                </div>
                                            )}
                                        </div>
                                    );
                                })}
                            </div>

                            <h4>Usuarios Registrados</h4>
                            <div className="admin-list users-list">
                                {stats.listaUsuarios?.map(u => {
                                    const esModCuenta = u.tipo_suscripcion === 'moderador';
                                    const enPrueba = u.tipo_suscripcion === 'prueba'
                                        || (esModCuenta && u.zona_admin === 'prueba');
                                    return (
                                    <div key={u.id} className="user-card">
                                        <div className="user-header-row">
                                            <div className="user-basic">
                                                <span className="user-title-line">
                                                    {u.tipo_suscripcion === 'admin' ? '👑' : enPrueba ? '🧪' : '👤'}{' '}
                                                    <strong>{u.username}</strong>{' '}
                                                    <span className={`sub-badge sub-${u.tipo_suscripcion || 'free'}`}>
                                                        {u.tipo_suscripcion || 'free'}
                                                    </span>
                                                    {esModCuenta && enPrueba && (
                                                        <span className="sub-badge sub-prueba" style={{ marginLeft: 6 }}>
                                                            🧪 prueba
                                                        </span>
                                                    )}
                                                </span>
                                                <span className="user-email">{u.email}</span>
                                                {u.tipo_suscripcion !== 'admin' && (
                                                    <div className="user-sub-actions">
                                                        <button
                                                            type="button"
                                                            className="sub-toggle-btn"
                                                            disabled={updatingSubUserId === u.id}
                                                            onClick={() => cambiarSuscripcionUsuario(
                                                                u,
                                                                enPrueba ? 'free' : 'prueba'
                                                            )}
                                                        >
                                                            {enPrueba
                                                                ? '🟢 Pasar a Normal (free)'
                                                                : '🧪 Pasar a Copia de Pruebas (prueba)'}
                                                        </button>
                                                    </div>
                                                )}
                                            </div>
                                            <div className="user-financials">
                                                <div className="user-balance-line">Saldo: <span className="val-green">${formatearMonto(u.saldo)}</span></div>
                                                <div className="user-total-contrib-line">Total comisiones (÷2): <span className="val-gold">+${formatearMonto(u.comision_total_aportada)}</span></div>
                                            </div>
                                        </div>
                                        <div className="user-contributions">
                                            <div className="user-contributions-title">
                                                Aporte por categoría (dividido entre 2 por jugador)
                                            </div>
                                            <div className="user-contributions-grid">
                                                {CATEGORIAS_COMISION.map(cat => {
                                                    const activa = esCategoriaActiva(cat.clave);
                                                    return (
                                                        <div
                                                            key={cat.clave}
                                                            className={`user-contrib-item ${cat.clave === 'ganancia' ? 'is-ganancia' : ''} ${!activa ? 'is-inactive-admin' : ''}`}
                                                        >
                                                            <span className="user-contrib-name">
                                                                {cat.icono} {cat.nombre}
                                                                {distribucion[cat.clave] !== undefined ? ` (${distribucion[cat.clave]}%)` : ''}
                                                                {!activa && <span className="user-contrib-redirect"> (→ Admin)</span>}
                                                            </span>
                                                            <strong className="user-contrib-amount">
                                                                +${formatearMonto(u[cat.campoUsuario])}
                                                            </strong>
                                                        </div>
                                                    );
                                                })}
                                            </div>
                                        </div>
                                        <div className="stats-grid">
                                            <div className="stat-item"><span className="stat-label">PARTIDAS</span><span className="stat-val">{u.total_partidas || 0}</span></div>
                                            <div className="stat-item"><span className="stat-label">VICTORIAS</span><span className="stat-val val-green">{u.total_victorias || 0}</span> <span className="stat-subdetail">({u.victorias_normales}/{u.victorias_disputa})</span></div>
                                            <div className="stat-item"><span className="stat-label">DERROTAS</span><span className="stat-val val-red">{u.total_derrotas || 0}</span> <span className="stat-subdetail">({u.derrotas_normales}/{u.derrotas_disputa})</span></div>
                                            <div className="stat-item"><span className="stat-label">FALTAS (JUEZ)</span><span className="stat-val val-red">{u.faltas || 0}</span></div>
                                            <div className="stat-item"><span className="stat-label">HUIDAS TOTALES</span><span className="stat-val val-gold">{u.salidas_chat || 0}</span></div>
                                        </div>
                                    </div>
                                    );
                                })}
                            </div>
                        </>
                    )}
                </div>
            )}

            {esModerador && view === 'nequis' && (
                <div className="admin-view">
                    <div className="admin-section">
                        <div className="section-header">
                            <h3>📱 Números Nequi para recargas de tus usuarios</h3>
                            <button className="refresh-btn" onClick={cargarNequisModerador} disabled={loadingNequis}>
                                {loadingNequis ? 'Actualizando…' : '🔄 Actualizar'}
                            </button>
                        </div>
                        <p className="clash-verification-help">
                            Agrega uno o varios números Nequi. Cuando tus usuarios entren a <strong>Finanzas → Recargar → Nequi Manual</strong>, únicamente les aparecerán los números registrados aquí.
                        </p>
                        <form className="mod-nequi-form" onSubmit={handleAgregarNequi}>
                            <input
                                type="tel"
                                placeholder="Número Nequi (ej: 3001234567)"
                                value={nuevoNequiNumero}
                                onChange={e => setNuevoNequiNumero(e.target.value)}
                                maxLength={25}
                                required
                            />
                            <input
                                type="text"
                                placeholder="Titular opcional (ej: Juan Pérez)"
                                value={nuevoNequiTitular}
                                onChange={e => setNuevoNequiTitular(e.target.value)}
                                maxLength={80}
                            />
                            <button type="submit" className="btn-approve" disabled={guardandoNequi}>
                                {guardandoNequi ? 'Guardando…' : '➕ Agregar Nequi'}
                            </button>
                        </form>
                        {errorNequi && <p className="mod-nequi-error">{errorNequi}</p>}

                        <div className="admin-list" style={{ marginTop: 16 }}>
                            {loadingNequis && nequisModerador.length === 0 ? (
                                <p>Cargando números Nequi...</p>
                            ) : nequisModerador.length === 0 ? (
                                <p className="empty">Todavía no has registrado ningún número Nequi. Agrega uno arriba para habilitar recargas manuales a tus usuarios.</p>
                            ) : nequisModerador.map(nq => (
                                <div key={nq.id} className="trans-item">
                                    <div className="trans-info">
                                        <strong>📱 {nq.numero}</strong>
                                        {nq.titular && <><br/><span style={{ color: '#bbb' }}>Titular: {nq.titular}</span></>}
                                    </div>
                                    <div className="trans-actions">
                                        <button
                                            type="button"
                                            className="btn-reject"
                                            onClick={() => handleEliminarNequi(nq.id)}
                                        >
                                            🗑️ Eliminar
                                        </button>
                                    </div>
                                </div>
                            ))}
                        </div>
                    </div>
                </div>
            )}

            {esAdminReal && view === 'test-zone' && (
                <div className="admin-view">
                    <div className="section-header">
                        <h3>🧪 Copia Temporal / Zona de Pruebas (Base JUnit)</h3>
                        <button className="refresh-btn" onClick={cargarZonaPruebasAdmin}>🔄 Actualizar</button>
                    </div>

                    <div className="test-zone-explainer">
                        <p>
                            Los usuarios con suscripción <code>prueba</code> entran automáticamente a esta copia temporal respaldada por la base de datos de pruebas de JUnit (<code>TEST_DATABASE_URL</code>). Su saldo, historial de chat, partidas, transacciones, sorteos y rankings funcionan de forma totalmente independiente de producción.
                        </p>
                        <p>
                            <strong>Nota:</strong> El cambio de <code>tipo_suscripcion</code> a <code>prueba</code> (o de regreso a <code>free</code>) está restringido exclusivamente a este panel de administración. Los datos de prueba se conservan hasta que uses el botón de borrado manual.
                        </p>
                    </div>

                    {loadingTestZone || !testZoneData ? (
                        <p>Cargando estado de la zona de pruebas...</p>
                    ) : (
                        <>
                            <div className="stats-summary">
                                <div className="stat-box">
                                    <small>Usuarios en Copia</small>
                                    <h2 className="stat-amount-warning">{testZoneData.resumen?.usuarios_en_copia ?? 0}</h2>
                                </div>
                                <div className="stat-box">
                                    <small>Partidas de Prueba</small>
                                    <h2 className="stat-amount-primary">{testZoneData.resumen?.matches ?? 0}</h2>
                                </div>
                                <div className="stat-box">
                                    <small>Mensajes de Chat</small>
                                    <h2 className="stat-amount-success">{testZoneData.resumen?.messages ?? 0}</h2>
                                </div>
                                <div className="stat-box">
                                    <small>Transacciones / Sorteos</small>
                                    <h2 className="stat-amount-warning">
                                        {(testZoneData.resumen?.transactions ?? 0)} / {(testZoneData.resumen?.raffles ?? 0)}
                                    </h2>
                                </div>
                                <div className="stat-box">
                                    <small>Retiros Ganancia Admin</small>
                                    <h2 className="stat-amount-primary">{testZoneData.resumen?.retirosGananciaAdmin ?? 0}</h2>
                                </div>
                            </div>

                            <div className="test-zone-reset-card">
                                <div>
                                    <h4>🗑️ Reiniciar / Borrar datos de la Zona de Pruebas</h4>
                                    <p>
                                        Vacía el historial de chat, partidas, transacciones, sorteos, notificaciones, soporte y evidencias de la copia temporal y reinicia los saldos/estadísticas de prueba a $0 sin afectar la Zona Normal.
                                    </p>
                                </div>
                                <button
                                    type="button"
                                    className="btn-reject test-zone-reset-btn"
                                    disabled={resettingTestZone}
                                    onClick={reiniciarDatosZonaPruebas}
                                >
                                    {resettingTestZone ? 'Borrando...' : '🗑️ Borrar datos de prueba'}
                                </button>
                            </div>

                            <div className="section-header" style={{ marginTop: 28 }}>
                                <h4>👥 Suscripción de Usuarios (Normal vs Prueba)</h4>
                                <input
                                    type="search"
                                    className="test-zone-search"
                                    placeholder="Buscar por usuario, correo o suscripción..."
                                    value={filtroUsuariosPrueba}
                                    onChange={e => setFiltroUsuariosPrueba(e.target.value)}
                                />
                            </div>

                            <div className="admin-list users-list">
                                {usuariosFiltradosPrueba.length === 0 ? (
                                    <p className="empty">No se encontraron usuarios.</p>
                                ) : usuariosFiltradosPrueba.map(u => {
                                    const esCuentaAdmin = u.tipo_suscripcion === 'admin';
                                    const esModCuenta = u.tipo_suscripcion === 'moderador';
                                    const esPrueba = u.tipo_suscripcion === 'prueba'
                                        || (esModCuenta && u.zona_admin === 'prueba');
                                    return (
                                        <div key={u.id} className="test-zone-user-row">
                                            <div className="user-basic">
                                                <span className="user-title-line">
                                                    {esCuentaAdmin ? '👑' : esPrueba ? '🧪' : '👤'}{' '}
                                                    <strong>{u.username}</strong>{' '}
                                                    <span className={`sub-badge sub-${u.tipo_suscripcion || 'free'}`}>
                                                        {u.tipo_suscripcion || 'free'}
                                                    </span>
                                                    {esModCuenta && esPrueba && (
                                                        <span className="sub-badge sub-prueba" style={{ marginLeft: 6 }}>
                                                            🧪 prueba
                                                        </span>
                                                    )}
                                                </span>
                                                <span className="user-email">
                                                    {u.email} · Saldo principal: ${formatearMonto(u.saldo)}
                                                    {u.codigo_referido ? ` · Cód: ${u.codigo_referido}` : ''}
                                                    {u.referido_por_username ? ` · 🎁 Referido por @${u.referido_por_username}` : ''}
                                                </span>
                                            </div>
                                            <div className="test-zone-user-actions">
                                                {esCuentaAdmin ? (
                                                    <span className="admin-zone-note">
                                                        Admin (zona actual: <strong>{u.zona_admin || 'normal'}</strong>)
                                                    </span>
                                                ) : (
                                                    <>
                                                        <button
                                                            type="button"
                                                            className={`zone-switch-btn ${!esPrueba ? 'active-normal' : ''}`}
                                                            disabled={updatingSubUserId === u.id || !esPrueba}
                                                            onClick={() => cambiarSuscripcionUsuario(u, 'free')}
                                                        >
                                                            🟢 Normal (free)
                                                        </button>
                                                        <button
                                                            type="button"
                                                            className={`zone-switch-btn ${esPrueba ? 'active-test' : ''}`}
                                                            disabled={updatingSubUserId === u.id || esPrueba}
                                                            onClick={() => cambiarSuscripcionUsuario(u, 'prueba')}
                                                        >
                                                            🧪 Prueba (copia)
                                                        </button>
                                                    </>
                                                )}
                                            </div>
                                        </div>
                                    );
                                })}
                            </div>
                        </>
                    )}
                </div>
            )}
        </div>
    );
}
