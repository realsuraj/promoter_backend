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
  private final JdbcTemplate database;
  private final BCryptPasswordEncoder encoder;
  private final AuditEvents audit;

  AdminManagementController(JdbcTemplate database,BCryptPasswordEncoder encoder,AuditEvents audit) {
    this.database=database;
    this.encoder=encoder;
    this.audit=audit;
  }

  record CreateAdmin(String login,String name,String password,String role) {}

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
        WHERE role IN ('ADMIN','SUPER_ADMIN','PROMOTER_MANAGER','INVENTORY_MANAGER') ORDER BY LOWER(display_name),LOWER(login),id
        """);
  }

  @Transactional
  @PostMapping
  Map<String,Object> create(HttpServletRequest request,@RequestBody CreateAdmin body) {
    Principal actor = requireSuperAdmin(request);
    String login=Objects.toString(body.login(),"").trim();
    String name=Objects.toString(body.name(),"").trim();
    String password=Objects.toString(body.password(),"");
    if (login.isBlank() || login.length()>120 || !login.matches("[A-Za-z0-9][A-Za-z0-9._@-]*"))
      throw invalid("Use a username of up to 120 letters, numbers, dots, underscores, @ or hyphens.");
    if (name.isBlank() || name.length()>160)
      throw invalid("Enter a full name of up to 160 characters.");
    if (password.isBlank() || password.length()<12 || password.getBytes(StandardCharsets.UTF_8).length>72)
      throw invalid("Use an initial password of at least 12 characters and at most 72 bytes.");
    String role = Objects.toString(body.role(), "");
    if (!Set.of(AccessRoles.PROMOTER_MANAGER, AccessRoles.INVENTORY_MANAGER).contains(role))
      throw invalid("Select Promoter Manager or Inventory Manager.");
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

  private static ResponseStatusException invalid(String message) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST,message);
  }
}
