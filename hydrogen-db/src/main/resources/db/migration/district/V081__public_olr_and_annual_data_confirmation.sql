-- District database: Public Parent Online Registration (OLR) & Annual Data Confirmation (V081).
--
-- Wave 2 Track 2A:
--   * Dual-seeds permission olr.manage (area = N'enrollment', sort_order = 2840, sensitive = 1,
--     default_role_keys = N'district_admin,registrar,school_admin') into BOTH dbo.permissions and
--     dbo.role_permissions using COLLATE DATABASE_DEFAULT.
--   * Expands dbo.pre_enrollment_packets idempotently for unauthenticated public OLR submissions
--     (nullable created_by_user_id, submission_channel, applicant_email, SHA-256 resume token hash,
--     preferred_language, e-signature fields, and sibling_group_key).
--   * Creates dbo.olr_public_campaigns (per-school-year public OLR & Annual Data Confirmation
--     district toggles, allowed schools JSON list, welcome text, optional schedule-gate toggle).
--   * Creates dbo.annual_data_confirmations (per-student, per-school-year returning-family
--     verification record with demographics/contacts/permissions JSON snapshots, address-change
--     residency-review queue flag, proposed address JSON, e-signature, and registrar review fields).
--   * Adds set-based dbo.record_changes triggers on both new tables and explicit sis_query DENYs.
--
-- Strict SQL Server invariants:
--   * BIGINT IDENTITY(1,1), DATETIME2(3) UTC (SYSUTCDATETIME()), exact numeric types only,
--     ON DELETE NO ACTION on every FK, ISJSON(...) = 1 on every JSON column,
--     COLLATE DATABASE_DEFAULT in permission dual-sync, no row-level security policies.

-- ---- A. Permission Dual-Sync (sort_order = 2840; COLLATE DATABASE_DEFAULT) ------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'olr.manage', N'enrollment', N'Online Registration + Data Confirmation',
     N'Configure public Online Registration campaigns, eligible schools, welcome instructions, and Annual Data Confirmation settings and completion tracking.',
     1, N'district_admin,registrar,school_admin', 2840)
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
    (N'olr.manage', N'district_admin,registrar,school_admin')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order = 2840
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. Idempotent Expansion of dbo.pre_enrollment_packets for Public OLR ------------------------------

IF EXISTS (
    SELECT 1
    FROM sys.columns
    WHERE object_id = OBJECT_ID(N'dbo.pre_enrollment_packets')
      AND name = N'created_by_user_id'
      AND is_nullable = 0
)
BEGIN
    ALTER TABLE dbo.pre_enrollment_packets ALTER COLUMN created_by_user_id BIGINT NULL;
END;

IF COL_LENGTH(N'dbo.pre_enrollment_packets', N'submission_channel') IS NULL
BEGIN
    ALTER TABLE dbo.pre_enrollment_packets ADD
        submission_channel NVARCHAR(24) COLLATE Latin1_General_100_CI_AS NOT NULL
            CONSTRAINT df_pre_enr_channel DEFAULT N'staff';
END;

IF COL_LENGTH(N'dbo.pre_enrollment_packets', N'applicant_email') IS NULL
BEGIN
    ALTER TABLE dbo.pre_enrollment_packets ADD
        applicant_email NVARCHAR(320) COLLATE Latin1_General_100_CI_AS NULL;
END;

IF COL_LENGTH(N'dbo.pre_enrollment_packets', N'resume_token_hash_sha256') IS NULL
BEGIN
    ALTER TABLE dbo.pre_enrollment_packets ADD
        resume_token_hash_sha256 NCHAR(64) COLLATE Latin1_General_100_CI_AS NULL;
END;

IF COL_LENGTH(N'dbo.pre_enrollment_packets', N'preferred_language') IS NULL
BEGIN
    ALTER TABLE dbo.pre_enrollment_packets ADD
        preferred_language NVARCHAR(16) COLLATE Latin1_General_100_CI_AS NOT NULL
            CONSTRAINT df_pre_enr_lang DEFAULT N'en';
END;

IF COL_LENGTH(N'dbo.pre_enrollment_packets', N'e_signed_name') IS NULL
BEGIN
    ALTER TABLE dbo.pre_enrollment_packets ADD
        e_signed_name NVARCHAR(160) NULL;
END;

