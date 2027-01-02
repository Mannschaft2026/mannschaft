package com.mannschaft.app.chat.event;

/** 削除確定後にだけ既存本文イベントを配送するための内部イベント。 */
public record ChatMessageDeletedEvent(Long channelId, Long messageId, String deletedAt) {}
