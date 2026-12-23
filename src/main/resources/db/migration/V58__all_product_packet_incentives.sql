ALTER TABLE operations.incentive_rules DROP CONSTRAINT incentive_rules_check1;

ALTER TABLE operations.incentive_rules ADD CONSTRAINT incentive_rules_reward_check CHECK (
  (incentive_type = 'PER_PACKET' AND target_quantity IS NULL AND fixed_reward IS NULL
    AND rate_per_packet IS NOT NULL AND rate_per_packet > 0)
  OR (incentive_type IN ('DAILY_TARGET','MONTHLY_TARGET') AND target_quantity IS NOT NULL
    AND target_quantity > 0 AND fixed_reward IS NOT NULL AND fixed_reward > 0 AND rate_per_packet IS NULL)
);
