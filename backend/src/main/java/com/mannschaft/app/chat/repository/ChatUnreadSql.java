package com.mannschaft.app.chat.repository;

/** 未読の新旧境界を全返却経路で共用する、実MySQL向け集計式。 */
final class ChatUnreadSql {
    private ChatUnreadSql() {}

    static final String SELECT = """
            SELECT m.id AS memberId, m.channel_id AS channelId,
              CASE WHEN cut.id IS NULL THEN m.unread_count ELSE
                (SELECT COUNT(*) FROM chat_messages msg
                  WHERE msg.channel_id = m.channel_id
                    AND msg.unread_sequence > COALESCE(m.last_read_sequence, 0)
                    AND msg.deleted_at IS NULL AND (msg.sender_id IS NULL OR msg.sender_id <> m.user_id)
                    AND msg.message_type = 'TEXT' AND msg.is_system = false AND msg.forwarded_from_id IS NULL)
                + CASE WHEN m.last_read_sequence IS NULL AND m.unread_count > 0 THEN
                    LEAST(m.unread_count,
                      (SELECT COUNT(*) FROM chat_messages legacy
                        WHERE legacy.channel_id = m.channel_id AND legacy.unread_sequence IS NULL
                          AND legacy.id <= cut.legacy_message_id_limit AND legacy.deleted_at IS NULL
                          AND (legacy.sender_id IS NULL OR legacy.sender_id <> m.user_id)
                          AND legacy.message_type = 'TEXT' AND legacy.is_system = false
                          AND legacy.forwarded_from_id IS NULL AND legacy.created_at > m.joined_at
                          AND (m.last_read_at IS NULL OR legacy.created_at > m.last_read_at)))
                  ELSE 0 END
              END AS unreadCount
            FROM chat_channel_members m
            LEFT JOIN chat_unread_cutover cut ON cut.id = 1
            """;
}
