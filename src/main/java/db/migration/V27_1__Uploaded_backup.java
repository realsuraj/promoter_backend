package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

public class V27_1__Uploaded_backup extends BaseJavaMigration {
  @Override
  public void migrate(Context context) throws Exception {
    try (var statement = context.getConnection().createStatement()) {
      statement.execute("""
          CREATE TABLE uploaded_backup (
            singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
            filename VARCHAR(190) NOT NULL,
            uploaded_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
            uploaded_by TEXT NOT NULL,
            archive BYTEA NOT NULL CHECK (octet_length(archive) BETWEEN 1 AND 20971520)
          )
          """);
    }
  }
}
