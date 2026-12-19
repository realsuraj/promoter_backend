-- Only days with observations need a row. Quiet days inherit the last close.
LOCK TABLE kiosk_stock_history IN SHARE ROW EXCLUSIVE MODE;
CREATE TABLE kiosk_daily_stock (
  location_id VARCHAR(80) NOT NULL,
  product_id VARCHAR(36) NOT NULL,
  business_date DATE NOT NULL,
  closing_stock INTEGER NOT NULL CHECK (closing_stock >= 0),
  observed_at TIMESTAMPTZ NOT NULL,
  history_id BIGINT NOT NULL,
  PRIMARY KEY (location_id, product_id, business_date)
);

INSERT INTO kiosk_daily_stock
SELECT DISTINCT ON (location_id, product_id, business_date)
  location_id, product_id, (observed_at AT TIME ZONE 'Asia/Kolkata')::date AS business_date,
  balance, observed_at, id
FROM kiosk_stock_history
ORDER BY location_id, product_id, business_date, observed_at DESC, id DESC;

CREATE FUNCTION record_kiosk_daily_stock() RETURNS TRIGGER
LANGUAGE plpgsql SET search_path FROM CURRENT AS $$
BEGIN
  INSERT INTO kiosk_daily_stock AS daily
  VALUES (NEW.location_id, NEW.product_id, (NEW.observed_at AT TIME ZONE 'Asia/Kolkata')::date,
          NEW.balance, NEW.observed_at, NEW.id)
  ON CONFLICT (location_id, product_id, business_date) DO UPDATE
    SET closing_stock = EXCLUDED.closing_stock, observed_at = EXCLUDED.observed_at,
        history_id = EXCLUDED.history_id
    WHERE (daily.observed_at, daily.history_id) <= (EXCLUDED.observed_at, EXCLUDED.history_id);
  RETURN NULL;
END;
$$;

-- Multiple edits within a stock transaction update the same history record.
CREATE TRIGGER kiosk_daily_stock_trigger AFTER INSERT OR UPDATE OF balance ON kiosk_stock_history
FOR EACH ROW EXECUTE FUNCTION record_kiosk_daily_stock();
