-- District database: Lockers + Parking Permits (V087).
--
-- Wave 4 Track 9A (T2-03):
--   * Dual-seeds 4 permissions (area = N'Operations', sort_order 2980, 2990, 3000, 3010)
--     into BOTH dbo.permissions and dbo.role_permissions using COLLATE DATABASE_DEFAULT:
--       - lockers.view   (2980, sensitive = 0)
--       - lockers.manage (2990, sensitive = 0)
--       - parking.view   (3000, sensitive = 0)
--       - parking.manage (3010, sensitive = 0)
--   * Creates 4 base tables:
--       1. dbo.school_lockers            -- Building/hallway locker inventory, active combination & rotation history
--       2. dbo.student_locker_assignments -- Per-school-year student locker assignments with active filtered UQs
--       3. dbo.parking_lots              -- Per-school parking lots, capacity caps, optional default fee catalog
--       4. dbo.student_parking_permits   -- Student vehicle permits, capacity-controlled issuance & optional fee link
--   * Adds set-based dbo.record_changes audit triggers on all 4 tables (Latin1_General_100_BIN2 +
--     DATALENGTH + SESSION_CONTEXT(N'sis_actor_user_id')).
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on all 4 base tables to sis_query.
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs; exact integer/bit numeric types only (zero FLOAT/REAL);
--     DATETIME2(3) UTC timestamps (SYSUTCDATETIME()); ROWVERSION on all 4 tables;
--     ON DELETE NO ACTION on every FK; ISJSON(combination_history_json) = 1;
--     COLLATE DATABASE_DEFAULT on cross-table string comparisons; application-enforced scoping (no RLS).

-- ---- A. Permission Dual-Sync (sort_order 2980-3010; area = N'Operations') ------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'lockers.view', N'Operations', N'View lockers and assignments',
     N'View school locker inventory, active student locker assignments, combinations, and quick lookup results for assigned schools.',
     0, N'district_admin,school_admin,registrar,attendance_clerk', 2980),
    (N'lockers.manage', N'Operations', N'Manage lockers and assignments',
     N'Create and edit school lockers, toggle out-of-service status, run individual and mass locker assignments, release lockers, and rotate combinations.',
     0, N'district_admin,school_admin,registrar', 2990),
    (N'parking.view', N'Operations', N'View parking lots and permits',
     N'View school parking lots, lot capacity utilization, issued student parking permits, and vehicle plate lookup results for assigned schools.',
     0, N'district_admin,school_admin,registrar,attendance_clerk', 3000),
    (N'parking.manage', N'Operations', N'Manage parking lots and permits',
     N'Create and edit parking lots, issue capacity-controlled student parking permits, optionally assess parking fees, and revoke permits.',
     0, N'district_admin,school_admin,registrar', 3010)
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
    (N'lockers.view',   N'district_admin,school_admin,registrar,attendance_clerk'),
    (N'lockers.manage', N'district_admin,school_admin,registrar'),
    (N'parking.view',   N'district_admin,school_admin,registrar,attendance_clerk'),
    (N'parking.manage', N'district_admin,school_admin,registrar')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order IN (2980, 2990, 3000, 3010)
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. dbo.school_lockers -----------------------------------------------------------------------------

IF OBJECT_ID(N'dbo.school_lockers', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.school_lockers (
        id                       BIGINT IDENTITY(1,1) NOT NULL,
        school_id                BIGINT               NOT NULL,
        building                 NVARCHAR(80)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        hallway                  NVARCHAR(80)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        locker_number            NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        current_combination      NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        combination_slot         TINYINT              NOT NULL CONSTRAINT df_sl_combo_slot DEFAULT 1,
        combination_history_json NVARCHAR(MAX)        NOT NULL CONSTRAINT df_sl_combo_history DEFAULT N'[]',
        out_of_service           BIT                  NOT NULL CONSTRAINT df_sl_out_of_service DEFAULT 0,
        out_of_service_reason    NVARCHAR(240)        NULL,
        notes                    NVARCHAR(500)        NULL,
        row_version              ROWVERSION           NOT NULL,
        created_at               DATETIME2(3)         NOT NULL CONSTRAINT df_sl_created_at DEFAULT SYSUTCDATETIME(),
        updated_at               DATETIME2(3)         NOT NULL CONSTRAINT df_sl_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_school_lockers PRIMARY KEY (id),
        CONSTRAINT uq_school_lockers_school_building_num UNIQUE (school_id, building, locker_number),
        CONSTRAINT fk_school_lockers_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT ck_school_lockers_building_nonblank CHECK (LEN(LTRIM(RTRIM(building))) > 0),
        CONSTRAINT ck_school_lockers_hallway_nonblank CHECK (LEN(LTRIM(RTRIM(hallway))) > 0),
        CONSTRAINT ck_school_lockers_number_nonblank CHECK (LEN(LTRIM(RTRIM(locker_number))) > 0),
        CONSTRAINT ck_school_lockers_combo_nonblank CHECK (LEN(LTRIM(RTRIM(current_combination))) > 0),
        CONSTRAINT ck_school_lockers_combo_slot CHECK (combination_slot BETWEEN 1 AND 5),
        CONSTRAINT ck_school_lockers_combo_history_json CHECK (ISJSON(combination_history_json) = 1)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_school_lockers_school_loc'
      AND object_id = OBJECT_ID(N'dbo.school_lockers')
)
BEGIN
    CREATE INDEX ix_school_lockers_school_loc
        ON dbo.school_lockers (school_id, building, hallway, locker_number);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_school_lockers_school_service'
      AND object_id = OBJECT_ID(N'dbo.school_lockers')
)
BEGIN
    CREATE INDEX ix_school_lockers_school_service
        ON dbo.school_lockers (school_id, out_of_service, building, hallway, locker_number);
