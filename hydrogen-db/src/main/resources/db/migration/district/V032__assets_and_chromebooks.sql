-- District database: 1:1 Student Devices, Chromebooks, Textbooks & District Asset Tracking (V032).
--
-- Unified upfront schema for Phase 1 (asset catalog, barcode kiosk checkout/collection/loaner-swap/audit,
-- non-blocking withdrawal & transfer equipment guard, zero-egress PDFs, read-only parent portal summary,
-- Smart Home To-Dos) and Phase 2 (repair tickets workbench, ADP/damage billing, MDM/CSV directory sync,
-- digital portal agreements).
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs everywhere; DATETIME2(3) UTC timestamps.
--   * Exact integer cents & DECIMAL(10,2) numeric types only (no approximate numeric types).
--   * ON DELETE NO ACTION on every foreign key (no cascading deletes).
--   * No database-level RLS policies (ownership-chained reporting_assets.* views in V033).
--   * Append-only dbo.asset_custody_events enforced by THROW 51020 on UPDATE/DELETE.
--   * Set-based audit triggers into dbo.record_changes (SHA-256 hash ONLY on MDM credentials ciphertext).
--   * Explicit DENY on all 12 dbo.asset_* base tables to sis_query.

-- ---- A. District module switch, permissions (sort_order 1550-1680) & built-in roles -------------------

IF NOT EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'assets')
    INSERT INTO dbo.district_modules (module_key, enabled) VALUES (N'assets', 1);
GO

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order) VALUES
(N'assets.desk', N'Assets', N'Assets workspace', N'Show Assets in navigation and open the Assets workspace with permitted sections.', 0, N'it_technician,media_specialist,district_admin,school_admin,registrar', 1550),
(N'assets.kiosk_scan', N'Assets', N'Barcode scan kiosk', N'Operate the high-speed Barcode Kiosk for checkout, collection, loaner swap, and shelf audit.', 0, N'it_technician,media_specialist,school_admin,registrar,district_admin', 1560),
(N'assets.catalog_manage', N'Assets', N'Manage asset catalog', N'Create, edit, bulk-import, transfer between buildings, and retire assets and asset models within assigned scope.', 0, N'it_technician,media_specialist,district_admin', 1570),
(N'assets.repairs_manage', N'Assets', N'Manage asset repairs', N'Open, diagnose, update, send to vendor RMA, swap loaners on, and close asset repair tickets.', 0, N'it_technician,media_specialist,district_admin', 1580),
(N'assets.damage_assess', N'Assets', N'Assess damage charges', N'Assess billable repair or replacement charges, apply warranty or damage plan coverage, record waivers, and sync to Fees.', 1, N'it_technician,district_admin,school_admin', 1590),
(N'assets.view_student', N'Assets', N'View student equipment', N'View a student''s assigned devices, textbooks, repair status, and agreement status without accessing grades or clinical records.', 0, N'it_technician,media_specialist,district_admin,school_admin,registrar,attendance_clerk', 1600),
(N'assets.withdrawal_clearance', N'Assets', N'Withdrawal equipment clearance', N'View and resolve the withdrawn and transferred student equipment clearance queue and print clearance slips.', 0, N'it_technician,media_specialist,registrar,school_admin,district_admin', 1610),
(N'assets.notices_send', N'Assets', N'Send equipment notices', N'Send templated multilingual overdue loaner, damage assessment, and return notices without broad outreach permissions.', 1, N'it_technician,media_specialist,school_admin,district_admin', 1620),
(N'assets.mdm_sync', N'Assets', N'MDM and directory sync', N'Configure MDM and directory sync profiles, upload or export sync CSV files, preview or commit diffs, and manage encrypted credentials.', 1, N'it_technician,district_admin', 1630),
(N'assets.mdm_device_actions', N'Assets', N'Lost or stolen device actions', N'Mark assets lost or stolen and trigger optional remote-disable webhooks or directory provider actions.', 1, N'it_technician,district_admin', 1640),
(N'assets.settings_manage', N'Assets', N'Manage asset settings', N'Configure district asset policies including withdrawal guard mode, transfer policy, repair SLA, and Fees bridge.', 1, N'district_admin', 1650),
(N'todos.assets_overdue_loaner', N'To-Dos', N'Receives "Overdue loaners"', N'Alerts Tech Desk and Media Center staff to daily or swap loaners past their due date.', 0, N'it_technician,media_specialist', 1660),
(N'todos.assets_withdrawn_unreturned', N'To-Dos', N'Receives "Withdrawn student equipment unreturned"', N'Alerts staff to withdrawn or transferred students still holding unreturned district equipment.', 0, N'it_technician,media_specialist,registrar,school_admin', 1670),
(N'todos.assets_repair_backlog', N'To-Dos', N'Receives "Asset repair backlog"', N'Alerts Tech Desk staff to open repair tickets past the district SLA or repaired devices awaiting swap-back.', 0, N'it_technician', 1680);

