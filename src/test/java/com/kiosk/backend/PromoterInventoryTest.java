package com.kiosk.backend;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PromoterInventoryTest {
  private static final String INVENTORY = "/api/v1/promoter/inventory";
  private static final Principal PROMOTER = new Principal("user", "EMP1", "PROMOTER", "Test Promoter", "staff");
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
    var api = api();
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
  void scheduleLocksNewCountsButAllowsAcknowledgedRetries() throws Exception {
    var api = api();
    var submission = count(UUID.randomUUID(), "assigned", "LOOSE_UNITS", 15, 20);
    save(api, "mini", submission, 200);
    var today = LocalDate.now(InventorySchedule.ZONE);
    String settings = "/api/v1/admin/settings/inventory-schedule";
    var weekly = Map.of("frequency", "WEEKLY", "weekday", today.plusDays(1).getDayOfWeek().getValue(), "monthDay", 1);
    api.perform(put(settings).requestAttr("principal", PROMOTER).contentType("application/json").content(json.writeValueAsString(weekly)))
        .andExpect(status().isForbidden());
    api.perform(put(settings).requestAttr("principal", OWNER).contentType("application/json").content(json.writeValueAsString(weekly)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.canUpdate").value(false));
    api.perform(get(INVENTORY).requestAttr("principal", PROMOTER))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.schedule.frequency").value("WEEKLY"))
        .andExpect(jsonPath("$.schedule.nextUpdateDate").value(today.plusDays(1).toString()))
        .andExpect(jsonPath("$.canUpdate").value(false));
    save(api, "mini", submission, 200);
    save(api, "mini", count(UUID.randomUUID(), "assigned", "PCS", 4, 15), 409);
    save(api, "mini", count(UUID.randomUUID(), "assigned", "KIOSK", 8, 0), 409);
    api.perform(put(settings).requestAttr("principal", OWNER).contentType("application/json")
        .content(json.writeValueAsString(Map.of("frequency", "MONTHLY", "weekday", 1, "monthDay", today.getDayOfMonth()))))
        .andExpect(status().isOk()).andExpect(jsonPath("$.canUpdate").value(true));
    save(api, "mini", count(UUID.randomUUID(), "other", "KIOSK", 8, 0), 409);
    save(api, "private", count(UUID.randomUUID(), "assigned", "KIOSK", 8, 0), 409);
    save(api, "mini", count(UUID.randomUUID(), "assigned", "PCS", 4, 15), 200);
    assertEquals(new BackOfficeBalance(2, 4), BackOfficeBalance.read(db, "assigned", "mini"));
    assertEquals(LocalDate.of(2027, 2, 28), new InventorySchedule("MONTHLY", 1, 31).nextAllowed(LocalDate.of(2027, 2, 1)));
  }

  private MockMvc api() {
    return MockMvcBuilders.standaloneSetup(
        new PromoterInventoryController(db, audit),
        new InventoryScheduleController(db),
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
