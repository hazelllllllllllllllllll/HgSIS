-- District database: Michigan Immunization (MCIR) Waiver Certification Metadata and
-- MCL 380.1179a Stock Epinephrine / MCL 15.671 Opioid Antagonist (Naloxone) Registry (V070).
--
-- Compliance Wave C3 — Track C3-C (P0-26, P0-27, P1-27, P1-28):
--   * Dual-seeds permissions health.emergency_stock_manage (sort_order 2700) and
--     health.trained_staff_manage (sort_order 2710) into BOTH dbo.permissions and
--     dbo.role_permissions using COLLATE DATABASE_DEFAULT.
--   * Idempotently adds lhd_certificate_number NVARCHAR(80) NULL to dbo.health_immunization_waivers
--     and updates dbo.trg_health_immunization_waivers_record_changes via CREATE OR ALTER TRIGGER.
--   * Creates 3 base tables with exact numeric types only (BIGINT, INT, TINYINT, BIT), NVARCHAR,
--     DATETIME2(3) UTC timestamps, and ON DELETE NO ACTION on every foreign key:
--       1. dbo.health_emergency_stock_inventory
--       2. dbo.health_emergency_stock_administrations (nullable student_id; append-only THROW 51032)
--       3. dbo.health_trained_staff
--   * Adds set-based dbo.record_changes audit triggers on all tables (Latin1_General_100_BIN2 +
--     DATALENGTH + SESSION_CONTEXT(N'sis_actor_user_id')).
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on all new dbo.* base tables to sis_query.

-- ---- A. Permission Dual-Sync (sort_order 2700, 2710; COLLATE DATABASE_DEFAULT) ------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'health.emergency_stock_manage', N'support', N'Emergency Stock Epinephrine & Naloxone',
     N'Manage building emergency stock epinephrine and opioid antagonist inventory, log emergency stock administrations, and export annual MDE reports (MCL 380.1179a / MCL 15.671).',
     1, N'district_admin,school_admin,school_nurse', 2700),
    (N'health.trained_staff_manage', N'support', N'Emergency Health Trained Staff Registry',
     N'Track staff certifications for epinephrine auto-injector, naloxone, CPR/AED, seizure first aid, and diabetes care across buildings.',
     1, N'district_admin,school_admin,school_nurse', 2710)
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
    (N'health.emergency_stock_manage', N'district_admin,school_admin,school_nurse'),
    (N'health.trained_staff_manage',   N'district_admin,school_admin,school_nurse')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order IN (2700, 2710)
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. P0-26: Add lhd_certificate_number to dbo.health_immunization_waivers --------------------------

IF COL_LENGTH(N'dbo.health_immunization_waivers', N'lhd_certificate_number') IS NULL
BEGIN
    ALTER TABLE dbo.health_immunization_waivers
        ADD lhd_certificate_number NVARCHAR(80) COLLATE Latin1_General_100_CI_AS NULL;
END;
GO

-- ---- C. P0-27 & P1-28: Emergency Stock Epinephrine / Naloxone & Trained Staff Tables ------------------

