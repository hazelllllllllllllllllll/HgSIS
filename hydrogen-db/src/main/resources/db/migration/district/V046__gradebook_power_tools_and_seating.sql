-- District database: Teacher Everyday Gradebook Power Tools & Visual Classroom Seating Chart (V046).
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs (section_late_policies keyed 1:1 by section_id); DATETIME2(3) UTC timestamps.
--   * Exact numeric types only (INT/BIGINT/TINYINT/DECIMAL; zero FLOAT/REAL).
--   * ON DELETE NO ACTION on every foreign key (zero ON DELETE CASCADE).
--   * Zero CREATE SECURITY POLICY; explicit DENY SELECT, INSERT, UPDATE, DELETE to sis_query on all 4 tables.
--   * Dual-seeded permissions (gradebook.power_tools = 2230, attendance.seating_charts = 2240) in both
--     dbo.permissions.default_role_keys and dbo.role_permissions using COLLATE DATABASE_DEFAULT.
--   * Set-based dbo.record_changes audit triggers on all 4 tables; dbo.assignment_attachments strictly
--     omits binary content_bytes from dbo.record_changes (auditing metadata and sha256_hex only).

-- ---- A. Permissions (sort_order 2230-2240, band 2230-2250; dual-synced) --------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'gradebook.power_tools',     N'Classes',    N'Gradebook power tools & attachments',
     N'Use bulk score column fill, cross-section assignment copy, late-work penalty rules, assignment file attachments, and FERPA-isolated missing-work outreach drafts.',
     0, N'teacher,school_admin,district_admin', 2230),
    (N'attendance.seating_charts', N'Attendance', N'Classroom seating charts & visual roll call',
     N'Configure classroom seating grids, arrange student seats, and record class attendance from a visual seating chart.',
     0, N'teacher,school_admin,district_admin', 2240)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1 FROM dbo.permissions AS p WHERE p.permission_key = v.permission_key
);

UPDATE p
SET p.default_role_keys = v.default_role_keys
FROM dbo.permissions AS p
JOIN (VALUES
    (N'gradebook.power_tools',     N'teacher,school_admin,district_admin'),
    (N'attendance.seating_charts', N'teacher,school_admin,district_admin')
) AS v (permission_key, default_role_keys) ON v.permission_key = p.permission_key
WHERE p.default_role_keys <> v.default_role_keys;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order BETWEEN 2230 AND 2250
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );
GO

-- ---- B. Base Tables (ON DELETE NO ACTION everywhere; exact numerics only) ------------------------------

-- 1. Classroom seating chart grid per section
CREATE TABLE dbo.section_seating_charts (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    section_id          BIGINT        NOT NULL,
    rows_count          TINYINT       NOT NULL CONSTRAINT df_seatchart_rows DEFAULT 5,
    cols_count          TINYINT       NOT NULL CONSTRAINT df_seatchart_cols DEFAULT 6,
    layout_label        NVARCHAR(100) NULL,
    updated_by_user_id  BIGINT        NULL,
    row_version         ROWVERSION    NOT NULL,
    created_at          DATETIME2(3)  NOT NULL CONSTRAINT df_seatchart_created DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3)  NOT NULL CONSTRAINT df_seatchart_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_section_seating_charts PRIMARY KEY (id),
    CONSTRAINT uq_section_seating_charts_section UNIQUE (section_id),
    CONSTRAINT fk_seatchart_section FOREIGN KEY (section_id) REFERENCES dbo.sections (id) ON DELETE NO ACTION,
    CONSTRAINT fk_seatchart_updated_by FOREIGN KEY (updated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_seatchart_rows CHECK (rows_count BETWEEN 1 AND 12),
    CONSTRAINT ck_seatchart_cols CHECK (cols_count BETWEEN 1 AND 12)
);

-- 2. Individual student seat coordinates inside a chart
CREATE TABLE dbo.section_seat_assignments (
    id          BIGINT IDENTITY(1,1) NOT NULL,
    chart_id    BIGINT       NOT NULL,
    student_id  BIGINT       NOT NULL,
    seat_row    TINYINT      NOT NULL,
    seat_col    TINYINT      NOT NULL,
    created_at  DATETIME2(3) NOT NULL CONSTRAINT df_ssa_created DEFAULT SYSUTCDATETIME(),
    updated_at  DATETIME2(3) NOT NULL CONSTRAINT df_ssa_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_section_seat_assignments PRIMARY KEY (id),
    CONSTRAINT uq_ssa_chart_student UNIQUE (chart_id, student_id),
    CONSTRAINT uq_ssa_chart_coord UNIQUE (chart_id, seat_row, seat_col),
    CONSTRAINT fk_ssa_chart FOREIGN KEY (chart_id) REFERENCES dbo.section_seating_charts (id) ON DELETE NO ACTION,
    CONSTRAINT fk_ssa_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT ck_ssa_row CHECK (seat_row BETWEEN 1 AND 12),
    CONSTRAINT ck_ssa_col CHECK (seat_col BETWEEN 1 AND 12)
);

CREATE INDEX ix_section_seat_assignments_chart
    ON dbo.section_seat_assignments (chart_id, seat_row, seat_col)
    INCLUDE (student_id);

