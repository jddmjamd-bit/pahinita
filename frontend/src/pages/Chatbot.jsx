import React, { useState, useEffect, useRef, useCallback, useMemo } from 'react';
import { useAppStore } from '../store/useAppStore';
import { llamarApi } from '../store/llamarApi';
import { DEMO_CHATBOT_MENSAJES } from '../data/vistaPreviaDemo';
import { agruparConSeparadorDia, formatearHoraChat } from '../utils/fechaChat';
import './Chat.css';
import './Chatbot.css';

// Tonos que el usuario puede elegir. "defecto" = el que fijó el administrador.
const TONOS = [
    { id: 'defecto', etiqueta: 'Por defecto', ayuda: 'Usa el tono que definió el administrador' },
    { id: 'formal', etiqueta: 'Formal', ayuda: 'Te trata de usted, sin jerga' },
    { id: 'informal', etiqueta: 'Informal', ayuda: 'Cercano, te tutea' },
    { id: 'adaptativo', etiqueta: 'Adaptativo', ayuda: 'Responde como tú le escribes' }
];

const BIENVENIDA = '¡Hola! Soy el asistente de la plataforma. Pregúntame cómo funcionan las recargas, los retiros, los torneos, los sorteos... Si no sé algo, le aviso al administrador y su respuesta te llega aquí mismo.';

let contadorLocal = 0;
const nuevoId = () => `local-${Date.now()}-${contadorLocal++}`;

