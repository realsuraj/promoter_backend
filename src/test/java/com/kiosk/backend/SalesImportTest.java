package com.kiosk.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.web.server.ResponseStatusException;
import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringJUnitConfig(SalesImportTest.Config.class)
class SalesImportTest {
  @Configuration @EnableTransactionManagement
  static class Config {
    @Bean DataSource source() { return new DriverManagerDataSource("jdbc:h2:mem:imports;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", ""); }
    @Bean JdbcTemplate database(DataSource source) { return new JdbcTemplate(source); }
    @Bean DataSourceTransactionManager transactionManager(DataSource source) { return new DataSourceTransactionManager(source); }
    @Bean ObjectMapper mapper() { return new ObjectMapper(); }
    @Bean LocationEvidenceService locationEvidence(JdbcTemplate database) { return new LocationEvidenceService(database); }
    @Bean SalesImportService imports(JdbcTemplate database, ObjectMapper mapper, LocationEvidenceService locationEvidence) { return new SalesImportService(database, mapper, locationEvidence); }
    @Bean AccessFileService access(JdbcTemplate database, ObjectMapper mapper) { return new AccessFileService(database, mapper); }
  }
  @org.springframework.beans.factory.annotation.Autowired JdbcTemplate database;
  @org.springframework.beans.factory.annotation.Autowired DataSource source;
  @org.springframework.beans.factory.annotation.Autowired SalesImportService service;
  @org.springframework.beans.factory.annotation.Autowired AccessFileService access;
  @org.springframework.beans.factory.annotation.Autowired ObjectMapper mapper;
  String accessId;

  @BeforeEach void reset() {
    database.execute("DROP ALL OBJECTS");
    new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
    database.update("INSERT INTO promoters(id,employee_code,name,mobile,email,location,location_id,target_hours,status) VALUES('promoter','EMP001','Test Candidate',NULL,NULL,'Kiosk','location',8,'Active')");
    database.update("INSERT INTO products(id,sku,name,category,price,stock,status,product_type) VALUES('product','SKU','Admin product','Accessories',12.5,10,'Active','SALE')");
    database.update("INSERT INTO product_location_stock(product_id,location_id,stock) VALUES('product','location',10)");
    access.issue("promoter", "fixture-password", List.of("product"));
    accessId = database.queryForObject("SELECT id FROM issued_access", String.class);
  }

  @Test void issuedFileIsEncryptedAndPasswordProtected() throws Exception {
    var envelope = access.issue("promoter", "fixture-password", List.of("product"));
    String serialized = mapper.writeValueAsString(envelope);
    assertFalse(serialized.contains("Test Candidate"));
    assertFalse(serialized.contains("fixture-password"));
    JsonNode packageData = decrypt(envelope, "fixture-password");
    assertEquals("promoter", packageData.path("profile").path("id").asText());
    assertEquals("product", packageData.path("products").get(0).path("id").asText());
    assertThrows(javax.crypto.AEADBadTagException.class, () -> decrypt(envelope, "wrong-password"));
    java.nio.file.Files.writeString(java.nio.file.Path.of("target", "test-access.kiosk"), serialized);
  }

  @Test void rejectsMissingAssignmentsAndInactiveCandidates() {
    assertThrows(IllegalArgumentException.class, () -> access.issue("promoter", "bad", List.of("product")));
    assertThrows(IllegalArgumentException.class, () -> access.issue("promoter", "password1", List.of()));
    assertThrows(IllegalArgumentException.class, () -> access.issue("promoter", "password1", List.of("missing")));
    database.update("UPDATE promoters SET status='Inactive'");
    assertThrows(IllegalArgumentException.class, () -> access.issue("promoter", "password1", List.of("product")));
  }

