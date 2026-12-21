package com.kiosk.backend;

import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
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

  @BeforeEach void reset() throws Exception {
    database.execute("DROP ALL OBJECTS");
    TestDatabaseSchema.populate(source);
    database.update("INSERT INTO locations(id,name) VALUES('location','Kiosk')");
    database.update("INSERT INTO promoters(id,employee_code,name,location_id) VALUES('promoter','EMP001','Test Candidate','location')");
    database.update("INSERT INTO products(id,sku,name,price) VALUES('product','SKU','Admin product',12.5)");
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

  @Test void promotersShareOneBalanceAndFollowLocationRenames() {
    database.update("INSERT INTO promoters(id,employee_code,name,location_id) VALUES('second','EMP002','Second','location')");
    database.update("UPDATE locations SET name='Renamed' WHERE id='location'");
    assertEquals(2, database.queryForObject("SELECT COUNT(*) FROM promoter_details WHERE location='Renamed'", Integer.class));
    assertEquals(1, count("product_location_stock"));
    assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
        () -> database.update("UPDATE promoters SET location_id='missing'"));
    assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
        () -> database.update("UPDATE product_location_stock SET stock=-1"));
  }

  @Test void locationDeletionProtectsStockWithoutCreatingAnUnassignedBucket() {
    var request = new MockHttpServletRequest();
    request.setAttribute("principal", new Principal("admin", "admin", "ADMIN", "Admin", null));
    var controller = new ApiController(database, null, null, new LocationEvidenceService(database), mock(AuditEvents.class));
    var error = assertThrows(ResponseStatusException.class, () -> controller.deleteLocation(request,"location"));
    assertEquals(409, error.getStatusCode().value());
    assertEquals(10, stock());
    assertEquals(1, count("locations"));
    database.update("UPDATE product_location_stock SET stock=0");
    controller.deleteLocation(request,"location");
    assertEquals(0, count("locations"));
    assertEquals(0, count("product_location_stock"));
    assertNull(database.queryForObject("SELECT location_id FROM promoters WHERE id='promoter'",String.class));
    assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
        database.update("INSERT INTO locations(id,name) VALUES('__unassigned__','Unassigned')"));
  }

  @Test void onlineSaleDeductsOnceAndDerivesLineTotals() {
    var sales = new PackSalesService(database);
    var payload = Map.<String,Object>of("items",List.of(Map.of("productId","product","quantity",2)));
    sales.create("promoter","sale-key",payload);
    sales.create("promoter","sale-key",payload);
    assertEquals(8, stock());
    assertEquals(1, count("sales"));
    var items = sales.historyItems(database.queryForObject("SELECT id FROM sales",String.class));
    assertEquals("25.00",items.get(0).get("totalAmount").toString());
  }

  @Test void importMatchesAssignedProductsWithoutCreatingProductsOrProfiles() {
    var backup = backup();
    assertEquals(1, service.importBackup(backup).get("salesAdded"));
    assertEquals(8, stock());
    assertEquals(1, service.importBackup(backup).get("salesSkipped"));
    assertEquals(8, stock());
    assertEquals(-2L, database.queryForObject("SELECT SUM(delta) FROM kiosk_inventory_movements WHERE kind='SALE'", Long.class));
    assertEquals(1, database.queryForObject("SELECT COUNT(*) FROM kiosk_inventory_movements WHERE kind='SALE'", Integer.class));
    assertEquals(1, count("products"));
    assertEquals(1, count("promoters"));
    assertEquals("product", database.queryForObject("SELECT product_id FROM sale_items", String.class));
    assertEquals("25.00", database.queryForObject("SELECT total_amount FROM sales", java.math.BigDecimal.class).toString());
  }

  @Test void adminSalesListShowsThePromotersAssignedLocation() {
    service.importBackup(backup());
    database.update("INSERT INTO locations(id,name) VALUES('other','Other Kiosk')");
    database.update("UPDATE promoters SET location_id='other' WHERE id='promoter'");
    var request = new MockHttpServletRequest();
    request.setAttribute("principal", new Principal("admin", "admin", "ADMIN", "Admin", null));
    var controller = new ApiController(database, null, null, new LocationEvidenceService(database), mock(AuditEvents.class));

    var sale = controller.sales(request).get(0);
    assertEquals("Other Kiosk", sale.get("location"));
    assertEquals("Kiosk", sale.get("saleLocation"));
    assertEquals("location", sale.get("locationId"));

    database.update("UPDATE sales SET location_id=NULL");
    assertEquals("Other Kiosk", controller.sales(request).get(0).get("location"));

    database.update("UPDATE promoters SET location_id=NULL WHERE id='promoter'");
    var sales = controller.sales(request);
    assertEquals(1, sales.size());
    assertNull(sales.get(0).get("location"));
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
    var records = new ApiController(database, null, null, new LocationEvidenceService(database), mock(AuditEvents.class)).adminPresence(request,java.time.LocalDate.of(2026,12,11),java.time.LocalDate.of(2026,12,11),"promoter");
    assertEquals("PUNCH_RECORDED", records.get(0).get("status"));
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

  @Test void mobileCsvLinksPunchAndGpsToOneDayAndReimportsSafely() throws Exception {
    var snapshot=List.of(
        "record_type,owner_id,access_id,sale_id,server_transaction_id,created_at_utc,status,items_json,presence_id,presence_json,event_id,captured_at_utc,latitude,longitude,accuracy_meters,source,mock_location,device_id,sequence_number,presence_status,distance_meters,attendance_day_id,location_id,work_date".split(","));
    String day="promoter/2026-12-11";
    String csv=String.join(",",snapshot)+"\n"
        + csvRow(snapshot,Map.of("record_type","attendance_day","owner_id","promoter","attendance_day_id",day,"work_date","2026-12-11"))
        + csvRow(snapshot,Map.of("record_type","presence","owner_id","promoter","access_id",accessId,
            "presence_id","punch","attendance_day_id",day,"presence_json",
            "{\"locationId\":\"location\",\"checkedInAtUtc\":\"2026-12-11T09:00:00Z\"}"))
        + csvRow(snapshot,Map.ofEntries(Map.entry("record_type","location_event"),Map.entry("owner_id","promoter"),
            Map.entry("access_id",accessId),Map.entry("event_id","fix"),Map.entry("captured_at_utc","2026-12-11T09:15:00Z"),
            Map.entry("latitude","19.5"),Map.entry("longitude","72.5"),Map.entry("accuracy_meters","5"),Map.entry("source","GPS"),
            Map.entry("mock_location","false"),Map.entry("device_id","phone"),Map.entry("sequence_number","1"),
            Map.entry("attendance_day_id",day),Map.entry("location_id","location"),Map.entry("presence_status","IN")));
    var parsed=CsvBackupReader.read(List.of(new MockMultipartFile("files","return.csv","text/csv",csv.getBytes(StandardCharsets.UTF_8))));
    assertEquals(1,service.importBackup(parsed).get("locationSamplesAdded"));
    assertEquals(1,service.importBackup(parsed).get("locationSamplesSkipped"));
    assertEquals(1,count("attendance_days"));
    assertEquals(day,database.queryForObject("SELECT attendance_day_id FROM location_events",String.class));
    assertEquals(day,database.queryForObject("SELECT attendance_day_id FROM presence_reports",String.class));

    var workDate = java.time.LocalDate.parse("2026-12-11");
    var attendance = new AttendanceDayService(database);
    assertEquals(new AttendanceDayService.DeletedEvidence(1,1), attendance.deleteEvidence("promoter",workDate));
    new LocationEvidenceService(database).record("promoter", Map.of("eventId","fix","deviceId","phone","sequence",1));
    assertTrue(attendance.days(workDate,workDate,"promoter").isEmpty());

    var changes = new SalesImportService.Changes();
    var restored = service.importBackup(parsed, changes);
    assertEquals(1, restored.get("presenceRestored"));
    assertEquals(1, restored.get("locationSamplesRestored"));
    assertEquals(0, restored.get("presenceSkipped"));
    assertEquals(0, restored.get("locationSamplesSkipped"));
    assertEquals(Set.of(workDate.toString()), changes.workDates());
    assertEquals(1, attendance.days(workDate,workDate,"promoter").size());
    assertEquals(1, count("presence_reports"));
    assertEquals(1, count("location_events"));

    var repeated = service.importBackup(parsed);
    assertEquals(1, repeated.get("presenceSkipped"));
    assertEquals(1, repeated.get("locationSamplesSkipped"));
    assertEquals(0, repeated.get("presenceRestored"));
    assertEquals(0, repeated.get("locationSamplesRestored"));

    String withoutParent=csv.lines().filter(line -> !line.startsWith("\"attendance_day\"")).collect(java.util.stream.Collectors.joining("\n"));
    assertThrows(IllegalArgumentException.class,() -> CsvBackupReader.read(List.of(
        new MockMultipartFile("files","return.csv","text/csv",withoutParent.getBytes(StandardCharsets.UTF_8)))));
  }

  private String csvRow(List<String> headers, Map<String,String> values) {
    return headers.stream().map(key -> "\"" + values.getOrDefault(key,"").replace("\"","\"\"") + "\"")
        .collect(java.util.stream.Collectors.joining(","))+"\n";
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
    assertThrows(ResponseStatusException.class, () -> new AccessFileController(access, mock(AuditEvents.class)).issue(request, "promoter", new AccessFileController.IssueRequest("password1", List.of("product"))));
    assertThrows(ResponseStatusException.class, () -> new SalesImportController(service, mock(AuditEvents.class)).importSales(request, List.of()));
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
  private int stock() { return database.queryForObject("SELECT stock FROM product_location_stock WHERE product_id='product'", Integer.class); }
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
