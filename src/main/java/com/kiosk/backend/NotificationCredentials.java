package com.kiosk.backend;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

@Component
class NotificationCredentials {
  private static final int NONCE_LENGTH = 12;
  private final SecureRandom random = new SecureRandom();
  private final SecretKeySpec key;

  NotificationCredentials(@Value("${kiosk.jwt-secret-file}") String stateFile) throws IOException, GeneralSecurityException {
    var keyPath = Path.of(stateFile).resolveSibling("notification-mail.key");
    byte[] secret = JwtSigningKey.load("", keyPath).getBytes(StandardCharsets.UTF_8);
    key = new SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(secret), "AES");
  }

  String encrypt(String email, String password) {
    byte[] nonce = new byte[NONCE_LENGTH];
    random.nextBytes(nonce);
    byte[] encrypted = crypt(Cipher.ENCRYPT_MODE, email, nonce, password.getBytes(StandardCharsets.UTF_8));
    return Base64.getEncoder().encodeToString(ByteBuffer.allocate(nonce.length + encrypted.length).put(nonce).put(encrypted).array());
  }

  String decrypt(String email, String encoded) {
    ByteBuffer data = ByteBuffer.wrap(Base64.getDecoder().decode(encoded));
    byte[] nonce = new byte[NONCE_LENGTH];
    data.get(nonce);
    byte[] encrypted = new byte[data.remaining()];
    data.get(encrypted);
    return new String(crypt(Cipher.DECRYPT_MODE, email, nonce, encrypted), StandardCharsets.UTF_8);
  }

  private byte[] crypt(int mode, String email, byte[] nonce, byte[] input) {
    try {
      var cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(mode, key, new GCMParameterSpec(128, nonce));
      cipher.updateAAD(email.getBytes(StandardCharsets.UTF_8));
      return cipher.doFinal(input);
    } catch (GeneralSecurityException error) {
      throw new IllegalStateException("Unable to access the saved email credential.", error);
    }
  }
}
