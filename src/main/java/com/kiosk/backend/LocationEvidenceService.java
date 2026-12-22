package com.kiosk.backend;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;

@Service
class LocationEvidenceService {
  static final int DEFAULT_PRESENCE_INTERVAL = 15;
  static final Set<Integer> PRESENCE_INTERVALS = Set.of(1,5,10,15,30);
  static final String DEVICE_KIOSK_REPORTED = "DEVICE_KIOSK_REPORTED";
  private static final Duration MAX_FUTURE_SKEW = Duration.ofMinutes(5);
  private final JdbcTemplate database;

  LocationEvidenceService(JdbcTemplate database) { this.database = database; }

  boolean reportIssue(String promoterId,String presenceId,String status) {
    // Older clients omit the punch ID. Never guess which session to update.
    if(presenceId==null || presenceId.isBlank()) return false;
    if(status==null || !Set.of("PERMISSION_REQUIRED","BACKGROUND_PERMISSION_REQUIRED","PRECISE_REQUIRED",
        "GPS_DISABLED","LOCATION_UNAVAILABLE","BACKGROUND_RESTRICTED","SERVICE_STOPPED",
        "SERVICE_START_FAILED","NOTIFICATIONS_DISABLED","SAVE_FAILED","UPLOAD_FAILED").contains(status))
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Unknown tracking issue");
    return database.update("""
        UPDATE presence_reports SET tracking_issue=?,tracking_issue_at=?
        WHERE promoter_id=? AND source_presence_id=? AND checked_out_at IS NULL AND deleted_at IS NULL
        """,status,LocalDateTime.now(ZoneOffset.UTC),promoterId,presenceId)==1;
  }

  List<Map<String,Object>> batch(String promoterId, List<Map<String,Object>> events) {
    var results = new ArrayList<Map<String,Object>>();
    for (var event : events) {
      if (event == null) continue;
      try {
        var result = record(promoterId,event);
        if ("DUPLICATE_SEQUENCE".equals(result.get("status"))) {
          // A parallel uploader may have committed this exact event between reads.
          var stored = database.queryForList("SELECT status FROM location_events WHERE promoter_id=? AND event_id=?",
              String.class,promoterId,event.get("eventId"));
          if (stored.isEmpty()) {
            results.add(Map.of("eventId",event.get("eventId"),"error","DUPLICATE_SEQUENCE"));
            continue;
          }
          result = Map.of("eventId",event.get("eventId"),"status",stored.get(0));
        }
        results.add(result);
      } catch (ResponseStatusException ex) {
        if (ex.getStatusCode().value()!=400) throw ex;
        // Never acknowledge rejected data, even to older clients.
        results.add(Map.of("eventId",Objects.toString(event.get("eventId"),""),"error","INVALID_SAMPLE"));
      }
    }
    return results;
  }

  Map<String,Object> record(String promoterId,Map<String,?> event) { return record(promoterId,event,null,false); }

  Map<String, Object> record(String promoterId, Map<String, ?> event,Map<String,Object> issued) {
    return record(promoterId,event,issued,true);
  }

