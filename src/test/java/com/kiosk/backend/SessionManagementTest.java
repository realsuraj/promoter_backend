package com.kiosk.backend;

import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.file.Path;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SessionManagementTest {
  private static final String SECRET = "session-test-signing-key-at-least-32-characters";
  private static final String PASSWORD = "session-test-password";
  private JdbcTemplate db;
  private TokenService tokens;
  private BCryptPasswordEncoder encoder;
  private MockMvc mvc;
  private final ObjectMapper mapper = new ObjectMapper();
  @TempDir Path temporary;

  @BeforeEach void setup() throws Exception {
    var source = new DriverManagerDataSource("jdbc:h2:mem:sessions;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1","sa","");
    db = new JdbcTemplate(source);
    db.execute("DROP ALL OBJECTS");
    TestDatabaseSchema.populate(source);
    encoder = new BCryptPasswordEncoder();
    db.update("INSERT INTO app_users(id,login,password_hash,role,display_name) VALUES('admin','admin',?,'ADMIN','Admin')",encoder.encode(PASSWORD));
    tokens = new TokenService(SECRET,db,encoder);
    mvc = MockMvcBuilders.standaloneSetup(new AdminSessionController(tokens,mock(AuditEvents.class)),
        new ApiController(db,tokens,encoder,new LocationEvidenceService(db),mock(AuditEvents.class))).addFilters(new AuthFilter(tokens)).build();
  }

  @Test void signingKeySurvivesReloadAndExplicitKeysAreRespected() throws Exception {
    Path file = temporary.resolve("config/signing-key");
    String first = JwtSigningKey.load("",file);
    assertTrue(first.length() >= 32);
    assertEquals(first,JwtSigningKey.load("",file));
    assertEquals(SECRET,JwtSigningKey.load(SECRET,file));
    assertThrows(IllegalStateException.class,() -> JwtSigningKey.load("weak",file));
  }

  @Test void accessAndRefreshSurviveServiceRestart() {
    var login = tokens.login("admin",PASSWORD);
    var restarted = new TokenService(SECRET,db,encoder);
    assertNotNull(restarted.verify(login.get("accessToken").toString()));
    var refreshed = restarted.refresh(login.get("refreshToken").toString());
    assertNotNull(restarted.verify(refreshed.get("accessToken").toString()));
    assertThrows(org.springframework.web.server.ResponseStatusException.class,() -> tokens.refresh(login.get("refreshToken").toString()));
  }

  @Test void logoutAndPasswordChangeRevokeSessions() {
    var login = tokens.login("admin",PASSWORD);
    tokens.logout(login.get("refreshToken").toString());
    assertNull(tokens.verify(login.get("accessToken").toString()));
    assertThrows(org.springframework.web.server.ResponseStatusException.class,() -> tokens.refresh(login.get("refreshToken").toString()));
    var second = tokens.login("admin",PASSWORD);
    tokens.changePassword(tokens.verify(second.get("accessToken").toString()),PASSWORD,"new-session-password");
    assertNull(tokens.verify(second.get("accessToken").toString()));
  }

  @Test void expiredSessionCannotRefreshOrAuthorize() {
    var login = tokens.login("admin",PASSWORD);
    db.update("UPDATE auth_sessions SET expires_at_epoch_ms=0");
    assertNull(tokens.verify(login.get("accessToken").toString()));
    assertThrows(org.springframework.web.server.ResponseStatusException.class,() -> tokens.refresh(login.get("refreshToken").toString()));
  }

  @Test void administratorCanResetPromoterPasswordAndRevokePriorSessions() throws Exception {
    db.update("INSERT INTO promoters(id,employee_code,name) VALUES('p','EMP','Promoter')");
    db.update("INSERT INTO app_users(id,login,password_hash,role,display_name,promoter_id) VALUES('p-user','EMP',?,'PROMOTER','Promoter','p')",encoder.encode(PASSWORD));
    var previous = tokens.login("EMP",PASSWORD);
    String admin = tokens.login("admin",PASSWORD).get("accessToken").toString();
    String replacement = "Test9!Ab";

    mvc.perform(patch("/api/v1/admin/promoters/p/password")
        .header("Authorization","Bearer "+previous.get("accessToken"))
        .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(Map.of("password",replacement))))
        .andExpect(status().isForbidden());
    mvc.perform(patch("/api/v1/admin/promoters/p/password")
        .header("Authorization","Bearer "+admin).contentType(MediaType.APPLICATION_JSON)
        .content("{\"password\":\"Test9!A\"}")).andExpect(status().isBadRequest());
    assertNotNull(tokens.verify(previous.get("accessToken").toString()));
    mvc.perform(patch("/api/v1/admin/promoters/p/password")
        .header("Authorization","Bearer "+admin)
        .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(Map.of("password",replacement))))
        .andExpect(status().isNoContent()).andExpect(content().string(""));

    assertNull(tokens.verify(previous.get("accessToken").toString()));
    assertThrows(org.springframework.web.server.ResponseStatusException.class,
        () -> tokens.refresh(previous.get("refreshToken").toString()));
    mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
        .content(mapper.writeValueAsString(Map.of("login","EMP","password",PASSWORD))))
        .andExpect(status().isUnauthorized());
    mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
        .content(mapper.writeValueAsString(Map.of("login","EMP","password",replacement))))
        .andExpect(status().isOk()).andExpect(jsonPath("$.user.role").value("PROMOTER"))
        .andExpect(jsonPath("$.user.id").value("p-user"));
  }

  @Test void administratorCanSetUpOnlineLoginForExistingPromoterWithoutAnAccount() throws Exception {
    db.update("INSERT INTO promoters(id,employee_code,name) VALUES('p','EMP','Promoter')");
    String admin = tokens.login("admin",PASSWORD).get("accessToken").toString();
    mvc.perform(patch("/api/v1/admin/promoters/p/password")
        .header("Authorization","Bearer "+admin)
        .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(Map.of("password",PASSWORD))))
        .andExpect(status().isNoContent());
    var result = tokens.login("EMP",PASSWORD);
    assertEquals("p",tokens.verify(result.get("accessToken").toString()).promoterId());
  }

  @Test void backgroundCredentialIsLocationOnlyAndRevokedWithItsSession() {
    db.update("INSERT INTO promoters(id,employee_code,name) VALUES('p','EMP','Promoter')");
    db.update("INSERT INTO app_users(id,login,password_hash,role,display_name,promoter_id) VALUES('p-user','EMP',?,'PROMOTER','Promoter','p')",encoder.encode(PASSWORD));
    var login=tokens.login("EMP",PASSWORD);
    String scoped=tokens.locationUploadToken(login.get("accessToken").toString(),java.time.Instant.now().minusSeconds(5),java.time.Instant.now().plusSeconds(3600));
    assertNotNull(tokens.verifyLocationToken(scoped));
    assertNull(tokens.verify(scoped));
    tokens.logout(login.get("refreshToken").toString());
    assertNull(tokens.verifyLocationToken(scoped));
  }

  @Test void backgroundCredentialCannotCallProfileSalesOrPasswordEndpoints() throws Exception {
    db.update("INSERT INTO promoters(id,employee_code,name) VALUES('p','EMP','Promoter')");
    db.update("INSERT INTO app_users(id,login,password_hash,role,display_name,promoter_id) VALUES('p-user','EMP',?,'PROMOTER','Promoter','p')",encoder.encode(PASSWORD));
    var login=tokens.login("EMP",PASSWORD);
    String access=login.get("accessToken").toString();
    String scoped=tokens.locationUploadToken(access,java.time.Instant.now().minusSeconds(5),java.time.Instant.now().plusSeconds(3600));
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/promoter/profile")
        .header("Authorization","Bearer "+scoped)).andExpect(status().isUnauthorized());
    mvc.perform(post("/api/v1/sales").header("Authorization","Bearer "+scoped)
        .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isUnauthorized());
    mvc.perform(post("/api/v1/auth/change-password").header("Authorization","Bearer "+scoped)
        .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isUnauthorized());
    mvc.perform(post("/api/v1/promoter/location-status").header("Authorization","Bearer "+scoped)
        .contentType(MediaType.APPLICATION_JSON).content("{\"presenceId\":\"unknown\",\"status\":\"GPS_DISABLED\"}"))
        .andExpect(status().isOk()).andExpect(jsonPath("$.saved").value(false));
    mvc.perform(post("/api/v1/promoter/location-events/batch").header("Authorization","Bearer "+scoped)
        .contentType(MediaType.APPLICATION_JSON).content("{\"events\":[]}")).andExpect(status().isOk());
    String future=tokens.locationUploadToken(access,java.time.Instant.now().plusSeconds(300),java.time.Instant.now().plusSeconds(3600));
    assertNull(tokens.verifyLocationToken(future));
    String expired=tokens.locationUploadToken(access,java.time.Instant.now().minusSeconds(300),java.time.Instant.now().minusSeconds(5));
    assertNull(tokens.verifyLocationToken(expired));
  }

  @Test void browserUsesPersistentHttpOnlyCookieWithoutExposingRefreshToken() throws Exception {
    var response = mvc.perform(post("/api/v1/auth/admin/login").contentType(MediaType.APPLICATION_JSON)
        .content(mapper.writeValueAsString(Map.of("username","admin","password",PASSWORD))))
        .andExpect(status().isOk()).andExpect(jsonPath("$.refreshToken").doesNotExist())
        .andExpect(header().string("Cache-Control","no-store")).andReturn().getResponse();
    String header = response.getHeader("Set-Cookie");
    assertTrue(header.contains("HttpOnly"));
    assertTrue(header.contains("SameSite=Strict"));
    assertTrue(header.contains("Max-Age=2592000"));
    assertTrue(header.contains("Path=/api/v1/auth/admin"));
    String value = header.split(";",2)[0].split("=",2)[1];
    var refreshed = mvc.perform(post("/api/v1/auth/admin/refresh").contentType(MediaType.APPLICATION_JSON)
        .content("{}").cookie(new Cookie(AdminSessionController.COOKIE,value)))
        .andExpect(status().isOk()).andExpect(jsonPath("$.refreshToken").doesNotExist()).andReturn().getResponse();
    String next = refreshed.getHeader("Set-Cookie").split(";",2)[0].split("=",2)[1];
    assertNotEquals(value,next);
    var access = mapper.readTree(refreshed.getContentAsString()).get("accessToken").asText();
    mvc.perform(post("/api/v1/auth/admin/logout").contentType(MediaType.APPLICATION_JSON).content("{}")
        .cookie(new Cookie(AdminSessionController.COOKIE,next))).andExpect(status().isOk())
        .andExpect(header().string("Set-Cookie",org.hamcrest.Matchers.containsString("Max-Age=0")));
    assertNull(tokens.verify(access));
  }

  @Test void crossSiteRequestsAreRejectedAndHttpsCookiesAreSecure() throws Exception {
    mvc.perform(post("/api/v1/auth/admin/refresh").header("Sec-Fetch-Site","cross-site")
        .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
    mvc.perform(post("/api/v1/auth/admin/refresh").contentType(MediaType.APPLICATION_JSON)
        .content("{}")).andExpect(status().isUnauthorized());
    mvc.perform(post("/api/v1/auth/admin/login").secure(true).contentType(MediaType.APPLICATION_JSON)
        .content(mapper.writeValueAsString(Map.of("username","admin","password",PASSWORD))))
        .andExpect(status().isOk()).andExpect(header().string("Set-Cookie",org.hamcrest.Matchers.containsString("Secure")));
  }
}
