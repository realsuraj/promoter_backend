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
    String schema = new ClassPathResource("schema.sql").getContentAsString(StandardCharsets.UTF_8)
        .replace(
            "CREATE UNIQUE INDEX IF NOT EXISTS product_categories_name_idx ON product_categories(LOWER(name));",
            "ALTER TABLE product_categories ADD COLUMN IF NOT EXISTS normalized_name VARCHAR(120) GENERATED ALWAYS AS (LOWER(name));\n"
                + "CREATE UNIQUE INDEX IF NOT EXISTS product_categories_name_idx ON product_categories(normalized_name);");
    new ResourceDatabasePopulator(new ByteArrayResource(schema.getBytes(StandardCharsets.UTF_8))).execute(source);
  }
}
