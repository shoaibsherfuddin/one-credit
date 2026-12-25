-- Every notification that was handled, with the answer it was given.
CREATE TABLE notification (
    key         text PRIMARY KEY,
    content     text NOT NULL,
    status      text,
    detail      text,
    received_at timestamptz NOT NULL DEFAULT now()
);

-- A known key or ID that arrived again with different data. Kept for a person to look at.
CREATE TABLE conflict (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    key         text NOT NULL,
    known       text NOT NULL,
    received    text NOT NULL,
    received_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (key, received)
);

-- A refund that arrives first creates the row with account and amount still empty.
-- Payment and refund both lock this row, so neither can miss the other.
CREATE TABLE payment (
    id      text PRIMARY KEY,
    account text,
    amount  bigint CHECK (amount > 0),
    CHECK ((account IS NULL) = (amount IS NULL))
);

CREATE TABLE refund (
    seq     bigint GENERATED ALWAYS AS IDENTITY,
    id      text PRIMARY KEY,
    payment text NOT NULL REFERENCES payment,
    amount  bigint NOT NULL CHECK (amount > 0),
    state   text NOT NULL CHECK (state IN ('held', 'posted', 'rejected'))
);
CREATE INDEX refund_payment ON refund (payment);

CREATE TABLE account (
    id      text PRIMARY KEY,
    balance bigint NOT NULL DEFAULT 0
);

-- Double entry: a journal is one money movement, and its postings add up to zero.
-- The unique source means one payment or refund can be posted once, whatever the code does.
CREATE TABLE journal (
    id        bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    kind      text NOT NULL CHECK (kind IN ('payment', 'refund')),
    source    text NOT NULL,
    posted_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (kind, source)
);

CREATE TABLE posting (
    journal bigint NOT NULL REFERENCES journal,
    account text NOT NULL,
    amount  bigint NOT NULL CHECK (amount <> 0),
    PRIMARY KEY (journal, account)
);
CREATE INDEX posting_account ON posting (account);

CREATE FUNCTION journal_balances() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    checked bigint;
BEGIN
    IF TG_TABLE_NAME = 'journal' THEN checked := NEW.id; ELSE checked := NEW.journal; END IF;
    IF (SELECT coalesce(sum(amount), 1) FROM posting WHERE journal = checked) <> 0 THEN
        RAISE EXCEPTION 'journal % does not add up to zero', checked USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END $$;

-- Deferred, because the postings are written after the journal in the same transaction.
-- The first trigger catches a journal without postings, the second a posting added later.
CREATE CONSTRAINT TRIGGER journal_balances AFTER INSERT ON journal
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION journal_balances();
CREATE CONSTRAINT TRIGGER posting_balances AFTER INSERT ON posting
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION journal_balances();

CREATE FUNCTION history_is_final() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% rows cannot be changed', TG_TABLE_NAME USING ERRCODE = 'check_violation';
END $$;

CREATE TRIGGER journal_is_final BEFORE UPDATE OR DELETE OR TRUNCATE ON journal
    FOR EACH STATEMENT EXECUTE FUNCTION history_is_final();
CREATE TRIGGER posting_is_final BEFORE UPDATE OR DELETE OR TRUNCATE ON posting
    FOR EACH STATEMENT EXECUTE FUNCTION history_is_final();
