CREATE TABLE community_outbox (
    id UUID PRIMARY KEY,
    sequence_number BIGINT GENERATED ALWAYS AS IDENTITY,
    topic TEXT NOT NULL,
    partition_key UUID NOT NULL,
    payload TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    published_at TIMESTAMPTZ,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    claim_token UUID,
    claim_expires_at TIMESTAMPTZ,
    CONSTRAINT community_outbox_claim_pair CHECK ((claim_token IS NULL) = (claim_expires_at IS NULL))
);

CREATE INDEX community_outbox_pending_idx ON community_outbox (sequence_number) WHERE published_at IS NULL;
CREATE INDEX community_outbox_partition_pending_idx ON community_outbox (partition_key, sequence_number)
    WHERE published_at IS NULL;
