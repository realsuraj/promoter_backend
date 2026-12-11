package com.kiosk.backend;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

@Service
class AccessFileService {
  private final JdbcTemplate database;
  private final ObjectMapper mapper;

  AccessFileService(JdbcTemplate database, ObjectMapper mapper) {
    this.database = database;
    this.mapper = mapper;
  }

  @Transactional
  public Map<String, Object> issue(String promoterId, String password, List<String> productIds) {
    if (password == null || password.length() < 4 || password.length() > 200) {
      throw new IllegalArgumentException("Use an access-file password containing 4 to 200 characters.");
    }
    if (productIds == null || productIds.isEmpty() || new HashSet<>(productIds).size() != productIds.size()) {
      throw new IllegalArgumentException("Select at least one product, without duplicates.");
    }
    var profiles = database.queryForList("SELECT id,employee_code AS \"employeeCode\",name AS \"fullName\",mobile,email,location_id AS \"locationId\",location AS \"locationName\",latitude,longitude,geofence_radius_meters AS \"geofenceRadiusMeters\",target_hours*60 AS \"expectedMinutes\",CAST(shift_starts_at AS TEXT) AS \"shiftStartsAt\",CAST(shift_ends_at AS TEXT) AS \"shiftEndsAt\",shift_timezone AS \"shiftTimezone\" FROM promoters WHERE id=? AND status='Active'", promoterId);
    if (profiles.isEmpty()) throw new IllegalArgumentException("Choose an active candidate.");
    Map<String, Object> profile = new HashMap<>(profiles.get(0));
    if (Objects.toString(profile.get("locationName"), "").isBlank()) throw new IllegalArgumentException("Assign the candidate a kiosk/location before exporting.");
    if (profile.get("locationId") == null) {
      profile.put("locationId", "promoter-" + promoterId);
      database.update("UPDATE promoters SET location_id=? WHERE id=?", profile.get("locationId"), promoterId);
    }
    profile.putAll(Map.of("shiftId", "day", "shiftName", "Assigned shift", "graceMinutes", 10, "trackingAuthorized", false, "serverTime", Instant.now().toString()));
    List<Map<String, Object>> products = new ArrayList<>();
    for (String productId : productIds) {
      var found = database.queryForList("SELECT p.id,p.name,p.sku,p.image_url AS \"imageUrl\",p.price AS \"sellingPrice\",COALESCE(s.stock,0) AS \"availableQuantity\" FROM products p LEFT JOIN product_location_stock s ON s.product_id=p.id AND s.location_id=? WHERE p.id=? AND p.status='Active' AND p.product_type='SALE'", profile.get("locationId"), productId);
      if (found.isEmpty()) throw new IllegalArgumentException("One of the selected products is no longer active.");
      products.add(found.get(0));
    }
    String accessId = UUID.randomUUID().toString();
    Map<String, Object> payload = Map.of("format", "kiosk-candidate-access", "version", 1, "accessId", accessId,
        "issuedAtUtc", Instant.now().toString(), "profile", profile, "products", products,
        "acknowledgedSales", database.queryForList("SELECT idempotency_key AS \"saleId\",status FROM sales WHERE promoter_id=? AND idempotency_key IS NOT NULL", promoterId));
    try {
      byte[] salt = new byte[16];
      byte[] nonce = new byte[12];
      SecureRandom random = new SecureRandom();
      random.nextBytes(salt);
      random.nextBytes(nonce);
      var passwordSpec = new PBEKeySpec(password.toCharArray(), salt, 210000, 256);
      byte[] key;
      try {
        key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(passwordSpec).getEncoded();
      } finally {
        passwordSpec.clearPassword();
      }
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
      byte[] encrypted;
      try {
        encrypted = cipher.doFinal(mapper.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8));
      } finally {
        Arrays.fill(key, (byte) 0);
      }
      database.update("INSERT INTO issued_access VALUES(?,?,?,?,?)", accessId, promoterId, LocalDateTime.now(ZoneOffset.UTC), mapper.writeValueAsString(profile), mapper.writeValueAsString(products));
      Base64.Encoder encoder = Base64.getEncoder();
      return Map.of("format", "kiosk-access", "version", 1, "kdf", "PBKDF2-SHA256", "iterations", 210000,
          "salt", encoder.encodeToString(salt), "nonce", encoder.encodeToString(nonce), "ciphertext", encoder.encodeToString(encrypted));
    } catch (GeneralSecurityException | JsonProcessingException error) {
      throw new IllegalStateException("Could not create the access file.", error);
    }
  }
}
