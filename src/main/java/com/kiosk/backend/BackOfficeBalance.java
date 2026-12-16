package com.kiosk.backend;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;

record BackOfficeBalance(int boxes, int looseMinis) {
  static BackOfficeBalance read(JdbcTemplate db, String locationId, String productId) {
    return db.query("SELECT boxes,loose_minis FROM back_office_location_stock WHERE location_id=? AND product_id=?",
        (row, index) -> new BackOfficeBalance(row.getInt("boxes"), row.getInt("loose_minis")), locationId, productId)
        .stream().findFirst().orElse(new BackOfficeBalance(0, 0));
  }

  // Callers hold the product row lock when replacing an office balance.
  void save(JdbcTemplate db, String locationId, String productId, BackOfficeBalance previous) {
    if (boxes == 0 && looseMinis == 0) {
      db.update("DELETE FROM back_office_location_stock WHERE location_id=? AND product_id=?", locationId, productId);
    } else if (previous.boxes == 0 && previous.looseMinis == 0) {
      db.update("INSERT INTO back_office_location_stock(location_id,product_id,boxes,loose_minis) VALUES(?,?,?,?)",
          locationId, productId, boxes, looseMinis);
    } else {
      db.update("UPDATE back_office_location_stock SET boxes=?,loose_minis=? WHERE location_id=? AND product_id=?",
          boxes, looseMinis, locationId, productId);
    }
  }

  Map<String, Integer> auditFields() { return Map.of("boxes", boxes, "looseMinis", looseMinis); }
}
