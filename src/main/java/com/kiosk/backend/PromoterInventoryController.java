package com.kiosk.backend;

import com.fasterxml.jackson.annotation.JsonCreator;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static com.kiosk.backend.AuditEvents.Action.UPDATE;
import static com.kiosk.backend.AuditEvents.Resource.INVENTORY;
import static com.kiosk.backend.BackOfficeInventoryController.quantity;

@RestController
@RequestMapping("/api/v1")
class PromoterInventoryController {
  private static final ZoneId INVENTORY_ZONE = ZoneId.of("Asia/Kolkata");
  private static final String POLICY = "SELECT monday_only FROM inventory_update_policy WHERE id=1";
  private final JdbcTemplate db;
  private final AuditEvents audit;
  private final Clock clock;

  @Autowired
  PromoterInventoryController(JdbcTemplate db, AuditEvents audit) {
    this(db, audit, Clock.systemUTC());
  }

  PromoterInventoryController(JdbcTemplate db, AuditEvents audit, Clock clock) {
    this.db = db;
    this.audit = audit;
    this.clock = clock;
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

  record Policy(Boolean mondayOnly) {}
  record Count(UUID submissionId, String locationId, Balance balance, BigDecimal quantity, BigDecimal expectedQuantity,
      BigDecimal expectedUnitsPerBox) {}

  @GetMapping("/admin/inventory-policy")
  Policy policy(HttpServletRequest request, HttpServletResponse response) {
    requireAdmin(request);
    response.setHeader("Cache-Control", "no-store");
    return new Policy(mondayOnly());
  }

  @PutMapping("/admin/inventory-policy")
  @Transactional
  Policy updatePolicy(HttpServletRequest request, @RequestBody Policy policy) {
    var actor = requireAdmin(request);
    if (policy.mondayOnly() == null) throw invalid("Choose whether promoter inventory updates are limited to Mondays.");
    boolean before = Boolean.TRUE.equals(db.queryForObject(POLICY + " FOR UPDATE", Boolean.class));
    if (before != policy.mondayOnly()) {
      db.update("UPDATE inventory_update_policy SET monday_only=? WHERE id=1", policy.mondayOnly());
      audit.change(actor, UPDATE, INVENTORY, null, "Promoter inventory policy",
          Map.of("mondayOnly", before), Map.of("mondayOnly", policy.mondayOnly()), Map.of("timezone", INVENTORY_ZONE.getId()));
    }
    return policy;
  }

  @GetMapping("/promoter/inventory")
  @Transactional(readOnly = true)
  Map<String, Object> inventory(HttpServletRequest request, HttpServletResponse response) {
    var actor = requirePromoter(request);
    response.setHeader("Cache-Control", "no-store");
    String locationId = assignedLocation(actor, false);
    boolean mondayOnly = mondayOnly();
    var products = db.queryForList("""
        SELECT p.id,p.name,p.sku,p.product_role AS role,p.units_per_carton AS "unitsPerBox",
          COALESCE(k.stock,0) AS "kioskStock", COALESCE(b.cartons,0) AS boxes,
          COALESCE(b.pcs,0) AS pcs, COALESCE(b.pcs,0) AS "looseUnits"
        FROM products p
        LEFT JOIN product_location_stock k ON k.product_id=p.id AND k.location_id=?
        LEFT JOIN back_office_location_stock b ON b.product_id=p.id AND b.location_id=?
        WHERE p.status='Active' AND
        """ + ProductPricingService.AVAILABLE_AT_LOCATION + " ORDER BY LOWER(p.name),p.id",
        locationId, locationId, locationId);
    return Map.of("locationId", locationId, "locationName", locationName(locationId),
        "mondayOnly", mondayOnly, "canUpdate", !mondayOnly || isMonday(), "products", products);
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
    if (mondayOnly() && !isMonday())
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Promoter inventory updates are available only on Mondays (IST).");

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

  private boolean mondayOnly() { return Boolean.TRUE.equals(db.queryForObject(POLICY, Boolean.class)); }
  private boolean isMonday() { return LocalDate.now(clock.withZone(INVENTORY_ZONE)).getDayOfWeek() == DayOfWeek.MONDAY; }

  private static void requireCurrent(int current, int expected) {
    if (current != expected) throw conflict("Inventory changed. Refresh and check the new balance before saving.");
  }

  private static Principal requireAdmin(HttpServletRequest request) {
    if (request.getAttribute("principal") instanceof Principal actor && AccessRoles.isInventoryManager(actor.role())) return actor;
    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Administrator access required.");
  }

  private static Principal requirePromoter(HttpServletRequest request) {
    if (request.getAttribute("principal") instanceof Principal actor && "PROMOTER".equals(actor.role()) && actor.promoterId() != null)
      return actor;
    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Promoter access required.");
  }

  private static ResponseStatusException invalid(String message) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, message); }
  private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
}
