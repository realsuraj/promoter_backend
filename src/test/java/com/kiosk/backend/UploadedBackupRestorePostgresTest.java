package com.kiosk.backend;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import java.util.zip.ZipEntry;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** Opt-in PostgreSQL dialect test using two disposable databases. */
@EnabledIfEnvironmentVariable(named="KIOSK_RESTORE_TEST_JDBC_URL", matches=".+")
class UploadedBackupRestorePostgresTest {
  @TempDir Path work;

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"41", "44", "latest"})
  @EnabledIfEnvironmentVariable(named="KIOSK_NATIVE_RESTORE_TEST", matches="true")
  void createsAndRestoresNativePostgresDumpAcrossSchemas(String version) throws Exception {
    String sourceSchema = "native_source", targetSchema = "native_target";
    try (var sourceDatabase = new PostgresTestDatabase(sourceSchema);
         var targetDatabase = new PostgresTestDatabase(targetSchema)) {
      var source = sourceDatabase.dataSource();
      var target = targetDatabase.dataSource();
      Flyway.configure().dataSource(source).schemas(sourceSchema).defaultSchema(sourceSchema).target(version).load().migrate();
      Flyway.configure().dataSource(target).schemas(targetSchema).defaultSchema(targetSchema).load().migrate();
      var sourceDb = new JdbcTemplate(source);
      var targetDb = new JdbcTemplate(target);
      seed(sourceDb, "native-owner", "native-kiosk", 42);
      seed(targetDb, "old-owner", "old-kiosk", 7);
      String cartons = version.equals("latest") ? "cartons" : "boxes";
      String unitsPerCarton = version.equals("latest") ? "units_per_carton" : "units_per_box";
      sourceDb.update("UPDATE products SET " + unitsPerCarton + "=430 WHERE id='product'");
      String stockPieces = version.equals("latest") ? "pcs" : "loose_minis";
      String transferPieces = version.equals("latest") ? "pcs" : "loose_units";
      sourceDb.update("INSERT INTO back_office_location_stock(location_id,product_id," + cartons + "," + stockPieces + ") VALUES('native-kiosk','product',280,4)");
      sourceDb.update("INSERT INTO back_office_transfers(request_id,location_id,product_id," + cartons + ",units," + transferPieces + ") VALUES('aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa','native-kiosk','product',2,863,3)");
      if (version.equals("44")) {
        sourceDb.execute("CREATE TABLE retired_table (id int)");
        sourceDb.execute("CREATE TABLE changed_table (old_field text, label text, id int)");
        sourceDb.update("INSERT INTO changed_table VALUES ('ignore', ?, 3)", "a\tb\nc");
        targetDb.execute("CREATE TABLE changed_table (id int, added int NOT NULL DEFAULT 15, label text)");
        targetDb.execute("CREATE TABLE new_table (id serial primary key)");
        targetDb.execute("INSERT INTO new_table DEFAULT VALUES");
      }
      sourceDb.update("INSERT INTO uploaded_backup(filename, uploaded_by, archive) VALUES ('older.zip', 'native-owner', ?)", new byte[]{1});
      sourceDb.execute("CREATE TABLE public.unrelated (id integer)");
      byte[] bytes;
      var backups = new BackupService(new PostgresBackup(source, java.util.Objects.toString(source.getPassword(), "")),
          work.resolve("downloads").toString());
      try {
        var started = backups.start("native-owner");
        var backup = started;
        for (int polls = 0; backup.state() == BackupService.State.RUNNING && polls < 300; polls++) {
          Thread.sleep(50);
          backup = backups.status("native-owner");
        }
        assertEquals(BackupService.State.READY, backup.state());
        var download = backups.open("native-owner", started.id());
        try (var stream = download.stream()) {
          assertTrue(download.filename().endsWith(".dump"));
          bytes = stream.readAllBytes();
          assertEquals("PGDMP", new String(bytes, 0, 5, StandardCharsets.US_ASCII));
        } finally {
          backups.release();
        }
        var dump = Files.write(work.resolve("created.dump"), bytes);
        var sql = work.resolve("created.sql");
        NativeDatabaseBackup.decode(dump, sql);
        String contents = Files.readString(sql);
        assertTrue(contents.contains("COPY native_source.flyway_schema_history"));
        assertFalse(contents.contains("COPY native_source.uploaded_backup"));
        assertFalse(contents.contains("COPY public.unrelated"));
      } finally {
        backups.shutdown();
      }

      var actor = new Principal("old-owner", "old-owner", "SUPER_ADMIN", "Old Owner", null);
      var audit = new AuditEvents(targetDb, new ObjectMapper());
      var service = new UploadedBackupRestore(target, targetDb, new BackupArchive(), mock(BackupService.class),
          audit, work.resolve("backups").toString());
      var transaction = new TransactionTemplate(new DataSourceTransactionManager(target));
      var file = new MockMultipartFile("archive", "created.dump", "application/octet-stream", bytes);
      var result = transaction.execute(status -> restore(service, actor, file));
      assertNotNull(result);
      assertEquals("native-owner", result.restoredAdmin());
      assertEquals(430, targetDb.queryForObject("SELECT units_per_carton FROM products WHERE id='product'", Integer.class));
      assertEquals(280, targetDb.queryForObject("SELECT cartons FROM back_office_location_stock WHERE location_id='native-kiosk'", Integer.class));
      assertEquals(4, targetDb.queryForObject("SELECT pcs FROM back_office_location_stock WHERE location_id='native-kiosk'", Integer.class));
      assertEquals(2, targetDb.queryForObject("SELECT cartons FROM back_office_transfers WHERE request_id='aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa'", Integer.class));
      assertEquals(3, targetDb.queryForObject("SELECT pcs FROM back_office_transfers WHERE request_id='aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa'", Integer.class));
      if (version.equals("44")) {
        assertEquals("a\tb\nc", targetDb.queryForObject("SELECT label FROM changed_table WHERE id=3 AND added=15", String.class));
        assertEquals(1, targetDb.queryForObject("SELECT id FROM new_table", Integer.class));
        assertEquals(2, targetDb.queryForObject("INSERT INTO new_table DEFAULT VALUES RETURNING id", Integer.class));
      }
      assertEquals(42, targetDb.queryForObject("SELECT stock FROM product_location_stock WHERE location_id='native-kiosk'", Integer.class));
      assertEquals(0, targetDb.queryForObject("SELECT count(*) FROM locations WHERE id='old-kiosk'", Integer.class));
      assertTrue(onlySql(work.resolve("backups/recovery").resolve(result.safetyFilename())).contains("old-kiosk"));
    }
  }

  @Test void restoresDatabaseFromWrappedZipAndRollsBackInvalidData() throws Exception {
    String sourceSchema = "restore_source", targetSchema = "restore_target";
    try (var sourceDatabase = new PostgresTestDatabase(sourceSchema);
         var targetDatabase = new PostgresTestDatabase(targetSchema)) {
      var source = sourceDatabase.dataSource();
      var target = targetDatabase.dataSource();
      Flyway.configure().dataSource(source).schemas(sourceSchema).defaultSchema(sourceSchema).load().migrate();
      Flyway.configure().dataSource(target).schemas(targetSchema).defaultSchema(targetSchema).load().migrate();
      var sourceDb = new JdbcTemplate(source);
      var targetDb = new JdbcTemplate(target);
      seed(sourceDb,"backup-owner","backup-kiosk",90);
      seed(targetDb,"local-owner","local-kiosk",15);
      sourceDb.update("UPDATE field_ops.counters SET last_number=7 WHERE tracker='visibility'");
      sourceDb.update("INSERT INTO field_ops.brands(name) VALUES('Test')");
      sourceDb.update("INSERT INTO field_ops.stores(name,city) VALUES('Market','Pune')");
      sourceDb.update("""
          INSERT INTO field_ops.activities(tracker,serial_no,asm_name,city,start_date,end_date,status,brand,store_name,display_type,photo,updated_by)
          VALUES ('visibility',7,'Test ASM','Pune','2026-01-01','2026-01-12','Live','Test','Market','Window',?,'backup-owner')
          """,new byte[]{1,2,3});
      String financeBrand = "Saved\tfinance\nrow\\.";
      sourceDb.update("INSERT INTO finance.finance_entries (transaction_date, brand, city, region, state) VALUES ('2026-01-01', ?, '', '', '')", financeBrand);
      sourceDb.update("INSERT INTO auth_sessions(id,user_id,refresh_token_hash,expires_at_epoch_ms) VALUES('saved-session','backup-owner','unused',9999999999999)");
      targetDb.update("INSERT INTO auth_sessions(id,user_id,refresh_token_hash,expires_at_epoch_ms) VALUES('current-session','local-owner','local',9999999999999)");
      String photo = UUID.randomUUID().toString();
      sourceDb.update("INSERT INTO promoters(id,employee_code,name,location_id) VALUES('staff','EMP','Test promoter','backup-kiosk')");
      sourceDb.update("""
          INSERT INTO promoter_photos(id,promoter_id,upload_id,kind,source,image_url,promoter_name,employee_code,timezone,uploaded_at)
          VALUES(?, 'staff', ?, 'PROFILE','GALLERY',?,'Test promoter','EMP','Asia/Kolkata',CURRENT_TIMESTAMP)
          """,photo,UUID.randomUUID().toString(),"/api/v1/photos/" + photo);
      Path archive = work.resolve("source.zip");
      try (var connection = source.getConnection()) {
        new BackupArchive().write(archive, connection);
      }
      String dump = onlySql(archive);
      assertTrue(dump.contains("COPY \"operations\".\"promoter_photos\""));
      String withoutAdmin = dump.replaceFirst("(?m)^backup-owner\\tADMIN\\t1\\t[^\\n]*\\n", "");
      assertNotEquals(dump, withoutAdmin);
      var actor = new Principal("local-owner","local-owner","SUPER_ADMIN","Local Owner",null);
      var audit = new AuditEvents(targetDb,new ObjectMapper());
      var service = new UploadedBackupRestore(target,targetDb,new BackupArchive(),mock(BackupService.class),audit,work.resolve("backups").toString());
      var transaction = new TransactionTemplate(new DataSourceTransactionManager(target));
      var missingAdmin = multipartZip("missing-admin.zip", withoutAdmin);
      var invalid = assertThrows(IllegalStateException.class,() -> transaction.execute(status -> restore(service,actor,missingAdmin)));
      assertInstanceOf(org.springframework.web.server.ResponseStatusException.class,invalid.getCause());
      assertTrue(invalid.getCause().getMessage().contains("super admin account"));
      assertEquals(15,targetDb.queryForObject("SELECT stock FROM product_location_stock WHERE location_id='local-kiosk'",Integer.class));
      assertEquals(0,targetDb.queryForObject("SELECT count(*) FROM finance.finance_entries",Integer.class));
      assertEquals(1,targetDb.queryForObject("SELECT COUNT(*) FROM auth_sessions",Integer.class));
      var unsupported = multipartZip("invalid.zip", dump + "DROP TABLE locations;\n");
      assertThrows(IllegalStateException.class, () -> transaction.execute(status -> restore(service, actor, unsupported)));
      assertEquals(15,targetDb.queryForObject("SELECT stock FROM product_location_stock WHERE location_id='local-kiosk'",Integer.class));
      var valid = multipartZip("wrapped.zip", dump);
      var result = transaction.execute(status -> restore(service,actor,valid));
      assertNotNull(result);
      assertEquals("backup-owner",result.restoredAdmin());
      assertEquals(0,targetDb.queryForObject("SELECT COUNT(*) FROM locations WHERE id='local-kiosk'",Integer.class));
      assertEquals(90,targetDb.queryForObject("SELECT stock FROM product_location_stock WHERE location_id='backup-kiosk'",Integer.class));
      assertEquals(financeBrand,targetDb.queryForObject("SELECT brand FROM finance.finance_entries",String.class));
      assertEquals(7,targetDb.queryForObject("SELECT last_number FROM field_ops.counters WHERE tracker='visibility'",Integer.class));
      assertArrayEquals(new byte[]{1,2,3},targetDb.queryForObject("SELECT photo FROM field_ops.activities WHERE serial_no=7",byte[].class));
      assertEquals(0,targetDb.queryForObject("SELECT COUNT(*) FROM auth_sessions",Integer.class));
      assertEquals(0,targetDb.queryForObject("SELECT COUNT(*) FROM uploaded_backup",Integer.class));
      assertEquals(1,targetDb.queryForObject("SELECT COUNT(*) FROM audit_events WHERE resource='BACKUP' AND action='IMPORT'",Integer.class));
      assertEquals(1,targetDb.queryForObject("SELECT COUNT(*) FROM promoter_photos WHERE id=?",Integer.class,photo));
      assertTrue(Files.isRegularFile(work.resolve("backups/recovery").resolve(result.safetyFilename())));
      // The safety copy is a valid ZIP containing the original target database, not the uploaded data.
      Path safety = service.safetyDownload(new Principal("backup-owner","backup-owner","SUPER_ADMIN","Backup Owner",null),result.safetyFilename());
      String recovery = onlySql(safety);
      assertTrue(recovery.contains("local-kiosk"));
      assertFalse(recovery.contains("backup-kiosk"));
    }
  }

  private static void seed(JdbcTemplate db, String owner, String kiosk, int quantity) {
    db.update("INSERT INTO app_users(id,login,password_hash,role,display_name) VALUES(?,?, 'test-hash','ADMIN','Test Owner')",owner,owner);
    db.update("INSERT INTO super_admins(user_id) VALUES(?)",owner);
    db.update("INSERT INTO locations(id,name) VALUES(?,?)",kiosk,kiosk);
    db.update("INSERT INTO products(id,sku,name,price) VALUES('product','SKU','Test product',10)");
    db.update("INSERT INTO product_location_stock(product_id,location_id,stock) VALUES('product',?,?)",kiosk,quantity);
  }

  private static String onlySql(Path archive) throws Exception {
    try (var zip = new ZipFile(archive.toFile())) {
      assertEquals(1, zip.size());
      var entry = zip.getEntry("database.sql");
      assertNotNull(entry);
      try (var input = zip.getInputStream(entry)) {
        return new String(input.readAllBytes(), StandardCharsets.UTF_8);
      }
    }
  }

  private static MockMultipartFile multipartZip(String filename, String sql) throws Exception {
    var bytes = new java.io.ByteArrayOutputStream();
    try (var zip = new ZipOutputStream(bytes)) {
      zip.putNextEntry(new ZipEntry("images/profile/photo.jpg"));
      zip.write(new byte[]{1, 2, 3});
      zip.putNextEntry(new ZipEntry("nested/path/database.sql"));
      zip.write(sql.getBytes(StandardCharsets.UTF_8));
      zip.putNextEntry(new ZipEntry("notes.txt"));
      zip.write(new byte[]{4});
    }
    return new MockMultipartFile("archive", filename, "application/zip", bytes.toByteArray());
  }

  private static UploadedBackupRestore.Result restore(UploadedBackupRestore service, Principal actor, MockMultipartFile archive) {
    try { return service.restore(actor,archive); }
    catch (Exception failure) { throw new IllegalStateException("Synthetic restore failed",failure); }
  }
}
