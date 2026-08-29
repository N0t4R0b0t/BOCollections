-- Single-row runtime settings table, toggleable from the Settings page without a redeploy — starts
-- with just registration_enabled (a family-install gate against open self-service signup), but
-- shaped to grow more app-wide toggles later without a new table each time.
CREATE TABLE IF NOT EXISTS app_settings (
    id                    BIGINT PRIMARY KEY,
    registration_enabled  BOOLEAN NOT NULL DEFAULT TRUE
);

INSERT INTO app_settings (id, registration_enabled)
VALUES (1, TRUE)
ON CONFLICT (id) DO NOTHING;
