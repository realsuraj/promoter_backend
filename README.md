# Kiosk Java API

See the [backend deployment guide](deploy/README.md) for this repository’s GitHub Actions and production configuration.

Spring Boot 3 service for the Flutter promoter app and React kiosk admin. Java 17 or newer and PostgreSQL 14+ are required. The Maven Wrapper downloads and runs the project's pinned Maven version automatically.

## Create the database

Create the database and application user in PostgreSQL:

```sql
CREATE USER kiosk_app;
\password kiosk_app
CREATE DATABASE kiosk OWNER kiosk_app;
```

Flyway initializes an empty PostgreSQL database from `src/main/resources/db/migration/V1__kiosk.sql`. New changes belong in additional numbered migrations. The application does not seed business records or reset existing accounts. Set `DATABASE_PASSWORD` to the password assigned above. A signing key is generated once in `~/.kiosk/jwt-secret` and reused on restart. Set `JWT_SECRET_FILE` to choose another persistent path, or provide a fixed `JWT_SECRET` of at least 32 characters. On the first start, set `ADMIN_USERNAME` and `ADMIN_PASSWORD` (at least 12 characters) to create the initial administrator.

An older pre-Flyway installation must be migrated before startup. Never baseline a legacy schema directly. The local December 2026 reset restored only the catalog, inventory, locations and promoters, retained existing login accounts separately and registered the resulting V1 schema. Previous offline assignments were cleared. Issue new access files before collecting offline sales.

## Start locally

The `dev` branch is for local testing and carries no GitHub Actions workflows. Follow the [local CMD setup](LOCAL-DEVELOPMENT.md) for the existing PostgreSQL service and shared workspace `.env.local`.

```sh
# Windows PowerShell
.\mvnw.cmd spring-boot:run

# macOS/Linux
./mvnw spring-boot:run
```

The API listens on `http://localhost:8080/api/v1`. Set `DATABASE_URL`, `DATABASE_USER`, and `DATABASE_PASSWORD` to override the local PostgreSQL connection. Configure the initial admin before the first start. Keep the same signing key across restarts. For example, in PowerShell:

```powershell
$env:ADMIN_USERNAME = "your-admin-login"
$env:ADMIN_PASSWORD = "use-a-unique-password-of-12-or-more-characters"
```

Promoters sign in with their employee code. Admins can set the online password when creating a promoter or through **Set online password** in the Promoters list. The password must have at least 8 characters and at most 72 UTF-8 bytes. Changing the employee code also changes the login.

## Data model and recovery

- `promoter_details` joins each promoter to the current location name. Only physical kiosks are assignable. V2 removes the retired unassigned location and its balances and prevents it from being recreated.
- `product_location_stock` is the only stock ledger. A missing balance reads as zero. Quantities are whole numbers. Locations with stock or sales history cannot be deleted. Reconcile stock before deleting an unused kiosk.
- `product_parents` links child products to their packs. Category names, pack prices, unit counts and aggregate stock are read from their owning records.
- `sale_items` retains historical names, prices and pack contents. Line totals are calculated from quantity and unit price. `imported_sales` prevents repeated deductions. Access snapshots and presence reports preserve the assignment at issue time.

To restore a **V1 master-data-only archive**, start the API against a new empty database with `--spring.flyway.target=1`, then stop it. Run the command below against the new database, using a role with insert access. The restore runs in one transaction. Remove the target override on the next start to apply V2, which removes any archived unassigned balances. Keep archives private because promoter contact information is included.

```sh
pg_restore --single-transaction --no-owner --dbname=kiosk_restore kiosk-master-data.dump
```

Verify the product count, parent links, stock by location and promoter assignments before connecting clients. This archive excludes logins, sessions, activity and issued files. Provision accounts separately for a standalone recovery.

## API surface

- `POST /auth/login`, `/auth/refresh`, `/auth/logout`, `/auth/change-password`
- Admin: `GET /admin/sales|products|promoters|attendance`; product/promoter create, update, and delete routes
- Promoter: profile, dashboard, sales, products, attendance today/history, targets, location status/events
- `POST /sales` checks active products and stock, deducts inventory, and honors `Idempotency-Key`

## Promoter photos

For an all-in-one deployment with the admin website, a PostgreSQL container and hourly backups, use the [workspace Docker Compose guide](../DEPLOYMENT.md).

In the mobile app, open **Profile** to change the profile photo or upload a work photo from the camera or gallery. Work photos include a new GPS reading when submitted. The admin **Promoter Photos** gallery shows the assigned kiosk, phone coordinates, GPS accuracy, camera time where available, and the server upload time.

