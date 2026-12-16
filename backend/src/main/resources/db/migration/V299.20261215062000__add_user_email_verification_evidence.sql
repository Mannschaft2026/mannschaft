-- 現在の登録メールについて確認証拠を記録した時刻（UTC）。
ALTER TABLE users
    ADD COLUMN email_verified_at DATETIME(6) NULL;

-- 旧方式のメール認証トークンに宛先は無い。使用済み変更トークンがあるときは、
-- 確認された新宛先が現在値と一致する場合だけ記録する。変更の無い標準登録は使用済み登録トークンで確認できる。
UPDATE users u
SET u.email_verified_at = UTC_TIMESTAMP(6)
WHERE u.deleted_at IS NULL
  AND u.email NOT LIKE '%@%.mannschaft.internal'
  AND (
    EXISTS (
        SELECT 1 FROM email_change_tokens t
        WHERE t.user_id = u.id AND t.used_at IS NOT NULL
          AND CAST(t.new_email AS BINARY) = CAST(u.email AS BINARY)
    )
    OR (
        EXISTS (
            SELECT 1 FROM email_verification_tokens t
            WHERE t.user_id = u.id AND t.used_at IS NOT NULL
        )
        AND NOT EXISTS (
            SELECT 1 FROM email_change_tokens t
            WHERE t.user_id = u.id AND t.used_at IS NOT NULL
        )
    )
  );
