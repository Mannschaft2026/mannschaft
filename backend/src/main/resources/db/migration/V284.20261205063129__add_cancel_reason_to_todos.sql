-- CMP-261203-1211 PR-1（2026-12-05 マスター裁定）: ToDo に「システムによる取消の理由」列を足す。
--
-- シフト表のアーカイブ解除（ARCHIVED → PUBLISHED・後続の PR-2）で、アーカイブが取り消した ToDo だけを OPEN に戻すため、
-- 取消の由来を記録する。値は SHIFT_ARCHIVED（アーカイブで取り消した）／SHIFT_UNASSIGNED（割当を外して取り消した）。
-- 本人による取消・由来不明・未取消は NULL。CANCELLED 以外へ移ると NULL に戻す。
-- 不変条件は Entity（TodoEntity#cancelBySystem / #changeStatus）で守り、CHECK 制約は付けない（裁定）。
-- 既存の取消済みデータは埋め戻さない（由来が分からないので NULL のまま。裁定）。
-- 追加列のみ（NULL 許容・既定なし・ALGORITHM=INSTANT）で、旧バイナリは読み書きしないため Expand のみで可逆。
-- 本 migration は DDL だけで、DML を含めない。
-- 手動ロールバック手順: db/rollback/V284.20261205063129_rollback.sql

ALTER TABLE todos
    ADD COLUMN cancel_reason VARCHAR(32) NULL
        COMMENT 'システムによる取消の由来（SHIFT_ARCHIVED / SHIFT_UNASSIGNED）。NULL=本人操作・不明・未取消'
        AFTER status,
    ALGORITHM=INSTANT;
