-- A refund whose bank answer was lost may have moved money. It is not FAILED: lookups go on until the bank decides.
ALTER TABLE acquiring.refunds DROP CONSTRAINT refunds_state_check;
ALTER TABLE acquiring.refunds ADD CONSTRAINT refunds_state_check CHECK (state IN
    ('READY','AUTHORIZED','QUEUED','SENDING','OUTCOME_UNKNOWN','IN_BANK','EXECUTED','REJECTED','FAILED','CANCELLED'));

-- Set before the bank is called: from then on only the bank can say that it did not take the refund.
ALTER TABLE acquiring.tasks ADD COLUMN submitted BOOLEAN NOT NULL DEFAULT FALSE;
UPDATE acquiring.tasks t SET submitted = TRUE WHERE t.kind = 'REFUND'
    AND (t.state = 'LEASED' OR EXISTS (SELECT 1 FROM acquiring.history h WHERE h.subject_id = t.subject_id AND h.action = 'REFUND_DISPATCH_STARTED'));

-- Refunds that earlier versions gave up on without an answer.
CREATE TEMPORARY TABLE unresolved ON COMMIT DROP AS
    SELECT refund_id FROM acquiring.refunds r WHERE r.state = 'FAILED' AND r.failure_code = 'DISPATCH_ATTEMPTS_EXHAUSTED'
      AND EXISTS (SELECT 1 FROM acquiring.tasks t WHERE t.kind = 'REFUND' AND t.subject_id = r.refund_id AND t.submitted);
UPDATE acquiring.refunds SET state = 'OUTCOME_UNKNOWN', failure_code = NULL, revision = revision + 1, updated_at = now()
    WHERE refund_id IN (SELECT refund_id FROM unresolved);
INSERT INTO acquiring.tasks (kind, subject_id, state, available_at, submitted)
    SELECT 'REFUND', refund_id, 'PENDING', now(), TRUE FROM unresolved;
INSERT INTO acquiring.history (subject_id, revision, state, action, actor, code, occurred_at)
    SELECT r.refund_id, r.revision, r.state, 'REFUND_DISPATCH_UNKNOWN', 'acquiring-upgrade', 'BANK_OUTCOME_UNKNOWN', r.updated_at
    FROM acquiring.refunds r JOIN unresolved USING (refund_id);
-- For the staff who chase these refunds with the bank.
CREATE INDEX refunds_unknown_outcome ON acquiring.refunds (updated_at) WHERE state = 'OUTCOME_UNKNOWN';
