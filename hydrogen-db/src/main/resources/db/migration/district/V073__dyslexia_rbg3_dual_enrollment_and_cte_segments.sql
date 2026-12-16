-- District database: 2024 Michigan Dyslexia Screening (PA 146/147), RBG3 Collaborative IRIP Sign-Off,
-- Dual Enrollment Credit Designation & 10-Course Cap Support, CTE 12-Segment Concentrator/Completer
-- Tracking, and Honest Integration Sync Activity Statuses (V073).
--
-- Compliance Wave C4 Track C4-C (P1-22, P1-23, P1-24, P1-25, P2-08):
--   * P1-23 (PA 146 & PA 147 of 2024, MCL 380.1280f): idempotently adds dyslexia screener flag,
--     dyslexia risk flag, and structured subskill_scores_json on dbo.student_assessments.
--   * P1-22 (RBG3, MCL 380.1280f(3)): idempotently adds teacher/principal/parent collaborative
--     IRIP sign-off dates and structured_literacy_focus on dbo.mtss_intervention_plans.
--   * P1-24 & P1-25 (Dual Enrollment MCL 388.513/514/517 & Perkins V / MDE OCTE): idempotently adds
--     credit_designation, cte_segments_completed (0..12), early_middle_college_exempt,
--     tuition_billed_cents, and tuition_cap_cents on dbo.student_cte_dual_enrollments with CHECK constraints.
--   * P2-08 (34 CFR 99.32): widens dbo.integration_activity_logs.status to NVARCHAR(32) and expands
--     ck_integration_activity_logs_status to allow honest N'dry_run' and N'no_provider_configured' statuses.
--   * Updates set-based dbo.record_changes audit triggers via CREATE OR ALTER TRIGGER and re-asserts
--     explicit DENY SELECT, INSERT, UPDATE, DELETE TO sis_query on all modified base tables.

-- ---- A. P1-23: 2024 Michigan Dyslexia Screening Columns on dbo.student_assessments ----------------------

IF COL_LENGTH(N'dbo.student_assessments', N'is_mde_approved_dyslexia_screener') IS NULL
BEGIN
    ALTER TABLE dbo.student_assessments
        ADD is_mde_approved_dyslexia_screener BIT NOT NULL
            CONSTRAINT df_sa_dyslexia_screener DEFAULT 0;
END;

IF COL_LENGTH(N'dbo.student_assessments', N'dyslexia_risk_flagged') IS NULL
BEGIN
    ALTER TABLE dbo.student_assessments
        ADD dyslexia_risk_flagged BIT NOT NULL
            CONSTRAINT df_sa_dyslexia_risk DEFAULT 0;
END;

IF COL_LENGTH(N'dbo.student_assessments', N'subskill_scores_json') IS NULL
BEGIN
    ALTER TABLE dbo.student_assessments
        ADD subskill_scores_json NVARCHAR(MAX) NULL;
END;
GO

IF OBJECT_ID(N'dbo.ck_sa_subskill_scores_json', N'C') IS NULL
BEGIN
    ALTER TABLE dbo.student_assessments
        ADD CONSTRAINT ck_sa_subskill_scores_json CHECK (
            subskill_scores_json IS NULL OR ISJSON(subskill_scores_json) = 1
        );
END;
GO

-- ---- B. P1-22: RBG3 Collaborative Sign-Off & Structured Literacy on dbo.mtss_intervention_plans --------

IF COL_LENGTH(N'dbo.mtss_intervention_plans', N'irip_teacher_signed_on') IS NULL
BEGIN
    ALTER TABLE dbo.mtss_intervention_plans
        ADD irip_teacher_signed_on DATE NULL;
END;

IF COL_LENGTH(N'dbo.mtss_intervention_plans', N'irip_principal_signed_on') IS NULL
BEGIN
    ALTER TABLE dbo.mtss_intervention_plans
        ADD irip_principal_signed_on DATE NULL;
END;

IF COL_LENGTH(N'dbo.mtss_intervention_plans', N'irip_parent_signed_on') IS NULL
BEGIN
    ALTER TABLE dbo.mtss_intervention_plans
        ADD irip_parent_signed_on DATE NULL;
END;

IF COL_LENGTH(N'dbo.mtss_intervention_plans', N'structured_literacy_focus') IS NULL
BEGIN
    ALTER TABLE dbo.mtss_intervention_plans
        ADD structured_literacy_focus NVARCHAR(160) NULL;
