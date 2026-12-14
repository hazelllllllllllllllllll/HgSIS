-- District database: Ownership-chained reporting views for K-5 standards marks and K-12 report card snapshots (V021).
--
-- Every view lives in the existing reporting schema (AUTHORIZATION dbo), so sis_query reads through view
-- ownership chaining while the V020 base tables stay explicitly DENYed.
--   * reporting.standards_marks_v / standards_evidence_v: dbo.district_modules('standards_grading') = 1 kill-switch
--     (0 rows when disabled) AND enrollment reach OR section roster reach.
--   * reporting.report_card_snapshots_v: ALWAYS available (core academic function); primary-enrollment office reach
--     or active teacher section reach; NEVER exposes pdf_bytes or snapshot_payload_json.
--   * reporting.honor_roll_standings_v: office/transcript reach only (current 6-12 snapshots).

CREATE VIEW reporting.standards_marks_v
AS
SELECT
    m.id AS mark_id,
    m.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    st.grade_level,
    m.school_id,
    m.school_year_id,
    m.grading_period_id,
    gp.code AS grading_period_code,
    m.section_id,
    sd.code AS domain_code,
    sd.name_en AS domain_name,
    rs.code AS standard_code,
    rs.label_en AS standard_label,
    rs.state_ref_code,
    m.proficiency_code,
    m.numeric_rank,
    m.is_override,
    m.accommodated_flag,
    m.status,
    m.posted_at
FROM dbo.standards_term_marks AS m
JOIN dbo.students AS st ON st.id = m.student_id
JOIN dbo.grading_periods AS gp ON gp.id = m.grading_period_id
JOIN dbo.reporting_standards AS rs ON rs.id = m.reporting_standard_id
JOIN dbo.standards_domains AS sd ON sd.id = rs.domain_id
WHERE EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'standards_grading' AND enabled = 1)
  AND (
      EXISTS (SELECT 1 FROM sis_internal.student_reached_by_enrollment(m.student_id, NULL, m.school_year_id))
      OR EXISTS (SELECT 1 FROM sis_internal.section_roster_reached(m.section_id))
  );
GO

CREATE VIEW reporting.standards_evidence_v
AS
SELECT
    sc.id AS score_id,
    ei.id AS evidence_item_id,
    sc.student_id,
    ei.section_id,
    ei.grading_period_id,
    ei.evidence_date,
    ei.title,
    rs.code AS standard_code,
    sc.proficiency_code,
    sc.numeric_rank,
    sc.status_code,
    ei.published_to_portal
FROM dbo.standards_evidence_scores AS sc
JOIN dbo.standards_evidence_items AS ei ON ei.id = sc.evidence_item_id
JOIN dbo.sections AS sec ON sec.id = ei.section_id
JOIN dbo.reporting_standards AS rs ON rs.id = sc.reporting_standard_id
WHERE ei.active = 1
  AND EXISTS (SELECT 1 FROM dbo.district_modules WHERE module_key = N'standards_grading' AND enabled = 1)
  AND (
      EXISTS (SELECT 1 FROM sis_internal.student_reached_by_enrollment(sc.student_id, NULL, sec.school_year_id))
      OR EXISTS (SELECT 1 FROM sis_internal.section_roster_reached(ei.section_id))
  );
GO

CREATE VIEW reporting.report_card_snapshots_v
AS
SELECT
    s.id AS snapshot_id,
    s.run_id,
    r.run_label,
    s.student_id,
    st.sis_id,
    st.first_name,
    st.last_name,
    s.school_id,
    s.school_year_id,
    s.grading_period_id,
    s.card_kind,
    s.version_number,
    CASE WHEN s.superseded_by_snapshot_id IS NULL THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS is_current,
    s.language_code,
    s.render_format,
    s.issued_date,
    r.portal_release_at,
    s.honor_roll_status,
    s.class_rank,
    s.class_size,
    s.page_count,
    CASE WHEN EXISTS (SELECT 1 FROM dbo.report_card_view_receipts v WHERE v.snapshot_id = s.id)
         THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END AS family_viewed,
    (SELECT MIN(v.first_viewed_at) FROM dbo.report_card_view_receipts v WHERE v.snapshot_id = s.id) AS first_viewed_at
FROM dbo.report_card_snapshots AS s
JOIN dbo.report_card_runs AS r ON r.id = s.run_id
JOIN dbo.students AS st ON st.id = s.student_id
WHERE (
          EXISTS (
              SELECT 1 FROM sis_internal.student_reached_by_enrollment(s.student_id, NULL, s.school_year_id)
          )
          AND EXISTS (
              SELECT 1 FROM dbo.enrollments e
              WHERE e.student_id = s.student_id AND e.school_id = s.school_id AND e.is_primary = 1
          )
      )
   OR EXISTS (
          SELECT 1
          FROM dbo.student_schedules AS ss
          CROSS APPLY sis_internal.section_roster_reached(ss.section_id) AS sr
          WHERE ss.student_id = s.student_id AND ss.status = N'active'
      );
GO

CREATE VIEW reporting.honor_roll_standings_v
AS
SELECT
    s.student_id,
    s.school_id,
    s.school_year_id,
    s.grading_period_id,
    s.term_unweighted_gpa,
    s.term_weighted_gpa,
    s.cumulative_unweighted_gpa,
    s.cumulative_weighted_gpa,
    s.honor_roll_status,
    s.class_rank,
    s.class_size
FROM dbo.report_card_snapshots AS s
WHERE s.card_kind = N'secondary_traditional'
  AND s.superseded_by_snapshot_id IS NULL
  AND EXISTS (SELECT 1 FROM sis_internal.student_transcript_reached(s.student_id));
GO

GRANT SELECT ON reporting.standards_marks_v TO sis_query;
GRANT SELECT ON reporting.standards_evidence_v TO sis_query;
GRANT SELECT ON reporting.report_card_snapshots_v TO sis_query;
GRANT SELECT ON reporting.honor_roll_standings_v TO sis_query;
GO
