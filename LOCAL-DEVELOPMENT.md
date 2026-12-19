# Local testing on dev

Check out `dev` in the backend, admin, and mobile repositories. From the directory containing `java-backend` and `kiosk-admin`, copy the shared env template if you do not already have a `.env.local`:

```cmd
copy java-backend\.env.local.example .env.local
```

Set the existing local PostgreSQL database name, user, and password in `.env.local`. The example uses port 5433. Use test data and keep the file private.

In one Windows CMD window at the workspace root:

```cmd
cd java-backend
set "SPRING_PROFILES_ACTIVE=local"
mvn spring-boot:run
```

In another CMD window at the workspace root:

```cmd
cd kiosk-admin
npm run dev
```

Open the URL Vite prints, usually `http://127.0.0.1:5173`. The Java API listens at `http://127.0.0.1:8080` by default. Vite proxies `/api/v1` to the API port from the same env file.

For an Android emulator, run `flutter run` from `promoter-mobile`. The dev app uses `http://10.0.2.2:8080/api/v1` by default. For a USB-connected Android device, run `adb reverse tcp:8080 tcp:8080` and start Flutter with `--dart-define=API_BASE_URL=http://127.0.0.1:8080/api/v1`.

The opt-in PostgreSQL tests for finance and backup restore create disposable databases on a local PostgreSQL instance. Set `KIOSK_RESTORE_TEST_JDBC_URL` to a local database URL without query parameters and set `KIOSK_RESTORE_TEST_DB_USER` and `KIOSK_RESTORE_TEST_DB_PASSWORD` for a role with `CREATEDB`. Run `mvn -Dkiosk.finance.postgres.test=true test` from `java-backend`.
