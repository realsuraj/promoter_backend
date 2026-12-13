package com.kiosk.backend;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/admin/promoters")
class AccessFileController {
  private final AccessFileService service;
  AccessFileController(AccessFileService service) { this.service = service; }
  record IssueRequest(String password, List<String> productIds) {}

  @PostMapping("/{id}/access-file")
  Map<String, Object> issue(HttpServletRequest request, @PathVariable String id, @RequestBody IssueRequest body) {
    Principal principal = (Principal) request.getAttribute("principal");
    if (principal == null || !AccessRoles.isAdmin(principal.role())) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Administrator access required");
    try {
      return service.issue(id, body.password(), body.productIds());
    } catch (IllegalArgumentException error) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, error.getMessage());
    }
  }
}
