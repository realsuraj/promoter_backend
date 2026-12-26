package com.kiosk.backend;

import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

final class TestDatabaseSchema {
  private TestDatabaseSchema() {}

  static void populateInventoryAudit(DataSource source) throws IOException {
    String audit = new ClassPathResource("db/migration/V6__audit_events.sql").getContentAsString(StandardCharsets.UTF_8)
        .replace("CHECK (actor_role", "CONSTRAINT audit_events_actor_role_check CHECK (actor_role");
    new ResourceDatabasePopulator(new ByteArrayResource(audit.getBytes(StandardCharsets.UTF_8)),
        new ClassPathResource("db/migration/V18__promoter_profile_audit.sql"),
        new ClassPathResource("db/migration/V24__promoter_inventory_counts.sql"),
        new ByteArrayResource(new ClassPathResource("db/migration/V62__inventory_update_schedule.sql")
            .getContentAsString(StandardCharsets.UTF_8).replace("operations.inventory_update_policy", "inventory_update_policy")
            .getBytes(StandardCharsets.UTF_8))).execute(source);
  }

  static void populate(DataSource source) throws IOException {
    populateBeforeSuperAdmin(source);
    new ResourceDatabasePopulator(new ClassPathResource("db/migration/V3__super_admin.sql")).execute(source);
    new ResourceDatabasePopulator(new ClassPathResource("db/migration/V4__attendance_assignment_snapshots.sql")).execute(source);
    populateAttendanceDays(source);
    new ResourceDatabasePopulator(new ClassPathResource("db/migration/V10__online_punch_import.sql")).execute(source);
  }

  static void populateAttendanceDays(DataSource source) throws IOException {
    String migration=new ClassPathResource("db/migration/V5__attendance_days.sql").getContentAsString(StandardCharsets.UTF_8)
        .replaceAll("(?s)-- POSTGRESQL_BACKFILL_START.*?-- POSTGRESQL_BACKFILL_END","");
    new ResourceDatabasePopulator(new ByteArrayResource(migration.getBytes(StandardCharsets.UTF_8))).execute(source);
    String intervalMigration=new ClassPathResource("db/migration/V7__presence_sampling_interval.sql").getContentAsString(StandardCharsets.UTF_8)
        .replaceFirst("CHECK", "CONSTRAINT promoters_presence_interval_minutes_check CHECK")
        .replace("  CHECK", "  CONSTRAINT attendance_days_presence_interval_minutes_check CHECK");
    new ResourceDatabasePopulator(new ByteArrayResource(intervalMigration.getBytes(StandardCharsets.UTF_8)),
        new ClassPathResource("db/migration/V8__one_minute_presence_sampling.sql"),
        new ClassPathResource("db/migration/V9__delete_attendance_evidence.sql"),
        new ClassPathResource("db/migration/V17__location_event_punch_time.sql")).execute(source);
    String intervalHistory=new ClassPathResource("db/migration/V19__attendance_interval_history.sql").getContentAsString(StandardCharsets.UTF_8)
        .replaceAll("(?s)-- POSTGRESQL_BACKFILL_START.*?-- POSTGRESQL_BACKFILL_END", "");
    new ResourceDatabasePopulator(new ByteArrayResource(intervalHistory.getBytes(StandardCharsets.UTF_8))).execute(source);
    String resets=new ClassPathResource("db/migration/V48__attendance_resets.sql").getContentAsString(StandardCharsets.UTF_8)
        .replace("operations.attendance_days", "attendance_days").split(";",2)[0]+";";
    new ResourceDatabasePopulator(new ByteArrayResource(resets.getBytes(StandardCharsets.UTF_8))).execute(source);
    String weekOff=new ClassPathResource("db/migration/V64__promoter_week_off.sql")
        .getContentAsString(StandardCharsets.UTF_8).replace("operations.", "");
    new ResourceDatabasePopulator(new ByteArrayResource(weekOff.getBytes(StandardCharsets.UTF_8))).execute(source);
  }

