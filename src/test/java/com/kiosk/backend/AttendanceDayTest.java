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

  @Test void halfDayUsesTargetAndRejectedFixesNeverAddAttendance() {
    ticks(16);
    sample("p","2026-12-11T13:00:00Z",20,5,false,20);
    sample("p","2026-12-11T13:15:00Z",19.076,500,false,21);
    sample("p","2026-12-11T13:30:00Z",19.076,5,true,22);
    var result=at("2026-12-11T18:00:00Z").detail("p",day);
    assertEquals("HALF_DAY",result.get("dailyStatus"));assertEquals(240,result.get("verifiedMinutes"));
    assertEquals(13,result.get("missingIntervals"));
  }

  @Test void partialAttendanceAndLatestFixInSameSlotAreUsed() {
    ticks(8);
    sample("p","2026-12-11T09:10:00Z",20,5,false,100);
    var result=at("2026-12-11T18:00:00Z").detail("p",day);
    assertEquals("PARTIAL",result.get("dailyStatus"));assertEquals(105,result.get("verifiedMinutes"));
  }

  @Test void currentIntervalDoesNotCreditFutureMinutesAndFreshOutFixIsNotStale() {
    ticks(1);
    assertEquals(7,at("2026-12-11T09:07:00Z").today("p").get("verifiedMinutes"));
    assertEquals("LOCATION_STALE",at("2026-12-11T09:25:00Z").today("p").get("presenceStatus"));
    sample("p","2026-12-11T09:20:00Z",20,5,false,2);
    assertEquals("OUTSIDE_GEOFENCE",at("2026-12-11T09:25:00Z").today("p").get("presenceStatus"));
  }

  @Test void historicalAssignmentSurvivesLocationAndScheduleChanges() {
    ticks(32);
    db.update("UPDATE locations SET name='Renamed'");
    db.update("UPDATE promoters SET target_hours=4,shift_starts_at='12:00',shift_ends_at='16:00'");
    var result=at("2026-12-11T18:00:00Z").detail("p",day);
    assertEquals("Original kiosk",result.get("location"));assertEquals(480,result.get("expectedMinutes"));
    assertEquals("FULL_DAY",result.get("dailyStatus"));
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
    db.update("INSERT INTO presence_reports VALUES('r1','s1','access','p','kiosk','Original kiosk',TIMESTAMP '2026-12-11 09:00:00',TIMESTAMP '2026-12-11 10:00:00','p/2026-12-11')");
    db.update("INSERT INTO presence_reports VALUES('r2','s2','access','p','kiosk','Original kiosk',TIMESTAMP '2026-12-11 09:30:00',TIMESTAMP '2026-12-11 10:30:00','p/2026-12-11')");
    var result=at("2026-12-11T18:00:00Z").detail("p",day);
    assertEquals(90L,result.get("reportedMinutes"));assertEquals(0,result.get("verifiedMinutes"));
    assertEquals("REPORTED_UNVERIFIED",result.get("dailyStatus"));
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
    assertEquals("NO_VERIFIED_PRESENCE",result.get("dailyStatus"));assertEquals(32,result.get("missingIntervals"));
    assertThrows(org.springframework.web.server.ResponseStatusException.class,() -> service.days(day.minusDays(93),day,null));
  }

  @Test void punchBeforeShiftRemainsVisibleWithoutEarningVerifiedTime() {
    preparePresence();
    db.update("INSERT INTO issued_access VALUES('access','p',TIMESTAMP '2026-12-10 00:00:00','{}','[]')");
    db.update("INSERT INTO presence_reports VALUES('r1','s1','access','p','kiosk','Original kiosk',TIMESTAMP '2026-12-11 08:00:00',TIMESTAMP '2026-12-11 08:30:00','p/2026-12-11')");
    var service=at("2026-12-13T18:00:00Z");
    assertEquals(1,service.days(day,day,null).size());
    var detail=service.detail("p",day);
    assertEquals(1,((List<?>)detail.get("presenceReports")).size());
    assertEquals(0,detail.get("verifiedMinutes"));assertEquals(0L,detail.get("reportedMinutes"));
  }

  @Test void untrustedImportsAndConflictingEventOwnersCannotVerifyAttendance() {
    var event=new HashMap<String,Object>(Map.of("eventId","fixed-event","deviceId","phone","sequence",1,
        "latitude",19.076,"longitude",72.8777,"accuracyMeters",5,"capturedAt","2026-12-11T09:00:00Z","source","OFFLINE_IMPORT"));
    event.put("trustedAccess",false);
    evidence.record("p",event);
    assertEquals(0,at("2026-12-11T18:00:00Z").detail("p",day).get("verifiedMinutes"));
    db.update("INSERT INTO promoters(id,employee_code,name) VALUES('other','OTHER','Other')");
    assertThrows(org.springframework.web.server.ResponseStatusException.class,() -> evidence.record("other",event));
  }

  @Test void forgottenCheckoutDoesNotInventPresenceOnFollowingDays() {
    preparePresence();
    db.update("INSERT INTO issued_access VALUES('access','p',TIMESTAMP '2026-12-10 00:00:00','{}','[]')");
    db.update("INSERT INTO presence_reports VALUES('r1','s1','access','p','kiosk','Original kiosk',TIMESTAMP '2026-12-11 09:00:00',NULL,'p/2026-12-11')");
    var service=at("2026-12-13T18:00:00Z");
    assertEquals(480L,service.detail("p",day).get("reportedMinutes"));
    assertEquals(0L,service.today("p").get("reportedMinutes"));
    assertTrue(service.days(day.plusDays(2),day.plusDays(2),null).isEmpty());
    assertTrue(service.days(day.plusDays(1),day.plusDays(1),null).isEmpty());
  }
}
