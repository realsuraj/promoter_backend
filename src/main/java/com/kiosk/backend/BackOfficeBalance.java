package com.kiosk.backend;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;

record BackOfficeBalance(int boxes, int pcs) {
  static BackOfficeBalance read(JdbcTemplate db, String locationId, String productId) {
    return db.query("SELECT cartons,pcs FROM back_office_location_stock WHERE location_id=? AND product_id=?",
        (row, index) -> new BackOfficeBalance(row.getInt("cartons"), row.getInt("pcs")), locationId, productId)
        .stream().findFirst().orElse(new BackOfficeBalance(0, 0));
  }

  // Callers hold the product row lock when replacing an office balance.
  void save(JdbcTemplate db, String locationId, String productId, BackOfficeBalance previous) {
    if (boxes == 0 && pcs == 0) {
      db.update("DELETE FROM back_office_location_stock WHERE location_id=? AND product_id=?", locationId, productId);
    } else if (previous.boxes == 0 && previous.pcs == 0) {
      db.update("INSERT INTO back_office_location_stock(location_id,product_id,cartons,pcs) VALUES(?,?,?,?)",
          locationId, productId, boxes, pcs);
    } else {
      db.update("UPDATE back_office_location_stock SET cartons=?,pcs=? WHERE location_id=? AND product_id=?",
          boxes, pcs, locationId, productId);
    }
  }

  Map<String, Integer> auditFields() { return Map.of("boxes", boxes, "pcs", pcs); }
}