-- 1. Building emergency stock inventory (epinephrine auto-injectors & naloxone)
CREATE TABLE dbo.health_emergency_stock_inventory (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    school_id            BIGINT               NOT NULL,
    agent_kind           NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    lot_number           NVARCHAR(64)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    expires_on           DATE                 NOT NULL,
    location_label       NVARCHAR(160)        NOT NULL,
    quantity_on_hand     INT                  NOT NULL,
    status               NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL
                         CONSTRAINT df_hesi_status DEFAULT N'active',
    recorded_by_user_id  BIGINT               NULL,
    created_at           DATETIME2(3)         NOT NULL CONSTRAINT df_hesi_created_at DEFAULT SYSUTCDATETIME(),
    updated_at           DATETIME2(3)         NOT NULL CONSTRAINT df_hesi_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_health_emergency_stock_inventory PRIMARY KEY (id),
    CONSTRAINT fk_hesi_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_hesi_recorded_by FOREIGN KEY (recorded_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_hesi_agent_kind CHECK (agent_kind IN (
        N'epinephrine_adult',
        N'epinephrine_pediatric',
        N'opioid_antagonist_naloxone'
    )),
    CONSTRAINT ck_hesi_qty CHECK (quantity_on_hand >= 0),
    CONSTRAINT ck_hesi_status CHECK (status IN (N'active', N'used', N'expired', N'retired')),
    CONSTRAINT ck_hesi_lot_nonblank CHECK (LEN(LTRIM(RTRIM(lot_number))) > 0),
    CONSTRAINT ck_hesi_loc_nonblank CHECK (LEN(LTRIM(RTRIM(location_label))) > 0)
);

CREATE INDEX ix_health_emergency_stock_inventory_school_status
    ON dbo.health_emergency_stock_inventory (school_id, status, agent_kind, expires_on)
    INCLUDE (quantity_on_hand);

-- 2. Append-only emergency stock administration log (nullable student_id for unknown student / visitor)
CREATE TABLE dbo.health_emergency_stock_administrations (
    id                       BIGINT IDENTITY(1,1) NOT NULL,
    school_id                BIGINT               NOT NULL,
    student_id               BIGINT               NULL,
    stock_inventory_id       BIGINT               NULL,
    agent_kind               NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    administered_at          DATETIME2(3)         NOT NULL,
    administered_by_user_id  BIGINT               NOT NULL,
    known_prior_allergy      BIT                  NOT NULL CONSTRAINT df_hesa_prior_allergy DEFAULT 0,
    used_school_stock        BIT                  NOT NULL CONSTRAINT df_hesa_used_stock DEFAULT 1,
    dose_count               TINYINT              NOT NULL CONSTRAINT df_hesa_dose_count DEFAULT 1,
    ems_called_at            DATETIME2(3)         NULL,
    parent_notified_at       DATETIME2(3)         NULL,
    outcome_notes            NVARCHAR(1000)       NULL,
    reported_to_mde_on       DATE                 NULL,
    created_at               DATETIME2(3)         NOT NULL CONSTRAINT df_hesa_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_health_emergency_stock_administrations PRIMARY KEY (id),
    CONSTRAINT fk_hesa_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_hesa_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_hesa_stock_inv FOREIGN KEY (stock_inventory_id)
        REFERENCES dbo.health_emergency_stock_inventory (id) ON DELETE NO ACTION,
    CONSTRAINT fk_hesa_admin_by FOREIGN KEY (administered_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_hesa_agent_kind CHECK (agent_kind IN (
        N'epinephrine_adult',
        N'epinephrine_pediatric',
        N'opioid_antagonist_naloxone'
    )),
    CONSTRAINT ck_hesa_dose_count CHECK (dose_count >= 1)
);

CREATE INDEX ix_health_emergency_stock_admin_school_time
    ON dbo.health_emergency_stock_administrations (school_id, administered_at DESC, id DESC);

-- 3. Staff emergency health training & certification registry
CREATE TABLE dbo.health_trained_staff (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    school_id          BIGINT               NOT NULL,
    user_id            BIGINT               NOT NULL,
    training_kind      NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    certified_on       DATE                 NOT NULL,
    expires_on         DATE                 NOT NULL,
    instructor_or_org  NVARCHAR(160)        NULL,
    status             NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL
                       CONSTRAINT df_hts_status DEFAULT N'active',
    created_at         DATETIME2(3)         NOT NULL CONSTRAINT df_hts_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_health_trained_staff PRIMARY KEY (id),
    CONSTRAINT fk_hts_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_hts_user FOREIGN KEY (user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_hts_training_kind CHECK (training_kind IN (
        N'epinephrine_auto_injector',
        N'opioid_antagonist_naloxone',
        N'cpr_aed',
        N'seizure_first_aid',
        N'diabetes_care'
    )),
    CONSTRAINT ck_hts_dates CHECK (expires_on >= certified_on),
    CONSTRAINT ck_hts_status CHECK (status IN (N'active', N'expired', N'revoked'))
);

CREATE INDEX ix_health_trained_staff_school_kind
    ON dbo.health_trained_staff (school_id, training_kind, status, expires_on)
    INCLUDE (user_id);
GO

-- ---- D. Append-Only Immutability Trigger on dbo.health_emergency_stock_administrations (THROW 51032) --

CREATE OR ALTER TRIGGER dbo.trg_health_emergency_stock_administrations_immutable
ON dbo.health_emergency_stock_administrations
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    IF NOT EXISTS (SELECT 1 FROM inserted) AND NOT EXISTS (SELECT 1 FROM deleted)
        RETURN;

    IF EXISTS (
        SELECT 1
        FROM deleted AS d
        LEFT JOIN inserted AS i ON i.id = d.id
        WHERE i.id IS NULL
    )
    BEGIN
        THROW 51032, N'health_emergency_stock_administrations is append-only; deletions are forbidden.', 1;
    END;

    IF EXISTS (
        SELECT 1
        FROM inserted AS i
        JOIN deleted AS d ON d.id = i.id
        WHERE i.school_id <> d.school_id
           OR ISNULL(i.student_id, -1) <> ISNULL(d.student_id, -1)
           OR (i.student_id IS NULL AND d.student_id IS NOT NULL)
           OR (i.student_id IS NOT NULL AND d.student_id IS NULL)
           OR ISNULL(i.stock_inventory_id, -1) <> ISNULL(d.stock_inventory_id, -1)
           OR (i.stock_inventory_id IS NULL AND d.stock_inventory_id IS NOT NULL)
           OR (i.stock_inventory_id IS NOT NULL AND d.stock_inventory_id IS NULL)
           OR i.agent_kind COLLATE Latin1_General_100_BIN2 <> d.agent_kind COLLATE Latin1_General_100_BIN2
           OR i.administered_at <> d.administered_at
           OR i.administered_by_user_id <> d.administered_by_user_id
           OR i.known_prior_allergy <> d.known_prior_allergy
           OR i.used_school_stock <> d.used_school_stock
           OR i.dose_count <> d.dose_count
           OR ISNULL(i.ems_called_at, CAST('1900-01-01T00:00:00.000' AS DATETIME2(3)))
              <> ISNULL(d.ems_called_at, CAST('1900-01-01T00:00:00.000' AS DATETIME2(3)))
           OR (i.ems_called_at IS NULL AND d.ems_called_at IS NOT NULL)
           OR (i.ems_called_at IS NOT NULL AND d.ems_called_at IS NULL)
           OR ISNULL(i.parent_notified_at, CAST('1900-01-01T00:00:00.000' AS DATETIME2(3)))
              <> ISNULL(d.parent_notified_at, CAST('1900-01-01T00:00:00.000' AS DATETIME2(3)))
           OR (i.parent_notified_at IS NULL AND d.parent_notified_at IS NOT NULL)
           OR (i.parent_notified_at IS NOT NULL AND d.parent_notified_at IS NULL)
           OR ISNULL(i.outcome_notes, N'') COLLATE Latin1_General_100_BIN2
              <> ISNULL(d.outcome_notes, N'') COLLATE Latin1_General_100_BIN2
           OR (i.outcome_notes IS NULL AND d.outcome_notes IS NOT NULL)
           OR (i.outcome_notes IS NOT NULL AND d.outcome_notes IS NULL)
           OR DATALENGTH(i.outcome_notes) <> DATALENGTH(d.outcome_notes)
           OR i.created_at <> d.created_at
    )
    BEGIN
        THROW 51032, N'health_emergency_stock_administrations is append-only; only reported_to_mde_on may be updated after creation.', 1;
    END;
END;
GO

-- ---- E. Set-Based dbo.record_changes Audit Triggers ---------------------------------------------------

-- 1. dbo.health_immunization_waivers (CREATE OR ALTER to audit lhd_certificate_number)
CREATE OR ALTER TRIGGER dbo.trg_health_immunization_waivers_record_changes
ON dbo.health_immunization_waivers
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'health_immunization_waivers',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'waiver_type',            CAST(d.waiver_type AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.waiver_type AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'lhd_certified',          CAST(d.lhd_certified AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.lhd_certified AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'lhd_jurisdiction_code',  CAST(d.lhd_jurisdiction_code AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.lhd_jurisdiction_code AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'lhd_certified_on',       CAST(d.lhd_certified_on AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.lhd_certified_on AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'lhd_certificate_number', CAST(d.lhd_certificate_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.lhd_certificate_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'physician_name',         CAST(d.physician_name AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.physician_name AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'physician_license',      CAST(d.physician_license AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.physician_license AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'is_permanent',           CAST(d.is_permanent AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.is_permanent AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'effective_on',           CAST(d.effective_on AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.effective_on AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'expires_on',             CAST(d.expires_on AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.expires_on AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'cohort_milestone',       CAST(d.cohort_milestone AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.cohort_milestone AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'revoked_at',             CAST(d.revoked_at AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.revoked_at AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- 2. dbo.health_emergency_stock_inventory
CREATE OR ALTER TRIGGER dbo.trg_health_emergency_stock_inventory_record_changes
ON dbo.health_emergency_stock_inventory
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'health_emergency_stock_inventory',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',           CAST(d.school_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'agent_kind',          CAST(d.agent_kind AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.agent_kind AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'lot_number',          CAST(d.lot_number AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.lot_number AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'expires_on',          CAST(d.expires_on AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.expires_on AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'location_label',      CAST(d.location_label AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.location_label AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'quantity_on_hand',    CAST(d.quantity_on_hand AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.quantity_on_hand AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'status',              CAST(d.status AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'recorded_by_user_id', CAST(d.recorded_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.recorded_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- 3. dbo.health_emergency_stock_administrations
CREATE OR ALTER TRIGGER dbo.trg_health_emergency_stock_administrations_record_changes
ON dbo.health_emergency_stock_administrations
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'health_emergency_stock_administrations',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',               CAST(d.school_id AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'student_id',              CAST(d.student_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'stock_inventory_id',      CAST(d.stock_inventory_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.stock_inventory_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'agent_kind',              CAST(d.agent_kind AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.agent_kind AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'administered_at',         CAST(d.administered_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.administered_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'administered_by_user_id', CAST(d.administered_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.administered_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'known_prior_allergy',     CAST(d.known_prior_allergy AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.known_prior_allergy AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'used_school_stock',       CAST(d.used_school_stock AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.used_school_stock AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'dose_count',              CAST(d.dose_count AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.dose_count AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'reported_to_mde_on',      CAST(d.reported_to_mde_on AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.reported_to_mde_on AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- 4. dbo.health_trained_staff
CREATE OR ALTER TRIGGER dbo.trg_health_trained_staff_record_changes
ON dbo.health_trained_staff
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'health_trained_staff',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',         CAST(d.school_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'user_id',           CAST(d.user_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.user_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'training_kind',     CAST(d.training_kind AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.training_kind AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'certified_on',      CAST(d.certified_on AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.certified_on AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'expires_on',        CAST(d.expires_on AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.expires_on AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'instructor_or_org', CAST(d.instructor_or_org AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.instructor_or_org AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status',            CAST(d.status AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- F. Explicit sis_query Denials on All 3 New Base Tables -------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.health_emergency_stock_inventory TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.health_emergency_stock_administrations TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.health_trained_staff TO sis_query;
GO
