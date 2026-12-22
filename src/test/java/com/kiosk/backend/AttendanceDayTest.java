package com.kiosk.backend;

import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class AttendanceDayTest {
  private JdbcTemplate db;
  private LocationEvidenceService evidence;
  private final LocalDate day=LocalDate.of(2026,12,11);
  @BeforeEach void setup() throws Exception {
    var source=new DriverManagerDataSource("jdbc:h2:mem:attendance;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
    db=new JdbcTemplate(source);db.execute("DROP ALL OBJECTS");TestDatabaseSchema.populate(source);
    db.update("INSERT INTO locations(id,name) VALUES('kiosk','Original kiosk')");
    db.update("""
        INSERT INTO promoters(id,employee_code,name,location_id,latitude,longitude,geofence_radius_meters,shift_timezone)
        VALUES('p','EMP','Promoter','kiosk',19.076,72.8777,100,'UTC')
        """);
    evidence=new LocationEvidenceService(db);

  }
  @Test void rejectedSampleDoesNotBlockOrAcknowledgeOtherEvents() {
    var event = new HashMap<String,Object>(Map.of("eventId","valid","deviceId","phone","sequence",1,
        "latitude",19.076,"longitude",72.8777,"accuracyMeters",5,"capturedAt","2026-12-11T09:05:00Z","source","GPS"));
    var results = evidence.batch("p", List.of(Map.of("eventId","bad"),event));
    assertFalse(results.get(0).containsKey("status"));
    assertEquals("WITHIN_GEOFENCE",results.get(1).get("status"));
    event.put("eventId","conflict");
    assertEquals("DUPLICATE_SEQUENCE",evidence.batch("p",List.of(event)).get(0).get("error"));
    assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM location_events",Integer.class));
  }

  private void preparePresence() {
    new AttendanceDayRepository(db).ensure("p",day.atTime(9,0).toInstant(ZoneOffset.UTC),
      Map.of("timezone","UTC","shiftStart","09:00","shiftEnd","17:00","target_hours",8,"location_id","kiosk","location","Original kiosk"));
  }
  private AttendanceDayService at(String instant) {
    return new AttendanceDayService(db,Clock.fixed(Instant.parse(instant),ZoneOffset.UTC));
  }
  private Map<String,Object> sample(String promoter,String time,double latitude,double accuracy,boolean mocked,long sequence) {
    return evidence.record(promoter,Map.of("eventId",UUID.randomUUID().toString(),"deviceId","phone","sequence",sequence,
        "latitude",latitude,"longitude",72.8777,"accuracyMeters",accuracy,"capturedAt",time,"source","GPS","mockLocation",mocked));
  }
  private void ticks(int count) {
    for(int i=0;i<count;i++) sample("p",day.atTime(9,0).toInstant(ZoneOffset.UTC).plusSeconds(i*900L).toString(),19.076,5,false,i+1);
  }

  @Test void trackingIssueBelongsOnlyToTheAuthenticatedOpenPunch() {
    preparePresence();
    db.update("""
        INSERT INTO presence_reports(id,source_presence_id,promoter_id,location_id,location_name,
          checked_in_at,attendance_day_id)
        VALUES ('punch','device-punch','p','kiosk','Original kiosk',
          TIMESTAMP '2026-12-11 09:00:00','p/2026-12-11')
        """);
    assertFalse(evidence.reportIssue("other","device-punch","GPS_DISABLED"));
    assertFalse(evidence.reportIssue("p",null,"GPS_DISABLED"));
    assertTrue(evidence.reportIssue("p","device-punch","BACKGROUND_PERMISSION_REQUIRED"));
    var details=at("2026-12-11T10:00:00Z").detail("p",day);
    var punch=(Map<?,?>)((List<?>)details.get("presenceReports")).get(0);
    assertEquals("BACKGROUND_PERMISSION_REQUIRED",punch.get("trackingIssue"));
    assertNotNull(punch.get("trackingIssueAt"));
    db.update("UPDATE presence_reports SET checked_out_at=TIMESTAMP '2026-12-11 10:00:00'");
    assertFalse(evidence.reportIssue("p","device-punch","GPS_DISABLED"));
  }

  @Test void kioskTimeStopsAtStaleSamplesUnusableFixesAndPunchOut() {
    preparePresence();
    db.update("UPDATE attendance_days SET presence_interval_minutes=15 WHERE promoter_id='p'");
    db.update("""
        INSERT INTO presence_reports(id,source_presence_id,promoter_id,location_id,location_name,
          checked_in_at,checked_out_at,attendance_day_id)
        VALUES ('punch','device-punch','p','kiosk','Original kiosk',
          TIMESTAMP '2026-12-11 09:00:00',TIMESTAMP '2026-12-11 09:50:00','p/2026-12-11')
        """);
    sample("p","2026-12-11T08:58:00Z",19.076,5,false,1);
    sample("p","2026-12-11T09:00:00Z",19.076,5,false,2);
    sample("p","2026-12-11T09:05:00Z",19.086,5,false,3);
    sample("p","2026-12-11T09:10:00Z",19.076,5,true,4);
    sample("p","2026-12-11T09:12:00Z",19.076,5,false,5);
    sample("p","2026-12-11T09:42:00Z",19.086,5,false,6);
    sample("p","2026-12-11T09:52:00Z",19.076,5,false,7);

    var live=at("2026-12-11T09:46:00Z").days(day,day,"p").get(0);
    assertEquals(20*60L,live.get("kioskInSeconds"));
    assertEquals(9*60L,live.get("kioskOutSeconds"));
    var completed=at("2026-12-11T10:00:00Z").days(day,day,"p").get(0);
    assertEquals(20*60L,completed.get("kioskInSeconds"));
    assertEquals(13*60L,completed.get("kioskOutSeconds"));
  }

  @Test void deviceKioskIsReportedWithoutCreditingVerifiedMinutes() {
    db.update("UPDATE promoters SET latitude=NULL,longitude=NULL WHERE id='p'");
    var event = new HashMap<String,Object>(Map.of("eventId","device-fix","deviceId","phone","sequence",1,
        "latitude",19.076,"longitude",72.8777,"accuracyMeters",5,"capturedAt","2026-12-11T09:05:00Z","source","GPS","locationId","kiosk"));
    assertEquals("LOCATION_UNCONFIGURED",evidence.record("p",event).get("status"));
    var target = new HashMap<String,Object>(Map.of("locationId","wrong-kiosk","latitude",19.076,"longitude",72.8777,
        "accuracyMeters",5,"source","PROMOTER_DEVICE_GPS","capturedAtUtc","2026-12-11T08:50:00Z"));
    event.put("targetLocation",target);
    assertEquals("LOCATION_UNCONFIGURED",evidence.record("p",event).get("status"));
    target.put("locationId","kiosk");
    target.put("capturedAtUtc","2026-12-11T09:06:00Z");
    assertFalse(evidence.applyDeviceKiosk("p","device-fix",target));
    target.put("capturedAtUtc","2026-12-11T08:50:00Z");
    assertEquals(LocationEvidenceService.DEVICE_KIOSK_REPORTED,evidence.record("p",event).get("status"));
    event.put("eventId","new-fix");
    event.put("sequence",2);
    assertEquals(LocationEvidenceService.DEVICE_KIOSK_REPORTED,evidence.record("p",event).get("status"));
    var report = at("2026-12-11T18:00:00Z").detail("p",day);
    assertEquals(LocationEvidenceService.DEVICE_KIOSK_REPORTED,report.get("presenceStatus"));
    assertEquals(0,report.get("verifiedMinutes"));
    assertEquals(2,report.get("sampleCount"));
    db.update("UPDATE promoters SET latitude=19.076,longitude=72.8777 WHERE id='p'");
    event.put("eventId","admin-fix");
    event.put("sequence",3);
    assertEquals("WITHIN_GEOFENCE",evidence.record("p",event).get("status"));
  }

  @Test void oneParentContainsAllIntervalsAndCountsEachSlotOnlyOnce() {
    ticks(32);sample("p","2026-12-11T09:01:00Z",19.076,5,false,100);
    var service=at("2026-12-11T18:00:00Z");
    var rows=service.days(day,day,null);
    assertEquals(1,rows.size());assertEquals("FULL_DAY",rows.get(0).get("dailyStatus"));
    assertEquals(480,rows.get(0).get("verifiedMinutes"));
    var details=service.detail("p",day);
    var intervals=(List<Map<String,Object>>)details.get("intervals");
    assertEquals(32,intervals.size());assertEquals(2,((List<?>)intervals.get(0).get("samples")).size());
    assertEquals(15,intervals.get(0).get("creditedMinutes"));
  }

  @Test void configuredCadenceIsPreservedForRecordedDays() {
    db.update("UPDATE promoters SET presence_interval_minutes=5");
    sample("p","2026-12-11T09:00:30Z",19.076,5,false,1);
    db.update("UPDATE promoters SET presence_interval_minutes=30");
    sample("p","2026-12-11T09:05:15Z",19.076,5,false,2);
    var result=at("2026-12-11T09:17:00Z").detail("p",day);
    assertEquals(5,result.get("presenceIntervalMinutes"));
    assertEquals(2,((List<?>)result.get("intervals")).size());
    assertEquals(10,result.get("verifiedMinutes"));
    assertEquals(1,result.get("missingIntervals"));
    assertEquals("LOCATION_STALE",result.get("presenceStatus"));
  }

  @Test void adminScheduleChangeUpdatesCurrentDayAndKeepsHistoricalAssignment() {
    LocalDate today=LocalDate.now(ZoneOffset.UTC);
    var repository=new AttendanceDayRepository(db);
    var assignment=Map.<String,Object>of("timezone","UTC","shiftStart","09:00","shiftEnd","17:00",
        "target_hours",8,"location_id","kiosk","location","Original kiosk","presence_interval_minutes",15);
    String historical=repository.ensure("p",today.minusDays(1).atTime(9,0).toInstant(ZoneOffset.UTC),assignment);
    String current=repository.ensure("p",today.atTime(9,0).toInstant(ZoneOffset.UTC),assignment);
    var request=new org.springframework.mock.web.MockHttpServletRequest();
    request.setAttribute("principal",new Principal("admin","admin","ADMIN","Admin",null));
    var controller=new ApiController(db,null,null,evidence,org.mockito.Mockito.mock(AuditEvents.class));
    controller.editPromoter(request,"p",Map.of("presenceIntervalMinutes",1,"shiftEndsAt","00:00"));

    assertEquals(15,db.queryForObject("SELECT presence_interval_minutes FROM attendance_days WHERE id=?",Integer.class,historical));
    assertEquals(1,db.queryForObject("SELECT presence_interval_minutes FROM attendance_days WHERE id=?",Integer.class,current));
    assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM attendance_interval_changes",Integer.class));
    assertEquals(today.minusDays(1).atTime(17,0),db.queryForObject("SELECT shift_end FROM attendance_days WHERE id=?",LocalDateTime.class,historical));
    assertEquals(today.plusDays(1).atStartOfDay(),db.queryForObject("SELECT shift_end FROM attendance_days WHERE id=?",LocalDateTime.class,current));

    db.update("DELETE FROM attendance_days WHERE id=?",current);
    repository.ensure("p",today.atTime(9,0).toInstant(ZoneOffset.UTC),assignment);
    assertEquals(1,db.queryForObject("SELECT presence_interval_minutes FROM attendance_days WHERE id=?",Integer.class,current));
    assertEquals(today.plusDays(1).atStartOfDay(),db.queryForObject("SELECT shift_end FROM attendance_days WHERE id=?",LocalDateTime.class,current));
  }

  @Test void midShiftCadenceChangesUseCaptureTimeEvenForLateUploads() {
    db.update("UPDATE promoters SET presence_interval_minutes=1");
    sample("p","2026-12-11T09:58:30Z",19.076,5,false,1);
    var repository=new AttendanceDayRepository(db);
    repository.updateCurrentSchedule("p",Instant.parse("2026-12-11T10:02:00Z"),
        LocalTime.of(9,0),LocalTime.of(17,0),ZoneOffset.UTC,1,5);
    sample("p","2026-12-11T09:59:30Z",19.076,5,false,2);
    sample("p","2026-12-11T10:02:00Z",19.076,5,false,3);
    sample("p","2026-12-11T10:06:00Z",19.076,5,false,4);
    repository.updateCurrentSchedule("p",Instant.parse("2026-12-11T10:11:30Z"),
        LocalTime.of(9,0),LocalTime.of(17,0),ZoneOffset.UTC,5,10);
    sample("p","2026-12-11T10:10:30Z",19.076,5,false,5);
    sample("p","2026-12-11T10:11:30Z",19.076,5,false,6);

    var result=at("2026-12-11T10:20:00Z").detail("p",day);
    var intervals=(List<Map<String,Object>>)result.get("intervals");
    assertEquals(List.of("09:58/09:59","09:59/10:00","10:02/10:05","10:05/10:10","10:10/10:11","10:11/10:20"),
        intervals.stream().map(slot -> slot.get("from").toString().substring(11,16)+"/"+slot.get("to").toString().substring(11,16)).toList());
    assertEquals("2026-12-11T10:11:30Z",intervals.get(4).get("to"));
    assertEquals("2026-12-11T10:11:30Z",intervals.get(5).get("from"));
    assertEquals(List.of(1,1,3,5,1,9),intervals.stream().map(slot -> slot.get("creditedMinutes")).toList());
    assertEquals(20,result.get("verifiedMinutes"));
    assertEquals(10,result.get("presenceIntervalMinutes"));
    assertEquals(6,result.get("sampleCount"));
  }

  @Test void cadenceChangesBeforeTheDayExistsAreAppliedToLateFirstFix() {
    new AttendanceDayRepository(db).updateCurrentSchedule("p",Instant.parse("2026-12-11T10:00:00Z"),
        LocalTime.of(9,0),LocalTime.of(17,0),ZoneOffset.UTC,1,5);
    db.update("UPDATE promoters SET presence_interval_minutes=5");
    sample("p","2026-12-11T09:58:30Z",19.076,5,false,1);
    var result=at("2026-12-11T10:00:00Z").detail("p",day);
    assertEquals(1,result.get("verifiedMinutes"));
    assertEquals(5,result.get("presenceIntervalMinutes"));
    assertEquals(59,result.get("missingIntervals"));
  }

  @Test void extendingShiftMovesExistingOvertimeFixIntoRegularAttendance() {
    sample("p","2026-12-11T22:15:00Z",19.076,5,false,1);
    var service=at("2026-12-11T22:30:00Z");
    assertEquals(15,service.detail("p",day).get("overtimeMinutes"));

    new AttendanceDayRepository(db).updateCurrentSchedule("p",Instant.parse("2026-12-11T22:13:00Z"),
        LocalTime.of(9,0),LocalTime.MIDNIGHT,ZoneOffset.UTC,15,15);
    var corrected=service.detail("p",day);
    assertEquals("2026-12-12T00:00:00Z",corrected.get("shiftEnd"));
    assertEquals(List.of(),corrected.get("overtimeIntervals"));
    assertEquals(15,corrected.get("verifiedMinutes"));
    assertEquals(1,corrected.get("sampleCount"));
  }

  @Test void deletingAttendanceHidesExistingEvidenceAndKeepsOtherDays() {
    preparePresence();
    db.update("INSERT INTO issued_access VALUES('access','p',TIMESTAMP '2026-12-10 00:00:00','{}','[]')");
    db.update("""
        INSERT INTO presence_reports(id,source_presence_id,access_id,promoter_id,location_id,location_name,
          checked_in_at,checked_out_at,attendance_day_id)
        VALUES('report','source','access','p','kiosk','Original kiosk',
          TIMESTAMP '2026-12-11 09:00:00',TIMESTAMP '2026-12-11 10:00:00','p/2026-12-11')
        """);
    sample("p","2026-12-11T09:00:30Z",19.076,5,false,1);
    sample("p","2026-12-12T09:00:30Z",19.076,5,false,2);
    var service=at("2026-12-12T18:00:00Z");
    assertEquals(new AttendanceDayService.DeletedEvidence(1,1),service.deleteEvidence("p",day));
    assertEquals(new AttendanceDayService.DeletedEvidence(0,0),service.deleteEvidence("p",day));
    assertTrue(service.days(day,day,"p").isEmpty());
    assertEquals(1,service.detail("p",day.plusDays(1)).get("sampleCount"));
    assertEquals("ATTENDANCE_DELETED",sample("p","2026-12-11T09:30:30Z",19.076,5,false,3).get("status"));
    assertTrue(service.days(day,day,"p").isEmpty());
  }

  @Test void deletedPunchCannotUploadAgainButNewPunchCanStartOnSameDay() {
    preparePresence();
    var punches=new PromoterPunches(db);
    assertTrue(punches.save("p",Map.of("presenceId","old","locationId","kiosk","checkedInAt","2026-12-11T09:00:00Z")));
    var service=at("2026-12-11T10:00:00Z");
    assertEquals(1,service.deleteEvidence("p",day).punches());
    assertEquals("ATTENDANCE_DELETED",evidence.record("p",Map.of("eventId","old-fix","deviceId","phone","sequence",1,
        "latitude",19.076,"longitude",72.8777,"accuracyMeters",5,"capturedAt","2026-12-11T10:10:00Z",
        "punchedAt","2026-12-11T09:00:00Z","source","GPS")).get("status"));
    assertTrue(punches.save("p",Map.of("presenceId","late-old","locationId","kiosk","checkedInAt","2026-12-11T09:30:00Z")));
    assertTrue(service.days(day,day,"p").isEmpty());
    assertTrue(punches.save("p",Map.of("presenceId","new","locationId","kiosk","checkedInAt","2026-12-11T10:01:00Z")));
    var fresh=at("2026-12-11T11:00:00Z").detail("p",day);
    assertEquals("2026-12-11T10:01:00Z",fresh.get("firstPunchInAt"));
  }

  @Test void gpsAccuracyDoesNotBlockInRangeFixes() {
    ticks(16);
    sample("p","2026-12-11T13:00:00Z",20,5,false,20);
    sample("p","2026-12-11T13:15:00Z",19.076,500,false,21);
    sample("p","2026-12-11T13:30:00Z",19.076,5,true,22);
    var result=at("2026-12-11T18:00:00Z").detail("p",day);
    assertEquals("HALF_DAY",result.get("dailyStatus"));assertEquals(255,result.get("recordedMinutes"));
    assertEquals(13,result.get("missingIntervals"));
  }

  @Test void partialAttendanceAndLatestFixInSameSlotAreUsed() {
    ticks(8);
    sample("p","2026-12-11T09:10:00Z",20,5,false,100);
    var result=at("2026-12-11T18:00:00Z").detail("p",day);
    assertEquals("PARTIAL",result.get("dailyStatus"));assertEquals(105,result.get("verifiedMinutes"));
  }

  @Test void savedFixCreditsCurrentIntervalImmediatelyAndFreshOutFixIsNotStale() {
    ticks(1);
    assertEquals(15,at("2026-12-11T09:00:00Z").today("p").get("recordedMinutes"));
    assertEquals("LOCATION_STALE",at("2026-12-11T09:25:00Z").today("p").get("presenceStatus"));
    sample("p","2026-12-11T09:20:00Z",20,5,false,2);
    assertEquals("OUTSIDE_GEOFENCE",at("2026-12-11T09:25:00Z").today("p").get("presenceStatus"));
  }

  @Test void historicalAssignmentSurvivesLocationAndScheduleChanges() {
    ticks(32);
    db.update("""
        INSERT INTO presence_reports(id,source_presence_id,promoter_id,location_id,location_name,
          checked_in_at,checked_out_at,attendance_day_id)
        VALUES ('renamed-store-punch','device-punch','p','kiosk','Original kiosk',
          TIMESTAMP '2026-12-11 09:00:00',TIMESTAMP '2026-12-11 17:00:00','p/2026-12-11')
        """);
    db.update("UPDATE locations SET name='Renamed'");
    db.update("INSERT INTO locations(id,name) VALUES('other-store','Other store')");
    db.update("UPDATE promoters SET location_id='other-store',target_hours=4,shift_starts_at='12:00',shift_ends_at='16:00'");
    var result=at("2026-12-11T18:00:00Z").detail("p",day);
    assertEquals("Renamed",result.get("location"));assertEquals("kiosk",result.get("locationId"));
    assertEquals(480,result.get("expectedMinutes"));
    assertEquals("FULL_DAY",result.get("dailyStatus"));
    var firstInterval=(Map<?,?>)((List<?>)result.get("intervals")).get(0);
    assertEquals("Renamed",((Map<?,?>)firstInterval.get("latest")).get("location"));
    assertEquals("Renamed",((Map<?,?>)((List<?>)result.get("presenceReports")).get(0)).get("location"));
    assertEquals("Original kiosk",db.queryForObject("SELECT location_name FROM attendance_days WHERE promoter_id='p'",String.class));
    var summary=at("2026-12-11T18:00:00Z").days(day,day,null).get(0);
    assertEquals("Renamed",summary.get("location"));
    db.update("DELETE FROM locations WHERE id='kiosk'");
    assertEquals("Original kiosk",at("2026-12-11T18:00:00Z").detail("p",day).get("location"));
  }

  @Test void overnightShiftUsesAssignedTimezoneAndShiftStartDate() {
    db.update("UPDATE promoters SET shift_starts_at='22:00',shift_ends_at='06:00',shift_timezone='Asia/Kolkata'");
    sample("p","2026-12-11T16:30:00Z",19.076,5,false,1);
    sample("p","2026-12-12T00:15:00Z",19.076,5,false,2);
    var result=at("2026-12-12T01:00:00Z").detail("p",day);
    assertEquals("2026-12-11",result.get("date"));assertEquals(2,result.get("sampleCount"));
    assertEquals(30,result.get("verifiedMinutes"));
    assertEquals("2026-12-12T00:30:00Z",result.get("shiftEnd"));
  }

  @Test void overtimeUsesGpsSlotsAndCheckoutWithoutIncreasingRegularAttendance() {
    preparePresence();
    db.update("""
        INSERT INTO presence_reports(id,source_presence_id,promoter_id,location_id,location_name,
          checked_in_at,checked_out_at,attendance_day_id)
        VALUES('report','punch','p','kiosk','Original kiosk',
          TIMESTAMP '2026-12-11 16:50:00',TIMESTAMP '2026-12-11 18:11:00','p/2026-12-11')
        """);
    sample("p","2026-12-11T16:55:00Z",19.076,5,false,1);
    sample("p","2026-12-11T17:04:00Z",19.076,5,false,2);
    sample("p","2026-12-11T17:10:00Z",19.076,5,false,3);
    sample("p","2026-12-11T17:32:00Z",20,5,false,4);
    evidence.record("p",Map.of("eventId","unverified-ot","deviceId","phone","sequence",5,
        "latitude",19.076,"longitude",72.8777,"accuracyMeters",5,"capturedAt","2026-12-11T18:07:00Z",
        "source","OFFLINE_IMPORT","trustedAccess",false));

    var result=at("2026-12-11T19:00:00Z").detail("p",day);
    assertEquals(15,result.get("verifiedMinutes"));
    assertEquals(15,result.get("overtimeMinutes"));
    assertEquals(0,result.get("unverifiedOvertimeMinutes"));
    var slots=(List<Map<String,Object>>)result.get("overtimeIntervals");
    assertEquals(3,slots.size());
    assertEquals("2026-12-11T17:00:00Z",slots.get(0).get("from"));
    assertEquals(11,slots.get(0).get("creditedMinutes"));
    assertEquals(2,((List<?>)slots.get(0).get("samples")).size());
    assertEquals(0,slots.get(1).get("creditedMinutes"));
    assertEquals(4,slots.get(2).get("creditedMinutes"));
  }

  @Test void overtimeAfterMidnightStaysOnThePunchedWorkDate() {
    db.update("UPDATE promoters SET shift_starts_at='22:00',shift_ends_at='06:00'");
    var result=evidence.record("p",Map.of("eventId","night-ot","deviceId","phone","sequence",1,
        "latitude",19.076,"longitude",72.8777,"accuracyMeters",5,"capturedAt","2026-12-12T06:04:00Z",
        "punchedAt","2026-12-11T23:00:00Z","source","GPS"));
    assertEquals("p/2026-12-11",result.get("attendanceDayId"));
    var service=at("2026-12-12T06:10:00Z");
    var attendance=service.detail("p",day);
    assertEquals(6,attendance.get("overtimeMinutes"));
    assertEquals(0,attendance.get("verifiedMinutes"));
    assertEquals(0,attendance.get("unverifiedOvertimeMinutes"));
    assertTrue(service.days(day.plusDays(1),day.plusDays(1),"p").isEmpty());
  }

  @Test void shortFinalIntervalIsCappedToShiftLength() {
    db.update("UPDATE promoters SET shift_ends_at='10:10'");
    ticks(5);
    var result=at("2026-12-11T12:00:00Z").detail("p",day);
    assertEquals(480,result.get("expectedMinutes"));assertEquals(70,result.get("verifiedMinutes"));
    assertEquals("PARTIAL",result.get("dailyStatus"));
  }

  @Test void verifiedTimeMayExceedTargetWithoutInflatingProgress() {
    db.update("UPDATE promoters SET target_hours=4");
    ticks(32);
    var result=at("2026-12-11T18:00:00Z").detail("p",day);
    assertEquals(240,result.get("expectedMinutes"));assertEquals(480,result.get("verifiedMinutes"));
    assertEquals("FULL_DAY",result.get("dailyStatus"));assertEquals(100d,result.get("achievementPercent"));
  }

  @Test void reportedPresenceIsMergedAndNeverCountedAsVerifiedGps() {
    preparePresence();
    db.update("INSERT INTO issued_access VALUES('access','p',TIMESTAMP '2026-12-10 00:00:00','{}','[]')");
    db.update("INSERT INTO presence_reports(id,source_presence_id,access_id,promoter_id,location_id,location_name,checked_in_at,checked_out_at,attendance_day_id) VALUES('r1','s1','access','p','kiosk','Original kiosk',TIMESTAMP '2026-12-11 09:00:00',TIMESTAMP '2026-12-11 10:00:00','p/2026-12-11')");
    db.update("INSERT INTO presence_reports(id,source_presence_id,access_id,promoter_id,location_id,location_name,checked_in_at,checked_out_at,attendance_day_id) VALUES('r2','s2','access','p','kiosk','Original kiosk',TIMESTAMP '2026-12-11 09:30:00',TIMESTAMP '2026-12-11 10:30:00','p/2026-12-11')");
    var result=at("2026-12-11T18:00:00Z").detail("p",day);
    assertEquals(90L,result.get("reportedMinutes"));assertEquals(0,result.get("verifiedMinutes"));
    assertEquals("PUNCH_RECORDED",result.get("dailyStatus"));
  }

  @Test void emptyWorkDatesAreExcludedFromAttendanceHistoryAndAdminViews() {
    var service=at("2026-12-11T18:00:00Z");
    assertTrue(service.days(day,day,null).isEmpty());
    preparePresence();
    assertTrue(service.days(day,day,"p").isEmpty());
    assertTrue(service.history("p").isEmpty());
    var missing=assertThrows(org.springframework.web.server.ResponseStatusException.class,() -> service.detail("p",day));
    assertEquals(org.springframework.http.HttpStatus.NOT_FOUND,missing.getStatusCode());
    var result=service.today("p");
    assertEquals("NO_RECORDED_PRESENCE",result.get("dailyStatus"));assertEquals(32,result.get("missingIntervals"));
    assertThrows(org.springframework.web.server.ResponseStatusException.class,() -> service.days(day.minusDays(93),day,null));
  }

  @Test void punchBeforeShiftRemainsVisibleWithoutEarningVerifiedTime() {
    preparePresence();
    db.update("INSERT INTO issued_access VALUES('access','p',TIMESTAMP '2026-12-10 00:00:00','{}','[]')");
    db.update("INSERT INTO presence_reports(id,source_presence_id,access_id,promoter_id,location_id,location_name,checked_in_at,checked_out_at,attendance_day_id) VALUES('r1','s1','access','p','kiosk','Original kiosk',TIMESTAMP '2026-12-11 08:00:00',TIMESTAMP '2026-12-11 08:30:00','p/2026-12-11')");
    var service=at("2026-12-13T18:00:00Z");
    assertEquals(1,service.days(day,day,null).size());
    var detail=service.detail("p",day);
    assertEquals(1,((List<?>)detail.get("presenceReports")).size());
    assertEquals(0,detail.get("verifiedMinutes"));assertEquals(0L,detail.get("reportedMinutes"));
  }

  @Test void savedImportsCountAndConflictingEventOwnersAreRejected() {
    var event=new HashMap<String,Object>(Map.of("eventId","fixed-event","deviceId","phone","sequence",1,
        "latitude",19.076,"longitude",72.8777,"accuracyMeters",5,"capturedAt","2026-12-11T09:00:00Z","source","OFFLINE_IMPORT"));
    event.put("trustedAccess",false);
    evidence.record("p",event);
    assertEquals(15,at("2026-12-11T18:00:00Z").detail("p",day).get("recordedMinutes"));
    db.update("INSERT INTO promoters(id,employee_code,name) VALUES('other','OTHER','Other')");
    assertThrows(org.springframework.web.server.ResponseStatusException.class,() -> evidence.record("other",event));
  }

  @Test void forgottenCheckoutDoesNotInventPresenceOnFollowingDays() {
    preparePresence();
    db.update("INSERT INTO issued_access VALUES('access','p',TIMESTAMP '2026-12-10 00:00:00','{}','[]')");
    db.update("INSERT INTO presence_reports(id,source_presence_id,access_id,promoter_id,location_id,location_name,checked_in_at,checked_out_at,attendance_day_id) VALUES('r1','s1','access','p','kiosk','Original kiosk',TIMESTAMP '2026-12-11 09:00:00',NULL,'p/2026-12-11')");
    var service=at("2026-12-13T18:00:00Z");
    assertEquals(480L,service.detail("p",day).get("reportedMinutes"));
    assertEquals(0L,service.today("p").get("reportedMinutes"));
    assertTrue(service.days(day.plusDays(2),day.plusDays(2),null).isEmpty());
    assertTrue(service.days(day.plusDays(1),day.plusDays(1),null).isEmpty());
  }
}
