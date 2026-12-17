-- Preview with psql -X -f split-2026-12-16-sale.sql.
-- After taking a backup, add -v apply=true to commit the same checked repair.
\set ON_ERROR_STOP on
\if :{?apply}
\else
  \set apply false
\endif

BEGIN;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';
SET LOCAL search_path = kiosk_management, pg_temp;

CREATE TEMP TABLE split_result (
  transaction_id text,
  product text,
  quantity integer,
  amount numeric(12,2)
) ON COMMIT DROP;

DO $$
DECLARE
  original kiosk_management.sales%ROWTYPE;
  small_bag kiosk_management.sale_items%ROWTYPE;
  new_sale_id text := gen_random_uuid()::text;
  new_order_id text := 'SALE-' || upper(left(gen_random_uuid()::text, 8));
BEGIN
  SELECT sale.* INTO STRICT original
  FROM kiosk_management.sales sale
  JOIN kiosk_management.promoters promoter ON promoter.id = sale.promoter_id
  JOIN kiosk_management.locations location ON location.id = sale.location_id
  WHERE sale.transaction_id LIKE 'SALE-%'
    AND sale.status = 'CONFIRMED'
    AND sale.deleted_at IS NULL
    AND sale.total_amount = 618.00
    AND lower(trim(promoter.name)) = 'prajakta vijay gurav'
    AND lower(trim(location.name)) = 'freshpic bkc'
    AND sale.created_at >= timestamp '2026-12-16 12:10:00'
    AND sale.created_at < timestamp '2026-12-16 12:11:00'
  FOR UPDATE OF sale;

  PERFORM 1 FROM kiosk_management.sale_items WHERE sale_id = original.id FOR UPDATE;
  IF (SELECT count(*) FROM kiosk_management.sale_items WHERE sale_id = original.id) <> 2
    OR NOT EXISTS (
      SELECT 1 FROM kiosk_management.sale_items
      WHERE sale_id = original.id AND lower(trim(product_name)) = 'large bag'
        AND quantity = 1 AND unit_price = 419.00
    ) THEN
    RAISE EXCEPTION 'The order does not contain exactly the expected two packs';
  END IF;

  SELECT * INTO STRICT small_bag
  FROM kiosk_management.sale_items
  WHERE sale_id = original.id AND lower(trim(product_name)) = 'small bag'
    AND quantity = 1 AND unit_price = 199.00;

  IF EXISTS (SELECT 1 FROM kiosk_management.imported_sales WHERE sale_id = original.id) THEN
    RAISE EXCEPTION 'The order has an import reference and needs a separate reconciliation';
  END IF;

  -- Retain the original order and upload key for Large Bag. Move the existing Small Bag row,
  -- including its pack contents, so the repair cannot make a second stock deduction.
  INSERT INTO kiosk_management.sales (
    id, transaction_id, promoter_id, created_at, total_amount, status, location_id
  ) VALUES (
    new_sale_id, new_order_id, original.promoter_id, original.created_at,
    small_bag.quantity * small_bag.unit_price, original.status, original.location_id
  );

  UPDATE kiosk_management.sale_items SET sale_id = new_sale_id WHERE id = small_bag.id;
  UPDATE kiosk_management.sales
  SET total_amount = original.total_amount - small_bag.quantity * small_bag.unit_price
  WHERE id = original.id;

  INSERT INTO pg_temp.split_result
  SELECT sale.transaction_id, item.product_name, item.quantity, sale.total_amount
  FROM kiosk_management.sales sale
  JOIN kiosk_management.sale_items item ON item.sale_id = sale.id
  WHERE sale.id IN (original.id, new_sale_id);
EXCEPTION
  WHEN no_data_found OR too_many_rows THEN
    RAISE EXCEPTION 'Expected exactly one matching combined sale with the specified Small Bag. Check the sale details; no changes were committed.';
END $$;

SELECT transaction_id, product, quantity, amount FROM pg_temp.split_result ORDER BY amount DESC;

\if :apply
  COMMIT;
\else
  ROLLBACK;
  \echo 'Preview only. No changes saved. The new order ID will be generated again on commit.'
\endif
