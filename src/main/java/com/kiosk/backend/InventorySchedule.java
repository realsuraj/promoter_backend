package com.kiosk.backend;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

record InventorySchedule(String frequency, int weekday, int monthDay) {
  static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");

  static InventorySchedule read(JdbcTemplate db) {
    return db.queryForObject("SELECT frequency,weekday,month_day FROM inventory_update_policy WHERE id=1",
        (row, index) -> new InventorySchedule(row.getString(1), row.getInt(2), row.getInt(3)));
  }

  boolean allows(LocalDate date) {
    return switch (frequency) {
      case "WEEKLY" -> date.getDayOfWeek().getValue() == weekday;
      case "MONTHLY" -> date.getDayOfMonth() == Math.min(monthDay, date.lengthOfMonth());
      default -> true;
    };
  }

  LocalDate nextAllowed(LocalDate date) {
    while (!allows(date)) date = date.plusDays(1);
    return date;
  }

  Map<String, Object> view(LocalDate today) {
    return Map.of("frequency", frequency, "weekday", weekday, "monthDay", monthDay,
        "canUpdate", allows(today), "nextUpdateDate", nextAllowed(today).toString(), "timeZone", ZONE.getId());
  }
}
