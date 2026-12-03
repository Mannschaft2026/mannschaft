-- CMP-261202-1521: シフト公開時に自動作成した個人 ToDo の linked_schedule_id を補正する（一回きり）。
--
-- 是正前の ShiftToTaskService は、予定（schedules）との連携専用の列 todos.linked_schedule_id に
-- shift_schedules.id を入れていた（誤用）。この列は UNIQUE で、同じシフト表の 2 件目以降の ToDo は作れず、
-- 別の予定と ID が衝突すると連携が壊れていた。作成側は是正後 NULL で作る。既存行を NULL に戻す。
--
-- 対象: シフト枠連動（linked_shift_slot_id あり）で、linked_schedule_id がその枠の shift_slots.schedule_id と
--       一致する行だけ。状態（OPEN / COMPLETED など）・論理削除・枠の論理削除は問わない。
--       一致しない行（本物の予定連携を持つ行）と、シフト枠連動でない予定連携の ToDo は変えない。
--       番号が偶然一致していても、予定側（schedules.linked_todo_id）がその ToDo を指している行は、正当な
--       予算連携（予定との 1:1 連携）なので変えない。
-- 変えるのは linked_schedule_id（と自動更新の updated_at）だけ。status・担当者行（todo_assignees）には触れない。
-- 再実行しても結果は変わらない（Flyway は一回きり。条件も NULL 化済みの行には一致しない）。
--
-- 注意（元に戻せないもの）: 予定連携の解除処理（TodoScheduleLinkService）により、誤った linked_schedule_id を
-- 手がかりに既に消えた schedules.linked_todo_id は、本補正では戻せない（開発環境のみで発生。台帳に記録）。
UPDATE todos t
    INNER JOIN shift_slots sl ON sl.id = t.linked_shift_slot_id
SET t.linked_schedule_id = NULL
WHERE t.linked_schedule_id IS NOT NULL
  AND t.linked_schedule_id = sl.schedule_id
  AND NOT EXISTS (SELECT 1 FROM schedules sc WHERE sc.linked_todo_id = t.id);
