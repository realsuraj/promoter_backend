package com.kiosk.backend;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.math.BigDecimal;
import java.util.*;

import static com.kiosk.backend.AuditEvents.Action.*;
import static com.kiosk.backend.AuditEvents.Resource.*;

@SpringBootApplication
@EnableScheduling
public class KioskApplication {
  public static void main(String[] args) throws Exception {
    if (args.length > 0 && "restore-backup".equals(args[0])) {
      BackupRestore.run(args);
      return;
    }
    SpringApplication.run(KioskApplication.class, args);
  }

  @Bean BCryptPasswordEncoder passwordEncoder() { return new BCryptPasswordEncoder(); }
  @Bean WebMvcConfigurer cors() { return new WebMvcConfigurer() { public void addCorsMappings(CorsRegistry r) { r.addMapping("/api/**").allowedOriginPatterns("*").allowedMethods("GET","POST","PUT","PATCH","DELETE","OPTIONS").allowedHeaders("*"); } }; }
  @Bean CommandLineRunner initializeAdmin(JdbcTemplate db, BCryptPasswordEncoder encoder,
      @Value("${kiosk.admin-username:}") String adminLogin,
      @Value("${kiosk.admin-password:}") String adminPassword) { return args -> {
    if (!adminLogin.isBlank() || !adminPassword.isBlank()) {
      if (adminLogin.isBlank() || adminPassword.length() < 12)
        throw new IllegalStateException("Set both ADMIN_USERNAME and an ADMIN_PASSWORD of at least 12 characters.");
      if (db.queryForObject("SELECT COUNT(*) FROM app_users WHERE LOWER(login)=LOWER(?)", Integer.class, adminLogin) == 0)
        db.update("INSERT INTO app_users(id,login,password_hash,role,display_name,promoter_id) VALUES(?,?,?,?,?,?)", UUID.randomUUID().toString(), adminLogin.trim(), encoder.encode(adminPassword), "ADMIN", "Administrator", null);
      if ("suraj".equalsIgnoreCase(adminLogin.trim()))
        db.update("""
            INSERT INTO super_admins(user_id)
            SELECT id FROM app_users WHERE LOWER(login)='suraj' AND role='ADMIN'
              AND NOT EXISTS (SELECT 1 FROM super_admins)
            ON CONFLICT DO NOTHING
            """);
    }
  }; }
  @Bean TokenService tokenService(@Value("${kiosk.jwt-secret}") String secret,
      @Value("${kiosk.jwt-secret-file}") String secretFile, JdbcTemplate db, BCryptPasswordEncoder enc) throws java.io.IOException {
    return new TokenService(JwtSigningKey.load(secret,java.nio.file.Path.of(secretFile)),db,enc);
  }
  @Bean AuthFilter authFilter(TokenService tokens) { return new AuthFilter(tokens); }
}

record Principal(String id, String login, String role, String name, String promoterId) {}

class TokenService {
  private final String secret; private final JdbcTemplate db; private final BCryptPasswordEncoder encoder;
  TokenService(String secret,JdbcTemplate db,BCryptPasswordEncoder encoder){this.secret=secret;this.db=db;this.encoder=encoder;}
  @Transactional
  Map<String,Object> login(String login,String password) {
    return login(login,password,null);
  }
  @Transactional
  Map<String,Object> login(String login,String password,String role) {
    var accountIds = db.queryForList("SELECT id FROM app_users WHERE LOWER(login)=LOWER(?) FOR UPDATE", String.class, login);
    if (accountIds.isEmpty() || password == null)
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Invalid login or password");
    var rows=db.queryForList("SELECT u.* FROM authenticated_users u LEFT JOIN promoters p ON p.id=u.promoter_id WHERE u.id=? AND (u.role IN ('ADMIN','SUPER_ADMIN','PROMOTER_MANAGER','INVENTORY_MANAGER','FINANCE','ASM','HO','BRAND_MANAGER') OR p.status='Active')",accountIds.get(0));
    if(rows.isEmpty() || !encoder.matches(password,Objects.toString(rows.get(0).get("password_hash")))) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Invalid login or password");
    var row=rows.get(0); Principal p=new Principal(Objects.toString(row.get("id")),Objects.toString(row.get("login")),Objects.toString(row.get("role")),Objects.toString(row.get("display_name")),(String)row.get("promoter_id"));
    if (role != null && !("EMPLOYEE".equals(role) ? AccessRoles.isEmployee(p.role()) : role.equals(p.role())))
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Invalid login or password");
    return tokens(p);
  }
  Map<String,Object> tokens(Principal p) {
    String sessionId=UUID.randomUUID().toString(), refreshToken=UUID.randomUUID().toString();
    Instant refreshExpiry=Instant.now().plus(Duration.ofDays(30));
    db.update("INSERT INTO auth_sessions(id,user_id,refresh_token_hash,expires_at_epoch_ms) VALUES(?,?,?,?)",sessionId,p.id(),hash(refreshToken),refreshExpiry.toEpochMilli());
    return tokenResponse(p,sessionId,refreshToken);
  }
  private Map<String,Object> tokenResponse(Principal p,String sessionId,String refreshToken) {
    Instant expiry=Instant.now().plus(Duration.ofMinutes(15));
    return Map.of("accessToken",jwt(p,sessionId,expiry),"refreshToken",refreshToken,"accessExpiresAt",expiry.toString(),"user",Map.of("id",p.id(),"name",p.name(),"login",p.login(),"role",p.role()));
  }
  private String jwt(Principal p,String sessionId,Instant expiry) {
    try { ObjectMapper mapper=new ObjectMapper(); String head=b64(mapper.writeValueAsBytes(Map.of("alg","HS256","typ","JWT"))); String body=b64(mapper.writeValueAsBytes(Map.of("sub",p.id(),"sid",sessionId,"login",p.login(),"role",p.role(),"name",p.name(),"promoterId",p.promoterId()==null?"":p.promoterId(),"exp",expiry.getEpochSecond(),"password_change_required",false))); String raw=head+"."+body; return raw+"."+Base64.getUrlEncoder().withoutPadding().encodeToString(hmac(raw)); }catch(Exception e){throw new IllegalStateException(e);}
  }
  synchronized Principal verify(String token) { return verify(token,false); }
  synchronized Principal verifyLocationToken(String token) { return verify(token,true); }
  private Principal verify(String token,boolean locationOnly) {
    try { String[] p=token.split("\\."); if(p.length!=3)return null; String raw=p[0]+"."+p[1]; byte[] signature=Base64.getUrlDecoder().decode(p[2]); if(!MessageDigest.isEqual(signature,hmac(raw)))return null;
      Map<?,?> claims=new ObjectMapper().readValue(Base64.getUrlDecoder().decode(p[1]),Map.class); if(((Number)claims.get("exp")).longValue()<=Instant.now().getEpochSecond())return null;
      if (claims.get("scope")!=null && (!locationOnly || !"LOCATION_UPLOAD".equals(claims.get("scope")) || !"PROMOTER".equals(claims.get("role")))) return null;
      if (claims.get("nbf") instanceof Number n && Instant.now().getEpochSecond()<n.longValue()) return null;
      String userId=Objects.toString(claims.get("sub"),""), sessionId=Objects.toString(claims.get("sid"),"");
      if(sessionId.isBlank()||db.queryForList("SELECT id FROM auth_sessions WHERE id=? AND user_id=? AND revoked_at_epoch_ms IS NULL AND expires_at_epoch_ms>?",sessionId,userId,System.currentTimeMillis()).isEmpty())return null;
      var users=db.queryForList("SELECT u.id,u.login,u.role,u.display_name,u.promoter_id FROM authenticated_users u LEFT JOIN promoters p ON p.id=u.promoter_id WHERE u.id=? AND u.role=? AND (u.role<>'PROMOTER' OR p.status='Active')",userId,Objects.toString(claims.get("role"),""));
      if(users.isEmpty())return null; var user=users.get(0);
      return new Principal(Objects.toString(user.get("id")),Objects.toString(user.get("login")),Objects.toString(user.get("role")),Objects.toString(user.get("display_name")),(String)user.get("promoter_id"));
    }catch(Exception e){return null;}
  }
  synchronized String locationUploadToken(String access,Instant from,Instant until) {
    Principal p=verify(access);
    if(p==null || !"PROMOTER".equals(p.role())) throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Promoter session required.");
    try {
      Map<String,Object> claims=new ObjectMapper().readValue(Base64.getUrlDecoder().decode(access.split("\\.")[1]),Map.class);
      claims.put("scope","LOCATION_UPLOAD");claims.put("nbf",from.getEpochSecond());claims.put("exp",until.getEpochSecond());
      String head=b64(new ObjectMapper().writeValueAsBytes(Map.of("alg","HS256","typ","JWT")));
      String raw=head+"."+b64(new ObjectMapper().writeValueAsBytes(claims));
      return raw+"."+Base64.getUrlEncoder().withoutPadding().encodeToString(hmac(raw));
    } catch(Exception error) { throw new IllegalStateException("Could not authorize background location upload.",error); }
  }

