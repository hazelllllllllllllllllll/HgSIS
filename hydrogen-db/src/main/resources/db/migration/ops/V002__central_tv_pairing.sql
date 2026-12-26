-- Ops database V002: Central Multi-District / Multi-School TV Signage Device Pairing.
--
-- Enables zero-URL fleet TV pairing across every district and school served by this deployment:
--   1. Any TV app or TV browser calls POST /api/v1/tv/pair/start with no district Host header.
--   2. Central ops stores an ephemeral 15-minute pairing session (pairing_code_hash + poll_secret_hash).
--   3. A signed-in admin in any district claims the 6-character code from Kiosks + TV Signage,
--      binding the TV to their district base URL, school, station, and a fresh device token.
--   4. The TV's next POST /api/v1/tv/pair/poll receives the one-time handoff payload, wipes
--      handoff_device_token immediately, and begins playing signage directly against its district SIS.
--
-- Zero student PII or signage content is ever stored in ops.

IF OBJECT_ID(N'dbo.tv_pairing_sessions', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.tv_pairing_sessions (
        id                        BIGINT IDENTITY(1,1) NOT NULL,
        pairing_code_hash         CHAR(64)             NOT NULL,
        poll_secret_hash          CHAR(64)             NOT NULL,
        device_label              NVARCHAR(120)        NULL,
        device_platform           NVARCHAR(40)         NULL,
        status                    NVARCHAR(16)         NOT NULL
                                  CONSTRAINT df_tv_pair_status DEFAULT N'pending',
        claimed_district_slug     NVARCHAR(63)         NULL,
        claimed_district_name     NVARCHAR(160)        NULL,
        claimed_district_base_url NVARCHAR(300)        NULL,
        claimed_school_id         BIGINT               NULL,
        claimed_school_name       NVARCHAR(160)        NULL,
        claimed_station_id        BIGINT               NULL,
        claimed_by_user_id        BIGINT               NULL,
        handoff_device_token      NVARCHAR(200)        NULL,
        expires_at                DATETIME2(3)         NOT NULL,
        claimed_at                DATETIME2(3)         NULL,
        delivered_at              DATETIME2(3)         NULL,
        client_ip                 NVARCHAR(64)         NULL,
        created_at                DATETIME2(3)         NOT NULL
                                  CONSTRAINT df_tv_pair_created DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_tv_pairing_sessions PRIMARY KEY (id),
        CONSTRAINT ck_tv_pair_status CHECK (status IN (N'pending', N'claimed', N'delivered', N'expired'))
    );
END;

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_tv_pairing_sessions_code_hash'
      AND object_id = OBJECT_ID(N'dbo.tv_pairing_sessions')
)
BEGIN
    CREATE UNIQUE INDEX ux_tv_pairing_sessions_code_hash
        ON dbo.tv_pairing_sessions (pairing_code_hash);
END;

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_tv_pairing_sessions_poll_hash'
      AND object_id = OBJECT_ID(N'dbo.tv_pairing_sessions')
)
BEGIN
    CREATE UNIQUE INDEX ux_tv_pairing_sessions_poll_hash
        ON dbo.tv_pairing_sessions (poll_secret_hash);
END;

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_tv_pairing_sessions_status_expires'
      AND object_id = OBJECT_ID(N'dbo.tv_pairing_sessions')
)
BEGIN
    CREATE INDEX ix_tv_pairing_sessions_status_expires
        ON dbo.tv_pairing_sessions (status, expires_at);
END;
