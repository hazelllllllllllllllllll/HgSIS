-- District database: USDA Written Parental Consent (7 CFR 245.6(h)-(k)), Verification Follow-Up,
-- FCC 2025 TCPA Free-Text Inbound Review Queue, and Bus Contractor SFTP Data-Minimization Columns (V071).
--
-- Compliance Wave C3 — Track C3-D (P0-28, P0-29, P0-30, P1-30, P1-31, P1-32, P1-33):
--   * Dual-seeds permissions into BOTH dbo.permissions and dbo.role_permissions (COLLATE DATABASE_DEFAULT):
--       - cafeteria.disclosure_consent_manage (area N'cafeteria', sort_order 2720, default district_admin,food_service_director)
--       - outreach.inbound_review_manage (area N'operations', sort_order 2730, default district_admin,school_admin,attendance_clerk)
--   * P0-28 (USDA 7 CFR 245.6(h)-(k) Consents, Agreements & Append-Only Disclosure Ledger):
--       1. dbo.cafeteria_disclosure_consents (audit trigger, sis_query DENY)
--       2. dbo.cafeteria_disclosure_agreements (audit trigger, sis_query DENY)
--       3. dbo.cafeteria_disclosure_log (immutable AFTER UPDATE, DELETE trigger THROW 51033, sis_query DENY)
--       4. Idempotently expands dbo.cafeteria_verification_cases with follow_up_contact_at,
--          adverse_notice_sent_on, and adverse_effective_on (via COL_LENGTH).
--   * P0-29 (FCC 24-24 TCPA 10-Business-Day Free-Text Inbound Review Queue):
--       5. dbo.comms_inbound_review_queue (audit trigger, sis_query DENY)
--   * P0-30 & P1-33 (Bus Contractor Feed Minimization):
--       6. Idempotently expands dbo.transport_sync_profiles with riders_only (DEFAULT 1),
--          include_uic (DEFAULT 0), include_dob (DEFAULT 0), include_medical_code (DEFAULT 0),
--          and refreshes dbo.trg_transport_sync_profiles_record_changes.
--
-- Strict SQL Server invariants:
--   * Exact numeric types only (BIGINT, INT, BIT; zero FLOAT / REAL).
--   * NVARCHAR, DATETIME2(3) UTC timestamps, COLLATE DATABASE_DEFAULT, ON DELETE NO ACTION on every FK.
--   * Set-based dbo.record_changes audit triggers; explicit DENY SELECT, INSERT, UPDATE, DELETE to sis_query.

-- ---- A. Permission Dual-Sync (sort_order 2720, 2730; COLLATE DATABASE_DEFAULT) -------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'cafeteria.disclosure_consent_manage', N'cafeteria', N'Meal Disclosure Consents',
     N'Record and revoke USDA 7 CFR 245.6(h)-(k) written parental disclosure consents, manage recipient agreements, and review disclosure logs.',
     1, N'district_admin,food_service_director', 2720),
    (N'outreach.inbound_review_manage', N'operations', N'Inbound Opt-Out Review Queue',
     N'Review and resolve FCC 2025 TCPA free-text inbound opt-out replies within the 10-business-day SLA.',
     1, N'district_admin,school_admin,attendance_clerk', 2730)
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
    (N'cafeteria.disclosure_consent_manage', N'district_admin,food_service_director'),
    (N'outreach.inbound_review_manage',      N'district_admin,school_admin,attendance_clerk')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order IN (2720, 2730)
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. P0-28: USDA 7 CFR 245.6(h)-(k) Disclosure Consents, Agreements & Append-Only Log ---------------

