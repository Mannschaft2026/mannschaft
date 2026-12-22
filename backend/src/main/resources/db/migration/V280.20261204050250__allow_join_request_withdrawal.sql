-- 参加申請（join_requests）の申請者本人による取消（CMP-260909-1033）
--
-- 【警告】既存の UNIQUE インデックス uk_jr_team_pending / uk_jr_org_pending を DROP して張り直す。
--   データは削除しない。張り直し後の制約は旧制約より緩い（PENDING 行だけを一意にする）ため、
--   既存データで新しい制約に違反する行は存在し得ない。
--
-- 1. status に WITHDRAWN（申請者本人の取消）を足す。status は VARCHAR(20) のため値の追加に型変更は不要で、
--    列コメントだけを実際の取り得る値に合わせる。
-- 2. 取消日時 withdrawn_at を足す（審査ではないため reviewed_at / reviewer_user_id は使わない）。
-- 3. 一意性を「PENDING 行だけ」に絞る。
--    旧制約 UNIQUE(team_id|organization_id, requester_user_id, status) は status ごとに 1 行しか許さないため、
--    同じ申請者が同じスコープで 2 回目の取消（申請→取消→再申請→取消）や 2 回目の却下をすると
--    終端状態の履歴どうしが衝突し、2 回目の状態遷移が DataIntegrityViolation で失敗する。
--    PENDING のときだけ 1、それ以外は NULL になる生成列 pending_uq を UNIQUE に使う
--    （MySQL の UNIQUE は NULL を互いに異なる値として扱うため、終端状態の行は何件でも並ぶ）。
--    PENDING の二重申請を DB 層で拒否する二重防御（JoinRequestService#createRequest）は保たれる。
--    前例: shift_requests.active_uq（V208.20260909151717）。
--    Entity 側（JoinRequestEntity#pendingUq）の columnDefinition と一字一句同じであること
--    （統合テストは ddl-auto: create ＋ flyway.enabled: false で走るため、食い違うと本番だけが壊れる）。

ALTER TABLE join_requests
    MODIFY COLUMN status VARCHAR(20) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/APPROVED/REJECTED/WITHDRAWN';

ALTER TABLE join_requests
    ADD COLUMN withdrawn_at TIMESTAMP(6) NULL COMMENT '申請者本人が取り消した日時（WITHDRAWN のときのみ）';

ALTER TABLE join_requests
    ADD COLUMN pending_uq TINYINT GENERATED ALWAYS AS (IF(status = 'PENDING', 1, NULL)) VIRTUAL
        COMMENT '一意性用の生成列（PENDING のときのみ 1、終端状態は NULL）';

ALTER TABLE join_requests
    DROP INDEX uk_jr_team_pending,
    ADD UNIQUE KEY uk_jr_team_pending (team_id, requester_user_id, pending_uq);

ALTER TABLE join_requests
    DROP INDEX uk_jr_org_pending,
    ADD UNIQUE KEY uk_jr_org_pending (organization_id, requester_user_id, pending_uq);
