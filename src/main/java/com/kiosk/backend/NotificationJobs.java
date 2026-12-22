package com.kiosk.backend;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

import static com.kiosk.backend.NotificationSettingsController.preferences;

@Component
class NotificationJobs {
  private static final Logger LOG = LoggerFactory.getLogger(NotificationJobs.class);
  private static final String ZONE = "Asia/Kolkata";
  private static final ZoneId IST = ZoneId.of(ZONE);
  private static final LocalTime REPORT_TIME = LocalTime.of(8, 0);
  private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("d MMM uuuu", Locale.ENGLISH);
  private final JdbcTemplate db;
  private final NotificationMail mail;
  private final TransactionTemplate transaction;

  NotificationJobs(JdbcTemplate db, NotificationMail mail, PlatformTransactionManager transactions) {
    this.db = db;
    this.mail = mail;
    this.transaction = new TransactionTemplate(transactions);
  }

  enum Frequency {
    DAILY, WEEKLY, MONTHLY;

    Period latest(LocalDate reportDay) {
      return switch (this) {
        case DAILY -> new Period(reportDay.minusDays(1), reportDay);
        case WEEKLY -> {
          LocalDate monday = reportDay.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
          yield new Period(monday.minusWeeks(1), monday);
        }
        case MONTHLY -> {
          LocalDate first = reportDay.withDayOfMonth(1);
          yield new Period(first.minusMonths(1), first);
        }
      };
    }

    boolean enabled(NotificationSettingsController.Preferences settings) {
      return switch (this) {
        case DAILY -> settings.dailySales();
        case WEEKLY -> settings.weeklySales();
        case MONTHLY -> settings.monthlySales();
      };
    }
  }

  record Period(LocalDate start, LocalDate end) {
    String label() {
      return start.plusDays(1).equals(end) ? DATE.format(start) : DATE.format(start) + " to " + DATE.format(end.minusDays(1));
    }
  }

  record StockKey(String locationId, String productId, String area) {
    Object[] parameters() { return new Object[]{locationId, productId, area}; }
  }

  record LowStock(StockKey key, String location, String product, String sku, String unit, long available, int minimum) {}

  @Scheduled(cron = "0 */15 * * * *", zone = ZONE)
  void deliver() {
    if (!BackupRestoreGate.tryBackgroundWork()) return;
    try { deliver(ZonedDateTime.now(IST)); }
    finally { BackupRestoreGate.finishBackgroundWork(); }
  }

  void deliver(ZonedDateTime now) {
    if (!mail.configured()) return;
    now = now.withZoneSameInstant(IST);
    LocalDate reportDay = now.toLocalTime().isBefore(REPORT_TIME) ? now.toLocalDate().minusDays(1) : now.toLocalDate();
    for (var frequency : Frequency.values()) {
      run(frequency.name(), () -> sales(frequency, frequency.latest(reportDay)));
    }
    run("low stock", this::stock);
  }

  private void run(String job, Runnable work) {
    try {
      transaction.executeWithoutResult(status -> work.run());
    } catch (RuntimeException failure) {
      LOG.warn("Notification job {} failed ({}). It will retry on the next check.", job, failure.getMessage());
    }
  }

  private void sales(Frequency frequency, Period period) {
    var settings = preferences(db, true);
    if (!frequency.enabled(settings)) return;
    var delivered = db.query("SELECT period_end FROM notification_sales_periods WHERE frequency=?",
        (row, index) -> row.getObject("period_end", LocalDate.class), frequency.name());
    if (!delivered.isEmpty() && !period.end().isAfter(delivered.get(0))) return;
    String title = switch (frequency) {
      case DAILY -> "Daily sales report";
      case WEEKLY -> "Weekly sales report";
      case MONTHLY -> "Monthly sales report";
    };
    mail.send(settings.salesEmail(), title + " | " + period.label(), salesBody(title, period));
    if (delivered.isEmpty()) {
      db.update("INSERT INTO notification_sales_periods(frequency,period_end) VALUES(?,?)", frequency.name(), period.end());
    } else {
      db.update("UPDATE notification_sales_periods SET period_end=? WHERE frequency=?", period.end(), frequency.name());
    }
  }

  private String salesBody(String title, Period period) {
    var rows = db.queryForList("""
        WITH confirmed AS (
          SELECT id,location_id,total_amount FROM sales
          WHERE status='CONFIRMED' AND deleted_at IS NULL AND created_at>=? AND created_at<?
        ), item_totals AS (
          SELECT i.sale_id,SUM(i.quantity) AS units FROM sale_items i JOIN confirmed c ON c.id=i.sale_id
          GROUP BY i.sale_id
        )
        SELECT COALESCE(l.name,'Unassigned location') AS location,COUNT(*) AS orders,
               COALESCE(SUM(i.units),0) AS units,SUM(c.total_amount) AS revenue
        FROM confirmed c LEFT JOIN item_totals i ON i.sale_id=c.id LEFT JOIN locations l ON l.id=c.location_id
        GROUP BY l.id,l.name ORDER BY l.name,l.id
        """, utc(period.start()), utc(period.end()));
    long orders = 0;
    long units = 0;
    var revenue = BigDecimal.ZERO.setScale(2);
    var breakdown = new StringBuilder();
    for (var row : rows) {
      long locationOrders = ((Number) row.get("orders")).longValue();
      long locationUnits = ((Number) row.get("units")).longValue();
      var locationRevenue = (BigDecimal) row.get("revenue");
      orders += locationOrders;
      units += locationUnits;
      revenue = revenue.add(locationRevenue);
      breakdown.append("\n%s | Orders %d | Items %d | INR %s".formatted(
          row.get("location"), locationOrders, locationUnits, locationRevenue.toPlainString()));
    }
    return """
        %s for %s (IST)

        Confirmed orders: %d
        Items sold: %d
        Sales revenue: INR %s
        """.formatted(title, period.label(), orders, units, revenue.toPlainString())
        + (rows.isEmpty() ? "" : "\nSales by location" + breakdown + "\n");
  }

