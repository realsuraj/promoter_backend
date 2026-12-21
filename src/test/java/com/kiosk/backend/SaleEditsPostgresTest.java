package com.kiosk.backend;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="KIOSK_RESTORE_TEST_JDBC_URL", matches=".+")
class SaleEditsPostgresTest {
  @Test void onlySuperAdminCanCorrectSaleAndStockChangesCommitTogether() {
    try(var pg=new PostgresTestDatabase("sale_edit_test")) {
      var source=pg.dataSource();
      Flyway.configure().dataSource(source).schemas("sale_edit_test").defaultSchema("sale_edit_test").load().migrate();
      var db=new JdbcTemplate(source);
      var transaction=new TransactionTemplate(new DataSourceTransactionManager(source));
      var audit=new AuditEvents(db,new ObjectMapper());
      var api=new ApiController(db,null,null,null,audit);
      db.update("INSERT INTO locations(id,name) VALUES ('old','Original kiosk'),('new','Correct kiosk')");
      db.update("""
          INSERT INTO promoters(id,employee_code,name,location_id)
          VALUES ('first','EMP1','First promoter','old'),('second','EMP2','Second promoter','old')
          """);
      db.update("""
          INSERT INTO products(id,sku,name,product_role,price,total_quantity) VALUES
            ('box','BOX','Pack','PARENT',10,2),('mini','MINI','Mini','CHILD',0,1),
            ('alt','ALT','Alternate mini','CHILD',0,1)
          """);
      db.update("INSERT INTO product_parents(child_id,parent_id) VALUES ('mini','box'),('alt','box')");
      db.update("""
          INSERT INTO product_location_stock(product_id,location_id,stock)
          VALUES ('box','old',10),('mini','old',20),('box','new',8),('alt','new',3)
          """);
      var service=new PackSalesService(db);
      var mobileRequest=Map.<String,Object>of("items",List.of(Map.of("productId","box","quantity",1,
          "children",List.of(Map.of("productId","mini","quantity",2)))));
      transaction.executeWithoutResult(status -> service.create("first","device-key",mobileRequest));
      String saleId=db.queryForObject("SELECT id FROM sales WHERE idempotency_key='device-key'",String.class);
      String itemId=service.historyItems(saleId).get(0).get("itemId").toString();
      var superAdmin=request("SUPER_ADMIN");
      var admin=request("ADMIN");
      var corrected=new SaleEdits.Item(itemId,"box",BigDecimal.valueOf(2),new BigDecimal("18.50"),
          List.of(new SaleEdits.Child("alt",BigDecimal.valueOf(4))));
      var edit=draft(0,"CONFIRMED",corrected);

      assertEquals(HttpStatus.FORBIDDEN,assertThrows(ResponseStatusException.class,
          () -> api.editSale(admin,saleId,edit)).getStatusCode());
      assertEquals(HttpStatus.CONFLICT,assertThrows(ResponseStatusException.class,
          () -> transaction.executeWithoutResult(status -> api.editSale(superAdmin,saleId,edit))).getStatusCode());
      assertEquals(9,stock(db,"box","old"));
      assertEquals(8,stock(db,"box","new"));
      assertEquals(18,stock(db,"mini","old"));
      assertEquals(0,db.queryForObject("SELECT edit_version FROM sales WHERE id=?",Integer.class,saleId));
      assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM audit_events WHERE record_id=?",Integer.class,saleId));

      db.update("UPDATE product_location_stock SET stock=9 WHERE product_id='alt' AND location_id='new'");
      transaction.executeWithoutResult(status -> api.editSale(superAdmin,saleId,edit));
      assertEquals(10,stock(db,"box","old"));
      assertEquals(20,stock(db,"mini","old"));
      assertEquals(6,stock(db,"box","new"));
      assertEquals(5,stock(db,"alt","new"));
      var sale=api.sales(superAdmin).get(0);
      assertEquals("CORRECTED-1",sale.get("orderNumber"));
      assertEquals("Original kiosk",sale.get("location"));
      assertEquals("Correct kiosk",sale.get("saleLocation"));
      assertEquals("second",sale.get("promoterId"));
      assertEquals("2026-12-21T05:15:00Z",sale.get("createdAt"));
      assertEquals(new BigDecimal("35.00"),sale.get("amount"));
      assertEquals(new BigDecimal("37.00"),service.historyItems(saleId).get(0).get("totalAmount"));
      assertEquals("CORRECTED-1",service.create("first","device-key",mobileRequest).get("transactionId"));
      assertEquals(HttpStatus.CONFLICT,assertThrows(ResponseStatusException.class,
          () -> transaction.executeWithoutResult(status -> api.editSale(superAdmin,saleId,edit))).getStatusCode());

      transaction.executeWithoutResult(status -> api.editSale(superAdmin,saleId,draft(1,"REJECTED",corrected)));
      assertEquals(8,stock(db,"box","new"));
      assertEquals(9,stock(db,"alt","new"));
      assertEquals("REJECTED",db.queryForObject("SELECT status FROM sales WHERE id=?",String.class,saleId));
      assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM audit_events WHERE record_id=? AND action='UPDATE' AND actor_role='SUPER_ADMIN'",Integer.class,saleId));

      db.update("UPDATE products SET status='Inactive' WHERE id IN ('box','alt')");
      var historical=new SaleEdits.Item(itemId,"box",BigDecimal.ONE,new BigDecimal("18.50"),
          List.of(new SaleEdits.Child("alt",BigDecimal.valueOf(2))));
      transaction.executeWithoutResult(status -> api.editSale(superAdmin,saleId,draft(2,"CONFIRMED",historical)));
      assertEquals(7,stock(db,"box","new"));
      assertEquals(7,stock(db,"alt","new"));
    }
  }

  private static SaleEdits.Draft draft(int version,String status,SaleEdits.Item item) {
    return new SaleEdits.Draft(BigDecimal.valueOf(version),"CORRECTED-1","second","new",
        "2026-12-21T10:45:00+05:30",status,new BigDecimal("35.00"),List.of(item));
  }

  private static int stock(JdbcTemplate db,String product,String location) {
    return db.queryForObject("SELECT stock FROM product_location_stock WHERE product_id=? AND location_id=?",
        Integer.class,product,location);
  }

  private static MockHttpServletRequest request(String role) {
    var request=new MockHttpServletRequest();
    request.setAttribute("principal",new Principal("staff","staff",role,"Staff account",null));
    return request;
  }
}