  private byte[] hmac(String s)throws Exception{Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));return mac.doFinal(s.getBytes(StandardCharsets.UTF_8));}
  private String b64(byte[] b){return Base64.getUrlEncoder().withoutPadding().encodeToString(b);}
  synchronized Map<String,Object> refresh(String value){
    if(value==null||value.isBlank())throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Refresh token expired");
    String next=UUID.randomUUID().toString();long now=System.currentTimeMillis(),expiry=Instant.now().plus(Duration.ofDays(30)).toEpochMilli();
    var rows=db.queryForList("SELECT s.id,u.id AS user_id,u.login,u.role,u.display_name,u.promoter_id FROM auth_sessions s JOIN authenticated_users u ON u.id=s.user_id LEFT JOIN promoters p ON p.id=u.promoter_id WHERE s.refresh_token_hash=? AND s.revoked_at_epoch_ms IS NULL AND s.expires_at_epoch_ms>? AND (u.role<>'PROMOTER' OR p.status='Active')",hash(value),now);
    if(rows.isEmpty())throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Refresh token expired");var row=rows.get(0);
    if(db.update("UPDATE auth_sessions SET refresh_token_hash=?,expires_at_epoch_ms=? WHERE id=? AND refresh_token_hash=? AND revoked_at_epoch_ms IS NULL",hash(next),expiry,row.get("id"),hash(value))!=1)throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Refresh token expired");
    Principal principal=new Principal(Objects.toString(row.get("user_id")),Objects.toString(row.get("login")),Objects.toString(row.get("role")),Objects.toString(row.get("display_name")),(String)row.get("promoter_id"));
    return tokenResponse(principal,Objects.toString(row.get("id")),next);
  }
  synchronized void logout(String value){if(value!=null&&!value.isBlank())db.update("UPDATE auth_sessions SET revoked_at_epoch_ms=? WHERE refresh_token_hash=? AND revoked_at_epoch_ms IS NULL",System.currentTimeMillis(),hash(value));}
  Principal backupDownloadUser(String refreshToken) {
    if (refreshToken == null || refreshToken.isBlank())
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Administrator sign-in required.");
    var users = db.query("""
        SELECT u.id,u.login,u.role,u.display_name FROM auth_sessions s
        JOIN authenticated_users u ON u.id=s.user_id
        WHERE s.refresh_token_hash=? AND s.revoked_at_epoch_ms IS NULL AND s.expires_at_epoch_ms>?
        """, (row, index) -> new Principal(row.getString("id"), row.getString("login"),
        row.getString("role"), row.getString("display_name"), null), hash(refreshToken), System.currentTimeMillis());
    return users.stream().findFirst().orElseThrow(() ->
        new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Administrator sign-in required."));
  }
  synchronized void changePassword(Principal p,String current,String next){String currentHash=db.queryForObject("SELECT password_hash FROM app_users WHERE id=? FOR UPDATE",String.class,p.id());if(!encoder.matches(current,currentHash))throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Current password is incorrect");if(next==null||next.length()<8)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"New password must contain at least 8 characters");db.update("UPDATE app_users SET password_hash=? WHERE id=?",encoder.encode(next),p.id());revokeSessions(p.id());}

  void revokeSessions(String userId) {
    db.update("UPDATE auth_sessions SET revoked_at_epoch_ms=? WHERE user_id=? AND revoked_at_epoch_ms IS NULL",
        System.currentTimeMillis(),userId);
  }
  private String hash(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(Exception error){throw new IllegalStateException(error);}}
}

class AuthFilter extends OncePerRequestFilter {
  private final TokenService tokens; AuthFilter(TokenService t){tokens=t;}
  @Override protected boolean shouldNotFilter(HttpServletRequest request) {
    String path = request.getRequestURI();
    boolean get = "GET".equals(request.getMethod());
    return !path.startsWith("/api/v1/") || path.matches("/api/v1/auth/(admin/)?(login|refresh|logout)")
        || "OPTIONS".equals(request.getMethod())
        || (get && (path.matches("/api/v1/auth/admin/backup-download/[a-f0-9-]{36}")
            || FinanceController.DOWNLOAD_PATH.equals(path) || UploadedBackupController.DOWNLOAD_PATH.equals(path) || UploadedBackupController.SAFETY_DOWNLOAD_PATH.equals(path)))
        || ((get || "POST".equals(request.getMethod())) && UploadedBackupController.PATH.equals(path))
        || ("POST".equals(request.getMethod()) && UploadedBackupController.RESTORE_PATH.equals(path));
  }
  @Override protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain)throws ServletException,java.io.IOException {
    boolean locationPost = req.getMethod().equals("POST") && Set.of(
        "/api/v1/promoter/location-events/batch","/api/v1/promoter/location-status").contains(req.getRequestURI());
    String auth=req.getHeader("Authorization");
    Principal p=auth!=null&&auth.startsWith("Bearer ") ?
        (locationPost ? tokens.verifyLocationToken(auth.substring(7)) : tokens.verify(auth.substring(7))) : null;
    if(p==null){res.setStatus(401);res.setContentType("application/json");res.getWriter().write("{\"error\":\"Authentication required\"}");return;}
    String path = req.getRequestURI();
    if (AccessRoles.isFieldRole(p.role()) && !path.startsWith("/api/v1/admin/trackers/")
        && !"/api/v1/auth/change-password".equals(path)) {
      res.sendError(403,"Tracker access only");
      return;
    }
    if (AccessRoles.FINANCE.equals(p.role()) && !path.startsWith("/api/v1/admin/finance/")
        && !"/api/v1/auth/change-password".equals(path)) {
      res.setStatus(403);
      res.setContentType("application/json");
      res.getWriter().write("{\"error\":\"This account only has finance access\"}");
      return;
    }
    req.setAttribute("principal",p);chain.doFilter(req,res);
  }
}

