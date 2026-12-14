-- District database: Fees, Fines, Athletics & Student Accounts (V028).
--
-- Unified upfront schema for Phase 1 (immutable DECIMAL(10,2) double-entry ledger, Michigan MPSAM
-- Fund 11 General & Fund 29 Student Activity fee catalog, course/device/library/athletic assessments,
-- automated household athletic family caps, Front Desk cashier with multi-sibling checkout, split
-- tender, NSF check reversal, blind daily cash drawer closeout with dual-control verification,
-- Tier-3 AES-256-GCM confidential waiver entitlements & hardship requests, MPSAM GL export batches
-- with bridge-table watermarking) and Phase 2 (online payment gateways, hosted checkout intents,
-- idempotent webhook deduplication).
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs everywhere; DATETIME2(3) UTC timestamps; DECIMAL(10,2) exact money.
--   * Exact numeric types only (no approximate floating-point); NO ACTION on every FK; no DB-level RLS.
--   * Append-only THROW 51020 triggers on fee_ledger_transactions, fee_ledger_allocations,
--     fee_gl_journal_lines, and fee_gl_export_batch_lines.
--   * Audit triggers into dbo.record_changes (SHA-256 hash ONLY on ciphertext columns).
--   * Explicit DENY SELECT, INSERT, UPDATE, DELETE to sis_query on all 19 base tables.

-- ---- A. District module switch, 18 permissions & 2 built-in roles --------------------------------------

IF NOT EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'fees')
    INSERT INTO dbo.district_modules (module_key, enabled) VALUES (N'fees', 1);
GO

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order) VALUES
(N'fees.desk', N'Fees', N'Fees workspace', N'Show Fees in Quick Launch and open the Fees workspace with tabs filtered by granular permissions.', 0, N'bookkeeper,district_admin,school_admin,registrar,athletic_director,pupil_accountant', 1200),
(N'fees.view_accounts', N'Fees', N'View student fee accounts', N'View student and household balances, itemized obligations, neutral ledger history, and reprint receipts or statements within school reach.', 0, N'bookkeeper,district_admin,school_admin,registrar', 1210),
(N'fees.catalog_manage', N'Fees', N'Manage fee catalog', N'Create and edit fee catalog definitions, pricing, MPSAM Fund/Function/Object mappings, and athletic family-cap settings.', 0, N'bookkeeper,district_admin', 1220),
(N'fees.assess_charges', N'Fees', N'Assess fees and fines', N'Assess individual charges, device damage fines, library or textbook fines, and run idempotent batch course assessments.', 0, N'bookkeeper,district_admin,school_admin,registrar', 1230),
(N'fees.collect_desk', N'Fees', N'Collect desk payments', N'Open own cash drawer, collect desk payments across household siblings, and issue official PDF receipts.', 0, N'bookkeeper,district_admin,school_admin,registrar', 1240),
(N'fees.void_refund_adjust', N'Fees', N'Void, refund, and adjust ledger', N'Post offsetting void reversals, refunds, adjustments, NSF returned-check reversals, and sibling credit transfers.', 1, N'bookkeeper,district_admin', 1250),
(N'fees.drawer_close', N'Fees', N'Submit blind drawer closeout', N'Submit blind daily cash-drawer counts and print Bank Deposit Slip PDFs for own drawers.', 0, N'bookkeeper,district_admin,school_admin,registrar', 1260),
(N'fees.verify_drawers', N'Fees', N'Verify cash drawer closeouts', N'Review submitted blind cash-drawer closeouts, verify over/short variances under dual control, and record bank deposit references.', 1, N'bookkeeper,district_admin,school_admin', 1270),
(N'fees.gl_export', N'Fees', N'Export MPSAM General Ledger', N'View MPSAM Fund 11 and Fund 29 General Ledger summaries and generate watermarked GL export CSV batches.', 1, N'bookkeeper,district_admin,pupil_accountant', 1280),
(N'fees.waivers_review', N'Fees', N'Review fee waiver requests', N'Review guardian hardship and fee-waiver requests and approve or deny neutral fee adjustments.', 1, N'district_admin,school_admin', 1290),
(N'fees.waiver_entitlements_confidential', N'Fees', N'Confidential waiver entitlements', N'Tier-3 confidential access: maintain automatic fee-waiver entitlements and encrypted basis documentation.', 1, N'district_admin', 1300),
(N'fees.athletics_manage', N'Fees', N'Manage athletic seasons and rosters', N'Manage athletic seasons, sport programs, roster enrollments triggering pay-to-participate fees and family caps, and season cutoffs.', 0, N'athletic_director,district_admin,school_admin,bookkeeper', 1310),
(N'fees.athletics_clearance_view', N'Fees', N'View athletic fee clearance', N'View stigma-free Cleared or Pending athletic fee clearance rosters without dollar balances or waiver details.', 0, N'athletic_director,district_admin,school_admin,bookkeeper,registrar', 1320),
(N'fees.send_reminders', N'Fees', N'Send balance reminders', N'Queue multilingual balance reminder notices gated by outreach compliance and FERPA Age-18 rules.', 1, N'bookkeeper,district_admin,school_admin', 1330),
(N'fees.gateway_manage', N'Fees', N'Manage online payment gateways', N'Configure online payment gateway credentials, convenience-fee policies, Fund 11 and Fund 29 settlement routing, and settlement imports.', 1, N'district_admin', 1340),
(N'todos.fees_unclosed_drawers', N'To-Dos', N'Receives "Cash drawers need closeout or review"', N'Smart Home alerts for open cash drawers past end-of-day, prior-day unclosed drawers, and submitted variance drawers awaiting verification.', 0, N'bookkeeper,school_admin,district_admin', 1350),
(N'todos.fees_waivers_pending', N'To-Dos', N'Receives "Fee waiver requests awaiting review"', N'Smart Home alerts for unreviewed confidential fee-waiver requests older than two business days.', 0, N'school_admin,district_admin', 1355),
(N'todos.fees_high_balances', N'To-Dos', N'Receives "High or overdue student fee balances"', N'Smart Home alerts for active students above the district high-balance or overdue threshold and unresolved payment disputes.', 0, N'bookkeeper,school_admin,district_admin', 1360);

INSERT INTO dbo.roles (role_key, name, built_in, reach, scope_rule, assignable_by) VALUES
(N'bookkeeper',        N'Bookkeeper',        1, N'open_enrollments', N'either', N'district_admins'),
(N'athletic_director', N'Athletic director', 1, N'open_enrollments', N'either', N'school_admins');

-- Grant new fees & fees-todo permissions to built-in roles.
INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r ON r.role_key = LTRIM(RTRIM(d.value))
WHERE (p.permission_key LIKE N'fees.%' OR p.permission_key LIKE N'todos.fees_%')
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions rp WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );

-- Grant existing baseline operational permissions to bookkeeper (students.menu, data.query)
-- and athletic_director (students.menu ONLY), updating both default_role_keys and role_permissions.
UPDATE dbo.permissions
SET default_role_keys = default_role_keys + N',bookkeeper'
WHERE permission_key IN (N'students.menu', N'data.query')
  AND default_role_keys NOT LIKE N'%bookkeeper%';

