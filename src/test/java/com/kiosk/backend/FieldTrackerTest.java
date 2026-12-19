package com.kiosk.backend;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.util.UUID;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import javax.imageio.ImageIO;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class FieldTrackerTest {
  private MockMvc mvc;
  private String admin,asm,other,finance;
  private final String path="/api/v1/admin/trackers/";
  private final String travel="""
      {"asmName":"Other","city":"Pune","start":"2026-12-28","end":"2027-01-09","purpose":"Visit","status":"Planned"}
      """.trim();

  @BeforeEach void setup() throws Exception {
    var source = new JdbcDataSource();
    source.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
    TestDatabaseSchema.populate(source);
    TestDatabaseSchema.populateInventoryAudit(source);
    // H2 resolves references relative to the new table rather than the connection search path.
    var migration=new ClassPathResource("db/migration/V38__field_operations.sql")
        .getContentAsString(java.nio.charset.StandardCharsets.UTF_8).replace("REFERENCES app_users","REFERENCES public.app_users");
    new ResourceDatabasePopulator(new org.springframework.core.io.ByteArrayResource(migration.getBytes())).execute(source);
    prepare(new JdbcTemplate(source));
  }

  private void prepare(JdbcTemplate db) {
    var encoder=new BCryptPasswordEncoder(4);
    var tokens=new TokenService("tracker-tests-stable-signing-key-32-characters",db,encoder);
    var hash=encoder.encode("test-password");
    for (var id : new String[]{"admin","one","two","finance"})
      db.update("INSERT INTO app_users(id,login,password_hash,role,display_name) VALUES(?,?,?,?,?)",
        id,id,hash,id.equals("admin")?"ADMIN":id.equals("finance")?"FINANCE":"ASM",id);
    admin="Bearer "+tokens.login("admin","test-password").get("accessToken");
    asm="Bearer "+tokens.login("one","test-password").get("accessToken");
    other="Bearer "+tokens.login("two","test-password").get("accessToken");
    finance="Bearer "+tokens.login("finance","test-password").get("accessToken");
    mvc=MockMvcBuilders.standaloneSetup(new FieldTrackerController(db,new PromoterPhotoFiles(".")))
        .addFilters(new AuthFilter(tokens)).build();
  }

  @Test
  @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="KIOSK_RESTORE_TEST_JDBC_URL", matches=".+")
  void verifyOnPostgres() throws Exception {
    try (var pg = new PostgresTestDatabase("tracker_test")) {
      org.flywaydb.core.Flyway.configure().dataSource(pg.dataSource()).schemas("tracker_test")
          .defaultSchema("tracker_test").load().migrate();
      prepare(new JdbcTemplate(pg.dataSource()));
      scopedRecordsOverlapBothYearsAndRejectStaleChanges();
      storePhotosAreProtectedAndRemainOnEdit();
    }
  }

  private MockMultipartFile data(String json) {
    return new MockMultipartFile("activity","activity.json","application/json",json.getBytes());
  }

  @Test void scopedRecordsOverlapBothYearsAndRejectStaleChanges() throws Exception {
    String url=path+"travel";
    mvc.perform(multipart(url).file(data(travel)).header("Authorization",asm))
      .andExpect(status().isOk()).andExpect(jsonPath("$.serial").value(1));
    for (String year : new String[]{"2026","2027"})
      mvc.perform(get(url).param("year",year).header("Authorization",admin))
        .andExpect(status().isOk()).andExpect(jsonPath("$.rows[0].asmName").value("one"))
        .andExpect(jsonPath("$.rows[0].serial").value(1));
    mvc.perform(get(url).param("year","2026").header("Authorization",other)).andExpect(jsonPath("$.rows").isEmpty());
    mvc.perform(get(url).param("year","2026").header("Authorization",finance)).andExpect(status().isForbidden());
    mvc.perform(get("/api/v1/admin/finance/dashboard").header("Authorization",asm)).andExpect(status().isForbidden());
    String edit=travel.replace("{","{\"serial\":1,\"revision\":1,").replace("Planned","Completed");
    mvc.perform(multipart(url).file(data(edit)).header("Authorization",other)).andExpect(status().isConflict());
    mvc.perform(multipart(url).file(data(edit)).header("Authorization",asm)).andExpect(status().isOk());
    mvc.perform(multipart(url).file(data(edit)).header("Authorization",asm)).andExpect(status().isConflict());
    mvc.perform(multipart(url).file(data(travel.replace("2027","2025"))).header("Authorization",asm)).andExpect(status().isBadRequest());
  }

  @Test void storePhotosAreProtectedAndRemainOnEdit() throws Exception {
    String url=path+"visibility";
    String row="""
        {"asmId":"one","city":"Delhi","start":"2026-01-02","end":"2026-01-11","brand":"Barilla",
        "store":"Food Square","displayType":"FSU","status":"Live"}
        """;
    var image=new ByteArrayOutputStream();
    ImageIO.write(new BufferedImage(10,10,BufferedImage.TYPE_INT_RGB),"png",image);
    mvc.perform(multipart(url).file(data(row)).file("photo",new byte[]{1,2}).header("Authorization",admin))
      .andExpect(status().isBadRequest());
    mvc.perform(multipart(url).file(data(row)).file("photo",image.toByteArray()).header("Authorization",admin))
      .andExpect(status().isOk()).andExpect(jsonPath("$.serial").value(1));
    mvc.perform(multipart(url).file(data(row.replace("{","{\"serial\":1,\"revision\":1,"))).header("Authorization",asm))
      .andExpect(status().isOk());
    mvc.perform(get(url+"/1/photo").header("Authorization",other)).andExpect(status().isNotFound());
    mvc.perform(get(url+"/1/photo").header("Authorization",asm)).andExpect(status().isOk()).andExpect(content().contentType("image/jpeg"));
    mvc.perform(multipart(url).file(data(row.replace("{","{\"serial\":1,\"revision\":2,\"removePhoto\":true,"))).header("Authorization",asm))
      .andExpect(status().isOk());
    mvc.perform(get(url+"/1/photo").header("Authorization",admin)).andExpect(status().isNotFound());
  }
}
