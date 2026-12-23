-- District database: Charter & School-of-Choice Cryptographic Lottery Engine (V095).
--
-- Wave 7 Track 17A (T3-02):
--   * Dual-seeds 2 permissions (sort_order 3220, 3230) into BOTH dbo.permissions and
--     dbo.role_permissions using COLLATE DATABASE_DEFAULT:
--       - lottery.manage (3220, area = N'enrollment', sensitive = 1,
--                         default_role_keys = N'district_admin,school_admin,registrar')
--       - lottery.audit  (3230, area = N'enrollment', sensitive = 0,
--                         default_role_keys = N'district_admin,school_admin,registrar,auditor')
--   * Creates 5 base tables:
--       1. dbo.lottery_cycles          -- School-of-Choice / charter lottery cycles & seed commitments
--       2. dbo.lottery_applications    -- Applicant entries, opaque lookup codes, priority tiers & ranks
--       3. dbo.lottery_waitlist_offers -- Seat offers, expiry windows & atomic waitlist promotion chain
--       4. dbo.lottery_draw_audit_log  -- Append-only SHA-256 hash-chained lottery audit ledger
--       5. dbo.lottery_priority_proofs -- Statutory priority tier verification records
--   * Immutability guard (THROW 52095):
--       - dbo.trg_lottery_draw_audit_log_immutable (AFTER UPDATE, DELETE -> THROW 52095)
--   * Set-based dbo.record_changes audit triggers on all 4 mutable base tables:
--       lottery_cycles, lottery_applications, lottery_waitlist_offers, and lottery_priority_proofs.
--   * Explicit DENY SELECT, INSERT, UPDATE, DELETE to sis_query on all 5 base tables.
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs; DATETIME2(3) UTC (SYSUTCDATETIME()); ON DELETE NO ACTION on every FK;
--     exact numeric types only (INT/BIGINT/BIT — zero approximate numeric types);
--     ISJSON(...) = 1 on every JSON column; COLLATE DATABASE_DEFAULT on cross-table string comparisons;
--     zero DB-level RLS policies.

-- ---- A. Permission Dual-Seed (sort_order 3220, 3230) ---------------------------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'lottery.manage', N'enrollment', N'Manage charter & choice lotteries',
     N'Create and open School-of-Choice and charter lottery cycles, submit applications, verify statutory priority tiers, commit draw seeds, execute deterministic draws, and manage waitlist offers and Pre-Enrollment handoffs.',
     1, N'district_admin,school_admin,registrar', 3220),
    (N'lottery.audit', N'enrollment', N'Audit lottery hash chains & transcripts',
     N'Inspect lottery draw audit logs, verify SHA-256 hash chains and seed commitments, and export anonymized verification transcripts for independent replay.',
     0, N'district_admin,school_admin,registrar,pupil_accountant,data_admin', 3230)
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
    (N'lottery.manage', N'enrollment', N'district_admin,school_admin,registrar',         3220, 1),
    (N'lottery.audit',  N'enrollment', N'district_admin,school_admin,registrar,pupil_accountant,data_admin', 3230, 0)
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
WHERE p.sort_order IN (3220, 3230)
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. Base Table 1: dbo.lottery_cycles ---------------------------------------------------------------

