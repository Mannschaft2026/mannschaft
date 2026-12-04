-- CMP-261203-1520（再検分 SF3）: 適格喪失の日次整合バッチの「前回の終了位置」を永続化する。
--
-- 日次バッチは 1 回に評価する契約数に上限があり、超えた分は翌回へ回す。開始位置をランダムにすると巡回の保証が
-- ない（確率的）ため、前回の最後に評価した契約 ID（UUIDv7・時刻順）をカーソルとして残し、翌回はその次から始める。
-- 末尾まで読み切ったら last_id を NULL に戻して先頭から始め直す。走査の種類ごとに 1 行（固有キー cursor_key の UNIQUE）。
-- 既存の設定表・ShedLock 表は値を保持できないため、最小の専用表を 1 つだけ足す。
-- 本 migration は DDL だけで、DML を含めない（行は初回の実行時に作る）。
-- 手動ロールバック手順: db/rollback/V282.20261203112000_rollback.sql

CREATE TABLE membership_eligibility_reconcile_cursors (
    id BINARY(16) NOT NULL COMMENT 'UUIDv7',
    cursor_key VARCHAR(50) NOT NULL COMMENT '走査の種類を表す固有キー（キーごとに 1 行）',
    last_id BINARY(16) NULL COMMENT '前回の日次整合で最後に評価した membership_subscriptions.id。NULL は先頭から',
    updated_at DATETIME(6) NOT NULL COMMENT '最終更新（カーソルを進めた日時）',
    PRIMARY KEY (id),
    UNIQUE KEY uq_membership_eligibility_reconcile_cursors_key (cursor_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='適格喪失の日次整合バッチのカーソル（走査の種類＝cursor_key ごとに 1 行）。打ち切りの翌回に続きから評価する';
