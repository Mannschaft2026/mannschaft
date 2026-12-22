-- 基本機能の先行リリース（戦役 CMP-261201-2347・陣 A1）: 範囲外 API の閉鎖キー。
-- 範囲外（docs/features/early_release/scope-in.txt に載らないパッケージ）の全 @RestController が
-- クラス単位の @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED") で閉じる。
-- マスター裁可（2026-12-04）により本番・開発 DB とも既定は閉鎖（is_enabled = FALSE）。
-- 開けるときは管理 API PUT /api/v1/system-admin/feature-flags/FEATURE_EXTENDED_SCOPE_ENABLED（キャッシュ evict）。
-- 既に行がある環境では有効・無効を上書きしない（説明だけ揃える）。
INSERT INTO feature_flags (flag_key, is_enabled, description)
VALUES ('FEATURE_EXTENDED_SCOPE_ENABLED', FALSE, '先行リリースの範囲外 API 全体の閉鎖キー（既定 OFF＝閉鎖。戦役 CMP-261201-2347 陣A1）')
ON DUPLICATE KEY UPDATE description = VALUES(description);
