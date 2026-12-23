package com.kiosk.backend;

import com.fasterxml.jackson.annotation.JsonCreator;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static com.kiosk.backend.BackOfficeInventoryController.quantity;

@RestController
@RequestMapping("/api/v1")
class PromoterInventoryController {
  private final JdbcTemplate db;
  private final AuditEvents audit;
  PromoterInventoryController(JdbcTemplate db, AuditEvents audit) {
    this.db = db;
    this.audit = audit;
  }

  enum Balance {
    KIOSK("kioskStock"), BOXES("boxes"), PCS("pcs");
    final String field;
    Balance(String field) { this.field = field; }

    @JsonCreator
    static Balance parse(String value) {
      return "LOOSE_UNITS".equals(value) ? PCS : valueOf(value);
    }

    boolean matchesSaved(String value) {
      return name().equals(value) || (this == PCS && "LOOSE_UNITS".equals(value));
    }
  }

  record Count(UUID submissionId, String locationId, Balance balance, BigDecimal quantity, BigDecimal expectedQuantity,
      BigDecimal expectedUnitsPerBox) {}

  @GetMapping("/promoter/inventory")
  @Transactional(readOnly = true)
  Map<String, Object> inventory(HttpServletRequest request, HttpServletResponse response) {
    var actor = requirePromoter(request);
    response.setHeader("Cache-Control", "no-store");
    String locationId = assignedLocation(actor, false);
    var products = db.queryForList("""
        SELECT p.id,p.name,p.sku,p.product_role AS role,p.units_per_carton AS "unitsPerBox",
          COALESCE(k.stock,0) AS "kioskStock", COALESCE(b.cartons,0) AS boxes,
          COALESCE(b.pcs,0) AS pcs, COALESCE(b.pcs,0) AS "looseUnits"
        FROM products p
        LEFT JOIN product_location_stock k ON k.product_id=p.id AND k.location_id=?
        LEFT JOIN back_office_location_stock b ON b.product_id=p.id AND b.location_id=?
        WHERE p.status='Active' AND
        """ + ProductPricingService.AVAILABLE_AT_LOCATION + ProductPricingService.CATALOG_ORDER,
        locationId, locationId, locationId);
    var schedule = InventorySchedule.read(db);
    var today = LocalDate.now(InventorySchedule.ZONE);
    return Map.of("locationId", locationId, "locationName", locationName(locationId),
        "locationCity", db.queryForObject("SELECT COALESCE(city,'') FROM locations WHERE id=?", String.class, locationId),
        "mondayOnly", "WEEKLY".equals(schedule.frequency()) && schedule.weekday() == 1,
        "canUpdate", schedule.allows(today), "schedule", schedule.view(today), "products", products);
  }

