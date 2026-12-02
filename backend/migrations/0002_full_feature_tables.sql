-- Neon schema expansion for full Firestore-to-PostgreSQL migration.
-- Additive only: existing tables and rows are preserved.
ALTER TABLE centers ADD COLUMN IF NOT EXISTS test_weight integer NOT NULL DEFAULT 50;
ALTER TABLE centers ADD COLUMN IF NOT EXISTS attendance_weight integer NOT NULL DEFAULT 25;
ALTER TABLE centers ADD COLUMN IF NOT EXISTS homework_weight integer NOT NULL DEFAULT 25;
ALTER TABLE centers ADD COLUMN IF NOT EXISTS parent_portal_enabled boolean NOT NULL DEFAULT true;
ALTER TABLE centers ADD COLUMN IF NOT EXISTS admin_code_hash text;
ALTER TABLE teachers ADD COLUMN IF NOT EXISTS phone text;
ALTER TABLE teachers ADD COLUMN IF NOT EXISTS subject text;
ALTER TABLE teachers ADD COLUMN IF NOT EXISTS can_manage_students boolean NOT NULL DEFAULT true;
ALTER TABLE teachers ADD COLUMN IF NOT EXISTS can_manage_tests boolean NOT NULL DEFAULT true;
ALTER TABLE teachers ADD COLUMN IF NOT EXISTS can_manage_payments boolean NOT NULL DEFAULT false;
ALTER TABLE teachers ADD COLUMN IF NOT EXISTS salary_percent numeric(5,2) NOT NULL DEFAULT 40;
ALTER TABLE students ADD COLUMN IF NOT EXISTS parent_phone text;
ALTER TABLE students ADD COLUMN IF NOT EXISTS monthly_fee numeric(14,2) NOT NULL DEFAULT 0;
ALTER TABLE students ADD COLUMN IF NOT EXISTS discount_percent numeric(5,2) NOT NULL DEFAULT 0;
ALTER TABLE study_groups ADD COLUMN IF NOT EXISTS subject text;
ALTER TABLE study_groups ADD COLUMN IF NOT EXISTS schedule_days text;
ALTER TABLE study_groups ADD COLUMN IF NOT EXISTS lesson_time text;

CREATE TABLE IF NOT EXISTS homework (
 id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
 student_id uuid NOT NULL REFERENCES students(id) ON DELETE CASCADE,
 group_id uuid REFERENCES study_groups(id) ON DELETE SET NULL,
 teacher_id uuid REFERENCES teachers(id) ON DELETE SET NULL,
 assigned_date date NOT NULL DEFAULT CURRENT_DATE,
 title text NOT NULL,
 content text NOT NULL DEFAULT '',
 completion_status text NOT NULL DEFAULT 'BAJARILDI',
 readiness_score integer NOT NULL DEFAULT 100 CHECK (readiness_score BETWEEN 0 AND 100),
 teacher_comment text,
 center_id text REFERENCES centers(id) ON DELETE RESTRICT,
 created_at timestamptz NOT NULL DEFAULT now(),
 updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_homework_student_date ON homework(student_id, assigned_date DESC);
CREATE INDEX IF NOT EXISTS idx_homework_center_date ON homework(center_id, assigned_date DESC);

CREATE TABLE IF NOT EXISTS assessment_tests (
 id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
 title text NOT NULL,
 subject text NOT NULL DEFAULT '',
 group_id uuid REFERENCES study_groups(id) ON DELETE SET NULL,
 teacher_id uuid REFERENCES teachers(id) ON DELETE SET NULL,
 duration_minutes integer NOT NULL DEFAULT 30 CHECK (duration_minutes > 0),
 questions jsonb NOT NULL DEFAULT '[]'::jsonb,
 anchor_calibrated boolean NOT NULL DEFAULT false,
 center_id text REFERENCES centers(id) ON DELETE RESTRICT,
 created_at timestamptz NOT NULL DEFAULT now(),
 updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_assessment_tests_center_created ON assessment_tests(center_id, created_at DESC);

CREATE TABLE IF NOT EXISTS test_attempts (
 id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
 attempt_key text UNIQUE,
 test_id uuid NOT NULL REFERENCES assessment_tests(id) ON DELETE CASCADE,
 student_id uuid NOT NULL REFERENCES students(id) ON DELETE CASCADE,
 group_id uuid REFERENCES study_groups(id) ON DELETE SET NULL,
 mode text NOT NULL DEFAULT 'ONLAYN',
 answers jsonb NOT NULL DEFAULT '[]'::jsonb,
 correct_count integer NOT NULL DEFAULT 0,
 wrong_count integer NOT NULL DEFAULT 0,
 percentage numeric(7,3) NOT NULL DEFAULT 0,
 wrong_questions integer[] NOT NULL DEFAULT '{}',
 uncertain_questions integer[] NOT NULL DEFAULT '{}',
 rasch_theta numeric(10,5) NOT NULL DEFAULT 0,
 rasch_se numeric(10,5) NOT NULL DEFAULT 0,
 submitted_at timestamptz NOT NULL DEFAULT now(),
 center_id text REFERENCES centers(id) ON DELETE RESTRICT,
 created_at timestamptz NOT NULL DEFAULT now(),
 updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_test_attempts_student_submitted ON test_attempts(student_id, submitted_at DESC);
CREATE INDEX IF NOT EXISTS idx_test_attempts_test ON test_attempts(test_id, submitted_at DESC);

CREATE TABLE IF NOT EXISTS notifications (
 id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
 student_id uuid REFERENCES students(id) ON DELETE CASCADE,
 type text NOT NULL,
 title text NOT NULL,
 message text NOT NULL,
 is_read boolean NOT NULL DEFAULT false,
 sent_telegram boolean NOT NULL DEFAULT false,
 created_at_epoch bigint NOT NULL DEFAULT 0,
 center_id text REFERENCES centers(id) ON DELETE RESTRICT,
 created_at timestamptz NOT NULL DEFAULT now(),
 updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_notifications_center_created ON notifications(center_id, created_at DESC);

CREATE TABLE IF NOT EXISTS teacher_invites (
 id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
 teacher_id uuid REFERENCES teachers(id) ON DELETE CASCADE,
 center_id text NOT NULL REFERENCES centers(id) ON DELETE CASCADE,
 invite_key_hash text NOT NULL UNIQUE,
 active boolean NOT NULL DEFAULT true,
 claimed_user_id uuid REFERENCES app_users(id) ON DELETE SET NULL,
 expires_at timestamptz,
 created_at timestamptz NOT NULL DEFAULT now(),
 updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS admin_portals (
 id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
 center_id text NOT NULL REFERENCES centers(id) ON DELETE CASCADE,
 owner_user_id uuid NOT NULL REFERENCES app_users(id) ON DELETE CASCADE,
 teacher_user_id uuid REFERENCES app_users(id) ON DELETE CASCADE,
 active boolean NOT NULL DEFAULT true,
 created_at timestamptz NOT NULL DEFAULT now(),
 updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS parent_portal_snapshots (
 student_id uuid PRIMARY KEY REFERENCES students(id) ON DELETE CASCADE,
 center_id text NOT NULL REFERENCES centers(id) ON DELETE CASCADE,
 snapshot jsonb NOT NULL DEFAULT '{}'::jsonb,
 updated_at timestamptz NOT NULL DEFAULT now()
);
