-- ============================================================================
-- V29 — Recargas automáticas Bre-B por correo IMAP, retiros de ganancias admin
--       y resúmenes periódicos de distribuciones
-- ============================================================================

-- 1. Marca temporal con zona horaria en transactions para comparar ventanas IMAP
--    sin ambigüedad entre UTC y America/Bogota.
ALTER TABLE transactions
    ADD COLUMN IF NOT EXISTS creado_en_tz TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP;

-- 2. Registro idempotente de correos bancarios verificados (DKIM/SPF) leídos por IMAP.
--    Permite cruzar transferencias que llegaron antes o después de crear la solicitud.
CREATE TABLE IF NOT EXISTS breb_email_notifications (
    id SERIAL PRIMARY KEY,
    message_id VARCHAR(255) NOT NULL UNIQUE,
    remitente VARCHAR(160) NOT NULL,
    pagador_nombre VARCHAR(160) NOT NULL,
    banco_origen VARCHAR(100) NOT NULL DEFAULT '',
    canal_pago VARCHAR(40) NOT NULL DEFAULT 'bre-b',
    monto NUMERIC(18, 2) NOT NULL CHECK (monto > 0),
    fecha_correo TIMESTAMPTZ NOT NULL,
    recibido_en TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    matched_transaction_id INTEGER UNIQUE REFERENCES transactions(id) ON DELETE SET NULL
);

CREATE INDEX IF NOT EXISTS idx_breb_email_unmatched_monto
    ON breb_email_notifications (monto, fecha_correo DESC)
    WHERE matched_transaction_id IS NULL;

-- 3. Retiros de ganancias acumuladas del administrador principal (sin alterar el histórico).
CREATE TABLE IF NOT EXISTS admin_profit_withdrawals (
    id SERIAL PRIMARY KEY,
    admin_id INTEGER NOT NULL REFERENCES users(id) ON DELETE RESTRICT,
    monto NUMERIC(18, 2) NOT NULL CHECK (monto > 0),
    nota VARCHAR(200) NOT NULL DEFAULT '',
    referencia_idempotencia VARCHAR(120) UNIQUE,
    creado_en TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    creado_en_tz TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_admin_profit_withdrawals_creado_en
    ON admin_profit_withdrawals (creado_en DESC, id DESC);

-- 4. Control idempotente de resúmenes periódicos enviados al correo (diario, semanal, mensual).
CREATE TABLE IF NOT EXISTS admin_distribution_reports (
    id SERIAL PRIMARY KEY,
    periodo VARCHAR(20) NOT NULL CHECK (periodo IN ('dia', 'semana', 'mes')),
    clave_periodo VARCHAR(32) NOT NULL,
    desde_tz TIMESTAMPTZ NOT NULL,
    hasta_tz TIMESTAMPTZ NOT NULL,
    enviado_en TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (periodo, clave_periodo)
);
