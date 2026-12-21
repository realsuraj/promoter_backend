package com.kiosk.backend;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PromoterInventoryTest {
  private static final String INVENTORY = "/api/v1/promoter/inventory";
  private static final String POLICY = "/api/v1/admin/inventory-policy";
  private static final Principal PROMOTER = new Principal("user", "EMP1", "PROMOTER", "Test Promoter", "staff");
  private static final Principal ADMIN = new Principal("admin", "admin", "ADMIN", "Admin", null);
  private static final Principal OWNER = new Principal("owner", "owner", "SUPER_ADMIN", "Owner", null);
  private final ObjectMapper json = new ObjectMapper();
  private JdbcTemplate db;
  private AuditEvents audit;

  @BeforeEach
  void setUp() throws Exception {
    var source = new JdbcDataSource();
    source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
    TestDatabaseSchema.populate(source);
    TestDatabaseSchema.populateInventoryAudit(source);
    db = new JdbcTemplate(source);
    audit = new AuditEvents(db, json);
    db.update("INSERT INTO locations(id,name) VALUES('assigned','Assigned Kiosk'),('other','Other Kiosk')");
    db.update("INSERT INTO promoters(id,employee_code,name,location_id) VALUES('staff','EMP1','Test Promoter','assigned')");
    db.update("INSERT INTO products(id,sku,name,price,product_role,units_per_carton) VALUES('mini','MINI','Mini',0,'CHILD',430)");
    db.update("INSERT INTO products(id,sku,name,price,product_role,available_at_all_locations) VALUES('private','OTHER','Other',0,'CHILD',FALSE)");
    db.update("INSERT INTO product_available_locations(product_id,location_id) VALUES('private','other')");
    db.update("INSERT INTO back_office_location_stock(location_id,product_id,cartons,pcs) VALUES('assigned','mini',2,20),('other','mini',3,50)");
  }

  @Test
  void updatesIndividualBalancesAndShowsPromoterInEventManagement() throws Exception {
    var api = api("2026-12-16T06:00:00Z");
    api.perform(get(INVENTORY).requestAttr("principal", PROMOTER))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.locationId").value("assigned"))
        .andExpect(jsonPath("$.products.length()").value(1))
        .andExpect(jsonPath("$.products[0].pcs").value(20))
        .andExpect(jsonPath("$.products[0].looseUnits").value(20));
    var submission = count(UUID.randomUUID(), "assigned", "PCS", 14, 20);
    save(api, "mini", submission, 200);
    save(api, "mini", submission, 200);
    save(api, "mini", count(UUID.randomUUID(), "assigned", "LOOSE_UNITS", 0, 20), 409);
    save(api, "mini", count(UUID.randomUUID(), "assigned", "KIOSK", 12, 0), 200);
    save(api, "mini", count(UUID.randomUUID(), "assigned", "BOXES", 1, 2), 200);
    save(api, "mini", count(UUID.randomUUID(), "assigned", "BOXES", 1, 1), 200);
    assertEquals(new BackOfficeBalance(1, 14), BackOfficeBalance.read(db, "assigned", "mini"));
    assertEquals(new BackOfficeBalance(3, 50), BackOfficeBalance.read(db, "other", "mini"));
    assertEquals(12, db.queryForObject("SELECT stock FROM product_location_stock WHERE product_id='mini' AND location_id='assigned'", Integer.class));
    assertEquals(4, db.queryForObject("SELECT count(*) FROM audit_events WHERE actor_role='PROMOTER'", Integer.class));
    assertEquals(12, db.queryForObject("SELECT physical_count FROM kiosk_inventory_movements WHERE kind='COUNT' AND actor_login='EMP1'", Integer.class));
    assertEquals(0, db.queryForObject("SELECT expected_count FROM kiosk_inventory_movements WHERE kind='COUNT' AND actor_login='EMP1'", Integer.class));
    long id = db.queryForObject("SELECT id FROM audit_events WHERE inventory_submission_id=?", Long.class, submission.get("submissionId").toString());
    api.perform(get("/api/v1/admin/audit-events/" + id).requestAttr("principal", OWNER))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.actorName").value("Test Promoter"))
        .andExpect(jsonPath("$.actorLogin").value("EMP1"))
        .andExpect(jsonPath("$.payload.details.location").value("Assigned Kiosk"))
        .andExpect(jsonPath("$.payload.changes[0].before").value(20))
        .andExpect(jsonPath("$.payload.changes[0].after").value(14));
  }

  @Test
  void enforcesLocationProductAndMondayPolicyOnTheServer() throws Exception {
    var sunday = api("2026-12-13T18:29:59Z");
    var monday = api("2026-12-13T18:30:00Z");
    var tuesday = api("2026-12-14T18:30:00Z");
    sunday.perform(put(POLICY).requestAttr("principal", PROMOTER).contentType("application/json").content("{\"mondayOnly\":true}"))
        .andExpect(status().isForbidden());
    sunday.perform(put(POLICY).requestAttr("principal", ADMIN).contentType("application/json").content("{\"mondayOnly\":true}"))
        .andExpect(status().isOk());
    sunday.perform(get(INVENTORY).requestAttr("principal", PROMOTER))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.canUpdate").value(false));
    var submission = count(UUID.randomUUID(), "assigned", "LOOSE_UNITS", 15, 20);
    save(sunday, "mini", submission, 403);
    save(monday, "mini", count(UUID.randomUUID(), "other", "KIOSK", 8, 0), 409);
    save(monday, "private", count(UUID.randomUUID(), "assigned", "KIOSK", 8, 0), 409);
    save(monday, "mini", submission, 200);
    save(tuesday, "mini", submission, 200);
    save(tuesday, "mini", count(UUID.randomUUID(), "assigned", "LOOSE_UNITS", 4, 15), 403);
    assertEquals(new BackOfficeBalance(2, 15), BackOfficeBalance.read(db, "assigned", "mini"));
  }

  private MockMvc api(String instant) {
    return MockMvcBuilders.standaloneSetup(
        new PromoterInventoryController(db, audit, Clock.fixed(Instant.parse(instant), ZoneOffset.UTC)),
        new AuditEventsController(audit)).build();
  }

  private static Map<String, Object> count(UUID id, String location, String balance, int quantity, int expected) {
    var body = new LinkedHashMap<String, Object>(Map.of("submissionId", id, "locationId", location, "balance", balance,
        "quantity", quantity, "expectedQuantity", expected));
    if (balance.equals("BOXES")) body.put("expectedUnitsPerBox", 430);
    return body;
  }

  private void save(MockMvc api, String productId, Map<String, Object> body, int code) throws Exception {
    api.perform(put(INVENTORY + "/products/" + productId).requestAttr("principal", PROMOTER)
            .contentType("application/json").content(json.writeValueAsString(body)))
        .andExpect(status().is(code));
  }
}
