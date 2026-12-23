-- District database: Student Document Imaging & Cumulative Folder Repository (V082).
--
-- Wave 2 Track 3A (T1-03):
--   * Dual-seeds 3 permissions (area = N'enrollment', sort_order 2850, 2860, 2870) into BOTH
--     dbo.permissions and dbo.role_permissions using COLLATE DATABASE_DEFAULT:
--       - students.documents_view         (2850, sensitive = 0)
--       - students.documents_manage       (2860, sensitive = 1)
--       - students.documents_confidential (2870, sensitive = 1)
--   * Creates 3 base tables:
--       1. dbo.student_documents       — Metadata, 3-tier confidentiality classification, lifecycle, cross-module links
--       2. dbo.student_document_blobs  — 1:1 AES-256-GCM envelope v2 encrypted binary payload store
--       3. dbo.student_document_events — Append-only chain-of-custody ledger
--   * Adds set-based dbo.record_changes audit triggers:
--       - dbo.trg_student_documents_record_changes
--       - dbo.trg_student_document_blobs_record_changes (ONLY kek_version and ciphertext_sha256_hex;
--         strictly excludes ciphertext_bytes and wrapped_dek_encoded)
--   * Adds append-only immutability trigger dbo.trg_student_document_events_immutable (THROW 52082).
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on all 3 tables to sis_query.
--
-- Strict SQL Server invariants:
--   * Exact numeric types only (BIGINT, INT, TINYINT, BIT; zero FLOAT / REAL).
--   * NVARCHAR, DATETIME2(3) UTC timestamps (SYSUTCDATETIME()), COLLATE DATABASE_DEFAULT,
--     ON DELETE NO ACTION on every foreign key (zero CASCADE / SET NULL), zero RLS policies.

