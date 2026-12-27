-- Control database (multi mode): Global Vendor District Module Entitlements (V002).
--
-- Authoritative per-district vendor licensing table managed exclusively via the central
-- Vendor Operator Licensing Console (/operator/licenses) and mirrored onto each district's
-- dbo.district_modules table so runtime checks incur zero cross-database round trips.

IF OBJECT_ID(N'dbo.district_module_entitlements', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.district_module_entitlements (
        district_id BIGINT        NOT NULL,
        module_key  NVARCHAR(60)  COLLATE Latin1_General_100_CI_AS NOT NULL,
        licensed    BIT           NOT NULL CONSTRAINT df_dme_licensed DEFAULT (0),
        bundle_key  NVARCHAR(60)  NULL,
        notes       NVARCHAR(300) NULL,
        updated_by  NVARCHAR(120) NULL,
        updated_at  DATETIME2(3)  NOT NULL CONSTRAINT df_dme_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_district_module_entitlements PRIMARY KEY (district_id, module_key),
        CONSTRAINT fk_dme_district FOREIGN KEY (district_id)
            REFERENCES dbo.districts (id) ON DELETE CASCADE,
        CONSTRAINT ck_dme_module_key_not_blank CHECK (LEN(LTRIM(RTRIM(module_key))) > 0)
    );
END
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE object_id = OBJECT_ID(N'dbo.district_module_entitlements')
      AND name = N'ix_dme_district_licensed'
)
BEGIN
    CREATE INDEX ix_dme_district_licensed
        ON dbo.district_module_entitlements (district_id, licensed);
END
GO
