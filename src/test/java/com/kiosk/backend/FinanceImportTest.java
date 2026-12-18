package com.kiosk.backend;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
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
    var local = new Properties();
    try (var input = Files.newBufferedReader(Path.of("../.env.local"))) {
      local.load(input);
    }
    var endpoint = java.net.URI.create(local.getProperty("DATABASE_URL").substring(5));
    assertTrue(List.of("localhost", "127.0.0.1").contains(endpoint.getHost()));
    assertTrue(endpoint.getPath().matches("/[A-Za-z0-9_]+"));
    String url = "jdbc:postgresql://" + endpoint.getAuthority() + endpoint.getPath();
    String user = local.getProperty("DATABASE_USER");
    String password = local.getProperty("DATABASE_PASSWORD");
    String schema = "finance_test_" + UUID.randomUUID().toString().replace("-", "");
    var base = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
    var source = new DriverManagerDataSource(url + "?currentSchema=" + schema, user, password);
    var db = new JdbcTemplate(source);
    var encoder = new BCryptPasswordEncoder();
    var tokens = new TokenService("finance-tests-stable-signing-key-32-characters", db, encoder);
    var worker = new FinanceImports(db, new TransactionTemplate(new DataSourceTransactionManager(source)), work.toString());
    try {
      Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).load().migrate();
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
          .contentType(MediaType.APPLICATION_OCTET_STREAM).content(csv + first + second)).andExpect(status().isAccepted());
      awaitImports(worker, db);
      mvc.perform(get("/api/v1/admin/finance/dashboard").header("Authorization", auth).param("from", "2026-12-01"))
          .andExpect(status().isOk()).andExpect(jsonPath("$.totals.value").value("8.25"))
          .andExpect(jsonPath("$.totals.rows").value("2")).andExpect(jsonPath("$.months[0].month").value("2026-12"))
          .andExpect(jsonPath("$.breakdown[0].label").value("Brand A"));
      mvc.perform(post("/api/v1/admin/finance/imports").param("filename", "duplicate.csv").header("Authorization", auth)
          .contentType(MediaType.APPLICATION_OCTET_STREAM).content(csv + first + second)).andExpect(status().isConflict());
      mvc.perform(post("/api/v1/admin/finance/imports").param("filename", "invalid.csv").header("Authorization", auth)
          .contentType(MediaType.APPLICATION_OCTET_STREAM).content(csv + first + second.replace("-2,Return", "abc,Return")))
          .andExpect(status().isAccepted());
      awaitImports(worker, db);
      assertEquals(2L, db.queryForObject("SELECT count(*) FROM finance_entries", Long.class));
      assertEquals("FAILED", db.queryForObject("SELECT status FROM finance_imports WHERE filename = 'invalid.csv'", String.class));

      var download = mvc.perform(get(FinanceController.DOWNLOAD_PATH).cookie(cookie).param("city", "Mumbai"))
          .andExpect(status().isOk()).andExpect(content().contentType("application/gzip")).andReturn().getResponse();
      try (var zipped = new GZIPInputStream(new ByteArrayInputStream(download.getContentAsByteArray()))) {
        String exported = new String(zipped.readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(exported.contains("Source.Name,DATE,PARTY NAME,PARTY CODE"));
        assertTrue(exported.contains("'=1+1,0002"));
        assertFalse(exported.contains("Party, Inc"));
      }
      int batch = Integer.getInteger("kiosk.finance.benchmark.rows", 0);
      if (batch > 0) {
        Path fixture = work.resolve("benchmark.csv");
        String[] sample = new String[1000];
        for (int i = 0; i < sample.length; i++) {
          String day = java.time.LocalDate.of(2025, 1, 1).plusDays(i % 365).toString();
          sample[i] = "batch," + day + ",Customer,C" + i + ",Product,P" + i
              + ",5,2,3,15,Sale,V" + i + ",Ledger,S" + i + ",Brand " + (i % 10)
              + ",City " + (i % 100) + ",West,MH\n";
        }
        try (var output = Files.newBufferedWriter(fixture)) {
          output.write(csv);
          for (int i = 0; i < batch; i++) output.write(sample[i % sample.length]);
        }
        long start = System.nanoTime();
        try (var input = Files.newInputStream(fixture)) {
          worker.enqueue("benchmark.csv", Files.size(fixture), input,
              new Principal("finance-test", "finance", "FINANCE", "Finance User", null));
        }
        awaitImports(worker, db, Duration.ofMinutes(2));
        long imported = System.nanoTime();
        mvc.perform(get("/api/v1/admin/finance/dashboard").header("Authorization", auth).param("to", "2025-12-31"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.totals.rows").value(Integer.toString(batch)));
        System.out.printf("Finance benchmark %,d synthetic rows, import %.2fs, dashboard %.2fs%n", batch,
            (imported - start) / 1e9, (System.nanoTime() - imported) / 1e9);
      }
    } finally {
      worker.shutdown();
      base.execute("DROP SCHEMA IF EXISTS " + BackupDatabase.quote(schema) + " CASCADE");
    }
  }

  private static void awaitImports(FinanceImports worker, JdbcTemplate db) throws InterruptedException {
    awaitImports(worker, db, Duration.ofSeconds(15));
  }

  private static void awaitImports(FinanceImports worker, JdbcTemplate db, Duration timeout) throws InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();
    while (System.nanoTime() < deadline) {
      worker.poll();
      if (db.queryForObject("SELECT count(*) FROM finance_imports WHERE status = 'QUEUED'", Long.class) == 0) return;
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
