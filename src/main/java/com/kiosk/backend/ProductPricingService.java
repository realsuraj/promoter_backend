package com.kiosk.backend;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.util.*;

/** Parent products own a price and unit count; child products can belong to many parents. */
final class ProductPricingService {
  private final JdbcTemplate database;
  ProductPricingService(JdbcTemplate database) { this.database = database; }

  List<Map<String,Object>> mobileCatalog(String location, List<String> selected) {
    var products = database.queryForList("""
        SELECT p.id,p.name,p.sku,p.image_url AS "imageUrl",p.price AS "sellingPrice",
          p.product_role AS role,p.total_quantity AS "totalQuantity",p.price,p.status,
          COALESCE(s.stock,0) AS "availableQuantity"
        FROM products p LEFT JOIN product_location_stock s ON s.product_id=p.id AND s.location_id=?
        WHERE p.status='Active' AND p.product_type='SALE' ORDER BY LOWER(p.name),p.id
        """, location);
    attachOptions(products);
    Set<String> included = new HashSet<>();
    if (selected == null) products.forEach(product -> included.add(product.get("id").toString()));
    else {
      for (String id : selected) {
        var product = products.stream().filter(item -> id.equals(item.get("id"))).findFirst()
            .orElseThrow(() -> invalid("One of the selected products is no longer active."));
        included.add(id);
      }
      // A child belongs to one or more parent packs. Include those packs so the
      // offline catalog remains sellable, then include every child in each pack.
      for (var product : products) if ("CHILD".equals(product.get("role")) && included.contains(product.get("id"))) {
        for (Object parentId : (List<?>)product.get("parentIds")) included.add(parentId.toString());
      }
      for (var product : products) if ("CHILD".equals(product.get("role")) &&
          ((List<?>)product.get("parentIds")).stream().anyMatch(included::contains)) included.add(product.get("id").toString());
    }
    return products.stream().filter(product -> included.contains(product.get("id"))).map(product -> {
      var result = new LinkedHashMap<>(product);
      result.put("parentIds", ((List<?>)product.get("parentIds")).stream().filter(included::contains).toList());
      result.remove("parents"); result.remove("pricingOptions");
      return (Map<String,Object>)result;
    }).toList();
  }

  static void migrateParentLinks(JdbcTemplate db) {
    if (!db.queryForList("SELECT name FROM app_initialization WHERE name='parent-child-products'").isEmpty()) return;
    db.update("UPDATE products SET product_role=CASE WHEN pricing_mode='DEPENDENT' THEN 'CHILD' ELSE 'PARENT' END");
    // Preserve links from the earlier category-pricing configuration, if it was used.
    db.update("""
        INSERT INTO product_pricing_options(product_id,source_product_id,minimum_quantity)
        SELECT p.id,c.price_product_id,c.minimum_quantity FROM products p
        JOIN product_categories c ON c.id=p.category_id
        JOIN products parent ON parent.id=c.price_product_id
        WHERE p.product_role='CHILD' AND parent.product_role='PARENT' AND p.id<>parent.id
        ON CONFLICT(product_id,source_product_id) DO NOTHING
        """);
    db.update("""
        UPDATE products p SET total_quantity=(SELECT MIN(o.minimum_quantity) FROM product_pricing_options o
          WHERE o.source_product_id=p.id HAVING MIN(o.minimum_quantity)=MAX(o.minimum_quantity))
        WHERE p.product_role='PARENT' AND EXISTS (SELECT 1 FROM product_pricing_options o WHERE o.source_product_id=p.id
          GROUP BY o.source_product_id HAVING MIN(o.minimum_quantity)=MAX(o.minimum_quantity))
        """);
    db.update("UPDATE product_categories SET price_product_id=NULL WHERE price_product_id IS NOT NULL");
    db.update("INSERT INTO app_initialization(name) VALUES('parent-child-products') ON CONFLICT(name) DO NOTHING");
  }

