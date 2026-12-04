-- CMP-261126-1101: 委員会ごとに「非委員の組織メンバーへ見せる項目」を選べるようにする。
-- 名前以外の4項目（状態・活動期間・目的タグ・説明文）を、既定ではすべて見せない（名前だけ）。
-- 既存の委員会も NOT NULL DEFAULT FALSE で埋まり、移行直後は名前だけの表示になる。
-- NAME_AND_PURPOSE の委員会は目的タグと説明文を、これらの値に関係なく常に見せる（アプリ側で判定）。
-- MySQL は隣接文字列リテラルを連結しないため COMMENT は1リテラルで書く。

ALTER TABLE committees
    ADD COLUMN disclose_status BOOLEAN NOT NULL DEFAULT FALSE COMMENT '非委員の組織メンバーに状態を見せるか' AFTER default_distribution_scope,
    ADD COLUMN disclose_period BOOLEAN NOT NULL DEFAULT FALSE COMMENT '非委員の組織メンバーに活動期間(開始日・終了日)を見せるか' AFTER disclose_status,
    ADD COLUMN disclose_purpose_tag BOOLEAN NOT NULL DEFAULT FALSE COMMENT '非委員の組織メンバーに目的タグを見せるか(NAME_AND_PURPOSEは常に見せる)' AFTER disclose_period,
    ADD COLUMN disclose_description BOOLEAN NOT NULL DEFAULT FALSE COMMENT '非委員の組織メンバーに説明文を見せるか(NAME_AND_PURPOSEは常に見せる)' AFTER disclose_purpose_tag;
