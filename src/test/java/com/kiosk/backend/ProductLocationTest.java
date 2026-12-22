package com.kiosk.backend;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ProductLocationTest {
  private JdbcTemplate database;
  private ProductPricingService products;

  @BeforeEach void setUp() throws Exception {
    var source = new DriverManagerDataSource(
        "jdbc:h2:mem:location-" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
    TestDatabaseSchema.populate(source);
    database = new JdbcTemplate(source);
    database.update("INSERT INTO locations(id,name) VALUES('north','North'),('south','South'),('west','West')");
    products = new ProductPricingService(database);
  }

  @Test void appliesSelectedLocationsWithoutChangingExistingProductDefaultsOrStock() {
    products.save("global", Map.of("name", "Global", "totalPrice", 100), true);
    products.save("local", Map.of("name", "Local", "totalPrice", 100, "locationIds", List.of("north", "west")), true);

    assertEquals(List.of("global", "local"), catalogIds("north"));
    assertEquals(List.of("global"), catalogIds("south"));
    assertEquals(List.of("global", "local"), catalogIds("west"));
    assertEquals(0, database.queryForObject("SELECT COUNT(*) FROM product_location_stock", Integer.class));
    ProductPricingService.requireAvailableAt(database, "local", "north");
    assertThrows(ResponseStatusException.class, () -> ProductPricingService.requireAvailableAt(database, "local", "south"));
  }

  @Test void restrictsOfflineSelectionsAndPacksWithNoLocalChildProducts() {
    products.save("bag", Map.of("name", "Bag", "totalPrice", 199, "totalQuantity", 10), true);
    products.save("mini", Map.of("name", "Mini", "role", "CHILD", "parentIds", List.of("bag"),
        "locationIds", List.of("north")), true);

    assertEquals(List.of("mini", "bag"), catalogIds("north"));
    assertEquals(List.of(), catalogIds("south"));
    assertEquals(2, products.mobileCatalog("north", List.of("bag")).size());
    assertThrows(IllegalArgumentException.class, () -> products.mobileCatalog("south", List.of("mini")));
  }

  @Test void rejectsDuplicateMissingOrEmptyLocationSelections() {
    for (List<String> ids : List.of(List.<String>of(), List.of("unknown"), List.of("north", "north"))) {
      assertThrows(ResponseStatusException.class, () -> products.save("local",
          Map.of("name", "Test", "totalPrice", 100, "locationIds", ids), true));
    }
    assertEquals(0, database.queryForObject("SELECT COUNT(*) FROM products", Integer.class));
  }

  private List<Object> catalogIds(String locationId) {
    return products.mobileCatalog(locationId, null).stream().map(product -> product.get("id")).toList();
  }
}
