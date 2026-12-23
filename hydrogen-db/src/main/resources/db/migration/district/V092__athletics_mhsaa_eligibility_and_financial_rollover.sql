-- District database: Athletics/MHSAA Eligibility & Bulk Financial Rollover (V092).
--
-- Wave 6 Track 14A (T2-08):
--   * Dual-seeds 4 permissions (sort_order 3150, 3160, 3170, 3180) into BOTH dbo.permissions and
--     dbo.role_permissions using COLLATE DATABASE_DEFAULT:
--       - athletics.manage            (3150, sensitive = 0)
--       - athletics.coach_sheet       (3160, sensitive = 0)
--       - athletics.clearances_verify (3170, sensitive = 1)
--       - rollover.financial          (3180, sensitive = 1)
--   * Expand-only ALTER on dbo.cafeteria_ledger_transactions (ck_caf_ledger_type) adding
--     N'year_end_carryforward' and N'year_end_writeoff' for Fund 25 year-end rollover.
--   * Creates 7 base tables:
--       1. dbo.activity_teams           — Athletics, club, and performing arts teams & MHSAA thresholds
--       2. dbo.activity_roster_members  — Team/club roster membership & participation status
--       3. dbo.athletic_clearances      — Non-clinical MHSAA physical/concussion/consent clearances
--       4. dbo.eligibility_audit_runs   — Append-only weekly/manual MHSAA eligibility audit headers
--       5. dbo.eligibility_audit_rows   — Append-only per-team/student MHSAA eligibility audit snapshots
--       6. dbo.financial_rollover_runs  — Year-end bulk fee & cafeteria rollover preview/execution headers
--       7. dbo.financial_rollover_items — Per-student/domain rollover carry-forward & graduating closeout items
--   * Immutability guards (THROW 52093):
--       - dbo.trg_eligibility_audit_runs_immutable (AFTER UPDATE, DELETE -> THROW 52093)
--       - dbo.trg_eligibility_audit_rows_immutable (AFTER UPDATE, DELETE -> THROW 52093)
--   * Set-based dbo.record_changes audit triggers on all 5 mutable base tables:
--       activity_teams, activity_roster_members, athletic_clearances,
--       financial_rollover_runs, and financial_rollover_items.
--   * Explicit DENY SELECT, INSERT, UPDATE, DELETE to sis_query on all 7 new base tables.
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs; DATETIME2(3) UTC (SYSUTCDATETIME()); ON DELETE NO ACTION on every FK;
--     exact numeric types only (INT/BIGINT/BIT/DECIMAL — zero approximate numeric types);
--     ISJSON(...) = 1 on every JSON column; COLLATE DATABASE_DEFAULT on cross-table string comparisons;
--     zero clinical diagnosis columns; zero DB-level RLS policies.

-- ---- A. Permission Dual-Seed (sort_order 3150, 3160, 3170, 3180) ---------------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'athletics.manage', N'Athletics & Activities', N'Manage teams, rosters & MHSAA audits',
     N'Create and manage athletic teams, clubs, performing arts rosters, MHSAA credit/GPA thresholds, and weekly eligibility audit snapshots.',
     0, N'district_admin,school_admin,athletic_director', 3150),
    (N'athletics.coach_sheet', N'Athletics & Activities', N'View coach & AD eligibility sheets',
     N'View and export stigma-free, non-clinical coach and athletic director eligibility sheets showing cleared/expired badges and eligibility flags.',
     0, N'district_admin,school_admin,athletic_director,teacher', 3160),
    (N'athletics.clearances_verify', N'Athletics & Activities', N'Verify athletic physical & consent clearances',
     N'Record and verify non-clinical MHSAA April-15 sports physical dates, concussion acknowledgments, and parent consent clearances.',
     1, N'district_admin,school_admin,athletic_director,school_nurse', 3170),
    (N'rollover.financial', N'Fees', N'Run bulk fee & lunch balance rollover',
     N'Preview and execute atomic year-end Fund 11/29 fee and Fund 25 cafeteria balance carry-forwards and graduating senior closeout queues.',
     1, N'district_admin,bookkeeper,food_service_director,registrar', 3180)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1
    FROM dbo.permissions AS p
    WHERE p.permission_key COLLATE DATABASE_DEFAULT = v.permission_key COLLATE DATABASE_DEFAULT
);

UPDATE p
SET p.area = v.area,
    p.default_role_keys = v.default_role_keys,
    p.sort_order = v.sort_order,
    p.sensitive = v.sensitive
