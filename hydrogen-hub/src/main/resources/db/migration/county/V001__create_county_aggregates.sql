-- County Hub aggregate-only database (hydrogen_county).
-- Stores district-level totals, time series, and operational alerts only.
-- Individual learner, household, and personnel records are strictly excluded from this schema.

CREATE TABLE dbo.county_districts (
    slug              NVARCHAR(63)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    display_name      NVARCHAR(200)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    district_code     NVARCHAR(32)   NOT NULL,
    active            BIT            NOT NULL CONSTRAINT df_county_districts_active DEFAULT 1,
    last_snapshot_at  DATETIME2(3)   NULL,
    CONSTRAINT pk_county_districts PRIMARY KEY (slug),
    CONSTRAINT uq_county_districts_code UNIQUE (district_code),
    CONSTRAINT ck_county_districts_slug_format CHECK (
        LEN(slug) BETWEEN 1 AND 63
        AND slug NOT LIKE '%[^a-z0-9-]%'
        AND slug NOT LIKE '-%'
        AND slug NOT LIKE '%-'
        AND slug = LOWER(slug) COLLATE Latin1_General_100_BIN2
    ),
    CONSTRAINT ck_county_districts_display_name_not_blank CHECK (LEN(LTRIM(RTRIM(display_name))) > 0),
    CONSTRAINT ck_county_districts_code_not_blank CHECK (LEN(LTRIM(RTRIM(district_code))) > 0)
);

CREATE TABLE dbo.county_snapshots (
    id                         BIGINT       IDENTITY(1,1) NOT NULL,
    district_slug              NVARCHAR(63) COLLATE Latin1_General_100_CI_AS NOT NULL,
    school_year                NVARCHAR(16) NOT NULL,
    snapshot_date              DATE         NOT NULL,
    total_enrollment           INT          NULL,
    attendance_rate_bps        INT          NULL,
    chronic_absent_count       INT          NULL,
    chronic_absent_suppressed  BIT          NOT NULL CONSTRAINT df_county_snapshots_chronic_suppressed DEFAULT 0,
    graduation_cohort_count    INT          NULL,
    graduation_rate_bps        INT          NULL,
    created_at                 DATETIME2(3) NOT NULL CONSTRAINT df_county_snapshots_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_county_snapshots PRIMARY KEY (id),
    CONSTRAINT fk_county_snapshots_district FOREIGN KEY (district_slug)
        REFERENCES dbo.county_districts (slug) ON DELETE NO ACTION,
    CONSTRAINT uq_county_snapshots_district_year_date UNIQUE (district_slug, school_year, snapshot_date),
    CONSTRAINT ck_county_snapshots_school_year_not_blank CHECK (LEN(LTRIM(RTRIM(school_year))) > 0),
    CONSTRAINT ck_county_snapshots_enrollment_non_negative CHECK (total_enrollment IS NULL OR total_enrollment >= 0),
    CONSTRAINT ck_county_snapshots_attendance_bps_range CHECK (attendance_rate_bps IS NULL OR attendance_rate_bps BETWEEN 0 AND 10000),
    CONSTRAINT ck_county_snapshots_chronic_non_negative CHECK (chronic_absent_count IS NULL OR chronic_absent_count >= 0),
    CONSTRAINT ck_county_snapshots_chronic_suppressed_null CHECK (chronic_absent_suppressed = 0 OR chronic_absent_count IS NULL),
    CONSTRAINT ck_county_snapshots_graduation_cohort_non_negative CHECK (graduation_cohort_count IS NULL OR graduation_cohort_count >= 0),
    CONSTRAINT ck_county_snapshots_graduation_bps_range CHECK (graduation_rate_bps IS NULL OR graduation_rate_bps BETWEEN 0 AND 10000)
);

CREATE INDEX ix_county_snapshots_date_district
    ON dbo.county_snapshots (snapshot_date DESC, district_slug);

CREATE TABLE dbo.county_metric_series (
    id             BIGINT       IDENTITY(1,1) NOT NULL,
    district_slug  NVARCHAR(63) COLLATE Latin1_General_100_CI_AS NOT NULL,
    metric_key     NVARCHAR(64) NOT NULL,
    subgroup_key   NVARCHAR(64) NOT NULL,
    period_date    DATE         NOT NULL,
    numerator      INT          NULL,
    denominator    INT          NULL,
    suppressed     BIT          NOT NULL CONSTRAINT df_county_metric_series_suppressed DEFAULT 0,
    created_at     DATETIME2(3) NOT NULL CONSTRAINT df_county_metric_series_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_county_metric_series PRIMARY KEY (id),
    CONSTRAINT fk_county_metric_series_district FOREIGN KEY (district_slug)
        REFERENCES dbo.county_districts (slug) ON DELETE NO ACTION,
    CONSTRAINT uq_county_metric_series_key UNIQUE (district_slug, metric_key, subgroup_key, period_date),
    CONSTRAINT ck_county_metric_series_metric_not_blank CHECK (LEN(LTRIM(RTRIM(metric_key))) > 0),
    CONSTRAINT ck_county_metric_series_subgroup_not_blank CHECK (LEN(LTRIM(RTRIM(subgroup_key))) > 0),
    CONSTRAINT ck_county_metric_series_numerator_non_negative CHECK (numerator IS NULL OR numerator >= 0),
    CONSTRAINT ck_county_metric_series_denominator_non_negative CHECK (denominator IS NULL OR denominator >= 0),
    CONSTRAINT ck_county_metric_series_num_le_den CHECK (numerator IS NULL OR denominator IS NULL OR numerator <= denominator),
    CONSTRAINT ck_county_metric_series_suppressed_null CHECK (suppressed = 0 OR (numerator IS NULL AND denominator IS NULL))
);

CREATE INDEX ix_county_metric_series_lookup
    ON dbo.county_metric_series (metric_key, period_date DESC, district_slug);

CREATE TABLE dbo.county_alerts (
    id               BIGINT        IDENTITY(1,1) NOT NULL,
    district_slug    NVARCHAR(63)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    severity         NVARCHAR(16)  NOT NULL,
    category         NVARCHAR(64)  NOT NULL,
    summary_text     NVARCHAR(500) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    created_at       DATETIME2(3)  NOT NULL CONSTRAINT df_county_alerts_created_at DEFAULT SYSUTCDATETIME(),
    acknowledged_at  DATETIME2(3)  NULL,
    CONSTRAINT pk_county_alerts PRIMARY KEY (id),
    CONSTRAINT fk_county_alerts_district FOREIGN KEY (district_slug)
        REFERENCES dbo.county_districts (slug) ON DELETE NO ACTION,
    CONSTRAINT ck_county_alerts_severity CHECK (severity IN ('info', 'warning', 'critical')),
    CONSTRAINT ck_county_alerts_category_not_blank CHECK (LEN(LTRIM(RTRIM(category))) > 0),
    CONSTRAINT ck_county_alerts_summary_not_blank CHECK (LEN(LTRIM(RTRIM(summary_text))) > 0)
);

CREATE INDEX ix_county_alerts_unacknowledged
    ON dbo.county_alerts (district_slug, created_at DESC)
    WHERE acknowledged_at IS NULL;
