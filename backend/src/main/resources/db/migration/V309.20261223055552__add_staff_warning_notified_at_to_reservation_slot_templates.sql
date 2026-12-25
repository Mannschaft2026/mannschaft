-- 予約枠テンプレの担当者が担当スタッフになれないことを、チームの管理者へ知らせる処理を確保した瞬間を残す（マスター裁定 2026-12-16。CMP-261216-1048 PR-3）。
--
-- 枠の生成の入口で、テンプレの担当者（staff_user_id）が担当者になれないと検知したとき、この列が NULL の行だけを
-- 確保して通知を 1 回だけ発行する（通知は確保の後の非同期処理で送る。送信の失敗は再送しない＝最大 1 回）。
-- 担当者が直された・外された・その人が再び担当者になれる状態に戻ったときに NULL へ戻す。
-- 画面の警告はこの列ではなく、そのときの担当者の判定（ScopeContentAccessGate）で出す。時刻は UTC の壁時計。
-- Entity では insertable=false, updatable=false とし、確保・解除は専用の UPDATE だけで書く
-- （通常の保存が古い値を書き戻さないように。前例: team_org_memberships.invite_notified_at）。
-- 既存のテンプレは補正しない（NULL のまま。次に担当者になれないと検知したとき 1 回通知する）。
-- 同じドメインの列で FK は張らない。新しい表は作らない。
ALTER TABLE reservation_slot_templates
    ADD COLUMN staff_warning_notified_at DATETIME(6) NULL
        COMMENT '担当者が担当スタッフになれない旨の通知処理を確保した瞬間（UTC 壁時計）。NULL は未確保または解消済み'
        AFTER staff_user_id;
