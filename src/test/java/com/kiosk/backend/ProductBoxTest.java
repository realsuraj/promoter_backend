package com.kiosk.backend;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ProductBoxTest {
  private static final String PRODUCTS = "/api/v1/admin/products";
  private static final String INVENTORY = "/api/v1/admin/back-office-inventory";
  private static final Principal ADMIN = new Principal("admin", "admin", "ADMIN", "Administrator", null);
  private final ObjectMapper json = new ObjectMapper();
  private JdbcTemplate database;
  private MockMvc mvc;

  @BeforeEach void setUp() throws Exception {
    var source = new DriverManagerDataSource(
        "jdbc:h2:mem:box-" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
    TestDatabaseSchema.populate(source);
    database = new JdbcTemplate(source) {
      @Override public List<Map<String, Object>> queryForList(String sql, Object... args) {
        // H2 supports the stronger row lock but lacks PostgreSQL's KEY SHARE syntax.
        return super.queryForList(sql.replace(" FOR KEY SHARE", " FOR UPDATE"), args);
      }
    };
    var audit = mock(AuditEvents.class);
    mvc = MockMvcBuilders.standaloneSetup(
        new ApiController(database, mock(TokenService.class), null, mock(LocationEvidenceService.class), audit),
        new BackOfficeInventoryController(database, audit)).build();
  }

  @Test void createsBoxedProductWithItsOwnFixedSize() throws Exception {
    var created = mvc.perform(post(PRODUCTS).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"name":"Sample pack","totalPrice":199,"totalQuantity":10,"unitsPerBox":24}
                """))
        .andExpect(status().isOk()).andExpect(jsonPath("$.unitsPerBox").value(24))
        .andExpect(jsonPath("$.totalQuantity").value(10)).andReturn();
    String id = json.readTree(created.getResponse().getContentAsString()).get("id").asText();

    mvc.perform(patch(PRODUCTS + "/" + id).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"name":"Renamed pack","unitsPerBox":12}
                """))
        .andExpect(status().isOk()).andExpect(jsonPath("$.name").value("Renamed pack"))
        .andExpect(jsonPath("$.unitsPerBox").value(24));
  }

  @Test void editsBackOfficeAndKioskMinimumsIndependently() throws Exception {
    database.update("INSERT INTO products(id,sku,name,price,units_per_carton,minimum_stock) VALUES('pack','PACK','Pack',20,10,3)");
    String path = PRODUCTS + "/pack/minimum-stock";
    mvc.perform(patch(path).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content("{\"backOfficeMinimumStock\":20}"))
        .andExpect(status().isOk()).andExpect(jsonPath("$.minimumStock").value(3))
        .andExpect(jsonPath("$.backOfficeMinimumStock").value(20));
    mvc.perform(patch(path).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content("{\"minimumStock\":5}"))
        .andExpect(status().isOk()).andExpect(jsonPath("$.minimumStock").value(5))
        .andExpect(jsonPath("$.backOfficeMinimumStock").value(20));
    mvc.perform(patch(path).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content("{\"minimumStock\":10,\"backOfficeMinimumStock\":1.5}"))
        .andExpect(status().isBadRequest());
    assertEquals(5, database.queryForObject("SELECT minimum_stock FROM products WHERE id='pack'", Integer.class));
  }

  @Test void setsAndRemovesLocationMinimumsWithoutChangingDefaults() throws Exception {
    database.update("INSERT INTO locations(id,name) VALUES('north','North'),('south','South')");
    database.update("""
        INSERT INTO products(id,sku,name,price,units_per_carton,minimum_stock,back_office_minimum_stock)
        VALUES('pack','PACK','Pack',20,10,5,20)
        """);
    String path = PRODUCTS + "/pack/minimum-stock";
    mvc.perform(patch(path).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"locationId":"north","minimumStock":0,"backOfficeMinimumStock":25}
                """))
        .andExpect(status().isOk()).andExpect(jsonPath("$.minimumStock").value(5))
        .andExpect(jsonPath("$.backOfficeMinimumStock").value(20))
        .andExpect(jsonPath("$.locationStocks[0].minimumOverrides.minimumStock").value(0))
        .andExpect(jsonPath("$.locationStocks[0].minimumOverrides.backOfficeMinimumStock").value(25))
        .andExpect(jsonPath("$.locationStocks[1].minimumOverrides").isEmpty());
    mvc.perform(patch(path).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"locationId":"north","minimumStock":null}
                """))
        .andExpect(status().isOk()).andExpect(jsonPath("$.locationStocks[0].minimumOverrides.minimumStock").doesNotExist())
        .andExpect(jsonPath("$.locationStocks[0].minimumOverrides.backOfficeMinimumStock").value(25));
    mvc.perform(patch(path).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"locationId":"unknown","minimumStock":1}
                """))
        .andExpect(status().isBadRequest());
  }

  @Test void configuresAnExistingProductForBackOfficeInventory() throws Exception {
    database.update("INSERT INTO locations(id,name) VALUES('kiosk','Kiosk')");
    var created = mvc.perform(post(PRODUCTS).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"name":"Sample mini","role":"CHILD","parentIds":[],"locationIds":["kiosk"]}
                """))
        .andExpect(status().isOk()).andExpect(jsonPath("$.unitsPerBox").value(nullValue())).andReturn();
    String id = json.readTree(created.getResponse().getContentAsString()).get("id").asText();
    String stockPath = INVENTORY + "/locations/kiosk/products/" + id + "/stock";
    mvc.perform(put(stockPath).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON).content("""
                {"boxes":1,"expectedBoxes":0}
                """))
        .andExpect(status().isConflict());

    mvc.perform(patch(PRODUCTS + "/" + id).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"unitsPerBox":2.5}
                """))
        .andExpect(status().isBadRequest());

    mvc.perform(patch(PRODUCTS + "/" + id).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"unitsPerBox":12}
                """))
        .andExpect(status().isOk()).andExpect(jsonPath("$.unitsPerBox").value(12));

    mvc.perform(get(PRODUCTS).requestAttr("principal", ADMIN))
        .andExpect(status().isOk()).andExpect(jsonPath("$[0].id").value(id))
        .andExpect(jsonPath("$[0].unitsPerBox").value(12))
        .andExpect(jsonPath("$[0].locationIds[0]").value("kiosk"));
    mvc.perform(get(INVENTORY).requestAttr("principal", ADMIN))
        .andExpect(status().isOk()).andExpect(jsonPath("$.stocks").isEmpty());
  }

  @Test void savesCartonSizeAndLocationStockTogether() throws Exception {
    database.update("INSERT INTO locations(id,name) VALUES('north','North')");
    database.update("INSERT INTO products(id,sku,name,price,units_per_carton) VALUES('pack','PACK','Pack',20,10)");
    database.update("INSERT INTO back_office_location_stock(location_id,product_id,cartons,pcs) VALUES('north','pack',3,2)");
    String path = INVENTORY + "/locations/north/products/pack/stock";
    mvc.perform(put(path).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"boxes":4,"expectedBoxes":2,"pcs":5,"expectedPcs":2,"unitsPerBox":12,"expectedUnitsPerBox":10}
                """))
        .andExpect(status().isConflict());
    assertEquals(10, database.queryForObject("SELECT units_per_carton FROM products WHERE id='pack'", Integer.class));

    String update = """
        {"boxes":4,"expectedBoxes":3,"pcs":5,"expectedPcs":2,"unitsPerBox":12,"expectedUnitsPerBox":10}
        """;
    for (int attempt = 0; attempt < 2; attempt++) {
      mvc.perform(put(path).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON).content(update))
          .andExpect(status().isOk());
    }
    assertEquals(12, database.queryForObject("SELECT units_per_carton FROM products WHERE id='pack'", Integer.class));
    assertEquals(4, database.queryForObject("SELECT cartons FROM back_office_location_stock WHERE product_id='pack'", Integer.class));
    assertEquals(5, database.queryForObject("SELECT pcs FROM back_office_location_stock WHERE product_id='pack'", Integer.class));
  }

  @Test void editsBoxSizeWithoutChangingStockOrCompletedTransfers() throws Exception {
    database.update("INSERT INTO locations(id,name) VALUES('north','North'),('south','South')");
    database.update("INSERT INTO products(id,sku,name,price,product_role,units_per_carton) VALUES('mini','MINI','Sample mini',0,'CHILD',24)");
    database.update("INSERT INTO back_office_location_stock(location_id,product_id,cartons) VALUES('north','mini',3),('south','mini',2)");
    database.update("INSERT INTO product_location_stock(location_id,product_id,stock) VALUES('north','mini',48)");
    String completedId = "a".repeat(32);
    database.update("INSERT INTO back_office_transfers(request_id,location_id,product_id,cartons,units) VALUES(?,'north','mini',2,48)", completedId);

    String boxSizePath = INVENTORY + "/products/mini/box-size";
    String update = """
        {"unitsPerBox":20,"expectedUnitsPerBox":24}
        """;
    for (int attempt = 0; attempt < 2; attempt++) {
      mvc.perform(put(boxSizePath).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON).content(update))
          .andExpect(status().isOk());
    }
    mvc.perform(put(boxSizePath).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON).content("""
            {"unitsPerBox":12,"expectedUnitsPerBox":24}
            """))
        .andExpect(status().isConflict());
    mvc.perform(get(PRODUCTS).requestAttr("principal", ADMIN))
        .andExpect(status().isOk()).andExpect(jsonPath("$[0].unitsPerBox").value(20));

    String transfer = """
        {"requestId":"%s","locationId":"north","productId":"mini","boxes":2,"expectedUnitsPerBox":24}
        """;
    mvc.perform(post(INVENTORY + "/transfers").requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content(transfer.formatted(completedId)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.unitsMoved").value(48));
    mvc.perform(post(INVENTORY + "/transfers").requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content(transfer.formatted("b".repeat(32))))
        .andExpect(status().isConflict());

    assertEquals(3, database.queryForObject("SELECT cartons FROM back_office_location_stock WHERE location_id='north' AND product_id='mini'", Integer.class));
    assertEquals(2, database.queryForObject("SELECT cartons FROM back_office_location_stock WHERE location_id='south' AND product_id='mini'", Integer.class));
    assertEquals(48, database.queryForObject("SELECT stock FROM product_location_stock WHERE location_id='north' AND product_id='mini'", Integer.class));
  }

  @Test void rejectsInvalidBoxSizeEdits() throws Exception {
    database.update("INSERT INTO products(id,sku,name,price,product_role,units_per_carton) VALUES('mini','MINI','Sample mini',0,'CHILD',24)");
    String path = INVENTORY + "/products/mini/box-size";
    for (String size : new String[] {"null", "0", "2.5", "2147483648"}) {
      mvc.perform(put(path).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON).content("""
              {"unitsPerBox":%s,"expectedUnitsPerBox":24}
              """.formatted(size)))
          .andExpect(status().isBadRequest());
    }
    assertEquals(24, database.queryForObject("SELECT units_per_carton FROM products WHERE id='mini'", Integer.class));
  }

  @ParameterizedTest
  @ValueSource(strings = {"CHILD", "PARENT"})
  void editsLooseUnitsAndKeepsThemWhenSendingSealedBoxes(String role) throws Exception {
    database.update("INSERT INTO locations(id,name) VALUES('kiosk','Kiosk')");
    int price = "PARENT".equals(role) ? 199 : 0;
    database.update("INSERT INTO products(id,sku,name,price,product_role,units_per_carton) VALUES('pack','PACK','Sample pack',?,?,24)", price, role);
    String stockPath = INVENTORY + "/locations/kiosk/products/pack/stock";
    mvc.perform(put(stockPath).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"boxes":3,"expectedBoxes":0,"looseMinis":11,"expectedLooseMinis":0,"expectedUnitsPerBox":20}
                """))
        .andExpect(status().isConflict());
    mvc.perform(put(stockPath).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"boxes":3,"expectedBoxes":0,"pcs":11,"expectedPcs":0,"expectedUnitsPerBox":24}
                """))
        .andExpect(status().isOk());
    mvc.perform(put(stockPath).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"boxes":3,"expectedBoxes":3,"looseMinis":10,"expectedLooseMinis":0}
                """))
        .andExpect(status().isConflict());
    mvc.perform(post(INVENTORY + "/transfers").requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"requestId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","locationId":"kiosk","productId":"pack","boxes":3}
                """))
        .andExpect(status().isOk()).andExpect(jsonPath("$.unitsMoved").value(72));
    mvc.perform(get(INVENTORY).requestAttr("principal", ADMIN))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.stocks[0].boxes").value(0))
        .andExpect(jsonPath("$.stocks[0].pcs").value(11))
        .andExpect(jsonPath("$.stocks[0].looseMinis").value(11));
  }

  @Test void rejectsInvalidBoxSizesBeforeCreatingTheProduct() throws Exception {
    for (String size : new String[] {"0", "-1", "2.5", "2147483648", "\"24\""}) {
      mvc.perform(post(PRODUCTS).requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
              .content("""
                  {"name":"Sample mini","role":"CHILD","parentIds":[],"unitsPerBox":%s}
                  """.formatted(size)))
          .andExpect(status().isBadRequest());
    }
    assertEquals(0, database.queryForObject("SELECT COUNT(*) FROM products", Integer.class));
  }

  @Test void sendsLooseUnitsWithoutABoxSizeAndOnlyAppliesEachTransferOnce() throws Exception {
    database.update("INSERT INTO locations(id,name) VALUES('kiosk','Kiosk')");
    database.update("INSERT INTO products(id,sku,name,price,product_role) VALUES('mini','MINI','Sample mini',0,'CHILD')");
    database.update("INSERT INTO back_office_location_stock(location_id,product_id,cartons,pcs) VALUES('kiosk','mini',0,11)");
    String transfer = """
        {"requestId":"%s","locationId":"kiosk","productId":"mini","looseUnits":%d}
        """;
    String firstId = "a".repeat(32);
    for (int attempt = 0; attempt < 2; attempt++) {
      mvc.perform(post(INVENTORY + "/transfers").requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
              .content(transfer.formatted(firstId, 4)))
          .andExpect(status().isOk()).andExpect(jsonPath("$.unitsMoved").value(4));
    }
    mvc.perform(get(INVENTORY).requestAttr("principal", ADMIN))
        .andExpect(status().isOk()).andExpect(jsonPath("$.stocks[0].looseMinis").value(7));
    String secondId = "b".repeat(32);
    for (String rejected : List.of(transfer.formatted(firstId, 5), transfer.formatted(secondId, 8))) {
      mvc.perform(post(INVENTORY + "/transfers").requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
              .content(rejected))
          .andExpect(status().isConflict());
    }
    mvc.perform(post(INVENTORY + "/transfers").requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content(transfer.formatted(secondId, 7)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.unitsMoved").value(7));
    mvc.perform(get(INVENTORY).requestAttr("principal", ADMIN))
        .andExpect(status().isOk()).andExpect(jsonPath("$.stocks").isEmpty());
    assertEquals(11, database.queryForObject("SELECT stock FROM product_location_stock WHERE product_id='mini' AND location_id='kiosk'", Integer.class));
    assertEquals(2, database.queryForObject("SELECT COUNT(*) FROM back_office_transfers WHERE cartons=0", Integer.class));
  }

  @Test void sendsBoxesAndLooseUnitsTogetherAndOnlyAppliesEachTransferOnce() throws Exception {
    database.update("INSERT INTO locations(id,name) VALUES('kiosk','Kiosk')");
    database.update("INSERT INTO products(id,sku,name,price,product_role,units_per_carton) VALUES('mini','MINI','Sample mini',0,'CHILD',430)");
    database.update("INSERT INTO back_office_location_stock(location_id,product_id,cartons,pcs) VALUES('kiosk','mini',2,20)");
    String transfer = """
        {"requestId":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","locationId":"kiosk","productId":"mini","boxes":%d,"looseUnits":%d,"expectedUnitsPerBox":430}
        """;
    mvc.perform(post(INVENTORY + "/transfers").requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content(transfer.formatted(1, 21)))
        .andExpect(status().isConflict());
    mvc.perform(post(INVENTORY + "/transfers").requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content(transfer.formatted(0, 0)))
        .andExpect(status().isBadRequest());
    for (int attempt = 0; attempt < 2; attempt++) {
      mvc.perform(post(INVENTORY + "/transfers").requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
              .content(transfer.formatted(1, 15)))
          .andExpect(status().isOk()).andExpect(jsonPath("$.unitsMoved").value(445));
    }
    mvc.perform(post(INVENTORY + "/transfers").requestAttr("principal", ADMIN).contentType(MediaType.APPLICATION_JSON)
            .content(transfer.formatted(1, 14)))
        .andExpect(status().isConflict());
    mvc.perform(get(INVENTORY).requestAttr("principal", ADMIN))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.stocks[0].boxes").value(1))
        .andExpect(jsonPath("$.stocks[0].looseMinis").value(5));
    assertEquals(445, database.queryForObject("SELECT stock FROM product_location_stock WHERE product_id='mini' AND location_id='kiosk'", Integer.class));
  }
}
