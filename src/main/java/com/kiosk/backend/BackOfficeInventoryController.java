package com.kiosk.backend;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Objects;

import static com.kiosk.backend.AuditEvents.Action.UPDATE;
import static com.kiosk.backend.AuditEvents.Resource.INVENTORY;

@RestController
@RequestMapping("/api/v1/admin/back-office-inventory")
class BackOfficeInventoryController {
  private final JdbcTemplate db;
  private final AuditEvents audit;

  BackOfficeInventoryController(JdbcTemplate db, AuditEvents audit) {
    this.db = db;
    this.audit = audit;
  }

  record BoxStock(BigDecimal boxes, BigDecimal expectedBoxes, BigDecimal looseMinis, BigDecimal expectedLooseMinis,
      BigDecimal expectedUnitsPerBox) {}
  record BoxSize(BigDecimal unitsPerBox, BigDecimal expectedUnitsPerBox) {}
  record Transfer(String requestId, String locationId, String productId, BigDecimal boxes, BigDecimal expectedUnitsPerBox,
      BigDecimal looseUnits) {}

  private record Stock(int boxes, int looseMinis) {
    boolean empty() { return boxes == 0 && looseMinis == 0; }
    Map<String, Integer> auditFields() { return Map.of("boxes", boxes, "looseMinis", looseMinis); }
  }

  @GetMapping
  @Transactional(readOnly = true)
  Map<String, Object> inventory(HttpServletRequest request) {
    requireAdmin(request);
    return Map.of(
        "stocks", db.queryForList("""
            SELECT location_id AS "locationId",product_id AS "productId",boxes,loose_minis AS "looseMinis"
            FROM back_office_location_stock
            """),
        "unassignedBoxes", db.queryForObject("SELECT COALESCE(SUM(boxes),0) FROM back_office_stock", Long.class));
  }

  @PutMapping("/products/{productId}/box-size")
  @Transactional
  void setBoxSize(HttpServletRequest request, @PathVariable String productId, @RequestBody BoxSize body) {
    Principal actor = requireAdmin(request);
    int size = quantity(body.unitsPerBox(), 1, "Units per box");
    int expected = quantity(body.expectedUnitsPerBox(), 1, "Previous units per box");
    var product = lockProduct(productId);
    int before = boxSize(product);
    if (before == size) return;
    if (before != expected) throw conflict("The box size changed. Refresh inventory and try again.");

    db.update("UPDATE products SET units_per_box=? WHERE id=?", size, productId);
    audit.change(actor, UPDATE, INVENTORY, productId, (String) product.get("name"),
        Map.of("unitsPerBox", before), Map.of("unitsPerBox", size), Map.of());
  }

  @PutMapping("/locations/{locationId}/products/{productId}/stock")
  @Transactional
  void setStock(HttpServletRequest request, @PathVariable String locationId, @PathVariable String productId,
      @RequestBody BoxStock body) {
    Principal actor = requireAdmin(request);
    int boxes = quantity(body.boxes(), 0, "Sealed boxes");
    int expected = quantity(body.expectedBoxes(), 0, "Previous sealed boxes");
    var product = lockProduct(productId);
    boolean editLoose = body.looseMinis() != null || body.expectedLooseMinis() != null;
    if (!editLoose || boxes > 0 || !"CHILD".equals(product.get("product_role"))) boxSize(product);
    if (body.expectedUnitsPerBox() != null &&
        !Objects.equals(product.get("units_per_box"), quantity(body.expectedUnitsPerBox(), 1, "Expected units per box"))) {
      throw conflict("The box size changed. Refresh inventory and try again.");
    }
    String location = lockLocation(locationId);
    ProductPricingService.requireAvailableAt(db, productId, locationId);
    Stock before = stock(locationId, productId);
    int loose = editLoose ? quantity(body.looseMinis(), 0, "Loose units") : before.looseMinis();
    int expectedLoose = editLoose ? quantity(body.expectedLooseMinis(), 0, "Previous loose units") : before.looseMinis();
    Stock after = new Stock(boxes, loose);
    if (after.equals(before)) return;
    if (before.boxes() != expected || before.looseMinis() != expectedLoose) {
      throw conflict("Stock changed. Refresh inventory and try again.");
    }
    writeStock(locationId, productId, before, after);
    audit.change(actor, UPDATE, INVENTORY, productId, (String) product.get("name"),
        before.auditFields(), after.auditFields(), Map.of("location", location));
  }

