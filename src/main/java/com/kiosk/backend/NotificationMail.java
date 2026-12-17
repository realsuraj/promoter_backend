package com.kiosk.backend;

import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.Properties;

@Component
class NotificationMail {
  private final JdbcTemplate db;
  private final NotificationCredentials credentials;
  private final Connection server;

  NotificationMail(JdbcTemplate db, NotificationCredentials credentials,
      @Value("${KIOSK_SMTP_HOST:}") String host, @Value("${KIOSK_SMTP_PORT:587}") int port,
      @Value("${KIOSK_SMTP_FROM:}") String from, @Value("${KIOSK_SMTP_USERNAME:}") String username,
      @Value("${KIOSK_SMTP_PASSWORD:}") String password, @Value("${KIOSK_SMTP_IMPLICIT_TLS:false}") boolean implicitTls) {
    this.db = db;
    this.credentials = credentials;
    server = new Connection(host.strip(), port, from.strip(), username, password, implicitTls);
  }

  private record Connection(String host, int port, String from, String username, String password, boolean implicitTls) {
    boolean configured() {
      return !host.isBlank() && validAddress(from) && username.isBlank() == password.isBlank();
    }

    Session session() {
      var props = new Properties();
      props.setProperty("mail.smtp.host", host);
      props.setProperty("mail.smtp.port", Integer.toString(port));
      props.setProperty("mail.smtp.auth", Boolean.toString(!username.isBlank()));
      props.setProperty("mail.smtp.ssl.enable", Boolean.toString(implicitTls));
      props.setProperty("mail.smtp.ssl.checkserveridentity", "true");
      props.setProperty("mail.smtp.starttls.enable", Boolean.toString(!implicitTls));
      props.setProperty("mail.smtp.starttls.required", Boolean.toString(!implicitTls));
      props.setProperty("mail.smtp.connectiontimeout", "10000");
      props.setProperty("mail.smtp.timeout", "10000");
      props.setProperty("mail.smtp.writetimeout", "10000");
      return Session.getInstance(props);
    }
  }

  record Sender(String provider, String email, String encryptedPassword, int revision) {
    boolean usesServer() { return provider.equals("SERVER_SMTP"); }
  }

  Sender sender() {
    return db.queryForObject("SELECT provider,email,encrypted_password,revision FROM notification_sender WHERE id=1",
        (row, index) -> new Sender(row.getString("provider"), row.getString("email"), row.getString("encrypted_password"), row.getInt("revision")));
  }

  String serverEmail() { return server.from(); }

  boolean configured(Sender sender) {
    return sender.usesServer() ? server.configured() : !sender.encryptedPassword().isBlank();
  }

  boolean configured() {
    return configured(sender());
  }

  private static Connection google(String email, String password) {
    return new Connection("smtp.gmail.com", 587, email, email, password, false);
  }

  void verifyGoogle(String email, String password) throws MessagingException {
    var connection = google(email, password);
    try (Transport transport = connection.session().getTransport("smtp")) {
      transport.connect(connection.host(), connection.port(), email, password);
    }
  }

  void send(String recipients, String subject, String body) {
    var sender = sender();
    if (!configured(sender)) throw new IllegalStateException("Email sender is not configured.");
    var connection = sender.usesServer() ? server : google(sender.email(), credentials.decrypt(sender.email(), sender.encryptedPassword()));
    try {
      var message = new MimeMessage(connection.session());
      message.setFrom(new InternetAddress(connection.from(), true));
      setRecipients(message, recipients);
      message.setSubject(subject, StandardCharsets.UTF_8.name());
      message.setText(body, StandardCharsets.UTF_8.name());
      message.setSentDate(new Date());
      Transport.send(message, connection.username().isBlank() ? null : connection.username(), connection.password());
    } catch (MessagingException failure) {
      throw new IllegalStateException("SMTP delivery failed", failure);
    }
  }

  static void setRecipients(MimeMessage message, String recipients) throws MessagingException {
    var addresses = recipientAddresses(recipients);
    message.setRecipients(addresses.length == 1 ? Message.RecipientType.TO : Message.RecipientType.BCC, addresses);
  }

  static InternetAddress[] recipientAddresses(String value) throws AddressException {
    var addresses = new LinkedHashSet<InternetAddress>();
    for (var address : InternetAddress.parse(value, true)) {
      if (address.getPersonal() != null || !validAddress(address.getAddress())) {
        throw new AddressException("Invalid notification recipient");
      }
      addresses.add(address);
    }
    if (addresses.isEmpty()) throw new AddressException("At least one recipient is required");
    return addresses.toArray(InternetAddress[]::new);
  }

  static boolean validAddress(String value) {
    if (value.isBlank() || value.length() > 254 || value.chars().anyMatch(Character::isWhitespace)) return false;
    try {
      var address = new InternetAddress(value, true);
      address.validate();
      return !address.isGroup() && value.equals(address.getAddress());
    } catch (AddressException invalid) {
      return false;
    }
  }
}
