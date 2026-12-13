-- District database: row versioning and the schemas everything else is built in.
--
-- READ_COMMITTED_SNAPSHOT and ALLOW_SNAPSHOT_ISOLATION are turned on by HydrogenMigrator just before
-- this script, because SQL Server refuses to change them inside a transaction and Flyway runs each
-- script in one. This script refuses to go on if they are off, so a district database can never be
-- built without them (for example by running Flyway directly instead of through HydrogenMigrator).

IF NOT EXISTS (SELECT 1 FROM sys.databases WHERE database_id = DB_ID() AND is_read_committed_snapshot_on = 1)
    THROW 51001, 'READ_COMMITTED_SNAPSHOT is off. Migrate district databases through HydrogenMigrator, or run: ALTER DATABASE CURRENT SET READ_COMMITTED_SNAPSHOT ON WITH ROLLBACK IMMEDIATE', 1;
GO

IF NOT EXISTS (SELECT 1 FROM sys.databases WHERE database_id = DB_ID() AND snapshot_isolation_state = 1)
    THROW 51002, 'ALLOW_SNAPSHOT_ISOLATION is off. Migrate district databases through HydrogenMigrator, or run: ALTER DATABASE CURRENT SET ALLOW_SNAPSHOT_ISOLATION ON', 1;
GO

-- Every schema is owned by dbo, the owner of the base tables. A view in one of these schemas therefore
-- reads dbo tables through an unbroken ownership chain, and SQL Server checks the caller's permission
-- on the view only. That is how sis_query reads reporting views while being denied the tables.

-- Views that reports and the AI query layer may read, each filtered to the session user's schools.
CREATE SCHEMA reporting AUTHORIZATION dbo;
GO

-- Views over special education and other plan data.
CREATE SCHEMA reporting_plans AUTHORIZATION dbo;
GO

-- Views over the most sensitive data.
CREATE SCHEMA restricted AUTHORIZATION dbo;
GO

-- Helper objects the views use. Nobody is granted anything here.
CREATE SCHEMA sis_internal AUTHORIZATION dbo;
GO
