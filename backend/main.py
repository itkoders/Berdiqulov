import os
import hashlib
from contextlib import asynccontextmanager
from typing import Optional
from uuid import UUID

import jwt
import secrets
from datetime import datetime, timedelta, timezone
from pwdlib import PasswordHash
from fastapi import Depends, FastAPI, HTTPException, Query
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from jwt import PyJWKClient
from pydantic import BaseModel, Field
from psycopg.rows import dict_row
from psycopg_pool import ConnectionPool

DATABASE_URL = os.getenv("DATABASE_URL")
FIREBASE_PROJECT_ID = os.getenv("FIREBASE_PROJECT_ID", "neuron-talim-nazorati")
ADMIN_EMAILS = {x.strip().lower() for x in os.getenv("ADMIN_EMAILS", "").split(",") if x.strip()}
JWKS_URL = "https://www.googleapis.com/service_accounts/v1/jwk/securetoken@system.gserviceaccount.com"
jwks = PyJWKClient(JWKS_URL, cache_keys=True)
pool: Optional[ConnectionPool] = None
password_hasher = PasswordHash.recommended()
bearer = HTTPBearer(auto_error=False)

@asynccontextmanager
async def lifespan(app: FastAPI):
    global pool
    if DATABASE_URL:
        # Neon can close idle SSL sessions. Validate pooled connections before reuse
        # and recycle them regularly so stale sockets never reach API handlers.
        pool = ConnectionPool(
            conninfo=DATABASE_URL,
            min_size=1,
            max_size=5,
            timeout=15,
            max_lifetime=1800,
            max_idle=300,
            reconnect_timeout=30,
            check=ConnectionPool.check_connection,
            kwargs={
                "row_factory": dict_row,
                "keepalives": 1,
                "keepalives_idle": 30,
                "keepalives_interval": 10,
                "keepalives_count": 3,
            },
            open=True,
        )
    yield
    if pool:
        pool.close()

app = FastAPI(title="Talim Nazorati API", version="1.1.0", lifespan=lifespan)

