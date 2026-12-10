-- Last run of each scheduled app job (syncServer { jobs { } }), so a restart neither skips nor repeats
-- runs, and admins can see what ran.
CREATE TABLE job_runs (
    name             TEXT PRIMARY KEY,
    last_started_at  BIGINT NOT NULL,
    last_finished_at BIGINT,
    last_error       TEXT,                     -- NULL when the last run succeeded
    last_duration_ms BIGINT
);
