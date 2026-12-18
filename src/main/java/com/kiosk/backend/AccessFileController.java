package com.kiosk.backend;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/admin/promoters")
class AccessFileController {
  private final AccessFileService service;
  private final AuditEvents audit;
  AccessFileController(AccessFileService service, AuditEvents audit) { this.service = service; this.audit = audit; }
  record IssueRequest(String password, List<String> productIds) {}

  @Transactional @PostMapping("/{id}/access-file")
  Map<String, Object> issue(HttpServletRequest request, @PathVariable String id, @RequestBody IssueRequest body) {
    Principal principal = (Principal) request.getAttribute("principal");
    if (principal == null || !AccessRoles.isPromoterManager(principal.role())) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Administrator access required");
    try {
      var file = service.issue(id, body.password(), body.productIds());
      audit.record(principal, AuditEvents.Action.EXPORT, AuditEvents.Resource.LOGIN_CSV, id, "Promoter login CSV",
          Map.of("promoterId", id, "productCount", body.productIds().size(), "productIds", body.productIds()));
      return file;
    } catch (IllegalArgumentException error) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, error.getMessage());
    }
  }
}
