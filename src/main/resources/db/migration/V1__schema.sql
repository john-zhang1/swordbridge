-- Deposit Service state store. No credentials are ever stored here.

CREATE TABLE deposit (
    id                  uuid        PRIMARY KEY,
    target_id           text        NOT NULL,
    source_uri          text        NOT NULL,
    doi                 text,
    depositor_id        text        NOT NULL,          -- signed-in identity
    depositor_login     text,                          -- repository login sent as On-Behalf-Of
    fallback_for        text,                          -- who it is for, when the designated account deposits
    authorized_as       text,                          -- 'author <uri>', 'proxy <uri>' or 'staff' (plan 7.4)
    state               text        NOT NULL,
    state_entered_at    timestamptz NOT NULL DEFAULT now(),
    last_good_state     text,                          -- where a FAILED_* deposit resumes
    record              jsonb       NOT NULL,          -- PublicationRecord as reviewed by the user
    rights_attested     boolean     NOT NULL DEFAULT false,
    metadata_only       boolean     NOT NULL DEFAULT false,
    collection_iri      text        NOT NULL,
    edit_iri            text,
    edit_media_iri      text,
    statement_iri       text,
    remote_identifier   text,                          -- DSpace handle once archived
    attempts            integer     NOT NULL DEFAULT 0,
    next_attempt_at     timestamptz,
    last_error_class    text,
    last_error          text,
    -- one sender at a time: the claimant and its lease
    sending_claim       uuid,
    sending_until       timestamptz,
    -- set just before the entry is first POSTed; a later attempt looks for the item before creating another
    entry_attempted_at  timestamptz,
    -- a rejection is confirmed only by a second status poll (deposit.rejection-confirm-after)
    rejection_seen_at   timestamptz,
    rejection_seen_as   text,                          -- IN_PROGRESS (returned) or GONE (deleted)
    link_skipped_reason text,                          -- why the VIVO write-back will not be done
    files_expired_at    timestamptz,                   -- staged files deleted by retention (plan 7.5)
    hidden_at           timestamptz,                   -- removed from "My deposits" (never deleted)
    created_at          timestamptz NOT NULL DEFAULT now(),
    updated_at          timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT deposit_state_valid CHECK (state IN ('DRAFT','VALIDATED','ENTRY_CREATED','FILES_SENT','SUBMITTED',
        'ARCHIVED','LINKED','FAILED_RETRYABLE','FAILED_PERMANENT','REJECTED','WITHDRAWN')),
    CONSTRAINT deposit_iris_together CHECK ((edit_iri IS NULL) = (statement_iri IS NULL))
);

-- One active deposit per publication and per DOI on each target (idempotency).
-- WITHDRAWN and REJECTED deposits release the slot so the work can be deposited again.
CREATE UNIQUE INDEX deposit_active_source ON deposit (target_id, source_uri)
    WHERE state NOT IN ('WITHDRAWN', 'REJECTED');
CREATE UNIQUE INDEX deposit_active_doi ON deposit (target_id, lower(doi))
    WHERE doi IS NOT NULL AND state NOT IN ('WITHDRAWN', 'REJECTED');
CREATE INDEX deposit_due ON deposit (next_attempt_at) WHERE state = 'FAILED_RETRYABLE';
CREATE INDEX deposit_submitted ON deposit (updated_at) WHERE state = 'SUBMITTED';
CREATE INDEX deposit_to_link ON deposit (updated_at) WHERE state = 'ARCHIVED' AND link_skipped_reason IS NULL;
CREATE INDEX deposit_editable ON deposit (updated_at) WHERE state IN ('DRAFT', 'VALIDATED');
CREATE INDEX deposit_state_entered ON deposit (state, state_entered_at);
CREATE INDEX deposit_depositor ON deposit (depositor_id, created_at DESC);

CREATE TABLE deposit_file (
    id            uuid        PRIMARY KEY,
    deposit_id    uuid        NOT NULL REFERENCES deposit (id) ON DELETE CASCADE,
    filename      text        NOT NULL,
    content_type  text        NOT NULL,
    size_bytes    bigint      NOT NULL CHECK (size_bytes > 0),
    md5           char(32)    NOT NULL,
    storage_key   text        NOT NULL,                -- path relative to the staging root
    send_attempts integer     NOT NULL DEFAULT 0,
    sent_at       timestamptz,
    created_at    timestamptz NOT NULL DEFAULT now(),
    UNIQUE (deposit_id, filename)
);

-- Append-only audit trail. Events about a whole target (pause, resume) have
-- deposit_id NULL and target_id set.
CREATE TABLE deposit_event (
    id          bigserial   PRIMARY KEY,
    deposit_id  uuid,
    target_id   text,
    request_id  text,
    actor       text        NOT NULL,
    action      text        NOT NULL,
    from_state  text,
    to_state    text,
    outcome     text        NOT NULL,
    detail      text,
    created_at  timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT deposit_event_subject CHECK (deposit_id IS NOT NULL OR target_id IS NOT NULL)
);
CREATE INDEX deposit_event_deposit ON deposit_event (deposit_id, id);
CREATE INDEX deposit_event_target ON deposit_event (target_id, id) WHERE target_id IS NOT NULL;

CREATE FUNCTION deposit_event_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'deposit_event is append-only';
END $$;
CREATE TRIGGER deposit_event_no_update BEFORE UPDATE OR DELETE ON deposit_event
    FOR EACH ROW EXECUTE FUNCTION deposit_event_append_only();

-- A target is paused when its credential or configuration fails (any CONFIGURATION error), or by
-- staff: no further calls until an operator resumes it.
CREATE TABLE target_pause (
    target_id   text        PRIMARY KEY,
    reason      text        NOT NULL,
    paused_at   timestamptz NOT NULL DEFAULT now()
);
