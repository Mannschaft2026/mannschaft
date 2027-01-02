package com.mannschaft.app.chat.dto;

/** 共通未読集計の内部値。Repository型をサービスの返却・集計へ持ち出さない。 */
public record ChatUnreadCount(Long memberId, Long channelId, int unreadCount) {}
