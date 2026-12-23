-- District database: Michigan CEPI Completeness — SY 2026-27 Collections, Request-for-UIC XML Ledger,
-- GAD Cohort Tracking, and Form DS-4061 / Worksheet A & B Audit Persistence (V083).
--
-- Wave 2 Track 4A (T1-04):
--   * Expands dbo.cepi_collection_runs:
--       - Recreates ck_cepi_runs_collection_type adding N'early_roster', N'gad', and N'request_for_uic'.
--       - Idempotently adds schema_version NVARCHAR(16) NOT NULL DEFAULT N'2026-2027'.
--       - Updates dbo.trg_cepi_collection_runs_record_changes to audit schema_version (still excluding xml_payload).
--   * Creates dbo.cepi_uic_requests (Request-for-UIC XML batch ledger) and idempotently adds
--     uic_request_id (FK -> dbo.cepi_uic_requests ON DELETE NO ACTION) and match_confidence to
--     dbo.cepi_uic_resolution_queue, updating its audit trigger and status CHECK constraint.
--   * Creates dbo.cepi_gad_cohorts (4/5/6-year Michigan CEPI Graduation & Dropout cohort ledger).
--   * Creates dbo.count_day_worksheets (DS-4061, Worksheet A Gen-Ed FTE, Worksheet B SpEd Sec 52 / 53a FTE).
--   * Adds set-based dbo.record_changes audit triggers on all 3 new base tables (Latin1_General_100_BIN2 +
--     DATALENGTH + SESSION_CONTEXT(N'sis_actor_user_id')).
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE to sis_query on all 3 new base tables
--     (and re-asserts denials on altered CEPI base tables).
--   * Refreshes reporting_cepi.collection_summary_v (exposing schema_version) and creates count-only
--     reporting_cepi.gad_cohort_summary_v (zero student PII, gated by sis_internal.has_cepi_view_access(),
--     GRANT SELECT to sis_query).
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs; exact numeric types only (INT, SMALLINT, BIT, DECIMAL(5,4), DECIMAL(10,4);
--     zero FLOAT / REAL); DATETIME2(3) UTC timestamps (SYSUTCDATETIME()); ON DELETE NO ACTION on every FK;
--     COLLATE DATABASE_DEFAULT on cross-table string comparisons; zero CREATE SECURITY POLICY.

-- ---- A. Expand dbo.cepi_collection_runs (early_roster, gad, request_for_uic + schema_version) ----------

IF EXISTS (
    SELECT 1
    FROM sys.check_constraints
    WHERE name = N'ck_cepi_runs_collection_type'
      AND parent_object_id = OBJECT_ID(N'dbo.cepi_collection_runs')
)
BEGIN
    ALTER TABLE dbo.cepi_collection_runs
        DROP CONSTRAINT ck_cepi_runs_collection_type;
END;
GO

IF NOT EXISTS (
    SELECT 1
    FROM sys.check_constraints
    WHERE name = N'ck_cepi_runs_collection_type'
      AND parent_object_id = OBJECT_ID(N'dbo.cepi_collection_runs')
)
BEGIN
    ALTER TABLE dbo.cepi_collection_runs
        ADD CONSTRAINT ck_cepi_runs_collection_type CHECK (collection_type IN (
            N'fall_general',
            N'spring_general',
            N'eoy_general',
            N'srm',
            N'tsdl',
            N'early_childhood',
            N'rep',
            N'rep_fall',
            N'rep_eoy',
            N'cteis',
            N'early_roster',
            N'gad',
            N'request_for_uic'
        ));
END;
GO

IF COL_LENGTH(N'dbo.cepi_collection_runs', N'schema_version') IS NULL
BEGIN
    ALTER TABLE dbo.cepi_collection_runs
        ADD schema_version NVARCHAR(16) COLLATE Latin1_General_100_CI_AS NOT NULL
            CONSTRAINT df_cepi_runs_schema_ver DEFAULT N'2026-2027';
END;
GO

