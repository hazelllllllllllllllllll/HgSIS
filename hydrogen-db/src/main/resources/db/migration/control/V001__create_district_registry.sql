-- Control database (multi mode only): the registry of districts and the hostnames that route to them.
-- Slugs and hostnames use an explicit case-insensitive collation so uniqueness does not depend on the
-- database default.

CREATE TABLE dbo.districts (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    slug                NVARCHAR(63)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    display_name        NVARCHAR(200)  NOT NULL,
    jdbc_url            NVARCHAR(2000) NOT NULL,
    replica_jdbc_url    NVARCHAR(2000) NULL,
    username            NVARCHAR(128)  NULL,
    password            NVARCHAR(256)  NULL,
    sis_query_username  NVARCHAR(128)  NULL,
    sis_query_password  NVARCHAR(256)  NULL,
    status              NVARCHAR(20)   NOT NULL CONSTRAINT df_districts_status DEFAULT 'active',
    created_at          DATETIME2(3)   NOT NULL CONSTRAINT df_districts_created_at DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3)   NOT NULL CONSTRAINT df_districts_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_districts PRIMARY KEY (id),
    CONSTRAINT uq_districts_slug UNIQUE (slug),
    CONSTRAINT ck_districts_status CHECK (status IN ('active', 'suspended')),
    CONSTRAINT ck_districts_slug_not_blank CHECK (LEN(LTRIM(RTRIM(slug))) > 0),
    CONSTRAINT ck_districts_slug_format CHECK (
        LEN(slug) BETWEEN 1 AND 63
        AND slug NOT LIKE '%[^a-z0-9-]%'
        AND slug NOT LIKE '-%'
        AND slug NOT LIKE '%-'
        AND slug = LOWER(slug) COLLATE Latin1_General_100_BIN2
    ),
    CONSTRAINT ck_districts_jdbc_url_not_blank CHECK (LEN(LTRIM(RTRIM(jdbc_url))) > 0)
);

-- A hostname is the primary key, so it can never route to two districts.
CREATE TABLE dbo.district_hostnames (
    hostname     NVARCHAR(253) COLLATE Latin1_General_100_CI_AS NOT NULL,
    district_id  BIGINT        NOT NULL,
    CONSTRAINT pk_district_hostnames PRIMARY KEY (hostname),
    CONSTRAINT fk_district_hostnames_district FOREIGN KEY (district_id)
        REFERENCES dbo.districts (id) ON DELETE CASCADE
);

CREATE INDEX ix_district_hostnames_district_id ON dbo.district_hostnames (district_id);
