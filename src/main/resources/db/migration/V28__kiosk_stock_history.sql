CREATE TABLE kiosk_stock_history (
  id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  product_id VARCHAR(36) NOT NULL,
  location_id VARCHAR(80) NOT NULL,
  observed_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT clock_timestamp(),
  change_batch UUID NOT NULL DEFAULT gen_random_uuid(),
  balance INTEGER NOT NULL CHECK (balance >= 0),
  UNIQUE (product_id, location_id, change_batch)
);

CREATE INDEX kiosk_stock_history_period_idx
  ON kiosk_stock_history (product_id, location_id, observed_at, id);

-- Take a baseline while stock writes are blocked so none fall between it and the trigger.
LOCK TABLE product_location_stock IN SHARE ROW EXCLUSIVE MODE;
INSERT INTO kiosk_stock_history (product_id, location_id, balance)
SELECT product_id, location_id, stock FROM product_location_stock;

CREATE FUNCTION record_kiosk_stock_balance() RETURNS TRIGGER
LANGUAGE plpgsql SET search_path FROM CURRENT AS $$
DECLARE
  batch UUID := NULLIF(current_setting('kiosk.stock_change_batch', true), '')::UUID;
BEGIN
  IF batch IS NULL THEN
    batch := gen_random_uuid();
    PERFORM set_config('kiosk.stock_change_batch', batch::TEXT, true);
  END IF;
  IF TG_OP = 'DELETE' THEN
    INSERT INTO kiosk_stock_history (product_id, location_id, change_batch, balance)
    VALUES (OLD.product_id, OLD.location_id, batch, 0)
    ON CONFLICT (product_id, location_id, change_batch) DO UPDATE SET balance = 0;
  ELSIF TG_OP = 'INSERT' OR NEW.stock IS DISTINCT FROM OLD.stock THEN
    INSERT INTO kiosk_stock_history (product_id, location_id, change_batch, balance)
    VALUES (NEW.product_id, NEW.location_id, batch, NEW.stock)
    ON CONFLICT (product_id, location_id, change_batch) DO UPDATE SET balance = EXCLUDED.balance;
  END IF;
  RETURN NULL;
END;
$$;

CREATE TRIGGER kiosk_stock_history_trigger
AFTER INSERT OR UPDATE OF stock OR DELETE ON product_location_stock
FOR EACH ROW EXECUTE FUNCTION record_kiosk_stock_balance();
