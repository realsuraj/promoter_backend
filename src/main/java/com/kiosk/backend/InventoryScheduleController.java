package com.kiosk.backend;

import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/admin/settings/inventory-schedule")
class InventoryScheduleController {
  private final JdbcTemplate db;

  InventoryScheduleController(JdbcTemplate db) { this.db = db; }

  record Update(String frequency, Integer weekday, Integer monthDay) {}

  @GetMapping
  Map<String, Object> get(HttpServletRequest request) {
    NotificationSettingsController.requireSuperAdmin(request);
    return InventorySchedule.read(db).view(LocalDate.now(InventorySchedule.ZONE));
  }

  @PutMapping
  @Transactional
  Map<String, Object> save(HttpServletRequest request, @RequestBody Update body) {
    NotificationSettingsController.requireSuperAdmin(request);
    if (body.frequency() == null || !Set.of("DAILY", "WEEKLY", "MONTHLY").contains(body.frequency()) ||
        body.weekday() == null || body.weekday() < 1 || body.weekday() > 7 ||
        body.monthDay() == null || body.monthDay() < 1 || body.monthDay() > 31)
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Select a valid inventory update schedule.");
    db.update("UPDATE inventory_update_policy SET frequency=?,weekday=?,month_day=?,monday_only=? WHERE id=1",
        body.frequency(), body.weekday(), body.monthDay(), "WEEKLY".equals(body.frequency()) && body.weekday() == 1);
    return get(request);
  }
}