export default function Chatbot() {
    const currentUser = useAppStore(state => state.user);
    const solicitarAutenticacionVistaPrevia = useAppStore(state => state.solicitarAutenticacionVistaPrevia);
    const socket = useAppStore(state => state.socket);

    const [mensajes, setMensajes] = useState([]);
    const [texto, setTexto] = useState('');
    const [enviando, setEnviando] = useState(false);
    const [cargando, setCargando] = useState(true);
    const [disponible, setDisponible] = useState(true);
    const [tonoPropio, setTonoPropio] = useState(null); // null = usa el del admin
    const [tonoDefecto, setTonoDefecto] = useState('adaptativo');
    const finRef = useRef(null);

    const agregar = (rol, contenido, extra = {}) => {
        setMensajes(prev => [...prev, {
            id: nuevoId(),
            rol,
            texto: contenido,
            fecha: extra.fecha || new Date().toISOString(),
            ...extra
        }]);
    };

    const cargarEstado = useCallback(async () => {
        if (!currentUser) {
            setDisponible(true);
            setMensajes(DEMO_CHATBOT_MENSAJES);
            setCargando(false);
            return;
        }
        const { ok, data } = await llamarApi('/api/chatbot/estado');
        if (!ok || !data) {
            setMensajes([{
                id: nuevoId(),
                rol: 'error',
                texto: data?.error || 'No se pudo cargar el asistente',
                fecha: new Date().toISOString()
            }]);
            setCargando(false);
            return;
        }
        setDisponible(!!data.disponible);
        setTonoPropio(data.tonoPropio || null);
        setTonoDefecto(data.tonoDefecto || 'adaptativo');
        setMensajes((data.historial || []).map((m, i) => ({
            id: `hist-${i}`,
            rol: m.rol === 'usuario' ? 'usuario' : 'bot',
            texto: m.texto,
            fecha: m.fecha
        })));
        setCargando(false);
    }, [currentUser]);

    // Carga inicial: disponibilidad, tono e historial (la sesión viaja en la cookie httpOnly)
    useEffect(() => {
        void cargarEstado();
    }, [cargarEstado]);

    // Cuando el admin responde una duda que hice, llega por socket (y ya quedó guardada en el historial)
    useEffect(() => {
        if (!socket) return undefined;
        const alRecibirRespuesta = (data) => {
            if (data && typeof data.texto === 'string') {
                agregar('bot', data.texto, { fecha: data.fecha });
            }
        };
        const alCambiarZona = () => {
            void cargarEstado();
        };
        socket.on('chatbot_respuesta', alRecibirRespuesta);
        socket.on('zona_cambiada', alCambiarZona);
        socket.on('zona_pruebas_reiniciada', alCambiarZona);
        return () => {
            socket.off('chatbot_respuesta', alRecibirRespuesta);
            socket.off('zona_cambiada', alCambiarZona);
            socket.off('zona_pruebas_reiniciada', alCambiarZona);
        };
    }, [socket, cargarEstado]);

    useEffect(() => {
        finRef.current?.scrollIntoView({ behavior: 'smooth' });
    }, [mensajes, enviando]);

    const enviar = async (e) => {
        e.preventDefault();
        if (!currentUser) {
            solicitarAutenticacionVistaPrevia('conversar con el asistente virtual');
            return;
        }
        const pregunta = texto.trim();
        if (!pregunta || enviando) return;

        agregar('usuario', pregunta);
        setTexto('');
        setEnviando(true);
        const { ok, data } = await llamarApi('/api/chatbot/mensaje', {
            method: 'POST',
            body: JSON.stringify({ texto: pregunta })
        });
        if (!ok || data?.error) {
            agregar('error', data?.error || 'No pude responder. Intenta de nuevo.');
        } else {
            agregar('bot', data.respuesta, { sinRespuesta: data.resuelta === false });
        }
        setEnviando(false);
    };

    const cambiarTono = async (tono) => {
        if (!currentUser) {
            solicitarAutenticacionVistaPrevia('cambiar el tono del asistente');
            return;
        }
        const { ok, data } = await llamarApi('/api/chatbot/tono', {
            method: 'PUT',
            body: JSON.stringify({ tono })
        });
        if (!ok || data?.error) return agregar('error', data?.error || 'No se pudo cambiar el tono');
        setTonoPropio(data.tonoPropio || null);
    };

    const borrarHistorial = async () => {
        if (!currentUser) {
            solicitarAutenticacionVistaPrevia('borrar el historial del asistente');
            return;
        }
        if (!window.confirm('¿Borrar toda tu conversación con el asistente?')) return;
        const { ok, data } = await llamarApi('/api/chatbot/historial', { method: 'DELETE' });
        if (!ok || data?.error) return agregar('error', data?.error || 'No se pudo borrar el historial');
        setMensajes([]);
    };

    const tonoActivo = tonoPropio || 'defecto';
    const mensajesConDia = useMemo(() => agruparConSeparadorDia(mensajes), [mensajes]);

    return (
        <div className="chat-container">
            <div className="chat-tabs chatbot-header">
                <strong>🤖 Asistente</strong>
                <div className="chatbot-tonos" role="group" aria-label="Tono de respuesta">
                    {TONOS.map(t => (
                        <button
                            key={t.id}
                            className={`chat-tab ${tonoActivo === t.id ? 'active' : ''}`}
                            title={t.id === 'defecto' ? `${t.ayuda} (ahora: ${tonoDefecto})` : t.ayuda}
                            onClick={() => cambiarTono(t.id)}
                        >
                            {t.etiqueta}
                        </button>
                    ))}
                </div>
                <button className="chat-tab" onClick={borrarHistorial} title="Borrar mi conversación">🗑️</button>
            </div>

            <div className="chat-messages">
                {!cargando && mensajes.length === 0 && (
                    <div className="msg other"><div className="chatbot-texto">{BIENVENIDA}</div></div>
                )}
                {mensajesConDia.map(({ item: m, etiquetaDia }) => {
                    const hora = formatearHoraChat(m.fecha);
                    return (
                        <React.Fragment key={m.id}>
                            {etiquetaDia && (
                                <div className="chat-day-divider" role="separator" aria-label={`Mensajes de ${etiquetaDia}`}>
                                    <span className="chat-day-divider-badge">{etiquetaDia}</span>
                                </div>
                            )}
                            <div
                                className={`msg ${m.rol === 'usuario' ? 'own' : 'other'} ${m.rol === 'error' ? 'chatbot-error' : ''} ${m.sinRespuesta ? 'chatbot-pendiente' : ''}`}
                            >
                                <div className="chatbot-texto">{m.texto}</div>
                                {hora && <span className="msg-time">{hora}</span>}
                            </div>
                        </React.Fragment>
                    );
                })}
                {enviando && (
                    <div className="msg other"><div className="chatbot-texto chatbot-escribiendo">Escribiendo…</div></div>
                )}
                <div ref={finRef} />
            </div>

            {disponible ? (
                <form className="chat-input-area" onSubmit={enviar}>
                    <input
                        type="text"
                        placeholder="Escribe tu pregunta..."
                        value={texto}
                        maxLength={500}
                        onChange={e => setTexto(e.target.value)}
                        disabled={enviando}
                    />
                    <button type="submit" disabled={enviando || (Boolean(currentUser) && !texto.trim())}>Enviar</button>
                </form>
            ) : (
                <div className="chat-input-area">
                    <p className="chat-read-only">El asistente no está disponible en este momento.</p>
                </div>
            )}
        </div>
    );
}
