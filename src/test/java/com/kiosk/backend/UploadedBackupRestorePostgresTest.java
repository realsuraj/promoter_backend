package com.kiosk.backend;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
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

  @Test void restoresUploadedDataAndPhotosAcrossSchemasAndRollsBackInvalidArchive() throws Exception {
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
      sourceDb.update("INSERT INTO finance.finance_entries (transaction_date, brand, city, region, state) VALUES ('2026-01-01', 'Saved finance row', '', '', '')");
      sourceDb.update("INSERT INTO auth_sessions(id,user_id,refresh_token_hash,expires_at_epoch_ms) VALUES('saved-session','backup-owner','unused',9999999999999)");
      targetDb.update("INSERT INTO auth_sessions(id,user_id,refresh_token_hash,expires_at_epoch_ms) VALUES('current-session','local-owner','local',9999999999999)");
      String photo = UUID.randomUUID().toString();
      sourceDb.update("INSERT INTO promoters(id,employee_code,name,location_id) VALUES('staff','EMP','Test promoter','backup-kiosk')");
      sourceDb.update("""
          INSERT INTO promoter_photos(id,promoter_id,upload_id,kind,source,image_url,promoter_name,employee_code,timezone,uploaded_at)
          VALUES(?, 'staff', ?, 'PROFILE','GALLERY',?,'Test promoter','EMP','Asia/Kolkata',CURRENT_TIMESTAMP)
          """,photo,UUID.randomUUID().toString(),"/api/v1/photos/" + photo);
      Path sourceImages = work.resolve("source-images"), targetImages = work.resolve("target-images");
      Files.createDirectories(sourceImages.resolve("profile"));
      var image = new BufferedImage(2,2,BufferedImage.TYPE_INT_RGB);
      for (String suffixPart : new String[]{".jpg","-thumb.jpg"})
        ImageIO.write(image,"jpeg",sourceImages.resolve("profile").resolve(photo+suffixPart).toFile());
      Path archive = work.resolve("source.zip"), damaged = work.resolve("missing-photo.zip");
      new BackupArchive(source,sourceImages.toString()).write(archive);
      try (var zip = new ZipFile(archive.toFile()); var output = new ZipOutputStream(Files.newOutputStream(damaged))) {
        for (var entry : zip.stream().toList()) {
          if (entry.getName().equals("images/profile/"+photo+"-thumb.jpg")) continue;
          output.putNextEntry(new ZipEntry(entry.getName()));
          try (var input = zip.getInputStream(entry)) { input.transferTo(output); }
          output.closeEntry();
        }
      }
      var actor = new Principal("local-owner","local-owner","SUPER_ADMIN","Local Owner",null);
      var audit = new AuditEvents(targetDb,new ObjectMapper());
      var service = new UploadedBackupRestore(target,targetDb,new BackupArchive(target,targetImages.toString()),mock(BackupService.class),audit,targetImages.toString(),work.resolve("backups").toString());
      var transaction = new TransactionTemplate(new DataSourceTransactionManager(target));
      OffsetDateTime uploadedAt = saveArchive(targetDb,damaged);
      var invalid = assertThrows(IllegalStateException.class,() -> transaction.execute(status -> restore(service,actor,uploadedAt)));
      assertInstanceOf(org.springframework.web.server.ResponseStatusException.class,invalid.getCause());
      assertTrue(invalid.getCause().getMessage().contains("referenced promoter photo is missing"));
      assertEquals(15,targetDb.queryForObject("SELECT stock FROM product_location_stock WHERE location_id='local-kiosk'",Integer.class));
      assertEquals(0,targetDb.queryForObject("SELECT count(*) FROM finance.finance_entries",Integer.class));
      assertEquals(1,targetDb.queryForObject("SELECT COUNT(*) FROM auth_sessions",Integer.class));
      assertFalse(Files.exists(targetImages.resolve("profile").resolve(photo+".jpg")));

      OffsetDateTime validUpload = saveArchive(targetDb,archive);
      var result = transaction.execute(status -> restore(service,actor,validUpload));
      assertNotNull(result);
      assertEquals("backup-owner",result.restoredAdmin());
      assertEquals(0,targetDb.queryForObject("SELECT COUNT(*) FROM locations WHERE id='local-kiosk'",Integer.class));
      assertEquals(90,targetDb.queryForObject("SELECT stock FROM product_location_stock WHERE location_id='backup-kiosk'",Integer.class));
      assertEquals("Saved finance row",targetDb.queryForObject("SELECT brand FROM finance.finance_entries",String.class));
      assertEquals(7,targetDb.queryForObject("SELECT last_number FROM field_ops.counters WHERE tracker='visibility'",Integer.class));
      assertArrayEquals(new byte[]{1,2,3},targetDb.queryForObject("SELECT photo FROM field_ops.activities WHERE serial_no=7",byte[].class));
      assertEquals(0,targetDb.queryForObject("SELECT COUNT(*) FROM auth_sessions",Integer.class));
      assertEquals(1,targetDb.queryForObject("SELECT COUNT(*) FROM uploaded_backup",Integer.class));
      assertEquals(1,targetDb.queryForObject("SELECT COUNT(*) FROM audit_events WHERE resource='BACKUP' AND action='IMPORT'",Integer.class));
      assertEquals(-1,Files.mismatch(sourceImages.resolve("profile").resolve(photo+".jpg"),targetImages.resolve("profile").resolve(photo+".jpg")));
      assertTrue(Files.isRegularFile(work.resolve("backups/recovery").resolve(result.safetyFilename())));
      // The safety copy is a valid ZIP containing the original target database, not the uploaded data.
      Path safety = service.safetyDownload(new Principal("backup-owner","backup-owner","SUPER_ADMIN","Backup Owner",null),result.safetyFilename());
      UploadedBackup.validate(safety);
      try (var zip = new ZipFile(safety.toFile()); var input = zip.getInputStream(zip.getEntry("database/locations.csv"))) {
        String csv = new String(input.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(csv.contains("local-kiosk"));
        assertFalse(csv.contains("backup-kiosk"));
      }
    }
  }

  private static void seed(JdbcTemplate db, String owner, String kiosk, int quantity) {
    db.update("INSERT INTO app_users(id,login,password_hash,role,display_name) VALUES(?,?, 'test-hash','ADMIN','Test Owner')",owner,owner);
    db.update("INSERT INTO super_admins(user_id) VALUES(?)",owner);
    db.update("INSERT INTO locations(id,name) VALUES(?,?)",kiosk,kiosk);
    db.update("INSERT INTO products(id,sku,name,price) VALUES('product','SKU','Test product',10)");
    db.update("INSERT INTO product_location_stock(product_id,location_id,stock) VALUES('product',?,?)",kiosk,quantity);
  }

  private static OffsetDateTime saveArchive(JdbcTemplate db, Path archive) throws Exception {
    db.update("DELETE FROM uploaded_backup");
    db.update("INSERT INTO uploaded_backup(filename,uploaded_by,archive) VALUES(?, 'local-owner',?)",archive.getFileName().toString(),Files.readAllBytes(archive));
    return db.queryForObject("SELECT uploaded_at FROM uploaded_backup",OffsetDateTime.class);
  }

  private static UploadedBackupRestore.Result restore(UploadedBackupRestore service, Principal actor, OffsetDateTime at) {
    try { return service.restore(actor,at); }
    catch (Exception failure) { throw new IllegalStateException("Synthetic restore failed",failure); }
  }
}
