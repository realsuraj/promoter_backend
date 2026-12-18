package com.kiosk.backend;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.HexFormat;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class UploadedBackupControllerTest {
  private final TokenService tokens = mock(TokenService.class);
  private final UploadedBackup backups = mock(UploadedBackup.class);
  private final UploadedBackupRestore restoration = mock(UploadedBackupRestore.class);
  private final MockMvc api = MockMvcBuilders.standaloneSetup(new UploadedBackupController(tokens,backups,restoration)).build();
  private final Principal owner = new Principal("owner","owner","SUPER_ADMIN","Owner",null);
  private final Cookie session = new Cookie(AdminSessionController.COOKIE,"session");
  private final OffsetDateTime uploadedAt = OffsetDateTime.parse("2026-12-18T10:00:00Z");

  @Test void uploadPageSeparatesSavingFromExplicitRestore() throws Exception {
    when(tokens.backupDownloadUser("session")).thenReturn(owner);
    when(backups.info()).thenReturn(new UploadedBackup.Info("example.zip",uploadedAt));
    api.perform(get(UploadedBackupController.PATH).param("saved","true").cookie(session))
        .andExpect(status().isOk()).andExpect(content().string(containsString("Backup ZIP saved successfully")))
        .andExpect(content().string(containsString("Restore Backup")))
        .andExpect(content().string(containsString("Type RESTORE")))
        .andExpect(content().string(containsString("Save backup ZIP")));
    verify(restoration,never()).restore(any(),any());
  }

  @Test void restoreRequiresSuperAdminCsrfAndTypedConfirmation() throws Exception {
    when(tokens.backupDownloadUser("session")).thenReturn(new Principal("admin","admin","ADMIN","Admin",null));
    api.perform(post(UploadedBackupController.RESTORE_PATH).cookie(session).contentType("application/x-www-form-urlencoded")
        .param("csrf",csrf()).param("confirmation","RESTORE").param("uploadedAt",uploadedAt.toString()))
        .andExpect(status().isForbidden());
    when(tokens.backupDownloadUser("session")).thenReturn(owner);
    api.perform(post(UploadedBackupController.RESTORE_PATH).cookie(session).contentType("application/x-www-form-urlencoded")
        .param("csrf","wrong").param("confirmation","RESTORE").param("uploadedAt",uploadedAt.toString()))
        .andExpect(status().isForbidden());
    api.perform(post(UploadedBackupController.RESTORE_PATH).cookie(session).contentType("application/x-www-form-urlencoded")
        .param("csrf",csrf()).param("confirmation","yes").param("uploadedAt",uploadedAt.toString()))
        .andExpect(status().isBadRequest());
    verify(restoration,never()).restore(any(),any());
  }

  @Test void successfulRestoreClearsSessionAndShowsRecoveryZip() throws Exception {
    when(tokens.backupDownloadUser("session")).thenReturn(owner);
    when(restoration.restore(owner,uploadedAt)).thenReturn(new UploadedBackupRestore.Result("example.zip","before-restore.zip","restored-owner"));
    api.perform(post(UploadedBackupController.RESTORE_PATH).cookie(session).contentType("application/x-www-form-urlencoded")
        .param("csrf",csrf()).param("confirmation","RESTORE").param("uploadedAt",uploadedAt.toString()))
        .andExpect(status().isOk()).andExpect(content().string(containsString("Backup restored successfully")))
        .andExpect(content().string(containsString("before-restore.zip")))
        .andExpect(header().string("Set-Cookie",containsString("Max-Age=0")));
    verify(restoration).restore(owner,uploadedAt);
  }

  private static String csrf() throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest("backup-upload:session".getBytes(StandardCharsets.UTF_8)));
  }
}
