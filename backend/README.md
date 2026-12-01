# Ta'lim Nazorati API

Firebase Authentication verifies the user's identity. Neon PostgreSQL stores application records. The Neon connection string must only exist in Render environment variables, never in Android resources, APKs, or Git.

## Render configuration
- Runtime: Python
- Root directory: repository root
- Build command: `pip install -r backend/requirements.txt`
- Start command: `uvicorn backend.main:app --host 0.0.0.0 --port $PORT`
- Region: Singapore

## Environment variables
- `DATABASE_URL`: Neon connection string (Render secret only)
- `FIREBASE_PROJECT_ID`: `neuron-talim-nazorati`
- `ADMIN_EMAILS`: comma-separated verified email addresses that may receive the initial admin role. Keep this allowlist tightly controlled.

## Implemented routes
- `GET /health`
- `GET /v1/me`, `POST /v1/me`
- `GET /v1/students`, `POST /v1/admin/students`
- `POST /v1/admin/teachers`, `POST /v1/admin/groups`
- `GET /v1/scores`, `POST /v1/scores`
- `GET /v1/attendance`, `POST /v1/attendance`
- `GET /v1/payments`, `POST /v1/admin/payments`

Every protected route verifies a Firebase ID token. Student and parent reads are scoped to linked accounts. Teacher writes are restricted to students enrolled in the teacher's active groups. Admin endpoints require the database profile role to be admin.

## Important integration status
This API is an initial backend layer, not a completed Android migration. The current Android `CenterRepository.kt` still uses Firestore snapshot listeners and writes. The Android data layer must be migrated screen-by-screen to these HTTP endpoints before removing Firestore. Test authentication, role provisioning, all endpoints, and app flows before production use.
