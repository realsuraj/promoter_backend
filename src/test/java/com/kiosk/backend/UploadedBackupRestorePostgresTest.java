package com.kiosk.backend;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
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

/** Opt-in PostgreSQL dialect test. Uses two uniquely named synthetic schemas, never the application's schema. */
@EnabledIfEnvironmentVariable(named="KIOSK_RESTORE_TEST_JDBC_URL", matches=".+")
class UploadedBackupRestorePostgresTest {
  @TempDir Path work;

  @Test void restoresUploadedDataAndPhotosAcrossSchemasAndRollsBackInvalidArchive() throws Exception {
    String url = System.getenv("KIOSK_RESTORE_TEST_JDBC_URL");
    assertTrue(url.matches("jdbc:postgresql://(?:127\\.0\\.0\\.1|localhost):[0-9]+/[A-Za-z0-9_]+"),"Only a local PostgreSQL database without URL options may be used.");
    String user = System.getenv("KIOSK_RESTORE_TEST_DB_USER"), password = System.getenv("KIOSK_RESTORE_TEST_DB_PASSWORD");
    String suffix = UUID.randomUUID().toString().replace("-","");
    String sourceSchema = "restore_test_src_" + suffix, targetSchema = "restore_test_dst_" + suffix;
    var base = new JdbcTemplate(new DriverManagerDataSource(url,user,password));
    var source = new DriverManagerDataSource(url + "?currentSchema=" + sourceSchema,user,password);
    var target = new DriverManagerDataSource(url + "?currentSchema=" + targetSchema,user,password);
    try {
      Flyway.configure().dataSource(source).schemas(sourceSchema).defaultSchema(sourceSchema).load().migrate();
      Flyway.configure().dataSource(target).schemas(targetSchema).defaultSchema(targetSchema).load().migrate();
      var sourceDb = new JdbcTemplate(source);
      var targetDb = new JdbcTemplate(target);
      seed(sourceDb,"backup-owner","backup-kiosk",90);
      seed(targetDb,"local-owner","local-kiosk",15);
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
      assertEquals(1,targetDb.queryForObject("SELECT COUNT(*) FROM auth_sessions",Integer.class));
      assertFalse(Files.exists(targetImages.resolve("profile").resolve(photo+".jpg")));

      OffsetDateTime validUpload = saveArchive(targetDb,archive);
      var result = transaction.execute(status -> restore(service,actor,validUpload));
      assertNotNull(result);
      assertEquals("backup-owner",result.restoredAdmin());
      assertEquals(0,targetDb.queryForObject("SELECT COUNT(*) FROM locations WHERE id='local-kiosk'",Integer.class));
      assertEquals(90,targetDb.queryForObject("SELECT stock FROM product_location_stock WHERE location_id='backup-kiosk'",Integer.class));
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
    } finally {
      for (String schema : new String[]{sourceSchema,targetSchema}) {
        assertTrue(schema.matches("restore_test_(src|dst)_[0-9a-f]{32}"));
        base.execute("DROP SCHEMA IF EXISTS " + BackupDatabase.quote(schema) + " CASCADE");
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