@RestController @RequestMapping("/api/v1")
class ApiController {
  private final JdbcTemplate db; private final TokenService tokens; private final BCryptPasswordEncoder encoder;
  private final LocationEvidenceService locationEvidence;
  private final ProductPricingService productPricing;
  private final PromoterCoordinateRequests coordinateRequests;
  private final AuditEvents audit;
  ApiController(JdbcTemplate db,TokenService tokens,BCryptPasswordEncoder encoder,LocationEvidenceService locationEvidence,AuditEvents audit){this.db=db;this.tokens=tokens;this.encoder=encoder;this.locationEvidence=locationEvidence;this.productPricing=new ProductPricingService(db);this.coordinateRequests=new PromoterCoordinateRequests(db,audit);this.audit=audit;}
  private Principal user(HttpServletRequest r){return (Principal)r.getAttribute("principal");}
  private Principal requireStaff(HttpServletRequest request, java.util.function.Predicate<String> allowed) {
    Principal principal = user(request);
    if (principal == null || !allowed.test(principal.role()))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Insufficient role");
    return principal;
  }
  private Principal require(HttpServletRequest r,String role){Principal p=user(r);if(p==null||!("ADMIN".equals(role)?AccessRoles.isAdmin(p.role()):p.role().equals(role)))throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Insufficient role");return p;}
  private Map<String,Object> one(String sql,Object... args){var rows=db.queryForList(sql,args);if(rows.isEmpty())throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Record not found");return rows.get(0);}
  private List<Map<String,Object>> all(String sql,Object... args){return db.queryForList(sql,args);}
  private String id(){return UUID.randomUUID().toString();}

  @PostMapping("/auth/login") Map<String,Object> login(@RequestBody Map<String,String> body){return tokens.login(body.getOrDefault("login",body.get("username")),body.get("password"),body.get("role"));}
  @PostMapping("/auth/refresh") Map<String,Object> refresh(@RequestBody Map<String,String> b){return tokens.refresh(b.get("refreshToken"));}
  @PostMapping("/auth/logout") Map<String,Object> logout(@RequestBody(required=false) Map<String,String> b){if(b!=null)tokens.logout(b.get("refreshToken"));return Map.of("ok",true);}
  @Transactional @PostMapping("/auth/change-password") Map<String,Object> change(HttpServletRequest r,@RequestBody Map<String,String>b){
    Principal p=user(r);
    tokens.changePassword(p,b.get("currentPassword"),b.get("newPassword"));
    if (AccessRoles.canUseAdminSession(p.role())) audit.record(p,CHANGE_PASSWORD,ADMIN,p.id(),p.name(),Map.of());
    return tokens.login(p.login(),b.get("newPassword"));
  }

  @GetMapping("/products") List<Map<String,Object>> products(HttpServletRequest request) {
    Principal p=require(request,"PROMOTER");
    String location=Objects.toString(one("SELECT location_id FROM promoters WHERE id=?",p.promoterId()).get("location_id"),"");
    if(location.isBlank()) throw new ResponseStatusException(HttpStatus.CONFLICT,"Assign a kiosk before loading its inventory.");
    return productPricing.mobileCatalog(location,null);
  }
  @GetMapping("/promoter/profile") Map<String,Object> profile(HttpServletRequest r) {
    Principal p=require(r,"PROMOTER");
    Map<String,Object> m=one("""
        SELECT id,employee_code AS "employeeCode",name AS "fullName",mobile,email,location_id AS "locationId",
               location AS "locationName",(SELECT city FROM locations WHERE id=p.location_id) AS "locationCity",latitude,longitude,geofence_radius_meters AS "geofenceRadiusMeters",
               target_hours*60 AS "expectedMinutes",CAST(shift_starts_at AS TEXT) AS "shiftStartsAt",
               CAST(shift_ends_at AS TEXT) AS "shiftEndsAt",shift_timezone AS "shiftTimezone",
               presence_interval_minutes AS "presenceIntervalMinutes",status,
               (SELECT image_url FROM promoter_photos f WHERE f.promoter_id=p.id AND f.kind='PROFILE' AND f.deleted_at IS NULL
                 ORDER BY f.uploaded_at DESC,f.id DESC LIMIT 1) AS "profilePhotoUrl"
        FROM promoter_details p WHERE id=?
        """,p.promoterId());
    m.put("coordinateRequestStatus",coordinateRequests.latestStatus(p.promoterId(),m.get("locationId")));
    m.put("shiftId","assigned");m.put("shiftName","Assigned shift");m.put("graceMinutes",10);
    Instant now=Instant.now();
    LocationEvidenceService.applyTrackingAuthorization(m,now);
    if(!Objects.toString(m.get("trackingWindowEnd"),"").isBlank()) {
      Instant from=Instant.parse(m.get("trackingWindowStart").toString());
      LocalDate date=LocalDate.ofInstant(from,LocationEvidenceService.zone(m.get("shiftTimezone")));
      var recorded=all("SELECT presence_interval_minutes FROM attendance_days WHERE promoter_id=? AND work_date=?",
          p.promoterId(),java.sql.Date.valueOf(date));
      if(!recorded.isEmpty()) m.put("presenceIntervalMinutes",recorded.get(0).get("presence_interval_minutes"));
    }
    Instant uploadWindow=now.truncatedTo(java.time.temporal.ChronoUnit.HOURS);
    m.put("locationUploadToken",tokens.locationUploadToken(r.getHeader("Authorization").substring(7),
        uploadWindow,uploadWindow.plus(Duration.ofHours(25))));
    return m;
  }

  @Transactional @PostMapping("/promoter/kiosk-coordinate-requests")
  Map<String,String> requestKioskCoordinates(HttpServletRequest request,@RequestBody PromoterCoordinateRequests.Submission submission) {
    return coordinateRequests.submit(require(request,"PROMOTER"),submission);
  }

  record ProfileEdit(String fullName,String mobile,String email) {}

  @Transactional @PatchMapping("/promoter/profile")
  Map<String,Object> editOwnProfile(HttpServletRequest request,@RequestBody ProfileEdit edit) {
    var actor=require(request,"PROMOTER");
    String name=Objects.toString(edit.fullName(),"").trim();
    String mobile=Objects.toString(edit.mobile(),"").trim();
    String email=Objects.toString(edit.email(),"").trim();
    if(name.isBlank() || name.length()>160) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Enter a full name of up to 160 characters.");
    if(mobile.length()>40) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Enter a mobile number of up to 40 characters.");
    if(email.length()>160 || (!email.isEmpty() && !email.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+")))
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Enter a valid email address.");
    String promoterId=actor.promoterId();
    one("SELECT id FROM promoters WHERE id=? FOR UPDATE",promoterId);
    var before=one(PROMOTER_FIELDS+" WHERE id=?",promoterId);
    db.update("UPDATE promoters SET name=?,mobile=?,email=? WHERE id=?",name,mobile.isEmpty()?null:mobile,email.isEmpty()?null:email,promoterId);
    db.update("UPDATE app_users SET display_name=? WHERE promoter_id=? AND role='PROMOTER'",name,promoterId);
    auditPromoter(actor,UPDATE,before,one(PROMOTER_FIELDS+" WHERE id=?",promoterId));
    return profile(request);
  }
  @GetMapping("/promoter/dashboard") Map<String,Object> dashboard(HttpServletRequest r){Principal p=require(r,"PROMOTER");var result=one("SELECT COALESCE(SUM(s.total_amount),0) AS revenue, COALESCE(SUM((SELECT COALESCE(SUM(quantity),0) FROM sale_items i WHERE i.sale_id=s.id)),0) AS units FROM sales s JOIN promoters p ON p.id=s.promoter_id WHERE s.promoter_id=? AND s.status='CONFIRMED' AND s.deleted_at IS NULL AND CAST((s.created_at AT TIME ZONE 'UTC' AT TIME ZONE p.shift_timezone) AS DATE)=CAST((CURRENT_TIMESTAMP AT TIME ZONE p.shift_timezone) AS DATE)",p.promoterId());return Map.of("todayRevenue",result.get("revenue"),"unitsSold",result.get("units"));}
  @Transactional(readOnly=true, isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
  @GetMapping("/promoter/sales") List<Map<String,Object>> promoterSales(HttpServletRequest r){return saleRecords(require(r,"PROMOTER").promoterId());}
  private List<Map<String,Object>> saleRecords(String promoterId) {
    String query = """
        SELECT s.id,s.transaction_id AS "transactionId",s.created_at AS "createdAt",s.total_amount AS "totalAmount",
               s.status,s.location_id AS "locationId",s.promoter_id AS "promoterId",s.edit_version AS "editVersion",
               p.name AS promoter,p.location,l.name AS "saleLocation"
        FROM sales s JOIN promoter_details p ON p.id=s.promoter_id
        LEFT JOIN locations l ON l.id=s.location_id
        WHERE s.deleted_at IS NULL
        """;
    var sales = promoterId == null ? all(query+" ORDER BY s.created_at DESC")
        : all(query+" AND s.promoter_id=? ORDER BY s.created_at DESC",promoterId);
    var history = new PackSalesService(db).visibleItems(promoterId);
    for (var sale : sales) {
      var timestamp = (java.sql.Timestamp)sale.get("createdAt");
      String utc = timestamp.toLocalDateTime().toInstant(ZoneOffset.UTC).toString();
      if (promoterId != null) {
        sale.remove("promoterId");
        sale.remove("promoter");
        sale.remove("location");
        sale.remove("saleLocation");
        sale.remove("editVersion");
      }
      sale.put("createdAt",utc);
      sale.put("date",utc.substring(0,10));
      sale.put("time",utc.substring(11,19));
      sale.put("items",history.getOrDefault(sale.get("id"),List.of()));
    }
    return sales;
  }
  @Transactional @PostMapping("/sales") Map<String,Object> createSale(HttpServletRequest r,@RequestHeader(value="Idempotency-Key",required=false) String key,@RequestBody Map<String,Object> body) {
    try { return new PackSalesService(db).create(require(r,"PROMOTER").promoterId(),key,body); }
    catch (IllegalArgumentException error) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST,error.getMessage()); }
  }
  @GetMapping("/promoter/attendance/today") Map<String,Object> today(HttpServletRequest r){Principal p=require(r,"PROMOTER");return locationEvidence.today(p.promoterId());}
  @GetMapping("/promoter/attendance/history") List<Map<String,Object>> attendanceHistory(HttpServletRequest r){Principal p=require(r,"PROMOTER");return locationEvidence.history(p.promoterId());}
  @GetMapping("/promoter/attendance/resets") Map<String,String> attendanceResets(HttpServletRequest r) {
    Principal p=require(r,"PROMOTER");
    var resets=new LinkedHashMap<String,String>();
    db.query("SELECT id,reset_at FROM attendance_days WHERE promoter_id=? AND reset_at IS NOT NULL",row -> {
      resets.put(row.getString("id"),row.getTimestamp("reset_at").toLocalDateTime().toInstant(ZoneOffset.UTC).toString());
    },p.promoterId());
    return resets;
  }
  @GetMapping("/promoter/targets") List<Map<String,Object>> targets(HttpServletRequest r) {
    return db.queryForList("""
      SELECT incentive_type AS "targetType",'PROMOTER' AS "scopeType",
        CASE WHEN incentive_type='DAILY_TARGET' THEN 'DAILY' ELSE 'MONTHLY' END AS "periodType",
        period_start AS "periodStart",period_end AS "periodEnd",target_quantity AS "targetValue",
        actual_quantity AS "actualValue",actual_quantity*100.0/target_quantity AS "achievementPercent"
      FROM operations.incentive_progress WHERE promoter_id=? AND NOT completed AND target_quantity IS NOT NULL
      """,require(r,"PROMOTER").promoterId());
  }
  @Transactional
  @PostMapping("/promoter/location-events/batch") List<Map<String,Object>> events(HttpServletRequest r,@RequestBody Map<String,List<Map<String,Object>>> body){Principal p=require(r,"PROMOTER");List<Map<String,Object>> events=body.getOrDefault("events",List.of());if(events.size()>100)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"A location batch may contain at most 100 samples.");return locationEvidence.batch(p.promoterId(),events);}

  @PostMapping("/promoter/location-events/punch-times") Map<String,Integer> savePunchTimes(
      HttpServletRequest request,@RequestBody Map<String,List<Map<String,Object>>> body) {
    var promoter=require(request,"PROMOTER");
    var events=body.getOrDefault("events",List.of());
    if(events.size()>100) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"A batch may contain at most 100 punch times.");
    int updated=0;
    for(var event:events) if(locationEvidence.savePunchTime(promoter.promoterId(),event)) updated++;
    return Map.of("updated",updated);
  }
  @PostMapping("/promoter/location-status")
  Map<String,Object> locationStatus(HttpServletRequest r,@RequestBody Map<String,String>b){
    var promoter=require(r,"PROMOTER");
    return Map.of("saved",locationEvidence.reportIssue(promoter.promoterId(),b.get("presenceId"),b.get("status")));
  }

  @Transactional @PostMapping({"/promoter/punches","/promoter/punch-outs"}) List<String> savePunches(
      HttpServletRequest request,@RequestBody Map<String,List<Map<String,String>>> body) {
    var promoter=require(request,"PROMOTER");
    var punches=body.getOrDefault("punches",List.of());
    if (punches.size()>100) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"A batch may contain at most 100 punches.");
    var service=new PromoterPunches(db);
    var saved=new ArrayList<String>();
    for (var punch:punches) if (service.save(promoter.promoterId(),punch)) saved.add(punch.get("presenceId"));
    return saved;
  }

