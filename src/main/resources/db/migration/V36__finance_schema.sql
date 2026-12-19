DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_namespace WHERE nspname = 'finance') THEN
    CREATE SCHEMA finance;
  END IF;
END;
$$;

ALTER TABLE finance_imports SET SCHEMA finance;
ALTER TABLE finance_entries SET SCHEMA finance;
ALTER TABLE finance_daily SET SCHEMA finance;