  private Map<String,Object> record(String promoterId,Map<String,?> event,Map<String,Object> issued,boolean imported) {
    String eventId = required(event.get("eventId"), "event ID", 36);
    String deviceId = required(event.get("deviceId"), "device ID", 120);
    long sequence = integer(event.get("sequence"), "sequence");
    if (sequence < 1) throw invalid("Sequence must be positive.");
    var existing = database.queryForList("SELECT promoter_id,status,deleted_at FROM location_events WHERE event_id=?", eventId);
    if (!existing.isEmpty()) {
      if (!promoterId.equals(existing.get(0).get("promoter_id"))) throw invalid("Event ID belongs to another promoter.");
      if(!imported && existing.get(0).get("deleted_at")!=null)
        return Map.of("eventId",eventId,"status","ATTENDANCE_DELETED");
      if (event.get("punchedAt") != null) savePunchTime(promoterId,event);
      boolean enriched = applyDeviceKiosk(promoterId,eventId,event.get("targetLocation"));
      return Map.of("eventId",eventId,"status",enriched ? DEVICE_KIOSK_REPORTED : existing.get(0).get("status"));
    }
    var reused = database.queryForList("SELECT event_id,status FROM location_events WHERE promoter_id=? AND device_id=? AND sequence_number=?", promoterId, deviceId, sequence);
    if (!reused.isEmpty()) return Map.of("eventId", eventId, "status", "DUPLICATE_SEQUENCE");

    double latitude = number(event.get("latitude"), "latitude");
    double longitude = number(event.get("longitude"), "longitude");
    double accuracy = number(event.get("accuracyMeters"), "accuracy");
    if (latitude < -90 || latitude > 90 || longitude < -180 || longitude > 180 || accuracy <= 0 || accuracy > 10000) {
      throw invalid("Location coordinates or accuracy are outside valid ranges.");
    }
    String source = required(event.get("source"), "location source", 30);
    boolean mocked = Boolean.TRUE.equals(event.get("mockLocation")) || "true".equalsIgnoreCase(Objects.toString(event.get("mockLocation"), "false"));
    LocalDateTime capturedAt = timestamp(event.get("capturedAt"));
    Instant capturedInstant = capturedAt.toInstant(ZoneOffset.UTC);
    if (capturedInstant.isAfter(Instant.now().plus(MAX_FUTURE_SKEW))) throw invalid("Location sample time is in the future.");

    Map<String, Object> promoter = one("""
        SELECT location_id,location,target_hours,latitude,longitude,geofence_radius_meters AS "radius",
               CAST(shift_starts_at AS TEXT) AS "shiftStart",CAST(shift_ends_at AS TEXT) AS "shiftEnd",
               shift_timezone AS "timezone",presence_interval_minutes FROM promoter_details WHERE id=?
        """, promoterId);
    if(issued!=null) {
      var snapshot=AttendanceDayRepository.issued(issued);
      snapshot.put("latitude",issued.get("latitude"));snapshot.put("longitude",issued.get("longitude"));
      snapshot.put("radius",issued.getOrDefault("geofenceRadiusMeters",10));
      promoter=snapshot;
    }
    String status;
    Double distance = null;
    if (mocked) status = "MOCK_LOCATION";
    else if (event.get("locationId")!=null && !Objects.equals(event.get("locationId"),promoter.get("location_id"))) status="LOCATION_ASSIGNMENT_CHANGED";
    else if (!(promoter.get("latitude") instanceof Number kioskLat) || !(promoter.get("longitude") instanceof Number kioskLon)) {
      distance = deviceKioskDistance(event.get("targetLocation"),promoter.get("location_id"),capturedAt,latitude,longitude);
      status = distance == null ? "LOCATION_UNCONFIGURED" : DEVICE_KIOSK_REPORTED;
    }
    else {
      distance = distanceMeters(kioskLat.doubleValue(), kioskLon.doubleValue(), latitude, longitude);
      if (distance > ((Number) promoter.get("radius")).doubleValue()) status = "OUTSIDE_GEOFENCE";
      else status = "WITHIN_GEOFENCE";
    }
    LocalDateTime punchedAt = event.get("punchedAt") == null ? null : validatedPunchTime(event.get("punchedAt"),capturedAt);
    Instant workDayAt = punchedAt == null ? capturedInstant : punchedAt.toInstant(ZoneOffset.UTC);
    String attendanceDay=new AttendanceDayRepository(database).ensure(promoterId,workDayAt,promoter);
    if(!imported && new AttendanceDayRepository(database).resetSince(attendanceDay,punchedAt==null ? capturedAt : punchedAt))
      return Map.of("eventId",eventId,"status","ATTENDANCE_DELETED");
    if(issued!=null && event.get("attendanceDayId")!=null && !attendanceDay.equals(event.get("attendanceDayId")))
      throw invalid("GPS event does not match its attendance day.");
    try {
      int inserted=database.update("INSERT INTO location_events(event_id,promoter_id,captured_at,status,latitude,longitude,accuracy_meters,source,mock_location,device_id,sequence_number,distance_meters,location_id,location_name,shift_starts_at,shift_ends_at,shift_timezone,target_minutes,attendance_day_id,punched_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING",
          eventId, promoterId, capturedAt, status, latitude, longitude, accuracy, source, mocked, deviceId, sequence, distance,promoter.get("location_id"),promoter.get("location"),time(promoter.get("shiftStart")),time(promoter.get("shiftEnd")),zone(promoter.get("timezone")).getId(),promoter.containsKey("target_minutes") ? ((Number)promoter.get("target_minutes")).intValue() : ((Number)promoter.get("target_hours")).intValue()*60,attendanceDay,punchedAt);
      if(inserted==0) return Map.of("eventId",eventId,"status","DUPLICATE_SEQUENCE");
    } catch (DuplicateKeyException duplicate) {
      return Map.of("eventId", eventId, "status", "DUPLICATE_SEQUENCE");
    }
    return Map.of("eventId",eventId,"status",status,"attendanceDayId",attendanceDay);
  }

