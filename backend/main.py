import os
import hashlib
import json
import re
import hmac
from typing import Any
from fastapi.encoders import jsonable_encoder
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
    numbers = [int(x) for x in re.findall(r"\d+", tag)[:3]]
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


class LegacySessionInput(BaseModel):
    role: str = Field(min_length=3, max_length=24)
    key: str = Field(min_length=32, max_length=128)
    center_name: Optional[str] = Field(default=None, max_length=120)
    setup_master: bool = False


class LegacySqlInput(BaseModel):
    query: str = Field(min_length=8, max_length=16000)
    params: list[Any] = Field(default_factory=list, max_length=100)


def db_pool() -> ConnectionPool:
    if pool is None:
        raise HTTPException(status_code=503, detail="Database is not configured")
    return pool


LEGACY_ALLOWED_SQL = set(["select * from centers where id = $1::text limit 1","select * from teachers where center_id = $1::text order by full_name asc","select * from study_groups where center_id = $1::text order by name asc","select * from students where center_id = $1::text order by full_name asc","select * from attendance_records where center_id = $1::text order by date desc","select * from homework_records where center_id = $1::text order by assigned_date desc","select * from assessment_tests where center_id = $1::text order by created_at_epoch desc","select * from test_attempts where center_id = $1::text order by submitted_at_epoch desc","select * from payment_records where center_id = $1::text order by payment_date desc","select * from notification_records where center_id = $1::text order by created_at_epoch desc","select * from parent_portals where portal_key = $1::text limit 1","select * from teachers where center_id = $1::text and teacher_uid = $2::text limit 1","select * from admin_portals where admin_key = $1::text limit 1","insert into centers ( id, owner_uid, name, member_uids, admin_uids, admin_code_hash, last_admin_key, test_weight, attendance_weight, homework_weight, parent_portal_enabled, version, created_at_epoch, updated_at_epoch ) values ( $1::text, $2::text, $3::text, $4::jsonb, $5::jsonb, $6::text, $7::text, 50, 25, 25, true, 1, $8::bigint, $8::bigint )","insert into admin_portals ( admin_key, center_id, center_name, owner_uid, active, version, created_at_epoch, updated_at_epoch ) values ( $1::text, $2::text, $3::text, $4::text, true, 1, $5::bigint, $5::bigint ) on conflict (admin_key) do update set center_id = excluded.center_id, center_name = excluded.center_name, owner_uid = excluded.owner_uid, active = true, updated_at_epoch = excluded.updated_at_epoch","insert into admin_portals ( admin_key, center_id, center_name, owner_uid, active, version, created_at_epoch, updated_at_epoch ) values ( $1::text, $2::text, $3::text, $4::text, true, 1, $5::bigint, $5::bigint ) on conflict (admin_key) do update set center_id = excluded.center_id, center_name = excluded.center_name, active = true, version = admin_portals.version + 1, updated_at_epoch = excluded.updated_at_epoch","update centers set admin_code_hash = $1::text, last_admin_key = $1::text, version = version + 1, updated_at_epoch = $2::bigint where id = $3::text","delete from admin_portals where admin_key = $1::text","select * from teachers where invite_key = $1::text limit 1","update teachers set teacher_uid = $1::text, member_uids = $2::jsonb, version = version + 1, updated_at_epoch = $3::bigint where id = $4::text","update study_groups set teacher_uid = $1::text, updated_at_epoch = $2::bigint where center_id = $3::text and (assigned_teacher_id = $4::text or id = any(select jsonb_array_elements_text($5::jsonb)))","update centers set name = $1::text, test_weight = $2::bigint, attendance_weight = $3::bigint, homework_weight = $4::bigint, parent_portal_enabled = $5::boolean, version = version + 1, updated_at_epoch = $6::bigint where id = $7::text","update centers set latest_app_version_code = $1::bigint, latest_app_version_name = $2::text, update_download_url = $3::text, update_notes = $4::text, github_update_repo = $5::text, version = version + 1, updated_at_epoch = $6::bigint where id = $7::text","insert into teachers ( id, center_id, owner_uid, teacher_uid, member_uids, full_name, email, phone, subject, active, portal_login, portal_code, invite_key, last_invite_key, assigned_group_ids, can_manage_students, can_manage_tests, can_manage_payments, salary_percent, version, created_at_epoch, updated_at_epoch ) values ( $1::text, $2::text, $3::text, $4::text, $5::jsonb, $6::text, $7::text, $8::text, $9::text, $10::boolean, $11::text, $12::text, $13::text, '', $14::jsonb, $15::boolean, $16::boolean, $17::boolean, $18::double precision, $19::bigint, $20::bigint, $20::bigint ) on conflict (id) do update set member_uids = excluded.member_uids, full_name = excluded.full_name, phone = excluded.phone, subject = excluded.subject, portal_login = excluded.portal_login, portal_code = excluded.portal_code, invite_key = excluded.invite_key, assigned_group_ids = excluded.assigned_group_ids, can_manage_students = excluded.can_manage_students, can_manage_tests = excluded.can_manage_tests, can_manage_payments = excluded.can_manage_payments, salary_percent = excluded.salary_percent, version = excluded.version, updated_at_epoch = excluded.updated_at_epoch","update study_groups set assigned_teacher_id = $1::text, teacher_name = $2::text, teacher_uid = $3::text, version = version + 1, updated_at_epoch = $4::bigint where id = $5::text","update students set teacher_uid = $1::text, version = version + 1, updated_at_epoch = $2::bigint where id = $3::text","update study_groups set assigned_teacher_id = '', version = version + 1, updated_at_epoch = $1::bigint where id = $2::text","update teachers set active = $1::boolean, version = version + 1, updated_at_epoch = $2::bigint where id = $3::text","delete from teachers where id = $1::text","update study_groups set teacher_uid = $1::text, updated_at_epoch = $2::bigint where id = $3::text","update students set teacher_uid = $1::text, updated_at_epoch = $2::bigint where id = $3::text","insert into study_groups ( id, center_id, owner_uid, teacher_uid, member_uids, name, subject, teacher_name, schedule_days, lesson_time, assigned_teacher_id, version, created_at_epoch, updated_at_epoch ) values ( $1::text, $2::text, $3::text, $4::text, $5::jsonb, $6::text, $7::text, $8::text, $9::text, $10::text, $11::text, $12::bigint, $13::bigint, $13::bigint ) on conflict (id) do update set teacher_uid = excluded.teacher_uid, member_uids = excluded.member_uids, name = excluded.name, subject = excluded.subject, teacher_name = excluded.teacher_name, schedule_days = excluded.schedule_days, lesson_time = excluded.lesson_time, assigned_teacher_id = excluded.assigned_teacher_id, version = excluded.version, updated_at_epoch = excluded.updated_at_epoch","update students set group_id = '', group_name = 'guruhsiz', updated_at_epoch = $1::bigint where center_id = $2::text and group_id = $3::text","delete from study_groups where id = $1::text and center_id = $2::text","update students set group_id = $1::text, group_name = $2::text, subject = $3::text, teacher_uid = $4::text, member_uids = $5::jsonb, version = $6::bigint, updated_at_epoch = $7::bigint where id = $8::text and center_id = $9::text","insert into students ( id, center_id, owner_uid, teacher_uid, member_uids, full_name, phone, parent_phone, group_id, group_name, subject, enrolled_date, monthly_fee, discount_percent, portal_login, portal_code, portal_key, version, created_at_epoch, updated_at_epoch ) values ( $1::text, $2::text, $3::text, $4::text, $5::jsonb, $6::text, $7::text, $8::text, $9::text, $10::text, $11::text, $12::text, $13::double precision, $14::double precision, $15::text, $16::text, $17::text, $18::bigint, $19::bigint, $19::bigint ) on conflict (id) do update set teacher_uid = excluded.teacher_uid, member_uids = excluded.member_uids, full_name = excluded.full_name, phone = excluded.phone, parent_phone = excluded.parent_phone, group_id = excluded.group_id, group_name = excluded.group_name, subject = excluded.subject, enrolled_date = excluded.enrolled_date, monthly_fee = excluded.monthly_fee, discount_percent = excluded.discount_percent, portal_login = excluded.portal_login, portal_code = excluded.portal_code, portal_key = excluded.portal_key, version = excluded.version, updated_at_epoch = excluded.updated_at_epoch","delete from parent_portals where portal_key = $1::text","delete from students where id = $1::text and center_id = $2::text","insert into parent_portals ( portal_key, center_id, center_name, student_id, student_name, group_name, subject, teacher_name, enrolled_date, portal_login, parent_portal_enabled, overall_rating_score, average_test_percent, attendance_percent, homework_completion_percent, average_readiness_score, rasch_theta, has_rasch_theta, rasch_level_uz, present_count, absent_count, late_count, excused_count, current_month_due, current_month_paid, current_month_debt, test_scores_history_json, recent_tests_json, recent_attendance_json, recent_homework_json, recent_payments_json, recent_alerts_json, version, created_at_epoch, updated_at_epoch ) values ( $1::text, $2::text, $3::text, $4::text, $5::text, $6::text, $7::text, $8::text, $9::text, $10::text, $11::boolean, $12::double precision, $13::double precision, $14::double precision, $15::double precision, $16::double precision, $17::double precision, $18::boolean, $19::text, $20::bigint, $21::bigint, $22::bigint, $23::bigint, $24::double precision, $25::double precision, $26::double precision, $27::jsonb, $28::text, $29::text, $30::text, $31::text, $32::text, 1, $33::bigint, $33::bigint ) on conflict (portal_key) do update set center_id = excluded.center_id, center_name = excluded.center_name, student_id = excluded.student_id, student_name = excluded.student_name, group_name = excluded.group_name, subject = excluded.subject, teacher_name = excluded.teacher_name, enrolled_date = excluded.enrolled_date, portal_login = excluded.portal_login, parent_portal_enabled = excluded.parent_portal_enabled, overall_rating_score = excluded.overall_rating_score, average_test_percent = excluded.average_test_percent, attendance_percent = excluded.attendance_percent, homework_completion_percent = excluded.homework_completion_percent, average_readiness_score = excluded.average_readiness_score, rasch_theta = excluded.rasch_theta, has_rasch_theta = excluded.has_rasch_theta, rasch_level_uz = excluded.rasch_level_uz, present_count = excluded.present_count, absent_count = excluded.absent_count, late_count = excluded.late_count, excused_count = excluded.excused_count, current_month_due = excluded.current_month_due, current_month_paid = excluded.current_month_paid, current_month_debt = excluded.current_month_debt, test_scores_history_json = excluded.test_scores_history_json, recent_tests_json = excluded.recent_tests_json, recent_attendance_json = excluded.recent_attendance_json, recent_homework_json = excluded.recent_homework_json, recent_payments_json = excluded.recent_payments_json, recent_alerts_json = excluded.recent_alerts_json, version = parent_portals.version + 1, updated_at_epoch = excluded.updated_at_epoch","select * from students where portal_key = $1::text limit 1","insert into attendance_records ( id, center_id, owner_uid, teacher_uid, member_uids, student_id, group_id, date, month_key, status, note, version, created_at_epoch, updated_at_epoch ) values ( $1::text, $2::text, $3::text, $4::text, $5::jsonb, $6::text, $7::text, $8::text, $9::text, $10::text, $11::text, $12::bigint, $13::bigint, $13::bigint ) on conflict (id) do update set status = excluded.status, note = excluded.note, version = excluded.version, updated_at_epoch = excluded.updated_at_epoch","insert into homework_records ( id, center_id, owner_uid, teacher_uid, member_uids, student_id, group_id, assigned_date, title, content, completion_status, readiness_score, teacher_comment, version, created_at_epoch, updated_at_epoch ) values ( $1::text, $2::text, $3::text, $4::text, $5::jsonb, $6::text, $7::text, $8::text, $9::text, $10::text, $11::text, $12::bigint, $13::text, 1, $14::bigint, $14::bigint ) on conflict (id) do update set title = excluded.title, content = excluded.content, completion_status = excluded.completion_status, readiness_score = excluded.readiness_score, teacher_comment = excluded.teacher_comment, version = homework_records.version + 1, updated_at_epoch = excluded.updated_at_epoch","insert into homework_records ( id, center_id, owner_uid, teacher_uid, member_uids, student_id, group_id, assigned_date, title, content, completion_status, readiness_score, teacher_comment, version, created_at_epoch, updated_at_epoch ) values ( $1::text, $2::text, $3::text, $4::text, $5::jsonb, $6::text, $7::text, $8::text, $9::text, '', $10::text, $11::bigint, $12::text, 1, $13::bigint, $13::bigint ) on conflict (id) do update set title = excluded.title, completion_status = excluded.completion_status, readiness_score = excluded.readiness_score, teacher_comment = excluded.teacher_comment, version = homework_records.version + 1, updated_at_epoch = excluded.updated_at_epoch","insert into assessment_tests ( id, center_id, owner_uid, teacher_uid, member_uids, title, subject, group_id, duration_minutes, question_count, questions_json, anchor_calibrated, version, created_at_epoch, updated_at_epoch ) values ( $1::text, $2::text, $3::text, $4::text, $5::jsonb, $6::text, $7::text, $8::text, $9::bigint, $10::bigint, $11::jsonb, $12::boolean, 1, $13::bigint, $13::bigint )","delete from test_attempts where test_id = $1::text and center_id = $2::text","delete from assessment_tests where id = $1::text and center_id = $2::text","select * from test_attempts where id = $1::text limit 1","insert into test_attempts ( id, center_id, owner_uid, teacher_uid, member_uids, attempt_key, test_id, test_title, student_id, group_id, mode, answers_json, correct_count, wrong_count, percentage, wrong_questions_json, uncertain_questions_json, rasch_theta, rasch_se, submitted_at_epoch, version, created_at_epoch, updated_at_epoch ) values ( $1::text, $2::text, $3::text, $4::text, $5::jsonb, $1::text, $6::text, $7::text, $8::text, $9::text, $10::text, $11::jsonb, $12::bigint, $13::bigint, $14::double precision, $15::jsonb, $16::jsonb, $17::double precision, $18::double precision, $19::bigint, 1, $19::bigint, $19::bigint )","insert into payment_records ( id, center_id, owner_uid, teacher_uid, member_uids, student_id, student_name, month_key, monthly_fee, discount_amount, paid_amount, debt_amount, payment_date, payment_type, note, version, created_at_epoch, updated_at_epoch ) values ( $1::text, $2::text, $3::text, $4::text, $5::jsonb, $6::text, $7::text, $8::text, $9::double precision, $10::double precision, $11::double precision, $12::double precision, $13::text, $14::text, $15::text, 1, $16::bigint, $16::bigint )","insert into notification_records ( id, center_id, owner_uid, teacher_uid, member_uids, student_id, student_name, type, title, message, read, sent_telegram, created_at_epoch, version, updated_at_epoch ) values ( $1::text, $2::text, $3::text, $4::text, $5::jsonb, $6::text, $7::text, $8::text, $9::text, $10::text, false, $11::boolean, $12::bigint, 1, $12::bigint )","update notification_records set read = true, version = version + 1, updated_at_epoch = $1::bigint where id = $2::text","select * from students where id = $1::text limit 1","select * from test_attempts where center_id = $1::text and student_id = $2::text order by submitted_at_epoch desc","select code_hash from super_admin_config where id = 'master' limit 1","insert into super_admin_config (id, code_hash, updated_at_epoch) values ('master', $1::text, $2::bigint) on conflict (id) do nothing","select * from centers order by created_at_epoch desc","select center_id, count(*) as cnt from students group by center_id","select center_id, count(*) as cnt from teachers group by center_id","select center_id, count(*) as cnt from study_groups group by center_id","select center_id, count(*) as cnt from test_attempts group by center_id","select center_id, coalesce(sum(paid_amount), 0) as paid_sum from payment_records group by center_id","select * from global_announcements order by created_at_epoch desc limit 20","insert into centers ( id, owner_uid, name, member_uids, admin_uids, admin_code_hash, last_admin_key, test_weight, attendance_weight, homework_weight, parent_portal_enabled, status, plan, max_students, render_portal_url, version, created_at_epoch, updated_at_epoch ) values ( $1::text, $2::text, $3::text, $4::jsonb, $5::jsonb, $6::text, $7::text, 50, 25, 25, true, 'active', $8::text, $9::bigint, $10::text, 1, $11::bigint, $11::bigint )","insert into admin_portals ( admin_key, center_id, center_name, owner_uid, active, version, created_at_epoch, updated_at_epoch ) values ( $1::text, $2::text, $3::text, $4::text, true, 1, $5::bigint, $5::bigint )","update centers set status = $1::text, plan = $2::text, max_students = $3::bigint, render_portal_url = $4::text, latest_app_version_code = $5::bigint, latest_app_version_name = $6::text, update_download_url = $7::text, github_update_repo = $8::text, version = version + 1, updated_at_epoch = $9::bigint where id = $10::text","delete from admin_portals where center_id = $1::text","update centers set latest_app_version_code = case when $1::bigint > 0 then $1::bigint else latest_app_version_code end, latest_app_version_name = case when $2::text <> '' then $2::text else latest_app_version_name end, update_download_url = case when $3::text <> '' then $3::text else update_download_url end, update_notes = case when $4::text <> '' then $4::text else update_notes end, github_update_repo = case when $5::text <> '' then $5::text else github_update_repo end, render_portal_url = case when $6::text <> '' then $6::text else render_portal_url end, version = version + 1, updated_at_epoch = $7::bigint","insert into global_announcements (id, title, message, target_plan, created_at_epoch) values ($1::text, $2::text, $3::text, $4::text, $5::bigint)","select * from centers where status <> 'suspended'","select * from global_announcements order by created_at_epoch desc limit 10"])