  static void populateBeforeSuperAdmin(DataSource source) throws IOException {
    // H2 does not support PostgreSQL expression indexes. A generated column
    // preserves the same case-insensitive uniqueness rule in regression tests.
    String schema = new ClassPathResource("db/migration/V1__kiosk.sql").getContentAsString(StandardCharsets.UTF_8)
        .replace("CHECK ((role = 'ADMIN'", "CONSTRAINT app_users_check CHECK ((role = 'ADMIN'")
        .replaceAll("ON (locations|app_users|product_categories)\\(lower\\((name|login)\\)\\)", "ON $1(normalized_key)")
        .replaceAll("CREATE UNIQUE INDEX (locations|app_users|product_categories)_(name|login)_idx",
            "ALTER TABLE $1 ADD COLUMN normalized_key VARCHAR(160) GENERATED ALWAYS AS (LOWER($2));\nCREATE UNIQUE INDEX $1_$2_idx");
    new ResourceDatabasePopulator(new ByteArrayResource(schema.getBytes(StandardCharsets.UTF_8))).execute(source);
    String saleEdits = new ClassPathResource("db/migration/V44__sale_edits.sql").getContentAsString(StandardCharsets.UTF_8)
        .replace("operations.sales", "sales");
    new ResourceDatabasePopulator(new ByteArrayResource(saleEdits.getBytes(StandardCharsets.UTF_8))).execute(source);
    String photos = new ClassPathResource("db/migration/V20__promoter_photos.sql").getContentAsString(StandardCharsets.UTF_8)
        .replace("CHECK (kind IN", "CONSTRAINT promoter_photos_kind_check CHECK (kind IN");
    new ResourceDatabasePopulator(new ByteArrayResource(photos.getBytes(StandardCharsets.UTF_8)),
        new ClassPathResource("db/migration/V33__punch_in_photos.sql"), new ClassPathResource("db/migration/V40__promoter_evidence.sql")).execute(source);
    String movements = new ClassPathResource("db/migration/V30__inventory_reconciliation.sql").getContentAsString(StandardCharsets.UTF_8)
        .replace("LOCK TABLE product_location_stock IN SHARE ROW EXCLUSIVE MODE;", "")
        .replace("clock_timestamp()", "CURRENT_TIMESTAMP");
    new ResourceDatabasePopulator(new ByteArrayResource(movements.getBytes(StandardCharsets.UTF_8))).execute(source);

    new ResourceDatabasePopulator(new ClassPathResource("db/migration/V2__remove_unassigned_stock.sql")).execute(source);
    String backOfficeMigration = new ClassPathResource("db/migration/V13__back_office_inventory.sql").getContentAsString(StandardCharsets.UTF_8)
        .replace("CHECK (boxes > 0)", "CONSTRAINT back_office_transfers_boxes_check CHECK (boxes > 0)")
        .replace("CREATE UNIQUE INDEX back_offices_name_idx ON back_offices(lower(name));", """
            ALTER TABLE back_offices ADD COLUMN normalized_name VARCHAR(160) GENERATED ALWAYS AS (LOWER(name));
            CREATE UNIQUE INDEX back_offices_name_idx ON back_offices(normalized_name);
            """);
    String locationStock = new ClassPathResource("db/migration/V14__back_office_stock_by_location.sql")
        .getContentAsString(StandardCharsets.UTF_8)
        .replace("CHECK (boxes > 0)", "CONSTRAINT back_office_location_stock_boxes_check CHECK (boxes > 0)");
    String notificationSettings = new ClassPathResource("db/migration/V25__notification_settings.sql")
        .getContentAsString(StandardCharsets.UTF_8)
        .replace("CHECK (area IN", "CONSTRAINT notification_low_stock_area_check CHECK (area IN");
    new ResourceDatabasePopulator(new ByteArrayResource(backOfficeMigration.getBytes(StandardCharsets.UTF_8)),
        new ByteArrayResource(locationStock.getBytes(StandardCharsets.UTF_8)),
        new ClassPathResource("db/migration/V15__product_location_availability.sql"),
        new ClassPathResource("db/migration/V16__promoter_coordinate_approval.sql"),
        new ClassPathResource("db/migration/V21__back_office_loose_minis.sql"),
        new ClassPathResource("db/migration/V22__back_office_loose_unit_transfers.sql"),
        new ClassPathResource("db/migration/V23__combined_back_office_transfers.sql"),
        new ByteArrayResource(notificationSettings.getBytes(StandardCharsets.UTF_8)),
        new ClassPathResource("db/migration/V26__notification_sender_and_total_stock.sql"),
        new ClassPathResource("db/migration/V27__notification_recipient_lists.sql")).execute(source);
    String cartons = new ClassPathResource("db/migration/V49__rename_cartons.sql")
        .getContentAsString(StandardCharsets.UTF_8).replace("operations.", "");
    new ResourceDatabasePopulator(new ByteArrayResource(cartons.getBytes(StandardCharsets.UTF_8))).execute(source);
    String pcs = new ClassPathResource("db/migration/V50__rename_loose_stock_to_pcs.sql")
        .getContentAsString(StandardCharsets.UTF_8).replace("operations.", "");
    new ResourceDatabasePopulator(new ByteArrayResource(pcs.getBytes(StandardCharsets.UTF_8))).execute(source);
    String minimums = new ClassPathResource("db/migration/V51__location_stock_minimums.sql")
        .getContentAsString(StandardCharsets.UTF_8).replace("operations.", "");
    new ResourceDatabasePopulator(new ByteArrayResource(minimums.getBytes(StandardCharsets.UTF_8))).execute(source);
    new ResourceDatabasePopulator(new ClassPathResource("db/migration/V53__location_city.sql")).execute(source);
    String zones = new ClassPathResource("db/migration/V60__business_location_zones.sql")
        .getContentAsString(StandardCharsets.UTF_8).replace("operations.", "");
    new ResourceDatabasePopulator(new ByteArrayResource(zones.getBytes(StandardCharsets.UTF_8))).execute(source);
    String tracking = new ClassPathResource("db/migration/V54__attendance_tracking_status.sql")
        .getContentAsString(StandardCharsets.UTF_8).replace("operations.", "");
    new ResourceDatabasePopulator(new ByteArrayResource(tracking.getBytes(StandardCharsets.UTF_8))).execute(source);
    String photoDeletion = new ClassPathResource("db/migration/V55__promoter_photo_deletion.sql")
        .getContentAsString(StandardCharsets.UTF_8).replace("operations.", "");
    new ResourceDatabasePopulator(new ByteArrayResource(photoDeletion.getBytes(StandardCharsets.UTF_8))).execute(source);
  }
}
