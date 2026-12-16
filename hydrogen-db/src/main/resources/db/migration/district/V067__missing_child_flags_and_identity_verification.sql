-- District database: Michigan MCL 380.1134 Missing-Child Record Tagging, Law Enforcement Request Alerts,
-- and MCL 380.1135(1)-(4) 30/60-Day Student Identity Verification Tracking (V067).
--
-- Compliance Wave C2 — Track C2-D (P0-16, P1-13):
--   * Dual-seeds permission registrar.missing_child_manage (area N'enrollment', sort_order 2650,
--     default district_admin,registrar,school_admin) into BOTH dbo.permissions and dbo.role_permissions
--     using COLLATE DATABASE_DEFAULT.
--   * Creates 3 base tables with exact numeric types only (BIGINT, INT, BIT), NVARCHAR, DATETIME2(3) UTC
--     timestamps, and ON DELETE NO ACTION on every foreign key (zero cascades):
--       1. dbo.student_missing_child_flags (filtered unique index ux_missing_child_active_student)
--       2. dbo.missing_child_request_alerts (law enforcement notification log for blocked record attempts)
--       3. dbo.student_identity_verifications (MCL 380.1135 30-day + 30-day notice & Day-60 referral tracker)
--   * Adds set-based dbo.record_changes audit triggers on all 3 tables (Latin1_General_100_BIN2 +
--     DATALENGTH + SESSION_CONTEXT(N'sis_actor_user_id')).
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on all 3 base tables to sis_query.

-- ---- A. Permission Dual-Sync (sort_order 2650; COLLATE DATABASE_DEFAULT) -------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'registrar.missing_child_manage', N'enrollment', N'Missing-Child Record Holds',
     N'Place and cancel Michigan MCL 380.1134 missing-child record holds, monitor blocked transfer alerts, and track MCL 380.1135 identity verification referrals.',
     1, N'district_admin,registrar,school_admin', 2650)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1
    FROM dbo.permissions AS p
    WHERE p.permission_key COLLATE DATABASE_DEFAULT = v.permission_key COLLATE DATABASE_DEFAULT
);

