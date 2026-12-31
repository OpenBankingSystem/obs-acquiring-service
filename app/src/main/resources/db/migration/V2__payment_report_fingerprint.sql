-- The processor report and the current payment can differ after local expiry or a later refund.
-- Existing payments keep their original replay checks until the next processor version arrives.
ALTER TABLE acquiring.payments ADD COLUMN report_fingerprint VARCHAR(64);
