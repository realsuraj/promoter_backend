package com.kiosk.backend;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

/** One daily result computed from immutable GPS evidence, with no duplicate totals table. */
final class AttendanceDayService {
  private static final Duration PUNCH_LIMIT = Duration.ofHours(24);
  private final JdbcTemplate db;
  private final Clock clock;
  AttendanceDayService(JdbcTemplate db) { this(db,Clock.systemUTC()); }
  AttendanceDayService(JdbcTemplate db,Clock clock) { this.db=db; this.clock=clock; }
  private record Key(String promoter,LocalDate date) {}
  private enum OvertimeCredit { NONE, VERIFIED, UNVERIFIED }

  List<Map<String,Object>> days(LocalDate from,LocalDate to,String promoterId) {
    return load(from,to,promoterId,false);
  }

  Map<String,Object> detail(String promoterId,LocalDate day) {
    return load(day,day,promoterId,true).stream().findFirst()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,"No attendance recorded for this work date."));
  }

  record DeletedEvidence(int gpsFixes,int punches) {}

  DeletedEvidence deleteEvidence(String promoterId,LocalDate date) {
    var dayIds=db.queryForList("SELECT id FROM attendance_days WHERE promoter_id=? AND work_date=? FOR UPDATE",
        String.class,promoterId,java.sql.Date.valueOf(date));
    if(dayIds.isEmpty()) return new DeletedEvidence(0,0);
    String dayId=dayIds.get(0);
    var deletedAt=Timestamp.valueOf(LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC));
    int fixes=db.update("UPDATE location_events SET deleted_at=? WHERE attendance_day_id=? AND deleted_at IS NULL",deletedAt,dayId);
    int punches=db.update("UPDATE presence_reports SET deleted_at=? WHERE attendance_day_id=? AND deleted_at IS NULL",deletedAt,dayId);
    return new DeletedEvidence(fixes,punches);
  }

  Map<String,Object> today(String promoterId) {
    var profile=profile(promoterId);
    var now=clock.instant().atZone(LocationEvidenceService.zone(profile.get("shift_timezone")));
    LocalDate day=LocationEvidenceService.workDate(now.toLocalDateTime(),
        LocationEvidenceService.time(profile.get("shift_starts_at")),LocationEvidenceService.time(profile.get("shift_ends_at")));
    return days(day,day,promoterId).stream().findFirst()
        .orElseGet(() -> summarize(new Key(promoterId,day),profile,List.of(),List.of(),false));
  }

  List<Map<String,Object>> history(String promoterId) {
    var profile=profile(promoterId);
    LocalDate today=LocalDate.ofInstant(clock.instant(),LocationEvidenceService.zone(profile.get("shift_timezone")));
    return days(today.minusDays(89),today,promoterId);
  }

  private Map<String,Object> profile(String id) {
    var rows=db.queryForList("SELECT * FROM promoter_details WHERE id=?",id);
    if(rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Promoter not found.");
    return rows.get(0);
  }

  private List<Map<String,Object>> load(LocalDate from,LocalDate to,String promoterId,boolean includeDetails) {
    if(from==null || to==null || to.isBefore(from) || Duration.between(from.atStartOfDay(),to.atStartOfDay()).toDays()>92)
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Select a date range of up to 93 days.");
    var roster=promoterId==null ? db.queryForList("SELECT * FROM promoter_details ORDER BY name,id")
        : db.queryForList("SELECT * FROM promoter_details WHERE id=?",promoterId);
    var profiles=new HashMap<String,Map<String,Object>>();
    roster.forEach(p -> profiles.put(p.get("id").toString(),p));
    var groups=new HashMap<Key,List<Map<String,Object>>>();
    var settings=new HashMap<Key,Map<String,Object>>();
    var dayKeys=new HashMap<String,Key>();
    var storedDays=db.queryForList("SELECT * FROM attendance_days WHERE work_date>=? AND work_date<=?"+
        (promoterId==null ? "" : " AND promoter_id=?"),
        promoterId==null ? new Object[]{java.sql.Date.valueOf(from),java.sql.Date.valueOf(to)}
            : new Object[]{java.sql.Date.valueOf(from),java.sql.Date.valueOf(to),promoterId});
    for(var stored:storedDays) {
      var profile=profiles.get(stored.get("promoter_id").toString());
      if(profile==null) continue;
      LocalDate date=((java.sql.Date)stored.get("work_date")).toLocalDate();
      var key=new Key(stored.get("promoter_id").toString(),date);
      dayKeys.put(stored.get("id").toString(),key);
      var assignment=new HashMap<>(profile);
      ZoneId zone=LocationEvidenceService.zone(stored.get("timezone"));
      assignment.put("location_id",stored.get("location_id"));assignment.put("location",stored.get("location_name"));
      assignment.put("shift_timezone",zone.getId());assignment.put("target_minutes",stored.get("target_minutes"));
      assignment.put("presence_interval_minutes",stored.get("presence_interval_minutes"));
      assignment.put("shift_starts_at",instant(stored.get("shift_start")).atZone(zone).toLocalTime());
      assignment.put("shift_ends_at",instant(stored.get("shift_end")).atZone(zone).toLocalTime());
      assignment.put("window_start",instant(stored.get("shift_start")));assignment.put("window_end",instant(stored.get("shift_end")));
      settings.put(key,assignment);groups.putIfAbsent(key,new ArrayList<>());
    }
    var dateRange=new Object[]{java.sql.Date.valueOf(from),java.sql.Date.valueOf(to)};
    var samples=db.queryForList("""
        SELECT e.* FROM location_events e JOIN attendance_days d ON d.id=e.attendance_day_id
        WHERE d.work_date>=? AND d.work_date<=? AND e.deleted_at IS NULL
        """ + (promoterId==null ? "" : " AND d.promoter_id=?") + " ORDER BY e.captured_at,e.event_id",
        promoterId==null ? dateRange : new Object[]{dateRange[0],dateRange[1],promoterId});
    for(var sample:samples) {
      var key=dayKeys.get(sample.get("attendance_day_id"));
      if(key!=null) groups.get(key).add(sample);
    }
    var reports=db.queryForList("""
        SELECT r.* FROM presence_reports r JOIN attendance_days d ON d.id=r.attendance_day_id
        WHERE d.work_date>=? AND d.work_date<=? AND r.deleted_at IS NULL
        """ + (promoterId==null ? "" : " AND d.promoter_id=?") + " ORDER BY r.checked_in_at,r.id",
        promoterId==null ? dateRange : new Object[]{dateRange[0],dateRange[1],promoterId});
    var reportsByDay=new HashMap<Key,List<Map<String,Object>>>();
    for(var report:reports) {
      var key=dayKeys.get(report.get("attendance_day_id"));
      if(key!=null) reportsByDay.computeIfAbsent(key,ignored -> new ArrayList<>()).add(report);
    }
    var keys=new ArrayList<>(groups.keySet());
    keys.removeIf(key -> groups.get(key).isEmpty() && !reportsByDay.containsKey(key));
    keys.sort(Comparator.comparing(Key::date).reversed().thenComparing(k -> profiles.get(k.promoter()).get("name").toString()).thenComparing(Key::promoter));
    var result=new ArrayList<Map<String,Object>>();
    for(var key:keys) result.add(summarize(key,settings.get(key),groups.get(key),
        reportsByDay.getOrDefault(key,List.of()),includeDetails));
    return result;
  }

  private Map<String,Object> summarize(Key key,Map<String,Object> profile,List<Map<String,Object>> samples,
      List<Map<String,Object>> reports,boolean details) {
    Instant now=clock.instant();
    var window=bounds(key.date(),profile);
    Instant start=window[0],end=window[1];
    ZoneId zone=LocationEvidenceService.zone(profile.get("shift_timezone"));
    int scheduled=(int)Duration.between(start,end).toMinutes();
    int target=profile.get("target_minutes") instanceof Number n ? n.intValue() : ((Number)profile.get("target_hours")).intValue()*60;
    int expected=target;
    int intervalMinutes=LocationEvidenceService.presenceInterval(profile.get("presence_interval_minutes"));
    long intervalSeconds=intervalMinutes*60L;
    int verified=0,missing=0,verifiedOvertime=0,unverifiedOvertime=0;
    Instant first=null,lastVerified=null,lastSample=null;
    String currentStatus=profile.get("latitude") instanceof Number && profile.get("longitude") instanceof Number ? "NOT_STARTED" : "LOCATION_UNCONFIGURED";
    var timeline=new ArrayList<Map<String,Object>>();
    var outside=new ArrayList<Map<String,Object>>();
    var overtimeSlots=new TreeMap<Instant,List<Map<String,Object>>>();
    var overtimeTimeline=new ArrayList<Map<String,Object>>();
    for(var sample:samples) {
      Instant at=instant(sample.get("captured_at"));
      if(at.isBefore(start) || !at.isBefore(end)) {
        if(details) outside.add(sampleView(sample,zone));
        if(!at.isAfter(now)) {
          Instant anchor=at.isBefore(start) ? start : end;
          long steps=Math.floorDiv(Duration.between(anchor,at).toMillis(),intervalSeconds*1000);
          Instant slot=anchor.plusSeconds(steps*intervalSeconds);
          overtimeSlots.computeIfAbsent(slot,ignored -> new ArrayList<>()).add(sample);
        }
      }
      if(!at.isAfter(now)) { lastSample=at; currentStatus=sample.get("status").toString(); }
    }
    for(Instant slotStart=start;slotStart.isBefore(end);slotStart=slotStart.plusSeconds(intervalSeconds)) {
      Instant slotEnd=min(end,slotStart.plusSeconds(intervalSeconds));
      var fixes=new ArrayList<Map<String,Object>>();
      Map<String,Object> latest=null;
      for(var sample:samples) {
        Instant at=instant(sample.get("captured_at"));
        if(!at.isBefore(slotStart) && at.isBefore(slotEnd) && !at.isAfter(now)) {
          latest=sample;
          if(details) fixes.add(sampleView(sample,zone));
        }
      }
      String status=latest==null ? (now.isBefore(slotStart) ? "PENDING" : now.isBefore(slotEnd) ? "AWAITING_SAMPLE" : "MISSING") : latest.get("status").toString();
      int credit=0;
      if("WITHIN_GEOFENCE".equals(status)) {
        credit=(int)Math.max(0,Duration.between(slotStart,min(now,slotEnd)).toMinutes());
        verified+=credit;
        Instant captured=instant(latest.get("captured_at"));
        if(first==null) first=captured;
        lastVerified=captured;
      }
      if("MISSING".equals(status)) missing++;
      if(details) {
        timeline.add(intervalView(slotStart,slotEnd,status,credit,0,fixes,latest,zone));
      }
    }
    for(var entry:overtimeSlots.entrySet()) {
      Instant slotStart=entry.getKey(),slotEnd=slotStart.plusSeconds(intervalSeconds);
      var fixes=entry.getValue();
      var latest=fixes.get(fixes.size()-1);
      var creditType=overtimeCredit(latest,profile);
      int credit=0;
      if(creditType!=OvertimeCredit.NONE) {
        int firstFix=fixes.size()-1;
        while(firstFix>0 && overtimeCredit(fixes.get(firstFix-1),profile)==creditType) firstFix--;
        credit=overtimeMinutes(instant(fixes.get(firstFix).get("captured_at")),instant(latest.get("captured_at")),
            min(now,slotEnd),reports);
      }
      int confirmed=creditType==OvertimeCredit.VERIFIED ? credit : 0;
      int unverified=creditType==OvertimeCredit.UNVERIFIED ? credit : 0;
      verifiedOvertime+=confirmed;
      unverifiedOvertime+=unverified;
      if(details) overtimeTimeline.add(intervalView(slotStart,slotEnd,latest.get("status").toString(),confirmed,
          unverified,fixes.stream().map(sample -> sampleView(sample,zone)).toList(),latest,zone));
    }
    long reported=reportedMinutes(reports,start,end,now);
    String daily=verified>=expected && expected>0 ? "FULL_DAY" : verified*2>=expected && expected>0 ? "HALF_DAY"
        : verified>0 ? "PARTIAL" : reported>0 ? "REPORTED_UNVERIFIED" : samples.isEmpty()
        ? (now.isBefore(end) ? "NOT_STARTED" : "NO_VERIFIED_PRESENCE") : "UNVERIFIED";
    if(lastSample!=null && now.isBefore(end) && !now.isBefore(start) && now.isAfter(lastSample.plusSeconds(intervalSeconds+300))) currentStatus="LOCATION_STALE";
    var result=new LinkedHashMap<String,Object>();
    result.put("id",key.promoter()+"/"+key.date());result.put("promoterId",key.promoter());
    result.put("promoter",profile.get("name"));result.put("employeeCode",profile.get("employee_code"));
    result.put("date",key.date().toString());result.put("timezone",zone.getId());
    result.put("location",profile.get("location"));result.put("locationId",profile.get("location_id"));
    result.put("shiftStart",start.toString());result.put("shiftEnd",end.toString());
    result.put("status",daily);result.put("dailyStatus",daily);result.put("presenceStatus",currentStatus);
    result.put("expectedMinutes",expected);result.put("scheduledMinutes",scheduled);result.put("verifiedMinutes",verified);result.put("verifiedSeconds",verified*60);
    result.put("overtimeMinutes",verifiedOvertime+unverifiedOvertime);
    result.put("unverifiedOvertimeMinutes",unverifiedOvertime);
    result.put("reportedMinutes",reported);result.put("achievementPercent",expected==0 ? 0d : Math.min(100d,verified*100d/expected));
    result.put("presenceIntervalMinutes",intervalMinutes);
    result.put("firstArrival",first==null ? "" : first.toString());result.put("lastDeparture",lastVerified==null ? "" : lastVerified.toString());
    result.put("lastSampleAt",lastSample==null ? "" : lastSample.toString());
    result.put("sampleCount",samples.size());result.put("missingIntervals",missing);
    result.put("generatedAt",now.toString());result.put("shiftEnded",!now.isBefore(end));
    if(details) {
      result.put("intervals",timeline);result.put("overtimeIntervals",overtimeTimeline);result.put("outsideShiftSamples",outside);
      result.put("presenceReports",reports.stream().map(r -> {
            var report=new LinkedHashMap<String,Object>();
            report.put("id",r.get("id"));report.put("location",r.get("location_name"));
            report.put("checkedInAt",instant(r.get("checked_in_at")).toString());
            report.put("checkedOutAt",r.get("checked_out_at")==null ? null : instant(r.get("checked_out_at")).toString());
            return report;
          }).toList());
    }
    return result;
  }

  private Map<String,Object> intervalView(Instant from,Instant to,String status,int credit,int unverified,
      List<Map<String,Object>> fixes,Map<String,Object> latest,ZoneId zone) {
    var slot=new LinkedHashMap<String,Object>();
    slot.put("from",from.toString());slot.put("to",to.toString());slot.put("status",status);
    slot.put("creditedMinutes",credit);slot.put("unverifiedMinutes",unverified);slot.put("samples",fixes);
    slot.put("latest",latest==null ? null : sampleView(latest,zone));
    return slot;
  }

  private OvertimeCredit overtimeCredit(Map<String,Object> fix,Map<String,Object> profile) {
    if(!Objects.equals(fix.get("location_id"),profile.get("location_id")) || Boolean.TRUE.equals(fix.get("mock_location")))
      return OvertimeCredit.NONE;
    return switch(fix.get("status").toString()) {
      case "WITHIN_GEOFENCE" -> OvertimeCredit.VERIFIED;
      case "IMPORTED_UNVERIFIED" -> OvertimeCredit.UNVERIFIED;
      case LocationEvidenceService.DEVICE_KIOSK_REPORTED, "OUTSIDE_SHIFT" ->
          fix.get("distance_meters") instanceof Number distance &&
          fix.get("accuracy_meters") instanceof Number accuracy &&
          profile.get("geofence_radius_meters") instanceof Number radius &&
          distance.doubleValue() <= radius.doubleValue() && accuracy.doubleValue() <= radius.doubleValue()
              ? OvertimeCredit.UNVERIFIED : OvertimeCredit.NONE;
      default -> OvertimeCredit.NONE;
    };
  }

  private int overtimeMinutes(Instant firstFix,Instant lastFix,Instant end,List<Map<String,Object>> reports) {
    if(reports.isEmpty()) return (int)Duration.between(firstFix,end).toMinutes();
    int minutes=0;
    for(var report:reports) {
      Instant in=instant(report.get("checked_in_at"));
      Instant out=in.plus(PUNCH_LIMIT);
      if(report.get("checked_out_at")!=null) out=min(out,instant(report.get("checked_out_at")));
      if(lastFix.isBefore(in) || !lastFix.isBefore(out)) continue;
      minutes=Math.max(minutes,(int)Duration.between(max(firstFix,in),min(end,out)).toMinutes());
    }
    return minutes;
  }

  private long reportedMinutes(List<Map<String,Object>> reports,Instant start,Instant end,Instant now) {
    var ranges=new ArrayList<Instant[]>();
    for(var report:reports) {
      Instant a=max(start,instant(report.get("checked_in_at")));
      Instant b=min(min(end,now),report.get("checked_out_at")==null ? now : instant(report.get("checked_out_at")));
      if(a.isBefore(b)) ranges.add(new Instant[]{a,b});
    }
    ranges.sort(Comparator.comparing(r -> r[0]));
    Instant a=null,b=null;long seconds=0;
    for(var r:ranges) {
      if(a==null) { a=r[0];b=r[1]; }
      else if(!r[0].isAfter(b)) b=max(b,r[1]);
      else { seconds+=Duration.between(a,b).toSeconds();a=r[0];b=r[1]; }
    }
    return (seconds+(a==null ? 0 : Duration.between(a,b).toSeconds()))/60;
  }

  private Map<String,Object> sampleView(Map<String,Object> sample,ZoneId zone) {
    var result=new LinkedHashMap<String,Object>();
    result.put("eventId",sample.get("event_id"));
    result.put("capturedAt",instant(sample.get("captured_at")).toString());
    result.put("capturedLocal",instant(sample.get("captured_at")).atZone(zone).toLocalDateTime().toString());
    for(var pair:Map.of("latitude","latitude","longitude","longitude","accuracyMeters","accuracy_meters",
        "distanceMeters","distance_meters","status","status","source","source","mockLocation","mock_location",
        "deviceId","device_id","sequence","sequence_number","location","location_name").entrySet())
      result.put(pair.getKey(),sample.get(pair.getValue()));
    result.put("receivedAt",sample.get("received_at")==null ? null : instant(sample.get("received_at")).toString());
    return result;
  }

  private Instant[] bounds(LocalDate day,Map<String,Object> settings) {
    if(settings.get("window_start") instanceof Instant start && settings.get("window_end") instanceof Instant end) return new Instant[]{start,end};
    ZoneId zone=LocationEvidenceService.zone(settings.get("shift_timezone"));
    LocalTime a=LocationEvidenceService.time(settings.get("shift_starts_at")),b=LocationEvidenceService.time(settings.get("shift_ends_at"));
    return new Instant[]{day.atTime(a).atZone(zone).toInstant(),
        (b.isAfter(a) ? day : day.plusDays(1)).atTime(b).atZone(zone).toInstant()};
  }
  private static Instant instant(Object value) {
    return value instanceof Timestamp t ? t.toLocalDateTime().toInstant(ZoneOffset.UTC)
        : value instanceof LocalDateTime t ? t.toInstant(ZoneOffset.UTC) : Instant.parse(value.toString());
  }
  private static Instant min(Instant a,Instant b) { return a.isBefore(b) ? a : b; }
  private static Instant max(Instant a,Instant b) { return a.isAfter(b) ? a : b; }
}
