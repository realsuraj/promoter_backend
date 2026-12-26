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
  private record IntervalChange(Instant at,int previousMinutes,int minutes) {}
  private record Slot(Instant start,Instant end) {}

  private static final class Cadence {
    private final int initialMinutes;
    private final NavigableMap<Instant,Integer> changes=new TreeMap<>();

    Cadence(int defaultMinutes,List<IntervalChange> history) {
      initialMinutes=history.isEmpty() ? defaultMinutes : history.get(0).previousMinutes();
      history.forEach(change -> changes.put(change.at(),change.minutes()));
    }

    int minutesAt(Instant at) {
      return minutesFor(changes.floorEntry(at));
    }

    Slot slotAt(Instant at,Instant anchor,Instant limit) {
      var change=changes.floorEntry(at);
      long seconds=minutesFor(change)*60L;
      long step=Math.floorDiv(Duration.between(anchor,at).getSeconds(),seconds);
      Instant from=anchor.plusSeconds(step*seconds),to=from.plusSeconds(seconds);
      // Keep the usual shift-aligned grid and split the slot that crosses an edit.
      if(change!=null) from=max(from,change.getKey());
      Instant nextChange=changes.higherKey(at);
      if(nextChange!=null) to=min(to,nextChange);
      if(limit!=null) to=min(to,limit);
      return new Slot(from,to);
    }

    private int minutesFor(Map.Entry<Instant,Integer> change) {
      return change==null ? initialMinutes : change.getValue();
    }
  }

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
    if(fixes+punches>0) db.update("UPDATE attendance_days SET reset_at=? WHERE id=?",deletedAt,dayId);
    return new DeletedEvidence(fixes,punches);
  }

  Map<String,Object> today(String promoterId) {
    var profile=profile(promoterId);
    var now=clock.instant().atZone(LocationEvidenceService.zone(profile.get("shift_timezone")));
    LocalDate day=LocationEvidenceService.workDate(now.toLocalDateTime(),
        LocationEvidenceService.time(profile.get("shift_starts_at")),LocationEvidenceService.time(profile.get("shift_ends_at")));
    var key=new Key(promoterId,day);
    return days(day,day,promoterId).stream().findFirst()
        .orElseGet(() -> summarize(key,profile,List.of(),List.of(),
            intervalChanges(day,day,promoterId).getOrDefault(key,List.of()),false));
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
    var storedDays=db.queryForList("""
        SELECT d.*, COALESCE(l.name,d.location_name) AS display_location_name
        FROM attendance_days d LEFT JOIN locations l ON l.id=d.location_id
        WHERE d.work_date>=? AND d.work_date<=?
        """ + (promoterId==null ? "" : " AND d.promoter_id=?"),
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
      assignment.put("location_id",stored.get("location_id"));assignment.put("location",stored.get("display_location_name"));
      assignment.put("shift_timezone",zone.getId());assignment.put("target_minutes",stored.get("target_minutes"));
      assignment.put("presence_interval_minutes",stored.get("presence_interval_minutes"));
      assignment.put("shift_starts_at",instant(stored.get("shift_start")).atZone(zone).toLocalTime());
      assignment.put("shift_ends_at",instant(stored.get("shift_end")).atZone(zone).toLocalTime());
      assignment.put("window_start",instant(stored.get("shift_start")));assignment.put("window_end",instant(stored.get("shift_end")));
      settings.put(key,assignment);groups.putIfAbsent(key,new ArrayList<>());
    }
    var dateRange=new Object[]{java.sql.Date.valueOf(from),java.sql.Date.valueOf(to)};
    var samples=db.queryForList("""
        SELECT e.*, COALESCE(l.name,e.location_name) AS display_location_name
        FROM location_events e JOIN attendance_days d ON d.id=e.attendance_day_id
        LEFT JOIN locations l ON l.id=e.location_id
        WHERE d.work_date>=? AND d.work_date<=? AND e.deleted_at IS NULL
        """ + (promoterId==null ? "" : " AND d.promoter_id=?") + " ORDER BY e.captured_at,e.event_id",
        promoterId==null ? dateRange : new Object[]{dateRange[0],dateRange[1],promoterId});
    for(var sample:samples) {
      var key=dayKeys.get(sample.get("attendance_day_id"));
      if(key!=null) groups.get(key).add(sample);
    }
    var reports=db.queryForList("""
        SELECT r.*, COALESCE(l.name,r.location_name) AS display_location_name, p.image_url AS punch_in_photo_url
        FROM presence_reports r JOIN attendance_days d ON d.id=r.attendance_day_id
        LEFT JOIN locations l ON l.id=r.location_id
        LEFT JOIN promoter_photos p ON p.promoter_id=r.promoter_id AND p.punch_id=r.source_presence_id
          AND p.kind='PUNCH_IN' AND p.deleted_at IS NULL
        WHERE d.work_date>=? AND d.work_date<=? AND r.deleted_at IS NULL
        """ + (promoterId==null ? "" : " AND d.promoter_id=?") + " ORDER BY r.checked_in_at,r.id,p.uploaded_at,p.id",
        promoterId==null ? dateRange : new Object[]{dateRange[0],dateRange[1],promoterId});
    var images = new HashMap<Object,List<String>>();
    var seenReports = new HashSet<Object>();
    var reportsByDay=new HashMap<Key,List<Map<String,Object>>>();
    for(var report:reports) {
      var id = report.get("id");
      var urls = images.computeIfAbsent(id, ignored -> new ArrayList<>());
      if (report.get("punch_in_photo_url") instanceof String url) urls.add(url);
      if (!seenReports.add(id)) continue;
      report.put("photo_urls", urls);
      var key=dayKeys.get(report.get("attendance_day_id"));
      if(key!=null) reportsByDay.computeIfAbsent(key,ignored -> new ArrayList<>()).add(report);
    }
    var keys=new ArrayList<>(groups.keySet());
    keys.removeIf(key -> groups.get(key).isEmpty() && !reportsByDay.containsKey(key));
    keys.sort(Comparator.comparing(Key::date).reversed().thenComparing(k -> profiles.get(k.promoter()).get("name").toString()).thenComparing(Key::promoter));
    if(keys.isEmpty()) return List.of();
    var changes=intervalChanges(from,to,promoterId);
    var result=new ArrayList<Map<String,Object>>();
    for(var key:keys) result.add(summarize(key,settings.get(key),groups.get(key),
        reportsByDay.getOrDefault(key,List.of()),changes.getOrDefault(key,List.of()),includeDetails));
    return result;
  }

  private Map<Key,List<IntervalChange>> intervalChanges(LocalDate from,LocalDate to,String promoterId) {
    var groups=new HashMap<Key,List<IntervalChange>>();
    var start=java.sql.Date.valueOf(from);
    var end=java.sql.Date.valueOf(to);
    db.query("""
        SELECT promoter_id,work_date,effective_at,previous_minutes,interval_minutes
        FROM attendance_interval_changes WHERE work_date>=? AND work_date<=?
        """ + (promoterId==null ? "" : " AND promoter_id=?") + " ORDER BY effective_at,id",row -> {
      var key=new Key(row.getString("promoter_id"),row.getObject("work_date",LocalDate.class));
      groups.computeIfAbsent(key,ignored -> new ArrayList<>()).add(
          new IntervalChange(row.getObject("effective_at",OffsetDateTime.class).toInstant(),
              row.getInt("previous_minutes"),row.getInt("interval_minutes")));
    },promoterId==null ? new Object[]{start,end} : new Object[]{start,end,promoterId});
    return groups;
  }

  private Map<String,Object> summarize(Key key,Map<String,Object> profile,List<Map<String,Object>> samples,
      List<Map<String,Object>> reports,List<IntervalChange> intervalChanges,boolean details) {
    Instant now=clock.instant();
    var window=bounds(key.date(),profile);
    Instant start=window[0],end=window[1];
    ZoneId zone=LocationEvidenceService.zone(profile.get("shift_timezone"));
    int scheduled=(int)Duration.between(start,end).toMinutes();
    int target=profile.get("target_minutes") instanceof Number n ? n.intValue() : ((Number)profile.get("target_hours")).intValue()*60;
    int expected=target;
    var cadence=new Cadence(LocationEvidenceService.presenceInterval(profile.get("presence_interval_minutes")),intervalChanges);
    int intervalMinutes=cadence.minutesAt(now);
    int recorded=0,missing=0,overtime=0;
    Instant first=null,lastPresent=null,lastSample=null;
    String currentStatus=profile.get("latitude") instanceof Number && profile.get("longitude") instanceof Number ? "NOT_STARTED" : "LOCATION_UNCONFIGURED";
    var timeline=new ArrayList<Map<String,Object>>();
    var outside=new ArrayList<Map<String,Object>>();
    var regularSlots=new LinkedHashMap<Slot,List<Map<String,Object>>>();
    var overtimeSlots=new LinkedHashMap<Slot,List<Map<String,Object>>>();
    var overtimeTimeline=new ArrayList<Map<String,Object>>();
    for(var sample:samples) {
      Instant at=instant(sample.get("captured_at"));
      boolean outsideShift=at.isBefore(start) || !at.isBefore(end);
      if(outsideShift && details) outside.add(sampleView(sample,zone,profile));
      Slot slot=at.isBefore(end) ? cadence.slotAt(at,start,end) : cadence.slotAt(at,end,null);
      (outsideShift ? overtimeSlots : regularSlots).computeIfAbsent(slot,ignored -> new ArrayList<>()).add(sample);
      if(!at.isAfter(now)) { lastSample=at; currentStatus=attendanceStatus(sample,profile); }
    }
    for(Instant at=start;at.isBefore(end);) {
      Slot slot=cadence.slotAt(at,start,end);
      Instant slotStart=slot.start(),slotEnd=slot.end();
      at=slotEnd;
      var fixes=regularSlots.get(slot);
      if(fixes==null) {
        if(!now.isBefore(slotEnd)) missing++;
        continue;
      }
      var latest=latestBy(fixes,now);
      var displayed=latest==null ? fixes.get(fixes.size()-1) : latest;
      String status=attendanceStatus(displayed,profile);
      int credit=0;
      if(latest!=null && "WITHIN_GEOFENCE".equals(status)) {
        // Count whole minute boundaries so splitting a covered minute does not lose it.
        credit=(int)(Duration.between(start,slotEnd).toMinutes()-Duration.between(start,slotStart).toMinutes());
        recorded+=credit;
        Instant captured=instant(latest.get("captured_at"));
        if(first==null) first=captured;
        lastPresent=captured;
      }
      if(details) {
        timeline.add(intervalView(slotStart,slotEnd,status,credit,fixes,displayed,zone,profile));
      }
    }
    for(var entry:overtimeSlots.entrySet()) {
      Instant slotStart=entry.getKey().start(),slotEnd=entry.getKey().end();
      var fixes=entry.getValue();
      var latest=latestBy(fixes,now);
      var displayed=latest==null ? fixes.get(fixes.size()-1) : latest;
      String status=attendanceStatus(displayed,profile);
      int credit=0;
      if(latest!=null && "WITHIN_GEOFENCE".equals(status)) {
        int firstFix=fixes.indexOf(latest);
        while(firstFix>0 && "WITHIN_GEOFENCE".equals(attendanceStatus(fixes.get(firstFix-1),profile))) firstFix--;
        credit=overtimeMinutes(instant(fixes.get(firstFix).get("captured_at")),instant(latest.get("captured_at")),
            min(now,slotEnd),reports);
      }
      overtime+=credit;
      if(details) overtimeTimeline.add(intervalView(slotStart,slotEnd,status,credit,fixes,displayed,zone,profile));
    }
    long reported=reportedMinutes(reports,start,end,now);
    String daily=recorded>=expected && expected>0 ? "FULL_DAY" : recorded*2>=expected && expected>0 ? "HALF_DAY"
        : recorded>0 ? "PARTIAL" : !reports.isEmpty() ? "PUNCH_RECORDED" : samples.isEmpty()
        ? (now.isBefore(end) ? "NOT_STARTED" : "NO_RECORDED_PRESENCE") : "GPS_RECORDED";
    if(!reports.isEmpty() && "NOT_STARTED".equals(currentStatus)) currentStatus="WAITING_FOR_GPS";
    if(lastSample!=null && now.isBefore(end) && !now.isBefore(start) && now.isAfter(lastSample.plusSeconds(intervalMinutes*60L+300))) currentStatus="LOCATION_STALE";
    var result=new LinkedHashMap<String,Object>();
    result.put("id",key.promoter()+"/"+key.date());result.put("promoterId",key.promoter());
    result.put("promoter",profile.get("name"));result.put("employeeCode",profile.get("employee_code"));
    result.put("date",key.date().toString());result.put("timezone",zone.getId());
    result.put("location",profile.get("location"));result.put("locationId",profile.get("location_id"));
    result.put("shiftStart",start.toString());result.put("shiftEnd",end.toString());
    result.put("status",daily);result.put("dailyStatus",daily);result.put("presenceStatus",currentStatus);
    result.put("expectedMinutes",expected);result.put("scheduledMinutes",scheduled);result.put("recordedMinutes",recorded);
    var punches=punchWindows(samples,reports);
    var work=workTime(samples,punches);
    var kiosk=kioskTime(samples,punches,cadence,profile,now);
    result.put("workMinutes",work.minutes());
    result.put("punchSeconds",reportedSeconds(
        reports.stream().filter(r -> r.get("checked_out_at") != null).toList(),Instant.MIN,Instant.MAX,now));
    result.put("kioskInSeconds",kiosk.inside().toSeconds());
    result.put("kioskOutSeconds",kiosk.outside().toSeconds());
    result.put("firstPunchInAt",work.firstPunch()==null ? null : work.firstPunch().toString());
    result.put("punchInPhotoUrls",reports.stream().flatMap(r -> ((List<?>)r.get("photo_urls")).stream()).toList());
    result.put("punchInPhotoUrl",reports.stream().map(r -> r.get("punch_in_photo_url"))
        .filter(Objects::nonNull).findFirst().orElse(null));
    // Older mobile builds still read the original attendance total fields.
    result.put("verifiedMinutes",recorded);result.put("verifiedSeconds",recorded*60);
    result.put("overtimeMinutes",overtime);result.put("unverifiedOvertimeMinutes",0);
    result.put("reportedMinutes",reported);result.put("achievementPercent",expected==0 ? 0d : Math.min(100d,recorded*100d/expected));
    result.put("presenceIntervalMinutes",intervalMinutes);
    result.put("firstArrival",first==null ? "" : first.toString());result.put("lastDeparture",lastPresent==null ? "" : lastPresent.toString());
    result.put("lastSampleAt",lastSample==null ? "" : lastSample.toString());
    result.put("lastPunchOutAt",reports.stream().map(r -> r.get("checked_out_at")).filter(Objects::nonNull)
        .map(AttendanceDayService::instant).max(Comparator.naturalOrder()).map(Instant::toString).orElse(null));
    result.put("sampleCount",samples.size());result.put("missingIntervals",missing);
    result.put("generatedAt",now.toString());result.put("shiftEnded",!now.isBefore(end));
    if(details) {
      result.put("intervals",timeline);result.put("overtimeIntervals",overtimeTimeline);result.put("outsideShiftSamples",outside);
      result.put("presenceReports",reports.stream().map(r -> {
            var report=new LinkedHashMap<String,Object>();
            report.put("id",r.get("id"));report.put("location",r.get("display_location_name"));
            report.put("checkedInAt",instant(r.get("checked_in_at")).toString());
            if(r.get("tracking_issue_at")!=null) {
              report.put("trackingIssue",r.get("tracking_issue"));
              report.put("trackingIssueAt",instant(r.get("tracking_issue_at")).toString());
            }
            report.put("checkedOutAt",r.get("checked_out_at")==null ? null : instant(r.get("checked_out_at")).toString());
            return report;
          }).toList());
    }
    return result;
  }

  private Map<String,Object> intervalView(Instant from,Instant to,String status,int credit,
      List<Map<String,Object>> fixes,Map<String,Object> latest,ZoneId zone,Map<String,Object> profile) {
    var slot=new LinkedHashMap<String,Object>();
    slot.put("from",from.toString());slot.put("to",to.toString());slot.put("status",status);
    slot.put("creditedMinutes",credit);slot.put("unverifiedMinutes",0);
    slot.put("samples",fixes.stream().map(fix -> sampleView(fix,zone,profile)).toList());
    slot.put("latest",sampleView(latest,zone,profile));
    return slot;
  }

  private static Map<String,Object> latestBy(List<Map<String,Object>> fixes,Instant now) {
    for(int i=fixes.size()-1;i>=0;i--) {
      if(!instant(fixes.get(i).get("captured_at")).isAfter(now)) return fixes.get(i);
    }
    return null;
  }

  private String attendanceStatus(Map<String,Object> fix,Map<String,Object> profile) {
    if(Boolean.TRUE.equals(fix.get("mock_location"))) return "MOCK_LOCATION";
    if(!Objects.equals(fix.get("location_id"),profile.get("location_id"))) return "LOCATION_ASSIGNMENT_CHANGED";
    String status=fix.get("status").toString();
    if("IMPORTED_UNVERIFIED".equals(status)) return "WITHIN_GEOFENCE";
    if(("LOW_ACCURACY".equals(status) || "OUTSIDE_SHIFT".equals(status)) &&
        fix.get("distance_meters") instanceof Number distance &&
        profile.get("geofence_radius_meters") instanceof Number radius) {
      return distance.doubleValue() <= radius.doubleValue() ? "WITHIN_GEOFENCE" : "OUTSIDE_GEOFENCE";
    }
    return "LOW_ACCURACY".equals(status) ? "GPS_RECORDED" : status;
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

  private record WorkTime(Instant firstPunch,Long minutes) {}

  private record PunchWindows(TreeMap<Instant,Instant> sessions,Map<Object,Instant> sampleStarts) {
    Instant startFor(Map<String,Object> sample,Instant captured) {
      Instant start=sampleStarts.get(sample.get("event_id"));
      return start==null ? sessions.floorKey(captured) : start;
    }
  }

  private PunchWindows punchWindows(List<Map<String,Object>> samples,List<Map<String,Object>> reports) {
    var sessions=new TreeMap<Instant,Instant>();
    for(var report:reports) {
      Instant in=instant(report.get("checked_in_at"));
      Instant out=report.get("checked_out_at")==null ? in.plus(PUNCH_LIMIT) : instant(report.get("checked_out_at"));
      sessions.merge(in,min(out,in.plus(PUNCH_LIMIT)),AttendanceDayService::min);
    }
    var reportedStarts=new TreeSet<>(sessions.keySet());
    var sampleStarts=new HashMap<Object,Instant>();
    for(var sample:samples) {
      if(sample.get("punched_at")==null) continue;
      Instant in=instant(sample.get("punched_at"));
      // GPS timestamps stored by older builds were rounded to milliseconds, while punches were truncated.
      Instant reported=reportedStarts.floor(in);
      if(reported!=null && !in.isAfter(reported.plusMillis(1))) in=reported;
      sampleStarts.put(sample.get("event_id"),in);
      sessions.putIfAbsent(in,in.plus(PUNCH_LIMIT));
    }
    return new PunchWindows(sessions,sampleStarts);
  }

  private WorkTime workTime(List<Map<String,Object>> samples,PunchWindows punches) {
    var sessions=punches.sessions();
    if(sessions.isEmpty()) return new WorkTime(null,null);
    var lastFixByPunch=new TreeMap<Instant,Instant>();
    for(var sample:samples) {
      Instant at=instant(sample.get("captured_at"));
      Instant in=punches.startFor(sample,at);
      if(in==null || at.isBefore(in) || at.isAfter(sessions.get(in))) continue;
      lastFixByPunch.merge(in,at,AttendanceDayService::max);
    }
    // Merge overlapping ranges and leave gaps between separate punches out of the total.
    Duration elapsed=Duration.ZERO;
    Instant coveredUntil=null;
    for(var range:lastFixByPunch.entrySet()) {
      Instant from=coveredUntil==null ? range.getKey() : max(coveredUntil,range.getKey());
      Instant to=range.getValue();
      if(!to.isBefore(from)) {
        elapsed=elapsed.plus(Duration.between(from,to));
        coveredUntil=to;
      }
    }
    return new WorkTime(sessions.firstKey(),elapsed.toMinutes());
  }

  private record KioskTime(Duration inside,Duration outside) {}

  private KioskTime kioskTime(List<Map<String,Object>> samples,PunchWindows punches,Cadence cadence,
      Map<String,Object> profile,Instant now) {
    Duration inside=Duration.ZERO,outside=Duration.ZERO;
    for(int index=0;index<samples.size();index++) {
      var sample=samples.get(index);
      Instant at=instant(sample.get("captured_at"));
      if(!at.isBefore(now)) break;
      // Historical imports may receive attendance credit without a GPS geofence result.
      String status=Objects.toString(sample.get("status"),"");
      if(!("WITHIN_GEOFENCE".equals(status) || "OUTSIDE_GEOFENCE".equals(status))
          || Boolean.TRUE.equals(sample.get("mock_location"))
          || !Objects.equals(profile.get("location_id"),sample.get("location_id"))) continue;
      Instant start=punches.startFor(sample,at);
      if(start==null || at.isBefore(start)) continue;
      Instant end=min(now,min(punches.sessions().get(start),at.plus(Duration.ofMinutes(cadence.minutesAt(at)))));
      Instant nextPunch=punches.sessions().higherKey(start);
      if(nextPunch!=null) end=min(end,nextPunch);
      if(index+1<samples.size()) end=min(end,instant(samples.get(index+1).get("captured_at")));
      if(!at.isBefore(end)) continue;
      Duration covered=Duration.between(at,end);
      if("WITHIN_GEOFENCE".equals(status)) inside=inside.plus(covered);
      else outside=outside.plus(covered);
    }
    return new KioskTime(inside,outside);
  }

  private long reportedMinutes(List<Map<String,Object>> reports,Instant start,Instant end,Instant now) {
    return reportedSeconds(reports,start,end,now)/60;
  }

  private long reportedSeconds(List<Map<String,Object>> reports,Instant start,Instant end,Instant now) {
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
    return seconds+(a==null ? 0 : Duration.between(a,b).toSeconds());
  }

  private Map<String,Object> sampleView(Map<String,Object> sample,ZoneId zone,Map<String,Object> profile) {
    var result=new LinkedHashMap<String,Object>();
    result.put("eventId",sample.get("event_id"));
    result.put("capturedAt",instant(sample.get("captured_at")).toString());
    result.put("capturedLocal",instant(sample.get("captured_at")).atZone(zone).toLocalDateTime().toString());
    for(var pair:Map.of("latitude","latitude","longitude","longitude","accuracyMeters","accuracy_meters",
        "distanceMeters","distance_meters","source","source","mockLocation","mock_location",
        "deviceId","device_id","sequence","sequence_number","location","display_location_name").entrySet())
      result.put(pair.getKey(),sample.get(pair.getValue()));
    result.put("status",attendanceStatus(sample,profile));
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