IF COL_LENGTH(N'dbo.pre_enrollment_packets', N'e_signed_at') IS NULL
BEGIN
    ALTER TABLE dbo.pre_enrollment_packets ADD
        e_signed_at DATETIME2(3) NULL;
END;

IF COL_LENGTH(N'dbo.pre_enrollment_packets', N'sibling_group_key') IS NULL
BEGIN
    ALTER TABLE dbo.pre_enrollment_packets ADD
        sibling_group_key NVARCHAR(64) COLLATE Latin1_General_100_CI_AS NULL;
END;
GO

IF OBJECT_ID(N'dbo.ck_pre_enr_channel', N'C') IS NULL
BEGIN
    ALTER TABLE dbo.pre_enrollment_packets ADD
        CONSTRAINT ck_pre_enr_channel CHECK (submission_channel IN (N'staff', N'public_olr'));
END;

IF OBJECT_ID(N'dbo.ck_pre_enr_lang', N'C') IS NULL
BEGIN
    ALTER TABLE dbo.pre_enrollment_packets ADD
        CONSTRAINT ck_pre_enr_lang CHECK (preferred_language IN (N'en', N'es', N'ar', N'bn'));
END;

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_pre_enr_sibling_group'
      AND object_id = OBJECT_ID(N'dbo.pre_enrollment_packets')
)
BEGIN
    CREATE INDEX ix_pre_enr_sibling_group
        ON dbo.pre_enrollment_packets (sibling_group_key)
        WHERE sibling_group_key IS NOT NULL;
END;

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_pre_enr_channel_status'
      AND object_id = OBJECT_ID(N'dbo.pre_enrollment_packets')
)
BEGIN
    CREATE INDEX ix_pre_enr_channel_status
        ON dbo.pre_enrollment_packets (submission_channel, status, updated_at DESC);
END;
GO

-- ---- C. District OLR & Annual Data Confirmation Campaigns ----------------------------------------------

