package com.mannschaft.app.chat.repository;

import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * チャンネルメンバーリポジトリ。
 */
public interface ChatChannelMemberRepository extends JpaRepository<ChatChannelMemberEntity, Long>, ChatUnreadCountRepository {

    /**
     * チャンネルのメンバー一覧を取得する。
     */
    List<ChatChannelMemberEntity> findByChannelIdOrderByJoinedAtAsc(Long channelId);

    /**
     * チャンネルとユーザーでメンバーを取得する。
     */
    Optional<ChatChannelMemberEntity> findByChannelIdAndUserId(Long channelId, Long userId);

    /**
     * チャンネル内の「指定ユーザー以外」のメンバー行を取得する。
     * DM の相手（呼出ユーザー以外）解決に用いる。DM は 2 名構成のため通常 1 件返る。
     */
    List<ChatChannelMemberEntity> findByChannelIdAndUserIdNot(Long channelId, Long userId);

    /**
     * 複数チャンネルの「指定ユーザー以外」のメンバー行を一括取得する。
     * チャンネル一覧の DM 相手解決を N+1 なしで行うために用いる。
     */
    List<ChatChannelMemberEntity> findByChannelIdInAndUserIdNot(List<Long> channelIds, Long userId);

    /**
     * 複数チャンネルの「指定ユーザー以外」のメンバー行を、参加日時の古い順に一括取得する。
     *
     * <p>チャットハブの DM 相手解決（チャンネルごとに参加日時が最も古い他者を相手とする）を
     * N+1 なしで行うために用いる。同時刻参加の並びが決定的になるよう ID 昇順を併用する。</p>
     */
    List<ChatChannelMemberEntity> findByChannelIdInAndUserIdNotOrderByJoinedAtAscIdAsc(
            Collection<Long> channelIds, Long userId);

    /**
     * 指定ユーザーの、指定チャンネル群におけるメンバー行を一括取得する。
     *
     * <p>スコープのチャンネル一覧について「自分が参加しているか・未読数」をチャンネルごとの
     * {@link #findByChannelIdAndUserId} で引く N+1 を避けるために用いる。参加していないチャンネルの行は返らない。</p>
     */
    List<ChatChannelMemberEntity> findByUserIdAndChannelIdIn(Long userId, Collection<Long> channelIds);

    /**
     * 複数チャンネルのメンバー数をまとめて集計する（チャンネル数に依存しない 1 クエリ）。
     */
    @Query("SELECT m.channelId AS channelId, COUNT(m) AS memberCount FROM ChatChannelMemberEntity m " +
           "WHERE m.channelId IN :channelIds GROUP BY m.channelId")
    List<ChannelMemberCount> countGroupedByChannelIds(@Param("channelIds") List<Long> channelIds);

    /**
     * {@link #countGroupedByChannelIds(List)} 用のインターフェース・プロジェクション。
     */
    interface ChannelMemberCount {
        Long getChannelId();

        long getMemberCount();
    }

    /**
     * チャンネルにユーザーが参加しているか確認する。
     */
    boolean existsByChannelIdAndUserId(Long channelId, Long userId);

    /**
     * チャンネルのメンバー行のうち、指定した利用者のもの（STOMP の既存購読の再認可の一括判定用。CMP-261124-0159 PR-WS）。
     */
    List<ChatChannelMemberEntity> findByChannelIdAndUserIdIn(Long channelId, Collection<Long> userIds);

    /**
     * チャンネルのメンバー数を取得する。
     */
    long countByChannelId(Long channelId);

    /**
     * ユーザーが参加しているチャンネルIDリストを取得する。
     */
    List<ChatChannelMemberEntity> findByUserId(Long userId);

    /**
     * チャンネルのメンバーを全件削除する。
     */
    void deleteByChannelId(Long channelId);

    /**
     * チャンネルとユーザーでメンバーを削除する。
     */
    void deleteByChannelIdAndUserId(Long channelId, Long userId);

    /**
     * チーム離脱者を同チームのメンバーシップ連動チャネルからのみ除外する。
     * DM・GROUP_DM・イベント等の行は対象にしない。
     *
     * @param userId 対象ユーザー ID
     * @param teamId チーム ID
     * @return 削除件数
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "DELETE m FROM chat_channel_members m "
            + "INNER JOIN chat_channels c ON c.id = m.channel_id "
            + "WHERE m.user_id = :userId AND c.team_id = :teamId "
            + "AND c.channel_type IN ('TEAM_PUBLIC', 'TEAM_PRIVATE')", nativeQuery = true)
    int deleteByUserIdAndTeamScopeChannels(@Param("userId") Long userId,
                                           @Param("teamId") Long teamId);

    /**
     * 組織離脱者を同組織のメンバーシップ連動チャネルからのみ除外する。
     * DM・GROUP_DM・イベント等の行は対象にしない。
     *
     * @param userId 対象ユーザー ID
     * @param organizationId 組織 ID
     * @return 削除件数
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "DELETE m FROM chat_channel_members m "
            + "INNER JOIN chat_channels c ON c.id = m.channel_id "
            + "WHERE m.user_id = :userId AND c.organization_id = :organizationId "
            + "AND c.channel_type IN ('ORG_PUBLIC', 'ORG_PRIVATE')", nativeQuery = true)
    int deleteByUserIdAndOrganizationScopeChannels(@Param("userId") Long userId,
                                                   @Param("organizationId") Long organizationId);

    interface UnreadCount {
        Long getMemberId();
        Long getChannelId();
        int getUnreadCount();
    }

    /** 認可済み参加行から、応答作成に使う未読数を一括取得する。 */
    default java.util.Map<Long, Integer> effectiveUnreadCounts(List<ChatChannelMemberEntity> members) {
        if (members.isEmpty()) return java.util.Map.of();
        java.util.Map<Long, Integer> result = new java.util.HashMap<>();
        for (UnreadCount count : findEffectiveUnreadCounts(members.stream()
                .map(ChatChannelMemberEntity::getId).toList())) {
            result.put(count.getMemberId(), count.getUnreadCount());
        }
        return result;
    }