  boolean savePunchTime(String promoterId,Map<String,?> event) {
    String eventId=required(event.get("eventId"),"event ID",36);
    String device=required(event.get("deviceId"),"device ID",120);
    long sequence=integer(event.get("sequence"),"sequence");
    var matches=database.queryForList("""
        SELECT captured_at FROM location_events WHERE event_id=? AND promoter_id=?
        AND device_id=? AND sequence_number=? AND punched_at IS NULL AND deleted_at IS NULL
        """,eventId,promoterId,device,sequence);
    if(matches.isEmpty()) return false;
    var punchedAt=validatedPunchTime(event.get("punchedAt"),timestampValue(matches.get(0).get("captured_at")));
    return database.update("""
        UPDATE location_events SET punched_at=? WHERE event_id=? AND promoter_id=?
        AND device_id=? AND sequence_number=? AND punched_at IS NULL AND deleted_at IS NULL
        """,punchedAt,eventId,promoterId,device,sequence)==1;
  }

  private static LocalDateTime validatedPunchTime(Object raw,LocalDateTime capturedAt) {
    var punchedAt=timestamp(raw);
    if(punchedAt.isAfter(capturedAt) || !capturedAt.isBefore(punchedAt.plusHours(24)))
      throw invalid("GPS sample is outside its punch session.");
    return punchedAt;
  }

  boolean applyDeviceKiosk(String promoterId,String eventId,Object target) {
    if (!(target instanceof Map<?,?>)) return false;
    var matches = database.query("""
        SELECT location_id,captured_at,latitude,longitude FROM location_events
        WHERE event_id=? AND promoter_id=? AND status='LOCATION_UNCONFIGURED' AND deleted_at IS NULL
        """, (row,index) -> deviceKioskDistance(target,row.getString("location_id"),
        row.getTimestamp("captured_at").toLocalDateTime(),row.getDouble("latitude"),row.getDouble("longitude")),
        eventId,promoterId);
    if (matches.isEmpty() || matches.get(0) == null) return false;
    return database.update("""
        UPDATE location_events SET status=?,distance_meters=?
        WHERE event_id=? AND promoter_id=? AND status='LOCATION_UNCONFIGURED' AND deleted_at IS NULL
        """,DEVICE_KIOSK_REPORTED,matches.get(0),eventId,promoterId)==1;
  }

  private static Double deviceKioskDistance(Object raw,Object location,LocalDateTime capturedAt,double latitude,double longitude) {
    if (!(raw instanceof Map<?,?> target) || location == null || !location.equals(target.get("locationId")) ||
        !"PROMOTER_DEVICE_GPS".equals(target.get("source")) ||
        !(target.get("latitude") instanceof Number lat) || !(target.get("longitude") instanceof Number lon) ||
        !(target.get("accuracyMeters") instanceof Number accuracy)) return null;
    double y = lat.doubleValue(), x = lon.doubleValue(), metres = accuracy.doubleValue();
    if (!(Math.abs(y) <= 90 && Math.abs(x) <= 180 && metres > 0 && metres <= 100)) return null;
    try {
      if (timestamp(target.get("capturedAtUtc")).isAfter(capturedAt)) return null;
    } catch (ResponseStatusException error) {
      return null;
    }
    return distanceMeters(y,x,latitude,longitude);
  }

  Map<String,Object> today(String promoterId) {
    return new AttendanceDayService(database).today(promoterId);
  }

  List<Map<String,Object>> history(String promoterId) {
    return new AttendanceDayService(database).history(promoterId);
  }

  static ZoneId zone(Object raw) {
    try { return ZoneId.of(Objects.toString(raw, "Asia/Kolkata")); }
    catch (DateTimeException invalid) { return ZoneId.of("Asia/Kolkata"); }
  }

  static int presenceInterval(Object raw) {
    return raw instanceof Number minutes && PRESENCE_INTERVALS.contains(minutes.intValue())
        ? minutes.intValue() : DEFAULT_PRESENCE_INTERVAL;
  }

  static LocalTime time(Object raw) {
    return LocalTime.parse(Objects.toString(raw, "09:00").substring(0, 5));
  }