-- Both built-in asset roles use reach = N'none' so they have mathematically zero access to grades,
-- transcripts, attendance, health, special ed, discipline, guardians, or /students/** general records.
INSERT INTO dbo.roles (role_key, name, built_in, reach, scope_rule, assignable_by) VALUES
(N'it_technician',    N'IT technician',    1, N'none', N'either', N'district_admins'),
(N'media_specialist', N'Media specialist', 1, N'none', N'either', N'school_admins');

-- Grant all 14 new assets.* and todos.assets_* permissions to their default built-in roles.
INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r ON r.role_key = LTRIM(RTRIM(d.value))
WHERE (p.permission_key LIKE N'assets.%' OR p.permission_key LIKE N'todos.assets_%')
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );

-- Grant data.query ONLY to it_technician (scoped strictly to reporting_assets.* via reach = 'none').
-- Intentionally NO students.menu, outreach.use, health.*, sped.*, discipline.*, or gradebook.*.
UPDATE dbo.permissions
SET default_role_keys = default_role_keys + N',it_technician'
WHERE permission_key = N'data.query'
  AND default_role_keys NOT LIKE N'%it_technician%';

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.roles AS r
JOIN dbo.permissions AS p ON p.permission_key = N'data.query'
WHERE r.role_key = N'it_technician'
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );
GO

-- ---- B. 12 Unified Upfront Asset Tracking Tables (ON DELETE NO ACTION everywhere) ---------------------

-- 1. Singleton district asset policy settings (id = 1).
CREATE TABLE dbo.asset_district_settings (
    id                                TINYINT       NOT NULL CONSTRAINT df_asset_ds_id DEFAULT 1,
    withdrawal_guard_mode             NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_asset_ds_wg DEFAULT N'require_ack',
    transfer_device_policy            NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_asset_ds_tdp DEFAULT N'category_aware',
    default_loaner_days               TINYINT       NOT NULL CONSTRAINT df_asset_ds_ld DEFAULT 1,
    repair_sla_days                   TINYINT       NOT NULL CONSTRAINT df_asset_ds_sla DEFAULT 5,
    adp_enabled                       BIT           NOT NULL CONSTRAINT df_asset_ds_adp DEFAULT 0,
    adp_annual_incidents_covered      TINYINT       NOT NULL CONSTRAINT df_asset_ds_adp_inc DEFAULT 1,
    adp_deductible_cents              INT           NOT NULL CONSTRAINT df_asset_ds_adp_ded DEFAULT 0,
    adp_annual_fee_cents              INT           NOT NULL CONSTRAINT df_asset_ds_adp_fee DEFAULT 0,
    require_agreement_before_checkout BIT           NOT NULL CONSTRAINT df_asset_ds_req_agr DEFAULT 0,
    fees_bridge_enabled               BIT           NOT NULL CONSTRAINT df_asset_ds_fees DEFAULT 1,
    webhook_include_sis_id            BIT           NOT NULL CONSTRAINT df_asset_ds_wh_sis DEFAULT 0,
    updated_by_user_id                BIGINT        NULL,
    row_version                       ROWVERSION    NOT NULL,
    updated_at                        DATETIME2(3)  NOT NULL CONSTRAINT df_asset_ds_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_asset_district_settings PRIMARY KEY (id),
    CONSTRAINT ck_asset_ds_singleton CHECK (id = 1),
    CONSTRAINT ck_asset_ds_wg CHECK (withdrawal_guard_mode IN (N'warn_only', N'require_ack')),
    CONSTRAINT ck_asset_ds_tdp CHECK (transfer_device_policy IN (N'category_aware', N'return_all_to_origin', N'all_follow_student')),
    CONSTRAINT ck_asset_ds_ld CHECK (default_loaner_days BETWEEN 1 AND 90),
    CONSTRAINT ck_asset_ds_sla CHECK (repair_sla_days BETWEEN 1 AND 60),
    CONSTRAINT ck_asset_ds_adp_ded CHECK (adp_deductible_cents >= 0),
    CONSTRAINT ck_asset_ds_adp_fee CHECK (adp_annual_fee_cents >= 0),
    CONSTRAINT fk_asset_ds_user FOREIGN KEY (updated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION
);

INSERT INTO dbo.asset_district_settings (id) VALUES (1);

-- 2. Normalized hardware, textbook, and equipment model catalog.
CREATE TABLE dbo.asset_models (
    id                             BIGINT IDENTITY(1,1) NOT NULL,
    category                       NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    manufacturer                   NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NULL,
    model_name                     NVARCHAR(160) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    model_number                   NVARCHAR(80)  COLLATE Latin1_General_100_CI_AS NULL,
    isbn_13                        NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NULL,
    subject_area                   NVARCHAR(80)  COLLATE Latin1_General_100_CI_AI_SC NULL,
    is_serialized                  BIT           NOT NULL CONSTRAINT df_asset_models_ser DEFAULT 1,
    default_replacement_cost_cents INT           NOT NULL CONSTRAINT df_asset_models_repl DEFAULT 0,
    default_charger_cost_cents     INT           NOT NULL CONSTRAINT df_asset_models_chg DEFAULT 0,
    default_warranty_months        SMALLINT      NULL,
    active                         BIT           NOT NULL CONSTRAINT df_asset_models_active DEFAULT 1,
    row_version                    ROWVERSION    NOT NULL,
    created_at                     DATETIME2(3)  NOT NULL CONSTRAINT df_asset_models_created DEFAULT SYSUTCDATETIME(),
    updated_at                     DATETIME2(3)  NOT NULL CONSTRAINT df_asset_models_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_asset_models PRIMARY KEY (id),
    CONSTRAINT ck_asset_models_category CHECK (category IN (
        N'chromebook', N'ipad', N'laptop', N'hotspot', N'charger',
        N'textbook', N'instrument', N'calculator', N'athletic_gear'
    )),
    CONSTRAINT ck_asset_models_repl CHECK (default_replacement_cost_cents >= 0),
    CONSTRAINT ck_asset_models_chg CHECK (default_charger_cost_cents >= 0),
    CONSTRAINT ck_asset_models_warranty CHECK (default_warranty_months IS NULL OR default_warranty_months BETWEEN 0 AND 120)
);

CREATE UNIQUE INDEX ux_asset_models_isbn
    ON dbo.asset_models (isbn_13) WHERE isbn_13 IS NOT NULL;
CREATE INDEX ix_asset_models_category
    ON dbo.asset_models (category, active);

-- 3. Individual tracked physical assets.
CREATE TABLE dbo.assets (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    asset_tag           NVARCHAR(64)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    serial_number       NVARCHAR(100)  COLLATE Latin1_General_100_CI_AS NULL,
    model_id            BIGINT         NOT NULL,
    category            NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    home_school_id      BIGINT         NOT NULL,
    current_school_id   BIGINT         NOT NULL,
    funding_source      NVARCHAR(64)   COLLATE Latin1_General_100_CI_AS NULL,
    purchase_order_number NVARCHAR(64) COLLATE Latin1_General_100_CI_AS NULL,
    purchased_on        DATE           NULL,
    warranty_expires_on DATE           NULL,
    purchase_cost_cents INT            NULL,
    lifecycle_state     NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_assets_state DEFAULT N'in_stock',
    is_loaner_pool      BIT            NOT NULL CONSTRAINT df_assets_loaner DEFAULT 0,
    condition_grade     NVARCHAR(16)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_assets_cond DEFAULT N'good',
    storage_location    NVARCHAR(120)  COLLATE Latin1_General_100_CI_AI_SC NULL,
    mdm_platform        NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NULL,
    mdm_device_id       NVARCHAR(128)  COLLATE Latin1_General_100_CI_AS NULL,
    mdm_os_version      NVARCHAR(64)   COLLATE Latin1_General_100_CI_AS NULL,
    mdm_org_unit        NVARCHAR(256)  COLLATE Latin1_General_100_CI_AS NULL,
    mdm_status          NVARCHAR(40)   COLLATE Latin1_General_100_CI_AS NULL,
    mdm_last_seen_at    DATETIME2(3)   NULL,
    mdm_last_synced_at  DATETIME2(3)   NULL,
    manual_lock         BIT            NOT NULL CONSTRAINT df_assets_lock DEFAULT 0,
    retired_at          DATETIME2(3)   NULL,
    notes               NVARCHAR(1000) NULL,
    row_version         ROWVERSION     NOT NULL,
    created_at          DATETIME2(3)   NOT NULL CONSTRAINT df_assets_created DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3)   NOT NULL CONSTRAINT df_assets_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_assets PRIMARY KEY (id),
    CONSTRAINT uq_assets_asset_tag UNIQUE (asset_tag),
    CONSTRAINT fk_assets_model FOREIGN KEY (model_id) REFERENCES dbo.asset_models (id) ON DELETE NO ACTION,
    CONSTRAINT fk_assets_home_school FOREIGN KEY (home_school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_assets_current_school FOREIGN KEY (current_school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT ck_assets_category CHECK (category IN (
        N'chromebook', N'ipad', N'laptop', N'hotspot', N'charger',
        N'textbook', N'instrument', N'calculator', N'athletic_gear'
    )),
    CONSTRAINT ck_assets_warranty_dates CHECK (
        warranty_expires_on IS NULL OR purchased_on IS NULL OR warranty_expires_on >= purchased_on
    ),
    CONSTRAINT ck_assets_cost CHECK (purchase_cost_cents IS NULL OR purchase_cost_cents >= 0),
    CONSTRAINT ck_assets_state CHECK (lifecycle_state IN (
        N'in_stock', N'checked_out', N'loaner', N'in_repair', N'lost', N'stolen', N'retired'
    )),
    CONSTRAINT ck_assets_cond CHECK (condition_grade IN (N'new', N'good', N'fair', N'poor', N'damaged')),
    CONSTRAINT ck_assets_mdm_platform CHECK (mdm_platform IS NULL OR mdm_platform IN (
        N'google_admin', N'apple_school_manager', N'jamf_pro', N'microsoft_intune', N'generic_csv'
    ))
);

CREATE UNIQUE INDEX ux_assets_serial_number
    ON dbo.assets (serial_number) WHERE serial_number IS NOT NULL;
CREATE UNIQUE INDEX ux_assets_mdm_device
    ON dbo.assets (mdm_platform, mdm_device_id) WHERE mdm_platform IS NOT NULL AND mdm_device_id IS NOT NULL;
CREATE INDEX ix_assets_school_state
    ON dbo.assets (current_school_id, lifecycle_state, category)
    INCLUDE (asset_tag, serial_number, model_id, is_loaner_pool);

-- 4. Named August distribution, June collection, and shelf audit sessions (created before assignments).
CREATE TABLE dbo.asset_collection_sessions (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    school_id          BIGINT        NOT NULL,
    school_year_id     BIGINT        NOT NULL,
    session_kind       NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    title              NVARCHAR(160) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    target_grades_json NVARCHAR(500) NULL,
    started_at         DATETIME2(3)  NOT NULL CONSTRAINT df_asset_cs_started DEFAULT SYSUTCDATETIME(),
    closed_at          DATETIME2(3)  NULL,
    created_by_user_id BIGINT        NOT NULL,
    created_at         DATETIME2(3)  NOT NULL CONSTRAINT df_asset_cs_created DEFAULT SYSUTCDATETIME(),
    updated_at         DATETIME2(3)  NOT NULL CONSTRAINT df_asset_cs_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_asset_collection_sessions PRIMARY KEY (id),
    CONSTRAINT fk_asset_cs_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_cs_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_cs_creator FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_asset_cs_kind CHECK (session_kind IN (N'distribution', N'collection', N'inventory_audit')),
    CONSTRAINT ck_asset_cs_grades_json CHECK (target_grades_json IS NULL OR ISJSON(target_grades_json) = 1),
    CONSTRAINT ck_asset_cs_dates CHECK (closed_at IS NULL OR closed_at >= started_at)
);

CREATE INDEX ix_asset_collection_sessions_school
    ON dbo.asset_collection_sessions (school_id, school_year_id, started_at DESC);

-- 5. Active and historical borrower assignments (single-custody invariant via ux_asset_assignments_open_asset).
CREATE TABLE dbo.asset_assignments (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    asset_id                BIGINT        NOT NULL,
    student_id              BIGINT        NULL,
    staff_user_id           BIGINT        NULL,
    school_id               BIGINT        NOT NULL,
    school_year_id          BIGINT        NOT NULL,
    assignment_kind         NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    collection_session_id   BIGINT        NULL,
    checked_out_at          DATETIME2(3)  NOT NULL CONSTRAINT df_asset_assign_out DEFAULT SYSUTCDATETIME(),
    checked_out_by_user_id  BIGINT        NOT NULL,
    due_on                  DATE          NULL,
    returned_at             DATETIME2(3)  NULL,
    returned_by_user_id     BIGINT        NULL,
    return_condition        NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NULL,
    charger_issued          BIT           NOT NULL CONSTRAINT df_asset_assign_chg_out DEFAULT 0,
    charger_returned        BIT           NULL,
    case_issued             BIT           NOT NULL CONSTRAINT df_asset_assign_case_out DEFAULT 0,
    case_returned           BIT           NULL,
    clearance_status        NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_asset_assign_clear DEFAULT N'none',
    clearance_flagged_at    DATETIME2(3)  NULL,
    notes                   NVARCHAR(500) NULL,
    row_version             ROWVERSION    NOT NULL,
    created_at              DATETIME2(3)  NOT NULL CONSTRAINT df_asset_assign_created DEFAULT SYSUTCDATETIME(),
    updated_at              DATETIME2(3)  NOT NULL CONSTRAINT df_asset_assign_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_asset_assignments PRIMARY KEY (id),
    CONSTRAINT fk_asset_assign_asset FOREIGN KEY (asset_id) REFERENCES dbo.assets (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_assign_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_assign_staff FOREIGN KEY (staff_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_assign_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_assign_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_assign_session FOREIGN KEY (collection_session_id) REFERENCES dbo.asset_collection_sessions (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_assign_out_by FOREIGN KEY (checked_out_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_assign_ret_by FOREIGN KEY (returned_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_asset_assign_borrower CHECK (
        (student_id IS NOT NULL AND staff_user_id IS NULL)
        OR (student_id IS NULL AND staff_user_id IS NOT NULL)
    ),
    CONSTRAINT ck_asset_assign_kind CHECK (assignment_kind IN (
        N'primary_1to1', N'daily_loaner', N'repair_swap_loaner',
        N'textbook_course', N'activity_equipment', N'staff_issue'
    )),
    CONSTRAINT ck_asset_assign_dates CHECK (returned_at IS NULL OR returned_at >= checked_out_at),
    CONSTRAINT ck_asset_assign_ret_cond CHECK (
        return_condition IS NULL OR return_condition IN (N'new', N'good', N'fair', N'poor', N'damaged')
    ),
    CONSTRAINT ck_asset_assign_clearance CHECK (clearance_status IN (
        N'none', N'withdrawn_unreturned', N'transfer_return_needed', N'cleared'
    ))
);

-- Database backstop for single-custody invariant: zero concurrent double-checkouts possible.
CREATE UNIQUE INDEX ux_asset_assignments_open_asset
    ON dbo.asset_assignments (asset_id) WHERE returned_at IS NULL;
CREATE INDEX ix_asset_assignments_open_student
    ON dbo.asset_assignments (student_id, school_id)
    INCLUDE (asset_id, assignment_kind, due_on, clearance_status)
    WHERE returned_at IS NULL AND student_id IS NOT NULL;
CREATE INDEX ix_asset_assignments_clearance
    ON dbo.asset_assignments (school_id, clearance_status, clearance_flagged_at)
    INCLUDE (student_id, asset_id)
    WHERE returned_at IS NULL AND clearance_status IN (N'withdrawn_unreturned', N'transfer_return_needed');
CREATE INDEX ix_asset_assignments_overdue_loaners
    ON dbo.asset_assignments (school_id, due_on)
    INCLUDE (student_id, asset_id, assignment_kind)
    WHERE returned_at IS NULL AND due_on IS NOT NULL;

-- 6. Structured repair tickets and linked loaner-swap orchestration (created before custody events).
CREATE TABLE dbo.asset_repair_tickets (
    id                        BIGINT IDENTITY(1,1) NOT NULL,
    ticket_number             NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    asset_id                  BIGINT         NOT NULL,
    assignment_id             BIGINT         NULL,
    student_id                BIGINT         NULL,
    school_id                 BIGINT         NOT NULL,
    damage_code               NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    severity                  NVARCHAR(16)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_asset_rep_sev DEFAULT N'moderate',
    status                    NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_asset_rep_status DEFAULT N'open',
    reported_at               DATETIME2(3)   NOT NULL CONSTRAINT df_asset_rep_reported DEFAULT SYSUTCDATETIME(),
    reported_by_user_id       BIGINT         NOT NULL,
    assigned_tech_user_id     BIGINT         NULL,
    swap_loaner_asset_id      BIGINT         NULL,
    swap_loaner_assignment_id BIGINT         NULL,
    vendor_name               NVARCHAR(120)  COLLATE Latin1_General_100_CI_AI_SC NULL,
    rma_number                NVARCHAR(64)   COLLATE Latin1_General_100_CI_AS NULL,
    sent_to_vendor_at         DATETIME2(3)   NULL,
    returned_from_vendor_at   DATETIME2(3)   NULL,
    diagnosis_notes           NVARCHAR(1000) NULL,
    resolution_notes          NVARCHAR(1000) NULL,
    closed_at                 DATETIME2(3)   NULL,
    closed_by_user_id         BIGINT         NULL,
    row_version               ROWVERSION     NOT NULL,
    created_at                DATETIME2(3)   NOT NULL CONSTRAINT df_asset_rep_created DEFAULT SYSUTCDATETIME(),
    updated_at                DATETIME2(3)   NOT NULL CONSTRAINT df_asset_rep_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_asset_repair_tickets PRIMARY KEY (id),
    CONSTRAINT uq_asset_repair_tickets_number UNIQUE (ticket_number),
    CONSTRAINT fk_asset_rep_asset FOREIGN KEY (asset_id) REFERENCES dbo.assets (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_rep_assign FOREIGN KEY (assignment_id) REFERENCES dbo.asset_assignments (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_rep_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_rep_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_rep_reporter FOREIGN KEY (reported_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_rep_tech FOREIGN KEY (assigned_tech_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_rep_swap_asset FOREIGN KEY (swap_loaner_asset_id) REFERENCES dbo.assets (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_rep_swap_assign FOREIGN KEY (swap_loaner_assignment_id) REFERENCES dbo.asset_assignments (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_rep_closer FOREIGN KEY (closed_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_asset_rep_damage CHECK (damage_code IN (
        N'cracked_screen', N'missing_keys', N'water_damage', N'broken_hinge', N'battery_charging',
        N'missing_charger', N'missing_case', N'cosmetic_wear', N'hardware_failure', N'textbook_damage', N'other'
    )),
    CONSTRAINT ck_asset_rep_sev CHECK (severity IN (N'minor', N'moderate', N'major', N'total_loss')),
    CONSTRAINT ck_asset_rep_status CHECK (status IN (
        N'open', N'diagnosed', N'awaiting_parts', N'sent_to_vendor',
        N'repaired_ready', N'unrepairable_retired', N'closed', N'cancelled'
    )),
    CONSTRAINT ck_asset_rep_swap_distinct CHECK (swap_loaner_asset_id IS NULL OR swap_loaner_asset_id <> asset_id)
);

CREATE INDEX ix_asset_repairs_school_status
    ON dbo.asset_repair_tickets (school_id, status, reported_at)
    INCLUDE (asset_id, student_id, swap_loaner_asset_id);

-- 7. APPEND-ONLY immutable custody ledger (protected by trg_asset_custody_events_immutable -> THROW 51020).
CREATE TABLE dbo.asset_custody_events (
    id               BIGINT IDENTITY(1,1) NOT NULL,
    asset_id         BIGINT        NOT NULL,
    assignment_id    BIGINT        NULL,
    repair_ticket_id BIGINT        NULL,
    student_id       BIGINT        NULL,
    staff_user_id    BIGINT        NULL,
    school_id        BIGINT        NOT NULL,
    event_type       NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    from_state       NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NULL,
    to_state         NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NULL,
    condition_grade  NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NULL,
    kiosk_mode       BIT           NOT NULL CONSTRAINT df_asset_ce_kiosk DEFAULT 0,
    actor_user_id    BIGINT        NULL,
    summary          NVARCHAR(400) NULL,
    metadata_json    NVARCHAR(MAX) NULL,
    occurred_at      DATETIME2(3)  NOT NULL CONSTRAINT df_asset_ce_occurred DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_asset_custody_events PRIMARY KEY (id),
    CONSTRAINT fk_asset_ce_asset FOREIGN KEY (asset_id) REFERENCES dbo.assets (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_ce_assign FOREIGN KEY (assignment_id) REFERENCES dbo.asset_assignments (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_ce_repair FOREIGN KEY (repair_ticket_id) REFERENCES dbo.asset_repair_tickets (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_ce_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_ce_staff FOREIGN KEY (staff_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_ce_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_ce_actor FOREIGN KEY (actor_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_asset_ce_type CHECK (event_type IN (
        N'created', N'checked_out', N'returned', N'loaner_swapped_out', N'loaner_swapped_back',
        N'repair_opened', N'repair_closed', N'marked_lost', N'marked_stolen', N'recovered',
        N'retired', N'inter_school_transferred', N'withdrawal_flagged', N'mdm_disable_requested', N'audit_verified'
    )),
    CONSTRAINT ck_asset_ce_meta_json CHECK (metadata_json IS NULL OR ISJSON(metadata_json) = 1)
);

CREATE INDEX ix_asset_custody_events_asset
    ON dbo.asset_custody_events (asset_id, occurred_at DESC, id DESC);
CREATE INDEX ix_asset_custody_events_student
    ON dbo.asset_custody_events (student_id, occurred_at DESC)
    WHERE student_id IS NOT NULL;

-- 8. Damage assessments, coverage rules, and optional AssetFeeBridge sync state.
CREATE TABLE dbo.asset_damage_assessments (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    repair_ticket_id        BIGINT        NULL,
    assignment_id           BIGINT        NULL,
    asset_id                BIGINT        NOT NULL,
    student_id              BIGINT        NOT NULL,
    school_id               BIGINT        NOT NULL,
    school_year_id          BIGINT        NOT NULL,
    assessment_reason       NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    coverage_type           NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    adp_incident_number     TINYINT       NULL,
    police_report_number    NVARCHAR(80)  COLLATE Latin1_General_100_CI_AS NULL,
    assessed_amount_cents   INT           NOT NULL,
    waived_amount_cents     INT           NOT NULL CONSTRAINT df_asset_da_waived DEFAULT 0,
    billable_amount_cents   INT           NOT NULL,
    fee_sync_status         NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_asset_da_sync DEFAULT N'none',
    external_fee_charge_id  BIGINT        NULL,
    fee_synced_at           DATETIME2(3)  NULL,
    notes                   NVARCHAR(500) NULL,
    assessed_by_user_id     BIGINT        NOT NULL,
    waived_by_user_id       BIGINT        NULL,
    row_version             ROWVERSION    NOT NULL,
    created_at              DATETIME2(3)  NOT NULL CONSTRAINT df_asset_da_created DEFAULT SYSUTCDATETIME(),
    updated_at              DATETIME2(3)  NOT NULL CONSTRAINT df_asset_da_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_asset_damage_assessments PRIMARY KEY (id),
    CONSTRAINT fk_asset_da_repair FOREIGN KEY (repair_ticket_id) REFERENCES dbo.asset_repair_tickets (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_da_assign FOREIGN KEY (assignment_id) REFERENCES dbo.asset_assignments (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_da_asset FOREIGN KEY (asset_id) REFERENCES dbo.assets (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_da_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_da_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_da_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_da_assessor FOREIGN KEY (assessed_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_da_waiver FOREIGN KEY (waived_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_asset_da_reason CHECK (assessment_reason IN (
        N'cracked_screen', N'missing_keys', N'water_damage', N'missing_charger', N'missing_case',
        N'lost_device', N'stolen_no_police_report', N'unreturned_withdrawal', N'textbook_damage', N'other'
    )),
    CONSTRAINT ck_asset_da_coverage CHECK (coverage_type IN (
        N'manufacturer_warranty', N'accidental_damage_plan', N'normal_wear_waived',
        N'police_report_waived', N'billable_repair', N'billable_replacement'
    )),
    CONSTRAINT ck_asset_da_adp CHECK (adp_incident_number IS NULL OR adp_incident_number BETWEEN 1 AND 20),
    CONSTRAINT ck_asset_da_assessed CHECK (assessed_amount_cents >= 0),
    CONSTRAINT ck_asset_da_waived CHECK (waived_amount_cents >= 0),
    CONSTRAINT ck_asset_da_billable CHECK (
        billable_amount_cents >= 0 AND billable_amount_cents = assessed_amount_cents - waived_amount_cents
    ),
    CONSTRAINT ck_asset_da_sync CHECK (fee_sync_status IN (
        N'none', N'pending_bridge', N'posted_to_fees', N'waived', N'paid_offline', N'fees_module_inactive'
    ))
);

CREATE INDEX ix_asset_assessments_student_year
    ON dbo.asset_damage_assessments (student_id, school_year_id, fee_sync_status);

-- 9. Annual Device AUP and Accidental Damage Plan enrollment per student/year.
CREATE TABLE dbo.asset_agreements (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    student_id           BIGINT       NOT NULL,
    school_year_id       BIGINT       NOT NULL,
    agreement_version    NVARCHAR(32) COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_asset_agr_ver DEFAULT N'v1',
    aup_status           NVARCHAR(20) COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_asset_agr_status DEFAULT N'pending',
    signed_by_guardian_id BIGINT      NULL,
    signed_by_student    BIT          NOT NULL CONSTRAINT df_asset_agr_stu DEFAULT 0,
    signed_at            DATETIME2(3) NULL,
    adp_enrolled         BIT          NOT NULL CONSTRAINT df_asset_agr_adp DEFAULT 0,
    adp_fee_cents        INT          NOT NULL CONSTRAINT df_asset_agr_fee DEFAULT 0,
    recorded_by_user_id  BIGINT       NULL,
    row_version          ROWVERSION   NOT NULL,
    created_at           DATETIME2(3) NOT NULL CONSTRAINT df_asset_agr_created DEFAULT SYSUTCDATETIME(),
    updated_at           DATETIME2(3) NOT NULL CONSTRAINT df_asset_agr_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_asset_agreements PRIMARY KEY (id),
    CONSTRAINT uq_asset_agreements_student_year UNIQUE (student_id, school_year_id),
    CONSTRAINT fk_asset_agr_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_agr_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_agr_guardian FOREIGN KEY (signed_by_guardian_id) REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_agr_recorder FOREIGN KEY (recorded_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_asset_agr_status CHECK (aup_status IN (N'pending', N'signed_portal', N'signed_paper', N'declined')),
    CONSTRAINT ck_asset_agr_fee CHECK (adp_fee_cents >= 0)
);

-- 10. MDM and directory sync profiles (AuthSecrets encrypted credentials; SHA-256-only audit trigger).
CREATE TABLE dbo.asset_sync_profiles (
    id                            BIGINT IDENTITY(1,1) NOT NULL,
    profile_key                   NVARCHAR(60)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    display_name                  NVARCHAR(120) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    mdm_platform                  NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    transport_provider_id         NVARCHAR(80)  COLLATE Latin1_General_100_CI_AS NULL,
    credentials_ciphertext        NVARCHAR(MAX) NULL,
    column_mapping_json           NVARCHAR(MAX) NULL,
    options_json                  NVARCHAR(MAX) NOT NULL CONSTRAINT df_asset_sp_opts DEFAULT N'{}',
    schedule_cron                 NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL,
    auto_create_missing_assets    BIT           NOT NULL CONSTRAINT df_asset_sp_autocreate DEFAULT 0,
    enable_disable_on_lost_stolen BIT           NOT NULL CONSTRAINT df_asset_sp_disable DEFAULT 0,
    active                        BIT           NOT NULL CONSTRAINT df_asset_sp_active DEFAULT 1,
    row_version                   ROWVERSION    NOT NULL,
    created_at                    DATETIME2(3)  NOT NULL CONSTRAINT df_asset_sp_created DEFAULT SYSUTCDATETIME(),
    updated_at                    DATETIME2(3)  NOT NULL CONSTRAINT df_asset_sp_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_asset_sync_profiles PRIMARY KEY (id),
    CONSTRAINT uq_asset_sync_profiles_key UNIQUE (profile_key),
    CONSTRAINT ck_asset_sp_platform CHECK (mdm_platform IN (
        N'google_admin', N'apple_school_manager', N'jamf_pro', N'microsoft_intune', N'generic_csv'
    )),
    CONSTRAINT ck_asset_sp_colmap_json CHECK (column_mapping_json IS NULL OR ISJSON(column_mapping_json) = 1),
    CONSTRAINT ck_asset_sp_opts_json CHECK (ISJSON(options_json) = 1)
);

-- Seed built-in zero-plugin CSV sync profiles idempotently.
INSERT INTO dbo.asset_sync_profiles (profile_key, display_name, mdm_platform, options_json)
SELECT v.profile_key, v.display_name, v.mdm_platform, v.options_json
FROM (VALUES
    (N'google-admin-v1',     N'Google Admin Console (CSV)',     N'google_admin',         N'{"escapeFormulas":true}'),
    (N'apple-jamf-v1',       N'Apple School Manager / Jamf',    N'apple_school_manager', N'{"escapeFormulas":true}'),
    (N'microsoft-intune-v1', N'Microsoft Intune (CSV)',         N'microsoft_intune',     N'{"escapeFormulas":true}'),
    (N'generic-csv-v1',      N'Generic Inventory CSV',          N'generic_csv',          N'{"escapeFormulas":true}')
) AS v (profile_key, display_name, mdm_platform, options_json)
WHERE NOT EXISTS (SELECT 1 FROM dbo.asset_sync_profiles AS p WHERE p.profile_key = v.profile_key);

-- 11. Immutable MDM / CSV sync run ledger.
CREATE TABLE dbo.asset_sync_batches (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    sync_profile_id       BIGINT        NOT NULL,
    direction             NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    status                NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    file_name             NVARCHAR(260) NULL,
    sha256_hex            CHAR(64)      COLLATE Latin1_General_100_CS_AS NOT NULL,
    row_count             INT           NOT NULL CONSTRAINT df_asset_sb_rows DEFAULT 0,
    matched_count         INT           NOT NULL CONSTRAINT df_asset_sb_matched DEFAULT 0,
    created_count         INT           NOT NULL CONSTRAINT df_asset_sb_created_cnt DEFAULT 0,
    updated_count         INT           NOT NULL CONSTRAINT df_asset_sb_updated_cnt DEFAULT 0,
    skipped_locked_count  INT           NOT NULL CONSTRAINT df_asset_sb_locked DEFAULT 0,
    discrepancy_count     INT           NOT NULL CONSTRAINT df_asset_sb_discrep DEFAULT 0,
    unmatched_count       INT           NOT NULL CONSTRAINT df_asset_sb_unmatched DEFAULT 0,
    summary_json          NVARCHAR(MAX) NOT NULL CONSTRAINT df_asset_sb_summary DEFAULT N'{}',
    initiated_by_user_id  BIGINT        NULL,
    created_at            DATETIME2(3)  NOT NULL CONSTRAINT df_asset_sb_created DEFAULT SYSUTCDATETIME(),
    committed_at          DATETIME2(3)  NULL,
    CONSTRAINT pk_asset_sync_batches PRIMARY KEY (id),
    CONSTRAINT fk_asset_sb_profile FOREIGN KEY (sync_profile_id) REFERENCES dbo.asset_sync_profiles (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_sb_user FOREIGN KEY (initiated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_asset_sb_dir CHECK (direction IN (N'import', N'export', N'api_pull')),
    CONSTRAINT ck_asset_sb_status CHECK (status IN (N'preview', N'committed', N'failed', N'cancelled')),
    CONSTRAINT ck_asset_sb_summary_json CHECK (ISJSON(summary_json) = 1)
);

CREATE INDEX ix_asset_sync_batches_profile
    ON dbo.asset_sync_batches (sync_profile_id, created_at DESC);

-- 12. Per-row preview and discrepancy diff for MDM / CSV sync batches.
CREATE TABLE dbo.asset_sync_batch_rows (
    id            BIGINT IDENTITY(1,1) NOT NULL,
    batch_id      BIGINT        NOT NULL,
    row_number    INT           NOT NULL,
    asset_id      BIGINT        NULL,
    serial_number NVARCHAR(100) COLLATE Latin1_General_100_CI_AS NULL,
    asset_tag     NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL,
    action        NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    diff_json     NVARCHAR(MAX) NULL,
    error_message NVARCHAR(400) NULL,
    CONSTRAINT pk_asset_sync_batch_rows PRIMARY KEY (id),
    CONSTRAINT fk_asset_sbr_batch FOREIGN KEY (batch_id) REFERENCES dbo.asset_sync_batches (id) ON DELETE NO ACTION,
    CONSTRAINT fk_asset_sbr_asset FOREIGN KEY (asset_id) REFERENCES dbo.assets (id) ON DELETE NO ACTION,
    CONSTRAINT ck_asset_sbr_action CHECK (action IN (
        N'create', N'update', N'unchanged', N'skipped_locked', N'discrepancy', N'unmatched', N'error'
    )),
    CONSTRAINT ck_asset_sbr_diff_json CHECK (diff_json IS NULL OR ISJSON(diff_json) = 1)
);

CREATE INDEX ix_asset_sync_rows_batch
    ON dbo.asset_sync_batch_rows (batch_id, action);
GO

-- ---- C. Append-only custody trigger (THROW 51020) & set-based audit triggers -------------------------

CREATE TRIGGER dbo.trg_asset_custody_events_immutable
ON dbo.asset_custody_events
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    THROW 51020, N'asset_custody_events is append-only.', 1;
END;
GO

CREATE TRIGGER dbo.trg_asset_district_settings_record_changes
ON dbo.asset_district_settings
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'asset_district_settings', CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'withdrawal_guard_mode', CAST(d.withdrawal_guard_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.withdrawal_guard_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'transfer_device_policy', CAST(d.transfer_device_policy AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.transfer_device_policy AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'default_loaner_days', CAST(d.default_loaner_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.default_loaner_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'repair_sla_days', CAST(d.repair_sla_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.repair_sla_days AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'adp_enabled', CAST(d.adp_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.adp_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'fees_bridge_enabled', CAST(d.fees_bridge_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.fees_bridge_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_asset_models_record_changes
ON dbo.asset_models
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'asset_models', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'category', CAST(d.category AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.category AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'model_name', CAST(d.model_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.model_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'default_replacement_cost_cents', CAST(d.default_replacement_cost_cents AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.default_replacement_cost_cents AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'default_charger_cost_cents', CAST(d.default_charger_cost_cents AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.default_charger_cost_cents AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_assets_record_changes
ON dbo.assets
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'assets', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'asset_tag', CAST(d.asset_tag AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.asset_tag AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'serial_number', CAST(d.serial_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.serial_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'current_school_id', CAST(d.current_school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.current_school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'lifecycle_state', CAST(d.lifecycle_state AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.lifecycle_state AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'condition_grade', CAST(d.condition_grade AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.condition_grade AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'is_loaner_pool', CAST(d.is_loaner_pool AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.is_loaner_pool AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'manual_lock', CAST(d.manual_lock AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.manual_lock AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_asset_assignments_record_changes
ON dbo.asset_assignments
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'asset_assignments', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'asset_id', CAST(d.asset_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.asset_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'student_id', CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'school_id', CAST(d.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'assignment_kind', CAST(d.assignment_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.assignment_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'returned_at', CAST(d.returned_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.returned_at AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'clearance_status', CAST(d.clearance_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.clearance_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_asset_repair_tickets_record_changes
ON dbo.asset_repair_tickets
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'asset_repair_tickets', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'ticket_number', CAST(d.ticket_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.ticket_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'damage_code', CAST(d.damage_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.damage_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'swap_loaner_asset_id', CAST(d.swap_loaner_asset_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.swap_loaner_asset_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'rma_number', CAST(d.rma_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.rma_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_asset_damage_assessments_record_changes
ON dbo.asset_damage_assessments
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'asset_damage_assessments', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'coverage_type', CAST(d.coverage_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.coverage_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'assessed_amount_cents', CAST(d.assessed_amount_cents AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.assessed_amount_cents AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'waived_amount_cents', CAST(d.waived_amount_cents AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.waived_amount_cents AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'billable_amount_cents', CAST(d.billable_amount_cents AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.billable_amount_cents AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'fee_sync_status', CAST(d.fee_sync_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.fee_sync_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_asset_agreements_record_changes
ON dbo.asset_agreements
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'asset_agreements', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'agreement_version', CAST(d.agreement_version AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.agreement_version AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'aup_status', CAST(d.aup_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.aup_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'adp_enrolled', CAST(d.adp_enrolled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.adp_enrolled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'adp_fee_cents', CAST(d.adp_fee_cents AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.adp_fee_cents AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- MDM sync profile audit trigger: logs ONLY SHA-256 hash of credentials_ciphertext (never plaintext or raw ciphertext).
CREATE TRIGGER dbo.trg_asset_sync_profiles_record_changes
ON dbo.asset_sync_profiles
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'asset_sync_profiles', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'profile_key', CAST(d.profile_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.profile_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'mdm_platform', CAST(d.mdm_platform AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.mdm_platform AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'credentials_ciphertext_sha256',
            CASE WHEN d.credentials_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.credentials_ciphertext), 2) END COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.credentials_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.credentials_ciphertext), 2) END COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- D. Explicit DENY to sis_query on all 12 base tables ----------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.asset_district_settings TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.asset_models TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.assets TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.asset_collection_sessions TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.asset_assignments TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.asset_repair_tickets TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.asset_custody_events TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.asset_damage_assessments TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.asset_agreements TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.asset_sync_profiles TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.asset_sync_batches TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.asset_sync_batch_rows TO sis_query;
GO
