CREATE TABLE operations.incentive_rule_pauses (
  id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  incentive_id VARCHAR(36) NOT NULL REFERENCES operations.incentive_rules(id),
  paused_at TIMESTAMP NOT NULL DEFAULT (CURRENT_TIMESTAMP AT TIME ZONE 'UTC'),
  resumed_at TIMESTAMP,
  CHECK (resumed_at IS NULL OR resumed_at >= paused_at)
);
CREATE UNIQUE INDEX incentive_rule_open_pause_idx ON operations.incentive_rule_pauses(incentive_id) WHERE resumed_at IS NULL;
CREATE OR REPLACE VIEW operations.incentive_progress AS
WITH eligible AS (
  SELECT a.id AS assignment_id,a.promoter_id,r.id AS rule_id,r.incentive_name,r.incentive_type,r.product_id,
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
      AND NOT EXISTS (SELECT 1 FROM operations.incentive_rule_pauses pause
        WHERE pause.incentive_id=p.rule_id AND s.created_at>=pause.paused_at
          AND (pause.resumed_at IS NULL OR s.created_at<pause.resumed_at))
  ) q
)
SELECT assignment_id,promoter_id,incentive_name,incentive_type,product_id,period_start,period_end,
  target_quantity,fixed_reward,rate_per_packet,actual_quantity,
  CASE WHEN incentive_type='PER_PACKET' THEN actual_quantity*rate_per_packet
       WHEN actual_quantity>=target_quantity THEN fixed_reward ELSE 0 END AS earned_amount,
  period_end < today AS completed
FROM totals;
