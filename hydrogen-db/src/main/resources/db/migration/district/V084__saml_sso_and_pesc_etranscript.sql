-- District database: SAML 2.0 Service Provider Identity Providers & PESC eTranscript / Parchment Exports (V084).
--
-- Wave 3 Track 6A (T1-06):
--   * Dual-seeds 2 permissions (sort_order 2880, 2890) into BOTH dbo.permissions and dbo.role_permissions
--     using COLLATE DATABASE_DEFAULT:
--       - security.saml_manage  (area = N'district',   sensitive = 1, default_role_keys = N'district_admin', sort_order = 2880)
--       - registrar.pesc_export (area = N'enrollment', sensitive = 0, default_role_keys = N'district_admin,registrar,school_admin,counselor', sort_order = 2890)
--   * Idempotently widens dbo.auth_identities CHECK constraints to allow provider = N'saml' requiring
--     non-null issuer (IdP EntityID) and subject (NameID).
--   * Idempotently adds ceeb_code and nces_school_id to dbo.schools, and graduation_date to dbo.students.
--   * Creates 2 base tables:
--       1. dbo.saml_identity_providers — Per-district SAML 2.0 IdP configuration & AES-256-GCM sealed SP private keys
--       2. dbo.pesc_transcript_exports — PESC High School Transcript XML v1.6.0 & Parchment bundle export ledger
--   * Adds set-based dbo.record_changes audit triggers (Latin1_General_100_BIN2 + DATALENGTH +
--     SESSION_CONTEXT(N'sis_actor_user_id')):
--       - dbo.trg_saml_identity_providers_record_changes (logs HASHBYTES('SHA2_256', sp_private_key_ciphertext)
--         and sp_key_fingerprint_sha256 only — strictly excludes raw private key ciphertext)
--       - dbo.trg_pesc_transcript_exports_record_changes
--   * Explicitly DENYs SELECT, INSERT, UPDATE, DELETE on both new tables to sis_query.
--
-- Strict SQL Server & Hydrogen invariants:
--   * BIGINT IDENTITY(1,1) PKs; exact numeric types only (BIGINT, INT, BIT; zero FLOAT / REAL).
--   * NVARCHAR, DATETIME2(3) UTC timestamps (SYSUTCDATETIME()), COLLATE DATABASE_DEFAULT,
--     ON DELETE NO ACTION on every foreign key (zero CASCADE / SET NULL), zero RLS policies.

-- ---- A. Permission Dual-Sync (sort_order 2880, 2890; COLLATE DATABASE_DEFAULT) -------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'security.saml_manage', N'district', N'SAML 2.0 Identity Providers',
     N'Configure district SAML 2.0 identity providers, upload IdP metadata XML, and rotate SP signing certificates.',
     1, N'district_admin', 2880),
    (N'registrar.pesc_export', N'enrollment', N'PESC eTranscript & Parchment Export',
     N'Generate PESC High School Transcript XML v1.6.0 files and Parchment-compatible eTranscript bundles with automatic FERPA disclosure logging.',
     0, N'district_admin,registrar,school_admin,counselor', 2890)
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
    (N'security.saml_manage',  N'district_admin'),
    (N'registrar.pesc_export', N'district_admin,registrar,school_admin,counselor')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order IN (2880, 2890)
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. Additive Schema Extensions (auth_identities, schools, students) --------------------------------

IF EXISTS (
    SELECT 1
    FROM sys.check_constraints
    WHERE name = N'ck_auth_identities_provider'
      AND parent_object_id = OBJECT_ID(N'dbo.auth_identities')
)
BEGIN
    ALTER TABLE dbo.auth_identities
        DROP CONSTRAINT ck_auth_identities_provider;
END;
GO

IF NOT EXISTS (
    SELECT 1
    FROM sys.check_constraints
    WHERE name = N'ck_auth_identities_provider'
      AND parent_object_id = OBJECT_ID(N'dbo.auth_identities')
)
BEGIN
    ALTER TABLE dbo.auth_identities
        ADD CONSTRAINT ck_auth_identities_provider
            CHECK (provider IN (N'oidc', N'saml', N'email_otp', N'local', N'passkey'));
END;
GO

IF EXISTS (
    SELECT 1
    FROM sys.check_constraints
    WHERE name = N'ck_auth_identities_oidc_subject'
      AND parent_object_id = OBJECT_ID(N'dbo.auth_identities')
)
BEGIN
    ALTER TABLE dbo.auth_identities
        DROP CONSTRAINT ck_auth_identities_oidc_subject;
END;
GO

