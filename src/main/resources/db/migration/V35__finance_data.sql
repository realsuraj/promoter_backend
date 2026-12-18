CREATE TABLE finance_imports (
  id uuid PRIMARY KEY,
  filename varchar(255) NOT NULL,
  file_sha256 char(64) NOT NULL,
  uploaded_by varchar(36) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  status text NOT NULL DEFAULT 'QUEUED' CHECK (status IN ('QUEUED','COMPLETED','FAILED')),
  row_count bigint,
  error text
);

CREATE UNIQUE INDEX finance_import_digest_idx ON finance_imports(file_sha256) WHERE status <> 'FAILED';
CREATE INDEX finance_import_queue_idx ON finance_imports(created_at, id) WHERE status = 'QUEUED';
CREATE INDEX finance_import_history_idx ON finance_imports(created_at DESC, id DESC);

CREATE TABLE finance_entries (
  source_name text,
  transaction_date date NOT NULL,
  party_name text,
  party_code text,
  item_name text,
  item_code text,
  quantity numeric,
  alt_quantity numeric,
  rate numeric,
  value numeric,
  voucher_type text,
  voucher_no text,
  ledger text,
  sku text,
  brand text NOT NULL,
  city text NOT NULL,
  region text NOT NULL,
  state text NOT NULL
);

CREATE INDEX finance_entries_date_idx ON finance_entries
  USING brin(transaction_date) WITH (pages_per_range = 32, autosummarize = on);

CREATE TABLE finance_daily (
  transaction_date date NOT NULL,
  brand text NOT NULL,
  city text NOT NULL,
  region text NOT NULL,
  state text NOT NULL,
  row_count bigint NOT NULL,
  quantity numeric NOT NULL,
  alt_quantity numeric NOT NULL,
  value numeric NOT NULL,
  PRIMARY KEY (transaction_date, brand, city, region, state)
);
