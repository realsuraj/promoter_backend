# Backend releases for resolvepro.in

The workflow belongs to `realsuraj/promoter_backend`. Open a feature or fix branch from `main` and merge through a pull request after **Backend CI and deployment / check** passes. To deploy, run the workflow from `main` or set the repository variable `KIOSK_AUTO_DEPLOY=true` to deploy after a successful merge. Production deployment uses the exact GHCR image digest reported by the publish job.

## Configure the backend repository and server

Use the **publish_only** option to verify a release build and publish its image while production setup is pending.

- In GitHub, set `SERVER_HOST`, `SERVER_USER`, and optionally `SERVER_PORT` as repository variables. Put `SERVER_SSH_KEY` and `SERVER_KNOWN_HOSTS` in the `production` environment. Restrict that environment to `main` and configure reviewers if your plan supports approvals. Use a dedicated deployment key and an independently verified known-hosts entry.
- Provision `/opt/resolvepro/backend` for the deployment account on the Ubuntu server. The account needs Docker access and pull access to `ghcr.io/realsuraj/promoter_backend`. Create the shared `resolvepro-kiosk-edge` Docker network and the external `kiosk-backend-state` volume if they do not exist. Prepare the image and backup directories for UID `10001`.
- Select an existing PostgreSQL 16 database and provision a dedicated `kiosk_management` schema owned by a Kiosk-specific login role. Limit its grants to that schema and allow the Docker host connection for that user and database. The backend and backup worker use this schema. No PostgreSQL container is defined in the production Compose file.

Put the following in `/opt/resolvepro/backend/runtime.env`, with read access limited to the deployment account. Set the optional admin credentials only when bootstrapping an empty Kiosk schema.

```dotenv
KIOSK_DB_NAME=existing_database_name
KIOSK_DB_USER=kiosk_app
KIOSK_DB_PASSWORD=
KIOSK_IMAGES_DIR=/srv/promotermanagement/images
KIOSK_BACKUP_DIR=/srv/promotermanagement/backups
# KIOSK_ADMIN_USERNAME=
# KIOSK_ADMIN_PASSWORD=
```

The release takes a schema backup before Spring Boot starts Flyway. A worker then takes hourly schema backups, retaining seven days by default. Back up the promoter image directory and signing key separately. The image digest and Compose files are stored under `releases/` on the server, and `current-release` records the last healthy release. Before returning to an older digest, confirm that its Flyway migrations and application are compatible with the current schema.

Bring the backend up before the first website release. The website reaches it as `backend:8080` on the shared Docker network. The production backend has no published host port.
