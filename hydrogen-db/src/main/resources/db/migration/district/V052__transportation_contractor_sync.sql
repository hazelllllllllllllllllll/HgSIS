-- District database: Contractor Transportation Compatibility Schema (V052).
--
-- Track T1 (Durham School Services, First Student, Trinity Transportation & Zonar Z-Pass):
--   * Expands dbo.transport_sync_profiles.vendor_type to support edulog, firstview, and zonar,
--     adds non-secret SFTP status/brand metadata plus encrypted webhook_secret_ciphertext,
--     updates dbo.trg_transport_sync_profiles_record_changes to audit the new fields (SHA-256
--     digest ONLY on ciphertext columns), and idempotently seeds 4 contractor sync profiles
--     while preserving all 5 existing V022 profiles untouched.
--   * Expands dbo.student_transport_profiles with structured alternate AM/PM daycare & split-
--     custody address columns and Mon-Fri bitmask constraints (0..31).
--   * Creates append-only dbo.transport_ridership_scans with filtered idempotent webhook
--     dedupe index, THROW 51026 immutability trigger, and explicit sis_query DENY.
--
-- Strict SQL Server & Hydrogen invariants:
--   * Exact numeric types only (BIGINT, INT, TINYINT, BIT; zero FLOAT/REAL).
--   * DATETIME2(3) UTC timestamps; ON DELETE NO ACTION on every foreign key; zero RLS policies.
--   * Set-based dbo.record_changes audit trigger (SHA-256 ONLY on ciphertext columns).
--   * Explicit DENY SELECT, INSERT, UPDATE, DELETE to sis_query on all new base tables.

-- ---- A. Expand dbo.transport_sync_profiles & seed turnkey contractor profiles --------------------------

ALTER TABLE dbo.transport_sync_profiles
    DROP CONSTRAINT ck_transport_sp_vendor;
GO

ALTER TABLE dbo.transport_sync_profiles ADD
    contractor_brand          NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NULL,
    sftp_enabled              BIT           NOT NULL CONSTRAINT df_tsp_sftp_enabled DEFAULT 0,
    last_sftp_sync_at         DATETIME2(3)  NULL,
    last_sftp_status          NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NULL,
    last_sftp_message         NVARCHAR(400) NULL,
    webhook_secret_ciphertext NVARCHAR(MAX) NULL;
GO

ALTER TABLE dbo.transport_sync_profiles ADD
    CONSTRAINT ck_transport_sp_vendor CHECK (vendor_type IN (
        N'traversa', N'polyplot', N'transfinder', N'versatrans',
        N'edulog', N'firstview', N'zonar', N'generic_csv', N'generic'
    )),
    CONSTRAINT ck_tsp_contractor_brand CHECK (
        contractor_brand IS NULL OR contractor_brand IN (
            N'durham', N'first_student', N'trinity', N'district_fleet', N'other'
        )
    ),
    CONSTRAINT ck_tsp_last_sftp_status CHECK (
        last_sftp_status IS NULL OR last_sftp_status IN (
            N'ok', N'dry_run', N'failed', N'pending'
        )
    );
GO

-- Sync profile audit trigger: logs ONLY SHA-256 digests of ciphertext columns (never raw secrets/ciphertext).
CREATE OR ALTER TRIGGER dbo.trg_transport_sync_profiles_record_changes
ON dbo.transport_sync_profiles
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'transport_sync_profiles',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'profile_key',
            CAST(d.profile_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.profile_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'vendor_type',
            CAST(d.vendor_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.vendor_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'contractor_brand',
            CAST(d.contractor_brand AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.contractor_brand AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sftp_enabled',
            CAST(d.sftp_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.sftp_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'last_sftp_status',
            CAST(d.last_sftp_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.last_sftp_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active',
            CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'transport_settings_ciphertext_sha256',
            CASE WHEN d.transport_settings_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.transport_settings_ciphertext), 2) END COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.transport_settings_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.transport_settings_ciphertext), 2) END COLLATE Latin1_General_100_BIN2),
        (N'webhook_secret_ciphertext_sha256',
            CASE WHEN d.webhook_secret_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.webhook_secret_ciphertext), 2) END COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.webhook_secret_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.webhook_secret_ciphertext), 2) END COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Idempotently seed 4 turnkey contractor sync profiles (all 5 existing V022 profiles remain untouched).
INSERT INTO dbo.transport_sync_profiles
    (profile_key, display_name, vendor_type, contractor_brand, direction, schedule_cron, options_json)
SELECT
    v.profile_key, v.display_name, v.vendor_type, v.contractor_brand, v.direction, v.schedule_cron, v.options_json
