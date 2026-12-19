CREATE TABLE escrow_approval_attempts (
    id BINARY(16) NOT NULL PRIMARY KEY,
    approval_id BINARY(16) NOT NULL,
    escrow_id BINARY(16) NOT NULL,
    binding_hash VARCHAR(64) NOT NULL,
    UNIQUE KEY uq_escrow_approval_attempt_approval (approval_id),
    KEY idx_escrow_approval_attempt_escrow (escrow_id)
);
