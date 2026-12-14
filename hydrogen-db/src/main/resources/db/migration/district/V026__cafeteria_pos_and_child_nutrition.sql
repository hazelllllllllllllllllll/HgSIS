-- District database: Cafeteria POS & Child Nutrition (V026).
--
-- Unified upfront schema for Phase 1 (USDA Eligibility, CEPI Direct Certification + household sibling
-- extension, FRL/EBF household applications, 30-day carryover, 3% Federal Verification, CEP ISP x 1.6,
-- Fund 25 settings/mode including eligibility_only) and Phase 2 (Offline-First POS register, double-entry
-- meal ledger, morning classroom lunch counts, hosted online payments, and monthly USDA/MDE claims),
-- so Phase 2 requires zero schema migrations.
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs everywhere; DATETIME2(3) UTC timestamps; exact INT/BIGINT cents and
--     DECIMAL(10,2) / DECIMAL(5,2) numeric types (zero FLOAT / REAL).
--   * Zero ON DELETE CASCADE, zero CREATE SECURITY POLICY.
--   * Append-only guard trigger (THROW 51020) on dbo.cafeteria_ledger_transactions.
--   * Audit triggers into dbo.record_changes using HASHBYTES('SHA2_256', ...) ONLY for ciphertext columns.
--   * Explicit DENY SELECT, INSERT, UPDATE, DELETE on all 22 base tables to sis_query.

-- ---- A. District module switch, built-in roles & permissions -------------------------------------------

IF NOT EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'cafeteria')
    INSERT INTO dbo.district_modules (module_key, enabled) VALUES (N'cafeteria', 1);
GO

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order) VALUES
(N'cafeteria.desk', N'Cafeteria', N'Cafeteria workspace', N'Access the Cafeteria workspace with tabs filtered by granular permissions.', 0, N'food_service_director,cafeteria_manager,cafeteria_cashier,district_admin,school_admin', 950),
(N'cafeteria.pos_operate', N'Cafeteria', N'Operate serving-line POS', N'Operate the serving-line POS register, ring sales, record cash/check deposits, acknowledge allergy alerts, and close own shift drawer.', 0, N'food_service_director,cafeteria_manager,cafeteria_cashier', 960),
(N'cafeteria.pos_void_adjust', N'Cafeteria', N'Void sales and adjust meal ledger', N'Void prior POS sales, resolve offline sync conflicts, issue ledger adjustments or refunds, transfer sibling balances, and verify shift variances.', 1, N'food_service_director,district_admin', 970),
(N'cafeteria.accounts_view', N'Cafeteria', N'View meal accounts', N'View operational student, staff, and guest meal account balances, dietary notes, spending limits, and ledger history without eligibility status.', 0, N'food_service_director,cafeteria_manager,cafeteria_cashier,school_admin,district_admin', 980),
(N'cafeteria.menus_manage', N'Cafeteria', N'Manage menus and kitchen prep', N'Manage POS menu items, pricing tiers, FDA Big-9 allergen tags, daily menu cycles, and the Kitchen Prep Dashboard.', 0, N'food_service_director,cafeteria_manager,district_admin', 990),
(N'cafeteria.low_balance_alerts', N'Cafeteria', N'Send low-balance alerts', N'Configure and queue automated or manual multilingual low-balance meal account outreach notices.', 1, N'food_service_director,district_admin', 1000),
(N'cafeteria.claims_and_gl', N'Cafeteria', N'Monthly claims and Fund 25 GL', N'View and certify aggregate monthly USDA/MDE meal claims, resolve daily attendance edit checks, and export Fund 25 General Ledger CSVs.', 0, N'food_service_director,district_admin,pupil_accountant', 1010),
(N'cafeteria.settings_manage', N'Cafeteria', N'Manage cafeteria settings', N'Configure deployment mode (full POS vs eligibility only), school meal program modes, anti-shaming thresholds, Fund 25 codes, and payment gateways.', 1, N'food_service_director,district_admin', 1020),
(N'cafeteria.eligibility_view_confidential', N'Cafeteria', N'View confidential meal eligibility (Tier 3)', N'USDA 7 CFR 245.6 confidential access to individual student meal eligibility determinations, carryover dates, and CEP identified status.', 1, N'food_service_director,cafeteria_manager', 1030),
(N'cafeteria.eligibility_manage', N'Cafeteria', N'Manage confidential meal eligibility (Tier 3)', N'Import Direct Certification files, run sibling extensions, review and decrypt FRL/EBF household applications, run 3% verification, and issue notices.', 1, N'food_service_director,cafeteria_manager', 1040),
(N'cafeteria.cep_audit', N'Cafeteria', N'View CEP ISP and grouping', N'View aggregate school and district CEP Identified Student Percentages (ISP x 1.6) and run grouping simulations.', 0, N'food_service_director,cafeteria_manager,district_admin,pupil_accountant', 1050),
(N'todos.cafeteria_direct_cert_due', N'To-Dos', N'Receives "Direct certification pull due"', N'Alerts eligibility staff when a statutory Direct Certification checkpoint import is due.', 0, N'food_service_director,cafeteria_manager', 1060),
(N'todos.cafeteria_carryover_expiring', N'To-Dos', N'Receives "Meal carryover expiring"', N'Alerts eligibility staff when prior-year 30-operating-day meal carryover is within 5 operating days of expiring.', 0, N'food_service_director,cafeteria_manager', 1070),
(N'todos.cafeteria_verification_due', N'To-Dos', N'Receives "Federal verification due"', N'Alerts eligibility staff for Oct 1 Federal Verification sampling and Nov 15 FNS-742 completion deadlines.', 0, N'food_service_director,cafeteria_manager', 1080),
(N'todos.cafeteria_pos_exceptions', N'To-Dos', N'Receives "Cafeteria POS exceptions"', N'Alerts directors to unresolved offline POS sync conflicts, unclosed shifts, or monthly attendance edit-check warnings.', 0, N'food_service_director,district_admin', 1090),
(N'todos.cafeteria_lunch_count_pending', N'To-Dos', N'Receives "Classroom lunch count pending"', N'Reminds elementary homeroom teachers before kitchen cutoff when morning lunch counts are not yet submitted.', 0, N'teacher', 1100);

INSERT INTO dbo.roles (role_key, name, built_in, reach, scope_rule, assignable_by) VALUES
(N'food_service_director', N'Food service director', 1, N'open_enrollments', N'either',      N'district_admins'),
(N'cafeteria_manager',     N'Cafeteria manager',     1, N'open_enrollments', N'either',      N'district_admins'),
(N'cafeteria_cashier',     N'Cafeteria cashier',     1, N'open_enrollments', N'school_only', N'school_admins');

-- Grant new cafeteria and cafeteria-todo permissions to built-in roles.
INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r ON r.role_key = LTRIM(RTRIM(d.value))
WHERE p.permission_key LIKE N'cafeteria.%' OR p.permission_key LIKE N'todos.cafeteria_%';

-- Grant existing baseline operational permissions to food_service_director and cafeteria_manager ONLY.
-- cafeteria_cashier deliberately holds NO students.menu or data.query.
UPDATE dbo.permissions
SET default_role_keys = default_role_keys + N',food_service_director,cafeteria_manager'
WHERE permission_key IN (N'students.menu', N'health.view_safety_alerts', N'outreach.use')
  AND default_role_keys NOT LIKE N'%food_service_director%';

UPDATE dbo.permissions
SET default_role_keys = default_role_keys + N',food_service_director'
WHERE permission_key = N'data.query'
  AND default_role_keys NOT LIKE N'%food_service_director%';

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.roles AS r
JOIN dbo.permissions AS p ON p.permission_key IN (N'students.menu', N'health.view_safety_alerts', N'outreach.use')
WHERE r.role_key IN (N'food_service_director', N'cafeteria_manager')
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions AS rp WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, N'data.query'
FROM dbo.roles AS r
WHERE r.role_key = N'food_service_director'
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions AS rp WHERE rp.role_id = r.id AND rp.permission_key = N'data.query'
  );
