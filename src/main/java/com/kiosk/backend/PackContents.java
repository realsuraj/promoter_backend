package com.kiosk.backend;

import java.math.BigDecimal;
import java.util.*;

/** Validates pack contents against the current or admin-issued product catalog. */
final class PackContents {
  static int quantity(Object raw) {
    try {
      int value = new BigDecimal(Objects.toString(raw, "")).intValueExact();
      if (value < 1 || value > 1000000) throw new ArithmeticException();
      return value;
    } catch (Exception error) { throw new IllegalArgumentException("Quantity must be a whole number from 1 to 1,000,000."); }
  }

  static List<Map<String,Object>> resolve(String parentId, int packs, Object raw,
      Map<String,Map<String,Object>> catalog) {
    var parent = catalog.get(parentId);
    if (parent == null || "CHILD".equals(parent.get("role"))) throw new IllegalArgumentException("Choose an assigned parent product first.");
    var linked = catalog.values().stream().filter(product -> "CHILD".equals(product.get("role")) &&
        product.get("parentIds") instanceof List<?> ids && ids.contains(parentId)).toList();
    if (raw != null && !(raw instanceof List<?>)) throw new IllegalArgumentException("Invalid pack contents.");
    List<?> children = raw instanceof List<?> list ? list : List.of();
    if (children.size() > 5000) throw new IllegalArgumentException("Too many child products.");
    var seen = new HashSet<String>();
    var resolved = new ArrayList<Map<String,Object>>();
    long count = 0;
    for (var value : children) {
      if (!(value instanceof Map<?,?> child)) throw new IllegalArgumentException("Invalid child product.");
      String id = Objects.toString(child.get("productId"), "");
      var product = linked.stream().filter(item -> id.equals(item.get("id"))).findFirst()
          .orElseThrow(() -> new IllegalArgumentException("Select only children linked to " + parent.get("name") + "."));
      if (!seen.add(id)) throw new IllegalArgumentException("A child product appears twice in this pack.");
      int quantity = quantity(child.get("quantity"));
      count += quantity;
      resolved.add(Map.of("productId", id, "productName", product.get("name"), "sku", product.get("sku"), "quantity", quantity));
    }
    long required = ((Number)parent.getOrDefault("totalQuantity", 1)).longValue() * packs;
    if (!linked.isEmpty() && count != required) throw new IllegalArgumentException("Choose exactly " + required + " child pieces for " + parent.get("name") + ".");
    return resolved;
  }

  static Map<String,Integer> stockQuantities(List<Map<String,Object>> items) {
    var stock = new TreeMap<String,Integer>();
    for (var item : items) {
      add(stock, item);
      if (item.get("children") instanceof List<?> children) for (var child : children) add(stock, (Map<?,?>)child);
    }
    return stock;
  }
  private static void add(Map<String,Integer> stock, Map<?,?> item) {
    String id = Objects.toString(item.get("productId"), "");
    try { stock.merge(id, quantity(item.get("quantity")), Math::addExact); }
    catch (ArithmeticException error) { throw new IllegalArgumentException("Total product quantity is too large."); }
  }
}