FROM (VALUES
    (N'durham-edulog-v1',
     N'Durham School Services — EduLog / Traversa',
     N'edulog',
     N'durham',
     N'bidirectional',
     N'0 0 2 * * *',
     N'{"normalizeAddresses":true,"escapeFormulas":true,"includeAltAddresses":true,"contractorBrand":"durham"}'),
    (N'first-student-firstview-v1',
     N'First Student — FirstView & Traversa',
     N'firstview',
     N'first_student',
     N'bidirectional',
     N'0 0 2 * * *',
     N'{"normalizeAddresses":true,"escapeFormulas":true,"includeAltAddresses":true,"contractorBrand":"first_student"}'),
    (N'trinity-wayne-v1',
     N'Trinity Transportation — Wayne County (Transfinder/Traversa)',
     N'transfinder',
     N'trinity',
     N'bidirectional',
     N'0 0 2 * * *',
     N'{"normalizeAddresses":true,"escapeFormulas":true,"includeAltAddresses":true,"contractorBrand":"trinity"}'),
    (N'zonar-tracker-v1',
     N'Zonar Bus Tracker / Z-Pass Ridership',
     N'zonar',
     N'durham',
     N'bidirectional',
     N'0 30 2 * * *',
     N'{"normalizeAddresses":true,"escapeFormulas":true,"rfidRidershipEnabled":true,"contractorBrand":"durham"}')
) AS v (profile_key, display_name, vendor_type, contractor_brand, direction, schedule_cron, options_json)
WHERE NOT EXISTS (
    SELECT 1
    FROM dbo.transport_sync_profiles AS p
    WHERE p.profile_key COLLATE DATABASE_DEFAULT = v.profile_key COLLATE DATABASE_DEFAULT
);
GO

-- ---- B. Expand dbo.student_transport_profiles for alternate AM/PM daycare & split-custody --------------

ALTER TABLE dbo.student_transport_profiles ADD
    alt_am_address_line1 NVARCHAR(200) NULL,
    alt_am_city          NVARCHAR(80)  NULL,
    alt_am_postal_code   NVARCHAR(20)  NULL,
    alt_am_days_mask     TINYINT       NOT NULL CONSTRAINT df_stp_alt_am_days DEFAULT 0,
    alt_pm_address_line1 NVARCHAR(200) NULL,
    alt_pm_city          NVARCHAR(80)  NULL,
    alt_pm_postal_code   NVARCHAR(20)  NULL,
    alt_pm_days_mask     TINYINT       NOT NULL CONSTRAINT df_stp_alt_pm_days DEFAULT 0,
    alt_caregiver_name   NVARCHAR(120) NULL,
    alt_caregiver_phone  NVARCHAR(32)  NULL;
GO

ALTER TABLE dbo.student_transport_profiles ADD
    CONSTRAINT ck_stp_alt_am_days CHECK (alt_am_days_mask BETWEEN 0 AND 31),
    CONSTRAINT ck_stp_alt_pm_days CHECK (alt_pm_days_mask BETWEEN 0 AND 31);
GO

-- ---- C. Append-only dbo.transport_ridership_scans (Zonar Z-Pass / Tyler Drive / FirstView RFID) --------

CREATE TABLE dbo.transport_ridership_scans (
    id                BIGINT IDENTITY(1,1) NOT NULL CONSTRAINT pk_transport_ridership_scans PRIMARY KEY,
    profile_id        BIGINT               NULL,
    student_id        BIGINT               NOT NULL,
    school_id         BIGINT               NULL,
    route_id          BIGINT               NULL,
    event_type        NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    leg_type          NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_trs_leg DEFAULT N'am',
    bus_number        NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NULL,
    route_code        NVARCHAR(40)         COLLATE Latin1_General_100_CI_AS NULL,
    stop_description  NVARCHAR(200)        NULL,
    source_vendor     NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    external_event_id NVARCHAR(120)        COLLATE Latin1_General_100_CI_AS NULL,
    scanned_at        DATETIME2(3)         NOT NULL,
    received_at       DATETIME2(3)         NOT NULL CONSTRAINT df_trs_received DEFAULT SYSUTCDATETIME(),
    CONSTRAINT fk_trs_profile FOREIGN KEY (profile_id)
        REFERENCES dbo.transport_sync_profiles (id) ON DELETE NO ACTION,
    CONSTRAINT fk_trs_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_trs_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_trs_route FOREIGN KEY (route_id)
        REFERENCES dbo.transport_routes (id) ON DELETE NO ACTION,
    CONSTRAINT ck_trs_event_type CHECK (event_type IN (N'boarded', N'exited')),
    CONSTRAINT ck_trs_leg_type CHECK (leg_type IN (N'am', N'pm', N'shuttle')),
    CONSTRAINT ck_trs_source_vendor CHECK (source_vendor IN (
        N'zonar', N'tyler_drive', N'firstview', N'durham', N'trinity', N'generic'
    ))
);

CREATE UNIQUE INDEX ux_transport_ridership_scans_ext
    ON dbo.transport_ridership_scans (source_vendor, external_event_id)
    WHERE external_event_id IS NOT NULL;

CREATE INDEX ix_transport_ridership_scans_student_date
    ON dbo.transport_ridership_scans (student_id, scanned_at DESC);

CREATE INDEX ix_transport_ridership_scans_school_date
    ON dbo.transport_ridership_scans (school_id, scanned_at DESC);
GO

-- ---- D. Append-only immutability trigger (THROW 51026) -------------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_transport_ridership_scans_immutable
ON dbo.transport_ridership_scans
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    THROW 51026, N'dbo.transport_ridership_scans is append-only.', 1;
END;
GO

-- ---- E. Explicit sis_query Denial ----------------------------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.transport_ridership_scans TO sis_query;
GO
