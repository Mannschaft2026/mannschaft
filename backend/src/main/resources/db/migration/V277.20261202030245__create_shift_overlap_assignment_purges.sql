-- CMP-261125-2115 出陣③: 同一シフト表内で時間が重なる既存割当を一回きり片付ける処理の記録表。
--
-- マスター裁定 R2〜R4（2026-12-01〜02）:
--   - 既存の重なり割当は削除する（R2）。削除するのは「未来日（slot_date >= 実行日 JST）かつ ARCHIVED 以外の
--     シフト表」だけで、過去日・ARCHIVED は記録のみ（R3）。
--   - 削除と後始末（予算消化の取消・ToDo の取消）は Flyway の直接 UPDATE ではなく、正規の Service を通す
--     一回きりの Java 処理（ShiftOverlapAssignmentPurgeService）で行う（R4）。
-- 本 migration は DDL だけで、DML を含めない（DDL は暗黙コミットされるため、DML を同じ migration に入れると
-- 途中で失敗したときに半端な状態が残る）。
--
-- 1 行 = 重なりで負けた（slot, user）1 組。主キーは UUIDv7（Java 側で採番。DB 設計原則 6）。
-- UNIQUE(slot_id, user_id) で、Java 処理を再実行しても同じ組を二重に記録しない（冪等）。
-- slot_id / user_id / schedule_id / kept_slot_id には FK を張らない（user はクロスドメイン。shift 内の参照も、
-- 記録表は枠・シフト表が後で消えても運用記録として残すため FK にしない）。
-- 手動ロールバック手順: db/rollback/V277.20261202030245_rollback.sql
-- 運用手順: docs/operations/shift_overlap_assignment_purge.md

CREATE TABLE shift_overlap_assignment_purges (
    id                          BINARY(16)      NOT NULL,
    slot_id                     BIGINT UNSIGNED NOT NULL COMMENT '割当を外した（外すはずだった）枠',
    user_id                     BIGINT UNSIGNED NOT NULL COMMENT '外した（外すはずだった）ユーザー（FK なし）',
    schedule_id                 BIGINT UNSIGNED NOT NULL COMMENT '枠の所属シフト表',
    schedule_status             VARCHAR(20)     NOT NULL COMMENT '実行時のシフト表の状態',
    kept_slot_id                BIGINT UNSIGNED NOT NULL COMMENT '重なりの相手として残した枠（代表 1 件）',
    slot_date                   DATE            NOT NULL,
    start_time                  TIME            NOT NULL,
    end_time                    TIME            NOT NULL,
    ends_next_day               BOOLEAN         NOT NULL,
    original_assigned_user_ids  JSON            NOT NULL COMMENT '外す前の枠の割当（復元の手がかり。丸ごと上書きには使わない）',
    action                      VARCHAR(20)     NOT NULL COMMENT 'PURGED（外した）/ RECORDED_ONLY（記録のみ）',
    recorded_only_reason        VARCHAR(20)     NULL     COMMENT 'RECORDED_ONLY の理由（PAST_DATE / ARCHIVED）',
    assignment_rows_revoked     INT             NOT NULL DEFAULT 0 COMMENT 'REVOKED にした履歴行の件数',
    swaps_cancelled             INT             NOT NULL DEFAULT 0 COMMENT 'CANCELLED にした交代依頼の件数',
    change_requests_expired     INT             NOT NULL DEFAULT 0 COMMENT 'EXPIRED にした変更依頼の件数',
    consumptions_cancelled      INT             NOT NULL DEFAULT 0 COMMENT '取り消した PLANNED 予算消化の件数',
    consumptions_confirmed_left INT             NOT NULL DEFAULT 0 COMMENT '締め済み（CONFIRMED）で触らなかった予算消化の件数',
    todos_cancelled             INT             NOT NULL DEFAULT 0 COMMENT 'CANCELLED にした個人 ToDo の件数',
    aftermath_completed_at      DATETIME(6)     NULL     COMMENT '予算消化・ToDo の後始末を終えた日時（NULL なら再実行で続きを行う）',
    restored_at                 DATETIME(6)     NULL     COMMENT '復元した日時。未復元は NULL',
    created_at                  DATETIME(6)     NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at                  DATETIME(6)     NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uq_soap_slot_user (slot_id, user_id),
    INDEX idx_soap_schedule (schedule_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='CMP-261125-2115 同一シフト表内の重なり割当の一回きり削除の記録';
