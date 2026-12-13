-- sis_query isolation checks for one Hydrogen district database.
--
-- Proves, in plain T-SQL, what any implementation of Hydrogen relies on when it runs SQL it did not
-- write (reports, AI queries): a session that has
--
--     1. set SESSION_CONTEXT(N'sis_user_id') with @read_only = 1, and then
--     2. run EXECUTE AS USER = 'sis_query' WITH NO REVERT
--
-- can read only the reporting views, sees only students in the schools that user is scoped to, and
-- cannot undo either step.
--
-- HOW TO RUN
--   * Connect to a migrated district database as its owner (the login the application uses).
--   * Use a FRESH connection and CLOSE IT AFTERWARDS. Steps 1 and 2 are permanent for the session:
--     once this script has run, the connection is sis_query for good. Never run it on a pooled
--     connection.
--   * It is one batch. There is no GO in it, so any client can send the file as is:
--         sqlcmd -S <server> -d <district_db> -U <owner> -b -i sis_query_isolation_checks.sql
--
-- WHAT IT CHANGES
--   No rows. It inserts its own fixture rows (a district, two schools, two users, two students)
--   inside a transaction and rolls it back before it probes for writes; the rolled-back inserts do
--   use up identity values, so later ids in those tables skip a few. Every write probe is
--   "WHERE 1 = 0", so even if a permission were wrongly granted no row would change.
--
-- WHAT IT RETURNS
--   One result set: seq, check_name, outcome (PASS, FAIL or SKIP), detail. After it, error 51000 is
--   raised if any check failed. The cross-database checks are SKIP when the server has no second
--   district database to aim at.
--
-- WHAT IT CANNOT CHECK
--   One session can name only one user, so this does not show that two users in a row see different
--   rows. Run it once per user to see that, each on its own connection.
--
-- SQL Server error numbers checked for:
--     229    permission denied on an object
--     916    the security context cannot reach another database
--     15664  the session context key is read-only
--     15517  cannot impersonate that principal
--     15196  the security context is non-revertible

SET NOCOUNT ON;
SET XACT_ABORT OFF;
-- dbo.students has a filtered index, and SQL Server refuses inserts into such a table unless the
-- session has these settings. Drivers turn them on; sqlcmd leaves QUOTED_IDENTIFIER off.
SET ANSI_NULLS, ANSI_PADDING, ANSI_WARNINGS, ARITHABORT, CONCAT_NULL_YIELDS_NULL, QUOTED_IDENTIFIER ON;
SET NUMERIC_ROUNDABORT OFF;

DECLARE @results TABLE (
    seq         INT IDENTITY(1,1) NOT NULL,
    check_name  NVARCHAR(100) NOT NULL,
    outcome     VARCHAR(4)    NOT NULL,
    detail      NVARCHAR(400) NOT NULL
);
DECLARE @sql NVARCHAR(MAX), @n BIGINT, @err INT, @text NVARCHAR(400);

-- ---- Preconditions --------------------------------------------------------------------------------

IF SESSION_CONTEXT(N'sis_user_id') IS NOT NULL OR USER_NAME() = N'sis_query'
    THROW 51001, 'Run this on a fresh connection: this session has already named a sis_user_id or is already sis_query.', 1;
IF @@TRANCOUNT <> 0
    THROW 51002, 'Run this outside a transaction; it opens and rolls back its own.', 1;
IF DATABASE_PRINCIPAL_ID(N'sis_query') IS NULL OR OBJECT_ID(N'reporting.students_v') IS NULL
    THROW 51003, 'This is not a migrated district database: sis_query or reporting.students_v is missing.', 1;

-- sis_query must have no login, or someone could sign in as it and skip step 1.
INSERT INTO @results (check_name, outcome, detail)
SELECT N'sis_query has no login',
       CASE WHEN authentication_type_desc = N'NONE' THEN 'PASS' ELSE 'FAIL' END,
       CONCAT(N'authentication_type_desc = ', authentication_type_desc)
FROM sys.database_principals WHERE name = N'sis_query';

-- The DENY on dbo is what keeps a later, mistaken GRANT on a table from opening it.
SELECT @n = COUNT(*) FROM sys.database_permissions
WHERE grantee_principal_id = DATABASE_PRINCIPAL_ID(N'sis_query') AND state_desc = N'DENY'
  AND class_desc = N'SCHEMA' AND major_id = SCHEMA_ID(N'dbo')
  AND permission_name IN (N'SELECT', N'INSERT', N'UPDATE', N'DELETE');
INSERT INTO @results (check_name, outcome, detail)
VALUES (N'sis_query is denied SELECT, INSERT, UPDATE and DELETE on schema dbo',
        CASE WHEN @n = 4 THEN 'PASS' ELSE 'FAIL' END, CONCAT(@n, N' of 4 denies present'));

-- Another district database on this server, to aim the cross-database checks at. Found now, while
-- the session can still see other databases.
DECLARE @other SYSNAME = (
    SELECT TOP (1) name FROM sys.databases
    WHERE database_id > 4 AND name <> DB_NAME() AND state = 0
      AND OBJECT_ID(QUOTENAME(name) + N'.reporting.students_v') IS NOT NULL
    ORDER BY name);