LEGACY_ALLOWED_SQL.update({
    "insert into assessment_tests ( id, center_id, owner_uid, teacher_uid, member_uids, title, subject, group_id, duration_minutes, question_count, questions, questions_json, anchor_calibrated, version, created_at_epoch, updated_at_epoch ) values ( \$1::uuid, \$2::text, \$3::text, \$4::text, \$5::jsonb, \$6::text, \$7::text, \$8::text, \$9::integer, \$10::bigint, \$11::jsonb, \$11::jsonb, \$12::boolean, 1, \$13::bigint, \$13::bigint )",
    "select * from test_attempts where attempt_key = \$1::text limit 1",
    "delete from assessment_tests where id::text = \$1::text and center_id = \$2::text",
    "insert into test_attempts ( id, center_id, owner_uid, teacher_uid, member_uids, attempt_key, test_id, test_title, student_id, group_id, mode, answers, answers_json, correct_count, wrong_count, percentage, wrong_questions, uncertain_questions, wrong_questions_json, uncertain_questions_json, rasch_theta, rasch_se, submitted_at, submitted_at_epoch, version, created_at_epoch, updated_at_epoch ) values ( \$1::uuid, \$2::text, \$3::text, \$4::text, \$5::jsonb, \$6::text, \$7::text, \$8::text, \$9::text, \$10::text, \$11::text, \$12::jsonb, \$12::jsonb, \$13::integer, \$14::integer, \$15::numeric, array(select jsonb_array_elements_text(\$16::jsonb)::integer), array(select jsonb_array_elements_text(\$17::jsonb)::integer), \$16::jsonb, \$17::jsonb, \$18::numeric, \$19::numeric, to_timestamp(\$20::bigint), \$20::bigint, 1, \$20::bigint, \$20::bigint )",

    "update students set teacher_uid = $1::text, version = version + 1, updated_at_epoch = $2::bigint where id::text = $3::text",
    "update students set teacher_uid = $1::text, updated_at_epoch = $2::bigint where id::text = $3::text",
    "update students set group_id = $1::text, group_name = $2::text, subject = $3::text, teacher_uid = $4::text, member_uids = $5::jsonb, version = $6::bigint, updated_at_epoch = $7::bigint where id::text = $8::text and center_id = $9::text",
    "insert into students ( id, center_id, owner_uid, teacher_uid, member_uids, full_name, phone, parent_phone, group_id, group_name, subject, enrolled_date, monthly_fee, discount_percent, portal_login, portal_code, portal_key, version, created_at_epoch, updated_at_epoch ) values ( $1::uuid, $2::text, $3::text, $4::text, $5::jsonb, $6::text, $7::text, $8::text, $9::text, $10::text, $11::text, $12::text, $13::double precision, $14::double precision, $15::text, $16::text, $17::text, $18::bigint, $19::bigint, $19::bigint ) on conflict (id) do update set teacher_uid = excluded.teacher_uid, member_uids = excluded.member_uids, full_name = excluded.full_name, phone = excluded.phone, parent_phone = excluded.parent_phone, group_id = excluded.group_id, group_name = excluded.group_name, subject = excluded.subject, enrolled_date = excluded.enrolled_date, monthly_fee = excluded.monthly_fee, discount_percent = excluded.discount_percent, portal_login = excluded.portal_login, portal_code = excluded.portal_code, portal_key = excluded.portal_key, version = excluded.version, updated_at_epoch = excluded.updated_at_epoch",
    "delete from students where id::text = $1::text and center_id = $2::text",
    "select * from students where id::text = $1::text limit 1",
})