GO

-- ---- B. Expand-only extensions to dbo.health_alerts (V017 bridge) --------------------------------------

ALTER TABLE dbo.health_alerts ADD
    applies_to_cafeteria BIT           NOT NULL CONSTRAINT df_health_alerts_cafeteria DEFAULT 0,
    allergen_tags_json   NVARCHAR(400) NULL;
GO

ALTER TABLE dbo.health_alerts ADD
    CONSTRAINT ck_health_alerts_allergen_json CHECK (allergen_tags_json IS NULL OR ISJSON(allergen_tags_json) = 1);

UPDATE dbo.health_alerts
SET applies_to_cafeteria = 1
WHERE alert_category = N'severe_allergy';
GO

-- ---- C. 22 Cafeteria POS & Child Nutrition Tables (zero CASCADE, zero FLOAT/REAL) ----------------------

-- 1. Single-row district cafeteria & Fund 25 settings (id = 1).
CREATE TABLE dbo.cafeteria_district_settings (
    id                           TINYINT       NOT NULL CONSTRAINT df_caf_dist_settings_id DEFAULT 1,
    pos_enabled                  BIT           NOT NULL CONSTRAINT df_caf_dist_pos_enabled DEFAULT 1,
    deployment_mode              NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_caf_dist_mode DEFAULT N'full_pos',
    state_universal_free_meals   BIT           NOT NULL CONSTRAINT df_caf_dist_universal DEFAULT 1,
    fund_25_code                 NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_caf_dist_fund25 DEFAULT N'25',
    allow_reimbursable_negative  BIT           NOT NULL CONSTRAINT df_caf_dist_allow_neg DEFAULT 1,
    block_alacarte_below_cents   INT           NOT NULL CONSTRAINT df_caf_dist_alacarte_floor DEFAULT 0,
    low_balance_threshold_cents  INT           NOT NULL CONSTRAINT df_caf_dist_low_bal DEFAULT 500,
    shift_variance_alert_cents   INT           NOT NULL CONSTRAINT df_caf_dist_shift_var DEFAULT 200,
    auto_add_reimbursable_on_scan BIT          NOT NULL CONSTRAINT df_caf_dist_auto_add DEFAULT 1,
    pin_scope                    NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_caf_dist_pin_scope DEFAULT N'school',
    retention_fiscal_years       TINYINT       NOT NULL CONSTRAINT df_caf_dist_retention DEFAULT 3,
    low_balance_schedule_cron    NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL,
    updated_by_user_id           BIGINT        NULL,
    row_version                  ROWVERSION    NOT NULL,
    updated_at                   DATETIME2(3)  NOT NULL CONSTRAINT df_caf_dist_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_cafeteria_district_settings PRIMARY KEY (id),
    CONSTRAINT ck_caf_dist_singleton CHECK (id = 1),
    CONSTRAINT fk_caf_dist_user FOREIGN KEY (updated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_caf_dist_mode CHECK (deployment_mode IN (N'full_pos', N'eligibility_only')),
    CONSTRAINT ck_caf_dist_mode_sync CHECK ((pos_enabled = 1 AND deployment_mode = N'full_pos')
        OR (pos_enabled = 0 AND deployment_mode = N'eligibility_only')),
    CONSTRAINT ck_caf_dist_pin_scope CHECK (pin_scope IN (N'school', N'district')),
    CONSTRAINT ck_caf_dist_retention CHECK (retention_fiscal_years BETWEEN 3 AND 10),
    CONSTRAINT ck_caf_dist_shift_var CHECK (shift_variance_alert_cents >= 0)
);

INSERT INTO dbo.cafeteria_district_settings (id) VALUES (1);

-- 2. Per-school meal program & CEP settings.
CREATE TABLE dbo.cafeteria_school_settings (
    id                            BIGINT IDENTITY(1,1) NOT NULL,
    school_id                     BIGINT        NOT NULL,
    meal_program_mode             NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_caf_sch_mode DEFAULT N'standard_nslp',
    cep_group_code                NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NULL,
    cep_isp_pct                   DECIMAL(5,2)  NULL,
    cep_free_claiming_pct         DECIMAL(5,2)  NULL,
    cep_cycle_start_year          SMALLINT      NULL,
    classroom_lunch_count_enabled BIT           NOT NULL CONSTRAINT df_caf_sch_clc DEFAULT 0,
    lunch_count_cutoff_time       TIME(0)       NOT NULL CONSTRAINT df_caf_sch_cutoff DEFAULT '09:15:00',
    attendance_factor_pct         DECIMAL(5,2)  NOT NULL CONSTRAINT df_caf_sch_att_factor DEFAULT 93.00,
    breakfast_enabled             BIT           NOT NULL CONSTRAINT df_caf_sch_bfast DEFAULT 1,
    lunch_enabled                 BIT           NOT NULL CONSTRAINT df_caf_sch_lunch DEFAULT 1,
    snack_enabled                 BIT           NOT NULL CONSTRAINT df_caf_sch_snack DEFAULT 0,
    supper_enabled                BIT           NOT NULL CONSTRAINT df_caf_sch_supper DEFAULT 0,
    updated_by_user_id            BIGINT        NULL,
    row_version                   ROWVERSION    NOT NULL,
    created_at                    DATETIME2(3)  NOT NULL CONSTRAINT df_caf_sch_created DEFAULT SYSUTCDATETIME(),
    updated_at                    DATETIME2(3)  NOT NULL CONSTRAINT df_caf_sch_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_cafeteria_school_settings PRIMARY KEY (id),
    CONSTRAINT uq_caf_school_settings_school UNIQUE (school_id),
    CONSTRAINT fk_caf_sch_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_sch_user FOREIGN KEY (updated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_caf_sch_mode CHECK (meal_program_mode IN (N'standard_nslp', N'cep', N'provision_2')),
    CONSTRAINT ck_caf_sch_att_factor CHECK (attendance_factor_pct BETWEEN 50.00 AND 100.00),
    CONSTRAINT ck_caf_sch_cep_isp CHECK (cep_isp_pct IS NULL OR (cep_isp_pct >= 0.00 AND cep_isp_pct <= 100.00)),
    CONSTRAINT ck_caf_sch_cep_free CHECK (cep_free_claiming_pct IS NULL OR (cep_free_claiming_pct >= 0.00 AND cep_free_claiming_pct <= 100.00))
);

-- 3. POS menu items & pricing catalog (school_id NULL = district-wide).
CREATE TABLE dbo.cafeteria_menu_items (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    school_id            BIGINT        NULL,
    item_code            NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    display_name         NVARCHAR(120) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    category             NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    is_reimbursable      BIT           NOT NULL CONSTRAINT df_caf_menu_reimb DEFAULT 0,
    meal_period          NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_caf_menu_period DEFAULT N'lunch',
    paid_price_cents     INT           NOT NULL,
    reduced_price_cents  INT           NOT NULL CONSTRAINT df_caf_menu_red DEFAULT 0,
    free_price_cents     INT           NOT NULL CONSTRAINT df_caf_menu_free DEFAULT 0,
    adult_price_cents    INT           NULL,
    allergen_tags_json   NVARCHAR(400) NOT NULL CONSTRAINT df_caf_menu_allergens DEFAULT N'[]',
    button_color_token   NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NULL,
    sort_order           INT           NOT NULL CONSTRAINT df_caf_menu_sort DEFAULT 0,
    active               BIT           NOT NULL CONSTRAINT df_caf_menu_active DEFAULT 1,
    row_version          ROWVERSION    NOT NULL,
    created_at           DATETIME2(3)  NOT NULL CONSTRAINT df_caf_menu_created DEFAULT SYSUTCDATETIME(),
    updated_at           DATETIME2(3)  NOT NULL CONSTRAINT df_caf_menu_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_cafeteria_menu_items PRIMARY KEY (id),
    CONSTRAINT uq_caf_menu_school_code UNIQUE (school_id, item_code),
    CONSTRAINT fk_caf_menu_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT ck_caf_menu_category CHECK (category IN (
        N'reimbursable_breakfast', N'reimbursable_lunch', N'reimbursable_snack', N'reimbursable_supper',
        N'second_meal', N'alacarte_entree', N'alacarte_milk', N'alacarte_snack', N'alacarte_beverage',
        N'adult_meal', N'guest_meal'
    )),
    CONSTRAINT ck_caf_menu_period CHECK (meal_period IN (N'breakfast', N'lunch', N'snack', N'supper', N'any')),
    CONSTRAINT ck_caf_menu_prices CHECK (paid_price_cents >= 0 AND reduced_price_cents >= 0 AND free_price_cents >= 0
        AND (adult_price_cents IS NULL OR adult_price_cents >= 0)),
    CONSTRAINT ck_caf_menu_allergen_json CHECK (ISJSON(allergen_tags_json) = 1)
);

-- 4. Published daily menu cycles (Parent Portal & Classroom Lunch Counts).
CREATE TABLE dbo.cafeteria_menu_cycles (
    id                            BIGINT IDENTITY(1,1) NOT NULL,
    school_id                     BIGINT        NOT NULL,
    service_date                  DATE          NOT NULL,
    meal_period                   NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    menu_item_id                  BIGINT        NOT NULL,
    option_label                  NVARCHAR(120) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    short_code                    NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    available_for_classroom_count BIT           NOT NULL CONSTRAINT df_caf_cycle_clc DEFAULT 1,
    sort_order                    INT           NOT NULL CONSTRAINT df_caf_cycle_sort DEFAULT 0,
    active                        BIT           NOT NULL CONSTRAINT df_caf_cycle_active DEFAULT 1,
    created_at                    DATETIME2(3)  NOT NULL CONSTRAINT df_caf_cycle_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_cafeteria_menu_cycles PRIMARY KEY (id),
    CONSTRAINT fk_caf_cycle_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_cycle_item FOREIGN KEY (menu_item_id) REFERENCES dbo.cafeteria_menu_items (id) ON DELETE NO ACTION,
    CONSTRAINT ck_caf_cycle_period CHECK (meal_period IN (N'breakfast', N'lunch'))
);

CREATE INDEX ix_caf_menu_cycles_lookup ON dbo.cafeteria_menu_cycles (school_id, service_date, meal_period, active);

-- 5. Morning classroom lunch counts (Teacher Roll-Call integration).
CREATE TABLE dbo.cafeteria_classroom_counts (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    school_id           BIGINT       NOT NULL,
    section_id          BIGINT       NOT NULL,
    student_id          BIGINT       NOT NULL,
    service_date        DATE         NOT NULL,
    choice_type         NVARCHAR(24) COLLATE Latin1_General_100_CI_AS NOT NULL,
    menu_cycle_id       BIGINT       NULL,
    recorded_by_user_id BIGINT       NOT NULL,
    recorded_at         DATETIME2(3) NOT NULL CONSTRAINT df_caf_clc_recorded DEFAULT SYSUTCDATETIME(),
    row_version         ROWVERSION   NOT NULL,
    CONSTRAINT pk_cafeteria_classroom_counts PRIMARY KEY (id),
    CONSTRAINT uq_caf_clc_student_date UNIQUE (student_id, service_date),
    CONSTRAINT fk_caf_clc_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_clc_section FOREIGN KEY (section_id) REFERENCES dbo.sections (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_clc_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_clc_cycle FOREIGN KEY (menu_cycle_id) REFERENCES dbo.cafeteria_menu_cycles (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_clc_user FOREIGN KEY (recorded_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_caf_clc_choice CHECK (choice_type IN (N'menu_option', N'brought_from_home')),
    CONSTRAINT ck_caf_clc_cycle_req CHECK (choice_type = N'brought_from_home' OR menu_cycle_id IS NOT NULL)
);

CREATE INDEX ix_caf_clc_school_date ON dbo.cafeteria_classroom_counts (school_id, service_date, section_id);

-- 6. Operational meal accounts (student, staff, guest, angel_fund; zero eligibility columns).
CREATE TABLE dbo.cafeteria_accounts (
    id                                 BIGINT IDENTITY(1,1) NOT NULL,
    account_type                       NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    student_id                         BIGINT        NULL,
    user_id                            BIGINT        NULL,
    school_id                          BIGINT        NULL,
    display_label                      NVARCHAR(140) COLLATE Latin1_General_100_CI_AI_SC NULL,
    balance_cents                      BIGINT        NOT NULL CONSTRAINT df_caf_acct_bal_cents DEFAULT 0,
    balance_dollars                    DECIMAL(10,2) NOT NULL CONSTRAINT df_caf_acct_bal_dollars DEFAULT 0.00,
    barcode_token                      NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL,
    pos_pin_hmac                       CHAR(64)      COLLATE Latin1_General_100_CS_AS NULL,
    pos_pin_ciphertext                 NVARCHAR(400) NULL,
    photo_thumbnail_ref                NVARCHAR(260) NULL,
    alacarte_blocked                   BIT           NOT NULL CONSTRAINT df_caf_acct_alacarte_blk DEFAULT 0,
    second_meal_blocked                BIT           NOT NULL CONSTRAINT df_caf_acct_2nd_blk DEFAULT 0,
    daily_alacarte_limit_cents         INT           NULL,
    blocked_categories_json            NVARCHAR(400) NOT NULL CONSTRAINT df_caf_acct_blk_cats DEFAULT N'[]',
    parent_cashier_note                NVARCHAR(240) COLLATE Latin1_General_100_CI_AI_SC NULL,
    parent_low_balance_threshold_cents INT           NULL,
    status                             NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_caf_acct_status DEFAULT N'active',
    row_version                        ROWVERSION    NOT NULL,
    created_at                         DATETIME2(3)  NOT NULL CONSTRAINT df_caf_acct_created DEFAULT SYSUTCDATETIME(),
    updated_at                         DATETIME2(3)  NOT NULL CONSTRAINT df_caf_acct_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_cafeteria_accounts PRIMARY KEY (id),
    CONSTRAINT fk_caf_acct_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_acct_user FOREIGN KEY (user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_acct_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT ck_caf_acct_type CHECK (account_type IN (N'student', N'staff', N'guest', N'angel_fund')),
    CONSTRAINT ck_caf_acct_status CHECK (status IN (N'active', N'closed', N'graduated_pending_closeout')),
    CONSTRAINT ck_caf_acct_owner CHECK (
        (account_type = N'student' AND student_id IS NOT NULL AND user_id IS NULL)
        OR (account_type = N'staff' AND user_id IS NOT NULL AND student_id IS NULL)
        OR (account_type IN (N'guest', N'angel_fund') AND student_id IS NULL AND user_id IS NULL)
    ),
    CONSTRAINT ck_caf_acct_limit CHECK (daily_alacarte_limit_cents IS NULL OR daily_alacarte_limit_cents >= 0),
    CONSTRAINT ck_caf_acct_blk_json CHECK (ISJSON(blocked_categories_json) = 1)
);

CREATE UNIQUE INDEX ux_caf_accounts_student ON dbo.cafeteria_accounts (student_id) WHERE student_id IS NOT NULL;
CREATE UNIQUE INDEX ux_caf_accounts_user ON dbo.cafeteria_accounts (user_id) WHERE user_id IS NOT NULL;
CREATE UNIQUE INDEX ux_caf_accounts_barcode ON dbo.cafeteria_accounts (barcode_token) WHERE barcode_token IS NOT NULL;
CREATE INDEX ix_caf_accounts_pin_hmac ON dbo.cafeteria_accounts (pos_pin_hmac) WHERE pos_pin_hmac IS NOT NULL;

-- 7. Non-clinical cafeteria dietary restrictions & cashier notes (complements V017 health_alerts).
CREATE TABLE dbo.cafeteria_dietary_notes (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    student_id          BIGINT        NOT NULL,
    note_type           NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    allergen_tags_json  NVARCHAR(400) NOT NULL CONSTRAINT df_caf_diet_allergens DEFAULT N'[]',
    cashier_banner_text NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    hard_stop           BIT           NOT NULL CONSTRAINT df_caf_diet_hard_stop DEFAULT 0,
    source              NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_caf_diet_source DEFAULT N'food_service_director',
    active              BIT           NOT NULL CONSTRAINT df_caf_diet_active DEFAULT 1,
    created_by_user_id  BIGINT        NULL,
    row_version         ROWVERSION    NOT NULL,
    created_at          DATETIME2(3)  NOT NULL CONSTRAINT df_caf_diet_created DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3)  NOT NULL CONSTRAINT df_caf_diet_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_cafeteria_dietary_notes PRIMARY KEY (id),
    CONSTRAINT fk_caf_diet_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_diet_user FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_caf_diet_type CHECK (note_type IN (N'medical_diet_order', N'religious_cultural', N'parent_restriction', N'texture_modification')),
    CONSTRAINT ck_caf_diet_source CHECK (source IN (N'food_service_director', N'cafeteria_manager', N'parent_portal', N'health_sync')),
    CONSTRAINT ck_caf_diet_allergen_json CHECK (ISJSON(allergen_tags_json) = 1)
);

CREATE INDEX ix_caf_dietary_notes_student ON dbo.cafeteria_dietary_notes (student_id, active);

-- 8. Cashier POS shifts & cash-drawer reconciliation.
CREATE TABLE dbo.cafeteria_pos_shifts (
    id                   BIGINT IDENTITY(1,1) NOT NULL,
    school_id            BIGINT         NOT NULL,
    terminal_label       NVARCHAR(60)   COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    service_date         DATE           NOT NULL,
    meal_period          NVARCHAR(16)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    cashier_user_id      BIGINT         NOT NULL,
    opened_at            DATETIME2(3)   NOT NULL CONSTRAINT df_caf_shift_opened DEFAULT SYSUTCDATETIME(),
    closed_at            DATETIME2(3)   NULL,
    opening_float_cents  INT            NOT NULL CONSTRAINT df_caf_shift_float DEFAULT 0,
    expected_cash_cents  BIGINT         NOT NULL CONSTRAINT df_caf_shift_exp_cash DEFAULT 0,
    expected_check_cents BIGINT         NOT NULL CONSTRAINT df_caf_shift_exp_chk DEFAULT 0,
    counted_cash_cents   BIGINT         NULL,
    counted_check_cents  BIGINT         NULL,
    variance_cents       BIGINT         NULL,
    denomination_json    NVARCHAR(1000) NULL,
    status               NVARCHAR(20)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_caf_shift_status DEFAULT N'open',
    verified_by_user_id  BIGINT         NULL,
    verified_at          DATETIME2(3)   NULL,
    notes                NVARCHAR(500)  NULL,
    row_version          ROWVERSION     NOT NULL,
    CONSTRAINT pk_cafeteria_pos_shifts PRIMARY KEY (id),
    CONSTRAINT fk_caf_shift_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_shift_cashier FOREIGN KEY (cashier_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_shift_verifier FOREIGN KEY (verified_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_caf_shift_period CHECK (meal_period IN (N'breakfast', N'lunch', N'all_day')),
    CONSTRAINT ck_caf_shift_status CHECK (status IN (N'open', N'submitted', N'verified')),
    CONSTRAINT ck_caf_shift_denom_json CHECK (denomination_json IS NULL OR ISJSON(denomination_json) = 1)
);

CREATE INDEX ix_caf_shifts_school_date ON dbo.cafeteria_pos_shifts (school_id, service_date DESC, status);

-- 9. POS sale headers (offline-sync idempotent via client_txn_uuid).
CREATE TABLE dbo.cafeteria_pos_sales (
    id                         BIGINT IDENTITY(1,1) NOT NULL,
    client_txn_uuid            CHAR(36)      COLLATE Latin1_General_100_CS_AS NOT NULL,
    school_id                  BIGINT        NOT NULL,
    shift_id                   BIGINT        NOT NULL,
    account_id                 BIGINT        NOT NULL,
    service_date               DATE          NOT NULL,
    meal_period                NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    total_cents                INT           NOT NULL,
    total_dollars              DECIMAL(10,2) NOT NULL CONSTRAINT df_caf_sale_dollars DEFAULT 0.00,
    tender_type                NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    cash_tendered_cents        INT           NOT NULL CONSTRAINT df_caf_sale_cash DEFAULT 0,
    change_due_cents           INT           NOT NULL CONSTRAINT df_caf_sale_change DEFAULT 0,
    contains_reimbursable_meal BIT           NOT NULL CONSTRAINT df_caf_sale_reimb DEFAULT 0,
    claiming_tier_snapshot     NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    state_universal_subsidized BIT           NOT NULL CONSTRAINT df_caf_sale_univ DEFAULT 0,
    allergy_alert_present      BIT           NOT NULL CONSTRAINT df_caf_sale_allergy DEFAULT 0,
    allergy_alert_acknowledged BIT           NOT NULL CONSTRAINT df_caf_sale_ack DEFAULT 0,
    allergy_ack_user_id        BIGINT        NULL,
    allergy_ack_at             DATETIME2(3)  NULL,
    offline_captured           BIT           NOT NULL CONSTRAINT df_caf_sale_offline DEFAULT 0,
    offline_captured_at        DATETIME2(3)  NULL,
    sync_conflict              BIT           NOT NULL CONSTRAINT df_caf_sale_conflict DEFAULT 0,
    status                     NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_caf_sale_status DEFAULT N'completed',
    voided_by_user_id          BIGINT        NULL,
    voided_at                  DATETIME2(3)  NULL,
    void_reason                NVARCHAR(300) NULL,
    cashier_user_id            BIGINT        NOT NULL,
    created_at                 DATETIME2(3)  NOT NULL CONSTRAINT df_caf_sale_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_cafeteria_pos_sales PRIMARY KEY (id),
    CONSTRAINT uq_caf_sales_uuid UNIQUE (client_txn_uuid),
    CONSTRAINT fk_caf_sales_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_sales_shift FOREIGN KEY (shift_id) REFERENCES dbo.cafeteria_pos_shifts (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_sales_acct FOREIGN KEY (account_id) REFERENCES dbo.cafeteria_accounts (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_sales_ack_user FOREIGN KEY (allergy_ack_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_sales_void_user FOREIGN KEY (voided_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_sales_cashier FOREIGN KEY (cashier_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_caf_sales_period CHECK (meal_period IN (N'breakfast', N'lunch', N'snack', N'supper')),
    CONSTRAINT ck_caf_sales_tender CHECK (tender_type IN (N'account', N'cash', N'check', N'mixed', N'zero_dollar')),
    CONSTRAINT ck_caf_sales_tier CHECK (claiming_tier_snapshot IN (N'free', N'reduced', N'paid', N'cep_free', N'cep_paid', N'adult', N'guest')),
    CONSTRAINT ck_caf_sales_status CHECK (status IN (N'completed', N'voided')),
    CONSTRAINT ck_caf_sales_totals CHECK (total_cents >= 0 AND cash_tendered_cents >= 0 AND change_due_cents >= 0)
);

CREATE INDEX ix_caf_sales_school_date ON dbo.cafeteria_pos_sales (school_id, service_date, meal_period, status);
CREATE INDEX ix_caf_sales_account ON dbo.cafeteria_pos_sales (account_id, service_date DESC);

-- 10. POS sale line items.
CREATE TABLE dbo.cafeteria_pos_sale_items (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    sale_id            BIGINT        NOT NULL,
    menu_item_id       BIGINT        NOT NULL,
    item_name_snapshot NVARCHAR(120) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    category_snapshot  NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    quantity           SMALLINT      NOT NULL,
    unit_price_cents   INT           NOT NULL,
    line_total_cents   INT           NOT NULL,
    is_reimbursable    BIT           NOT NULL CONSTRAINT df_caf_sale_item_reimb DEFAULT 0,
    is_second_meal     BIT           NOT NULL CONSTRAINT df_caf_sale_item_2nd DEFAULT 0,
    CONSTRAINT pk_cafeteria_pos_sale_items PRIMARY KEY (id),
    CONSTRAINT fk_caf_sale_item_sale FOREIGN KEY (sale_id) REFERENCES dbo.cafeteria_pos_sales (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_sale_item_menu FOREIGN KEY (menu_item_id) REFERENCES dbo.cafeteria_menu_items (id) ON DELETE NO ACTION,
    CONSTRAINT ck_caf_sale_item_qty CHECK (quantity > 0),
    CONSTRAINT ck_caf_sale_item_prices CHECK (unit_price_cents >= 0 AND line_total_cents >= 0)
);

CREATE INDEX ix_caf_sale_items_sale ON dbo.cafeteria_pos_sale_items (sale_id);

-- 11. Append-only immutable double-entry meal ledger transactions (THROW 51020 on UPDATE/DELETE).
CREATE TABLE dbo.cafeteria_ledger_transactions (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    account_id            BIGINT        NOT NULL,
    entry_type            NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    amount_cents          BIGINT        NOT NULL,
    amount_dollars        DECIMAL(10,2) NOT NULL CONSTRAINT df_caf_ledger_amt_dollars DEFAULT 0.00,
    balance_after_cents   BIGINT        NOT NULL,
    balance_after_dollars DECIMAL(10,2) NOT NULL CONSTRAINT df_caf_ledger_bal_dollars DEFAULT 0.00,
    sale_id               BIGINT        NULL,
    shift_id              BIGINT        NULL,
    payment_intent_id     BIGINT        NULL,
    transfer_pair_uuid    CHAR(36)      COLLATE Latin1_General_100_CS_AS NULL,
    external_ref          NVARCHAR(100) COLLATE Latin1_General_100_CI_AS NULL,
    memo                  NVARCHAR(300) COLLATE Latin1_General_100_CI_AI_SC NULL,
    created_by_user_id    BIGINT        NULL,
    created_at            DATETIME2(3)  NOT NULL CONSTRAINT df_caf_ledger_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_cafeteria_ledger_transactions PRIMARY KEY (id),
    CONSTRAINT fk_caf_ledger_acct FOREIGN KEY (account_id) REFERENCES dbo.cafeteria_accounts (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_ledger_sale FOREIGN KEY (sale_id) REFERENCES dbo.cafeteria_pos_sales (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_ledger_shift FOREIGN KEY (shift_id) REFERENCES dbo.cafeteria_pos_shifts (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_ledger_user FOREIGN KEY (created_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_caf_ledger_type CHECK (entry_type IN (
        N'pos_sale', N'pos_void', N'deposit_cash', N'deposit_check', N'deposit_online', N'deposit_csv_import',
        N'sibling_transfer_in', N'sibling_transfer_out', N'adjustment_credit', N'adjustment_debit',
        N'refund_issued', N'chargeback', N'angel_fund_transfer'
    ))
);

CREATE INDEX ix_caf_ledger_acct_time ON dbo.cafeteria_ledger_transactions (account_id, created_at DESC, id DESC);

-- 12. Offline POS sync conflict queue.
CREATE TABLE dbo.cafeteria_sync_conflicts (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    sale_id             BIGINT        NOT NULL,
    school_id           BIGINT        NOT NULL,
    account_id          BIGINT        NOT NULL,
    conflict_type       NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    details_json        NVARCHAR(MAX) NOT NULL CONSTRAINT df_caf_conf_details DEFAULT N'{}',
    status              NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_caf_conf_status DEFAULT N'open',
    resolved_by_user_id BIGINT        NULL,
    resolved_at         DATETIME2(3)  NULL,
    resolution_note     NVARCHAR(500) NULL,
    created_at          DATETIME2(3)  NOT NULL CONSTRAINT df_caf_conf_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_cafeteria_sync_conflicts PRIMARY KEY (id),
    CONSTRAINT fk_caf_conf_sale FOREIGN KEY (sale_id) REFERENCES dbo.cafeteria_pos_sales (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_conf_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_conf_acct FOREIGN KEY (account_id) REFERENCES dbo.cafeteria_accounts (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_conf_user FOREIGN KEY (resolved_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_caf_conf_type CHECK (conflict_type IN (
        N'duplicate_reimbursable_meal', N'account_closed_offline', N'restriction_violated_offline', N'pricing_mismatch'
    )),
    CONSTRAINT ck_caf_conf_status CHECK (status IN (N'open', N'reclassified_second_meal', N'voided', N'dismissed')),
    CONSTRAINT ck_caf_conf_json CHECK (ISJSON(details_json) = 1)
);

-- 13. Payment gateway configuration (credentials encrypted; SHA-256-only in record_changes).
CREATE TABLE dbo.cafeteria_payment_gateways (
    id                         BIGINT IDENTITY(1,1) NOT NULL,
    provider_key               NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    display_name               NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    mode                       NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_caf_gw_mode DEFAULT N'sandbox',
    credentials_ciphertext     NVARCHAR(MAX) NOT NULL,
    convenience_fee_flat_cents INT           NOT NULL CONSTRAINT df_caf_gw_flat DEFAULT 0,
    convenience_fee_bps        SMALLINT      NOT NULL CONSTRAINT df_caf_gw_bps DEFAULT 0,
    fee_paid_by                NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_caf_gw_payer DEFAULT N'guardian',
    min_deposit_cents          INT           NOT NULL CONSTRAINT df_caf_gw_min DEFAULT 500,
    max_deposit_cents          INT           NOT NULL CONSTRAINT df_caf_gw_max DEFAULT 50000,
    active                     BIT           NOT NULL CONSTRAINT df_caf_gw_active DEFAULT 0,
    row_version                ROWVERSION    NOT NULL,
    created_at                 DATETIME2(3)  NOT NULL CONSTRAINT df_caf_gw_created DEFAULT SYSUTCDATETIME(),
    updated_at                 DATETIME2(3)  NOT NULL CONSTRAINT df_caf_gw_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_cafeteria_payment_gateways PRIMARY KEY (id),
    CONSTRAINT uq_caf_gw_provider UNIQUE (provider_key),
    CONSTRAINT ck_caf_gw_mode CHECK (mode IN (N'sandbox', N'live')),
    CONSTRAINT ck_caf_gw_payer CHECK (fee_paid_by IN (N'guardian', N'district')),
    CONSTRAINT ck_caf_gw_bounds CHECK (min_deposit_cents >= 100 AND max_deposit_cents >= min_deposit_cents)
);

-- 14. Online hosted-checkout payment intents.
CREATE TABLE dbo.cafeteria_payment_intents (
    id                    BIGINT IDENTITY(1,1) NOT NULL,
    intent_uuid           CHAR(36)      COLLATE Latin1_General_100_CS_AS NOT NULL,
    gateway_id            BIGINT        NOT NULL,
    payer_user_id         BIGINT        NOT NULL,
    provider_session_id   NVARCHAR(160) COLLATE Latin1_General_100_CS_AS NULL,
    allocations_json      NVARCHAR(MAX) NOT NULL,
    subtotal_cents        INT           NOT NULL,
    convenience_fee_cents INT           NOT NULL CONSTRAINT df_caf_pi_fee DEFAULT 0,
    total_charged_cents   INT           NOT NULL,
    total_charged_dollars DECIMAL(10,2) NOT NULL CONSTRAINT df_caf_pi_dollars DEFAULT 0.00,
    status                NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_caf_pi_status DEFAULT N'pending',
    settled_at            DATETIME2(3)  NULL,
    created_at            DATETIME2(3)  NOT NULL CONSTRAINT df_caf_pi_created DEFAULT SYSUTCDATETIME(),
    updated_at            DATETIME2(3)  NOT NULL CONSTRAINT df_caf_pi_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_cafeteria_payment_intents PRIMARY KEY (id),
    CONSTRAINT uq_caf_pi_uuid UNIQUE (intent_uuid),
    CONSTRAINT fk_caf_pi_gw FOREIGN KEY (gateway_id) REFERENCES dbo.cafeteria_payment_gateways (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_pi_payer FOREIGN KEY (payer_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_caf_pi_status CHECK (status IN (N'pending', N'succeeded', N'failed', N'expired', N'refunded', N'disputed')),
    CONSTRAINT ck_caf_pi_json CHECK (ISJSON(allocations_json) = 1),
    CONSTRAINT ck_caf_pi_amounts CHECK (subtotal_cents > 0 AND convenience_fee_cents >= 0 AND total_charged_cents = subtotal_cents + convenience_fee_cents)
);

ALTER TABLE dbo.cafeteria_ledger_transactions ADD
    CONSTRAINT fk_caf_ledger_payment_intent FOREIGN KEY (payment_intent_id)
        REFERENCES dbo.cafeteria_payment_intents (id) ON DELETE NO ACTION;

-- 15. Idempotent multi-event inbound webhook log.
CREATE TABLE dbo.cafeteria_webhook_events (
    id                BIGINT IDENTITY(1,1) NOT NULL,
    gateway_id        BIGINT        NOT NULL,
    intent_id         BIGINT        NULL,
    provider_event_id NVARCHAR(160) COLLATE Latin1_General_100_CS_AS NOT NULL,
    event_type        NVARCHAR(80)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    payload_sha256    CHAR(64)      COLLATE Latin1_General_100_CS_AS NOT NULL,
    processed_at      DATETIME2(3)  NOT NULL CONSTRAINT df_caf_wh_processed DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_cafeteria_webhook_events PRIMARY KEY (id),
    CONSTRAINT uq_caf_wh_gw_event UNIQUE (gateway_id, provider_event_id),
    CONSTRAINT fk_caf_wh_gw FOREIGN KEY (gateway_id) REFERENCES dbo.cafeteria_payment_gateways (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_wh_intent FOREIGN KEY (intent_id) REFERENCES dbo.cafeteria_payment_intents (id) ON DELETE NO ACTION
);

-- 16. Tier-3 USDA 7 CFR 245.6 Household FRL & Michigan EBF applications (sensitive payload encrypted).
CREATE TABLE dbo.cafeteria_applications (
    id                           BIGINT IDENTITY(1,1) NOT NULL,
    application_number           NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    school_year_id               BIGINT        NOT NULL,
    form_type                    NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    household_id                 BIGINT        NULL,
    household_display_label      NVARCHAR(160) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    submitted_by_guardian_user_id BIGINT       NULL,
    submission_channel           NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    language_code                NVARCHAR(8)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_caf_app_lang DEFAULT N'en',
    household_size               TINYINT       NOT NULL,
    computed_recommendation      NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    final_status                 NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_caf_app_status DEFAULT N'pending',
    student_ids_json             NVARCHAR(1000) NOT NULL CONSTRAINT df_caf_app_students DEFAULT N'[]',
    sensitive_payload_ciphertext NVARCHAR(MAX) NOT NULL,
    kek_version                  NVARCHAR(64)  COLLATE Latin1_General_100_CS_AS NOT NULL,
    annual_income_cents_bucket   INT           NULL,
    categorical_basis            NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NULL,
    reviewer_note                NVARCHAR(1000) NULL,
    reviewed_by_user_id          BIGINT        NULL,
    reviewed_at                  DATETIME2(3)  NULL,
    notice_sent_at               DATETIME2(3)  NULL,
    verification_status          NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_caf_app_verif DEFAULT N'not_selected',
    verification_adverse_due_on  DATE          NULL,
    submitted_at                 DATETIME2(3)  NOT NULL CONSTRAINT df_caf_app_submitted DEFAULT SYSUTCDATETIME(),
    row_version                  ROWVERSION    NOT NULL,
    updated_at                   DATETIME2(3)  NOT NULL CONSTRAINT df_caf_app_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_cafeteria_applications PRIMARY KEY (id),
    CONSTRAINT uq_caf_app_number UNIQUE (application_number),
    CONSTRAINT fk_caf_app_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_app_hh FOREIGN KEY (household_id) REFERENCES dbo.households (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_app_submitter FOREIGN KEY (submitted_by_guardian_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_app_reviewer FOREIGN KEY (reviewed_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_caf_app_form CHECK (form_type IN (N'nslp_frl', N'michigan_ebf')),
    CONSTRAINT ck_caf_app_channel CHECK (submission_channel IN (N'parent_portal', N'paper_desk')),
    CONSTRAINT ck_caf_app_hh_size CHECK (household_size BETWEEN 1 AND 30),
    CONSTRAINT ck_caf_app_rec CHECK (computed_recommendation IN (N'free', N'reduced', N'paid', N'incomplete')),
    CONSTRAINT ck_caf_app_status CHECK (final_status IN (N'pending', N'incomplete', N'approved_free', N'approved_reduced', N'denied_paid', N'withdrawn')),
    CONSTRAINT ck_caf_app_verif CHECK (verification_status IN (
        N'not_selected', N'selected', N'notice_sent', N'adverse_notice_sent',
        N'verified_no_change', N'verified_changed', N'terminated_no_response'
    )),
    CONSTRAINT ck_caf_app_students_json CHECK (ISJSON(student_ids_json) = 1)
);

CREATE INDEX ix_caf_apps_year_status ON dbo.cafeteria_applications (school_year_id, final_status, submitted_at DESC);

-- 17. Tier-3 CEPI MSDS Direct Certification import batches.
CREATE TABLE dbo.cafeteria_direct_cert_batches (
    id                     BIGINT IDENTITY(1,1) NOT NULL,
    school_year_id         BIGINT        NOT NULL,
    checkpoint_code        NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    file_name              NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    sha256_hex             CHAR(64)      COLLATE Latin1_General_100_CS_AS NOT NULL,
    total_rows             INT           NOT NULL CONSTRAINT df_caf_dc_total DEFAULT 0,
    matched_count          INT           NOT NULL CONSTRAINT df_caf_dc_matched DEFAULT 0,
    near_match_count       INT           NOT NULL CONSTRAINT df_caf_dc_near DEFAULT 0,
    sibling_extended_count INT           NOT NULL CONSTRAINT df_caf_dc_sib DEFAULT 0,
    unmatched_count        INT           NOT NULL CONSTRAINT df_caf_dc_unmatched DEFAULT 0,
    imported_by_user_id    BIGINT        NOT NULL,
    imported_at            DATETIME2(3)  NOT NULL CONSTRAINT df_caf_dc_imported DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_cafeteria_direct_cert_batches PRIMARY KEY (id),
    CONSTRAINT fk_caf_dc_batch_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_dc_batch_user FOREIGN KEY (imported_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_caf_dc_checkpoint CHECK (checkpoint_code IN (N'boy', N'month_3', N'month_6', N'adhoc'))
);

CREATE INDEX ix_caf_dc_batches_year ON dbo.cafeteria_direct_cert_batches (school_year_id, imported_at DESC);

-- 18. Tier-3 CEPI MSDS Direct Certification match rows (case number encrypted).
CREATE TABLE dbo.cafeteria_direct_cert_rows (
    id                     BIGINT IDENTITY(1,1) NOT NULL,
    batch_id               BIGINT        NOT NULL,
    matched_student_id     BIGINT        NULL,
    candidate_student_id   BIGINT        NULL,
    uic_raw                NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NULL,
    raw_first_name         NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NULL,
    raw_last_name          NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NULL,
    raw_birth_date         DATE          NULL,
    program_code           NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    case_number_ciphertext NVARCHAR(MAX) NULL,
    kek_version            NVARCHAR(64)  COLLATE Latin1_General_100_CS_AS NULL,
    match_score            DECIMAL(5,2)  NOT NULL CONSTRAINT df_caf_dc_row_score DEFAULT 0.00,
    match_status           NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    resolved_by_user_id    BIGINT        NULL,
    resolved_at            DATETIME2(3)  NULL,
    created_at             DATETIME2(3)  NOT NULL CONSTRAINT df_caf_dc_row_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_cafeteria_direct_cert_rows PRIMARY KEY (id),
    CONSTRAINT fk_caf_dc_row_batch FOREIGN KEY (batch_id) REFERENCES dbo.cafeteria_direct_cert_batches (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_dc_row_student FOREIGN KEY (matched_student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_dc_row_cand FOREIGN KEY (candidate_student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_dc_row_resolver FOREIGN KEY (resolved_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_caf_dc_row_prog CHECK (program_code IN (
        N'snap', N'tanf', N'fdpir', N'foster', N'homeless', N'migrant', N'head_start', N'medicaid_free', N'medicaid_reduced'
    )),
    CONSTRAINT ck_caf_dc_row_status CHECK (match_status IN (N'matched', N'pending_review', N'unmatched', N'ignored', N'duplicate')),
    CONSTRAINT ck_caf_dc_row_score CHECK (match_score BETWEEN 0.00 AND 100.00)
);

CREATE INDEX ix_caf_dc_rows_batch_status ON dbo.cafeteria_direct_cert_rows (batch_id, match_status);

-- 19. Tier-3 USDA 7 CFR 245.6 effective-dated student eligibility ledger.
CREATE TABLE dbo.cafeteria_student_eligibility (
    id                       BIGINT IDENTITY(1,1) NOT NULL,
    student_id               BIGINT       NOT NULL,
    school_year_id           BIGINT       NOT NULL,
    eligibility_status       NVARCHAR(16) COLLATE Latin1_General_100_CI_AS NOT NULL,
    basis_code               NVARCHAR(32) COLLATE Latin1_General_100_CI_AS NOT NULL,
    source_application_id    BIGINT       NULL,
    source_dc_batch_id       BIGINT       NULL,
    extended_from_student_id BIGINT       NULL,
    is_carryover             BIT          NOT NULL CONSTRAINT df_caf_elig_carry DEFAULT 0,
    carryover_expires_on     DATE         NULL,
    is_cep_identified        BIT          NOT NULL CONSTRAINT df_caf_elig_cep DEFAULT 0,
    effective_from           DATE         NOT NULL,
    effective_to             DATE         NULL,
    active                   BIT          NOT NULL CONSTRAINT df_caf_elig_active DEFAULT 1,
    determined_by_user_id    BIGINT       NULL,
    determined_at            DATETIME2(3) NOT NULL CONSTRAINT df_caf_elig_det_at DEFAULT SYSUTCDATETIME(),
    row_version              ROWVERSION   NOT NULL,
    CONSTRAINT pk_cafeteria_student_eligibility PRIMARY KEY (id),
    CONSTRAINT fk_caf_elig_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_elig_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_elig_app FOREIGN KEY (source_application_id) REFERENCES dbo.cafeteria_applications (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_elig_dc FOREIGN KEY (source_dc_batch_id) REFERENCES dbo.cafeteria_direct_cert_batches (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_elig_ext_stu FOREIGN KEY (extended_from_student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_elig_user FOREIGN KEY (determined_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_caf_elig_status CHECK (eligibility_status IN (N'free', N'reduced', N'paid')),
    CONSTRAINT ck_caf_elig_basis CHECK (basis_code IN (
        N'direct_cert_snap', N'direct_cert_tanf', N'direct_cert_fdpir', N'direct_cert_foster',
        N'direct_cert_homeless', N'direct_cert_migrant', N'direct_cert_head_start',
        N'direct_cert_medicaid_free', N'direct_cert_medicaid_reduced', N'direct_cert_sibling_ext',
        N'app_categorical', N'app_income', N'ebf_income', N'carryover', N'verification_adjusted', N'paid_default'
    )),
    CONSTRAINT ck_caf_elig_dates CHECK (effective_to IS NULL OR effective_to >= effective_from)
);

CREATE UNIQUE INDEX ux_caf_student_elig_active
    ON dbo.cafeteria_student_eligibility (student_id, school_year_id) WHERE active = 1;
CREATE INDEX ix_caf_student_elig_year_cep
    ON dbo.cafeteria_student_eligibility (school_year_id, active, is_cep_identified) INCLUDE (student_id, eligibility_status);
CREATE INDEX ix_caf_student_elig_carryover
    ON dbo.cafeteria_student_eligibility (school_year_id, active, is_carryover, carryover_expires_on) WHERE is_carryover = 1;

-- 20. Tier-3 USDA 3% Federal Verification workbench cases (Oct 1 - Nov 15, FNS-742).
CREATE TABLE dbo.cafeteria_verification_cases (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    school_year_id          BIGINT        NOT NULL,
    application_id          BIGINT        NOT NULL,
    case_code               NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    sampling_method         NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    sampling_seed           BIGINT        NOT NULL,
    error_prone             BIT           NOT NULL CONSTRAINT df_caf_ver_ep DEFAULT 0,
    original_status         NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    stage                   NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_caf_ver_stage DEFAULT N'selected',
    first_request_sent_on   DATE          NULL,
    followup_sent_on        DATE          NULL,
    response_received_on    DATE          NULL,
    adverse_notice_sent_on  DATE          NULL,
    adverse_effective_on    DATE          NULL,
    final_result            NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NULL,
    notes                   NVARCHAR(1000) NULL,
    assigned_user_id        BIGINT        NULL,
    completed_by_user_id    BIGINT        NULL,
    completed_at            DATETIME2(3)  NULL,
    row_version             ROWVERSION    NOT NULL,
    created_at              DATETIME2(3)  NOT NULL CONSTRAINT df_caf_ver_created DEFAULT SYSUTCDATETIME(),
    updated_at              DATETIME2(3)  NOT NULL CONSTRAINT df_caf_ver_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_cafeteria_verification_cases PRIMARY KEY (id),
    CONSTRAINT uq_caf_ver_year_app UNIQUE (school_year_id, application_id),
    CONSTRAINT uq_caf_ver_code UNIQUE (case_code),
    CONSTRAINT fk_caf_ver_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_ver_app FOREIGN KEY (application_id) REFERENCES dbo.cafeteria_applications (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_ver_assigned FOREIGN KEY (assigned_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_ver_completed FOREIGN KEY (completed_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_caf_ver_method CHECK (sampling_method IN (N'standard_3pct_error_prone', N'alternate_3pct_random', N'alternate_1pct_plus_half')),
    CONSTRAINT ck_caf_ver_orig CHECK (original_status IN (N'free', N'reduced')),
    CONSTRAINT ck_caf_ver_stage CHECK (stage IN (N'selected', N'first_request', N'followup', N'response_received', N'adverse_notice', N'completed')),
    CONSTRAINT ck_caf_ver_result CHECK (final_result IS NULL OR final_result IN (
        N'no_change', N'free_to_reduced', N'free_to_paid', N'reduced_to_free', N'reduced_to_paid', N'no_response_to_paid'
    ))
);

-- 21. Monthly USDA / MDE NexSys claims & 3+1 year audit retention.
CREATE TABLE dbo.cafeteria_monthly_claims (
    id                               BIGINT IDENTITY(1,1) NOT NULL,
    school_year_id                   BIGINT        NOT NULL,
    school_id                        BIGINT        NOT NULL,
    claim_year                       SMALLINT      NOT NULL,
    claim_month                      TINYINT       NOT NULL,
    meal_program_mode                NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    operating_days                   TINYINT       NOT NULL CONSTRAINT df_caf_claim_days DEFAULT 0,
    counts_summary_json              NVARCHAR(MAX) NOT NULL CONSTRAINT df_caf_claim_json DEFAULT N'{}',
    estimated_federal_reimb_dollars  DECIMAL(10,2) NOT NULL CONSTRAINT df_caf_claim_fed DEFAULT 0.00,
    estimated_state_reimb_dollars    DECIMAL(10,2) NOT NULL CONSTRAINT df_caf_claim_state DEFAULT 0.00,
    edit_check_warning_count         INT           NOT NULL CONSTRAINT df_caf_claim_warns DEFAULT 0,
    edit_check_explanation           NVARCHAR(2000) NULL,
    status                           NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_caf_claim_status DEFAULT N'draft',
    certified_by_user_id             BIGINT        NULL,
    certified_at                     DATETIME2(3)  NULL,
    retain_until_date                DATE          NULL,
    row_version                      ROWVERSION    NOT NULL,
    created_at                       DATETIME2(3)  NOT NULL CONSTRAINT df_caf_claim_created DEFAULT SYSUTCDATETIME(),
    updated_at                       DATETIME2(3)  NOT NULL CONSTRAINT df_caf_claim_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_cafeteria_monthly_claims PRIMARY KEY (id),
    CONSTRAINT uq_caf_claims_school_month UNIQUE (school_id, claim_year, claim_month),
    CONSTRAINT fk_caf_claim_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_claim_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_caf_claim_cert FOREIGN KEY (certified_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_caf_claim_month CHECK (claim_month BETWEEN 1 AND 12),
    CONSTRAINT ck_caf_claim_mode CHECK (meal_program_mode IN (N'standard_nslp', N'cep', N'provision_2')),
    CONSTRAINT ck_caf_claim_status CHECK (status IN (N'draft', N'certified', N'amended')),
    CONSTRAINT ck_caf_claim_json CHECK (ISJSON(counts_summary_json) = 1)
);

-- 22. Michigan Bulletin 1022 Fund 25 General Ledger account mappings.
CREATE TABLE dbo.cafeteria_gl_mappings (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    mapping_key         NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    category_code       NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    debit_account_code  NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    credit_account_code NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    description         NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    active              BIT           NOT NULL CONSTRAINT df_caf_gl_active DEFAULT 1,
    created_at          DATETIME2(3)  NOT NULL CONSTRAINT df_caf_gl_created DEFAULT SYSUTCDATETIME(),
    updated_at          DATETIME2(3)  NOT NULL CONSTRAINT df_caf_gl_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_cafeteria_gl_mappings PRIMARY KEY (id),
    CONSTRAINT uq_caf_gl_key UNIQUE (mapping_key)
);

-- Seed Michigan Bulletin 1022 Fund 25 default mappings.
INSERT INTO dbo.cafeteria_gl_mappings (mapping_key, category_code, debit_account_code, credit_account_code, description) VALUES
(N'fund25_cash_deposit',   N'deposit_cash',    N'25-2-101-0000-000-0000', N'25-2-471-0000-000-0000', N'Fund 25 student meal cash deposit to deferred unearned revenue'),
(N'fund25_online_deposit', N'deposit_online',  N'25-2-101-0000-000-0000', N'25-2-471-0000-000-0000', N'Fund 25 online hosted-checkout deposit to deferred unearned revenue'),
(N'fund25_student_sale',   N'pos_sale',        N'25-2-471-0000-000-0000', N'25-0-161-0000-000-0000', N'Fund 25 food sales earned from student meal account'),
(N'fund25_alacarte_sale',  N'alacarte_sale',   N'25-2-471-0000-000-0000', N'25-0-164-0000-000-0000', N'Fund 25 a la carte food sales revenue'),
(N'fund25_federal_claim',  N'federal_claim',   N'25-2-141-0000-000-0000', N'25-0-414-0000-000-0000', N'Fund 25 federal NSLP/SBP/CEP reimbursement receivable'),
(N'fund25_state_claim',    N'state_claim',     N'25-2-141-0000-000-0000', N'25-0-312-0000-000-0000', N'Fund 25 Michigan School Meals state supplement receivable');
GO

-- ---- D. Append-only enforcement trigger (THROW 51020) --------------------------------------------------

CREATE TRIGGER dbo.trg_cafeteria_ledger_transactions_append_only
ON dbo.cafeteria_ledger_transactions
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    THROW 51020, N'cafeteria_ledger_transactions is append-only; post an offsetting adjustment or void entry instead.', 1;
END;
GO

-- ---- E. Audit triggers into dbo.record_changes (SHA-256 ONLY on ciphertext columns) --------------------

CREATE TRIGGER dbo.trg_cafeteria_district_settings_record_changes
ON dbo.cafeteria_district_settings
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'cafeteria_district_settings', CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'pos_enabled', CAST(d.pos_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.pos_enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'deployment_mode', CAST(d.deployment_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.deployment_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'state_universal_free_meals', CAST(d.state_universal_free_meals AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.state_universal_free_meals AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'fund_25_code', CAST(d.fund_25_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.fund_25_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'allow_reimbursable_negative', CAST(d.allow_reimbursable_negative AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.allow_reimbursable_negative AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_cafeteria_accounts_record_changes
ON dbo.cafeteria_accounts
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'cafeteria_accounts', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'balance_cents', CAST(d.balance_cents AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.balance_cents AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'alacarte_blocked', CAST(d.alacarte_blocked AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.alacarte_blocked AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'second_meal_blocked', CAST(d.second_meal_blocked AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.second_meal_blocked AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'pos_pin_ciphertext_sha256',
            CASE WHEN d.pos_pin_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.pos_pin_ciphertext), 2) END COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.pos_pin_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.pos_pin_ciphertext), 2) END COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_cafeteria_payment_gateways_record_changes
ON dbo.cafeteria_payment_gateways
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'cafeteria_payment_gateways', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'provider_key', CAST(d.provider_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.provider_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'mode', CAST(d.mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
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

-- Tier-3 applications: logs SHA-256 hash ONLY for sensitive_payload_ciphertext (never plaintext or raw ciphertext).
CREATE TRIGGER dbo.trg_cafeteria_applications_record_changes
ON dbo.cafeteria_applications
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'cafeteria_applications', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'form_type', CAST(d.form_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.form_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'computed_recommendation', CAST(d.computed_recommendation AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.computed_recommendation AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'final_status', CAST(d.final_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.final_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'verification_status', CAST(d.verification_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.verification_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'kek_version', CAST(d.kek_version AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.kek_version AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sensitive_payload_ciphertext_sha256',
            CASE WHEN d.sensitive_payload_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.sensitive_payload_ciphertext), 2) END COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.sensitive_payload_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.sensitive_payload_ciphertext), 2) END COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Tier-3 Direct Certification rows: logs SHA-256 hash ONLY for case_number_ciphertext.
CREATE TRIGGER dbo.trg_cafeteria_direct_cert_rows_record_changes
ON dbo.cafeteria_direct_cert_rows
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'cafeteria_direct_cert_rows', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'matched_student_id', CAST(d.matched_student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.matched_student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'program_code', CAST(d.program_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.program_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'match_status', CAST(d.match_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.match_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'case_number_ciphertext_sha256',
            CASE WHEN d.case_number_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.case_number_ciphertext), 2) END COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.case_number_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.case_number_ciphertext), 2) END COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_cafeteria_student_eligibility_record_changes
ON dbo.cafeteria_student_eligibility
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'cafeteria_student_eligibility', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'eligibility_status', CAST(d.eligibility_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.eligibility_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'basis_code', CAST(d.basis_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.basis_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'is_carryover', CAST(d.is_carryover AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.is_carryover AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'carryover_expires_on', CAST(d.carryover_expires_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.carryover_expires_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_cafeteria_verification_cases_record_changes
ON dbo.cafeteria_verification_cases
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'cafeteria_verification_cases', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'stage', CAST(d.stage AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.stage AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'adverse_effective_on', CAST(d.adverse_effective_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.adverse_effective_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'final_result', CAST(d.final_result AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.final_result AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- F. Explicit DENY to sis_query on all 22 base tables -----------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_district_settings TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_school_settings TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_menu_items TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_menu_cycles TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_classroom_counts TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_accounts TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_dietary_notes TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_pos_shifts TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_pos_sales TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_pos_sale_items TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_ledger_transactions TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_sync_conflicts TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_payment_gateways TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_payment_intents TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_webhook_events TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_applications TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_direct_cert_batches TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_direct_cert_rows TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_student_eligibility TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_verification_cases TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_monthly_claims TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.cafeteria_gl_mappings TO sis_query;
GO
