package com.kiosk.backend;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PromoterPhotosTest {
  @TempDir Path directory;
  private JdbcTemplate db;
  private PromoterPhotosController photos;
  private TransactionTemplate transactions;
  private MockMultipartFile image;
  private final MockHttpServletRequest promoter = request("PROMOTER", "owner");
  private final MockHttpServletRequest admin = request("ADMIN", null);

  @BeforeEach void setup() throws Exception {
    var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
    TestDatabaseSchema.populate(source);
    db = new JdbcTemplate(source);
    db.update("INSERT INTO locations(id,name) VALUES ('kiosk','Original kiosk')");
    db.update("INSERT INTO promoters(id,employee_code,name,location_id) VALUES ('owner','E1','Original name','kiosk')");
    photos = new PromoterPhotosController(db, new PromoterPhotoFiles(directory.toString()));
    transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
    var bytes = new ByteArrayOutputStream();
    ImageIO.write(new BufferedImage(20, 10, BufferedImage.TYPE_INT_RGB), "png", bytes);
    image = new MockMultipartFile("file", "phone.png", "image/png", bytes.toByteArray());
  }

  @Test void keepsOriginalMetadataAndReturnsSamePhotoOnRetry() throws Exception {
    var upload = new PromoterPhotosController.Submission(UUID.randomUUID().toString(), "WORK", "GALLERY", null,
        19.2, 72.8, 6.5, Instant.now().toString(), "Display photo", null);
    var photo = transactions.execute(status -> photos.upload(promoter, image, upload));
    db.update("UPDATE promoters SET name='Renamed' WHERE id='owner'");
    db.update("UPDATE locations SET name='Renamed kiosk' WHERE id='kiosk'");
    assertEquals(photo, transactions.execute(status -> photos.upload(promoter, image, upload)));
    assertEquals("Original name", photos.gallery(admin, "WORK", null).items().get(0).promoterName());
    assertEquals("Original kiosk", photo.locationName());
    assertEquals(19.2, photo.latitude());
    assertNull(photo.capturedAt());
    UUID id = UUID.fromString(photo.id());
    assertTrue(Files.isRegularFile(directory.resolve("work/" + id + "-thumb.jpg")));
    assertEquals(200, photos.image(promoter, id, false).getStatusCode().value());
    assertEquals(404, assertThrows(ResponseStatusException.class,
        () -> photos.image(request("PROMOTER", "someone-else"), id, false)).getStatusCode().value());
    assertEquals(403, assertThrows(ResponseStatusException.class,
        () -> photos.gallery(promoter, null, null)).getStatusCode().value());
  }

  @Test void removesBothImageFilesOnRollbackAndRejectsFakeImages() throws Exception {
    var upload = new PromoterPhotosController.Submission(UUID.randomUUID().toString(), "PROFILE", "CAMERA",
        Instant.now().toString(), null, null, null, null, null, null);
    var photo = transactions.execute(status -> {
      var saved = photos.upload(promoter, image, upload);
      status.setRollbackOnly();
      return saved;
    });
    assertFalse(Files.exists(directory.resolve("profile/" + photo.id() + ".jpg")));
    assertFalse(Files.exists(directory.resolve("profile/" + photo.id() + "-thumb.jpg")));
    assertTrue(photos.gallery(admin, null, null).items().isEmpty());
    var invalid = new MockMultipartFile("file", "fake.jpg", "image/jpeg", new byte[]{0, 1, 2});
    assertEquals(400, assertThrows(ResponseStatusException.class,
        () -> transactions.execute(status -> photos.upload(promoter, invalid, upload))).getStatusCode().value());
  }

  @Test void matchesPunchPhotoOnlyToItsOwnersSyncedAttendance() {
    String punchId = UUID.randomUUID().toString();
    var upload = new PromoterPhotosController.Submission(UUID.randomUUID().toString(), "PUNCH_IN", "CAMERA", Instant.now().toString(),
        19.2, 72.8, 5.0, Instant.now().toString(), null, punchId);
    var photo = transactions.execute(status -> photos.upload(promoter, image, upload));
    assertEquals(photo, transactions.execute(status -> photos.upload(promoter, image, upload)));

    var second = transactions.execute(status -> photos.upload(promoter,image,new PromoterPhotosController.Submission(
        UUID.randomUUID().toString(),"PUNCH_IN","CAMERA",Instant.now().toString(),19.2,72.8,6.0,Instant.now().toString(),null,punchId)));
    assertNotEquals(photo.id(),second.id());
    var date = LocalDate.of(2026, 1, 5);
    var attendance = new AttendanceDayService(db);
    assertTrue(attendance.days(date, date, "owner").isEmpty());
    db.update("INSERT INTO promoters(id,employee_code,name,location_id) VALUES ('other','E2','Other owner','kiosk')");
    var punch = Map.of("presenceId", punchId, "locationId", "kiosk", "checkedInAt", "2026-01-05T09:00:00Z");
    assertTrue(new PromoterPunches(db).save("other", punch));
    assertNull(attendance.detail("other", date).get("punchInPhotoUrl"));
    assertTrue(new PromoterPunches(db).save("owner", punch));
    var day = attendance.detail("owner",date);
    assertEquals(2, ((java.util.List<?>)day.get("punchInPhotoUrls")).size());
    assertEquals(1, ((java.util.List<?>)day.get("presenceReports")).size());
    assertNotNull(day.get("punchInPhotoUrl"));
    assertEquals(200, photos.image(admin, UUID.fromString(photo.id()), true).getStatusCode().value());
    UUID removed = UUID.fromString(photo.id());
    assertEquals(403, assertThrows(ResponseStatusException.class,
        () -> photos.delete(promoter, removed)).getStatusCode().value());
    transactions.executeWithoutResult(status -> photos.delete(admin, removed));
    assertEquals(java.util.List.of(second.imageUrl()), attendance.detail("owner",date).get("punchInPhotoUrls"));
    assertEquals(day.get("firstPunchInAt"), attendance.detail("owner",date).get("firstPunchInAt"));
    assertFalse(Files.exists(directory.resolve("work/" + removed + "-thumb.jpg")));
    assertFalse(Files.exists(directory.resolve("work/" + removed + ".jpg")));
    assertEquals(404, assertThrows(ResponseStatusException.class,
        () -> photos.image(admin, removed, true)).getStatusCode().value());
    assertEquals(photo, transactions.execute(status -> photos.upload(promoter, image, upload)));
    assertEquals(java.util.List.of(second), photos.gallery(admin,"PUNCH_IN",null).items());
    transactions.executeWithoutResult(status -> attendance.deleteEvidence("owner", date));
    assertTrue(attendance.days(date, date, "owner").isEmpty());
  }

  @Test void promoterGalleryOnlyListsOwnPhotosAndRejectsAnotherOwnersCursor() throws Exception {
    db.update("INSERT INTO promoters(id,employee_code,name,location_id) VALUES ('other','E2','Other owner','kiosk')");
    var other = request("PROMOTER", "other");
    var first = transactions.execute(status -> photos.upload(promoter, image, new PromoterPhotosController.Submission(
        UUID.randomUUID().toString(), "PROFILE", "GALLERY", null, null, null, null, null, null, null)));
    var second = transactions.execute(status -> photos.upload(other, image, new PromoterPhotosController.Submission(
        UUID.randomUUID().toString(), "PROFILE", "GALLERY", null, null, null, null, null, null, null)));
    assertEquals(java.util.List.of(first), photos.ownGallery(promoter, null, null).items());
    assertTrue(photos.ownGallery(promoter, "WORK", null).items().isEmpty());
    assertEquals(404, assertThrows(ResponseStatusException.class,
        () -> photos.ownGallery(promoter, null, UUID.fromString(second.id()))).getStatusCode().value());
    MockMvcBuilders.standaloneSetup(photos).build()
        .perform(get("/api/v1/promoter/photos").requestAttr("principal", promoter.getAttribute("principal")))
        .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].id").value(first.id()));
  }

  @Test void requiresCameraAndFreshPunchCoordinates() {
    for (var source : java.util.List.of("GALLERY","CAMERA")) {
      var upload = new PromoterPhotosController.Submission(UUID.randomUUID().toString(),"PUNCH_IN",source,
          Instant.now().toString(),19.2,72.8,6.0,Instant.now().minusSeconds(source.equals("CAMERA")?400:0).toString(),
          null,UUID.randomUUID().toString());
      assertEquals(400,assertThrows(ResponseStatusException.class,()->photos.upload(promoter,image,upload)).getStatusCode().value());
    }
  }

  @Test void issueRequiresManagerAndCanOnlyBeResolvedOnce() {
    var upload = new PromoterPhotosController.Submission(UUID.randomUUID().toString(),"ISSUE","CAMERA",
        Instant.now().toString(),null,null,null,null,"Broken shelf",null);
    var id = UUID.fromString(transactions.execute(status -> photos.upload(promoter,image,upload)).id());
    var resolution = new PromoterPhotosController.Resolution("Called and arranged repairs");
    assertThrows(ResponseStatusException.class,()->photos.resolve(promoter,id,resolution));
    assertThrows(ResponseStatusException.class,()->photos.issues(promoter,false,null));
    assertEquals("Broken shelf",photos.issues(admin,false,null).get(0).photo().note());
    photos.resolve(admin,id,resolution);
    assertTrue(photos.issues(admin,false,null).isEmpty());
    assertEquals(resolution.note(),photos.issues(admin,true,null).get(0).resolution());
    assertThrows(ResponseStatusException.class,()->photos.resolve(admin,id,resolution));
    transactions.executeWithoutResult(status -> photos.delete(admin,id));
    assertTrue(photos.issues(admin,true,null).isEmpty());
    assertTrue(photos.gallery(admin,"ISSUE",null).items().isEmpty());
  }

  private static MockHttpServletRequest request(String role, String promoter) {
    var request = new MockHttpServletRequest();
    request.setAttribute("principal", new Principal("account", "login", role, "Display", promoter));
    return request;
  }
}