-- ---- A. Permission Dual-Sync (sort_order 2850, 2860, 2870; COLLATE DATABASE_DEFAULT) -------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'students.documents_view', N'enrollment', N'View student documents',
     N'View and preview standard cumulative folder documents for students within role reach.',
     0, N'district_admin,registrar,school_admin,counselor,attendance_clerk,school_nurse,case_manager,sped_director', 2850),
    (N'students.documents_manage', N'enrollment', N'Manage student documents',
     N'Upload, supersede, link, and archive student cumulative folder documents when no legal hold is active.',
     1, N'district_admin,registrar,school_admin', 2860),
    (N'students.documents_confidential', N'enrollment', N'View confidential student documents',
     N'View and download Tier-3 confidential student documents such as birth certificates, custody orders, and signed IEP/504 consents.',
     1, N'district_admin,registrar,school_admin', 2870)
) AS v (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
WHERE NOT EXISTS (
    SELECT 1
    FROM dbo.permissions AS p
    WHERE p.permission_key COLLATE DATABASE_DEFAULT = v.permission_key COLLATE DATABASE_DEFAULT
);

UPDATE p
SET p.default_role_keys = v.default_role_keys
FROM dbo.permissions AS p
JOIN (VALUES
    (N'students.documents_view',         N'district_admin,registrar,school_admin,counselor,attendance_clerk,school_nurse,case_manager,sped_director'),
    (N'students.documents_manage',       N'district_admin,registrar,school_admin'),
    (N'students.documents_confidential', N'district_admin,registrar,school_admin')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order IN (2850, 2860, 2870)
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. dbo.student_documents (Metadata, Confidentiality Tier, Lifecycle & Links) ----------------------

IF OBJECT_ID(N'dbo.student_documents', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.student_documents (
        id                        BIGINT IDENTITY(1,1) NOT NULL,
        student_id                BIGINT               NULL,
        pre_enrollment_packet_id  BIGINT               NULL,
        school_id                 BIGINT               NOT NULL,
        category_key              NVARCHAR(40)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        confidentiality_tier      NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        title                     NVARCHAR(200)        NOT NULL,
        original_filename         NVARCHAR(255)        NOT NULL,
        content_type              NVARCHAR(80)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        plaintext_byte_size       INT                  NOT NULL,
        plaintext_sha256_hex      NCHAR(64)            NOT NULL,
        document_date             DATE                 NULL,
        expires_on                DATE                 NULL,
        status                    NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                                  CONSTRAINT df_student_documents_status DEFAULT N'active',
        superseded_by_document_id BIGINT               NULL,
        linked_entity_kind        NVARCHAR(40)         COLLATE Latin1_General_100_CI_AS NULL,
        linked_entity_id          BIGINT               NULL,
        uploaded_by_user_id       BIGINT               NULL,
        archived_by_user_id       BIGINT               NULL,
        archived_at               DATETIME2(3)         NULL,
        created_at                DATETIME2(3)         NOT NULL
                                  CONSTRAINT df_student_documents_created_at DEFAULT SYSUTCDATETIME(),
        updated_at                DATETIME2(3)         NOT NULL
                                  CONSTRAINT df_student_documents_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_student_documents PRIMARY KEY (id),
        CONSTRAINT fk_student_documents_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_student_documents_packet FOREIGN KEY (pre_enrollment_packet_id)
            REFERENCES dbo.pre_enrollment_packets (id) ON DELETE NO ACTION,
        CONSTRAINT fk_student_documents_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_student_documents_superseded_by FOREIGN KEY (superseded_by_document_id)
            REFERENCES dbo.student_documents (id) ON DELETE NO ACTION,
        CONSTRAINT fk_student_documents_uploaded_by FOREIGN KEY (uploaded_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_student_documents_archived_by FOREIGN KEY (archived_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_student_documents_owner CHECK (
            student_id IS NOT NULL OR pre_enrollment_packet_id IS NOT NULL
        ),
        CONSTRAINT ck_student_documents_category CHECK (category_key IN (
            N'birth_certificate',
            N'residency_proof',
            N'custody_court_order',
            N'immunization_record',
            N'sports_physical',
            N'iep_consent',
            N'section_504_doc',
            N'prior_school_records',
            N'home_language_survey',
            N'cumulative_other'
        )),
        CONSTRAINT ck_student_documents_tier CHECK (confidentiality_tier IN (
            N'tier1_standard',
            N'tier2_restricted',
            N'tier3_confidential'
        )),
        CONSTRAINT ck_student_documents_title_nonblank CHECK (LEN(LTRIM(RTRIM(title))) > 0),
        CONSTRAINT ck_student_documents_filename_nonblank CHECK (LEN(LTRIM(RTRIM(original_filename))) > 0),
        CONSTRAINT ck_student_documents_content_type CHECK (content_type IN (
            N'application/pdf',
            N'image/jpeg',
            N'image/png',
            N'image/webp'
        )),
        CONSTRAINT ck_student_documents_plaintext_size CHECK (plaintext_byte_size BETWEEN 1 AND 10485760),
        CONSTRAINT ck_student_documents_plaintext_sha CHECK (LEN(plaintext_sha256_hex) = 64),
        CONSTRAINT ck_student_documents_status CHECK (status IN (N'active', N'superseded', N'archived')),
        CONSTRAINT ck_student_documents_no_self_supersede CHECK (
            superseded_by_document_id IS NULL OR superseded_by_document_id <> id
        ),
        CONSTRAINT ck_student_documents_linked_kind CHECK (
            linked_entity_kind IS NULL OR linked_entity_kind IN (
                N'pre_enrollment_checklist',
                N'health_immunization',
                N'health_waiver',
                N'health_physical',
                N'support_plan',
                N'student_guardian'
            )
        ),
        CONSTRAINT ck_student_documents_linked_id CHECK (
            linked_entity_id IS NULL OR (linked_entity_kind IS NOT NULL AND linked_entity_id > 0)
        )
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_student_documents_student'
      AND object_id = OBJECT_ID(N'dbo.student_documents')
)
BEGIN
    CREATE INDEX ix_student_documents_student
        ON dbo.student_documents (student_id, status, category_key, created_at DESC);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_student_documents_packet'
      AND object_id = OBJECT_ID(N'dbo.student_documents')
)
BEGIN
    CREATE INDEX ix_student_documents_packet
        ON dbo.student_documents (pre_enrollment_packet_id, status);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_student_documents_linked_entity'
      AND object_id = OBJECT_ID(N'dbo.student_documents')
)
BEGIN
    CREATE INDEX ix_student_documents_linked_entity
        ON dbo.student_documents (linked_entity_kind, linked_entity_id)
        WHERE linked_entity_id IS NOT NULL;
END;
GO

-- ---- C. dbo.student_document_blobs (1:1 AES-256-GCM Envelope v2 Binary Store) --------------------------

IF OBJECT_ID(N'dbo.student_document_blobs', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.student_document_blobs (
        document_id          BIGINT         NOT NULL,
        envelope_version     TINYINT        NOT NULL
                             CONSTRAINT df_student_document_blobs_envelope_version DEFAULT 2,
        kek_version          NVARCHAR(64)   COLLATE Latin1_General_100_CI_AS NOT NULL,
        wrapped_dek_encoded  NVARCHAR(512)  NOT NULL,
        ciphertext_bytes     VARBINARY(MAX) NOT NULL,
        ciphertext_byte_size INT            NOT NULL,
        ciphertext_sha256_hex NCHAR(64)     NOT NULL,
        created_at           DATETIME2(3)   NOT NULL
                             CONSTRAINT df_student_document_blobs_created_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_student_document_blobs PRIMARY KEY (document_id),
        CONSTRAINT fk_student_document_blobs_document FOREIGN KEY (document_id)
            REFERENCES dbo.student_documents (id) ON DELETE NO ACTION,
        CONSTRAINT ck_student_document_blobs_envelope CHECK (envelope_version = 2),
        CONSTRAINT ck_student_document_blobs_kek_nonblank CHECK (LEN(LTRIM(RTRIM(kek_version))) > 0),
        CONSTRAINT ck_student_document_blobs_wdek_nonblank CHECK (LEN(LTRIM(RTRIM(wrapped_dek_encoded))) > 0),
        CONSTRAINT ck_student_document_blobs_ct_nonempty CHECK (DATALENGTH(ciphertext_bytes) > 0),
        CONSTRAINT ck_student_document_blobs_ct_size CHECK (
            ciphertext_byte_size > 0 AND DATALENGTH(ciphertext_bytes) = ciphertext_byte_size
        ),
        CONSTRAINT ck_student_document_blobs_ct_sha CHECK (LEN(ciphertext_sha256_hex) = 64)
    );
END;
GO

-- ---- D. dbo.student_document_events (Append-Only Chain-of-Custody Ledger) ------------------------------

IF OBJECT_ID(N'dbo.student_document_events', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.student_document_events (
        id            BIGINT IDENTITY(1,1) NOT NULL,
        document_id   BIGINT               NOT NULL,
        student_id    BIGINT               NULL,
        event_kind    NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        actor_user_id BIGINT               NULL,
        detail_note   NVARCHAR(400)        NULL,
        occurred_at   DATETIME2(3)         NOT NULL
                      CONSTRAINT df_student_document_events_occurred_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_student_document_events PRIMARY KEY (id),
        CONSTRAINT fk_student_document_events_document FOREIGN KEY (document_id)
            REFERENCES dbo.student_documents (id) ON DELETE NO ACTION,
        CONSTRAINT fk_student_document_events_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_student_document_events_actor FOREIGN KEY (actor_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_student_document_events_kind CHECK (event_kind IN (
            N'upload',
            N'preview',
            N'download',
            N'link',
            N'promote',
            N'supersede',
            N'archive',
            N'legal_hold_blocked'
        ))
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_student_document_events_doc'
      AND object_id = OBJECT_ID(N'dbo.student_document_events')
)
BEGIN
    CREATE INDEX ix_student_document_events_doc
        ON dbo.student_document_events (document_id, occurred_at DESC);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_student_document_events_student'
      AND object_id = OBJECT_ID(N'dbo.student_document_events')
)
BEGIN
    CREATE INDEX ix_student_document_events_student
        ON dbo.student_document_events (student_id, occurred_at DESC)
        WHERE student_id IS NOT NULL;
END;
GO

-- ---- E. Set-Based dbo.record_changes Triggers (Never Log Ciphertext or Wrapped DEK) --------------------

CREATE OR ALTER TRIGGER dbo.trg_student_documents_record_changes
ON dbo.student_documents
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_documents',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',
            CAST(d.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'pre_enrollment_packet_id',
            CAST(d.pre_enrollment_packet_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.pre_enrollment_packet_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'school_id',
            CAST(d.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'category_key',
            CAST(d.category_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.category_key AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'confidentiality_tier',
            CAST(d.confidentiality_tier AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.confidentiality_tier AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'title',
            CAST(d.title AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.title AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'original_filename',
            CAST(d.original_filename AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.original_filename AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'content_type',
            CAST(d.content_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.content_type AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'plaintext_byte_size',
            CAST(d.plaintext_byte_size AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.plaintext_byte_size AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'plaintext_sha256_hex',
            CAST(d.plaintext_sha256_hex AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.plaintext_sha256_hex AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'document_date',
            CAST(d.document_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.document_date AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'expires_on',
            CAST(d.expires_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.expires_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status',
            CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'superseded_by_document_id',
            CAST(d.superseded_by_document_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.superseded_by_document_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'linked_entity_kind',
            CAST(d.linked_entity_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.linked_entity_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'linked_entity_id',
            CAST(d.linked_entity_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.linked_entity_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'uploaded_by_user_id',
            CAST(d.uploaded_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.uploaded_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'archived_by_user_id',
            CAST(d.archived_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.archived_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'archived_at',
            CONVERT(NVARCHAR(4000), d.archived_at, 126) COLLATE Latin1_General_100_BIN2,
            CONVERT(NVARCHAR(4000), i.archived_at, 126) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_student_document_blobs_record_changes
ON dbo.student_document_blobs
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_document_blobs',
        CAST(COALESCE(i.document_id, d.document_id) AS BIGINT),
        CASE WHEN d.document_id IS NULL THEN 'INSERT' WHEN i.document_id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.document_id = i.document_id
    CROSS APPLY (VALUES
        (N'kek_version',
            CAST(d.kek_version AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.kek_version AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'ciphertext_sha256_hex',
            CAST(d.ciphertext_sha256_hex AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.ciphertext_sha256_hex AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- F. Append-Only Immutability Trigger on dbo.student_document_events --------------------------------

CREATE OR ALTER TRIGGER dbo.trg_student_document_events_immutable
ON dbo.student_document_events
AFTER UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    IF NOT EXISTS (SELECT 1 FROM deleted)
        RETURN;

    THROW 52082, N'dbo.student_document_events is append-only.', 1;
END;
GO

-- ---- G. Explicit sis_query Denial on All 3 Document Imaging Tables -------------------------------------

IF DATABASE_PRINCIPAL_ID(N'sis_query') IS NOT NULL
BEGIN
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_documents TO sis_query;
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_document_blobs TO sis_query;
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_document_events TO sis_query;
END;
GO
