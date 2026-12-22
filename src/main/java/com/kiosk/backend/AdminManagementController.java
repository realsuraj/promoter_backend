package com.kiosk.backend;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.nio.charset.StandardCharsets;
import java.util.*;

@RestController
@RequestMapping("/api/v1/admin/admins")
class AdminManagementController {
  private static final Set<String> MANAGER_ROLES = Set.of(AccessRoles.PROMOTER_MANAGER, AccessRoles.INVENTORY_MANAGER);
  private static final Set<String> ASSIGNABLE_ROLES = Set.of(AccessRoles.PROMOTER_MANAGER, AccessRoles.INVENTORY_MANAGER, AccessRoles.FINANCE, AccessRoles.ASM, AccessRoles.HO, AccessRoles.BRAND_MANAGER);
  private final JdbcTemplate database;
  private final BCryptPasswordEncoder encoder;
  private final AuditEvents audit;
  private final TokenService tokens;

  AdminManagementController(JdbcTemplate database,BCryptPasswordEncoder encoder,AuditEvents audit,TokenService tokens) {
    this.database=database;
    this.encoder=encoder;
    this.audit=audit;
    this.tokens=tokens;
  }

  record CreateAdmin(String login,String name,String password,String role) {}
  record EditAdmin(String login, String name, String role) {}
  record PasswordReset(String password) {}

  private Principal requireSuperAdmin(HttpServletRequest request) {
    if (!(request.getAttribute("principal") instanceof Principal user) || !"SUPER_ADMIN".equals(user.role()))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Only the super admin can manage administrators.");
    return user;
  }

  @GetMapping
  List<Map<String,Object>> list(HttpServletRequest request) {
    requireSuperAdmin(request);
    return database.queryForList("""
        SELECT id,login,display_name AS name,role FROM authenticated_users
        WHERE role IN ('ADMIN','SUPER_ADMIN','PROMOTER_MANAGER','INVENTORY_MANAGER','FINANCE','ASM','HO','BRAND_MANAGER') ORDER BY LOWER(display_name),LOWER(login),id
        """);
  }

  @GetMapping("/mobile-users")
  List<Map<String,Object>> mobileUsers(HttpServletRequest request) {
    requireSuperAdmin(request);
    return database.queryForList("""
        SELECT u.id,u.login,u.display_name AS name,u.role,
          CASE WHEN u.role='PROMOTER' THEN p.status ELSE 'Active' END AS status
        FROM authenticated_users u LEFT JOIN promoters p ON p.id=u.promoter_id
        WHERE u.role IN ('PROMOTER','ASM','HO','BRAND_MANAGER')
        ORDER BY LOWER(u.display_name),LOWER(u.login),u.id
        """);
  }

  @GetMapping("/field-users")
  List<Map<String,Object>> fieldUsers(HttpServletRequest request) {
    requireSuperAdmin(request);
    return database.queryForList("""
        SELECT id,login,display_name AS name,role,'Active' AS status FROM authenticated_users
        WHERE role IN ('HO','BRAND_MANAGER','ASM')
        ORDER BY LOWER(display_name),LOWER(login),id
        """);
  }

  @Transactional
  @PatchMapping({"/{id}/mobile-password", "/{id}/password"})
  @ResponseStatus(HttpStatus.NO_CONTENT)
  void resetMobilePassword(HttpServletRequest request,@PathVariable String id,@RequestBody PasswordReset body) {
    var actor = requireSuperAdmin(request);
    var rows = database.queryForList("""
        SELECT id,display_name,role,promoter_id FROM app_users
        WHERE id=? AND role IN ('PROMOTER','ASM','HO','BRAND_MANAGER','FINANCE','PROMOTER_MANAGER','INVENTORY_MANAGER') FOR UPDATE
        """,id);
    if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Account not found.");
    var account = rows.get(0);
    boolean promoter = "PROMOTER".equals(account.get("role"));
    String password = Objects.toString(body.password(),"");
    int minimum = promoter ? 8 : 12;
    if (password.isBlank() || password.length()<minimum || password.getBytes(StandardCharsets.UTF_8).length>72)
      throw invalid("Use a password of at least "+minimum+" characters and at most 72 bytes.");
    database.update("UPDATE app_users SET password_hash=? WHERE id=?",encoder.encode(password),id);
    tokens.revokeSessions(id);
    audit.record(actor,AuditEvents.Action.CHANGE_PASSWORD,
        promoter ? AuditEvents.Resource.PROMOTER : AuditEvents.Resource.ADMIN,
        promoter ? account.get("promoter_id").toString() : id,account.get("display_name").toString(),Map.of());
  }

