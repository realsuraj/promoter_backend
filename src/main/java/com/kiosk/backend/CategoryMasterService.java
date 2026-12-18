package com.kiosk.backend;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Service
class CategoryMasterService {
  private final JdbcTemplate database;

  CategoryMasterService(JdbcTemplate database) { this.database = database; }

  List<Map<String, Object>> list() {
    return database.queryForList("SELECT id,name FROM product_categories ORDER BY LOWER(name),id");
  }

  @Transactional
  public Map<String, Object> create(String value) {
    String name = normalize(value);
    if (name.isBlank() || name.length() > 120) throw invalid("Category name is required and must be 120 characters or fewer.");
    var existing = database.queryForList("SELECT id,name FROM product_categories WHERE LOWER(name)=LOWER(?)", name);
    if (!existing.isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT, "This category already exists. Select it from the dropdown.");
    String id = UUID.randomUUID().toString();
    try {
      database.update("INSERT INTO product_categories(id,name) VALUES(?,?)", id, name);
    } catch (DuplicateKeyException error) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "This category already exists. Select it from the dropdown.");
    }
    return Map.of("id", id, "name", name);
  }

  Map<String, Object> resolve(Object categoryId) {
    var found = database.queryForList("SELECT id,name FROM product_categories WHERE id=?", categoryId.toString().trim());
    if (found.isEmpty()) throw invalid("Select an existing category.");
    return found.get(0);
  }

  private static String normalize(String value) { return Objects.toString(value, "").trim().replaceAll("\\s+", " "); }
  private static ResponseStatusException invalid(String message) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, message); }
}

@RestController
@RequestMapping("/api/v1/admin/categories")
class CategoryMasterController {
  private final CategoryMasterService categories;
  private final AuditEvents audit;

  CategoryMasterController(CategoryMasterService categories, AuditEvents audit) { this.categories = categories; this.audit = audit; }

  private Principal requireAdmin(HttpServletRequest request) {
    if (!(request.getAttribute("principal") instanceof Principal principal) || !AccessRoles.isInventoryManager(principal.role()))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Insufficient role");
    return principal;
  }

  @GetMapping
  List<Map<String, Object>> list(HttpServletRequest request) {
    requireAdmin(request);
    return categories.list();
  }

  @Transactional @PostMapping
  Map<String, Object> create(HttpServletRequest request, @RequestBody Map<String, Object> body) {
    Principal actor = requireAdmin(request);
    var category = categories.create(Objects.toString(body.get("name"), ""));
    String name = category.get("name").toString();
    audit.change(actor, AuditEvents.Action.CREATE, AuditEvents.Resource.CATEGORY, category.get("id").toString(), name,
        Map.of(), Map.of("name", name), Map.of());
    return category;
  }
}