END;
GO

-- ---- C. P1-24 & P1-25: Dual Enrollment Credit/Tuition & CTE 12-Segment Tracking ------------------------

IF COL_LENGTH(N'dbo.student_cte_dual_enrollments', N'credit_designation') IS NULL
BEGIN
    ALTER TABLE dbo.student_cte_dual_enrollments
        ADD credit_designation NVARCHAR(24) COLLATE Latin1_General_100_CI_AS NOT NULL
            CONSTRAINT df_scde_credit_desig DEFAULT N'both';
END;

IF COL_LENGTH(N'dbo.student_cte_dual_enrollments', N'cte_segments_completed') IS NULL
BEGIN
    ALTER TABLE dbo.student_cte_dual_enrollments
        ADD cte_segments_completed TINYINT NOT NULL
            CONSTRAINT df_scde_cte_segments DEFAULT 0;
END;

IF COL_LENGTH(N'dbo.student_cte_dual_enrollments', N'early_middle_college_exempt') IS NULL
BEGIN
    ALTER TABLE dbo.student_cte_dual_enrollments
        ADD early_middle_college_exempt BIT NOT NULL
            CONSTRAINT df_scde_emc_exempt DEFAULT 0;
END;

IF COL_LENGTH(N'dbo.student_cte_dual_enrollments', N'tuition_billed_cents') IS NULL
BEGIN
    ALTER TABLE dbo.student_cte_dual_enrollments
        ADD tuition_billed_cents INT NULL;
END;

IF COL_LENGTH(N'dbo.student_cte_dual_enrollments', N'tuition_cap_cents') IS NULL
BEGIN
    ALTER TABLE dbo.student_cte_dual_enrollments
        ADD tuition_cap_cents INT NULL;
END;
GO

IF OBJECT_ID(N'dbo.ck_scde_credit_designation', N'C') IS NULL
BEGIN
    ALTER TABLE dbo.student_cte_dual_enrollments
        ADD CONSTRAINT ck_scde_credit_designation CHECK (
            credit_designation IN (N'college_only', N'high_school_only', N'both')
        );
END;

IF OBJECT_ID(N'dbo.ck_scde_cte_segments_completed', N'C') IS NULL
BEGIN
    ALTER TABLE dbo.student_cte_dual_enrollments
        ADD CONSTRAINT ck_scde_cte_segments_completed CHECK (
            cte_segments_completed BETWEEN 0 AND 12
        );
END;

IF OBJECT_ID(N'dbo.ck_scde_tuition_non_negative', N'C') IS NULL
BEGIN
    ALTER TABLE dbo.student_cte_dual_enrollments
        ADD CONSTRAINT ck_scde_tuition_non_negative CHECK (
            (tuition_billed_cents IS NULL OR tuition_billed_cents >= 0)
            AND (tuition_cap_cents IS NULL OR tuition_cap_cents >= 0)
        );
END;
GO

-- ---- D. P2-08: Expand dbo.integration_activity_logs.status for Honest Sync Statuses --------------------

IF OBJECT_ID(N'dbo.ck_integration_activity_logs_status', N'C') IS NOT NULL
BEGIN
    ALTER TABLE dbo.integration_activity_logs
        DROP CONSTRAINT ck_integration_activity_logs_status;
END;

IF EXISTS (
    SELECT 1
    FROM sys.columns
    WHERE object_id = OBJECT_ID(N'dbo.integration_activity_logs')
      AND name = N'status'
      AND max_length < 64
)
BEGIN
    ALTER TABLE dbo.integration_activity_logs
        ALTER COLUMN status NVARCHAR(32) COLLATE Latin1_General_100_CI_AS NOT NULL;
END;
GO

IF OBJECT_ID(N'dbo.ck_integration_activity_logs_status', N'C') IS NULL
BEGIN
    ALTER TABLE dbo.integration_activity_logs
        ADD CONSTRAINT ck_integration_activity_logs_status CHECK (
            status IN (
                N'succeeded',
                N'exceptions',
                N'failed',
                N'dry_run',
                N'no_provider_configured'
            )
        );
END;
GO

-- ---- E. Update Set-Based dbo.record_changes Audit Triggers ---------------------------------------------

