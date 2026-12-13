-- ============================================================================
-- V30 — Blindaje anti-doble conciliación Bre-B y alertas idempotentes por
--       coincidencias de correos bancarios o solicitudes de recarga
-- ============================================================================

CREATE TABLE IF NOT EXISTS breb_coincidence_alerts (
    id SERIAL PRIMARY KEY,
    clave_coincidencia VARCHAR(160) NOT NULL UNIQUE,
    tipo VARCHAR(40) NOT NULL,
    monto NUMERIC(14, 2) NOT NULL CHECK (monto > 0),
    asunto VARCHAR(220) NOT NULL,
    detalle TEXT NOT NULL,
    correo_enviado BOOLEAN NOT NULL DEFAULT FALSE,
    creado_en_tz TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_breb_coincidence_alerts_fecha
    ON breb_coincidence_alerts (creado_en_tz DESC);