FROM dbo.permissions AS p
JOIN (VALUES
    (N'athletics.manage',            N'Athletics & Activities', N'district_admin,school_admin,athletic_director',              3150, 0),
    (N'athletics.coach_sheet',       N'Athletics & Activities', N'district_admin,school_admin,athletic_director,teacher',      3160, 0),
    (N'athletics.clearances_verify', N'Athletics & Activities', N'district_admin,school_admin,athletic_director,school_nurse', 3170, 1),
    (N'rollover.financial',          N'Fees',                   N'district_admin,bookkeeper,food_service_director,registrar',  3180, 1)
) AS v (permission_key, area, default_role_keys, sort_order, sensitive)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.area COLLATE DATABASE_DEFAULT <> v.area COLLATE DATABASE_DEFAULT
   OR p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT
   OR p.sort_order <> v.sort_order
   OR p.sensitive <> v.sensitive;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order IN (3150, 3160, 3170, 3180)
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. Expand-Only ALTER on dbo.cafeteria_ledger_transactions (V026) ----------------------------------

IF EXISTS (
    SELECT 1
    FROM sys.check_constraints
    WHERE name = N'ck_caf_ledger_type'
      AND parent_object_id = OBJECT_ID(N'dbo.cafeteria_ledger_transactions')
)
BEGIN
    ALTER TABLE dbo.cafeteria_ledger_transactions
        DROP CONSTRAINT ck_caf_ledger_type;
END;
GO

ALTER TABLE dbo.cafeteria_ledger_transactions
    ADD CONSTRAINT ck_caf_ledger_type CHECK (entry_type IN (
        N'pos_sale', N'pos_void', N'deposit_cash', N'deposit_check', N'deposit_online', N'deposit_csv_import',
        N'sibling_transfer_in', N'sibling_transfer_out', N'adjustment_credit', N'adjustment_debit',
        N'refund_issued', N'chargeback', N'angel_fund_transfer',
        N'year_end_carryforward', N'year_end_writeoff'
    ));
GO

-- ---- C. Base Table 1: dbo.activity_teams ---------------------------------------------------------------

