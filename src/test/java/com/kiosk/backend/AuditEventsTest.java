package com.kiosk.backend;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Map;
import java.util.UUID;

import static com.kiosk.backend.AuditEvents.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AuditEventsTest {
  private static final Principal ADMIN = new Principal("admin-id", "staff", "ADMIN", "Staff", null);
  private static final Principal OWNER = new Principal("owner-id", "owner", "SUPER_ADMIN", "Owner", null);
  private static final Filter ALL = new Filter(null, null, null, null, null, null);
  private AuditEvents audit;
  private JdbcTemplate db;
  private MockMvc api;

  @BeforeEach
  void setUp() throws Exception {
    var source = new JdbcDataSource();
    source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
    TestDatabaseSchema.populateInventoryAudit(source);
    db = new JdbcTemplate(source);
    audit = new AuditEvents(db, new ObjectMapper().findAndRegisterModules());
    api = MockMvcBuilders.standaloneSetup(new AuditEventsController(audit)).build();
  }

  @Test
  void onlySuperAdminCanReadDetailsAndExport() throws Exception {
    audit.record(ADMIN, Action.IMPORT, Resource.MOBILE_IMPORT, null, "presence.csv", Map.of("fileCount", 1));
    long id = audit.page(ALL, null, 10).events().get(0).id();
    String path = "/api/v1/admin/audit-events";
    api.perform(get(path).requestAttr("principal", ADMIN)).andExpect(status().isForbidden());
    api.perform(get(path + "/" + id).requestAttr("principal", ADMIN)).andExpect(status().isForbidden());
    api.perform(post(path + "/export").requestAttr("principal", ADMIN).contentType("application/json").content("{}"))
        .andExpect(status().isForbidden());
    api.perform(get(path + "/" + id).requestAttr("principal", OWNER)).andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.actorLogin").value("staff"))
        .andExpect(jsonPath("$.payload.details.fileCount").value(1));
  }

  @Test
  void changesHideContactValuesAndSkipIdenticalUpdates() {
    var before = Map.of("name", "Old name", "mobile", "private number");
    audit.change(ADMIN, Action.UPDATE, Resource.PROMOTER, "p1", "Old name", before, before, Map.of());
    assertTrue(audit.page(ALL, null, 10).events().isEmpty());
    audit.change(ADMIN, Action.UPDATE, Resource.PROMOTER, "p1", "New name", before,
        Map.of("name", "New name", "mobile", "new private number"), Map.of());
    long id = audit.page(ALL, null, 10).events().get(0).id();
    String payload = audit.detail(id).payload().toString();
    assertTrue(payload.contains("Old name") && payload.contains("New name") && payload.contains("Hidden"));
    assertFalse(payload.contains("private number"));
  }

  @Test
  void inventoryReviewComparesPeriodsAndProvidesScopedLedger() throws Exception {
    var zone = java.time.ZoneId.of("Asia/Kolkata");
    var today = java.time.LocalDate.now(zone);
    audit.change(ADMIN, Action.UPDATE, Resource.INVENTORY, "p1", "Wafer", Map.of("boxes", 4), Map.of("boxes", 6), Map.of());
    db.update("UPDATE audit_events SET occurred_at=?", today.minusDays(1).atStartOfDay(zone).toOffsetDateTime());
    audit.change(ADMIN, Action.UPDATE, Resource.INVENTORY, "p1", "Wafer", Map.of("boxes", 6), Map.of("boxes", 5),
        Map.of("location", "Kiosk A", "unitsSent", 20));
    audit.change(ADMIN, Action.UPDATE, Resource.PRODUCT, "p1", "Wafer", Map.of("name", "Old"), Map.of("name", "Wafer"), Map.of());
    audit.record(OWNER, Action.DELETE, Resource.SALES, "s1", "Sale", Map.of());
    String path = "/api/v1/admin/inventory-management/";
    for (String endpoint : new String[]{"activity", "events"})
      api.perform(get(path + endpoint).param("from", today.toString()).param("to", today.toString()).requestAttr("principal", ADMIN))
          .andExpect(status().isForbidden());
    api.perform(get(path + "activity").param("from", today.toString()).param("to", today.toString()).requestAttr("principal", OWNER))
        .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
        .andExpect(jsonPath("$[0].changes").value(2)).andExpect(jsonPath("$[0].previousChanges").value(1))
        .andExpect(jsonPath("$[0].transfers").value(1)).andExpect(jsonPath("$[0].unitsSent").value(20))
        .andExpect(jsonPath("$[0].catalogChanges").value(1));
    api.perform(get(path + "events").param("from", today.toString()).param("to", today.toString())
        .param("actorId", ADMIN.id()).param("productId", "p1").requestAttr("principal", OWNER))
        .andExpect(status().isOk()).andExpect(jsonPath("$.events.length()").value(2))
        .andExpect(jsonPath("$.events[1].payload.details.unitsSent").value(20))
        .andExpect(jsonPath("$.events[1].payload.changes[0].before").value(6));
    api.perform(get(path + "events").param("from", today.minusDays(93).toString()).param("to", today.toString())
        .requestAttr("principal", OWNER)).andExpect(status().isBadRequest());
  }

  @Test
  void filterPagingAndCsvExportKeepTheRecordedActor() {
    audit.record(ADMIN, Action.IMPORT, Resource.MOBILE_IMPORT, null, "=DANGEROUS()", Map.of());
    audit.rejectedImport(ADMIN, "invalid.csv", Map.of("reason", "Invalid CSV"));
    var imports = new Filter(null, null, Action.IMPORT, null, null, "staff");
    var first = audit.page(imports, null, 1);
    assertEquals("FAILED", first.events().get(0).outcome());
    assertEquals("SUCCEEDED", audit.page(imports, first.nextBefore(), 1).events().get(0).outcome());
    String csv = audit.export(OWNER, imports).get("csv").toString();
    assertTrue(csv.contains("\"'=DANGEROUS()\""));
    assertFalse(csv.contains("Event log CSV"));
    var logged = audit.page(ALL, null, 1).events().get(0);
    assertEquals("owner", logged.actorLogin());
    assertEquals("EXPORT", logged.action());
    assertEquals(2, audit.detail(logged.id()).payload().path("details").path("rows").asInt());
  }
}
