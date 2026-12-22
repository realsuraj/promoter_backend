package com.kiosk.backend;

import com.fasterxml.jackson.annotation.JsonAlias;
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

  record BoxStock(BigDecimal boxes, BigDecimal expectedBoxes, @JsonAlias("looseMinis") BigDecimal pcs,
      @JsonAlias("expectedLooseMinis") BigDecimal expectedPcs,
      BigDecimal expectedUnitsPerBox, BigDecimal unitsPerBox) {}
  record BoxSize(BigDecimal unitsPerBox, BigDecimal expectedUnitsPerBox) {}
  record Transfer(String requestId, String locationId, String productId, BigDecimal boxes, BigDecimal expectedUnitsPerBox,
      @JsonAlias("looseUnits") BigDecimal pcs) {}

  @GetMapping
  @Transactional(readOnly = true)
  Map<String, Object> inventory(HttpServletRequest request) {
    requireAdmin(request);
    return readInventory(db);
  }

  static Map<String, Object> readInventory(JdbcTemplate db) {
    return Map.of(
        "stocks", db.queryForList("""
            SELECT location_id AS "locationId",product_id AS "productId",cartons AS boxes,pcs,pcs AS "looseMinis"
            FROM back_office_location_stock
            """),
        "unassignedBoxes", db.queryForObject("SELECT COALESCE(SUM(cartons),0) FROM back_office_stock", Long.class));
  }

  @PutMapping("/products/{productId}/box-size")
  @Transactional
  void setBoxSize(HttpServletRequest request, @PathVariable String productId, @RequestBody BoxSize body) {
    Principal actor = requireAdmin(request);
    int size = quantity(body.unitsPerBox(), 1, "Units per carton");
    int expected = quantity(body.expectedUnitsPerBox(), 1, "Previous units per carton");
    var product = lockProduct(productId);
    int before = boxSize(product);
    if (before == size) return;
    if (before != expected) throw conflict("The carton size changed. Refresh inventory and try again.");

    db.update("UPDATE products SET units_per_carton=? WHERE id=?", size, productId);
    audit.change(actor, UPDATE, INVENTORY, productId, (String) product.get("name"),
        Map.of("unitsPerBox", before), Map.of("unitsPerBox", size), Map.of());
  }

  @PutMapping("/locations/{locationId}/products/{productId}/stock")
  @Transactional
  void setStock(HttpServletRequest request, @PathVariable String locationId, @PathVariable String productId,
      @RequestBody BoxStock body) {
    Principal actor = requireAdmin(request);
    int boxes = quantity(body.boxes(), 0, "Cartons");
    int expected = quantity(body.expectedBoxes(), 0, "Previous cartons");
    var product = lockProduct(productId);
    Integer previousSize = (Integer) product.get("units_per_carton");
    Integer requestedSize = body.unitsPerBox() == null ? previousSize : Integer.valueOf(quantity(body.unitsPerBox(), 1, "Units per carton"));
    Integer expectedSize = body.expectedUnitsPerBox() == null ? null : quantity(body.expectedUnitsPerBox(), 1, "Expected units per carton");
    boolean editPcs = body.pcs() != null || body.expectedPcs() != null;
    if (requestedSize == null && (!editPcs || boxes > 0 || !"CHILD".equals(product.get("product_role")))) boxSize(product);
    boolean sizeChanged = !Objects.equals(previousSize, requestedSize);
    boolean alreadySet = body.unitsPerBox() != null && !sizeChanged;
    if ((body.unitsPerBox() != null || expectedSize != null) && !alreadySet && !Objects.equals(previousSize, expectedSize)) {
      throw conflict("The carton size changed. Refresh inventory and try again.");
    }
    String location = lockLocation(locationId);
    ProductPricingService.requireAvailableAt(db, productId, locationId);
    BackOfficeBalance before = BackOfficeBalance.read(db, locationId, productId);
    int loose = editPcs ? quantity(body.pcs(), 0, "Pcs") : before.pcs();
    int expectedPcs = editPcs ? quantity(body.expectedPcs(), 0, "Previous pieces") : before.pcs();
    var after = new BackOfficeBalance(boxes, loose);
    if (!after.equals(before) && (before.boxes() != expected || before.pcs() != expectedPcs)) {
      throw conflict("Stock changed. Refresh inventory and try again.");
    }
    if (sizeChanged) {
      db.update("UPDATE products SET units_per_carton=? WHERE id=?", requestedSize, productId);
      audit.change(actor, UPDATE, INVENTORY, productId, (String) product.get("name"),
          previousSize == null ? Map.of() : Map.of("unitsPerBox", previousSize),
          Map.of("unitsPerBox", requestedSize), Map.of());
    }
    if (!after.equals(before)) {
      after.save(db, locationId, productId, before);
      audit.change(actor, UPDATE, INVENTORY, productId, (String) product.get("name"),
          before.auditFields(), after.auditFields(), Map.of("location", location));
    }
  }

  @PostMapping("/transfers")
  @Transactional
  Map<String, Integer> transfer(HttpServletRequest request, @RequestBody Transfer body) {
    Principal actor = requireAdmin(request);
    if (body.requestId() == null || !body.requestId().matches("[0-9a-f]{32}")) throw badRequest("Invalid transfer request ID.");
    int boxes = body.boxes() == null ? 0 : quantity(body.boxes(), 0, "Cartons to send");
    int loose = body.pcs() == null ? 0 : quantity(body.pcs(), 0, "Pcs to send");
    if (boxes == 0 && loose == 0) throw badRequest("Enter at least one carton or piece to send.");
    // All changes for the same product take this lock first, including admin kiosk adjustments.
    var product = lockProduct(body.productId());
    var attempts = db.queryForList("SELECT * FROM back_office_transfers WHERE request_id=?", body.requestId());
    if (!attempts.isEmpty()) {
      var saved = attempts.get(0);
      if (!Objects.equals(saved.get("location_id"), body.locationId()) ||
          !Objects.equals(saved.get("product_id"), body.productId()) || !saved.get("cartons").equals(boxes) ||
          !saved.get("pcs").equals(loose)) {
        throw conflict("This transfer request ID has already been used.");
      }
      return Map.of("unitsMoved", (Integer) saved.get("units"));
    }

    if (!"Active".equals(product.get("status"))) throw conflict("Activate the product before transferring stock.");
    int size = boxes == 0 ? 0 : boxSize(product);
    if (boxes > 0 && body.expectedUnitsPerBox() != null && size != quantity(body.expectedUnitsPerBox(), 1, "Expected units per carton")) {
      throw conflict("The carton size changed. Refresh inventory and try again.");
    }
    long total = (long) boxes * size + loose;
    if (total > Integer.MAX_VALUE) throw badRequest("Reduce the quantities. The transfer exceeds the kiosk stock limit.");
    int units = (int) total;
    String location = lockLocation(body.locationId());
    ProductPricingService.requireAvailableAt(db, body.productId(), body.locationId());
    var before = BackOfficeBalance.read(db, body.locationId(), body.productId());
    if (boxes > before.boxes()) throw conflict("There are not enough back-office cartons at this location.");
    if (loose > before.pcs()) throw conflict("There are not enough pieces at this location. Refresh inventory and try again.");

    db.update("""
        INSERT INTO product_location_stock(product_id,location_id,stock) VALUES(?,?,0) ON CONFLICT DO NOTHING
        """, body.productId(), body.locationId());
    int kioskBefore = db.queryForObject("SELECT stock FROM product_location_stock WHERE product_id=? AND location_id=? FOR UPDATE",
        Integer.class, body.productId(), body.locationId());
    if (kioskBefore > Integer.MAX_VALUE - units) throw conflict("The transfer would exceed the kiosk stock limit.");
    var after = new BackOfficeBalance(before.boxes() - boxes, before.pcs() - loose);
    after.save(db, body.locationId(), body.productId(), before);
    db.update("UPDATE product_location_stock SET stock=? WHERE product_id=? AND location_id=?",
        kioskBefore + units, body.productId(), body.locationId());
    InventoryMovements.record(db, body.productId(), body.locationId(), InventoryMovements.Kind.INWARD, units);
    int recorded = db.update("""
        INSERT INTO back_office_transfers(request_id,location_id,product_id,cartons,units,pcs)
        VALUES(?,?,?,?,?,?) ON CONFLICT DO NOTHING
        """, body.requestId(), body.locationId(), body.productId(), boxes, units, loose);
    if (recorded != 1) throw conflict("This transfer request ID has already been used.");
    audit.change(actor, UPDATE, INVENTORY, body.productId(), (String) product.get("name"),
        Map.of("boxes", before.boxes(), "pcs", before.pcs(), "kioskStock", kioskBefore),
        Map.of("boxes", after.boxes(), "pcs", after.pcs(), "kioskStock", kioskBefore + units),
        boxes == 0 ? Map.of("location", location, "pcsSent", loose, "unitsSent", units)
            : Map.of("location", location, "unitsPerBox", size, "boxesSent", boxes, "pcsSent", loose, "unitsSent", units));
    return Map.of("unitsMoved", units);
  }

  private Map<String, Object> lockProduct(String id) {
    return row("SELECT name,status,product_role,units_per_carton FROM products WHERE id=? FOR UPDATE", id, "Product");
  }

  private String lockLocation(String id) {
    return (String) row("SELECT name FROM locations WHERE id=? FOR KEY SHARE", id, "Location").get("name");
  }

  private Map<String, Object> row(String sql, String id, String label) {
    return db.queryForList(sql, id).stream().findFirst()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, label + " not found."));
  }

  private static int boxSize(Map<String, Object> product) {
    if (product.get("units_per_carton") instanceof Integer size) return size;
    throw conflict("This product is not configured for carton stock.");
  }

  static int quantity(BigDecimal input, int minimum, String label) {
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
    if (request.getAttribute("principal") instanceof Principal user && AccessRoles.isInventoryManager(user.role())) return user;
    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Insufficient role");
  }

  private static ResponseStatusException badRequest(String message) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
  }

  private static ResponseStatusException conflict(String message) {
    return new ResponseStatusException(HttpStatus.CONFLICT, message);
  }
}