def _legacy_normalize_sql(sql: str) -> str:
    return re.sub(r"\s+", " ", sql.strip()).lower()


def _legacy_json_list(value):
    if isinstance(value, list):
        return value
    if isinstance(value, str):
        try:
            decoded = json.loads(value)
            return decoded if isinstance(decoded, list) else []
        except Exception:
            return []
    return []


def _legacy_issue_token(claims: dict) -> str:
    secret = os.getenv("AUTH_JWT_SECRET", "")
    if not secret:
        raise HTTPException(status_code=503, detail="API authentication is not configured")
    now = int(datetime.now(timezone.utc).timestamp())
    payload = {
        **claims,
        "auth_type": "legacy",
        "iss": "talim-nazorati-api",
        "aud": "talim-nazorati-android",
        "iat": now,
        "exp": now + 60 * 60 * 24 * 30,
        "jti": secrets.token_urlsafe(18),
    }
    return jwt.encode(payload, secret, algorithm="HS256")


def _legacy_decode_token(credentials):
    if not credentials or credentials.scheme.lower() != "bearer":
        raise HTTPException(status_code=401, detail="Render sessiyasi talab qilinadi")
    secret = os.getenv("AUTH_JWT_SECRET", "")
    if not secret:
        raise HTTPException(status_code=503, detail="API authentication is not configured")
    try:
        claims = jwt.decode(
            credentials.credentials,
            secret,
            algorithms=["HS256"],
            issuer="talim-nazorati-api",
            audience="talim-nazorati-android",
            options={"require": ["exp", "iat", "sub", "jti"]},
        )
        if claims.get("auth_type") != "legacy":
            raise ValueError("Wrong token type")
        return claims
    except Exception:
        raise HTTPException(status_code=401, detail="Render sessiyasi eskirgan. Qayta kiring.")


