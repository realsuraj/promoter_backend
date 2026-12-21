package com.kiosk.backend;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.*;
import java.util.*;

@RestController
@RequestMapping("/api/v1/admin")
class InventoryReconciliationController {
  private final JdbcTemplate db;
  private static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");

  InventoryReconciliationController(JdbcTemplate db) { this.db = db; }

  record Tally(int expected, int physical, int variance, String actor, OffsetDateTime at) {}
  record Row(String productId, String name, String sku, long opening, long inward, long salesOutward,
      long reversals, long adjustments, long expectedClosing, long tallyAdjustment, long systemClosing,
      long unexplainedDifference, long countEvents, long countVariances, Tally latestTally, boolean recorded) {}
  record EarlierSale(String productId, String name, String sku, long units, long pieces) {}
  record Report(LocalDate date, LocalDate from, LocalDate to, OffsetDateTime trackingStartedAt, boolean available,
      boolean partial, List<Row> rows, List<EarlierSale> earlierSales) {}
  record Closing(String locationId, String productId, int stock) {}

  @GetMapping("/kiosk-stock-closing")
  List<Closing> closing(HttpServletRequest request, @RequestParam LocalDate date) {
    if (!(request.getAttribute("principal") instanceof Principal actor) || !AccessRoles.isInventoryManager(actor.role()))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Inventory manager access required.");
    if (date.isAfter(LocalDate.now(ZONE)))
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Choose today or an earlier date.");
    return db.query("""
        SELECT location_id,product_id,closing_stock FROM (
          SELECT location_id,product_id,closing_stock,
            ROW_NUMBER() OVER(PARTITION BY location_id,product_id ORDER BY business_date DESC) AS rn
          FROM kiosk_daily_stock WHERE business_date<=?
        ) balances WHERE rn=1
        """,(rs,i) -> new Closing(rs.getString(1),rs.getString(2),rs.getInt(3)),date);
  }

  @GetMapping("/inventory-management/reconciliation")
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  Report report(HttpServletRequest request, @RequestParam(required = false) LocalDate date,
      @RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to, @RequestParam String locationId) {
    if (!(request.getAttribute("principal") instanceof Principal actor) || !"SUPER_ADMIN".equals(actor.role()))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Only the super admin can view inventory reconciliation.");
    return buildReport(date,from,to,locationId);
  }

  @GetMapping("/inventory-dashboard/reconciliation")
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  Report managerReport(HttpServletRequest request, @RequestParam(required = false) LocalDate date,
      @RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to, @RequestParam String locationId) {
    if (!(request.getAttribute("principal") instanceof Principal actor) || !AccessRoles.isInventoryManager(actor.role()))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Inventory manager access required.");
    return buildReport(date,from,to,locationId);
  }

