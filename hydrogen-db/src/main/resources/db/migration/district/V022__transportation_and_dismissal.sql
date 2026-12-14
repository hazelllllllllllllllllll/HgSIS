-- District database: Transportation & Daily Dismissal (V022).
--
-- Unified upfront schema for Phase 1 (effective-dated Mon-Fri AM/PM/Shuttle assignments,
-- vendor CSV sync profiles/batches, change queue, Michigan SE-4159-RL/SL count-week logs,
-- SE-4094 IEP-to-specialized-route reconciliation, Tier-3 encrypted McKinney-Vento & Foster
-- Care ledger) and Phase 2 (Daily Dismissal desk, live release board, bus passes, pre-trip
-- route-scoped driver view).
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs everywhere; DATETIME2(3) UTC timestamps.
--   * ON DELETE NO ACTION on every foreign key; exact numeric types only; no database-level RLS policies.
--   * Audit triggers into dbo.record_changes (SHA-256 hash ONLY on ciphertext columns).
--   * Explicit DENY on all dbo.transport_* and dbo.student_transport_* tables to sis_query.

-- ---- A. District module switch, permissions & built-in roles -------------------------------------------

IF NOT EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'transportation')
    INSERT INTO dbo.district_modules (module_key, enabled) VALUES (N'transportation', 1);
GO

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order) VALUES
(N'transportation.desk', N'Transportation', N'Transportation workspace', N'Open the Transportation workspace and view routes, stops, and student ridership assignments within reach.', 0, N'district_admin,school_admin,registrar,transportation_coordinator,pupil_accountant', 700),
(N'transportation.manage_routes', N'Transportation', N'Manage routes and stops', N'Create, edit, and archive routes, stops, vehicle categories, driver or aide route assignments, and transportation settings.', 0, N'district_admin,transportation_coordinator', 710),
(N'transportation.assign_students', N'Transportation', N'Assign student transportation', N'Edit student transportation eligibility, recurring AM/PM/shuttle assignments, manual locks, bus accommodations, and change requests.', 0, N'district_admin,school_admin,registrar,transportation_coordinator', 720),
(N'transportation.sync', N'Transportation', N'Routing vendor sync', N'Configure routing vendor sync profiles, generate outbound student address exports, and preview or commit inbound route imports.', 1, N'district_admin,transportation_coordinator', 730),
(N'transportation.roster_pdf', N'Transportation', N'Driver safety roster PDFs', N'Generate and download confidential Driver Route Safety Roster PDFs with Tier-1 safety chips and authorized pickup names.', 1, N'district_admin,school_admin,transportation_coordinator', 740),
(N'transportation.delay_alerts', N'Transportation', N'Bus delay alerts', N'Send route-scoped multilingual Bus Delay or Cancellation broadcasts to active route riders without broad outreach permissions.', 1, N'district_admin,school_admin,transportation_coordinator', 750),
(N'transportation.dismissal_desk', N'Transportation', N'Daily dismissal desk', N'Open the Daily Dismissal desk, view the live building dismissal board, approve or deny same-day exceptions, and print Single-Day Bus Passes.', 0, N'district_admin,school_admin,registrar,attendance_clerk,transportation_coordinator', 760),
(N'transportation.dismissal_override_cutoff', N'Transportation', N'Override dismissal cutoff', N'Approve or enter same-day dismissal exceptions after the building cutoff time.', 1, N'district_admin,school_admin,registrar,attendance_clerk', 770),
(N'transportation.compliance', N'Transportation', N'Transportation compliance (SE-4159 / SE-4094)', N'Enter and certify SE-4159 Fall Count Week morning ridership logs and inspect SE-4094 IEP-to-Specialized-Route reconciliation.', 0, N'district_admin,transportation_coordinator,pupil_accountant,sped_director', 780),
(N'transportation.confidential_eligible', N'Transportation', N'Confidential McKinney-Vento & Foster Care transport', N'Tier-3 access: view, manage, and decrypt McKinney-Vento and Foster Care school-of-origin transportation arrangements.', 1, N'district_admin,transportation_coordinator', 790),
(N'transportation.driver_roster', N'Transportation', N'Pre-trip driver route roster', N'Pre-trip depot view scoped strictly to routes assigned to the signed-in driver or aide.', 0, N'bus_driver', 800),
(N'todos.transport_changes_pending', N'To-Dos', N'Receives "Transportation changes pending"', N'Alerts staff to unreviewed address edits, enrollment changes, IEP transport updates, and alternate-stop requests.', 0, N'transportation_coordinator,district_admin', 810),
(N'todos.transport_dismissal_pending', N'To-Dos', N'Receives "Dismissal requests pending"', N'Alerts building staff to pending same-day dismissal requests approaching cutoff.', 0, N'attendance_clerk,registrar,school_admin', 820),
(N'todos.transport_compliance_due', N'To-Dos', N'Receives "Transportation compliance due"', N'Alerts staff to incomplete SE-4159 Count Week logs, failed vendor sync batches, or SE-4094 specialized route mismatches.', 0, N'transportation_coordinator,pupil_accountant,sped_director', 830);

