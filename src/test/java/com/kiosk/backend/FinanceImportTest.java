package com.kiosk.backend;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import jakarta.servlet.http.Cookie;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.zip.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class FinanceImportTest {
  private static final String ROW_IMPORTS = "/api/v1/admin/finance/row-imports/";
  private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
  @TempDir Path work;

  @Test void workbookStreamsSharedStringsAndExcelDatesAcrossSheets() throws Exception {
    Path file = work.resolve("workbook.xlsx");
    try (var out = new ZipOutputStream(Files.newOutputStream(file))) {
      part(out, "xl/workbook.xml", """
          <workbook xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
            <workbookPr date1904="1"/>
            <sheets><sheet name="First" r:id="rId1"/><sheet name="Second" r:id="rId2"/></sheets>
          </workbook>
          """);
      part(out, "xl/_rels/workbook.xml.rels", """
          <Relationships>
            <Relationship Id="rId1" Type="test/worksheet" Target="/xl/worksheets/sheet1.xml"/>
            <Relationship Id="rId2" Type="test/worksheet" Target="worksheets/sheet2.xml"/>
            <Relationship Id="rId3" Type="test/sharedStrings" Target="sharedStrings.xml"/>
          </Relationships>
          """);
      part(out, "xl/sharedStrings.xml", """
          <sst><si><r><t>Brand</t></r><r><t xml:space="preserve"> One</t></r></si></sst>
          """);
      var header = new StringBuilder("<row r=\"1\">");
      for (int i = 0; i < FinanceFile.HEADERS.size(); i++) {
        header.append("<c r=\"").append((char) ('A' + i)).append("1\" t=\"inlineStr\"><is><t>")
            .append(FinanceFile.HEADERS.get(i)).append("</t></is></c>");
      }
      header.append("</row>");
      part(out, "xl/worksheets/sheet1.xml", "<worksheet><sheetData>" + header
          + "<row r=\"3\"><c r=\"B3\"><v>1</v></c><c r=\"O3\" t=\"s\"><v>0</v></c></row></sheetData></worksheet>");
      part(out, "xl/worksheets/sheet2.xml", "<worksheet><sheetData>" + header
          + "<row r=\"2\"><c r=\"B2\" t=\"d\"><v>2026-02-03T12:00:00</v></c>"
          + "<c r=\"J2\"><v>-9.25</v></c></row></sheetData></worksheet>");
    }
    var rows = new ArrayList<String[]>();
    FinanceFile.read(file, true, rows::add);
    assertEquals(2, rows.size());
    assertEquals("1904-01-02", rows.get(0)[1]);
    assertEquals("Brand One", rows.get(0)[14]);
    assertEquals("-9.25", rows.get(1)[9]);
    assertEquals("2026-02-03", rows.get(1)[1]);
  }

  @Test
  @EnabledIfSystemProperty(named = "kiosk.finance.postgres.test", matches = "true")
  void financeAccountImportsAtomicallyAndExportsOnlyFilteredRows() throws Exception {
    String schema = "kiosk_management";
    try (var postgres = new PostgresTestDatabase(schema)) {
      verifyFinanceImport(postgres.dataSource(), schema);
    }
  }

  private void verifyFinanceImport(javax.sql.DataSource source, String schema) throws Exception {
    var db = new JdbcTemplate(source);
    var encoder = new BCryptPasswordEncoder();
    var tokens = new TokenService("finance-tests-stable-signing-key-32-characters", db, encoder);
    var worker = new FinanceImports(db, new TransactionTemplate(new DataSourceTransactionManager(source)), work.toString());
    try {
      var migrations = Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema);
      migrations.target("35").load().migrate();
      db.update("INSERT INTO finance_entries (transaction_date, brand, city, region, state) VALUES ('2025-01-01', 'Existing', '', '', '')");
      migrations.target("latest").load().migrate();
      assertEquals(1L, db.queryForObject("SELECT count(*) FROM finance.finance_entries WHERE brand = 'Existing'", Long.class));
      db.update("DELETE FROM finance.finance_entries WHERE brand = 'Existing'");
      var audit = mock(AuditEvents.class);
      var mvc = MockMvcBuilders.standaloneSetup(new FinanceController(db, worker, tokens),
          new AdminManagementController(db, encoder, audit, tokens), new AdminSessionController(tokens, audit))
          .addFilters(new AuthFilter(tokens)).build();
      String initial = "Finance-test-1234";
      db.update("INSERT INTO app_users (id,login,password_hash,role,display_name) VALUES ('owner','owner',?,'ADMIN','Owner'), ('manager','manager',?,'INVENTORY_MANAGER','Manager')",
          encoder.encode(initial), encoder.encode(initial));
      db.update("INSERT INTO super_admins (user_id) VALUES ('owner')");
      String owner = "Bearer " + tokens.login("owner", initial).get("accessToken");
      String manager = "Bearer " + tokens.login("manager", initial).get("accessToken");
      mvc.perform(post("/api/v1/admin/admins").header("Authorization", owner).contentType(MediaType.APPLICATION_JSON)
          .content("""
              {"login":"finance","name":"Finance User","password":"Finance-test-1234","role":"FINANCE"}
              """)).andExpect(status().isOk()).andExpect(jsonPath("$.role").value("FINANCE"));
      var authResponse = mvc.perform(post("/api/v1/auth/admin/login").contentType(MediaType.APPLICATION_JSON)
          .content("""
              {"username":"finance","password":"Finance-test-1234"}
              """)).andExpect(status().isOk()).andExpect(jsonPath("$.user.role").value("FINANCE")).andReturn().getResponse();
      Cookie cookie = authResponse.getCookie(AdminSessionController.COOKIE);
      assertNotNull(cookie);
      var login = new com.fasterxml.jackson.databind.ObjectMapper().readTree(authResponse.getContentAsString());
      String auth = "Bearer " + login.get("accessToken").asText();
      mvc.perform(get("/api/v1/admin/finance/dashboard").header("Authorization", manager)).andExpect(status().isForbidden());
      mvc.perform(get("/api/v1/admin/admins").header("Authorization", auth)).andExpect(status().isForbidden());

      String csv = String.join(",", FinanceFile.HEADERS) + "\r\n";
      String first = "sales,17/12/2026,\"Party, Inc\",0001,Item,003,7,1.5,1,10.25,Sale,V1,Ledger,S1,Brand A,Pune,West,MH\r\n";
      String second = "sales,2026-12-18,=1+1,0002,Item,003,-1,2,2,-2,Return,V2,Ledger,S1,Brand A,Mumbai,West,MH\r\n";
      mvc.perform(post("/api/v1/admin/finance/imports").param("filename", "sales.csv").header("Authorization", auth)
          .contentType(MediaType.APPLICATION_OCTET_STREAM).content(csv + first + second)).andExpect(status().isMethodNotAllowed());
      var firstRow = List.of("sales", "2026-12-17", "Party, Inc", "0001", "Item", "003", "7", "1.5", "1",
          "10.25", "Sale", "V1", "Ledger", "S1", "Brand A", "Pune", "West", "MH");
      var secondRow = List.of("sales", "2026-12-18", "=1+1", "0002", "Item", "003", "-1", "2", "2",
          "-2", "Return", "V2", "Ledger", "S1", "Brand A", "Mumbai", "West", "MH");
      String digest = "a".repeat(64);
      String job = ROW_IMPORTS + UUID.randomUUID();
      byte[] metadata = JSON.writeValueAsBytes(Map.of("filename", "sales.csv", "digest", digest, "rowCount", 2));
      mvc.perform(put(job).header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
          .content(metadata)).andExpect(status().isNoContent());
      mvc.perform(put(job).header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
          .content(metadata)).andExpect(status().isNoContent());
      sendBatch(mvc, auth, job, 0, List.of(firstRow));
      sendBatch(mvc, auth, job, 0, List.of(firstRow));
      mvc.perform(post(job + "/complete").header("Authorization", auth)).andExpect(status().isConflict());
      assertEquals(0L, db.queryForObject("SELECT count(*) FROM finance.finance_entries", Long.class));
      sendBatch(mvc, auth, job, 1, List.of(secondRow));
      mvc.perform(post(job + "/complete").header("Authorization", auth)).andExpect(status().isAccepted());
      mvc.perform(post(job + "/complete").header("Authorization", auth)).andExpect(status().isAccepted());
      awaitImports(worker, db);
      assertEquals(0L, db.queryForObject("SELECT count(*) FROM finance.finance_import_batches", Long.class));
      assertFalse(Files.exists(work.resolve(job.substring(ROW_IMPORTS.length()) + ".upload")));
      var firstPage = mvc.perform(get("/api/v1/admin/finance/entries").header("Authorization", auth).param("size", "1"))
          .andExpect(status().isOk()).andExpect(jsonPath("$.rows.length()").value(1))
          .andExpect(jsonPath("$.rows[0].voucher_no").value("V2")).andExpect(jsonPath("$.hasMore").value(true))
          .andReturn().getResponse();
      String cursor = new com.fasterxml.jackson.databind.ObjectMapper().readTree(firstPage.getContentAsString())
          .get("nextCursor").asText();
      mvc.perform(get("/api/v1/admin/finance/entries").header("Authorization", auth).param("size", "1").param("cursor", cursor))
          .andExpect(status().isOk()).andExpect(jsonPath("$.rows[0].voucher_no").value("V1"))
          .andExpect(jsonPath("$.hasMore").value(false));
      mvc.perform(get("/api/v1/admin/finance/entries").header("Authorization", auth).param("value_min", "0"))
          .andExpect(status().isOk()).andExpect(jsonPath("$.rows.length()").value(1))
          .andExpect(jsonPath("$.rows[0].value").value("10.25"));
      mvc.perform(get("/api/v1/admin/finance/entries").header("Authorization", auth).param("party_name", "party"))
          .andExpect(status().isOk()).andExpect(jsonPath("$.rows.length()").value(1))
          .andExpect(jsonPath("$.rows[0].voucher_no").value("V1")).andExpect(jsonPath("$.hasMore").value(false));
      mvc.perform(get("/api/v1/admin/finance/dashboard").header("Authorization", auth).param("from", "2026-12-01"))
          .andExpect(status().isOk()).andExpect(jsonPath("$.totals.value").value("8.25"))
          .andExpect(jsonPath("$.totals.rows").value("2")).andExpect(jsonPath("$.months[0].month").value("2026-12"))
          .andExpect(jsonPath("$.breakdown[0].label").value("Brand A"));
      mvc.perform(put(ROW_IMPORTS + UUID.randomUUID()).header("Authorization", auth)
          .contentType(MediaType.APPLICATION_JSON).content(metadata)).andExpect(status().isConflict());
      String invalidJob = startImport(mvc, auth, "invalid.csv", "b".repeat(64));
      sendBatch(mvc, auth, invalidJob, 0, List.of(firstRow));
      var invalid = new ArrayList<>(secondRow);
      invalid.set(9, "abc");
      mvc.perform(put(invalidJob + "/batches/1").header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
          .content(JSON.writeValueAsBytes(List.of(invalid)))).andExpect(status().isBadRequest());
      mvc.perform(delete(invalidJob).header("Authorization", auth)).andExpect(status().isNoContent());
      assertEquals(2L, db.queryForObject("SELECT count(*) FROM finance.finance_entries", Long.class));
      assertEquals(0L, db.queryForObject("SELECT count(*) FROM finance.finance_import_batches", Long.class));

      var download = mvc.perform(get(FinanceController.DOWNLOAD_PATH).cookie(cookie).param("voucher_no", "V2"))
          .andExpect(status().isOk()).andExpect(content().contentType("application/gzip")).andReturn().getResponse();
      try (var zipped = new GZIPInputStream(new ByteArrayInputStream(download.getContentAsByteArray()))) {
        String exported = new String(zipped.readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(exported.contains("Source.Name,DATE,PARTY NAME,PARTY CODE"));
        assertTrue(exported.contains("'=1+1,0002"));
        assertFalse(exported.contains("Party, Inc"));
      }
      // Simulate one remaining slot and verify that the whole two-row file rolls back.
      db.update("UPDATE finance.finance_daily SET row_count=49999998 WHERE city='Pune'");
      String capacityJob = startImport(mvc, auth, "capacity.csv", "c".repeat(64));
      sendBatch(mvc, auth, capacityJob, 0, List.of(firstRow, firstRow));
      mvc.perform(post(capacityJob + "/complete").header("Authorization", auth)).andExpect(status().isAccepted());
      awaitImports(worker, db);
      assertTrue(db.queryForObject("SELECT error FROM finance.finance_imports WHERE filename='capacity.csv'", String.class)
          .contains("5 crore"));
      assertEquals(2L, db.queryForObject("SELECT count(*) FROM finance.finance_entries", Long.class));
      db.update("UPDATE finance.finance_daily SET row_count=1 WHERE city='Pune'");
      int batch = Integer.getInteger("kiosk.finance.benchmark.rows", 0);
      if (batch > 0) {
        Path fixture = work.resolve("benchmark.csv");
        String[] sample = new String[1000];
        for (int i = 0; i < sample.length; i++) {
          String day = java.time.LocalDate.of(2025, 1, 1).plusDays(i % 365).toString();
          sample[i] = "Sales-Dec-2025.xlsx," + day + ",Fresh Market Retail Pvt Ltd,CUST-" + i
              + ",Chocolate Cremkakao Minis 200g,ITEM-" + i
              + ",5,2,199.50,997.50,Sale,INV-2025-" + i + ",Domestic sales,LOACKER-MINI-" + i
              + ",Brand " + (i % 10) + ",City " + (i % 100) + ",West,Maharashtra\n";
        }
        try (var output = Files.newBufferedWriter(fixture)) {
          output.write(csv);
          for (int i = 0; i < batch; i++) output.write(sample[i % sample.length]);
        }
        long start = System.nanoTime();
        UUID legacyJob = UUID.randomUUID();
        Files.move(fixture, work.resolve(legacyJob + ".upload"));
        db.update("""
            INSERT INTO finance.finance_imports (id, filename, file_sha256, uploaded_by)
            VALUES (?, 'benchmark.csv', ?, 'finance-test')
            """, legacyJob, "d".repeat(64));
        awaitImports(worker, db, Duration.ofMinutes(2));
        long imported = System.nanoTime();
        System.out.println("Storage bytes " + db.queryForMap("""
            SELECT pg_table_size('finance.finance_entries') AS data,
                   pg_indexes_size('finance.finance_entries') AS indexes,
                   pg_total_relation_size('finance.finance_daily') AS summaries
            """));
        mvc.perform(get("/api/v1/admin/finance/dashboard").header("Authorization", auth).param("to", "2025-12-31"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.totals.rows").value(Integer.toString(batch)));
        long aggregated = System.nanoTime();
        var response = mvc.perform(get("/api/v1/admin/finance/entries").header("Authorization", auth)
                .param("brand", "Brand 1").param("to", "2025-12-31").param("size", "100"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.rows.length()").value(100))
            .andExpect(jsonPath("$.hasMore").value(true)).andReturn().getResponse();
        long firstLoaded = System.nanoTime();
        var firstRecords = new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.getContentAsString());
        mvc.perform(get("/api/v1/admin/finance/entries").header("Authorization", auth)
                .param("brand", "Brand 1").param("to", "2025-12-31").param("size", "100")
                .param("cursor", firstRecords.get("nextCursor").asText()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.rows.length()").value(100));
        System.out.printf("Finance benchmark %,d synthetic rows, import %.2fs, dashboard %.2fs, first page %.3fs, next page %.3fs%n",
            batch, (imported - start) / 1e9, (aggregated - imported) / 1e9,
            (firstLoaded - aggregated) / 1e9, (System.nanoTime() - firstLoaded) / 1e9);
      }
    } finally {
      worker.shutdown();
    }
  }

  private static String startImport(MockMvc mvc, String auth, String filename, String digest) throws Exception {
    String job = ROW_IMPORTS + UUID.randomUUID();
    mvc.perform(put(job).header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
        .content(JSON.writeValueAsBytes(Map.of("filename", filename, "digest", digest, "rowCount", 2))))
        .andExpect(status().isNoContent());
    return job;
  }

  private static void sendBatch(MockMvc mvc, String auth, String job, int index, List<List<String>> rows) throws Exception {
    mvc.perform(put(job + "/batches/" + index).header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
        .content(JSON.writeValueAsBytes(rows))).andExpect(status().isNoContent());
  }

  private static void awaitImports(FinanceImports worker, JdbcTemplate db) throws InterruptedException {
    awaitImports(worker, db, Duration.ofSeconds(15));
  }

  private static void awaitImports(FinanceImports worker, JdbcTemplate db, Duration timeout) throws InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (System.nanoTime() < deadline) {
      worker.poll();
      if (db.queryForObject("SELECT count(*) FROM finance.finance_imports WHERE status = 'QUEUED'", Long.class) == 0) return;
      Thread.sleep(100);
    }
    fail("Finance import did not leave the queue.");
  }

  private static void part(ZipOutputStream out, String name, String text) throws IOException {
    out.putNextEntry(new ZipEntry(name));
    out.write(text.getBytes(StandardCharsets.UTF_8));
    out.closeEntry();
  }
}
