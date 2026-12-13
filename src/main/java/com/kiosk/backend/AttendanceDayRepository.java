package com.kiosk.backend;

import org.springframework.jdbc.core.JdbcTemplate;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

/** The identity and assignment of a work day are shared by online and imported evidence. */
final class AttendanceDayRepository {
  private final JdbcTemplate db;
  AttendanceDayRepository(JdbcTemplate db) { this.db=db; }

  String ensure(String promoterId,Instant at,Map<String,Object> assignment) {
    var zone=LocationEvidenceService.zone(assignment.get("timezone"));
    var starts=LocationEvidenceService.time(assignment.get("shiftStart"));
    var ends=LocationEvidenceService.time(assignment.get("shiftEnd"));
    LocalDate day=LocationEvidenceService.workDate(at.atZone(zone).toLocalDateTime(),starts,ends);
    LocalDate currentDay=LocationEvidenceService.workDate(Instant.now().atZone(zone).toLocalDateTime(),starts,ends);
    String id=promoterId+"/"+day;
    int target=assignment.get("target_minutes") instanceof Number n ? n.intValue()
        : ((Number)assignment.getOrDefault("target_hours",8)).intValue()*60;
    db.update("""
        INSERT INTO attendance_days(id,promoter_id,work_date,location_id,location_name,timezone,shift_start,shift_end,target_minutes,presence_interval_minutes)
        SELECT ?,?,?,?,?,?,?,?,?,CASE WHEN ? THEN p.presence_interval_minutes ELSE ? END
        FROM promoters p WHERE p.id=? ON CONFLICT DO NOTHING
        """,id,promoterId,java.sql.Date.valueOf(day),assignment.get("location_id"),assignment.get("location"),zone.getId(),
        Timestamp.valueOf(day.atTime(starts).atZone(zone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime()),
        Timestamp.valueOf((ends.isAfter(starts) ? day : day.plusDays(1)).atTime(ends).atZone(zone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime()),
        target,day.equals(currentDay),LocationEvidenceService.presenceInterval(assignment.get("presence_interval_minutes")),promoterId);
    return id;
  }

  void updateCadence(String promoterId,LocalDate day,int intervalMinutes) {
    db.update("""
        UPDATE attendance_days SET presence_interval_minutes=?
        WHERE promoter_id=? AND work_date=? AND presence_interval_minutes<>?
        """,intervalMinutes,promoterId,java.sql.Date.valueOf(day),intervalMinutes);
  }

  static Map<String,Object> issued(Map<String,Object> profile) {
    var result=new HashMap<String,Object>();
    result.put("location_id",profile.get("locationId"));result.put("location",profile.get("locationName"));
    result.put("timezone",profile.getOrDefault("shiftTimezone","Asia/Kolkata"));
    result.put("shiftStart",profile.getOrDefault("shiftStartsAt","09:00"));
    result.put("shiftEnd",profile.getOrDefault("shiftEndsAt","17:00"));
    result.put("target_minutes",profile.getOrDefault("expectedMinutes",480));
    result.put("presence_interval_minutes",LocationEvidenceService.presenceInterval(profile.get("presenceIntervalMinutes")));
    return result;
  }
}