CREATE OR ALTER TRIGGER dbo.trg_student_assessments_record_changes
ON dbo.student_assessments
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_assessments',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',                       CAST(d.student_id AS NVARCHAR(4000))                       COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))                       COLLATE Latin1_General_100_BIN2),
        (N'school_id',                        CAST(d.school_id AS NVARCHAR(4000))                        COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))                        COLLATE Latin1_General_100_BIN2),
        (N'school_year_id',                   CAST(d.school_year_id AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2),
        (N'assessment_family',                CAST(d.assessment_family AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.assessment_family AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'subject_area',                     CAST(d.subject_area AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2, CAST(i.subject_area AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2),
        (N'administration_window',            CAST(d.administration_window AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.administration_window AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'administered_on',                  CAST(d.administered_on AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.administered_on AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'grade_tested',                     CAST(d.grade_tested AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2, CAST(i.grade_tested AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2),
        (N'scale_score',                      CAST(d.scale_score AS NVARCHAR(4000))                      COLLATE Latin1_General_100_BIN2, CAST(i.scale_score AS NVARCHAR(4000))                      COLLATE Latin1_General_100_BIN2),
        (N'percentile',                       CAST(d.percentile AS NVARCHAR(4000))                       COLLATE Latin1_General_100_BIN2, CAST(i.percentile AS NVARCHAR(4000))                       COLLATE Latin1_General_100_BIN2),
        (N'proficiency_level',                CAST(d.proficiency_level AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.proficiency_level AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'growth_percentile',                CAST(d.growth_percentile AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.growth_percentile AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'lexile_score',                     CAST(d.lexile_score AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2, CAST(i.lexile_score AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2),
        (N'rbg3_flagged',                     CAST(d.rbg3_flagged AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2, CAST(i.rbg3_flagged AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2),
        (N'is_mde_approved_dyslexia_screener',CAST(d.is_mde_approved_dyslexia_screener AS NVARCHAR(4000))COLLATE Latin1_General_100_BIN2, CAST(i.is_mde_approved_dyslexia_screener AS NVARCHAR(4000))COLLATE Latin1_General_100_BIN2),
        (N'dyslexia_risk_flagged',            CAST(d.dyslexia_risk_flagged AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2, CAST(i.dyslexia_risk_flagged AS NVARCHAR(4000))            COLLATE Latin1_General_100_BIN2),
        (N'subskill_scores_json',             CAST(d.subskill_scores_json AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.subskill_scores_json AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'linked_irip_plan_id',              CAST(d.linked_irip_plan_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.linked_irip_plan_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'import_batch_id',                  CAST(d.import_batch_id AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.import_batch_id AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'notes',                            CAST(d.notes AS NVARCHAR(4000))                            COLLATE Latin1_General_100_BIN2, CAST(i.notes AS NVARCHAR(4000))                            COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id',               CAST(d.created_by_user_id AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2, CAST(i.created_by_user_id AS NVARCHAR(4000))               COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_mtss_intervention_plans_record_changes
ON dbo.mtss_intervention_plans
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'mtss_intervention_plans',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'tier',                     CAST(d.tier AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2, CAST(i.tier AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2),
        (N'domain',                   CAST(d.domain AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2, CAST(i.domain AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2),
        (N'status',                   CAST(d.status AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2, CAST(i.status AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2),
        (N'applies_to_host_schools',  CAST(d.applies_to_host_schools AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2, CAST(i.applies_to_host_schools AS NVARCHAR(4000))  COLLATE Latin1_General_100_BIN2),
        (N'irip_teacher_signed_on',   CAST(d.irip_teacher_signed_on AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2, CAST(i.irip_teacher_signed_on AS NVARCHAR(4000))   COLLATE Latin1_General_100_BIN2),
        (N'irip_principal_signed_on', CAST(d.irip_principal_signed_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.irip_principal_signed_on AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'irip_parent_signed_on',    CAST(d.irip_parent_signed_on AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.irip_parent_signed_on AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'structured_literacy_focus',CAST(d.structured_literacy_focus AS NVARCHAR(4000))COLLATE Latin1_General_100_BIN2, CAST(i.structured_literacy_focus AS NVARCHAR(4000))COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

CREATE OR ALTER TRIGGER dbo.trg_student_cte_dual_enrollments_record_changes
ON dbo.student_cte_dual_enrollments
AFTER INSERT, UPDATE, DELETE
AS
BEGIN
    SET NOCOUNT ON;

    INSERT INTO dbo.record_changes
        (table_name, record_id, operation, column_name, old_value, new_value, actor_user_id)
    SELECT
        N'student_cte_dual_enrollments',
        CAST(COALESCE(i.id, d.id) AS BIGINT),
        CASE WHEN d.id IS NULL THEN 'INSERT' WHEN i.id IS NULL THEN 'DELETE' ELSE 'UPDATE' END,
        c.column_name,
        c.old_value,
        c.new_value,
        TRY_CAST(NULLIF(LTRIM(RTRIM(CAST(SESSION_CONTEXT(N'sis_actor_user_id') AS NVARCHAR(32)))), N'') AS BIGINT)
    FROM inserted AS i
    FULL OUTER JOIN deleted AS d ON d.id = i.id
    CROSS APPLY (VALUES
        (N'student_id',                  CAST(d.student_id AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.student_id AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'school_id',                   CAST(d.school_id AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2, CAST(i.school_id AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2),
        (N'school_year_id',              CAST(d.school_year_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2, CAST(i.school_year_id AS NVARCHAR(4000))              COLLATE Latin1_General_100_BIN2),
        (N'course_id',                   CAST(d.course_id AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2, CAST(i.course_id AS NVARCHAR(4000))                   COLLATE Latin1_General_100_BIN2),
        (N'program_type',                CAST(d.program_type AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.program_type AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'cte_cip_code',                CAST(d.cte_cip_code AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2, CAST(i.cte_cip_code AS NVARCHAR(4000))                COLLATE Latin1_General_100_BIN2),
        (N'cte_psn',                     CAST(d.cte_psn AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2, CAST(i.cte_psn AS NVARCHAR(4000))                     COLLATE Latin1_General_100_BIN2),
        (N'cte_status',                  CAST(d.cte_status AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2, CAST(i.cte_status AS NVARCHAR(4000))                  COLLATE Latin1_General_100_BIN2),
        (N'credit_designation',          CAST(d.credit_designation AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.credit_designation AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2),
        (N'cte_segments_completed',      CAST(d.cte_segments_completed AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2, CAST(i.cte_segments_completed AS NVARCHAR(4000))      COLLATE Latin1_General_100_BIN2),
        (N'early_middle_college_exempt', CAST(d.early_middle_college_exempt AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2, CAST(i.early_middle_college_exempt AS NVARCHAR(4000)) COLLATE Latin1_General_100_BIN2),
        (N'tuition_billed_cents',        CAST(d.tuition_billed_cents AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2, CAST(i.tuition_billed_cents AS NVARCHAR(4000))        COLLATE Latin1_General_100_BIN2),
        (N'tuition_cap_cents',           CAST(d.tuition_cap_cents AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2, CAST(i.tuition_cap_cents AS NVARCHAR(4000))           COLLATE Latin1_General_100_BIN2),
        (N'provider_or_college_name',    CAST(d.provider_or_college_name AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2, CAST(i.provider_or_college_name AS NVARCHAR(4000))    COLLATE Latin1_General_100_BIN2),
        (N'college_credits',             CAST(d.college_credits AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2, CAST(i.college_credits AS NVARCHAR(4000))             COLLATE Latin1_General_100_BIN2),
        (N'mentor_name',                 CAST(d.mentor_name AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2, CAST(i.mentor_name AS NVARCHAR(4000))                 COLLATE Latin1_General_100_BIN2),
        (N'notes',                       CAST(d.notes AS NVARCHAR(4000))                       COLLATE Latin1_General_100_BIN2, CAST(i.notes AS NVARCHAR(4000))                       COLLATE Latin1_General_100_BIN2),
        (N'created_by_user_id',          CAST(d.created_by_user_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2, CAST(i.created_by_user_id AS NVARCHAR(4000))          COLLATE Latin1_General_100_BIN2)
    ) AS c (column_name, old_value, new_value)
    WHERE (c.old_value IS NULL AND c.new_value IS NOT NULL)
       OR (c.old_value IS NOT NULL AND c.new_value IS NULL)
       OR c.old_value <> c.new_value
       OR DATALENGTH(c.old_value) <> DATALENGTH(c.new_value);
END;
GO

-- ---- F. Re-Assert Explicit sis_query Denials on All Modified Base Tables -------------------------------

DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_assessments TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.mtss_intervention_plans TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.student_cte_dual_enrollments TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE ON dbo.integration_activity_logs TO sis_query;
GO
