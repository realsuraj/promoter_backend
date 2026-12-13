package com.kiosk.backend;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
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
  private MockMvc api;

  @BeforeEach
  void setUp() {
    var source = new JdbcDataSource();
    source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
    new ResourceDatabasePopulator(new ClassPathResource("db/migration/V6__audit_events.sql")).execute(source);
    audit = new AuditEvents(new JdbcTemplate(source), new ObjectMapper().findAndRegisterModules());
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
