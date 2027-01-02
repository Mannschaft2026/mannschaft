package com.mannschaft.app.mention.repository;

import com.mannschaft.app.mention.entity.MentionEntity;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

/**
 * メンションリポジトリ。
 */
public interface MentionRepository extends JpaRepository<MentionEntity, Long> {

    /**
     * 指定ユーザー宛のメンションを作成日時降順で取得する。
     *
     * @param mentionedUserId メンションされたユーザーの ID
     * @return メンション一覧（新しい順）
     */
    List<MentionEntity> findByMentionedUserIdOrderByCreatedAtDesc(Long mentionedUserId);

    /** 受信箱の判定用の行（本文は読まない）。 */
    interface InboxRow {
        Long getId();

        String getTargetType();

        Long getTargetId();

        Boolean getRead();

        LocalDateTime getCreatedAt();
    }

    /**
     * 受信箱の 1 段目: 指定ユーザー宛のメンションすべての判定用の行を、新しい順に最大 {@code limit} 件返す（CMP-270101-0901）。
     */
    @Query("SELECT m.id AS id, m.targetType AS targetType, m.targetId AS targetId, m.isRead AS read,"
            + " m.createdAt AS createdAt FROM MentionEntity m WHERE m.mentionedUserId = :userId"
            + " ORDER BY m.createdAt DESC, m.id DESC")
    List<InboxRow> findInboxRows(@Param("userId") Long userId, Limit limit);

    /** 受信箱の 2 段目: 指定したメンションのうち、指定ユーザー宛のもの（CMP-270101-0901）。 */
    List<MentionEntity> findByMentionedUserIdAndIdIn(Long mentionedUserId, Collection<Long> ids);
}