INSERT INTO dbo.roles (role_key, name, built_in, reach, scope_rule, assignable_by) VALUES
(N'transportation_coordinator', N'Transportation coordinator', 1, N'open_enrollments', N'either', N'district_admins'),
(N'bus_driver',                 N'Bus driver',                 1, N'none',             N'either', N'district_admins');

-- Grant new transportation & transportation-todo permissions to built-in roles.
INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r ON r.role_key = LTRIM(RTRIM(d.value))
WHERE (p.permission_key LIKE N'transportation.%' OR p.permission_key LIKE N'todos.transport_%')
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions rp WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );

-- Grant existing baseline operational permissions to transportation_coordinator (NOT bus_driver).
UPDATE dbo.permissions
SET default_role_keys = default_role_keys + N',transportation_coordinator'
WHERE permission_key IN (N'students.menu', N'health.view_safety_alerts', N'data.query')
  AND default_role_keys NOT LIKE N'%transportation_coordinator%';

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.roles AS r
JOIN dbo.permissions AS p ON p.permission_key IN (N'students.menu', N'health.view_safety_alerts', N'data.query')
WHERE r.role_key = N'transportation_coordinator'
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions rp WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );
GO

-- ---- B. Expand-only alterations to existing tables -----------------------------------------------------

ALTER TABLE dbo.support_plans ADD
    specialized_transportation_required BIT NOT NULL CONSTRAINT df_support_plans_spec_transport DEFAULT 0;
GO

ALTER TABLE dbo.health_alerts ADD
    applies_to_transportation BIT NOT NULL CONSTRAINT df_health_alerts_applies_to_transportation DEFAULT 0;
GO

-- ---- C. 14 Transportation & Daily Dismissal Tables (NO ACTION FKs, exact numeric types) ---------------

-- 1. Routing vendor sync profiles (defined first so district settings and batches can reference it).
CREATE TABLE dbo.transport_sync_profiles (
    id                             BIGINT IDENTITY(1,1) NOT NULL,
    profile_key                    NVARCHAR(60)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    display_name                   NVARCHAR(120) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    vendor_type                    NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    direction                      NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_transport_sp_dir DEFAULT N'bidirectional',
    column_mapping_json            NVARCHAR(MAX) NOT NULL CONSTRAINT df_transport_sp_colmap DEFAULT N'{}',
    options_json                   NVARCHAR(MAX) NOT NULL CONSTRAINT df_transport_sp_opts DEFAULT N'{}',
    transport_provider_id          NVARCHAR(80)  COLLATE Latin1_General_100_CI_AS NULL,
    transport_settings_ciphertext  NVARCHAR(MAX) NULL,
    schedule_cron                  NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL,
    auto_commit_scheduled_import   BIT           NOT NULL CONSTRAINT df_transport_sp_autocommit DEFAULT 0,
    active                         BIT           NOT NULL CONSTRAINT df_transport_sp_active DEFAULT 1,
    row_version                    ROWVERSION    NOT NULL,
    created_at                     DATETIME2(3)  NOT NULL CONSTRAINT df_transport_sp_created DEFAULT SYSUTCDATETIME(),
    updated_at                     DATETIME2(3)  NOT NULL CONSTRAINT df_transport_sp_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_transport_sync_profiles PRIMARY KEY (id),
    CONSTRAINT uq_transport_sync_profiles_key UNIQUE (profile_key),
    CONSTRAINT ck_transport_sp_vendor CHECK (vendor_type IN (
        N'traversa', N'polyplot', N'transfinder', N'versatrans', N'generic_csv', N'generic'
    )),
    CONSTRAINT ck_transport_sp_dir CHECK (direction IN (N'export', N'import', N'bidirectional')),
    CONSTRAINT ck_transport_sp_colmap_json CHECK (ISJSON(column_mapping_json) = 1),
    CONSTRAINT ck_transport_sp_opts_json CHECK (ISJSON(options_json) = 1)
);

-- Seed built-in vendor sync profiles idempotently.
INSERT INTO dbo.transport_sync_profiles (profile_key, display_name, vendor_type, direction, options_json)
SELECT v.profile_key, v.display_name, v.vendor_type, v.direction, v.options_json
FROM (VALUES
    (N'traversa-v1',       N'Tyler Traversa (CSV)',        N'traversa',    N'bidirectional', N'{"normalizeAddresses":true,"escapeFormulas":true,"headerless":false}'),
    (N'polyplot-wayne-v1', N'Wayne RESA Polyplot (CSV)',   N'polyplot',    N'bidirectional', N'{"normalizeAddresses":true,"escapeFormulas":true,"splitStreetParts":true}'),
    (N'transfinder-v1',    N'Transfinder (CSV)',           N'transfinder', N'bidirectional', N'{"normalizeAddresses":true,"escapeFormulas":true}'),
    (N'versatrans-v1',     N'Versatrans RP (CSV)',         N'versatrans',  N'bidirectional', N'{"normalizeAddresses":true,"escapeFormulas":true}'),
    (N'generic-v1',        N'Generic Routing CSV',         N'generic_csv', N'bidirectional', N'{"normalizeAddresses":true,"escapeFormulas":true}')
) AS v (profile_key, display_name, vendor_type, direction, options_json)
WHERE NOT EXISTS (SELECT 1 FROM dbo.transport_sync_profiles p WHERE p.profile_key = v.profile_key);