  @PutMapping("/promoter/inventory/products/{productId}")
  @Transactional
  Map<String, Integer> submit(HttpServletRequest request, @PathVariable String productId, @RequestBody Count body) {
    var actor = requirePromoter(request);
    if (body.submissionId() == null || body.balance() == null) throw invalid("Choose an inventory balance and submit a count.");
    int count = quantity(body.quantity(), 0, "Count");
    int expected = quantity(body.expectedQuantity(), 0, "Previous count");
    String locationId = assignedLocation(actor, true);
    if (!locationId.equals(body.locationId())) throw conflict("Your assigned kiosk changed. Refresh inventory and try again.");
    String submissionId = body.submissionId().toString();
    var saved = audit.inventorySubmission(actor, submissionId);
    if (saved.isPresent()) {
      var event = saved.get();
      var payload = event.payload();
      var details = payload.path("details");
      if (!productId.equals(event.recordId()) || !locationId.equals(details.path("locationId").asText()) ||
          !body.balance().matchesSaved(details.path("balance").asText()) ||
          payload.path("changes").path(0).path("after").asInt(-1) != count)
        throw conflict("This inventory submission ID has already been used.");
      return Map.of("quantity", count);
    }
    var schedule = InventorySchedule.read(db);
    var today = LocalDate.now(InventorySchedule.ZONE);
    if (!schedule.allows(today))
      throw conflict("Inventory is locked until " + schedule.nextAllowed(today) + " (IST).");
    var product = db.queryForList("SELECT name, status, product_role, units_per_carton FROM products WHERE id=? FOR UPDATE", productId)
        .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Product not found."));
    if (!"Active".equals(product.get("status"))) throw conflict("This product is inactive. Refresh inventory.");
    ProductPricingService.requireAvailableAt(db, productId, locationId);
    String location = locationName(locationId);
    if (body.balance() == Balance.KIOSK) {
      updateKiosk(productId, locationId, count, expected);
      InventoryMovements.count(db, productId, locationId, expected, count, actor, null);
    } else {
      updateBackOffice(productId, locationId, product, body, count, expected);
    }
    audit.inventoryCount(actor, submissionId, productId, (String) product.get("name"),
        new AuditEvents.Change(body.balance().field, expected, count),
        Map.of("location", location, "locationId", locationId, "promoterId", actor.promoterId(),
            "balance", body.balance(), "source", "Promoter mobile app"));
    return Map.of("quantity", count);
  }

  private void updateKiosk(String productId, String locationId, int count, int expected) {
    db.update("INSERT INTO product_location_stock(product_id,location_id,stock) VALUES(?,?,0) ON CONFLICT DO NOTHING",
        productId, locationId);
    int before = db.queryForObject("SELECT stock FROM product_location_stock WHERE product_id=? AND location_id=? FOR UPDATE",
        Integer.class, productId, locationId);
    requireCurrent(before, expected);
    if (count != before) db.update("UPDATE product_location_stock SET stock=? WHERE product_id=? AND location_id=?",
        count, productId, locationId);
  }

  private void updateBackOffice(String productId, String locationId, Map<String, Object> product, Count body, int count, int expected) {
    boolean boxes = body.balance() == Balance.BOXES;
    var size = product.get("units_per_carton");
    if (size == null && (boxes || !"CHILD".equals(product.get("product_role"))))
      throw conflict("This product is not configured for that back-office balance.");
    if (boxes && !Objects.equals(size, quantity(body.expectedUnitsPerBox(), 1, "Previous units per carton")))
      throw conflict("The carton size changed. Refresh inventory and try again.");
    var before = BackOfficeBalance.read(db, locationId, productId);
    requireCurrent(boxes ? before.boxes() : before.pcs(), expected);
    var after = boxes ? new BackOfficeBalance(count, before.pcs()) : new BackOfficeBalance(before.boxes(), count);
    if (!after.equals(before)) after.save(db, locationId, productId, before);
  }

  private String assignedLocation(Principal actor, boolean lock) {
    var promoter = db.queryForList("SELECT location_id,status FROM promoters WHERE id=?" + (lock ? " FOR UPDATE" : ""), actor.promoterId())
        .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "Promoter account unavailable."));
    if (!"Active".equals(promoter.get("status")))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "This promoter account is inactive.");
    if (!(promoter.get("location_id") instanceof String id) || id.isBlank())
      throw conflict("Ask your administrator to assign a kiosk before entering inventory.");
    return id;
  }

  private String locationName(String id) {
    return db.queryForObject("SELECT name FROM locations WHERE id=?", String.class, id);
  }

  private static void requireCurrent(int current, int expected) {
    if (current != expected) throw conflict("Inventory changed. Refresh and check the new balance before saving.");
  }

  private static Principal requirePromoter(HttpServletRequest request) {
    if (request.getAttribute("principal") instanceof Principal actor && "PROMOTER".equals(actor.role()) && actor.promoterId() != null)
      return actor;
    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Promoter access required.");
  }

  private static ResponseStatusException invalid(String message) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, message); }
  private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
}
