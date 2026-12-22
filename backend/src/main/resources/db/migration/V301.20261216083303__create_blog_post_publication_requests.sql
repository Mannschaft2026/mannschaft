-- CMP-261207-0834（掲載申請モデル PR2a。親 CMP-261206-2032）: 個人ブログ記事の掲載申請。
-- 仕様 F06.1 の blog_post_publication_requests・blog_post_publication_request_media・blog_posts の 2 列。
--   blog_post_publication_requests: 申請時のスナップショットを持ち、審査はスナップショットに対して行う。
--     PENDING は記事×掲載先ごとに 1 件まで（生成列 pending_unique_key。V267 の active_unique_key と同じ型）。
--     掲載先は team_id / organization_id のちょうど一方（CHECK で XOR）。
--     teams / organizations / users への外部キーは張らない（クロスドメイン FK 禁止。インデックスのみ）。
--     applicant_id は退会の確定（強匿名化）で NULL にするため NULL 許容。
--     退会の確定で applicant_id / reviewer_id を NULL にする UPDATE は、どちらも先頭列の索引に乗せる
--     （idx_bppr_applicant・idx_bppr_reviewer。索引が無いと全走査になり REPEATABLE READ で無関係な行までロックする）。
--   blog_post_publication_request_media: 申請中のスナップショットが参照する画像の固定（孤立掃除の除外）。
--     申請行の削除に連れて消える（同一ドメインの CASCADE）。
--   blog_posts.source_post_id / publication_request_id: 掲載版の行（写し）の掲載元と、今の中身を出した申請。
--     両方 NULL（直接書かれた記事）か両方非 NULL（写し）。写しはチームか組織の行で、個人スコープの写しは無い。
--     生存している写しは記事×掲載先ごとに 1 行（active_unique_key を一意キーに含める）。
-- blog_post_shares の DROP は共有の撤去（子 CMP-261216-1649・PR2b）で行う。
-- 本番は未構築のため既存データの移行は無い。

CREATE TABLE blog_post_publication_requests (
    id BINARY(16) NOT NULL,
    source_post_id BIGINT UNSIGNED NOT NULL,
    team_id BIGINT UNSIGNED NULL,
    organization_id BIGINT UNSIGNED NULL,
    applicant_id BIGINT UNSIGNED NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    snapshot_title VARCHAR(200) NOT NULL,
    snapshot_body MEDIUMTEXT NOT NULL,
    snapshot_excerpt VARCHAR(500) NULL,
    snapshot_cover_image_url VARCHAR(500) NULL,
    source_post_version INT UNSIGNED NOT NULL,
    requested_visibility VARCHAR(30) NOT NULL,
    approved_visibility VARCHAR(30) NULL,
    scheduled_at DATETIME(6) NULL,
    auto_approved BOOLEAN NOT NULL DEFAULT FALSE,
    reviewer_id BIGINT UNSIGNED NULL,
    reviewed_at DATETIME(6) NULL,
    rejection_reason VARCHAR(500) NULL,
    version INT UNSIGNED NOT NULL DEFAULT 1,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    pending_unique_key TINYINT GENERATED ALWAYS AS (IF(status = 'PENDING', 1, NULL)) VIRTUAL,
    PRIMARY KEY (id),
    UNIQUE KEY uq_bppr_pending_team (source_post_id, team_id, pending_unique_key),
    UNIQUE KEY uq_bppr_pending_org (source_post_id, organization_id, pending_unique_key),
    KEY idx_bppr_team_status (team_id, status, created_at),
    KEY idx_bppr_org_status (organization_id, status, created_at),
    KEY idx_bppr_applicant (applicant_id, created_at),
    KEY idx_bppr_reviewer (reviewer_id),
    CONSTRAINT fk_bppr_source_post FOREIGN KEY (source_post_id) REFERENCES blog_posts (id),
    CONSTRAINT chk_bppr_scope CHECK ((team_id IS NULL) <> (organization_id IS NULL)),
    CONSTRAINT chk_bppr_status CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'CANCELLED', 'WITHDRAWN'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE blog_post_publication_request_media (
    id BINARY(16) NOT NULL,
    publication_request_id BINARY(16) NOT NULL,
    s3_key VARCHAR(500) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uq_bpprm_request_key (publication_request_id, s3_key),
    KEY idx_bpprm_key (s3_key),
    CONSTRAINT fk_bpprm_request FOREIGN KEY (publication_request_id)
        REFERENCES blog_post_publication_requests (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

ALTER TABLE blog_posts
    ADD COLUMN source_post_id BIGINT UNSIGNED NULL,
    ADD COLUMN publication_request_id BINARY(16) NULL,
    ADD CONSTRAINT uq_bp_source_team_active UNIQUE (source_post_id, team_id, active_unique_key),
    ADD CONSTRAINT uq_bp_source_org_active UNIQUE (source_post_id, organization_id, active_unique_key),
    ADD INDEX idx_bp_publication_request (publication_request_id),
    ADD CONSTRAINT chk_bp_publication_pair CHECK ((source_post_id IS NULL) = (publication_request_id IS NULL)),
    ADD CONSTRAINT chk_bp_publication_scope CHECK (
        source_post_id IS NULL
        OR (user_id IS NULL AND social_profile_id IS NULL AND (team_id IS NOT NULL OR organization_id IS NOT NULL)));
