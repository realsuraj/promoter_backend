package com.kiosk.backend;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.*;

@Service
class AuditEvents {
  enum Action { CREATE, UPDATE, DELETE, IMPORT, EXPORT, SIGN_IN, CHANGE_PASSWORD }
  enum Resource { ADMIN, PRODUCT, INVENTORY, LOCATION, PROMOTER, CATEGORY, SALES, ATTENDANCE, MOBILE_IMPORT, LOGIN_CSV, AUDIT_LOG, BACKUP, SETTINGS }
  enum Outcome { SUCCEEDED, FAILED }

  record Change(String field, Object before, Object after) {}
  record Payload(List<Change> changes, Map<String, ?> details) {}
  record Filter(OffsetDateTime from, OffsetDateTime to, Action action, Resource resource, Outcome outcome, String search) {
    Filter {
      search = Objects.toString(search, "").strip();
      if (search.length() > 160 || (from != null && to != null && !from.isBefore(to)))
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Use a valid event date range and search of up to 160 characters.");
    }
  }
  record Event(long id, String occurredAt, String actorId, String actorLogin, String actorName, String actorRole,
      String action, String resource, String recordId, String recordLabel, String outcome, JsonNode payload) {}
  record Page(List<Event> events, Long nextBefore) {}

  private static final Set<String> HIDDEN_FIELDS = Set.of("mobile", "email", "imageUrl", "salesEmail", "stockEmail");
  private static final String SUMMARY = """
      id, occurred_at, actor_id, actor_login, actor_name, actor_role, action, resource, record_id, record_label, outcome
      """;
  private final JdbcTemplate db;
  private final ObjectMapper mapper;

  AuditEvents(JdbcTemplate db, ObjectMapper mapper) {
    this.db = db;
    this.mapper = mapper;
  }

  void change(Principal actor, Action action, Resource resource, String id, String label,
      Map<String, ?> before, Map<String, ?> after, Map<String, ?> details) {
    var keys = new LinkedHashSet<>(before.keySet());
    keys.addAll(after.keySet());
    var changes = new ArrayList<Change>();
    for (String key : keys) {
      Object oldValue = before.get(key), newValue = after.get(key);
      if (Objects.equals(oldValue, newValue)) continue;
      if (HIDDEN_FIELDS.contains(key)) {
        oldValue = oldValue == null ? null : "Hidden";
        newValue = newValue == null ? null : "Hidden";
      }
      changes.add(new Change(key, oldValue, newValue));
    }
    if (action != Action.UPDATE || !changes.isEmpty())
      insert(actor, action, resource, id, label, Outcome.SUCCEEDED, new Payload(changes, details));
  }

  void record(Principal actor, Action action, Resource resource, String id, String label, Map<String, ?> details) {
    insert(actor, action, resource, id, label, Outcome.SUCCEEDED, new Payload(List.of(), details));
  }

  void inventoryCount(Principal actor, String submissionId, String id, String label, Change change, Map<String, ?> details) {
    insert(actor, Action.UPDATE, Resource.INVENTORY, id, label, Outcome.SUCCEEDED,
        new Payload(List.of(change), details), submissionId);
  }

