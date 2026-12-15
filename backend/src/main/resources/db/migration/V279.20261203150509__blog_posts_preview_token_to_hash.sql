-- CMP-261202-1736: ブログ記事のプレビュートークンを平文保存からハッシュ保存へ移す（V271 shared_file_links と同じ型）。
-- 平文は保存せず SHA-256 の hex(64字)だけを preview_token_hash に持つ。照合は一意索引の等値検索 1 本で行う。
-- 既存の平文トークンは捨てる（御裁可: 既存リンクはすべて失効。旧値の互換照合は作らない）。
-- 発行応答に平文が返っていなかったため、失効させて困る利用者はいない。
-- 期限も一緒に消し、「ハッシュ無しで期限だけ残る」中途半端な行を作らない。

ALTER TABLE blog_posts ADD COLUMN preview_token_hash VARCHAR(64) NULL COMMENT 'プレビュートークンのSHA-256ハッシュ(hex)。平文は保存しない' AFTER preview_token;

UPDATE blog_posts SET preview_token_expires_at = NULL WHERE preview_token_expires_at IS NOT NULL;

ALTER TABLE blog_posts DROP COLUMN preview_token;
ALTER TABLE blog_posts ADD CONSTRAINT uk_blog_posts_preview_token_hash UNIQUE (preview_token_hash);
