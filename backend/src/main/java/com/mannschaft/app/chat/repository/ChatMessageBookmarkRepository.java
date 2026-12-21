package com.mannschaft.app.chat.repository;

import com.mannschaft.app.chat.entity.ChatMessageBookmarkEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * メッセージブックマークリポジトリ。
 */
public interface ChatMessageBookmarkRepository extends JpaRepository<ChatMessageBookmarkEntity, Long> {

    /**
     * ユーザーのブックマーク一覧を取得する。
     */
    List<ChatMessageBookmarkEntity> findByUserIdOrderByCreatedAtDesc(Long userId);

    /**
     * ユーザーのブックマーク一覧から、指定したチャンネル種別のメッセージへのブックマークを除いて取得する
     * （閉鎖中に範囲外のチャンネル種別を集約から外す。陣 A3-5）。
     */
    @Query("SELECT b FROM ChatMessageBookmarkEntity b WHERE b.userId = :userId AND NOT EXISTS ("
            + "SELECT 1 FROM ChatMessageEntity m, ChatChannelEntity c WHERE m.id = b.messageId "
            + "AND c.id = m.channelId AND c.channelType IN :excludedTypes) ORDER BY b.createdAt DESC")
    List<ChatMessageBookmarkEntity> findByUserIdExcludingChannelTypes(
            @Param("userId") Long userId,
            @Param("excludedTypes") java.util.Collection<com.mannschaft.app.chat.ChannelType> excludedTypes);

    /**
     * ユーザーとメッセージでブックマークを取得する。
     */
    Optional<ChatMessageBookmarkEntity> findByUserIdAndMessageId(Long userId, Long messageId);

    /**
     * ブックマークが存在するか確認する。
     */
    boolean existsByUserIdAndMessageId(Long userId, Long messageId);

    /**
     * ユーザーとメッセージでブックマークを削除する。
     */
    void deleteByUserIdAndMessageId(Long userId, Long messageId);

    /** 強匿名化専用。対象利用者の行を論理削除済みも含めて物理削除する。 */
    @Modifying
    @Query(value = "DELETE FROM chat_message_bookmarks WHERE user_id = :userId", nativeQuery = true)
    int deleteByUserId(@Param("userId") Long userId);
}
