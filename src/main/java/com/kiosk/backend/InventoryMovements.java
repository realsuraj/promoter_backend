package com.kiosk.backend;

import org.springframework.jdbc.core.JdbcTemplate;

final class InventoryMovements {
  private InventoryMovements() {}

  enum Kind { INWARD, SALE, SALE_REVERSAL, ADJUSTMENT }

  static void record(JdbcTemplate db, String product, String location, Kind kind, long delta) {
    if (delta == 0) return;
    db.update("""
        INSERT INTO kiosk_inventory_movements(product_id,location_id,kind,delta) VALUES(?,?,?,?)
        """, product, location, kind.name(), delta);
  }

  static void count(JdbcTemplate db, String product, String location, int expected, int physical,
      Principal actor, String submissionId) {
    db.update("""
        INSERT INTO kiosk_inventory_movements(product_id,location_id,kind,delta,expected_count,physical_count,actor_login,submission_id)
        VALUES(?,?,'COUNT',?,?,?,?,?)
        """, product, location, (long) physical - expected, expected, physical, actor.login(), submissionId);
  }
}
