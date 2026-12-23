package com.kiosk.backend;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

final class PackSalesService {
  private final JdbcTemplate db;
  private final ObjectMapper mapper = new ObjectMapper();
  PackSalesService(JdbcTemplate db) { this.db = db; }

  private static final String HISTORY = """
      SELECT i.sale_id,i.id AS "itemId",i.product_id AS "productId",i.product_name AS "productName",i.sku,i.quantity,
             i.unit_price AS "unitPrice",i.quantity*i.unit_price AS "totalAmount",i.children_json
      FROM sale_items i
      """;

  List<Map<String,Object>> historyItems(String saleId) {
    return groupItems(db.queryForList(HISTORY + " WHERE i.sale_id=? ORDER BY i.id",saleId)).getOrDefault(saleId,List.of());
  }

  Map<String,List<Map<String,Object>>> visibleItems(String promoterId) {
    String query = HISTORY + " JOIN sales s ON s.id=i.sale_id WHERE s.deleted_at IS NULL";
    return groupItems(promoterId == null ? db.queryForList(query+" ORDER BY i.id")
        : db.queryForList(query+" AND s.promoter_id=? ORDER BY i.id",promoterId));
  }

  Map<String,List<Map<String,Object>>> confirmedItems(String location, LocalDateTime startUtc, LocalDateTime endUtc) {
    return groupItems(db.queryForList(HISTORY + """
        JOIN sales s ON s.id=i.sale_id
        WHERE s.location_id=? AND s.status='CONFIRMED' AND s.deleted_at IS NULL
          AND s.created_at>=? AND s.created_at<?
        ORDER BY s.created_at,s.id,i.id
        """,location,startUtc,endUtc));
  }

  private Map<String,List<Map<String,Object>>> groupItems(List<Map<String,Object>> items) {
    var result = new HashMap<String,List<Map<String,Object>>>();
    for (var item : items) {
      try { item.put("children",mapper.readValue(Objects.toString(item.remove("children_json"),"[]"),List.class)); }
      catch (JsonProcessingException error) { throw new IllegalStateException("Invalid stored pack contents.",error); }
      result.computeIfAbsent(item.remove("sale_id").toString(), key -> new ArrayList<>()).add(item);
    }
    return result;
  }

  Map<String,Object> create(String promoterId, String key, Map<String,Object> body) {
    if (key != null) {
      var existing = db.queryForList("SELECT transaction_id,COALESCE(original_promoter_id,promoter_id) AS promoter_id FROM sales WHERE idempotency_key=?", key);
      if (!existing.isEmpty()) {
        if (!promoterId.equals(existing.get(0).get("promoter_id"))) throw new ResponseStatusException(HttpStatus.CONFLICT,"Sale ID belongs to another promoter.");
        return Map.of("transactionId",existing.get(0).get("transaction_id"));
      }
    }
    LocalDateTime createdAt = LocalDateTime.now(ZoneOffset.UTC);
    if (body.get("createdAt") instanceof String timestamp) {
      try {
        createdAt = LocalDateTime.ofInstant(java.time.Instant.parse(timestamp), ZoneOffset.UTC);
      } catch (java.time.format.DateTimeParseException error) {
        throw new IllegalArgumentException("Invalid sale date.");
      }
      if (createdAt.isAfter(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(5)))
        throw new IllegalArgumentException("Sale date cannot be in the future.");
    }
    String location = Objects.toString(db.queryForMap("SELECT location_id FROM promoters WHERE id=?",promoterId).get("location_id"), "");
    if (location.isBlank()) throw new IllegalArgumentException("Assign a kiosk before recording sales.");
    if (!(body.get("items") instanceof List<?> items) || items.isEmpty() || items.size()>50) throw new IllegalArgumentException("A sale must contain 1 to 50 parents.");
    var catalog = new HashMap<String,Map<String,Object>>();
    new ProductPricingService(db).mobileCatalog(location,null).forEach(product -> catalog.put(product.get("id").toString(),product));
    var resolved = new ArrayList<Map<String,Object>>();
    var seen = new HashSet<String>();
    BigDecimal total = BigDecimal.ZERO;
    for (var value : items) {
      if (!(value instanceof Map<?,?> item)) throw new IllegalArgumentException("Invalid sale item.");
      String id = Objects.toString(item.get("productId"), "");
      if (!seen.add(id)) throw new IllegalArgumentException("Combine quantities for the same parent.");
      int quantity = PackContents.quantity(item.get("quantity"));
      var children = PackContents.resolve(id,quantity,item.get("children"),catalog);
      var parent = catalog.get(id);
      BigDecimal price = new BigDecimal(parent.get("sellingPrice").toString());
      if (price.signum()<=0) throw new IllegalArgumentException("Set a selling price before recording this parent.");
      BigDecimal amount = price.multiply(BigDecimal.valueOf(quantity));
      total = total.add(amount);
      resolved.add(Map.of("productId",id,"productName",parent.get("name"),"sku",parent.get("sku"),"quantity",quantity,"unitPrice",price,"totalAmount",amount,"children",children));
    }
    if (total.compareTo(new BigDecimal("9999999999.99"))>0) throw new IllegalArgumentException("Sale total is too large.");
    for (var entry : PackContents.stockQuantities(resolved).entrySet()) {
      if (db.update("UPDATE product_location_stock SET stock=stock-? WHERE product_id=? AND location_id=? AND stock>=?",entry.getValue(),entry.getKey(),location,entry.getValue())!=1)
        throw new ResponseStatusException(HttpStatus.CONFLICT,"Insufficient stock for " + catalog.get(entry.getKey()).get("name") + " at this kiosk.");
      InventoryMovements.record(db, entry.getKey(), location, InventoryMovements.Kind.SALE, -entry.getValue());
    }
    String saleId=UUID.randomUUID().toString(), transactionId="SALE-"+UUID.randomUUID().toString().substring(0,8).toUpperCase();
    db.update("INSERT INTO sales(id,transaction_id,promoter_id,created_at,total_amount,status,idempotency_key,location_id) VALUES(?,?,?,?,?,?,?,?)",saleId,transactionId,promoterId,createdAt,total,"CONFIRMED",key,location);
    for (var item : resolved) db.update("INSERT INTO sale_items(id,sale_id,product_id,product_name,sku,quantity,unit_price,children_json) VALUES(?,?,?,?,?,?,?,?)",
        UUID.randomUUID().toString(),saleId,item.get("productId"),item.get("productName"),item.get("sku"),item.get("quantity"),item.get("unitPrice"),json(item.get("children")));
    return Map.of("transactionId",transactionId,"totalAmount",total,"status","CONFIRMED");
  }
  String json(Object value) {
    try { return mapper.writeValueAsString(value); }
    catch (JsonProcessingException error) { throw new IllegalArgumentException("Invalid pack contents."); }
  }
}
