package com.kiosk.backend;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/admin/import")
class SalesImportController {
  private final SalesImportService service;

  SalesImportController(SalesImportService service) {
    this.service = service;
  }

  @PostMapping(value = "/sales", consumes = "multipart/form-data")
  Map<String, Integer> importSales(HttpServletRequest request, @RequestParam("files") List<MultipartFile> files) {
    Principal principal = (Principal) request.getAttribute("principal");
    if (principal == null || !AccessRoles.isAdmin(principal.role())) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Administrator access required");
    }
    try {
      return service.importBackup(CsvBackupReader.read(files));
    } catch (IllegalArgumentException | IOException error) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, error.getMessage());
    } catch (DataIntegrityViolationException error) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Import conflicts with an existing record. No changes were saved.");
    }
  }
}
