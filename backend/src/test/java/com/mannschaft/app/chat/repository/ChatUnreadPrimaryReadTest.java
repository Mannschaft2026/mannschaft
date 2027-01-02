package com.mannschaft.app.chat.repository;

import com.mannschaft.app.config.DataSourceContextHolder;
import com.mannschaft.app.config.DataSourceType;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 未読照会の接続選択を、外側replicaと書込みTXの両方から検証する。 */
class ChatUnreadPrimaryReadTest {
    @AfterEach
    void 接続と取引のテスト状態を戻す() {
        DataSourceContextHolder.clear();
        TransactionSynchronizationManager.setActualTransactionActive(false);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
    }

    @Test
    @DisplayName("primaryのreadOnly TXは既存接続を再利用し二本目を取得しない")
    void 既存のprimary読取接続を再利用する() {
        EntityManager em = queryManager();
        PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
        DataSourceContextHolder.setDataSourceType(DataSourceType.PRIMARY);
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);

        assertThat(new ChatUnreadCountRepositoryImpl(em, manager)
                .sumUnreadCountByUserIdAndChannelIds(1L, List.of(2L))).isZero();

        verify(manager, never()).getTransaction(any());
        verify(em, never()).flush();
    }

    @Test
    @DisplayName("TXなしの照会はprimaryのreadOnly TXを一つだけ開始し元のroutingを復元する")
    void 取引がない場合だけprimary読取を開始する() {
        EntityManager em = queryManager();
        PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenAnswer(invocation -> {
            assertThat(DataSourceContextHolder.getDataSourceType()).isEqualTo(DataSourceType.PRIMARY);
            TransactionDefinition definition = invocation.getArgument(0);
            assertThat(definition.getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRED);
            assertThat(definition.isReadOnly()).isTrue();
            return new SimpleTransactionStatus();
        });
        DataSourceContextHolder.setDataSourceType(DataSourceType.REPLICA);

        assertThat(new ChatUnreadCountRepositoryImpl(em, manager)
                .sumUnreadCountByUserIdAndChannelIds(1L, List.of(2L))).isZero();

        assertThat(DataSourceContextHolder.getDataSourceType()).isEqualTo(DataSourceType.REPLICA);
        verify(em, never()).flush();
    }

    @Test
    @DisplayName("書込み応答は自TXをflushして読み、未commit変更を別TXへ渡さない")
    void 書込み取引の未確定値を同じ接続で読む() {
        EntityManager em = queryManager();
        PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);

        assertThat(new ChatUnreadCountRepositoryImpl(em, manager)
                .sumUnreadCountByUserIdAndChannelIds(1L, List.of(2L))).isZero();

        verify(em).flush();
        verify(manager, never()).getTransaction(any());
    }

    private EntityManager queryManager() {
        EntityManager em = mock(EntityManager.class);
        Query query = mock(Query.class);
        when(em.createNativeQuery(anyString())).thenReturn(query);
        when(query.setParameter(anyString(), any())).thenReturn(query);
        when(query.getSingleResult()).thenReturn(0L);
        return em;
    }
}
