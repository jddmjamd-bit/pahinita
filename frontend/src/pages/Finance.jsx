import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { useAppStore } from '../store/useAppStore';
import { llamarApi } from '../store/llamarApi';
import { DEMO_MOVIMIENTOS_FINANZAS } from '../data/vistaPreviaDemo';
import './Finance.css';

const FILTROS_MOVIMIENTOS = [
    { id: 'todos', label: 'Todos' },
    { id: 'pendiente', label: '⏳ Pendientes / En curso' },
    { id: 'positivo', label: '🟢 Ingresos' },
    { id: 'negativo', label: '🔴 Salidas' },
    { id: 'referido', label: '🤝 Referidos' },
    { id: 'partida', label: '⚔️ Partidas' },
    { id: 'recargas_retiros', label: '💳 Recargas y Retiros' }
];

const formatearCop = (monto) => `$${Number(monto || 0).toLocaleString('es-CO')}`;

const formatearFechaHora = (fechaIso) => {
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

export default function Finance() {
    const [activeTab, setActiveTab] = useState('deposit'); // 'deposit' | 'withdraw' | 'movements'
    const [filtroMovimiento, setFiltroMovimiento] = useState('todos');
    const [movimientosData, setMovimientosData] = useState({ movimientos: [], resumen: null });
    const [cargandoMovimientos, setCargandoMovimientos] = useState(false);

    // Deposit states (Llave Bre-B)
    const [manualAmount, setManualAmount] = useState('');
    const [manualRef, setManualRef] = useState('');
    const [isSubmittingDeposit, setIsSubmittingDeposit] = useState(false);
    const [nequiInfo, setNequiInfo] = useState({
        cargado: false,
        esDeModerador: false,
        esBrebAutomatico: true,
        nequis: [{ id: 0, numero: '3126655995', titular: '', esLlaveBreb: true }]
    });
    const [nequiCopiado, setNequiCopiado] = useState('');

    // Withdraw states
    const [withdrawAmount, setWithdrawAmount] = useState('');
    const [withdrawAccount, setWithdrawAccount] = useState('');
    const [withdrawName, setWithdrawName] = useState('');

    const currentUser = useAppStore(state => state.user);
    const zonaActiva = useAppStore(state => state.zonaActiva);
    const movimientoRevision = useAppStore(state => state.movimientoRevision);
    const solicitarAutenticacionVistaPrevia = useAppStore(state => state.solicitarAutenticacionVistaPrevia);
    const setUser = useAppStore(state => state.setUser);
    const sincronizarSesion = useAppStore(state => state.sincronizarSesion);
    const socket = useAppStore(state => state.socket);

    const cargarMovimientos = useCallback(async () => {
        if (!currentUser) {
            setMovimientosData(DEMO_MOVIMIENTOS_FINANZAS);
            return;
        }
        setCargandoMovimientos(true);
        try {
            const { ok, data } = await llamarApi('/api/finance/movements');
            if (ok && data) {
                setMovimientosData({
                    movimientos: Array.isArray(data?.movimientos) ? data.movimientos : [],
                    resumen: data?.resumen || null
                });
            }
        } catch (error) {
            console.error('No se pudieron cargar los movimientos financieros', error);
        } finally {
            setCargandoMovimientos(false);
        }
    }, [currentUser]);

    const cargarNequiInfo = useCallback(async () => {
        if (!currentUser) {
            setNequiInfo({
                cargado: true,
                esDeModerador: false,
                esBrebAutomatico: true,
                nequis: [{ id: 0, numero: '3126655995', titular: '', esLlaveBreb: true }]
            });
            return;
        }
        const { ok, data } = await llamarApi('/api/finance/nequi-info');
        if (ok && data) {
            setNequiInfo({
                cargado: true,
                esDeModerador: Boolean(data.esDeModerador),
                esBrebAutomatico: Boolean(data.esBrebAutomatico),
                nequis: Array.isArray(data.nequis) ? data.nequis : []
            });
        }
    }, [currentUser]);

    const copiarNequi = async (numero) => {
        try {
            if (navigator.clipboard?.writeText) {
                await navigator.clipboard.writeText(numero);
                setNequiCopiado(numero);
                setTimeout(() => setNequiCopiado(prev => (prev === numero ? '' : prev)), 2000);
            }
        } catch {
            // Sin permiso de portapapeles no bloquea el flujo manual
        }
    };

    useEffect(() => {
        void cargarNequiInfo();
    }, [cargarNequiInfo, zonaActiva]);

    useEffect(() => {
        void cargarMovimientos();
    }, [cargarMovimientos, movimientoRevision, currentUser?.saldo]);

    useEffect(() => {
        if (!socket) return undefined;
        const actualizarTodo = () => {
            void cargarMovimientos();
            void cargarNequiInfo();
        };
        socket.on('zona_cambiada', actualizarTodo);
        socket.on('zona_pruebas_reiniciada', actualizarTodo);
        return () => {
            socket.off('zona_cambiada', actualizarTodo);
            socket.off('zona_pruebas_reiniciada', actualizarTodo);
        };
    }, [socket, currentUser?.id, cargarMovimientos, cargarNequiInfo]);

    const actualizarEstadoVerificacion = async () => {
        const resultado = await sincronizarSesion();
        if (!resultado.ok && resultado.status !== 401) {
            alert(resultado.data?.error || 'No se pudo actualizar el estado. Inténtalo de nuevo.');
        }
    };

    const handleBrebDeposit = async () => {
        if (isSubmittingDeposit) return;
        if (!currentUser) {
            solicitarAutenticacionVistaPrevia('notificar una recarga de saldo');
            return;
        }
        const titularLimpio = manualRef.trim();
        if (!manualAmount || !titularLimpio) {
            return alert('Por favor ingresa el monto enviado y un nombre o apellido de quien envía.');
        }
        if (titularLimpio.replace(/[^A-Za-zÁÉÍÓÚÑáéíóúñÜü]/g, '').length < 2) {
            return alert('Escribe al menos un nombre o apellido válido de quien envía el dinero.');
        }

        setIsSubmittingDeposit(true);
        try {
            const { ok, data: d } = await llamarApi('/api/transaction/create', {
                method: 'POST',
                body: JSON.stringify({
                    tipo: 'deposito',
                    metodo: 'breb_nequi',
                    monto: manualAmount,
                    referencia: titularLimpio
                })
            });
            // D5: si el servidor rechaza el monto o nombre, se muestra su mensaje y se conserva lo escrito
            if (!ok || !d || d.error) {
                alert(d?.error || 'No se pudo crear la solicitud.');
                return;
            }
            alert(d.message);
            setManualAmount('');
            setManualRef('');
            void cargarMovimientos();
        } catch (e) {
            console.error(e);
            alert('Error procesando solicitud.');
        } finally {
            setIsSubmittingDeposit(false);
        }
    };

    const handleWithdraw = async () => {
        if (!currentUser) {
            solicitarAutenticacionVistaPrevia('solicitar un retiro de saldo');
            return;
        }
        if (!withdrawAmount || !withdrawAccount || !withdrawName) return alert("Por favor completa todos los datos.");
        if (Number(withdrawAmount) > currentUser.saldo) return alert("Saldo insuficiente.");

        const datosCuenta = `${withdrawAccount} - ${withdrawName}`;

        try {
            const { ok, data } = await llamarApi('/api/transaction/withdraw', {
                method: 'POST',
                body: JSON.stringify({
                    monto: withdrawAmount,
                    datosCuenta
                })
            });

            if (ok && data?.success) {
                alert(data.message);
                setUser({ ...currentUser, saldo: data.newBalance });
                setWithdrawAmount('');
                setWithdrawAccount('');
                setWithdrawName('');
                void cargarMovimientos();
            } else {
                alert('Error: ' + (data?.error || 'No se pudo procesar el retiro.'));
            }
        } catch (e) {
            console.error(e);
            alert('Error al procesar retiro.');
        }
    };

    const movimientos = useMemo(
        () => (Array.isArray(movimientosData?.movimientos) ? movimientosData.movimientos : []),
        [movimientosData]
    );
    const resumenMovimientos = movimientosData?.resumen || {
        pendientesCount: 0,
        enCursoCount: 0,
        totalIngresos: 0,
        totalEgresos: 0,
        totalReferidos: 0,
        totalPremios: 0
    };
    const pendientesActivosCount = Number(resumenMovimientos.pendientesCount || 0)
        + Number(resumenMovimientos.enCursoCount || 0);

    const movimientosFiltrados = useMemo(() => {
        if (filtroMovimiento === 'todos') return movimientos;
        if (filtroMovimiento === 'pendiente' || filtroMovimiento === 'positivo' || filtroMovimiento === 'negativo') {
            return movimientos.filter(m => m.estadoVisual === filtroMovimiento);
        }
        if (filtroMovimiento === 'recargas_retiros') {
            return movimientos.filter(m => m.categoriaMovimiento === 'recarga' || m.categoriaMovimiento === 'retiro');
        }
        return movimientos.filter(m => m.categoriaMovimiento === filtroMovimiento);
    }, [movimientos, filtroMovimiento]);

    return (
        <div className="finance-container">
            <h2>💰 Finanzas</h2>

            <div className="finance-main-tabs">
                <button
                    className={`tab-btn ${activeTab === 'deposit' ? 'active' : ''}`}
                    onClick={() => setActiveTab('deposit')}
                >Recargar</button>
                <button
                    className={`tab-btn ${activeTab === 'withdraw' ? 'active' : ''}`}
                    onClick={() => setActiveTab('withdraw')}
                >Retirar</button>
                <button
                    className={`tab-btn ${activeTab === 'movements' ? 'active' : ''}`}
                    onClick={() => setActiveTab('movements')}
                >
                    📋 Movimientos
                    {pendientesActivosCount > 0 && (
                        <span className="finance-tab-badge">{pendientesActivosCount}</span>
                    )}
                </button>
            </div>

            {activeTab === 'deposit' && (
                <div className="deposit-section-container">
                    <div className="deposit-section deposit-section-manual">
                        {currentUser && !nequiInfo.cargado ? (
                            <p className="info-text">Cargando datos de Llave Bre-B...</p>
                        ) : nequiInfo.esDeModerador && nequiInfo.nequis.length === 0 ? (
                            <div className="nequi-empty-notice">
                                ⚠️ Aún no hay un número o llave Nequi configurado para recargas en tu cuenta. Solicita que agreguen el número en administración.
                            </div>
                        ) : (
                            <div className="nequi-targets-box">
                                <p className="info-text" style={{ marginBottom: 10 }}>
                                    {nequiInfo.esDeModerador
                                        ? (nequiInfo.nequis.length > 1
                                            ? 'Envía a cualquiera de estas cuentas Nequi:'
                                            : 'Envía a Nequi:')
                                        : 'Envía únicamente por Llave Bre-B desde cualquier banco o billetera (sin comisión):'}
                                </p>
                                <div className="nequi-targets-list">
                                    {nequiInfo.nequis.map((item) => (
                                        <div key={item.id ?? item.numero} className="nequi-target-row">
                                            <div className="nequi-target-data">
                                                <strong>
                                                    {(item.esLlaveBreb || !nequiInfo.esDeModerador)
                                                        ? `🔑 Llave Bre-B: ${item.numero}`
                                                        : item.numero}
                                                </strong>
                                                {item.titular && <span className="nequi-target-holder">{item.titular}</span>}
                                            </div>
                                            <button
                                                type="button"
                                                className="nequi-copy-btn"
                                                onClick={() => copiarNequi(item.numero)}
                                            >
                                                {nequiCopiado === item.numero ? '✓ Copiado' : 'Copiar'}
                                            </button>
                                        </div>
                                    ))}
                                </div>
                                {nequiInfo.esDeModerador ? (
                                    <p className="info-text" style={{ marginTop: 10, marginBottom: 16 }}>
                                        Escribe el monto enviado y un nombre o apellido del titular que realiza el pago.
                                    </p>
                                ) : (
                                    <div className="breb-auto-helper">
                                        <strong>
                                            {nequiInfo.esBrebAutomatico
                                                ? '⚡ Llave Bre-B · Acreditación automática'
                                                : '📩 Llave Bre-B · Verificación por titular'}
                                        </strong>
                                        <p>
                                            <strong>⚠️ NO envíes por Nequi normal</strong> (de Nequi a Nequi), porque así no es automático: entra siempre por la opción <strong>«Bre-B / Llaves»</strong> de tu banco o billetera. Sin comisión ni código de referencia: escribe únicamente <strong>un nombre o apellido</strong> del titular que envía y el monto exacto.
                                            {nequiInfo.esBrebAutomatico
                                                ? ' Funciona tanto si envías primero el dinero como si creas primero la solicitud (con respaldo manual si supera la ventana de espera).'
                                                : ' Verificaremos tu pago apenas entre la notificación de Bre-B.'}
                                        </p>
                                    </div>
                                )}
                            </div>
                        )}
                        <input type="number" placeholder="Monto enviado" min="1000"
                            value={manualAmount} onChange={e => setManualAmount(e.target.value)} />
                        <input type="text" placeholder="Nombre o apellido de quien envía"
                            maxLength={80}
                            value={manualRef} onChange={e => setManualRef(e.target.value)} />
                        <button
                            className="finance-action-btn"
                            disabled={isSubmittingDeposit}
                            onClick={handleBrebDeposit}
                        >
                            {isSubmittingDeposit ? 'Enviando solicitud…' : 'Notificar Pago'}
                        </button>
                    </div>
                </div>
            )}

            {activeTab === 'withdraw' && (
                <div className="withdraw-section">
                    <p className="info-text">Retiros a Nequi o Daviplata. Tiempo estimado: 24h.</p>
                    <div className="withdraw-balance">
                        Saldo disponible: <strong>${currentUser ? currentUser.saldo.toLocaleString() : 0}</strong>
                    </div>
                    {currentUser?.player_tag_verificado === false ? (
                        <p className="info-text verification-pending">
                            Tu Player Tag está pendiente de verificación manual. Puedes usar la plataforma; los retiros se habilitarán cuando el administrador confirme tu cuenta.
                            <button type="button" className="verification-refresh-btn" onClick={actualizarEstadoVerificacion}>Actualizar estado</button>
                        </p>
                    ) : (
                        <>
                            <input type="number" placeholder="Monto a retirar (mínimo $1.500)" min="1500"
                                value={withdrawAmount} onChange={e => setWithdrawAmount(e.target.value)} />
                            <input type="text" placeholder="Número de cuenta (Nequi/Daviplata)"
                                value={withdrawAccount} onChange={e => setWithdrawAccount(e.target.value)} />
                            <input type="text" placeholder="Nombre completo del titular"
                                value={withdrawName} onChange={e => setWithdrawName(e.target.value)} />
                            <button className="finance-action-btn withdraw-btn" onClick={handleWithdraw}>Solicitar Retiro</button>
                        </>
                    )}
                </div>
            )}

            {activeTab === 'movements' && (
                <div className="movimientos-section">
                    <div className="movimientos-header-bar">
                        <h3>📋 Historial y movimientos en vivo</h3>
                        <button type="button" className="movimientos-refresh-btn" onClick={cargarMovimientos} disabled={cargandoMovimientos}>
                            {cargandoMovimientos ? 'Actualizando…' : '🔄 Actualizar'}
                        </button>
                    </div>

                    <div className="movimientos-resumen-grid">
                        <div className="mov-resumen-card">
                            <span className="mov-resumen-label">Pendientes / En curso</span>
                            <strong className="mov-resumen-valor is-pendiente">{pendientesActivosCount}</strong>
                        </div>
                        <div className="mov-resumen-card">
                            <span className="mov-resumen-label">Ingresos acreditados</span>
                            <strong className="mov-resumen-valor is-positivo">{formatearCop(resumenMovimientos.totalIngresos)}</strong>
                        </div>
                        <div className="mov-resumen-card">
                            <span className="mov-resumen-label">Salidas / Entradas</span>
                            <strong className="mov-resumen-valor is-negativo">-{formatearCop(resumenMovimientos.totalEgresos)}</strong>
                        </div>
                        <div className="mov-resumen-card">
                            <span className="mov-resumen-label">Por referidos</span>
                            <strong className="mov-resumen-valor is-positivo">{formatearCop(resumenMovimientos.totalReferidos)}</strong>
                        </div>
                        <div className="mov-resumen-card">
                            <span className="mov-resumen-label">Premios ganados</span>
                            <strong className="mov-resumen-valor is-positivo">{formatearCop(resumenMovimientos.totalPremios)}</strong>
                        </div>
                    </div>

                    <div className="movimientos-filtros" role="tablist" aria-label="Filtrar movimientos">
                        {FILTROS_MOVIMIENTOS.map(f => (
                            <button
                                key={f.id}
                                type="button"
                                className={`mov-filtro-btn ${filtroMovimiento === f.id ? 'active' : ''}`}
                                onClick={() => setFiltroMovimiento(f.id)}
                            >
                                {f.label}
                            </button>
                        ))}
                    </div>

                    {cargandoMovimientos && movimientos.length === 0 ? (
                        <div className="movimientos-empty">Cargando movimientos…</div>
                    ) : movimientosFiltrados.length === 0 ? (
                        <div className="movimientos-empty">
                            No hay movimientos en esta categoría todavía.
                        </div>
                    ) : (
                        <div className="movimientos-list">
                            {movimientosFiltrados.map(m => {
                                const estadoVisual = m.estadoVisual || 'pendiente';
                                const signo = m.signo || '';
                                return (
                                    <article key={m.id} className={`movimiento-card is-${estadoVisual}`}>
                                        <div className="movimiento-top">
                                            <div className="movimiento-title-wrap">
                                                <span className="movimiento-title">{m.titulo}</span>
                                                <span className={`movimiento-estado is-${estadoVisual}`}>
                                                    {m.estadoTexto || 'Pendiente'}
                                                </span>
                                            </div>
                                            <span className={`movimiento-monto is-${estadoVisual}`}>
                                                {signo}{formatearCop(m.monto)}
                                            </span>
                                        </div>
                                        <div className="movimiento-meta">
                                            <span className="movimiento-origen">📌 Origen: {m.origen || 'Sistema'}</span>
                                            <span className="movimiento-fecha">🕒 {formatearFechaHora(m.fecha)}</span>
                                        </div>
                                        {m.detalle && <p className="movimiento-detalle">{m.detalle}</p>}
                                    </article>
                                );
                            })}
                        </div>
                    )}
                </div>
            )}
        </div>
    );
}
