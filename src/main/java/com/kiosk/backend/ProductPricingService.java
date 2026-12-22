package com.kiosk.backend;

import org.springframework.dao.DataIntegrityViolationException;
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
  static final String CATALOG_ORDER =
      " ORDER BY CASE WHEN p.product_role='CHILD' THEN 0 ELSE 1 END,LOWER(p.name),p.id";
  static final String AVAILABLE_AT_LOCATION = """
      (p.available_at_all_locations OR EXISTS (
        SELECT 1 FROM product_available_locations a WHERE a.product_id=p.id AND a.location_id=?
      ))
      """;
  private final JdbcTemplate database;
  ProductPricingService(JdbcTemplate database) { this.database = database; }

  List<Map<String,Object>> mobileCatalog(String location, List<String> selected) {
    var products = database.queryForList("""
        SELECT p.id,p.name,p.sku,p.image_url AS "imageUrl",p.price AS "sellingPrice",
          p.product_role AS role,p.total_quantity AS "totalQuantity",p.price,p.status,
          COALESCE(s.stock,0) AS "availableQuantity",
          EXISTS (SELECT 1 FROM product_parents link JOIN products child ON child.id=link.child_id
            WHERE link.parent_id=p.id AND child.status='Active' AND child.product_type='SALE') AS "requiresChildren"
        FROM products p LEFT JOIN product_location_stock s ON s.product_id=p.id AND s.location_id=?
        WHERE p.status='Active' AND p.product_type='SALE' AND
        """ + AVAILABLE_AT_LOCATION + CATALOG_ORDER, location, location);
    attachOptions(products);
    var parentsWithLocalChildren = new HashSet<>();
    for (var product : products) parentsWithLocalChildren.addAll((List<?>)product.get("parentIds"));
    // A pack with configured children cannot become a standalone item at a location without those children.
    products.removeIf(product -> Boolean.TRUE.equals(product.remove("requiresChildren")) &&
        !parentsWithLocalChildren.contains(product.get("id")));
    Set<String> included = new HashSet<>();
    if (selected == null) products.forEach(product -> included.add(product.get("id").toString()));
    else {
      for (String id : selected) {
        var product = products.stream().filter(item -> id.equals(item.get("id"))).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("One of the selected products is unavailable at this location."));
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
      result.remove("parents");
      return (Map<String,Object>)result;
    }).toList();
  }

  static void requireAvailableAt(JdbcTemplate database, String productId, String locationId) {
    if (!Boolean.TRUE.equals(database.queryForObject("SELECT " + AVAILABLE_AT_LOCATION + " FROM products p WHERE p.id=?",
        Boolean.class, locationId, productId))) {
      throw new ResponseStatusException(HttpStatus.CONFLICT,"This product is not assigned to the selected location.");
    }
  }

  void attachOptions(List<Map<String,Object>> products) {
    var links = database.queryForList("""
        SELECT o.child_id AS "childId",p.id,p.name,p.sku,p.image_url AS "imageUrl",
          p.price AS "totalPrice",p.total_quantity AS "totalQuantity",p.status
        FROM product_parents o JOIN products p ON p.id=o.parent_id ORDER BY LOWER(p.name),p.id
        """);
    for (var product : products) {
      var parents = links.stream().filter(link -> product.get("id").equals(link.get("childId"))).map(link -> {
        var parent = new LinkedHashMap<>(link); parent.remove("childId"); return parent;
      }).toList();
      product.put("parents", parents);
      product.put("parentIds", parents.stream().map(parent -> parent.get("id")).toList());
      product.put("totalPrice", "PARENT".equals(product.get("role")) ? product.get("price") : null);
    }
  }

  // Invoked inside the admin controller transaction.
  void save(String productId, Map<String,Object> changes, boolean create) {
    var product = new HashMap<String,Object>();
    if (!create) {
      var existing = database.queryForList("""
          SELECT sku,name,image_url AS "imageUrl",category_id AS "categoryId",
            price,total_quantity AS "totalQuantity",product_role AS "role",product_type AS "productType",status,
            units_per_carton AS "unitsPerBox"
          FROM products WHERE id=? FOR UPDATE
          """, productId);
      if (existing.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Product not found.");
      product.putAll(existing.get(0));
      product.put("parentIds",database.queryForList(
          "SELECT parent_id FROM product_parents WHERE child_id=?",String.class,productId));
    }
    Integer unitsPerBox = (Integer) product.get("unitsPerBox");
    if (unitsPerBox == null) unitsPerBox = optionalBoxSize(changes.get("unitsPerBox"));
    boolean wasChild = "CHILD".equals(product.get("role"));
    product.putAll(changes);
    String role = Objects.toString(product.getOrDefault("role", "PARENT"));
    String name = Objects.toString(product.get("name"),"").trim();
    String sku = Objects.toString(product.get("sku"),"").trim();
    if (sku.isBlank()) sku = "PRD-" + UUID.randomUUID().toString().replace("-","").substring(0,12).toUpperCase(Locale.ROOT);
    String status = Objects.toString(product.getOrDefault("status","Active"));
    String type = Objects.toString(product.getOrDefault("productType","SALE"));
    if (!Set.of("PARENT","CHILD").contains(role)) throw invalid("Choose Parent or Child.");
    if (wasChild && "PARENT".equals(role) && Boolean.TRUE.equals(database.queryForObject("""
        SELECT EXISTS(SELECT 1 FROM back_office_location_stock WHERE product_id=? AND pcs>0)
        """, Boolean.class, productId))) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Reconcile the piece count before changing this product to a parent.");
    }
    if (name.isBlank() || name.length()>160 || sku.length()>80) throw invalid("Enter a product name of up to 160 characters.");
    if (!Set.of("Active","Inactive").contains(status) || !Set.of("SALE","PACKAGING").contains(type))
      throw invalid("Invalid product status or type.");
    Set<String> locationIds = create ? selectedLocations(changes.get("locationIds")) : Set.of();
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
        SELECT p.status FROM product_parents o JOIN products p ON p.id=o.child_id WHERE o.parent_id=?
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
    if (categoryId != null && !categoryId.toString().isBlank())
      categoryId = new CategoryMasterService(database).resolve(categoryId).get("id");
    else categoryId = null;

    try {
      if (create) database.update("""
          INSERT INTO products(id,sku,name,image_url,category_id,price,total_quantity,product_role,status,product_type,
            units_per_carton,available_at_all_locations)
          VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
          """,productId,sku,name,image,categoryId,price,quantity,role,status,type,unitsPerBox,locationIds.isEmpty());
      else database.update("""
          UPDATE products SET sku=?,name=?,image_url=?,category_id=?,price=?,total_quantity=?,product_role=?,status=?,
            product_type=?,units_per_carton=? WHERE id=?
          """,sku,name,image,categoryId,price,quantity,role,status,type,unitsPerBox,productId);
    } catch (DuplicateKeyException error) { throw new ResponseStatusException(HttpStatus.CONFLICT,"SKU already exists."); }
    for (String locationId : locationIds) {
      try {
        database.update("INSERT INTO product_available_locations(product_id,location_id) VALUES(?,?)", productId, locationId);
      } catch (DataIntegrityViolationException error) {
        throw invalid("Choose product locations from the current Locations list.");
      }
    }
    database.update("DELETE FROM product_parents WHERE child_id=?",productId);
    for (String parentId : parentIds)
      database.update("INSERT INTO product_parents(child_id,parent_id) VALUES(?,?)", productId, parentId);
  }

  private Set<String> selectedLocations(Object raw) {
    if (raw == null) return Set.of();
    if (!(raw instanceof List<?> requested) || requested.isEmpty()) throw invalid("Choose at least one location.");
    var distinct = new LinkedHashSet<String>();
    for (var value : requested) {
      if (!(value instanceof String id) || id.isBlank() || id.length()>80 || !distinct.add(id) ||
          database.queryForList("SELECT id FROM locations WHERE id=?", String.class, id).isEmpty()) {
        throw invalid("Choose distinct product locations from the current Locations list.");
      }
    }
    return distinct;
  }

  private static Integer optionalBoxSize(Object raw) {
    if (raw == null) return null;
    if (raw instanceof Number number) {
      try {
        int size = new BigDecimal(number.toString()).intValueExact();
        if (size > 0) return size;
      } catch (ArithmeticException | NumberFormatException ignored) {
        // Reject fractions and values outside the database integer range.
      }
    }
    throw invalid("Units per carton must be a whole number from 1 to 2,147,483,647.");
  }

  void assertCanDelete(String productId) {
    if (!database.queryForList("SELECT id FROM sale_items WHERE children_json LIKE ? LIMIT 1", "%\"productId\":\""+productId+"\"%").isEmpty())
      throw new ResponseStatusException(HttpStatus.CONFLICT,"This child has pack sales history. Set it inactive instead.");
    if (!database.queryForList("SELECT child_id FROM product_parents WHERE parent_id=? LIMIT 1",productId).isEmpty())
      throw new ResponseStatusException(HttpStatus.CONFLICT,"This parent has linked children. Remove those links or delete the children first.");
  }
  private static ResponseStatusException invalid(String message) { return new ResponseStatusException(HttpStatus.BAD_REQUEST,message); }
}
