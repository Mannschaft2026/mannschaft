-- CMP-261021-1328: ペア単位の書込調停と、フレンド操作IDの失効・再送判定を保存する。
CREATE TABLE team_friend_pair_states (
    id BINARY(16) NOT NULL,
    team_a_id BIGINT UNSIGNED NOT NULL,
    team_b_id BIGINT UNSIGNED NOT NULL,
    a_to_b_generation BIGINT UNSIGNED NOT NULL DEFAULT 0,
    b_to_a_generation BIGINT UNSIGNED NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_team_friend_pair_state (team_a_id, team_b_id),
    CONSTRAINT chk_team_friend_pair_state_order CHECK (team_a_id < team_b_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE team_friend_follow_operations (
    id BINARY(16) NOT NULL,
    pair_state_id BINARY(16) NOT NULL,
    actor_user_id BIGINT UNSIGNED NOT NULL,
    a_to_b BOOLEAN NOT NULL,
    cancel_generation BIGINT UNSIGNED NOT NULL,
    applied_follow_id BIGINT UNSIGNED NULL,
    created_follow BOOLEAN NOT NULL DEFAULT FALSE,
    expires_at DATETIME(6) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    KEY idx_team_friend_follow_operation_expiry (expires_at, id),
    CONSTRAINT chk_team_friend_follow_operation_direction CHECK (a_to_b IN (0, 1)),
    CONSTRAINT chk_team_friend_follow_operation_created CHECK (created_follow IN (0, 1) AND (created_follow = 0 OR applied_follow_id IS NOT NULL)),
    CONSTRAINT chk_team_friend_follow_operation_expires CHECK (expires_at > created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