END;
GO

-- ---- C. dbo.student_locker_assignments -----------------------------------------------------------------

IF OBJECT_ID(N'dbo.student_locker_assignments', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.student_locker_assignments (
        id                  BIGINT IDENTITY(1,1) NOT NULL,
        school_id           BIGINT               NOT NULL,
        school_year_id      BIGINT               NOT NULL,
        locker_id           BIGINT               NOT NULL,
        student_id          BIGINT               NOT NULL,
        assigned_at         DATETIME2(3)         NOT NULL CONSTRAINT df_sla_assigned_at DEFAULT SYSUTCDATETIME(),
        assigned_by_user_id BIGINT               NULL,
        released_at         DATETIME2(3)         NULL,
        released_by_user_id BIGINT               NULL,
        status              NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL
                            CONSTRAINT df_sla_status DEFAULT N'active',
        row_version         ROWVERSION           NOT NULL,
        created_at          DATETIME2(3)         NOT NULL CONSTRAINT df_sla_created_at DEFAULT SYSUTCDATETIME(),
        updated_at          DATETIME2(3)         NOT NULL CONSTRAINT df_sla_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_student_locker_assignments PRIMARY KEY (id),
        CONSTRAINT fk_sla_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_sla_school_year FOREIGN KEY (school_year_id)
            REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
        CONSTRAINT fk_sla_locker FOREIGN KEY (locker_id)
            REFERENCES dbo.school_lockers (id) ON DELETE NO ACTION,
        CONSTRAINT fk_sla_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_sla_assigned_by FOREIGN KEY (assigned_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_sla_released_by FOREIGN KEY (released_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_sla_status CHECK (status IN (N'active', N'released')),
        CONSTRAINT ck_sla_release_consistency CHECK (
            (status = N'active' AND released_at IS NULL)
            OR (status = N'released' AND released_at IS NOT NULL)
        )
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_locker_assign_active_locker'
      AND object_id = OBJECT_ID(N'dbo.student_locker_assignments')
)
BEGIN
    CREATE UNIQUE INDEX ux_locker_assign_active_locker
        ON dbo.student_locker_assignments (locker_id)
        WHERE released_at IS NULL;
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_locker_assign_active_student'
      AND object_id = OBJECT_ID(N'dbo.student_locker_assignments')
)
BEGIN
    CREATE UNIQUE INDEX ux_locker_assign_active_student
        ON dbo.student_locker_assignments (student_id, school_year_id)
        WHERE released_at IS NULL;
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_locker_assign_school_year_status'
      AND object_id = OBJECT_ID(N'dbo.student_locker_assignments')
)
BEGIN
    CREATE INDEX ix_locker_assign_school_year_status
        ON dbo.student_locker_assignments (school_id, school_year_id, status)
        INCLUDE (locker_id, student_id, assigned_at, released_at);
END;
GO

-- ---- D. dbo.parking_lots -------------------------------------------------------------------------------

IF OBJECT_ID(N'dbo.parking_lots', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.parking_lots (
        id                     BIGINT IDENTITY(1,1) NOT NULL,
        school_id              BIGINT               NOT NULL,
        lot_code               NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        name                   NVARCHAR(120)        NOT NULL,
        capacity               INT                  NOT NULL CONSTRAINT df_pl_capacity DEFAULT 0,
        default_fee_catalog_id BIGINT               NULL,
        active                 BIT                  NOT NULL CONSTRAINT df_pl_active DEFAULT 1,
        row_version            ROWVERSION           NOT NULL,
        created_at             DATETIME2(3)         NOT NULL CONSTRAINT df_pl_created_at DEFAULT SYSUTCDATETIME(),
        updated_at             DATETIME2(3)         NOT NULL CONSTRAINT df_pl_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_parking_lots PRIMARY KEY (id),
        CONSTRAINT uq_parking_lots_school_code UNIQUE (school_id, lot_code),
        CONSTRAINT fk_parking_lots_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_parking_lots_fee_catalog FOREIGN KEY (default_fee_catalog_id)
            REFERENCES dbo.fee_catalog_items (id) ON DELETE NO ACTION,
        CONSTRAINT ck_parking_lots_code_nonblank CHECK (LEN(LTRIM(RTRIM(lot_code))) > 0),
        CONSTRAINT ck_parking_lots_name_nonblank CHECK (LEN(LTRIM(RTRIM(name))) > 0),
        CONSTRAINT ck_parking_lots_capacity CHECK (capacity >= 0)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_parking_lots_school_active'
      AND object_id = OBJECT_ID(N'dbo.parking_lots')
)
BEGIN
    CREATE INDEX ix_parking_lots_school_active
        ON dbo.parking_lots (school_id, active, lot_code);
END;
GO

-- ---- E. dbo.student_parking_permits --------------------------------------------------------------------

IF OBJECT_ID(N'dbo.student_parking_permits', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.student_parking_permits (
        id                BIGINT IDENTITY(1,1) NOT NULL,
        school_id         BIGINT               NOT NULL,
        school_year_id    BIGINT               NOT NULL,
        lot_id            BIGINT               NOT NULL,
        student_id        BIGINT               NOT NULL,
        permit_number     NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        license_plate     NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        vehicle_make      NVARCHAR(60)         NULL,
        vehicle_model     NVARCHAR(60)         NULL,
        vehicle_color     NVARCHAR(40)         NULL,
        vehicle_year      SMALLINT             NULL,
        fee_obligation_id BIGINT               NULL,
        fee_sync_status   NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL
                          CONSTRAINT df_spp_fee_sync DEFAULT N'not_billed',
        status            NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL
                          CONSTRAINT df_spp_status DEFAULT N'active',
        issued_at         DATETIME2(3)         NOT NULL CONSTRAINT df_spp_issued_at DEFAULT SYSUTCDATETIME(),
        issued_by_user_id BIGINT               NULL,
        revoked_at        DATETIME2(3)         NULL,
        revoked_by_user_id BIGINT              NULL,
        revoked_reason    NVARCHAR(300)        NULL,
        row_version       ROWVERSION           NOT NULL,
        created_at        DATETIME2(3)         NOT NULL CONSTRAINT df_spp_created_at DEFAULT SYSUTCDATETIME(),
        updated_at        DATETIME2(3)         NOT NULL CONSTRAINT df_spp_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_student_parking_permits PRIMARY KEY (id),
        CONSTRAINT fk_spp_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_spp_school_year FOREIGN KEY (school_year_id)
            REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
        CONSTRAINT fk_spp_lot FOREIGN KEY (lot_id)
            REFERENCES dbo.parking_lots (id) ON DELETE NO ACTION,
        CONSTRAINT fk_spp_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_spp_fee_obligation FOREIGN KEY (fee_obligation_id)
            REFERENCES dbo.fee_student_obligations (id) ON DELETE NO ACTION,
        CONSTRAINT fk_spp_issued_by FOREIGN KEY (issued_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_spp_revoked_by FOREIGN KEY (revoked_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_spp_permit_number_nonblank CHECK (LEN(LTRIM(RTRIM(permit_number))) > 0),
        CONSTRAINT ck_spp_license_plate_nonblank CHECK (LEN(LTRIM(RTRIM(license_plate))) > 0),
        CONSTRAINT ck_spp_vehicle_year CHECK (vehicle_year IS NULL OR vehicle_year BETWEEN 1950 AND 2100),
        CONSTRAINT ck_spp_fee_sync_status CHECK (fee_sync_status IN (
            N'not_billed', N'posted', N'fees_module_inactive', N'voided'
        )),
        CONSTRAINT ck_spp_status CHECK (status IN (N'active', N'revoked', N'expired'))
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_parking_permit_active_number'
      AND object_id = OBJECT_ID(N'dbo.student_parking_permits')
)
BEGIN
    CREATE UNIQUE INDEX ux_parking_permit_active_number
        ON dbo.student_parking_permits (school_id, school_year_id, permit_number)
        WHERE status = N'active';
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_parking_permit_active_student'
      AND object_id = OBJECT_ID(N'dbo.student_parking_permits')
)
BEGIN
    CREATE UNIQUE INDEX ux_parking_permit_active_student
        ON dbo.student_parking_permits (student_id, school_year_id)
        WHERE status = N'active';
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_parking_permits_lot_status'
      AND object_id = OBJECT_ID(N'dbo.student_parking_permits')
)
BEGIN
    CREATE INDEX ix_parking_permits_lot_status
        ON dbo.student_parking_permits (lot_id, status)
        INCLUDE (school_id, school_year_id, student_id, permit_number, license_plate);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_parking_permits_school_plate'
      AND object_id = OBJECT_ID(N'dbo.student_parking_permits')
)
BEGIN
    CREATE INDEX ix_parking_permits_school_plate
        ON dbo.student_parking_permits (school_id, license_plate, status);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_parking_permits_school_year'
      AND object_id = OBJECT_ID(N'dbo.student_parking_permits')
)
BEGIN
    CREATE INDEX ix_parking_permits_school_year
        ON dbo.student_parking_permits (school_id, school_year_id, status)
        INCLUDE (lot_id, student_id, permit_number, license_plate);
END;
GO

-- ---- F. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_school_lockers_record_changes
ON dbo.school_lockers
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'school_lockers',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',                CAST(d.school_id AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'building',                 CAST(d.building AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.building AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'hallway',                  CAST(d.hallway AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.hallway AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'locker_number',            CAST(d.locker_number AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.locker_number AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'current_combination',      CAST(d.current_combination AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.current_combination AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'combination_slot',         CAST(d.combination_slot AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.combination_slot AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'combination_history_json', CAST(d.combination_history_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.combination_history_json AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'out_of_service',           CAST(d.out_of_service AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.out_of_service AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'out_of_service_reason',    CAST(d.out_of_service_reason AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.out_of_service_reason AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'notes',                    CAST(d.notes AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2, CAST(i.notes AS NVARCHAR(4000))                    COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_student_locker_assignments_record_changes
ON dbo.student_locker_assignments
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_locker_assignments',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',           CAST(d.school_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'school_year_id',      CAST(d.school_year_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'locker_id',           CAST(d.locker_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.locker_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'student_id',          CAST(d.student_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'assigned_at',         CAST(d.assigned_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.assigned_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'assigned_by_user_id', CAST(d.assigned_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.assigned_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'released_at',         CAST(d.released_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.released_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'released_by_user_id', CAST(d.released_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.released_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status',              CAST(d.status AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_parking_lots_record_changes
ON dbo.parking_lots
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'parking_lots',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',              CAST(d.school_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'lot_code',               CAST(d.lot_code AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.lot_code AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'name',                   CAST(d.name AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2, CAST(i.name AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2),
        (N'capacity',               CAST(d.capacity AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.capacity AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'default_fee_catalog_id', CAST(d.default_fee_catalog_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.default_fee_catalog_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active',                 CAST(d.active AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_student_parking_permits_record_changes
ON dbo.student_parking_permits
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_parking_permits',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',          CAST(d.school_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'school_year_id',     CAST(d.school_year_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'lot_id',             CAST(d.lot_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.lot_id AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'student_id',         CAST(d.student_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'permit_number',      CAST(d.permit_number AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.permit_number AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'license_plate',      CAST(d.license_plate AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.license_plate AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'vehicle_make',       CAST(d.vehicle_make AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.vehicle_make AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'vehicle_model',      CAST(d.vehicle_model AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.vehicle_model AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'vehicle_color',      CAST(d.vehicle_color AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.vehicle_color AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'vehicle_year',       CAST(d.vehicle_year AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.vehicle_year AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'fee_obligation_id',  CAST(d.fee_obligation_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.fee_obligation_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'fee_sync_status',    CAST(d.fee_sync_status AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.fee_sync_status AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'status',             CAST(d.status AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'issued_at',          CAST(d.issued_at AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.issued_at AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'issued_by_user_id',  CAST(d.issued_by_user_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.issued_by_user_id AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'revoked_at',         CAST(d.revoked_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.revoked_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'revoked_by_user_id', CAST(d.revoked_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.revoked_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'revoked_reason',     CAST(d.revoked_reason AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.revoked_reason AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- G. Explicit sis_query Denials on All 4 Base Tables ------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.school_lockers TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_locker_assignments TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.parking_lots TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_parking_permits TO sis_query;
GO
