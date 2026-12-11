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
  static final int SAMPLE_MINUTES = 15;
  private static final Duration MAX_FUTURE_SKEW = Duration.ofMinutes(5);
  private static final Duration STALE_AFTER = Duration.ofMinutes(20);
  private final JdbcTemplate database;

  LocationEvidenceService(JdbcTemplate database) { this.database = database; }

  Map<String, Object> record(String promoterId, Map<String, ?> event) {
    String eventId = required(event.get("eventId"), "event ID", 36);
    String deviceId = required(event.get("deviceId"), "device ID", 120);
    long sequence = integer(event.get("sequence"), "sequence");
    if (sequence < 1) throw invalid("Sequence must be positive.");
    var existing = database.queryForList("SELECT status FROM location_events WHERE event_id=?", eventId);
    if (!existing.isEmpty()) return Map.of("eventId", eventId, "status", existing.get(0).get("status"));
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

    Map<String, Object> promoter = one("SELECT location_id,location,latitude,longitude,geofence_radius_meters AS \"radius\",CAST(shift_starts_at AS TEXT) AS \"shiftStart\",CAST(shift_ends_at AS TEXT) AS \"shiftEnd\",shift_timezone AS \"timezone\" FROM promoters WHERE id=?", promoterId);
    String status;
    Double distance = null;
    if (mocked) status = "MOCK_LOCATION";
    else if (!(promoter.get("latitude") instanceof Number kioskLat) || !(promoter.get("longitude") instanceof Number kioskLon)) status = "LOCATION_UNCONFIGURED";
    else {
      distance = distanceMeters(kioskLat.doubleValue(), kioskLon.doubleValue(), latitude, longitude);
      ZoneId zone = zone(promoter.get("timezone"));
      LocalDateTime localCapture = capturedInstant.atZone(zone).toLocalDateTime();
      if (!withinShift(localCapture, time(promoter.get("shiftStart")), time(promoter.get("shiftEnd")))) status = "OUTSIDE_SHIFT";
      else if (accuracy > ((Number) promoter.get("radius")).doubleValue()) status = "LOW_ACCURACY";
      else if (distance > ((Number) promoter.get("radius")).doubleValue()) status = "OUTSIDE_GEOFENCE";
      else status = "WITHIN_GEOFENCE";
    }
    if (Boolean.FALSE.equals(event.get("trustedAccess")) && "WITHIN_GEOFENCE".equals(status)) status = "IMPORTED_UNVERIFIED";
    try {
      database.update("INSERT INTO location_events(event_id,promoter_id,captured_at,status,latitude,longitude,accuracy_meters,source,mock_location,device_id,sequence_number,distance_meters) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
          eventId, promoterId, capturedAt, status, latitude, longitude, accuracy, source, mocked, deviceId, sequence, distance);
    } catch (DuplicateKeyException duplicate) {
      return Map.of("eventId", eventId, "status", "DUPLICATE_SEQUENCE");
    }
    return Map.of("eventId", eventId, "status", status);
  }

  Map<String, Object> today(String promoterId) {
    var settings = one("SELECT location_id,target_hours,CAST(shift_starts_at AS TEXT) AS \"shiftStart\",CAST(shift_ends_at AS TEXT) AS \"shiftEnd\",shift_timezone AS \"timezone\" FROM promoters WHERE id=?", promoterId);
    ZoneId zone = zone(settings.get("timezone"));
    LocalDateTime localNow = LocalDateTime.now(zone);
    return summary(promoterId, workDate(localNow, time(settings.get("shiftStart")), time(settings.get("shiftEnd"))), settings);
  }

  List<Map<String, Object>> history(String promoterId) {
    var settings = one("SELECT location_id,target_hours,CAST(shift_starts_at AS TEXT) AS \"shiftStart\",CAST(shift_ends_at AS TEXT) AS \"shiftEnd\",shift_timezone AS \"timezone\" FROM promoters WHERE id=?", promoterId);
    ZoneId zone = zone(settings.get("timezone"));
    LocalDate today = LocalDate.now(zone);
    var dates = database.queryForList("SELECT DISTINCT captured_at FROM location_events WHERE promoter_id=? AND captured_at>=? ORDER BY captured_at DESC", promoterId, Timestamp.valueOf(today.minusDays(90).atStartOfDay().atZone(zone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime()));
    Set<LocalDate> days = new TreeSet<>(Comparator.reverseOrder());
    LocalTime shiftStart = time(settings.get("shiftStart"));
    LocalTime shiftEnd = time(settings.get("shiftEnd"));
    for (var row : dates) days.add(workDate(timestampValue(row.get("captured_at")).toInstant(ZoneOffset.UTC).atZone(zone).toLocalDateTime(), shiftStart, shiftEnd));
    return days.stream().map(day -> summary(promoterId, day, settings)).toList();
  }

  List<Map<String, Object>> adminRecords() {
    var records = new ArrayList<Map<String, Object>>();
    for (var row : database.queryForList("SELECT e.event_id,e.promoter_id,p.name AS promoter,p.location,p.shift_timezone AS \"timezone\",CAST(p.shift_starts_at AS TEXT) AS \"shiftStart\",CAST(p.shift_ends_at AS TEXT) AS \"shiftEnd\",e.captured_at,e.latitude,e.longitude,e.accuracy_meters,e.distance_meters,e.status,e.source,e.device_id,e.sequence_number FROM location_events e JOIN promoters p ON p.id=e.promoter_id WHERE e.captured_at IS NOT NULL ORDER BY e.captured_at DESC")) {
      LocalDateTime captured = timestampValue(row.get("captured_at"));
      Map<String, Object> record = new HashMap<>();
      record.put("id", "gps-" + row.get("event_id"));
      record.put("recordType", "15-minute GPS sample");
      record.put("promoter", row.get("promoter"));
      record.put("location", row.get("location"));
      ZoneId zone = zone(row.get("timezone"));
      LocalDateTime localCaptured = captured.toInstant(ZoneOffset.UTC).atZone(zone).toLocalDateTime();
      record.put("date", workDate(localCaptured, time(row.get("shiftStart")), time(row.get("shiftEnd"))).toString());
      record.put("capturedAt", localCaptured.toString().replace('T', ' '));
      record.put("latitude", row.get("latitude"));
      record.put("longitude", row.get("longitude"));
      record.put("accuracyMeters", row.get("accuracy_meters"));
      record.put("distanceMeters", row.get("distance_meters"));
      record.put("arrival", "");
      record.put("departure", "");
      record.put("reportedMinutes", 0);
      record.put("verifiedMinutes", "WITHIN_GEOFENCE".equals(row.get("status")) ? SAMPLE_MINUTES : 0);
      record.put("status", row.get("status"));
      record.put("reason", "source=" + row.get("source") + ", device=" + row.get("device_id") + ", sequence=" + row.get("sequence_number"));
      records.add(record);
    }
    return records;
  }

  private Map<String, Object> summary(String promoterId, LocalDate day, Map<String, Object> settings) {
    ZoneId zone = zone(settings.get("timezone"));
    LocalTime shiftStart = time(settings.get("shiftStart"));
    LocalTime shiftEnd = time(settings.get("shiftEnd"));
    ZonedDateTime start = day.atTime(shiftStart).atZone(zone);
    ZonedDateTime end = day.atTime(shiftEnd).atZone(zone);
    if (!shiftEnd.isAfter(shiftStart)) end = end.plusDays(1);
    LocalDateTime fromUtc = start.withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    LocalDateTime untilUtc = end.withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    var samples = database.queryForList("SELECT captured_at,status FROM location_events WHERE promoter_id=? AND captured_at>=? AND captured_at<? ORDER BY captured_at", promoterId, Timestamp.valueOf(fromUtc), Timestamp.valueOf(untilUtc));
    Set<Long> validSlots = new HashSet<>();
    String lastStatus = samples.isEmpty() ? "NOT_STARTED" : "UNVERIFIED";
    Instant first = null;
    Instant last = null;
    for (var sample : samples) {
      String status = Objects.toString(sample.get("status"), "UNVERIFIED");
      lastStatus = status;
      if (!"WITHIN_GEOFENCE".equals(status)) continue;
      Instant instant = timestampValue(sample.get("captured_at")).toInstant(ZoneOffset.UTC);
      long minute = Duration.between(start.toInstant(), instant).toMinutes();
      if (minute < 0) continue;
      validSlots.add(minute / SAMPLE_MINUTES);
      if (first == null || instant.isBefore(first)) first = instant;
      if (last == null || instant.isAfter(last)) last = instant;
    }
    int scheduledMinutes = (int) Duration.between(start, end).toMinutes();
    int expected = Math.min(scheduledMinutes, Math.max(0, ((Number) settings.get("target_hours")).intValue() * 60));
    int verified = Math.min(expected, validSlots.size() * SAMPLE_MINUTES);
    Instant now = Instant.now();
    if (last != null && now.isAfter(last.plus(STALE_AFTER)) && now.isBefore(end.toInstant())) lastStatus = "LOCATION_STALE";
    String dailyStatus = verified > 0 ? "PRESENT" : samples.isEmpty() ? "NOT_STARTED" : "UNVERIFIED";
    Map<String, Object> result = new HashMap<>();
    result.put("date", day.toString());
    result.put("dailyStatus", dailyStatus);
    result.put("presenceStatus", lastStatus);
    result.put("firstArrival", first == null ? "" : first.toString());
    result.put("lastDeparture", last == null ? "" : last.toString());
    result.put("shiftStart", start.toInstant().toString());
    result.put("shiftEnd", end.toInstant().toString());
    result.put("verifiedSeconds", verified * 60);
    result.put("achievementPercent", expected == 0 ? 0 : Math.min(100.0, verified * 100.0 / expected));
    result.put("locationId", settings.get("location_id"));
    result.put("expectedMinutes", expected);
    result.put("sampleCount", samples.size());
    return result;
  }

  static ZoneId zone(Object raw) {
    try { return ZoneId.of(Objects.toString(raw, "Asia/Kolkata")); }
    catch (DateTimeException invalid) { return ZoneId.of("Asia/Kolkata"); }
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
    try { return raw instanceof Number number ? number.longValue() : Long.parseLong(Objects.toString(raw)); }
    catch (NumberFormatException error) { throw invalid("A numeric " + label + " is required."); }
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