  @Test void promotersAtSameKioskShareCanonicalLocationAndStock() {
    database.update("INSERT INTO promoters(id,employee_code,name,location,location_id,target_hours,status) VALUES('promoter-2','EMP002','Second Candidate','Kiosk','promoter-2',8,'Active')");
    database.update("INSERT INTO product_location_stock(product_id,location_id,stock) VALUES('product','promoter-2',5)");

    KioskApplication.canonicalizePromoterLocations(database);

    assertEquals("kiosk", database.queryForObject("SELECT location_id FROM promoters WHERE id='promoter'", String.class));
    assertEquals("kiosk", database.queryForObject("SELECT location_id FROM promoters WHERE id='promoter-2'", String.class));
    assertEquals(15, database.queryForObject("SELECT stock FROM product_location_stock WHERE product_id='product' AND location_id='kiosk'", Integer.class));
    assertEquals(15, database.queryForObject("SELECT stock FROM products WHERE id='product'", Integer.class));
  }

  @Test void importMatchesAssignedProductsWithoutCreatingProductsOrProfiles() {
    var backup = backup();
    assertEquals(1, service.importBackup(backup).get("salesAdded"));
    assertEquals(8, stock());
    assertEquals(1, service.importBackup(backup).get("salesSkipped"));
    assertEquals(8, stock());
    assertEquals(1, count("products"));
    assertEquals(1, count("promoters"));
    assertEquals("product", database.queryForObject("SELECT product_id FROM sale_items", String.class));
    assertEquals("25.00", database.queryForObject("SELECT total_amount FROM sales", java.math.BigDecimal.class).toString());
  }

  @Test void rejectsUnissuedFilesUnassignedProductsAndAlteredPrices() {
    var backup = backup();
    backup.get("kiosk_export_sales").get(0).put("access_id", "unknown");
    assertThrows(IllegalArgumentException.class, () -> service.importBackup(backup));
    backup.get("kiosk_export_sales").get(0).put("access_id", accessId);
    backup.get("kiosk_export_sales").get(0).put("items_json", "[{\"productId\":\"missing\",\"quantity\":2,\"unitPrice\":12.5}]");
    assertThrows(IllegalArgumentException.class, () -> service.importBackup(backup));
    backup.get("kiosk_export_sales").get(0).put("items_json", "[{\"productId\":\"product\",\"quantity\":2,\"unitPrice\":1}]");
    assertThrows(IllegalArgumentException.class, () -> service.importBackup(backup));
    assertEquals(0, count("sales"));
    assertEquals(10, stock());
  }

  @Test void failedPresenceValidationRollsBackSalesAndStock() {
    var backup = backup();
    backup.get("kiosk_export_presence").add(presence("2026-12-11T00:00:00Z", "other-location"));
    assertThrows(IllegalArgumentException.class, () -> service.importBackup(backup));
    assertEquals(0, count("sales"));
    assertEquals(0, count("presence_reports"));
    assertEquals(10, stock());
  }

  @Test void presenceIsIdempotentAndOpenCheckinsCanBeClosed() {
    var backup = backup();
    backup.get("kiosk_export_sales").clear();
    backup.get("kiosk_export_presence").add(presence(null, "location"));
    assertEquals(1, service.importBackup(backup).get("presenceAdded"));
    assertEquals(1, service.importBackup(backup).get("presenceSkipped"));
    backup.get("kiosk_export_presence").set(0, presence("2026-12-11T10:00:00Z", "location"));
    assertEquals(1, service.importBackup(backup).get("presenceUpdated"));
    assertEquals(1, service.importBackup(backup).get("presenceSkipped"));
    assertEquals(1, count("presence_reports"));
    var request = new MockHttpServletRequest();
    request.setAttribute("principal", new Principal("admin", "admin", "ADMIN", "Admin", null));
    var records = new ApiController(database, null, null, new LocationEvidenceService(database)).adminPresence(request);
    assertEquals("Reported", records.get(0).get("status"));
    assertEquals(0, records.get(0).get("verifiedMinutes"));
    assertEquals(60L, records.get(0).get("reportedMinutes"));
  }

