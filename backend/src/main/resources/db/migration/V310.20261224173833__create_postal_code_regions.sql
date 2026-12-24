-- CMP-261216-1824: 日本郵便 KEN_ALL の「郵便番号→地方公共団体コード」マスタ。
--
-- 既存の postal_codes（V66.002、GeoNames）は地名と緯度経度だけで JIS コードを持たないため、
-- 利用者の郵便番号から都道府県コード（JIS X 0401・2桁）と市区町村コード（JIS X 0402・5桁）を
-- 割り出すための専用マスタを置く。users.prefecture_code / city_code（広告 REGION_PREFECTURE /
-- REGION_CITY の対象者検索に使う）の書き込み元になる。
--
-- 主キー方針: マスタ例外（CLAUDE.md 原則 6 のマスタ例外条項、postal_codes と同じ）。
--   * 全テナント共通の公開参照データ
--   * 1つの郵便番号が複数の市区町村にまたがる行が KEN_ALL に実在するため (postal_code, city_code) の複合自然キー
--
-- 運用: 取り込みサービスが KEN_ALL の CSV を upsert し、今回の CSV に無い行を削除する（月次）。

CREATE TABLE postal_code_regions (
    postal_code     CHAR(7) NOT NULL COMMENT 'ハイフンなし7桁',
    prefecture_code CHAR(2) NOT NULL COMMENT 'JIS X 0401',
    city_code       CHAR(5) NOT NULL COMMENT 'JIS X 0402（政令市は区のコード）',
    updated_at      DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (postal_code, city_code),
    INDEX idx_pcr_city (city_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
  COMMENT='日本郵便 KEN_ALL 郵便番号→地方公共団体コード（CMP-261216-1824）';
