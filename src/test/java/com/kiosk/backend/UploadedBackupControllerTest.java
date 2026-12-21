package com.kiosk.backend;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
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
  private final MockMultipartFile dump = new MockMultipartFile("archive", "database.dump", "application/octet-stream", new byte[]{1});

  @Test void pagePresentsOneRestoreFormWithNativeDumpSelection() throws Exception {
    when(tokens.backupDownloadUser("session")).thenReturn(owner);
    api.perform(get(UploadedBackupController.PATH).cookie(session))
        .andExpect(status().isOk())
        .andExpect(content().string(containsString("Restore database")))
        .andExpect(content().string(containsString("Type RESTORE")))
        .andExpect(content().string(containsString("accept=\".dump,.zip,.sql\"")))
        .andExpect(content().string(containsString("type=\"submit\" disabled")))
        .andExpect(content().string(not(containsString("Save database backup"))));
    verify(restoration,never()).restore(any(),any());
  }

  @Test void restoreRequiresSuperAdminCsrfAndTypedConfirmation() throws Exception {
    when(tokens.backupDownloadUser("session")).thenReturn(new Principal("admin","admin","ADMIN","Admin",null));
    api.perform(multipart(UploadedBackupController.RESTORE_PATH).file(dump).cookie(session)
        .param("csrf",csrf()).param("confirmation","RESTORE"))
        .andExpect(status().isForbidden());
    when(tokens.backupDownloadUser("session")).thenReturn(owner);
    api.perform(multipart(UploadedBackupController.RESTORE_PATH).file(dump).cookie(session)
        .param("csrf","wrong").param("confirmation","RESTORE"))
        .andExpect(status().isForbidden());
    api.perform(multipart(UploadedBackupController.RESTORE_PATH).file(dump).cookie(session)
        .param("csrf",csrf()).param("confirmation","yes"))
        .andExpect(status().isBadRequest());
    verify(restoration,never()).restore(any(),any());
  }

  @Test void successfulRestoreClearsSessionAndShowsRecoveryZip() throws Exception {
    when(tokens.backupDownloadUser("session")).thenReturn(owner);
    when(restoration.restore(owner,dump)).thenReturn(new UploadedBackupRestore.Result("database.dump","before-restore.zip","restored-owner"));
    api.perform(multipart(UploadedBackupController.RESTORE_PATH).file(dump).cookie(session)
        .param("csrf",csrf()).param("confirmation","RESTORE"))
        .andExpect(status().isOk()).andExpect(content().string(containsString("Backup restored successfully")))
        .andExpect(content().string(containsString("before-restore.zip")))
        .andExpect(header().string("Set-Cookie",containsString("Max-Age=0")));
    verify(restoration).restore(owner,dump);
  }

  private static String csrf() throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest("backup-upload:session".getBytes(StandardCharsets.UTF_8)));
  }
}