  private Report buildReport(LocalDate date, LocalDate from, LocalDate to, String locationId) {
    var now = OffsetDateTime.now(ZONE);
    // Support deployed clients which still request a single date.
    if (date != null && from == null && to == null) {
      from = date;
      to = date;
    } else if (date != null || from == null || to == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Provide both from and to dates.");
    }
    if (to.isBefore(from) || to.isAfter(now.toLocalDate()))
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Choose an ordered date range ending today or earlier.");
    LocalDate singleDate = from.equals(to) ? from : null;
    if (db.queryForObject("SELECT COUNT(*) FROM locations WHERE id=?", Integer.class, locationId) == 0)
      throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Location not found.");
    var started = db.queryForObject("SELECT started_at FROM kiosk_inventory_tracking WHERE id=1", OffsetDateTime.class);
    var start = from.atStartOfDay(ZONE).toOffsetDateTime();
    var end = to.plusDays(1).atStartOfDay(ZONE).toOffsetDateTime();
    boolean partial = start.isBefore(started);
    var earlier = partial ? earlierSales(locationId,start,end.isBefore(started) ? end : started) : List.<EarlierSale>of();
    if (!end.isAfter(started)) return new Report(singleDate,from,to,started,false,false,List.of(),earlier);
    var opening = partial ? baseline(locationId) : dailyBalances(locationId, from.minusDays(1));
    var closing = to.equals(now.toLocalDate()) ? currentBalances(locationId) : dailyBalances(locationId,to);

    var movements = new HashMap<String, Map<String,Long>>();
    var countEvents = new HashMap<String,Long>();
    var countVariances = new HashMap<String,Long>();
    db.query("""
        SELECT product_id,movement_kind AS kind,SUM(delta) AS delta,COUNT(*) AS entries,
               SUM(CASE WHEN delta<>0 THEN 1 ELSE 0 END) AS nonzero_entries
        FROM (
          SELECT product_id,delta,
            CASE WHEN kind='ADJUSTMENT' AND delta>0 THEN 'INWARD' ELSE kind END AS movement_kind
          FROM kiosk_inventory_movements
          WHERE location_id=? AND kind <> 'OPENING' AND occurred_at >= ? AND occurred_at < ?
        ) AS classified
        GROUP BY product_id,movement_kind
        """, rs -> {
      String productId = rs.getString("product_id"), kind = rs.getString("kind");
      movements.computeIfAbsent(productId, ignored -> new HashMap<>()).put(kind,rs.getLong("delta"));
      if ("COUNT".equals(kind)) {
        countEvents.put(productId,rs.getLong("entries"));
        countVariances.put(productId,rs.getLong("nonzero_entries"));
      }
    }, locationId, partial ? started : start,end);
    var tallies = new HashMap<String,Tally>();
    db.query("""
        SELECT product_id,expected_count,physical_count,actor_login,occurred_at FROM (
          SELECT product_id,expected_count,physical_count,actor_login,occurred_at,
                 ROW_NUMBER() OVER(PARTITION BY product_id ORDER BY occurred_at DESC,id DESC) AS rn
          FROM kiosk_inventory_movements WHERE location_id=? AND kind='COUNT' AND occurred_at >= ? AND occurred_at < ?
        ) AS counts WHERE rn=1
        """, rs -> {
      int expected = rs.getInt("expected_count"), physical = rs.getInt("physical_count");
      tallies.put(rs.getString("product_id"),new Tally(expected,physical,physical-expected,rs.getString("actor_login"),rs.getObject("occurred_at",OffsetDateTime.class)));
    }, locationId,partial ? started : start,end);
    var catalog = new LinkedHashMap<String,Map<String,Object>>();
    db.queryForList("""
        SELECT id,name,sku,product_role FROM products p WHERE p.available_at_all_locations OR EXISTS (
          SELECT 1 FROM product_available_locations a WHERE a.product_id=p.id AND a.location_id=?)
        ORDER BY name,id
        """,locationId).forEach(product -> catalog.put(product.get("id").toString(),product));
    var ids = new LinkedHashSet<>(catalog.keySet());
    ids.addAll(opening.keySet()); ids.addAll(closing.keySet()); ids.addAll(movements.keySet());
    // Include historical products that are no longer available at the selected kiosk.
    for (var product : db.queryForList("SELECT id,name,sku,product_role FROM products")) {
      String id = product.get("id").toString();
      if (ids.contains(id)) catalog.putIfAbsent(id, product);
    }
    var rows = new ArrayList<Row>();
    for (var id : ids) {
      var product = catalog.getOrDefault(id,Map.of("name",id,"sku",""));
      var changes = movements.getOrDefault(id,Map.of());
      long initial = opening.getOrDefault(id,0L), inward = changes.getOrDefault("INWARD",0L),
          sales = -changes.getOrDefault("SALE",0L), reversals = changes.getOrDefault("SALE_REVERSAL",0L),
          adjustments = changes.getOrDefault("ADJUSTMENT",0L), count = changes.getOrDefault("COUNT",0L);
      long expected = initial + inward - sales + reversals + adjustments;
      long actual = closing.getOrDefault(id,0L);
      rows.add(new Row(id,product.get("name").toString(),product.get("sku").toString(),initial,inward,sales,reversals,
          adjustments,expected,count,actual,actual-expected-count,countEvents.getOrDefault(id,0L),countVariances.getOrDefault(id,0L),tallies.get(id),
          closing.containsKey(id) || opening.containsKey(id) || movements.containsKey(id)));
    }
    rows.sort(Comparator.<Row,Boolean>comparing(row -> !"CHILD".equals(
        catalog.getOrDefault(row.productId(),Map.of()).get("product_role")))
        .thenComparing(Row::name).thenComparing(Row::productId));
    return new Report(singleDate,from,to,started,true,partial,rows,earlier);
  }

  // Sale dates are UTC timestamps without offsets. A late import can be posted
  // after the baseline, so these figures never participate in stock arithmetic.
  private List<EarlierSale> earlierSales(String location, OffsetDateTime start, OffsetDateTime end) {
    var items = new PackSalesService(db).confirmedItems(location,
        start.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime(),end.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime());
    var totals = new TreeMap<String,EarlierSale>();
    for (var order : items.values()) for (var item : order) {
      addSale(totals,item,false);
      if (item.get("children") instanceof List<?> children)
        for (var child : children) if (child instanceof Map<?,?> piece) addSale(totals,piece,true);
    }
    return totals.values().stream().sorted(Comparator.<EarlierSale,Boolean>comparing(row -> row.pieces() == 0)
        .thenComparing(EarlierSale::name)).toList();
  }

  private static void addSale(Map<String,EarlierSale> totals, Map<?,?> item, boolean child) {
    var id = Objects.toString(item.get("productId"),"");
    var previous = totals.getOrDefault(id,new EarlierSale(id,Objects.toString(item.get("productName"),id),
        Objects.toString(item.get("sku"),""),0,0));
    long qty = ((Number)item.get("quantity")).longValue();
    totals.put(id,new EarlierSale(id,previous.name(),previous.sku(),
        previous.units() + (child ? 0 : qty),previous.pieces() + (child ? qty : 0)));
  }

  private Map<String,Long> baseline(String location) {
    return balances("SELECT product_id,delta AS balance FROM kiosk_inventory_movements WHERE location_id=? AND kind='OPENING'", location);
  }
  private Map<String,Long> dailyBalances(String location, LocalDate cutoff) {
    return balances("""
        SELECT product_id,balance FROM (
          SELECT product_id,closing_stock AS balance,ROW_NUMBER() OVER(PARTITION BY product_id ORDER BY business_date DESC) AS rn
          FROM kiosk_daily_stock WHERE location_id=? AND business_date <= ?
        ) AS balances WHERE rn=1
        """, location,cutoff);
  }
  private Map<String,Long> currentBalances(String location) {
    return balances("SELECT product_id,stock AS balance FROM product_location_stock WHERE location_id=?",location);
  }
  private Map<String,Long> balances(String sql, Object... args) {
    var result = new HashMap<String,Long>();
    db.query(sql, rs -> { result.put(rs.getString("product_id"),rs.getLong("balance")); }, args);
    return result;
  }
}
