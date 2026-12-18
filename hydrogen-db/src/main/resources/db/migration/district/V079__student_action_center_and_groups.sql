-- District database: Student Action Center & Saved Student Groups (V079).
--
-- Track 1A — Student Action Center Backend:
--   * Dual-seeds permission students.action_center (area = N'enrollment', sort_order = 2820,
--     sensitive = 1, default_role_keys = N'district_admin,school_admin,counselor,registrar')
--     into BOTH dbo.permissions and dbo.role_permissions using COLLATE DATABASE_DEFAULT.
--   * Creates dbo.student_groups and dbo.student_group_members for reusable saved student lists
--     with set-based dbo.record_changes audit triggers.
--   * Creates append-only dbo.student_action_center_runs audit ledger with immutability trigger
--     dbo.trg_student_action_center_runs_immutable (THROW 52079) and explicit sis_query DENY.
--
-- Strict SQL Server invariants:
--   * Exact numeric types only (INT, BIGINT; zero FLOAT / REAL).
--   * NVARCHAR, DATETIME2(3) UTC timestamps (SYSUTCDATETIME()), COLLATE DATABASE_DEFAULT,
--     ON DELETE NO ACTION on every foreign key (zero CASCADE / SET NULL).

-- ---- A. Permission Dual-Sync (sort_order = 2820; COLLATE DATABASE_DEFAULT) ------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'students.action_center', N'enrollment', N'Student Action Center',
     N'Run plain-English bulk student actions, manage saved student groups, queue audited family notices, and review execution history within assigned school reach.',
     1, N'district_admin,school_admin,counselor,registrar', 2820)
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
    (N'students.action_center', N'district_admin,school_admin,counselor,registrar')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order = 2820
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. Saved Student Groups & Membership (ON DELETE NO ACTION Everywhere) ------------------------------

IF OBJECT_ID(N'dbo.student_groups', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.student_groups (
        id                  BIGINT IDENTITY(1,1) NOT NULL,
        name                NVARCHAR(120) NOT NULL,
        description         NVARCHAR(400) NULL,
        created_by_user_id  BIGINT        NULL,
        created_at          DATETIME2(3)  NOT NULL CONSTRAINT df_student_groups_created_at DEFAULT SYSUTCDATETIME(),
        updated_at          DATETIME2(3)  NOT NULL CONSTRAINT df_student_groups_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_student_groups PRIMARY KEY (id),
        CONSTRAINT fk_student_groups_created_by FOREIGN KEY (created_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_student_groups_name_not_blank CHECK (LEN(LTRIM(RTRIM(name))) > 0)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_student_groups_name'
      AND object_id = OBJECT_ID(N'dbo.student_groups')
)
BEGIN
    CREATE UNIQUE INDEX ux_student_groups_name
        ON dbo.student_groups (name);
END;
GO

IF OBJECT_ID(N'dbo.student_group_members', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.student_group_members (
        id                BIGINT IDENTITY(1,1) NOT NULL,
        group_id          BIGINT       NOT NULL,
        student_id        BIGINT       NOT NULL,
        added_by_user_id  BIGINT       NULL,
        added_at          DATETIME2(3) NOT NULL CONSTRAINT df_student_group_members_added_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_student_group_members PRIMARY KEY (id),
        CONSTRAINT fk_student_group_members_group FOREIGN KEY (group_id)
            REFERENCES dbo.student_groups (id) ON DELETE NO ACTION,
        CONSTRAINT fk_student_group_members_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_student_group_members_added_by FOREIGN KEY (added_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_student_group_members_pair'
      AND object_id = OBJECT_ID(N'dbo.student_group_members')
)
BEGIN
    CREATE UNIQUE INDEX ux_student_group_members_pair
        ON dbo.student_group_members (group_id, student_id);
END;

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_student_group_members_student'
      AND object_id = OBJECT_ID(N'dbo.student_group_members')
)
BEGIN
    CREATE INDEX ix_student_group_members_student
        ON dbo.student_group_members (student_id);
END;
GO

-- ---- C. Append-Only Action Center Runs Audit Ledger -----------------------------------------------------

IF OBJECT_ID(N'dbo.student_action_center_runs', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.student_action_center_runs (
        id                  BIGINT IDENTITY(1,1) NOT NULL,
        actor_user_id       BIGINT         NOT NULL,
        actor_display_name  NVARCHAR(160)  NOT NULL,
        prompt_text         NVARCHAR(1000) NOT NULL,
        planner_mode        NVARCHAR(24)   NOT NULL,
        plan_json           NVARCHAR(MAX)  NOT NULL,
        status              NVARCHAR(24)   NOT NULL,
        target_count        INT            NOT NULL,
        succeeded_count     INT            NOT NULL,
        skipped_count       INT            NOT NULL,
        failed_count        INT            NOT NULL,
        outcomes_json       NVARCHAR(MAX)  NOT NULL,
        created_at          DATETIME2(3)   NOT NULL CONSTRAINT df_sac_runs_created_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_student_action_center_runs PRIMARY KEY (id),
        CONSTRAINT fk_sac_runs_actor FOREIGN KEY (actor_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_sac_runs_planner_mode CHECK (planner_mode IN (N'deterministic', N'ai_assisted')),
        CONSTRAINT ck_sac_runs_plan_json CHECK (ISJSON(plan_json) = 1),
        CONSTRAINT ck_sac_runs_status CHECK (status IN (N'completed', N'partial', N'failed')),
        CONSTRAINT ck_sac_runs_target_count CHECK (target_count >= 0),
        CONSTRAINT ck_sac_runs_succeeded_count CHECK (succeeded_count >= 0),
        CONSTRAINT ck_sac_runs_skipped_count CHECK (skipped_count >= 0),
        CONSTRAINT ck_sac_runs_failed_count CHECK (failed_count >= 0),
        CONSTRAINT ck_sac_runs_outcomes_json CHECK (ISJSON(outcomes_json) = 1)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_student_action_center_runs_created'
      AND object_id = OBJECT_ID(N'dbo.student_action_center_runs')
)
BEGIN
    CREATE INDEX ix_student_action_center_runs_created
        ON dbo.student_action_center_runs (created_at DESC);
END;
GO

-- ---- D. Append-Only Immutability Trigger on dbo.student_action_center_runs ------------------------------

CREATE OR ALTER TRIGGER dbo.trg_student_action_center_runs_immutable
ON dbo.student_action_center_runs
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    IF NOT EXISTS (SELECT 1 FROM deleted)
        RETURN;

    THROW 52079, N'student_action_center_runs is append-only.', 1;
END;
GO

-- ---- E. Set-Based dbo.record_changes Audit Triggers on Groups & Membership ------------------------------

CREATE OR ALTER TRIGGER dbo.trg_student_groups_record_changes
ON dbo.student_groups
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_groups',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'name',
            CAST(d.name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'description',
            CAST(d.description AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.description AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id',
            CAST(d.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_student_group_members_record_changes
ON dbo.student_group_members
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_group_members',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'group_id',
            CAST(d.group_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.group_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'student_id',
            CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'added_by_user_id',
            CAST(d.added_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.added_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- F. Explicit sis_query Denial on Action Center Runs Audit Ledger ------------------------------------

IF DATABASE_PRINCIPAL_ID(N'sis_query') IS NOT NULL
BEGIN
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_action_center_runs TO sis_query;
END;
GO
