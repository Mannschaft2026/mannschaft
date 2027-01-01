-- Entityを持たない本番運用表をddl-autoの専用MySQLへ補う。marker行自体は作らない。
-- 1行1文。共有コンテナでcontextを再作成しても既存の運用表を破壊しない。
-- 明示切替の固定行は各試験の所有fixtureだけが作成・後始末する。
CREATE TABLE IF NOT EXISTS chat_unread_cutover (id TINYINT NOT NULL PRIMARY KEY, legacy_message_id_limit BIGINT UNSIGNED NOT NULL, CONSTRAINT chk_chat_unread_cutover_singleton CHECK (id = 1));
