-- CMP-261231-2120: 通知一覧のスヌーズを受信箱（inbox_item_states）に一本化する。
-- 旧 API が notifications.snoozed_until に保存した、まだ時刻の来ていないスヌーズを移す。
-- * どちらの列も UTC の壁時計なので値はそのまま写し、接続の時間帯に依らない UTC_TIMESTAMP() と比べる。
-- * 受信箱の状態が既にある通知（受信箱でスヌーズ・保管したもの）は、そちらを正として上書きしない。
-- * 過ぎたスヌーズは移さない（旧仕様は時刻に知らせなかったので、今になって知らせない）。
-- * notifications.snoozed_until の列は残す（以後は書き込まない）。
INSERT INTO inbox_item_states (id, user_id, source_type, source_id, snoozed_until, created_at, updated_at)
SELECT UUID_TO_BIN(UUID()), n.user_id, 'NOTIFICATION', n.id, n.snoozed_until, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6)
FROM notifications n
WHERE n.snoozed_until > UTC_TIMESTAMP()
  AND NOT EXISTS (
      SELECT 1 FROM inbox_item_states s
      WHERE s.user_id = n.user_id AND s.source_type = 'NOTIFICATION' AND s.source_id = n.id
  );
