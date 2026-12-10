-- Image reduction (AttachmentsBuilder.reduceImages): an upload is stored under its own hash, a smaller copy under
-- its own; a push that attaches the original is linked to the copy.
CREATE TABLE blob_aliases (
    source_sha256  TEXT   PRIMARY KEY,
    reduced_sha256 TEXT   NOT NULL,
    created_at     BIGINT NOT NULL
);
CREATE INDEX blob_aliases_reduced ON blob_aliases (reduced_sha256);
