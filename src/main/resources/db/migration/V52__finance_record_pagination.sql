-- Stable record identifiers keep pagination independent of physical table layout.
ALTER TABLE finance.finance_entries
    ADD COLUMN entry_id uuid NOT NULL DEFAULT gen_random_uuid();

CREATE UNIQUE INDEX finance_entries_cursor_idx
    ON finance.finance_entries (transaction_date DESC, entry_id DESC);
CREATE INDEX finance_entries_brand_cursor_idx
    ON finance.finance_entries (brand, transaction_date DESC, entry_id DESC);
CREATE INDEX finance_entries_city_cursor_idx
    ON finance.finance_entries (city, transaction_date DESC, entry_id DESC);
