-- ============================================================================
-- V096: Dedicated Device-Paired Kiosk Stations (/kiosk/** & /district/kiosks)
--   * Stores persistent paired kiosk station records with SHA-256 hashed
--     one-time pairing codes (15-min TTL), SHA-256 hashed HttpOnly device
--     tokens, optional salted exit PIN hashes, lock/revoke lifecycle, and
--     authorizing admin provenance for FERPA audit attribution.
--   * Dual-seeds permission district.kiosks_manage (sort_order 3240) into
--     both dbo.permissions and dbo.role_permissions using COLLATE DATABASE_DEFAULT.
-- ============================================================================

IF OBJECT_ID(N'dbo.kiosk_stations', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.kiosk_stations (
        id                      BIGINT          IDENTITY(1,1) NOT NULL PRIMARY KEY,
        school_id               BIGINT          NOT NULL REFERENCES dbo.schools(id),
        station_name            NVARCHAR(120)   NOT NULL,
        kiosk_mode              NVARCHAR(32)    NOT NULL,
        room_label              NVARCHAR(40)    NULL,
        device_token_hash       CHAR(64)        NULL,
        pairing_code_hash       CHAR(64)        NULL,
        pairing_code_expires_at DATETIME2(3)    NULL,
        exit_pin_salt           CHAR(32)        NULL,
        exit_pin_hash           CHAR(64)        NULL,
        status                  NVARCHAR(16)    NOT NULL CONSTRAINT df_kiosk_stations_status DEFAULT (N'pending'),
        paired_at               DATETIME2(3)    NULL,
        last_seen_at            DATETIME2(3)    NULL,
        last_seen_ip            NVARCHAR(64)    NULL,
        created_by_user_id      BIGINT          NOT NULL REFERENCES dbo.users(id),
        created_at              DATETIME2(3)    NOT NULL CONSTRAINT df_kiosk_stations_created_at DEFAULT (SYSUTCDATETIME()),
        revoked_at              DATETIME2(3)    NULL,
        revoked_by_user_id      BIGINT          NULL REFERENCES dbo.users(id),
        CONSTRAINT ck_kiosk_stations_mode CHECK (
            kiosk_mode IN (N'visitors', N'hall_pass', N'dismissal', N'sub_pass', N'cafeteria_pos', N'assets_scan')
        ),
        CONSTRAINT ck_kiosk_stations_status CHECK (
            status IN (N'pending', N'paired', N'locked', N'revoked')
        )
    );
END;

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_kiosk_stations_device_token_hash'
      AND object_id = OBJECT_ID(N'dbo.kiosk_stations')
)
BEGIN
    CREATE UNIQUE INDEX ux_kiosk_stations_device_token_hash
        ON dbo.kiosk_stations (device_token_hash)
        WHERE device_token_hash IS NOT NULL;
END;

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_kiosk_stations_school_status'
      AND object_id = OBJECT_ID(N'dbo.kiosk_stations')
)
BEGIN
    CREATE INDEX ix_kiosk_stations_school_status
        ON dbo.kiosk_stations (school_id, status);
END;

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_kiosk_stations_pairing_code_hash'
      AND object_id = OBJECT_ID(N'dbo.kiosk_stations')
)
BEGIN
    CREATE INDEX ix_kiosk_stations_pairing_code_hash
        ON dbo.kiosk_stations (pairing_code_hash)
        WHERE pairing_code_hash IS NOT NULL;
END;

-- Dual-seed district.kiosks_manage permission into dbo.permissions and dbo.role_permissions.
INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'district.kiosks_manage', N'district', N'Manage paired kiosk stations',
     N'Register dedicated building kiosk devices, issue 15-minute pairing codes, configure exit PINs, and remotely pause or revoke paired kiosk stations.',
     1, N'district_admin,school_admin', 3240)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1
    FROM dbo.permissions AS p
    WHERE p.permission_key COLLATE DATABASE_DEFAULT = v.permission_key COLLATE DATABASE_DEFAULT
);

UPDATE p
SET p.area = v.area,
    p.default_role_keys = v.default_role_keys,
    p.sort_order = v.sort_order,
    p.sensitive = v.sensitive
FROM dbo.permissions AS p
JOIN (VALUES
    (N'district.kiosks_manage', N'district', N'district_admin,school_admin', 3240, 1)
) AS v (permission_key, area, default_role_keys, sort_order, sensitive)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.area COLLATE DATABASE_DEFAULT <> v.area COLLATE DATABASE_DEFAULT
   OR p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT
   OR p.sort_order <> v.sort_order
   OR p.sensitive <> v.sensitive;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.permission_key COLLATE DATABASE_DEFAULT = N'district.kiosks_manage'
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