Without containers, the backend creates `profile/` and `work/` under `~/Documents/PromoterManagement/images` on the first upload. Set `PROMOTER_IMAGES_DIR` to use a different directory, including a redirected Documents folder. The `promoter_photos` table stores metadata and a server-relative image URL. The API requires an admin or the photo owner to view the file. Back up the image directory together with PostgreSQL.

For Docker, create the photo directory on the Docker host and set these values in the environment or a `java-backend/.env` file before running `docker compose up --build -d` from `java-backend`:

```dotenv
PROMOTER_IMAGES_HOST_DIR=C:/Users/your-user/Documents/PromoterManagement/images
DATABASE_URL=jdbc:postgresql://host.docker.internal:5432/kiosk
DATABASE_USER=kiosk_app
DATABASE_PASSWORD=your-database-password
```

Point `DATABASE_URL` at the PostgreSQL server reachable from the container. On Linux, make the host photo directory writable by container UID and GID `10001`. The host folder is mounted at `/var/lib/kiosk/images`, so container rebuilds keep the files and image URLs available. Compose keeps the signing key in a separate volume. When moving an existing server into Docker, use its existing `JWT_SECRET` if one is configured.

Access tokens are signed bearer tokens with a 15-minute lifetime. Refresh tokens are random, rotated on use, stored as hashes, and revoked at logout or password change. Every request checks the active database session and current user role; inactive promoters cannot use their accounts. Passwords use BCrypt, admin setup requires an explicit environment password, and routes enforce admin/promoter roles. Use HTTPS and production-grade PostgreSQL credentials for real customer data.

## Parent and child product configuration

Admin product creates and edits accept `role` (`PARENT` or `CHILD`). SKUs are generated when omitted. Categories remain optional grouping metadata.

Parent example:

```json
{
  "role": "PARENT",
  "name": "Assortment - 6 units",
  "imageUrl": "https://example.com/assortment.jpg",
  "totalPrice": 300,
  "totalQuantity": 6
}
```

Child example:

```json
{
  "role": "CHILD",
  "name": "Chocolate product",
  "imageUrl": "https://example.com/chocolate.jpg",
  "parentIds": ["parent-product-id-1", "parent-product-id-2"]
}
```

Parents own their total price and total quantity. Each child can reference several parents through the existing mapping table, and each parent can have several children. Admin catalog responses include `parents` with current name, image, total price and total quantity; prices are read live from the parents. Child records do not own a selling price or total unit count.

Updates are transactional. The API rejects self-links, duplicate links, child-as-parent links, missing parents and invalid parent prices/quantities. Active children need active parents. A parent used by children cannot be deleted or converted to a child without removing those links first. Image URLs, when supplied, must use HTTP or HTTPS.

Mobile catalogs now contain active parents and children, with `role`, `totalQuantity`, and `parentIds`. Access files automatically include the active children linked to the selected parents, with links restricted to those assigned parents. A file is valid for import only while its issued assignment exists.

Sale items contain a priced parent with a `children` array of `{productId, quantity}` selections. Child quantities must add up to the parent's `totalQuantity` multiplied by the number of packs. Children must be linked to that parent. The sale total uses only the parent price; parent and child inventory is deducted atomically at the assigned kiosk. Pack contents are preserved in `sale_items.children_json`, sales history, offline sales exports, and imports. Imports use the links, quantities, and prices from the issued catalog snapshot. Legacy files without parent/child metadata retain their original behavior.

### Category master

`GET /admin/categories` and `POST /admin/categories` provide the optional shared category dropdown. Names are normalized and case-insensitive duplicates are rejected. Products store the master ID. Responses include the current category name.

## Candidate access files

`POST /api/v1/admin/promoters/{id}/access-file` accepts `{password, productIds}` for an active candidate with a location and selected active products. It registers the assignment in `issued_access` and returns encrypted envelope fields used by the administrator website's CSV download: AES-256-GCM, PBKDF2-HMAC-SHA256, 210000 iterations, 16-byte salt, and 12-byte nonce. The password is not stored. The payload includes the candidate profile, catalog, issue ID, and acknowledged sale IDs. This endpoint is admin-only.

## Sales and presence import

`POST /api/v1/admin/import/sales` accepts multipart `files`: one UTF-8 CSV (up to 20 MB) with a `record_type` column for `sales`, `presence`, and `location_event` rows.

Each offline record must reference a registered access-file ID and its candidate. Sales must use assigned product IDs and original issued prices. Imports never create products or profiles. Pending sales become confirmed and deduct stock once, preserving original UTC timestamps and quantities. Already imported records are skipped after checking their contents. Existing synchronized online sales may be recognized by their server transaction ID without an offline assignment.

