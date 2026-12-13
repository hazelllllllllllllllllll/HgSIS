-- District database: the core tables for the M0a walking skeleton, and the audit trigger on students.
-- No table here has a row-level security policy. Scoping is done by the views in V003.

-- The district this database belongs to. One row.
CREATE TABLE dbo.districts (
    id          BIGINT IDENTITY(1,1) NOT NULL,
    slug        NVARCHAR(63)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    name        NVARCHAR(200) NOT NULL,
    created_at  DATETIME2(3)  NOT NULL CONSTRAINT df_districts_created_at DEFAULT SYSUTCDATETIME(),
    updated_at  DATETIME2(3)  NOT NULL CONSTRAINT df_districts_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_districts PRIMARY KEY (id),
    CONSTRAINT uq_districts_slug UNIQUE (slug)
);

CREATE TABLE dbo.schools (
    id           BIGINT IDENTITY(1,1) NOT NULL,
    district_id  BIGINT        NOT NULL,
    name         NVARCHAR(200) NOT NULL,
    created_at   DATETIME2(3)  NOT NULL CONSTRAINT df_schools_created_at DEFAULT SYSUTCDATETIME(),
    updated_at   DATETIME2(3)  NOT NULL CONSTRAINT df_schools_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_schools PRIMARY KEY (id),
    CONSTRAINT fk_schools_district FOREIGN KEY (district_id)
        REFERENCES dbo.districts (id) ON DELETE NO ACTION
);

CREATE INDEX ix_schools_district_id ON dbo.schools (district_id);

CREATE TABLE dbo.users (
    id            BIGINT IDENTITY(1,1) NOT NULL,
    email         NVARCHAR(320) COLLATE Latin1_General_100_CI_AS NOT NULL,
    display_name  NVARCHAR(200) NOT NULL,
    status        NVARCHAR(20)  NOT NULL CONSTRAINT df_users_status DEFAULT 'active',
    created_at    DATETIME2(3)  NOT NULL CONSTRAINT df_users_created_at DEFAULT SYSUTCDATETIME(),
    updated_at    DATETIME2(3)  NOT NULL CONSTRAINT df_users_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_users PRIMARY KEY (id),
    CONSTRAINT uq_users_email UNIQUE (email)
);

-- Which schools a user may see students in. The reporting views filter on this table.
CREATE TABLE dbo.user_school_scopes (
    user_id     BIGINT       NOT NULL,
    school_id   BIGINT       NOT NULL,
    created_at  DATETIME2(3) NOT NULL CONSTRAINT df_user_school_scopes_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_user_school_scopes PRIMARY KEY (user_id, school_id),
    CONSTRAINT fk_user_school_scopes_user FOREIGN KEY (user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_user_school_scopes_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION
);

CREATE INDEX ix_user_school_scopes_school_id ON dbo.user_school_scopes (school_id);

-- Name columns ignore case and accents when searched or sorted, and handle supplementary characters,
-- so "jose" finds "José". sis_id is the district's own student number; uic is the state's and is
-- unknown for some students.
CREATE TABLE dbo.students (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    school_id             BIGINT        NOT NULL,
    sis_id                NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    uic                   NVARCHAR(10)  COLLATE Latin1_General_100_CI_AS NULL,
    first_name            NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    last_name             NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    preferred_first_name  NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NULL,
    grade_level           NVARCHAR(10)  NULL,
    status                NVARCHAR(20)  NOT NULL CONSTRAINT df_students_status DEFAULT 'active',
    created_at            DATETIME2(3)  NOT NULL CONSTRAINT df_students_created_at DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)  NOT NULL CONSTRAINT df_students_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_students PRIMARY KEY (id),
    CONSTRAINT uq_students_sis_id UNIQUE (sis_id),
    CONSTRAINT fk_students_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION
);

-- Many students may have no UIC, but no two may share one.
CREATE UNIQUE INDEX ux_students_uic ON dbo.students (uic) WHERE uic IS NOT NULL;

CREATE INDEX ix_students_school_id ON dbo.students (school_id);
CREATE INDEX ix_students_last_name_first_name ON dbo.students (last_name, first_name);

