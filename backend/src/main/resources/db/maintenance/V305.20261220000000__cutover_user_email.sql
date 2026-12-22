ALTER TABLE users
    MODIFY email_ciphertext TEXT NOT NULL,
    MODIFY email_lookup VARCHAR(64) NOT NULL,
    ADD CONSTRAINT uq_users_email_lookup UNIQUE (email_lookup),
    DROP COLUMN email;
