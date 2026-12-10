-- App-owned table (app_schema_history): notes per user, kept up to date by an afterWrite hook.
CREATE TABLE demo_note_counts (
    user_id TEXT PRIMARY KEY,
    notes   BIGINT NOT NULL
);