-- A student with enrollments cannot be deleted: the delete fails rather than cascading.
CREATE TABLE dbo.enrollments (
    id          BIGINT IDENTITY(1,1) NOT NULL,
    student_id  BIGINT       NOT NULL,
    school_id   BIGINT       NOT NULL,
    start_date  DATE         NOT NULL,
    end_date    DATE         NULL,
    status      NVARCHAR(20) NOT NULL CONSTRAINT df_enrollments_status DEFAULT 'active',
    created_at  DATETIME2(3) NOT NULL CONSTRAINT df_enrollments_created_at DEFAULT SYSUTCDATETIME(),
    updated_at  DATETIME2(3) NOT NULL CONSTRAINT df_enrollments_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_enrollments PRIMARY KEY (id),
    CONSTRAINT fk_enrollments_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_enrollments_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT ck_enrollments_dates CHECK (end_date IS NULL OR end_date >= start_date)
);

CREATE INDEX ix_enrollments_student_id ON dbo.enrollments (student_id);
CREATE INDEX ix_enrollments_school_id ON dbo.enrollments (school_id);

-- One row per changed column of an audited record. record_id and actor_user_id are deliberately not
-- foreign keys: the history of a deleted student must survive, and an edit must never fail because
-- the session named an actor that does not exist.
CREATE TABLE dbo.record_changes (
    id             BIGINT IDENTITY(1,1) NOT NULL,
    table_name     NVARCHAR(128)  NOT NULL,
    record_id      BIGINT         NOT NULL,
    operation      VARCHAR(6)     NOT NULL,
    column_name    NVARCHAR(128)  NOT NULL,
    old_value      NVARCHAR(4000) NULL,
    new_value      NVARCHAR(4000) NULL,
    actor_user_id  BIGINT         NULL,
    changed_at     DATETIME2(3)   NOT NULL CONSTRAINT df_record_changes_changed_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_record_changes PRIMARY KEY (id),
    CONSTRAINT ck_record_changes_operation CHECK (operation IN ('INSERT', 'UPDATE', 'DELETE'))
);

CREATE INDEX ix_record_changes_record ON dbo.record_changes (table_name, record_id, id);
CREATE INDEX ix_record_changes_actor ON dbo.record_changes (actor_user_id, changed_at);

-- One row per request for student data. user_id is null when nobody was signed in, and is not a
-- foreign key so the log outlives the user.
CREATE TABLE dbo.access_log_entries (
    id             BIGINT IDENTITY(1,1) NOT NULL,
    user_id        BIGINT         NULL,
    district_slug  NVARCHAR(63)   NOT NULL,
    action         NVARCHAR(100)  NOT NULL,
    path           NVARCHAR(2000) NOT NULL,
    http_status    INT            NULL,
    created_at     DATETIME2(3)   NOT NULL CONSTRAINT df_access_log_entries_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_access_log_entries PRIMARY KEY (id)
);

CREATE INDEX ix_access_log_entries_created_at ON dbo.access_log_entries (created_at);
CREATE INDEX ix_access_log_entries_user ON dbo.access_log_entries (user_id, created_at);
GO

-- Records every change to a student's audited columns, however the change was made: the application,
-- a bulk import, or SQL typed by hand. The actor is whoever the session named in
-- SESSION_CONTEXT(N'sis_actor_user_id'), and is null when it named nobody or something unreadable.
--
-- Set-based: one statement may touch many rows, and each gets its own rows here. An insert writes one
-- row per column that has a value (old_value null), a delete one row per column that had a value
-- (new_value null), and an update one row per column whose value changed.
--
-- Values are compared byte for byte, not under the column's collation. The name columns ignore case
-- and accents, so comparing them their own way would miss "smith" becoming "Smith".
CREATE TRIGGER dbo.trg_students_record_changes
ON dbo.students
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'students',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'first_name',
            CAST(d.first_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.first_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'last_name',
            CAST(d.last_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.last_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'preferred_first_name',
            CAST(d.preferred_first_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.preferred_first_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sis_id',
            CAST(d.sis_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.sis_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'uic',
            CAST(d.uic AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.uic AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'school_id',
            CAST(d.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'grade_level',
            CAST(d.grade_level AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.grade_level AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status',
            CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       -- "a" and "a " compare equal even byte for byte, because SQL Server pads the shorter one.
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO
