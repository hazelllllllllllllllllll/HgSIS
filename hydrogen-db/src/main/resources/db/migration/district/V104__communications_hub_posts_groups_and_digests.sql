-- District database: Unified Communications Hub — Posts, Custom Groups, Sign-Ups, Polls,
-- Magic-Link Zero-Login Responses, Smart 6 PM Daily Digests & ParentSquare Export Format (V104).
--
-- Strict SQL Server & project invariants:
--   * BIGINT IDENTITY(1,1) PKs; exact integer/bit types only (zero FLOAT/REAL).
--   * NVARCHAR everywhere; DATETIME2(3) UTC timestamps (SYSUTCDATETIME()).
--   * ON DELETE NO ACTION on every FK (zero cascades).
--   * ISJSON(...) = 1 on every JSON column; COLLATE DATABASE_DEFAULT on cross-table string comparisons.
--   * Set-based dbo.record_changes audit triggers (zero plaintext message body PII in audit logs).
--   * Append-only immutability trigger (THROW 52104) on dbo.comms_daily_digest_runs.
--   * Explicit DENY SELECT, INSERT, UPDATE, DELETE on all new tables to sis_query.

-- ---- A. Permission Dual-Seed (area = N'Outreach', sort_order 3910..3940) -------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'comms.post', N'Outreach', N'Publish communications hub posts',
     N'Compose and publish class, school, or group posts, RSVPs, volunteer/supply sign-ups, polls, and view response nudges within reach.',
     0, N'teacher,counselor,case_manager,registrar,attendance_clerk,athletic_director,school_admin,district_admin', 3910),
    (N'comms.hub_manage', N'Outreach', N'Manage district & school communications hub',
     N'Publish school or district-wide posts, pin or archive posts, inspect the Contact Hygiene Reachability Radar, and run Smart Digests.',
     0, N'school_admin,district_admin', 3920),
    (N'comms.groups_manage', N'Outreach', N'Manage custom communication groups',
     N'Create and manage clubs, athletics, bus routes, PTO, and staff communication groups and assign group moderators.',
     0, N'school_admin,district_admin,athletic_director,counselor', 3930),
    (N'comms.urgent_override', N'Outreach', N'Send urgent alerts & emergency TV takeover',
     N'Bypass Smart Digest and quiet hours for urgent or emergency alerts and trigger Hallway TV Signage emergency takeover.',
     1, N'school_admin,district_admin', 3940)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1
    FROM dbo.permissions AS p
    WHERE p.permission_key COLLATE DATABASE_DEFAULT = v.permission_key COLLATE DATABASE_DEFAULT
);

UPDATE p
SET p.area              = v.area,
    p.default_role_keys = v.default_role_keys,
    p.sort_order        = v.sort_order
FROM dbo.permissions AS p
JOIN (VALUES
    (N'comms.post',            N'Outreach', N'teacher,counselor,case_manager,registrar,attendance_clerk,athletic_director,school_admin,district_admin', 3910),
    (N'comms.hub_manage',      N'Outreach', N'school_admin,district_admin',                                                                             3920),
    (N'comms.groups_manage',   N'Outreach', N'school_admin,district_admin,athletic_director,counselor',                                                 3930),
    (N'comms.urgent_override', N'Outreach', N'school_admin,district_admin',                                                                             3940)
) AS v (permission_key, area, default_role_keys, sort_order)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.area COLLATE DATABASE_DEFAULT <> v.area COLLATE DATABASE_DEFAULT
   OR p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT
   OR p.sort_order <> v.sort_order;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.permission_key COLLATE DATABASE_DEFAULT IN (
    N'comms.post', N'comms.hub_manage', N'comms.groups_manage', N'comms.urgent_override'
)
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. Widen V080 rostering_export_runs CHECK to allow ParentSquare CSV crossover export --------------

IF OBJECT_ID(N'dbo.ck_rostering_export_runs_format', N'C') IS NOT NULL
BEGIN
    ALTER TABLE dbo.rostering_export_runs DROP CONSTRAINT ck_rostering_export_runs_format;
END;
GO

IF OBJECT_ID(N'dbo.rostering_export_runs', N'U') IS NOT NULL
BEGIN
    ALTER TABLE dbo.rostering_export_runs ADD CONSTRAINT ck_rostering_export_runs_format CHECK (
        export_format IN (N'oneroster_1_1_csv', N'oneroster_1_2_csv', N'clever_5_file', N'parentsquare_csv')
    );
END;
GO

-- ---- B2. Allow zero-account reply-by-SMS messages on dbo.family_messages --------------------------------

IF OBJECT_ID(N'dbo.family_messages', N'U') IS NOT NULL
   AND EXISTS (
       SELECT 1 FROM sys.columns
       WHERE object_id = OBJECT_ID(N'dbo.family_messages')
         AND name = N'sender_user_id'
         AND is_nullable = 0
   )
BEGIN
    IF EXISTS (
        SELECT 1 FROM sys.indexes
        WHERE name = N'ix_fm_thread_created'
          AND object_id = OBJECT_ID(N'dbo.family_messages')
    )
    BEGIN
        DROP INDEX ix_fm_thread_created ON dbo.family_messages;
    END;

    ALTER TABLE dbo.family_messages ALTER COLUMN sender_user_id BIGINT NULL;

    CREATE INDEX ix_fm_thread_created
        ON dbo.family_messages (thread_id, created_at ASC, id ASC)
        INCLUDE (sender_role, sender_user_id, notify_status, deferred_until);
END;
GO

-- ---- C. dbo.comms_groups -------------------------------------------------------------------------------

IF OBJECT_ID(N'dbo.comms_groups', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.comms_groups (
        id                   BIGINT IDENTITY(1,1) NOT NULL,
        school_id            BIGINT               NULL,
        name                 NVARCHAR(120)        COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
        slug                 NVARCHAR(80)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        group_type           NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL
                             CONSTRAINT df_comms_groups_type DEFAULT N'custom',
        description          NVARCHAR(500)        NULL,
        allow_family_replies BIT                  NOT NULL CONSTRAINT df_comms_groups_replies DEFAULT 0,
        active               BIT                  NOT NULL CONSTRAINT df_comms_groups_active DEFAULT 1,
        created_by_user_id   BIGINT               NULL,
        created_at           DATETIME2(3)         NOT NULL CONSTRAINT df_comms_groups_created_at DEFAULT SYSUTCDATETIME(),
        updated_at           DATETIME2(3)         NOT NULL CONSTRAINT df_comms_groups_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_comms_groups PRIMARY KEY (id),
        CONSTRAINT fk_comms_groups_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_comms_groups_created_by FOREIGN KEY (created_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_comms_groups_type CHECK (
            group_type IN (N'club', N'athletics', N'bus', N'pto', N'staff', N'custom')
        ),
        CONSTRAINT ck_comms_groups_name_not_blank CHECK (LEN(LTRIM(RTRIM(name))) > 0),
        CONSTRAINT ck_comms_groups_slug_not_blank CHECK (LEN(LTRIM(RTRIM(slug))) > 0)
    );

    CREATE UNIQUE INDEX ux_comms_groups_school_slug
        ON dbo.comms_groups (school_id, slug) WHERE school_id IS NOT NULL;
    CREATE UNIQUE INDEX ux_comms_groups_district_slug
        ON dbo.comms_groups (slug) WHERE school_id IS NULL;
    CREATE INDEX ix_comms_groups_active ON dbo.comms_groups (active, school_id, name);
END;
GO

-- ---- D. dbo.comms_group_members ------------------------------------------------------------------------

IF OBJECT_ID(N'dbo.comms_group_members', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.comms_group_members (
        id               BIGINT IDENTITY(1,1) NOT NULL,
        group_id         BIGINT               NOT NULL,
        member_kind      NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        user_id          BIGINT               NULL,
        student_id       BIGINT               NULL,
        guardian_id      BIGINT               NULL,
        role             NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL
                         CONSTRAINT df_comms_group_members_role DEFAULT N'member',
        added_by_user_id BIGINT               NULL,
        created_at       DATETIME2(3)         NOT NULL CONSTRAINT df_comms_group_members_created_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_comms_group_members PRIMARY KEY (id),
        CONSTRAINT fk_cgm_group FOREIGN KEY (group_id)
            REFERENCES dbo.comms_groups (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cgm_user FOREIGN KEY (user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cgm_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cgm_guardian FOREIGN KEY (guardian_id)
            REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cgm_added_by FOREIGN KEY (added_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_cgm_role CHECK (role IN (N'moderator', N'member')),
        CONSTRAINT ck_cgm_member_kind_match CHECK (
            (member_kind = N'staff'    AND user_id IS NOT NULL AND student_id IS NULL AND guardian_id IS NULL)
         OR (member_kind = N'student'  AND student_id IS NOT NULL AND user_id IS NULL AND guardian_id IS NULL)
         OR (member_kind = N'guardian' AND guardian_id IS NOT NULL AND user_id IS NULL AND student_id IS NULL)
        )
    );

    CREATE UNIQUE INDEX ux_cgm_group_user
        ON dbo.comms_group_members (group_id, user_id) WHERE user_id IS NOT NULL;
    CREATE UNIQUE INDEX ux_cgm_group_student
        ON dbo.comms_group_members (group_id, student_id) WHERE student_id IS NOT NULL;
    CREATE UNIQUE INDEX ux_cgm_group_guardian
        ON dbo.comms_group_members (group_id, guardian_id) WHERE guardian_id IS NOT NULL;
    CREATE INDEX ix_cgm_user ON dbo.comms_group_members (user_id) WHERE user_id IS NOT NULL;
    CREATE INDEX ix_cgm_student ON dbo.comms_group_members (student_id) WHERE student_id IS NOT NULL;
    CREATE INDEX ix_cgm_guardian ON dbo.comms_group_members (guardian_id) WHERE guardian_id IS NOT NULL;
END;
GO

-- ---- E. dbo.comms_posts --------------------------------------------------------------------------------

IF OBJECT_ID(N'dbo.comms_posts', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.comms_posts (
        id                  BIGINT IDENTITY(1,1) NOT NULL,
        school_id           BIGINT               NULL,
        author_user_id      BIGINT               NOT NULL,
        post_kind           NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL
                            CONSTRAINT df_comms_posts_kind DEFAULT N'announcement',
        title               NVARCHAR(200)        COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
        body_text           NVARCHAR(MAX)        NOT NULL,
        audience_kind       NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                            CONSTRAINT df_comms_posts_audience_kind DEFAULT N'school',
        audience_grade      NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NULL,
        section_id          BIGINT               NULL,
        group_id            BIGINT               NULL,
        delivery_mode       NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                            CONSTRAINT df_comms_posts_delivery_mode DEFAULT N'smart_digest',
        channels_json       NVARCHAR(200)        NOT NULL CONSTRAINT df_comms_posts_channels DEFAULT N'["portal","email"]',
        pinned              BIT                  NOT NULL CONSTRAINT df_comms_posts_pinned DEFAULT 0,
        trigger_tv_takeover BIT                  NOT NULL CONSTRAINT df_comms_posts_tv DEFAULT 0,
        tv_alert_id         BIGINT               NULL,
        form_template_id    BIGINT               NULL,
        event_starts_at     DATETIME2(3)         NULL,
        event_location      NVARCHAR(200)        NULL,
        response_due_at     DATETIME2(3)         NULL,
        broadcast_id        BIGINT               NULL,
        status              NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                            CONSTRAINT df_comms_posts_status DEFAULT N'published',
        scheduled_for       DATETIME2(3)         NULL,
        published_at        DATETIME2(3)         NULL,
        created_at          DATETIME2(3)         NOT NULL CONSTRAINT df_comms_posts_created_at DEFAULT SYSUTCDATETIME(),
        updated_at          DATETIME2(3)         NOT NULL CONSTRAINT df_comms_posts_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_comms_posts PRIMARY KEY (id),
        CONSTRAINT fk_comms_posts_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_comms_posts_author FOREIGN KEY (author_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_comms_posts_section FOREIGN KEY (section_id)
            REFERENCES dbo.sections (id) ON DELETE NO ACTION,
        CONSTRAINT fk_comms_posts_group FOREIGN KEY (group_id)
            REFERENCES dbo.comms_groups (id) ON DELETE NO ACTION,
        CONSTRAINT fk_comms_posts_form FOREIGN KEY (form_template_id)
            REFERENCES dbo.digital_form_templates (id) ON DELETE NO ACTION,
        CONSTRAINT fk_comms_posts_broadcast FOREIGN KEY (broadcast_id)
            REFERENCES dbo.outreach_broadcasts (id) ON DELETE NO ACTION,
        CONSTRAINT ck_comms_posts_kind CHECK (
            post_kind IN (N'announcement', N'urgent', N'rsvp', N'signup', N'poll', N'form_notice')
        ),
        CONSTRAINT ck_comms_posts_audience CHECK (
            audience_kind IN (N'district', N'school', N'grade', N'section', N'group')
        ),
        CONSTRAINT ck_comms_posts_delivery CHECK (
            delivery_mode IN (N'smart_digest', N'instant', N'urgent_override')
        ),
        CONSTRAINT ck_comms_posts_channels_json CHECK (ISJSON(channels_json) = 1),
        CONSTRAINT ck_comms_posts_status CHECK (
            status IN (N'draft', N'scheduled', N'published', N'archived')
        ),
        CONSTRAINT ck_comms_posts_title_not_blank CHECK (LEN(LTRIM(RTRIM(title))) > 0)
    );

    CREATE INDEX ix_comms_posts_feed ON dbo.comms_posts (status, pinned DESC, published_at DESC);
    CREATE INDEX ix_comms_posts_school ON dbo.comms_posts (school_id, status, published_at DESC);
    CREATE INDEX ix_comms_posts_group ON dbo.comms_posts (group_id, status, published_at DESC) WHERE group_id IS NOT NULL;
END;
GO

-- ---- F. dbo.comms_post_items ---------------------------------------------------------------------------

IF OBJECT_ID(N'dbo.comms_post_items', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.comms_post_items (
        id              BIGINT IDENTITY(1,1) NOT NULL,
        post_id         BIGINT               NOT NULL,
        item_kind       NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        label           NVARCHAR(160)        COLLATE Latin1_General_100_CI_AI_SC NOT NULL,
        detail_text     NVARCHAR(300)        NULL,
        quantity_needed INT                  NOT NULL CONSTRAINT df_comms_post_items_qty DEFAULT 1,
        sort_order      INT                  NOT NULL CONSTRAINT df_comms_post_items_sort DEFAULT 0,
        CONSTRAINT pk_comms_post_items PRIMARY KEY (id),
        CONSTRAINT fk_cpi_post FOREIGN KEY (post_id)
            REFERENCES dbo.comms_posts (id) ON DELETE NO ACTION,
        CONSTRAINT ck_cpi_kind CHECK (item_kind IN (N'volunteer_slot', N'supply_item', N'poll_option')),
        CONSTRAINT ck_cpi_qty CHECK (quantity_needed >= 1 AND quantity_needed <= 500),
        CONSTRAINT ck_cpi_label_not_blank CHECK (LEN(LTRIM(RTRIM(label))) > 0)
    );

    CREATE INDEX ix_comms_post_items_post ON dbo.comms_post_items (post_id, sort_order, id);
END;
GO

-- ---- G. dbo.comms_post_recipients ----------------------------------------------------------------------

IF OBJECT_ID(N'dbo.comms_post_recipients', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.comms_post_recipients (
        id                      BIGINT IDENTITY(1,1) NOT NULL,
        post_id                 BIGINT               NOT NULL,
        student_id              BIGINT               NULL,
        guardian_id             BIGINT               NOT NULL,
        delivery_mode_effective NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                                CONSTRAINT df_cpr_delivery DEFAULT N'digest_queued',
        magic_token_hash        NVARCHAR(64)         COLLATE Latin1_General_100_CS_AS NOT NULL,
        magic_token_expires_at  DATETIME2(3)         NOT NULL,
        read_at                 DATETIME2(3)         NULL,
        nudged_at               DATETIME2(3)         NULL,
        digest_run_id           BIGINT               NULL,
        created_at              DATETIME2(3)         NOT NULL CONSTRAINT df_cpr_created_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_comms_post_recipients PRIMARY KEY (id),
        CONSTRAINT fk_cpr_post FOREIGN KEY (post_id)
            REFERENCES dbo.comms_posts (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cpr_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cpr_guardian FOREIGN KEY (guardian_id)
            REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
        CONSTRAINT ck_cpr_delivery CHECK (
            delivery_mode_effective IN (N'digest_queued', N'digest_sent', N'instant_sent', N'urgent_sent', N'portal_only')
        ),
        CONSTRAINT ck_cpr_token_len CHECK (LEN(magic_token_hash) = 64)
    );

    CREATE UNIQUE INDEX ux_cpr_token_hash ON dbo.comms_post_recipients (magic_token_hash);
    CREATE UNIQUE INDEX ux_cpr_post_guardian_student
        ON dbo.comms_post_recipients (post_id, guardian_id, student_id) WHERE student_id IS NOT NULL;
    CREATE UNIQUE INDEX ux_cpr_post_guardian_direct
        ON dbo.comms_post_recipients (post_id, guardian_id) WHERE student_id IS NULL;
    CREATE INDEX ix_cpr_post_id ON dbo.comms_post_recipients (post_id, read_at);
    CREATE INDEX ix_cpr_guardian_feed ON dbo.comms_post_recipients (guardian_id, post_id DESC);
    CREATE INDEX ix_cpr_digest_queue
        ON dbo.comms_post_recipients (delivery_mode_effective, guardian_id)
        WHERE delivery_mode_effective = N'digest_queued';
END;
GO

-- ---- H. dbo.comms_post_responses -----------------------------------------------------------------------

IF OBJECT_ID(N'dbo.comms_post_responses', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.comms_post_responses (
        id               BIGINT IDENTITY(1,1) NOT NULL,
        post_id          BIGINT               NOT NULL,
        recipient_id     BIGINT               NOT NULL,
        guardian_id      BIGINT               NOT NULL,
        student_id       BIGINT               NULL,
        item_id          BIGINT               NULL,
        response_kind    NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        rsvp_status      NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NULL,
        quantity_claimed INT                  NOT NULL CONSTRAINT df_cpres_qty DEFAULT 1,
        note             NVARCHAR(400)        NULL,
        responded_via    NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NOT NULL
                         CONSTRAINT df_cpres_via DEFAULT N'portal',
        created_at       DATETIME2(3)         NOT NULL CONSTRAINT df_cpres_created_at DEFAULT SYSUTCDATETIME(),
        updated_at       DATETIME2(3)         NOT NULL CONSTRAINT df_cpres_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_comms_post_responses PRIMARY KEY (id),
        CONSTRAINT fk_cpres_post FOREIGN KEY (post_id)
            REFERENCES dbo.comms_posts (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cpres_recipient FOREIGN KEY (recipient_id)
            REFERENCES dbo.comms_post_recipients (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cpres_guardian FOREIGN KEY (guardian_id)
            REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cpres_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_cpres_item FOREIGN KEY (item_id)
            REFERENCES dbo.comms_post_items (id) ON DELETE NO ACTION,
        CONSTRAINT ck_cpres_kind CHECK (response_kind IN (N'rsvp', N'signup_claim', N'poll_vote', N'ack')),
        CONSTRAINT ck_cpres_rsvp CHECK (rsvp_status IS NULL OR rsvp_status IN (N'attending', N'not_attending', N'maybe')),
        CONSTRAINT ck_cpres_qty CHECK (quantity_claimed >= 1 AND quantity_claimed <= 100),
        CONSTRAINT ck_cpres_via CHECK (responded_via IN (N'portal', N'magic_link', N'sms'))
    );

    CREATE INDEX ix_comms_post_responses_post ON dbo.comms_post_responses (post_id, response_kind);
    CREATE INDEX ix_comms_post_responses_recipient ON dbo.comms_post_responses (recipient_id, response_kind);
    CREATE INDEX ix_comms_post_responses_item ON dbo.comms_post_responses (item_id) WHERE item_id IS NOT NULL;
    CREATE INDEX ix_comms_post_responses_guardian ON dbo.comms_post_responses (guardian_id, post_id);
END;
GO

-- ---- I. dbo.comms_guardian_prefs -----------------------------------------------------------------------

IF OBJECT_ID(N'dbo.comms_guardian_prefs', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.comms_guardian_prefs (
        guardian_id        BIGINT       NOT NULL,
        post_delivery_mode NVARCHAR(20) COLLATE Latin1_General_100_CI_AS NOT NULL
                           CONSTRAINT df_cgp_mode DEFAULT N'smart_digest',
        digest_hour_local  TINYINT      NOT NULL CONSTRAINT df_cgp_hour DEFAULT 18,
        prefer_email       BIT          NOT NULL CONSTRAINT df_cgp_email DEFAULT 1,
        prefer_sms         BIT          NOT NULL CONSTRAINT df_cgp_sms DEFAULT 1,
        updated_at         DATETIME2(3) NOT NULL CONSTRAINT df_cgp_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_comms_guardian_prefs PRIMARY KEY (guardian_id),
        CONSTRAINT fk_cgp_guardian FOREIGN KEY (guardian_id)
            REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
        CONSTRAINT ck_cgp_mode CHECK (post_delivery_mode IN (N'smart_digest', N'instant')),
        CONSTRAINT ck_cgp_hour CHECK (digest_hour_local BETWEEN 6 AND 21)
    );
END;
GO

-- ---- J. dbo.comms_daily_digest_runs (Append-Only Audit Ledger) -----------------------------------------

IF OBJECT_ID(N'dbo.comms_daily_digest_runs', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.comms_daily_digest_runs (
        id            BIGINT IDENTITY(1,1) NOT NULL,
        digest_date   DATE                 NOT NULL,
        guardian_id   BIGINT               NOT NULL,
        post_count    INT                  NOT NULL,
        channels_used NVARCHAR(64)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        status        NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        created_at    DATETIME2(3)         NOT NULL CONSTRAINT df_cddr_created_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_comms_daily_digest_runs PRIMARY KEY (id),
        CONSTRAINT fk_cddr_guardian FOREIGN KEY (guardian_id)
            REFERENCES dbo.guardians (id) ON DELETE NO ACTION,
        CONSTRAINT uq_cddr_date_guardian UNIQUE (digest_date, guardian_id),
        CONSTRAINT ck_cddr_post_count CHECK (post_count >= 0),
        CONSTRAINT ck_cddr_status CHECK (status IN (N'sent', N'skipped_empty', N'failed'))
    );

    CREATE INDEX ix_cddr_date ON dbo.comms_daily_digest_runs (digest_date DESC, status);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_comms_daily_digest_runs_immutable
ON dbo.comms_daily_digest_runs
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    THROW 52104, N'dbo.comms_daily_digest_runs is append-only and cannot be modified or deleted.', 1;
END;
GO

-- ---- K. Audit Triggers (Metadata Only — Zero Message Body Plaintext) -----------------------------------

CREATE OR ALTER TRIGGER dbo.trg_comms_groups_record_changes
ON dbo.comms_groups
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'comms_groups',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.col_name,
        c.old_val,
        c.new_val,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'name',       CAST(d.name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,       CAST(i.name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'group_type', CAST(d.group_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.group_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'active',     CAST(d.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,     CAST(i.active AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (col_name, old_val, new_val)
    WHERE (c.old_val IS NULL AND c.new_val IS NOT NULL)
       OR (c.old_val IS NOT NULL AND c.new_val IS NULL)
       OR c.old_val <> c.new_val
       OR DATALENGTH(c.old_val) <> DATALENGTH(c.new_val);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_comms_posts_record_changes
ON dbo.comms_posts
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;
    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'comms_posts',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.col_name,
        c.old_val,
        c.new_val,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'post_kind',           CAST(d.post_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,           CAST(i.post_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'audience_kind',       CAST(d.audience_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,       CAST(i.audience_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'delivery_mode',       CAST(d.delivery_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,       CAST(i.delivery_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status',              CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,              CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'pinned',              CAST(d.pinned AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,              CAST(i.pinned AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'trigger_tv_takeover', CAST(d.trigger_tv_takeover AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.trigger_tv_takeover AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (col_name, old_val, new_val)
    WHERE (c.old_val IS NULL AND c.new_val IS NOT NULL)
       OR (c.old_val IS NOT NULL AND c.new_val IS NULL)
       OR c.old_val <> c.new_val
       OR DATALENGTH(c.old_val) <> DATALENGTH(c.new_val);
END;
GO

-- ---- L. Explicit sis_query DENYs -----------------------------------------------------------------------

IF DATABASE_PRINCIPAL_ID(N'sis_query') IS NOT NULL
BEGIN
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.comms_groups TO sis_query;
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.comms_group_members TO sis_query;
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.comms_posts TO sis_query;
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.comms_post_items TO sis_query;
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.comms_post_recipients TO sis_query;
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.comms_post_responses TO sis_query;
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.comms_guardian_prefs TO sis_query;
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.comms_daily_digest_runs TO sis_query;
END;
GO