  @Transactional
  @PostMapping
  Map<String,Object> create(HttpServletRequest request,@RequestBody CreateAdmin body) {
    Principal actor = requireSuperAdmin(request);
    String login=validLogin(body.login());
    String name=validName(body.name());
    String password=Objects.toString(body.password(),"");
    if (password.isBlank() || password.length()<12 || password.getBytes(StandardCharsets.UTF_8).length>72)
      throw invalid("Use an initial password of at least 12 characters and at most 72 bytes.");
    String role = Objects.toString(body.role(), "");
    if (!ASSIGNABLE_ROLES.contains(role))
      throw invalid("Select Promoter Manager, Inventory Manager, Finance, HO, Brand Manager, or Area Sales Manager.");
    String id=UUID.randomUUID().toString();
    try {
      database.update("""
          INSERT INTO app_users(id,login,password_hash,role,display_name,promoter_id)
          VALUES(?,?,?,?,?,NULL)
          """,id,login,encoder.encode(password),role,name);
    } catch (DuplicateKeyException conflict) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,"This username already exists.");
    }
    var fields = Map.<String,Object>of("login",login,"name",name,"role",role);
    audit.change(actor,AuditEvents.Action.CREATE,AuditEvents.Resource.ADMIN,id,name,Map.of(),fields,Map.of());
    return Map.of("id",id,"login",login,"name",name,"role",role);
  }

  @Transactional
  @PatchMapping("/{id}")
  Map<String, Object> edit(HttpServletRequest request, @PathVariable String id, @RequestBody EditAdmin body) {
    Principal actor = requireSuperAdmin(request);
    var rows = database.queryForList("""
        SELECT u.login, u.display_name AS name, u.role AS stored_role,
               CASE WHEN s.user_id IS NULL THEN u.role ELSE 'SUPER_ADMIN' END AS role
        FROM app_users u LEFT JOIN super_admins s ON s.user_id = u.id
        WHERE u.id = ? AND u.role IN ('ADMIN', 'PROMOTER_MANAGER', 'INVENTORY_MANAGER', 'FINANCE','ASM','HO','BRAND_MANAGER')
        FOR UPDATE OF u
        """, id);
    if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Admin account not found.");
    var current = rows.get(0);
    String currentRole = current.get("role").toString();
    String role = Objects.toString(body.role(), currentRole);
    boolean roleChanged = !currentRole.equals(role);
    if (roleChanged && !(MANAGER_ROLES.contains(currentRole) && MANAGER_ROLES.contains(role)) && !(AccessRoles.isFieldRole(currentRole) && AccessRoles.isFieldRole(role)))
      throw invalid("Choose a role within the current account workspace.");
    String login = validLogin(body.login());
    String name = validName(body.name());
    var before = Map.of("login", current.get("login"), "name", current.get("name"), "role", currentRole);
    var after = Map.of("login", login, "name", name, "role", role);
    if (!before.equals(after)) {
      try {
        database.update("UPDATE app_users SET login = ?, display_name = ?, role = ? WHERE id = ?",
            login, name, roleChanged ? role : current.get("stored_role"), id);
      } catch (DuplicateKeyException conflict) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, "This username already exists.");
      }
      if (roleChanged) tokens.revokeSessions(id);
      audit.change(actor, AuditEvents.Action.UPDATE, AuditEvents.Resource.ADMIN, id, name, before, after, Map.of());
    }
    return Map.of("id", id, "login", login, "name", name, "role", role);
  }

  private static String validLogin(String value) {
    String login = Objects.toString(value, "").trim();
    if (login.length() > 120 || !login.matches("[A-Za-z0-9][A-Za-z0-9._@-]*"))
      throw invalid("Use a username of up to 120 letters, numbers, dots, underscores, @ or hyphens.");
    return login;
  }

  private static String validName(String value) {
    String name = Objects.toString(value, "").trim();
    if (name.isBlank() || name.length() > 160)
      throw invalid("Enter a full name of up to 160 characters.");
    return name;
  }

  private static ResponseStatusException invalid(String message) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST,message);
  }
}