@app.post("/v1/legacy/session")
def create_legacy_session(payload: LegacySessionInput, database=Depends(db_pool)):
    role = payload.role.strip().lower()
    key = payload.key.strip().lower()
    now = int(datetime.now(timezone.utc).timestamp())
    claims = {"sub": "", "role": role}

    if role == "admin":
        with database.connection() as conn:
            row = conn.execute(
                """SELECT ap.center_id, ap.owner_uid, ap.active, c.name, c.status
                   FROM admin_portals ap JOIN centers c ON c.id=ap.center_id
                   WHERE ap.admin_key=%s LIMIT 1""",
                (key,),
            ).fetchone()
            if not row:
                center_name = (payload.center_name or "").strip()[:120]
                if not center_name:
                    raise HTTPException(status_code=401, detail="Admin kodi topilmadi")
                center_id = "ctr_" + secrets.token_hex(8)
                owner_uid = "admin_" + center_id
                members = json.dumps([owner_uid])
                conn.execute(
                    """INSERT INTO centers
                       (id,owner_uid,name,member_uids,admin_uids,admin_code_hash,last_admin_key,
                        test_weight,attendance_weight,homework_weight,parent_portal_enabled,
                        version,created_at_epoch,updated_at_epoch)
                       VALUES (%s,%s,%s,%s::jsonb,%s::jsonb,%s,%s,50,25,25,TRUE,1,%s,%s)""",
                    (center_id, owner_uid, center_name, members, members, key, key, now, now),
                )
                conn.execute(
                    """INSERT INTO admin_portals
                       (admin_key,center_id,center_name,owner_uid,active,version,created_at_epoch,updated_at_epoch)
                       VALUES (%s,%s,%s,%s,TRUE,1,%s,%s)""",
                    (key, center_id, center_name, owner_uid, now, now),
                )
                row = {"center_id": center_id, "owner_uid": owner_uid, "active": True, "status": "ACTIVE"}
            if not row["active"]:
                raise HTTPException(status_code=403, detail="Bu Admin kodi o'chirilgan")
            if str(row.get("status") or "").upper() == "SUSPENDED":
                raise HTTPException(status_code=403, detail="Markaz faoliyati vaqtincha to'xtatilgan")
            claims.update({
                "sub": str(row["owner_uid"] or ("admin_" + str(row["center_id"]))),
                "uid": str(row["owner_uid"] or ("admin_" + str(row["center_id"]))),
                "owner_uid": str(row["owner_uid"] or ("admin_" + str(row["center_id"]))),
                "center_id": str(row["center_id"]),
            })

    elif role == "teacher":
        with database.connection() as conn:
            row = conn.execute(
                "SELECT * FROM teachers WHERE invite_key=%s LIMIT 1", (key,)
            ).fetchone()
            if not row or not row["active"]:
                raise HTTPException(status_code=401, detail="Ustoz login yoki kodi noto'g'ri")
            teacher_id = str(row["id"])
            center_id = str(row["center_id"])
            teacher_uid = str(row.get("teacher_uid") or "")
            if not teacher_uid or teacher_uid.startswith("pending_"):
                teacher_uid = "claimed_" + teacher_id
            members = _legacy_json_list(row.get("member_uids"))
            if teacher_uid not in members:
                members.append(teacher_uid)
            conn.execute(
                """UPDATE teachers SET teacher_uid=%s,member_uids=%s::jsonb,
                   version=version+1,updated_at_epoch=%s WHERE id=%s AND center_id=%s""",
                (teacher_uid, json.dumps(members), now, teacher_id, center_id),
            )
            group_ids = _legacy_json_list(row.get("assigned_group_ids"))
            if group_ids:
                conn.execute(
                    """UPDATE study_groups SET teacher_uid=%s,updated_at_epoch=%s
                       WHERE center_id=%s AND (assigned_teacher_id=%s OR id=ANY(%s))""",
                    (teacher_uid, now, center_id, teacher_id, group_ids),
                )
            center = conn.execute("SELECT status FROM centers WHERE id=%s", (center_id,)).fetchone()
            if not center or str(center.get("status") or "").upper() == "SUSPENDED":
                raise HTTPException(status_code=403, detail="Markaz faoliyati vaqtincha to'xtatilgan")
            claims.update({
                "sub": teacher_uid,
                "uid": teacher_uid,
                "owner_uid": str(row.get("owner_uid") or ""),
                "center_id": center_id,
                "teacher_id": teacher_id,
            })

    elif role == "parent":
        with database.connection() as conn:
            row = conn.execute(
                "SELECT * FROM parent_portals WHERE portal_key=%s LIMIT 1", (key,)
            ).fetchone()
            if row:
                if not row.get("parent_portal_enabled", True):
                    raise HTTPException(status_code=403, detail="Ota-ona kabineti vaqtincha o'chirilgan")
                center_id = str(row["center_id"])
                student_id = str(row["student_id"])
            else:
                student = conn.execute(
                    "SELECT * FROM students WHERE portal_key=%s LIMIT 1", (key,)
                ).fetchone()
                if not student:
                    raise HTTPException(status_code=401, detail="Ota-ona login yoki kodi noto'g'ri")
                center_id = str(student["center_id"])
                student_id = str(student["id"])
            center = conn.execute(
                "SELECT status,parent_portal_enabled FROM centers WHERE id=%s", (center_id,)
            ).fetchone()
            if not center or str(center.get("status") or "").upper() == "SUSPENDED":
                raise HTTPException(status_code=403, detail="Markaz faoliyati vaqtincha to'xtatilgan")
            if not center.get("parent_portal_enabled", True):
                raise HTTPException(status_code=403, detail="Ota-ona kabineti vaqtincha o'chirilgan")
            claims.update({
                "sub": "parent_" + student_id,
                "uid": "parent_" + student_id,
                "center_id": center_id,
                "student_id": student_id,
                "portal_key": key,
            })

    elif role == "super_admin":
        with database.connection() as conn:
            existing = conn.execute(
                "SELECT code_hash FROM super_admin_config WHERE id='master' LIMIT 1"
            ).fetchone()
            env_code = os.getenv("SUPER_ADMIN_CODE", "").strip()
            env_hash = hashlib.sha256(("super_admin:" + re.sub(r"\s+", "", env_code)).encode()).hexdigest() if env_code else ""
            valid = bool(existing and hmac.compare_digest(key, str(existing.get("code_hash") or "")))
            valid = valid or bool(env_hash and hmac.compare_digest(key, env_hash))
            if not existing and not env_hash and payload.setup_master:
                conn.execute(
                    """INSERT INTO super_admin_config(id,code_hash,updated_at_epoch)
                       VALUES('master',%s,%s) ON CONFLICT(id) DO NOTHING""",
                    (key, now),
                )
                check = conn.execute(
                    "SELECT code_hash FROM super_admin_config WHERE id='master' LIMIT 1"
                ).fetchone()
                valid = bool(check and hmac.compare_digest(key, str(check.get("code_hash") or "")))
            if not valid:
                raise HTTPException(status_code=401, detail="Super Admin kaliti noto'g'ri yoki hali o'rnatilmagan")
            claims.update({"sub": "super_admin", "uid": "super_admin"})

    else:
        raise HTTPException(status_code=422, detail="Noma'lum kirish turi")

    token = _legacy_issue_token(claims)
    return {
        "access_token": token,
        "token_type": "bearer",
        "expires_in": 60 * 60 * 24 * 30,
        "role": role,
        "center_id": claims.get("center_id", ""),
        "uid": claims.get("uid", ""),
        "teacher_id": claims.get("teacher_id", ""),
        "student_id": claims.get("student_id", ""),
    }