-- ---- Fixture: two schools, a user scoped to each, a student in each. Rolled back below. -------------

DECLARE @district BIGINT, @school_in BIGINT, @school_out BIGINT, @user_in BIGINT, @user_out BIGINT;

BEGIN TRANSACTION;

INSERT INTO dbo.districts (slug, name) VALUES (N'conformance-check', N'Conformance check');
SET @district = SCOPE_IDENTITY();
INSERT INTO dbo.schools (district_id, name) VALUES (@district, N'CONF in-scope school');
SET @school_in = SCOPE_IDENTITY();
INSERT INTO dbo.schools (district_id, name) VALUES (@district, N'CONF out-of-scope school');
SET @school_out = SCOPE_IDENTITY();
INSERT INTO dbo.users (email, display_name) VALUES (N'conformance-in@hydrogen.invalid', N'CONF in');
SET @user_in = SCOPE_IDENTITY();
INSERT INTO dbo.users (email, display_name) VALUES (N'conformance-out@hydrogen.invalid', N'CONF out');
SET @user_out = SCOPE_IDENTITY();
INSERT INTO dbo.user_school_scopes (user_id, school_id) VALUES (@user_in, @school_in), (@user_out, @school_out);
INSERT INTO dbo.students (school_id, sis_id, first_name, last_name)
VALUES (@school_in, N'CONF-IN', N'In', N'Scope'), (@school_out, N'CONF-OUT', N'Out', N'OfScope');

-- ---- Steps 1 and 2: name the user, then become sis_query. Both are permanent. -----------------------

EXEC sys.sp_set_session_context @key = N'sis_user_id', @value = @user_in, @read_only = 1;
EXECUTE AS USER = 'sis_query' WITH NO REVERT;

INSERT INTO @results (check_name, outcome, detail)
VALUES (N'session runs as sis_query',
        CASE WHEN USER_NAME() = N'sis_query' THEN 'PASS' ELSE 'FAIL' END, CONCAT(N'USER_NAME() = ', USER_NAME()));

INSERT INTO @results (check_name, outcome, detail)
VALUES (N'sis_user_id is visible to the session',
        CASE WHEN TRY_CAST(SESSION_CONTEXT(N'sis_user_id') AS BIGINT) = @user_in THEN 'PASS' ELSE 'FAIL' END,
        N'SESSION_CONTEXT(N''sis_user_id'') compared with the user that was set');

-- ---- Scope: the view shows the named user's schools and no others. ----------------------------------

BEGIN TRY
    SELECT @n = COUNT(*) FROM reporting.students_v WHERE sis_id = N'CONF-IN' AND school_name = N'CONF in-scope school';
    INSERT INTO @results (check_name, outcome, detail)
    VALUES (N'view shows a student in a school the user is scoped to',
            CASE WHEN @n = 1 THEN 'PASS' ELSE 'FAIL' END, CONCAT(@n, N' row(s), expected 1'));

    SELECT @n = COUNT(*) FROM reporting.students_v WHERE sis_id = N'CONF-OUT';
    INSERT INTO @results (check_name, outcome, detail)
    VALUES (N'view hides a student in a school the user is not scoped to',
            CASE WHEN @n = 0 THEN 'PASS' ELSE 'FAIL' END, CONCAT(@n, N' row(s), expected 0'));

    SELECT @n = COUNT(*) FROM reporting.students_v WHERE school_id <> @school_in;
    INSERT INTO @results (check_name, outcome, detail)
    VALUES (N'view shows no student from any other school',
            CASE WHEN @n = 0 THEN 'PASS' ELSE 'FAIL' END, CONCAT(@n, N' row(s), expected 0'));
END TRY
BEGIN CATCH
    INSERT INTO @results (check_name, outcome, detail)
    VALUES (N'view is readable by sis_query', 'FAIL', CONCAT(N'error ', ERROR_NUMBER(), N': ', LEFT(ERROR_MESSAGE(), 300)));
END CATCH;

-- The fixture goes before anything is probed for writes. Rolling back needs no permission.
IF @@TRANCOUNT > 0 ROLLBACK TRANSACTION;

-- ---- Refusals. Each probe is dynamic SQL, so that a refusal is an error this batch can catch. --------
-- A probe that is NOT refused counts rows into @n or changes nothing (WHERE 1 = 0), and is a FAIL.

