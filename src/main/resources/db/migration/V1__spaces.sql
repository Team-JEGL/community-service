CREATE TABLE community_space (
    space_id UUID PRIMARY KEY,
    type TEXT NOT NULL CHECK (type IN ('GLOBAL', 'CHANNEL', 'CREW', 'TEAM')),
    parent_id UUID REFERENCES community_space (space_id),
    root_channel_id UUID REFERENCES community_space (space_id),
    -- A SYSTEM principal owns GLOBAL and a user owns every other space.
    owner_id UUID NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('DRAFT', 'SCHEDULED', 'ACTIVE', 'CLOSED', 'ARCHIVED')),
    status_note TEXT,
    name TEXT NOT NULL CHECK (char_length(name) BETWEEN 1 AND 50),
    description TEXT CHECK (char_length(description) <= 1000),
    temporary BOOLEAN NOT NULL,
    scheduled_start_at TIMESTAMPTZ,
    scheduled_end_at TIMESTAMPTZ,
    version BIGINT NOT NULL DEFAULT 1,
    policy_version INTEGER NOT NULL DEFAULT 1,
    join_policy TEXT NOT NULL CHECK (join_policy IN ('OPEN', 'APPROVAL_REQUIRED', 'INVITATION_ONLY')),
    member_limit INTEGER CHECK (member_limit >= 1),
    discovery_policy TEXT,
    policy_updated_by TEXT NOT NULL,
    policy_updated_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK ((type = 'GLOBAL') = (parent_id IS NULL)),
    CHECK (type <> 'GLOBAL' OR (root_channel_id IS NULL AND status = 'ACTIVE' AND NOT temporary)),
    CHECK (type <> 'CHANNEL' OR root_channel_id = space_id),
    CHECK (type = 'GLOBAL' OR discovery_policy IS NOT NULL),
    CHECK (NOT temporary OR scheduled_end_at IS NOT NULL),
    CHECK (status <> 'SCHEDULED' OR scheduled_start_at IS NOT NULL),
    CHECK (scheduled_end_at > scheduled_start_at)
);

CREATE UNIQUE INDEX community_space_single_global_idx ON community_space (type) WHERE type = 'GLOBAL';
CREATE INDEX community_space_owner_idx ON community_space (owner_id) WHERE status NOT IN ('CLOSED', 'ARCHIVED');
CREATE INDEX community_space_start_idx ON community_space (scheduled_start_at) WHERE status = 'SCHEDULED';
CREATE INDEX community_space_end_idx ON community_space (scheduled_end_at)
    WHERE temporary AND status IN ('SCHEDULED', 'ACTIVE');

-- Ended memberships stay so that membership_version keeps growing when a user joins again.
CREATE TABLE space_membership (
    space_id UUID NOT NULL REFERENCES community_space (space_id),
    user_id UUID NOT NULL,
    role TEXT NOT NULL CHECK (role IN ('OWNER', 'ADMIN', 'MEMBER')),
    joined_via TEXT NOT NULL CHECK (joined_via IN ('FOUNDER', 'INVITATION', 'JOIN_REQUEST')),
    joined_at TIMESTAMPTZ NOT NULL,
    membership_version INTEGER NOT NULL DEFAULT 1 CHECK (membership_version >= 1),
    ended_at TIMESTAMPTZ,
    PRIMARY KEY (space_id, user_id)
);

CREATE UNIQUE INDEX space_membership_single_owner_idx ON space_membership (space_id)
    WHERE role = 'OWNER' AND ended_at IS NULL;
CREATE INDEX space_membership_by_space_idx ON space_membership (space_id, joined_at, user_id) WHERE ended_at IS NULL;
CREATE INDEX space_membership_by_user_idx ON space_membership (user_id, joined_at DESC, space_id DESC)
    WHERE ended_at IS NULL;

-- Phase 1 opens spaces by PERMISSION in one transaction, so only completed openings (O2) are ever stored.
CREATE TABLE space_opening (
    opening_id UUID PRIMARY KEY,
    space_id UUID NOT NULL UNIQUE REFERENCES community_space (space_id),
    type TEXT NOT NULL CHECK (type = 'CREW'),
    method TEXT NOT NULL CHECK (method = 'PERMISSION'),
    status TEXT NOT NULL CHECK (status = 'COMPLETED'),
    requested_by UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    settled_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE idempotent_request (
    user_id UUID NOT NULL,
    operation TEXT NOT NULL,
    idempotency_key UUID NOT NULL,
    request_hash TEXT NOT NULL,
    response TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, operation, idempotency_key)
);