  Optional<Event> inventorySubmission(Principal actor, String submissionId) {
    return db.query("SELECT " + SUMMARY + ", CAST(payload AS TEXT) AS details FROM audit_events WHERE actor_id=? AND inventory_submission_id=?",
        (rs, index) -> event(rs, true), actor.id(), submissionId).stream().findFirst();
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void rejectedImport(Principal actor, String filename, Map<String, ?> details) {
    insert(actor, Action.IMPORT, Resource.MOBILE_IMPORT, null, filename, Outcome.FAILED, new Payload(List.of(), details));
  }

  private void insert(Principal actor, Action action, Resource resource, String id, String label, Outcome outcome, Payload payload) {
    insert(actor, action, resource, id, label, outcome, payload, null);
  }

  private void insert(Principal actor, Action action, Resource resource, String id, String label, Outcome outcome, Payload payload,
      String submissionId) {
    db.update("""
        INSERT INTO audit_events(actor_id,actor_login,actor_name,actor_role,action,resource,record_id,record_label,outcome,payload,inventory_submission_id)
        VALUES(?,?,?,?,?,?,?,?,?,CAST(? AS JSONB),?)
        """, actor.id(), actor.login(), actor.name(), actor.role(), action.name(), resource.name(), id, label, outcome.name(), json(payload), submissionId);
  }

  Page page(Filter filter, Long before, int limit) {
    if (limit < 1 || limit > 100 || (before != null && before < 1))
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid event page.");
    var rows = query(filter, before, limit + 1, false);
    if (rows.size() <= limit) return new Page(rows, null);
    return new Page(rows.subList(0, limit), rows.get(limit - 1).id());
  }

  record InventoryActivity(String actorId, String actorName, String actorLogin, String actorRole,
      long changes, long previousChanges, long transfers, long unitsSent, long previousTransfers, long previousUnitsSent,
      long promoterCounts, long catalogChanges) {}

  private static final String INVENTORY_SCOPE = " resource IN ('INVENTORY','PRODUCT','CATEGORY') AND outcome='SUCCEEDED' AND action IN ('CREATE','UPDATE','DELETE')";

  List<InventoryActivity> inventoryActivity(OffsetDateTime from, OffsetDateTime to, OffsetDateTime previousFrom) {
    class Totals {
      Event actor;
      long changes, previous, transfers, units, previousTransfers, previousUnits, counts, catalog;
    }
    var actors = new LinkedHashMap<String, Totals>();
    String sql = "SELECT " + SUMMARY + ", CAST(payload AS TEXT) AS details FROM audit_events WHERE" + INVENTORY_SCOPE
        + " AND occurred_at >= ? AND occurred_at < ? ORDER BY id DESC";
    try (var rows = db.queryForStream(sql, (rs, index) -> event(rs, true), previousFrom, to)) {
      rows.forEach(entry -> {
        var totals = actors.computeIfAbsent(entry.actorId(), id -> new Totals());
        if (totals.actor == null) totals.actor = entry;
        var details = entry.payload().path("details");
        if (OffsetDateTime.parse(entry.occurredAt()).isBefore(from)) {
          totals.previous++;
          if (details.has("unitsSent")) {
            totals.previousTransfers++;
            totals.previousUnits += details.path("unitsSent").asLong();
          }
          return;
        }
        totals.changes++;
        if (!"INVENTORY".equals(entry.resource())) totals.catalog++;
        if (details.has("unitsSent")) {
          totals.transfers++;
          totals.units += details.path("unitsSent").asLong();
        }
        if ("PROMOTER".equals(entry.actorRole()) && details.has("balance")) totals.counts++;
      });
    }
    return actors.values().stream().map(t -> new InventoryActivity(t.actor.actorId(), t.actor.actorName(),
        t.actor.actorLogin(), t.actor.actorRole(), t.changes, t.previous, t.transfers, t.units, t.previousTransfers, t.previousUnits, t.counts, t.catalog))
        .sorted(Comparator.comparingLong(InventoryActivity::changes).reversed().thenComparing(InventoryActivity::actorName)).toList();
  }

  Page inventoryPage(OffsetDateTime from, OffsetDateTime to, String actorId, String productId, Long before, int limit) {
    if (limit < 1 || limit > 100 || (before != null && before < 1))
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid event page.");
    var sql = new StringBuilder("SELECT ").append(SUMMARY).append(", CAST(payload AS TEXT) AS details FROM audit_events WHERE")
        .append(INVENTORY_SCOPE).append(" AND occurred_at >= ? AND occurred_at < ?");
    var args = new ArrayList<Object>(List.of(from, to));
    condition(sql, args, " AND actor_id=?", actorId);
    condition(sql, args, " AND record_id=? AND resource IN ('INVENTORY','PRODUCT')", productId);
    condition(sql, args, " AND id < ?", before);
    sql.append(" ORDER BY id DESC LIMIT ?");
    args.add(limit + 1);
    var rows = db.query(sql.toString(), (rs, index) -> event(rs, true), args.toArray());
    return rows.size() <= limit ? new Page(rows, null) : new Page(rows.subList(0, limit), rows.get(limit - 1).id());
  }

  Event detail(long id) {
    return db.query("SELECT " + SUMMARY + ", CAST(payload AS TEXT) AS details FROM audit_events WHERE id=?",
        (rs, index) -> event(rs, true), id).stream().findFirst()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Event not found."));
  }

  private List<Event> query(Filter filter, Long before, int limit, boolean includePayload) {
    var sql = new StringBuilder("SELECT ").append(SUMMARY);
    if (includePayload) sql.append(", CAST(payload AS TEXT) AS details");
    sql.append(" FROM audit_events WHERE 1=1");
    var args = new ArrayList<Object>();
    condition(sql, args, " AND occurred_at >= ?", filter.from());
    condition(sql, args, " AND occurred_at < ?", filter.to());
    condition(sql, args, " AND action = ?", filter.action());
    condition(sql, args, " AND resource = ?", filter.resource());
    condition(sql, args, " AND outcome = ?", filter.outcome());
    condition(sql, args, " AND id < ?", before);
    if (!filter.search().isBlank()) {
      sql.append("""
           AND POSITION(? IN LOWER(CONCAT(actor_login,' ',actor_name,' ',actor_id,' ',
             COALESCE(record_id,''),' ',COALESCE(record_label,'')))) > 0
          """);
      args.add(filter.search().toLowerCase(Locale.ROOT));
    }
    sql.append(" ORDER BY id DESC LIMIT ?");
    args.add(limit);
    return db.query(sql.toString(), (rs, index) -> event(rs, includePayload), args.toArray());
  }

  private static void condition(StringBuilder sql, List<Object> args, String clause, Object value) {
    if (value == null) return;
    sql.append(clause);
    args.add(value instanceof Enum<?> option ? option.name() : value);
  }

  private Event event(java.sql.ResultSet rs, boolean includePayload) throws java.sql.SQLException {
    return new Event(rs.getLong("id"), rs.getObject("occurred_at", OffsetDateTime.class).toInstant().toString(),
        rs.getString("actor_id"), rs.getString("actor_login"), rs.getString("actor_name"), rs.getString("actor_role"),
        rs.getString("action"), rs.getString("resource"), rs.getString("record_id"), rs.getString("record_label"),
        rs.getString("outcome"), includePayload ? readPayload(rs.getString("details")) : null);
  }

  private JsonNode readPayload(String value) {
    try {
      var node = mapper.readTree(value);
      // H2 represents a string cast to JSON as a JSON string.
      return node.isTextual() ? mapper.readTree(node.asText()) : node;
    } catch (JsonProcessingException error) {
      throw new IllegalStateException("Cannot read audit details.", error);
    }
  }

  @Transactional
  public Map<String, Object> export(Principal actor, Filter filter) {
    int max = 2500;
    var events = query(filter, null, max + 1, true);
    if (events.size() > max)
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Narrow the filters to export at most 2,500 events.");
    var csv = new StringBuilder("\uFEFF");
    csvRow(csv, "Event ID", "Occurred UTC", "Actor ID", "Actor login", "Actor name", "Actor role", "Action",
        "Resource", "Record ID", "Record label", "Outcome", "Changes", "Details");
    for (var event : events) {
      csvRow(csv, event.id(), event.occurredAt(), event.actorId(), event.actorLogin(), event.actorName(), event.actorRole(),
          event.action(), event.resource(), event.recordId(), event.recordLabel(), event.outcome(),
          event.payload().path("changes"), event.payload().path("details"));
    }
    record(actor, Action.EXPORT, Resource.AUDIT_LOG, null, "Event log CSV", Map.of("rows", events.size(), "filters", filter));
    return Map.of("csv", csv.toString(), "rows", events.size());
  }

  private static void csvRow(StringBuilder csv, Object... cells) {
    var line = new StringJoiner(",");
    for (Object cell : cells) {
      String value = Objects.toString(cell, "");
      if (value.matches("(?s)^[\\p{Cntrl}\\s\\p{Zs}]*[=+@\\-].*") || value.matches("(?s)^[\\t\\r\\n].*"))
        value = "'" + value;
      line.add("\"" + value.replace("\"", "\"\"") + "\"");
    }
    csv.append(line).append("\r\n");
  }

  static String safeFilename(String value) {
    String name = Objects.toString(value, "").replace('\\', '/');
    name = name.substring(name.lastIndexOf('/') + 1).replaceAll("\\p{Cntrl}", "").strip();
    return name.codePoints().limit(190).collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
  }

  private String json(Object object) {
    try { return mapper.writeValueAsString(object); }
    catch (JsonProcessingException error) { throw new IllegalStateException("Cannot encode audit details.", error); }
  }
}
