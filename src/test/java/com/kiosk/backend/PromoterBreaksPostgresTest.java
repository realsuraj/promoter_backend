package com.kiosk.backend;

import jakarta.servlet.http.HttpServletRequest;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named="KIOSK_RESTORE_TEST_JDBC_URL", matches=".+")
class PromoterBreaksPostgresTest {
  @Test void tracksAuthorizedBreaksAndClosesThemWhenTheDevicePunchOutArrives() {
    String schema = "break_test";
    try (var postgres = new PostgresTestDatabase(schema)) {
      var source = postgres.dataSource();
      Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).load().migrate();
      var db = new JdbcTemplate(source);
      var transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
      var breaks = new PromoterBreaksController(db);
      var punches = new PromoterPunches(db);
      db.update("INSERT INTO locations(id,name) VALUES ('kiosk','Main kiosk')");
      db.update("""
          INSERT INTO promoters(id,employee_code,name,location_id)
          VALUES ('p','EMP1','Promoter One','kiosk'),('other','EMP2','Promoter Two','kiosk')
          """);
      var promoter = request("PROMOTER", "p");
      var other = request("PROMOTER", "other");
      var manager = request("PROMOTER_MANAGER", null);
      var inventory = request("INVENTORY_MANAGER", null);
      var tea = breaks.adminTypes(manager, null).stream().filter(type -> type.label().equals("Tea break"))
          .findFirst().orElseThrow();
      assertEquals(15, tea.durationMinutes());
      assertEquals(3, breaks.adminTypes(manager, null).size());
      assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
          () -> breaks.updateType(manager, tea.id(), new PromoterBreaksController.TypeSettings("Tea break", true, 0)))
          .getStatusCode());
      assertEquals(HttpStatus.FORBIDDEN,
          assertThrows(ResponseStatusException.class, () -> breaks.adminTypes(inventory, null)).getStatusCode());
      assertFalse(breaks.status(promoter, "device-punch").punchSynced());

      var in = OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(10).truncatedTo(ChronoUnit.MILLIS);
      assertTrue(punches.save("p", Map.of("presenceId","device-punch","locationId","kiosk","checkedInAt",in.toString())));
      assertFalse(breaks.status(other, "device-punch").punchSynced());
      breaks.configurePromoter(manager, "p", tea.id(), new PromoterBreaksController.PromoterTypeSettings(false));
      assertEquals(2, breaks.status(promoter, "device-punch").types().size());
      var input = new PromoterBreaksController.StartBreak("device-punch", tea.id(), UUID.randomUUID());
      assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
          () -> transaction.execute(status -> breaks.start(promoter, input))).getStatusCode());
      breaks.configurePromoter(manager, "p", tea.id(), new PromoterBreaksController.PromoterTypeSettings(true));

      var open = transaction.execute(status -> breaks.start(promoter, input)).activeBreak();
      assertEquals(input.requestId(), open.id());
      assertEquals(15, open.plannedMinutes());
      assertEquals(open.id(), transaction.execute(status -> breaks.start(promoter, input)).activeBreak().id());
      assertEquals(65, breaks.updateType(manager, tea.id(),
          new PromoterBreaksController.TypeSettings("Tea break", true, 65)).durationMinutes());
      assertEquals(65, breaks.status(promoter, "device-punch").types().stream()
          .filter(type -> type.id().equals(tea.id())).findFirst().orElseThrow().durationMinutes());
      assertEquals(15, breaks.status(promoter, "device-punch").activeBreak().plannedMinutes());
      var second = new PromoterBreaksController.StartBreak("device-punch", tea.id(), UUID.randomUUID());
      assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
          () -> transaction.execute(status -> breaks.start(promoter, second))).getStatusCode());
      assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
          () -> transaction.execute(status -> breaks.end(other, open.id()))).getStatusCode());
      assertNull(transaction.execute(status -> breaks.end(promoter, open.id())).activeBreak());
      assertNull(transaction.execute(status -> breaks.end(promoter, open.id())).activeBreak());
      var next = transaction.execute(status -> breaks.start(promoter, second)).activeBreak();
      assertEquals(second.requestId(), next.id());
      assertEquals(65, next.plannedMinutes());
      assertEquals(65, breaks.updateType(manager, tea.id(),
          new PromoterBreaksController.TypeSettings("Morning break", false, null)).durationMinutes());
      assertEquals(second.requestId(), breaks.status(promoter, "device-punch").activeBreak().id());

      var workDate = db.queryForObject("SELECT work_date FROM attendance_days WHERE promoter_id='p'", LocalDate.class);
      assertEquals(2, breaks.report(manager, workDate, workDate, "p").size());
      assertTrue(breaks.report(manager, workDate, workDate, "other").isEmpty());
      // A queued punch-out may arrive after a break starts or after it is manually ended.
      var checkout = open.startedAt().minusSeconds(1).truncatedTo(ChronoUnit.MILLIS);
      assertTrue(punches.save("p", Map.of("presenceId","device-punch","locationId","kiosk",
          "checkedInAt",in.toString(),"checkedOutAt",checkout.toString())));
      assertFalse(breaks.status(promoter, "device-punch").punchSynced());
      var rows = breaks.report(manager, workDate, workDate, null);
      assertEquals(2, rows.size());
      assertTrue(rows.stream().allMatch(row -> row.entry().endedAt().equals(row.entry().startedAt())));
      assertTrue(rows.stream().allMatch(row -> row.entry().label().equals("Tea break")));
      db.update("UPDATE presence_reports SET deleted_at=? WHERE promoter_id='p'", in.toLocalDateTime());
      assertTrue(breaks.report(manager, workDate, workDate, null).isEmpty());
    }
  }

  private static HttpServletRequest request(String role, String promoterId) {
    var request = mock(HttpServletRequest.class);
    when(request.getAttribute("principal")).thenReturn(new Principal("id","login",role,"Name",promoterId));
    return request;
  }
}
