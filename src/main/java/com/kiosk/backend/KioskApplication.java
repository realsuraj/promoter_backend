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

@SpringBootApplication
public class KioskApplication {
  public static void main(String[] args) { SpringApplication.run(KioskApplication.class, args); }

  @Bean BCryptPasswordEncoder passwordEncoder() { return new BCryptPasswordEncoder(); }
  @Bean WebMvcConfigurer cors() { return new WebMvcConfigurer() { public void addCorsMappings(CorsRegistry r) { r.addMapping("/api/**").allowedOriginPatterns("*").allowedMethods("GET","POST","PATCH","DELETE","OPTIONS").allowedHeaders("*"); } }; }
  @Bean CommandLineRunner seed(JdbcTemplate db, BCryptPasswordEncoder encoder,
      @Value("${kiosk.admin-username:}") String adminLogin,
      @Value("${kiosk.admin-password:}") String adminPassword) { return args -> {
    for (var row : db.queryForList("SELECT id,login,password_hash FROM app_users WHERE role='ADMIN'")) {
      String passwordHash = Objects.toString(row.get("password_hash"), "");
      if (encoder.matches("demo1234", passwordHash) || encoder.matches("root", passwordHash))
        db.update("DELETE FROM app_users WHERE id=?", row.get("id"));
    }
    if (!adminLogin.isBlank() || !adminPassword.isBlank()) {
      if (adminLogin.isBlank() || adminPassword.length() < 12)
        throw new IllegalStateException("Set both ADMIN_USERNAME and an ADMIN_PASSWORD of at least 12 characters.");
      if (db.queryForObject("SELECT COUNT(*) FROM app_users WHERE LOWER(login)=LOWER(?)", Integer.class, adminLogin) == 0)
        db.update("INSERT INTO app_users VALUES(?,?,?,?,?,?)", UUID.randomUUID().toString(), adminLogin.trim(), encoder.encode(adminPassword), "ADMIN", "Administrator", null);
    }
    addPromoter(db, encoder, "EMP001", "Suraj Tiwari", "9000000001", "suraj@example.com", "Thane Kiosk", "thane", 8);
    addPromoter(db, encoder, "EMP002", "Amit Sharma", "9000000002", "amit@example.com", "Mumbai Kiosk", "mumbai", 8);
    canonicalizePromoterLocations(db);
    db.update("UPDATE products SET status='Inactive' WHERE sku IN ('PRD-001','PRD-002','PRD-003')");
    seedProducts(db);
    CategoryMasterService.migrateLegacyCategories(db);
    ProductPricingService.migrateParentLinks(db);
    ensureLocationStocksForCatalog(db);
    db.update("INSERT INTO product_location_stock(product_id,location_id,stock) SELECT p.id,'__unassigned__',p.stock FROM products p WHERE p.stock>0 AND NOT EXISTS (SELECT 1 FROM product_location_stock s WHERE s.product_id=p.id) ON CONFLICT(product_id,location_id) DO NOTHING");
  }; }
  static void ensureLocationStocksForCatalog(JdbcTemplate db) {
    db.update("INSERT INTO product_location_stock(product_id,location_id,stock) SELECT p.id,l.id,0 FROM products p CROSS JOIN locations l ON CONFLICT(product_id,location_id) DO NOTHING");
  }
  static void seedProducts(JdbcTemplate db) {
    if (!db.queryForList("SELECT name FROM app_initialization WHERE name='product-catalog'").isEmpty()) return;
    // Existing catalogs are authoritative, including products the admin removed.
    if (db.queryForObject("SELECT COUNT(*) FROM products", Integer.class) > 0) {
      db.update("INSERT INTO app_initialization(name) VALUES('product-catalog') ON CONFLICT(name) DO NOTHING");
      return;
    }
    seedProduct(db,"PM10-VAN","Pick & Mix Mini - Vanilla (10 g)","Pick & Mix Minis","SALE","Inactive");
    seedProduct(db,"PM10-NAP","Pick & Mix Mini - Napolitaner (10 g)","Pick & Mix Minis","SALE","Inactive");
    seedProduct(db,"PM10-CC","Pick & Mix Mini - Creme Cacao (Chocolate) (10 g)","Pick & Mix Minis","SALE","Inactive");
    seedProduct(db,"PM10-CM","Pick & Mix Mini - Cocoa and Milk (10 g)","Pick & Mix Minis","SALE","Inactive");
    seedProduct(db,"PM10-DC","Pick & Mix Mini - Double Chocolate (10 g)","Pick & Mix Minis","SALE","Inactive");
    seedProduct(db,"TIN25-250","Pick & Mix Tin - 25 pc (250 g)","Tins","SALE","Inactive");
    seedProduct(db,"TIN8-ASST","Pick & Mix Tin - 8 pc Assorted (80 g)","Tins","SALE","Inactive");
    seedProduct(db,"TIN8-VAN","Pick & Mix Tin - 8 pc Vanilla (80 g)","Tins","SALE","Inactive");
    seedProduct(db,"TIN8-NAP","Pick & Mix Tin - 8 pc Napolitaner (80 g)","Tins","SALE","Inactive");
    seedProduct(db,"TIN8-CC","Pick & Mix Tin - 8 pc Chocolate (Creme Cacao) (80 g)","Tins","SALE","Inactive");
    for (String size : List.of("Small","Medium","Large")) {
      String suffix = size.substring(0,1).toUpperCase(Locale.ROOT);
      seedProduct(db,"BAG-"+suffix,"Plastic Bag - "+size,"Packaging","PACKAGING","Active");
      seedProduct(db,"SEAL-"+suffix,"Seal - "+size,"Packaging","PACKAGING","Active");
    }
    db.update("INSERT INTO app_initialization(name) VALUES('product-catalog') ON CONFLICT(name) DO NOTHING");
  }
  static void seedProduct(JdbcTemplate db,String sku,String name,String category,String type,String status) {
    String initialStatus=type.equals("SALE")?"Active":status;
    db.update("INSERT INTO products(id,sku,name,category,price,stock,status,product_type) VALUES(?,?,?,?,100,0,?,?) ON CONFLICT(sku) DO NOTHING",UUID.randomUUID().toString(),sku,name,category,initialStatus,type);
  }
  static void addUser(JdbcTemplate db, BCryptPasswordEncoder enc, String login, String name, String role, String promoterId) {
    addUser(db, enc, login, name, role, promoterId, "demo1234");
  }
  static void addUser(JdbcTemplate db, BCryptPasswordEncoder enc, String login, String name, String role, String promoterId, String password) {
    if (db.queryForObject("SELECT COUNT(*) FROM app_users WHERE login=?", Integer.class, login)==0) db.update("INSERT INTO app_users VALUES(?,?,?,?,?,?)",UUID.randomUUID().toString(),login,enc.encode(password),role,name,promoterId);
  }
  static void addPromoter(JdbcTemplate db, BCryptPasswordEncoder enc, String code, String name, String mobile, String email, String loc, String locId, int hours) {
    if (db.queryForObject("SELECT COUNT(*) FROM promoters WHERE employee_code=?", Integer.class, code)==0) {
      String id=UUID.randomUUID().toString(); db.update("INSERT INTO promoters(id,employee_code,name,mobile,email,location,location_id,target_hours,status) VALUES(?,?,?,?,?,?,?,?,?)",id,code,name,mobile,email,loc,locId,hours,"Active");
      addUser(db,enc,code,name,"PROMOTER",id);
    }
  }
  static String locationKey(String location) {
    String key=Objects.toString(location,"").trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+","-").replaceAll("^-|-$","");
    if(key.isBlank()) throw new IllegalArgumentException("Kiosk/location name is required.");
    return key;
  }
  static void canonicalizePromoterLocations(JdbcTemplate db) {
    for (var promoter : db.queryForList("SELECT id,location,location_id FROM promoters WHERE (location IS NOT NULL AND TRIM(location)<>'') OR (location_id IS NOT NULL AND TRIM(location_id)<>'')")) {
      String current=Objects.toString(promoter.get("location_id"),"");
      String name=Objects.toString(promoter.get("location"),"").trim();
      if(!current.isBlank()&&!allLocationIds(db,current).isEmpty()) {
        String masterName=Objects.toString(db.queryForObject("SELECT name FROM locations WHERE id=?",String.class,current),name);
        if(!masterName.isBlank()) db.update("UPDATE promoters SET location=? WHERE id=?",masterName,promoter.get("id"));
        continue;
      }
      if(name.isBlank()) name=current;
      String canonical=locationKey(name);
      if (!current.equals(canonical)) {
        mergeLocationStock(db,current,canonical);
        db.update("UPDATE promoters SET location_id=? WHERE id=?",canonical,promoter.get("id"));
      }
      db.update("INSERT INTO locations(id,name) VALUES(?,?) ON CONFLICT(id) DO NOTHING",canonical,name);
      String canonicalName=Objects.toString(db.queryForObject("SELECT name FROM locations WHERE id=?",String.class,canonical),name);
      db.update("UPDATE promoters SET location=? WHERE id=?",canonicalName,promoter.get("id"));
    }
    db.update("UPDATE products p SET stock=(SELECT COALESCE(SUM(s.stock),0) FROM product_location_stock s WHERE s.product_id=p.id)");
  }
  private static List<Map<String,Object>> allLocationIds(JdbcTemplate db,String id) { return db.queryForList("SELECT id FROM locations WHERE id=?",id); }
  static void mergeLocationStock(JdbcTemplate db,String from,String to) {
    if(from.equals(to)) return;
    for (var stock : db.queryForList("SELECT product_id,stock FROM product_location_stock WHERE location_id=?",from)) {
      String productId=Objects.toString(stock.get("product_id"));
      int quantity=((Number)stock.get("stock")).intValue();
      if (db.update("UPDATE product_location_stock SET stock=stock+? WHERE product_id=? AND location_id=?",quantity,productId,to)==0) {
        db.update("INSERT INTO product_location_stock(product_id,location_id,stock) VALUES(?,?,?)",productId,to,quantity);
      }
    }
    db.update("DELETE FROM product_location_stock WHERE location_id=?",from);
  }
  @Bean TokenService tokenService(@Value("${kiosk.jwt-secret}") String secret, JdbcTemplate db, BCryptPasswordEncoder enc) {
    if (secret == null || secret.length() < 32 || secret.startsWith("replace-this-secret"))
      throw new IllegalStateException("Set JWT_SECRET to a random value with at least 32 characters.");
    return new TokenService(secret,db,enc);
  }
  @Bean AuthFilter authFilter(TokenService tokens) { return new AuthFilter(tokens); }
}

