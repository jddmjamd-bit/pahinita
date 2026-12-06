const MS_POR_DIA = 86_400_000;

/**
 * Convierte distintos formatos de fecha (ISO, epoch o SQL timestamp) en Date válido o null.
 */
export function parsearFechaChat(valor) {
    if (valor == null || valor === '') return null;
    if (valor instanceof Date) {
        return Number.isNaN(valor.getTime()) ? null : valor;
    }
    if (typeof valor === 'number') {
        if (!Number.isFinite(valor)) return null;
        const d = new Date(valor);
        return Number.isNaN(d.getTime()) ? null : d;
    }
    if (typeof valor === 'string') {
        const texto = valor.trim();
        if (!texto) return null;
        if (/^\d+$/.test(texto)) {
            const d = new Date(Number(texto));
            return Number.isNaN(d.getTime()) ? null : d;
        }
        const normalizado = /^\d{4}-\d{2}-\d{2} \d{2}:\d{2}/.test(texto)
            ? texto.replace(' ', 'T')
            : texto;
        const d = new Date(normalizado);
        return Number.isNaN(d.getTime()) ? null : d;
    }
    return null;
}

/**
 * Devuelve una clave YYYY-MM-DD en calendario local para agrupar mensajes por día.
 */
export function obtenerClaveDiaChat(valor) {
    const fecha = parsearFechaChat(valor);
    if (!fecha) return '';
    const anio = fecha.getFullYear();
    const mes = String(fecha.getMonth() + 1).padStart(2, '0');
    const dia = String(fecha.getDate()).padStart(2, '0');
    return `${anio}-${mes}-${dia}`;
}

/**
 * Formatea la etiqueta del separador diario: 'Hoy', 'Ayer', 'Vie, 4 de diciembre' o '4 de diciembre de 2025'.
 */
export function formatearSeparadorDiaChat(valor, ahora = new Date()) {
    const fecha = parsearFechaChat(valor);
    if (!fecha) return '';
    const ref = parsearFechaChat(ahora) || new Date();

    const inicioFecha = new Date(fecha.getFullYear(), fecha.getMonth(), fecha.getDate()).getTime();
    const inicioRef = new Date(ref.getFullYear(), ref.getMonth(), ref.getDate()).getTime();
    const diffDias = Math.round((inicioRef - inicioFecha) / MS_POR_DIA);

    if (diffDias === 0) return 'Hoy';
    if (diffDias === 1) return 'Ayer';

    if (fecha.getFullYear() === ref.getFullYear()) {
        const diaSemana = new Intl.DateTimeFormat('es-CO', { weekday: 'short' })
            .format(fecha)
            .replace(/\.+$/, '')
            .trim();
        const diaCapitalizado = diaSemana
            ? diaSemana.charAt(0).toUpperCase() + diaSemana.slice(1)
            : '';
        const diaMes = new Intl.DateTimeFormat('es-CO', { day: 'numeric', month: 'long' }).format(fecha);
        return diaCapitalizado ? `${diaCapitalizado}, ${diaMes}` : diaMes;
    }

    return new Intl.DateTimeFormat('es-CO', {
        day: 'numeric',
        month: 'long',
        year: 'numeric'
    }).format(fecha);
}

/**
 * Formatea la hora corta local (HH:mm) de un mensaje de chat o cadena vacía si no es válida.
 */
export function formatearHoraChat(valor) {
    const fecha = parsearFechaChat(valor);
    if (!fecha) return '';
    return fecha.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
}

/**
 * Empareja cada mensaje con su etiqueta de día cuando cambia respecto al mensaje anterior.
 */
export function agruparConSeparadorDia(mensajes, obtenerFecha = (m) => m?.fecha, ahora = new Date()) {
    if (!Array.isArray(mensajes)) return [];
    let ultimoDia = '';
    return mensajes.map((item) => {
        const fecha = obtenerFecha(item);
        const claveDia = obtenerClaveDiaChat(fecha);
        let etiquetaDia = '';
        if (claveDia && claveDia !== ultimoDia) {
            etiquetaDia = formatearSeparadorDiaChat(fecha, ahora);
            ultimoDia = claveDia;
        }
        return { item, etiquetaDia };
    });
}
