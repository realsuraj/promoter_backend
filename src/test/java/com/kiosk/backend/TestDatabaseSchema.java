package com.kiosk.backend;

import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

final class TestDatabaseSchema {
  private TestDatabaseSchema() {}

  static void populate(DataSource source) throws IOException {
    // H2 does not support PostgreSQL expression indexes. A generated column
    // preserves the same case-insensitive uniqueness rule in regression tests.
    String schema = new ClassPathResource("db/migration/V1__kiosk.sql").getContentAsString(StandardCharsets.UTF_8)
        .replaceAll("ON (locations|app_users|product_categories)\\(lower\\((name|login)\\)\\)", "ON $1(normalized_key)")
        .replaceAll("CREATE UNIQUE INDEX (locations|app_users|product_categories)_(name|login)_idx",
            "ALTER TABLE $1 ADD COLUMN normalized_key VARCHAR(160) GENERATED ALWAYS AS (LOWER($2));\nCREATE UNIQUE INDEX $1_$2_idx");
    new ResourceDatabasePopulator(new ByteArrayResource(schema.getBytes(StandardCharsets.UTF_8))).execute(source);
    new ResourceDatabasePopulator(new ClassPathResource("db/migration/V2__remove_unassigned_stock.sql")).execute(source);
  }
}
