-- A shared household wishlist — same "any authenticated user reads/writes everything" model as
-- collections, not siloed per-user. Each entry is a loose text match (title, actor/author name,
-- or franchise keyword) checked against shelf-mode results as they're identified — see
-- ThriftSessionService's wishlist-matching hook. created_by_user_id is provenance only, same
-- convention as Collection.userId post the shared-collections change — never an access filter.
CREATE TABLE IF NOT EXISTS wishlist_items (
    id                   BIGSERIAL PRIMARY KEY,
    type                 VARCHAR(20)  NOT NULL,
    value                VARCHAR(255) NOT NULL,
    notes                VARCHAR(500),
    created_by_user_id   BIGINT       NOT NULL,
    created_at           TIMESTAMP    NOT NULL DEFAULT NOW()
);

-- Set once a sighting matches a wishlist entry at the moment it's first recorded — see
-- ThriftSessionService.recordSighting. Not re-checked on a later re-sighting update, same
-- once-at-creation convention as coverUrl/genre/releaseYear enrichment.
ALTER TABLE thrift_sightings ADD COLUMN IF NOT EXISTS wishlist_match VARCHAR(255);