record Principal(String id, String login, String role, String name, String promoterId) {}

class TokenService {
  private final String secret; private final JdbcTemplate db; private final BCryptPasswordEncoder encoder;
  TokenService(String secret,JdbcTemplate db,BCryptPasswordEncoder encoder){this.secret=secret;this.db=db;this.encoder=encoder;}
  synchronized Map<String,Object> login(String login,String password) {
    var rows=db.queryForList("SELECT * FROM app_users WHERE LOWER(login)=LOWER(?)",login);
    if(rows.isEmpty() || !encoder.matches(password,Objects.toString(rows.get(0).get("password_hash")))) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Invalid login or password");
    var row=rows.get(0); Principal p=new Principal(Objects.toString(row.get("id")),Objects.toString(row.get("login")),Objects.toString(row.get("role")),Objects.toString(row.get("display_name")),(String)row.get("promoter_id"));
    return tokens(p);
  }
  synchronized Map<String,Object> tokens(Principal p) {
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
  synchronized Principal verify(String token) {
    try { String[] p=token.split("\\."); if(p.length!=3)return null; String raw=p[0]+"."+p[1]; byte[] signature=Base64.getUrlDecoder().decode(p[2]); if(!MessageDigest.isEqual(signature,hmac(raw)))return null;
      Map<?,?> claims=new ObjectMapper().readValue(Base64.getUrlDecoder().decode(p[1]),Map.class); if(((Number)claims.get("exp")).longValue()<=Instant.now().getEpochSecond())return null;
      String userId=Objects.toString(claims.get("sub"),""), sessionId=Objects.toString(claims.get("sid"),"");
      if(sessionId.isBlank()||db.queryForList("SELECT id FROM auth_sessions WHERE id=? AND user_id=? AND revoked_at_epoch_ms IS NULL AND expires_at_epoch_ms>?",sessionId,userId,System.currentTimeMillis()).isEmpty())return null;
      var users=db.queryForList("SELECT u.id,u.login,u.role,u.display_name,u.promoter_id FROM app_users u LEFT JOIN promoters p ON p.id=u.promoter_id WHERE u.id=? AND u.role=? AND (u.role<>'PROMOTER' OR p.status='Active')",userId,Objects.toString(claims.get("role"),""));
      if(users.isEmpty())return null; var user=users.get(0);
      return new Principal(Objects.toString(user.get("id")),Objects.toString(user.get("login")),Objects.toString(user.get("role")),Objects.toString(user.get("display_name")),(String)user.get("promoter_id"));
    }catch(Exception e){return null;}
  }
  private byte[] hmac(String s)throws Exception{Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));return mac.doFinal(s.getBytes(StandardCharsets.UTF_8));}
  private String b64(byte[] b){return Base64.getUrlEncoder().withoutPadding().encodeToString(b);}
  synchronized Map<String,Object> refresh(String value){
    if(value==null||value.isBlank())throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Refresh token expired");
    String next=UUID.randomUUID().toString();long now=System.currentTimeMillis(),expiry=Instant.now().plus(Duration.ofDays(30)).toEpochMilli();
    var rows=db.queryForList("SELECT s.id,u.id AS user_id,u.login,u.role,u.display_name,u.promoter_id FROM auth_sessions s JOIN app_users u ON u.id=s.user_id LEFT JOIN promoters p ON p.id=u.promoter_id WHERE s.refresh_token_hash=? AND s.revoked_at_epoch_ms IS NULL AND s.expires_at_epoch_ms>? AND (u.role<>'PROMOTER' OR p.status='Active')",hash(value),now);
    if(rows.isEmpty())throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Refresh token expired");var row=rows.get(0);
    if(db.update("UPDATE auth_sessions SET refresh_token_hash=?,expires_at_epoch_ms=? WHERE id=? AND refresh_token_hash=? AND revoked_at_epoch_ms IS NULL",hash(next),expiry,row.get("id"),hash(value))!=1)throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Refresh token expired");
    Principal principal=new Principal(Objects.toString(row.get("user_id")),Objects.toString(row.get("login")),Objects.toString(row.get("role")),Objects.toString(row.get("display_name")),(String)row.get("promoter_id"));
    return tokenResponse(principal,Objects.toString(row.get("id")),next);
  }
  synchronized void logout(String value){if(value!=null&&!value.isBlank())db.update("UPDATE auth_sessions SET revoked_at_epoch_ms=? WHERE refresh_token_hash=? AND revoked_at_epoch_ms IS NULL",System.currentTimeMillis(),hash(value));}
  synchronized void changePassword(Principal p,String current,String next){String currentHash=db.queryForObject("SELECT password_hash FROM app_users WHERE id=?",String.class,p.id());if(!encoder.matches(current,currentHash))throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Current password is incorrect");if(next==null||next.length()<8)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"New password must contain at least 8 characters");db.update("UPDATE app_users SET password_hash=? WHERE id=?",encoder.encode(next),p.id());db.update("UPDATE auth_sessions SET revoked_at_epoch_ms=? WHERE user_id=? AND revoked_at_epoch_ms IS NULL",System.currentTimeMillis(),p.id());}
  private String hash(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(Exception error){throw new IllegalStateException(error);}}
}