  private Map<String,Object> adminProduct(String id) { return adminProducts(id).get(0); }

  private List<Map<String,Object>> adminProducts(String productId) {
    String query = """
        SELECT p.id,p.sku,p.name,p.image_url AS "imageUrl",c.name AS category,p.category_id AS "categoryId",
               p.product_role AS "role",p.total_quantity AS "totalQuantity",p.minimum_stock AS "minimumStock",
               p.back_office_minimum_stock AS "backOfficeMinimumStock",p.total_minimum_stock AS "totalMinimumStock",
               p.units_per_carton AS "unitsPerBox",p.available_at_all_locations,
               p.price,p.status,p.product_type AS "productType"
        FROM products p LEFT JOIN product_categories c ON c.id=p.category_id
        """;
    var products = productId == null ? all(query+ProductPricingService.CATALOG_ORDER) : all(query+" WHERE p.id=?",productId);
    var locations = all("SELECT id,name FROM locations ORDER BY name");
    var availableLocations = new HashMap<String,List<String>>();
    String assignmentQuery = "SELECT product_id,location_id FROM product_available_locations";
    for (var row : productId == null ? all(assignmentQuery + " ORDER BY location_id")
        : all(assignmentQuery + " WHERE product_id=? ORDER BY location_id",productId)) {
      availableLocations.computeIfAbsent((String)row.get("product_id"), key -> new ArrayList<>())
          .add((String)row.get("location_id"));
    }
    var balances = new HashMap<String,Map<String,Integer>>();
    String stockQuery = "SELECT product_id,location_id,stock FROM product_location_stock";
    for (var row : productId == null ? all(stockQuery) : all(stockQuery+" WHERE product_id=?",productId)) {
      balances.computeIfAbsent(row.get("product_id").toString(), k -> new HashMap<>())
          .put(row.get("location_id").toString(), ((Number)row.get("stock")).intValue());
    }
    var minimums = new HashMap<Object,Map<Object,Map<String,Integer>>>();
    String minimumQuery = "SELECT product_id,location_id,area,minimum_stock FROM product_location_stock_minimums";
    for (var row : productId == null ? all(minimumQuery) : all(minimumQuery+" WHERE product_id=?",productId)) {
      minimums.computeIfAbsent(row.get("product_id"), key -> new HashMap<>())
          .computeIfAbsent(row.get("location_id"), key -> new HashMap<>())
          .put("KIOSK".equals(row.get("area")) ? "minimumStock" : "backOfficeMinimumStock",
              ((Number) row.get("minimum_stock")).intValue());
    }
    for (var product : products) {
      var stock = balances.getOrDefault(product.get("id"), Map.of());
      var locationIds = Boolean.TRUE.equals(product.remove("available_at_all_locations")) ? null
          : availableLocations.getOrDefault(product.get("id"), List.of());
      product.put("locationIds", locationIds);
      var rows = new ArrayList<Map<String,Object>>();
      var summary = new StringJoiner(" / ");
      for (var location : locations) {
        String id = location.get("id").toString();
        if (locationIds != null && !locationIds.contains(id)) continue;
        int quantity = stock.getOrDefault(id,0);
        var overrides = minimums.getOrDefault(product.get("id"), Map.of()).getOrDefault(id, Map.of());
        rows.add(Map.of("locationId",id,"locationName",location.get("name"),"stock",quantity,
            "recorded",stock.containsKey(id),"minimumOverrides",overrides));
        summary.add(location.get("name") + ": " + (stock.containsKey(id) ? quantity : "Not entered"));
      }
      product.put("stock", stock.values().stream().mapToLong(Integer::longValue).sum());
      product.put("locationStocks", rows);
      product.put("stockByLocation", summary.toString());
    }
    productPricing.attachOptions(products);
    return products;
  }

