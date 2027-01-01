-- CMP-261113-0111: 未読の順序と旧データ境界を追加する。スキーマ追加だけでは切替を実行しない。
-- 実切替は別途承認された環境で全チャットwriterを停止・排出した後に行う。
ALTER TABLE chat_channels
    ADD COLUMN unread_sequence BIGINT NOT NULL DEFAULT 0;

ALTER TABLE chat_messages
    ADD COLUMN unread_sequence BIGINT NULL,
    ADD CONSTRAINT uq_chat_messages_channel_unread_sequence UNIQUE (channel_id, unread_sequence);

ALTER TABLE chat_channel_members
    ADD COLUMN last_read_sequence BIGINT NULL;

-- 初期は空。既存カウンターを凍結する切替行は自動投入しない。
CREATE TABLE chat_unread_cutover (
    id TINYINT NOT NULL,
    legacy_message_id_limit BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT chk_chat_unread_cutover_singleton CHECK (id = 1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='チャット未読切替の固定境界';

-- 同じ上限の再実行は許可する。上限の再計算・変更と行削除による切替解除は拒否する。
CREATE TRIGGER trg_chat_unread_cutover_immutable_update
BEFORE UPDATE ON chat_unread_cutover
FOR EACH ROW
BEGIN
    IF NOT (NEW.id <=> OLD.id) OR NOT (NEW.legacy_message_id_limit <=> OLD.legacy_message_id_limit) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Chat unread cutover boundary is immutable.';
    END IF;
END;

CREATE TRIGGER trg_chat_unread_cutover_immutable_delete
BEFORE DELETE ON chat_unread_cutover
FOR EACH ROW
BEGIN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Chat unread cutover cannot be disabled by deleting its boundary.';
END;

-- 切替後の旧参加writerは新規境界を持たないので拒否する。境界0は有効な新版参加。
-- FOR SHAREはRRの古いsnapshotではなく確定済み切替行を読む。行なし時のgap lockは切替INSERTと競合し得る。
CREATE TRIGGER trg_chat_members_unread_insert_fence
BEFORE INSERT ON chat_channel_members
FOR EACH ROW
BEGIN
    DECLARE cutover_limit BIGINT UNSIGNED DEFAULT NULL;
    DECLARE CONTINUE HANDLER FOR NOT FOUND SET cutover_limit = NULL;
    SELECT legacy_message_id_limit INTO cutover_limit FROM chat_unread_cutover WHERE id = 1 FOR SHARE;
    IF cutover_limit IS NOT NULL AND NEW.last_read_sequence IS NULL THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Chat unread cutover requires a sequence boundary for new members.';
    END IF;
END;

-- 旧上限は新版の最初の既読後も保存する。同じsequenceの既読時刻更新は現行の意味を維持して許可する。
-- この防壁だけでは旧送信・削除writerの全存在を検出できないため、切替前のwriter排出は独立した必須条件。
CREATE TRIGGER trg_chat_members_unread_update_fence
BEFORE UPDATE ON chat_channel_members
FOR EACH ROW
BEGIN
    DECLARE cutover_limit BIGINT UNSIGNED DEFAULT NULL;
    DECLARE CONTINUE HANDLER FOR NOT FOUND SET cutover_limit = NULL;
    SELECT legacy_message_id_limit INTO cutover_limit FROM chat_unread_cutover WHERE id = 1 FOR SHARE;
    IF cutover_limit IS NOT NULL THEN
        IF NOT (NEW.unread_count <=> OLD.unread_count) THEN
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Chat unread legacy counter is frozen after cutover.';
        END IF;
    END IF;
END;
