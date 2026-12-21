package com.kiosk.backend;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.*;

/** Applies a manual correction inside the same transaction as inventory and audit changes. */
final class SaleEdits {
  private static final BigDecimal MAX_AMOUNT = new BigDecimal("9999999999.99");
  private final JdbcTemplate db;
  private final AuditEvents audit;

  SaleEdits(JdbcTemplate db,AuditEvents audit) {
    this.db=db;
    this.audit=audit;
  }

  record Draft(BigDecimal editVersion,String orderNumber,String promoterId,String locationId,String createdAt,
               String status,BigDecimal totalAmount,List<Item> items) {}
  record Item(String itemId,String productId,BigDecimal quantity,BigDecimal unitPrice,List<Child> children) {}
  record Child(String productId,BigDecimal quantity) {}
  private record StockKey(String productId,String locationId) {}

  void save(Principal actor,String saleId,Draft draft) {
    var sales=db.queryForList("""
        SELECT transaction_id AS "orderNumber",promoter_id AS "promoterId",location_id AS "locationId",
               created_at AS "createdAt",total_amount AS "totalAmount",status,edit_version AS "editVersion"
        FROM sales WHERE id=? AND deleted_at IS NULL FOR UPDATE
        """,saleId);
    if(sales.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Sale not found.");
    var before=sales.get(0);
    if(draft.editVersion()==null || draft.editVersion().compareTo(new BigDecimal(before.remove("editVersion").toString()))!=0)
      throw conflict("This sale was edited after you opened it. Refresh the sales list and reopen the sale.");
    String order=Objects.toString(draft.orderNumber(),"").strip();
    if(order.isEmpty() || order.length()>80) throw invalid("Enter an order number of 1 to 80 characters.");
    String promoter=draft.promoterId();
    if(promoter==null || db.queryForList("SELECT id FROM promoters WHERE id=?",String.class,promoter).isEmpty())
      throw invalid("Choose an existing promoter.");
    String location=draft.locationId();
    if(location!=null && db.queryForList("SELECT id FROM locations WHERE id=?",String.class,location).isEmpty())
      throw invalid("Choose an existing kiosk.");
    String status=draft.status();
    if(status==null || !Set.of("CONFIRMED","REJECTED","REQUIRES_REVIEW").contains(status))
      throw invalid("Choose Confirmed, Rejected, or Requires review.");
    LocalDateTime timestamp=utcTime(draft.createdAt());
    before.put("createdAt",((java.sql.Timestamp)before.get("createdAt")).toLocalDateTime().toInstant(ZoneOffset.UTC).toString());

    var service=new PackSalesService(db);
    var oldItems=service.historyItems(saleId);
    var newItems=resolveItems(draft.items(),oldItems,location);
    BigDecimal subtotal=newItems.stream().map(item -> (BigDecimal)item.get("totalAmount"))
        .reduce(BigDecimal.ZERO,BigDecimal::add);
    amount(subtotal,"Item subtotal");
    BigDecimal total=amount(draft.totalAmount()==null ? subtotal : draft.totalAmount(),"Sale total");
    before.put("items",oldItems);
    var after=new LinkedHashMap<String,Object>();
    after.put("orderNumber",order);
    after.put("promoterId",promoter);
    after.put("locationId",location);
    after.put("createdAt",timestamp.toInstant(ZoneOffset.UTC).toString());
    after.put("totalAmount",total);
    after.put("status",status);
    after.put("items",newItems);
    if(before.equals(after)) return;

    var stock=reconcileStock(before,after,oldItems,newItems);
    try {
      db.update("""
          UPDATE sales SET transaction_id=?,original_promoter_id=COALESCE(original_promoter_id,promoter_id),
            promoter_id=?,location_id=?,created_at=?,total_amount=?,status=?,edit_version=edit_version+1
          WHERE id=?
          """,order,promoter,location,timestamp,total,status,saleId);
    } catch (DuplicateKeyException duplicate) {
      throw conflict("Another sale already uses this order number.");
    }
    if(!oldItems.equals(newItems)) {
      db.update("DELETE FROM sale_items WHERE sale_id=?",saleId);
      for(var item:newItems) db.update("""
          INSERT INTO sale_items(id,sale_id,product_id,product_name,sku,quantity,unit_price,children_json)
          VALUES(?,?,?,?,?,?,?,?)
          """,item.get("itemId"),saleId,item.get("productId"),item.get("productName"),item.get("sku"),
          item.get("quantity"),item.get("unitPrice"),service.json(item.get("children")));
    }
    audit.change(actor,AuditEvents.Action.UPDATE,AuditEvents.Resource.SALES,saleId,order,before,after,
        stock.isEmpty() ? Map.of() : Map.of("stockChanges",stock));
  }

  private List<Map<String,Object>> resolveItems(List<Item> requested,List<Map<String,Object>> original,String location) {
    if(requested==null || requested.size()>50 || (requested.isEmpty() && !original.isEmpty()))
      throw invalid("Enter 1 to 50 product lines.");
    var previous=new HashMap<Object,Map<String,Object>>();
    original.forEach(item -> previous.put(item.get("itemId"),item));
    var used=new HashSet<String>();
    Map<String,Map<String,Object>> catalog=null;
    var resolved=new ArrayList<Map<String,Object>>();
    for(var item:requested) {
      if(item==null || item.productId()==null || item.children()==null || item.children().size()>5000)
        throw invalid("Enter a product and valid pack contents.");
      String itemId=item.itemId()==null ? UUID.randomUUID().toString() : item.itemId();
      var previousItem=previous.get(itemId);
      if(!used.add(itemId) || (item.itemId()!=null && previousItem==null)) throw invalid("Invalid sale line.");
      int quantity=PackContents.quantity(item.quantity());
      BigDecimal price=amount(item.unitPrice(),"Unit price");
      var childRequest=new ArrayList<Map<String,Object>>();
      var quantities=new HashMap<String,Integer>();
      for(var child:item.children()) {
        if(child==null || child.productId()==null) throw invalid("Choose a child product.");
        int pieces=PackContents.quantity(child.quantity());
        if(quantities.putIfAbsent(child.productId(),pieces)!=null)
          throw invalid("Combine quantities for the same child product.");
        childRequest.add(Map.of("productId",child.productId(),"quantity",pieces));
      }
      var line=previousItem==null ? new LinkedHashMap<String,Object>() : new LinkedHashMap<>(previousItem);
      var recordedChildren=previousItem!=null && item.productId().equals(previousItem.get("productId"))
          ? recordedPack(previousItem,quantity,quantities) : null;
      if(recordedChildren!=null) {
        line.put("children",recordedChildren);
      } else {
        if(location==null) throw invalid("Choose a kiosk before changing product quantities or pack contents.");
        if(catalog==null) {
          catalog=new HashMap<>();
          for(var product:new ProductPricingService(db).mobileCatalog(location,null))
            catalog.put(product.get("id").toString(),product);
        }
        var children=PackContents.resolve(item.productId(),quantity,childRequest,catalog);
        var product=catalog.get(item.productId());
        if(previousItem==null || !item.productId().equals(previousItem.get("productId"))) {
          line.put("productName",product.get("name"));
          line.put("sku",product.get("sku"));
        }
        line.put("children",children);
      }
      line.put("itemId",itemId);
      line.put("productId",item.productId());
      line.put("quantity",quantity);
      line.put("unitPrice",price);
      line.put("totalAmount",price.multiply(BigDecimal.valueOf(quantity)));
      resolved.add(line);
    }
    resolved.sort(Comparator.comparing(item -> item.get("itemId").toString()));
    return resolved;
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String,Object>> recordedPack(Map<String,Object> previous,int quantity,Map<String,Integer> requested) {
    var children=(List<Map<String,Object>>)previous.get("children");
    var prior=new LinkedHashMap<String,Integer>();
    for(var child:children)
      prior.merge(child.get("productId").toString(),PackContents.quantity(child.get("quantity")),Math::addExact);
    int priorQuantity=((Number)previous.get("quantity")).intValue();
    if(priorQuantity==quantity && prior.equals(requested)) return children;
    long priorPieces=prior.values().stream().mapToLong(Integer::longValue).sum();
    long pieces=requested.values().stream().mapToLong(Integer::longValue).sum();
    if(prior.size()!=children.size() || !prior.keySet().containsAll(requested.keySet()) || priorPieces%priorQuantity!=0
        || pieces!=priorPieces/priorQuantity*quantity) return null;
    var revised=new ArrayList<Map<String,Object>>();
    for(var child:children) {
      Integer count=requested.get(child.get("productId"));
      if(count==null) continue;
      var copy=new LinkedHashMap<>(child);
      copy.put("quantity",count);
      revised.add(copy);
    }
    return revised;
  }

  private List<Map<String,Object>> reconcileStock(Map<String,Object> before,Map<String,Object> after,
      List<Map<String,Object>> oldItems,List<Map<String,Object>> newItems) {
    boolean wasConfirmed="CONFIRMED".equals(before.get("status"));
    boolean isConfirmed="CONFIRMED".equals(after.get("status"));
    String oldLocation=(String)before.get("locationId"),newLocation=(String)after.get("locationId");
    if(!wasConfirmed && !isConfirmed) return List.of();
    var oldStock=wasConfirmed ? PackContents.stockQuantities(oldItems) : Map.<String,Integer>of();
    var newStock=isConfirmed ? PackContents.stockQuantities(newItems) : Map.<String,Integer>of();
    if(wasConfirmed && isConfirmed && Objects.equals(oldLocation,newLocation) && oldStock.equals(newStock))
      return List.of();
    if(wasConfirmed && (oldLocation==null || oldStock.isEmpty()))
      throw conflict("This confirmed sale has no recorded kiosk or items. Its original stock must be reconciled before changing inventory.");
    if(isConfirmed && (newLocation==null || newStock.isEmpty()))
      throw invalid("A confirmed sale needs a kiosk and at least one product line.");

    var deltas=new TreeMap<StockKey,Integer>(Comparator.comparing(StockKey::productId).thenComparing(StockKey::locationId));
    oldStock.forEach((product,quantity) -> deltas.put(new StockKey(product,oldLocation),quantity));
    newStock.forEach((product,quantity) -> deltas.merge(new StockKey(product,newLocation),-quantity,Integer::sum));
    var changes=new ArrayList<Map<String,Object>>();
    deltas.forEach((key,delta) -> {
      if(delta==0) return;
      if(delta>0) {
        if(db.queryForList("SELECT id FROM products WHERE id=?",String.class,key.productId()).isEmpty())
          throw conflict("A product from the original sale no longer exists. Reconcile its stock before editing.");
        db.update("""
            INSERT INTO product_location_stock(product_id,location_id,stock) VALUES(?,?,0)
            ON CONFLICT DO NOTHING
            """,key.productId(),key.locationId());
      }
      if(db.update("""
          UPDATE product_location_stock SET stock=stock+? WHERE product_id=? AND location_id=?
            AND CAST(stock AS BIGINT)+? BETWEEN 0 AND 2147483647
          """,delta,key.productId(),key.locationId(),delta)!=1)
        throw conflict(delta<0 ? "Insufficient kiosk stock for a product in this correction."
            : "Restoring stock would exceed the kiosk stock limit.");
      InventoryMovements.record(db,key.productId(),key.locationId(),
          delta>0 ? InventoryMovements.Kind.SALE_REVERSAL : InventoryMovements.Kind.SALE,delta);
      changes.add(Map.of("productId",key.productId(),"locationId",key.locationId(),"quantityChange",delta));
    });
    return changes;
  }

  private static BigDecimal amount(BigDecimal value,String field) {
    try {
      if(value!=null && value.signum()>=0 && value.compareTo(MAX_AMOUNT)<=0)
        return value.setScale(2,RoundingMode.UNNECESSARY);
    } catch (ArithmeticException ignored) { }
    throw invalid(field+" must be between 0 and 9,999,999,999.99 with up to two decimal places.");
  }

  private static LocalDateTime utcTime(String value) {
    try {
      var timestamp=OffsetDateTime.parse(Objects.toString(value,"")).withOffsetSameInstant(ZoneOffset.UTC)
          .toLocalDateTime().truncatedTo(ChronoUnit.MILLIS);
      if(timestamp.getYear()>=1 && timestamp.getYear()<=9999) return timestamp;
    } catch (java.time.DateTimeException ignored) { }
    throw invalid("Enter a valid sale date and time.");
  }

  private static ResponseStatusException invalid(String message) {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST,message);
  }

  private static ResponseStatusException conflict(String message) {
    return new ResponseStatusException(HttpStatus.CONFLICT,message);
  }
}
