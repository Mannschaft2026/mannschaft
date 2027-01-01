package com.mannschaft.app.bulletin.event;

import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.common.event.DomainEvent;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/** 管理権限を使った返信削除のコミット後に、操作と対象を中央監査へ渡す。 */
public record BulletinReplyRemovedByModeratorEvent(
        ScopeType scopeType, Long scopeId, Long replyId, Long actorUserId, Long ownerUserId,
        Instant occurredInstant) implements DomainEvent {

    public BulletinReplyRemovedByModeratorEvent(ScopeType scopeType, Long scopeId, Long replyId,
            Long actorUserId, Long ownerUserId) {
        this(scopeType, scopeId, replyId, actorUserId, ownerUserId, Instant.now());
    }

    @Override
    public LocalDateTime occurredAt() {
        return LocalDateTime.ofInstant(occurredInstant, ZoneOffset.UTC);
    }

    public static String auditMetadata(ScopeType scopeType, Long scopeId, Long replyId, Long ownerUserId) {
        return String.format(
                "{\"source\":\"BULLETIN\",\"resource_id\":%d,\"owner_user_id\":%s,\"scope_type\":\"%s\",\"scope_id\":%d}",
                replyId, ownerUserId, scopeType.name(), scopeId);
    }
}
