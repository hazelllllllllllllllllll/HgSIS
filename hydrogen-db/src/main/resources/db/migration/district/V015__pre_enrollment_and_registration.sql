-- District database: Pre-Enrollment & Online Registration (V015).
--
-- Supports family/registrar registration intake packets (student demographics, household address,
-- guardians, and document verification checklists for residency, birth certificate, MCIR immunizations,
-- home language survey, emergency contacts, and prior school records) with atomic promotion into
-- dbo.students + dbo.enrollments + dbo.households + dbo.guardians + dbo.student_guardians.
--
-- Security & SQL Server invariants:
--   * Zero ON DELETE CASCADE, zero FLOAT/REAL, zero CREATE SECURITY POLICY.
--   * Audited via AFTER INSERT/UPDATE/DELETE triggers into dbo.record_changes.
--   * Explicit DENY on dbo.pre_enrollment_* for sis_query; ownership-chained
--     reporting.pre_enrollment_packets_v scoped to active enrollment_codes.record staff.

CREATE TABLE dbo.pre_enrollment_packets (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    packet_number           NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    school_id               BIGINT         NOT NULL,
    school_year_id          BIGINT         NOT NULL,
    status                  NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_pre_enr_status DEFAULT N'draft',
    student_first_name      NVARCHAR(100)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    student_middle_name     NVARCHAR(100)  COLLATE Latin1_General_100_CI_AI_SC NULL,
    student_last_name       NVARCHAR(100)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    preferred_first_name    NVARCHAR(100)  COLLATE Latin1_General_100_CI_AI_SC NULL,
    birth_date              DATE           NOT NULL,
    gender                  NVARCHAR(20)   NULL,
    grade_level             NVARCHAR(10)   NOT NULL,
    state_student_id        NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NULL,
    home_language           NVARCHAR(50)   NULL,
    prior_school_name       NVARCHAR(200)  NULL,
    street_line_1           NVARCHAR(200)  COLLATE Latin1_General_100_CI_AI_SC NULL,
    street_line_2           NVARCHAR(200)  COLLATE Latin1_General_100_CI_AI_SC NULL,
    city                    NVARCHAR(100)  COLLATE Latin1_General_100_CI_AI_SC NULL,
    state_code              NVARCHAR(2)    COLLATE Latin1_General_100_CI_AS NULL,
    postal_code             NVARCHAR(10)   COLLATE Latin1_General_100_CI_AS NULL,
    requested_entry_date    DATE           NOT NULL,
    entry_code              NVARCHAR(10)   COLLATE Latin1_General_100_CI_AS NULL,
    submitted_at            DATETIME2(3)   NULL,
    reviewed_by_user_id     BIGINT         NULL,
    reviewed_at             DATETIME2(3)   NULL,
    review_notes            NVARCHAR(1000) NULL,
    promoted_student_id     BIGINT         NULL,
    promoted_enrollment_id  BIGINT         NULL,
    created_by_user_id      BIGINT         NOT NULL,
    created_at              DATETIME2(3)   NOT NULL CONSTRAINT df_pre_enr_created_at DEFAULT SYSUTCDATETIME(),
    updated_at              DATETIME2(3)   NOT NULL CONSTRAINT df_pre_enr_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_pre_enrollment_packets PRIMARY KEY (id),
    CONSTRAINT uq_pre_enrollment_packets_number UNIQUE (packet_number),
    CONSTRAINT fk_pre_enr_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_pre_enr_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_pre_enr_reviewer FOREIGN KEY (reviewed_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_pre_enr_creator FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_pre_enr_student FOREIGN KEY (promoted_student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_pre_enr_enrollment FOREIGN KEY (promoted_enrollment_id) REFERENCES dbo.enrollments (id) ON DELETE NO ACTION,
    CONSTRAINT ck_pre_enr_status CHECK (status IN (
        N'draft', N'submitted', N'info_requested', N'enrolled', N'denied', N'withdrawn'
    )),
    CONSTRAINT ck_pre_enr_promoted_consistent CHECK (
        (status = N'enrolled' AND promoted_student_id IS NOT NULL AND promoted_enrollment_id IS NOT NULL)
        OR (status <> N'enrolled' AND promoted_student_id IS NULL AND promoted_enrollment_id IS NULL)
    )
);

CREATE UNIQUE INDEX ux_pre_enr_promoted_student
    ON dbo.pre_enrollment_packets (promoted_student_id) WHERE promoted_student_id IS NOT NULL;
CREATE INDEX ix_pre_enr_school_status ON dbo.pre_enrollment_packets (school_id, status, updated_at DESC);
CREATE INDEX ix_pre_enr_name_dob ON dbo.pre_enrollment_packets (student_last_name, birth_date);

CREATE TABLE dbo.pre_enrollment_guardians (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    packet_id           BIGINT        NOT NULL,
    first_name          NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    last_name           NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    relationship        NVARCHAR(50)  NOT NULL,
    email               NVARCHAR(320) COLLATE Latin1_General_100_CI_AS NULL,
    phone_mobile        NVARCHAR(30)  NULL,
    phone_home          NVARCHAR(30)  NULL,
    preferred_language  NVARCHAR(50)  NULL,
    interpreter_needed  BIT           NOT NULL CONSTRAINT df_pre_enr_g_interp DEFAULT 0,
    educational_rights  BIT           NOT NULL CONSTRAINT df_pre_enr_g_ed_rights DEFAULT 1,
    lives_with          BIT           NOT NULL CONSTRAINT df_pre_enr_g_lives_with DEFAULT 1,
    emergency_priority  TINYINT       NOT NULL CONSTRAINT df_pre_enr_g_priority DEFAULT 1,
    created_at          DATETIME2(3)  NOT NULL CONSTRAINT df_pre_enr_g_created_at DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3)  NOT NULL CONSTRAINT df_pre_enr_g_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_pre_enrollment_guardians PRIMARY KEY (id),
    CONSTRAINT fk_pre_enr_g_packet FOREIGN KEY (packet_id) REFERENCES dbo.pre_enrollment_packets (id) ON DELETE NO ACTION,
    CONSTRAINT ck_pre_enr_g_priority CHECK (emergency_priority BETWEEN 1 AND 20)
);

CREATE INDEX ix_pre_enr_guardians_packet ON dbo.pre_enrollment_guardians (packet_id, emergency_priority, id);

CREATE TABLE dbo.pre_enrollment_checklist_items (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    packet_id            BIGINT        NOT NULL,
    item_key             NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    status               NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_pre_enr_chk_status DEFAULT N'missing',
    notes                NVARCHAR(500) NULL,
    verified_by_user_id  BIGINT        NULL,
    verified_at          DATETIME2(3)  NULL,
    created_at           DATETIME2(3)  NOT NULL CONSTRAINT df_pre_enr_chk_created_at DEFAULT SYSUTCDATETIME(),
    updated_at           DATETIME2(3)  NOT NULL CONSTRAINT df_pre_enr_chk_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_pre_enrollment_checklist_items PRIMARY KEY (id),
    CONSTRAINT uq_pre_enr_chk_packet_key UNIQUE (packet_id, item_key),
    CONSTRAINT fk_pre_enr_chk_packet FOREIGN KEY (packet_id) REFERENCES dbo.pre_enrollment_packets (id) ON DELETE NO ACTION,
    CONSTRAINT fk_pre_enr_chk_verifier FOREIGN KEY (verified_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_pre_enr_chk_key CHECK (item_key IN (
        N'residency_proof', N'birth_certificate', N'immunization_mcir',
        N'home_language_survey', N'emergency_contacts', N'prior_school_records'
    )),
    CONSTRAINT ck_pre_enr_chk_status CHECK (status IN (N'missing', N'received', N'verified', N'waived'))
);

CREATE INDEX ix_pre_enr_chk_packet ON dbo.pre_enrollment_checklist_items (packet_id, status);
GO

-- ---- Module switch -------------------------------------------------------------------------------------

IF NOT EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'pre_enrollment')
    INSERT INTO dbo.district_modules (module_key, enabled) VALUES (N'pre_enrollment', 1);
GO

-- ---- Audit triggers (dbo.record_changes) ---------------------------------------------------------------

CREATE TRIGGER dbo.trg_pre_enrollment_packets_record_changes
ON dbo.pre_enrollment_packets
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'pre_enrollment_packets',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'packet_number', CAST(d.packet_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.packet_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'school_id', CAST(d.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'student_first_name', CAST(d.student_first_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.student_first_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'student_last_name', CAST(d.student_last_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.student_last_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'grade_level', CAST(d.grade_level AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.grade_level AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'promoted_student_id', CAST(d.promoted_student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.promoted_student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'promoted_enrollment_id', CAST(d.promoted_enrollment_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.promoted_enrollment_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_pre_enrollment_checklist_record_changes
ON dbo.pre_enrollment_checklist_items
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'pre_enrollment_checklist_items',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'packet_id', CAST(d.packet_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.packet_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'item_key', CAST(d.item_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.item_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_pre_enrollment_guardians_record_changes
ON dbo.pre_enrollment_guardians
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'pre_enrollment_guardians',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'packet_id', CAST(d.packet_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.packet_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'first_name', CAST(d.first_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.first_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'last_name', CAST(d.last_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.last_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'relationship', CAST(d.relationship AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.relationship AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- sis_query isolation & ownership-chained reporting view --------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.pre_enrollment_packets TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.pre_enrollment_guardians TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.pre_enrollment_checklist_items TO sis_query;
GO

CREATE VIEW reporting.pre_enrollment_packets_v
AS
SELECT
    p.id                        AS packet_id,
    p.packet_number,
    p.school_id,
    sc.name                     AS school_name,
    p.school_year_id,
    sy.name                     AS school_year_name,
    p.status,
    p.grade_level,
    p.requested_entry_date,
    p.home_language,
    p.submitted_at,
    p.reviewed_at,
    p.promoted_student_id,
    st.sis_id                   AS promoted_sis_id,
    ISNULL(chk.total_items, 0)  AS checklist_total,
    ISNULL(chk.ready_items, 0)  AS checklist_verified_or_waived
FROM dbo.pre_enrollment_packets AS p
JOIN dbo.schools AS sc ON sc.id = p.school_id
JOIN dbo.school_years AS sy ON sy.id = p.school_year_id
LEFT JOIN dbo.students AS st ON st.id = p.promoted_student_id
OUTER APPLY (
    SELECT
        COUNT(*) AS total_items,
        SUM(CASE WHEN ci.status IN (N'verified', N'waived') THEN 1 ELSE 0 END) AS ready_items
    FROM dbo.pre_enrollment_checklist_items AS ci
    WHERE ci.packet_id = p.id
) AS chk
WHERE EXISTS (
    SELECT 1
    FROM dbo.user_role_assignments AS ura
    JOIN dbo.roles AS r ON r.id = ura.role_id
    JOIN dbo.users AS u ON u.id = ura.user_id
    WHERE ura.active = 1
      AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
      AND u.status = N'active'
      AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
      AND (ura.school_id IS NULL OR ura.school_id = p.school_id)
      AND r.reach IN (N'open_enrollments', N'all_enrollments')
      AND EXISTS (
          SELECT 1
          FROM dbo.role_permissions AS rp
          WHERE rp.role_id = r.id
            AND rp.permission_key = N'enrollment_codes.record'
      )
);
GO

GRANT SELECT ON reporting.pre_enrollment_packets_v TO sis_query;
GO
