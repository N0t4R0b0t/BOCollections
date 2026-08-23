-- Raw shelf photos, persisted the moment they're taken/uploaded — independent of whether AI
-- vision later matches anything in them. Previously a shelf photo only ever became a row (as a
-- thrift_sighting_photos entry) when analyzeShelf found at least one item in it, so a photo of an
-- empty/uninteresting shelf left no trace at all and vanished the instant the trip page was left
-- or the app was backgrounded — the "N photos this trip" carousel had nothing to restore from.
CREATE TABLE IF NOT EXISTS thrift_shelf_photos (
    id          BIGSERIAL PRIMARY KEY,
    session_id  BIGINT      NOT NULL REFERENCES thrift_sessions (id) ON DELETE CASCADE,
    storage_key VARCHAR(255) NOT NULL,
    created_at  TIMESTAMP   NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_thrift_shelf_photos_session_id ON thrift_shelf_photos (session_id);
