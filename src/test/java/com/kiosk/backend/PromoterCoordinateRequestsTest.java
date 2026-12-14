package com.kiosk.backend;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class PromoterCoordinateRequestsTest {
  private static final Principal PROMOTER = new Principal("user", "1001", "PROMOTER", "Promoter", "promoter");
  private static final Principal ADMIN = new Principal("admin", "admin", "ADMIN", "Administrator", null);
  private JdbcTemplate database;
  private PromoterCoordinateRequests requests;

  @BeforeEach void setUp() throws Exception {
    var source = new DriverManagerDataSource(
        "jdbc:h2:mem:coordinates-" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
    TestDatabaseSchema.populate(source);
    database = new JdbcTemplate(source);
    database.update("INSERT INTO locations(id,name) VALUES('site','Site'),('other','Other')");
    database.update("""
        INSERT INTO promoters(id,employee_code,name,location_id,latitude,longitude) VALUES
        ('promoter','1001','Promoter','site',19.100000,72.100000),('other-promoter','1002','Other','site',NULL,NULL)
        """);
    requests = new PromoterCoordinateRequests(database, mock(AuditEvents.class));
  }

  @Test void keepsCoordinatesPendingUntilApprovalAndOnlyUpdatesTheSubmittingProfile() {
    var first = requests.submit(PROMOTER, fix("site", false));
    assertEquals(first, requests.submit(PROMOTER, fix("site", false)));
    assertEquals("PENDING", requests.latestStatus("promoter", "site"));
    assertEquals(first.get("id"), requests.pendingByPromoter().get("promoter").get("id"));
    assertEquals(new BigDecimal("19.100000"), latitude("promoter"));
    assertThrows(ResponseStatusException.class,
        () -> requests.review(ADMIN, "other-promoter", first.get("id"), new PromoterCoordinateRequests.Review("APPROVED")));

    var approved = new PromoterCoordinateRequests.Review("APPROVED");
    assertEquals(Map.of("status", "APPROVED"), requests.review(ADMIN, "promoter", first.get("id"), approved));
    assertEquals(Map.of("status", "APPROVED"), requests.review(ADMIN, "promoter", first.get("id"), approved));
    assertEquals(new BigDecimal("19.234567"), latitude("promoter"));
    assertNull(latitude("other-promoter"));
    assertTrue(requests.pendingByPromoter().isEmpty());
  }

  @Test void rejectsMockedGpsAndProtectsAgainstStaleAssignments() {
    assertThrows(ResponseStatusException.class, () -> requests.submit(PROMOTER, fix("site", true)));
    assertThrows(ResponseStatusException.class, () -> requests.submit(PROMOTER, fix("other", false)));
    var first = requests.submit(PROMOTER, fix("site", false));
    requests.review(ADMIN, "promoter", first.get("id"), new PromoterCoordinateRequests.Review("REJECTED"));
    assertEquals("REJECTED", requests.latestStatus("promoter", "site"));
    assertEquals(new BigDecimal("19.100000"), latitude("promoter"));

    var stale = requests.submit(PROMOTER, fix("site", false));
    database.update("UPDATE promoters SET location_id='other' WHERE id='promoter'");
    assertThrows(ResponseStatusException.class,
        () -> requests.review(ADMIN, "promoter", stale.get("id"), new PromoterCoordinateRequests.Review("APPROVED")));
    assertTrue(requests.pendingByPromoter().isEmpty());
    assertNull(requests.latestStatus("promoter", "other"));
  }

  private BigDecimal latitude(String id) {
    return database.queryForObject("SELECT latitude FROM promoters WHERE id=?", BigDecimal.class, id);
  }

  private static PromoterCoordinateRequests.Submission fix(String location, boolean mocked) {
    return new PromoterCoordinateRequests.Submission("promoter", location, new BigDecimal("19.234567"), new BigDecimal("72.345678"),
        8.0, Instant.now(), mocked);
  }
}