class AuthFilter extends OncePerRequestFilter {
  private final TokenService tokens; AuthFilter(TokenService t){tokens=t;}
  @Override protected boolean shouldNotFilter(HttpServletRequest r){return !r.getRequestURI().startsWith("/api/v1/")||r.getRequestURI().matches(".*/auth/(login|refresh|logout)$")||r.getMethod().equals("OPTIONS");}
  @Override protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain)throws ServletException,java.io.IOException {
    String auth=req.getHeader("Authorization");Principal p=auth!=null&&auth.startsWith("Bearer ")?tokens.verify(auth.substring(7)):null;
    if(p==null){res.setStatus(401);res.setContentType("application/json");res.getWriter().write("{\"error\":\"Authentication required\"}");return;}req.setAttribute("principal",p);chain.doFilter(req,res);
  }
}

@RestController @RequestMapping("/api/v1")
class ApiController {
  private final JdbcTemplate db; private final TokenService tokens; private final BCryptPasswordEncoder encoder;
  private final LocationEvidenceService locationEvidence;
  private final ProductPricingService productPricing;
  ApiController(JdbcTemplate db,TokenService tokens,BCryptPasswordEncoder encoder,LocationEvidenceService locationEvidence){this.db=db;this.tokens=tokens;this.encoder=encoder;this.locationEvidence=locationEvidence;this.productPricing=new ProductPricingService(db);}
  private Principal user(HttpServletRequest r){return (Principal)r.getAttribute("principal");}
  private Principal require(HttpServletRequest r,String role){Principal p=user(r);if(p==null||!p.role().equals(role))throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Insufficient role");return p;}
  private Map<String,Object> one(String sql,Object... args){var rows=db.queryForList(sql,args);if(rows.isEmpty())throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Record not found");return rows.get(0);}
  private List<Map<String,Object>> all(String sql,Object... args){return db.queryForList(sql,args);}
  private String id(){return UUID.randomUUID().toString();}
  private void ensureLocationStocksForCatalog(){db.update("INSERT INTO product_location_stock(product_id,location_id,stock) SELECT p.id,l.id,0 FROM products p CROSS JOIN locations l ON CONFLICT(product_id,location_id) DO NOTHING");}

  @PostMapping("/auth/login") Map<String,Object> login(@RequestBody Map<String,String> body){return tokens.login(body.getOrDefault("login",body.get("username")),body.get("password"));}
  @PostMapping("/auth/refresh") Map<String,Object> refresh(@RequestBody Map<String,String> b){return tokens.refresh(b.get("refreshToken"));}
  @PostMapping("/auth/logout") Map<String,Object> logout(@RequestBody(required=false) Map<String,String> b){if(b!=null)tokens.logout(b.get("refreshToken"));return Map.of("ok",true);}
  @PostMapping("/auth/change-password") Map<String,Object> change(HttpServletRequest r,@RequestBody Map<String,String>b){Principal p=user(r);tokens.changePassword(p,b.get("currentPassword"),b.get("newPassword"));return tokens.login(p.login(),b.get("newPassword"));}

  @GetMapping("/products") List<Map<String,Object>> products(HttpServletRequest request) {
    Principal p=require(request,"PROMOTER");
    String location=Objects.toString(one("SELECT location_id FROM promoters WHERE id=?",p.promoterId()).get("location_id"),"");
    if(location.isBlank()) throw new ResponseStatusException(HttpStatus.CONFLICT,"Assign a kiosk before loading its inventory.");
    return productPricing.mobileCatalog(location,null);
  }
  @GetMapping("/promoter/profile") Map<String,Object> profile(HttpServletRequest r){Principal p=require(r,"PROMOTER");Map<String,Object> m=one("SELECT id,employee_code AS \"employeeCode\",name AS \"fullName\",mobile,email,location_id AS \"locationId\",location AS \"locationName\",latitude,longitude,geofence_radius_meters AS \"geofenceRadiusMeters\",target_hours*60 AS \"expectedMinutes\",CAST(shift_starts_at AS TEXT) AS \"shiftStartsAt\",CAST(shift_ends_at AS TEXT) AS \"shiftEndsAt\",shift_timezone AS \"shiftTimezone\",status FROM promoters WHERE id=?",p.promoterId());m.put("shiftId","assigned");m.put("shiftName","Assigned shift");m.put("graceMinutes",10);LocationEvidenceService.applyTrackingAuthorization(m,Instant.now());return m;}
  @GetMapping("/promoter/dashboard") Map<String,Object> dashboard(HttpServletRequest r){Principal p=require(r,"PROMOTER");var result=one("SELECT COALESCE(SUM(s.total_amount),0) AS revenue, COALESCE(SUM((SELECT COALESCE(SUM(quantity),0) FROM sale_items i WHERE i.sale_id=s.id)),0) AS units FROM sales s JOIN promoters p ON p.id=s.promoter_id WHERE s.promoter_id=? AND s.status='CONFIRMED' AND s.deleted_at IS NULL AND CAST((s.created_at AT TIME ZONE 'UTC' AT TIME ZONE p.shift_timezone) AS DATE)=CAST((CURRENT_TIMESTAMP AT TIME ZONE p.shift_timezone) AS DATE)",p.promoterId());return Map.of("todayRevenue",result.get("revenue"),"unitsSold",result.get("units"));}
  @GetMapping("/promoter/sales") List<Map<String,Object>> promoterSales(HttpServletRequest r){return saleRecords(require(r,"PROMOTER").promoterId());}
  private List<Map<String,Object>> saleRecords(String promoter){String query="SELECT id,transaction_id AS \"transactionId\",created_at AS \"createdAt\",total_amount AS \"totalAmount\",status,location_id AS \"locationId\" FROM sales WHERE deleted_at IS NULL";var sales=promoter==null?all(query+" ORDER BY created_at DESC"):all(query+" AND promoter_id=? ORDER BY created_at DESC",promoter);for(var s:sales){Object raw=s.get("createdAt");LocalDateTime utc=raw instanceof java.sql.Timestamp timestamp?timestamp.toLocalDateTime():raw instanceof LocalDateTime dateTime?dateTime:LocalDateTime.parse(raw.toString());String createdAt=utc.atOffset(ZoneOffset.UTC).toInstant().toString();s.put("createdAt",createdAt);s.put("date",createdAt.substring(0,10));s.put("time",createdAt.substring(11,19));s.put("items",new PackSalesService(db).historyItems(s.get("id").toString()));}return sales;}
  @Transactional @PostMapping("/sales") Map<String,Object> createSale(HttpServletRequest r,@RequestHeader(value="Idempotency-Key",required=false) String key,@RequestBody Map<String,Object> body) {
    try { return new PackSalesService(db).create(require(r,"PROMOTER").promoterId(),key,body); }
    catch (IllegalArgumentException error) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST,error.getMessage()); }
  }
  @GetMapping("/promoter/attendance/today") Map<String,Object> today(HttpServletRequest r){Principal p=require(r,"PROMOTER");return locationEvidence.today(p.promoterId());}
  private Map<String,Object> attendanceSnapshot(Principal p,List<Map<String,Object>> rows){Map<String,Object> a=rows.isEmpty()?new HashMap<>():new HashMap<>(rows.get(0));int mins=rows.stream().mapToInt(x->((Number)x.getOrDefault("verified_minutes",0)).intValue()).sum();Map<String,Object> promoter=one("SELECT location_id,target_hours FROM promoters WHERE id=?",p.promoterId());return Map.of("dailyStatus",rows.isEmpty()?"NOT_STARTED":"PRESENT","presenceStatus",rows.isEmpty()?"NOT_STARTED":"PRESENT","firstArrival",Objects.toString(a.get("arrival"),""),"lastDeparture",Objects.toString(a.get("departure"),""),"shiftStart","","shiftEnd","","verifiedSeconds",mins*60,"achievementPercent",Math.min(100.0,mins*100.0/Math.max(1,((Number)promoter.get("target_hours")).intValue()*60)),"locationId",promoter.get("location_id"),"expectedMinutes",((Number)promoter.get("target_hours")).intValue()*60);}
  @GetMapping("/promoter/attendance/history") List<Map<String,Object>> attendanceHistory(HttpServletRequest r){Principal p=require(r,"PROMOTER");return locationEvidence.history(p.promoterId());}
  @GetMapping("/promoter/targets") List<Map<String,Object>> targets(HttpServletRequest r){require(r,"PROMOTER");LocalDate now=LocalDate.now();return List.of(Map.of("targetType","SALES_REVENUE","scopeType","PROMOTER","periodType","MONTHLY","periodStart",now.withDayOfMonth(1).toString(),"periodEnd",now.withDayOfMonth(now.lengthOfMonth()).toString(),"targetValue",50000,"actualValue",0,"achievementPercent",0));}
  @Transactional
  @PostMapping("/promoter/location-events/batch") List<Map<String,Object>> events(HttpServletRequest r,@RequestBody Map<String,List<Map<String,Object>>> body){Principal p=require(r,"PROMOTER");List<Map<String,Object>> events=body.getOrDefault("events",List.of());if(events.size()>100)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"A location batch may contain at most 100 samples.");return events.stream().map(event->locationEvidence.record(p.promoterId(),event)).toList();}
  private static double distanceMeters(double lat1,double lon1,double lat2,double lon2){double earth=6371000;double phi1=Math.toRadians(lat1),phi2=Math.toRadians(lat2);double dPhi=Math.toRadians(lat2-lat1),dLambda=Math.toRadians(lon2-lon1);double a=Math.sin(dPhi/2)*Math.sin(dPhi/2)+Math.cos(phi1)*Math.cos(phi2)*Math.sin(dLambda/2)*Math.sin(dLambda/2);return earth*2*Math.atan2(Math.sqrt(a),Math.sqrt(1-a));}
  @PostMapping("/promoter/location-status") Map<String,Object> locationStatus(HttpServletRequest r,@RequestBody Map<String,String>b){require(r,"PROMOTER");return Map.of("status",b.getOrDefault("status","UNKNOWN"));}

  private List<Map<String,Object>> adminProducts(){var products=all("SELECT id,sku,name,image_url AS \"imageUrl\",category,category_id AS \"categoryId\",subcategory_id AS \"subcategoryId\",product_role AS \"role\",total_quantity AS \"totalQuantity\",minimum_stock AS \"minimumStock\",price,stock,status,product_type AS \"productType\",pricing_mode AS \"pricingMode\" FROM products WHERE NOT (sku IN ('PRD-001','PRD-002','PRD-003') AND status='Inactive') ORDER BY name");var locations=all("SELECT id AS \"locationId\",name AS \"locationName\" FROM locations ORDER BY name");if(!all("SELECT product_id FROM product_location_stock WHERE location_id='__unassigned__' AND stock>0 LIMIT 1").isEmpty())locations.add(Map.of("locationId","__unassigned__","locationName","Unassigned legacy stock"));var stocks=all("SELECT product_id AS \"productId\",location_id AS \"locationId\",stock FROM product_location_stock");for(var product:products){List<Map<String,Object>> byLocation=new ArrayList<>();int total=0;for(var location:locations){String locationId=location.get("locationId").toString();int quantity=stocks.stream().filter(row->product.get("id").equals(row.get("productId"))&&locationId.equals(row.get("locationId"))).map(row->((Number)row.get("stock")).intValue()).findFirst().orElse(0);total+=quantity;byLocation.add(Map.of("locationId",locationId,"locationName",Objects.toString(location.get("locationName"),locationId),"stock",quantity));}product.put("stock",total);product.put("locationStocks",byLocation);product.put("stockByLocation",byLocation.stream().map(row->row.get("locationName")+": "+row.get("stock")).reduce((a,b)->a+" · "+b).orElse("No assigned kiosk"));}productPricing.attachOptions(products);return products;}
  @GetMapping("/admin/{resource}") List<Map<String,Object>> adminList(HttpServletRequest r,@PathVariable String resource){require(r,"ADMIN");return switch(resource){case "products"->adminProducts();case "locations"->all("SELECT id,name FROM locations ORDER BY name");case "promoters"->all("SELECT id,employee_code AS \"employeeCode\",name,mobile,email,location,location_id AS \"locationId\",latitude,longitude,geofence_radius_meters AS \"geofenceRadiusMeters\",target_hours AS \"targetHours\",CAST(shift_starts_at AS TEXT) AS \"shiftStartsAt\",CAST(shift_ends_at AS TEXT) AS \"shiftEndsAt\",shift_timezone AS \"shiftTimezone\",status FROM promoters ORDER BY name");case "sales"->saleRecords(null).stream().map(s->{Map<String,Object> m=new HashMap<>(s);String promoter=Objects.toString(one("SELECT name FROM promoters WHERE id=(SELECT promoter_id FROM sales WHERE id=?)",s.get("id")).get("name"));m.put("orderNumber",s.get("transactionId"));m.put("promoter",promoter);m.put("product",((List<Map<String,Object>>)s.get("items")).stream().map(i->i.get("productName")).reduce((a,b)->a+", "+b).orElse(""));m.put("quantity",((List<Map<String,Object>>)s.get("items")).stream().mapToInt(i->((Number)i.get("quantity")).intValue()).sum());m.put("amount",s.get("totalAmount"));m.put("date",Objects.toString(s.get("createdAt")).substring(0,10));return m;}).toList();case "attendance"->all("SELECT a.id,p.name AS promoter,a.location,CAST(a.attendance_date AS TEXT) AS \"date\",CAST(a.arrival AS TEXT) AS arrival,CAST(a.departure AS TEXT) AS departure,a.verified_minutes AS \"verifiedMinutes\",a.status,a.reason FROM attendance a JOIN promoters p ON p.id=a.promoter_id ORDER BY a.attendance_date DESC");default->throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Unknown resource");};}
  @Transactional @DeleteMapping("/admin/sales/{id}") void deleteSale(HttpServletRequest request,@PathVariable String id){Principal admin=require(request,"ADMIN");var sales=all("SELECT status,location_id AS \"locationId\",deleted_at AS \"deletedAt\" FROM sales WHERE id=? FOR UPDATE",id);if(sales.isEmpty())throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Sale not found.");var sale=sales.get(0);if(sale.get("deletedAt")!=null)throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Sale was already deleted.");if("CONFIRMED".equals(sale.get("status"))){String location=Objects.toString(sale.get("locationId"),"");if(location.isBlank())throw new ResponseStatusException(HttpStatus.CONFLICT,"This older sale has no recorded kiosk, so its stock cannot be restored safely. Reconcile its stock location before deleting it.");var items=new PackSalesService(db).historyItems(id);if(items.isEmpty())throw new ResponseStatusException(HttpStatus.CONFLICT,"This sale has no item details, so its stock cannot be restored safely.");var restored=PackContents.stockQuantities(items);for(var entry:restored.entrySet()){if(!all("SELECT id FROM products WHERE id=?",entry.getKey()).isEmpty()){db.update("INSERT INTO product_location_stock(product_id,location_id,stock) VALUES(?,?,?) ON CONFLICT(product_id,location_id) DO UPDATE SET stock=product_location_stock.stock+EXCLUDED.stock",entry.getKey(),location,entry.getValue());db.update("UPDATE products SET stock=(SELECT COALESCE(SUM(stock),0) FROM product_location_stock WHERE product_id=?) WHERE id=?",entry.getKey(),entry.getKey());}}}if(db.update("UPDATE sales SET deleted_at=?,deleted_by=? WHERE id=? AND deleted_at IS NULL",LocalDateTime.now(ZoneOffset.UTC),admin.login(),id)!=1)throw new ResponseStatusException(HttpStatus.CONFLICT,"Sale changed while it was being deleted. Refresh and try again.");}
  @GetMapping("/admin/attendance") List<Map<String,Object>> adminPresence(HttpServletRequest request) {
    require(request, "ADMIN");
    var records = new ArrayList<>(all("SELECT a.id,p.name AS promoter,a.location,CAST(a.attendance_date AS TEXT) AS \"date\",CAST(a.arrival AS TEXT) AS arrival,CAST(a.departure AS TEXT) AS departure,a.verified_minutes AS \"verifiedMinutes\",0 AS \"reportedMinutes\",a.status,a.reason FROM attendance a JOIN promoters p ON p.id=a.promoter_id"));
    for (var record : records) record.put("recordType", "Legacy attendance");
    for (var row : all("SELECT r.*,p.name FROM presence_reports r JOIN promoters p ON p.id=r.promoter_id")) {
      LocalDateTime start = ((java.sql.Timestamp) row.get("checked_in_at")).toLocalDateTime();
      LocalDateTime end = row.get("checked_out_at") == null ? null : ((java.sql.Timestamp) row.get("checked_out_at")).toLocalDateTime();
      var record = new HashMap<String,Object>();
      record.put("id", row.get("id"));
      record.put("recordType", "Self-reported presence");
      record.put("promoter", row.get("name"));
      record.put("location", row.get("location_name"));
      record.put("date", start.toLocalDate().toString());
      record.put("arrival", start.toString());
      record.put("departure", end == null ? "" : end.toString());
      record.put("verifiedMinutes", 0);
      record.put("reportedMinutes", end == null ? 0 : Duration.between(start, end).toMinutes());
      record.put("status", end == null ? "Checked in" : "Reported");
      record.put("reason", "Candidate-reported presence; not GPS verified");
      records.add(record);
    }
    records.addAll(locationEvidence.adminRecords());
    records.sort(Comparator.comparing(record -> record.get("date").toString(), Comparator.reverseOrder()));
    return records;
  }
  @Transactional @PostMapping("/admin/products") Map<String,Object> addProduct(HttpServletRequest r,@RequestBody Map<String,Object>b){require(r,"ADMIN");String id=id();productPricing.save(id,b,true);ensureLocationStocksForCatalog();return adminProducts().stream().filter(product->id.equals(product.get("id"))).findFirst().orElseThrow();}
  @Transactional @PatchMapping("/admin/products/{id}") Map<String,Object> editProduct(HttpServletRequest r,@PathVariable String id,@RequestBody Map<String,Object>b){require(r,"ADMIN");productPricing.save(id,b,false);return adminProducts().stream().filter(product->id.equals(product.get("id"))).findFirst().orElseThrow();}
  @Transactional @PatchMapping("/admin/products/{id}/stock") Map<String,Object> editProductStock(HttpServletRequest r,@PathVariable String id,@RequestBody Map<String,Object>b){require(r,"ADMIN");if(all("SELECT id FROM products WHERE id=?",id).isEmpty())throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Product not found");Object raw=b.get("stocks");if(!(raw instanceof List<?> requested))throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Provide stock for each kiosk.");Set<String> seen=new HashSet<>();for(Object value:requested){if(!(value instanceof Map<?,?> row))throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Invalid kiosk stock row.");String location=Objects.toString(row.get("locationId"),"");int stock;try{Object quantity=row.get("stock");if(!(quantity instanceof Number number)||number.doubleValue()<0||number.doubleValue()!=Math.rint(number.doubleValue()))throw new IllegalArgumentException();stock=number.intValue();}catch(Exception error){throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Stock must be a non-negative whole number.");}if(location.isBlank()||!seen.add(location))throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Kiosk IDs must be unique.");if(!location.equals("__unassigned__")&&all("SELECT id FROM locations WHERE id=?",location).isEmpty())throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Choose a kiosk/location from the master list.");db.update("INSERT INTO product_location_stock(product_id,location_id,stock) VALUES(?,?,?) ON CONFLICT(product_id,location_id) DO UPDATE SET stock=EXCLUDED.stock",id,location,stock);}db.update("UPDATE products SET stock=(SELECT COALESCE(SUM(stock),0) FROM product_location_stock WHERE product_id=?) WHERE id=?",id,id);return adminProducts().stream().filter(product->id.equals(product.get("id"))).findFirst().orElseThrow();}
  @Transactional @PatchMapping("/admin/products/{id}/minimum-stock") Map<String,Object> editProductMinimumStock(HttpServletRequest r,@PathVariable String id,@RequestBody Map<String,Object>b){require(r,"ADMIN");if(all("SELECT id FROM products WHERE id=?",id).isEmpty())throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Product not found");int minimum;try{Object raw=b.get("minimumStock");if(!(raw instanceof Number number)||number.doubleValue()<0||number.doubleValue()>Integer.MAX_VALUE||number.doubleValue()!=Math.rint(number.doubleValue()))throw new IllegalArgumentException();minimum=number.intValue();}catch(Exception error){throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Minimum stock must be a whole number from 0 to 2,147,483,647.");}db.update("UPDATE products SET minimum_stock=? WHERE id=?",minimum,id);return adminProducts().stream().filter(product->id.equals(product.get("id"))).findFirst().orElseThrow();}
  @Transactional @DeleteMapping("/admin/products/{id}") void delProduct(HttpServletRequest r,@PathVariable String id){require(r,"ADMIN");productPricing.assertCanDelete(id);if(!all("SELECT id FROM sale_items WHERE product_id=?",id).isEmpty())throw new ResponseStatusException(HttpStatus.CONFLICT,"Product has sales history; set it inactive instead");db.update("DELETE FROM products WHERE id=?",id);}
  private String locationName(String locationId) {
    if (locationId == null || locationId.isBlank()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Select a kiosk/location from the master list.");
    var rows=all("SELECT name FROM locations WHERE id=?",locationId);
    if(rows.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Selected kiosk/location no longer exists.");
    return rows.get(0).get("name").toString();
  }
  @Transactional @PostMapping("/admin/locations") Map<String,Object> addLocation(HttpServletRequest r,@RequestBody Map<String,Object>b){require(r,"ADMIN");String name=Objects.toString(b.get("name"),"").trim();if(name.isBlank()||name.length()>160)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Location name is required and must be 160 characters or fewer.");if(!all("SELECT id FROM locations WHERE LOWER(name)=LOWER(?)",name).isEmpty())throw new ResponseStatusException(HttpStatus.CONFLICT,"A location with this name already exists.");String id=UUID.randomUUID().toString();try{db.update("INSERT INTO locations(id,name) VALUES(?,?)",id,name);}catch(DuplicateKeyException error){throw new ResponseStatusException(HttpStatus.CONFLICT,"A location with this name already exists.");}ensureLocationStocksForCatalog();return one("SELECT id,name FROM locations WHERE id=?",id);}
  @Transactional @PatchMapping("/admin/locations/{id}") Map<String,Object> editLocation(HttpServletRequest r,@PathVariable String id,@RequestBody Map<String,Object>b){require(r,"ADMIN");String name=Objects.toString(b.get("name"),"").trim();if(name.isBlank()||name.length()>160)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Location name is required and must be 160 characters or fewer.");if(!all("SELECT id FROM locations WHERE LOWER(name)=LOWER(?) AND id<>?",name,id).isEmpty())throw new ResponseStatusException(HttpStatus.CONFLICT,"A location with this name already exists.");try{if(db.update("UPDATE locations SET name=? WHERE id=?",name,id)==0)throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Location not found.");db.update("UPDATE promoters SET location=? WHERE location_id=?",name,id);}catch(DuplicateKeyException error){throw new ResponseStatusException(HttpStatus.CONFLICT,"A location with this name already exists.");}return one("SELECT id,name FROM locations WHERE id=?",id);}
  @Transactional @DeleteMapping("/admin/locations/{id}") void deleteLocation(HttpServletRequest r,@PathVariable String id){require(r,"ADMIN");if(all("SELECT id FROM locations WHERE id=?",id).isEmpty())throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Location not found.");db.update("UPDATE promoters SET location_id=NULL,location=NULL WHERE location_id=?",id);db.update("UPDATE presence_reports SET location_id='' WHERE location_id=?",id);db.update("UPDATE sales SET location_id=NULL WHERE location_id=?",id);db.update("INSERT INTO product_location_stock(product_id,location_id,stock) SELECT product_id,'__unassigned__',SUM(stock) FROM product_location_stock WHERE location_id=? GROUP BY product_id HAVING SUM(stock)>0 ON CONFLICT(product_id,location_id) DO UPDATE SET stock=product_location_stock.stock+EXCLUDED.stock",id);db.update("DELETE FROM product_location_stock WHERE location_id=?",id);db.update("UPDATE products SET stock=(SELECT COALESCE(SUM(stock),0) FROM product_location_stock WHERE product_id=products.id) WHERE id IN (SELECT product_id FROM product_location_stock WHERE location_id='__unassigned__') OR stock>0");if(db.update("DELETE FROM locations WHERE id=?",id)==0)throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Location not found.");}
  @PostMapping("/admin/promoters") Map<String,Object> addPromoter(HttpServletRequest r,@RequestBody Map<String,Object>b){require(r,"ADMIN");String id=id(),code=Objects.toString(b.get("employeeCode")),locationId=Objects.toString(b.get("locationId"),""),location=locationName(locationId);db.update("INSERT INTO promoters(id,employee_code,name,mobile,email,location,location_id,target_hours,status,latitude,longitude,geofence_radius_meters,shift_starts_at,shift_ends_at,shift_timezone) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",id,code,b.get("name"),b.get("mobile"),b.get("email"),location,locationId,b.getOrDefault("targetHours",8),b.getOrDefault("status","Active"),validOptionalCoordinate(b,"latitude",-90,90),validOptionalCoordinate(b,"longitude",-180,180),validCoordinate(b,"geofenceRadiusMeters",1,10000),validShiftTime(b,"shiftStartsAt","09:00"),validShiftTime(b,"shiftEndsAt","17:00"),validZone(b.get("shiftTimezone")));db.update("INSERT INTO app_users VALUES(?,?,?,?,?,?)",UUID.randomUUID().toString(),code,encoder.encode("demo1234"),"PROMOTER",b.get("name"),id);return one("SELECT id,employee_code AS \"employeeCode\",name,mobile,email,location,location_id AS \"locationId\",latitude,longitude,geofence_radius_meters AS \"geofenceRadiusMeters\",target_hours AS \"targetHours\",CAST(shift_starts_at AS TEXT) AS \"shiftStartsAt\",CAST(shift_ends_at AS TEXT) AS \"shiftEndsAt\",shift_timezone AS \"shiftTimezone\",status FROM promoters WHERE id=?",id);}
  @PatchMapping("/admin/promoters/{id}") Map<String,Object> editPromoter(HttpServletRequest r,@PathVariable String id,@RequestBody Map<String,Object>b){require(r,"ADMIN");String locationId=Objects.toString(b.get("locationId"),""),location=locationName(locationId);db.update("UPDATE promoters SET employee_code=?,name=?,mobile=?,email=?,location=?,location_id=?,target_hours=?,status=?,latitude=?,longitude=?,geofence_radius_meters=?,shift_starts_at=?,shift_ends_at=?,shift_timezone=? WHERE id=?",b.get("employeeCode"),b.get("name"),b.get("mobile"),b.get("email"),location,locationId,b.get("targetHours"),b.get("status"),validOptionalCoordinate(b,"latitude",-90,90),validOptionalCoordinate(b,"longitude",-180,180),validCoordinate(b,"geofenceRadiusMeters",1,10000),validShiftTime(b,"shiftStartsAt","09:00"),validShiftTime(b,"shiftEndsAt","17:00"),validZone(b.get("shiftTimezone")),id);return one("SELECT id,employee_code AS \"employeeCode\",name,mobile,email,location,location_id AS \"locationId\",latitude,longitude,geofence_radius_meters AS \"geofenceRadiusMeters\",target_hours AS \"targetHours\",CAST(shift_starts_at AS TEXT) AS \"shiftStartsAt\",CAST(shift_ends_at AS TEXT) AS \"shiftEndsAt\",shift_timezone AS \"shiftTimezone\",status FROM promoters WHERE id=?",id);}
  private static Double validOptionalCoordinate(Map<String,Object> body,String field,double min,double max){Object raw=body.get(field);if(raw==null||Objects.toString(raw).isBlank())return null;double value;try{value=raw instanceof Number number?number.doubleValue():Double.parseDouble(Objects.toString(raw));}catch(Exception error){throw new ResponseStatusException(HttpStatus.BAD_REQUEST,field+" must be numeric when provided");}if(!Double.isFinite(value)||value<min||value>max)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,field+" must be between "+min+" and "+max);return value;}
  private static double validCoordinate(Map<String,Object> body,String field,double min,double max){Object raw=body.get(field);double value;try{value=raw instanceof Number number?number.doubleValue():Double.parseDouble(Objects.toString(raw));}catch(Exception error){throw new ResponseStatusException(HttpStatus.BAD_REQUEST,field+" is required and must be numeric");}if(!Double.isFinite(value)||value<min||value>max)throw new ResponseStatusException(HttpStatus.BAD_REQUEST,field+" must be between "+min+" and "+max);return value;}
  private static LocalTime validShiftTime(Map<String,Object> body,String field,String fallback){try{return LocalTime.parse(Objects.toString(body.getOrDefault(field,fallback)).substring(0,5));}catch(Exception error){throw new ResponseStatusException(HttpStatus.BAD_REQUEST,field+" must be a valid time");}}
  private static String validZone(Object raw){String zone=Objects.toString(raw,"Asia/Kolkata");try{ZoneId.of(zone);return zone;}catch(DateTimeException error){throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Shift timezone must be a valid IANA timezone.");}}
  @DeleteMapping("/admin/promoters/{id}") void delPromoter(HttpServletRequest r,@PathVariable String id){require(r,"ADMIN");if(!all("SELECT id FROM sales WHERE promoter_id=?",id).isEmpty())throw new ResponseStatusException(HttpStatus.CONFLICT,"Promoter has sales history; set inactive instead");db.update("DELETE FROM app_users WHERE promoter_id=?",id);db.update("DELETE FROM promoters WHERE id=?",id);}
}
