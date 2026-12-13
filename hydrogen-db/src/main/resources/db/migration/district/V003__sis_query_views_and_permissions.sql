-- District database: the reporting view over students, and sis_query, the one database user that
-- reports and the AI query layer run as.

-- The students the session's user may see: those in a school the user is scoped to. The user is
-- whoever the session named in SESSION_CONTEXT(N'sis_user_id'). A session that named nobody sees no
-- rows, and one that named something that is not a number gets an error rather than rows.
--
-- The view and dbo.students have the same owner, so a caller needs SELECT on the view only.
CREATE VIEW reporting.students_v
AS
SELECT
    s.id,
    s.sis_id,
    s.uic,
    s.first_name,
    s.last_name,
    s.preferred_first_name,
    s.school_id,
    sc.name AS school_name,
    s.grade_level,
    s.status
FROM dbo.students AS s
JOIN dbo.schools AS sc ON sc.id = s.school_id
WHERE EXISTS (
    SELECT 1
    FROM dbo.user_school_scopes AS uss
    WHERE uss.school_id = s.school_id
      AND uss.user_id = CAST(SESSION_CONTEXT(N'sis_user_id') AS BIGINT)
);
GO

-- sis_query exists in this database only. It has no server login, so nobody can sign in as it and it
-- has no identity in any other district's database. A connection becomes it with
-- EXECUTE AS USER = 'sis_query' WITH NO REVERT, after setting sis_user_id read-only.
CREATE USER sis_query WITHOUT LOGIN;
GO

-- Denied the base tables outright. A DENY beats any GRANT, including one made later by mistake or
-- through a role, so sis_query can reach student data only through the views below.
DENY SELECT, INSERT, UPDATE, DELETE ON SCHEMA::dbo TO sis_query;
DENY SELECT, INSERT, UPDATE, DELETE, EXECUTE ON SCHEMA::sis_internal TO sis_query;

GRANT SELECT ON SCHEMA::reporting TO sis_query;
GRANT SELECT ON SCHEMA::reporting_plans TO sis_query;
GRANT SELECT ON SCHEMA::restricted TO sis_query;
GO