Manual presence is saved in `presence_reports`. Duplicate check-ins are skipped; an open check-in can receive its checkout on a later import. Conflicting dates or assignments are rejected. The mobile app records precise GPS samples every 15 minutes during an assigned shift and keeps them in its offline queue for CSV export. `location_events` stores each sample's timestamp, coordinates, accuracy, kiosk distance, device, sequence, and verification status. `GET /admin/attendance` returns one summary per promoter and shift date, with only accepted GPS intervals counting toward verified time; samples imported without a registered access file are stored as unverified. The entire sales/presence import is transactional.

Run regression tests with `.\mvnw.cmd test` on Windows or `./mvnw test` on macOS/Linux.

## Admin browser sessions

The admin panel uses `POST /auth/admin/login|refresh|logout` with JSON requests. The refresh credential is a 30-day persistent HttpOnly cookie scoped to `/api/v1/auth/admin` with SameSite Strict. HTTPS requests receive a Secure cookie. Deploy the admin and API under the same site and configure trusted proxy HTTPS forwarding when terminating TLS upstream. Session responses use Cache-Control no-store and omit refresh credentials from their JSON bodies.

Access tokens remain in browser memory for 15 minutes. Reloads and browser restarts restore the user through the cookie. Expired access tokens renew once before retrying requests. Tabs coordinate cookie rotation with Web Locks and share sign-out notifications. Connection failures preserve the saved session and allow retry. Logout revokes the database session and clears the cookie. Password changes revoke existing sessions. Mobile bearer-token authentication remains available on the original auth endpoints.

Back up the signing key securely and reuse it for each server instance. Database sessions survive API restarts. Changing the configured key invalidates existing access tokens, while valid refresh sessions can renew them.

## Super admin and admin accounts

`super_admins` links the single super admin to an existing `app_users` account. Credentials remain in `app_users`, and `authenticated_users` exposes the effective role. V3 grants this assignment to the existing `suraj` admin without changing its password. An empty installation can bootstrap it with `ADMIN_USERNAME=suraj` and a strong `ADMIN_PASSWORD`. Repeated startup preserves the password.

Only a SUPER_ADMIN can use `GET /api/v1/admin/admins` and `POST /api/v1/admin/admins`. Creation accepts `login`, `name` and `password` and always produces a regular ADMIN with a BCrypt password hash. Listings omit all credentials. The super admin retains normal operational access. Other admins and promoters cannot call these management endpoints. Role changes take effect when the stored session renews.

## Daily attendance and interval evidence

`GET /admin/attendance?from=YYYY-MM-DD&to=YYYY-MM-DD&promoterId=...` lists daily summaries for a range of up to 93 days. Days with a recorded GPS fix or punch are included. Historical dates without evidence are not assumed to be absences. `GET /admin/attendance/{promoterId}/{date}` returns every scheduled 15-minute interval, the original fixes, receipt times, accuracy, distance, source, device sequence, missing intervals and reported punch times.

Full day requires the assigned target minutes. Half day requires at least half the target. Positive attendance below half is Partial. Each interval uses its latest accepted fix, so repeated fixes and multiple devices cannot multiply credit. Missing, outside-kiosk, low-accuracy, mock and untrusted fixes add no verified time. The current interval is capped to elapsed minutes, and short final intervals use their actual duration. Extra verified time beyond the target remains visible and progress is capped at 100 percent. These are sampled GPS attendance estimates, not proof of continuous presence between fixes.

Work dates use the assigned time zone and the starting date for overnight shifts. V4 snapshots assignment names, schedule and target on new samples so later edits do not rewrite those days. Older evidence without snapshots uses the current assignment because the previous settings were not recorded. Original received times are unknown for pre-V4 evidence. Reported punch intervals are merged and displayed separately without creating GPS credit.

Online promoter profiles include a shift-limited `locationUploadToken`. It authorizes only POST `/promoter/location-events/batch`, is checked against the existing active session, and is invalid for sales, passwords, profiles and admin routes. Android uses it to upload durable queued fixes while Flutter is closed, retrying when connectivity returns. Offline file-only sessions continue to use CSV export/import.

V5 links GPS fixes and reported punches to one attendance day per promoter and work date. Older stored evidence is linked during migration. New mobile presence CSV files contain an attendance_day row and linked punch and GPS rows. Older mobile CSV files still import. The backend uses the issued or current assignment and the raw evidence to calculate attendance.
