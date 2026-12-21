package com.kiosk.backend;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

@Service
class SalesImportService {
  private final JdbcTemplate database;
  private final ObjectMapper mapper;
  private final LocationEvidenceService locationEvidence;
  SalesImportService(JdbcTemplate database, ObjectMapper mapper, LocationEvidenceService locationEvidence) { this.database = database; this.mapper = mapper; this.locationEvidence = locationEvidence; }

  @Transactional
  public Map<String, Integer> importBackup(Map<String, List<Map<String, String>>> backup) {
    return importBackup(backup, new Changes());
  }

  static final class Changes {
    private static final int LIMIT = 50;
    private final List<Map<String, String>> records = new ArrayList<>();
    private final SortedSet<String> workDates = new TreeSet<>();
    private int total;

    void add(Map<String, String> record) {
      total++;
      if (records.size() < LIMIT) records.add(record);
    }

    List<Map<String, String>> records() { return records; }
    int omitted() { return total - records.size(); }
    void activeDay(String dayId) { workDates.add(dayId.substring(dayId.lastIndexOf('/') + 1)); }
    SortedSet<String> workDates() { return workDates; }
  }

  @Transactional
  public Map<String, Integer> importBackup(Map<String, List<Map<String, String>>> backup, Changes changes) {
    int salesAdded = 0, salesSkipped = 0, presenceAdded = 0, presenceUpdated = 0, presenceSkipped = 0, locationSamplesAdded = 0, locationSamplesSkipped = 0;
    int presenceRestored = 0, locationSamplesRestored = 0, locationSamplesUpdated = 0;
    Set<String> saleKeys = new HashSet<>();
    Set<String> presenceKeys = new HashSet<>();
    for (var row : backup.get("kiosk_export_sales")) {
      if (row.get("access_id") == null) {
        verifyOnlineSale(row);
        salesSkipped++;
        continue;
      }
      Grant grant = grant(row);
      String saleLocation = required(grant.profile().path("locationId").asText(), "kiosk", 80);
      String key = required(row.get("sale_id"), "sale ID", 120);
      if (!saleKeys.add(grant.promoterId() + ":" + key)) throw invalid("Duplicate sale ID in file.");
      String status = required(row.get("status"), "sale status", 30);
      if (!Set.of("PENDING", "SYNCED", "REJECTED", "REQUIRES_REVIEW").contains(status)) throw invalid("Unknown sale status.");
      LocalDateTime created = timestamp(row.get("created_at_utc"));
      JsonNode rawItems = json(row.get("items_json"));
      if (!rawItems.isArray() || rawItems.isEmpty()) throw invalid("Sale must contain items.");
      List<ImportItem> items = new ArrayList<>();
      Map<String,Map<String,Object>> catalog = new HashMap<>();
      grant.products().forEach((id, product) -> catalog.put(id,mapper.convertValue(product,Map.class)));
      BigDecimal total = BigDecimal.ZERO;
      for (JsonNode rawItem : rawItems) {
        String productId = required(rawItem.path("productId").asText(), "product ID", 36);
        JsonNode assigned = grant.products().get(productId);
        if (assigned == null) throw invalid("A sale uses a product not assigned in the candidate access file.");
        BigDecimal price = money(rawItem.path("unitPrice").asText());
        if (price.compareTo(money(assigned.path("sellingPrice").asText())) != 0) throw invalid("Sale price does not match the admin-issued catalog.");
        int quantity = integer(rawItem.path("quantity").asText());
        if (database.queryForList("SELECT id FROM products WHERE id=?", productId).isEmpty()) throw invalid("An assigned product no longer exists. Restore it before importing.");
        var children = PackContents.resolve(productId,quantity,rawItem.has("children") ? mapper.convertValue(rawItem.get("children"),List.class) : null,catalog);
        items.add(new ImportItem(productId, assigned.path("name").asText(), assigned.path("sku").asText(), quantity, price,children));
        total = total.add(price.multiply(BigDecimal.valueOf(quantity)));
      }
      if (total.compareTo(new BigDecimal("9999999999.99")) > 0) throw invalid("Sale total is too large.");
      String serverId = row.get("server_transaction_id");
      if (serverId != null) required(serverId, "server transaction ID", 80);
      String priorImport = existingId("SELECT sale_id FROM imported_sales WHERE owner_id=? AND source_sale_id=?", grant.promoterId(), key);
      var existing = database.queryForList("""
          SELECT id,COALESCE(original_promoter_id,promoter_id) AS promoter_id,idempotency_key,edit_version
          FROM sales WHERE id=? OR idempotency_key=? OR transaction_id=? FOR UPDATE
          """, priorImport, key, serverId);
      if (existing.size() > 1) throw invalid("Sale identifiers conflict with existing sales.");
      if (!existing.isEmpty()) {
        var match = existing.get(0);
        if (!grant.promoterId().equals(match.get("promoter_id"))) throw invalid("Sale belongs to a different candidate.");
        String matchedId = match.get("id").toString();
        boolean knownEditedSale = ((Number)match.get("edit_version")).longValue() > 0
            && (matchedId.equals(priorImport) || key.equals(match.get("idempotency_key")));
        if (!knownEditedSale) verifyItems(matchedId, items);
        if (priorImport == null) database.update("INSERT INTO imported_sales(owner_id,source_sale_id,sale_id) VALUES(?,?,?)", grant.promoterId(), key, matchedId);
        salesSkipped++;
        continue;
      }
      if (priorImport != null) throw invalid("A previously imported sale was deleted. Restore it before importing.");
      if (status.equals("SYNCED") || serverId != null) throw invalid("A claimed synchronized sale was not found in Admin.");
      if (status.equals("PENDING")) {
        var stockItems = items.stream().map(item -> Map.<String,Object>of("productId",item.productId(),"quantity",item.quantity(),"children",item.children())).toList();
        for (var entry : PackContents.stockQuantities(stockItems).entrySet()) {
          if (database.update("UPDATE product_location_stock SET stock=stock-? WHERE product_id=? AND location_id=? AND stock>=?",entry.getValue(),entry.getKey(),saleLocation,entry.getValue())!=1)
            throw invalid("Insufficient stock for " + grant.products().get(entry.getKey()).path("name").asText() + ". No changes were saved.");
          InventoryMovements.record(database, entry.getKey(), saleLocation, InventoryMovements.Kind.SALE, -entry.getValue());
        }
      }
      String saleId = id();
      database.update("INSERT INTO sales(id,transaction_id,promoter_id,created_at,total_amount,status,idempotency_key,location_id) VALUES(?,?,?,?,?,?,?,?)", saleId, "IMP-" + id(), grant.promoterId(), created, total, status.equals("PENDING") ? "CONFIRMED" : status, key, saleLocation);
      for (var item : items) database.update("INSERT INTO sale_items(id,sale_id,product_id,product_name,sku,quantity,unit_price,children_json) VALUES(?,?,?,?,?,?,?,?)", id(), saleId, item.productId(), item.name(), item.sku(), item.quantity(), item.price(), stringify(item.children()));
      database.update("INSERT INTO imported_sales(owner_id,source_sale_id,sale_id) VALUES(?,?,?)", grant.promoterId(), key, saleId);
      salesAdded++;
      changes.add(Map.of("type","Sale added","recordId",saleId,"promoterId",grant.promoterId()));
    }
    for (var row : backup.get("kiosk_export_presence")) {
      String accessId = row.get("access_id");
      Grant grant = accessId == null ? null : grant(row);
      String promoterId = grant == null ? resolvePromoter(row) : grant.promoterId();
      String sourceId = required(row.get("presence_id"), "presence ID", 120);
      if (!presenceKeys.add(promoterId + ":" + sourceId)) throw invalid("Duplicate presence ID in file.");
      JsonNode presence = json(row.get("presence_json"));
      String locationId = required(presence.path("locationId").asText(), "location", 80);
      LocalDateTime start = timestamp(presence.path("checkedInAtUtc").asText());
      LocalDateTime end = presence.path("checkedOutAtUtc").isNull() || presence.path("checkedOutAtUtc").isMissingNode()
          ? null : timestamp(presence.path("checkedOutAtUtc").asText());
      if (end != null && end.isBefore(start)) throw invalid("Checkout cannot precede check-in.");
      if (start.isAfter(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(5)) ||
          (end != null && end.isAfter(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(5))))
        throw invalid("Punch time is in the future.");
      var existing = database.queryForList("""
          SELECT id,access_id,location_id,checked_in_at,checked_out_at,attendance_day_id,deleted_at
          FROM presence_reports WHERE promoter_id=? AND source_presence_id=? FOR UPDATE
          """, promoterId, sourceId);
      if (existing.isEmpty()) {
        var assignment = grant == null ? currentAssignment(promoterId) : AttendanceDayRepository.issued(mapper.convertValue(grant.profile(),Map.class));
        if (!locationId.equals(assignment.get("location_id"))) throw invalid("Presence location does not match the candidate assignment.");
        String attendanceDay = new AttendanceDayRepository(database).ensure(promoterId,start.toInstant(ZoneOffset.UTC),assignment);
        if (row.get("attendance_day_id") != null && !attendanceDay.equals(row.get("attendance_day_id")))
          throw invalid("Presence record does not match its attendance day.");
        String reportId = id();
        database.update("INSERT INTO presence_reports(id,source_presence_id,access_id,promoter_id,location_id,location_name,checked_in_at,checked_out_at,attendance_day_id) VALUES(?,?,?,?,?,?,?,?,?)", reportId, sourceId, accessId, promoterId, locationId,
            required(Objects.toString(assignment.get("location"),""), "location name", 160), start, end,attendanceDay);
        changes.activeDay(attendanceDay);
        presenceAdded++;
        changes.add(Map.of("type","Check-in added","recordId",reportId,"attendanceDayId",attendanceDay,
            "checkedInAt",start.toInstant(ZoneOffset.UTC).toString()));
      } else {
        var match = existing.get(0);
        String attendanceDay = match.get("attendance_day_id").toString();
        LocalDateTime previousStart = ((java.sql.Timestamp) match.get("checked_in_at")).toLocalDateTime();
        LocalDateTime previousEnd = match.get("checked_out_at") == null ? null : ((java.sql.Timestamp) match.get("checked_out_at")).toLocalDateTime();
        if (!Objects.equals(accessId,match.get("access_id")) || !locationId.equals(match.get("location_id")) || !previousStart.equals(start))
          throw invalid("Presence record conflicts with existing data.");
        if (previousEnd != null && end != null && !previousEnd.equals(end))
          throw invalid("Checkout conflicts with an existing presence record.");
        changes.activeDay(attendanceDay);
        boolean restoring = match.get("deleted_at") != null;
        if (restoring) {
          database.update("UPDATE presence_reports SET deleted_at=NULL WHERE id=?", match.get("id"));
          presenceRestored++;
          changes.add(Map.of("type","Check-in restored","recordId",match.get("id").toString(),"attendanceDayId",attendanceDay,
              "checkedInAt",start.toInstant(ZoneOffset.UTC).toString()));
        }
        if (previousEnd == null && end != null) {
          database.update("UPDATE presence_reports SET checked_out_at=? WHERE id=?", end, match.get("id"));
          presenceUpdated++;
          changes.add(Map.of("type","Checkout added","recordId",match.get("id").toString(),"attendanceDayId",attendanceDay,
              "checkedOutAt",end.toInstant(ZoneOffset.UTC).toString()));
        } else if (!restoring) {
          presenceSkipped++;
        }
      }
    }
    for (var row : backup.getOrDefault("kiosk_export_location_events", List.of())) {
      String promoterId;
      Map<String,Object> assignment=null;
      boolean trustedAccess = row.get("access_id") != null;
      if (trustedAccess) {
        Grant issued=grant(row);
        promoterId=issued.promoterId();
        assignment=mapper.convertValue(issued.profile(),Map.class);
      }
      else {
        promoterId = resolvePromoter(row);
      }
      String eventId = required(row.get("event_id"), "location event ID", 36);
      JsonNode metadata = row.get("presence_json") == null ? mapper.createObjectNode() : json(row.get("presence_json"));
      JsonNode target = metadata.path("targetLocation");
      Map<?,?> deviceTarget = target.isObject() ? mapper.convertValue(target,Map.class) : null;
      var existing = database.queryForList("SELECT promoter_id,attendance_day_id,deleted_at FROM location_events WHERE event_id=?",eventId);
      if (!existing.isEmpty()) {
        var fix = existing.get(0);
        if (!promoterId.equals(fix.get("promoter_id"))) throw invalid("GPS event belongs to another promoter.");
        String attendanceDay = fix.get("attendance_day_id").toString();
        boolean restored = fix.get("deleted_at") != null && database.update("UPDATE location_events SET deleted_at=NULL WHERE event_id=? AND deleted_at IS NOT NULL",eventId) == 1;
        if (restored) {
          locationSamplesRestored++;
          changes.add(Map.of("type","GPS fix restored","recordId",eventId,"attendanceDayId",attendanceDay,"promoterId",promoterId));
        }
        boolean punchUpdated = metadata.hasNonNull("punchedAt") && locationEvidence.savePunchTime(promoterId, Map.of(
            "eventId",eventId,"deviceId",required(row.get("device_id"),"location device ID",120),
            "sequence",required(row.get("sequence_number"),"location sequence",30),"punchedAt",metadata.get("punchedAt").asText()));
        if (locationEvidence.applyDeviceKiosk(promoterId,eventId,deviceTarget)) {
          locationSamplesUpdated++;
          changes.add(Map.of("type","Device kiosk matched to GPS fix","recordId",eventId,"promoterId",promoterId));
        } else if (punchUpdated) {
          locationSamplesUpdated++;
          changes.add(Map.of("type","Punch time linked to GPS fix","recordId",eventId,"promoterId",promoterId));
        } else if (!restored) {
          locationSamplesSkipped++;
        }
        changes.activeDay(attendanceDay);
        continue;
      }
      Map<String, Object> event = new HashMap<>();
      event.put("eventId", eventId);
      if (deviceTarget != null) event.put("targetLocation",deviceTarget);
      if (metadata.hasNonNull("punchedAt")) event.put("punchedAt",metadata.get("punchedAt").asText());
      if(row.get("attendance_day_id")!=null) event.put("attendanceDayId",row.get("attendance_day_id"));
      if(row.get("location_id")!=null) event.put("locationId",row.get("location_id"));
      event.put("capturedAt", required(row.get("captured_at_utc"), "location timestamp", 64));
      event.put("latitude", row.get("latitude"));
      event.put("longitude", row.get("longitude"));
      event.put("accuracyMeters", row.get("accuracy_meters"));
      event.put("source", required(row.get("source"), "location source", 30));
      event.put("mockLocation", "true".equalsIgnoreCase(row.get("mock_location")));
      event.put("deviceId", required(row.get("device_id"), "location device ID", 120));
      event.put("sequence", row.get("sequence_number"));
      event.put("trustedAccess", trustedAccess);
      if (!trustedAccess) event.put("source", "OFFLINE_IMPORT");
      Map<String, Object> result = locationEvidence.record(promoterId, event,assignment);
      if ("DUPLICATE_SEQUENCE".equals(result.get("status"))) locationSamplesSkipped++;
      else {
        locationSamplesAdded++;
        if (result.get("attendanceDayId") instanceof String day) changes.activeDay(day);
        changes.add(Map.of("type","GPS fix added","recordId",eventId,"promoterId",promoterId,
            "capturedAt",event.get("capturedAt").toString()));
      }
    }
    return Map.ofEntries(Map.entry("salesAdded",salesAdded), Map.entry("salesSkipped",salesSkipped),
        Map.entry("presenceAdded",presenceAdded), Map.entry("presenceUpdated",presenceUpdated), Map.entry("presenceSkipped",presenceSkipped),
        Map.entry("locationSamplesAdded",locationSamplesAdded), Map.entry("locationSamplesSkipped",locationSamplesSkipped),
        Map.entry("presenceRestored",presenceRestored), Map.entry("locationSamplesRestored",locationSamplesRestored),
        Map.entry("locationSamplesUpdated",locationSamplesUpdated));
  }

