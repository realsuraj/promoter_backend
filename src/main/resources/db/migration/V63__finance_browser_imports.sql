ALTER TABLE finance.finance_imports
    DROP CONSTRAINT finance_imports_status_check,
    ADD CONSTRAINT finance_imports_status_check
        CHECK (status IN ('RECEIVING', 'QUEUED', 'COMPLETED', 'FAILED')),
    ADD COLUMN expected_rows bigint,
    ADD COLUMN received_rows bigint NOT NULL DEFAULT 0,
    ADD COLUMN next_batch integer NOT NULL DEFAULT 0,
    ADD COLUMN updated_at timestamptz NOT NULL DEFAULT now();

CREATE INDEX finance_import_receiving_idx ON finance.finance_imports (updated_at)
    WHERE status = 'RECEIVING';

CREATE TABLE finance.finance_import_batches (
    import_id uuid NOT NULL REFERENCES finance.finance_imports (id) ON DELETE CASCADE,
    batch_index integer NOT NULL,
    payload jsonb NOT NULL,
    PRIMARY KEY (import_id, batch_index)
);