  void attachOptions(List<Map<String,Object>> products) {
    var links = database.queryForList("""
        SELECT o.product_id AS "childId",p.id,p.name,p.sku,p.image_url AS "imageUrl",
          p.price AS "totalPrice",p.total_quantity AS "totalQuantity",p.status
        FROM product_pricing_options o JOIN products p ON p.id=o.source_product_id ORDER BY LOWER(p.name),p.id
        """);
    for (var product : products) {
      var parents = links.stream().filter(link -> product.get("id").equals(link.get("childId"))).map(link -> {
        var parent = new LinkedHashMap<>(link); parent.remove("childId"); return parent;
      }).toList();
      product.put("parents", parents);
      product.put("parentIds", parents.stream().map(parent -> parent.get("id")).toList());
      product.put("totalPrice", "PARENT".equals(product.get("role")) ? product.get("price") : null);
      product.put("pricingOptions", parents.stream().map(parent -> Map.of(
          "sourceProductId",parent.get("id"),"sourceProductName",parent.get("name"),
          "sourceSku",parent.get("sku"),"packPrice",parent.get("totalPrice"),
          "minimumQuantity",parent.get("totalQuantity"),"sourceStatus",parent.get("status"))).toList());
    }
  }

  // Invoked inside the admin controller transaction.
  void save(String productId, Map<String,Object> changes, boolean create) {
    var product = new HashMap<String,Object>();
    if (!create) {
      var existing = database.queryForList("""
          SELECT sku,name,image_url AS "imageUrl",category,category_id AS "categoryId",
            price,total_quantity AS "totalQuantity",product_role AS "role",product_type AS "productType",status
          FROM products WHERE id=? FOR UPDATE
          """, productId);
      if (existing.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Product not found.");
      product.putAll(existing.get(0));
      product.put("parentIds",database.queryForList(
          "SELECT source_product_id FROM product_pricing_options WHERE product_id=?",String.class,productId));
    }
    product.putAll(changes);
    String role = Objects.toString(product.getOrDefault("role",
        "DEPENDENT".equals(product.get("pricingMode")) ? "CHILD" : "PARENT"));
    String name = Objects.toString(product.get("name"),"").trim();
    String sku = Objects.toString(product.get("sku"),"").trim();
    if (sku.isBlank()) sku = "PRD-" + UUID.randomUUID().toString().replace("-","").substring(0,12).toUpperCase(Locale.ROOT);
    String status = Objects.toString(product.getOrDefault("status","Active"));
    String type = Objects.toString(product.getOrDefault("productType","SALE"));
    if (!Set.of("PARENT","CHILD").contains(role)) throw invalid("Choose Parent or Child.");
    if (name.isBlank() || name.length()>160 || sku.length()>80) throw invalid("Enter a product name of up to 160 characters.");
    if (!Set.of("Active","Inactive").contains(status) || !Set.of("SALE","PACKAGING").contains(type))
      throw invalid("Invalid product status or type.");
    String image = Objects.toString(product.get("imageUrl"),"").trim();
    if (!image.isBlank()) {
      try {
        var uri=URI.create(image);
        if (!Set.of("https","http").contains(Objects.toString(uri.getScheme(),"").toLowerCase(Locale.ROOT)) || uri.getHost()==null) throw new IllegalArgumentException();
      } catch (Exception error) { throw invalid("Use a valid HTTPS image URL."); }
    }

    BigDecimal price=BigDecimal.ZERO;
    int quantity=1;
    if (role.equals("PARENT")) {
      try {
        Object raw=changes.containsKey("totalPrice") ? changes.get("totalPrice") : product.getOrDefault("price",0);
        price=new BigDecimal(Objects.toString(raw,"")).setScale(2,RoundingMode.UNNECESSARY);
        if (price.signum()<=0 || price.compareTo(new BigDecimal("9999999999.99"))>0) throw new ArithmeticException();
      } catch (Exception error) { throw invalid("Parent total price must be positive with up to two decimal places."); }
      try {
        quantity=new BigDecimal(Objects.toString(product.getOrDefault("totalQuantity",1))).intValueExact();
        if (quantity<1 || quantity>1000000) throw new ArithmeticException();
      } catch (Exception error) { throw invalid("Parent total quantity must be a whole number from 1 to 1,000,000."); }
    }

    var children=database.queryForList("""
        SELECT p.status FROM product_pricing_options o JOIN products p ON p.id=o.product_id WHERE o.source_product_id=?
        """,productId);
    if (role.equals("CHILD") && !children.isEmpty())
      throw invalid("This parent has linked children. Remove those links before converting it to a child.");
    if (!status.equals("Active") && children.stream().anyMatch(child -> "Active".equals(child.get("status"))))
      throw invalid("This parent has active children. Keep it active or deactivate those children first.");

    var parentIds=new ArrayList<String>();
    if (role.equals("CHILD")) {
      Object raw=product.get("parentIds");
      if (!(raw instanceof List<?> requested)) throw invalid("Choose a valid list of parent products.");
      var seen=new HashSet<String>();
      for (var value:requested) {
        String parentId=Objects.toString(value,"");
        if (parentId.equals(productId) || !seen.add(parentId)) throw invalid("Choose different parent products. A child cannot be its own parent.");
        var found=database.queryForList("SELECT name,product_role,price,total_quantity,status FROM products WHERE id=? FOR UPDATE",parentId);
        if (found.isEmpty() || !"PARENT".equals(found.get(0).get("product_role"))) throw invalid("Select existing Parent products only.");
        var parent=found.get(0);
        if (((Number)parent.get("price")).doubleValue()<=0 || ((Number)parent.get("total_quantity")).intValue()<1)
          throw invalid("Set total price and total quantity on "+parent.get("name")+" first.");
        if (status.equals("Active") && !"Active".equals(parent.get("status")))
          throw invalid("Activate "+parent.get("name")+" before linking this active child.");
        parentIds.add(parentId);
      }
    }

    // Categories remain optional grouping metadata; they do not decide parent/child prices.
    Object categoryId=product.get("categoryId");
    Object categoryName=product.get("category");
    if (categoryId!=null && !categoryId.toString().isBlank()) {
      var category=new CategoryMasterService(database).resolve(categoryId,categoryName);
      categoryId=category.get("id"); categoryName=category.get("name");
    } else { categoryId=null; }

    try {
      if (create) database.update("""
          INSERT INTO products(id,sku,name,image_url,category,category_id,price,total_quantity,product_role,stock,status,product_type,pricing_mode)
          VALUES(?,?,?,?,?,?,?,?,?,0,?,?,?)
          """,productId,sku,name,image,categoryName,categoryId,price,quantity,role,status,type,role.equals("CHILD")?"DEPENDENT":"FIXED");
      else database.update("""
          UPDATE products SET sku=?,name=?,image_url=?,category=?,category_id=?,price=?,total_quantity=?,product_role=?,status=?,product_type=?,pricing_mode=? WHERE id=?
          """,sku,name,image,categoryName,categoryId,price,quantity,role,status,type,role.equals("CHILD")?"DEPENDENT":"FIXED",productId);
    } catch (DuplicateKeyException error) { throw new ResponseStatusException(HttpStatus.CONFLICT,"SKU already exists."); }
    database.update("DELETE FROM product_pricing_options WHERE product_id=?",productId);
    for (String parentId:parentIds) database.update("""
        INSERT INTO product_pricing_options(product_id,source_product_id,minimum_quantity)
        SELECT ?,id,total_quantity FROM products WHERE id=?
        """,productId,parentId);
    if (role.equals("PARENT")) database.update("UPDATE product_pricing_options SET minimum_quantity=? WHERE source_product_id=?",quantity,productId);
  }

  void assertCanDelete(String productId) {
    if (!database.queryForList("SELECT id FROM sale_items WHERE children_json LIKE ? LIMIT 1", "%\"productId\":\""+productId+"\"%").isEmpty())
      throw new ResponseStatusException(HttpStatus.CONFLICT,"This child has pack sales history. Set it inactive instead.");
    if (!database.queryForList("SELECT product_id FROM product_pricing_options WHERE source_product_id=? LIMIT 1",productId).isEmpty())
      throw new ResponseStatusException(HttpStatus.CONFLICT,"This parent has linked children. Remove those links or delete the children first.");
  }
  private static ResponseStatusException invalid(String message) { return new ResponseStatusException(HttpStatus.BAD_REQUEST,message); }
}
