CREATE TABLE operations.incentive_rules (
  id VARCHAR(36) PRIMARY KEY,
  incentive_name VARCHAR(160) NOT NULL CHECK (trim(incentive_name) <> ''),
  incentive_type VARCHAR(30) NOT NULL CHECK (incentive_type IN ('DAILY_TARGET','MONTHLY_TARGET','PER_PACKET')),
  product_id VARCHAR(36) REFERENCES operations.products(id),
  target_quantity INT,
  fixed_reward DECIMAL(12,2),
  rate_per_packet DECIMAL(12,2),
  start_date DATE NOT NULL,
  end_date DATE,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  CHECK (end_date IS NULL OR end_date >= start_date),
  CHECK ((incentive_type = 'PER_PACKET' AND product_id IS NOT NULL AND target_quantity IS NULL AND fixed_reward IS NULL AND rate_per_packet IS NOT NULL AND rate_per_packet > 0)
    OR (incentive_type IN ('DAILY_TARGET','MONTHLY_TARGET') AND target_quantity IS NOT NULL AND target_quantity > 0 AND fixed_reward IS NOT NULL AND fixed_reward > 0 AND rate_per_packet IS NULL))
);
CREATE TABLE operations.incentive_assignments (
  id VARCHAR(36) PRIMARY KEY,
  incentive_id VARCHAR(36) NOT NULL REFERENCES operations.incentive_rules(id),
  promoter_id VARCHAR(36) NOT NULL REFERENCES operations.promoters(id),
  assigned_from DATE NOT NULL,
  assigned_to DATE,
  UNIQUE (incentive_id,promoter_id),
  CHECK (assigned_to IS NULL OR assigned_to >= assigned_from)
);
CREATE TABLE operations.incentive_earnings (
  assignment_id VARCHAR(36) NOT NULL REFERENCES operations.incentive_assignments(id),
  period_start DATE NOT NULL,
  period_end DATE NOT NULL,
  target_quantity INT,
  actual_quantity BIGINT NOT NULL CHECK (actual_quantity >= 0),
  fixed_reward DECIMAL(12,2),
  rate_per_packet DECIMAL(12,2),
  earned_amount DECIMAL(18,2) NOT NULL CHECK (earned_amount >= 0),
  payment_status VARCHAR(20) NOT NULL DEFAULT 'PENDING' CHECK (payment_status IN ('PENDING','APPROVED','PAID')),
  calculated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  paid_at TIMESTAMP,
  PRIMARY KEY (assignment_id,period_start),
  CHECK (period_end >= period_start)
);
CREATE VIEW operations.incentive_progress AS
WITH eligible AS (
  SELECT a.id AS assignment_id,a.promoter_id,r.incentive_name,r.incentive_type,r.product_id,
    r.target_quantity,r.fixed_reward,r.rate_per_packet,
    greatest(a.assigned_from,r.start_date) AS eligible_from,
    least(coalesce(a.assigned_to,'infinity'::date),coalesce(r.end_date,'infinity'::date)) AS eligible_to,
    (CURRENT_TIMESTAMP AT TIME ZONE 'Asia/Kolkata')::date AS today,
    CASE WHEN r.incentive_type='DAILY_TARGET' THEN interval '1 day' ELSE interval '1 month' END AS step
  FROM operations.incentive_assignments a JOIN operations.incentive_rules r ON r.id=a.incentive_id
), periods AS (
  SELECT e.*, g::date AS period_start,(g+step-interval '1 day')::date AS period_end
  FROM eligible e CROSS JOIN LATERAL generate_series(
    CASE WHEN incentive_type='DAILY_TARGET' THEN eligible_from::timestamp ELSE date_trunc('month',eligible_from::timestamp) END,
    least(today,eligible_to)::timestamp,step) g
  WHERE eligible_from <= eligible_to AND eligible_from <= today
), totals AS (
  SELECT p.*, coalesce(q.quantity,0) AS actual_quantity
  FROM periods p CROSS JOIN LATERAL (
    SELECT sum(i.quantity) AS quantity FROM operations.sales s JOIN operations.sale_items i ON i.sale_id=s.id
    WHERE s.promoter_id=p.promoter_id AND s.status='CONFIRMED' AND s.deleted_at IS NULL
      AND s.created_at >= (greatest(p.period_start,p.eligible_from)::timestamp AT TIME ZONE 'Asia/Kolkata' AT TIME ZONE 'UTC')
      AND s.created_at < ((least(p.period_end,p.eligible_to,p.today)+1)::timestamp AT TIME ZONE 'Asia/Kolkata' AT TIME ZONE 'UTC')
      AND (p.product_id IS NULL OR i.product_id=p.product_id)
  ) q
)
SELECT assignment_id,promoter_id,incentive_name,incentive_type,product_id,period_start,period_end,
  target_quantity,fixed_reward,rate_per_packet,actual_quantity,
  CASE WHEN incentive_type='PER_PACKET' THEN actual_quantity*rate_per_packet
       WHEN actual_quantity>=target_quantity THEN fixed_reward ELSE 0 END AS earned_amount,
  period_end < today AS completed
FROM totals;

CREATE TABLE operations.incentive_adjustments (
  id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  assignment_id VARCHAR(36) NOT NULL,
  period_start DATE NOT NULL,
  amount DECIMAL(18,2) NOT NULL,
  payment_status VARCHAR(20) NOT NULL DEFAULT 'PENDING' CHECK (payment_status IN ('PENDING','PAID')),
  calculated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  paid_at TIMESTAMP,
  FOREIGN KEY (assignment_id,period_start) REFERENCES operations.incentive_earnings(assignment_id,period_start)
);
CREATE UNIQUE INDEX incentive_pending_adjustment_idx ON operations.incentive_adjustments(assignment_id,period_start) WHERE payment_status='PENDING';
