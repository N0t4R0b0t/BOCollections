-- Vision-detected shelf items never carried a separate release year (the model bakes it into the
-- title string, e.g. "THE OMEN (2006)") or a genre at all — the found-items list only had a
-- title. Both are now backfilled from the same title-lookup already used for cover art (see
-- ThriftSessionService.recordSighting / fetchTitleEnrichment) when the sighting is first recorded.
ALTER TABLE thrift_sightings ADD COLUMN IF NOT EXISTS genre VARCHAR(255);
