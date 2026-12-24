-- IF NOT EXISTS: some databases got these columns by hand before Flyway.
ALTER TABLE orders ADD COLUMN IF NOT EXISTS return_requested_at TIMESTAMP;

-- Unique, so confirming the same draft twice cannot open two tickets.
ALTER TABLE tickets ADD COLUMN IF NOT EXISTS draft_key VARCHAR(36) UNIQUE;
