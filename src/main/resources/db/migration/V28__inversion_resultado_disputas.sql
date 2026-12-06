-- ============================================================================
-- V28 — Inversión del resultado de disputas ya resueltas
-- ============================================================================
-- Permite al admin corregir una sentencia equivocada (premio entregado al jugador
-- incorrecto) moviendo SOLO el premio y las estadísticas entre los dos jugadores.
-- Las comisiones ya calculadas (admin_wallet, moderator_wallet, referidos, pozos)
-- no se tocan.

-- 1. Marcar en la propia partida que se resolvió por sentencia del admin y quién fue el culpable
ALTER TABLE matches ADD COLUMN IF NOT EXISTS resuelta_por_disputa BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE matches ADD COLUMN IF NOT EXISTS culpable TEXT;
ALTER TABLE matches ADD COLUMN IF NOT EXISTS veces_invertida INTEGER NOT NULL DEFAULT 0;
ALTER TABLE matches ADD COLUMN IF NOT EXISTS invertida_en TIMESTAMP;

-- 2. Backfill: las disputas resueltas antes de esta versión dejaron comisiones con razon 'comision_disputa'
--    y detalle exacto 'Match #<id>'. El culpable de esas partidas antiguas queda desconocido (NULL).
UPDATE matches m
SET resuelta_por_disputa = TRUE
WHERE m.estado = 'finalizada'
  AND m.resuelta_por_disputa = FALSE
  AND EXISTS (
      SELECT 1 FROM admin_wallet aw
      WHERE aw.razon = 'comision_disputa'
        AND aw.detalle = 'Match #' || m.id
  );

CREATE INDEX IF NOT EXISTS idx_matches_resuelta_por_disputa
    ON matches (id DESC)
    WHERE resuelta_por_disputa = TRUE;