-- ---- B. Create dbo.cepi_uic_requests & Expand dbo.cepi_uic_resolution_queue ----------------------------

IF OBJECT_ID(N'dbo.cepi_uic_requests', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.cepi_uic_requests (
        id                   BIGINT IDENTITY(1,1) NOT NULL,
        school_year_id       BIGINT               NOT NULL,
        batch_key            NVARCHAR(60)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        district_eem_code    NVARCHAR(10)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        status               NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_cepi_uic_req_status DEFAULT N'draft',
        request_count        INT                  NOT NULL CONSTRAINT df_cepi_uic_req_count DEFAULT 0,
        matched_count        INT                  NOT NULL CONSTRAINT df_cepi_uic_req_matched DEFAULT 0,
        conflict_count       INT                  NOT NULL CONSTRAINT df_cepi_uic_req_conflict DEFAULT 0,
        error_count          INT                  NOT NULL CONSTRAINT df_cepi_uic_req_error DEFAULT 0,
        request_xml_sha256   NCHAR(64)            COLLATE Latin1_General_100_CI_AS NULL,
        response_xml_sha256  NCHAR(64)            COLLATE Latin1_General_100_CI_AS NULL,
        exported_by_user_id  BIGINT               NULL,
        exported_at          DATETIME2(3)         NULL,
        imported_by_user_id  BIGINT               NULL,
        imported_at          DATETIME2(3)         NULL,
        notes                NVARCHAR(500)        NULL,
        created_at           DATETIME2(3)         NOT NULL CONSTRAINT df_cepi_uic_req_created_at DEFAULT SYSUTCDATETIME(),
        updated_at           DATETIME2(3)         NOT NULL CONSTRAINT df_cepi_uic_req_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_cepi_uic_requests PRIMARY KEY (id),
        CONSTRAINT uq_cepi_uic_requests_batch_key UNIQUE (batch_key),
        CONSTRAINT fk_cepi_uic_req_school_year FOREIGN KEY (school_year_id)
            REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cepi_uic_req_exported_by FOREIGN KEY (exported_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cepi_uic_req_imported_by FOREIGN KEY (imported_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_cepi_uic_req_batch_not_blank CHECK (LEN(LTRIM(RTRIM(batch_key))) > 0),
        CONSTRAINT ck_cepi_uic_req_status CHECK (status IN (
            N'draft', N'exported', N'imported', N'partial_conflict', N'error'
        )),
        CONSTRAINT ck_cepi_uic_req_counts CHECK (
            request_count >= 0
            AND matched_count >= 0
            AND conflict_count >= 0
            AND error_count >= 0
        ),
        CONSTRAINT ck_cepi_uic_req_sha256 CHECK (
            (request_xml_sha256 IS NULL OR LEN(request_xml_sha256) = 64)
            AND (response_xml_sha256 IS NULL OR LEN(response_xml_sha256) = 64)
        )
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_cepi_uic_requests_year_status'
      AND object_id = OBJECT_ID(N'dbo.cepi_uic_requests')
)
BEGIN
    CREATE INDEX ix_cepi_uic_requests_year_status
        ON dbo.cepi_uic_requests (school_year_id, status, exported_at DESC);
END;
GO

IF COL_LENGTH(N'dbo.cepi_uic_resolution_queue', N'uic_request_id') IS NULL
BEGIN
    ALTER TABLE dbo.cepi_uic_resolution_queue
        ADD uic_request_id BIGINT NULL;
END;

IF COL_LENGTH(N'dbo.cepi_uic_resolution_queue', N'match_confidence') IS NULL
BEGIN
    ALTER TABLE dbo.cepi_uic_resolution_queue
        ADD match_confidence NVARCHAR(24) COLLATE Latin1_General_100_CI_AS NULL;
END;
GO

IF NOT EXISTS (
    SELECT 1
    FROM sys.foreign_keys
    WHERE name = N'fk_cepi_uic_queue_request'
      AND parent_object_id = OBJECT_ID(N'dbo.cepi_uic_resolution_queue')
)
BEGIN
    ALTER TABLE dbo.cepi_uic_resolution_queue
        ADD CONSTRAINT fk_cepi_uic_queue_request FOREIGN KEY (uic_request_id)
            REFERENCES dbo.cepi_uic_requests (id) ON DELETE NO ACTION;
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_cepi_uic_queue_request'
      AND object_id = OBJECT_ID(N'dbo.cepi_uic_resolution_queue')
)
BEGIN
    CREATE INDEX ix_cepi_uic_queue_request
        ON dbo.cepi_uic_resolution_queue (uic_request_id)
        WHERE uic_request_id IS NOT NULL;
END;
GO

IF EXISTS (
    SELECT 1
    FROM sys.check_constraints
    WHERE name = N'ck_cepi_uic_status'
      AND parent_object_id = OBJECT_ID(N'dbo.cepi_uic_resolution_queue')
)
BEGIN
    ALTER TABLE dbo.cepi_uic_resolution_queue
        DROP CONSTRAINT ck_cepi_uic_status;
END;
GO

IF NOT EXISTS (
    SELECT 1
    FROM sys.check_constraints
    WHERE name = N'ck_cepi_uic_status'
      AND parent_object_id = OBJECT_ID(N'dbo.cepi_uic_resolution_queue')
)
BEGIN
    ALTER TABLE dbo.cepi_uic_resolution_queue
        ADD CONSTRAINT ck_cepi_uic_status CHECK (status IN (
            N'pending_request', N'exported', N'matched', N'conflict', N'error'
        ));
END;
GO

-- ---- C. Create dbo.cepi_gad_cohorts (Graduation & Dropout Cohort Audit Ledger) -------------------------

IF OBJECT_ID(N'dbo.cepi_gad_cohorts', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.cepi_gad_cohorts (
        id                     BIGINT IDENTITY(1,1) NOT NULL,
        school_year_id         BIGINT               NOT NULL,
        student_id             BIGINT               NOT NULL,
        cohort_year            SMALLINT             NOT NULL,
        first_ninth_grade_date DATE                 NULL,
        cepi_exit_status_code  NVARCHAR(8)          COLLATE Latin1_General_100_CI_AS NULL,
        cohort_outcome         NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_cepi_gad_outcome DEFAULT N'on_track',
        transfer_evidence_ref  NVARCHAR(240)        NULL,
        verified               BIT                  NOT NULL CONSTRAINT df_cepi_gad_verified DEFAULT 0,
        verified_by_user_id    BIGINT               NULL,
        verified_at            DATETIME2(3)         NULL,
        notes                  NVARCHAR(500)        NULL,
        updated_at             DATETIME2(3)         NOT NULL CONSTRAINT df_cepi_gad_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_cepi_gad_cohorts PRIMARY KEY (id),
        CONSTRAINT uq_cepi_gad_cohorts_year_student UNIQUE (school_year_id, student_id),
        CONSTRAINT fk_cepi_gad_school_year FOREIGN KEY (school_year_id)
            REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cepi_gad_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cepi_gad_verified_by FOREIGN KEY (verified_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_cepi_gad_cohort_year CHECK (cohort_year BETWEEN 1990 AND 2100),
        CONSTRAINT ck_cepi_gad_outcome CHECK (cohort_outcome IN (
            N'on_track', N'graduated', N'ged_or_other', N'dropout', N'transfer_verified', N'exempt'
        ))
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_cepi_gad_cohorts_year_cohort'
      AND object_id = OBJECT_ID(N'dbo.cepi_gad_cohorts')
)
BEGIN
    CREATE INDEX ix_cepi_gad_cohorts_year_cohort
        ON dbo.cepi_gad_cohorts (school_year_id, cohort_year, cohort_outcome);
END;

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_cepi_gad_cohorts_student'
      AND object_id = OBJECT_ID(N'dbo.cepi_gad_cohorts')
)
BEGIN
    CREATE INDEX ix_cepi_gad_cohorts_student
        ON dbo.cepi_gad_cohorts (student_id, cohort_year);
END;
GO

-- ---- D. Create dbo.count_day_worksheets (DS-4061, Worksheet A & Worksheet B) ---------------------------

IF OBJECT_ID(N'dbo.count_day_worksheets', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.count_day_worksheets (
        id                    BIGINT IDENTITY(1,1) NOT NULL,
        audit_id              BIGINT               NOT NULL,
        school_id             BIGINT               NULL,
        form_code             NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        headcount             INT                  NOT NULL CONSTRAINT df_cdw_headcount DEFAULT 0,
        gen_ed_fte            DECIMAL(10,4)        NOT NULL CONSTRAINT df_cdw_gen_ed_fte DEFAULT 0.0000,
        sped_sec52_fte        DECIMAL(10,4)        NOT NULL CONSTRAINT df_cdw_sped_sec52_fte DEFAULT 0.0000,
        sped_sec53a_fte       DECIMAL(10,4)        NOT NULL CONSTRAINT df_cdw_sped_sec53a_fte DEFAULT 0.0000,
        shared_time_fte       DECIMAL(10,4)        NOT NULL CONSTRAINT df_cdw_shared_time_fte DEFAULT 0.0000,
        total_fte             DECIMAL(10,4)        NOT NULL CONSTRAINT df_cdw_total_fte DEFAULT 0.0000,
        breakdown_json        NVARCHAR(MAX)        NOT NULL CONSTRAINT df_cdw_breakdown_json DEFAULT N'{}',
        packet_sha256         NCHAR(64)            COLLATE Latin1_General_100_CI_AS NULL,
        status                NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_cdw_status DEFAULT N'draft',
        prepared_by_user_id   BIGINT               NULL,
        prepared_at           DATETIME2(3)         NOT NULL CONSTRAINT df_cdw_prepared_at DEFAULT SYSUTCDATETIME(),
        certified_by_user_id  BIGINT               NULL,
        certified_at          DATETIME2(3)         NULL,
        CONSTRAINT pk_count_day_worksheets PRIMARY KEY (id),
        CONSTRAINT fk_cdw_audit FOREIGN KEY (audit_id)
            REFERENCES dbo.count_day_audits (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cdw_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cdw_prepared_by FOREIGN KEY (prepared_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cdw_certified_by FOREIGN KEY (certified_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_cdw_form_code CHECK (form_code IN (
            N'ds4061', N'worksheet_a', N'worksheet_b'
        )),
        CONSTRAINT ck_cdw_status CHECK (status IN (
            N'draft', N'certified'
        )),
        CONSTRAINT ck_cdw_nonneg CHECK (
            headcount >= 0
            AND gen_ed_fte >= 0.0000
            AND sped_sec52_fte >= 0.0000
            AND sped_sec53a_fte >= 0.0000
            AND shared_time_fte >= 0.0000
            AND total_fte >= 0.0000
        ),
        CONSTRAINT ck_cdw_breakdown_json CHECK (ISJSON(breakdown_json) = 1),
        CONSTRAINT ck_cdw_packet_sha256 CHECK (packet_sha256 IS NULL OR LEN(packet_sha256) = 64)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_count_day_worksheets_audit_form'
      AND object_id = OBJECT_ID(N'dbo.count_day_worksheets')
)
BEGIN
    CREATE INDEX ix_count_day_worksheets_audit_form
        ON dbo.count_day_worksheets (audit_id, form_code, school_id);
END;
GO

-- ---- E. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

-- 1. Refreshed dbo.cepi_collection_runs trigger (adds schema_version; still strictly EXCLUDES xml_payload)
CREATE OR ALTER TRIGGER dbo.trg_cepi_collection_runs_record_changes
ON dbo.cepi_collection_runs
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'cepi_collection_runs',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_year_id',       CAST(d.school_year_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'collection_type',      CAST(d.collection_type AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.collection_type AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'schema_version',       CAST(d.schema_version AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.schema_version AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'status',               CAST(d.status AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'district_eem_code',    CAST(d.district_eem_code AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.district_eem_code AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'record_count',         CAST(d.record_count AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.record_count AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'error_count',          CAST(d.error_count AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.error_count AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'warning_count',        CAST(d.warning_count AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.warning_count AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'xml_sha256_hex',       CAST(d.xml_sha256_hex AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.xml_sha256_hex AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'xml_verified',         CAST(d.xml_verified AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.xml_verified AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'generated_by_user_id', CAST(d.generated_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.generated_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'certified_by_user_id', CAST(d.certified_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.certified_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'certified_at',         CAST(d.certified_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.certified_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'notes',                CAST(d.notes AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.notes AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- 2. Refreshed dbo.cepi_uic_resolution_queue trigger (adds uic_request_id & match_confidence)
CREATE OR ALTER TRIGGER dbo.trg_cepi_uic_resolution_queue_record_changes
ON dbo.cepi_uic_resolution_queue
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'cepi_uic_resolution_queue',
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
        (N'request_batch_key',   CAST(d.request_batch_key AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.request_batch_key AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'uic_request_id',      CAST(d.uic_request_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.uic_request_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'match_confidence',    CAST(d.match_confidence AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.match_confidence AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'status',              CAST(d.status AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'matched_uic',         CAST(d.matched_uic AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.matched_uic AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'notes',               CAST(d.notes AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.notes AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'resolved_at',         CAST(d.resolved_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.resolved_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'resolved_by_user_id', CAST(d.resolved_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.resolved_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- 3. dbo.cepi_uic_requests
CREATE OR ALTER TRIGGER dbo.trg_cepi_uic_requests_record_changes
ON dbo.cepi_uic_requests
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'cepi_uic_requests',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_year_id',      CAST(d.school_year_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'batch_key',           CAST(d.batch_key AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.batch_key AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'district_eem_code',   CAST(d.district_eem_code AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.district_eem_code AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'status',              CAST(d.status AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'request_count',       CAST(d.request_count AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.request_count AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'matched_count',       CAST(d.matched_count AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.matched_count AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'conflict_count',      CAST(d.conflict_count AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.conflict_count AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'error_count',         CAST(d.error_count AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.error_count AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'request_xml_sha256',  CAST(d.request_xml_sha256 AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.request_xml_sha256 AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'response_xml_sha256', CAST(d.response_xml_sha256 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.response_xml_sha256 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'exported_by_user_id', CAST(d.exported_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.exported_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'exported_at',         CAST(d.exported_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.exported_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'imported_by_user_id', CAST(d.imported_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.imported_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'imported_at',         CAST(d.imported_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.imported_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'notes',               CAST(d.notes AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.notes AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- 4. dbo.cepi_gad_cohorts
CREATE OR ALTER TRIGGER dbo.trg_cepi_gad_cohorts_record_changes
ON dbo.cepi_gad_cohorts
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'cepi_gad_cohorts',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_year_id',         CAST(d.school_year_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'student_id',             CAST(d.student_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'cohort_year',            CAST(d.cohort_year AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.cohort_year AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'first_ninth_grade_date', CAST(d.first_ninth_grade_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.first_ninth_grade_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'cepi_exit_status_code',  CAST(d.cepi_exit_status_code AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.cepi_exit_status_code AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'cohort_outcome',         CAST(d.cohort_outcome AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.cohort_outcome AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'transfer_evidence_ref',  CAST(d.transfer_evidence_ref AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.transfer_evidence_ref AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'verified',               CAST(d.verified AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.verified AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'verified_by_user_id',    CAST(d.verified_by_user_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.verified_by_user_id AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'verified_at',            CAST(d.verified_at AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.verified_at AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'notes',                  CAST(d.notes AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.notes AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- 5. dbo.count_day_worksheets (audits all totals, status, certification & packet SHA-256; excludes large breakdown_json)
CREATE OR ALTER TRIGGER dbo.trg_count_day_worksheets_record_changes
ON dbo.count_day_worksheets
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'count_day_worksheets',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'audit_id',             CAST(d.audit_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.audit_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'school_id',            CAST(d.school_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'form_code',            CAST(d.form_code AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.form_code AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'headcount',            CAST(d.headcount AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.headcount AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'gen_ed_fte',           CAST(d.gen_ed_fte AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.gen_ed_fte AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'sped_sec52_fte',       CAST(d.sped_sec52_fte AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.sped_sec52_fte AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'sped_sec53a_fte',      CAST(d.sped_sec53a_fte AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.sped_sec53a_fte AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'shared_time_fte',      CAST(d.shared_time_fte AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.shared_time_fte AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'total_fte',            CAST(d.total_fte AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.total_fte AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'packet_sha256',        CAST(d.packet_sha256 AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.packet_sha256 AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'status',               CAST(d.status AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'prepared_by_user_id',  CAST(d.prepared_by_user_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.prepared_by_user_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'certified_by_user_id', CAST(d.certified_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.certified_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'certified_at',         CAST(d.certified_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.certified_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- F. Explicit sis_query Denials on All New & Altered Base Tables ------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cepi_uic_requests TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cepi_gad_cohorts TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.count_day_worksheets TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cepi_collection_runs TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cepi_uic_resolution_queue TO sis_query;
GO

-- ---- G. Ownership-Chained Count-Only Reporting Views (zero student PII or XML) -------------------------

CREATE OR ALTER VIEW reporting_cepi.collection_summary_v
AS
SELECT
    r.id AS run_id,
    r.school_year_id,
    sy.name COLLATE DATABASE_DEFAULT AS school_year_name,
    r.collection_type COLLATE DATABASE_DEFAULT AS collection_type,
    r.schema_version COLLATE DATABASE_DEFAULT AS schema_version,
    r.status COLLATE DATABASE_DEFAULT AS status,
    r.district_eem_code COLLATE DATABASE_DEFAULT AS district_eem_code,
    r.record_count,
    r.error_count,
    r.warning_count,
    (
        SELECT COUNT(*)
        FROM dbo.cepi_validation_issues AS vi
        WHERE vi.run_id = r.id
          AND vi.resolved = 0
          AND vi.severity COLLATE DATABASE_DEFAULT = N'error'
    ) AS open_error_count,
    (
        SELECT COUNT(*)
        FROM dbo.cepi_validation_issues AS vi
        WHERE vi.run_id = r.id
          AND vi.resolved = 0
          AND vi.severity COLLATE DATABASE_DEFAULT = N'warning'
    ) AS open_warning_count,
    r.xml_verified,
    r.generated_at,
    r.certified_at
FROM dbo.cepi_collection_runs AS r
JOIN dbo.school_years AS sy ON sy.id = r.school_year_id
WHERE EXISTS (SELECT 1 FROM sis_internal.has_cepi_view_access());
GO

-- Count-only GAD cohort summary view: cohort year & outcome aggregates only — zero student PII.
CREATE OR ALTER VIEW reporting_cepi.gad_cohort_summary_v
AS
SELECT
    g.school_year_id,
    sy.name COLLATE DATABASE_DEFAULT AS school_year_name,
    g.cohort_year,
    g.cohort_outcome COLLATE DATABASE_DEFAULT AS cohort_outcome,
    COUNT(*) AS student_count,
    SUM(CASE WHEN g.verified = 1 THEN 1 ELSE 0 END) AS verified_count,
    SUM(CASE WHEN g.verified = 0 THEN 1 ELSE 0 END) AS unverified_count
FROM dbo.cepi_gad_cohorts AS g
JOIN dbo.school_years AS sy ON sy.id = g.school_year_id
WHERE EXISTS (SELECT 1 FROM sis_internal.has_cepi_view_access())
GROUP BY
    g.school_year_id,
    sy.name COLLATE DATABASE_DEFAULT,
    g.cohort_year,
    g.cohort_outcome COLLATE DATABASE_DEFAULT;
GO

GRANT SELECT ON reporting_cepi.collection_summary_v TO sis_query;
GRANT SELECT ON reporting_cepi.gad_cohort_summary_v TO sis_query;
GO