  static boolean withinShift(LocalDateTime at, LocalTime start, LocalTime end) {
    LocalTime time = at.toLocalTime();
    if (end.isAfter(start)) return !time.isBefore(start) && time.isBefore(end);
    return !time.isBefore(start) || time.isBefore(end);
  }

  static LocalDate workDate(LocalDateTime at, LocalTime start, LocalTime end) {
    if (!end.isAfter(start) && at.toLocalTime().isBefore(end)) return at.toLocalDate().minusDays(1);
    return at.toLocalDate();
  }

  static void applyTrackingAuthorization(Map<String, Object> profile, Instant now) {
    ZoneId zone = zone(profile.get("shiftTimezone"));
    LocalTime shiftStart = time(profile.get("shiftStartsAt"));
    LocalTime shiftEnd = time(profile.get("shiftEndsAt"));
    ZonedDateTime localNow = now.atZone(zone);
    LocalDate shiftDate = localNow.toLocalDate();
    boolean active = withinShift(localNow.toLocalDateTime(), shiftStart, shiftEnd);
    if (!shiftEnd.isAfter(shiftStart) && localNow.toLocalTime().isBefore(shiftEnd)) shiftDate = shiftDate.minusDays(1);
    ZonedDateTime end = shiftDate.atTime(shiftEnd).atZone(zone);
    if (!shiftEnd.isAfter(shiftStart)) end = end.plusDays(1);
    boolean activePromoter = profile.get("status") == null || "Active".equalsIgnoreCase(Objects.toString(profile.get("status")));
    boolean configured = activePromoter && profile.get("locationId") != null && profile.get("latitude") instanceof Number && profile.get("longitude") instanceof Number;
    ZonedDateTime windowEnd=end;
    if(!windowEnd.toInstant().isAfter(now)) windowEnd=windowEnd.plusDays(1);
    LocalDate windowStartDay=windowEnd.toLocalDate();
    if(!shiftEnd.isAfter(shiftStart)) windowStartDay=windowStartDay.minusDays(1);
    profile.put("trackingWindowStart",configured ? windowStartDay.atTime(shiftStart).atZone(zone).toInstant().toString() : "");
    profile.put("trackingWindowEnd",configured ? windowEnd.toInstant().toString() : "");
    profile.put("trackingAuthorized", active && configured);
    profile.put("trackingAuthorizedUntil", active && configured ? end.toInstant().toString() : "");
    profile.put("serverTime", now.toString());
  }

  private static LocalDateTime timestamp(Object raw) {
    try { return OffsetDateTime.parse(Objects.toString(raw)).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime(); }
    catch (DateTimeException invalid) { throw invalid("Captured time must be an ISO-8601 timestamp with an offset."); }
  }

  private static LocalDateTime timestampValue(Object raw) {
    return raw instanceof Timestamp timestamp ? timestamp.toLocalDateTime() : LocalDateTime.parse(raw.toString());
  }

  private static String required(Object raw, String label, int max) {
    String value = Objects.toString(raw, "").trim();
    if (value.isEmpty() || value.length() > max) throw invalid("A valid " + label + " is required.");
    return value;
  }

  private static long integer(Object raw, String label) {
    try { return raw instanceof Number number ? new java.math.BigDecimal(number.toString()).longValueExact() : Long.parseLong(Objects.toString(raw)); }
    catch (NumberFormatException | ArithmeticException error) { throw invalid("A whole number " + label + " is required."); }
  }

  private static double number(Object raw, String label) {
    try {
      double value = raw instanceof Number number ? number.doubleValue() : Double.parseDouble(Objects.toString(raw));
      if (Double.isFinite(value)) return value;
    } catch (NumberFormatException ignored) { }
    throw invalid("A valid " + label + " is required.");
  }

  private static double distanceMeters(double lat1, double lon1, double lat2, double lon2) {
    double earth = 6_371_000;
    double phi1 = Math.toRadians(lat1), phi2 = Math.toRadians(lat2);
    double dPhi = Math.toRadians(lat2 - lat1), dLambda = Math.toRadians(lon2 - lon1);
    double a = Math.sin(dPhi / 2) * Math.sin(dPhi / 2) + Math.cos(phi1) * Math.cos(phi2) * Math.sin(dLambda / 2) * Math.sin(dLambda / 2);
    return earth * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
  }

  private Map<String, Object> one(String sql, Object... args) {
    var rows = database.queryForList(sql, args);
    if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Promoter assignment not found.");
    return rows.get(0);
  }

  private static ResponseStatusException invalid(String message) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
  }
}
