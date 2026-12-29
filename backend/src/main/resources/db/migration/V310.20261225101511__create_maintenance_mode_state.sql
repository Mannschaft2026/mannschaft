-- F10.1 / CMP-261224-2207: サービス全体の稼働モードの正本。1行だけの表で、切替は必ずこの行をロックして行う。
-- UUIDv7 の生成は V254 と同じ方式。
CREATE TABLE maintenance_mode_state (
    id BINARY(16) NOT NULL,
    singleton_key TINYINT NOT NULL,
    mode VARCHAR(20) NOT NULL,
    schedule_id BIGINT UNSIGNED NULL,
    message TEXT NULL,
    changed_by BIGINT UNSIGNED NULL,
    changed_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uq_maintenance_mode_state_singleton_key UNIQUE (singleton_key),
    CONSTRAINT chk_maintenance_mode_state_singleton CHECK (singleton_key = 1),
    CONSTRAINT chk_maintenance_mode_state_mode CHECK (mode IN ('NORMAL', 'READ_ONLY', 'MAINTENANCE'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

SET @mms_uuid_ms = TIMESTAMPDIFF(
    MICROSECOND, '1970-01-01 00:00:00.000000', UTC_TIMESTAMP(3)
) DIV 1000;
INSERT INTO maintenance_mode_state (id, singleton_key, mode, schedule_id, message, changed_by, changed_at)
VALUES (
    UNHEX(CONCAT(
        LPAD(HEX(@mms_uuid_ms), 12, '0'),
        '7', SUBSTRING(HEX(RANDOM_BYTES(2)), 2, 3),
        HEX(8 + (ORD(RANDOM_BYTES(1)) & 3)),
        SUBSTRING(HEX(RANDOM_BYTES(8)), 2, 15)
    )),
    1, 'NORMAL', NULL, NULL, NULL, UTC_TIMESTAMP(6)
);
