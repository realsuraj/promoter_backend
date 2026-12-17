package com.kiosk.backend;

import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.Properties;

@Component
class NotificationMail {
  private final Session session;
  private final String from;
  private final String username;
  private final String password;
  private final boolean configured;

  NotificationMail(@Value("${KIOSK_SMTP_HOST:}") String host, @Value("${KIOSK_SMTP_PORT:587}") int port,
      @Value("${KIOSK_SMTP_FROM:}") String from, @Value("${KIOSK_SMTP_USERNAME:}") String username,
      @Value("${KIOSK_SMTP_PASSWORD:}") String password, @Value("${KIOSK_SMTP_IMPLICIT_TLS:false}") boolean implicitTls) {
    this.from = from.strip();
    this.username = username;
    this.password = password;
    this.configured = !host.isBlank() && validAddress(this.from) && username.isBlank() == password.isBlank();
    var props = new Properties();
    props.setProperty("mail.smtp.host", host.strip());
    props.setProperty("mail.smtp.port", Integer.toString(port));
    props.setProperty("mail.smtp.auth", Boolean.toString(!username.isBlank()));
    props.setProperty("mail.smtp.ssl.enable", Boolean.toString(implicitTls));
    props.setProperty("mail.smtp.ssl.checkserveridentity", "true");
    props.setProperty("mail.smtp.starttls.enable", Boolean.toString(!implicitTls));
    props.setProperty("mail.smtp.starttls.required", Boolean.toString(!implicitTls));
    props.setProperty("mail.smtp.connectiontimeout", "10000");
    props.setProperty("mail.smtp.timeout", "10000");
    props.setProperty("mail.smtp.writetimeout", "10000");
    session = Session.getInstance(props);
  }

  boolean configured() {
    return configured;
  }

  void send(String recipient, String subject, String body) {
    try {
      var message = new MimeMessage(session);
      message.setFrom(new InternetAddress(from, true));
      message.setRecipient(Message.RecipientType.TO, new InternetAddress(recipient, true));
      message.setSubject(subject, StandardCharsets.UTF_8.name());
      message.setText(body, StandardCharsets.UTF_8.name());
      message.setSentDate(new Date());
      Transport.send(message, username.isBlank() ? null : username, password);
    } catch (MessagingException failure) {
      throw new IllegalStateException("SMTP delivery failed", failure);
    }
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
