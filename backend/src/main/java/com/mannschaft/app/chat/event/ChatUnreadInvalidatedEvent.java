package com.mannschaft.app.chat.event;

/** commit後に未読表示の認可済み再取得を促す。利用者へはチャンネルIDを送らない。 */
public record ChatUnreadInvalidatedEvent(Long channelId, Long userId) {
    public ChatUnreadInvalidatedEvent(Long channelId) {
        this(channelId, null);
    }
}
