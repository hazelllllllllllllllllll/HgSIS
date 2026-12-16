-- District database: Student Portrait Photos & Unified Search (V051).
--
-- Track U1:
--   * Dual-seeds permission students.photos_manage (sort_order = 2300,
--     default district_admin,registrar,school_admin,attendance_clerk) into BOTH
--     dbo.permissions.default_role_keys and dbo.role_permissions using COLLATE DATABASE_DEFAULT.
--   * Creates dbo.student_photos with inline VARBINARY(MAX) (1..524288 bytes), strict MIME allowlist,
--     filtered unique index ux_student_photos_current (WHERE is_current = 1), and ON DELETE NO ACTION
--     on every foreign key (zero cascades).
--   * Adds set-based dbo.trg_student_photos_record_changes audit trigger (Latin1_General_100_BIN2 +
--     DATALENGTH + SESSION_CONTEXT(N'sis_actor_user_id')) strictly excluding binary photo_bytes.
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on dbo.student_photos to sis_query.
--
-- Strict SQL Server & Hydrogen invariants:
--   * Exact numeric types only (BIGINT, INT, BIT; zero FLOAT/REAL).
--   * DATETIME2(3) UTC timestamps; ON DELETE NO ACTION on every foreign key; zero database RLS policies.

-- ---- A. Permissions (sort_order = 2300, band 2300-2310; dual-synced) -----------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'students.photos_manage', N'students', N'Manage student photos',
     N'Upload, replace, or remove student portrait photos',
     0, N'district_admin,registrar,school_admin,attendance_clerk', 2300)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1 FROM dbo.permissions AS p WHERE p.permission_key = v.permission_key
);

UPDATE p
SET p.default_role_keys = v.default_role_keys
FROM dbo.permissions AS p
JOIN (VALUES
    (N'students.photos_manage', N'district_admin,registrar,school_admin,attendance_clerk')
) AS v (permission_key, default_role_keys) ON v.permission_key = p.permission_key
WHERE p.default_role_keys <> v.default_role_keys;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order BETWEEN 2300 AND 2310
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );
GO

-- ---- B. Base Table (ON DELETE NO ACTION everywhere; exact numerics only) -------------------------------

CREATE TABLE dbo.student_photos (
    id                  BIGINT IDENTITY(1,1) NOT NULL CONSTRAINT pk_student_photos PRIMARY KEY,
    student_id          BIGINT               NOT NULL,
    content_type        NVARCHAR(40)         NOT NULL,
    photo_bytes         VARBINARY(MAX)       NOT NULL,
    byte_size           INT                  NOT NULL,
    sha256_hex          NCHAR(64)            NOT NULL,
    source_kind         NVARCHAR(24)         NOT NULL CONSTRAINT df_student_photos_src DEFAULT N'upload',
    is_current          BIT                  NOT NULL CONSTRAINT df_student_photos_cur DEFAULT 1,
    uploaded_by_user_id BIGINT               NULL,
    uploaded_at         DATETIME2(3)         NOT NULL CONSTRAINT df_student_photos_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT fk_student_photos_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_student_photos_user FOREIGN KEY (uploaded_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_student_photos_content_type CHECK (content_type IN (N'image/jpeg', N'image/png', N'image/webp')),
    CONSTRAINT ck_student_photos_bytes CHECK (DATALENGTH(photo_bytes) BETWEEN 1 AND 524288),
    CONSTRAINT ck_student_photos_size CHECK (byte_size BETWEEN 1 AND 524288 AND DATALENGTH(photo_bytes) = byte_size),
    CONSTRAINT ck_student_photos_sha CHECK (LEN(sha256_hex) = 64),
    CONSTRAINT ck_student_photos_src CHECK (source_kind IN (N'upload', N'pspa_import', N'demo_avatar'))
);

CREATE UNIQUE INDEX ux_student_photos_current
    ON dbo.student_photos (student_id)
    WHERE is_current = 1;

CREATE INDEX ix_student_photos_student
    ON dbo.student_photos (student_id, is_current, uploaded_at DESC);
GO

-- ---- C. Set-Based dbo.record_changes Audit Trigger (strictly excludes photo_bytes) ---------------------

CREATE OR ALTER TRIGGER dbo.trg_student_photos_record_changes
ON dbo.student_photos
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_photos',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'id',
            CAST(d.id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'student_id',
            CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'content_type',
            CAST(d.content_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.content_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'byte_size',
            CAST(d.byte_size AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.byte_size AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sha256_hex',
            CAST(d.sha256_hex AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.sha256_hex AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'source_kind',
            CAST(d.source_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.source_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'is_current',
            CAST(d.is_current AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.is_current AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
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

-- ---- D. Explicit sis_query Denial ----------------------------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_photos TO sis_query;
GO
