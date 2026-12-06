-- CMP-261204-2259: シフト管理者がメンバーのシフト希望を直接入力・変更・削除できるようにする。
-- 管理者が入力した希望に「管理者入力」の印（input_source = 'ADMIN'）と、最後に入力した管理者・日時を持たせる。
-- F14.1 の代理入力（is_proxy_input / proxy_input_record_id）とは別の軸であり、流用しない。
-- 既存行はすべて本人入力（'SELF'）として扱う（DEFAULT で埋まる）。
-- admin_input_by は users.id を指すが、クロスドメイン FK は張らずインデックスのみとする（domain_db_design_principles）。
-- delete_reason（VARCHAR(20)・CHECK なし）には新しい値 'ADMIN_DELETED' が入るが、列定義の変更は要らない。
ALTER TABLE shift_requests
    ADD COLUMN input_source VARCHAR(20) NOT NULL DEFAULT 'SELF'
        COMMENT '入力者の区分（SELF=本人, ADMIN=シフト管理者）'
        AFTER proxy_input_record_id,
    ADD COLUMN admin_input_by BIGINT UNSIGNED NULL
        COMMENT '最後に管理者入力したシフト管理者の users.id（SELF のときは NULL）'
        AFTER input_source,
    ADD COLUMN admin_input_at DATETIME NULL
        COMMENT '最後に管理者入力した日時（SELF のときは NULL）'
        AFTER admin_input_by,
    ADD CONSTRAINT chk_shift_requests_input_source CHECK (input_source IN ('SELF', 'ADMIN')),
    ADD INDEX idx_shift_requests_admin_input_by (admin_input_by);
