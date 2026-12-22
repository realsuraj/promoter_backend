package com.kiosk.backend;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
class PromoterBreaksController {
  private static final String OPEN_PUNCH = """
      promoter_id=? AND source_presence_id=? AND deleted_at IS NULL
      AND checked_out_at IS NULL AND attendance_day_id IS NOT NULL
      AND (checked_in_at AT TIME ZONE 'UTC') <= clock_timestamp()
      AND ((checked_in_at + interval '24 hours') AT TIME ZONE 'UTC') > clock_timestamp()
      """;
  private final JdbcTemplate db;

  PromoterBreaksController(JdbcTemplate db) { this.db = db; }

  record BreakType(UUID id, String label, boolean active, boolean allowed, int durationMinutes) {}
  record BreakEntry(UUID id, String label, OffsetDateTime startedAt, OffsetDateTime endedAt, long durationSeconds,
                    Integer plannedMinutes) {}
  record BreakStatus(boolean punchSynced, List<BreakType> types, BreakEntry activeBreak) {}
  record StartBreak(String presenceId, UUID typeId, UUID requestId) {}
  record TypeSettings(String label, Boolean active, Integer durationMinutes) {}
  record PromoterTypeSettings(Boolean allowed) {}
  record ReportRow(String promoterId, String promoter, String employeeCode, String kiosk,
                   LocalDate workDate, String timezone, BreakEntry entry) {}

  @GetMapping("/promoter/breaks")
  BreakStatus status(HttpServletRequest request, @RequestParam String presenceId) {
    return status(promoter(request), presenceId);
  }

  @Transactional
  @PostMapping("/promoter/breaks")
  BreakStatus start(HttpServletRequest request, @RequestBody StartBreak input) {
    String promoter = promoter(request);
    if (input.presenceId() == null || input.presenceId().isBlank() || input.presenceId().length() > 120
        || input.typeId() == null || input.requestId() == null)
      throw invalid("Choose a break type and provide the current punch.");
    db.queryForList("SELECT id FROM operations.promoters WHERE id=? FOR UPDATE", String.class, promoter);
    var reports = db.queryForList("SELECT id FROM operations.presence_reports WHERE " + OPEN_PUNCH + " FOR UPDATE",
        String.class, promoter, input.presenceId());
    if (reports.isEmpty()) throw conflict("Sync your punch-in before starting a break.");
    String reportId = reports.get(0);
    var retries = db.queryForList("""
        SELECT id FROM operations.promoter_breaks WHERE id=? AND presence_report_id=? AND break_type_id=?
        """, UUID.class, input.requestId(), reportId, input.typeId());
    if (!retries.isEmpty()) return status(promoter, input.presenceId());
    db.update("""
        UPDATE operations.promoter_breaks b
        SET ended_at=GREATEST(b.started_at, (r.checked_in_at + interval '24 hours') AT TIME ZONE 'UTC')
        FROM operations.presence_reports r
        WHERE b.promoter_id=? AND b.presence_report_id=r.id AND b.ended_at IS NULL
          AND ((r.checked_in_at + interval '24 hours') AT TIME ZONE 'UTC') <= clock_timestamp()
        """, promoter);
    try {
      int inserted = db.update("""
          INSERT INTO operations.promoter_breaks
            (id,presence_report_id,promoter_id,break_type_id,break_label,started_at,planned_minutes)
          SELECT ?, ?, ?, t.id, t.label, clock_timestamp(), t.duration_minutes
          FROM operations.break_types t WHERE t.id=? AND t.active
          AND NOT EXISTS (SELECT 1 FROM operations.promoter_disabled_break_types d
                          WHERE d.break_type_id=t.id AND d.promoter_id=?)
          """, input.requestId(), reportId, promoter, input.typeId(), promoter);
      if (inserted == 0) throw conflict("This break type is no longer available.");
    } catch (DuplicateKeyException duplicate) {
      throw conflict("You already have a break in progress. End it before starting another.");
    }
    return status(promoter, input.presenceId());
  }

