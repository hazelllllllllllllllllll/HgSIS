-- District database: M4c data workspace logs and saved queries, separable AI district settings / usage ledger /
-- conversations, unified custom block reports and count-only schedules, and zero-DDL custom fields backed by
-- custom_fields_json + static OPENJSON/JSON_VALUE reporting view.
--
-- No foreign key here cascades (ON DELETE NO ACTION everywhere). Every JSON column carries an ISJSON check.

-- ---- Data Workspace ----------------------------------------------------------------------------------------

-- Audit & rate-limit log of every SQL query executed via the Data Workspace, AI tools, reports, or to-do rules.
CREATE TABLE dbo.query_log_entries (
    id           BIGINT IDENTITY(1,1) NOT NULL,
    user_id      BIGINT        NULL,
    sql_hash     NVARCHAR(64)  COLLATE Latin1_General_100_CS_AS NOT NULL,
    sql_text     NVARCHAR(MAX) NOT NULL,
    status       NVARCHAR(20)  NOT NULL,
    row_count    INT           NULL,
    duration_ms  INT           NULL,
    error_code   NVARCHAR(64)  NULL,
    source       NVARCHAR(30)  NOT NULL,
    created_at   DATETIME2(3)  NOT NULL CONSTRAINT df_query_log_entries_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_query_log_entries PRIMARY KEY (id),
    CONSTRAINT fk_query_log_entries_user FOREIGN KEY (user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_query_log_entries_status CHECK (status IN (N'succeeded', N'rejected', N'timed_out', N'failed')),
    CONSTRAINT ck_query_log_entries_row_count CHECK (row_count IS NULL OR row_count >= 0),
    CONSTRAINT ck_query_log_entries_duration_ms CHECK (duration_ms IS NULL OR duration_ms >= 0),
    CONSTRAINT ck_query_log_entries_source CHECK (source IN (N'workspace', N'ai', N'report', N'todo_plugin'))
);

CREATE INDEX ix_query_log_entries_user_created ON dbo.query_log_entries (user_id, created_at);
CREATE INDEX ix_query_log_entries_created ON dbo.query_log_entries (created_at);

-- Saved SQL queries in the Data Workspace (private, school-scoped, or shared district-wide).
CREATE TABLE dbo.saved_queries (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    user_id               BIGINT         NOT NULL,
    school_id             BIGINT         NULL,
    title                 NVARCHAR(200)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    description           NVARCHAR(1000) NULL,
    sql_text              NVARCHAR(MAX)  NOT NULL,
    shared_with_district  BIT            NOT NULL CONSTRAINT df_saved_queries_shared DEFAULT 0,
    created_at            DATETIME2(3)   NOT NULL CONSTRAINT df_saved_queries_created_at DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)   NOT NULL CONSTRAINT df_saved_queries_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_saved_queries PRIMARY KEY (id),
    CONSTRAINT fk_saved_queries_user FOREIGN KEY (user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_saved_queries_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION
);

CREATE INDEX ix_saved_queries_user ON dbo.saved_queries (user_id, updated_at);
CREATE INDEX ix_saved_queries_shared
    ON dbo.saved_queries (shared_with_district, school_id) WHERE shared_with_district = 1;
GO

-- ---- Separable AI layer ------------------------------------------------------------------------------------

-- Singleton district AI configuration row (id = 1). Disabled by default until Bedrock ZDR mode=none is verified.
CREATE TABLE dbo.ai_district_settings (
    id                    TINYINT      NOT NULL CONSTRAINT df_ai_district_settings_id DEFAULT 1,
    enabled               BIT          NOT NULL CONSTRAINT df_ai_district_settings_enabled DEFAULT 0,
    provider_id           NVARCHAR(64) COLLATE Latin1_General_100_CI_AS NULL,
    aws_region            NVARCHAR(32) COLLATE Latin1_General_100_CI_AS NULL,
    zdr_verified_at       DATETIME2(3) NULL,
    zdr_status            NVARCHAR(30) NOT NULL CONSTRAINT df_ai_district_settings_zdr_status DEFAULT N'unverified',
    daily_token_cap       BIGINT       NULL,
    monthly_budget_cents  INT          NULL,
    per_user_hourly_cap   INT          NULL,
    haiku_why_enabled     BIT          NOT NULL CONSTRAINT df_ai_district_settings_haiku_why DEFAULT 0,
    updated_by_user_id    BIGINT       NULL,
    updated_at            DATETIME2(3) NOT NULL CONSTRAINT df_ai_district_settings_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_ai_district_settings PRIMARY KEY (id),
    CONSTRAINT ck_ai_district_settings_singleton CHECK (id = 1),
    CONSTRAINT fk_ai_district_settings_updated_by FOREIGN KEY (updated_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_ai_district_settings_zdr_status
        CHECK (zdr_status IN (N'unverified', N'verified_none', N'blocked', N'error')),
    CONSTRAINT ck_ai_district_settings_zdr_gate
        CHECK (enabled = 0 OR zdr_status = N'verified_none'),
    CONSTRAINT ck_ai_district_settings_caps CHECK (
        (daily_token_cap IS NULL OR daily_token_cap >= 0)
        AND (monthly_budget_cents IS NULL OR monthly_budget_cents >= 0)
        AND (per_user_hourly_cap IS NULL OR per_user_hourly_cap >= 0))
);

IF NOT EXISTS (SELECT 1 FROM dbo.ai_district_settings WHERE id = 1)
    INSERT INTO dbo.ai_district_settings (id) VALUES (1);

-- Per-call AI token and estimated cost ledger (exact integer micros, never FLOAT).
CREATE TABLE dbo.ai_usage_ledger (
    id                     BIGINT IDENTITY(1,1) NOT NULL,
    user_id                BIGINT        NOT NULL,
    feature                NVARCHAR(30)  NOT NULL,
    model_id               NVARCHAR(128) COLLATE Latin1_General_100_CI_AS NOT NULL,
    input_tokens           INT           NOT NULL CONSTRAINT df_ai_usage_ledger_input DEFAULT 0,
    output_tokens          INT           NOT NULL CONSTRAINT df_ai_usage_ledger_output DEFAULT 0,
    estimated_cost_micros  BIGINT        NOT NULL CONSTRAINT df_ai_usage_ledger_cost DEFAULT 0,
    status                 NVARCHAR(20)  NOT NULL CONSTRAINT df_ai_usage_ledger_status DEFAULT N'succeeded',
    created_at             DATETIME2(3)  NOT NULL CONSTRAINT df_ai_usage_ledger_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_ai_usage_ledger PRIMARY KEY (id),
    CONSTRAINT fk_ai_usage_ledger_user FOREIGN KEY (user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_ai_usage_ledger_feature CHECK (feature IN (N'chat', N'why', N'report_builder')),
    CONSTRAINT ck_ai_usage_ledger_tokens CHECK (input_tokens >= 0 AND output_tokens >= 0 AND estimated_cost_micros >= 0),
    CONSTRAINT ck_ai_usage_ledger_status CHECK (status IN (N'succeeded', N'blocked_zdr', N'capped', N'failed'))
);

CREATE INDEX ix_ai_usage_ledger_user_created ON dbo.ai_usage_ledger (user_id, created_at);
CREATE INDEX ix_ai_usage_ledger_created
    ON dbo.ai_usage_ledger (created_at) INCLUDE (feature, input_tokens, output_tokens, estimated_cost_micros);

-- Scoped Ask AI chat threads per staff user.
CREATE TABLE dbo.ai_conversations (
    id            BIGINT IDENTITY(1,1) NOT NULL,
    user_id       BIGINT        NOT NULL,
    title         NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    context_json  NVARCHAR(MAX) NULL,
    created_at    DATETIME2(3)  NOT NULL CONSTRAINT df_ai_conversations_created_at DEFAULT SYSUTCDATETIME(),
    updated_at    DATETIME2(3)  NOT NULL CONSTRAINT df_ai_conversations_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_ai_conversations PRIMARY KEY (id),
    CONSTRAINT fk_ai_conversations_user FOREIGN KEY (user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_ai_conversations_context_json CHECK (context_json IS NULL OR ISJSON(context_json) = 1)
);

CREATE INDEX ix_ai_conversations_user ON dbo.ai_conversations (user_id, updated_at);

-- Individual messages in an AI conversation, carrying clickable SQL provenance metadata.
CREATE TABLE dbo.ai_messages (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    conversation_id      BIGINT        NOT NULL,
    role                 NVARCHAR(20)  NOT NULL,
    content              NVARCHAR(MAX) NOT NULL,
    sql_provenance_json  NVARCHAR(MAX) NULL,
    created_at           DATETIME2(3)  NOT NULL CONSTRAINT df_ai_messages_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_ai_messages PRIMARY KEY (id),
    CONSTRAINT fk_ai_messages_conversation FOREIGN KEY (conversation_id)
        REFERENCES dbo.ai_conversations (id) ON DELETE NO ACTION,
    CONSTRAINT ck_ai_messages_role CHECK (role IN (N'user', N'assistant', N'tool')),
    CONSTRAINT ck_ai_messages_provenance_json
        CHECK (sql_provenance_json IS NULL OR ISJSON(sql_provenance_json) = 1)
);

CREATE INDEX ix_ai_messages_conversation ON dbo.ai_messages (conversation_id, id);
GO

-- ---- Custom block reports and count-only schedules ---------------------------------------------------------

CREATE TABLE dbo.custom_reports (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    title                 NVARCHAR(200)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    description           NVARCHAR(1000) NULL,
    blocks_json           NVARCHAR(MAX)  NOT NULL,
    owner_user_id         BIGINT         NOT NULL,
    shared_with_district  BIT            NOT NULL CONSTRAINT df_custom_reports_shared DEFAULT 0,
    active                BIT            NOT NULL CONSTRAINT df_custom_reports_active DEFAULT 1,
    created_at            DATETIME2(3)   NOT NULL CONSTRAINT df_custom_reports_created_at DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)   NOT NULL CONSTRAINT df_custom_reports_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_custom_reports PRIMARY KEY (id),
    CONSTRAINT fk_custom_reports_owner FOREIGN KEY (owner_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_custom_reports_blocks_json CHECK (ISJSON(blocks_json) = 1)
);

CREATE INDEX ix_custom_reports_owner ON dbo.custom_reports (owner_user_id, active);

-- Scheduled report emails are structurally forced to count-only (count_only_verified = 1) so no student PII
-- rows can ever be emailed.
CREATE TABLE dbo.report_schedules (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    custom_report_id      BIGINT        NOT NULL,
    cron_expr             NVARCHAR(100) NOT NULL,
    recipient_roles_json  NVARCHAR(MAX) NOT NULL CONSTRAINT df_report_schedules_roles DEFAULT N'[]',
    count_only_verified   BIT           NOT NULL CONSTRAINT df_report_schedules_count_only DEFAULT 1,
    last_run_at           DATETIME2(3)  NULL,
    next_run_at           DATETIME2(3)  NULL,
    active                BIT           NOT NULL CONSTRAINT df_report_schedules_active DEFAULT 1,
    created_by_user_id    BIGINT        NULL,
    created_at            DATETIME2(3)  NOT NULL CONSTRAINT df_report_schedules_created_at DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)  NOT NULL CONSTRAINT df_report_schedules_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_report_schedules PRIMARY KEY (id),
    CONSTRAINT fk_report_schedules_report FOREIGN KEY (custom_report_id)
        REFERENCES dbo.custom_reports (id) ON DELETE NO ACTION,
    CONSTRAINT fk_report_schedules_created_by FOREIGN KEY (created_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_report_schedules_roles_json CHECK (ISJSON(recipient_roles_json) = 1),
    CONSTRAINT ck_report_schedules_count_only CHECK (count_only_verified = 1)
);

CREATE INDEX ix_report_schedules_next_run
    ON dbo.report_schedules (active, next_run_at) WHERE active = 1;
GO

-- ---- Zero-DDL custom fields --------------------------------------------------------------------------------

CREATE TABLE dbo.custom_field_definitions (
    id            BIGINT IDENTITY(1,1) NOT NULL,
    entity_type   NVARCHAR(20)  NOT NULL,
    field_key     NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    label         NVARCHAR(120) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    field_type    NVARCHAR(20)  NOT NULL,
    options_json  NVARCHAR(MAX) NULL,
    required      BIT           NOT NULL CONSTRAINT df_custom_field_definitions_required DEFAULT 0,
    searchable    BIT           NOT NULL CONSTRAINT df_custom_field_definitions_searchable DEFAULT 0,
    sort_order    INT           NOT NULL CONSTRAINT df_custom_field_definitions_sort_order DEFAULT 0,
    active        BIT           NOT NULL CONSTRAINT df_custom_field_definitions_active DEFAULT 1,
    created_at    DATETIME2(3)  NOT NULL CONSTRAINT df_custom_field_definitions_created_at DEFAULT SYSUTCDATETIME(),
    updated_at    DATETIME2(3)  NOT NULL CONSTRAINT df_custom_field_definitions_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_custom_field_definitions PRIMARY KEY (id),
    CONSTRAINT uq_custom_field_definitions_key UNIQUE (entity_type, field_key),
    CONSTRAINT ck_custom_field_definitions_entity_type
        CHECK (entity_type IN (N'student', N'enrollment', N'school', N'section')),
    CONSTRAINT ck_custom_field_definitions_field_key
        CHECK (field_key COLLATE Latin1_General_100_BIN2 NOT LIKE N'%[^a-z0-9_]%' AND LEN(field_key) > 0),
    CONSTRAINT ck_custom_field_definitions_field_type
        CHECK (field_type IN (N'text', N'number', N'date', N'boolean', N'select')),
    CONSTRAINT ck_custom_field_definitions_options_json
        CHECK (options_json IS NULL OR ISJSON(options_json) = 1)
);

CREATE INDEX ix_custom_field_definitions_entity
    ON dbo.custom_field_definitions (entity_type, active, sort_order);

-- Expand-only JSON columns on core entities so districts can add custom fields with zero runtime DDL.
ALTER TABLE dbo.students ADD custom_fields_json NVARCHAR(MAX) NULL;
ALTER TABLE dbo.enrollments ADD custom_fields_json NVARCHAR(MAX) NULL;
ALTER TABLE dbo.sections ADD custom_fields_json NVARCHAR(MAX) NULL;
GO

ALTER TABLE dbo.students ADD
    CONSTRAINT ck_students_custom_fields_json CHECK (custom_fields_json IS NULL OR ISJSON(custom_fields_json) = 1);
ALTER TABLE dbo.enrollments ADD
    CONSTRAINT ck_enrollments_custom_fields_json CHECK (custom_fields_json IS NULL OR ISJSON(custom_fields_json) = 1);
ALTER TABLE dbo.sections ADD
    CONSTRAINT ck_sections_custom_fields_json CHECK (custom_fields_json IS NULL OR ISJSON(custom_fields_json) = 1);
GO

-- Upgrade reporting.students_v to use TRY_CAST (missing/blank/non-numeric sis_user_id returns 0 rows cleanly)
-- and honor both legacy user_school_scopes (M0a) and V008's enrollment-based RBAC reach (M1+).
CREATE OR ALTER VIEW reporting.students_v
AS
SELECT
    s.id,
    s.sis_id,
    s.uic,
    s.first_name,
    s.last_name,
    s.preferred_first_name,
    s.school_id,
    sc.name AS school_name,
    s.grade_level,
    s.status
FROM dbo.students AS s
JOIN dbo.schools AS sc ON sc.id = s.school_id
WHERE EXISTS (
    SELECT 1
    FROM dbo.user_school_scopes AS uss
    JOIN dbo.users AS u ON u.id = uss.user_id AND u.status = N'active'
    WHERE uss.school_id = s.school_id
      AND uss.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
)
OR EXISTS (
    SELECT 1
    FROM sis_internal.student_reached_by_enrollment(s.id, NULL, NULL)
);
GO

-- Static JSON_VALUE/OPENJSON reporting view over active student custom fields, strictly scoped through
-- reporting.students_v and allowlisted by dbo.custom_field_definitions so zero runtime DDL is ever needed.
CREATE VIEW reporting.student_custom_fields_v
AS
SELECT
    sv.id AS student_id,
    sv.sis_id,
    sv.school_id,
    sv.school_name,
    cfd.field_key,
    cfd.label AS field_label,
    cfd.field_type,
    JSON_VALUE(st.custom_fields_json, CONCAT(N'$."', cfd.field_key, N'"') COLLATE DATABASE_DEFAULT) COLLATE Latin1_General_100_CI_AS AS field_value
FROM reporting.students_v AS sv
JOIN dbo.students AS st ON st.id = sv.id
CROSS APPLY OPENJSON(st.custom_fields_json) AS j
JOIN dbo.custom_field_definitions AS cfd
  ON cfd.entity_type = N'student'
 AND cfd.active = 1
 AND cfd.field_key COLLATE Latin1_General_100_BIN2 = j.[key] COLLATE Latin1_General_100_BIN2
WHERE st.custom_fields_json IS NOT NULL
  AND LEFT(LTRIM(REPLACE(REPLACE(REPLACE(st.custom_fields_json, CHAR(9), N' '), CHAR(10), N' '), CHAR(13), N' ')), 1) = N'{';
GO

GRANT SELECT ON reporting.student_custom_fields_v TO sis_query;
GO
