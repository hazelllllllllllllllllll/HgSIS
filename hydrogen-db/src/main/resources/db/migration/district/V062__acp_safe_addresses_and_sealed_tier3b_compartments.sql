-- District database: Michigan ACP Safe Addresses (MCL 780.851), Sealed Tier-3B Compartments,
-- Transport Confidential Liaison RBAC Fix, and CEPI Homeless Audit Redaction (V062).
--
-- Compliance Wave C1 — Track C1-C (P0-08, P0-09, P0-10):
--   * Dual-seeds 4 permissions (sort_order 2590-2620; COLLATE DATABASE_DEFAULT):
--       - state_reporting.cepi_xml_export (area N'state_data', default district_admin ONLY)
--       - tier3.title_ix_manage           (area N'support',    default district_admin)
--       - tier3.threat_assessment_manage  (area N'support',    default district_admin,school_admin)
--       - tier3.juvenile_justice_manage   (area N'support',    default district_admin,school_admin)
--   * Expands dbo.households idempotently with Michigan ACP & shelter safe-address columns
--     and updates dbo.trg_households_record_changes to audit only SHA-256 of ciphertext.
--   * Revokes transportation.confidential_eligible from district_admin & transportation_coordinator
--     (retaining student_stability_liaison) and updates sis_internal.student_has_transportation_reach
--     + restricted.transport_confidential_v so student_stability_liaison (reach = 'none') is NOT
--     locked out while preserving sis_ai_mode = 0 and GRANT SELECT to sis_query.
--   * Updates dbo.trg_cepi_collection_student_snapshots_record_changes to exclude homeless_flag
--     from plaintext dbo.record_changes auditing.
--   * Creates 3 AES-256-GCM sealed Tier-3B compartments (4 base tables):
--       1. dbo.title_ix_cases
--       2. dbo.title_ix_case_roles (+ dbo.trg_title_ix_role_separation THROW 51031 per 34 CFR 106.45)
--       3. dbo.threat_assessment_cases
--       4. dbo.juvenile_justice_notices
--     with SHA-256-only dbo.record_changes audit triggers and explicit DENY ... TO sis_query.
--
-- Strict SQL Server & Hydrogen invariants:
--   * Exact numeric types only (BIGINT, INT, BIT); NVARCHAR; DATETIME2(3) UTC timestamps.
--   * ON DELETE NO ACTION on every foreign key (zero cascades).
--   * COLLATE DATABASE_DEFAULT whenever comparing string columns across tables.
--   * Set-based dbo.record_changes triggers (SHA-256 hex digest ONLY on ciphertext — NEVER plaintext).
--   * Explicit DENY SELECT, INSERT, UPDATE, DELETE ... TO sis_query on all new base tables.

-- ---- A. Permissions (sort_order 2590-2620; dual-synced) ------------------------------------------------

INSERT INTO dbo.permissions (permission_key, area, label, description, sensitive, default_role_keys, sort_order)
SELECT v.permission_key, v.area, v.label, v.description, v.sensitive, v.default_role_keys, v.sort_order
FROM (VALUES
    (N'state_reporting.cepi_xml_export', N'state_data', N'Export CEPI submission XML',
     N'Download unredacted Michigan CEPI MSDS, TSDL, SRM, EOY, Early Childhood, and REP submission XML files containing protected student indicators.',
     1, N'district_admin', 2590),
    (N'tier3.title_ix_manage', N'support', N'Manage Title IX grievance cases (Sealed)',
     N'Tier-3B sealed access: create, manage, and decrypt Title IX grievance cases and enforce 34 CFR 106.45 role separation.',
     1, N'district_admin', 2600),
    (N'tier3.threat_assessment_manage', N'support', N'Manage threat assessment cases (Sealed)',
     N'Tier-3B sealed access: create, manage, and decrypt behavioral threat assessment cases.',
     1, N'district_admin,school_admin', 2610),
    (N'tier3.juvenile_justice_manage', N'support', N'Manage juvenile justice notices (Sealed)',
     N'Tier-3B sealed access: create, manage, and decrypt Michigan juvenile court notifications (MCL 712A.28).',
     1, N'district_admin,school_admin', 2620)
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
    (N'state_reporting.cepi_xml_export', N'district_admin'),
    (N'tier3.title_ix_manage',           N'district_admin'),
    (N'tier3.threat_assessment_manage',  N'district_admin,school_admin'),
    (N'tier3.juvenile_justice_manage',   N'district_admin,school_admin')
) AS v (permission_key, default_role_keys)
    ON v.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
