package com.mannschaft.app.chat.repository;

import com.mannschaft.app.config.DataSourceContextHolder;
import com.mannschaft.app.config.DataSourceType;
import jakarta.persistence.EntityManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Collection;
import java.util.List;
import java.util.function.Supplier;

/** readOnlyな外側の接続を再利用せず、未読だけを確定済みprimaryから一括取得する。 */
public class ChatUnreadCountRepositoryImpl implements ChatUnreadCountRepository {
    private final EntityManager entityManager;
    private final TransactionTemplate primaryRead;

    public ChatUnreadCountRepositoryImpl(EntityManager entityManager, PlatformTransactionManager transactionManager) {
        this.entityManager = entityManager;
        primaryRead = new TransactionTemplate(transactionManager);
        primaryRead.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override
    public int sumUnreadCountByUserIdAndChannelIds(Long userId, List<Long> channelIds) {
        if (channelIds.isEmpty()) return 0;
        return onPrimary(() -> ((Number) entityManager.createNativeQuery(
                "SELECT COALESCE(SUM(counts.unreadCount), 0) FROM (" + ChatUnreadSql.SELECT
                        + " WHERE m.user_id = :userId AND m.channel_id IN (:channelIds)"
                        + ") counts")
                .setParameter("userId", userId).setParameter("channelIds", channelIds)
                .getSingleResult()).intValue());
    }

    @Override
    public List<ChatChannelMemberRepository.UnreadCount> findEffectiveUnreadCounts(Collection<Long> memberIds) {
        if (memberIds.isEmpty()) return List.of();
        return onPrimary(() -> {
            @SuppressWarnings("unchecked")
            List<Object[]> rows = entityManager.createNativeQuery(ChatUnreadSql.SELECT
                    + " WHERE m.id IN (:memberIds)")
                    .setParameter("memberIds", memberIds).getResultList();
            return rows.stream().map(row -> (ChatChannelMemberRepository.UnreadCount) new UnreadCountRow(
                    ((Number) row[0]).longValue(), ((Number) row[1]).longValue(),
                    Math.toIntExact(((Number) row[2]).longValue()))).toList();
        });
    }

    /** 書込み中は同じEntityManagerをflushして自TXを観測し、commit前に別接続へ渡さない。 */
    private <T> T onPrimary(Supplier<T> query) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            entityManager.flush();
            return query.get();
        }
        DataSourceType previous = DataSourceContextHolder.getDataSourceType();
        DataSourceContextHolder.setDataSourceType(DataSourceType.PRIMARY);
        try {
            return primaryRead.execute(status -> query.get());
        } finally {
            if (previous == null) DataSourceContextHolder.clear();
            else DataSourceContextHolder.setDataSourceType(previous);
        }
    }

    private record UnreadCountRow(Long memberId, Long channelId, int unreadCount)
            implements ChatChannelMemberRepository.UnreadCount {
        @Override public Long getMemberId() { return memberId; }
        @Override public Long getChannelId() { return channelId; }
        @Override public int getUnreadCount() { return unreadCount; }
    }
}
