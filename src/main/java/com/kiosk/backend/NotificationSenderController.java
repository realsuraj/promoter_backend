package com.kiosk.backend;

import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.MessagingException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.kiosk.backend.NotificationSettingsController.requireSuperAdmin;

@RestController
@RequestMapping("/api/v1/admin/settings/notifications/sender")
class NotificationSenderController {
  private static final Set<String> PROVIDERS = Set.of("SERVER_SMTP", "GMAIL", "GOOGLE_WORKSPACE");
  private final JdbcTemplate db;
  private final NotificationMail mail;
  private final NotificationCredentials credentials;
  private final AuditEvents audit;

  NotificationSenderController(JdbcTemplate db, NotificationMail mail, NotificationCredentials credentials, AuditEvents audit) {
    this.db = db;
    this.mail = mail;
    this.credentials = credentials;
    this.audit = audit;
  }

  record SenderSettings(String provider, String email, boolean configured, int revision) {
    Map<String, ?> auditFields() { return Map.of("provider", provider, "email", email, "configured", configured); }
  }
  record Update(String provider, String email, String appPassword, Integer revision) {}

  @GetMapping
  SenderSettings read(HttpServletRequest request, HttpServletResponse response) {
    requireSuperAdmin(request);
    response.setHeader("Cache-Control", "no-store");
    return view(mail.sender());
  }

  @PutMapping
  @Transactional
  SenderSettings update(HttpServletRequest request, HttpServletResponse response, @RequestBody Update update) {
    var actor = requireSuperAdmin(request);
    response.setHeader("Cache-Control", "no-store");
    var provider = Objects.toString(update.provider(), "");
    if (!PROVIDERS.contains(provider) || update.revision() == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose an email provider and provide the settings revision.");
    }
    var previous = mail.sender();
    if (update.revision() != previous.revision()) throw stale();
    boolean useServer = provider.equals("SERVER_SMTP");
    var email = useServer ? "" : Objects.toString(update.email(), "").strip();
    var password = useServer ? "" : Objects.toString(update.appPassword(), "").replaceAll("\\s", "");
    boolean unchanged = provider.equals(previous.provider()) && email.equals(previous.email());
    if (unchanged && password.isEmpty()) return view(previous);

    String encrypted = "";
    if (!useServer) {
      if (!NotificationMail.validAddress(email)) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Enter a valid sender email address.");
      }
      if (!password.matches("[A-Za-z0-9]{16}")) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Enter the 16-character Google app password for this mailbox.");
      }
      try {
        mail.verifyGoogle(email, password);
      } catch (AuthenticationFailedException failure) {
        throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Google rejected the sign-in. Check the sender address, app password, and account policy.");
      } catch (MessagingException failure) {
        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Unable to connect to Google SMTP. Try again shortly.");
      }
      encrypted = credentials.encrypt(email, password);
    }

    int changed = db.update("""
        UPDATE notification_sender SET provider=?,email=?,encrypted_password=?,revision=revision+1
        WHERE id=1 AND revision=?
        """, provider, email, encrypted, previous.revision());
    if (changed != 1) throw stale();
    var result = view(new NotificationMail.Sender(provider, email, encrypted, previous.revision() + 1));
    audit.change(actor, AuditEvents.Action.UPDATE, AuditEvents.Resource.SETTINGS, null, "Email sender",
        view(previous).auditFields(), result.auditFields(), Map.of());
    return result;
  }

  private SenderSettings view(NotificationMail.Sender sender) {
    return new SenderSettings(sender.provider(), sender.usesServer() ? mail.serverEmail() : sender.email(),
        mail.configured(sender), sender.revision());
  }

  private static ResponseStatusException stale() {
    return new ResponseStatusException(HttpStatus.CONFLICT, "The sender settings changed. Reload this page and try again.");
  }
}