UPDATE dbo.permissions
SET default_role_keys = default_role_keys + N',athletic_director'
WHERE permission_key = N'students.menu'
  AND default_role_keys NOT LIKE N'%athletic_director%';

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.roles AS r
JOIN dbo.permissions AS p ON p.permission_key IN (N'students.menu', N'data.query')
WHERE r.role_key = N'bookkeeper'
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions rp WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.roles AS r
JOIN dbo.permissions AS p ON p.permission_key = N'students.menu'
WHERE r.role_key = N'athletic_director'
  AND NOT EXISTS (
      SELECT 1 FROM dbo.role_permissions rp WHERE rp.role_id = r.id AND rp.permission_key = p.permission_key
  );
GO

-- ---- B. 19 Fees, Fines, Athletics & Student Accounts Base Tables (NO ACTION FKs, DECIMAL(10,2)) --------

-- 1. Single-row district fees & MPSAM configuration (id = 1).
CREATE TABLE dbo.fee_district_settings (
    id                             TINYINT       NOT NULL CONSTRAINT df_fee_ds_id DEFAULT 1,
    gl_accounting_basis            NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_fee_ds_basis DEFAULT N'cash',
    default_cash_gl_fund11         NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_fee_ds_cash11 DEFAULT N'11-0101-0000-000-0000-00000',
    default_cash_gl_fund29         NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_fee_ds_cash29 DEFAULT N'29-0101-0000-000-0000-00000',
    default_ar_gl_fund11           NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL CONSTRAINT df_fee_ds_ar11 DEFAULT N'11-0121-0000-000-0000-00000',
    default_ar_gl_fund29           NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL CONSTRAINT df_fee_ds_ar29 DEFAULT N'29-0121-0000-000-0000-00000',
    default_gateway_fee_gl         NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL CONSTRAINT df_fee_ds_gwfee DEFAULT N'11-0252-7410-000-0000-00000',
    drawer_variance_tolerance      DECIMAL(10,2) NOT NULL CONSTRAINT df_fee_ds_tol DEFAULT 0.00,
    default_opening_float          DECIMAL(10,2) NOT NULL CONSTRAINT df_fee_ds_float DEFAULT 50.00,
    nsf_fee_amount                 DECIMAL(10,2) NOT NULL CONSTRAINT df_fee_ds_nsf DEFAULT 0.00,
    high_balance_threshold         DECIMAL(10,2) NOT NULL CONSTRAINT df_fee_ds_highbal DEFAULT 100.00,
    overdue_days_threshold         SMALLINT      NOT NULL CONSTRAINT df_fee_ds_overdue DEFAULT 30,
    allow_portal_partial_payments  BIT           NOT NULL CONSTRAINT df_fee_ds_partial DEFAULT 1,
    neutral_waiver_label           NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NOT NULL CONSTRAINT df_fee_ds_wlabel DEFAULT N'District Fee Adjustment',
    sync_waivers_from_nutrition    BIT           NOT NULL CONSTRAINT df_fee_ds_nutr DEFAULT 0,
    student_athletic_annual_cap    DECIMAL(10,2) NULL,
    household_athletic_season_cap  DECIMAL(10,2) NULL,
    household_athletic_annual_cap  DECIMAL(10,2) NULL,
    updated_by_user_id             BIGINT        NULL,
    row_version                    ROWVERSION    NOT NULL,
    updated_at                     DATETIME2(3)  NOT NULL CONSTRAINT df_fee_ds_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_fee_district_settings PRIMARY KEY (id),
    CONSTRAINT ck_fee_ds_singleton CHECK (id = 1),
    CONSTRAINT ck_fee_ds_basis CHECK (gl_accounting_basis IN (N'cash', N'modified_accrual')),
    CONSTRAINT ck_fee_ds_tol CHECK (drawer_variance_tolerance >= 0.00),
    CONSTRAINT ck_fee_ds_float CHECK (default_opening_float >= 0.00),
    CONSTRAINT ck_fee_ds_nsf CHECK (nsf_fee_amount >= 0.00),
    CONSTRAINT ck_fee_ds_highbal CHECK (high_balance_threshold >= 0.00),
    CONSTRAINT ck_fee_ds_overdue CHECK (overdue_days_threshold BETWEEN 1 AND 365),
    CONSTRAINT ck_fee_ds_caps CHECK (
        (student_athletic_annual_cap IS NULL OR student_athletic_annual_cap >= 0.00)
        AND (household_athletic_season_cap IS NULL OR household_athletic_season_cap >= 0.00)
        AND (household_athletic_annual_cap IS NULL OR household_athletic_annual_cap >= 0.00)
    ),
    CONSTRAINT fk_fee_ds_user FOREIGN KEY (updated_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION
);

INSERT INTO dbo.fee_district_settings (id) VALUES (1);

-- 2. Michigan fee catalog (Fund 11 General & Fund 29 Student Activity; strictly rejects Fund 25 commingling).
CREATE TABLE dbo.fee_catalog_items (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    school_id               BIGINT        NULL,
    item_code               NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    title                   NVARCHAR(160) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    fee_category            NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    default_amount          DECIMAL(10,2) NOT NULL,
    course_id               BIGINT        NULL,
    drop_grace_days         SMALLINT      NULL,
    waiver_eligible         BIT           NOT NULL CONSTRAINT df_fee_cat_waiver DEFAULT 1,
    waiver_tier_a_pct       DECIMAL(5,2)  NOT NULL CONSTRAINT df_fee_cat_tiera DEFAULT 100.00,
    waiver_tier_b_pct       DECIMAL(5,2)  NOT NULL CONSTRAINT df_fee_cat_tierb DEFAULT 50.00,
    fund_code               NVARCHAR(8)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_fee_cat_fund DEFAULT N'11',
    function_code           NVARCHAR(8)   COLLATE Latin1_General_100_CI_AS NULL,
    object_code             NVARCHAR(8)   COLLATE Latin1_General_100_CI_AS NULL,
    program_code            NVARCHAR(8)   COLLATE Latin1_General_100_CI_AS NULL,
    grant_code              NVARCHAR(8)   COLLATE Latin1_General_100_CI_AS NULL,
    gl_revenue_account      NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    michigan_fee_basis_note NVARCHAR(300) COLLATE Latin1_General_100_CI_AI_SC NULL,
    active                  BIT           NOT NULL CONSTRAINT df_fee_cat_active DEFAULT 1,
    row_version             ROWVERSION    NOT NULL,
    created_at              DATETIME2(3)  NOT NULL CONSTRAINT df_fee_cat_created DEFAULT SYSUTCDATETIME(),
    updated_at              DATETIME2(3)  NOT NULL CONSTRAINT df_fee_cat_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_fee_catalog_items PRIMARY KEY (id),
    CONSTRAINT uq_fee_catalog_school_code UNIQUE (school_id, item_code),
    CONSTRAINT fk_fee_cat_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_cat_course FOREIGN KEY (course_id) REFERENCES dbo.courses (id) ON DELETE NO ACTION,
    CONSTRAINT ck_fee_cat_category CHECK (fee_category IN (
        N'course_lab', N'device_damage', N'device_protection', N'athletics', N'ap_ib_exam',
        N'field_trip', N'library_textbook', N'activity_club', N'parking', N'other'
    )),
    CONSTRAINT ck_fee_cat_amount CHECK (default_amount >= 0.00),
    CONSTRAINT ck_fee_cat_drop CHECK (drop_grace_days IS NULL OR drop_grace_days BETWEEN 0 AND 180),
    CONSTRAINT ck_fee_cat_tiera CHECK (waiver_tier_a_pct >= 0.00 AND waiver_tier_a_pct <= 100.00),
    CONSTRAINT ck_fee_cat_tierb CHECK (waiver_tier_b_pct >= 0.00 AND waiver_tier_b_pct <= 100.00),
    CONSTRAINT ck_fee_cat_no_fund25 CHECK (fund_code <> N'25')
);

CREATE INDEX ix_fee_catalog_active ON dbo.fee_catalog_items (active, fee_category, school_id);

-- 3. Per-student account summary & optimistic lock anchor.
CREATE TABLE dbo.fee_student_accounts (
    id                     BIGINT IDENTITY(1,1) NOT NULL,
    student_id             BIGINT        NOT NULL,
    current_balance        DECIMAL(10,2) NOT NULL CONSTRAINT df_fee_acct_bal DEFAULT 0.00,
    check_payment_blocked  BIT           NOT NULL CONSTRAINT df_fee_acct_chkblk DEFAULT 0,
    cap_group_override_key NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL,
    last_activity_at       DATETIME2(3)  NULL,
    row_version            ROWVERSION    NOT NULL,
    created_at             DATETIME2(3)  NOT NULL CONSTRAINT df_fee_acct_created DEFAULT SYSUTCDATETIME(),
    updated_at             DATETIME2(3)  NOT NULL CONSTRAINT df_fee_acct_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_fee_student_accounts PRIMARY KEY (id),
    CONSTRAINT uq_fee_student_accounts_student UNIQUE (student_id),
    CONSTRAINT fk_fee_acct_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION
);

CREATE INDEX ix_fee_student_accounts_balance ON dbo.fee_student_accounts (current_balance) INCLUDE (student_id, last_activity_at);

-- 4. Individual assessed student obligations (tracks remaining balance per item).
CREATE TABLE dbo.fee_student_obligations (
    id                     BIGINT IDENTITY(1,1) NOT NULL,
    account_id             BIGINT        NOT NULL,
    student_id             BIGINT        NOT NULL,
    school_id              BIGINT        NOT NULL,
    school_year_id         BIGINT        NOT NULL,
    term_id                BIGINT        NULL,
    fee_catalog_id         BIGINT        NOT NULL,
    section_id             BIGINT        NULL,
    athletic_enrollment_id BIGINT        NULL,
    idempotency_key        NVARCHAR(120) COLLATE Latin1_General_100_CS_AS NULL,
    description            NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    fee_category           NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    fund_code              NVARCHAR(8)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    gl_revenue_account     NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    assessed_amount        DECIMAL(10,2) NOT NULL,
    paid_amount            DECIMAL(10,2) NOT NULL CONSTRAINT df_fee_ob_paid DEFAULT 0.00,
    waived_amount          DECIMAL(10,2) NOT NULL CONSTRAINT df_fee_ob_waived DEFAULT 0.00,
    reversed_amount        DECIMAL(10,2) NOT NULL CONSTRAINT df_fee_ob_rev DEFAULT 0.00,
    remaining_balance      DECIMAL(10,2) NOT NULL,
    due_on                 DATE          NULL,
    asset_tag              NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL,
    item_reference         NVARCHAR(80)  COLLATE Latin1_General_100_CI_AS NULL,
    status                 NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_fee_ob_status DEFAULT N'open',
    assessed_by_user_id    BIGINT        NULL,
    assessed_at            DATETIME2(3)  NOT NULL CONSTRAINT df_fee_ob_assessed DEFAULT SYSUTCDATETIME(),
    row_version            ROWVERSION    NOT NULL,
    updated_at             DATETIME2(3)  NOT NULL CONSTRAINT df_fee_ob_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_fee_student_obligations PRIMARY KEY (id),
    CONSTRAINT fk_fee_ob_account FOREIGN KEY (account_id) REFERENCES dbo.fee_student_accounts (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_ob_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_ob_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_ob_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_ob_term FOREIGN KEY (term_id) REFERENCES dbo.terms (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_ob_catalog FOREIGN KEY (fee_catalog_id) REFERENCES dbo.fee_catalog_items (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_ob_section FOREIGN KEY (section_id) REFERENCES dbo.sections (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_ob_actor FOREIGN KEY (assessed_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_fee_ob_assessed CHECK (assessed_amount > 0.00),
    CONSTRAINT ck_fee_ob_paid CHECK (paid_amount >= 0.00),
    CONSTRAINT ck_fee_ob_waived CHECK (waived_amount >= 0.00),
    CONSTRAINT ck_fee_ob_rev CHECK (reversed_amount >= 0.00),
    CONSTRAINT ck_fee_ob_rem CHECK (remaining_balance >= 0.00),
    CONSTRAINT ck_fee_ob_no_fund25 CHECK (fund_code <> N'25'),
    CONSTRAINT ck_fee_ob_category CHECK (fee_category IN (
        N'course_lab', N'device_damage', N'device_protection', N'athletics', N'ap_ib_exam',
        N'field_trip', N'library_textbook', N'activity_club', N'parking', N'other'
    )),
    CONSTRAINT ck_fee_ob_status CHECK (status IN (N'open', N'partially_paid', N'paid', N'waived', N'reversed'))
);

CREATE UNIQUE INDEX ux_fee_obligations_idem
    ON dbo.fee_student_obligations (idempotency_key) WHERE idempotency_key IS NOT NULL;
CREATE INDEX ix_fee_obligations_student_year
    ON dbo.fee_student_obligations (student_id, school_year_id, status) INCLUDE (remaining_balance, fee_category, fund_code);
CREATE INDEX ix_fee_obligations_school_status
    ON dbo.fee_student_obligations (school_id, status, due_on) INCLUDE (student_id, remaining_balance);

-- 5. Blind daily cash drawers & dual-control deposit verification.
CREATE TABLE dbo.fee_cash_drawers (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    school_id               BIGINT        NOT NULL,
    terminal_label          NVARCHAR(60)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    business_date           DATE          NOT NULL,
    cashier_user_id         BIGINT        NOT NULL,
    opened_at               DATETIME2(3)  NOT NULL CONSTRAINT df_fee_drw_opened DEFAULT SYSUTCDATETIME(),
    closed_at               DATETIME2(3)  NULL,
    opening_float           DECIMAL(10,2) NOT NULL CONSTRAINT df_fee_drw_float DEFAULT 50.00,
    counted_cash            DECIMAL(10,2) NULL,
    counted_check           DECIMAL(10,2) NULL,
    counted_check_qty       SMALLINT      NULL,
    counted_card_terminal   DECIMAL(10,2) NULL,
    denomination_json       NVARCHAR(1000) NULL,
    expected_cash           DECIMAL(10,2) NULL,
    expected_check          DECIMAL(10,2) NULL,
    expected_card_terminal  DECIMAL(10,2) NULL,
    cash_variance           DECIMAL(10,2) NULL,
    check_variance          DECIMAL(10,2) NULL,
    card_terminal_variance  DECIMAL(10,2) NULL,
    fund_split_json         NVARCHAR(1000) NULL,
    variance_explanation    NVARCHAR(500) COLLATE Latin1_General_100_CI_AI_SC NULL,
    status                  NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_fee_drw_status DEFAULT N'open',
    verified_by_user_id     BIGINT        NULL,
    verified_at             DATETIME2(3)  NULL,
    bank_deposit_bag_ref    NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL,
    deposited_on            DATE          NULL,
    row_version             ROWVERSION    NOT NULL,
    updated_at              DATETIME2(3)  NOT NULL CONSTRAINT df_fee_drw_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_fee_cash_drawers PRIMARY KEY (id),
    CONSTRAINT fk_fee_drw_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_drw_cashier FOREIGN KEY (cashier_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_drw_verifier FOREIGN KEY (verified_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_fee_drw_float CHECK (opening_float >= 0.00),
    CONSTRAINT ck_fee_drw_status CHECK (status IN (N'open', N'submitted', N'submitted_variance', N'verified')),
    CONSTRAINT ck_fee_drw_dual_control CHECK (verified_by_user_id IS NULL OR verified_by_user_id <> cashier_user_id),
    CONSTRAINT ck_fee_drw_denom_json CHECK (denomination_json IS NULL OR ISJSON(denomination_json) = 1),
    CONSTRAINT ck_fee_drw_fund_json CHECK (fund_split_json IS NULL OR ISJSON(fund_split_json) = 1)
);

CREATE UNIQUE INDEX ux_fee_cash_drawers_one_open
    ON dbo.fee_cash_drawers (school_id, cashier_user_id) WHERE status = N'open';
CREATE INDEX ix_fee_cash_drawers_school_date
    ON dbo.fee_cash_drawers (school_id, business_date DESC, status);

-- 6. Online payment gateways (Phase 2 ready; credentials encrypted via AuthSecrets).
CREATE TABLE dbo.fee_payment_gateways (
    id                      BIGINT IDENTITY(1,1) NOT NULL,
    provider_key            NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    display_name            NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    fund_scope              NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_fee_gw_scope DEFAULT N'all',
    mode                    NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_fee_gw_mode DEFAULT N'sandbox',
    credentials_ciphertext  NVARCHAR(MAX) NOT NULL,
    convenience_fee_flat    DECIMAL(10,2) NOT NULL CONSTRAINT df_fee_gw_flat DEFAULT 0.00,
    convenience_fee_bps     SMALLINT      NOT NULL CONSTRAINT df_fee_gw_bps DEFAULT 0,
    fee_paid_by             NVARCHAR(16)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_fee_gw_paidby DEFAULT N'district',
    min_payment_amount      DECIMAL(10,2) NOT NULL CONSTRAINT df_fee_gw_min DEFAULT 1.00,
    active                  BIT           NOT NULL CONSTRAINT df_fee_gw_active DEFAULT 0,
    row_version             ROWVERSION    NOT NULL,
    created_at              DATETIME2(3)  NOT NULL CONSTRAINT df_fee_gw_created DEFAULT SYSUTCDATETIME(),
    updated_at              DATETIME2(3)  NOT NULL CONSTRAINT df_fee_gw_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_fee_payment_gateways PRIMARY KEY (id),
    CONSTRAINT ck_fee_gw_scope CHECK (fund_scope IN (N'all', N'fund_11', N'fund_29')),
    CONSTRAINT ck_fee_gw_mode CHECK (mode IN (N'sandbox', N'live')),
    CONSTRAINT ck_fee_gw_paidby CHECK (fee_paid_by IN (N'district', N'guardian')),
    CONSTRAINT ck_fee_gw_flat CHECK (convenience_fee_flat >= 0.00),
    CONSTRAINT ck_fee_gw_bps CHECK (convenience_fee_bps >= 0 AND convenience_fee_bps <= 1500),
    CONSTRAINT ck_fee_gw_min CHECK (min_payment_amount >= 0.01)
);

CREATE UNIQUE INDEX ux_fee_payment_gateways_active_scope
    ON dbo.fee_payment_gateways (fund_scope) WHERE active = 1;

-- 7. Consolidated receipt headers (1 receipt may cover multiple household siblings & split tenders).
CREATE TABLE dbo.fee_receipts (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    receipt_number      NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    school_id           BIGINT         NOT NULL,
    drawer_id           BIGINT         NULL,
    payment_intent_id   BIGINT         NULL,
    payer_name          NVARCHAR(200)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    payer_guardian_id   BIGINT         NULL,
    total_amount        DECIMAL(10,2)  NOT NULL,
    tender_summary_json NVARCHAR(1000) NOT NULL,
    cashier_user_id     BIGINT         NULL,
    receipt_note        NVARCHAR(300)  COLLATE Latin1_General_100_CI_AI_SC NULL,
    reprint_count       INT            NOT NULL CONSTRAINT df_fee_rcpt_reprint DEFAULT 0,
    status              NVARCHAR(20)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_fee_rcpt_status DEFAULT N'active',
    issued_at           DATETIME2(3)   NOT NULL CONSTRAINT df_fee_rcpt_issued DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_fee_receipts PRIMARY KEY (id),
    CONSTRAINT uq_fee_receipts_number UNIQUE (receipt_number),
    CONSTRAINT fk_fee_rcpt_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_rcpt_drawer FOREIGN KEY (drawer_id) REFERENCES dbo.fee_cash_drawers (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_rcpt_guardian FOREIGN KEY (payer_guardian_id) REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_rcpt_cashier FOREIGN KEY (cashier_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_fee_rcpt_total CHECK (total_amount > 0.00),
    CONSTRAINT ck_fee_rcpt_tender_json CHECK (ISJSON(tender_summary_json) = 1),
    CONSTRAINT ck_fee_rcpt_reprint CHECK (reprint_count >= 0),
    CONSTRAINT ck_fee_rcpt_status CHECK (status IN (N'active', N'voided', N'nsf_reversed'))
);

CREATE INDEX ix_fee_receipts_drawer ON dbo.fee_receipts (drawer_id, issued_at DESC) WHERE drawer_id IS NOT NULL;
CREATE INDEX ix_fee_receipts_school ON dbo.fee_receipts (school_id, issued_at DESC);

-- 8. Online hosted-checkout intents (Phase 2 ready).
CREATE TABLE dbo.fee_payment_intents (
    id                     BIGINT IDENTITY(1,1) NOT NULL,
    intent_uuid            CHAR(36)      COLLATE Latin1_General_100_CS_AS NOT NULL,
    gateway_id             BIGINT        NOT NULL,
    payer_user_id          BIGINT        NOT NULL,
    payer_guardian_id      BIGINT        NULL,
    provider_session_id    NVARCHAR(160) COLLATE Latin1_General_100_CS_AS NULL,
    allocations_json       NVARCHAR(MAX) NOT NULL,
    subtotal_amount        DECIMAL(10,2) NOT NULL,
    convenience_fee_amount DECIMAL(10,2) NOT NULL CONSTRAINT df_fee_pi_conv DEFAULT 0.00,
    total_charged_amount   DECIMAL(10,2) NOT NULL,
    status                 NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_fee_pi_status DEFAULT N'pending',
    receipt_id             BIGINT        NULL,
    settled_at             DATETIME2(3)  NULL,
    created_at             DATETIME2(3)  NOT NULL CONSTRAINT df_fee_pi_created DEFAULT SYSUTCDATETIME(),
    updated_at             DATETIME2(3)  NOT NULL CONSTRAINT df_fee_pi_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_fee_payment_intents PRIMARY KEY (id),
    CONSTRAINT uq_fee_payment_intents_uuid UNIQUE (intent_uuid),
    CONSTRAINT fk_fee_pi_gateway FOREIGN KEY (gateway_id) REFERENCES dbo.fee_payment_gateways (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_pi_user FOREIGN KEY (payer_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_pi_guardian FOREIGN KEY (payer_guardian_id) REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_pi_receipt FOREIGN KEY (receipt_id) REFERENCES dbo.fee_receipts (id) ON DELETE NO ACTION,
    CONSTRAINT ck_fee_pi_alloc_json CHECK (ISJSON(allocations_json) = 1),
    CONSTRAINT ck_fee_pi_amounts CHECK (subtotal_amount > 0.00 AND convenience_fee_amount >= 0.00 AND total_charged_amount >= subtotal_amount),
    CONSTRAINT ck_fee_pi_status CHECK (status IN (N'pending', N'succeeded', N'failed', N'expired', N'refunded', N'disputed'))
);

ALTER TABLE dbo.fee_receipts ADD
    CONSTRAINT fk_fee_rcpt_intent FOREIGN KEY (payment_intent_id) REFERENCES dbo.fee_payment_intents (id) ON DELETE NO ACTION;

-- 9. Idempotent inbound payment webhook events (Phase 2 ready).
CREATE TABLE dbo.fee_payment_webhook_events (
    id                BIGINT IDENTITY(1,1) NOT NULL,
    gateway_id        BIGINT        NOT NULL,
    provider_event_id NVARCHAR(160) COLLATE Latin1_General_100_CS_AS NOT NULL,
    event_type        NVARCHAR(80)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    intent_id         BIGINT        NULL,
    payload_sha256    CHAR(64)      COLLATE Latin1_General_100_CS_AS NOT NULL,
    processed_at      DATETIME2(3)  NOT NULL CONSTRAINT df_fee_whe_proc DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_fee_payment_webhook_events PRIMARY KEY (id),
    CONSTRAINT uq_fee_webhook_gateway_event UNIQUE (gateway_id, provider_event_id),
    CONSTRAINT fk_fee_whe_gateway FOREIGN KEY (gateway_id) REFERENCES dbo.fee_payment_gateways (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_whe_intent FOREIGN KEY (intent_id) REFERENCES dbo.fee_payment_intents (id) ON DELETE NO ACTION
);

-- 10. APPEND-ONLY (THROW 51020) immutable student fee ledger transactions.
CREATE TABLE dbo.fee_ledger_transactions (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    account_id          BIGINT        NOT NULL,
    student_id          BIGINT        NOT NULL,
    school_id           BIGINT        NOT NULL,
    school_year_id      BIGINT        NOT NULL,
    txn_type            NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    subtype_code        NVARCHAR(40)  COLLATE Latin1_General_100_CI_AS NULL,
    signed_amount       DECIMAL(10,2) NOT NULL,
    balance_after       DECIMAL(10,2) NOT NULL,
    tender_type         NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NULL,
    check_number        NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NULL,
    terminal_auth_ref   NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NULL,
    obligation_id       BIGINT        NULL,
    receipt_id          BIGINT        NULL,
    drawer_id           BIGINT        NULL,
    payment_intent_id   BIGINT        NULL,
    reverses_txn_id     BIGINT        NULL,
    transfer_pair_uuid  CHAR(36)      COLLATE Latin1_General_100_CS_AS NULL,
    memo                NVARCHAR(300) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    actor_user_id       BIGINT        NULL,
    posted_at           DATETIME2(3)  NOT NULL CONSTRAINT df_fee_ltx_posted DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_fee_ledger_transactions PRIMARY KEY (id),
    CONSTRAINT fk_fee_ltx_account FOREIGN KEY (account_id) REFERENCES dbo.fee_student_accounts (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_ltx_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_ltx_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_ltx_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_ltx_obligation FOREIGN KEY (obligation_id) REFERENCES dbo.fee_student_obligations (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_ltx_receipt FOREIGN KEY (receipt_id) REFERENCES dbo.fee_receipts (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_ltx_drawer FOREIGN KEY (drawer_id) REFERENCES dbo.fee_cash_drawers (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_ltx_intent FOREIGN KEY (payment_intent_id) REFERENCES dbo.fee_payment_intents (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_ltx_reverses FOREIGN KEY (reverses_txn_id) REFERENCES dbo.fee_ledger_transactions (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_ltx_actor FOREIGN KEY (actor_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_fee_ltx_type CHECK (txn_type IN (
        N'charge', N'payment', N'waiver', N'refund', N'void_reversal', N'adjustment'
    )),
    CONSTRAINT ck_fee_ltx_nonzero CHECK (signed_amount <> 0.00),
    CONSTRAINT ck_fee_ltx_tender CHECK (tender_type IS NULL OR tender_type IN (
        N'cash', N'check', N'card_terminal', N'money_order', N'online_card', N'online_ach', N'split', N'none'
    ))
);

CREATE INDEX ix_fee_ledger_student_posted ON dbo.fee_ledger_transactions (student_id, posted_at DESC, id DESC);
CREATE INDEX ix_fee_ledger_drawer ON dbo.fee_ledger_transactions (drawer_id, txn_type) WHERE drawer_id IS NOT NULL;
CREATE INDEX ix_fee_ledger_receipt ON dbo.fee_ledger_transactions (receipt_id) WHERE receipt_id IS NOT NULL;

-- 11. APPEND-ONLY (THROW 51020) ledger-to-obligation allocation rows.
CREATE TABLE dbo.fee_ledger_allocations (
    id               BIGINT IDENTITY(1,1) NOT NULL,
    ledger_txn_id    BIGINT        NOT NULL,
    obligation_id    BIGINT        NOT NULL,
    allocated_amount DECIMAL(10,2) NOT NULL,
    created_at       DATETIME2(3)  NOT NULL CONSTRAINT df_fee_la_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_fee_ledger_allocations PRIMARY KEY (id),
    CONSTRAINT fk_fee_la_txn FOREIGN KEY (ledger_txn_id) REFERENCES dbo.fee_ledger_transactions (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_la_obligation FOREIGN KEY (obligation_id) REFERENCES dbo.fee_student_obligations (id) ON DELETE NO ACTION,
    CONSTRAINT ck_fee_la_nonzero CHECK (allocated_amount <> 0.00)
);

CREATE INDEX ix_fee_ledger_alloc_ob ON dbo.fee_ledger_allocations (obligation_id, id);
CREATE INDEX ix_fee_ledger_alloc_txn ON dbo.fee_ledger_allocations (ledger_txn_id);

-- 12. Immutable MPSAM General Ledger export batches.
CREATE TABLE dbo.fee_gl_export_batches (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    batch_number        NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    school_year_id      BIGINT        NOT NULL,
    school_id           BIGINT        NULL,
    export_format       NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    period_start        DATE          NOT NULL,
    period_end          DATE          NOT NULL,
    line_count          INT           NOT NULL,
    total_debits        DECIMAL(12,2) NOT NULL,
    total_credits       DECIMAL(12,2) NOT NULL,
    sha256_hex          CHAR(64)      COLLATE Latin1_General_100_CS_AS NOT NULL,
    exported_by_user_id BIGINT        NOT NULL,
    exported_at         DATETIME2(3)  NOT NULL CONSTRAINT df_fee_glb_exported DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_fee_gl_export_batches PRIMARY KEY (id),
    CONSTRAINT uq_fee_gl_export_batches_num UNIQUE (batch_number),
    CONSTRAINT fk_fee_glb_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_glb_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_glb_user FOREIGN KEY (exported_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_fee_glb_format CHECK (export_format IN (
        N'mpsam-standard-v1', N'munis-v1', N'bsa-v1', N'smart-v1', N'sds-v1'
    )),
    CONSTRAINT ck_fee_glb_dates CHECK (period_end >= period_start),
    CONSTRAINT ck_fee_glb_lines CHECK (line_count > 0),
    CONSTRAINT ck_fee_glb_balanced CHECK (total_debits = total_credits AND total_debits >= 0.00)
);

-- 13. APPEND-ONLY (THROW 51020) balanced MPSAM double-entry GL journal lines.
CREATE TABLE dbo.fee_gl_journal_lines (
    id                BIGINT IDENTITY(1,1) NOT NULL,
    ledger_txn_id     BIGINT        NOT NULL,
    school_id         BIGINT        NOT NULL,
    school_year_id    BIGINT        NOT NULL,
    posting_date      DATE          NOT NULL,
    fund_code         NVARCHAR(8)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    function_code     NVARCHAR(8)   COLLATE Latin1_General_100_CI_AS NULL,
    object_code       NVARCHAR(8)   COLLATE Latin1_General_100_CI_AS NULL,
    program_code      NVARCHAR(8)   COLLATE Latin1_General_100_CI_AS NULL,
    grant_code        NVARCHAR(8)   COLLATE Latin1_General_100_CI_AS NULL,
    school_eem_code   NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NULL,
    gl_account_string NVARCHAR(64)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    debit_amount      DECIMAL(10,2) NOT NULL CONSTRAINT df_fee_gl_dr DEFAULT 0.00,
    credit_amount     DECIMAL(10,2) NOT NULL CONSTRAINT df_fee_gl_cr DEFAULT 0.00,
    line_description  NVARCHAR(200) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    created_at        DATETIME2(3)  NOT NULL CONSTRAINT df_fee_gl_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_fee_gl_journal_lines PRIMARY KEY (id),
    CONSTRAINT fk_fee_gl_txn FOREIGN KEY (ledger_txn_id) REFERENCES dbo.fee_ledger_transactions (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_gl_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_gl_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT ck_fee_gl_no_fund25 CHECK (fund_code <> N'25'),
    CONSTRAINT ck_fee_gl_nonneg CHECK (debit_amount >= 0.00 AND credit_amount >= 0.00),
    CONSTRAINT ck_fee_gl_one_side CHECK (
        (debit_amount > 0.00 AND credit_amount = 0.00) OR (credit_amount > 0.00 AND debit_amount = 0.00)
    )
);

CREATE INDEX ix_fee_gl_lines_date ON dbo.fee_gl_journal_lines (school_year_id, posting_date, school_id, fund_code);
CREATE INDEX ix_fee_gl_lines_txn ON dbo.fee_gl_journal_lines (ledger_txn_id);

-- 14. APPEND-ONLY (THROW 51020) export-watermark bridge ensuring every GL line exports at most once.
CREATE TABLE dbo.fee_gl_export_batch_lines (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    export_batch_id    BIGINT       NOT NULL,
    gl_journal_line_id BIGINT       NOT NULL,
    created_at         DATETIME2(3) NOT NULL CONSTRAINT df_fee_glbl_created DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_fee_gl_export_batch_lines PRIMARY KEY (id),
    CONSTRAINT uq_fee_gl_export_batch_lines_line UNIQUE (gl_journal_line_id),
    CONSTRAINT fk_fee_glbl_batch FOREIGN KEY (export_batch_id) REFERENCES dbo.fee_gl_export_batches (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_glbl_line FOREIGN KEY (gl_journal_line_id) REFERENCES dbo.fee_gl_journal_lines (id) ON DELETE NO ACTION
);

CREATE INDEX ix_fee_glbl_batch ON dbo.fee_gl_export_batch_lines (export_batch_id);

-- 15. Athletic seasons & season-level household cap overrides.
CREATE TABLE dbo.fee_athletic_seasons (
    id                            BIGINT IDENTITY(1,1) NOT NULL,
    school_year_id                BIGINT        NOT NULL,
    school_id                     BIGINT        NULL,
    season_code                   NVARCHAR(20)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    display_name                  NVARCHAR(80)  COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    starts_on                     DATE          NOT NULL,
    ends_on                       DATE          NOT NULL,
    withdrawal_refund_cutoff_on   DATE          NULL,
    household_season_cap_override DECIMAL(10,2) NULL,
    active                        BIT           NOT NULL CONSTRAINT df_fee_as_active DEFAULT 1,
    row_version                   ROWVERSION    NOT NULL,
    created_at                    DATETIME2(3)  NOT NULL CONSTRAINT df_fee_as_created DEFAULT SYSUTCDATETIME(),
    updated_at                    DATETIME2(3)  NOT NULL CONSTRAINT df_fee_as_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_fee_athletic_seasons PRIMARY KEY (id),
    CONSTRAINT uq_fee_athletic_seasons_key UNIQUE (school_year_id, school_id, season_code),
    CONSTRAINT fk_fee_as_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_as_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT ck_fee_as_code CHECK (season_code IN (N'fall', N'winter', N'spring', N'year_round')),
    CONSTRAINT ck_fee_as_dates CHECK (ends_on >= starts_on),
    CONSTRAINT ck_fee_as_cap CHECK (household_season_cap_override IS NULL OR household_season_cap_override >= 0.00)
);

-- 16. Athletic programs / teams linked to a catalog fee item.
CREATE TABLE dbo.fee_athletic_programs (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    season_id          BIGINT        NOT NULL,
    school_id          BIGINT        NOT NULL,
    sport_name         NVARCHAR(100) COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
    level_code         NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    fee_catalog_id     BIGINT        NOT NULL,
    coach_user_id      BIGINT        NULL,
    requires_clearance BIT           NOT NULL CONSTRAINT df_fee_ap_req DEFAULT 1,
    active             BIT           NOT NULL CONSTRAINT df_fee_ap_active DEFAULT 1,
    row_version        ROWVERSION    NOT NULL,
    created_at         DATETIME2(3)  NOT NULL CONSTRAINT df_fee_ap_created DEFAULT SYSUTCDATETIME(),
    updated_at         DATETIME2(3)  NOT NULL CONSTRAINT df_fee_ap_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_fee_athletic_programs PRIMARY KEY (id),
    CONSTRAINT fk_fee_ap_season FOREIGN KEY (season_id) REFERENCES dbo.fee_athletic_seasons (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_ap_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_ap_catalog FOREIGN KEY (fee_catalog_id) REFERENCES dbo.fee_catalog_items (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_ap_coach FOREIGN KEY (coach_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_fee_ap_level CHECK (level_code IN (N'varsity', N'jv', N'freshman', N'middle_school', N'club'))
);

CREATE INDEX ix_fee_athletic_programs_season ON dbo.fee_athletic_programs (season_id, school_id, active);

-- 17. Athletic roster enrollments linked to student obligation & household cap group.
CREATE TABLE dbo.fee_athletic_enrollments (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    program_id          BIGINT       NOT NULL,
    student_id          BIGINT       NOT NULL,
    school_year_id      BIGINT       NOT NULL,
    household_cap_key   NVARCHAR(64) COLLATE Latin1_General_100_CI_AS NOT NULL,
    obligation_id       BIGINT       NULL,
    roster_status       NVARCHAR(20) COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_fee_ae_status DEFAULT N'active',
    enrolled_at         DATETIME2(3) NOT NULL CONSTRAINT df_fee_ae_enrolled DEFAULT SYSUTCDATETIME(),
    status_changed_at   DATETIME2(3) NULL,
    enrolled_by_user_id BIGINT       NULL,
    row_version         ROWVERSION   NOT NULL,
    CONSTRAINT pk_fee_athletic_enrollments PRIMARY KEY (id),
    CONSTRAINT uq_fee_athletic_enrollments_prog_stu UNIQUE (program_id, student_id),
    CONSTRAINT fk_fee_ae_program FOREIGN KEY (program_id) REFERENCES dbo.fee_athletic_programs (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_ae_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_ae_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_ae_obligation FOREIGN KEY (obligation_id) REFERENCES dbo.fee_student_obligations (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_ae_actor FOREIGN KEY (enrolled_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_fee_ae_status CHECK (roster_status IN (N'active', N'cut', N'withdrawn'))
);

CREATE INDEX ix_fee_athletic_enrollments_cap ON dbo.fee_athletic_enrollments (school_year_id, household_cap_key, roster_status);

ALTER TABLE dbo.fee_student_obligations ADD
    CONSTRAINT fk_fee_ob_athletic_enr FOREIGN KEY (athletic_enrollment_id) REFERENCES dbo.fee_athletic_enrollments (id) ON DELETE NO ACTION;

-- 18. Tier-3 Confidential automatic fee-waiver entitlements (AES-256-GCM notes; zero FRPL strings in operational views).
CREATE TABLE dbo.fee_waiver_entitlements (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    student_id         BIGINT        NOT NULL,
    school_year_id     BIGINT        NOT NULL,
    waiver_tier        NVARCHAR(24)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    basis_category     NVARCHAR(32)  COLLATE Latin1_General_100_CI_AS NOT NULL,
    effective_from     DATE          NOT NULL,
    effective_to       DATE          NULL,
    active             BIT           NOT NULL CONSTRAINT df_fee_we_active DEFAULT 1,
    notes_ciphertext   NVARCHAR(MAX) NULL,
    kek_version        NVARCHAR(64)  COLLATE Latin1_General_100_CS_AS NULL,
    granted_by_user_id BIGINT        NULL,
    row_version        ROWVERSION    NOT NULL,
    created_at         DATETIME2(3)  NOT NULL CONSTRAINT df_fee_we_created DEFAULT SYSUTCDATETIME(),
    updated_at         DATETIME2(3)  NOT NULL CONSTRAINT df_fee_we_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_fee_waiver_entitlements PRIMARY KEY (id),
    CONSTRAINT fk_fee_we_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_we_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_we_actor FOREIGN KEY (granted_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_fee_we_tier CHECK (waiver_tier IN (N'tier_a_full', N'tier_b_partial')),
    CONSTRAINT ck_fee_we_basis CHECK (basis_category IN (
        N'district_waiver_program', N'mckinney_vento_foster', N'hardship_approved', N'nutrition_bridge'
    )),
    CONSTRAINT ck_fee_we_dates CHECK (effective_to IS NULL OR effective_to >= effective_from)
);

CREATE UNIQUE INDEX ux_fee_waiver_entitlements_active
    ON dbo.fee_waiver_entitlements (student_id, school_year_id) WHERE active = 1;

-- 19. Tier-3 Confidential guardian/desk hardship & fee-waiver requests (AES-256-GCM evidence).
CREATE TABLE dbo.fee_waiver_requests (
    id                     BIGINT IDENTITY(1,1) NOT NULL,
    request_number         NVARCHAR(32)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    student_id             BIGINT         NOT NULL,
    school_id              BIGINT         NOT NULL,
    school_year_id         BIGINT         NOT NULL,
    submitted_by_user_id   BIGINT         NOT NULL,
    submission_channel     NVARCHAR(20)   COLLATE Latin1_General_100_CI_AS NOT NULL,
    obligation_ids_json    NVARCHAR(1000) NOT NULL,
    evidence_ciphertext    NVARCHAR(MAX)  NOT NULL,
    kek_version            NVARCHAR(64)   COLLATE Latin1_General_100_CS_AS NOT NULL,
    status                 NVARCHAR(24)   COLLATE Latin1_General_100_CI_AS NOT NULL CONSTRAINT df_fee_wr_status DEFAULT N'pending',
    approved_pct           DECIMAL(5,2)   NULL,
    reviewed_by_user_id    BIGINT         NULL,
    reviewed_at            DATETIME2(3)   NULL,
    guardian_response_note NVARCHAR(500)  COLLATE Latin1_General_100_CI_AI_SC NULL,
    submitted_at           DATETIME2(3)   NOT NULL CONSTRAINT df_fee_wr_submitted DEFAULT SYSUTCDATETIME(),
    row_version            ROWVERSION     NOT NULL,
    updated_at             DATETIME2(3)   NOT NULL CONSTRAINT df_fee_wr_updated DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_fee_waiver_requests PRIMARY KEY (id),
    CONSTRAINT uq_fee_waiver_requests_num UNIQUE (request_number),
    CONSTRAINT fk_fee_wr_student FOREIGN KEY (student_id) REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_wr_school FOREIGN KEY (school_id) REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_wr_year FOREIGN KEY (school_year_id) REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_wr_submitter FOREIGN KEY (submitted_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT fk_fee_wr_reviewer FOREIGN KEY (reviewed_by_user_id) REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_fee_wr_channel CHECK (submission_channel IN (N'front_desk', N'parent_portal', N'student_portal')),
    CONSTRAINT ck_fee_wr_obs_json CHECK (ISJSON(obligation_ids_json) = 1),
    CONSTRAINT ck_fee_wr_status CHECK (status IN (N'pending', N'approved_full', N'approved_partial', N'denied', N'withdrawn')),
    CONSTRAINT ck_fee_wr_pct CHECK (approved_pct IS NULL OR (approved_pct >= 0.00 AND approved_pct <= 100.00))
);

CREATE INDEX ix_fee_waiver_requests_school_status ON dbo.fee_waiver_requests (school_id, status, submitted_at);
GO

-- ---- C. Append-Only Immutability Triggers (THROW 51020) ------------------------------------------------

CREATE TRIGGER dbo.trg_fee_ledger_transactions_append_only
ON dbo.fee_ledger_transactions
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    THROW 51020, N'fee_ledger_transactions is append-only; post an offsetting void_reversal, refund, or adjustment instead.', 1;
END;
GO

CREATE TRIGGER dbo.trg_fee_ledger_allocations_append_only
ON dbo.fee_ledger_allocations
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    THROW 51020, N'fee_ledger_allocations is append-only; post an offsetting allocation via a reversal transaction instead.', 1;
END;
GO

CREATE TRIGGER dbo.trg_fee_gl_journal_lines_append_only
ON dbo.fee_gl_journal_lines
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    THROW 51020, N'fee_gl_journal_lines is append-only; post offsetting double-entry GL lines instead.', 1;
END;
GO

CREATE TRIGGER dbo.trg_fee_gl_export_batch_lines_append_only
ON dbo.fee_gl_export_batch_lines
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    THROW 51020, N'fee_gl_export_batch_lines is append-only; exported GL watermarks cannot be altered or deleted.', 1;
END;
GO

-- ---- D. Record-Changes Audit Triggers (SHA-256 ONLY on ciphertext columns) -----------------------------

CREATE TRIGGER dbo.trg_fee_district_settings_record_changes
ON dbo.fee_district_settings
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'fee_district_settings', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'gl_accounting_basis', CAST(d.gl_accounting_basis AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.gl_accounting_basis AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'default_cash_gl_fund11', CAST(d.default_cash_gl_fund11 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.default_cash_gl_fund11 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'default_cash_gl_fund29', CAST(d.default_cash_gl_fund29 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.default_cash_gl_fund29 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'drawer_variance_tolerance', CAST(d.drawer_variance_tolerance AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.drawer_variance_tolerance AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'nsf_fee_amount', CAST(d.nsf_fee_amount AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.nsf_fee_amount AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'student_athletic_annual_cap', CAST(d.student_athletic_annual_cap AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.student_athletic_annual_cap AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'household_athletic_season_cap', CAST(d.household_athletic_season_cap AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.household_athletic_season_cap AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'household_athletic_annual_cap', CAST(d.household_athletic_annual_cap AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.household_athletic_annual_cap AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_fee_catalog_items_record_changes
ON dbo.fee_catalog_items
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'fee_catalog_items', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'item_code', CAST(d.item_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.item_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'title', CAST(d.title AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.title AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'fee_category', CAST(d.fee_category AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.fee_category AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'default_amount', CAST(d.default_amount AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.default_amount AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'fund_code', CAST(d.fund_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.fund_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'gl_revenue_account', CAST(d.gl_revenue_account AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.gl_revenue_account AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'waiver_eligible', CAST(d.waiver_eligible AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.waiver_eligible AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_fee_student_accounts_record_changes
ON dbo.fee_student_accounts
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'fee_student_accounts', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'current_balance', CAST(d.current_balance AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.current_balance AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'check_payment_blocked', CAST(d.check_payment_blocked AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.check_payment_blocked AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'cap_group_override_key', CAST(d.cap_group_override_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.cap_group_override_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_fee_student_obligations_record_changes
ON dbo.fee_student_obligations
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'fee_student_obligations', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'assessed_amount', CAST(d.assessed_amount AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.assessed_amount AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'paid_amount', CAST(d.paid_amount AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.paid_amount AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'waived_amount', CAST(d.waived_amount AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.waived_amount AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'reversed_amount', CAST(d.reversed_amount AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.reversed_amount AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'remaining_balance', CAST(d.remaining_balance AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.remaining_balance AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_fee_receipts_record_changes
ON dbo.fee_receipts
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'fee_receipts', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'receipt_number', CAST(d.receipt_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.receipt_number AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'total_amount', CAST(d.total_amount AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.total_amount AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'reprint_count', CAST(d.reprint_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.reprint_count AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_fee_cash_drawers_record_changes
ON dbo.fee_cash_drawers
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'fee_cash_drawers', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'counted_cash', CAST(d.counted_cash AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.counted_cash AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'expected_cash', CAST(d.expected_cash AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.expected_cash AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'cash_variance', CAST(d.cash_variance AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.cash_variance AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'verified_by_user_id', CAST(d.verified_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.verified_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'bank_deposit_bag_ref', CAST(d.bank_deposit_bag_ref AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.bank_deposit_bag_ref AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE TRIGGER dbo.trg_fee_athletic_enrollments_record_changes
ON dbo.fee_athletic_enrollments
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'fee_athletic_enrollments', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'program_id', CAST(d.program_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.program_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'roster_status', CAST(d.roster_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.roster_status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'obligation_id', CAST(d.obligation_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.obligation_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Tier-3 confidential waiver entitlements trigger: SHA-256 hash ONLY on notes_ciphertext (never plaintext/ciphertext).
CREATE TRIGGER dbo.trg_fee_waiver_entitlements_record_changes
ON dbo.fee_waiver_entitlements
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'fee_waiver_entitlements', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'waiver_tier', CAST(d.waiver_tier AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.waiver_tier AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active', CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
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

-- Tier-3 confidential waiver requests trigger: SHA-256 hash ONLY on evidence_ciphertext.
CREATE TRIGGER dbo.trg_fee_waiver_requests_record_changes
ON dbo.fee_waiver_requests
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'fee_waiver_requests', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'status', CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'approved_pct', CAST(d.approved_pct AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.approved_pct AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'kek_version', CAST(d.kek_version AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.kek_version AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'evidence_ciphertext_sha256',
            CASE WHEN d.evidence_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.evidence_ciphertext), 2) END COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.evidence_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.evidence_ciphertext), 2) END COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- Online payment gateways trigger: SHA-256 hash ONLY on credentials_ciphertext.
CREATE TRIGGER dbo.trg_fee_payment_gateways_record_changes
ON dbo.fee_payment_gateways
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'fee_payment_gateways', COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name, c.old_value, c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'provider_key', CAST(d.provider_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.provider_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'fund_scope', CAST(d.fund_scope AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.fund_scope AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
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

-- ---- E. Explicit DENY to sis_query on all 19 base tables -----------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.fee_district_settings TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.fee_catalog_items TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.fee_student_accounts TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.fee_student_obligations TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.fee_cash_drawers TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.fee_payment_gateways TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.fee_receipts TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.fee_payment_intents TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.fee_payment_webhook_events TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.fee_ledger_transactions TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.fee_ledger_allocations TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.fee_gl_export_batches TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.fee_gl_journal_lines TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.fee_gl_export_batch_lines TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.fee_athletic_seasons TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.fee_athletic_programs TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.fee_athletic_enrollments TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.fee_waiver_entitlements TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.fee_waiver_requests TO sis_query;
GO