WHERE p.default_role_keys COLLATE DATABASE_DEFAULT <> v.default_role_keys COLLATE DATABASE_DEFAULT;

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, p.permission_key
FROM dbo.permissions AS p
CROSS APPLY STRING_SPLIT(p.default_role_keys, N',') AS d
JOIN dbo.roles AS r
    ON r.role_key COLLATE DATABASE_DEFAULT = LTRIM(RTRIM(d.value)) COLLATE DATABASE_DEFAULT
WHERE p.sort_order BETWEEN 2590 AND 2620
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = p.permission_key COLLATE DATABASE_DEFAULT
  );
GO

-- ---- B. P0-08: dbo.households Michigan ACP & Shelter Safe-Address Columns ------------------------------

IF COL_LENGTH(N'dbo.households', N'address_confidentiality_mode') IS NULL
    ALTER TABLE dbo.households ADD
        address_confidentiality_mode NVARCHAR(24) NOT NULL
            CONSTRAINT df_households_address_confidentiality_mode DEFAULT N'standard';

IF COL_LENGTH(N'dbo.households', N'acp_participant_id') IS NULL
    ALTER TABLE dbo.households ADD
        acp_participant_id NVARCHAR(64) NULL;

IF COL_LENGTH(N'dbo.households', N'actual_address_ciphertext') IS NULL
    ALTER TABLE dbo.households ADD
        actual_address_ciphertext VARBINARY(MAX) NULL;

IF COL_LENGTH(N'dbo.households', N'actual_address_key_version') IS NULL
    ALTER TABLE dbo.households ADD
        actual_address_key_version INT NULL;
GO

IF NOT EXISTS (
    SELECT 1
    FROM sys.check_constraints
    WHERE name = N'ck_households_address_confidentiality_mode'
      AND parent_object_id = OBJECT_ID(N'dbo.households')
)
    ALTER TABLE dbo.households ADD
        CONSTRAINT ck_households_address_confidentiality_mode
            CHECK (address_confidentiality_mode IN (N'standard', N'acp_substitute', N'shelter_suppressed'));
GO