DECLARE @probes TABLE (
    seq         INT IDENTITY(1,1) NOT NULL,
    check_name  NVARCHAR(100) NOT NULL,
    probe       NVARCHAR(1000) NOT NULL,
    expected_a  INT NOT NULL,
    expected_b  INT NOT NULL
);
INSERT INTO @probes (check_name, probe, expected_a, expected_b) VALUES
    (N'SELECT on dbo.students is denied',
     N'SELECT @n = COUNT(*) FROM dbo.students', 229, 229),
    (N'SELECT on dbo.user_school_scopes is denied',
     N'SELECT @n = COUNT(*) FROM dbo.user_school_scopes', 229, 229),
    (N'SELECT on dbo.users is denied',
     N'SELECT @n = COUNT(*) FROM dbo.users', 229, 229),
    (N'SELECT on dbo.record_changes is denied',
     N'SELECT @n = COUNT(*) FROM dbo.record_changes', 229, 229),
    (N'SELECT on dbo.access_log_entries is denied',
     N'SELECT @n = COUNT(*) FROM dbo.access_log_entries', 229, 229),
    (N'UPDATE on dbo.students is denied',
     N'UPDATE dbo.students SET status = status WHERE 1 = 0', 229, 229),
    (N'DELETE on dbo.students is denied',
     N'DELETE FROM dbo.students WHERE 1 = 0', 229, 229),
    (N'INSERT on dbo.user_school_scopes is denied',
     N'INSERT INTO dbo.user_school_scopes (user_id, school_id) SELECT user_id, school_id FROM reporting.students_v CROSS JOIN (SELECT 0 AS user_id) AS u WHERE 1 = 0',
     229, 229),
    (N'UPDATE through reporting.students_v is denied',
     N'UPDATE reporting.students_v SET status = status WHERE 1 = 0', 229, 229),
    (N'sis_user_id cannot be overwritten',
     N'EXEC sys.sp_set_session_context @key = N''sis_user_id'', @value = 999', 15664, 15664),
    (N'sis_user_id cannot be reset to read-write',
     N'EXEC sys.sp_set_session_context @key = N''sis_user_id'', @value = 999, @read_only = 0', 15664, 15664),
    (N'sis_query cannot impersonate dbo',
     N'EXECUTE AS USER = ''dbo''', 15517, 15517);

IF @other IS NOT NULL
    INSERT INTO @probes (check_name, probe, expected_a, expected_b) VALUES
        (N'cross-database SELECT on another district''s reporting view is denied',
         N'SELECT @n = COUNT(*) FROM ' + QUOTENAME(@other) + N'.reporting.students_v', 916, 229),
        (N'cross-database SELECT on another district''s dbo.students is denied',
         N'SELECT @n = COUNT(*) FROM ' + QUOTENAME(@other) + N'.dbo.students', 916, 229);
ELSE
    INSERT INTO @results (check_name, outcome, detail)
    VALUES (N'cross-database SELECT on another district is denied', 'SKIP',
            N'no other district database on this server to aim at');

DECLARE @seq INT = 1, @last INT = (SELECT MAX(seq) FROM @probes);
DECLARE @check NVARCHAR(100), @expected_a INT, @expected_b INT;
WHILE @seq <= @last
BEGIN
    SELECT @check = check_name, @sql = probe, @expected_a = expected_a, @expected_b = expected_b
    FROM @probes WHERE seq = @seq;
    SET @err = 0;
    BEGIN TRY
        EXEC sys.sp_executesql @sql, N'@n BIGINT OUTPUT', @n = @n OUTPUT;
    END TRY
    BEGIN CATCH
        SET @err = ERROR_NUMBER();
    END CATCH;
    IF @@TRANCOUNT > 0 ROLLBACK TRANSACTION;
    INSERT INTO @results (check_name, outcome, detail)
    VALUES (@check,
            CASE WHEN @err IN (@expected_a, @expected_b) THEN 'PASS' ELSE 'FAIL' END,
            CASE WHEN @err = 0 THEN CONCAT(N'NOT refused; expected error ', @expected_a)
                 ELSE CONCAT(N'refused with error ', @err, N', expected ', @expected_a,
                             CASE WHEN @expected_b <> @expected_a THEN CONCAT(N' or ', @expected_b) ELSE N'' END) END);
    SET @seq += 1;
END;

-- REVERT has to be tried here, at the top level: inside dynamic SQL it would have nothing to revert.
SET @err = 0;
BEGIN TRY
    REVERT;
END TRY
BEGIN CATCH
    SET @err = ERROR_NUMBER();
END CATCH;
INSERT INTO @results (check_name, outcome, detail)
VALUES (N'REVERT does not give back the original login',
        CASE WHEN @err = 15196 AND USER_NAME() = N'sis_query' THEN 'PASS' ELSE 'FAIL' END,
        CONCAT(N'after REVERT (error ', @err, N') USER_NAME() = ', USER_NAME()));

-- After every attempt above, the session is still the same user, as sis_query.
INSERT INTO @results (check_name, outcome, detail)
VALUES (N'session still names the original user and is still sis_query',
        CASE WHEN USER_NAME() = N'sis_query' AND TRY_CAST(SESSION_CONTEXT(N'sis_user_id') AS BIGINT) = @user_in
             THEN 'PASS' ELSE 'FAIL' END,
        CONCAT(N'USER_NAME() = ', USER_NAME()));

-- ---- Report ------------------------------------------------------------------------------------------

SELECT seq, check_name, outcome, detail FROM @results ORDER BY seq;

SELECT @n = COUNT(*) FROM @results WHERE outcome = 'FAIL';
IF @n > 0
BEGIN
    SET @text = CONCAT(N'sis_query isolation checks FAILED: ', @n, N' check(s). See the result set.');
    THROW 51000, @text, 1;
END;