    /** commit後通知の候補IDだけを取り、全参加者エンティティのロードを避ける。 */
    @Query("SELECT m.userId FROM ChatChannelMemberEntity m WHERE m.channelId = :channelId")
    List<Long> findUserIdsByChannelId(@Param("channelId") Long channelId);

    /** マーカー行は明示切替の運用でのみ作る。無い間は旧writerとの互換を保つ。 */
    @Query(value = "SELECT id FROM chat_unread_cutover WHERE id = 1 FOR SHARE", nativeQuery = true)
    Optional<Long> findUnreadCutoverIdForShare();

    default boolean isUnreadCutoverActive() {
        return findUnreadCutoverIdForShare().isPresent();
    }

    /** 旧動作でも限定UPDATEにし、bulk送信後に古いmanaged状態から0更新が省かれないようにする。 */
    @Modifying(flushAutomatically = true)
    @Query(value = "UPDATE chat_channel_members SET unread_count = 0, last_read_at = :readAt "
            + "WHERE channel_id = :channelId AND user_id = :userId "
            + "AND NOT EXISTS (SELECT 1 FROM chat_unread_cutover WHERE id = 1)", nativeQuery = true)
    int markLegacyRead(@Param("channelId") Long channelId, @Param("userId") Long userId,
                       @Param("readAt") java.time.LocalDateTime readAt);

    /** チャンネル行のロック下で既読境界を前進させ、旧分は終了する。旧上限値は変更しない。 */
    @Modifying(flushAutomatically = true)
    @Query(value = "UPDATE chat_channel_members SET last_read_sequence = "
            + "GREATEST(COALESCE(last_read_sequence, 0), :sequence), last_read_at = :readAt "
            + "WHERE channel_id = :channelId AND user_id = :userId", nativeQuery = true)
    int markSequenceRead(@Param("channelId") Long channelId, @Param("userId") Long userId,
                         @Param("sequence") long sequence, @Param("readAt") java.time.LocalDateTime readAt);

    /**
     * チャンネル内の「送信者以外」全メンバーの {@code unread_count} を一括インクリメントする
     * （未読カウント根治）。
     *
     * <p>{@code ChatChannelMemberEntity.incrementUnreadCount()} がプロダクションコード全域で
     * 呼び出し元ゼロの dead code だったため、メッセージ送信で受信者の未読カウントが一切増えず
     * {@link #sumUnreadCountByUserIdAndChannelIds} が常に 0 を返す構造的バグの根治対応。
     * メンバー数分の SELECT + entity 更新（N+1）を避けるため、1 回の一括 UPDATE 文で実装する。
     * {@link ChatChannelMemberEntity} 側の entity メソッドは使わない（1 件ずつの save が
     * 前提の設計であり、一括更新には向かないため）。</p>
     *
     * @param channelId チャンネルID
     * @param senderId  送信者ユーザーID（このユーザーの unread_count は増やさない）
     * @return 更新された行数
     */
    @Modifying(flushAutomatically = true)
    @Query(value = "UPDATE chat_channel_members SET unread_count = unread_count + 1 "
            + "WHERE channel_id = :channelId AND user_id <> :senderId "
            + "AND NOT EXISTS (SELECT 1 FROM chat_unread_cutover WHERE id = 1)", nativeQuery = true)
    int incrementUnreadCountForOthers(@Param("channelId") Long channelId, @Param("senderId") Long senderId);

    /**
     * 非公開化フロー（CMP-261124-0159）: 複数の離脱者を同チームのメンバーシップ連動チャネルから一括で除外する
     * （{@link #deleteByUserIdAndTeamScopeChannels} の一括版。DELETE 1 本）。
     *
     * @return 削除件数
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "DELETE m FROM chat_channel_members m "
            + "INNER JOIN chat_channels c ON c.id = m.channel_id "
            + "WHERE m.user_id IN (:userIds) AND c.team_id = :teamId "
            + "AND c.channel_type IN ('TEAM_PUBLIC', 'TEAM_PRIVATE')", nativeQuery = true)
    int deleteByUserIdInAndTeamScopeChannels(@Param("userIds") java.util.Collection<Long> userIds,
                                             @Param("teamId") Long teamId);
}
