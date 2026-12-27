CREATE TABLE space_admission (
    id UUID PRIMARY KEY,
    space_id UUID NOT NULL REFERENCES community_space,
    user_id UUID NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('REQUEST','INVITATION')),
    status TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ,
    responded_at TIMESTAMPTZ,
    actor JSONB,
    message TEXT,
    acceptance JSONB,
    CHECK ((kind = 'REQUEST' AND expires_at IS NULL AND status IN ('PENDING','APPROVED','REJECTED','CANCELLED'))
        OR (kind = 'INVITATION' AND expires_at IS NOT NULL AND actor IS NOT NULL
            AND status IN ('PENDING','ACCEPTED','DECLINED','REVOKED','EXPIRED')))
);
CREATE UNIQUE INDEX admission_pending ON space_admission(space_id,user_id,kind) WHERE status='PENDING';
CREATE INDEX admission_space ON space_admission(space_id,kind,created_at,id);
CREATE INDEX admission_user ON space_admission(user_id,kind,created_at,id);

CREATE TABLE space_admin_audit (
    request_id UUID PRIMARY KEY,
    record JSONB NOT NULL
);

-- Existence only. Do not replicate profile attributes.
CREATE TABLE community_profile (
    user_id UUID PRIMARY KEY
);
