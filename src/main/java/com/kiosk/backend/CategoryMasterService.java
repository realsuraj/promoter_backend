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

  List<Map<String, Object>> subcategories(String categoryId) {
    return database.queryForList("SELECT id,name,category_id AS \"categoryId\" FROM product_subcategories WHERE category_id=? ORDER BY LOWER(name)", categoryId);
  }

  @Transactional
  public Map<String, Object> createSubcategory(String categoryId, String value) {
    if (database.queryForList("SELECT id FROM product_categories WHERE id=?", categoryId).isEmpty()) throw invalid("Choose a category first.");
    String name = normalize(value);
    if (name.isBlank() || name.length() > 120) throw invalid("Subcategory name is required and must be 120 characters or fewer.");
    String id = UUID.randomUUID().toString();
    try {
      database.update("INSERT INTO product_subcategories(id,category_id,name) VALUES(?,?,?)", id, categoryId, name);
    } catch (DuplicateKeyException error) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "This subcategory already exists in the selected category.");
    }
    return Map.of("id", id, "name", name, "categoryId", categoryId);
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

  Map<String, Object> resolve(Object categoryId, Object legacyName) {
    String id = Objects.toString(categoryId, "").trim();
    String name = normalize(Objects.toString(legacyName, ""));
    var found = id.isBlank()
        ? database.queryForList("SELECT id,name,price_product_id AS \"priceProductId\",minimum_quantity AS \"minimumQuantity\" FROM product_categories WHERE LOWER(name)=LOWER(?)", name)
        : database.queryForList("SELECT id,name,price_product_id AS \"priceProductId\",minimum_quantity AS \"minimumQuantity\" FROM product_categories WHERE id=?", id);
    if (found.isEmpty()) throw invalid("Select a category from the master list, or choose Add new category.");
    return found.get(0);
  }

  /** Keep category labels used by existing catalogs while introducing stable master IDs. */
  static void migrateLegacyCategories(JdbcTemplate database) {
    for (var row : database.queryForList("SELECT DISTINCT category FROM products WHERE category IS NOT NULL AND TRIM(category)<>''")) {
      String name = normalize(row.get("category").toString());
      if (name.isBlank()) continue;
      database.update("INSERT INTO product_categories(id,name) VALUES(?,?) ON CONFLICT DO NOTHING", UUID.randomUUID().toString(), name);
      var master = database.queryForMap("SELECT id,name FROM product_categories WHERE LOWER(name)=LOWER(?)", name);
      database.update("UPDATE products SET category_id=?,category=? WHERE category=?", master.get("id"), master.get("name"), row.get("category"));
    }
  }

  private static String normalize(String value) { return Objects.toString(value, "").trim().replaceAll("\\s+", " "); }
  private static ResponseStatusException invalid(String message) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, message); }
}

@RestController
@RequestMapping("/api/v1/admin/categories")
class CategoryMasterController {
  private final CategoryMasterService categories;

  CategoryMasterController(CategoryMasterService categories) { this.categories = categories; }

  private void requireAdmin(HttpServletRequest request) {
    if (!(request.getAttribute("principal") instanceof Principal principal) || !"ADMIN".equals(principal.role()))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Insufficient role");
  }

  @GetMapping
  List<Map<String, Object>> list(HttpServletRequest request) {
    requireAdmin(request);
    return categories.list();
  }

  @PostMapping
  Map<String, Object> create(HttpServletRequest request, @RequestBody Map<String, Object> body) {
    requireAdmin(request);
    return categories.create(Objects.toString(body.get("name"), ""));
  }

  @GetMapping("/{categoryId}/subcategories")
  List<Map<String, Object>> subcategories(HttpServletRequest request, @PathVariable String categoryId) {
    requireAdmin(request);
    return categories.subcategories(categoryId);
  }

  @PostMapping("/{categoryId}/subcategories")
  Map<String, Object> createSubcategory(HttpServletRequest request, @PathVariable String categoryId, @RequestBody Map<String, Object> body) {
    requireAdmin(request);
    return categories.createSubcategory(categoryId, Objects.toString(body.get("name"), ""));
  }
}
