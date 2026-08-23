-- A found item with no catalogue link yet (NOT_OWNED/INTERESTING) has no coverUrl to show —
-- previously the found-items list fell back to a cropped shelf photo for these. This column holds
-- a real title-looked-up cover (e.g. TMDB poster art for movies), fetched once when the sighting
-- is first recorded — see ThriftSessionService.recordSighting.
ALTER TABLE thrift_sightings ADD COLUMN IF NOT EXISTS cover_url VARCHAR(500);
