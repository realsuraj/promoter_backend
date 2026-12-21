package com.kiosk.backend;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class BackupControllerTest {
  private final BackupService backups = mock(BackupService.class);
  private final TokenService tokens = mock(TokenService.class);
  private final Principal superAdmin = new Principal("owner", "owner", "SUPER_ADMIN", "Owner", null);
  private final String backupPath = "/api/v1/admin/backup";
  private final String downloadPath = "/api/v1/auth/admin/backup-download/{id}";
  private final MockMvc api = MockMvcBuilders
      .standaloneSetup(new BackupController(backups, tokens, mock(AuditEvents.class))).build();

  @Test
  void exposesStatusAndStartRoutesForSuperAdmin() throws Exception {
    var id = UUID.randomUUID();
    var running = new BackupService.Status(id, BackupService.State.RUNNING, null, null);
    when(backups.start(superAdmin.id())).thenReturn(running);
    when(backups.status(superAdmin.id())).thenReturn(running);

    api.perform(post(backupPath).requestAttr("principal", superAdmin))
        .andExpect(status().isAccepted())
        .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
        .andExpect(jsonPath("$.id").value(id.toString()));
    api.perform(get(backupPath).requestAttr("principal", superAdmin))
        .andExpect(status().isOk())
        .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
        .andExpect(jsonPath("$.state").value("RUNNING"));
  }

  @Test
  void rejectsRegularAdminsBeforeAccessingBackups() throws Exception {
    var admin = new Principal("admin", "admin", "ADMIN", "Administrator", null);
    when(tokens.backupDownloadUser("admin-session")).thenReturn(admin);

    api.perform(get(backupPath).requestAttr("principal", admin)).andExpect(status().isForbidden());
    api.perform(post(backupPath).requestAttr("principal", admin)).andExpect(status().isForbidden());
    api.perform(get(downloadPath, UUID.randomUUID())
        .cookie(new Cookie(AdminSessionController.COOKIE, "admin-session")))
        .andExpect(status().isForbidden());
    verifyNoInteractions(backups);
  }

  @Test
  void streamsDownloadToSuperAdminWithSessionCookie() throws Exception {
    var id = UUID.randomUUID();
    var bytes = new byte[] {1, 2, 3};
    when(tokens.backupDownloadUser("owner-session")).thenReturn(superAdmin);
    when(backups.open(superAdmin.id(), id))
        .thenReturn(new BackupService.Download(new ByteArrayInputStream(bytes), "backup.dump", bytes.length));

    api.perform(get(downloadPath, id).cookie(new Cookie(AdminSessionController.COOKIE, "owner-session")))
        .andExpect(status().isOk())
        .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"backup.dump\""))
        .andExpect(content().contentType("application/octet-stream"))
        .andExpect(content().bytes(bytes));
    verify(backups).release();
  }
}
