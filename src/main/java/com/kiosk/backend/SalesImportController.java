package com.kiosk.backend;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.kiosk.backend.AuditEvents.Action.IMPORT;
import static com.kiosk.backend.AuditEvents.Resource.MOBILE_IMPORT;

@RestController
@RequestMapping("/api/v1/admin/import")
class SalesImportController {
  private final SalesImportService service;
  private final AuditEvents audit;

  SalesImportController(SalesImportService service, AuditEvents audit) {
    this.service = service;
    this.audit = audit;
  }

  @Transactional
  @PostMapping(value = "/sales", consumes = "multipart/form-data")
  Map<String, Object> importSales(HttpServletRequest request, @RequestParam("files") List<MultipartFile> files) {
    Principal principal = (Principal) request.getAttribute("principal");
    if (principal == null || !AccessRoles.isAdmin(principal.role())) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Administrator access required");
    }
    var file = files.size() == 1 ? files.get(0) : null;
    String name = file == null ? "Sales and presence CSV" : AuditEvents.safeFilename(file.getOriginalFilename());
    var details = new LinkedHashMap<String, Object>();
    details.put("fileCount", files.size());
    if (file != null) details.put("sizeBytes", file.getSize());
    try {
      var changes = new SalesImportService.Changes();
      var result = service.importBackup(CsvBackupReader.read(files), changes);
      details.put("totals", result);
      details.put("changedRecords", changes.records());
      details.put("additionalChangedRecords", changes.omitted());
      details.put("workDates", changes.workDates());
      audit.record(principal, IMPORT, MOBILE_IMPORT, null, name, details);
      var response = new LinkedHashMap<String, Object>(result);
      response.put("workDates", changes.workDates());
      return response;
    } catch (IllegalArgumentException | IOException error) {
      details.put("reason", "The CSV could not be read or contained invalid data.");
      audit.rejectedImport(principal, name, details);
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, error.getMessage());
    } catch (DataIntegrityViolationException error) {
      details.put("reason", "The CSV conflicted with existing records.");
      audit.rejectedImport(principal, name, details);
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Import conflicts with an existing record. No changes were saved.");
    } catch (ResponseStatusException error) {
      details.put("reason", "The import could not be applied.");
      details.put("statusCode", error.getStatusCode().value());
      audit.rejectedImport(principal, name, details);
      throw error;
    }
  }
}
