-- Ops tables: the job schedule, HTTP sessions and live events. They live in the separate hydrogen_ops
-- database in multi mode and in the district's own database in single mode (see HydrogenMigrator.migrateOps).
--
-- Rows that belong to one district carry district_slug, so leaving a district can purge them from a shared
-- ops database. Jobs carry it in the front of task_instance instead ("<slug>:<key>"), because db-scheduler
-- owns the shape of its table; see DistrictTaskRunner.instanceId.

-- db-scheduler 17: the standard SQL Server schema. task_data holds UTF-8 JSON (JsonTaskSerializer), never
-- Java-serialized bytes.
CREATE TABLE dbo.scheduled_tasks (
    task_name             VARCHAR(250)      NOT NULL,
    task_instance         VARCHAR(250)      NOT NULL,
    task_data             VARBINARY(MAX)    NULL,
    execution_time        DATETIMEOFFSET(6) NOT NULL,
    picked                BIT               NOT NULL,
    picked_by             VARCHAR(50)       NULL,
    last_success          DATETIMEOFFSET(6) NULL,
    last_failure          DATETIMEOFFSET(6) NULL,
    consecutive_failures  INT               NULL,
    last_heartbeat        DATETIMEOFFSET(6) NULL,
    [version]             BIGINT            NOT NULL,
    priority              SMALLINT          NULL,
    CONSTRAINT pk_scheduled_tasks PRIMARY KEY (task_name, task_instance)
);

CREATE INDEX execution_time_idx ON dbo.scheduled_tasks (execution_time);
CREATE INDEX last_heartbeat_idx ON dbo.scheduled_tasks (last_heartbeat);
CREATE INDEX priority_execution_time_idx ON dbo.scheduled_tasks (priority DESC, execution_time ASC);

-- Spring Session JDBC. The column names and types are the ones Spring Session's own queries expect.
-- district_slug is nullable because Spring Session's stock INSERTs do not set it; whatever creates the
-- session must fill it in for a district exit to find the row.
CREATE TABLE dbo.spring_session (
    primary_id             CHAR(36)     NOT NULL,
    session_id             CHAR(36)     NOT NULL,
    creation_time          BIGINT       NOT NULL,
    last_access_time       BIGINT       NOT NULL,
    max_inactive_interval  INT          NOT NULL,
    expiry_time            BIGINT       NOT NULL,
    principal_name         VARCHAR(100) NULL,
    district_slug          NVARCHAR(63) NULL,
    CONSTRAINT pk_spring_session PRIMARY KEY (primary_id)
);

CREATE UNIQUE INDEX spring_session_ix1 ON dbo.spring_session (session_id);
CREATE INDEX spring_session_ix2 ON dbo.spring_session (expiry_time);
CREATE INDEX spring_session_ix3 ON dbo.spring_session (principal_name);
CREATE INDEX ix_spring_session_district_slug ON dbo.spring_session (district_slug);

-- attribute_bytes is UTF-8 JSON written by JsonSessionAttributeCodec.
CREATE TABLE dbo.spring_session_attributes (
    session_primary_id  CHAR(36)       NOT NULL,
    attribute_name      VARCHAR(200)   NOT NULL,
    attribute_bytes     VARBINARY(MAX) NOT NULL,
    district_slug       NVARCHAR(63)   NULL,
    CONSTRAINT pk_spring_session_attributes PRIMARY KEY (session_primary_id, attribute_name),
    CONSTRAINT fk_spring_session_attributes_session FOREIGN KEY (session_primary_id)
        REFERENCES dbo.spring_session (primary_id) ON DELETE CASCADE
);

CREATE INDEX ix_spring_session_attributes_district_slug ON dbo.spring_session_attributes (district_slug);

-- Server-sent events, shared between nodes: a node that publishes inserts a row, and every node serving a
-- stream for that channel polls for rows with a larger id. channel_key is "<district slug>:<channel>".
CREATE TABLE dbo.live_events (
    id             BIGINT IDENTITY(1,1) NOT NULL,
    district_slug  NVARCHAR(63)         NOT NULL,
    channel_key    NVARCHAR(256)        NOT NULL,
    event_name     NVARCHAR(64)         NOT NULL,
    payload_html   NVARCHAR(MAX)        NOT NULL,
    created_at     DATETIMEOFFSET(6)    NOT NULL CONSTRAINT df_live_events_created_at DEFAULT SYSUTCDATETIME(),
    CONSTRAINT pk_live_events PRIMARY KEY (id)
);

CREATE INDEX ix_live_events_channel_key_id ON dbo.live_events (channel_key, id);
CREATE INDEX ix_live_events_district_slug ON dbo.live_events (district_slug);