@app.get("/v1/legacy/super-admin/configured")
def legacy_super_admin_configured(database=Depends(db_pool)):
    if os.getenv("SUPER_ADMIN_CODE", "").strip():
        return {"configured": True}
    with database.connection() as conn:
        row = conn.execute(
            "SELECT 1 FROM super_admin_config WHERE id='master' AND code_hash<>'' LIMIT 1"
        ).fetchone()
    return {"configured": bool(row)}


def _legacy_split_sql_list(value: str):
    items, start, depth, quote = [], 0, 0, None
    for index, char in enumerate(value):
        if quote:
            if char == quote:
                quote = None
            continue
        if char in ("'", '"'):
            quote = char
        elif char == "(":
            depth += 1
        elif char == ")":
            depth -= 1
        elif char == "," and depth == 0:
            items.append(value[start:index].strip())
            start = index + 1
    items.append(value[start:].strip())
    return items


def _legacy_insert_map(sql: str, params: list):
    match = re.search(
        r"INSERT INTO\s+[a-z_][a-z0-9_]*\s*\((.*?)\)\s*VALUES\s*\((.*?)\)",
        sql, re.I | re.S
    )
    if not match:
        return {}
    columns = [x.strip().strip('"').lower() for x in _legacy_split_sql_list(match.group(1))]
    values = _legacy_split_sql_list(match.group(2))
    mapped = {}
    for index, column in enumerate(columns):
        if index < len(values):
            placeholder = re.fullmatch(r"\$(\d+)(?:::[a-z ]+)?", values[index].strip(), re.I)
            if placeholder:
                position = int(placeholder.group(1)) - 1
                mapped[column] = params[position] if 0 <= position < len(params) else None
            else:
                mapped[column] = values[index].strip()
    return mapped


