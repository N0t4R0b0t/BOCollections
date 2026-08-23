-- Lets the trip page show accurate "N of M analyzed" progress after a reload, and offer an
-- "analyze remaining photos" action, instead of losing all analyze-progress state the instant the
-- page/app is torn down mid-batch (the frontend drives the per-photo analyze loop itself — there's
-- no backend job queue, so this is the only durable record of "has this specific photo actually
-- been sent through AI vision yet").
ALTER TABLE thrift_shelf_photos ADD COLUMN IF NOT EXISTS analyzed BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE thrift_shelf_photos ADD COLUMN IF NOT EXISTS found_count INT;
