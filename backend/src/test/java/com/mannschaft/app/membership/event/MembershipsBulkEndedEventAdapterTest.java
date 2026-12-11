package com.mannschaft.app.membership.event;

import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.repository.MembershipRepository;
import com.mannschaft.app.role.event.MembershipChangedEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CMP-261124-0159 PR-T: 一括退出のアダプタが 1,000 人単位のトランザクションで、1 件ずつの退出と同じイベントを既存リスナーへ渡すこと。
 */
@DisplayName("CMP-261124-0159 MembershipsBulkEndedEventAdapter 単体テスト")
class MembershipsBulkEndedEventAdapterTest {

    @Test
    @DisplayName("2,500 人は 3 トランザクション（1,000 人単位）に分け、各人に REMOVED・在籍終了・加入期間の失効のイベントを 1 件ずつ渡す")
    void 千人単位で既存の後始末イベントを渡す() {
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
        MembershipRepository repository = mock(MembershipRepository.class);
        when(tm.getTransaction(any(TransactionDefinition.class))).thenReturn(new SimpleTransactionStatus());
        MembershipsBulkEndedEventAdapter adapter = new MembershipsBulkEndedEventAdapter(publisher, tm, repository);
        List<MembershipsBulkEndedEvent.EndedMembership> ended = LongStream.rangeClosed(1, 2500)
                .mapToObj(i -> new MembershipsBulkEndedEvent.EndedMembership(1000 + i, 5000 + i)).toList();

        adapter.onMembershipsBulkEnded(new MembershipsBulkEndedEvent("TEAM", 10L, ended,
                MembershipsBulkEndedEvent.Reason.MEMBERS_ONLY_TRANSITION));

        verify(tm, times(3)).getTransaction(any(TransactionDefinition.class));
        verify(tm, times(3)).commit(any());
        ArgumentCaptor<Object> events = ArgumentCaptor.forClass(Object.class);
        verify(publisher, times(2500 * 3)).publishEvent(events.capture());
        List<Object> first = new ArrayList<>(events.getAllValues().subList(0, 3));
        assertThat(first.get(0)).isEqualTo(new MembershipChangedEvent(1001L, "TEAM", 10L,
                MembershipChangedEvent.ChangeType.REMOVED, true));
        assertThat(first.get(1)).isEqualTo(new MembershipEndedEvent(1001L, ScopeType.TEAM, 10L));
        assertThat(first.get(2)).isEqualTo(new TeamEffortMembershipRevokedEvent(10L, 1001L, 5001L));
    }

    @Test
    @DisplayName("1 区切りが失敗しても他の区切りは続ける（失敗は ERROR ログに残す）")
    void 区切りの失敗は他の区切りを止めない() {
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
        MembershipRepository repository = mock(MembershipRepository.class);
        when(tm.getTransaction(any(TransactionDefinition.class))).thenReturn(new SimpleTransactionStatus());
        org.mockito.Mockito.doThrow(new IllegalStateException("試練")).doNothing().when(tm).commit(any());
        MembershipsBulkEndedEventAdapter adapter = new MembershipsBulkEndedEventAdapter(publisher, tm, repository);
        List<MembershipsBulkEndedEvent.EndedMembership> ended = LongStream.rangeClosed(1, 1500)
                .mapToObj(i -> new MembershipsBulkEndedEvent.EndedMembership(1000 + i, 5000 + i)).toList();

        adapter.onMembershipsBulkEnded(new MembershipsBulkEndedEvent("TEAM", 10L, ended,
                MembershipsBulkEndedEvent.Reason.MEMBERS_ONLY_TRANSITION));

        verify(tm, times(2)).getTransaction(any(TransactionDefinition.class));
    }

    @Test
    @DisplayName("退出から後始末までに同じスコープへ再加入した利用者には REMOVED を渡さず、終了時刻つきの在籍終了と終えた加入期間の失効は渡す")
    void 再加入した利用者の後始末は渡さない() {
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
        MembershipRepository repository = mock(MembershipRepository.class);
        when(tm.getTransaction(any(TransactionDefinition.class))).thenReturn(new SimpleTransactionStatus());
        when(repository.lockActiveUserIdsInScope(org.mockito.ArgumentMatchers.eq("TEAM"),
                org.mockito.ArgumentMatchers.eq(10L), any())).thenReturn(List.of(1001L));
        MembershipsBulkEndedEventAdapter adapter = new MembershipsBulkEndedEventAdapter(publisher, tm, repository);

        java.time.Instant endedAt = java.time.Instant.parse("2026-12-10T03:00:00Z");
        adapter.onMembershipsBulkEnded(new MembershipsBulkEndedEvent("TEAM", 10L, List.of(
                new MembershipsBulkEndedEvent.EndedMembership(1001L, 5001L),
                new MembershipsBulkEndedEvent.EndedMembership(1002L, 5002L)),
                MembershipsBulkEndedEvent.Reason.MEMBERS_ONLY_TRANSITION, endedAt));

        ArgumentCaptor<Object> events = ArgumentCaptor.forClass(Object.class);
        verify(publisher, times(5)).publishEvent(events.capture());
        assertThat(events.getAllValues()).containsExactly(
                new MembershipEndedEvent(1001L, ScopeType.TEAM, 10L, endedAt),
                new TeamEffortMembershipRevokedEvent(10L, 1001L, 5001L),
                new MembershipChangedEvent(1002L, "TEAM", 10L, MembershipChangedEvent.ChangeType.REMOVED, true),
                new MembershipEndedEvent(1002L, ScopeType.TEAM, 10L, endedAt),
                new TeamEffortMembershipRevokedEvent(10L, 1002L, 5002L));
        assertThat(events.getAllValues()).as("再加入者（1001）には REMOVED を渡さない")
                .noneMatch(e -> e instanceof MembershipChangedEvent c && c.userId().equals(1001L));
    }
}
