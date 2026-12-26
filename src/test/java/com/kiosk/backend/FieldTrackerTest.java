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
  private String admin,asm,other,finance,owner,brandManager,ho;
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
    new ResourceDatabasePopulator(new ClassPathResource("db/migration/V39__field_masters_and_deletion.sql"), new ClassPathResource("db/migration/V41__mobile_tracker_accounts.sql"), new ClassPathResource("db/migration/V46__field_profiles.sql"), new ClassPathResource("db/migration/V47__visibility_allocation_details.sql"),
        new ClassPathResource("db/migration/V56__field_activity_channels_and_zones.sql"),
        new ClassPathResource("db/migration/V61__field_business_zones.sql")).execute(source);
    prepare(new JdbcTemplate(source));
  }

  private void prepare(JdbcTemplate db) {
    var encoder=new BCryptPasswordEncoder(4);
    var tokens=new TokenService("tracker-tests-stable-signing-key-32-characters",db,encoder);
    var hash=encoder.encode("test-password");
    for (var id : new String[]{"owner","admin","one","two","finance","brand-manager","ho"})
      db.update("INSERT INTO app_users(id,login,password_hash,role,display_name) VALUES(?,?,?,?,?)",
        id,id,hash,(id.equals("admin")||id.equals("owner"))?"ADMIN":id.equals("finance")?"FINANCE":id.equals("brand-manager")?"BRAND_MANAGER":id.equals("ho")?"HO":"ASM",id);
    db.update("INSERT INTO super_admins(user_id) VALUES('owner')");
    owner="Bearer "+tokens.login("owner","test-password").get("accessToken");
    ho="Bearer "+tokens.login("ho","test-password","HO").get("accessToken");
    admin="Bearer "+tokens.login("admin","test-password").get("accessToken");
    asm="Bearer "+tokens.login("one","test-password").get("accessToken");
    other="Bearer "+tokens.login("two","test-password").get("accessToken");
    finance="Bearer "+tokens.login("finance","test-password").get("accessToken");
    brandManager="Bearer "+tokens.login("brand-manager","test-password","BRAND_MANAGER").get("accessToken");
    for (var account : new String[]{"owner","admin","one","brand-manager","ho"})
      Assertions.assertNotNull(tokens.login(account,"test-password","EMPLOYEE").get("accessToken"));
    Assertions.assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> tokens.login("finance","test-password","EMPLOYEE"));
    Assertions.assertThrows(org.springframework.web.server.ResponseStatusException.class, () -> tokens.login("brand-manager","test-password","ASM"));
    mvc=MockMvcBuilders.standaloneSetup(new FieldTrackerController(db,new PromoterPhotoFiles(".")),
        new AdminManagementController(db,encoder,org.mockito.Mockito.mock(AuditEvents.class),tokens))
        .addFilters(new AuthFilter(tokens)).build();
  }

  @Test
  @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="KIOSK_RESTORE_TEST_JDBC_URL", matches=".+")
  void verifyOnPostgres() throws Exception {
    try (var pg = new PostgresTestDatabase("tracker_test")) {
      var migrations=org.flywaydb.core.Flyway.configure().dataSource(pg.dataSource()).schemas("tracker_test")
          .defaultSchema("tracker_test");
      migrations.target("38").load().migrate();
      var db=new JdbcTemplate(pg.dataSource());
      db.update("""
        INSERT INTO field_ops.activities(tracker,serial_no,asm_name,city,start_date,end_date,status,brand,store_name,display_type,updated_by)
        VALUES('visibility',99,'Historical','Mumbai','2024-01-01','2024-01-03','Completed','Prior','Original','FSU','owner')
        """);
      db.update("INSERT INTO locations(id,name) VALUES('prior-location','Prior store')");
      db.update("INSERT INTO promoters(id,employee_code,name,location_id) VALUES('prior-promoter','PRIOR','Prior promoter','prior-location')");
      db.update("INSERT INTO products(id,sku,name,price) VALUES('prior-product','PRIOR','Prior product',10)");
      db.update("INSERT INTO product_location_stock(product_id,location_id,stock) VALUES('prior-product','prior-location',5)");
      migrations.target("latest").load().migrate();
      Assertions.assertEquals("Prior store", db.queryForObject("SELECT name FROM operations.locations WHERE id='prior-location'",String.class));
      Assertions.assertEquals(5, db.queryForObject("SELECT stock FROM operations.product_location_stock WHERE product_id='prior-product'",Integer.class));
      db.update("UPDATE operations.product_location_stock SET stock=9 WHERE product_id='prior-product'");
      Assertions.assertEquals(9,db.queryForObject("SELECT closing_stock FROM operations.kiosk_daily_stock WHERE product_id='prior-product' ORDER BY business_date DESC LIMIT 1",Integer.class));
      Assertions.assertEquals("tracker_test",db.queryForObject("SELECT table_schema FROM information_schema.tables WHERE table_name='app_users'",String.class));
      // A previously configured JDBC URL may name only the identity schema.
      var hikari = new com.zaxxer.hikari.HikariConfig();
      hikari.setJdbcUrl(pg.dataSource().getUrl().replace(",operations",""));
      hikari.setUsername(pg.dataSource().getUsername());
      hikari.setPassword(pg.dataSource().getPassword());
      var settings = new java.util.Properties();
      try (var input = new ClassPathResource("application.properties").getInputStream()) {
        settings.load(input);
      }
      hikari.setConnectionInitSql(settings.getProperty("spring.datasource.hikari.connection-init-sql"));
      try (var pool = new com.zaxxer.hikari.HikariDataSource(hikari)) {
        var runtime = new JdbcTemplate(pool);
        Assertions.assertEquals("Prior store",runtime.queryForObject("SELECT name FROM locations WHERE id='prior-location'",String.class));
        Assertions.assertEquals("tracker_test",runtime.queryForObject("SELECT current_schema()",String.class));
      }
      Assertions.assertEquals("Prior",db.queryForObject("SELECT name FROM field_ops.brands",String.class));
      Assertions.assertEquals("Original",db.queryForObject("SELECT name FROM field_ops.stores",String.class));
      prepare(db);
      scopedRecordsOverlapBothYearsAndRejectStaleChanges();
      storePhotosAreProtectedAndRemainOnEdit();
    }
  }

  private MockMultipartFile data(String json) {
    return new MockMultipartFile("activity","activity.json","application/json",json.getBytes());
  }

  @Test void brandManagerCanReadBothTrackersButCannotEditTravelOrAccessOtherModules() throws Exception {
    mvc.perform(get(path+"visibility").param("year","2026").header("Authorization",brandManager))
      .andExpect(status().isOk()).andExpect(jsonPath("$.people.length()").value(2));
    mvc.perform(get(path+"travel").param("year","2026").header("Authorization",brandManager))
      .andExpect(status().isOk()).andExpect(jsonPath("$.people.length()").value(2));
    mvc.perform(multipart(path+"travel").file(data(travel)).header("Authorization",brandManager))
      .andExpect(status().isForbidden());
    mvc.perform(get("/api/v1/promoter/profile").header("Authorization",brandManager))
      .andExpect(status().isForbidden());
  }

  @Test void superAdminCanListAndResetMobileUsers() throws Exception {
    var url="/api/v1/admin/admins/field-users";
    mvc.perform(get(url).header("Authorization",owner))
      .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(4))
      .andExpect(jsonPath("$[*].password_hash").doesNotExist());
    mvc.perform(get(url).header("Authorization",admin)).andExpect(status().isForbidden());
    mvc.perform(patch("/api/v1/admin/admins/brand-manager/mobile-password")
      .header("Authorization",owner).contentType("application/json")
      .content("{\"password\":\"new-mobile-password\"}")).andExpect(status().isNoContent());
    mvc.perform(get(path+"visibility").param("year","2026").header("Authorization",brandManager))
      .andExpect(status().isUnauthorized());
  }

  @Test void scopedRecordsOverlapBothYearsAndRejectStaleChanges() throws Exception {
    String url=path+"travel";
    mvc.perform(multipart(url).file(data(travel.replace("{","{\"zone\":\"REST OF WEST07\","))).header("Authorization",asm))
      .andExpect(status().isOk()).andExpect(jsonPath("$.serial").value(1));
    mvc.perform(get(path+"travel").param("year","2026").header("Authorization",ho)).andExpect(status().isOk()).andExpect(jsonPath("$.rows[0].asmName").value("one"));
    mvc.perform(get("/api/v1/admin/finance/dashboard").header("Authorization",ho)).andExpect(status().isForbidden());
    for (String year : new String[]{"2026","2027"})
      mvc.perform(get(url).param("year",year).header("Authorization",admin))
        .andExpect(status().isOk()).andExpect(jsonPath("$.rows[0].asmName").value("one"))
        .andExpect(jsonPath("$.rows[0].serial").value(1))
        .andExpect(jsonPath("$.rows[0].city").value("Pune"))
        .andExpect(jsonPath("$.rows[0].zone").value("REST OF WEST07"));
    mvc.perform(get(url).param("year","2026").header("Authorization",other))
      .andExpect(status().isOk()).andExpect(jsonPath("$.rows[0].asmName").value("one"))
      .andExpect(jsonPath("$.people.length()").value(2));
    mvc.perform(get(url).param("year","2026").header("Authorization",finance)).andExpect(status().isForbidden());
    mvc.perform(get("/api/v1/admin/finance/dashboard").header("Authorization",asm)).andExpect(status().isForbidden());
    String edit=travel.replace("{","{\"serial\":1,\"revision\":1,").replace("Planned","Completed");
    mvc.perform(multipart(url).file(data(edit)).header("Authorization",other)).andExpect(status().isConflict());
    mvc.perform(multipart(url).file(data(edit)).header("Authorization",asm)).andExpect(status().isOk());
    mvc.perform(multipart(url).file(data(edit)).header("Authorization",asm)).andExpect(status().isConflict());
    mvc.perform(multipart(url).file(data(travel.replace("2027","2025"))).header("Authorization",asm)).andExpect(status().isBadRequest());
    for (String token : new String[]{admin,asm})
      mvc.perform(delete(url+"/1?revision=2").header("Authorization",token)).andExpect(status().isForbidden());
    mvc.perform(delete(url+"/1?revision=1").header("Authorization",owner)).andExpect(status().isConflict());
    mvc.perform(delete(url+"/1?revision=2").header("Authorization",owner)).andExpect(status().isNoContent());
    mvc.perform(get(url).param("year","2027").header("Authorization",owner)).andExpect(jsonPath("$.rows").isEmpty());
    mvc.perform(multipart(url).file(data(travel)).header("Authorization",asm)).andExpect(jsonPath("$.serial").value(2));
  }

  @Test void storePhotosAreProtectedAndRemainOnEdit() throws Exception {
    String url=path+"visibility";
    String row="""
        {"asmId":"one","city":"Delhi, Delhi","start":"2026-01-02","end":"2026-01-11","brand":"Barilla",
        "store":"Food Square","displayType":"FSU","status":"Live"}
        """;
    var image=new ByteArrayOutputStream();
    String brand="{\"type\":\"brand\",\"name\":\"Barilla\"}";
    String store="{\"type\":\"store\",\"name\":\"Food Square\",\"city\":\"Delhi, Delhi\"}";
    mvc.perform(post(url+"/masters").contentType("application/json").content(brand).header("Authorization",asm)).andExpect(status().isForbidden());
    for (String entry : new String[]{brand,store,store.replace("Delhi, Delhi","Baga, Goa")})
      mvc.perform(post(url+"/masters").contentType("application/json").content(entry).header("Authorization",admin)).andExpect(status().isOk());
    mvc.perform(post(url+"/masters").contentType("application/json").content(brand.replace("Barilla","barilla")).header("Authorization",admin)).andExpect(status().isConflict());
    mvc.perform(delete(url+"/masters").contentType("application/json").content(store).header("Authorization",admin)).andExpect(status().isForbidden());
    mvc.perform(delete(url+"/masters").contentType("application/json").content(store.replace("Delhi, Delhi","Baga, Goa")).header("Authorization",owner)).andExpect(status().isOk());
    mvc.perform(multipart(url).file(data(row.replace("Delhi, Delhi","Baga, Goa"))).header("Authorization",asm)).andExpect(status().isBadRequest());
    ImageIO.write(new BufferedImage(10,10,BufferedImage.TYPE_INT_RGB),"png",image);
    mvc.perform(multipart(url).file(data(row)).file("photo",new byte[]{1,2}).header("Authorization",admin))
      .andExpect(status().isBadRequest());
    mvc.perform(multipart(url).file(data(row.replace("{","{\"zone\":\"NORTH04\",\"channel\":\"MT\",\"location\":\"South Extension\",\"allocatedBy\":\"Allocator\","))).file("photo",image.toByteArray()).header("Authorization",admin))
      .andExpect(status().isOk()).andExpect(jsonPath("$.serial").value(1));
    mvc.perform(multipart(url).file(data(row.replace("{","{\"serial\":1,\"revision\":1,"))).header("Authorization",asm))
      .andExpect(status().isOk());
    mvc.perform(get(url).param("year","2026").header("Authorization",admin))
      .andExpect(status().isOk()).andExpect(jsonPath("$.rows[0].location").value("South Extension"))
      .andExpect(jsonPath("$.rows[0].zone").value("NORTH04"))
      .andExpect(jsonPath("$.rows[0].channel").value("MT"))
      .andExpect(jsonPath("$.rows[0].allocatedBy").value("Allocator"));
    mvc.perform(get(url+"/1/photo").header("Authorization",other)).andExpect(status().isNotFound());
    mvc.perform(get(url+"/1/photo").header("Authorization",asm)).andExpect(status().isOk()).andExpect(content().contentType("image/jpeg"));
    mvc.perform(delete(url+"/masters").contentType("application/json").content(brand).header("Authorization",owner)).andExpect(status().isConflict());
    mvc.perform(multipart(url).file(data(row)).file("photo",image.toByteArray()).header("Authorization",admin)).andExpect(status().isOk());
    mvc.perform(delete(url+"/2?revision=1").header("Authorization",owner)).andExpect(status().isNoContent());
    mvc.perform(get(url+"/2/photo").header("Authorization",owner)).andExpect(status().isNotFound());
    mvc.perform(multipart(url).file(data(row.replace("{","{\"serial\":1,\"revision\":2,\"removePhoto\":true,"))).header("Authorization",asm))
      .andExpect(status().isOk());
    mvc.perform(get(url+"/1/photo").header("Authorization",admin)).andExpect(status().isNotFound());
  }

  @Test void typedOutletIsRegisteredAndReusedWithoutCaseDuplicates() throws Exception {
    String url=path+"visibility";
    mvc.perform(post(url+"/masters").contentType("application/json").content("{\"type\":\"brand\",\"name\":\"Barilla\"}")
      .header("Authorization",admin)).andExpect(status().isOk());
    String row="""
        {"asmId":"one","city":"Thane, Maharashtra","start":"2026-12-01","end":"2027-01-31",
        "brand":"Barilla","store":"New Outlet","displayType":"FSU","status":"Planned","createOutlet":true}
        """;
    mvc.perform(multipart(url).file(data(row)).header("Authorization",asm)).andExpect(status().isOk());
    mvc.perform(multipart(url).file(data(row.replace("New Outlet","new outlet"))).header("Authorization",asm)).andExpect(status().isOk());
    mvc.perform(get(url).param("year","2027").header("Authorization",admin)).andExpect(status().isOk())
      .andExpect(jsonPath("$.masters.stores.length()").value(1))
      .andExpect(jsonPath("$.rows[0].store").value("New Outlet"))
      .andExpect(jsonPath("$.rows[1].store").value("New Outlet"));
  }
}