  @Test void insufficientStockAndChangedDuplicateSalesAreRejectedAtomically() {
    var backup = backup();
    var second = new HashMap<>(backup.get("kiosk_export_sales").get(0));
    second.put("sale_id", "second");
    second.put("items_json", "[{\"productId\":\"product\",\"quantity\":20,\"unitPrice\":12.5}]");
    backup.get("kiosk_export_sales").add(second);
    assertThrows(IllegalArgumentException.class, () -> service.importBackup(backup));
    assertEquals(10, stock());
    assertEquals(0, count("sales"));
    backup.get("kiosk_export_sales").remove(1);
    service.importBackup(backup);
    backup.get("kiosk_export_sales").get(0).put("items_json", "[{\"productId\":\"product\",\"quantity\":3,\"unitPrice\":12.5}]");
    assertThrows(IllegalArgumentException.class, () -> service.importBackup(backup));
    assertEquals(8, stock());
  }

  @Test void newerAccessFilesAcknowledgeImportedSales() throws Exception {
    service.importBackup(backup());
    var next = decrypt(access.issue("promoter", "new-password", List.of("product")), "new-password");
    assertEquals("local-sale", next.path("acknowledgedSales").get(0).path("saleId").asText());
    assertEquals(8, next.path("products").get(0).path("availableQuantity").asInt());
  }

  @Test void onlyAdministratorsCanIssueAccessFilesAndImportReturns() {
    var request = new MockHttpServletRequest();
    request.setAttribute("principal", new Principal("user", "EMP001", "PROMOTER", "Candidate", "promoter"));
    assertThrows(ResponseStatusException.class, () -> new AccessFileController(access).issue(request, "promoter", new AccessFileController.IssueRequest("password1", List.of("product"))));
    assertThrows(ResponseStatusException.class, () -> new SalesImportController(service).importSales(request, List.of()));
  }

  @Test void readerAcceptsOnlySalesAndPresenceAndNeverExecutesSql() throws Exception {
    String sql = "CREATE TABLE kiosk_export_sales (owner_id TEXT, access_id TEXT, sale_id TEXT, server_transaction_id TEXT, created_at_utc TEXT, status TEXT, items_json TEXT);\n"
        + "CREATE TABLE kiosk_export_presence (owner_id TEXT, access_id TEXT, presence_id TEXT, presence_json TEXT);\n";
    var parsed = SqlBackupReader.read(List.of(file(sql)));
    assertEquals(0, service.importBackup(parsed).get("salesAdded"));
    assertThrows(IllegalArgumentException.class, () -> SqlBackupReader.read(List.of(file(sql + "DROP TABLE products;"))));
    assertThrows(IllegalArgumentException.class, () -> SqlBackupReader.read(List.of(file("CREATE TABLE kiosk_export_products (owner_id TEXT);"))));
    assertEquals(1, count("products"));
  }

  private MockMultipartFile file(String sql) { return new MockMultipartFile("files", "return.sql", "application/sql", sql.getBytes(StandardCharsets.UTF_8)); }
  private int stock() { return database.queryForObject("SELECT stock FROM products WHERE id='product'", Integer.class); }
  private int count(String table) { return database.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class); }
  private Map<String, List<Map<String, String>>> backup() {
    var sale = new HashMap<>(Map.of("owner_id", "promoter", "access_id", accessId, "sale_id", "local-sale", "created_at_utc", "2026-12-11T09:00:00Z", "status", "PENDING", "items_json", "[{\"productId\":\"product\",\"quantity\":2,\"unitPrice\":12.5}]"));
    return Map.of("kiosk_export_sales", new ArrayList<>(List.of(sale)), "kiosk_export_presence", new ArrayList<>());
  }
  private Map<String, String> presence(String checkout, String location) {
    return new HashMap<>(Map.of("owner_id", "promoter", "access_id", accessId, "presence_id", "local-presence", "presence_json",
      "{\"locationId\":\"" + location + "\",\"checkedInAtUtc\":\"2026-12-11T09:00:00Z\",\"checkedOutAtUtc\":" + (checkout == null ? "null" : "\"" + checkout + "\"") + "}"));
  }
  private JsonNode decrypt(Map<String, Object> envelope, String password) throws Exception {
    var decoder = Base64.getDecoder();
    var key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(new PBEKeySpec(password.toCharArray(), decoder.decode(envelope.get("salt").toString()), 210000, 256)).getEncoded();
    var cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, decoder.decode(envelope.get("nonce").toString())));
    return mapper.readTree(cipher.doFinal(decoder.decode(envelope.get("ciphertext").toString())));
  }
}