  private String resolvePromoter(Map<String,String> row) {
    String ownerId = required(row.get("owner_id"), "promoter ID", 36);
    if (!database.queryForList("SELECT id FROM promoters WHERE id=?",ownerId).isEmpty()) return ownerId;
    var users = database.queryForList("SELECT promoter_id FROM app_users WHERE id=? AND role='PROMOTER'",String.class,ownerId);
    if (users.isEmpty()) throw invalid("Attendance must match an existing promoter.");
    return users.get(0);
  }

  private Map<String,Object> currentAssignment(String promoterId) {
    return database.queryForMap("""
        SELECT location_id,location,target_hours,shift_timezone AS "timezone",presence_interval_minutes,
          CAST(shift_starts_at AS TEXT) AS "shiftStart",CAST(shift_ends_at AS TEXT) AS "shiftEnd"
        FROM promoter_details WHERE id=?
        """,promoterId);
  }

  private Grant grant(Map<String, String> row) {
    String ownerId = required(row.get("owner_id"), "candidate ID", 36);
    String accessId = required(row.get("access_id"), "admin access file ID", 36);
    var found = database.queryForList("SELECT a.promoter_id,a.profile_json,a.products_json FROM issued_access a JOIN promoters p ON p.id=a.promoter_id WHERE a.id=? AND a.promoter_id=?", accessId, ownerId);
    if (found.isEmpty()) throw invalid("Unknown candidate access file. Admin must issue the file before records can be imported.");
    var source = found.get(0);
    Map<String, JsonNode> products = new HashMap<>();
    for (JsonNode product : json(source.get("products_json").toString())) products.put(product.path("id").asText(), product);
    return new Grant(ownerId, json(source.get("profile_json").toString()), products);
  }