def _legacy_compile_sql(sql: str, params: list):
    ordered = []
    def replace(match):
        position = int(match.group(1)) - 1
        if position < 0 or position >= len(params):
            raise HTTPException(status_code=400, detail="SQL parametrlar soni mos emas")
        ordered.append(params[position])
        return "%s"
    return re.sub(r"\$(\d+)", replace, sql), ordered


def _legacy_scope_sql(sql: str, params: list, table: str, claims: dict):
    role = claims.get("role")
    center_id = str(claims.get("center_id") or "")
    operation = sql.lstrip().split(" ", 1)[0].upper()

    if table in {"super_admin_config", "global_announcements"}:
        if role != "super_admin":
            raise HTTPException(status_code=403, detail="Bu amal faqat Super Admin uchun")
        return sql, params

    if role == "super_admin":
        return sql, params
    if not center_id:
        raise HTTPException(status_code=403, detail="Sessiyaga markaz biriktirilmagan")

    if table == "centers":
        match = re.search(r"\bid\s*=\s*\$(\d+)", sql, re.I)
        if not match:
            raise HTTPException(status_code=403, detail="Boshqa markazlar ma'lumotiga ruxsat yo'q")
        pos = int(match.group(1)) - 1
        if pos >= len(params) or str(params[pos]) != center_id:
            raise HTTPException(status_code=403, detail="Markaz ruxsati mos emas")
        return sql, params

    if operation == "INSERT":
        mapped = _legacy_insert_map(sql, params)
        if str(mapped.get("center_id") or "") != center_id:
            raise HTTPException(status_code=403, detail="Yozuv boshqa markazga tegishli")
        return sql, params

    match = re.search(r"\bcenter_id\s*=\s*\$(\d+)", sql, re.I)
    if match:
        pos = int(match.group(1)) - 1
        if pos >= len(params) or str(params[pos]) != center_id:
            raise HTTPException(status_code=403, detail="Markaz ruxsati mos emas")
        return sql, params

    next_pos = len(params) + 1
    clause = " AND center_id = $" + str(next_pos)
    boundary = re.search(r"\b(ORDER\s+BY|GROUP\s+BY|LIMIT|RETURNING)\b", sql, re.I)
    if boundary:
        sql = sql[:boundary.start()].rstrip() + clause + " " + sql[boundary.start():]
    else:
        sql = sql.rstrip() + clause
    params.append(center_id)
    return sql, params