  @PostMapping("/transfers")
  @Transactional
  Map<String, Integer> transfer(HttpServletRequest request, @RequestBody Transfer body) {
    Principal actor = requireAdmin(request);
    if (body.requestId() == null || !body.requestId().matches("[0-9a-f]{32}")) throw badRequest("Invalid transfer request ID.");
    int boxes = body.boxes() == null ? 0 : quantity(body.boxes(), 0, "Boxes to send");
    int loose = body.looseUnits() == null ? 0 : quantity(body.looseUnits(), 0, "Loose units to send");
    if (boxes == 0 && loose == 0) throw badRequest("Enter at least one sealed box or loose unit to send.");
    // All changes for the same product take this lock first, including admin kiosk adjustments.
    var product = lockProduct(body.productId());
    var attempts = db.queryForList("SELECT * FROM back_office_transfers WHERE request_id=?", body.requestId());
    if (!attempts.isEmpty()) {
      var saved = attempts.get(0);
      if (!Objects.equals(saved.get("location_id"), body.locationId()) ||
          !Objects.equals(saved.get("product_id"), body.productId()) || !saved.get("boxes").equals(boxes) ||
          !saved.get("loose_units").equals(loose)) {
        throw conflict("This transfer request ID has already been used.");
      }
      return Map.of("unitsMoved", (Integer) saved.get("units"));
    }

    if (!"Active".equals(product.get("status"))) throw conflict("Activate the product before transferring stock.");
    int size = boxes == 0 ? 0 : boxSize(product);
    if (boxes > 0 && body.expectedUnitsPerBox() != null && size != quantity(body.expectedUnitsPerBox(), 1, "Expected units per box")) {
      throw conflict("The box size changed. Refresh inventory and try again.");
    }
    long total = (long) boxes * size + loose;
    if (total > Integer.MAX_VALUE) throw badRequest("Reduce the quantities. The transfer exceeds the kiosk stock limit.");
    int units = (int) total;
    String location = lockLocation(body.locationId());
    ProductPricingService.requireAvailableAt(db, body.productId(), body.locationId());
    Stock before = stock(body.locationId(), body.productId());
    if (boxes > before.boxes()) throw conflict("There are not enough back-office boxes at this location.");
    if (loose > before.looseMinis()) throw conflict("There are not enough loose units at this location. Refresh inventory and try again.");

    db.update("""
        INSERT INTO product_location_stock(product_id,location_id,stock) VALUES(?,?,0) ON CONFLICT DO NOTHING
        """, body.productId(), body.locationId());
    int kioskBefore = db.queryForObject("SELECT stock FROM product_location_stock WHERE product_id=? AND location_id=? FOR UPDATE",
        Integer.class, body.productId(), body.locationId());
    if (kioskBefore > Integer.MAX_VALUE - units) throw conflict("The transfer would exceed the kiosk stock limit.");
    Stock after = new Stock(before.boxes() - boxes, before.looseMinis() - loose);
    writeStock(body.locationId(), body.productId(), before, after);
    db.update("UPDATE product_location_stock SET stock=? WHERE product_id=? AND location_id=?",
        kioskBefore + units, body.productId(), body.locationId());
    int recorded = db.update("""
        INSERT INTO back_office_transfers(request_id,location_id,product_id,boxes,units,loose_units)
        VALUES(?,?,?,?,?,?) ON CONFLICT DO NOTHING
        """, body.requestId(), body.locationId(), body.productId(), boxes, units, loose);
    if (recorded != 1) throw conflict("This transfer request ID has already been used.");
    audit.change(actor, UPDATE, INVENTORY, body.productId(), (String) product.get("name"),
        Map.of("boxes", before.boxes(), "looseMinis", before.looseMinis(), "kioskStock", kioskBefore),
        Map.of("boxes", after.boxes(), "looseMinis", after.looseMinis(), "kioskStock", kioskBefore + units),
        boxes == 0 ? Map.of("location", location, "looseUnitsSent", loose, "unitsSent", units)
            : Map.of("location", location, "unitsPerBox", size, "boxesSent", boxes, "looseUnitsSent", loose, "unitsSent", units));
    return Map.of("unitsMoved", units);
  }

  private Map<String, Object> lockProduct(String id) {
    return row("SELECT name,status,product_role,units_per_box FROM products WHERE id=? FOR UPDATE", id, "Product");
  }

  private Stock stock(String locationId, String productId) {
    return db.query("SELECT boxes,loose_minis FROM back_office_location_stock WHERE location_id=? AND product_id=?",
        (row, index) -> new Stock(row.getInt("boxes"), row.getInt("loose_minis")), locationId, productId)
        .stream().findFirst().orElse(new Stock(0, 0));
  }

  private void writeStock(String locationId, String productId, Stock before, Stock after) {
    if (after.empty()) {
      db.update("DELETE FROM back_office_location_stock WHERE location_id=? AND product_id=?", locationId, productId);
    } else if (before.empty()) {
      db.update("INSERT INTO back_office_location_stock(location_id,product_id,boxes,loose_minis) VALUES(?,?,?,?)",
          locationId, productId, after.boxes(), after.looseMinis());
    } else {
      db.update("UPDATE back_office_location_stock SET boxes=?,loose_minis=? WHERE location_id=? AND product_id=?",
          after.boxes(), after.looseMinis(), locationId, productId);
    }
  }

  private String lockLocation(String id) {
    return (String) row("SELECT name FROM locations WHERE id=? FOR KEY SHARE", id, "Location").get("name");
  }

  private Map<String, Object> row(String sql, String id, String label) {
    return db.queryForList(sql, id).stream().findFirst()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, label + " not found."));
  }

  private static int boxSize(Map<String, Object> product) {
    if (product.get("units_per_box") instanceof Integer size) return size;
    throw conflict("This product is not configured for box stock.");
  }

  private static int quantity(BigDecimal input, int minimum, String label) {
    try {
      if (input != null) {
        int value = input.intValueExact();
        if (value >= minimum) return value;
      }
    } catch (ArithmeticException ignored) {
      // Fractions and values outside the supported integer range are invalid.
    }
    throw badRequest(label + " must be a whole number from " + minimum + " to 2,147,483,647.");
  }

  private static Principal requireAdmin(HttpServletRequest request) {
    if (request.getAttribute("principal") instanceof Principal user && AccessRoles.isAdmin(user.role())) return user;
    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Insufficient role");
  }

  private static ResponseStatusException badRequest(String message) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
  }

  private static ResponseStatusException conflict(String message) {
    return new ResponseStatusException(HttpStatus.CONFLICT, message);
  }
}
