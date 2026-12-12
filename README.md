# Kiosk Java API

Spring Boot 3 service for the Flutter promoter app and React kiosk admin. Java 17 or newer and PostgreSQL 14+ are required. The Maven Wrapper downloads and runs the project's pinned Maven version automatically.

## Create the database

Create the database and application user in PostgreSQL:

```sql
CREATE USER kiosk_app WITH PASSWORD 'root';
CREATE DATABASE kiosk OWNER kiosk_app;
```

The service runs the PostgreSQL-compatible `schema.sql` at startup and stores operational data in the `kiosk` database. Set `JWT_SECRET` to a random value of at least 32 characters and configure `ADMIN_USERNAME` plus an `ADMIN_PASSWORD` of at least 12 characters for the initial admin. The service refuses to start with a missing or weak JWT secret. Previously seeded admin accounts using `admin` / `demo1234` or `suraj` / `root` are removed at startup; other configured admin accounts are preserved.

Kiosk locations are stored in a shared `locations` master table. Admin promoter assignments and product stock reference its location IDs; existing promoter locations and stock are normalized into the master list at startup.

## Start locally

```sh
# Windows PowerShell
.\mvnw.cmd spring-boot:run

# macOS/Linux
./mvnw spring-boot:run
```

The API listens on `http://localhost:8080/api/v1`. Set `DATABASE_URL`, `DATABASE_USER`, and `DATABASE_PASSWORD` to override the local PostgreSQL connection. Configure the secret and initial admin before starting. For example, in PowerShell:

```powershell
$env:JWT_SECRET = [Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(48))
$env:ADMIN_USERNAME = "your-admin-login"
$env:ADMIN_PASSWORD = "use-a-unique-password-of-12-or-more-characters"
```

Development promoter sample accounts:

- Promoter: `EMP001` / `demo1234`
- Promoter: `EMP002` / `demo1234`

Initial product inventory and sample sales/presence records are inserted once. Admin-created promoter accounts use their employee ID and initial password `demo1234`.

## API surface

- `POST /auth/login`, `/auth/refresh`, `/auth/logout`, `/auth/change-password`
- Admin: `GET /admin/sales|products|promoters|attendance`; product/promoter create, update, and delete routes
- Promoter: profile, dashboard, sales, products, attendance today/history, targets, location status/events
- `POST /sales` checks active products and stock, deducts inventory, and honors `Idempotency-Key`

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

The additive migration introduces `product_role` and `total_quantity`, retains existing product IDs and sales history, and converts prior dependent-product and category-pricing relationships into parent links. A legacy parent's unit count is preserved when its old mappings agree; otherwise it starts at 1 and can be set in the parent form. Categories no longer determine pricing.

Mobile catalogs now contain active parents and children, with `role`, `totalQuantity`, and `parentIds`. Access files automatically include the active children linked to the selected parents, with links restricted to those assigned parents. Previously issued access files remain valid; issue and import a new file to receive child products and pack rules.

Sale items contain a priced parent with a `children` array of `{productId, quantity}` selections. Child quantities must add up to the parent's `totalQuantity` multiplied by the number of packs. Children must be linked to that parent. The sale total uses only the parent price; parent and child inventory is deducted atomically at the assigned kiosk. Pack contents are preserved in `sale_items.children_json`, sales history, offline sales exports, and imports. Imports use the links, quantities, and prices from the issued catalog snapshot. Legacy files without parent/child metadata retain their original behavior.

### Category master

`GET /admin/categories` and `POST /admin/categories` provide the optional shared category dropdown. Names are normalized and case-insensitive duplicates are rejected. Existing category labels are migrated to stable master IDs at startup; no category sidebar module is needed.

## Candidate access files

`POST /api/v1/admin/promoters/{id}/access-file` accepts `{password, productIds}` for an active candidate with a location and selected active products. It registers the assignment in `issued_access` and returns encrypted envelope fields used by the administrator website's CSV download: AES-256-GCM, PBKDF2-HMAC-SHA256, 210000 iterations, 16-byte salt, and 12-byte nonce. The password is not stored. The payload includes the candidate profile, catalog, issue ID, and acknowledged sale IDs. This endpoint is admin-only.

## Sales and presence import

`POST /api/v1/admin/import/sales` accepts multipart `files`: one UTF-8 CSV (up to 20 MB) with a `record_type` column for `sales`, `presence`, and `location_event` rows.

Each offline record must reference a registered access-file ID and its candidate. Sales must use assigned product IDs and original issued prices. Imports never create products or profiles. Pending sales become confirmed and deduct stock once, preserving original UTC timestamps and quantities. Already imported records are skipped after checking their contents. Existing synchronized online sales may be recognized by their server transaction ID without an offline assignment.

Manual presence is saved in `presence_reports`. Duplicate check-ins are skipped; an open check-in can receive its checkout on a later import. Conflicting dates or assignments are rejected. The mobile app records precise GPS samples every 15 minutes during an assigned shift and keeps them in its offline queue for CSV export. `location_events` stores each sample's timestamp, coordinates, accuracy, kiosk distance, device, sequence, and verification status. `GET /admin/attendance` includes individual GPS samples, with only in-geofence samples counting toward verified time; samples imported without a registered access file are stored as unverified. The entire sales/presence import is transactional.

Restart the backend after updating so `schema.sql` creates the import mapping tables. Run regression tests with `.\mvnw.cmd test` on Windows or `./mvnw test` on macOS/Linux.