IF OBJECT_ID(N'dbo.lottery_cycles', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.lottery_cycles (
        id                     BIGINT IDENTITY(1,1) NOT NULL,
        school_id              BIGINT               NOT NULL,
        school_year_id         BIGINT               NOT NULL,
        cycle_code             NVARCHAR(40)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        title                  NVARCHAR(160)        COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
        grade_level            NVARCHAR(10)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        seat_capacity          INT                  NOT NULL,
        opens_at               DATETIME2(3)         NOT NULL,
        closes_at              DATETIME2(3)         NOT NULL,
        offer_expiry_hours     INT                  NOT NULL
                               CONSTRAINT df_lottery_cycles_offer_expiry_hours DEFAULT 72,
        status                 NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                               CONSTRAINT df_lottery_cycles_status DEFAULT N'draft',
        seed_commitment_sha256 CHAR(64)             COLLATE Latin1_General_100_BIN2 NULL,
        revealed_seed_hex      CHAR(64)             COLLATE Latin1_General_100_BIN2 NULL,
        committed_at           DATETIME2(3)         NULL,
        drawn_at               DATETIME2(3)         NULL,
        created_by_user_id     BIGINT               NULL,
        created_at             DATETIME2(3)         NOT NULL
                               CONSTRAINT df_lottery_cycles_created_at DEFAULT SYSUTCDATETIME(),
        updated_at             DATETIME2(3)         NOT NULL
                               CONSTRAINT df_lottery_cycles_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_lottery_cycles PRIMARY KEY (id),
        CONSTRAINT uq_lottery_cycles_code UNIQUE (cycle_code),
        CONSTRAINT fk_lottery_cycles_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_lottery_cycles_school_year FOREIGN KEY (school_year_id)
            REFERENCES dbo.school_years (id) ON DELETE NO ACTION,
        CONSTRAINT fk_lottery_cycles_created_by FOREIGN KEY (created_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_lottery_cycles_code_nonblank CHECK (LEN(LTRIM(RTRIM(cycle_code))) > 0),
        CONSTRAINT ck_lottery_cycles_title_nonblank CHECK (LEN(LTRIM(RTRIM(title))) > 0),
        CONSTRAINT ck_lottery_cycles_grade_nonblank CHECK (LEN(LTRIM(RTRIM(grade_level))) > 0),
        CONSTRAINT ck_lottery_cycles_seat_capacity CHECK (seat_capacity >= 0),
        CONSTRAINT ck_lottery_cycles_window CHECK (closes_at >= opens_at),
        CONSTRAINT ck_lottery_cycles_offer_expiry_hours CHECK (offer_expiry_hours BETWEEN 1 AND 720),
        CONSTRAINT ck_lottery_cycles_status CHECK (status IN (
            N'draft', N'open', N'committed', N'drawn', N'closed'
        )),
        CONSTRAINT ck_lottery_cycles_seed_commitment_len CHECK (
            seed_commitment_sha256 IS NULL OR LEN(seed_commitment_sha256) = 64
        ),
        CONSTRAINT ck_lottery_cycles_revealed_seed_len CHECK (
            revealed_seed_hex IS NULL OR LEN(revealed_seed_hex) = 64
        ),
        CONSTRAINT ck_lottery_cycles_reveal_requires_commit CHECK (
            revealed_seed_hex IS NULL OR seed_commitment_sha256 IS NOT NULL
        )
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_lottery_cycles_school_year'
      AND object_id = OBJECT_ID(N'dbo.lottery_cycles')
)
BEGIN
    CREATE INDEX ix_lottery_cycles_school_year
        ON dbo.lottery_cycles (school_id, school_year_id, status, opens_at DESC, id DESC)
        INCLUDE (cycle_code, title, grade_level, seat_capacity, offer_expiry_hours, committed_at, drawn_at);
END;
GO

-- ---- C. Base Table 2: dbo.lottery_applications ---------------------------------------------------------

IF OBJECT_ID(N'dbo.lottery_applications', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.lottery_applications (
        id                       BIGINT IDENTITY(1,1) NOT NULL,
        cycle_id                 BIGINT               NOT NULL,
        public_lookup_code       NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        applicant_first_name     NVARCHAR(100)        COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
        applicant_last_name      NVARCHAR(100)        COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
        applicant_birth_date     DATE                 NOT NULL,
        guardian_name            NVARCHAR(160)        COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
        guardian_email           NVARCHAR(320)        COLLATE Latin1_General_100_CI_AS NULL,
        guardian_phone           NVARCHAR(30)         NULL,
        priority_tier            INT                  NOT NULL
                                 CONSTRAINT df_lottery_apps_priority_tier DEFAULT 4,
        priority_verified        BIT                  NOT NULL
                                 CONSTRAINT df_lottery_apps_priority_verified DEFAULT 0,
        effective_priority_tier  INT                  NOT NULL
                                 CONSTRAINT df_lottery_apps_effective_tier DEFAULT 4,
        draw_hash_sha256         CHAR(64)             COLLATE Latin1_General_100_BIN2 NULL,
        lottery_rank             INT                  NULL,
        status                   NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                                 CONSTRAINT df_lottery_apps_status DEFAULT N'submitted',
        pre_enrollment_packet_id BIGINT               NULL,
        submitted_at             DATETIME2(3)         NOT NULL
                                 CONSTRAINT df_lottery_apps_submitted_at DEFAULT SYSUTCDATETIME(),
        updated_at               DATETIME2(3)         NOT NULL
                                 CONSTRAINT df_lottery_apps_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_lottery_applications PRIMARY KEY (id),
        CONSTRAINT uq_lottery_applications_public_code UNIQUE (public_lookup_code),
        CONSTRAINT fk_lottery_apps_cycle FOREIGN KEY (cycle_id)
            REFERENCES dbo.lottery_cycles (id) ON DELETE NO ACTION,
        CONSTRAINT fk_lottery_apps_pre_enr_packet FOREIGN KEY (pre_enrollment_packet_id)
            REFERENCES dbo.pre_enrollment_packets (id) ON DELETE NO ACTION,
        CONSTRAINT ck_lottery_apps_public_code_nonblank CHECK (LEN(LTRIM(RTRIM(public_lookup_code))) > 0),
        CONSTRAINT ck_lottery_apps_first_name_nonblank CHECK (LEN(LTRIM(RTRIM(applicant_first_name))) > 0),
        CONSTRAINT ck_lottery_apps_last_name_nonblank CHECK (LEN(LTRIM(RTRIM(applicant_last_name))) > 0),
        CONSTRAINT ck_lottery_apps_guardian_nonblank CHECK (LEN(LTRIM(RTRIM(guardian_name))) > 0),
        CONSTRAINT ck_lottery_apps_priority_tier CHECK (priority_tier BETWEEN 1 AND 4),
        CONSTRAINT ck_lottery_apps_effective_tier CHECK (effective_priority_tier BETWEEN 1 AND 4),
        CONSTRAINT ck_lottery_apps_draw_hash_len CHECK (
            draw_hash_sha256 IS NULL OR LEN(draw_hash_sha256) = 64
        ),
        CONSTRAINT ck_lottery_apps_rank CHECK (lottery_rank IS NULL OR lottery_rank >= 1),
        CONSTRAINT ck_lottery_apps_status CHECK (status IN (
            N'submitted', N'offered', N'accepted', N'declined', N'expired', N'waitlisted', N'enrolled'
        ))
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_lottery_applications_cycle_rank'
      AND object_id = OBJECT_ID(N'dbo.lottery_applications')
)
BEGIN
    CREATE UNIQUE INDEX ux_lottery_applications_cycle_rank
        ON dbo.lottery_applications (cycle_id, lottery_rank)
        WHERE lottery_rank IS NOT NULL;
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_lottery_applications_pre_enr_packet'
      AND object_id = OBJECT_ID(N'dbo.lottery_applications')
)
BEGIN
    CREATE UNIQUE INDEX ux_lottery_applications_pre_enr_packet
        ON dbo.lottery_applications (pre_enrollment_packet_id)
        WHERE pre_enrollment_packet_id IS NOT NULL;
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_lottery_applications_cycle_status'
      AND object_id = OBJECT_ID(N'dbo.lottery_applications')
)
BEGIN
    CREATE INDEX ix_lottery_applications_cycle_status
        ON dbo.lottery_applications (cycle_id, status, lottery_rank, effective_priority_tier, id)
        INCLUDE (public_lookup_code, priority_tier, priority_verified, draw_hash_sha256, pre_enrollment_packet_id);
END;
GO

-- ---- D. Base Table 3: dbo.lottery_waitlist_offers ------------------------------------------------------

IF OBJECT_ID(N'dbo.lottery_waitlist_offers', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.lottery_waitlist_offers (
        id                     BIGINT IDENTITY(1,1) NOT NULL,
        cycle_id               BIGINT               NOT NULL,
        application_id         BIGINT               NOT NULL,
        offer_sequence         INT                  NOT NULL,
        offered_rank           INT                  NOT NULL,
        offered_at             DATETIME2(3)         NOT NULL
                               CONSTRAINT df_lottery_offers_offered_at DEFAULT SYSUTCDATETIME(),
        expires_at             DATETIME2(3)         NOT NULL,
        responded_at           DATETIME2(3)         NULL,
        response_status        NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                               CONSTRAINT df_lottery_offers_response_status DEFAULT N'pending',
        promoted_from_offer_id BIGINT               NULL,
        actor_user_id          BIGINT               NULL,
        created_at             DATETIME2(3)         NOT NULL
                               CONSTRAINT df_lottery_offers_created_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_lottery_waitlist_offers PRIMARY KEY (id),
        CONSTRAINT uq_lottery_offers_cycle_seq UNIQUE (cycle_id, offer_sequence),
        CONSTRAINT fk_lottery_offers_cycle FOREIGN KEY (cycle_id)
            REFERENCES dbo.lottery_cycles (id) ON DELETE NO ACTION,
        CONSTRAINT fk_lottery_offers_application FOREIGN KEY (application_id)
            REFERENCES dbo.lottery_applications (id) ON DELETE NO ACTION,
        CONSTRAINT fk_lottery_offers_promoted_from FOREIGN KEY (promoted_from_offer_id)
            REFERENCES dbo.lottery_waitlist_offers (id) ON DELETE NO ACTION,
        CONSTRAINT fk_lottery_offers_actor FOREIGN KEY (actor_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_lottery_offers_seq CHECK (offer_sequence >= 1),
        CONSTRAINT ck_lottery_offers_rank CHECK (offered_rank >= 1),
        CONSTRAINT ck_lottery_offers_window CHECK (expires_at > offered_at),
        CONSTRAINT ck_lottery_offers_status CHECK (response_status IN (
            N'pending', N'accepted', N'declined', N'expired'
        )),
        CONSTRAINT ck_lottery_offers_promoted_self CHECK (
            promoted_from_offer_id IS NULL OR promoted_from_offer_id <> id
        )
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ux_lottery_offers_app_pending'
      AND object_id = OBJECT_ID(N'dbo.lottery_waitlist_offers')
)
BEGIN
    CREATE UNIQUE INDEX ux_lottery_offers_app_pending
        ON dbo.lottery_waitlist_offers (application_id)
        WHERE response_status = N'pending';
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_lottery_offers_pending_expiry'
      AND object_id = OBJECT_ID(N'dbo.lottery_waitlist_offers')
)
BEGIN
    CREATE INDEX ix_lottery_offers_pending_expiry
        ON dbo.lottery_waitlist_offers (response_status, expires_at, cycle_id, id)
        INCLUDE (application_id, offer_sequence, offered_rank);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_lottery_offers_application'
      AND object_id = OBJECT_ID(N'dbo.lottery_waitlist_offers')
)
BEGIN
    CREATE INDEX ix_lottery_offers_application
        ON dbo.lottery_waitlist_offers (application_id, id DESC)
        INCLUDE (cycle_id, offer_sequence, offered_rank, offered_at, expires_at, responded_at, response_status, promoted_from_offer_id);
END;
GO

-- ---- E. Base Table 4: dbo.lottery_draw_audit_log (Append-Only Hash Chain; THROW 52095) -----------------

IF OBJECT_ID(N'dbo.lottery_draw_audit_log', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.lottery_draw_audit_log (
        id                BIGINT IDENTITY(1,1) NOT NULL,
        cycle_id          BIGINT               NOT NULL,
        sequence_num      INT                  NOT NULL,
        prev_entry_sha256 CHAR(64)             COLLATE Latin1_General_100_BIN2 NOT NULL,
        entry_sha256      CHAR(64)             COLLATE Latin1_General_100_BIN2 NOT NULL,
        event_type        NVARCHAR(48)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        payload_json      NVARCHAR(MAX)        NOT NULL,
        actor_user_id     BIGINT               NULL,
        created_at        DATETIME2(3)         NOT NULL
                          CONSTRAINT df_lottery_audit_created_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_lottery_draw_audit_log PRIMARY KEY (id),
        CONSTRAINT uq_lottery_draw_audit_log_cycle_seq UNIQUE (cycle_id, sequence_num),
        CONSTRAINT fk_lottery_audit_cycle FOREIGN KEY (cycle_id)
            REFERENCES dbo.lottery_cycles (id) ON DELETE NO ACTION,
        CONSTRAINT fk_lottery_audit_actor FOREIGN KEY (actor_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_lottery_audit_seq CHECK (sequence_num >= 1),
        CONSTRAINT ck_lottery_audit_prev_len CHECK (LEN(prev_entry_sha256) = 64),
        CONSTRAINT ck_lottery_audit_entry_len CHECK (LEN(entry_sha256) = 64),
        CONSTRAINT ck_lottery_audit_event_nonblank CHECK (LEN(LTRIM(RTRIM(event_type))) > 0),
        CONSTRAINT ck_lottery_audit_payload_json CHECK (ISJSON(payload_json) = 1)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_lottery_draw_audit_log_cycle_seq'
      AND object_id = OBJECT_ID(N'dbo.lottery_draw_audit_log')
)
BEGIN
    CREATE INDEX ix_lottery_draw_audit_log_cycle_seq
        ON dbo.lottery_draw_audit_log (cycle_id, sequence_num ASC, id ASC)
        INCLUDE (prev_entry_sha256, entry_sha256, event_type, actor_user_id, created_at);
END;
GO

-- ---- F. Base Table 5: dbo.lottery_priority_proofs ------------------------------------------------------

IF OBJECT_ID(N'dbo.lottery_priority_proofs', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.lottery_priority_proofs (
        id                  BIGINT IDENTITY(1,1) NOT NULL,
        application_id      BIGINT               NOT NULL,
        tier_code           NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        verified            BIT                  NOT NULL
                            CONSTRAINT df_lottery_proofs_verified DEFAULT 0,
        verified_by_user_id BIGINT               NULL,
        verified_at         DATETIME2(3)         NULL,
        verification_note   NVARCHAR(500)        NULL,
        created_at          DATETIME2(3)         NOT NULL
                            CONSTRAINT df_lottery_proofs_created_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_lottery_priority_proofs PRIMARY KEY (id),
        CONSTRAINT fk_lottery_proofs_application FOREIGN KEY (application_id)
            REFERENCES dbo.lottery_applications (id) ON DELETE NO ACTION,
        CONSTRAINT fk_lottery_proofs_verified_by FOREIGN KEY (verified_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_lottery_proofs_tier_code CHECK (tier_code IN (
            N'sibling', N'staff_child', N'boundary_resident', N'general'
        ))
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_lottery_priority_proofs_app'
      AND object_id = OBJECT_ID(N'dbo.lottery_priority_proofs')
)
BEGIN
    CREATE INDEX ix_lottery_priority_proofs_app
        ON dbo.lottery_priority_proofs (application_id, created_at DESC, id DESC)
        INCLUDE (tier_code, verified, verified_by_user_id, verified_at);
END;
GO

-- ---- G. Append-Only Immutability Trigger on dbo.lottery_draw_audit_log (THROW 52095) -------------------

CREATE OR ALTER TRIGGER dbo.trg_lottery_draw_audit_log_immutable
ON dbo.lottery_draw_audit_log
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    IF NOT EXISTS (SELECT 1 FROM deleted)
        RETURN;

    THROW 52095, N'dbo.lottery_draw_audit_log is append-only and immutable.', 1;
END;
GO

-- ---- H. Set-Based dbo.record_changes Audit Triggers (4 Mutable Tables) ---------------------------------

CREATE OR ALTER TRIGGER dbo.trg_lottery_cycles_record_changes
ON dbo.lottery_cycles
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'lottery_cycles',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',              CAST(d.school_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'school_year_id',         CAST(d.school_year_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'cycle_code',             CAST(d.cycle_code AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.cycle_code AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'title',                  CAST(d.title AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.title AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'grade_level',            CAST(d.grade_level AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.grade_level AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'seat_capacity',          CAST(d.seat_capacity AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.seat_capacity AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'opens_at',               CAST(d.opens_at AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.opens_at AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'closes_at',              CAST(d.closes_at AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.closes_at AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'offer_expiry_hours',     CAST(d.offer_expiry_hours AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.offer_expiry_hours AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'status',                 CAST(d.status AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'seed_commitment_sha256', CAST(d.seed_commitment_sha256 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.seed_commitment_sha256 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'revealed_seed_hex',      CAST(d.revealed_seed_hex AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.revealed_seed_hex AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'committed_at',           CAST(d.committed_at AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.committed_at AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'drawn_at',               CAST(d.drawn_at AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.drawn_at AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_lottery_applications_record_changes
ON dbo.lottery_applications
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'lottery_applications',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'cycle_id',                 CAST(d.cycle_id AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.cycle_id AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'public_lookup_code',       CAST(d.public_lookup_code AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.public_lookup_code AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'applicant_first_name',     CAST(d.applicant_first_name AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.applicant_first_name AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'applicant_last_name',      CAST(d.applicant_last_name AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.applicant_last_name AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'applicant_birth_date',     CAST(d.applicant_birth_date AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2, CAST(i.applicant_birth_date AS NVARCHAR(4000))     COLLATE Latin1_General_100_BIN2),
        (N'priority_tier',            CAST(d.priority_tier AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.priority_tier AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'priority_verified',        CAST(d.priority_verified AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.priority_verified AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'effective_priority_tier',  CAST(d.effective_priority_tier AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.effective_priority_tier AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'draw_hash_sha256',         CAST(d.draw_hash_sha256 AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.draw_hash_sha256 AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'lottery_rank',             CAST(d.lottery_rank AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.lottery_rank AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'status',                   CAST(d.status AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2),
        (N'pre_enrollment_packet_id', CAST(d.pre_enrollment_packet_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.pre_enrollment_packet_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_lottery_waitlist_offers_record_changes
ON dbo.lottery_waitlist_offers
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'lottery_waitlist_offers',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'cycle_id',               CAST(d.cycle_id AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.cycle_id AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'application_id',         CAST(d.application_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.application_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'offer_sequence',         CAST(d.offer_sequence AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.offer_sequence AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'offered_rank',           CAST(d.offered_rank AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.offered_rank AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'offered_at',             CAST(d.offered_at AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.offered_at AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'expires_at',             CAST(d.expires_at AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.expires_at AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'responded_at',           CAST(d.responded_at AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.responded_at AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'response_status',        CAST(d.response_status AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.response_status AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'promoted_from_offer_id', CAST(d.promoted_from_offer_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.promoted_from_offer_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'actor_user_id',          CAST(d.actor_user_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.actor_user_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_lottery_priority_proofs_record_changes
ON dbo.lottery_priority_proofs
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'lottery_priority_proofs',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'application_id',      CAST(d.application_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.application_id AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'tier_code',           CAST(d.tier_code AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.tier_code AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'verified',            CAST(d.verified AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.verified AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'verified_by_user_id', CAST(d.verified_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.verified_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'verified_at',         CAST(d.verified_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.verified_at AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'verification_note',   CAST(d.verification_note AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.verification_note AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- I. Explicit sis_query Denials on All 5 Base Tables ------------------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.lottery_cycles TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.lottery_applications TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.lottery_waitlist_offers TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.lottery_draw_audit_log TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.lottery_priority_proofs TO sis_query;
GO
