# Backend releases for backenduidadmin.udiservice.com

The workflow belongs to `realsuraj/promoter_backend`. Open a feature or fix branch from `main` and merge through a pull request after **Backend CI and deployment / check** passes. To deploy, run the workflow from `main` or set the repository variable `KIOSK_AUTO_DEPLOY=true` to deploy after a successful merge. Production deployment uses the exact GHCR image digest reported by the publish job.

## Configure the backend repository and server

Use the **publish_only** option to verify a release build and publish its image while production setup is pending.

- In GitHub, set `SERVER_HOST`, `SERVER_USER`, and optionally `SERVER_PORT` as repository variables. Put `SERVER_SSH_KEY` and `SERVER_KNOWN_HOSTS` in the `production` environment. Restrict that environment to `main` and configure reviewers if your plan supports approvals. Use a dedicated deployment key and an independently verified known-hosts entry.
- Keep `/opt/resolvepro/backend` under root ownership and install `compose.yaml` and `backup.sh` there. Install `apply-release.sh` as the root-owned executable `/usr/local/sbin/resolvepro-backend-release`. Give the deployment account a forced SSH command for `sudo -n /usr/local/sbin/resolvepro-backend-release`, with a sudo rule limited to that command with no arguments. GitHub supplies a short-lived token to pull the approved backend digest. Create the shared `resolvepro-kiosk-edge` Docker network and external `kiosk-backend-state` volume, and prepare the image and backup directories for UID `10001`.
- Select an existing PostgreSQL 16 database and provision a dedicated `kiosk_management` schema owned by a Kiosk-specific login role. Limit its grants to that schema and allow the Docker host connection for that user and database. The backend and backup worker use this schema. No PostgreSQL container is defined in the production Compose file.

Put the following in `/opt/resolvepro/backend/runtime.env`, with read access limited to root. Set the optional admin credentials only when bootstrapping an empty Kiosk schema. Apply changes to the server’s root-owned Compose and backup files through an administrator before releasing application code that depends on them.

```dotenv
KIOSK_DB_NAME=existing_database_name
KIOSK_DB_USER=kiosk_app
KIOSK_DB_PASSWORD=
KIOSK_IMAGES_DIR=/srv/promotermanagement/images
KIOSK_BACKUP_DIR=/srv/promotermanagement/backups
# KIOSK_ADMIN_USERNAME=
# KIOSK_ADMIN_PASSWORD=
```

The release takes a schema backup before Spring Boot starts Flyway. A worker then takes hourly schema backups, retaining seven days by default. Super admins can also create a downloadable ZIP of the `kiosk_management` schema and uploaded photos from **Administration → Backup**. The backend stages the ZIP in the existing state volume and expires it after one hour. Keep the signing key and deployment configuration in a private server backup. The image digest and Compose files are stored under `releases/` on the server, and `current-release` records the last healthy release. Before returning to an older digest, confirm that its Flyway migrations and application are compatible with the current schema.

Bring the backend up before the first website release. The website at `https://udiadmin.udiservice.com` reaches it as `backend:8080` on the shared Docker network. The [backend Nginx virtual host](host-nginx.conf) routes `https://backenduidadmin.udiservice.com` to `127.0.0.1:18444`. The public API base URL is `https://backenduidadmin.udiservice.com/api/v1`. Keep the old `backend.resolvepro.in` virtual host active while installed mobile versions still use it.

## Configure email delivery

In **Administration → Settings → Email sender**, select Gmail or Google Workspace and enter the sender mailbox and its Google app password. The app checks authentication over STARTTLS before saving the sender. Google Workspace accounts must allow app passwords. Keep `notification-mail.key` from the backend state volume in the private server backup. The database holds the encrypted app password and needs that same key after a restore.

For **Server SMTP**, add the SMTP host and sender address to `runtime.env`. Supply the SMTP username and password together if the relay requires authentication. Port `587` uses STARTTLS. For an implicit TLS relay, set `KIOSK_SMTP_PORT=465` and `KIOSK_SMTP_IMPLICIT_TLS=true`.

```dotenv
KIOSK_SMTP_HOST=
KIOSK_SMTP_PORT=587
KIOSK_SMTP_FROM=
KIOSK_SMTP_USERNAME=
KIOSK_SMTP_PASSWORD=
KIOSK_SMTP_IMPLICIT_TLS=false
```

Super admins choose the recipients and enable daily, weekly, or monthly sales reports and stock alerts. The backend checks every 15 minutes and sends the latest completed sales period for each enabled frequency when it is due and has yet to be delivered. Reports become due at 8:00 a.m. IST each day, each Monday, or on the first of the month. A stock rule applies at every location where the product is available. It can track kiosk stock, back-office stock, or their combined total. The alert fires at or below the minimum and rearms after stock recovers above it.

## Restore a full backup

Download the ZIP from **Administration → Backup**. The Java exporter writes one CSV per application table under `database/`, along with migration and sequence metadata. Promoter photos are stored under `images/`. In production, the export covers the `kiosk_management` schema. The server signing key and deployment configuration are backed up separately.

Provision a new, empty PostgreSQL database owned by the recovery application role. Set `DATABASE_URL`, `DATABASE_USER`, and `DATABASE_PASSWORD` to that database. Leave the recovery application stopped during the restore. Run the backend JAR from the release that produced the archive, with an image path that does not exist and whose parent directory is writable:

```sh
java -jar kiosk-backend.jar restore-backup /secure/kiosk-backup.zip /srv/promotermanagement/recovered-images
```

The command uses Flyway to rebuild the archived schema version and loads the table data in a single transaction. If a restore fails after Flyway runs, provision another empty recovery database and use an unused image path for the retry. After a successful restore, configure the recovery backend to use the recovered database and photo directory. Verify sign-in, sales, inventory, attendance, and photo access before switching traffic.

Earlier ZIPs containing `database.dump` and hourly server `.dump` archives use PostgreSQL's native archive format. Restore those with PostgreSQL's `pg_restore` to a separate empty database.
