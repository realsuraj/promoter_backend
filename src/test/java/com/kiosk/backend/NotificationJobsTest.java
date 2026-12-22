package com.kiosk.backend;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.server.ResponseStatusException;

import java.time.ZonedDateTime;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class NotificationJobsTest {
  private static final ZonedDateTime REPORT_TIME = ZonedDateTime.parse("2026-06-01T08:00:00+05:30[Asia/Kolkata]");
  private final NotificationMail mail = mock(NotificationMail.class);
  private JdbcTemplate db;
  private NotificationJobs jobs;
  @TempDir Path state;

  @BeforeEach
  void setUp() throws Exception {
    var source = new JdbcDataSource();
    source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
    TestDatabaseSchema.populate(source);
    db = new JdbcTemplate(source);
    db.update("INSERT INTO locations(id,name) VALUES('market','Market'),('mall','Mall')");
    db.update("INSERT INTO promoters(id,employee_code,name,location_id) VALUES('staff','EMP1','Test Promoter','market')");
    db.update("""
        INSERT INTO products(id,sku,name,price,product_role,units_per_carton,minimum_stock,back_office_minimum_stock,available_at_all_locations)
        VALUES('mini','MINI','Mini',0,'CHILD',10,5,22,FALSE)
        """);
    db.update("INSERT INTO product_available_locations(product_id,location_id) VALUES('mini','market')");
    jobs = new NotificationJobs(db, mail, new DataSourceTransactionManager(source));
    when(mail.configured()).thenReturn(true);
  }

  @Test
  void settingsRequireSuperAdminAndValidRecipients() {
    var settings = new NotificationSettingsController(db, mail, mock(AuditEvents.class));
    var request = new MockHttpServletRequest();
    request.setAttribute("principal", new Principal("admin", "admin", "ADMIN", "Admin", null));
    var enabled = new NotificationSettingsController.Update("sales@example.com", true, false, true,
        "stock@example.com", true, 0);
    assertEquals(403, assertThrows(ResponseStatusException.class, () -> settings.update(request, enabled)).getStatusCode().value());

    request.setAttribute("principal", new Principal("owner", "owner", "SUPER_ADMIN", "Owner", null));
    var invalid = new NotificationSettingsController.Update("sales@example.com", true, false, false, "", true, 0);
    assertEquals(400, assertThrows(ResponseStatusException.class, () -> settings.update(request, invalid)).getStatusCode().value());
    assertEquals(new NotificationSettingsController.Preferences("sales@example.com", true, false, true,
        "stock@example.com", true, 1), settings.update(request, enabled).preferences());
    var stale = new NotificationSettingsController.Update("other@example.com", true, false, false, "", false, 0);
    assertEquals(409, assertThrows(ResponseStatusException.class, () -> settings.update(request, stale)).getStatusCode().value());
  }

  @Test
  void savesAndDeliversMultipleRecipientsWithoutExposingTheirAddresses() throws Exception {
    var settings = new NotificationSettingsController(db, mail, mock(AuditEvents.class));
    var request = new MockHttpServletRequest();
    request.setAttribute("principal", new Principal("owner", "owner", "SUPER_ADMIN", "Owner", null));
    String sales = String.join(", ", java.util.stream.IntStream.range(0, 12)
        .mapToObj(index -> "sales-reports-" + index + "@example.com").toList());
    var invalid = new NotificationSettingsController.Update(sales + ", invalid", true, false, false, "", false, 0);
    assertEquals(400, assertThrows(ResponseStatusException.class, () -> settings.update(request, invalid)).getStatusCode().value());
    var update = new NotificationSettingsController.Update(sales, true, false, false,
        "stock@example.com, backup@example.com, stock@example.com", true, 0);
    var saved = settings.update(request, update).preferences();
    assertEquals(sales, saved.salesEmail());
    assertEquals("stock@example.com, backup@example.com", saved.stockEmail());
    jobs.deliver(REPORT_TIME);
    verify(mail).send(eq(saved.salesEmail()), startsWith("Daily sales report"), anyString());
    verify(mail).send(eq(saved.stockEmail()), startsWith("Low stock alert"), anyString());

    var message = new jakarta.mail.internet.MimeMessage(jakarta.mail.Session.getInstance(new java.util.Properties()));
    NotificationMail.setRecipients(message, saved.stockEmail());
    assertEquals(null, message.getRecipients(jakarta.mail.Message.RecipientType.TO));
    assertEquals(2, message.getRecipients(jakarta.mail.Message.RecipientType.BCC).length);
  }

  @Test
  void sendsSelectedSalesPeriodsUsingIstAndSkipsDeliveredPeriods() {
    db.update("UPDATE notification_settings SET sales_email='sales@example.com',daily_sales=TRUE,weekly_sales=TRUE,monthly_sales=TRUE");
    db.update("""
        INSERT INTO sales(id,transaction_id,promoter_id,created_at,total_amount,status,location_id,deleted_at,deleted_by) VALUES
          ('included','1','staff',TIMESTAMP '2026-05-30 18:30:00',120.50,'CONFIRMED','market',NULL,NULL),
          ('next-day','2','staff',TIMESTAMP '2026-05-31 18:30:00',200,'CONFIRMED','market',NULL,NULL),
          ('rejected','3','staff',TIMESTAMP '2026-05-31 00:00:00',300,'REJECTED','market',NULL,NULL),
          ('deleted','4','staff',TIMESTAMP '2026-05-31 00:00:00',400,'CONFIRMED','market',TIMESTAMP '2026-05-31 01:00:00','admin')
        """);
    db.update("""
        INSERT INTO sale_items(id,sale_id,product_id,product_name,quantity,unit_price)
        VALUES('item1','included','mini','Mini',2,30.25),('item2','included','mini','Mini',2,30)
        """);

    jobs.deliver(REPORT_TIME);
    jobs.deliver(REPORT_TIME.plusMinutes(15));

    verify(mail).send(eq("sales@example.com"), eq("Daily sales report | 31 May 2026"),
        contains("Market | Orders 1 | Items 4 | INR 120.50"));
    verify(mail).send(eq("sales@example.com"), eq("Weekly sales report | 25 May 2026 to 31 May 2026"),
        contains("Sales revenue: INR 120.50"));
    verify(mail).send(eq("sales@example.com"), eq("Monthly sales report | 1 May 2026 to 31 May 2026"),
        contains("Confirmed orders: 1"));
    verify(mail, times(3)).send(anyString(), anyString(), anyString());
  }

  @Test
  void missingKioskBalanceCannotTriggerKioskOrCombinedAlerts() {
    db.update("UPDATE notification_settings SET stock_email='stock@example.com',stock_alerts=TRUE");
    db.update("UPDATE products SET back_office_minimum_stock=0,total_minimum_stock=10 WHERE id='mini'");
    jobs.deliver(REPORT_TIME);
    verify(mail, never()).send(anyString(), anyString(), anyString());
    db.update("INSERT INTO product_location_stock(location_id,product_id,stock) VALUES('market','mini',0)");
    jobs.deliver(REPORT_TIME.plusMinutes(15));
    verify(mail).send(anyString(), eq("Low stock alert | 2 balances"), contains("0 minis available"));
  }

  @Test
  void stockAlertsUseLocationOverridesInEachArea() {
    db.update("UPDATE notification_settings SET stock_email='stock@example.com',stock_alerts=TRUE");
    db.update("UPDATE products SET back_office_minimum_stock=0 WHERE id='mini'");
    db.update("INSERT INTO product_location_stock(location_id,product_id,stock) VALUES('market','mini',0)");
    db.update("""
        INSERT INTO product_location_stock_minimums(product_id,location_id,area,minimum_stock)
        VALUES('mini','market','KIOSK',0),('mini','market','BACK_OFFICE',10)
        """);
    jobs.deliver(REPORT_TIME);
    verify(mail).send(eq("stock@example.com"), eq("Low stock alert | 1 balance"),
        contains("Market | Back office | Mini (MINI) | 0 minis available, minimum 10"));
    assertEquals("BACK_OFFICE", db.queryForObject("SELECT area FROM notification_low_stock", String.class));
  }

  @Test
  void stockAlertsRetryFailuresAndRearmAfterRecovery() {
    db.update("UPDATE notification_settings SET stock_email='stock@example.com',stock_alerts=TRUE");
    db.update("INSERT INTO product_location_stock(location_id,product_id,stock) VALUES('market','mini',0)");
    db.update("INSERT INTO back_office_location_stock(location_id,product_id,cartons,pcs) VALUES('market','mini',2,2)");
    doThrow(new IllegalStateException("SMTP delivery failed")).doNothing().when(mail).send(anyString(), anyString(), anyString());

    jobs.deliver(REPORT_TIME);
    assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM notification_low_stock", Integer.class));
    jobs.deliver(REPORT_TIME.plusMinutes(15));
    jobs.deliver(REPORT_TIME.plusMinutes(30));
    assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM notification_low_stock", Integer.class));
    verify(mail, times(2)).send(eq("stock@example.com"), eq("Low stock alert | 2 balances"), argThat(body ->
        body.contains("Market | Back office | Mini (MINI) | 22 minis available, minimum 22")
            && body.contains("Market | Kiosk | Mini (MINI) | 0 minis available, minimum 5") && !body.contains("Mall")));

    db.update("UPDATE back_office_location_stock SET pcs=3");
    jobs.deliver(REPORT_TIME.plusMinutes(45));
    assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM notification_low_stock", Integer.class));
    db.update("UPDATE back_office_location_stock SET pcs=2");
    jobs.deliver(REPORT_TIME.plusMinutes(60));
    verify(mail).send(eq("stock@example.com"), eq("Low stock alert | 1 balance"), contains("Back office"));
    verify(mail, times(3)).send(anyString(), anyString(), anyString());
  }

  @Test
  void totalMinimumUsesCombinedStockAtEachLocation() {
    db.update("UPDATE notification_settings SET stock_email='stock@example.com',stock_alerts=TRUE");
    db.update("UPDATE products SET minimum_stock=0,back_office_minimum_stock=0,total_minimum_stock=27 WHERE id='mini'");
    db.update("INSERT INTO product_location_stock(location_id,product_id,stock) VALUES('market','mini',5)");
    db.update("INSERT INTO back_office_location_stock(location_id,product_id,cartons,pcs) VALUES('market','mini',2,2)");
    jobs.deliver(REPORT_TIME);
    jobs.deliver(REPORT_TIME.plusMinutes(15));
    verify(mail).send(eq("stock@example.com"), eq("Low stock alert | 1 balance"),
        contains("Market | Total (kiosk + back office) | Mini (MINI) | 27 minis available, minimum 27"));
    assertEquals("TOTAL", db.queryForObject("SELECT area FROM notification_low_stock", String.class));
  }

  @Test
  void verifiesGoogleBeforeStoringAnEncryptedSenderCredential() throws Exception {
    String stateFile = state.resolve("jwt-secret").toString();
    var credentials = new NotificationCredentials(stateFile);
    var smtp = spy(new NotificationMail(db, credentials, "", 587, "", "", "", false));
    var controller = new NotificationSenderController(db, smtp, credentials, mock(AuditEvents.class));
    var request = new MockHttpServletRequest();
    var response = new MockHttpServletResponse();
    String email = "reports@example.com";
    String password = "abcdabcdabcdabcd";
    var update = new NotificationSenderController.Update("GOOGLE_WORKSPACE", email, "abcd abcd abcd abcd", 0);
    request.setAttribute("principal", new Principal("admin", "admin", "ADMIN", "Admin", null));
    assertEquals(403, assertThrows(ResponseStatusException.class, () -> controller.update(request, response, update)).getStatusCode().value());
    request.setAttribute("principal", new Principal("owner", "owner", "SUPER_ADMIN", "Owner", null));
    doThrow(new jakarta.mail.AuthenticationFailedException()).doNothing().when(smtp).verifyGoogle(email, password);
    assertEquals(422, assertThrows(ResponseStatusException.class, () -> controller.update(request, response, update)).getStatusCode().value());
    assertEquals("SERVER_SMTP", smtp.sender().provider());
    var saved = controller.update(request, response, update);
    assertEquals(new NotificationSenderController.SenderSettings("GOOGLE_WORKSPACE", email, true, 1), saved);
    assertEquals(saved, controller.read(request, response));
    assertEquals("no-store", response.getHeader("Cache-Control"));
    assertNotEquals(password, smtp.sender().encryptedPassword());
    assertEquals(password, new NotificationCredentials(stateFile).decrypt(email, smtp.sender().encryptedPassword()));
    assertEquals(409, assertThrows(ResponseStatusException.class, () -> controller.update(request, response, update)).getStatusCode().value());
  }
}
