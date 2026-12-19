# Backend releases for backenduidadmin.udiservice.com

The workflow belongs to `realsuraj/promoter_backend`. Open a feature or fix branch from `main` and merge through a pull request after **Backend CI and deployment / check** passes. To deploy, run the workflow from `main` or set the repository variable `UDI_AUTO_DEPLOY=true` to deploy after a successful merge. Production deployment uses the exact GHCR image digest reported by the publish job.

## Configure the backend repository and server

Use the **publish_only** option to verify a release build and publish its image while production setup is pending.

- In GitHub, set `SERVER_HOST`, `SERVER_USER`, and optionally `SERVER_PORT` as repository variables. Put `SERVER_SSH_KEY` and `SERVER_KNOWN_HOSTS` in the `production` environment. Restrict that environment to `main` and configure reviewers if your plan supports approvals. Use a dedicated deployment key and an independently verified known-hosts entry.
- Keep `/opt/udi/backend` under root ownership and install `compose.yaml` and `backup.sh` there. Install `apply-release.sh` as the root-owned executable `/usr/local/sbin/udi-backend-release`. Give the deployment account a forced SSH command for `sudo -n /usr/local/sbin/udi-backend-release`, with a sudo rule limited to that command with no arguments. GitHub supplies a short-lived token to pull the approved backend digest. Create the shared `udi-edge` Docker network and external `udi-backend-state` volume, and prepare the image and backup directories for UID `10001`.
- Select an existing PostgreSQL 16 database and provision `udi_management` (shared identity), `operations` and `finance` schemas owned by the UDI login role. The `field_ops` schema is created by migration 38 on a fresh installation. Migration 42 moves the operations tables and their owned sequences in place; shared users and authentication sessions stay in `udi_management`. An administrator can create the finance schema with `CREATE SCHEMA IF NOT EXISTS finance AUTHORIZATION udi_db;` using the configured UDI role. Limit the role's grants to these schemas and allow the Docker host connection for that user and database. The backend and backup worker use all four schemas in the same database. Install the updated `backup.sh` and Compose configuration before releasing migration 42.

Put the following in `/opt/udi/backend/runtime.env`, with read access limited to root. Set the optional admin credentials only when bootstrapping an empty Kiosk schema. Apply changes to the server’s root-owned Compose and backup files through an administrator before releasing application code that depends on them.

```dotenv
UDI_DB_NAME=udi_database
UDI_DB_PORT=5032
UDI_DB_USER=udi_db
UDI_DB_PASSWORD=
UDI_IMAGES_DIR=/srv/udi/images
UDI_BACKUP_DIR=/srv/udi/backups
# UDI_ADMIN_USERNAME=
# UDI_ADMIN_PASSWORD=
```

The release takes a schema backup before Spring Boot starts Flyway. The worker takes a backup in each eight-hour UTC window and keeps at most three SQL dumps from the preceding 24 hours, including release backups. The dumps are under `/srv/udi/backups`. Promoter photos are under `/srv/udi/images`. Super admins can use **Administration → Backup → Create full backup** to download a ZIP containing database records and photos. The download expires after one hour. Keep the signing key and deployment configuration in a private server backup. The image digest and Compose files are stored under `releases/` on the server, and `current-release` records the last healthy release. Before returning to an older digest, confirm that its Flyway migrations and application are compatible with the current schema.

Bring the backend up before the first website release. The website at `https://udiadmin.udiservice.com` reaches it as `udi-backend:8080` on the shared Docker network. The [backend Nginx virtual host](host-nginx.conf) routes `https://backenduidadmin.udiservice.com` to `127.0.0.1:18444`. The public API base URL is `https://backenduidadmin.udiservice.com/api/v1`. Keep the old `backend.resolvepro.in` virtual host active while installed mobile versions still use it.

## Configure email delivery

In **Administration → Settings → Email sender**, select Gmail or Google Workspace and enter the sender mailbox and its Google app password. The app checks authentication over STARTTLS before saving the sender. Google Workspace accounts must allow app passwords. Keep `notification-mail.key` from the backend state volume in the private server backup. The database holds the encrypted app password and needs that same key after a restore.

For **Server SMTP**, add the SMTP host and sender address to `runtime.env`. Supply the SMTP username and password together if the relay requires authentication. Port `587` uses STARTTLS. For an implicit TLS relay, set `UDI_SMTP_PORT=465` and `UDI_SMTP_IMPLICIT_TLS=true`.

```dotenv
UDI_SMTP_HOST=
UDI_SMTP_PORT=587
UDI_SMTP_FROM=
UDI_SMTP_USERNAME=
UDI_SMTP_PASSWORD=
UDI_SMTP_IMPLICIT_TLS=false
```

Super admins choose the recipients and enable daily, weekly, or monthly sales reports and stock alerts. The backend checks every 15 minutes and sends the latest completed sales period for each enabled frequency when it is due and has yet to be delivered. Reports become due at 8:00 a.m. IST each day, each Monday, or on the first of the month. A stock rule applies at every location where the product is available. It can track kiosk stock, back-office stock, or their combined total. The alert fires at or below the minimum and rearms after stock recovers above it.

## Restore a full backup

Download the ZIP from **Administration → Backup**. The Java exporter writes one CSV per application table under `database/`, along with migration and sequence metadata. Promoter photos are stored under `images/`. In production, the export covers `udi_management`, `operations`, `finance` and `field_ops`. The server signing key and deployment configuration are backed up separately.

For an in-place restore, sign in as Super Admin and open **Backup > Save or restore backup**. Upload the full ZIP, then review the saved filename and select **Restore Backup** only after typing RESTORE. The archive must have the same Flyway version and tables as the target server. The server creates a pre-restore recovery ZIP before replacing records, verifies referenced photos, and clears all sessions after a successful restore. Sign in using the administrator credentials contained in the restored archive. Recovery copies can be downloaded from the backup page. Existing unreferenced photos are retained on disk, and conflicting photo files cause the restore to roll back.

For an isolated recovery, including an archive from an older supported schema version, provision a new, empty PostgreSQL database owned by the recovery application role. Set `DATABASE_URL`, `DATABASE_USER`, and `DATABASE_PASSWORD` to that database. Leave the recovery application stopped during the restore. Run the backend JAR from the release that produced the archive, with an image path that does not exist and whose parent directory is writable:

```sh
java -jar udi-backend.jar restore-backup /secure/udi-backup.zip /srv/udi/recovered-images
```

The command uses Flyway to rebuild the archived schema version and loads the table data in a single transaction. If a restore fails after Flyway runs, provision another empty recovery database and use an unused image path for the retry. After a successful restore, configure the recovery backend to use the recovered database and photo directory. Verify sign-in, sales, inventory, attendance, and photo access before switching traffic.

Earlier ZIPs containing `database.dump` and the rotating server `.dump` archives use PostgreSQL's native archive format. Restore those with PostgreSQL's `pg_restore` to a separate empty database.