-- 2. Single-row district transportation settings (id = 1).
CREATE TABLE dbo.transport_district_settings (
    id                                   TINYINT      NOT NULL CONSTRAINT df_transport_ds_id DEFAULT 1,
    default_dismissal_cutoff_time        TIME(0)      NOT NULL CONSTRAINT df_transport_ds_cutoff DEFAULT '13:30:00',
    allow_portal_dismissal_changes       BIT          NOT NULL CONSTRAINT df_transport_ds_portal DEFAULT 1,
    auto_approve_non_bus_portal_changes  BIT          NOT NULL CONSTRAINT df_transport_ds_auto DEFAULT 0,
    default_export_profile_id            BIGINT       NULL,
    enable_bus_driver_portal             BIT          NOT NULL CONSTRAINT df_transport_ds_driver DEFAULT 0,
    se4159_retention_years               TINYINT      NOT NULL CONSTRAINT df_transport_ds_ret DEFAULT 3,
    updated_by_user_id                   BIGINT       NULL,
    row_version                          ROWVERSION   NOT NULL,
    updated_at                           DATETIME2(3) NOT NULL CONSTRAINT df_transport_ds_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_transport_district_settings PRIMARY KEY (id),
    CONSTRAINT ck_transport_ds_singleton CHECK (id = 1),
    CONSTRAINT ck_transport_ds_retention CHECK (se4159_retention_years BETWEEN 1 AND 10),
    CONSTRAINT fk_transport_ds_profile FOREIGN KEY (default_export_profile_id) REFERENCES dbo.transport_sync_profiles (id) ON DELETE NO ACTION,
    CONSTRAINT fk_transport_ds_user FOREIGN KEY (updated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION
);

INSERT INTO dbo.transport_district_settings (id) VALUES (1);

-- 3. Per-school dismissal & carline settings.
CREATE TABLE dbo.transport_school_settings (
    id                                   BIGINT IDENTITY(1,1) NOT NULL,
    school_id                            BIGINT       NOT NULL,
    dismissal_cutoff_time                TIME(0)      NULL,
    allow_portal_dismissal_changes       BIT          NULL,
    auto_approve_non_bus_portal_changes  BIT          NULL,
    release_bell_time                    TIME(0)      NULL,
    carline_tags_enabled                 BIT          NOT NULL CONSTRAINT df_transport_ss_carline DEFAULT 1,
    aftercare_label                      NVARCHAR(80) NOT NULL CONSTRAINT df_transport_ss_aftercare DEFAULT N'Aftercare',
    desk_phone_override                  NVARCHAR(30) NULL,
    updated_by_user_id                   BIGINT       NULL,
    row_version                          ROWVERSION   NOT NULL,
    created_at                           DATETIME2(3) NOT NULL CONSTRAINT df_transport_ss_created DEFAULT SYSUTCDATETIME(),
    updated_at                           DATETIME2(3) NOT NULL CONSTRAINT df_transport_ss_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_transport_school_settings PRIMARY KEY (id),
    CONSTRAINT uq_transport_school_settings_school UNIQUE (school_id),
    CONSTRAINT fk_transport_ss_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_transport_ss_user FOREIGN KEY (updated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION
);

-- 4. Route & run catalog.
CREATE TABLE dbo.transport_routes (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    school_year_id       BIGINT        NOT NULL,
    school_id            BIGINT        NULL,
    route_code           NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    route_name           NVARCHAR(120) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    bus_number           NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NULL,
    leg_type             NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    vehicle_category     NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_transport_routes_vcat DEFAULT N'regular_vocational',
    capacity             SMALLINT      NULL,
    driver_user_id       BIGINT        NULL,
    driver_display_name  NVARCHAR(120) COLLATE Latin1_General_100_CI_AI_SC NULL,
    contractor_name      NVARCHAR(120) COLLATE Latin1_General_100_CI_AI_SC NULL,
    external_vendor_key  NVARCHAR(100) COLLATE Latin1_General_100_CI_AS NULL,
    active               BIT           NOT NULL CONSTRAINT df_transport_routes_active DEFAULT 1,
    row_version          ROWVERSION    NOT NULL,
    created_at           DATETIME2(3)  NOT NULL CONSTRAINT df_transport_routes_created DEFAULT SYSUTCDATETIME(),
    updated_at           DATETIME2(3)  NOT NULL CONSTRAINT df_transport_routes_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_transport_routes PRIMARY KEY (id),
    CONSTRAINT uq_transport_routes_year_code_leg UNIQUE (school_year_id, route_code, leg_type),
    CONSTRAINT fk_transport_routes_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_transport_routes_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_transport_routes_driver FOREIGN KEY (driver_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_transport_routes_leg CHECK (leg_type IN (N'am', N'pm', N'midday_shuttle', N'late_bus')),
    CONSTRAINT ck_transport_routes_vcat CHECK (vehicle_category IN (N'regular_vocational', N'specialized_se', N'van_alternate')),
    CONSTRAINT ck_transport_routes_cap CHECK (capacity IS NULL OR capacity BETWEEN 1 AND 120)
);

CREATE INDEX ix_transport_routes_year_school
    ON dbo.transport_routes (school_year_id, school_id, active)
    INCLUDE (route_code, route_name, bus_number, leg_type, vehicle_category, capacity);

-- 5. Ordered stops on a route.
CREATE TABLE dbo.transport_stops (
    id              BIGINT IDENTITY(1,1) NOT NULL,
    route_id        BIGINT        NOT NULL,
    stop_code       NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NULL,
    stop_sequence   SMALLINT      NOT NULL,
    description     NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    street_address  NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NULL,
    scheduled_time  TIME(0)       NULL,
    is_curb_to_curb BIT           NOT NULL CONSTRAINT df_transport_stops_curb DEFAULT 0,
    active          BIT           NOT NULL CONSTRAINT df_transport_stops_active DEFAULT 1,
    created_at      DATETIME2(3)  NOT NULL CONSTRAINT df_transport_stops_created DEFAULT SYSUTCDATETIME(),
    updated_at      DATETIME2(3)  NOT NULL CONSTRAINT df_transport_stops_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_transport_stops PRIMARY KEY (id),
    CONSTRAINT fk_transport_stops_route FOREIGN KEY (route_id) REFERENCES dbo.transport_routes (id) ON DELETE NO ACTION,
    CONSTRAINT ck_transport_stops_seq CHECK (stop_sequence >= 1)
);

CREATE UNIQUE INDEX ux_transport_stops_route_seq
    ON dbo.transport_stops (route_id, stop_sequence) WHERE active = 1;
CREATE INDEX ix_transport_stops_route ON dbo.transport_stops (route_id, active, stop_sequence);

-- 6. Route-to-staff assignments driving bus_driver reach.
CREATE TABLE dbo.transport_route_staff (
    id          BIGINT IDENTITY(1,1) NOT NULL,
    route_id    BIGINT       NOT NULL,
    user_id     BIGINT       NOT NULL,
    staff_role  NVARCHAR(24) COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_transport_rs_role DEFAULT N'driver',
    starts_on   DATE         NOT NULL CONSTRAINT df_transport_rs_starts DEFAULT CAST(SYSUTCDATETIME() AS DATE),
    ends_on     DATE         NULL,
    active      BIT          NOT NULL CONSTRAINT df_transport_rs_active DEFAULT 1,
    created_at  DATETIME2(3) NOT NULL CONSTRAINT df_transport_rs_created DEFAULT SYSUTCDATETIME(),
    updated_at  DATETIME2(3) NOT NULL CONSTRAINT df_transport_rs_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_transport_route_staff PRIMARY KEY (id),
    CONSTRAINT fk_transport_rs_route FOREIGN KEY (route_id) REFERENCES dbo.transport_routes (id) ON DELETE NO ACTION,
    CONSTRAINT fk_transport_rs_user FOREIGN KEY (user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_transport_rs_role CHECK (staff_role IN (N'driver', N'aide', N'sub_driver')),
    CONSTRAINT ck_transport_rs_dates CHECK (ends_on IS NULL OR ends_on >= starts_on)
);

CREATE INDEX ix_transport_route_staff_user
    ON dbo.transport_route_staff (user_id, active, route_id) INCLUDE (starts_on, ends_on, staff_role);

-- 7. Per-student per-year operational transportation profile (NEVER holds McKinney-Vento or Foster Care status).
CREATE TABLE dbo.student_transport_profiles (
    id                        BIGINT IDENTITY(1,1) NOT NULL,
    student_id                BIGINT         NOT NULL,
    school_year_id            BIGINT         NOT NULL,
    eligibility_status        NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_stp_elig DEFAULT N'eligible',
    default_am_mode           NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_stp_am_mode DEFAULT N'bus',
    default_pm_mode           NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_stp_pm_mode DEFAULT N'bus',
    carline_tag_code          NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NULL,
    hand_to_hand_required     BIT            NOT NULL CONSTRAINT df_stp_h2h DEFAULT 0,
    accommodation_flags_json  NVARCHAR(1000) NOT NULL CONSTRAINT df_stp_accomm DEFAULT N'[]',
    alt_pickup_address_json   NVARCHAR(1000) NULL,
    alt_dropoff_address_json  NVARCHAR(1000) NULL,
    manual_lock               BIT            NOT NULL CONSTRAINT df_stp_lock DEFAULT 0,
    notes                     NVARCHAR(1000) NULL,
    row_version               ROWVERSION     NOT NULL,
    created_at                DATETIME2(3)   NOT NULL CONSTRAINT df_stp_created DEFAULT SYSUTCDATETIME(),
    updated_at                DATETIME2(3)   NOT NULL CONSTRAINT df_stp_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_transport_profiles PRIMARY KEY (id),
    CONSTRAINT uq_student_transport_profiles UNIQUE (student_id, school_year_id),
    CONSTRAINT fk_stp_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_stp_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT ck_stp_elig CHECK (eligibility_status IN (
        N'eligible', N'walk_zone', N'school_of_choice_ineligible',
        N'parent_opt_out', N'iep_mandated', N'cte_shuttle', N'pending_review'
    )),
    CONSTRAINT ck_stp_am_mode CHECK (default_am_mode IN (
        N'bus', N'carline', N'walker', N'parent_pickup', N'aftercare', N'student_driver', N'other'
    )),
    CONSTRAINT ck_stp_pm_mode CHECK (default_pm_mode IN (
        N'bus', N'carline', N'walker', N'parent_pickup', N'aftercare', N'student_driver', N'other'
    )),
    CONSTRAINT ck_stp_accomm_json CHECK (ISJSON(accommodation_flags_json) = 1),
    CONSTRAINT ck_stp_alt_pu_json CHECK (alt_pickup_address_json IS NULL OR ISJSON(alt_pickup_address_json) = 1),
    CONSTRAINT ck_stp_alt_do_json CHECK (alt_dropoff_address_json IS NULL OR ISJSON(alt_dropoff_address_json) = 1)
);

-- 8. Immutable export/import vendor sync batch ledger.
CREATE TABLE dbo.transport_sync_batches (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    sync_profile_id       BIGINT        NOT NULL,
    direction             NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    status                NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    file_name             NVARCHAR(260) NOT NULL,
    sha256_hex            CHAR(64)      COLLATE Latin1_General_100_CS_AS NOT NULL,
    row_count             INT           NOT NULL CONSTRAINT df_tsb_rows DEFAULT 0,
    inserted_count        INT           NOT NULL CONSTRAINT df_tsb_ins DEFAULT 0,
    updated_count         INT           NOT NULL CONSTRAINT df_tsb_upd DEFAULT 0,
    skipped_locked_count  INT           NOT NULL CONSTRAINT df_tsb_lock DEFAULT 0,
    unmatched_count       INT           NOT NULL CONSTRAINT df_tsb_unm DEFAULT 0,
    deactivated_count     INT           NOT NULL CONSTRAINT df_tsb_deact DEFAULT 0,
    summary_json          NVARCHAR(MAX) NOT NULL CONSTRAINT df_tsb_summary DEFAULT N'{}',
    initiated_by_user_id  BIGINT        NULL,
    created_at            DATETIME2(3)  NOT NULL CONSTRAINT df_tsb_created DEFAULT SYSUTCDATETIME(),
    committed_at          DATETIME2(3)  NULL,
    CONSTRAINT pk_transport_sync_batches PRIMARY KEY (id),
    CONSTRAINT fk_tsb_profile FOREIGN KEY (sync_profile_id) REFERENCES dbo.transport_sync_profiles (id) ON DELETE NO ACTION,
    CONSTRAINT fk_tsb_user FOREIGN KEY (initiated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_tsb_dir CHECK (direction IN (N'export', N'import')),
    CONSTRAINT ck_tsb_status CHECK (status IN (N'preview', N'committed', N'failed', N'cancelled')),
    CONSTRAINT ck_tsb_summary_json CHECK (ISJSON(summary_json) = 1)
);

CREATE INDEX ix_transport_sync_batches_profile ON dbo.transport_sync_batches (sync_profile_id, created_at DESC);

-- 9. Per-row vendor sync preview & audit diff.
CREATE TABLE dbo.transport_sync_batch_rows (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    batch_id             BIGINT        NOT NULL,
    row_number           INT           NOT NULL,
    student_id           BIGINT        NULL,
    external_student_id  NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL,
    action               NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    diff_json            NVARCHAR(MAX) NULL,
    error_message        NVARCHAR(400) NULL,
    created_at           DATETIME2(3)  NOT NULL CONSTRAINT df_tsbr_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_transport_sync_batch_rows PRIMARY KEY (id),
    CONSTRAINT fk_tsbr_batch FOREIGN KEY (batch_id) REFERENCES dbo.transport_sync_batches (id) ON DELETE NO ACTION,
    CONSTRAINT fk_tsbr_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT ck_tsbr_action CHECK (action IN (
        N'insert', N'update', N'unchanged', N'skipped_locked', N'deactivated', N'unmatched', N'error'
    )),
    CONSTRAINT ck_tsbr_diff_json CHECK (diff_json IS NULL OR ISJSON(diff_json) = 1)
);

CREATE INDEX ix_transport_sync_batch_rows_batch ON dbo.transport_sync_batch_rows (batch_id, action);

-- 10. Effective-dated day-of-week student route/stop assignments (Mon=1, Tue=2, Wed=4, Thu=8, Fri=16).
CREATE TABLE dbo.student_transport_assignments (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    student_id          BIGINT       NOT NULL,
    school_year_id      BIGINT       NOT NULL,
    leg_type            NVARCHAR(24) COLLATE Latin1_General_100_CI_AS NOT NULL,
    route_id            BIGINT       NOT NULL,
    stop_id             BIGINT       NULL,
    days_mask           TINYINT      NOT NULL CONSTRAINT df_sta_days DEFAULT 31,
    effective_from      DATE         NOT NULL,
    effective_to        DATE         NULL,
    source              NVARCHAR(24) COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_sta_source DEFAULT N'manual',
    manual_lock         BIT          NOT NULL CONSTRAINT df_sta_lock DEFAULT 0,
    active              BIT          NOT NULL CONSTRAINT df_sta_active DEFAULT 1,
    last_sync_batch_id  BIGINT       NULL,
    row_version         ROWVERSION   NOT NULL,
    created_at          DATETIME2(3) NOT NULL CONSTRAINT df_sta_created DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3) NOT NULL CONSTRAINT df_sta_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_student_transport_assignments PRIMARY KEY (id),
    CONSTRAINT fk_sta_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sta_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sta_route FOREIGN KEY (route_id) REFERENCES dbo.transport_routes (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sta_stop FOREIGN KEY (stop_id) REFERENCES dbo.transport_stops (id) ON DELETE NO ACTION,
    CONSTRAINT fk_sta_batch FOREIGN KEY (last_sync_batch_id) REFERENCES dbo.transport_sync_batches (id) ON DELETE NO ACTION,
    CONSTRAINT ck_sta_leg CHECK (leg_type IN (N'am', N'pm', N'midday_shuttle', N'late_bus')),
    CONSTRAINT ck_sta_days CHECK (days_mask BETWEEN 1 AND 31),
    CONSTRAINT ck_sta_dates CHECK (effective_to IS NULL OR effective_to >= effective_from),
    CONSTRAINT ck_sta_source CHECK (source IN (N'manual', N'vendor_sync', N'portal_approved'))
);

CREATE INDEX ix_student_transport_assignments_student
    ON dbo.student_transport_assignments (student_id, school_year_id, active)
    INCLUDE (leg_type, route_id, stop_id, days_mask, effective_from, effective_to, manual_lock);
CREATE INDEX ix_student_transport_assignments_route
    ON dbo.student_transport_assignments (route_id, active)
    INCLUDE (student_id, stop_id, days_mask, effective_from, effective_to);

-- 11. Coordinator change & request queue.
CREATE TABLE dbo.transport_change_requests (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    student_id            BIGINT        NOT NULL,
    school_id             BIGINT        NOT NULL,
    school_year_id        BIGINT        NOT NULL,
    request_type          NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    source                NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    status                NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_tcr_status DEFAULT N'pending',
    payload_json          NVARCHAR(MAX) NOT NULL CONSTRAINT df_tcr_payload DEFAULT N'{}',
    submitted_by_user_id  BIGINT        NULL,
    reviewed_by_user_id   BIGINT        NULL,
    reviewed_at           DATETIME2(3)  NULL,
    resolution_note       NVARCHAR(500) NULL,
    created_at            DATETIME2(3)  NOT NULL CONSTRAINT df_tcr_created DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)  NOT NULL CONSTRAINT df_tcr_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_transport_change_requests PRIMARY KEY (id),
    CONSTRAINT fk_tcr_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_tcr_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_tcr_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_tcr_submitter FOREIGN KEY (submitted_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_tcr_reviewer FOREIGN KEY (reviewed_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_tcr_type CHECK (request_type IN (
        N'residency_changed', N'enrollment_added', N'enrollment_exited', N'school_transfer',
        N'iep_transport_changed', N'cte_shuttle_needed', N'portal_opt_in', N'portal_opt_out',
        N'portal_alternate_stop', N'staff_request'
    )),
    CONSTRAINT ck_tcr_source CHECK (source IN (N'sis_event', N'portal', N'staff')),
    CONSTRAINT ck_tcr_status CHECK (status IN (N'pending', N'in_routing', N'completed', N'denied')),
    CONSTRAINT ck_tcr_payload_json CHECK (ISJSON(payload_json) = 1)
);

CREATE INDEX ix_transport_change_requests_queue
    ON dbo.transport_change_requests (school_year_id, status, created_at) INCLUDE (school_id, student_id, request_type);

-- 12. Same-day dismissal exceptions & single-day bus passes.
CREATE TABLE dbo.transport_daily_dismissal_exceptions (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    school_id             BIGINT        NOT NULL,
    student_id            BIGINT        NOT NULL,
    exception_date        DATE          NOT NULL,
    target_mode           NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    route_id              BIGINT        NULL,
    stop_id               BIGINT        NULL,
    bus_pass_code         NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NULL,
    pickup_guardian_id    BIGINT        NULL,
    pickup_person_name    NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NULL,
    source                NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    status                NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_tdde_status DEFAULT N'pending',
    submitted_by_user_id  BIGINT        NOT NULL,
    submitted_at          DATETIME2(3)  NOT NULL CONSTRAINT df_tdde_submitted DEFAULT SYSUTCDATETIME(),
    reviewed_by_user_id   BIGINT        NULL,
    reviewed_at           DATETIME2(3)  NULL,
    after_cutoff_override BIT           NOT NULL CONSTRAINT df_tdde_override DEFAULT 0,
    reason_note           NVARCHAR(500) NULL,
    row_version           ROWVERSION    NOT NULL,
    created_at            DATETIME2(3)  NOT NULL CONSTRAINT df_tdde_created DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)  NOT NULL CONSTRAINT df_tdde_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_transport_daily_dismissal_exceptions PRIMARY KEY (id),
    CONSTRAINT fk_tdde_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_tdde_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_tdde_route FOREIGN KEY (route_id) REFERENCES dbo.transport_routes (id) ON DELETE NO ACTION,
    CONSTRAINT fk_tdde_stop FOREIGN KEY (stop_id) REFERENCES dbo.transport_stops (id) ON DELETE NO ACTION,
    CONSTRAINT fk_tdde_guardian FOREIGN KEY (pickup_guardian_id) REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
    CONSTRAINT fk_tdde_submitter FOREIGN KEY (submitted_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_tdde_reviewer FOREIGN KEY (reviewed_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_tdde_mode CHECK (target_mode IN (N'bus', N'carline', N'walker', N'aftercare', N'parent_pickup', N'other')),
    CONSTRAINT ck_tdde_source CHECK (source IN (N'staff', N'portal')),
    CONSTRAINT ck_tdde_status CHECK (status IN (N'pending', N'approved', N'denied', N'cancelled'))
);

CREATE UNIQUE INDEX ux_transport_daily_dismissal_bus_pass
    ON dbo.transport_daily_dismissal_exceptions (bus_pass_code) WHERE bus_pass_code IS NOT NULL;
CREATE INDEX ix_transport_daily_dismissal_school_date
    ON dbo.transport_daily_dismissal_exceptions (school_id, exception_date, status)
    INCLUDE (student_id, target_mode, route_id, stop_id);

-- 13. Michigan SE-4159-RL & SE-4159-SL 5-day Count Week morning ridership logs (3-year retention).
CREATE TABLE dbo.transport_count_week_logs (
    id                           BIGINT IDENTITY(1,1) NOT NULL,
    school_year_id               BIGINT        NOT NULL,
    count_window                 NVARCHAR(30)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_tcwl_win DEFAULT N'fall_october',
    route_id                     BIGINT        NOT NULL,
    log_date                     DATE          NOT NULL,
    vehicle_category             NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    start_odometer               DECIMAL(9,1)  NULL,
    end_odometer                 DECIMAL(9,1)  NULL,
    morning_rider_count          SMALLINT      NOT NULL CONSTRAINT df_tcwl_am DEFAULT 0,
    specialized_rider_count      SMALLINT      NOT NULL CONSTRAINT df_tcwl_se DEFAULT 0,
    early_childhood_rider_count  SMALLINT      NOT NULL CONSTRAINT df_tcwl_ec DEFAULT 0,
    nonpublic_rider_count        SMALLINT      NOT NULL CONSTRAINT df_tcwl_np DEFAULT 0,
    soc_rider_count              SMALLINT      NOT NULL CONSTRAINT df_tcwl_soc DEFAULT 0,
    driver_signature_name        NVARCHAR(120) COLLATE Latin1_General_100_CI_AI_SC NULL,
    status                       NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_tcwl_status DEFAULT N'draft',
    certified_by_user_id         BIGINT        NULL,
    certified_at                 DATETIME2(3)  NULL,
    retain_until_date            DATE          NULL,
    notes                        NVARCHAR(500) NULL,
    created_at                   DATETIME2(3)  NOT NULL CONSTRAINT df_tcwl_created DEFAULT SYSUTCDATETIME(),
    updated_at                   DATETIME2(3)  NOT NULL CONSTRAINT df_tcwl_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_transport_count_week_logs PRIMARY KEY (id),
    CONSTRAINT uq_transport_count_week_logs UNIQUE (school_year_id, count_window, route_id, log_date),
    CONSTRAINT fk_tcwl_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_tcwl_route FOREIGN KEY (route_id) REFERENCES dbo.transport_routes (id) ON DELETE NO ACTION,
    CONSTRAINT fk_tcwl_certifier FOREIGN KEY (certified_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_tcwl_window CHECK (count_window IN (N'fall_october', N'custom')),
    CONSTRAINT ck_tcwl_vcat CHECK (vehicle_category IN (N'regular_vocational', N'specialized_se', N'van_alternate')),
    CONSTRAINT ck_tcwl_odo CHECK (end_odometer IS NULL OR start_odometer IS NULL OR end_odometer >= start_odometer),
    CONSTRAINT ck_tcwl_counts CHECK (
        morning_rider_count >= 0 AND specialized_rider_count >= 0
        AND early_childhood_rider_count >= 0 AND nonpublic_rider_count >= 0 AND soc_rider_count >= 0
    ),
    CONSTRAINT ck_tcwl_status CHECK (status IN (N'draft', N'certified'))
);

CREATE INDEX ix_transport_count_week_logs_year
    ON dbo.transport_count_week_logs (school_year_id, count_window, route_id, log_date);

-- 14. Tier-3 Confidential McKinney-Vento & Foster Care school-of-origin ledger (AES-256-GCM ciphertext).
CREATE TABLE dbo.transport_confidential_arrangements (
    id                     BIGINT IDENTITY(1,1) NOT NULL,
    student_id             BIGINT        NOT NULL,
    school_year_id         BIGINT        NOT NULL,
    program_type           NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    school_of_origin_id    BIGINT        NOT NULL,
    origin_district_code   NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NULL,
    arrangement_type       NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    monthly_cost_estimate  DECIMAL(10,2) NULL,
    cost_share_pct         DECIMAL(5,2)  NULL,
    liaison_user_id        BIGINT        NULL,
    effective_from         DATE          NOT NULL,
    effective_to           DATE          NULL,
    status                 NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_tca_status DEFAULT N'active',
    notes_ciphertext       NVARCHAR(MAX) NULL,
    kek_version            NVARCHAR(64)  COLLATE Latin1_General_100_CS_AS NULL,
    row_version            ROWVERSION    NOT NULL,
    created_at             DATETIME2(3)  NOT NULL CONSTRAINT df_tca_created DEFAULT SYSUTCDATETIME(),
    updated_at             DATETIME2(3)  NOT NULL CONSTRAINT df_tca_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_transport_confidential_arrangements PRIMARY KEY (id),
    CONSTRAINT fk_tca_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_tca_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_tca_school FOREIGN KEY (school_of_origin_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_tca_liaison FOREIGN KEY (liaison_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_tca_program CHECK (program_type IN (N'mckinney_vento', N'foster_care')),
    CONSTRAINT ck_tca_arrangement CHECK (arrangement_type IN (
        N'district_bus', N'shared_district', N'rideshare_cab', N'parent_reimbursement', N'transit_pass'
    )),
    CONSTRAINT ck_tca_cost CHECK (monthly_cost_estimate IS NULL OR monthly_cost_estimate >= 0.00),
    CONSTRAINT ck_tca_share CHECK (cost_share_pct IS NULL OR (cost_share_pct >= 0.00 AND cost_share_pct <= 100.00)),
    CONSTRAINT ck_tca_dates CHECK (effective_to IS NULL OR effective_to >= effective_from),
    CONSTRAINT ck_tca_status CHECK (status IN (N'active', N'ended'))
);

CREATE INDEX ix_transport_confidential_student
    ON dbo.transport_confidential_arrangements (student_id, school_year_id, status);
GO

-- ---- D. Audit triggers into dbo.record_changes (SHA-256 hash ONLY on ciphertext columns) ---------------

CREATE TRIGGER dbo.trg_transport_routes_record_changes
ON dbo.transport_routes
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'transport_routes', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'route_code', CAST(d.route_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.route_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'bus_number', CAST(d.bus_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.bus_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'leg_type', CAST(d.leg_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.leg_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'vehicle_category', CAST(d.vehicle_category AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.vehicle_category AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'driver_user_id', CAST(d.driver_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.driver_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_student_transport_profiles_record_changes
ON dbo.student_transport_profiles
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_transport_profiles', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'eligibility_status', CAST(d.eligibility_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.eligibility_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'default_am_mode', CAST(d.default_am_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.default_am_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'default_pm_mode', CAST(d.default_pm_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.default_pm_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'hand_to_hand_required', CAST(d.hand_to_hand_required AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.hand_to_hand_required AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'manual_lock', CAST(d.manual_lock AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.manual_lock AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_student_transport_assignments_record_changes
ON dbo.student_transport_assignments
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_transport_assignments', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'leg_type', CAST(d.leg_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.leg_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'route_id', CAST(d.route_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.route_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'stop_id', CAST(d.stop_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.stop_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'days_mask', CAST(d.days_mask AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.days_mask AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'manual_lock', CAST(d.manual_lock AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.manual_lock AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_transport_daily_dismissal_exceptions_record_changes
ON dbo.transport_daily_dismissal_exceptions
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'transport_daily_dismissal_exceptions', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'exception_date', CAST(d.exception_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.exception_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'target_mode', CAST(d.target_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.target_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'route_id', CAST(d.route_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.route_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'bus_pass_code', CAST(d.bus_pass_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.bus_pass_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_transport_count_week_logs_record_changes
ON dbo.transport_count_week_logs
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'transport_count_week_logs', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'morning_rider_count', CAST(d.morning_rider_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.morning_rider_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'specialized_rider_count', CAST(d.specialized_rider_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.specialized_rider_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'retain_until_date', CAST(d.retain_until_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.retain_until_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Sync profile audit trigger: logs ONLY SHA-256 hash of transport_settings_ciphertext.
CREATE TRIGGER dbo.trg_transport_sync_profiles_record_changes
ON dbo.transport_sync_profiles
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'transport_sync_profiles', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'profile_key', CAST(d.profile_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.profile_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'vendor_type', CAST(d.vendor_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.vendor_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'transport_settings_ciphertext_sha256',
            CASE WHEN d.transport_settings_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.transport_settings_ciphertext), 2) END COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.transport_settings_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.transport_settings_ciphertext), 2) END COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Tier-3 confidential arrangements trigger: logs ONLY SHA-256 hash of notes_ciphertext, never plaintext or raw ciphertext.
CREATE TRIGGER dbo.trg_transport_confidential_arrangements_record_changes
ON dbo.transport_confidential_arrangements
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'transport_confidential_arrangements', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'program_type', CAST(d.program_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.program_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'arrangement_type', CAST(d.arrangement_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.arrangement_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'kek_version', CAST(d.kek_version AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.kek_version AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'notes_ciphertext_sha256',
            CASE WHEN d.notes_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.notes_ciphertext), 2) END COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.notes_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.notes_ciphertext), 2) END COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- E. Explicit DENY to sis_query on all 14 base tables -----------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.transport_sync_profiles TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.transport_district_settings TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.transport_school_settings TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.transport_routes TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.transport_stops TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.transport_route_staff TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_transport_profiles TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.transport_sync_batches TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.transport_sync_batch_rows TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_transport_assignments TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.transport_change_requests TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.transport_daily_dismissal_exceptions TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.transport_count_week_logs TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.transport_confidential_arrangements TO sis_query;
GO