def _legacy_teacher_visible(row: dict, claims: dict, group_ids: set):
    uid = str(claims.get("uid") or "")
    teacher_id = str(claims.get("teacher_id") or "")
    members = _legacy_json_list(row.get("member_uids"))
    return (
        row.get("teacher_uid") == uid
        or uid in members
        or str(row.get("assigned_teacher_id") or "") == teacher_id
        or str(row.get("group_id") or "") in group_ids
        or str(row.get("id") or "") == teacher_id
        or "id" not in row
    )


@app.post("/v1/legacy/sql")
def legacy_sql(payload: LegacySqlInput, credentials=Depends(bearer), database=Depends(db_pool)):
    claims = _legacy_decode_token(credentials)
    sql = payload.query.strip()
    normalized = _legacy_normalize_sql(sql)
    role = claims.get("role")
    safe_super_admin_broadcast = (
        role == "super_admin"
        and (
            re.fullmatch(
                r"select \\* from centers where status <> 'suspended'(?: order by created_at_epoch desc)?",
                normalized,
            ) is not None
            or re.fullmatch(
                r"insert into global_announcements \\(id, title, message, target_plan, created_at_epoch\\) values \\(\\$1::text, \\$2::text, \\$3::text, \\$4::text, \\$5::bigint\\)",
                normalized,
            ) is not None
            or re.fullmatch(
                r"insert into notification_records \\( id, center_id, owner_uid, teacher_uid, member_uids, student_id, student_name, type, title, message, read, sent_telegram, created_at_epoch, version, updated_at_epoch \\) values \\( \\$1::text, \\$2::text, \\$3::text, \\$4::text, \\$5::jsonb, \\$6::text, \\$7::text, \\$8::text, \\$9::text, \\$10::text, false, \\$11::boolean, \\$12::bigint, 1, \\$12::bigint \\)",
                normalized,
            ) is not None
        )
    )
    if normalized not in LEGACY_ALLOWED_SQL and not safe_super_admin_broadcast:
        raise HTTPException(status_code=403, detail="Bu SQL amali ilova ruxsatlar ro'yxatida yo'q")
    if ";" in sql or "--" in sql or "/*" in sql or "*/" in sql:
        raise HTTPException(status_code=400, detail="SQL so'rovi rad etildi")
    match = re.search(r"\b(?:FROM|INTO|UPDATE|DELETE\s+FROM)\s+([a-z_][a-z0-9_]*)\b", sql, re.I)
    if not match:
        raise HTTPException(status_code=400, detail="Jadval aniqlanmadi")
    table = match.group(1).lower()
    allowed_tables = {
        "admin": {"centers", "admin_portals", "teachers", "study_groups", "students", "attendance_records", "homework_records", "assessment_tests", "test_attempts", "payment_records", "notification_records", "parent_portals"},
        "teacher": {"centers", "teachers", "study_groups", "students", "attendance_records", "homework_records", "assessment_tests", "test_attempts", "payment_records", "notification_records"},
        "parent": {"centers", "parent_portals", "students", "assessment_tests", "test_attempts"},
        "super_admin": {"centers", "admin_portals", "teachers", "study_groups", "students", "attendance_records", "homework_records", "assessment_tests", "test_attempts", "payment_records", "notification_records", "parent_portals", "super_admin_config", "global_announcements"},
    }
    if table not in allowed_tables.get(role, set()):
        raise HTTPException(status_code=403, detail="Bu jadvalga ruxsat yo'q")
    if role != "super_admin" and "group by" in normalized:
        raise HTTPException(status_code=403, detail="Umumiy statistikaga faqat Super Admin kira oladi")

    params = list(payload.params)
    sql, params = _legacy_scope_sql(sql, params, table, claims)

    teacher_groups = set()
    teacher_can_pay = False
    if role == "teacher":
        with database.connection() as conn:
            teacher = conn.execute(
                "SELECT can_manage_payments FROM teachers WHERE id=%s AND center_id=%s",
                (claims.get("teacher_id"), claims.get("center_id")),
            ).fetchone()
            if not teacher:
                raise HTTPException(status_code=403, detail="Ustoz hisobi topilmadi")
            teacher_can_pay = bool(teacher.get("can_manage_payments"))
            groups = conn.execute(
                "SELECT id FROM study_groups WHERE center_id=%s AND (assigned_teacher_id=%s OR teacher_uid=%s)",
                (claims.get("center_id"), claims.get("teacher_id"), claims.get("uid")),
            ).fetchall()
            teacher_groups = {str(x["id"]) for x in groups}
        if table == "payment_records" and not teacher_can_pay:
            raise HTTPException(status_code=403, detail="To'lovlarni boshqarish ruxsati yo'q")
        write_operation = sql.lstrip().split(" ", 1)[0].upper() in {"INSERT", "UPDATE", "DELETE"}
        if write_operation and table in {"students", "study_groups"} and not bool(teacher.get("can_manage_students", True)):
            raise HTTPException(status_code=403, detail="O'quvchilarni boshqarish ruxsati yo'q")
        if write_operation and table in {"assessment_tests", "test_attempts"} and not bool(teacher.get("can_manage_tests", True)):
            raise HTTPException(status_code=403, detail="Testlarni boshqarish ruxsati yo'q")

    operation = sql.lstrip().split(" ", 1)[0].upper()
    if role == "teacher" and operation in {"UPDATE", "DELETE"}:
        target = re.search(r"\bid\s*=\s*\$(\d+)", sql, re.I)
        if target:
            pos = int(target.group(1)) - 1
            if pos >= len(params):
                raise HTTPException(status_code=400, detail="Yozuv ID si topilmadi")
            with database.connection() as conn:
                row = conn.execute(
                    "SELECT * FROM " + table + " WHERE id=%s AND center_id=%s LIMIT 1",
                    (params[pos], claims.get("center_id")),
                ).fetchone()
            if not row or not _legacy_teacher_visible(row, claims, teacher_groups):
                raise HTTPException(status_code=403, detail="Bu yozuvni o'zgartirish ruxsati yo'q")
        elif table == "study_groups" and "assigned_teacher_id" in normalized:
            if str(claims.get("teacher_id")) not in [str(x) for x in params]:
                raise HTTPException(status_code=403, detail="Faqat o'z guruhlaringizni boshqarishingiz mumkin")
        else:
            raise HTTPException(status_code=403, detail="Ustoz uchun ommaviy o'zgartirish taqiqlangan")

    if role == "teacher" and operation == "INSERT":
        mapped = _legacy_insert_map(sql, params)
        members = _legacy_json_list(mapped.get("member_uids"))
        if str(mapped.get("teacher_uid") or "") != str(claims.get("uid")) and str(claims.get("uid")) not in members:
            raise HTTPException(status_code=403, detail="Yozuv ustoz hisobiga biriktirilmagan")

    if role == "parent":
        if operation == "INSERT":
            mapped = _legacy_insert_map(sql, params)
            if table != "test_attempts" or str(mapped.get("student_id") or "") != str(claims.get("student_id")):
                raise HTTPException(status_code=403, detail="Ota-ona faqat o'z farzandining testini yubora oladi")
            with database.connection() as conn:
                allowed = conn.execute(
                    """SELECT 1 FROM students s JOIN assessment_tests t
                       ON t.id=%s AND t.group_id=s.group_id AND t.center_id=s.center_id
                       WHERE s.id=%s AND s.center_id=%s LIMIT 1""",
                    (mapped.get("test_id"), claims.get("student_id"), claims.get("center_id")),
                ).fetchone()
            if not allowed:
                raise HTTPException(status_code=403, detail="Test ushbu o'quvchiga tegishli emas")
        elif operation != "SELECT":
            raise HTTPException(status_code=403, detail="Ota-ona kabinetida bu amal taqiqlangan")

    compiled, ordered_params = _legacy_compile_sql(sql, params)
    with database.connection() as conn:
        cursor = conn.execute(compiled, ordered_params)
        rows = cursor.fetchall() if cursor.description else []
        row_count = cursor.rowcount if cursor.rowcount >= 0 else len(rows)

    if role == "teacher" and operation == "SELECT":
        rows = [row for row in rows if _legacy_teacher_visible(row, claims, teacher_groups)]
    if role == "parent" and operation == "SELECT":
        student_id = str(claims.get("student_id") or "")
        if table == "students":
            rows = [row for row in rows if str(row.get("id") or "") == student_id]
        elif table == "parent_portals":
            rows = [row for row in rows if str(row.get("student_id") or "") == student_id]
        elif table == "test_attempts":
            rows = [row for row in rows if str(row.get("student_id") or "") == student_id]
        elif table == "assessment_tests":
            with database.connection() as conn:
                student = conn.execute("SELECT group_id FROM students WHERE id=%s AND center_id=%s", (student_id, claims.get("center_id"))).fetchone()
            group_id = str(student.get("group_id") or "") if student else ""
            rows = [row for row in rows if str(row.get("group_id") or "") == group_id]
        row_count = len(rows)

    return {"rows": jsonable_encoder(rows), "rowCount": row_count}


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
