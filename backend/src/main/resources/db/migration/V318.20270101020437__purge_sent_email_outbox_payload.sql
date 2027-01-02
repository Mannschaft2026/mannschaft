-- CMP-261230-1648: 送信済み・取消済みのメールは再送しないため、秘密（再設定URL・OTP・ZIPパスワード等）を含む
-- payload_json を消す。以後は送信成功・キャンセルの時点でアプリが消す。
UPDATE email_outbox SET payload_json = NULL
 WHERE status IN ('SENT', 'CANCELLED')
   AND payload_json IS NOT NULL;
