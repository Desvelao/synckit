-- Invites get a public id (the code itself is stored hashed and never shown again), so a space's owner can list
-- and revoke them; and memberships record when they started. Older rows keep NULL times.
ALTER TABLE invites ADD COLUMN id TEXT;
UPDATE invites SET id = gen_random_uuid()::text WHERE id IS NULL;
ALTER TABLE invites ALTER COLUMN id SET NOT NULL;
CREATE UNIQUE INDEX invites_id ON invites (id);
ALTER TABLE invites ADD COLUMN created_at BIGINT;
CREATE INDEX invites_space ON invites (space_id) WHERE space_id IS NOT NULL;

ALTER TABLE space_members ADD COLUMN joined_at BIGINT;