@app.get("/app/update")
def get_app_update():
    """Public metadata for the latest Android APK release."""
    import json
    import re
    import urllib.request
    import urllib.error

    repo = os.getenv("ANDROID_UPDATE_REPO", "itkoders/Chatgpt").strip()
    api_url = f"https://api.github.com/repos/{repo}/releases/latest"
    request = urllib.request.Request(
        api_url,
        headers={
            "Accept": "application/vnd.github+json",
            "User-Agent": "Talim-Nazorati-Update-Checker",
            "X-GitHub-Api-Version": "2022-11-28",
        },
    )
    try:
        with urllib.request.urlopen(request, timeout=12) as response:
            release = json.loads(response.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        if exc.code == 404:
            raise HTTPException(status_code=404, detail="Hali APK relizi chiqarilmagan")
        raise HTTPException(status_code=502, detail="GitHub reliz ma'lumotini olishda xatolik")
    except Exception:
        raise HTTPException(status_code=502, detail="Yangilanish serveriga ulanib bo'lmadi")

    tag = str(release.get("tag_name") or "").lstrip("v")
    numbers = [int(x) for x in re.findall(r"\\d+", tag)[:3]]
    while len(numbers) < 3:
        numbers.append(0)
    version_code = numbers[0] * 10000 + numbers[1] * 100 + numbers[2]
    asset = next(
        (item for item in release.get("assets", [])
         if item.get("name") == "talim-nazorati.apk"),
        None,
    )
    if not asset:
        raise HTTPException(status_code=404, detail="Relizda APK fayli topilmadi")
    return {
        "latestVersionCode": version_code,
        "latestVersionName": tag,
        "downloadUrl": asset.get("browser_download_url"),
        "releaseNotes": release.get("body") or "Yangi versiya tayyor.",
    }


def db_pool() -> ConnectionPool:
    if pool is None:
        raise HTTPException(status_code=503, detail="Database is not configured")
    return pool

def current_user(credentials: Optional[HTTPAuthorizationCredentials] = Depends(bearer)):
    if not credentials or credentials.scheme.lower() != "bearer":
        raise HTTPException(status_code=401, detail="Bearer token required")
    token = credentials.credentials
    local_secret = os.getenv("AUTH_JWT_SECRET", "")
    if local_secret:
        try:
            local_claims = jwt.decode(
                token, local_secret, algorithms=["HS256"],
                issuer="talim-nazorati-api", audience="talim-nazorati-app",
                options={"require": ["exp", "iat", "sub", "jti"]},
            )
            if local_claims.get("auth_type") == "local":
                return local_claims
        except jwt.InvalidTokenError:
            pass
    try:
        key = jwks.get_signing_key_from_jwt(credentials.credentials).key
        claims = jwt.decode(
            credentials.credentials, key, algorithms=["RS256"],
            audience=FIREBASE_PROJECT_ID,
            issuer=f"https://securetoken.google.com/{FIREBASE_PROJECT_ID}",
            options={"require": ["exp", "iat", "sub", "auth_time"]},
        )
        if not claims.get("sub"):
            raise ValueError("Missing Firebase UID")
        return claims
    except Exception:
        raise HTTPException(status_code=401, detail="Invalid or expired Firebase token")

def profile_for(claims, database):
    with database.connection() as conn:
        if claims.get("auth_type") == "local":
            row = conn.execute(
                "SELECT id, firebase_uid, full_name, phone, email, role, is_active, center_id FROM app_users WHERE id=%s",
                (claims["sub"],),
            ).fetchone()
        else:
            row = conn.execute(
                "SELECT id, firebase_uid, full_name, phone, email, role, is_active, center_id FROM app_users WHERE firebase_uid=%s",
                (claims["sub"],),
            ).fetchone()
    if not row or not row["is_active"]:
        raise HTTPException(status_code=403, detail="Profile is not active")
    return row

def require_roles(*roles):
    def dependency(claims=Depends(current_user), database=Depends(db_pool)):
        profile = profile_for(claims, database)
        if roles and profile["role"] not in roles:
            raise HTTPException(status_code=403, detail="Insufficient permissions")
        return {"claims": claims, "profile": profile}
    return dependency

def require_center(profile):
    center_id = profile.get("center_id")
    if not center_id:
        raise HTTPException(status_code=403, detail="Foydalanuvchi markazga biriktirilmagan")
    return center_id

def teacher_for(profile, conn):
    center_id = require_center(profile)
    teacher = conn.execute(
        "SELECT id FROM teachers WHERE user_id=%s AND center_id=%s",
        (profile["id"], center_id),
    ).fetchone()
    if not teacher:
        raise HTTPException(status_code=403, detail="Teacher profile is not configured in this center")
    return teacher["id"]

def can_access_student(conn, profile, student_id: UUID):
    center_id = require_center(profile)
    if profile["role"] == "admin":
        row = conn.execute("SELECT id FROM students WHERE id=%s AND center_id=%s", (student_id, center_id)).fetchone()
    elif profile["role"] == "student":
        row = conn.execute("SELECT id FROM students WHERE id=%s AND user_id=%s AND center_id=%s", (student_id, profile["id"], center_id)).fetchone()
    elif profile["role"] == "parent":
        row = conn.execute(
            """SELECT s.id FROM students s
               JOIN parent_student_links p ON p.student_id=s.id AND p.center_id=s.center_id
               WHERE s.id=%s AND p.parent_user_id=%s AND s.center_id=%s""",
            (student_id, profile["id"], center_id),
        ).fetchone()
    elif profile["role"] == "teacher":
        row = conn.execute(
            """SELECT s.id FROM students s
               JOIN enrollments e ON e.student_id=s.id AND e.status='active' AND e.center_id=s.center_id
               JOIN study_groups g ON g.id=e.group_id AND g.center_id=s.center_id
               JOIN teachers t ON t.id=g.teacher_id AND t.center_id=s.center_id
               WHERE s.id=%s AND t.user_id=%s AND s.center_id=%s""",
            (student_id, profile["id"], center_id),
        ).fetchone()
    else:
        row = None
    if not row:
        raise HTTPException(status_code=403, detail="You cannot access this student's records")

def teacher_group_check(conn, profile, group_id: UUID, student_id: UUID):
    center_id = require_center(profile)
    teacher_id = teacher_for(profile, conn)
    row = conn.execute(
        """SELECT 1 FROM study_groups g
           JOIN enrollments e ON e.group_id=g.id AND e.status='active' AND e.center_id=g.center_id
           JOIN students s ON s.id=e.student_id AND s.center_id=g.center_id
           WHERE g.id=%s AND g.teacher_id=%s AND e.student_id=%s
             AND g.center_id=%s AND s.center_id=%s AND g.is_active=TRUE""",
        (group_id, teacher_id, student_id, center_id, center_id),
    ).fetchone()
    if not row:
        raise HTTPException(status_code=403, detail="Student is not enrolled in your active group")
    return teacher_id


class LocalLoginInput(BaseModel):
    username: str = Field(min_length=3, max_length=80, pattern=r"^[A-Za-z0-9_.-]+$")
    password: str = Field(min_length=8, max_length=128)


class AdminBootstrapInput(BaseModel):
    setup_key: str = Field(min_length=24, max_length=256)
    username: str = Field(min_length=3, max_length=80, pattern=r"^[A-Za-z0-9_.-]+$")
    password: str = Field(min_length=12, max_length=128)
    full_name: str = Field(min_length=2, max_length=160)
    email: Optional[str] = Field(default=None, max_length=254)


def issue_local_token(user_id: str, role: str) -> str:
    secret = os.getenv("AUTH_JWT_SECRET", "")
    if len(secret) < 32:
        raise HTTPException(status_code=503, detail="Local authentication is not configured")
    now = datetime.now(timezone.utc)
    return jwt.encode(
        {
            "sub": user_id, "role": role, "auth_type": "local",
            "iss": "talim-nazorati-api", "aud": "talim-nazorati-app",
            "iat": now, "exp": now + timedelta(hours=12),
            "jti": secrets.token_urlsafe(18),
        },
        secret, algorithm="HS256",
    )


@app.post("/v1/auth/bootstrap-admin", status_code=201)
def bootstrap_admin(payload: AdminBootstrapInput, database=Depends(db_pool)):
    expected = os.getenv("ADMIN_SETUP_KEY", "")
    if len(expected) < 24 or not secrets.compare_digest(payload.setup_key, expected):
        raise HTTPException(status_code=403, detail="Setup kaliti noto'g'ri")
    with database.connection() as conn:
        if conn.execute("SELECT 1 FROM app_users WHERE role='admin' LIMIT 1").fetchone():
            raise HTTPException(status_code=409, detail="Administrator allaqachon yaratilgan")
        user_id = conn.execute("SELECT gen_random_uuid() AS id").fetchone()["id"]
        user = conn.execute(
            """INSERT INTO app_users(firebase_uid,full_name,email,role)
               VALUES(%s,%s,%s,'admin')
               RETURNING id,firebase_uid,full_name,email,role,is_active""",
            ("local:" + str(user_id), payload.full_name.strip(), (payload.email or "").strip().lower() or None),
        ).fetchone()
        conn.execute(
            "INSERT INTO auth_credentials(user_id,username,password_hash) VALUES(%s,%s,%s)",
            (user["id"], payload.username.strip().lower(), password_hasher.hash(payload.password)),
        )
    return {"created": True, "profile": user}


@app.post("/v1/auth/login")
def local_login(payload: LocalLoginInput, database=Depends(db_pool)):
    username = payload.username.strip().lower()
    with database.connection() as conn:
        row = conn.execute(
            """SELECT u.id,u.firebase_uid,u.full_name,u.phone,u.email,u.role,u.is_active,c.password_hash
               FROM auth_credentials c JOIN app_users u ON u.id=c.user_id
               WHERE lower(c.username)=lower(%s)""",
            (username,),
        ).fetchone()
        if not row or not row["is_active"] or not password_hasher.verify(payload.password, row["password_hash"]):
            raise HTTPException(status_code=401, detail="Login yoki parol noto'g'ri")
        conn.execute("UPDATE auth_credentials SET last_login_at=NOW(),updated_at=NOW() WHERE user_id=%s", (row["id"],))
    profile = {k: row[k] for k in ("id","firebase_uid","full_name","phone","email","role","is_active")}
    return {"access_token": issue_local_token(str(row["id"]), row["role"]), "token_type": "bearer", "expires_in": 43200, "profile": profile}


class AdminCenterAccessInput(BaseModel):
    center_name: Optional[str] = Field(default=None, max_length=120)
    admin_code: str = Field(min_length=4, max_length=128)
    full_name: Optional[str] = Field(default=None, min_length=2, max_length=160)


class ProfileInput(BaseModel):
    full_name: str = Field(min_length=2, max_length=160)
    phone: Optional[str] = Field(default=None, max_length=40)

class StudentInput(BaseModel):
    firebase_uid: str = Field(min_length=5, max_length=160)
    full_name: str = Field(min_length=2, max_length=160)
    phone: Optional[str] = Field(default=None, max_length=40)
    email: Optional[str] = Field(default=None, max_length=254)
    student_code: Optional[str] = Field(default=None, max_length=80)

class TeacherInput(BaseModel):
    firebase_uid: str = Field(min_length=5, max_length=160)
    full_name: str = Field(min_length=2, max_length=160)
    phone: Optional[str] = Field(default=None, max_length=40)
    email: Optional[str] = Field(default=None, max_length=254)
    bio: Optional[str] = Field(default=None, max_length=2000)

class GroupInput(BaseModel):
    name: str = Field(min_length=2, max_length=160)
    teacher_id: Optional[UUID] = None
    course_id: Optional[UUID] = None
    schedule_text: Optional[str] = Field(default=None, max_length=500)

class ScoreInput(BaseModel):
    student_id: UUID
    group_id: UUID
    points: float = Field(ge=0, le=100000)
    reason: Optional[str] = Field(default=None, max_length=500)

class AttendanceInput(BaseModel):
    student_id: UUID
    group_id: UUID
    status: str
    note: Optional[str] = Field(default=None, max_length=500)

class PaymentInput(BaseModel):
    student_id: UUID
    amount: float = Field(gt=0, le=100000000000)
    payment_date: Optional[str] = None
    period_month: Optional[str] = None
    method: Optional[str] = Field(default=None, max_length=80)
    status: str = "paid"
    note: Optional[str] = Field(default=None, max_length=500)

class HomeworkInput(BaseModel):
    student_id: UUID
    group_id: UUID
    assigned_date: Optional[str] = None
    title: str = Field(min_length=1, max_length=200)
    content: str = Field(default="", max_length=10000)
    completion_status: str = Field(default="BAJARILDI", max_length=40)
    readiness_score: int = Field(default=100, ge=0, le=100)
    teacher_comment: Optional[str] = Field(default=None, max_length=2000)

class TestInput(BaseModel):
    title: str = Field(min_length=1, max_length=200)
    subject: str = Field(default="", max_length=120)
    group_id: UUID
    duration_minutes: int = Field(default=30, ge=1, le=600)
    questions: list = Field(default_factory=list, max_length=500)
    anchor_calibrated: bool = False

class AttemptInput(BaseModel):
    attempt_key: str = Field(min_length=8, max_length=160)
    test_id: UUID
    student_id: UUID
    group_id: UUID
    mode: str = Field(default="ONLAYN", max_length=40)
    answers: list = Field(default_factory=list, max_length=500)
    correct_count: int = Field(default=0, ge=0)
    wrong_count: int = Field(default=0, ge=0)
    percentage: float = Field(default=0, ge=0, le=100)
    wrong_questions: list = Field(default_factory=list, max_length=500)
    uncertain_questions: list = Field(default_factory=list, max_length=500)
    rasch_theta: float = 0.0
    rasch_se: float = Field(default=0, ge=0)

class NotificationInput(BaseModel):
    student_id: UUID
    type: str = Field(default="INFO", max_length=40)
    title: str = Field(min_length=1, max_length=200)
    message: str = Field(min_length=1, max_length=4000)
    sent_telegram: bool = False

@app.get("/")
def root():
    return {"service": "Talim Nazorati API", "status": "ok"}

@app.get("/health")
def health(database=Depends(db_pool)):
    with database.connection() as conn:
        conn.execute("SELECT 1")
    return {"status": "ok", "database": "connected"}

@app.get("/v1/me")
def get_me(session=Depends(current_user), database=Depends(db_pool)):
    with database.connection() as conn:
        if session.get("auth_type") == "local":
            row = conn.execute(
                "SELECT id, firebase_uid, full_name, phone, email, role, is_active, center_id, created_at FROM app_users WHERE id=%s",
                (session["sub"],),
            ).fetchone()
        else:
            row = conn.execute(
                "SELECT id, firebase_uid, full_name, phone, email, role, is_active, center_id, created_at FROM app_users WHERE firebase_uid=%s",
                (session["sub"],),
            ).fetchone()
    if not row:
        raise HTTPException(status_code=404, detail="Profile not registered")
    return row

@app.post("/v1/me")
def upsert_me(payload: ProfileInput, session=Depends(current_user), database=Depends(db_pool)):
    uid = session["sub"]
    email = (session.get("email") or "").strip().lower() or None
    verified = bool(session.get("email_verified"))
    # Never grant teacher/admin privileges to an arbitrary Google account.
    # The first profile can only be provisioned for a verified allowlisted admin.
    if not (verified and email and email in ADMIN_EMAILS):
        raise HTTPException(status_code=403, detail="Hisob hali administrator sifatida tasdiqlanmagan. Markaz administratori bilan bog'laning.")
    with database.connection() as conn:
        existing = conn.execute(
            "SELECT id,firebase_uid,full_name,phone,email,role,is_active,created_at FROM app_users WHERE firebase_uid=%s",
            (uid,),
        ).fetchone()
        if existing:
            if existing["role"] != "admin" or not existing["is_active"]:
                raise HTTPException(status_code=403, detail="Ushbu profil administrator ruxsatiga ega emas.")
            row = conn.execute(
                """UPDATE app_users SET full_name=%s,
                   phone=COALESCE(%s,phone), email=COALESCE(%s,email), updated_at=NOW()
                   WHERE firebase_uid=%s
                   RETURNING id,firebase_uid,full_name,phone,email,role,is_active,created_at""",
                (payload.full_name.strip(), payload.phone, email, uid),
            ).fetchone()
        else:
            row = conn.execute(
                """INSERT INTO app_users(firebase_uid,full_name,phone,email,role)
                   VALUES(%s,%s,%s,%s,'admin')
                   RETURNING id,firebase_uid,full_name,phone,email,role,is_active,created_at""",
                (uid, payload.full_name.strip(), payload.phone, email),
            ).fetchone()
    return row

@app.post("/v1/admin/center-access", status_code=200)
def admin_center_access(payload: AdminCenterAccessInput, claims=Depends(current_user), database=Depends(db_pool)):
    # Center owners must authenticate with a verified Firebase/Google account.
    if claims.get("auth_type") == "local" or not claims.get("email_verified"):
        raise HTTPException(status_code=403, detail="Admin markaz ochish uchun tasdiqlangan Google hisobi kerak.")

    firebase_uid = str(claims.get("sub") or "").strip()
    email = str(claims.get("email") or "").strip().lower() or None
    if not firebase_uid:
        raise HTTPException(status_code=401, detail="Google hisob identifikatori topilmadi.")

    clean_code = "".join(payload.admin_code.split())
    if len(clean_code) < 4:
        raise HTTPException(status_code=422, detail="Admin kodi kamida 4 ta belgidan iborat bo'lishi kerak.")
    code_hash = hashlib.sha256(("admin_access:" + clean_code).encode("utf-8")).hexdigest()
    requested_name = (payload.center_name or "").strip()[:120]
    full_name = (payload.full_name or claims.get("name") or (email or "Administrator").split("@")[0]).strip()[:160]
    if len(full_name) < 2:
        full_name = "Administrator"

    with database.connection() as conn:
        # Serialize attempts for the same code so two simultaneous requests cannot create duplicates.
        conn.execute("SELECT pg_advisory_xact_lock(hashtext(%s))", (code_hash,))
        user = conn.execute(
            "SELECT id, role, center_id, is_active FROM app_users WHERE firebase_uid=%s FOR UPDATE",
            (firebase_uid,),
        ).fetchone()
        if user and not user["is_active"]:
            raise HTTPException(status_code=403, detail="Bu hisob bloklangan.")
        if user and user["role"] != "admin":
            raise HTTPException(status_code=403, detail="Bu Google hisobi boshqa rolga biriktirilgan.")

        center = conn.execute(
            """SELECT id,name,owner_user_id,is_active,admin_code_hash
               FROM centers WHERE admin_code_hash=%s AND is_active=TRUE
               ORDER BY created_at LIMIT 1 FOR UPDATE""",
            (code_hash,),
        ).fetchone()

        if center is None and not requested_name:
            raise HTTPException(status_code=404, detail="Bunday Admin kodi topilmadi. Yangi markaz ochish rejimini tanlang.")

        if center is None:
            if user and user["center_id"]:
                raise HTTPException(status_code=409, detail="Bu hisob allaqachon boshqa markazga biriktirilgan.")
            if user is None:
                user = conn.execute(
                    """INSERT INTO app_users(firebase_uid,full_name,email,role)
                       VALUES(%s,%s,%s,'admin')
                       RETURNING id,role,center_id,is_active""",
                    (firebase_uid, full_name, email),
                ).fetchone()
            center_id = str(__import__("uuid").uuid4())
            center = conn.execute(
                """INSERT INTO centers(id,name,owner_user_id,admin_code_hash)
                   VALUES(%s,%s,%s,%s)
                   RETURNING id,name,owner_user_id,is_active,admin_code_hash""",
                (center_id, requested_name, user["id"], code_hash),
            ).fetchone()
            conn.execute(
                "UPDATE app_users SET center_id=%s,updated_at=NOW() WHERE id=%s",
                (center_id, user["id"]),
            )
            portal_owner_id = user["id"]
            portal_teacher_id = None
            action = "center.created"
        else:
            center_id = center["id"]
            if user and user["center_id"] and user["center_id"] != center_id:
                raise HTTPException(status_code=409, detail="Bu hisob boshqa markazga biriktirilgan.")
            if user is None:
                user = conn.execute(
                    """INSERT INTO app_users(firebase_uid,full_name,email,role,center_id)
                       VALUES(%s,%s,%s,'admin',%s)
                       RETURNING id,role,center_id,is_active""",
                    (firebase_uid, full_name, email, center_id),
                ).fetchone()
            elif not user["center_id"]:
                conn.execute(
                    "UPDATE app_users SET center_id=%s,updated_at=NOW() WHERE id=%s",
                    (center_id, user["id"]),
                )
            portal_owner_id = center["owner_user_id"]
            portal_teacher_id = user["id"] if user["id"] != center["owner_user_id"] else None
            action = "center.admin_joined"

        portal_exists = conn.execute(
            """SELECT 1 FROM admin_portals
               WHERE center_id=%s AND owner_user_id=%s
                 AND teacher_user_id IS NOT DISTINCT FROM %s
               LIMIT 1""",
            (center_id, portal_owner_id, portal_teacher_id),
        ).fetchone()
        if not portal_exists:
            conn.execute(
                """INSERT INTO admin_portals(center_id,owner_user_id,teacher_user_id)
                   VALUES(%s,%s,%s)""",
                (center_id, portal_owner_id, portal_teacher_id),
            )

        conn.execute(
            """INSERT INTO audit_logs(actor_user_id,action,entity_type,entity_id,details,center_id)
               VALUES(%s,%s,'center',%s,%s::jsonb,%s)""",
            (user["id"], action, center_id, '{"source":"android"}', center_id),
        )
        profile = conn.execute(
            """SELECT id,firebase_uid,full_name,phone,email,role,is_active,center_id
               FROM app_users WHERE id=%s""",
            (user["id"],),
        ).fetchone()
        owner = conn.execute(
            "SELECT firebase_uid FROM app_users WHERE id=%s",
            (center["owner_user_id"],),
        ).fetchone()
        admin_uids = [
            row["firebase_uid"] for row in conn.execute(
                """SELECT DISTINCT member.firebase_uid
                   FROM admin_portals ap
                   JOIN app_users member ON member.id=COALESCE(ap.teacher_user_id,ap.owner_user_id)
                   WHERE ap.center_id=%s AND member.role='admin' AND member.is_active=TRUE""",
                (center["id"],),
            ).fetchall()
        ]

    return {
        "center_id": center["id"],
        "center_name": center["name"],
        "owner_uid": owner["firebase_uid"] if owner else firebase_uid,
        "admin_uids": admin_uids,
        "member_uids": admin_uids,
        "profile": profile,
    }


@app.get("/v1/me/center")
def get_my_center(session=Depends(current_user), database=Depends(db_pool)):
    with database.connection() as conn:
        if session.get("auth_type") == "local":
            row = conn.execute(
                """SELECT c.id,c.name,c.owner_user_id,c.is_active,c.test_weight,
                          c.attendance_weight,c.homework_weight,c.parent_portal_enabled,
                          c.admin_code_hash,u.id AS user_id,u.firebase_uid,u.full_name,
                          u.email,u.role,u.center_id,owner.firebase_uid AS owner_uid
                   FROM app_users u JOIN centers c ON c.id=u.center_id
                   JOIN app_users owner ON owner.id=c.owner_user_id
                   WHERE u.id=%s AND u.is_active=TRUE""",
                (session["sub"],),
            ).fetchone()
        else:
            row = conn.execute(
                """SELECT c.id,c.name,c.owner_user_id,c.is_active,c.test_weight,
                          c.attendance_weight,c.homework_weight,c.parent_portal_enabled,
                          c.admin_code_hash,u.id AS user_id,u.firebase_uid,u.full_name,
                          u.email,u.role,u.center_id,owner.firebase_uid AS owner_uid
                   FROM app_users u JOIN centers c ON c.id=u.center_id
                   JOIN app_users owner ON owner.id=c.owner_user_id
                   WHERE u.firebase_uid=%s AND u.is_active=TRUE""",
                (session["sub"],),
            ).fetchone()
        if not row:
            raise HTTPException(status_code=404, detail="Markaz profili topilmadi")
        admin_uids = [
            item["firebase_uid"] for item in conn.execute(
                """SELECT DISTINCT member.firebase_uid
                   FROM admin_portals ap
                   JOIN app_users member ON member.id=COALESCE(ap.teacher_user_id,ap.owner_user_id)
                   WHERE ap.center_id=%s AND member.role='admin' AND member.is_active=TRUE
                     AND member.firebase_uid IS NOT NULL""",
                (row["id"],),
            ).fetchall()
        ]
        member_uids = [
            item["firebase_uid"] for item in conn.execute(
                """SELECT DISTINCT member.firebase_uid
                   FROM app_users member
                   WHERE member.center_id=%s AND member.is_active=TRUE
                     AND member.firebase_uid IS NOT NULL""",
                (row["id"],),
            ).fetchall()
        ]
    return {**row, "admin_uids": admin_uids, "member_uids": member_uids}


@app.get("/v1/students")
def list_students(session=Depends(require_roles("admin","teacher")), database=Depends(db_pool)):
    profile = session["profile"]
    center_id = require_center(profile)
    with database.connection() as conn:
        if profile["role"] == "admin":
            return conn.execute(
                """SELECT s.id,s.student_code,u.full_name,u.phone,u.email,s.created_at
                   FROM students s JOIN app_users u ON u.id=s.user_id
                   WHERE s.center_id=%s AND u.center_id=%s AND u.is_active=TRUE
                   ORDER BY u.full_name""", (center_id, center_id)
            ).fetchall()
        teacher_id = teacher_for(profile, conn)
        return conn.execute(
            """SELECT DISTINCT s.id,s.student_code,u.full_name,u.phone,u.email,s.created_at
               FROM students s JOIN app_users u ON u.id=s.user_id
               JOIN enrollments e ON e.student_id=s.id AND e.status='active' AND e.center_id=s.center_id
               JOIN study_groups g ON g.id=e.group_id AND g.center_id=s.center_id
               WHERE g.teacher_id=%s AND s.center_id=%s AND u.center_id=%s AND u.is_active=TRUE
               ORDER BY u.full_name""", (teacher_id, center_id, center_id)
        ).fetchall()@app.post("/v1/admin/students", status_code=201)
def create_student(payload: StudentInput, session=Depends(require_roles("admin")), database=Depends(db_pool)):
    profile = session["profile"]
    center_id = require_center(profile)
    with database.connection() as conn:
        user = conn.execute(
            """INSERT INTO app_users(firebase_uid,full_name,phone,email,role,center_id)
               VALUES(%s,%s,%s,%s,'student',%s)
               ON CONFLICT(firebase_uid) DO UPDATE SET
                 full_name=EXCLUDED.full_name, phone=EXCLUDED.phone,
                 email=EXCLUDED.email, updated_at=NOW()
               WHERE app_users.center_id=EXCLUDED.center_id AND app_users.role='student'
               RETURNING id""",
            (payload.firebase_uid,payload.full_name.strip(),payload.phone,payload.email,center_id)
        ).fetchone()
        if not user:
            raise HTTPException(status_code=409, detail="Bu Firebase hisobi boshqa markaz yoki rolga biriktirilgan")
        student = conn.execute(
            """INSERT INTO students(user_id,student_code,center_id)
               VALUES(%s,%s,%s)
               ON CONFLICT(user_id) DO UPDATE SET student_code=EXCLUDED.student_code
               WHERE students.center_id=EXCLUDED.center_id
               RETURNING id,student_code,user_id,center_id""",
            (user["id"],payload.student_code,center_id)
        ).fetchone()
        if not student:
            raise HTTPException(status_code=409, detail="O'quvchi boshqa markazga biriktirilgan")
        return student@app.get("/v1/admin/teachers")
def list_teachers(session=Depends(require_roles("admin")), database=Depends(db_pool)):
    center_id = require_center(session["profile"])
    with database.connection() as conn:
        return conn.execute(
            """SELECT t.id,t.user_id,t.bio,t.phone,t.subject,t.can_manage_students,
                      t.can_manage_tests,t.can_manage_payments,t.salary_percent,
                      u.full_name,u.phone AS user_phone,u.email,u.firebase_uid,u.is_active
               FROM teachers t JOIN app_users u ON u.id=t.user_id
               WHERE t.center_id=%s AND u.center_id=%s ORDER BY u.full_name""",
            (center_id, center_id)
        ).fetchall()@app.get("/v1/groups")
def list_groups(session=Depends(current_user), database=Depends(db_pool)):
    profile = profile_for(session, database)
    center_id = require_center(profile)
    with database.connection() as conn:
        if profile["role"] == "admin":
            return conn.execute(
                """SELECT g.id,g.name,g.teacher_id,g.course_id,g.schedule_text,g.is_active,
                          u.full_name AS teacher_name
                   FROM study_groups g
                   LEFT JOIN teachers t ON t.id=g.teacher_id AND t.center_id=g.center_id
                   LEFT JOIN app_users u ON u.id=t.user_id AND u.center_id=g.center_id
                   WHERE g.center_id=%s ORDER BY g.name""", (center_id,)
            ).fetchall()
        if profile["role"] == "teacher":
            teacher_id = teacher_for(profile, conn)
            return conn.execute(
                """SELECT g.id,g.name,g.teacher_id,g.course_id,g.schedule_text,g.is_active,
                          u.full_name AS teacher_name
                   FROM study_groups g
                   JOIN teachers t ON t.id=g.teacher_id AND t.center_id=g.center_id
                   JOIN app_users u ON u.id=t.user_id AND u.center_id=g.center_id
                   WHERE g.teacher_id=%s AND g.center_id=%s ORDER BY g.name""",
                (teacher_id, center_id)
            ).fetchall()
        raise HTTPException(status_code=403, detail="Insufficient permissions")@app.post("/v1/admin/teachers", status_code=201)
def create_teacher(payload: TeacherInput, session=Depends(require_roles("admin")), database=Depends(db_pool)):
    profile = session["profile"]
    center_id = require_center(profile)
    with database.connection() as conn:
        user = conn.execute(
            """INSERT INTO app_users(firebase_uid,full_name,phone,email,role,center_id)
               VALUES(%s,%s,%s,%s,'teacher',%s)
               ON CONFLICT(firebase_uid) DO UPDATE SET
                 full_name=EXCLUDED.full_name,phone=EXCLUDED.phone,email=EXCLUDED.email,
                 updated_at=NOW()
               WHERE app_users.center_id=EXCLUDED.center_id AND app_users.role='teacher'
               RETURNING id""",
            (payload.firebase_uid,payload.full_name.strip(),payload.phone,payload.email,center_id)
        ).fetchone()
        if not user:
            raise HTTPException(status_code=409, detail="Bu Firebase hisobi boshqa markaz yoki rolga biriktirilgan")
        teacher = conn.execute(
            """INSERT INTO teachers(user_id,bio,center_id,phone)
               VALUES(%s,%s,%s,%s)
               ON CONFLICT(user_id) DO UPDATE SET bio=EXCLUDED.bio,phone=EXCLUDED.phone
               WHERE teachers.center_id=EXCLUDED.center_id
               RETURNING id,user_id,bio,center_id""",
            (user["id"],payload.bio,center_id,payload.phone)
        ).fetchone()
        if not teacher:
            raise HTTPException(status_code=409, detail="Ustoz boshqa markazga biriktirilgan")
        return teacher@app.post("/v1/admin/groups", status_code=201)
def create_group(payload: GroupInput, session=Depends(require_roles("admin")), database=Depends(db_pool)):
    center_id = require_center(session["profile"])
    with database.connection() as conn:
        if payload.teacher_id and not conn.execute(
            "SELECT 1 FROM teachers WHERE id=%s AND center_id=%s",
            (payload.teacher_id,center_id)
        ).fetchone():
            raise HTTPException(status_code=404,detail="Ustoz topilmadi")
        if payload.course_id and not conn.execute(
            "SELECT 1 FROM courses WHERE id=%s AND center_id=%s",
            (payload.course_id,center_id)
        ).fetchone():
            raise HTTPException(status_code=404,detail="Kurs topilmadi")
        return conn.execute(
            """INSERT INTO study_groups(name,teacher_id,course_id,schedule_text,center_id)
               VALUES(%s,%s,%s,%s,%s)
               RETURNING id,name,teacher_id,course_id,schedule_text,is_active,center_id""",
            (payload.name.strip(),payload.teacher_id,payload.course_id,payload.schedule_text,center_id)
        ).fetchone()@app.post("/v1/scores", status_code=201)
def add_score(payload: ScoreInput, session=Depends(require_roles("admin","teacher")), database=Depends(db_pool)):
    profile = session["profile"]
    center_id = require_center(profile)
    with database.connection() as conn:
        if profile["role"] == "teacher":
            teacher_id = teacher_group_check(conn, profile, payload.group_id, payload.student_id)
        else:
            teacher_id = None
            can_access_student(conn, profile, payload.student_id)
            if not conn.execute("SELECT 1 FROM study_groups WHERE id=%s AND center_id=%s", (payload.group_id, center_id)).fetchone():
                raise HTTPException(status_code=404, detail="Guruh topilmadi")
        return conn.execute(
            """INSERT INTO scores(student_id,group_id,teacher_id,points,reason,center_id)
               VALUES(%s,%s,%s,%s,%s,%s)
               RETURNING id,student_id,group_id,teacher_id,points,reason,created_at""",
            (payload.student_id,payload.group_id,teacher_id,payload.points,payload.reason,center_id),
        ).fetchone()

@app.get("/v1/scores")
def list_scores(student_id: Optional[UUID]=Query(default=None), session=Depends(current_user), database=Depends(db_pool)):
    profile = center_profile(session, database)
    center_id = profile["center_id"]
    with database.connection() as conn:
        if profile["role"] == "student":
            own = conn.execute("SELECT id FROM students WHERE user_id=%s AND center_id=%s", (profile["id"],center_id)).fetchone()
            if not own: return []
            student_id = student_id or own["id"]
        elif profile["role"] == "parent":
            ids = [r["student_id"] for r in conn.execute("SELECT student_id FROM parent_student_links WHERE parent_user_id=%s AND center_id=%s", (profile["id"],center_id)).fetchall()]
            if student_id and student_id not in ids: raise HTTPException(status_code=403, detail="Ruxsat yo'q")
            if not ids: return []
            return conn.execute("SELECT id,student_id,group_id,teacher_id,points,reason,created_at FROM scores WHERE center_id=%s AND student_id=ANY(%s) ORDER BY created_at DESC LIMIT 500", (center_id,ids)).fetchall()
        elif profile["role"] == "teacher":
            teacher_id = teacher_for(profile,conn)
            if student_id: can_access_student(conn,profile,student_id)
            return conn.execute("SELECT id,student_id,group_id,teacher_id,points,reason,created_at FROM scores WHERE center_id=%s AND teacher_id=%s AND (%s IS NULL OR student_id=%s) ORDER BY created_at DESC LIMIT 500", (center_id,teacher_id,student_id,student_id)).fetchall()
        elif profile["role"] != "admin":
            raise HTTPException(status_code=403, detail="Insufficient permissions")
        if student_id: can_access_student(conn,profile,student_id)
        return conn.execute("SELECT id,student_id,group_id,teacher_id,points,reason,created_at FROM scores WHERE center_id=%s AND (%s IS NULL OR student_id=%s) ORDER BY created_at DESC LIMIT 500", (center_id,student_id,student_id)).fetchall()

@app.post("/v1/attendance", status_code=201)
def add_attendance(payload: AttendanceInput, session=Depends(require_roles("admin","teacher")), database=Depends(db_pool)):
    if payload.status not in {"present","absent","late","excused"}:
        raise HTTPException(status_code=422, detail="Invalid attendance status")
    profile = session["profile"]
    center_id = require_center(profile)
    with database.connection() as conn:
        if profile["role"] == "teacher":
            teacher_id = teacher_group_check(conn, profile, payload.group_id, payload.student_id)
        else:
            teacher_id = None
            can_access_student(conn, profile, payload.student_id)
            if not conn.execute("SELECT 1 FROM study_groups WHERE id=%s AND center_id=%s", (payload.group_id, center_id)).fetchone():
                raise HTTPException(status_code=404, detail="Guruh topilmadi")
        return conn.execute(
            """INSERT INTO attendance(student_id,group_id,teacher_id,attendance_date,status,note,center_id)
               VALUES(%s,%s,%s,CURRENT_DATE,%s,%s,%s)
               ON CONFLICT(student_id,group_id,attendance_date) DO UPDATE SET
                 teacher_id=EXCLUDED.teacher_id,status=EXCLUDED.status,note=EXCLUDED.note
               WHERE attendance.center_id=EXCLUDED.center_id
               RETURNING id,student_id,group_id,teacher_id,attendance_date,status,note,created_at""",
            (payload.student_id,payload.group_id,teacher_id,payload.status,payload.note,center_id),
        ).fetchone()

@app.get("/v1/attendance")
def list_attendance(student_id: Optional[UUID]=Query(default=None), session=Depends(current_user), database=Depends(db_pool)):
    profile = center_profile(session, database)
    center_id = profile["center_id"]
    with database.connection() as conn:
        if profile["role"] == "student":
            own = conn.execute("SELECT id FROM students WHERE user_id=%s AND center_id=%s", (profile["id"],center_id)).fetchone()
            if not own: return []
            student_id = student_id or own["id"]
        elif profile["role"] == "parent":
            ids = [r["student_id"] for r in conn.execute("SELECT student_id FROM parent_student_links WHERE parent_user_id=%s AND center_id=%s", (profile["id"],center_id)).fetchall()]
            if student_id and student_id not in ids: raise HTTPException(status_code=403, detail="Ruxsat yo'q")
            if not ids: return []
            return conn.execute("SELECT id,student_id,group_id,teacher_id,attendance_date,status,note,created_at FROM attendance WHERE center_id=%s AND student_id=ANY(%s) ORDER BY attendance_date DESC LIMIT 500", (center_id,ids)).fetchall()
        elif profile["role"] == "teacher":
            teacher_id = teacher_for(profile,conn)
            if student_id: can_access_student(conn,profile,student_id)
            return conn.execute("SELECT id,student_id,group_id,teacher_id,attendance_date,status,note,created_at FROM attendance WHERE center_id=%s AND teacher_id=%s AND (%s IS NULL OR student_id=%s) ORDER BY attendance_date DESC LIMIT 500", (center_id,teacher_id,student_id,student_id)).fetchall()
        elif profile["role"] != "admin":
            raise HTTPException(status_code=403, detail="Insufficient permissions")
        if student_id: can_access_student(conn,profile,student_id)
        return conn.execute("SELECT id,student_id,group_id,teacher_id,attendance_date,status,note,created_at FROM attendance WHERE center_id=%s AND (%s IS NULL OR student_id=%s) ORDER BY attendance_date DESC LIMIT 500", (center_id,student_id,student_id)).fetchall()

@app.post("/v1/admin/payments", status_code=201)
def add_payment(payload: PaymentInput, session=Depends(require_roles("admin")), database=Depends(db_pool)):
    if payload.status not in {"paid","pending","cancelled","refunded"}:
        raise HTTPException(status_code=422, detail="Invalid payment status")
    profile = session["profile"]
    center_id = require_center(profile)
    with database.connection() as conn:
        can_access_student(conn, profile, payload.student_id)
        return conn.execute(
            """INSERT INTO payments(student_id,amount,payment_date,period_month,method,status,note,center_id)
               VALUES(%s,%s,COALESCE(%s::date,CURRENT_DATE),%s::date,%s,%s,%s,%s)
               RETURNING id,student_id,amount,currency,payment_date,period_month,method,status,note,created_at""",
            (payload.student_id,payload.amount,payload.payment_date,payload.period_month,payload.method,payload.status,payload.note,center_id),
        ).fetchone()

@app.get("/v1/payments")
def list_payments(student_id: Optional[UUID]=Query(default=None), session=Depends(current_user), database=Depends(db_pool)):
    profile = center_profile(session, database)
    center_id = profile["center_id"]
    with database.connection() as conn:
        if profile["role"] == "student":
            own = conn.execute("SELECT id FROM students WHERE user_id=%s AND center_id=%s", (profile["id"],center_id)).fetchone()
            if not own: return []
            student_id = student_id or own["id"]
        elif profile["role"] == "parent":
            ids = [r["student_id"] for r in conn.execute("SELECT student_id FROM parent_student_links WHERE parent_user_id=%s AND center_id=%s", (profile["id"],center_id)).fetchall()]
            if student_id and student_id not in ids: raise HTTPException(status_code=403, detail="Ruxsat yo'q")
            if not ids: return []
            return conn.execute("SELECT id,student_id,amount,currency,payment_date,period_month,method,status,note,created_at FROM payments WHERE center_id=%s AND student_id=ANY(%s) ORDER BY payment_date DESC LIMIT 500", (center_id,ids)).fetchall()
        elif profile["role"] == "teacher":
            raise HTTPException(status_code=403, detail="Teachers cannot access payment records")
        elif profile["role"] != "admin":
            raise HTTPException(status_code=403, detail="Insufficient permissions")
        if student_id: can_access_student(conn,profile,student_id)
        return conn.execute("SELECT id,student_id,amount,currency,payment_date,period_month,method,status,note,created_at FROM payments WHERE center_id=%s AND (%s IS NULL OR student_id=%s) ORDER BY payment_date DESC LIMIT 500", (center_id,student_id,student_id)).fetchall()

@app.get("/v1/homework")
def list_homework(student_id: Optional[UUID] = Query(default=None), session=Depends(current_user), database=Depends(db_pool)):
    profile = center_profile(session, database)
    with database.connection() as conn:
        if profile["role"] == "student":
            own = conn.execute("SELECT id FROM students WHERE user_id=%s AND center_id=%s", (profile["id"], profile["center_id"])).fetchone()
            student_id = student_id or (own["id"] if own else None)
        elif profile["role"] == "parent":
            links = conn.execute("SELECT student_id FROM parent_student_links WHERE parent_user_id=%s AND center_id=%s", (profile["id"], profile["center_id"])).fetchall()
            ids = [x["student_id"] for x in links]
            if student_id and student_id not in ids: raise HTTPException(status_code=403, detail="Ruxsat yo'q")
            if not ids: return []
            return conn.execute("SELECT id,student_id,group_id,teacher_id,assigned_date,title,content,completion_status,readiness_score,teacher_comment,created_at,updated_at FROM homework WHERE center_id=%s AND student_id=ANY(%s) ORDER BY assigned_date DESC LIMIT 500", (profile["center_id"], ids)).fetchall()
        elif profile["role"] == "teacher":
            if student_id: can_access_student(conn, profile, student_id)
            return conn.execute("SELECT h.id,h.student_id,h.group_id,h.teacher_id,h.assigned_date,h.title,h.content,h.completion_status,h.readiness_score,h.teacher_comment,h.created_at,h.updated_at FROM homework h JOIN teachers t ON t.id=h.teacher_id WHERE h.center_id=%s AND t.user_id=%s ORDER BY h.assigned_date DESC LIMIT 500", (profile["center_id"], profile["id"])).fetchall()
        if student_id: can_access_student(conn, profile, student_id)
        return conn.execute("SELECT id,student_id,group_id,teacher_id,assigned_date,title,content,completion_status,readiness_score,teacher_comment,created_at,updated_at FROM homework WHERE center_id=%s AND (%s IS NULL OR student_id=%s) ORDER BY assigned_date DESC LIMIT 500", (profile["center_id"], student_id, student_id)).fetchall()

@app.post("/v1/homework", status_code=201)
def create_homework(payload: HomeworkInput, session=Depends(require_roles("admin","teacher")), database=Depends(db_pool)):
    profile = center_profile(session, database)
    with database.connection() as conn:
        teacher_id = teacher_group_check(conn, profile, payload.group_id, payload.student_id) if profile["role"] == "teacher" else None
        if profile["role"] == "admin" and not conn.execute("SELECT 1 FROM students WHERE id=%s AND center_id=%s", (payload.student_id, profile["center_id"])).fetchone():
            raise HTTPException(status_code=404, detail="O'quvchi topilmadi")
        return conn.execute("""INSERT INTO homework(student_id,group_id,teacher_id,assigned_date,title,content,completion_status,readiness_score,teacher_comment,center_id)
            VALUES(%s,%s,%s,COALESCE(%s::date,CURRENT_DATE),%s,%s,%s,%s,%s,%s)
            RETURNING id,student_id,group_id,teacher_id,assigned_date,title,content,completion_status,readiness_score,teacher_comment,created_at,updated_at""",
            (payload.student_id,payload.group_id,teacher_id,payload.assigned_date,payload.title.strip(),payload.content,payload.completion_status,payload.readiness_score,payload.teacher_comment,profile["center_id"])).fetchone()

@app.get("/v1/tests")
def list_tests(session=Depends(current_user), database=Depends(db_pool)):
    profile = center_profile(session, database)
    with database.connection() as conn:
        if profile["role"] == "teacher":
            return conn.execute("SELECT id,title,subject,group_id,teacher_id,duration_minutes,questions,anchor_calibrated,created_at,updated_at FROM assessment_tests WHERE center_id=%s AND teacher_id=(SELECT id FROM teachers WHERE user_id=%s) ORDER BY created_at DESC LIMIT 300", (profile["center_id"],profile["id"])).fetchall()
        if profile["role"] in ("student","parent"):
            if profile["role"] == "student":
                st = conn.execute("SELECT id FROM students WHERE user_id=%s AND center_id=%s",(profile["id"],profile["center_id"])).fetchone()
                ids = [st["id"]] if st else []
            else:
                ids = [r["student_id"] for r in conn.execute("SELECT student_id FROM parent_student_links WHERE parent_user_id=%s AND center_id=%s",(profile["id"],profile["center_id"])).fetchall()]
            if not ids: return []
            return conn.execute("SELECT DISTINCT t.id,t.title,t.subject,t.group_id,t.teacher_id,t.duration_minutes,t.questions,t.anchor_calibrated,t.created_at,t.updated_at FROM assessment_tests t JOIN enrollments e ON e.group_id=t.group_id WHERE t.center_id=%s AND e.student_id=ANY(%s) AND e.status='active' ORDER BY t.created_at DESC LIMIT 300",(profile["center_id"],ids)).fetchall()
        return conn.execute("SELECT id,title,subject,group_id,teacher_id,duration_minutes,questions,anchor_calibrated,created_at,updated_at FROM assessment_tests WHERE center_id=%s ORDER BY created_at DESC LIMIT 300",(profile["center_id"],)).fetchall()

@app.post("/v1/tests", status_code=201)
def create_test(payload: TestInput, session=Depends(require_roles("admin","teacher")), database=Depends(db_pool)):
    profile = center_profile(session, database)
    with database.connection() as conn:
        if not conn.execute("SELECT 1 FROM study_groups WHERE id=%s AND center_id=%s", (payload.group_id, profile["center_id"])).fetchone():
            raise HTTPException(status_code=404, detail="Guruh topilmadi")
        if profile["role"] == "teacher":
            teacher_id = teacher_for(profile, conn)
            if not conn.execute("SELECT 1 FROM study_groups WHERE id=%s AND teacher_id=%s AND center_id=%s",(payload.group_id,teacher_id,profile["center_id"])).fetchone():
                raise HTTPException(status_code=403, detail="Guruhga ruxsat yo'q")
        else:
            teacher_id = None
        return conn.execute("""INSERT INTO assessment_tests(title,subject,group_id,teacher_id,duration_minutes,questions,anchor_calibrated,center_id)
            VALUES(%s,%s,%s,%s,%s,%s::jsonb,%s,%s)
            RETURNING id,title,subject,group_id,teacher_id,duration_minutes,questions,anchor_calibrated,created_at,updated_at""",
            (payload.title.strip(),payload.subject,payload.group_id,teacher_id,payload.duration_minutes,__import__("json").dumps(payload.questions),payload.anchor_calibrated,profile["center_id"])).fetchone()

@app.get("/v1/test-attempts")
def list_test_attempts(student_id: Optional[UUID] = Query(default=None), session=Depends(current_user), database=Depends(db_pool)):
    profile = center_profile(session, database)
    with database.connection() as conn:
        if profile["role"] in ("student","parent"):
            if profile["role"] == "student":
                own=conn.execute("SELECT id FROM students WHERE user_id=%s AND center_id=%s",(profile["id"],profile["center_id"])).fetchone()
                ids=[own["id"]] if own else []
            else:
                ids=[r["student_id"] for r in conn.execute("SELECT student_id FROM parent_student_links WHERE parent_user_id=%s AND center_id=%s",(profile["id"],profile["center_id"])).fetchall()]
            if student_id and student_id not in ids: raise HTTPException(status_code=403,detail="Ruxsat yo'q")
            if not ids: return []
            return conn.execute("SELECT id,attempt_key,test_id,student_id,group_id,mode,answers,correct_count,wrong_count,percentage,wrong_questions,uncertain_questions,rasch_theta,rasch_se,submitted_at,created_at FROM test_attempts WHERE center_id=%s AND student_id=ANY(%s) ORDER BY submitted_at DESC LIMIT 500",(profile["center_id"],ids)).fetchall()
        if profile["role"] == "teacher":
            if student_id: can_access_student(conn,profile,student_id)
            return conn.execute("SELECT a.id,a.attempt_key,a.test_id,a.student_id,a.group_id,a.mode,a.answers,a.correct_count,a.wrong_count,a.percentage,a.wrong_questions,a.uncertain_questions,a.rasch_theta,a.rasch_se,a.submitted_at,a.created_at FROM test_attempts a JOIN teachers t ON t.id=(SELECT teacher_id FROM assessment_tests WHERE id=a.test_id) WHERE a.center_id=%s AND t.user_id=%s AND (%s IS NULL OR a.student_id=%s) ORDER BY a.submitted_at DESC LIMIT 500",(profile["center_id"],profile["id"],student_id,student_id)).fetchall()
        return conn.execute("SELECT id,attempt_key,test_id,student_id,group_id,mode,answers,correct_count,wrong_count,percentage,wrong_questions,uncertain_questions,rasch_theta,rasch_se,submitted_at,created_at FROM test_attempts WHERE center_id=%s AND (%s IS NULL OR student_id=%s) ORDER BY submitted_at DESC LIMIT 500",(profile["center_id"],student_id,student_id)).fetchall()

@app.post("/v1/test-attempts", status_code=201)
def create_test_attempt(payload: AttemptInput, session=Depends(require_roles("student","admin","teacher")), database=Depends(db_pool)):
    profile = center_profile(session, database)
    with database.connection() as conn:
        if profile["role"] == "student":
            st=conn.execute("SELECT id FROM students WHERE user_id=%s AND center_id=%s",(profile["id"],profile["center_id"])).fetchone()
            if not st or st["id"] != payload.student_id: raise HTTPException(status_code=403,detail="Ruxsat yo'q")
        elif profile["role"] == "teacher":
            teacher_group_check(conn,profile,payload.group_id,payload.student_id)
        else:
            can_access_student(conn, profile, payload.student_id)
            if not conn.execute("SELECT 1 FROM study_groups WHERE id=%s AND center_id=%s",(payload.group_id,profile["center_id"])).fetchone():
                raise HTTPException(status_code=404,detail="Guruh topilmadi")
        if not conn.execute("SELECT 1 FROM assessment_tests WHERE id=%s AND group_id=%s AND center_id=%s",(payload.test_id,payload.group_id,profile["center_id"])).fetchone():
            raise HTTPException(status_code=404,detail="Test topilmadi")
        row = conn.execute("""INSERT INTO test_attempts(attempt_key,test_id,student_id,group_id,mode,answers,correct_count,wrong_count,percentage,wrong_questions,uncertain_questions,rasch_theta,rasch_se,submitted_at,center_id)
            VALUES(%s,%s,%s,%s,%s,%s::jsonb,%s,%s,%s,%s,%s,%s,%s,NOW(),%s)
            ON CONFLICT(attempt_key) DO NOTHING
            RETURNING id,attempt_key,test_id,student_id,group_id,mode,answers,correct_count,wrong_count,percentage,wrong_questions,uncertain_questions,rasch_theta,rasch_se,submitted_at,created_at""",
            (payload.attempt_key,payload.test_id,payload.student_id,payload.group_id,payload.mode,__import__("json").dumps(payload.answers),payload.correct_count,payload.wrong_count,payload.percentage,payload.wrong_questions,payload.uncertain_questions,payload.rasch_theta,payload.rasch_se,profile["center_id"])).fetchone()
        if row:
            return row
        existing = conn.execute("SELECT id,attempt_key,test_id,student_id,group_id,mode,answers,correct_count,wrong_count,percentage,wrong_questions,uncertain_questions,rasch_theta,rasch_se,submitted_at,created_at FROM test_attempts WHERE attempt_key=%s AND center_id=%s", (payload.attempt_key,profile["center_id"])).fetchone()
        if not existing:
            raise HTTPException(status_code=409, detail="Urinish kaliti boshqa markazda ishlatilgan")
        if existing["student_id"] != payload.student_id or existing["test_id"] != payload.test_id:
            raise HTTPException(status_code=409, detail="Urinish kaliti avval boshqa topshiriqda ishlatilgan")
        return existing

@app.get("/v1/notifications")
def list_notifications(session=Depends(current_user), database=Depends(db_pool)):
    profile=center_profile(session,database)
    with database.connection() as conn:
        if profile["role"] == "student":
            ids=[r["id"] for r in conn.execute("SELECT id FROM students WHERE user_id=%s AND center_id=%s",(profile["id"],profile["center_id"])).fetchall()]
        elif profile["role"] == "parent":
            ids=[r["student_id"] for r in conn.execute("SELECT student_id FROM parent_student_links WHERE parent_user_id=%s AND center_id=%s",(profile["id"],profile["center_id"])).fetchall()]
        elif profile["role"] == "teacher":
            return conn.execute("SELECT id,student_id,type,title,message,is_read,sent_telegram,created_at_epoch,created_at FROM notifications WHERE center_id=%s ORDER BY created_at DESC LIMIT 500",(profile["center_id"],)).fetchall()
        else:
            ids=None
        if ids is not None:
            if not ids: return []
            return conn.execute("SELECT id,student_id,type,title,message,is_read,sent_telegram,created_at_epoch,created_at FROM notifications WHERE center_id=%s AND student_id=ANY(%s) ORDER BY created_at DESC LIMIT 500",(profile["center_id"],ids)).fetchall()
        return conn.execute("SELECT id,student_id,type,title,message,is_read,sent_telegram,created_at_epoch,created_at FROM notifications WHERE center_id=%s ORDER BY created_at DESC LIMIT 500",(profile["center_id"],)).fetchall()

@app.post("/v1/notifications", status_code=201)
def create_notification(payload: NotificationInput, session=Depends(require_roles("admin","teacher")), database=Depends(db_pool)):
    profile=center_profile(session,database)
    with database.connection() as conn:
        student_row = conn.execute("SELECT id FROM students WHERE id=%s AND center_id=%s", (payload.student_id, profile["center_id"])).fetchone()
        if not student_row:
            raise HTTPException(status_code=404, detail="O'quvchi topilmadi")
        if profile["role"] == "teacher":
            can_access_student(conn, profile, payload.student_id)
        return conn.execute("""INSERT INTO notifications(student_id,type,title,message,is_read,sent_telegram,created_at_epoch,center_id)
            VALUES(%s,%s,%s,%s,FALSE,%s,%s,%s)
            RETURNING id,student_id,type,title,message,is_read,sent_telegram,created_at_epoch,created_at""",
            (payload.student_id,payload.type,payload.title,payload.message,payload.sent_telegram,int(datetime.now(timezone.utc).timestamp()),profile["center_id"])).fetchone()


@app.post("/v1/notifications/{notification_id}/read")
def mark_notification_read(notification_id: UUID, session=Depends(current_user), database=Depends(db_pool)):
    profile = center_profile(session, database)
    with database.connection() as conn:
        if profile["role"] == "student":
            own = conn.execute("SELECT id FROM students WHERE user_id=%s AND center_id=%s", (profile["id"], profile["center_id"])).fetchone()
            allowed_ids = [own["id"]] if own else []
        elif profile["role"] == "parent":
            allowed_ids = [r["student_id"] for r in conn.execute("SELECT student_id FROM parent_student_links WHERE parent_user_id=%s AND center_id=%s", (profile["id"], profile["center_id"])).fetchall()]
        else:
            allowed_ids = None
        if allowed_ids is not None:
            row = conn.execute("UPDATE notifications SET is_read=TRUE,updated_at=NOW() WHERE id=%s AND center_id=%s AND student_id=ANY(%s) RETURNING id,is_read", (notification_id,profile["center_id"],allowed_ids)).fetchone()
        else:
            row = conn.execute("UPDATE notifications SET is_read=TRUE,updated_at=NOW() WHERE id=%s AND center_id=%s RETURNING id,is_read", (notification_id,profile["center_id"])).fetchone()
        if not row:
            raise HTTPException(status_code=404, detail="Bildirishnoma topilmadi")
    return row
