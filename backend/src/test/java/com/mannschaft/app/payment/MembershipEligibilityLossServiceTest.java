package com.mannschaft.app.payment;

import com.mannschaft.app.auth.service.WithdrawalStateQueryService;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.repository.MembershipSubscriptionRepository;
import com.mannschaft.app.payment.service.MembershipEligibilityLossRunner;
import com.mannschaft.app.payment.service.MembershipEligibilityLossRunner.Outcome;
import com.mannschaft.app.payment.service.MembershipEligibilityLossService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * CMP-261203-1520 検分指摘 S4・S5: 大きなスコープをリスナー（event-pool）で処理せず日次バッチへ委ねること、
 * 日次バッチの 1 回あたりの件数に上限があることの単体テスト。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("MembershipEligibilityLossService 単体テスト（CMP-261203-1520・S4/S5）")
class MembershipEligibilityLossServiceTest {

    @Mock private MembershipSubscriptionRepository membershipSubscriptionRepository;
    @Mock private MembershipEligibilityLossRunner runner;
    @Mock private WithdrawalStateQueryService withdrawalStateQueryService;

    @InjectMocks
    private MembershipEligibilityLossService service;

    private static List<UUID> ids(int count) {
        return IntStream.range(0, count).mapToObj(i -> UUID.randomUUID()).toList();
    }

    @Test
    @DisplayName("S5: 件数が閾値を超えるスコープの再判定はリスナー側で処理せず（空を返し）、日次バッチへ委ねる")
    void 大きなスコープはバッチへ委ねる() {
        ReflectionTestUtils.setField(service, "scopeInlineLimit", 3);
        when(membershipSubscriptionRepository.findEligibilityCandidateIdsByScope(
                any(ScopeKind.class), anyLong(), anyCollection())).thenReturn(ids(4));

        assertThat(service.reevaluateScope(ScopeKind.TEAM, 50L)).isEmpty();

        verifyNoInteractions(runner);
    }

    @Test
    @DisplayName("S5: 閾値以下のスコープは従来どおりその場で再判定する")
    void 小さなスコープはその場で再判定する() {
        ReflectionTestUtils.setField(service, "scopeInlineLimit", 3);
        List<UUID> candidates = ids(3);
        when(membershipSubscriptionRepository.findEligibilityCandidateIdsByScope(
                any(ScopeKind.class), anyLong(), anyCollection())).thenReturn(candidates);
        when(runner.process(any(UUID.class), any())).thenReturn(Outcome.SCHEDULED);

        assertThat(service.reevaluateScope(ScopeKind.TEAM, 50L)).containsExactlyElementsOf(candidates);

        verify(runner, times(3)).process(any(UUID.class), any());
    }

    @Test
    @DisplayName("S4: 日次バッチは 1 回に評価する件数に上限を持ち、超えた分は翌回へ回す")
    void 日次バッチは上限件数で止まる() {
        ReflectionTestUtils.setField(service, "reconcileMaxPerRun", 3);
        when(withdrawalStateQueryService.findUserIdsWithPendingWithdrawal()).thenReturn(List.of());
        when(membershipSubscriptionRepository.findReconcileCandidateIdsAfter(
                any(UUID.class), anyCollection(), any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(ids(5));
        when(runner.process(any(UUID.class), any())).thenReturn(Outcome.ELIGIBLE);

        service.reconcileAll();

        verify(runner, times(3)).process(any(UUID.class), any());
        verify(runner, never()).process(any(UUID.class), org.mockito.ArgumentMatchers.isNull());
    }
}