CREATE TABLE dbo.cafeteria_disclosure_consents (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    student_id              BIGINT               NOT NULL,
    school_year_id          BIGINT               NOT NULL,
    program_scope           NVARCHAR(48)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    consented               BIT                  NOT NULL,
    signed_by_guardian_name NVARCHAR(200)        NOT NULL,
    signed_on               DATE                 NOT NULL,
    revoked_on              DATE                 NULL,
    recorded_by_user_id     BIGINT               NULL,
    created_at              DATETIME2(3)         NOT NULL CONSTRAINT df_cdc_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_cafeteria_disclosure_consents PRIMARY KEY (id),
    CONSTRAINT fk_cdc_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cdc_school_year FOREIGN KEY (school_year_id)
        REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cdc_recorded_by FOREIGN KEY (recorded_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_cdc_program_scope CHECK (program_scope IN (
        N'fee_waiver',
        N'athletics_waiver',
        N'testing_waiver',
        N'medicaid_chip',
        N'other_educational'
    )),
    CONSTRAINT ck_cdc_guardian_nonblank CHECK (LEN(LTRIM(RTRIM(signed_by_guardian_name))) > 0),
    CONSTRAINT ck_cdc_revoked_after_signed CHECK (revoked_on IS NULL OR revoked_on >= signed_on)
);

CREATE INDEX ix_cdc_student_year_scope
    ON dbo.cafeteria_disclosure_consents (student_id, school_year_id, program_scope, consented, revoked_on);

CREATE TABLE dbo.cafeteria_disclosure_agreements (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    recipient_program  NVARCHAR(160)        NOT NULL,
    purpose_code       NVARCHAR(48)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    signed_on          DATE                 NOT NULL,
    expires_on         DATE                 NOT NULL,
    active             BIT                  NOT NULL CONSTRAINT df_caf_da_active DEFAULT 1,
    created_by_user_id BIGINT               NULL,
    created_at         DATETIME2(3)         NOT NULL CONSTRAINT df_caf_da_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_cafeteria_disclosure_agreements PRIMARY KEY (id),
    CONSTRAINT fk_caf_da_created_by FOREIGN KEY (created_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_caf_da_recipient_nonblank CHECK (LEN(LTRIM(RTRIM(recipient_program))) > 0),
    CONSTRAINT ck_caf_da_purpose_nonblank CHECK (LEN(LTRIM(RTRIM(purpose_code))) > 0),
    CONSTRAINT ck_caf_da_dates CHECK (expires_on >= signed_on)
);

CREATE INDEX ix_caf_da_active_purpose
    ON dbo.cafeteria_disclosure_agreements (active, purpose_code, expires_on DESC);

CREATE TABLE dbo.cafeteria_disclosure_log (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    student_id           BIGINT               NOT NULL,
    consent_id           BIGINT               NULL,
    agreement_id         BIGINT               NULL,
    recipient_program    NVARCHAR(160)        NOT NULL,
    disclosed_at         DATETIME2(3)         NOT NULL CONSTRAINT df_cdl_disclosed_at DEFAULT SYSUTCDATETIME(),
    disclosed_by_user_id BIGINT               NULL,
    CONSTRAINT pk_cafeteria_disclosure_log PRIMARY KEY (id),
    CONSTRAINT fk_cdl_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cdl_consent FOREIGN KEY (consent_id)
        REFERENCES dbo.cafeteria_disclosure_consents (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cdl_agreement FOREIGN KEY (agreement_id)
        REFERENCES dbo.cafeteria_disclosure_agreements (id) ON DELETE NO ACTION,
    CONSTRAINT fk_cdl_disclosed_by FOREIGN KEY (disclosed_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_cdl_recipient_nonblank CHECK (LEN(LTRIM(RTRIM(recipient_program))) > 0)
);

CREATE INDEX ix_cdl_student_disclosed
    ON dbo.cafeteria_disclosure_log (student_id, disclosed_at DESC, id DESC);
GO

-- Idempotently expand dbo.cafeteria_verification_cases with follow_up_contact_at & adverse notice dates.
IF COL_LENGTH(N'dbo.cafeteria_verification_cases', N'follow_up_contact_at') IS NULL
BEGIN
    ALTER TABLE dbo.cafeteria_verification_cases
        ADD follow_up_contact_at DATETIME2(3) NULL;
END;

IF COL_LENGTH(N'dbo.cafeteria_verification_cases', N'adverse_notice_sent_on') IS NULL
BEGIN
    ALTER TABLE dbo.cafeteria_verification_cases
        ADD adverse_notice_sent_on DATE NULL;
END;

IF COL_LENGTH(N'dbo.cafeteria_verification_cases', N'adverse_effective_on') IS NULL
BEGIN
    ALTER TABLE dbo.cafeteria_verification_cases
        ADD adverse_effective_on DATE NULL;
END;
GO

-- ---- C. P0-29: FCC 2025 TCPA Free-Text Inbound Review Queue --------------------------------------------

CREATE TABLE dbo.comms_inbound_review_queue (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    channel             NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    from_address        NVARCHAR(160)        NOT NULL,
    raw_body            NVARCHAR(1000)       NOT NULL,
    received_at         DATETIME2(3)         NOT NULL CONSTRAINT df_cirq_received_at DEFAULT SYSUTCDATETIME(),
    due_by_at           DATETIME2(3)         NOT NULL,
    status              NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL
                        CONSTRAINT df_cirq_status DEFAULT N'pending',
    resolved_by_user_id BIGINT               NULL,
    resolved_at         DATETIME2(3)         NULL,
    resolution_note     NVARCHAR(500)        NULL,
    CONSTRAINT pk_comms_inbound_review_queue PRIMARY KEY (id),
    CONSTRAINT fk_cirq_resolved_by FOREIGN KEY (resolved_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_cirq_channel CHECK (channel IN (N'sms', N'voice', N'email')),
    CONSTRAINT ck_cirq_status CHECK (status IN (N'pending', N'opted_out', N'dismissed')),
    CONSTRAINT ck_cirq_from_nonblank CHECK (LEN(LTRIM(RTRIM(from_address))) > 0)
);

CREATE INDEX ix_cirq_status_due
    ON dbo.comms_inbound_review_queue (status, due_by_at ASC, id ASC);
GO

-- ---- D. P0-30 & P1-33: Bus Contractor Feed Minimization Columns on dbo.transport_sync_profiles ---------

IF COL_LENGTH(N'dbo.transport_sync_profiles', N'riders_only') IS NULL
BEGIN
    ALTER TABLE dbo.transport_sync_profiles
        ADD riders_only BIT NOT NULL CONSTRAINT df_tsp_riders_only DEFAULT 1;
END;

IF COL_LENGTH(N'dbo.transport_sync_profiles', N'include_uic') IS NULL
BEGIN
    ALTER TABLE dbo.transport_sync_profiles
        ADD include_uic BIT NOT NULL CONSTRAINT df_tsp_include_uic DEFAULT 0;
END;

IF COL_LENGTH(N'dbo.transport_sync_profiles', N'include_dob') IS NULL
BEGIN
    ALTER TABLE dbo.transport_sync_profiles
        ADD include_dob BIT NOT NULL CONSTRAINT df_tsp_include_dob DEFAULT 0;
END;

IF COL_LENGTH(N'dbo.transport_sync_profiles', N'include_medical_code') IS NULL
BEGIN
    ALTER TABLE dbo.transport_sync_profiles
        ADD include_medical_code BIT NOT NULL CONSTRAINT df_tsp_include_medical DEFAULT 0;
END;
GO

-- ---- E. Append-Only Immutability Trigger (THROW 51033) & Set-Based dbo.record_changes Audit Triggers ---

CREATE OR ALTER TRIGGER dbo.trg_cafeteria_disclosure_log_immutable
ON dbo.cafeteria_disclosure_log
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    THROW 51033, N'cafeteria_disclosure_log is append-only under USDA 7 CFR 245.6(h)-(k) and cannot be updated or deleted.', 1;
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_cafeteria_disclosure_consents_record_changes
ON dbo.cafeteria_disclosure_consents
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'cafeteria_disclosure_consents',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',              CAST(d.student_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'school_year_id',          CAST(d.school_year_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'program_scope',           CAST(d.program_scope AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.program_scope AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'consented',               CAST(d.consented AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.consented AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'signed_by_guardian_name', CAST(d.signed_by_guardian_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.signed_by_guardian_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'signed_on',               CAST(d.signed_on AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.signed_on AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'revoked_on',              CAST(d.revoked_on AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.revoked_on AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'recorded_by_user_id',     CAST(d.recorded_by_user_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.recorded_by_user_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_cafeteria_disclosure_agreements_record_changes
ON dbo.cafeteria_disclosure_agreements
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'cafeteria_disclosure_agreements',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'recipient_program',  CAST(d.recipient_program AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.recipient_program AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'purpose_code',       CAST(d.purpose_code AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.purpose_code AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'signed_on',          CAST(d.signed_on AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.signed_on AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'expires_on',         CAST(d.expires_on AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.expires_on AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'active',             CAST(d.active AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id', CAST(d.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_comms_inbound_review_queue_record_changes
ON dbo.comms_inbound_review_queue
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'comms_inbound_review_queue',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'channel',             CAST(d.channel AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.channel AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'from_address',        CAST(d.from_address AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.from_address AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'due_by_at',           CAST(d.due_by_at AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.due_by_at AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'status',              CAST(d.status AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'resolved_by_user_id', CAST(d.resolved_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.resolved_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'resolved_at',         CAST(d.resolved_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.resolved_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'resolution_note',     CAST(d.resolution_note AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.resolution_note AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_transport_sync_profiles_record_changes
ON dbo.transport_sync_profiles
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'transport_sync_profiles',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'profile_key',
            CAST(d.profile_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.profile_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'vendor_type',
            CAST(d.vendor_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.vendor_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'contractor_brand',
            CAST(d.contractor_brand AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.contractor_brand AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sftp_enabled',
            CAST(d.sftp_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.sftp_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'riders_only',
            CAST(d.riders_only AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.riders_only AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'include_uic',
            CAST(d.include_uic AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.include_uic AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'include_dob',
            CAST(d.include_dob AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.include_dob AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'include_medical_code',
            CAST(d.include_medical_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.include_medical_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'last_sftp_status',
            CAST(d.last_sftp_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.last_sftp_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active',
            CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'transport_settings_ciphertext_sha256',
            CASE WHEN d.transport_settings_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.transport_settings_ciphertext), 2) END COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.transport_settings_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.transport_settings_ciphertext), 2) END COLLATE Latin1_General_100_BIN2),
        (N'webhook_secret_ciphertext_sha256',
            CASE WHEN d.webhook_secret_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.webhook_secret_ciphertext), 2) END COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.webhook_secret_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.webhook_secret_ciphertext), 2) END COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- F. Explicit sis_query Denials on All New Base Tables ----------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_disclosure_consents TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_disclosure_agreements TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_disclosure_log TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.comms_inbound_review_queue TO sis_query;
GO
