package com.kiosk.backend;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static com.kiosk.backend.AuditEvents.*;

@RestController
@RequestMapping("/api/v1/admin")
class AuditEventsController {
  private static final Set<Resource> CLIENT_REPORTS = Set.of(Resource.PRODUCT, Resource.LOCATION, Resource.SALES,
      Resource.PROMOTER, Resource.ATTENDANCE);
  private static final Set<String> REPORT_FILTERS = Set.of("search", "locationId", "promoterId", "from", "to",
      "status", "fromTime", "toTime", "promoter", "product", "minAmount", "maxAmount", "amountOrder",
      "reportFrom", "reportTo");
  private final AuditEvents events;

  AuditEventsController(AuditEvents events) { this.events = events; }

  @GetMapping("/audit-events")
  Page list(HttpServletRequest request, HttpServletResponse response, @RequestParam(required = false) OffsetDateTime from,
      @RequestParam(required = false) OffsetDateTime to, @RequestParam(required = false) Action action,
      @RequestParam(required = false) Resource resource, @RequestParam(required = false) Outcome outcome,
      @RequestParam(required = false) String search, @RequestParam(required = false) Long before,
      @RequestParam(defaultValue = "50") int limit) {
    superAdmin(request,response);
    return events.page(new Filter(from, to, action, resource, outcome, search), before, limit);
  }

  @GetMapping("/audit-events/{id}")
  Event detail(HttpServletRequest request, HttpServletResponse response, @PathVariable long id) {
    superAdmin(request,response);
    return events.detail(id);
  }

  @PostMapping("/audit-events/export")
  Map<String, Object> export(HttpServletRequest request, HttpServletResponse response, @RequestBody Filter filter) {
    return events.export(superAdmin(request,response), filter);
  }

  record Report(Resource resource, String filename, Integer rows, Map<String, String> filters) {}

  @PostMapping("/report-exports")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  void reportExport(HttpServletRequest request, @RequestBody Report body) {
    if (!(request.getAttribute("principal") instanceof Principal actor) || !AccessRoles.isStaff(actor.role()))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Administrator access required.");
    String filename = safeFilename(body.filename());
    if (body.resource() == null || !CLIENT_REPORTS.contains(body.resource()) || filename.isBlank()
        || body.rows() == null || body.rows() < 0)
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid report export.");
    if (!AccessRoles.isAdmin(actor.role()) && !(AccessRoles.PROMOTER_MANAGER.equals(actor.role()) &&
        Set.of(Resource.PROMOTER, Resource.ATTENDANCE).contains(body.resource())) &&
        !(AccessRoles.INVENTORY_MANAGER.equals(actor.role()) && body.resource() == Resource.PRODUCT))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Insufficient role.");
    var filters = new LinkedHashMap<String, String>();
    if (body.filters() != null) body.filters().forEach((key, value) -> {
      if (!REPORT_FILTERS.contains(key) || value == null || value.length() > 200 || value.indexOf(0) >= 0)
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid report filter.");
      if (!value.isBlank()) filters.put(key, value);
    });
    events.record(actor, Action.EXPORT, body.resource(), null, filename,
        Map.of("rows", body.rows(), "filters", filters, "source", "Admin browser"));
  }

  private static Principal superAdmin(HttpServletRequest request, HttpServletResponse response) {
    response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    if (request.getAttribute("principal") instanceof Principal actor && "SUPER_ADMIN".equals(actor.role())) return actor;
    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only super admins can view event history.");
  }
}
