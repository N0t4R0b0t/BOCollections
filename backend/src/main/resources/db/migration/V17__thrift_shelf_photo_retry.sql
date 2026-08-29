-- Bounds automatic retry of a shelf photo that keeps failing analysis (e.g. a persistently
-- unreachable vision endpoint) — without this, a single poison-pill photo would sit at the front
-- of the oldest-first processing queue forever and block every photo behind it. See
-- ShelfPhotoProcessingTask.
ALTER TABLE thrift_shelf_photos ADD COLUMN IF NOT EXISTS analyze_attempts INT NOT NULL DEFAULT 0;
