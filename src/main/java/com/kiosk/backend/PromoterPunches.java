package com.kiosk.backend;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import java.sql.Timestamp;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;

/** Records device punches using the same identity as CSV imports. */
final class PromoterPunches {
  private static final ObjectMapper JSON=new ObjectMapper();
  private final JdbcTemplate db;

  PromoterPunches(JdbcTemplate db) { this.db=db; }

  boolean save(String promoter,Map<String,String> punch) {
    String source=punch.get("presenceId"),location=punch.get("locationId"),access=punch.get("accessId");
    if (source==null || source.isBlank() || source.length()>120 || location==null || location.isBlank() || location.length()>80 ||
        (access!=null && access.length()>36)) return false;
    String checkedOut=punch.get("checkedOutAt");
    LocalDateTime in=parse(punch.get("checkedInAt")),out=parse(checkedOut);
    LocalDateTime latest=LocalDateTime.now(ZoneOffset.UTC).plusMinutes(5);
    if (in==null || in.isAfter(latest) ||
        (checkedOut!=null && (out==null || !out.isAfter(in) || out.isAfter(latest)))) return false;

    var existing=db.queryForList("""
        SELECT location_id,access_id,checked_in_at,checked_out_at,deleted_at
        FROM presence_reports WHERE promoter_id=? AND source_presence_id=?
        """,promoter,source);
    if (!existing.isEmpty()) {
      var saved=existing.get(0);
      if (!location.equals(saved.get("location_id")) || !Objects.equals(access,saved.get("access_id")) ||
          !in.equals(((Timestamp)saved.get("checked_in_at")).toLocalDateTime())) return false;
      if (saved.get("deleted_at")!=null || out==null) return true;
      if (saved.get("checked_out_at") instanceof Timestamp recorded) return out.equals(recorded.toLocalDateTime());
      return db.update("""
          UPDATE presence_reports SET checked_out_at=? WHERE promoter_id=? AND source_presence_id=?
          AND checked_out_at IS NULL AND deleted_at IS NULL
          """,out,promoter,source)==1;
    }

    Map<String,Object> assignment=assignment(promoter,access);
    if (assignment==null) return false;
    var days=db.queryForList("""
        SELECT d.id,d.location_name FROM location_events e JOIN attendance_days d ON d.id=e.attendance_day_id
        WHERE e.promoter_id=? AND e.location_id=? AND e.punched_at BETWEEN ? AND ? AND e.deleted_at IS NULL
        ORDER BY e.captured_at LIMIT 1
        """,promoter,location,in,in.plusNanos(1_000_000));
    String day;
    Object name;
    if (days.isEmpty()) {
      if (!location.equals(assignment.get("location_id"))) return false;
      day=new AttendanceDayRepository(db).ensure(promoter,in.toInstant(ZoneOffset.UTC),assignment);
      name=assignment.get("location");
    } else {
      day=days.get(0).get("id").toString();
      name=days.get(0).get("location_name");
    }
    if (name==null) return false;
    if(new AttendanceDayRepository(db).resetSince(day,in)) return true;
    return db.update("""
        INSERT INTO presence_reports(id,source_presence_id,access_id,promoter_id,location_id,location_name,checked_in_at,checked_out_at,attendance_day_id)
        VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
        """,UUID.randomUUID().toString(),source,access,promoter,location,name,in,out,day)==1;
  }

  private Map<String,Object> assignment(String promoter,String access) {
    if (access!=null) {
      var issued=db.queryForList("SELECT profile_json FROM issued_access WHERE id=? AND promoter_id=?",access,promoter);
      if (issued.isEmpty()) return null;
      try {
        return AttendanceDayRepository.issued(JSON.readValue(issued.get(0).get("profile_json").toString(),
            new TypeReference<Map<String,Object>>() {}));
      } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) { return null; }
    }
    var profiles=db.queryForList("""
        SELECT location_id,location,target_hours,shift_timezone AS "timezone",presence_interval_minutes,
               CAST(shift_starts_at AS TEXT) AS "shiftStart",CAST(shift_ends_at AS TEXT) AS "shiftEnd"
        FROM promoter_details WHERE id=?
        """,promoter);
    return profiles.isEmpty() ? null : profiles.get(0);
  }

  private static LocalDateTime parse(String raw) {
    if (raw==null || raw.length()>80) return null;
    try { return OffsetDateTime.parse(raw).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime().truncatedTo(ChronoUnit.MILLIS); }
    catch (DateTimeException invalid) { return null; }
  }
}