IF OBJECT_ID(N'dbo.olr_public_campaigns', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.olr_public_campaigns (
        id                           BIGINT IDENTITY(1,1) NOT NULL,
        school_year_id               BIGINT         NOT NULL,
        public_olr_enabled           BIT            NOT NULL CONSTRAINT df_olr_campaigns_public_enabled DEFAULT 0,
        allowed_school_ids_json      NVARCHAR(MAX)  NOT NULL CONSTRAINT df_olr_campaigns_allowed_schools DEFAULT N'[]',
        welcome_message              NVARCHAR(1000) NULL,
        data_confirmation_enabled    BIT            NOT NULL CONSTRAINT df_olr_campaigns_confirm_enabled DEFAULT 0,
        gate_schedule_until_confirmed BIT           NOT NULL CONSTRAINT df_olr_campaigns_gate_schedule DEFAULT 0,
        updated_by_user_id           BIGINT         NULL,
        created_at                   DATETIME2(3)   NOT NULL CONSTRAINT df_olr_campaigns_created_at DEFAULT SYSUTCDATETIME(),
        updated_at                   DATETIME2(3)   NOT NULL CONSTRAINT df_olr_campaigns_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_olr_public_campaigns PRIMARY KEY (id),
        CONSTRAINT uq_olr_public_campaigns_year UNIQUE (school_year_id),
        CONSTRAINT fk_olr_campaigns_school_year FOREIGN KEY (school_year_id)
            REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
        CONSTRAINT fk_olr_campaigns_updated_by FOREIGN KEY (updated_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_olr_campaigns_allowed_schools_json CHECK (ISJSON(allowed_school_ids_json) = 1)
    );
END;
GO

-- ---- D. Returning-Family Annual Data Confirmations -----------------------------------------------------

IF OBJECT_ID(N'dbo.annual_data_confirmations', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.annual_data_confirmations (
        id                           BIGINT IDENTITY(1,1) NOT NULL,
        school_year_id               BIGINT         NOT NULL,
        student_id                   BIGINT         NOT NULL,
        guardian_id                  BIGINT         NOT NULL,
        status                       NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL
            CONSTRAINT df_adc_status DEFAULT N'pending',
        confirmed_demographics_json  NVARCHAR(MAX)  NOT NULL CONSTRAINT df_adc_demographics DEFAULT N'{}',
        confirmed_contacts_json      NVARCHAR(MAX)  NOT NULL CONSTRAINT df_adc_contacts DEFAULT N'{}',
        confirmed_permissions_json   NVARCHAR(MAX)  NOT NULL CONSTRAINT df_adc_permissions DEFAULT N'{}',
        address_changed              BIT            NOT NULL CONSTRAINT df_adc_address_changed DEFAULT 0,
        proposed_address_json        NVARCHAR(MAX)  NULL,
        e_signed_name                NVARCHAR(160)  NULL,
        e_signed_at                  DATETIME2(3)   NULL,
        reviewed_by_user_id          BIGINT         NULL,
        reviewed_at                  DATETIME2(3)   NULL,
        created_at                   DATETIME2(3)   NOT NULL CONSTRAINT df_adc_created_at DEFAULT SYSUTCDATETIME(),
        updated_at                   DATETIME2(3)   NOT NULL CONSTRAINT df_adc_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_annual_data_confirmations PRIMARY KEY (id),
        CONSTRAINT uq_annual_data_confirmations_year_student UNIQUE (school_year_id, student_id),
        CONSTRAINT fk_adc_school_year FOREIGN KEY (school_year_id)
            REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
        CONSTRAINT fk_adc_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_adc_guardian FOREIGN KEY (guardian_id)
            REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
        CONSTRAINT fk_adc_reviewed_by FOREIGN KEY (reviewed_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_adc_status CHECK (status IN (N'pending', N'confirmed', N'residency_review')),
        CONSTRAINT ck_adc_demographics_json CHECK (ISJSON(confirmed_demographics_json) = 1),
        CONSTRAINT ck_adc_contacts_json CHECK (ISJSON(confirmed_contacts_json) = 1),
        CONSTRAINT ck_adc_permissions_json CHECK (ISJSON(confirmed_permissions_json) = 1),
        CONSTRAINT ck_adc_proposed_address_json CHECK (
            proposed_address_json IS NULL OR ISJSON(proposed_address_json) = 1
        )
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_adc_year_status'
      AND object_id = OBJECT_ID(N'dbo.annual_data_confirmations')
)
BEGIN
    CREATE INDEX ix_adc_year_status
        ON dbo.annual_data_confirmations (school_year_id, status, updated_at DESC);
END;

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_adc_guardian'
      AND object_id = OBJECT_ID(N'dbo.annual_data_confirmations')
)
BEGIN
    CREATE INDEX ix_adc_guardian
        ON dbo.annual_data_confirmations (guardian_id, school_year_id);
END;

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_adc_student'
      AND object_id = OBJECT_ID(N'dbo.annual_data_confirmations')
)
BEGIN
    CREATE INDEX ix_adc_student
        ON dbo.annual_data_confirmations (student_id);
END;
GO

-- ---- E. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_olr_public_campaigns_record_changes
ON dbo.olr_public_campaigns
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'olr_public_campaigns',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_year_id',
            CAST(d.school_year_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.school_year_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'public_olr_enabled',
            CAST(d.public_olr_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.public_olr_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'allowed_school_ids_json',
            CAST(d.allowed_school_ids_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.allowed_school_ids_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'welcome_message',
            CAST(d.welcome_message AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.welcome_message AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'data_confirmation_enabled',
            CAST(d.data_confirmation_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.data_confirmation_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'gate_schedule_until_confirmed',
            CAST(d.gate_schedule_until_confirmed AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.gate_schedule_until_confirmed AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'updated_by_user_id',
            CAST(d.updated_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.updated_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_annual_data_confirmations_record_changes
ON dbo.annual_data_confirmations
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'annual_data_confirmations',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_year_id',
            CAST(d.school_year_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.school_year_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'student_id',
            CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'guardian_id',
            CAST(d.guardian_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.guardian_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status',
            CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'address_changed',
            CAST(d.address_changed AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.address_changed AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'e_signed_name',
            CAST(d.e_signed_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.e_signed_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'e_signed_at',
            CAST(d.e_signed_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.e_signed_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'reviewed_by_user_id',
            CAST(d.reviewed_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.reviewed_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'reviewed_at',
            CAST(d.reviewed_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.reviewed_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- F. Explicit sis_query DENY on New Base Tables -----------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.olr_public_campaigns TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.annual_data_confirmations TO sis_query;
GO