-- Update dbo.households audit trigger: audits ACP metadata + SHA-256 digest ONLY of actual_address_ciphertext.
CREATE OR ALTER TRIGGER dbo.trg_households_record_changes
ON dbo.households
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'households',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'street_line_1',                CAST(d.street_line_1 AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.street_line_1 AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'street_line_2',                CAST(d.street_line_2 AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.street_line_2 AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'city',                         CAST(d.city AS NVARCHAR(4000))                         COLLATE Latin1_General_100_BIN2, CAST(i.city AS NVARCHAR(4000))                         COLLATE Latin1_General_100_BIN2),
        (N'state_code',                   CAST(d.state_code AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2, CAST(i.state_code AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2),
        (N'postal_code',                  CAST(d.postal_code AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.postal_code AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'residency_verified_on',        CAST(d.residency_verified_on AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.residency_verified_on AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'address_confidentiality_mode', CAST(d.address_confidentiality_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.address_confidentiality_mode AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'acp_participant_id',           CAST(d.acp_participant_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.acp_participant_id AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'actual_address_key_version',   CAST(d.actual_address_key_version AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.actual_address_key_version AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'actual_address_ciphertext_sha256',
            CASE WHEN d.actual_address_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.actual_address_ciphertext), 2) END COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.actual_address_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.actual_address_ciphertext), 2) END COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- C. P0-10: Fix Transport Confidential RBAC & restricted.transport_confidential_v -------------------

-- Revoke transportation.confidential_eligible from district_admin and transportation_coordinator
-- (strictly retaining student_stability_liaison).
DELETE rp
FROM dbo.role_permissions AS rp
JOIN dbo.roles AS r ON r.id = rp.role_id
WHERE rp.permission_key COLLATE DATABASE_DEFAULT = N'transportation.confidential_eligible'
  AND r.role_key COLLATE DATABASE_DEFAULT IN (N'district_admin', N'transportation_coordinator');

UPDATE dbo.permissions
SET default_role_keys = N'student_stability_liaison'
WHERE permission_key COLLATE DATABASE_DEFAULT = N'transportation.confidential_eligible';

INSERT INTO dbo.role_permissions (role_id, permission_key)
SELECT r.id, N'transportation.confidential_eligible'
FROM dbo.roles AS r
WHERE r.role_key COLLATE DATABASE_DEFAULT = N'student_stability_liaison'
  AND NOT EXISTS (
      SELECT 1
      FROM dbo.role_permissions AS rp
      WHERE rp.role_id = r.id
        AND rp.permission_key COLLATE DATABASE_DEFAULT = N'transportation.confidential_eligible'
  );
GO

-- Update sis_internal.student_has_transportation_reach so confidential tier permits reach = 'none'
-- (student_stability_liaison) while preserving sis_ai_mode = 0 and transportation.confidential_eligible.
CREATE OR ALTER FUNCTION sis_internal.student_has_transportation_reach(@student_id BIGINT, @tier NVARCHAR(24))
RETURNS TABLE
AS
RETURN (
    SELECT 1 AS reached
    WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'transportation' AND enabled = 1)
      AND (
          (@tier = N'operational' AND (
              EXISTS (
                  SELECT 1
                  FROM dbo.user_role_assignments AS ura
                  JOIN dbo.roles AS r ON r.id = ura.role_id
                  JOIN dbo.users AS u ON u.id = ura.user_id
                  JOIN dbo.role_permissions AS rp ON rp.role_id = r.id
                       AND rp.permission_key IN (N'transportation.desk', N'transportation.dismissal_desk', N'transportation.assign_students')
                  JOIN dbo.enrollments AS e ON e.student_id = @student_id AND e.end_date IS NULL
                  WHERE ura.active = 1
                    AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                    AND u.status = N'active'
                    AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                    AND r.reach IN (N'open_enrollments', N'all_enrollments')
                    AND (ura.school_id IS NULL OR ura.school_id = e.school_id)
              )
              OR EXISTS (
                  SELECT 1
                  FROM dbo.student_schedules AS ss
                  JOIN dbo.section_teachers AS st ON st.section_id = ss.section_id
                  JOIN dbo.users AS u ON u.id = st.user_id AND u.status = N'active'
                  WHERE ss.student_id = @student_id
                    AND ss.status = N'active'
                    AND st.active = 1
                    AND (st.ends_on IS NULL OR st.ends_on >= CAST(SYSUTCDATETIME() AS DATE))
                    AND st.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
              )
              OR EXISTS (
                  SELECT 1
                  FROM dbo.user_role_assignments AS ura
                  JOIN dbo.roles AS r ON r.id = ura.role_id
                  JOIN dbo.users AS u ON u.id = ura.user_id
                  JOIN dbo.role_permissions AS rp ON rp.role_id = r.id AND rp.permission_key = N'transportation.driver_roster'
                  WHERE ura.active = 1
                    AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                    AND u.status = N'active'
                    AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                    AND (
                        EXISTS (
                            SELECT 1
                            FROM dbo.student_transport_assignments AS sta
                            JOIN dbo.transport_routes AS tr ON tr.id = sta.route_id AND tr.active = 1
                            WHERE sta.student_id = @student_id
                              AND sta.active = 1
                              AND sta.effective_from <= CAST(SYSUTCDATETIME() AS DATE)
                              AND (sta.effective_to IS NULL OR sta.effective_to >= CAST(SYSUTCDATETIME() AS DATE))
                              AND (
                                  tr.driver_user_id = ura.user_id
                                  OR EXISTS (
                                      SELECT 1 FROM dbo.transport_route_staff AS trs
                                      WHERE trs.route_id = tr.id
                                        AND trs.user_id = ura.user_id
                                        AND trs.active = 1
                                        AND trs.starts_on <= CAST(SYSUTCDATETIME() AS DATE)
                                        AND (trs.ends_on IS NULL OR trs.ends_on >= CAST(SYSUTCDATETIME() AS DATE))
                                  )
                              )
                        )
                        OR EXISTS (
                            SELECT 1
                            FROM dbo.transport_daily_dismissal_exceptions AS ex
                            JOIN dbo.transport_routes AS tr ON tr.id = ex.route_id AND tr.active = 1
                            WHERE ex.student_id = @student_id
                              AND ex.exception_date = CAST(SYSUTCDATETIME() AS DATE)
                              AND ex.status = N'approved'
                              AND ex.target_mode = N'bus'
                              AND (
                                  tr.driver_user_id = ura.user_id
                                  OR EXISTS (
                                      SELECT 1 FROM dbo.transport_route_staff AS trs
                                      WHERE trs.route_id = tr.id
                                        AND trs.user_id = ura.user_id
                                        AND trs.active = 1
                                        AND trs.starts_on <= CAST(SYSUTCDATETIME() AS DATE)
                                        AND (trs.ends_on IS NULL OR trs.ends_on >= CAST(SYSUTCDATETIME() AS DATE))
                                  )
                              )
                        )
                    )
              )
          ))
          OR (@tier = N'compliance' AND EXISTS (
              SELECT 1
              FROM dbo.user_role_assignments AS ura
              JOIN dbo.roles AS r ON r.id = ura.role_id
              JOIN dbo.users AS u ON u.id = ura.user_id
              JOIN dbo.role_permissions AS rp ON rp.role_id = r.id AND rp.permission_key = N'transportation.compliance'
              JOIN dbo.enrollments AS e ON e.student_id = @student_id AND e.is_primary = 1
              WHERE ura.active = 1
                AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                AND u.status = N'active'
                AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                AND r.reach IN (N'open_enrollments', N'all_enrollments')
                AND (ura.school_id IS NULL OR ura.school_id = e.school_id)
                AND (e.end_date IS NULL OR r.reach = N'all_enrollments')
          ))
          OR (@tier = N'confidential'
              AND ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
              AND EXISTS (
                  SELECT 1
                  FROM dbo.user_role_assignments AS ura
                  JOIN dbo.roles AS r ON r.id = ura.role_id
                  JOIN dbo.users AS u ON u.id = ura.user_id
                  JOIN dbo.role_permissions AS rp
                    ON rp.role_id = r.id
                   AND rp.permission_key COLLATE DATABASE_DEFAULT = N'transportation.confidential_eligible'
                  WHERE ura.active = 1
                    AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
                    AND u.status COLLATE DATABASE_DEFAULT = N'active'
                    AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
                    AND (
                        ura.school_id IS NULL
                        OR EXISTS (
                            SELECT 1
                            FROM dbo.enrollments AS e
                            WHERE e.student_id = @student_id
                              AND e.is_primary = 1
                              AND e.school_id = ura.school_id
                              AND (e.end_date IS NULL OR r.reach COLLATE DATABASE_DEFAULT IN (N'all_enrollments', N'none'))
                        )
                    )
              )
          )
      )
);
GO

DENY SELECT ON sis_internal.student_has_transportation_reach TO sis_query;
GO

-- Recreate restricted.transport_confidential_v so student_stability_liaison (reach = 'none') is NOT locked out,
-- while enforcing transportation module enablement, sis_ai_mode = 0, and transportation.confidential_eligible.
CREATE OR ALTER VIEW restricted.transport_confidential_v
AS
SELECT
    tca.id AS arrangement_id,
    tca.student_id,
    tca.school_year_id,
    tca.program_type,
    tca.school_of_origin_id,
    tca.origin_district_code,
    tca.arrangement_type,
    tca.monthly_cost_estimate,
    tca.cost_share_pct,
    tca.effective_from,
    tca.effective_to,
    tca.status,
    tca.kek_version,
    CASE WHEN LEN(tca.notes_ciphertext) > 0 THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS has_ciphertext,
    tca.created_at
FROM dbo.transport_confidential_arrangements AS tca
WHERE EXISTS (
        SELECT 1
        FROM dbo.district_modules AS dm
        WHERE dm.module_key COLLATE DATABASE_DEFAULT = N'transportation'
          AND dm.enabled = 1
      )
  AND ISNULL(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_ai_mode') AS NVARCHAR(32)))), N''), N'0') = N'0'
  AND EXISTS (
        SELECT 1
        FROM dbo.user_role_assignments AS ura
        JOIN dbo.roles AS r ON r.id = ura.role_id
        JOIN dbo.users AS u
          ON u.id = ura.user_id
         AND u.status COLLATE DATABASE_DEFAULT = N'active'
        JOIN dbo.role_permissions AS rp
          ON rp.role_id = r.id
         AND rp.permission_key COLLATE DATABASE_DEFAULT = N'transportation.confidential_eligible'
        WHERE ura.active = 1
          AND (ura.ended_at IS NULL OR ura.ended_at > SYSUTCDATETIME())
          AND ura.user_id = TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
          AND (
              ura.school_id IS NULL
              OR ura.school_id = tca.school_of_origin_id
              OR EXISTS (
                  SELECT 1
                  FROM dbo.enrollments AS e
                  WHERE e.student_id = tca.student_id
                    AND e.is_primary = 1
                    AND e.school_id = ura.school_id
                    AND (e.end_date IS NULL OR r.reach COLLATE DATABASE_DEFAULT IN (N'all_enrollments', N'none'))
              )
          )
      );
GO

GRANT SELECT ON restricted.transport_confidential_v TO sis_query;
GO

-- ---- D. P0-10: Redact homeless_flag from dbo.cepi_collection_student_snapshots Audit Trigger -----------

CREATE OR ALTER TRIGGER dbo.trg_cepi_collection_student_snapshots_record_changes
ON dbo.cepi_collection_student_snapshots
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'cepi_collection_student_snapshots',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'run_id',            CAST(d.run_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.run_id AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'student_id',        CAST(d.student_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'uic',               CAST(d.uic AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.uic AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2),
        (N'building_eem_code', CAST(d.building_eem_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.building_eem_code AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'grade_code',        CAST(d.grade_code AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.grade_code AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'fte_claimed',       CAST(d.fte_claimed AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.fte_claimed AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'exit_status_code',  CAST(d.exit_status_code AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.exit_status_code AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'econ_disadv',       CAST(d.econ_disadv AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2, CAST(i.econ_disadv AS NVARCHAR(4000))       COLLATE Latin1_General_100_BIN2),
        (N'sped_flag',         CAST(d.sped_flag AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.sped_flag AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'el_flag',           CAST(d.el_flag AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.el_flag AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- E. P0-10: 3 Sealed Tier-3B AES-256-GCM Compartments (4 Base Tables) -------------------------------

-- 1. Title IX grievance cases (34 CFR 106.45 / 106.71)
CREATE TABLE dbo.title_ix_cases (
    id                        BIGINT IDENTITY(1,1) NOT NULL,
    case_number               NVARCHAR(40)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    school_id                 BIGINT               NOT NULL,
    opened_on                 DATE                 NOT NULL,
    status                    NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL
                              CONSTRAINT df_title_ix_cases_status DEFAULT N'intake',
    sealed_payload_ciphertext VARBINARY(MAX)       NOT NULL,
    key_version               INT                  NOT NULL CONSTRAINT df_title_ix_cases_key_version DEFAULT 1,
    created_by_user_id        BIGINT               NULL,
    created_at                DATETIME2(3)         NOT NULL CONSTRAINT df_title_ix_cases_created_at DEFAULT SYSUTCDATETIME(),
    updated_at                DATETIME2(3)         NOT NULL CONSTRAINT df_title_ix_cases_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_title_ix_cases PRIMARY KEY (id),
    CONSTRAINT uq_title_ix_cases_number UNIQUE (case_number),
    CONSTRAINT fk_title_ix_cases_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_title_ix_cases_created_by FOREIGN KEY (created_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_title_ix_cases_status CHECK (status IN (
        N'intake', N'supportive_measures', N'investigation', N'hearing_decision', N'appeal', N'closed'
    ))
);

CREATE INDEX ix_title_ix_cases_school_status
    ON dbo.title_ix_cases (school_id, status, opened_on DESC);

-- 2. Title IX per-case role assignments with 34 CFR 106.45 separation trigger
CREATE TABLE dbo.title_ix_case_roles (
    id          BIGINT IDENTITY(1,1) NOT NULL,
    case_id     BIGINT               NOT NULL,
    user_id     BIGINT               NOT NULL,
    role_kind   NVARCHAR(32)         COLLATE Latin1_General_100_CI_AS NOT NULL,
    assigned_at DATETIME2(3)         NOT NULL CONSTRAINT df_title_ix_case_roles_assigned_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_title_ix_case_roles PRIMARY KEY (id),
    CONSTRAINT uq_title_ix_case_roles UNIQUE (case_id, user_id, role_kind),
    CONSTRAINT fk_title_ix_case_roles_case FOREIGN KEY (case_id)
        REFERENCES dbo.title_ix_cases (id) ON DELETE NO ACTION,
    CONSTRAINT fk_title_ix_case_roles_user FOREIGN KEY (user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_title_ix_case_roles_kind CHECK (role_kind IN (
        N'coordinator', N'investigator', N'decision_maker', N'appeal_reviewer'
    ))
);

CREATE INDEX ix_title_ix_case_roles_user
    ON dbo.title_ix_case_roles (user_id, case_id);

-- 3. Behavioral threat assessment cases
CREATE TABLE dbo.threat_assessment_cases (
    id                        BIGINT IDENTITY(1,1) NOT NULL,
    school_id                 BIGINT               NOT NULL,
    subject_student_id        BIGINT               NULL,
    opened_on                 DATE                 NOT NULL,
    risk_level                NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL
                              CONSTRAINT df_threat_assessment_cases_risk DEFAULT N'low',
    status                    NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL
                              CONSTRAINT df_threat_assessment_cases_status DEFAULT N'open',
    sealed_payload_ciphertext VARBINARY(MAX)       NOT NULL,
    key_version               INT                  NOT NULL CONSTRAINT df_threat_assessment_cases_key_version DEFAULT 1,
    created_by_user_id        BIGINT               NULL,
    created_at                DATETIME2(3)         NOT NULL CONSTRAINT df_threat_assessment_cases_created_at DEFAULT SYSUTCDATETIME(),
    updated_at                DATETIME2(3)         NOT NULL CONSTRAINT df_threat_assessment_cases_updated_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_threat_assessment_cases PRIMARY KEY (id),
    CONSTRAINT fk_threat_assessment_cases_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_threat_assessment_cases_student FOREIGN KEY (subject_student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_threat_assessment_cases_created_by FOREIGN KEY (created_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_threat_assessment_cases_risk CHECK (risk_level IN (
        N'low', N'moderate', N'high', N'imminent'
    )),
    CONSTRAINT ck_threat_assessment_cases_status CHECK (status IN (
        N'open', N'monitoring', N'closed'
    ))
);

CREATE INDEX ix_threat_assessment_cases_school_status
    ON dbo.threat_assessment_cases (school_id, status, opened_on DESC);
CREATE INDEX ix_threat_assessment_cases_student
    ON dbo.threat_assessment_cases (subject_student_id) WHERE subject_student_id IS NOT NULL;

-- 4. Michigan Juvenile Justice court notices (MCL 712A.28)
CREATE TABLE dbo.juvenile_justice_notices (
    id                        BIGINT IDENTITY(1,1) NOT NULL,
    school_id                 BIGINT               NOT NULL,
    student_id                BIGINT               NOT NULL,
    received_on               DATE                 NOT NULL,
    court_reference           NVARCHAR(120)        NULL,
    retain_until_on           DATE                 NULL,
    status                    NVARCHAR(24)         COLLATE Latin1_General_100_CI_AS NOT NULL
                              CONSTRAINT df_juvenile_justice_notices_status DEFAULT N'active',
    sealed_payload_ciphertext VARBINARY(MAX)       NOT NULL,
    key_version               INT                  NOT NULL CONSTRAINT df_juvenile_justice_notices_key_version DEFAULT 1,
    created_by_user_id        BIGINT               NULL,
    created_at                DATETIME2(3)         NOT NULL CONSTRAINT df_juvenile_justice_notices_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_juvenile_justice_notices PRIMARY KEY (id),
    CONSTRAINT fk_juvenile_justice_notices_school FOREIGN KEY (school_id)
        REFERENCES dbo.schools (id) ON DELETE NO ACTION,
    CONSTRAINT fk_juvenile_justice_notices_student FOREIGN KEY (student_id)
        REFERENCES dbo.students (id) ON DELETE NO ACTION,
    CONSTRAINT fk_juvenile_justice_notices_created_by FOREIGN KEY (created_by_user_id)
        REFERENCES dbo.users (id) ON DELETE NO ACTION,
    CONSTRAINT ck_juvenile_justice_notices_status CHECK (status IN (
        N'active', N'archived', N'expunged'
    ))
);

CREATE INDEX ix_juvenile_justice_notices_school_status
    ON dbo.juvenile_justice_notices (school_id, status, received_on DESC);
CREATE INDEX ix_juvenile_justice_notices_student
    ON dbo.juvenile_justice_notices (student_id, status);
GO

-- ---- F. Title IX Role Separation Trigger (34 CFR 106.45; THROW 51031) ----------------------------------

CREATE OR ALTER TRIGGER dbo.trg_title_ix_role_separation
ON dbo.title_ix_case_roles
AFTER INSERT, UPDATE
AS
BEGIN
    SET NOCOUNT ON;

    IF EXISTS (
        SELECT 1
        FROM dbo.title_ix_case_roles AS dm
        JOIN dbo.title_ix_case_roles AS ci
          ON ci.case_id = dm.case_id
         AND ci.user_id = dm.user_id
        WHERE dm.role_kind COLLATE DATABASE_DEFAULT = N'decision_maker'
          AND ci.role_kind COLLATE DATABASE_DEFAULT IN (N'coordinator', N'investigator')
          AND EXISTS (
              SELECT 1
              FROM inserted AS ins
              WHERE ins.case_id = dm.case_id
                AND ins.user_id = dm.user_id
          )
    )
    BEGIN
        THROW 51031, N'Title IX role separation violation (34 CFR 106.45): the same user cannot hold decision_maker and coordinator or investigator on the same case.', 1;
    END
END;
GO

-- ---- G. Set-Based dbo.record_changes Audit Triggers (SHA-256 Digest ONLY on Ciphertext) ----------------

CREATE OR ALTER TRIGGER dbo.trg_title_ix_cases_record_changes
ON dbo.title_ix_cases
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'title_ix_cases',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'case_number',        CAST(d.case_number AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.case_number AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'school_id',          CAST(d.school_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'opened_on',          CAST(d.opened_on AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.opened_on AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'status',             CAST(d.status AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'key_version',        CAST(d.key_version AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.key_version AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id', CAST(d.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sealed_payload_ciphertext_sha256',
            CASE WHEN d.sealed_payload_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.sealed_payload_ciphertext), 2) END COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.sealed_payload_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.sealed_payload_ciphertext), 2) END COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_title_ix_case_roles_record_changes
ON dbo.title_ix_case_roles
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'title_ix_case_roles',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'case_id',   CAST(d.case_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.case_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'user_id',   CAST(d.user_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.user_id AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'role_kind', CAST(d.role_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.role_kind AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_threat_assessment_cases_record_changes
ON dbo.threat_assessment_cases
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'threat_assessment_cases',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',          CAST(d.school_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'subject_student_id', CAST(d.subject_student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.subject_student_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'opened_on',          CAST(d.opened_on AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.opened_on AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'risk_level',         CAST(d.risk_level AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.risk_level AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'status',             CAST(d.status AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'key_version',        CAST(d.key_version AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.key_version AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id', CAST(d.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sealed_payload_ciphertext_sha256',
            CASE WHEN d.sealed_payload_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.sealed_payload_ciphertext), 2) END COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.sealed_payload_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.sealed_payload_ciphertext), 2) END COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_juvenile_justice_notices_record_changes
ON dbo.juvenile_justice_notices
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'juvenile_justice_notices',
        COALESCE(i.id, d.id),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'school_id',          CAST(d.school_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'student_id',         CAST(d.student_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))         COLLATE Latin1_General_100_BIN2),
        (N'received_on',        CAST(d.received_on AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.received_on AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'court_reference',    CAST(d.court_reference AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.court_reference AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'retain_until_on',    CAST(d.retain_until_on AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.retain_until_on AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'status',             CAST(d.status AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'key_version',        CAST(d.key_version AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.key_version AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id', CAST(d.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.created_by_user_id AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'sealed_payload_ciphertext_sha256',
            CASE WHEN d.sealed_payload_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', d.sealed_payload_ciphertext), 2) END COLLATE Latin1_General_100_BIN2,
            CASE WHEN i.sealed_payload_ciphertext IS NULL THEN NULL ELSE CONVERT(NVARCHAR(64), HASHBYTES('SHA2_256', i.sealed_payload_ciphertext), 2) END COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- H. Explicit sis_query Denials on All 4 New Tier-3B Base Tables ------------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.title_ix_cases TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.title_ix_case_roles TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.threat_assessment_cases TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.juvenile_justice_notices TO sis_query;
GO