IF OBJECT_ID(N'dbo.activity_teams', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.activity_teams (
        id                      BIGINT IDENTITY(1,1) NOT NULL,
        school_id               BIGINT               NOT NULL,
        school_year_id          BIGINT               NOT NULL,
        team_type               NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL
                                CONSTRAINT df_activity_teams_team_type DEFAULT N'athletics',
        season_code             NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                                CONSTRAINT df_activity_teams_season_code DEFAULT N'fall',
        name                    NVARCHAR(120)        COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
        level_code              NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL
                                CONSTRAINT df_activity_teams_level_code DEFAULT N'varsity',
        coach_user_id           BIGINT               NULL,
        fee_athletic_program_id BIGINT               NULL,
        mhsaa_credit_pct_min    DECIMAL(5,2)         NOT NULL
                                CONSTRAINT df_activity_teams_mhsaa_credit_pct_min DEFAULT 66.00,
        min_gpa                 DECIMAL(5,3)         NOT NULL
                                CONSTRAINT df_activity_teams_min_gpa DEFAULT 2.000,
        requires_physical       BIT                  NOT NULL
                                CONSTRAINT df_activity_teams_requires_physical DEFAULT 1,
        active                  BIT                  NOT NULL
                                CONSTRAINT df_activity_teams_active DEFAULT 1,
        created_at              DATETIME2(3)         NOT NULL
                                CONSTRAINT df_activity_teams_created_at DEFAULT SYSUTCDATETIME(),
        updated_at              DATETIME2(3)         NOT NULL
                                CONSTRAINT df_activity_teams_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_activity_teams PRIMARY KEY (id),
        CONSTRAINT uq_activity_teams_school_year_name
            UNIQUE (school_id, school_year_id, season_code, name, level_code),
        CONSTRAINT fk_activity_teams_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_activity_teams_school_year FOREIGN KEY (school_year_id)
            REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
        CONSTRAINT fk_activity_teams_coach FOREIGN KEY (coach_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_activity_teams_fee_program FOREIGN KEY (fee_athletic_program_id)
            REFERENCES dbo.fee_athletic_programs (id) ON DELETE NO ACTION,
        CONSTRAINT ck_activity_teams_type CHECK (team_type IN (N'athletics', N'club', N'performing_arts')),
        CONSTRAINT ck_activity_teams_season CHECK (season_code IN (N'fall', N'winter', N'spring', N'year_round')),
        CONSTRAINT ck_activity_teams_level CHECK (level_code IN (
            N'varsity', N'jv', N'freshman', N'middle_school', N'club', N'all_grades'
        )),
        CONSTRAINT ck_activity_teams_name_nonblank CHECK (LEN(LTRIM(RTRIM(name))) > 0),
        CONSTRAINT ck_activity_teams_mhsaa_pct CHECK (
            mhsaa_credit_pct_min >= 0.00 AND mhsaa_credit_pct_min <= 100.00
        ),
        CONSTRAINT ck_activity_teams_min_gpa CHECK (
            min_gpa >= 0.000 AND min_gpa <= 5.000
        )
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_activity_teams_school_year'
      AND object_id = OBJECT_ID(N'dbo.activity_teams')
)
BEGIN
    CREATE INDEX ix_activity_teams_school_year
        ON dbo.activity_teams (school_id, school_year_id, active, team_type, season_code, name, id);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_activity_teams_coach'
      AND object_id = OBJECT_ID(N'dbo.activity_teams')
)
BEGIN
    CREATE INDEX ix_activity_teams_coach
        ON dbo.activity_teams (coach_user_id, active)
        WHERE coach_user_id IS NOT NULL;
END;
GO

-- ---- D. Base Table 2: dbo.activity_roster_members ------------------------------------------------------

IF OBJECT_ID(N'dbo.activity_roster_members', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.activity_roster_members (
        id               BIGINT IDENTITY(1,1) NOT NULL,
        team_id          BIGINT               NOT NULL,
        student_id       BIGINT               NOT NULL,
        roster_status    NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                         CONSTRAINT df_activity_roster_status DEFAULT N'active',
        joined_on        DATE                 NOT NULL
                         CONSTRAINT df_activity_roster_joined_on DEFAULT CAST(SYSUTCDATETIME() AS DATE),
        left_on          DATE                 NULL,
        jersey_number    NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NULL,
        notes            NVARCHAR(500)        NULL,
        added_by_user_id BIGINT               NULL,
        created_at       DATETIME2(3)         NOT NULL
                         CONSTRAINT df_activity_roster_created_at DEFAULT SYSUTCDATETIME(),
        updated_at       DATETIME2(3)         NOT NULL
                         CONSTRAINT df_activity_roster_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_activity_roster_members PRIMARY KEY (id),
        CONSTRAINT uq_activity_roster_team_student UNIQUE (team_id, student_id),
        CONSTRAINT fk_activity_roster_team FOREIGN KEY (team_id)
            REFERENCES dbo.activity_teams (id) ON DELETE NO ACTION,
        CONSTRAINT fk_activity_roster_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_activity_roster_added_by FOREIGN KEY (added_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_activity_roster_status CHECK (roster_status IN (
            N'active', N'probation', N'suspended', N'cut', N'withdrawn'
        )),
        CONSTRAINT ck_activity_roster_dates CHECK (left_on IS NULL OR left_on >= joined_on)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_activity_roster_team_status'
      AND object_id = OBJECT_ID(N'dbo.activity_roster_members')
)
BEGIN
    CREATE INDEX ix_activity_roster_team_status
        ON dbo.activity_roster_members (team_id, roster_status, student_id)
        INCLUDE (joined_on, left_on, jersey_number);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_activity_roster_student'
      AND object_id = OBJECT_ID(N'dbo.activity_roster_members')
)
BEGIN
    CREATE INDEX ix_activity_roster_student
        ON dbo.activity_roster_members (student_id, roster_status, team_id);
END;
GO

-- ---- E. Base Table 3: dbo.athletic_clearances (Non-clinical; zero diagnoses) ---------------------------

IF OBJECT_ID(N'dbo.athletic_clearances', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.athletic_clearances (
        id                  BIGINT IDENTITY(1,1) NOT NULL,
        student_id          BIGINT               NOT NULL,
        school_year_id      BIGINT               NOT NULL,
        physical_exam_date  DATE                 NULL,
        physical_expires_on DATE                 NULL,
        concussion_ack_on   DATE                 NULL,
        parent_consent_on   DATE                 NULL,
        clearance_status    NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                            CONSTRAINT df_athletic_clearances_status DEFAULT N'missing',
        verified_by_user_id BIGINT               NULL,
        verified_at         DATETIME2(3)         NULL,
        created_at          DATETIME2(3)         NOT NULL
                            CONSTRAINT df_athletic_clearances_created_at DEFAULT SYSUTCDATETIME(),
        updated_at          DATETIME2(3)         NOT NULL
                            CONSTRAINT df_athletic_clearances_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_athletic_clearances PRIMARY KEY (id),
        CONSTRAINT uq_athletic_clearances_student_year UNIQUE (student_id, school_year_id),
        CONSTRAINT fk_athletic_clearances_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_athletic_clearances_school_year FOREIGN KEY (school_year_id)
            REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
        CONSTRAINT fk_athletic_clearances_verified_by FOREIGN KEY (verified_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_athletic_clearances_status CHECK (clearance_status IN (
            N'cleared', N'expiring_soon', N'expired', N'missing'
        )),
        CONSTRAINT ck_athletic_clearances_dates CHECK (
            physical_expires_on IS NULL OR physical_exam_date IS NULL OR physical_expires_on >= physical_exam_date
        )
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_athletic_clearances_year_status'
      AND object_id = OBJECT_ID(N'dbo.athletic_clearances')
)
BEGIN
    CREATE INDEX ix_athletic_clearances_year_status
        ON dbo.athletic_clearances (school_year_id, clearance_status, physical_expires_on)
        INCLUDE (student_id, physical_exam_date, concussion_ack_on, parent_consent_on, verified_by_user_id, verified_at);
END;
GO

-- ---- F. Base Table 4: dbo.eligibility_audit_runs (Append-only; THROW 52093) ----------------------------

IF OBJECT_ID(N'dbo.eligibility_audit_runs', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.eligibility_audit_runs (
        id                 BIGINT IDENTITY(1,1) NOT NULL,
        school_id          BIGINT               NOT NULL,
        school_year_id     BIGINT               NOT NULL,
        grading_period_id  BIGINT               NULL,
        audit_week_of      DATE                 NOT NULL,
        trigger_source     NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                           CONSTRAINT df_elig_runs_trigger_source DEFAULT N'manual',
        total_students     INT                  NOT NULL
                           CONSTRAINT df_elig_runs_total_students DEFAULT 0,
        eligible_count     INT                  NOT NULL
                           CONSTRAINT df_elig_runs_eligible_count DEFAULT 0,
        probation_count    INT                  NOT NULL
                           CONSTRAINT df_elig_runs_probation_count DEFAULT 0,
        ineligible_count   INT                  NOT NULL
                           CONSTRAINT df_elig_runs_ineligible_count DEFAULT 0,
        created_by_user_id BIGINT               NULL,
        created_at         DATETIME2(3)         NOT NULL
                           CONSTRAINT df_elig_runs_created_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_eligibility_audit_runs PRIMARY KEY (id),
        CONSTRAINT fk_elig_runs_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_elig_runs_school_year FOREIGN KEY (school_year_id)
            REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
        CONSTRAINT fk_elig_runs_grading_period FOREIGN KEY (grading_period_id)
            REFERENCES dbo.grading_periods (id) ON DELETE NO ACTION,
        CONSTRAINT fk_elig_runs_created_by FOREIGN KEY (created_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_elig_runs_trigger_source CHECK (trigger_source IN (N'scheduled', N'manual')),
        CONSTRAINT ck_elig_runs_counts CHECK (
            total_students >= 0
            AND eligible_count >= 0
            AND probation_count >= 0
            AND ineligible_count >= 0
            AND total_students = eligible_count + probation_count + ineligible_count
        )
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_eligibility_audit_runs_school_week'
      AND object_id = OBJECT_ID(N'dbo.eligibility_audit_runs')
)
BEGIN
    CREATE INDEX ix_eligibility_audit_runs_school_week
        ON dbo.eligibility_audit_runs (school_id, audit_week_of DESC, created_at DESC, id DESC)
        INCLUDE (school_year_id, grading_period_id, trigger_source, total_students, eligible_count, probation_count, ineligible_count);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_eligibility_audit_runs_scheduled_week'
      AND object_id = OBJECT_ID(N'dbo.eligibility_audit_runs')
)
BEGIN
    CREATE UNIQUE INDEX ux_eligibility_audit_runs_scheduled_week
        ON dbo.eligibility_audit_runs (school_id, audit_week_of)
        WHERE trigger_source = N'scheduled';
END;
GO

-- ---- G. Base Table 5: dbo.eligibility_audit_rows (Append-only; THROW 52093) ----------------------------

IF OBJECT_ID(N'dbo.eligibility_audit_rows', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.eligibility_audit_rows (
        id                 BIGINT IDENTITY(1,1) NOT NULL,
        audit_run_id       BIGINT               NOT NULL,
        team_id            BIGINT               NOT NULL,
        student_id         BIGINT               NOT NULL,
        credits_attempted  DECIMAL(5,2)         NOT NULL
                           CONSTRAINT df_elig_rows_credits_attempted DEFAULT 0.00,
        credits_passing    DECIMAL(5,2)         NOT NULL
                           CONSTRAINT df_elig_rows_credits_passing DEFAULT 0.00,
        credit_pass_pct    DECIMAL(6,3)         NOT NULL
                           CONSTRAINT df_elig_rows_credit_pass_pct DEFAULT 0.000,
        term_gpa           DECIMAL(5,3)         NULL,
        clearance_status   NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        fee_cleared        BIT                  NOT NULL
                           CONSTRAINT df_elig_rows_fee_cleared DEFAULT 1,
        eligibility_status NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        reason_codes_json  NVARCHAR(MAX)        NOT NULL
                           CONSTRAINT df_elig_rows_reason_codes DEFAULT N'[]',
        created_at         DATETIME2(3)         NOT NULL
                           CONSTRAINT df_elig_rows_created_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_eligibility_audit_rows PRIMARY KEY (id),
        CONSTRAINT uq_eligibility_audit_rows_run_team_student UNIQUE (audit_run_id, team_id, student_id),
        CONSTRAINT fk_elig_rows_audit_run FOREIGN KEY (audit_run_id)
            REFERENCES dbo.eligibility_audit_runs (id) ON DELETE NO ACTION,
        CONSTRAINT fk_elig_rows_team FOREIGN KEY (team_id)
            REFERENCES dbo.activity_teams (id) ON DELETE NO ACTION,
        CONSTRAINT fk_elig_rows_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT ck_elig_rows_credits CHECK (
            credits_attempted >= 0.00
            AND credits_passing >= 0.00
            AND credits_passing <= credits_attempted
        ),
        CONSTRAINT ck_elig_rows_credit_pass_pct CHECK (
            credit_pass_pct >= 0.000 AND credit_pass_pct <= 100.000
        ),
        CONSTRAINT ck_elig_rows_term_gpa CHECK (
            term_gpa IS NULL OR (term_gpa >= 0.000 AND term_gpa <= 10.000)
        ),
        CONSTRAINT ck_elig_rows_clearance_status CHECK (clearance_status IN (
            N'cleared', N'expiring_soon', N'expired', N'missing'
        )),
        CONSTRAINT ck_elig_rows_eligibility_status CHECK (eligibility_status IN (
            N'eligible', N'probation', N'ineligible'
        )),
        CONSTRAINT ck_elig_rows_reason_codes_json CHECK (ISJSON(reason_codes_json) = 1)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_eligibility_audit_rows_run_team'
      AND object_id = OBJECT_ID(N'dbo.eligibility_audit_rows')
)
BEGIN
    CREATE INDEX ix_eligibility_audit_rows_run_team
        ON dbo.eligibility_audit_rows (audit_run_id, team_id, eligibility_status, student_id)
        INCLUDE (credits_attempted, credits_passing, credit_pass_pct, term_gpa, clearance_status, fee_cleared);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_eligibility_audit_rows_student'
      AND object_id = OBJECT_ID(N'dbo.eligibility_audit_rows')
)
BEGIN
    CREATE INDEX ix_eligibility_audit_rows_student
        ON dbo.eligibility_audit_rows (student_id, audit_run_id DESC)
        INCLUDE (team_id, eligibility_status, credit_pass_pct, term_gpa, clearance_status, fee_cleared);
END;
GO

-- ---- H. Base Table 6: dbo.financial_rollover_runs ------------------------------------------------------

IF OBJECT_ID(N'dbo.financial_rollover_runs', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.financial_rollover_runs (
        id                            BIGINT IDENTITY(1,1) NOT NULL,
        source_school_year_id         BIGINT               NOT NULL,
        target_school_year_id         BIGINT               NOT NULL,
        enrollment_rollover_run_id    BIGINT               NULL,
        scope                         NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                                      CONSTRAINT df_fin_rollover_runs_scope DEFAULT N'both',
        status                        NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                                      CONSTRAINT df_fin_rollover_runs_status DEFAULT N'preview',
        total_items                   INT                  NOT NULL
                                      CONSTRAINT df_fin_rollover_runs_total_items DEFAULT 0,
        carry_forward_count           INT                  NOT NULL
                                      CONSTRAINT df_fin_rollover_runs_cf_count DEFAULT 0,
        graduating_queue_count        INT                  NOT NULL
                                      CONSTRAINT df_fin_rollover_runs_grad_count DEFAULT 0,
        fee_carry_forward_cents       BIGINT               NOT NULL
                                      CONSTRAINT df_fin_rollover_runs_fee_cf_cents DEFAULT 0,
        cafeteria_carry_forward_cents BIGINT               NOT NULL
                                      CONSTRAINT df_fin_rollover_runs_caf_cf_cents DEFAULT 0,
        graduating_credit_cents       BIGINT               NOT NULL
                                      CONSTRAINT df_fin_rollover_runs_grad_credit_cents DEFAULT 0,
        graduating_debit_cents        BIGINT               NOT NULL
                                      CONSTRAINT df_fin_rollover_runs_grad_debit_cents DEFAULT 0,
        summary_json                  NVARCHAR(MAX)        NOT NULL
                                      CONSTRAINT df_fin_rollover_runs_summary_json DEFAULT N'{}',
        created_by_user_id            BIGINT               NULL,
        executed_by_user_id           BIGINT               NULL,
        executed_at                   DATETIME2(3)         NULL,
        created_at                    DATETIME2(3)         NOT NULL
                                      CONSTRAINT df_fin_rollover_runs_created_at DEFAULT SYSUTCDATETIME(),
        updated_at                    DATETIME2(3)         NOT NULL
                                      CONSTRAINT df_fin_rollover_runs_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_financial_rollover_runs PRIMARY KEY (id),
        CONSTRAINT fk_fin_rollover_runs_source_year FOREIGN KEY (source_school_year_id)
            REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
        CONSTRAINT fk_fin_rollover_runs_target_year FOREIGN KEY (target_school_year_id)
            REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
        CONSTRAINT fk_fin_rollover_runs_enr_run FOREIGN KEY (enrollment_rollover_run_id)
            REFERENCES dbo.rollover_runs (id) ON DELETE NO ACTION,
        CONSTRAINT fk_fin_rollover_runs_created_by FOREIGN KEY (created_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_fin_rollover_runs_executed_by FOREIGN KEY (executed_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_fin_rollover_runs_distinct_years CHECK (source_school_year_id <> target_school_year_id),
        CONSTRAINT ck_fin_rollover_runs_scope CHECK (scope IN (N'both', N'fees', N'cafeteria')),
        CONSTRAINT ck_fin_rollover_runs_status CHECK (status IN (N'preview', N'executed')),
        CONSTRAINT ck_fin_rollover_runs_counts CHECK (
            total_items >= 0 AND carry_forward_count >= 0 AND graduating_queue_count >= 0
        ),
        CONSTRAINT ck_fin_rollover_runs_summary_json CHECK (ISJSON(summary_json) = 1)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_financial_rollover_runs_years'
      AND object_id = OBJECT_ID(N'dbo.financial_rollover_runs')
)
BEGIN
    CREATE INDEX ix_financial_rollover_runs_years
        ON dbo.financial_rollover_runs (source_school_year_id, target_school_year_id, status, created_at DESC, id DESC);
END;
GO

-- ---- I. Base Table 7: dbo.financial_rollover_items -----------------------------------------------------

IF OBJECT_ID(N'dbo.financial_rollover_items', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.financial_rollover_items (
        id                        BIGINT IDENTITY(1,1) NOT NULL,
        rollover_run_id           BIGINT               NOT NULL,
        student_id                BIGINT               NOT NULL,
        school_id                 BIGINT               NULL,
        ledger_domain             NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        fund_code                 NVARCHAR(8)          COLLATE Latin1_General_100_CI_AS NOT NULL,
        opening_balance_cents     BIGINT               NOT NULL,
        opening_balance_dollars   DECIMAL(10,2)        NOT NULL
                                  CONSTRAINT df_fin_rollover_items_dollars DEFAULT 0.00,
        student_progression       NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        disposition               NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        target_sibling_student_id BIGINT               NULL,
        fee_ledger_txn_id         BIGINT               NULL,
        cafeteria_ledger_txn_id   BIGINT               NULL,
        idempotency_key           NVARCHAR(120)        COLLATE Latin1_General_100_CS_AS NULL,
        resolution_note           NVARCHAR(500)        NULL,
        resolved_by_user_id       BIGINT               NULL,
        resolved_at               DATETIME2(3)         NULL,
        created_at                DATETIME2(3)         NOT NULL
                                  CONSTRAINT df_fin_rollover_items_created_at DEFAULT SYSUTCDATETIME(),
        updated_at                DATETIME2(3)         NOT NULL
                                  CONSTRAINT df_fin_rollover_items_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_financial_rollover_items PRIMARY KEY (id),
        CONSTRAINT uq_fin_rollover_items_run_student_domain
            UNIQUE (rollover_run_id, student_id, ledger_domain),
        CONSTRAINT fk_fin_rollover_items_run FOREIGN KEY (rollover_run_id)
            REFERENCES dbo.financial_rollover_runs (id) ON DELETE NO ACTION,
        CONSTRAINT fk_fin_rollover_items_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_fin_rollover_items_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_fin_rollover_items_sibling FOREIGN KEY (target_sibling_student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_fin_rollover_items_fee_txn FOREIGN KEY (fee_ledger_txn_id)
            REFERENCES dbo.fee_ledger_transactions (id) ON DELETE NO ACTION,
        CONSTRAINT fk_fin_rollover_items_caf_txn FOREIGN KEY (cafeteria_ledger_txn_id)
            REFERENCES dbo.cafeteria_ledger_transactions (id) ON DELETE NO ACTION,
        CONSTRAINT fk_fin_rollover_items_resolved_by FOREIGN KEY (resolved_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_fin_rollover_items_domain CHECK (ledger_domain IN (N'fees', N'cafeteria')),
        CONSTRAINT ck_fin_rollover_items_fund_isolation CHECK (
            (ledger_domain = N'cafeteria' AND fund_code = N'25')
            OR (ledger_domain = N'fees' AND fund_code IN (N'11', N'29'))
        ),
        CONSTRAINT ck_fin_rollover_items_progression CHECK (student_progression IN (
            N'returning', N'graduating', N'withdrawn'
        )),
        CONSTRAINT ck_fin_rollover_items_disposition CHECK (disposition IN (
            N'carry_forward', N'pending_refund', N'sibling_transfer', N'write_off', N'settled'
        )),
        CONSTRAINT ck_fin_rollover_items_sibling_distinct CHECK (
            target_sibling_student_id IS NULL OR target_sibling_student_id <> student_id
        )
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_fin_rollover_items_idempotency'
      AND object_id = OBJECT_ID(N'dbo.financial_rollover_items')
)
BEGIN
    CREATE UNIQUE INDEX ux_fin_rollover_items_idempotency
        ON dbo.financial_rollover_items (idempotency_key)
        WHERE idempotency_key IS NOT NULL;
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_fin_rollover_items_run_disp'
      AND object_id = OBJECT_ID(N'dbo.financial_rollover_items')
)
BEGIN
    CREATE INDEX ix_fin_rollover_items_run_disp
        ON dbo.financial_rollover_items (rollover_run_id, student_progression, disposition, ledger_domain)
        INCLUDE (student_id, school_id, fund_code, opening_balance_cents, opening_balance_dollars, fee_ledger_txn_id, cafeteria_ledger_txn_id);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_fin_rollover_items_student'
      AND object_id = OBJECT_ID(N'dbo.financial_rollover_items')
)
BEGIN
    CREATE INDEX ix_fin_rollover_items_student
        ON dbo.financial_rollover_items (student_id, rollover_run_id DESC)
        INCLUDE (ledger_domain, fund_code, opening_balance_cents, disposition);
END;
GO

-- ---- J. Append-Only Immutability Triggers (THROW 52093) ------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_eligibility_audit_runs_immutable
ON dbo.eligibility_audit_runs
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    IF NOT EXISTS (SELECT 1 FROM deleted)
        RETURN;

    THROW 52093, N'Eligibility audit snapshots are immutable.', 1;
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_eligibility_audit_rows_immutable
ON dbo.eligibility_audit_rows
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    IF NOT EXISTS (SELECT 1 FROM deleted)
        RETURN;

    THROW 52093, N'Eligibility audit snapshots are immutable.', 1;
END;
GO

-- ---- K. Set-Based dbo.record_changes Audit Triggers (5 Mutable Tables) ---------------------------------

CREATE OR ALTER TRIGGER dbo.trg_activity_teams_record_changes
ON dbo.activity_teams
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'activity_teams',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',               CAST(d.school_id AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'school_year_id',          CAST(d.school_year_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'team_type',               CAST(d.team_type AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.team_type AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'season_code',             CAST(d.season_code AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.season_code AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'name',                    CAST(d.name AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2, CAST(i.name AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2),
        (N'level_code',              CAST(d.level_code AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.level_code AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'coach_user_id',           CAST(d.coach_user_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.coach_user_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'fee_athletic_program_id', CAST(d.fee_athletic_program_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.fee_athletic_program_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'mhsaa_credit_pct_min',    CAST(d.mhsaa_credit_pct_min AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.mhsaa_credit_pct_min AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'min_gpa',                 CAST(d.min_gpa AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.min_gpa AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'requires_physical',       CAST(d.requires_physical AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.requires_physical AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'active',                  CAST(d.active AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_activity_roster_members_record_changes
ON dbo.activity_roster_members
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'activity_roster_members',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'team_id',          CAST(d.team_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.team_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'student_id',       CAST(d.student_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'roster_status',    CAST(d.roster_status AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.roster_status AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'joined_on',        CAST(d.joined_on AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.joined_on AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'left_on',          CAST(d.left_on AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.left_on AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'jersey_number',    CAST(d.jersey_number AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.jersey_number AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'notes',            CAST(d.notes AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.notes AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'added_by_user_id', CAST(d.added_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.added_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_athletic_clearances_record_changes
ON dbo.athletic_clearances
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'athletic_clearances',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',          CAST(d.student_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'school_year_id',      CAST(d.school_year_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'physical_exam_date',  CAST(d.physical_exam_date AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.physical_exam_date AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'physical_expires_on', CAST(d.physical_expires_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.physical_expires_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'concussion_ack_on',   CAST(d.concussion_ack_on AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.concussion_ack_on AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'parent_consent_on',   CAST(d.parent_consent_on AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.parent_consent_on AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'clearance_status',    CAST(d.clearance_status AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.clearance_status AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'verified_by_user_id', CAST(d.verified_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.verified_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'verified_at',         CAST(d.verified_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.verified_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_financial_rollover_runs_record_changes
ON dbo.financial_rollover_runs
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'financial_rollover_runs',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'source_school_year_id',         CAST(d.source_school_year_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.source_school_year_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'target_school_year_id',         CAST(d.target_school_year_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.target_school_year_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'enrollment_rollover_run_id',    CAST(d.enrollment_rollover_run_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.enrollment_rollover_run_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'scope',                         CAST(d.scope AS NVARCHAR(4000))                         COLLATE Latin1_General_100_BIN2, CAST(i.scope AS NVARCHAR(4000))                         COLLATE Latin1_General_100_BIN2),
        (N'status',                        CAST(d.status AS NVARCHAR(4000))                        COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                        COLLATE Latin1_General_100_BIN2),
        (N'total_items',                   CAST(d.total_items AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2, CAST(i.total_items AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2),
        (N'carry_forward_count',           CAST(d.carry_forward_count AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.carry_forward_count AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'graduating_queue_count',        CAST(d.graduating_queue_count AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.graduating_queue_count AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'fee_carry_forward_cents',       CAST(d.fee_carry_forward_cents AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.fee_carry_forward_cents AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'cafeteria_carry_forward_cents', CAST(d.cafeteria_carry_forward_cents AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.cafeteria_carry_forward_cents AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'graduating_credit_cents',       CAST(d.graduating_credit_cents AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.graduating_credit_cents AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'graduating_debit_cents',        CAST(d.graduating_debit_cents AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.graduating_debit_cents AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'executed_by_user_id',           CAST(d.executed_by_user_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.executed_by_user_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'executed_at',                   CAST(d.executed_at AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2, CAST(i.executed_at AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_financial_rollover_items_record_changes
ON dbo.financial_rollover_items
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'financial_rollover_items',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'rollover_run_id',           CAST(d.rollover_run_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.rollover_run_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'student_id',                CAST(d.student_id AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'school_id',                 CAST(d.school_id AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'ledger_domain',             CAST(d.ledger_domain AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.ledger_domain AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'fund_code',                 CAST(d.fund_code AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.fund_code AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'opening_balance_cents',     CAST(d.opening_balance_cents AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.opening_balance_cents AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'opening_balance_dollars',   CAST(d.opening_balance_dollars AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.opening_balance_dollars AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'student_progression',       CAST(d.student_progression AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.student_progression AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'disposition',               CAST(d.disposition AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.disposition AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'target_sibling_student_id', CAST(d.target_sibling_student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.target_sibling_student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'fee_ledger_txn_id',         CAST(d.fee_ledger_txn_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.fee_ledger_txn_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'cafeteria_ledger_txn_id',   CAST(d.cafeteria_ledger_txn_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.cafeteria_ledger_txn_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'resolution_note',           CAST(d.resolution_note AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.resolution_note AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'resolved_by_user_id',       CAST(d.resolved_by_user_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.resolved_by_user_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'resolved_at',               CAST(d.resolved_at AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.resolved_at AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- L. Explicit sis_query Denials on All 7 Base Tables ------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.activity_teams TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.activity_roster_members TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.athletic_clearances TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.eligibility_audit_runs TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.eligibility_audit_rows TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.financial_rollover_runs TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.financial_rollover_items TO sis_query;
GO