  @Transactional
  @PostMapping("/promoter/breaks/{id}/end")
  BreakStatus end(HttpServletRequest request, @PathVariable UUID id) {
    String promoter = promoter(request);
    // Take the same punch lock as start and punch-out before updating its break.
    var punches = db.queryForList("""
        SELECT r.source_presence_id FROM operations.presence_reports r
        JOIN operations.promoter_breaks b ON b.presence_report_id=r.id
        WHERE b.id=? AND b.promoter_id=? AND r.deleted_at IS NULL FOR UPDATE OF r
        """, String.class, id, promoter);
    if (punches.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Break not found.");
    db.update("""
        UPDATE operations.promoter_breaks b
        SET ended_at=GREATEST(b.started_at, LEAST(clock_timestamp(),
          (r.checked_in_at + interval '24 hours') AT TIME ZONE 'UTC', r.checked_out_at AT TIME ZONE 'UTC'))
        FROM operations.presence_reports r
        WHERE b.id=? AND b.presence_report_id=r.id AND b.ended_at IS NULL
        """, id);
    return status(promoter, punches.get(0));
  }

  private BreakStatus status(String promoter, String presenceId) {
    var punches = db.queryForList("SELECT id FROM operations.presence_reports WHERE " + OPEN_PUNCH,
        String.class, promoter, presenceId);
    if (punches.isEmpty()) return new BreakStatus(false, List.of(), null);
    var active = db.query("""
        SELECT id,break_label,started_at,ended_at,planned_minutes,
               floor(extract(epoch FROM (statement_timestamp()-started_at))) AS duration_seconds
        FROM operations.promoter_breaks WHERE presence_report_id=? AND ended_at IS NULL
        """, (row, index) -> entry(row), punches.get(0));
    var available = types(promoter).stream().filter(type -> type.active() && type.allowed()).toList();
    return new BreakStatus(true, available, active.isEmpty() ? null : active.get(0));
  }

  @GetMapping("/admin/break-types")
  List<BreakType> adminTypes(HttpServletRequest request, @RequestParam(required=false) String promoterId) {
    requireManager(request);
    return types(promoterId);
  }

  private List<BreakType> types(String promoterId) {
    return db.query("""
        SELECT t.id,t.label,t.active,t.duration_minutes,d.promoter_id IS NULL AS allowed
        FROM operations.break_types t LEFT JOIN operations.promoter_disabled_break_types d
          ON d.break_type_id=t.id AND d.promoter_id=?
        ORDER BY lower(t.label),t.id
        """, (row, index) -> new BreakType(row.getObject("id", UUID.class), row.getString("label"),
        row.getBoolean("active"), row.getBoolean("allowed"), row.getInt("duration_minutes")), promoterId);
  }

  @PostMapping("/admin/break-types")
  BreakType createType(HttpServletRequest request, @RequestBody TypeSettings settings) {
    requireManager(request);
    UUID id = UUID.randomUUID();
    String label = label(settings);
    boolean active = settings.active() == null || settings.active();
    Integer minutes = durationMinutes(settings);
    try {
      int savedMinutes = db.queryForObject("""
          INSERT INTO operations.break_types (id,label,active,duration_minutes)
          VALUES (?,?,?,COALESCE(?,15)) RETURNING duration_minutes
          """, Integer.class, id, label, active, minutes);
      return new BreakType(id, label, active, true, savedMinutes);
    } catch (DuplicateKeyException duplicate) {
      throw conflict("A break type already uses this name.");
    }
  }

  @PutMapping("/admin/break-types/{id}")
  BreakType updateType(HttpServletRequest request, @PathVariable UUID id, @RequestBody TypeSettings settings) {
    requireManager(request);
    String label = label(settings);
    if (settings.active() == null) throw invalid("Choose whether this break type is available.");
    Integer minutes = durationMinutes(settings);
    try {
      var saved = db.queryForList("""
          UPDATE operations.break_types SET label=?,active=?,duration_minutes=COALESCE(?,duration_minutes)
          WHERE id=? RETURNING duration_minutes
          """, Integer.class, label, settings.active(), minutes, id);
      if (saved.isEmpty())
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Break type not found.");
      return new BreakType(id, label, settings.active(), true, saved.get(0));
    } catch (DuplicateKeyException duplicate) {
      throw conflict("A break type already uses this name.");
    }
  }

  @PutMapping("/admin/promoters/{promoterId}/break-types/{typeId}")
  void configurePromoter(HttpServletRequest request, @PathVariable String promoterId, @PathVariable UUID typeId,
                         @RequestBody PromoterTypeSettings settings) {
    requireManager(request);
    if (settings.allowed() == null) throw invalid("Choose whether this promoter can take this break.");
    if (settings.allowed()) {
      db.update("DELETE FROM operations.promoter_disabled_break_types WHERE promoter_id=? AND break_type_id=?",
          promoterId, typeId);
    } else {
      db.update("""
          INSERT INTO operations.promoter_disabled_break_types (promoter_id,break_type_id)
          SELECT p.id,t.id FROM operations.promoters p CROSS JOIN operations.break_types t
          WHERE p.id=? AND t.id=? ON CONFLICT DO NOTHING
          """, promoterId, typeId);
    }
  }

  @GetMapping("/admin/breaks")
  List<ReportRow> report(HttpServletRequest request,
      @RequestParam @DateTimeFormat(iso=DateTimeFormat.ISO.DATE) LocalDate from,
      @RequestParam @DateTimeFormat(iso=DateTimeFormat.ISO.DATE) LocalDate to,
      @RequestParam(required=false) String promoterId) {
    requireManager(request);
    long days = ChronoUnit.DAYS.between(from, to);
    if (days < 0 || days >= 93) throw invalid("Choose a date range of up to 93 days.");
    var args = new java.util.ArrayList<Object>(List.of(from, to));
    String filter = "";
    if (promoterId != null && !promoterId.isBlank()) {
      filter = " AND d.promoter_id=?";
      args.add(promoterId);
    }
    return db.query("""
        WITH report AS (
          SELECT b.id,b.break_label,b.started_at,b.planned_minutes,
                 COALESCE(b.ended_at, CASE WHEN expiry.at <= statement_timestamp() THEN expiry.at END) AS ended_at,
                 d.work_date,d.timezone,p.id AS promoter_id,p.name,p.employee_code,
                 COALESCE(l.name,r.location_name) AS location_name
          FROM operations.attendance_days d
          JOIN operations.presence_reports r ON r.attendance_day_id=d.id AND r.deleted_at IS NULL
          JOIN operations.promoter_breaks b ON b.presence_report_id=r.id
          JOIN operations.promoters p ON p.id=b.promoter_id
          LEFT JOIN operations.locations l ON l.id=r.location_id
          CROSS JOIN LATERAL (SELECT (r.checked_in_at + interval '24 hours') AT TIME ZONE 'UTC' AS at) expiry
          WHERE d.work_date BETWEEN ? AND ?
        """ + filter + """
        )
        SELECT *, floor(extract(epoch FROM (COALESCE(ended_at,statement_timestamp())-started_at))) AS duration_seconds
        FROM report ORDER BY work_date DESC,started_at DESC,id
        """, (row, index) -> new ReportRow(row.getString("promoter_id"), row.getString("name"),
        row.getString("employee_code"), row.getString("location_name"), row.getObject("work_date", LocalDate.class),
        row.getString("timezone"), entry(row)), args.toArray());
  }

  private static BreakEntry entry(java.sql.ResultSet row) throws java.sql.SQLException {
    var started = row.getObject("started_at", OffsetDateTime.class).withOffsetSameInstant(ZoneOffset.UTC);
    var ended = row.getObject("ended_at", OffsetDateTime.class);
    return new BreakEntry(row.getObject("id", UUID.class), row.getString("break_label"), started,
        ended == null ? null : ended.withOffsetSameInstant(ZoneOffset.UTC), Math.max(0, row.getLong("duration_seconds")),
        row.getObject("planned_minutes", Integer.class));
  }

  private static Integer durationMinutes(TypeSettings settings) {
    Integer minutes = settings.durationMinutes();
    if (minutes != null && (minutes < 1 || minutes > 1439))
      throw invalid("Enter a break duration from 1 minute to 23 hours 59 minutes.");
    return minutes;
  }

  private static String label(TypeSettings settings) {
    String label = settings.label() == null ? "" : settings.label().strip();
    if (label.isEmpty() || label.length() > 80) throw invalid("Enter a break name of 1 to 80 characters.");
    return label;
  }

  private static String promoter(HttpServletRequest request) {
    if (request.getAttribute("principal") instanceof Principal user && "PROMOTER".equals(user.role()))
      return user.promoterId();
    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Promoter access is required.");
  }

  private static void requireManager(HttpServletRequest request) {
    if (!(request.getAttribute("principal") instanceof Principal user) || !AccessRoles.isPromoterManager(user.role()))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Promoter manager access is required.");
  }

  private static ResponseStatusException invalid(String message) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
  }

  private static ResponseStatusException conflict(String message) {
    return new ResponseStatusException(HttpStatus.CONFLICT, message);
  }
}
