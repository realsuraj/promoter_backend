package com.kiosk.backend;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

final class PostgresTestDatabase implements AutoCloseable {
  private final JdbcTemplate admin;
  private final String name = "kiosk_test_" + UUID.randomUUID().toString().replace("-", "");
  private final DriverManagerDataSource dataSource;

  PostgresTestDatabase(String schema) {
    String url = System.getenv("KIOSK_RESTORE_TEST_JDBC_URL");
    if (url == null || !url.matches("jdbc:postgresql://(?:127\\.0\\.0\\.1|localhost):[0-9]+/[A-Za-z0-9_]+")) {
      throw new IllegalArgumentException("Set KIOSK_RESTORE_TEST_JDBC_URL to a local PostgreSQL URL without options.");
    }
    String user = System.getenv("KIOSK_RESTORE_TEST_DB_USER");
    String password = System.getenv("KIOSK_RESTORE_TEST_DB_PASSWORD");
    admin = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
    String databaseUrl = url.substring(0, url.lastIndexOf('/') + 1) + name;
    dataSource = new DriverManagerDataSource(databaseUrl + "?currentSchema=" + schema + ",operations", user, password);
    admin.execute("CREATE DATABASE " + BackupDatabase.quote(name));
  }

  DriverManagerDataSource dataSource() {
    return dataSource;
  }

  @Override public void close() {
    admin.execute("DROP DATABASE " + BackupDatabase.quote(name));
  }
}