  private static LocalDateTime utc(LocalDate date) {
    return date.atStartOfDay(IST).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
  }

  private void stock() {
    var settings = preferences(db, true);
    if (!settings.stockAlerts()) return;
    var low = lowStock();
    var previous = new HashSet<>(db.query("SELECT location_id,product_id,area FROM notification_low_stock",
        (row, index) -> new StockKey(row.getString("location_id"), row.getString("product_id"), row.getString("area"))));
    var newlyLow = low.stream().filter(balance -> !previous.remove(balance.key())).toList();
    if (!newlyLow.isEmpty()) {
      var body = new StringBuilder("These stock balances are at or below their minimum:\n");
      for (var balance : newlyLow) {
        String area = switch (balance.key().area()) {
          case "KIOSK" -> "Kiosk";
          case "BACK_OFFICE" -> "Back office";
          default -> "Total (kiosk + back office)";
        };
        body.append("\n%s | %s | %s (%s) | %d %s available, minimum %d\n".formatted(
            balance.location(), area, balance.product(), balance.sku(), balance.available(), balance.unit(), balance.minimum()));
      }
      String count = newlyLow.size() == 1 ? "1 balance" : newlyLow.size() + " balances";
      mail.send(settings.stockEmail(), "Low stock alert | " + count, body.toString());
      db.batchUpdate("INSERT INTO notification_low_stock(location_id,product_id,area) VALUES(?,?,?)",
          newlyLow.stream().map(balance -> balance.key().parameters()).toList());
    }
    if (!previous.isEmpty()) {
      db.batchUpdate("DELETE FROM notification_low_stock WHERE location_id=? AND product_id=? AND area=?",
          previous.stream().map(StockKey::parameters).toList());
    }
  }

  private List<LowStock> lowStock() {
    return db.query("""
        WITH tracked AS (
          SELECT l.id AS location_id,l.name AS location,p.id AS product_id,p.name AS product,p.sku,p.product_role,
                 COALESCE(km.minimum_stock,p.minimum_stock) AS minimum_stock,
                 COALESCE(bm.minimum_stock,p.back_office_minimum_stock) AS back_office_minimum_stock,
                 p.total_minimum_stock,p.units_per_carton
          FROM products p CROSS JOIN locations l
          LEFT JOIN product_location_stock_minimums km ON km.product_id=p.id AND km.location_id=l.id AND km.area='KIOSK'
          LEFT JOIN product_location_stock_minimums bm ON bm.product_id=p.id AND bm.location_id=l.id AND bm.area='BACK_OFFICE'
          WHERE p.status='Active'
            AND (COALESCE(km.minimum_stock,p.minimum_stock)>0 OR COALESCE(bm.minimum_stock,p.back_office_minimum_stock)>0 OR p.total_minimum_stock>0)
            AND (p.available_at_all_locations OR EXISTS (
              SELECT 1 FROM product_available_locations a WHERE a.product_id=p.id AND a.location_id=l.id
            ))
        ), stock AS (
          SELECT t.*, CAST(k.stock AS BIGINT) AS kiosk_units,
                 CAST(COALESCE(b.cartons,0) AS BIGINT)*COALESCE(t.units_per_carton,0)+COALESCE(b.pcs,0) AS office_units
          FROM tracked t
          LEFT JOIN product_location_stock k ON k.product_id=t.product_id AND k.location_id=t.location_id
          LEFT JOIN back_office_location_stock b ON b.product_id=t.product_id AND b.location_id=t.location_id
        ), balances AS (
          SELECT t.*, 'KIOSK' AS area,t.minimum_stock AS minimum,kiosk_units AS available FROM stock t
          WHERE t.minimum_stock>0
          UNION ALL
          SELECT t.*, 'BACK_OFFICE' AS area,t.back_office_minimum_stock AS minimum,office_units AS available FROM stock t
          WHERE t.back_office_minimum_stock>0 AND (t.units_per_carton>0 OR t.product_role='CHILD')
          UNION ALL
          SELECT t.*, 'TOTAL' AS area,t.total_minimum_stock AS minimum,kiosk_units+office_units AS available FROM stock t
          WHERE t.total_minimum_stock>0
        )
        SELECT * FROM balances WHERE available<=minimum ORDER BY location,area,product,product_id
        """, (row, index) -> new LowStock(new StockKey(row.getString("location_id"), row.getString("product_id"),
          row.getString("area")), row.getString("location"), row.getString("product"), row.getString("sku"),
          "CHILD".equals(row.getString("product_role")) ? "minis" : "units", row.getLong("available"), row.getInt("minimum")));
  }
}
