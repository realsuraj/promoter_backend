# Kiosk Java API

Spring Boot 3 service for the Flutter promoter app and React kiosk admin. Java 17 or newer and PostgreSQL 14+ are required. The Maven Wrapper downloads and runs the project's pinned Maven version automatically.

## Create the database

Create the database and application user in PostgreSQL:

```sql
CREATE USER kiosk_app WITH PASSWORD 'root';
CREATE DATABASE kiosk OWNER kiosk_app;
```

The service runs the PostgreSQL-compatible `schema.sql` at startup and stores operational data in the `kiosk` database.

Kiosk locations are stored in a shared `locations` master table. Admin promoter assignments and product stock reference its location IDs; existing promoter locations and stock are normalized into the master list at startup.

## Start locally

```sh
# Windows PowerShell
.\mvnw.cmd spring-boot:run

# macOS/Linux
./mvnw spring-boot:run
```

The API listens on `http://localhost:8080/api/v1`. Set `DATABASE_URL`, `DATABASE_USER`, and `DATABASE_PASSWORD` to override the local PostgreSQL connection. Set a strong `JWT_SECRET` before deploying.

Seed accounts:

- Admin: `suraj` / `root`
- Admin: `admin` / `demo1234`
- Promoter: `EMP001` / `demo1234`
- Promoter: `EMP002` / `demo1234`

Initial product inventory and sample sales/presence records are inserted once. Admin-created promoter accounts use their employee ID and initial password `demo1234`.

## API surface

- `POST /auth/login`, `/auth/refresh`, `/auth/logout`, `/auth/change-password`
- Admin: `GET /admin/sales|products|promoters|attendance`; product/promoter create, update, and delete routes
- Promoter: profile, dashboard, sales, products, attendance today/history, targets, location status/events
- `POST /sales` checks active products and stock, deducts inventory, and honors `Idempotency-Key`

Access tokens are signed bearer tokens, passwords use BCrypt, and routes enforce admin/promoter roles. Use HTTPS and production-grade PostgreSQL credentials for real customer data.

## Candidate access files

`POST /api/v1/admin/promoters/{id}/access-file` accepts `{password, productIds}` for an active candidate with a location and selected active products. It registers the assignment in `issued_access` and returns encrypted envelope fields used by the administrator website's CSV download: AES-256-GCM, PBKDF2-HMAC-SHA256, 210000 iterations, 16-byte salt, and 12-byte nonce. The password is not stored. The payload includes the candidate profile, catalog, issue ID, and acknowledged sale IDs. This endpoint is admin-only.

## Sales and presence import

`POST /api/v1/admin/import/sales` accepts multipart `files`: one UTF-8 CSV (up to 20 MB) with a `record_type` column for `sales`, `presence`, and `location_event` rows.

Each offline record must reference a registered access-file ID and its candidate. Sales must use assigned product IDs and original issued prices. Imports never create products or profiles. Pending sales become confirmed and deduct stock once, preserving original UTC timestamps and quantities. Already imported records are skipped after checking their contents. Existing synchronized online sales may be recognized by their server transaction ID without an offline assignment.

Manual presence is saved in `presence_reports`. Duplicate check-ins are skipped; an open check-in can receive its checkout on a later import. Conflicting dates or assignments are rejected. The mobile app records precise GPS samples every 15 minutes during an assigned shift and keeps them in its offline queue for CSV export. `location_events` stores each sample's timestamp, coordinates, accuracy, kiosk distance, device, sequence, and verification status. `GET /admin/attendance` includes individual GPS samples, with only in-geofence samples counting toward verified time; samples imported without a registered access file are stored as unverified. The entire sales/presence import is transactional.

Restart the backend after updating so `schema.sql` creates the import mapping tables. Run regression tests with `.\mvnw.cmd test` on Windows or `./mvnw test` on macOS/Linux.
