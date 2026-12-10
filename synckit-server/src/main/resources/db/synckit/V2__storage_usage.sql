-- Storage usage per user (records + files of the spaces they own), see UsageService.
-- A record's size is the length of its stored JSON: payload plus field versions. Tombstones are tiny
-- and are not counted (usage reads live records only).
ALTER TABLE records
    ADD COLUMN size_bytes BIGINT GENERATED ALWAYS AS (octet_length(payload::text) + octet_length(field_versions::text)) STORED;

-- Files are charged to the owners of the spaces that attach them.
CREATE INDEX attachments_space ON attachments (space_id);

-- Usage is summed over the spaces a user owns.
CREATE INDEX spaces_owner ON spaces (owner_id);