-- 3. Per-section late-work penalty policy (exact DECIMAL math)
CREATE TABLE dbo.section_late_policies (
    section_id          BIGINT       NOT NULL,
    enabled             BIT          NOT NULL CONSTRAINT df_slp_enabled DEFAULT 0,
    penalty_pct_per_day DECIMAL(5,2) NOT NULL CONSTRAINT df_slp_per_day DEFAULT 10.00,
    max_penalty_pct     DECIMAL(5,2) NOT NULL CONSTRAINT df_slp_max DEFAULT 50.00,
    grace_days          TINYINT      NOT NULL CONSTRAINT df_slp_grace DEFAULT 0,
    missing_floor_pct   DECIMAL(5,2) NULL,
    updated_by_user_id  BIGINT       NULL,
    row_version         ROWVERSION   NOT NULL,
    created_at          DATETIME2(3) NOT NULL CONSTRAINT df_slp_created DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3) NOT NULL CONSTRAINT df_slp_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_section_late_policies PRIMARY KEY (section_id),
    CONSTRAINT fk_slp_section FOREIGN KEY (section_id) REFERENCES dbo.sections (id) ON DELETE NO ACTION,
    CONSTRAINT fk_slp_updated_by FOREIGN KEY (updated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_slp_per_day CHECK (penalty_pct_per_day >= 0.00 AND penalty_pct_per_day <= 100.00),
    CONSTRAINT ck_slp_max CHECK (max_penalty_pct >= 0.00 AND max_penalty_pct <= 100.00),
    CONSTRAINT ck_slp_grace CHECK (grace_days BETWEEN 0 AND 30),
    CONSTRAINT ck_slp_floor CHECK (
        missing_floor_pct IS NULL OR (missing_floor_pct >= 0.00 AND missing_floor_pct <= 100.00)
    )
);

-- 4. Assignment file attachments (<= 2 MiB inline VARBINARY(MAX) for tenant-isolated atomic persistence)
CREATE TABLE dbo.assignment_attachments (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    assignment_id        BIGINT         NOT NULL,
    file_name            NVARCHAR(200)  NOT NULL,
    file_kind            NVARCHAR(16)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    content_type         NVARCHAR(120)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    byte_size            BIGINT         NOT NULL,
    sha256_hex           CHAR(64)       COLLATE Latin1_General_100_CS_AS NOT NULL,
    storage_key          NVARCHAR(120)  COLLATE Latin1_General_100_CS_AS NOT NULL,
    content_bytes        VARBINARY(MAX) NOT NULL,
    visible_to_portal    BIT            NOT NULL CONSTRAINT df_aa_portal DEFAULT 1,
    uploaded_by_user_id  BIGINT         NOT NULL,
    created_at           DATETIME2(3)   NOT NULL CONSTRAINT df_aa_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_assignment_attachments PRIMARY KEY (id),
    CONSTRAINT uq_aa_storage_key UNIQUE (storage_key),
    CONSTRAINT fk_aa_assignment FOREIGN KEY (assignment_id) REFERENCES dbo.assignments (id) ON DELETE NO ACTION,
    CONSTRAINT fk_aa_uploaded_by FOREIGN KEY (uploaded_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_aa_size CHECK (byte_size BETWEEN 1 AND 2097152 AND DATALENGTH(content_bytes) = byte_size),
    CONSTRAINT ck_aa_sha CHECK (LEN(sha256_hex) = 64),
    CONSTRAINT ck_aa_file_kind CHECK (file_kind IN (N'pdf', N'png', N'jpeg', N'txt', N'docx')),
    CONSTRAINT ck_aa_content_type_not_blank CHECK (LEN(LTRIM(RTRIM(content_type))) > 0)
);

CREATE INDEX ix_assignment_attachments_assignment
    ON dbo.assignment_attachments (assignment_id, created_at DESC)
    INCLUDE (file_name, file_kind, content_type, byte_size, visible_to_portal);
GO

-- ---- C. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_section_seating_charts_record_changes
ON dbo.section_seating_charts
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'section_seating_charts',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'section_id',
            CAST(d.section_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.section_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'rows_count',
            CAST(d.rows_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.rows_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'cols_count',
            CAST(d.cols_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.cols_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'layout_label',
            CAST(d.layout_label AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.layout_label AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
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

CREATE OR ALTER TRIGGER dbo.trg_section_seat_assignments_record_changes
ON dbo.section_seat_assignments
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'section_seat_assignments',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'chart_id',
            CAST(d.chart_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.chart_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'student_id',
            CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'seat_row',
            CAST(d.seat_row AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.seat_row AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'seat_col',
            CAST(d.seat_col AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.seat_col AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_section_late_policies_record_changes
ON dbo.section_late_policies
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'section_late_policies',
        CAST(COALESCE(i.section_id, d.section_id) AS BIGINT),
        CASE WHEN d.section_id IS NULL THEN 'INSERT' WHEN i.section_id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.section_id = i.section_id
    CROSS APPLY (VALUES
        (N'enabled',
            CAST(d.enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'penalty_pct_per_day',
            CAST(d.penalty_pct_per_day AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.penalty_pct_per_day AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'max_penalty_pct',
            CAST(d.max_penalty_pct AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.max_penalty_pct AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'grace_days',
            CAST(d.grace_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.grace_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'missing_floor_pct',
            CAST(d.missing_floor_pct AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.missing_floor_pct AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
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

-- Strictly excludes binary content_bytes; logs metadata and sha256_hex only.
CREATE OR ALTER TRIGGER dbo.trg_assignment_attachments_record_changes
ON dbo.assignment_attachments
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'assignment_attachments',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'assignment_id',
            CAST(d.assignment_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.assignment_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'file_name',
            CAST(d.file_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.file_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'file_kind',
            CAST(d.file_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.file_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'content_type',
            CAST(d.content_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.content_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'byte_size',
            CAST(d.byte_size AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.byte_size AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sha256_hex',
            CAST(d.sha256_hex AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.sha256_hex AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'visible_to_portal',
            CAST(d.visible_to_portal AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.visible_to_portal AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'uploaded_by_user_id',
            CAST(d.uploaded_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.uploaded_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- D. Explicit sis_query Denials ---------------------------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.section_seating_charts TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.section_seat_assignments TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.section_late_policies TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.assignment_attachments TO sis_query;
GO
