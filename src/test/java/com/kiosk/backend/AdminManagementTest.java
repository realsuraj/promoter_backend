package com.kiosk.backend;

import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AdminManagementTest {
  private JdbcTemplate db;
  private MockMvc mvc;
  private TokenService tokens;
  private BCryptPasswordEncoder encoder;
  private String originalPasswordHash;
  private static final String PASSWORD = "admin-management-password";
  private final ObjectMapper mapper = new ObjectMapper();

  @BeforeEach void setup() throws Exception {
    var source=new DriverManagerDataSource("jdbc:h2:mem:admin_management;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
    db=new JdbcTemplate(source);
    db.execute("DROP ALL OBJECTS");
    TestDatabaseSchema.populateBeforeSuperAdmin(source);
    encoder=new BCryptPasswordEncoder();
    originalPasswordHash=encoder.encode(PASSWORD);
    db.update("INSERT INTO app_users(id,login,password_hash,role,display_name) VALUES('owner','suraj',?,'ADMIN','Suraj')",originalPasswordHash);
    db.update("INSERT INTO app_users(id,login,password_hash,role,display_name) VALUES('operator','operator',?,'ADMIN','Operator')",encoder.encode(PASSWORD));
    db.update("INSERT INTO promoters(id,employee_code,name) VALUES('promoter','EMP','Promoter')");
    db.update("INSERT INTO app_users(id,login,password_hash,role,display_name,promoter_id) VALUES('promoter-user','EMP',?,'PROMOTER','Promoter','promoter')",encoder.encode(PASSWORD));
    new ResourceDatabasePopulator(new ClassPathResource("db/migration/V3__super_admin.sql"),new ClassPathResource("db/migration/V4__attendance_assignment_snapshots.sql")).execute(source);
    TestDatabaseSchema.populateAttendanceDays(source);
    TestDatabaseSchema.populateInventoryAudit(source);
    new ResourceDatabasePopulator(new ClassPathResource("db/migration/V29__manager_roles.sql"),
        new ClassPathResource("db/migration/V34__finance_role.sql"),
        new ClassPathResource("db/migration/V46__field_profiles.sql")).execute(source);
    tokens=new TokenService("super-admin-tests-stable-signing-key-32-characters",db,encoder);
    mvc=MockMvcBuilders.standaloneSetup(new AdminManagementController(db,encoder,mock(AuditEvents.class),tokens),new AdminSessionController(tokens,new AuditEvents(db,mapper)),
        new ApiController(db,tokens,encoder,new LocationEvidenceService(db),mock(AuditEvents.class)),
        new CategoryMasterController(new CategoryMasterService(db),mock(AuditEvents.class))).addFilters(new AuthFilter(tokens)).build();
  }

  private String bearer(String login) { return "Bearer "+tokens.login(login,PASSWORD).get("accessToken"); }
  @Test void employeeLoginAcceptsOperationsAccountsButNotPromoters() {
    db.update("INSERT INTO app_users(id,login,password_hash,role,display_name) VALUES('manager','manager',?,'PROMOTER_MANAGER','Manager')",originalPasswordHash);
    assertNotNull(tokens.login("manager",PASSWORD,"EMPLOYEE").get("accessToken"));
    assertThrows(org.springframework.web.server.ResponseStatusException.class,() -> tokens.login("EMP",PASSWORD,"EMPLOYEE"));
    assertNotNull(tokens.login("EMP",PASSWORD,"PROMOTER").get("accessToken"));
  }
  private String body(String login,String password) throws Exception {
    return mapper.writeValueAsString(Map.of("login",login,"name","New Admin","password",password,"role","PROMOTER_MANAGER"));
  }

  @Test void adminSetsPresenceIntervalAndPromoterReceivesIt() throws Exception {
    db.update("INSERT INTO locations(id,name) VALUES('kiosk','Test kiosk')");
    db.update("UPDATE promoters SET location_id='kiosk' WHERE id='promoter'");
    String admin=bearer("suraj");
    mvc.perform(patch("/api/v1/admin/promoters/promoter").header("Authorization",admin)
        .contentType(MediaType.APPLICATION_JSON).content("{\"presenceIntervalMinutes\":1}"))
        .andExpect(status().isOk()).andExpect(jsonPath("$.presenceIntervalMinutes").value(1));
    mvc.perform(get("/api/v1/promoter/profile").header("Authorization",bearer("EMP")))
        .andExpect(status().isOk()).andExpect(jsonPath("$.presenceIntervalMinutes").value(1));
    mvc.perform(patch("/api/v1/admin/promoters/promoter").header("Authorization",admin)
        .contentType(MediaType.APPLICATION_JSON).content("{\"presenceIntervalMinutes\":7}"))
        .andExpect(status().isBadRequest());
  }

  @Test void migrationPromotesSurajWithoutChangingCredentialsAndEnforcesOneOwner() {
    assertEquals(originalPasswordHash,db.queryForObject("SELECT password_hash FROM app_users WHERE id='owner'",String.class));
    assertEquals("SUPER_ADMIN",db.queryForObject("SELECT role FROM authenticated_users WHERE id='owner'",String.class));
    assertEquals("ADMIN",db.queryForObject("SELECT role FROM authenticated_users WHERE id='operator'",String.class));
    assertThrows(org.springframework.dao.DataIntegrityViolationException.class,() ->
        db.update("INSERT INTO super_admins(user_id) VALUES('operator')"));
    assertThrows(org.springframework.dao.DataIntegrityViolationException.class,() ->
        db.update("UPDATE app_users SET role='PROMOTER',promoter_id='promoter' WHERE id='owner'"));
  }

  @Test void superAdminListsAndCreatesManagersWithoutExposingCredentials() throws Exception {
    String auth=bearer("suraj");
    mvc.perform(get("/api/v1/admin/admins").header("Authorization",auth))
        .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2))
        .andExpect(jsonPath("$[*].password_hash").doesNotExist());
    mvc.perform(post("/api/v1/admin/admins").header("Authorization",auth).contentType(MediaType.APPLICATION_JSON)
        .content(body("new-admin","a-long-initial-password")))
        .andExpect(status().isOk()).andExpect(jsonPath("$.role").value("PROMOTER_MANAGER"))
        .andExpect(jsonPath("$.password").doesNotExist());
    assertTrue(encoder.matches("a-long-initial-password",db.queryForObject("SELECT password_hash FROM app_users WHERE login='new-admin'",String.class)));
    assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM super_admins",Integer.class));
  }

  @Test void adminsAndPromotersCannotListOrCreateAdministrators() throws Exception {
    for (String login : new String[]{"operator","EMP"}) {
      String auth=bearer(login);
      mvc.perform(get("/api/v1/admin/admins").header("Authorization",auth)).andExpect(status().isForbidden());
      mvc.perform(post("/api/v1/admin/admins").header("Authorization",auth).contentType(MediaType.APPLICATION_JSON)
          .content(body("blocked-"+login,"a-long-initial-password"))).andExpect(status().isForbidden());
    }
    mvc.perform(get("/api/v1/admin/admins")).andExpect(status().isUnauthorized());
    assertEquals(3,db.queryForObject("SELECT COUNT(*) FROM app_users",Integer.class));
  }

  @Test void invalidAndDuplicateAdminsAreRejectedWithoutChangingAccounts() throws Exception {
    String auth=bearer("suraj");
    mvc.perform(post("/api/v1/admin/admins").header("Authorization",auth).contentType(MediaType.APPLICATION_JSON)
        .content(body("OPERATOR","a-long-initial-password"))).andExpect(status().isConflict());
    mvc.perform(post("/api/v1/admin/admins").header("Authorization",auth).contentType(MediaType.APPLICATION_JSON)
        .content(body("weak-password","short"))).andExpect(status().isBadRequest());
    mvc.perform(post("/api/v1/admin/admins").header("Authorization",auth).contentType(MediaType.APPLICATION_JSON)
        .content(body("bad login","a-long-initial-password"))).andExpect(status().isBadRequest());
    assertEquals(3,db.queryForObject("SELECT COUNT(*) FROM app_users",Integer.class));
  }

  @Test void superAdminKeepsOperationalAccessAndBrowserSessionRole() throws Exception {
    String auth=bearer("suraj");
    for(String route:new String[]{"products","promoters","locations","categories","sales","attendance"})
      mvc.perform(get("/api/v1/admin/"+route).header("Authorization",auth)).andExpect(status().isOk());
    mvc.perform(post("/api/v1/auth/admin/login").contentType(MediaType.APPLICATION_JSON)
        .content(mapper.writeValueAsString(Map.of("username","suraj","password",PASSWORD))))
        .andExpect(status().isOk()).andExpect(jsonPath("$.user.role").value("SUPER_ADMIN"));
  }

  @Test void superAdminCannotCreateAdditionalAdministrators() throws Exception {
    String owner = bearer("suraj");
    for (String role : new String[]{"ADMIN", "SUPER_ADMIN", ""}) {
      mvc.perform(post("/api/v1/admin/admins").header("Authorization", owner)
          .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(Map.of(
              "login", "new-admin", "name", "New Admin", "password", PASSWORD, "role", role))))
          .andExpect(status().isBadRequest());
    }
    mvc.perform(post("/api/v1/admin/admins").header("Authorization", owner)
        .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(Map.of(
            "login", "new-admin", "name", "New Admin", "password", PASSWORD))))
        .andExpect(status().isBadRequest());
    assertEquals(3, db.queryForObject("SELECT COUNT(*) FROM app_users", Integer.class));
  }

  @Test void managerAccountsCanSignInAndAccessOnlyTheirOperations() throws Exception {
    String owner = bearer("suraj");
    for (String role : new String[]{"PROMOTER_MANAGER", "INVENTORY_MANAGER"}) {
      String login = role.toLowerCase();
      mvc.perform(post("/api/v1/admin/admins").header("Authorization", owner)
          .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(Map.of(
              "login", login, "name", role, "password", PASSWORD, "role", role))))
          .andExpect(status().isOk()).andExpect(jsonPath("$.role").value(role));
      mvc.perform(post("/api/v1/auth/admin/login").contentType(MediaType.APPLICATION_JSON)
          .content(mapper.writeValueAsString(Map.of("username", login, "password", PASSWORD))))
          .andExpect(status().isOk()).andExpect(jsonPath("$.user.role").value(role));
      String auth = bearer(login);
      boolean promoter = role.equals("PROMOTER_MANAGER");
      for (String route : new String[]{"admins", "sales", "inventory-management/snapshot", promoter ? "categories" : "promoters", promoter ? "kiosk-stock-history?productId=missing&locationId=missing&from=2026-12-01&to=2026-12-02" : "attendance"})
        mvc.perform(get("/api/v1/admin/" + route).header("Authorization", auth)).andExpect(status().isForbidden());
      mvc.perform(get("/api/v1/admin/inventory-dashboard/snapshot").header("Authorization", auth))
          .andExpect(promoter ? status().isForbidden() : status().isOk());
      for (String route : new String[]{"products", "locations", promoter ? "promoters" : "categories"})
        mvc.perform(get("/api/v1/admin/" + route).header("Authorization", auth)).andExpect(status().isOk());
      mvc.perform(delete("/api/v1/admin/" + (promoter ? "products" : "promoters") + "/missing")
          .header("Authorization", auth)).andExpect(status().isForbidden());
      assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM audit_events WHERE actor_role=? AND action='SIGN_IN'", Integer.class, role));
    }
    mvc.perform(get("/api/v1/admin/admins").header("Authorization", owner))
        .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(4));
    mvc.perform(get("/api/v1/admin/inventory-management/snapshot").header("Authorization", owner))
        .andExpect(status().isOk()).andExpect(jsonPath("$.office.stocks").isArray())
        .andExpect(jsonPath("$.products").isArray());
  }

  @Test void existingSessionRefreshesIntoNewRoleAndRejectsStalePrivileges() {
    var existing=tokens.login("operator",PASSWORD);
    String auth=existing.get("accessToken").toString();
    assertNotNull(tokens.verify(auth));
    db.update("DELETE FROM super_admins");
    db.update("INSERT INTO super_admins(user_id) VALUES('operator')");
    assertNull(tokens.verify(auth));
    var refreshed=tokens.refresh(existing.get("refreshToken").toString());
    assertEquals("SUPER_ADMIN",((Map<?,?>)refreshed.get("user")).get("role"));
    db.update("DELETE FROM super_admins");
    assertNull(tokens.verify(refreshed.get("accessToken").toString()));
  }

  @Test void financeAndFieldAccountsCanSignInAndFinancePasswordCanBeReset() throws Exception {
    String owner = bearer("suraj");
    for (String role : new String[]{"FINANCE", "ASM", "HO", "BRAND_MANAGER"}) {
      String login = role.toLowerCase();
      var created = mvc.perform(post("/api/v1/admin/admins").header("Authorization", owner)
          .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(Map.of(
              "login", login, "name", role, "password", PASSWORD, "role", role))))
          .andExpect(status().isOk()).andReturn().getResponse();
      var response = mvc.perform(post("/api/v1/auth/admin/login").contentType(MediaType.APPLICATION_JSON)
          .content(mapper.writeValueAsString(Map.of("username", " " + login + " ", "password", PASSWORD))))
          .andExpect(status().isOk()).andExpect(jsonPath("$.user.role").value(role)).andReturn().getResponse();
      assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM audit_events WHERE actor_role=? AND action='SIGN_IN'", Integer.class, role));
      var cookie = response.getCookie(AdminSessionController.COOKIE);
      mvc.perform(post("/api/v1/auth/admin/refresh").cookie(cookie).contentType(MediaType.APPLICATION_JSON).content("{}"))
          .andExpect(status().isOk()).andExpect(jsonPath("$.user.role").value(role));
      String auth = "Bearer " + mapper.readTree(response.getContentAsString()).get("accessToken").asText();
      mvc.perform(get("/api/v1/admin/admins").header("Authorization", auth)).andExpect(status().isForbidden());
      if (role.equals("FINANCE")) {
        String id = mapper.readTree(created.getContentAsString()).get("id").asText();
        mvc.perform(patch("/api/v1/admin/admins/" + id + "/password").header("Authorization", auth)
            .contentType(MediaType.APPLICATION_JSON).content("{\"password\":\"new-finance-password\"}"))
            .andExpect(status().isForbidden());
        mvc.perform(patch("/api/v1/admin/admins/" + id + "/password").header("Authorization", owner)
            .contentType(MediaType.APPLICATION_JSON).content("{\"password\":\"new-finance-password\"}"))
            .andExpect(status().isNoContent());
        assertNull(tokens.verify(auth.substring(7)));
        mvc.perform(post("/api/v1/auth/admin/login").contentType(MediaType.APPLICATION_JSON)
            .content("{\"username\":\"finance\",\"password\":\"new-finance-password\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.user.role").value("FINANCE"));
      }
    }
  }

  @Test void configuredSurajBootstrapCreatesTheOwnerOnceWithoutResettingCredentials() throws Exception {
    db.update("DELETE FROM super_admins");
    db.update("DELETE FROM app_users WHERE id='owner'");
    var setup=new KioskApplication().initializeAdmin(db,encoder,"suraj",PASSWORD);
    setup.run();
    var before=db.queryForObject("SELECT password_hash FROM app_users WHERE login='suraj'",String.class);
    setup.run();
    assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM super_admins",Integer.class));
    assertEquals("SUPER_ADMIN",db.queryForObject("SELECT role FROM authenticated_users WHERE login='suraj'",String.class));
    assertEquals(before,db.queryForObject("SELECT password_hash FROM app_users WHERE login='suraj'",String.class));
  }
}
