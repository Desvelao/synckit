-- synckit core schema. App tables live in the app's own migration folder and Flyway history table.

-- One global sequence: the pull cursor. Writers take the records write lock before nextval (see Records.kt),
-- so commit order equals sequence order and a pull never skips a record committed later with a lower seq.
CREATE SEQUENCE server_seq;

CREATE TABLE users (
    id            TEXT PRIMARY KEY,
    username      TEXT NOT NULL UNIQUE,
    password_hash TEXT NOT NULL,
    is_admin      BOOLEAN NOT NULL DEFAULT FALSE,
    disabled      BOOLEAN NOT NULL DEFAULT FALSE,
    quota_bytes   BIGINT,                      -- NULL: the server default
    created_at    BIGINT NOT NULL
);

CREATE TABLE devices (
    id                 TEXT PRIMARY KEY,
    user_id            TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    name               TEXT NOT NULL,
    refresh_token_hash TEXT NOT NULL UNIQUE,
    created_at         BIGINT NOT NULL,
    last_seen          BIGINT NOT NULL,
    revoked            BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE INDEX devices_user ON devices (user_id);

CREATE TABLE spaces (
    id              TEXT PRIMARY KEY,
    kind            TEXT NOT NULL CHECK (kind IN ('personal', 'shared')),
    name            TEXT NOT NULL,
    owner_id        TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    feed_visibility TEXT NOT NULL DEFAULT 'none' CHECK (feed_visibility IN ('none', 'members', 'public')),
    created_at      BIGINT NOT NULL
);
CREATE UNIQUE INDEX spaces_one_personal ON spaces (owner_id) WHERE kind = 'personal';
CREATE INDEX spaces_public_feeds ON spaces (feed_visibility) WHERE feed_visibility <> 'none';

CREATE TABLE space_members (
    space_id TEXT NOT NULL REFERENCES spaces (id) ON DELETE CASCADE,
    user_id  TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    role     TEXT NOT NULL CHECK (role IN ('owner', 'editor', 'viewer')),
    PRIMARY KEY (space_id, user_id)
);
CREATE INDEX space_members_user ON space_members (user_id);

CREATE TABLE feed_subscriptions (
    space_id   TEXT NOT NULL REFERENCES spaces (id) ON DELETE CASCADE,
    user_id    TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    created_at BIGINT NOT NULL,
    PRIMARY KEY (space_id, user_id)
);
CREATE INDEX feed_subscriptions_user ON feed_subscriptions (user_id);

-- All synced app data. A record moved to another space leaves a tombstone in the old one, so at most
-- one live row exists per (type, id).
CREATE TABLE records (
    space_id       TEXT    NOT NULL REFERENCES spaces (id) ON DELETE CASCADE,
    type           TEXT    NOT NULL,
    id             TEXT    NOT NULL,
    server_seq     BIGINT  NOT NULL,
    deleted        BOOLEAN NOT NULL DEFAULT FALSE,
    field_versions JSONB   NOT NULL DEFAULT '{}',
    payload        JSONB   NOT NULL DEFAULT '{}',
    updated_by     TEXT,
    updated_at     BIGINT  NOT NULL,
    PRIMARY KEY (space_id, type, id)
);
CREATE UNIQUE INDEX records_live ON records (type, id) WHERE NOT deleted;
CREATE INDEX records_seq ON records (server_seq);
CREATE INDEX records_space_seq ON records (space_id, server_seq);
CREATE INDEX records_tombstones ON records (updated_at) WHERE deleted;

CREATE TABLE blobs (
    sha256       TEXT PRIMARY KEY,
    size         BIGINT NOT NULL,
    mime_type    TEXT NOT NULL,
    storage_path TEXT NOT NULL,
    created_by   TEXT REFERENCES users (id) ON DELETE SET NULL,
    created_at   BIGINT NOT NULL
);
CREATE INDEX blobs_creator ON blobs (created_by);

-- Interrupted chunked uploads, resumable from `received`.
CREATE TABLE blob_uploads (
    sha256     TEXT   NOT NULL,
    user_id    TEXT   NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    total      BIGINT NOT NULL,
    received   BIGINT NOT NULL,
    mime_type  TEXT   NOT NULL,
    updated_at BIGINT NOT NULL,
    PRIMARY KEY (sha256, user_id)
);

CREATE TABLE attachments (
    blob_sha256 TEXT NOT NULL REFERENCES blobs (sha256),
    space_id    TEXT NOT NULL REFERENCES spaces (id) ON DELETE CASCADE,
    record_type TEXT NOT NULL,
    record_id   TEXT NOT NULL,
    name        TEXT NOT NULL,
    PRIMARY KEY (record_type, record_id, name)
);
CREATE INDEX attachments_blob ON attachments (blob_sha256);

-- Space invites (space_id set) and sign-up invites (space_id NULL). Codes are stored hashed.
CREATE TABLE invites (
    code_hash  TEXT PRIMARY KEY,
    space_id   TEXT REFERENCES spaces (id) ON DELETE CASCADE,
    role       TEXT CHECK (role IN ('editor', 'viewer')),
    created_by TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    expires_at BIGINT NOT NULL,
    used_by    TEXT REFERENCES users (id) ON DELETE SET NULL,
    used_at    BIGINT
);

CREATE TABLE server_settings (
    key   TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
