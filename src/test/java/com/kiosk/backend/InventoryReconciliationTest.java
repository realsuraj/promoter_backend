package com.kiosk.backend;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.*;
import java.util.UUID;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class InventoryReconciliationTest {
  private static final Principal OWNER = new Principal("owner", "owner", "SUPER_ADMIN", "Owner", null);
  private static final Principal MANAGER = new Principal("manager", "manager", "INVENTORY_MANAGER", "Manager", null);
  private static final Principal PROMOTER = new Principal("staff-account", "staff", "PROMOTER", "Staff", "staff");
  private static final String REPORT = "/api/v1/admin/inventory-management/reconciliation";
  private final ZoneId zone = ZoneId.of("Asia/Kolkata");
  private JdbcTemplate db;
  private MockMvc mvc;
  private LocalDate today;

  @BeforeEach void setup() throws Exception {
    var source = new JdbcDataSource();
    source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
    TestDatabaseSchema.populate(source);
    db = new JdbcTemplate(source) {
      @Override public List<Map<String,Object>> queryForList(String sql, Object... args) {
        return super.queryForList(sql.replace(" FOR KEY SHARE", " FOR UPDATE"), args);
      }
    };
    // Simulate snapshots from the production PostgreSQL stock-history trigger.
    db.execute("CREATE TABLE kiosk_stock_history (id BIGINT GENERATED ALWAYS AS IDENTITY,product_id VARCHAR(36),location_id VARCHAR(80),observed_at TIMESTAMP WITH TIME ZONE,balance INTEGER)");
    // H2 casts zoned timestamps to DATE in the session zone. Extract the IST
    // calendar date explicitly so midnight has the same boundary as PostgreSQL.
    db.execute("""
        CREATE VIEW kiosk_daily_stock AS
        SELECT location_id,product_id,business_date,balance AS closing_stock FROM (
          SELECT *, ROW_NUMBER() OVER(PARTITION BY product_id,location_id,business_date
              ORDER BY observed_at DESC,id DESC) AS rn FROM (
            SELECT *, CAST(FORMATDATETIME(observed_at,'yyyy-MM-dd','en','Asia/Kolkata') AS DATE) AS business_date
            FROM kiosk_stock_history
          ) dated
        ) d WHERE rn=1
        """);
    db.update("INSERT INTO locations(id,name) VALUES('kiosk','Kiosk A')");
    db.update("INSERT INTO promoters(id,employee_code,name,location_id) VALUES('staff','EMP','Staff','kiosk')");
    db.update("INSERT INTO products(id,sku,name,price,units_per_carton) VALUES('pack','PACK','Wafer pack',10,10)");
    db.update("INSERT INTO product_location_stock(product_id,location_id,stock) VALUES('pack','kiosk',100)");
    db.update("INSERT INTO back_office_location_stock(location_id,product_id,cartons) VALUES('kiosk','pack',5)");
    today = LocalDate.now(zone);
    var start = today.atStartOfDay(zone).toOffsetDateTime().plusNanos(1000000);
    db.update("UPDATE kiosk_inventory_tracking SET started_at=?", start);
    db.update("INSERT INTO kiosk_inventory_movements(product_id,location_id,occurred_at,kind,delta) VALUES('pack','kiosk',?,'OPENING',100)", start);
    var audit = mock(AuditEvents.class);
    mvc = MockMvcBuilders.standaloneSetup(new InventoryReconciliationController(db), new BackOfficeInventoryController(db,audit),
        new ApiController(db,mock(TokenService.class),new BCryptPasswordEncoder(),new LocationEvidenceService(db),audit)).build();
  }

  @Test void transferSaleAndPhysicalTallyReconcileTheActualStock() throws Exception {
    mvc.perform(post("/api/v1/admin/back-office-inventory/transfers").requestAttr("principal",MANAGER)
        .contentType("application/json").content("""
            {"requestId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","locationId":"kiosk","productId":"pack","boxes":5,"expectedUnitsPerBox":10}
            """)).andExpect(status().isOk()).andExpect(jsonPath("$.unitsMoved").value(50));
    mvc.perform(post("/api/v1/sales").requestAttr("principal",PROMOTER).header("Idempotency-Key","sale-1")
        .contentType("application/json").content("{\"items\":[{\"productId\":\"pack\",\"quantity\":60}]}"))
        .andExpect(status().isOk());
    mvc.perform(get(REPORT).param("date",today.toString()).param("locationId","kiosk").requestAttr("principal",OWNER))
        .andExpect(status().isOk()).andExpect(jsonPath("$.rows[0].opening").value(100))
        .andExpect(jsonPath("$.rows[0].inward").value(50)).andExpect(jsonPath("$.rows[0].salesOutward").value(60))
        .andExpect(jsonPath("$.rows[0].expectedClosing").value(90)).andExpect(jsonPath("$.rows[0].systemClosing").value(90));
    String tally = "{\"locationId\":\"kiosk\",\"quantity\":87,\"expectedStock\":90,\"submissionId\":\"" + UUID.randomUUID() + "\"}";
    for (int i=0;i<2;i++) mvc.perform(post("/api/v1/admin/products/pack/physical-count").requestAttr("principal",MANAGER)
        .contentType("application/json").content(tally)).andExpect(status().isOk());
    assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM kiosk_inventory_movements WHERE kind='COUNT'",Integer.class));
    mvc.perform(get(REPORT).param("date",today.toString()).param("locationId","kiosk").requestAttr("principal",OWNER))
        .andExpect(status().isOk()).andExpect(jsonPath("$.partial").value(true)).andExpect(jsonPath("$.rows[0].expectedClosing").value(90))
        .andExpect(jsonPath("$.rows[0].systemClosing").value(87)).andExpect(jsonPath("$.rows[0].tallyAdjustment").value(-3))
        .andExpect(jsonPath("$.rows[0].latestTally.expected").value(90)).andExpect(jsonPath("$.rows[0].latestTally.physical").value(87))
        .andExpect(jsonPath("$.rows[0].latestTally.variance").value(-3)).andExpect(jsonPath("$.rows[0].unexplainedDifference").value(0));
    mvc.perform(get(REPORT).param("date",today.toString()).param("locationId","kiosk").requestAttr("principal",MANAGER))
        .andExpect(status().isForbidden());
    String managerReport = "/api/v1/admin/inventory-dashboard/reconciliation";
    mvc.perform(get(managerReport).param("date",today.toString()).param("locationId","kiosk").requestAttr("principal",MANAGER))
        .andExpect(status().isOk()).andExpect(jsonPath("$.rows[0].latestTally.variance").value(-3));
    mvc.perform(get(managerReport).param("date",today.toString()).param("locationId","kiosk").requestAttr("principal",PROMOTER))
        .andExpect(status().isForbidden());
    mvc.perform(get(REPORT).param("date",today.minusDays(1).toString()).param("locationId","kiosk").requestAttr("principal",OWNER))
        .andExpect(status().isOk()).andExpect(jsonPath("$.available").value(false));
  }

  @Test void rangeAggregatesMovementsAcrossDaysAndKeepsEveryCountDiscrepancy() throws Exception {
    LocalDate from = today.minusDays(2), to = today.minusDays(1);
    var start = from.atStartOfDay(zone).toOffsetDateTime();
    db.update("UPDATE kiosk_inventory_tracking SET started_at=?",start.minusDays(1));
    db.update("UPDATE kiosk_inventory_movements SET occurred_at=? WHERE kind='OPENING'",start.minusDays(1));
    db.update("""
        INSERT INTO kiosk_stock_history(product_id,location_id,observed_at,balance) VALUES
        ('pack','kiosk',?,100),('pack','kiosk',?,87),('pack','kiosk',?,100),('pack','kiosk',?,999)
        """,start.minusHours(1),start.plusHours(10),start.plusDays(1).plusHours(10),start.plusDays(2));
    db.update("""
        INSERT INTO kiosk_inventory_movements(product_id,location_id,occurred_at,kind,delta) VALUES
        ('pack','kiosk',?,'INWARD',50),('pack','kiosk',?,'SALE',-60),
        ('pack','kiosk',?,'INWARD',20),('pack','kiosk',?,'SALE',-10),('pack','kiosk',?,'SALE',-999)
        """, start.plusHours(2),start.plusHours(3),start.plusDays(1).plusHours(2),start.plusDays(1).plusHours(3),start.plusDays(2));
    db.update("""
        INSERT INTO kiosk_inventory_movements(product_id,location_id,occurred_at,kind,delta,expected_count,physical_count,actor_login) VALUES
        ('pack','kiosk',?,'COUNT',-3,90,87,'staff'),('pack','kiosk',?,'COUNT',3,97,100,'staff'),
        ('pack','kiosk',?,'COUNT',0,100,100,'manager')
        """,start.plusHours(9),start.plusDays(1).plusHours(8),start.plusDays(1).plusHours(9));
    mvc.perform(get(REPORT).param("from",from.toString()).param("to",to.toString()).param("locationId","kiosk").requestAttr("principal",OWNER))
        .andExpect(status().isOk()).andExpect(jsonPath("$.partial").value(false))
        .andExpect(jsonPath("$.rows[0].opening").value(100)).andExpect(jsonPath("$.rows[0].inward").value(70))
        .andExpect(jsonPath("$.rows[0].salesOutward").value(70)).andExpect(jsonPath("$.rows[0].expectedClosing").value(100))
        .andExpect(jsonPath("$.rows[0].systemClosing").value(100)).andExpect(jsonPath("$.rows[0].tallyAdjustment").value(0))
        .andExpect(jsonPath("$.rows[0].countEvents").value(3)).andExpect(jsonPath("$.rows[0].countVariances").value(2))
        .andExpect(jsonPath("$.rows[0].latestTally.variance").value(0)).andExpect(jsonPath("$.rows[0].unexplainedDifference").value(0));
    mvc.perform(get("/api/v1/admin/inventory-dashboard/reconciliation").param("from",from.toString()).param("to",to.toString())
        .param("locationId","kiosk").requestAttr("principal",MANAGER)).andExpect(status().isOk())
        .andExpect(jsonPath("$.rows[0].countVariances").value(2));
    mvc.perform(get(REPORT).param("from",to.toString()).param("to",from.toString()).param("locationId","kiosk").requestAttr("principal",OWNER))
        .andExpect(status().isBadRequest());
    mvc.perform(get(REPORT).param("from",from.toString()).param("to",today.plusDays(1).toString()).param("locationId","kiosk").requestAttr("principal",OWNER))
        .andExpect(status().isBadRequest());
    mvc.perform(get(REPORT).param("from",from.toString()).param("locationId","kiosk").requestAttr("principal",OWNER))
        .andExpect(status().isBadRequest());
  }

  @Test void earlierSalesAreInformationalAndRespectKioskStatusAndIstBoundaries() throws Exception {
    var day = today.minusDays(1);
    var midnight = day.atStartOfDay(zone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    db.update("INSERT INTO locations(id,name) VALUES('other','Other')");
    db.update("""
        INSERT INTO sales(id,transaction_id,promoter_id,created_at,total_amount,status,location_id) VALUES
        ('a','a','staff',?,20,'CONFIRMED','kiosk'),('b','b','staff',?,20,'CONFIRMED','kiosk'),
        ('c','c','staff',?,20,'REJECTED','kiosk'),('d','d','staff',?,20,'CONFIRMED','other'),
        ('e','e','staff',?,20,'CONFIRMED','kiosk'),('f','f','staff',?,20,'CONFIRMED','kiosk')
        """,midnight,midnight.minusSeconds(1),midnight,midnight,midnight,midnight.plusDays(1).plusNanos(1000000));
    db.update("UPDATE sales SET deleted_at=?,deleted_by='owner' WHERE id='e'",midnight);
    db.update("""
        INSERT INTO sale_items(id,sale_id,product_id,product_name,quantity,unit_price,children_json)
        SELECT id,id,'pack','Wafer pack',2,10,'[{"productId":"mini","productName":"Mini","quantity":8}]' FROM sales
        """);
    for (var end : List.of(day,today)) {
      var response = mvc.perform(get(REPORT).param("from",day.toString()).param("to",end.toString())
          .param("locationId","kiosk").requestAttr("principal",OWNER))
          .andExpect(status().isOk()).andExpect(jsonPath("$.earlierSales.length()").value(2))
          .andExpect(jsonPath("$.earlierSales[0].pieces").value(8))
          .andExpect(jsonPath("$.earlierSales[1].units").value(2));
      if (end.equals(today)) response.andExpect(jsonPath("$.rows[0].salesOutward").value(0))
          .andExpect(jsonPath("$.rows[0].systemClosing").value(100))
          .andExpect(jsonPath("$.rows[0].unexplainedDifference").value(0));
      else response.andExpect(jsonPath("$.available").value(false));
    }
  }

  @Test void closingWatchDistinguishesExplicitZeroFromMissingAndExcludesLaterUpdates() throws Exception {
    var date = today.minusDays(1);
    var start = date.atStartOfDay(zone).toOffsetDateTime();
    db.update("INSERT INTO locations(id,name) VALUES('other','Other')");
    db.update("""
        INSERT INTO kiosk_stock_history(product_id,location_id,observed_at,balance) VALUES
        ('pack','kiosk',?,0),('pack','kiosk',?,12),('pack','other',?,7)
        """,start.minusDays(2),start.plusDays(1),start.plusDays(1));
    String url = "/api/v1/admin/kiosk-stock-closing";
    mvc.perform(get(url).param("date",date.toString()).requestAttr("principal",OWNER))
        .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
        .andExpect(jsonPath("$[0].locationId").value("kiosk")).andExpect(jsonPath("$[0].stock").value(0));
    mvc.perform(get(url).param("date",today.plusDays(1).toString()).requestAttr("principal",OWNER))
        .andExpect(status().isBadRequest());
    mvc.perform(get(url).param("date",date.toString()).requestAttr("principal",PROMOTER))
        .andExpect(status().isForbidden());
    mvc.perform(get(REPORT).param("date",today.toString()).param("locationId","other").requestAttr("principal",OWNER))
        .andExpect(status().isOk()).andExpect(jsonPath("$.rows[0].recorded").value(false));
  }

  @Test void quietDaysCarryForwardAndOnlyStockIncreasesAreInward() throws Exception {
    var day = today.minusDays(1);
    var start = day.atStartOfDay(zone).toOffsetDateTime();
    db.update("UPDATE kiosk_inventory_tracking SET started_at=?",start.minusDays(5));
    db.update("INSERT INTO kiosk_stock_history(product_id,location_id,observed_at,balance) VALUES('pack','kiosk',?,12),('pack','kiosk',?,15)",
        start.minusDays(3),start.plusHours(2));
    db.update("""
        INSERT INTO kiosk_inventory_movements(product_id,location_id,occurred_at,kind,delta) VALUES
        ('pack','kiosk',?,'ADJUSTMENT',5),('pack','kiosk',?,'ADJUSTMENT',-2)
        """,start,start.plusHours(2));
    mvc.perform(get(REPORT).param("date",day.toString()).param("locationId","kiosk").requestAttr("principal",OWNER))
        .andExpect(status().isOk()).andExpect(jsonPath("$.rows[0].opening").value(12))
        .andExpect(jsonPath("$.rows[0].inward").value(5)).andExpect(jsonPath("$.rows[0].adjustments").value(-2))
        .andExpect(jsonPath("$.rows[0].systemClosing").value(15)).andExpect(jsonPath("$.rows[0].unexplainedDifference").value(0));
  }

  @Test void pastDayUsesOpeningAndClosingHistoryInsteadOfCurrentBalance() throws Exception {
    var date = today.minusDays(1);
    var start = date.atStartOfDay(zone).toOffsetDateTime();
    db.update("UPDATE kiosk_inventory_tracking SET started_at=?",start.minusDays(1));
    db.update("UPDATE kiosk_inventory_movements SET occurred_at=? WHERE kind='OPENING'",start.minusDays(1));
    db.update("INSERT INTO kiosk_stock_history(product_id,location_id,observed_at,balance) VALUES('pack','kiosk',?,100),('pack','kiosk',?,85)",start.minusHours(1),start.plusHours(10));
    db.update("INSERT INTO kiosk_inventory_movements(product_id,location_id,occurred_at,kind,delta) VALUES('pack','kiosk',?,'SALE',-20),('pack','kiosk',?,'SALE_REVERSAL',5)",start.plusHours(2),start.plusHours(5));
    mvc.perform(get(REPORT).param("date",date.toString()).param("locationId","kiosk").requestAttr("principal",OWNER))
        .andExpect(status().isOk()).andExpect(jsonPath("$.partial").value(false)).andExpect(jsonPath("$.rows[0].opening").value(100))
        .andExpect(jsonPath("$.rows[0].salesOutward").value(20)).andExpect(jsonPath("$.rows[0].reversals").value(5))
        .andExpect(jsonPath("$.rows[0].expectedClosing").value(85)).andExpect(jsonPath("$.rows[0].systemClosing").value(85));
  }
}
