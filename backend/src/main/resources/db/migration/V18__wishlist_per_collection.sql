-- Wishlist moves from a single flat household-wide list to being scoped per collection (managed
-- from each collection's new settings page) — a shelf-mode scan still matches against whichever
-- collections it's cross-referencing (see ThriftSessionService.matchWishlist), just narrowed to
-- those collections' own wishlist entries instead of every household entry.
-- No production release has shipped with the flat wishlist yet (only ever committed to main), so
-- existing rows are just cleared rather than migrated to a guessed collection.
DELETE FROM wishlist_items;

ALTER TABLE wishlist_items ADD COLUMN IF NOT EXISTS collection_id BIGINT;
ALTER TABLE wishlist_items ALTER COLUMN collection_id SET NOT NULL;
ALTER TABLE wishlist_items ADD CONSTRAINT fk_wishlist_items_collection
    FOREIGN KEY (collection_id) REFERENCES collections (id) ON DELETE CASCADE;

CREATE INDEX IF NOT EXISTS idx_wishlist_items_collection_id ON wishlist_items (collection_id);