UPDATE p
SET p.default_role_keys = v.default_role_keys
FROM dbo.permissions AS p
JOIN (VALUES
    (N'registrar.missing_child_manage', N'district_admin,registrar,school_admin')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order = 2650
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. Base Tables (ON DELETE NO ACTION everywhere; exact numerics only) ------------------------------

-- 1. Michigan MCL 380.1134 Missing-Child Record Flags (blocks outbound CA-60 & records transfers)
CREATE TABLE dbo.student_missing_child_flags (
    id                        BIGINT IDENTITY(1,1) NOT NULL,
    student_id                BIGINT               NOT NULL,
    law_enforcement_agency    NVARCHAR(200)        NOT NULL,
    agency_phone              NVARCHAR(40)         NOT NULL,
    case_reference            NVARCHAR(120)        NOT NULL,
    flagged_on                DATE                 NOT NULL,
    status                    NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL
                              CONSTRAINT df_smcf_status DEFAULT N'active',
    cancellation_received_on  DATE                 NULL,
    removal_due_on            DATE                 NULL,
    removed_on                DATE                 NULL,
    recorded_by_user_id       BIGINT               NULL,
    created_at                DATETIME2(3)         NOT NULL CONSTRAINT df_smcf_created_at DEFAULT SYSUTCDATETIME(),
    updated_at                DATETIME2(3)         NOT NULL CONSTRAINT df_smcf_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_missing_child_flags PRIMARY KEY (id),
    CONSTRAINT fk_smcf_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_smcf_recorded_by FOREIGN KEY (recorded_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_smcf_status CHECK (status IN (
        N'active',
        N'cancelled_pending_removal',
        N'removed'
    )),
    CONSTRAINT ck_smcf_agency_nonblank CHECK (
        LEN(LTRIM(RTRIM(law_enforcement_agency))) > 0
        AND LEN(LTRIM(RTRIM(agency_phone))) > 0
        AND LEN(LTRIM(RTRIM(case_reference))) > 0
    )
);

CREATE UNIQUE INDEX ux_missing_child_active_student
    ON dbo.student_missing_child_flags (student_id)
    WHERE status = N'active';

CREATE INDEX ix_missing_child_flags_status_flagged
    ON dbo.student_missing_child_flags (status, flagged_on DESC, id DESC);

-- 2. Missing-Child Blocked Records-Request & CA-60 Export Alerts (law enforcement notification ledger)
CREATE TABLE dbo.missing_child_request_alerts (
    id                         BIGINT IDENTITY(1,1) NOT NULL,
    flag_id                    BIGINT               NOT NULL,
    student_id                 BIGINT               NOT NULL,
    requester_name             NVARCHAR(240)        NOT NULL,
    requester_school           NVARCHAR(240)        NULL,
    requester_contact          NVARCHAR(240)        NULL,
    requested_at               DATETIME2(3)         NOT NULL CONSTRAINT df_mcra_requested_at DEFAULT SYSUTCDATETIME(),
    law_enforcement_notified_at DATETIME2(3)        NULL,
    notified_by_user_id        BIGINT               NULL,
    notes                      NVARCHAR(500)        NULL,
    CONSTRAINT pk_missing_child_request_alerts PRIMARY KEY (id),
    CONSTRAINT fk_mcra_flag FOREIGN KEY (flag_id)
        REFERENCES dbo.student_missing_child_flags (id) ON DELETE NO ACTION,
    CONSTRAINT fk_mcra_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_mcra_notified_by FOREIGN KEY (notified_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_mcra_requester_nonblank CHECK (LEN(LTRIM(RTRIM(requester_name))) > 0)
);

CREATE INDEX ix_mcra_flag_requested
    ON dbo.missing_child_request_alerts (flag_id, requested_at DESC, id DESC);

CREATE INDEX ix_mcra_student_requested
    ON dbo.missing_child_request_alerts (student_id, requested_at DESC, id DESC);

-- 3. Michigan MCL 380.1135(1)-(4) 30-Day Proof of Identity & Day-60 Law Enforcement Referral Tracker
CREATE TABLE dbo.student_identity_verifications (
    id                          BIGINT IDENTITY(1,1) NOT NULL,
    student_id                  BIGINT               NOT NULL,
    enrollment_date             DATE                 NOT NULL,
    proof_kind                  NVARCHAR(40)         COLLATE Latin1_General_100_CI_AS NOT NULL
                                CONSTRAINT df_siv_proof_kind DEFAULT N'pending',
    verified_on                 DATE                 NULL,
    thirty_day_due_on           DATE                 NOT NULL,
    first_notice_sent_on        DATE                 NULL,
    second_notice_due_on        DATE                 NULL,
    second_notice_sent_on       DATE                 NULL,
    law_enforcement_referral_on DATE                 NULL,
    suspicious_affidavit_flagged BIT                 NOT NULL CONSTRAINT df_siv_suspicious DEFAULT 0,
    verified_by_user_id         BIGINT               NULL,
    notes                       NVARCHAR(500)        NULL,
    created_at                  DATETIME2(3)         NOT NULL CONSTRAINT df_siv_created_at DEFAULT SYSUTCDATETIME(),
    updated_at                  DATETIME2(3)         NOT NULL CONSTRAINT df_siv_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_identity_verifications PRIMARY KEY (id),
    CONSTRAINT fk_siv_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_siv_verified_by FOREIGN KEY (verified_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_siv_proof_kind CHECK (proof_kind IN (
        N'pending',
        N'birth_certificate',
        N'affidavit_with_id',
        N'passport_or_visa',
        N'court_order'
    ))
);

CREATE UNIQUE INDEX ux_student_identity_verifications_student
    ON dbo.student_identity_verifications (student_id);

CREATE INDEX ix_student_identity_verifications_due
    ON dbo.student_identity_verifications (proof_kind, thirty_day_due_on ASC, student_id);
GO

-- ---- C. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

-- 1. dbo.student_missing_child_flags
CREATE OR ALTER TRIGGER dbo.trg_student_missing_child_flags_record_changes
ON dbo.student_missing_child_flags
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_missing_child_flags',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',               CAST(d.student_id AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'law_enforcement_agency',   CAST(d.law_enforcement_agency AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.law_enforcement_agency AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'agency_phone',             CAST(d.agency_phone AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.agency_phone AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'case_reference',           CAST(d.case_reference AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.case_reference AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'flagged_on',               CAST(d.flagged_on AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.flagged_on AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'status',                   CAST(d.status AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2),
        (N'cancellation_received_on', CAST(d.cancellation_received_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.cancellation_received_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'removal_due_on',           CAST(d.removal_due_on AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.removal_due_on AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'removed_on',               CAST(d.removed_on AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.removed_on AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'recorded_by_user_id',      CAST(d.recorded_by_user_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.recorded_by_user_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- 2. dbo.missing_child_request_alerts
CREATE OR ALTER TRIGGER dbo.trg_missing_child_request_alerts_record_changes
ON dbo.missing_child_request_alerts
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'missing_child_request_alerts',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'flag_id',                     CAST(d.flag_id AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2, CAST(i.flag_id AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2),
        (N'student_id',                  CAST(d.student_id AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'requester_name',              CAST(d.requester_name AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.requester_name AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'requester_school',            CAST(d.requester_school AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.requester_school AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'requester_contact',           CAST(d.requester_contact AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.requester_contact AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'law_enforcement_notified_at', CAST(d.law_enforcement_notified_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.law_enforcement_notified_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'notified_by_user_id',         CAST(d.notified_by_user_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.notified_by_user_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'notes',                       CAST(d.notes AS NVARCHAR(4000))                       COLLATE Latin1_General_100_BIN2, CAST(i.notes AS NVARCHAR(4000))                       COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- 3. dbo.student_identity_verifications
CREATE OR ALTER TRIGGER dbo.trg_student_identity_verifications_record_changes
ON dbo.student_identity_verifications
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_identity_verifications',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',                  CAST(d.student_id AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'enrollment_date',             CAST(d.enrollment_date AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.enrollment_date AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'proof_kind',                  CAST(d.proof_kind AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.proof_kind AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'verified_on',                 CAST(d.verified_on AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.verified_on AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'thirty_day_due_on',           CAST(d.thirty_day_due_on AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.thirty_day_due_on AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'first_notice_sent_on',        CAST(d.first_notice_sent_on AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.first_notice_sent_on AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'second_notice_due_on',        CAST(d.second_notice_due_on AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.second_notice_due_on AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'second_notice_sent_on',       CAST(d.second_notice_sent_on AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.second_notice_sent_on AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'law_enforcement_referral_on', CAST(d.law_enforcement_referral_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.law_enforcement_referral_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'suspicious_affidavit_flagged',CAST(d.suspicious_affidavit_flagged AS NVARCHAR(4000))COLLATE Latin1_General_100_BIN2, CAST(i.suspicious_affidavit_flagged AS NVARCHAR(4000))COLLATE Latin1_General_100_BIN2),
        (N'verified_by_user_id',         CAST(d.verified_by_user_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.verified_by_user_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'notes',                       CAST(d.notes AS NVARCHAR(4000))                       COLLATE Latin1_General_100_BIN2, CAST(i.notes AS NVARCHAR(4000))                       COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- D. Explicit sis_query Denials on All 3 Base Tables ------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_missing_child_flags TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.missing_child_request_alerts TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_identity_verifications TO sis_query;
GO