  private void verifyOnlineSale(Map<String, String> row) {
    if (!"SYNCED".equals(row.get("status")) || row.get("server_transaction_id") == null) {
      throw invalid("Pending sales require an admin-issued candidate file.");
    }
    var existing = database.queryForList("SELECT id FROM sales WHERE transaction_id=? AND promoter_id=?", row.get("server_transaction_id"), row.get("owner_id"));
    if (existing.isEmpty()) throw invalid("The synchronized sale does not match Admin records.");
    JsonNode rawItems = json(row.get("items_json"));
    if (!rawItems.isArray() || rawItems.isEmpty()) throw invalid("Sale must contain items.");
    var items = new ArrayList<ImportItem>();
    for (JsonNode item : rawItems) items.add(new ImportItem(required(item.path("productId").asText(), "product ID", 36), "", "", integer(item.path("quantity").asText()), money(item.path("unitPrice").asText()),item.has("children") ? mapper.convertValue(item.get("children"),List.class) : List.of()));
    verifyItems(existing.get(0).get("id").toString(), items);
  }

  private void verifyItems(String saleId, List<ImportItem> items) {
    var existing = database.queryForList("SELECT product_id,quantity,unit_price,children_json FROM sale_items WHERE sale_id=?", saleId).stream()
        .map(row -> signature(row.get("product_id").toString(), ((Number) row.get("quantity")).intValue(), new BigDecimal(row.get("unit_price").toString()),mapper.convertValue(json(row.get("children_json").toString()),List.class))).sorted().toList();
    var incoming = items.stream().map(item -> signature(item.productId(), item.quantity(), item.price(),item.children())).sorted().toList();
    if (!existing.equals(incoming)) throw invalid("Existing sale has different items or prices.");
  }
  private static String signature(String product, int quantity, BigDecimal price, List<Map<String,Object>> children) {
    var contents = children.stream().map(child -> Objects.toString(child.get("productId"),"")+":"+PackContents.quantity(child.get("quantity"))).sorted().toList();
    return product+":"+quantity+":"+price.setScale(2,RoundingMode.UNNECESSARY)+":"+contents;
  }
  private String stringify(Object value) {
    try { return mapper.writeValueAsString(value); }
    catch (JsonProcessingException error) { throw invalid("Invalid pack contents."); }
  }
  private String existingId(String sql, Object... args) { var rows = database.queryForList(sql, String.class, args); return rows.isEmpty() ? null : rows.get(0); }
  private JsonNode json(String value) {
    try {
      if (value == null) throw invalid("Missing JSON data.");
      JsonNode result = mapper.readTree(value);
      if (result == null) throw invalid("Missing JSON data.");
      return result;
    } catch (JsonProcessingException error) { throw invalid("Invalid JSON data."); }
  }
  private static LocalDateTime timestamp(String value) {
    try { return OffsetDateTime.parse(required(value, "timestamp", 80)).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime().truncatedTo(java.time.temporal.ChronoUnit.MILLIS); }
    catch (java.time.DateTimeException error) { throw invalid("Invalid timestamp."); }
  }
  private static String required(String value, String field, int limit) {
    if (value == null || value.isBlank() || value.length() > limit || value.indexOf('\0') >= 0) throw invalid("Invalid " + field + ".");
    return value;
  }
  private static BigDecimal money(String value) {
    try {
      BigDecimal amount = new BigDecimal(value).setScale(2, RoundingMode.UNNECESSARY);
      if (amount.signum() < 0 || amount.compareTo(new BigDecimal("9999999999.99")) > 0) throw invalid("Invalid price.");
      return amount;
    } catch (NullPointerException | NumberFormatException | ArithmeticException error) { throw invalid("Invalid price."); }
  }
  private static int integer(String value) {
    try { int quantity = Integer.parseInt(value); if (quantity < 1) throw invalid("Quantity must be positive."); return quantity; }
    catch (NumberFormatException error) { throw invalid("Quantity must be a whole number."); }
  }
  private static String id() { return UUID.randomUUID().toString(); }
  private static IllegalArgumentException invalid(String message) { return new IllegalArgumentException(message); }
  private record Grant(String promoterId, JsonNode profile, Map<String, JsonNode> products) {}
  private record ImportItem(String productId, String name, String sku, int quantity, BigDecimal price,List<Map<String,Object>> children) {}
}