IF NOT EXISTS (
    SELECT 1
    FROM sys.check_constraints
    WHERE name = N'ck_auth_identities_oidc_subject'
      AND parent_object_id = OBJECT_ID(N'dbo.auth_identities')
)
BEGIN
    ALTER TABLE dbo.auth_identities
        ADD CONSTRAINT ck_auth_identities_oidc_subject
            CHECK (provider NOT IN (N'oidc', N'saml') OR (issuer IS NOT NULL AND subject IS NOT NULL));
END;
GO

IF COL_LENGTH(N'dbo.schools', N'ceeb_code') IS NULL
BEGIN
    ALTER TABLE dbo.schools
        ADD ceeb_code NVARCHAR(16) NULL;
END;

IF COL_LENGTH(N'dbo.schools', N'nces_school_id') IS NULL
BEGIN
    ALTER TABLE dbo.schools
        ADD nces_school_id NVARCHAR(20) NULL;
END;

IF COL_LENGTH(N'dbo.students', N'graduation_date') IS NULL
BEGIN
    ALTER TABLE dbo.students
        ADD graduation_date DATE NULL;
END;
GO

-- ---- C. dbo.saml_identity_providers (Multi-Tenant SAML 2.0 SP & IdP Configuration) ---------------------

IF OBJECT_ID(N'dbo.saml_identity_providers', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.saml_identity_providers (
        id                        BIGINT IDENTITY(1,1) NOT NULL,
        registration_slug         NVARCHAR(64)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        display_name              NVARCHAR(100)        NOT NULL,
        idp_entity_id             NVARCHAR(400)        COLLATE Latin1_General_100_CS_AS NOT NULL,
        idp_sso_url               NVARCHAR(500)        NOT NULL,
        idp_metadata_xml          NVARCHAR(MAX)        NULL,
        idp_x509_cert_pem         NVARCHAR(MAX)        NOT NULL,
        sp_entity_id              NVARCHAR(400)        COLLATE Latin1_General_100_CS_AS NOT NULL,
        sp_x509_cert_pem          NVARCHAR(MAX)        NOT NULL,
        sp_private_key_ciphertext VARBINARY(MAX)       NOT NULL,
        sp_key_fingerprint_sha256 NVARCHAR(64)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        name_id_format            NVARCHAR(200)        NOT NULL
                                  CONSTRAINT df_saml_idp_name_id_format
                                      DEFAULT N'urn:oasis:names:tc:SAML:1.1:nameid-format:emailAddress',
        email_attribute_name      NVARCHAR(200)        NULL,
        sis_id_attribute_name     NVARCHAR(200)        NULL,
        want_assertions_signed    BIT                  NOT NULL
                                  CONSTRAINT df_saml_idp_want_assertions_signed DEFAULT 1,
        require_signed_responses  BIT                  NOT NULL
                                  CONSTRAINT df_saml_idp_require_signed_responses DEFAULT 1,
        allow_student_portal_sso  BIT                  NOT NULL
                                  CONSTRAINT df_saml_idp_allow_student_portal_sso DEFAULT 1,
        allowed_email_domains     NVARCHAR(1000)       NULL,
        enabled                   BIT                  NOT NULL
                                  CONSTRAINT df_saml_idp_enabled DEFAULT 0,
        created_by_user_id        BIGINT               NULL,
        updated_by_user_id        BIGINT               NULL,
        created_at                DATETIME2(3)         NOT NULL
                                  CONSTRAINT df_saml_idp_created_at DEFAULT SYSUTCDATETIME(),
        updated_at                DATETIME2(3)         NOT NULL
                                  CONSTRAINT df_saml_idp_updated_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_saml_identity_providers PRIMARY KEY (id),
        CONSTRAINT uq_saml_idp_registration_slug UNIQUE (registration_slug),
        CONSTRAINT fk_saml_idp_created_by FOREIGN KEY (created_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT fk_saml_idp_updated_by FOREIGN KEY (updated_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_saml_idp_slug_nonblank CHECK (LEN(LTRIM(RTRIM(registration_slug))) > 0),
        CONSTRAINT ck_saml_idp_display_name_nonblank CHECK (LEN(LTRIM(RTRIM(display_name))) > 0),
        CONSTRAINT ck_saml_idp_entities_nonblank CHECK (
            LEN(LTRIM(RTRIM(idp_entity_id))) > 0
            AND LEN(LTRIM(RTRIM(sp_entity_id))) > 0
        ),
        CONSTRAINT ck_saml_idp_sso_url_nonblank CHECK (LEN(LTRIM(RTRIM(idp_sso_url))) > 0),
        CONSTRAINT ck_saml_idp_certs_nonblank CHECK (
            LEN(LTRIM(RTRIM(idp_x509_cert_pem))) > 0
            AND LEN(LTRIM(RTRIM(sp_x509_cert_pem))) > 0
        ),
        CONSTRAINT ck_saml_idp_private_key_nonempty CHECK (DATALENGTH(sp_private_key_ciphertext) > 0),
        CONSTRAINT ck_saml_idp_fingerprint_len CHECK (LEN(sp_key_fingerprint_sha256) = 64),
        CONSTRAINT ck_saml_idp_name_id_nonblank CHECK (LEN(LTRIM(RTRIM(name_id_format))) > 0)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_saml_identity_providers_enabled'
      AND object_id = OBJECT_ID(N'dbo.saml_identity_providers')
)
BEGIN
    CREATE INDEX ix_saml_identity_providers_enabled
        ON dbo.saml_identity_providers (enabled, id);
END;
GO

-- ---- D. dbo.pesc_transcript_exports (PESC XML v1.6.0 & Parchment Bundle Export Ledger) -----------------

IF OBJECT_ID(N'dbo.pesc_transcript_exports', N'U') IS NULL
BEGIN
    CREATE TABLE dbo.pesc_transcript_exports (
        id                          BIGINT IDENTITY(1,1) NOT NULL,
        student_id                  BIGINT               NOT NULL,
        school_id                   BIGINT               NOT NULL,
        records_transfer_request_id BIGINT               NULL,
        ferpa_disclosure_log_id     BIGINT               NULL,
        export_format               NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        recipient_name              NVARCHAR(240)        NOT NULL,
        recipient_ceeb_code         NVARCHAR(16)         COLLATE Latin1_General_100_CI_AS NULL,
        recipient_organization      NVARCHAR(240)        NULL,
        ferpa_exception_code        NVARCHAR(64)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        document_id                 NVARCHAR(128)        COLLATE Latin1_General_100_CI_AS NOT NULL,
        pesc_xml_sha256             NVARCHAR(64)         COLLATE Latin1_General_100_CI_AS NOT NULL,
        bundle_size_bytes           BIGINT               NOT NULL,
        include_official_pdf        BIT                  NOT NULL
                                    CONSTRAINT df_pesc_exports_include_pdf DEFAULT 1,
        status                      NVARCHAR(20)         COLLATE Latin1_General_100_CI_AS NOT NULL
                                    CONSTRAINT df_pesc_exports_status DEFAULT N'generated',
        exported_by_user_id         BIGINT               NULL,
        exported_at                 DATETIME2(3)         NOT NULL
                                    CONSTRAINT df_pesc_exports_exported_at DEFAULT SYSUTCDATETIME(),
        CONSTRAINT pk_pesc_transcript_exports PRIMARY KEY (id),
        CONSTRAINT uq_pesc_transcript_exports_doc_id UNIQUE (document_id),
        CONSTRAINT fk_pesc_exports_student FOREIGN KEY (student_id)
            REFERENCES dbo.students (id) ON DELETE NO ACTION,
        CONSTRAINT fk_pesc_exports_school FOREIGN KEY (school_id)
            REFERENCES dbo.schools (id) ON DELETE NO ACTION,
        CONSTRAINT fk_pesc_exports_transfer_req FOREIGN KEY (records_transfer_request_id)
            REFERENCES dbo.records_transfer_requests (id) ON DELETE NO ACTION,
        CONSTRAINT fk_pesc_exports_ferpa_log FOREIGN KEY (ferpa_disclosure_log_id)
            REFERENCES dbo.ferpa_disclosure_logs (id) ON DELETE NO ACTION,
        CONSTRAINT fk_pesc_exports_exported_by FOREIGN KEY (exported_by_user_id)
            REFERENCES dbo.users (id) ON DELETE NO ACTION,
        CONSTRAINT ck_pesc_exports_format CHECK (export_format IN (
            N'pesc_xml_1_6_0',
            N'parchment_bundle_zip'
        )),
        CONSTRAINT ck_pesc_exports_status CHECK (status IN (
            N'generated',
            N'downloaded',
            N'dispatched',
            N'failed'
        )),
        CONSTRAINT ck_pesc_exports_recipient_nonblank CHECK (LEN(LTRIM(RTRIM(recipient_name))) > 0),
        CONSTRAINT ck_pesc_exports_ferpa_code_nonblank CHECK (LEN(LTRIM(RTRIM(ferpa_exception_code))) > 0),
        CONSTRAINT ck_pesc_exports_doc_id_nonblank CHECK (LEN(LTRIM(RTRIM(document_id))) > 0),
        CONSTRAINT ck_pesc_exports_sha256_len CHECK (LEN(pesc_xml_sha256) = 64),
        CONSTRAINT ck_pesc_exports_bundle_size CHECK (bundle_size_bytes >= 0)
    );
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_pesc_transcript_exports_student'
      AND object_id = OBJECT_ID(N'dbo.pesc_transcript_exports')
)
BEGIN
    CREATE INDEX ix_pesc_transcript_exports_student
        ON dbo.pesc_transcript_exports (student_id, exported_at DESC);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_pesc_transcript_exports_school'
      AND object_id = OBJECT_ID(N'dbo.pesc_transcript_exports')
)
BEGIN
    CREATE INDEX ix_pesc_transcript_exports_school
        ON dbo.pesc_transcript_exports (school_id, exported_at DESC);
END;
GO

IF NOT EXISTS (
    SELECT 1 FROM sys.indexes
    WHERE name = N'ix_pesc_transcript_exports_transfer'
      AND object_id = OBJECT_ID(N'dbo.pesc_transcript_exports')
)
BEGIN
    CREATE INDEX ix_pesc_transcript_exports_transfer
        ON dbo.pesc_transcript_exports (records_transfer_request_id)
        WHERE records_transfer_request_id IS NOT NULL;
END;
GO

-- ---- E. Set-Based dbo.record_changes Audit Triggers ----------------------------------------------------

-- 1. dbo.saml_identity_providers: logs SHA-256 hash of sp_private_key_ciphertext & sp_key_fingerprint_sha256
--    only — never logs raw private key bytes.
CREATE OR ALTER TRIGGER dbo.trg_saml_identity_providers_record_changes
ON dbo.saml_identity_providers
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'saml_identity_providers',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'registration_slug',
            CAST(d.registration_slug AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.registration_slug AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'display_name',
            CAST(d.display_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.display_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'idp_entity_id',
            CAST(d.idp_entity_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.idp_entity_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'idp_sso_url',
            CAST(d.idp_sso_url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.idp_sso_url AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sp_entity_id',
            CAST(d.sp_entity_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.sp_entity_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sp_key_fingerprint_sha256',
            CAST(d.sp_key_fingerprint_sha256 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.sp_key_fingerprint_sha256 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sp_private_key_ciphertext_sha256',
            CASE WHEN d.sp_private_key_ciphertext IS NULL THEN NULL
                 ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.sp_private_key_ciphertext), 2) END
                COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.sp_private_key_ciphertext IS NULL THEN NULL
                 ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.sp_private_key_ciphertext), 2) END
                COLLATE Latin1_General_100_BIN2),
        (N'name_id_format',
            CAST(d.name_id_format AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.name_id_format AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'email_attribute_name',
            CAST(d.email_attribute_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.email_attribute_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sis_id_attribute_name',
            CAST(d.sis_id_attribute_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.sis_id_attribute_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'want_assertions_signed',
            CAST(d.want_assertions_signed AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.want_assertions_signed AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'require_signed_responses',
            CAST(d.require_signed_responses AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.require_signed_responses AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'allow_student_portal_sso',
            CAST(d.allow_student_portal_sso AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.allow_student_portal_sso AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'allowed_email_domains',
            CAST(d.allowed_email_domains AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.allowed_email_domains AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'enabled',
            CAST(d.enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.enabled AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id',
            CAST(d.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'updated_by_user_id',
            CAST(d.updated_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.updated_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- 2. dbo.pesc_transcript_exports
CREATE OR ALTER TRIGGER dbo.trg_pesc_transcript_exports_record_changes
ON dbo.pesc_transcript_exports
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'pesc_transcript_exports',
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
        (N'school_id',
            CAST(d.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.school_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'records_transfer_request_id',
            CAST(d.records_transfer_request_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.records_transfer_request_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'ferpa_disclosure_log_id',
            CAST(d.ferpa_disclosure_log_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.ferpa_disclosure_log_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'export_format',
            CAST(d.export_format AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.export_format AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'recipient_name',
            CAST(d.recipient_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.recipient_name AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'recipient_ceeb_code',
            CAST(d.recipient_ceeb_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.recipient_ceeb_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'recipient_organization',
            CAST(d.recipient_organization AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.recipient_organization AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'ferpa_exception_code',
            CAST(d.ferpa_exception_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.ferpa_exception_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'document_id',
            CAST(d.document_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.document_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'pesc_xml_sha256',
            CAST(d.pesc_xml_sha256 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.pesc_xml_sha256 AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'bundle_size_bytes',
            CAST(d.bundle_size_bytes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.bundle_size_bytes AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'include_official_pdf',
            CAST(d.include_official_pdf AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.include_official_pdf AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'status',
            CAST(d.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.status AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'exported_by_user_id',
            CAST(d.exported_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2,
            CAST(i.exported_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- F. Explicit sis_query Denial on Both New Tables ---------------------------------------------------

IF DATABASE_PRINCIPAL_ID(N'sis_query') IS NOT NULL
BEGIN
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.saml_identity_providers TO sis_query;
    DENY SELECT, INSERT, UPDATE, DELETE ON dbo.pesc_transcript_exports TO sis_query;
END;
GO