  @Transactional(readOnly=true, isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
  @GetMapping("/admin/inventory-management/snapshot")
  Map<String,Object> inventorySnapshot(HttpServletRequest request) {
    require(request,"SUPER_ADMIN");
    return inventoryBalances();
  }

  @Transactional(readOnly=true, isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
  @GetMapping("/admin/inventory-dashboard/snapshot")
  Map<String,Object> inventoryDashboardSnapshot(HttpServletRequest request) {
    requireStaff(request, AccessRoles::isInventoryManager);
    return inventoryBalances();
  }

  private Map<String,Object> inventoryBalances() {
    return Map.of("products", adminProducts(null), "locations", all("SELECT id,name FROM locations ORDER BY name"),
        "office", BackOfficeInventoryController.readInventory(db));
  }

  @GetMapping("/admin/products")
  List<Map<String,Object>> productsForAdmin(HttpServletRequest request) {
    requireStaff(request, AccessRoles::isStaff);
    return adminProducts(null);
  }

  @GetMapping("/admin/locations")
  List<Map<String,Object>> locations(HttpServletRequest request) {
    requireStaff(request, AccessRoles::isStaff);
    return all("SELECT id,name,city,zone FROM locations ORDER BY name");
  }

  private static final String PROMOTER_FIELDS = """
      SELECT id,employee_code AS "employeeCode",name,mobile,email,location,location_id AS "locationId",
             latitude,longitude,geofence_radius_meters AS "geofenceRadiusMeters",target_hours AS "targetHours",
             CAST(shift_starts_at AS TEXT) AS "shiftStartsAt",CAST(shift_ends_at AS TEXT) AS "shiftEndsAt",
             shift_timezone AS "shiftTimezone",presence_interval_minutes AS "presenceIntervalMinutes",
             week_off AS "weekOff",status FROM promoter_details
      """;

  @GetMapping("/admin/promoters")
  List<Map<String,Object>> promoters(HttpServletRequest request) {
    requireStaff(request, AccessRoles::isPromoterManager);
    var promoters = all(PROMOTER_FIELDS + " ORDER BY name");
    var pending = coordinateRequests.pendingByPromoter();
    for (var promoter : promoters) {
      var coordinateRequest = pending.get(promoter.get("id"));
      if (coordinateRequest != null) promoter.put("coordinateRequest",coordinateRequest);
    }
    return promoters;
  }

  @Transactional(readOnly=true, isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
  @GetMapping("/admin/sales")
  List<Map<String,Object>> sales(HttpServletRequest request) {
    require(request,"ADMIN");
    var sales = saleRecords(null);
    for (var sale : sales) {
      var items = (List<Map<String,Object>>) sale.get("items");
      sale.put("orderNumber", sale.get("transactionId"));
      sale.put("product", items.stream().map(i -> i.get("productName").toString()).collect(java.util.stream.Collectors.joining(", ")));
      sale.put("quantity", items.stream().mapToLong(i -> ((Number)i.get("quantity")).longValue()).sum());
      sale.put("amount", sale.get("totalAmount"));
    }
    return sales;
  }

  @Transactional @DeleteMapping("/admin/sales/{id}")
  void deleteSale(HttpServletRequest request,@PathVariable String id) {
    Principal actor = require(request,"ADMIN");
    var sale = one("""
        SELECT transaction_id AS "transactionId",status,location_id AS "locationId",
          total_amount AS "totalAmount",deleted_at AS "deletedAt"
        FROM sales WHERE id=? FOR UPDATE
        """,id);
    if (sale.get("deletedAt") != null)
      throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Sale was already deleted.");
    String location = Objects.toString(sale.get("locationId"),"");
    var restored = new LinkedHashMap<String,Integer>();
    if ("CONFIRMED".equals(sale.get("status"))) {
      if (location.isBlank())
        throw new ResponseStatusException(HttpStatus.CONFLICT,"This older sale has no recorded store, so its stock cannot be restored safely. Reconcile the store stock before deleting it.");
      var items = new PackSalesService(db).historyItems(id);
      if (items.isEmpty())
        throw new ResponseStatusException(HttpStatus.CONFLICT,"This sale has no item details, so its stock cannot be restored safely.");
      for (var entry : PackContents.stockQuantities(items).entrySet()) {
        if (!all("SELECT id FROM products WHERE id=?",entry.getKey()).isEmpty()) {
          db.update("""
              INSERT INTO product_location_stock(product_id,location_id,stock) VALUES(?,?,?)
              ON CONFLICT(product_id,location_id) DO UPDATE SET stock=product_location_stock.stock+EXCLUDED.stock
              """,entry.getKey(),location,entry.getValue());
          InventoryMovements.record(db, entry.getKey(), location, InventoryMovements.Kind.SALE_REVERSAL, entry.getValue());
          restored.put(entry.getKey(),entry.getValue());
        }
      }
    }
    if (db.update("UPDATE sales SET deleted_at=?,deleted_by=? WHERE id=? AND deleted_at IS NULL",
        LocalDateTime.now(ZoneOffset.UTC),actor.login(),id) != 1)
      throw new ResponseStatusException(HttpStatus.CONFLICT,"Sale changed while it was being deleted. Refresh and try again.");
    sale.remove("deletedAt");
    audit.change(actor,DELETE,SALES,id,sale.get("transactionId").toString(),sale,Map.of(),
        restored.isEmpty() ? Map.of() : Map.of("restoredStock",restored));
  }

  @Transactional @PatchMapping("/admin/sales/{id}")
  void editSale(HttpServletRequest request,@PathVariable String id,@RequestBody SaleEdits.Draft draft) {
    Principal actor=require(request,"SUPER_ADMIN");
    try { new SaleEdits(db,audit).save(actor,id,draft); }
    catch (IllegalArgumentException error) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST,error.getMessage()); }
  }

  @GetMapping("/admin/attendance")
  List<Map<String,Object>> adminPresence(HttpServletRequest request,
      @RequestParam(required=false) @org.springframework.format.annotation.DateTimeFormat(iso=org.springframework.format.annotation.DateTimeFormat.ISO.DATE) LocalDate from,
      @RequestParam(required=false) @org.springframework.format.annotation.DateTimeFormat(iso=org.springframework.format.annotation.DateTimeFormat.ISO.DATE) LocalDate to,
      @RequestParam(required=false) String promoterId) {
    requireStaff(request, AccessRoles::isPromoterManager);
    LocalDate until=to==null ? LocalDate.now(ZoneId.of("Asia/Kolkata")) : to;
    return new AttendanceDayService(db).days(from==null ? until.minusDays(6) : from,until,promoterId);
  }

  @Transactional(readOnly=true, isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
  @GetMapping("/admin/kiosk-stock-history")
  Map<String,Object> kioskStockHistory(HttpServletRequest request, @RequestParam String productId,
      @RequestParam String locationId,
      @RequestParam @org.springframework.format.annotation.DateTimeFormat(iso=org.springframework.format.annotation.DateTimeFormat.ISO.DATE) LocalDate from,
      @RequestParam @org.springframework.format.annotation.DateTimeFormat(iso=org.springframework.format.annotation.DateTimeFormat.ISO.DATE) LocalDate to) {
    requireStaff(request, AccessRoles::isInventoryManager);
    if (to.isBefore(from) || java.time.temporal.ChronoUnit.DAYS.between(from,to) >= 366)
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Select a date range of up to 366 days.");
    var zone = ZoneId.of("Asia/Kolkata");
    var start = from.atStartOfDay(zone).toOffsetDateTime();
    var end = to.plusDays(1).atStartOfDay(zone).toOffsetDateTime();
    var opening = db.queryForList("""
        SELECT balance FROM kiosk_stock_history
        WHERE product_id=? AND location_id=? AND observed_at<?
        ORDER BY observed_at DESC,id DESC LIMIT 1
        """, Integer.class,productId,locationId,start);
    var days = all("""
        SELECT day::text AS date, MIN(balance) AS low, MAX(balance) AS high,
               (ARRAY_AGG(balance ORDER BY observed_at,id))[1] AS first,
               (ARRAY_AGG(balance ORDER BY observed_at DESC,id DESC))[1] AS close
        FROM (
          SELECT CAST(observed_at AT TIME ZONE 'Asia/Kolkata' AS DATE) AS day, observed_at,id,balance
          FROM kiosk_stock_history
          WHERE product_id=? AND location_id=? AND observed_at>=? AND observed_at<?
        ) observations
        GROUP BY day ORDER BY day
        """,productId,locationId,start,end);
    var result = new LinkedHashMap<String,Object>();
    result.put("opening",opening.isEmpty() ? null : opening.get(0));
    result.put("days",days);
    return result;
  }

  @Transactional(readOnly=true, isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
  @GetMapping("/admin/attendance/{promoterId}/{day}")
  Map<String,Object> attendanceDetails(HttpServletRequest request,@PathVariable String promoterId,
      @PathVariable @org.springframework.format.annotation.DateTimeFormat(iso=org.springframework.format.annotation.DateTimeFormat.ISO.DATE) LocalDate day) {
    requireStaff(request, AccessRoles::isPromoterManager);
    return new AttendanceDayService(db).detail(promoterId,day);
  }

  @Transactional
  @DeleteMapping("/admin/attendance/{promoterId}/{day}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  void deleteAttendance(HttpServletRequest request,@PathVariable String promoterId,
      @PathVariable @org.springframework.format.annotation.DateTimeFormat(iso=org.springframework.format.annotation.DateTimeFormat.ISO.DATE) LocalDate day) {
    Principal actor=requireStaff(request, AccessRoles::isPromoterManager);
    var deleted=new AttendanceDayService(db).deleteEvidence(promoterId,day);
    if(deleted.gpsFixes()+deleted.punches()>0) {
      String name=db.queryForObject("SELECT name FROM promoters WHERE id=?",String.class,promoterId);
      audit.record(actor,DELETE,ATTENDANCE,promoterId+"/"+day,name+" Â· "+day,
          Map.of("gpsFixes",deleted.gpsFixes(),"reportedPunches",deleted.punches()));
    }
  }

  @Transactional @PostMapping("/admin/products")
  Map<String,Object> addProduct(HttpServletRequest request,@RequestBody Map<String,Object> body) {
    Principal actor = requireStaff(request, AccessRoles::isInventoryManager);
    String id = id();
    productPricing.save(id,body,true);
    var product = adminProduct(id);
    audit.change(actor,CREATE,PRODUCT,id,product.get("name").toString(),Map.of(),productFields(product),Map.of());
    return product;
  }

  @Transactional @PatchMapping("/admin/products/{id}")
  Map<String,Object> editProduct(HttpServletRequest request,@PathVariable String id,@RequestBody Map<String,Object> body) {
    Principal actor = requireStaff(request, AccessRoles::isInventoryManager);
    one("SELECT id FROM products WHERE id=? FOR UPDATE",id);
    var before = productFields(adminProduct(id));
    productPricing.save(id,body,false);
    var product = adminProduct(id);
    audit.change(actor,UPDATE,PRODUCT,id,product.get("name").toString(),before,productFields(product),Map.of());
    return product;
  }

  private static Map<String,Object> productFields(Map<String,Object> product) {
    var fields = new LinkedHashMap<String,Object>();
    for (String key : List.of("name","sku","categoryId","role","price","totalQuantity","minimumStock",
        "productType","status","imageUrl","parentIds","unitsPerBox","locationIds")) fields.put(key,product.get(key));
    return fields;
  }
  private static int stockValue(Object raw) {
    try {
      if (!(raw instanceof Number number)) throw new ArithmeticException();
      int value = new BigDecimal(number.toString()).intValueExact();
      if (value < 0) throw new ArithmeticException();
      return value;
    } catch (ArithmeticException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Stock must be a whole number from 0 to 2,147,483,647.");
    }
  }

  @Transactional @PatchMapping("/admin/products/{id}/stock")
  Map<String,Object> editProductStock(HttpServletRequest request,@PathVariable String id,@RequestBody Map<String,Object> body) {
    Principal actor = requireStaff(request, AccessRoles::isInventoryManager);
    one("SELECT id FROM products WHERE id=? FOR UPDATE",id);
    if (!(body.get("stocks") instanceof List<?> requested) || requested.isEmpty())
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Choose a store and stock quantity.");
    var seen = new HashSet<String>();
    var before = new LinkedHashMap<String,Object>();
    var after = new LinkedHashMap<String,Object>();
    for (var value : requested) {
      if (!(value instanceof Map<?,?> row))
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid stock row.");
      String location = Objects.toString(row.get("locationId"),"");
      var kiosk = all("SELECT name FROM locations WHERE id=? FOR KEY SHARE",location);
      if (location.isBlank() || !seen.add(location) || kiosk.isEmpty())
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Choose distinct stores from the master list.");
      ProductPricingService.requireAvailableAt(db,id,location);
      int quantity = stockValue(row.get("stock"));
      if (row.containsKey("expectedStock")) {
        db.update("INSERT INTO product_location_stock(product_id,location_id,stock) VALUES(?,?,0) ON CONFLICT DO NOTHING",id,location);
      }
      var balance = db.queryForList("SELECT stock FROM product_location_stock WHERE product_id=? AND location_id=? FOR UPDATE",
          Integer.class,id,location);
      int previous = balance.isEmpty() ? 0 : balance.get(0);
      if (row.containsKey("expectedStock") && previous != stockValue(row.get("expectedStock")) && previous != quantity)
        throw new ResponseStatusException(HttpStatus.CONFLICT,"Store stock changed. Refresh inventory and try again.");
      String label = "Stock at " + kiosk.get(0).get("name");
      before.put(label,previous);
      after.put(label,quantity);
      db.update("""
          INSERT INTO product_location_stock(product_id,location_id,stock) VALUES(?,?,?)
          ON CONFLICT(product_id,location_id) DO UPDATE SET stock=EXCLUDED.stock
          """,id,location,quantity);
      InventoryMovements.record(db, id, location, InventoryMovements.Kind.ADJUSTMENT, (long) quantity - previous);
    }
    var product = adminProduct(id);
    audit.change(actor,UPDATE,INVENTORY,id,product.get("name").toString(),before,after,Map.of("locationIds",seen));
    return product;
  }

  @Transactional @PostMapping("/admin/products/{id}/physical-count")
  Map<String,Object> recordPhysicalCount(HttpServletRequest request, @PathVariable String id, @RequestBody Map<String,Object> body) {
    Principal actor = requireStaff(request, AccessRoles::isInventoryManager);
    String location = Objects.toString(body.get("locationId"), "");
    int quantity = stockValue(body.get("quantity"));
    int expected = stockValue(body.get("expectedStock"));
    String submissionId;
    try { submissionId = UUID.fromString(Objects.toString(body.get("submissionId"), "")).toString(); }
    catch (IllegalArgumentException invalid) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid count submission ID."); }
    one("SELECT id FROM products WHERE id=? FOR UPDATE", id);
    var previousSubmission = all("SELECT product_id,location_id,expected_count,physical_count,actor_login FROM kiosk_inventory_movements WHERE submission_id=?", submissionId);
    if (!previousSubmission.isEmpty()) {
      var saved = previousSubmission.get(0);
      if (!id.equals(saved.get("product_id")) || !location.equals(saved.get("location_id")) ||
          !actor.login().equals(saved.get("actor_login")) || !Objects.equals(expected,saved.get("expected_count")) ||
          !Objects.equals(quantity,saved.get("physical_count")))
        throw new ResponseStatusException(HttpStatus.CONFLICT,"This count submission ID has already been used.");
      return adminProduct(id);
    }
    var kiosk = one("SELECT name FROM locations WHERE id=? FOR KEY SHARE", location);
    ProductPricingService.requireAvailableAt(db,id,location);
    db.update("INSERT INTO product_location_stock(product_id,location_id,stock) VALUES(?,?,0) ON CONFLICT DO NOTHING",id,location);
    int previous = db.queryForObject("SELECT stock FROM product_location_stock WHERE product_id=? AND location_id=? FOR UPDATE", Integer.class,id,location);
    if (previous != expected)
      throw new ResponseStatusException(HttpStatus.CONFLICT,"Store stock changed. Refresh inventory and recount.");
    if (previous != quantity) db.update("UPDATE product_location_stock SET stock=? WHERE product_id=? AND location_id=?",quantity,id,location);
    InventoryMovements.count(db,id,location,previous,quantity,actor,submissionId);
    var product = adminProduct(id);
    var details = Map.of("location", kiosk.get("name"), "locationId", location, "balance", "KIOSK",
        "expectedCount", previous, "physicalCount", quantity, "source", "Admin physical count");
    if (previous == quantity) audit.record(actor,UPDATE,INVENTORY,id,product.get("name").toString(),details);
    else audit.change(actor,UPDATE,INVENTORY,id,product.get("name").toString(),Map.of("kioskStock",previous),Map.of("kioskStock",quantity),details);
    return product;
  }

  @Transactional @PatchMapping("/admin/products/{id}/minimum-stock")
  Map<String,Object> editProductMinimumStock(HttpServletRequest request,@PathVariable String id,@RequestBody Map<String,Object> body) {
    Principal actor = requireStaff(request, AccessRoles::isInventoryManager);
    var before = one("""
        SELECT minimum_stock AS "minimumStock",back_office_minimum_stock AS "backOfficeMinimumStock",
               total_minimum_stock AS "totalMinimumStock"
        FROM products WHERE id=? FOR UPDATE
        """,id);
    if (body.containsKey("locationId")) {
      String locationId = body.get("locationId") instanceof String location ? location : "";
      if (all("""
          SELECT 1 FROM locations l JOIN products p ON p.id=? WHERE l.id=?
          AND (p.available_at_all_locations OR EXISTS (
            SELECT 1 FROM product_available_locations a WHERE a.product_id=p.id AND a.location_id=l.id
          ))
          """,id,locationId).isEmpty())
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Choose a store where the product is available.");
      var areas = Map.of("minimumStock","KIOSK","backOfficeMinimumStock","BACK_OFFICE");
      if (body.containsKey("totalMinimumStock") || areas.keySet().stream().noneMatch(body::containsKey))
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Provide a store or back-office minimum.");
      var previous = new HashMap<String,Object>();
      var updated = new HashMap<String,Object>();
      for (var entry : areas.entrySet()) {
        String key = entry.getKey();
        if (!body.containsKey(key)) continue;
        String area = entry.getValue();
        var existing = all("""
            SELECT minimum_stock FROM product_location_stock_minimums WHERE product_id=? AND location_id=? AND area=?
            """,id,locationId,area);
        previous.put(key, existing.isEmpty() ? "Default" : existing.get(0).get("minimum_stock"));
        Object value = body.get(key);
        if (value == null) {
          db.update("DELETE FROM product_location_stock_minimums WHERE product_id=? AND location_id=? AND area=?",id,locationId,area);
          updated.put(key,"Default");
        } else {
          int minimum = stockValue(value);
          if (existing.isEmpty())
            db.update("INSERT INTO product_location_stock_minimums(product_id,location_id,area,minimum_stock) VALUES (?,?,?,?)",
                id,locationId,area,minimum);
          else
            db.update("UPDATE product_location_stock_minimums SET minimum_stock=? WHERE product_id=? AND location_id=? AND area=?",
                minimum,id,locationId,area);
          updated.put(key,minimum);
        }
      }
      var product = adminProduct(id);
      audit.change(actor,UPDATE,INVENTORY,id,product.get("name").toString(),previous,updated,Map.of("locationId",locationId));
      return product;
    }
    if (before.keySet().stream().noneMatch(body::containsKey))
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Provide a stock minimum to update.");
    int kiosk = body.containsKey("minimumStock") ? stockValue(body.get("minimumStock")) : (int) before.get("minimumStock");
    int backOffice = body.containsKey("backOfficeMinimumStock")
        ? stockValue(body.get("backOfficeMinimumStock")) : (int) before.get("backOfficeMinimumStock");
    int total = body.containsKey("totalMinimumStock")
        ? stockValue(body.get("totalMinimumStock")) : (int) before.get("totalMinimumStock");
    db.update("UPDATE products SET minimum_stock=?,back_office_minimum_stock=?,total_minimum_stock=? WHERE id=?",kiosk,backOffice,total,id);
    var product = adminProduct(id);
    audit.change(actor,UPDATE,INVENTORY,id,product.get("name").toString(),before,
        Map.of("minimumStock",kiosk,"backOfficeMinimumStock",backOffice,"totalMinimumStock",total),Map.of());
    return product;
  }

  @Transactional @DeleteMapping("/admin/products/{id}")
  void delProduct(HttpServletRequest request,@PathVariable String id) {
    Principal actor = requireStaff(request, AccessRoles::isInventoryManager);
    var row = all("SELECT id FROM products WHERE id=? FOR UPDATE",id);
    if (row.isEmpty()) return;
    var product = adminProduct(id);
    productPricing.assertCanDelete(id);
    if (!all("SELECT id FROM sale_items WHERE product_id=?",id).isEmpty())
      throw new ResponseStatusException(HttpStatus.CONFLICT,"Product has sales history; set it inactive instead");
    if (!all("SELECT 1 FROM back_office_location_stock WHERE product_id=? UNION ALL " +
        "SELECT 1 FROM back_office_stock WHERE product_id=? AND cartons>0 LIMIT 1",id,id).isEmpty())
      throw new ResponseStatusException(HttpStatus.CONFLICT,"The product still has back-office stock. Reconcile its stock before deleting it.");
    var stock = all("SELECT location_id AS \"locationId\", stock FROM product_location_stock WHERE product_id=? AND stock>0 ORDER BY location_id FOR UPDATE",id);
    for (var balance : stock) InventoryMovements.record(db, id, balance.get("locationId").toString(),
        InventoryMovements.Kind.ADJUSTMENT, -((Number) balance.get("stock")).longValue());
    db.update("DELETE FROM products WHERE id=?",id);
    audit.change(actor,DELETE,PRODUCT,id,product.get("name").toString(),productFields(product),Map.of(),
        stock.isEmpty() ? Map.of() : Map.of("removedStock",stock));
  }

  @Transactional @PostMapping("/admin/locations")
  Map<String,Object> addLocation(HttpServletRequest request,@RequestBody Map<String,Object> body) {
    Principal actor = requireStaff(request, AccessRoles::isStaff);
    String name = locationName(body);
    String city = IndiaCityCatalog.require(body.get("city"));
    String zone = BusinessZones.optional(body.get("zone"));
    String id = id();
    try { db.update("INSERT INTO locations(id,name,city,zone) VALUES(?,?,?,?)",id,name,city,zone); }
    catch (DuplicateKeyException error) { throw duplicateLocation(); }
    var saved = one("SELECT name,city,zone FROM locations WHERE id=?",id);
    audit.change(actor,CREATE,LOCATION,id,name,Map.of(),saved,Map.of());
    saved.put("id",id);
    return saved;
  }

  @Transactional @PatchMapping("/admin/locations/{id}")
  Map<String,Object> editLocation(HttpServletRequest request,@PathVariable String id,@RequestBody Map<String,Object> body) {
    Principal actor = require(request,"ADMIN");
    String name = locationName(body);
    String city = IndiaCityCatalog.require(body.get("city"));
    var before = one("SELECT name,city,zone FROM locations WHERE id=? FOR UPDATE",id);
    String zone = body.containsKey("zone") ? BusinessZones.optional(body.get("zone")) : (String)before.get("zone");
    try { db.update("UPDATE locations SET name=?,city=?,zone=? WHERE id=?",name,city,zone,id); }
    catch (DuplicateKeyException error) { throw duplicateLocation(); }
    var saved = one("SELECT name,city,zone FROM locations WHERE id=?",id);
    audit.change(actor,UPDATE,LOCATION,id,name,before,saved,Map.of());
    saved.put("id",id);
    return saved;
  }

  private static String locationName(Map<String,Object> body) {
    String name = Objects.toString(body.get("name"),"").trim();
    if (name.isBlank() || name.length()>160)
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Store name is required and must be 160 characters or fewer.");
    return name;
  }

  private static ResponseStatusException duplicateLocation() {
    return new ResponseStatusException(HttpStatus.CONFLICT,"A store with this name already exists.");
  }
  @Transactional @DeleteMapping("/admin/locations/{id}")
  void deleteLocation(HttpServletRequest request, @PathVariable String id) {
    Principal actor = require(request,"ADMIN");
    var location = one("SELECT name FROM locations WHERE id=? FOR UPDATE",id);
    if (!all("SELECT id FROM sales WHERE location_id=? LIMIT 1",id).isEmpty())
      throw new ResponseStatusException(HttpStatus.CONFLICT,"This store has sales history and cannot be deleted.");
    if (!all("SELECT 1 FROM product_location_stock WHERE location_id=? AND stock>0 LIMIT 1",id).isEmpty()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,"This store still has stock. Reconcile its quantities before deleting it.");
    }
    if (!all("SELECT 1 FROM back_office_location_stock WHERE location_id=? LIMIT 1",id).isEmpty()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,"This store still has back-office stock. Reconcile its quantities before deleting it.");
    }
    var promoters = all("SELECT id,name FROM promoters WHERE location_id=? ORDER BY id",id);
    db.update("DELETE FROM product_location_stock WHERE location_id=?",id);
    db.update("DELETE FROM locations WHERE id=?",id);
    audit.change(actor,DELETE,LOCATION,id,location.get("name").toString(),location,Map.of(),
        promoters.isEmpty() ? Map.of() : Map.of("promotersUnassigned",promoters));
  }

  @Transactional @PostMapping("/admin/promoters")
  Map<String,Object> addPromoter(HttpServletRequest request,@RequestBody Map<String,Object> body) {
    Principal actor = requireStaff(request, AccessRoles::isPromoterManager);
    var promoter = savePromoter(id(),body,true);
    auditPromoter(actor,CREATE,Map.of(),promoter);
    return promoter;
  }

  @Transactional @PatchMapping("/admin/promoters/{id}")
  Map<String,Object> editPromoter(HttpServletRequest request,@PathVariable String id,@RequestBody Map<String,Object> body) {
    Principal actor = requireStaff(request, AccessRoles::isPromoterManager);
    one("SELECT id FROM promoters WHERE id=? FOR UPDATE",id);
    var before = one(PROMOTER_FIELDS + " WHERE id=?",id);
    var fields = new HashMap<>(before);
    fields.putAll(body);
    var promoter = savePromoter(id,fields,false);
    new AttendanceDayRepository(db).updateCurrentSchedule(id,Instant.now(),
        LocationEvidenceService.time(promoter.get("shiftStartsAt")),LocationEvidenceService.time(promoter.get("shiftEndsAt")),
        LocationEvidenceService.zone(promoter.get("shiftTimezone")),
        LocationEvidenceService.presenceInterval(before.get("presenceIntervalMinutes")),
        LocationEvidenceService.presenceInterval(promoter.get("presenceIntervalMinutes")));
    if (!Objects.equals(before.get("locationId"),promoter.get("locationId")) || !"Active".equals(promoter.get("status")) ||
        !Objects.equals(before.get("latitude"),promoter.get("latitude")) || !Objects.equals(before.get("longitude"),promoter.get("longitude"))) {
      coordinateRequests.cancelPending(actor,id);
    }
    auditPromoter(actor,UPDATE,before,promoter);
    return promoter;
  }

  @Transactional @PatchMapping("/admin/promoters/{id}/kiosk-coordinate-requests/{requestId}")
  Map<String,String> reviewKioskCoordinates(HttpServletRequest request,@PathVariable String id,@PathVariable String requestId,
      @RequestBody PromoterCoordinateRequests.Review review) {
    return coordinateRequests.review(requireStaff(request, AccessRoles::isPromoterManager),id,requestId,review);
  }

  @Transactional @PatchMapping("/admin/promoters/{id}/password")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  void setPromoterPassword(HttpServletRequest request, @PathVariable String id, @RequestBody Map<String,Object> body) {
    Principal actor = requireStaff(request, AccessRoles::isPromoterManager);
    String password = validPromoterPassword(body.get("password"));
    var promoter = one("SELECT employee_code,name FROM promoters WHERE id=? FOR UPDATE",id);
    var accounts = db.queryForList("SELECT id FROM app_users WHERE promoter_id=? AND role='PROMOTER'",String.class,id);
    String passwordHash = encoder.encode(password);
    if (accounts.isEmpty()) {
      try {
        db.update("""
            INSERT INTO app_users(id,login,password_hash,role,display_name,promoter_id)
            VALUES(?,?,?,'PROMOTER',?,?)
            """,id(),promoter.get("employee_code"),passwordHash,promoter.get("name"),id);
      } catch (DuplicateKeyException error) {
        throw new ResponseStatusException(HttpStatus.CONFLICT,"Employee ID or login already exists.");
      }
    } else {
      String userId = accounts.get(0);
      db.update("UPDATE app_users SET password_hash=? WHERE id=?",passwordHash,userId);
      tokens.revokeSessions(userId);
    }
    audit.record(actor,CHANGE_PASSWORD,PROMOTER,id,promoter.get("name").toString(),Map.of());
  }

  private void auditPromoter(Principal actor, AuditEvents.Action action, Map<String,Object> before, Map<String,Object> after) {
    var record = after.isEmpty() ? before : after;
    var previous = new LinkedHashMap<>(before);
    var current = new LinkedHashMap<>(after);
    previous.remove("id");
    current.remove("id");
    audit.change(actor,action,PROMOTER,record.get("id").toString(),record.get("name").toString(),previous,current,Map.of());
  }

  private Map<String,Object> savePromoter(String id, Map<String,Object> fields, boolean create) {
    String code = Objects.toString(fields.get("employeeCode"),"").trim();
    String name = Objects.toString(fields.get("name"),"").trim();
    String locationId = Objects.toString(fields.get("locationId"),"");
    String status = Objects.toString(fields.get("status"),"Active");
    if (code.isBlank() || code.length()>80 || name.isBlank() || name.length()>160 ||
        !Set.of("Active","Inactive").contains(status))
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Enter a valid employee ID, name and status.");
    if (locationId.equals("__unassigned__") || all("SELECT id FROM locations WHERE id=?",locationId).isEmpty())
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Select a store from the store list.");
    String password = create ? validPromoterPassword(fields.get("initialPassword")) : null;
    int hours;
    try {
      hours = new BigDecimal(fields.getOrDefault("targetHours",8).toString()).intValueExact();
      if (hours<1 || hours>24) throw new ArithmeticException();
    } catch (RuntimeException error) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Target hours must be a whole number from 1 to 24.");
    }
    int interval;
    try {
      interval = new BigDecimal(Objects.toString(fields.getOrDefault("presenceIntervalMinutes",
          LocationEvidenceService.DEFAULT_PRESENCE_INTERVAL))).intValueExact();
      if (!LocationEvidenceService.PRESENCE_INTERVALS.contains(interval)) throw new ArithmeticException();
    } catch (RuntimeException error) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Choose a GPS recording interval of 1, 5, 10, 15 or 30 minutes.");
    }
    LocalTime shiftStart=validShiftTime(fields,"shiftStartsAt","09:00");
    LocalTime shiftEnd=validShiftTime(fields,"shiftEndsAt","17:00");
    String timezone=validZone(fields.get("shiftTimezone"));
    String weekOff=Objects.toString(fields.get("weekOff"),"").trim();
    if (weekOff.isEmpty()) weekOff=null;
    else if (!Set.of("Sunday","Monday","Tuesday","Wednesday","Thursday","Friday","Saturday").contains(weekOff))
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Choose a weekday for the weekly day off.");
    String sql = create ? """
        INSERT INTO promoters(employee_code,name,mobile,email,location_id,target_hours,status,latitude,longitude,
          geofence_radius_meters,shift_starts_at,shift_ends_at,shift_timezone,presence_interval_minutes,week_off,id)
          VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
        """ : """
        UPDATE promoters SET employee_code=?,name=?,mobile=?,email=?,location_id=?,target_hours=?,status=?,latitude=?,
          longitude=?,geofence_radius_meters=?,shift_starts_at=?,shift_ends_at=?,shift_timezone=?,presence_interval_minutes=?,week_off=? WHERE id=?
        """;
    try {
      db.update(sql,code,name,fields.get("mobile"),fields.get("email"),locationId,hours,status,
          validOptionalCoordinate(fields,"latitude",-90,90),validOptionalCoordinate(fields,"longitude",-180,180),
          validCoordinate(fields,"geofenceRadiusMeters",1,10000),shiftStart,shiftEnd,timezone,interval,weekOff,id);
      if (create) db.update("""
          INSERT INTO app_users(id,login,password_hash,role,display_name,promoter_id)
          VALUES(?,?,?,'PROMOTER',?,?)
          """,id(),code,encoder.encode(password),name,id);
      else db.update("UPDATE app_users SET login=?,display_name=? WHERE promoter_id=?",code,name,id);
    } catch (DuplicateKeyException ex) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,"Employee ID or login already exists.");
    }
    return one(PROMOTER_FIELDS + " WHERE id=?",id);
  }

  private static String validPromoterPassword(Object value) {
    if (!(value instanceof String password) || password.isBlank() || password.length()<8 ||
        password.getBytes(StandardCharsets.UTF_8).length>72)
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Use a password of at least 8 characters and at most 72 bytes.");
    return password;
  }

  private static Double validOptionalCoordinate(Map<String,Object> body,String field,double min,double max){Object raw=body.get(field);if(raw==null||Objects.toString(raw).isBlank())return null;double value;try{value=raw instanceof Number number?number.doubleValue():Double.parseDouble(Objects.toString(raw));}catch(Exception error){throw new ResponseStatusException(HttpStatus.BAD_REQUEST,field+" must be numeric when provided");}if(!Double.isFinite(value)||value<min||value>max)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,field+" must be between "+min+" and "+max);return value;}
  private static double validCoordinate(Map<String,Object> body,String field,double min,double max){Object raw=body.get(field);double value;try{value=raw instanceof Number number?number.doubleValue():Double.parseDouble(Objects.toString(raw));}catch(Exception error){throw new ResponseStatusException(HttpStatus.BAD_REQUEST,field+" is required and must be numeric");}if(!Double.isFinite(value)||value<min||value>max)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,field+" must be between "+min+" and "+max);return value;}
  private static LocalTime validShiftTime(Map<String,Object> body,String field,String fallback){try{return LocalTime.parse(Objects.toString(body.getOrDefault(field,fallback)).substring(0,5));}catch(Exception error){throw new ResponseStatusException(HttpStatus.BAD_REQUEST,field+" must be a valid time");}}
  private static String validZone(Object raw){String zone=Objects.toString(raw,"Asia/Kolkata");try{ZoneId.of(zone);return zone;}catch(DateTimeException error){throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Shift timezone must be a valid IANA timezone.");}}
  @Transactional @DeleteMapping("/admin/promoters/{id}")
  void delPromoter(HttpServletRequest request, @PathVariable String id) {
    Principal actor = requireStaff(request, AccessRoles::isPromoterManager);
    one("SELECT id FROM promoters WHERE id=? FOR UPDATE",id);
    var before = one(PROMOTER_FIELDS + " WHERE id=?",id);
    try {
      if (db.update("DELETE FROM promoters WHERE id=?",id)==0)
        throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Promoter not found.");
    } catch (org.springframework.dao.DataIntegrityViolationException ex) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,"This promoter has history. Set the account inactive instead.");
    }
    auditPromoter(actor,DELETE,before,Map.of());
  }
}
