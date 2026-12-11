package com.mannschaft.app.payment;

import com.mannschaft.app.auth.service.WithdrawalStateQueryService;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.repository.MembershipSubscriptionRepository;
import com.mannschaft.app.payment.service.MembershipEligibilityLossRunner;
import com.mannschaft.app.payment.service.MembershipEligibilityLossRunner.Outcome;
import com.mannschaft.app.payment.service.MembershipEligibilityLossService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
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
@org.mockito.junit.jupiter.MockitoSettings(strictness = org.mockito.quality.Strictness.LENIENT)
@DisplayName("MembershipEligibilityLossService 単体テスト（CMP-261203-1520・S4/S5）")
class MembershipEligibilityLossServiceTest {

    @Mock private MembershipSubscriptionRepository membershipSubscriptionRepository;
    @Mock private MembershipEligibilityLossRunner runner;
    /** CMP-261203-2043: 利用者解約の意図の日次整合（既定のモックは何もしない＝意図なし）。 */
    @Mock private com.mannschaft.app.payment.service.MembershipUserCancelRunner userCancelRunner;
    @Mock private WithdrawalStateQueryService withdrawalStateQueryService;
    @Mock private com.mannschaft.app.payment.repository.MembershipEligibilityReconcileCursorRepository cursorRepository;

    private MembershipEligibilityLossService service;

    /** 時刻を手で進められる Clock（期限の打ち切りの検証用）。 */
    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-12-03T18:40:00Z");

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private MutableClock clock;

    /** 専用ワーカーの代わり: 投入されたタスクを溜め、runAll で順に実行する（拒否も模擬できる）。 */
    private static final class QueueingExecutor implements java.util.concurrent.Executor {
        final java.util.ArrayDeque<Runnable> tasks = new java.util.ArrayDeque<>();
        int executed;
        boolean reject;

        @Override
        public void execute(Runnable command) {
            if (reject) {
                throw new java.util.concurrent.RejectedExecutionException("満杯");
            }
            tasks.add(command);
        }

        void runAll() {
            while (!tasks.isEmpty()) {
                executed++;
                tasks.poll().run();
            }
        }
    }

    private QueueingExecutor bulkExecutor;

    @BeforeEach
    void setUp() {
        clock = new MutableClock();
        bulkExecutor = new QueueingExecutor();
        service = new MembershipEligibilityLossService(membershipSubscriptionRepository, runner,
                userCancelRunner, withdrawalStateQueryService, cursorRepository, clock, bulkExecutor);
        when(withdrawalStateQueryService.findUserIdsWithPendingWithdrawal()).thenReturn(List.of());
    }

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
        when(runner.process(any(UUID.class), any(), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(Outcome.SCHEDULED);

        assertThat(service.reevaluateScope(ScopeKind.TEAM, 50L)).containsExactlyElementsOf(candidates);

        verify(runner, times(3)).process(any(UUID.class), any(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    private static com.mannschaft.app.payment.repository.MembershipEligibilityCandidate candidate(
            UUID id, java.time.LocalDate periodEnd) {
        return new com.mannschaft.app.payment.repository.MembershipEligibilityCandidate(id, periodEnd);
    }

    @Test
    @DisplayName("CMP-261124-0159: 一括退出で対象が上限を超えると専用ワーカーへ 1 件のジョブで引き継ぎ、満杯になっても受付済みの残りを失わず期末の近い契約から予約する")
    void 一括退出の大量再判定は専用ワーカーで期末の近い順に処理する() {
        ReflectionTestUtils.setField(service, "scopeInlineLimit", 2);
        UUID far = UUID.randomUUID();
        UUID near = UUID.randomUUID();
        UUID unknown = UUID.randomUUID();
        UUID mid = UUID.randomUUID();
        UUID nearest = UUID.randomUUID();
        when(membershipSubscriptionRepository.findEligibilityCandidatesByBeneficiaries(anyCollection(), anyCollection()))
                .thenReturn(List.of(
                        candidate(far, java.time.LocalDate.of(2027, 3, 1)),
                        candidate(near, java.time.LocalDate.of(2026, 12, 13)),
                        candidate(unknown, null),
                        candidate(mid, java.time.LocalDate.of(2027, 1, 10)),
                        candidate(nearest, java.time.LocalDate.of(2026, 12, 12))));
        when(runner.process(any(UUID.class), any(), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(Outcome.SCHEDULED);

        // event-pool の呼び出し元ではその場で処理しない（専用ワーカーへ積むだけ）
        assertThat(service.reevaluateBeneficiaries(List.of(21L, 22L))).isEmpty();
        verifyNoInteractions(runner);
        assertThat(bulkExecutor.tasks).hasSize(1);

        // 受付後に専用ワーカーが満杯になっても、受付済みのジョブは続きを再投入せず同じタスクの中で最後まで処理する
        bulkExecutor.reject = true;
        bulkExecutor.runAll();

        assertThat(bulkExecutor.executed).as("1 回の一括退出は 1 タスク（続きを再投入しない）").isEqualTo(1);
        verify(runner, times(5)).process(any(UUID.class), any(), eq(false));
        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(runner);
        for (UUID id : List.of(unknown, nearest, near, mid, far)) {
            inOrder.verify(runner).process(eq(id), any(), eq(false));
        }
    }

    @Test
    @DisplayName("CMP-261124-0159: 受付済みのジョブはある範囲が失敗しても残りの範囲を続けて処理する")
    void 範囲の失敗でも残りを続ける() {
        ReflectionTestUtils.setField(service, "scopeInlineLimit", 1);
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        when(membershipSubscriptionRepository.findEligibilityCandidatesByBeneficiaries(anyCollection(), anyCollection()))
                .thenReturn(List.of(candidate(first, java.time.LocalDate.of(2026, 12, 12)),
                        candidate(second, java.time.LocalDate.of(2026, 12, 20))));
        when(runner.process(eq(first), any(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenThrow(new IllegalStateException("障害"));
        when(runner.process(eq(second), any(), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(Outcome.SCHEDULED);

        service.reevaluateBeneficiaries(List.of(21L));
        bulkExecutor.runAll();

        verify(runner).process(eq(second), any(), eq(false));
    }

    @Test
    @DisplayName("CMP-261124-0159: 専用ワーカーへの投入が拒否されたら握りつぶさず呼び出し元へ例外を返す")
    void 専用ワーカーへの投入拒否は握りつぶさない() {
        ReflectionTestUtils.setField(service, "scopeInlineLimit", 1);
        when(membershipSubscriptionRepository.findEligibilityCandidatesByBeneficiaries(anyCollection(), anyCollection()))
                .thenReturn(List.of(candidate(UUID.randomUUID(), null), candidate(UUID.randomUUID(), null)));
        bulkExecutor.reject = true;

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.reevaluateBeneficiaries(List.of(21L)))
                .isInstanceOf(java.util.concurrent.RejectedExecutionException.class);
        verifyNoInteractions(runner);
    }

    @Test
    @DisplayName("CMP-261124-0159: 一括退出の再判定は受益者を重複除去して 1,000 人単位で 1 本ずつ引き、上限以下ならその場で処理する")
    void 一括退出の再判定は1000人単位で引く() {
        ReflectionTestUtils.setField(service, "scopeInlineLimit", 3);
        List<Long> users = new java.util.ArrayList<>(java.util.stream.LongStream.rangeClosed(1, 1001).boxed().toList());
        users.add(1L);
        UUID only = UUID.randomUUID();
        when(membershipSubscriptionRepository.findEligibilityCandidatesByBeneficiaries(anyCollection(), anyCollection()))
                .thenReturn(List.of(candidate(only, null)), List.of());
        when(runner.process(any(UUID.class), any(), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(Outcome.SCHEDULED);

        assertThat(service.reevaluateBeneficiaries(users)).containsExactly(only);

        org.mockito.ArgumentCaptor<java.util.Collection<Long>> captor = org.mockito.ArgumentCaptor.forClass(java.util.Collection.class);
        verify(membershipSubscriptionRepository, times(2)).findEligibilityCandidatesByBeneficiaries(captor.capture(), anyCollection());
        assertThat(captor.getAllValues()).extracting(java.util.Collection::size).containsExactly(1000, 1);
        verify(runner, times(1)).process(any(UUID.class), any(), org.mockito.ArgumentMatchers.anyBoolean());
        assertThat(bulkExecutor.tasks).as("上限以下は専用ワーカーへ積まない").isEmpty();
    }

    private static final String UNRESERVED = com.mannschaft.app.payment.entity.MembershipEligibilityReconcileCursorEntity.KEY_UNRESERVED;
    private static final String RESERVED = com.mannschaft.app.payment.entity.MembershipEligibilityReconcileCursorEntity.KEY_RESERVED;

    private void stubUnreserved(List<UUID> page) {
        when(membershipSubscriptionRepository.findUnreservedReconcileCandidateIdsAfter(
                any(UUID.class), anyCollection(), any(org.springframework.data.domain.Pageable.class)))
                .thenAnswer(inv -> {
                    UUID after = inv.getArgument(0);
                    int size = ((org.springframework.data.domain.Pageable) inv.getArgument(2)).getPageSize();
                    return page.stream().filter(id -> unsignedCompare(id, after) > 0).limit(size).toList();
                });
    }

    private void stubReserved(List<UUID> page) {
        when(membershipSubscriptionRepository.findReservedReconcileCandidateIds(
                any(UUID.class), any(UUID.class), anyCollection(), any(org.springframework.data.domain.Pageable.class)))
                .thenAnswer(inv -> {
                    UUID after = inv.getArgument(0);
                    UUID upTo = inv.getArgument(1);
                    int size = ((org.springframework.data.domain.Pageable) inv.getArgument(3)).getPageSize();
                    return page.stream().filter(id -> unsignedCompare(id, after) > 0 && unsignedCompare(id, upTo) <= 0)
                            .limit(size).toList();
                });
    }

    /** DB（BINARY(16)）のバイト順と同じ符号なし比較（{@link UUID#compareTo} は符号付きで全 1 の UUID が最小になる）。 */
    private static int unsignedCompare(UUID a, UUID b) {
        int c = Long.compareUnsigned(a.getMostSignificantBits(), b.getMostSignificantBits());
        return c != 0 ? c : Long.compareUnsigned(a.getLeastSignificantBits(), b.getLeastSignificantBits());
    }

    private static List<UUID> sortedIds(int count) {
        return IntStream.range(0, count).mapToObj(i -> new UUID(0L, i + 1L)).toList();
    }

    private org.mockito.ArgumentCaptor<com.mannschaft.app.payment.entity.MembershipEligibilityReconcileCursorEntity>
            captureSaves() {
        org.mockito.ArgumentCaptor<com.mannschaft.app.payment.entity.MembershipEligibilityReconcileCursorEntity> saved =
                org.mockito.ArgumentCaptor.forClass(
                        com.mannschaft.app.payment.entity.MembershipEligibilityReconcileCursorEntity.class);
        verify(cursorRepository, org.mockito.Mockito.atLeastOnce()).save(saved.capture());
        return saved;
    }

    private UUID lastSavedFor(org.mockito.ArgumentCaptor<
            com.mannschaft.app.payment.entity.MembershipEligibilityReconcileCursorEntity> saved, String key) {
        UUID last = null;
        for (var cursor : saved.getAllValues()) {
            if (key.equals(cursor.getCursorKey())) {
                last = cursor.getLastId();
            }
        }
        return last;
    }

    @Test
    @DisplayName("S4/SF3: 未予約の走査は 1 回の上限で止まり、打ち切った位置（最後に評価した ID）をカーソルとして永続化する")
    void 日次バッチは上限件数で止まりカーソルを残す() {
        ReflectionTestUtils.setField(service, "reconcileMaxPerRun", 3);
        List<UUID> page = sortedIds(5);
        stubReserved(List.of());
        stubUnreserved(page);
        when(runner.process(any(UUID.class), any(), org.mockito.ArgumentMatchers.eq(true))).thenReturn(Outcome.ELIGIBLE);

        service.reconcileAll();

        verify(runner, times(3)).process(any(UUID.class), any(), org.mockito.ArgumentMatchers.eq(true));
        assertThat(lastSavedFor(captureSaves(), UNRESERVED)).isEqualTo(page.get(2));
    }

    @Test
    @DisplayName("S4/SF3: 末尾まで読み切ったらカーソルを先頭へ戻す（null）")
    void 読み切ったらカーソルを先頭へ戻す() {
        var cursor = com.mannschaft.app.payment.entity.MembershipEligibilityReconcileCursorEntity.at(
                UNRESERVED, new UUID(0L, 3L), Instant.now(clock));
        when(cursorRepository.findByCursorKey(UNRESERVED)).thenReturn(java.util.Optional.of(cursor));
        stubReserved(List.of());
        stubUnreserved(sortedIds(3));

        service.reconcileAll();

        verify(runner, never()).process(any(UUID.class), any(), org.mockito.ArgumentMatchers.anyBoolean());
        assertThat(cursor.getLastId()).isNull();
    }

    @Test
    @DisplayName("nit: 上限ちょうどで末尾に達したときは、残りが無いことを確かめてカーソルを先頭へ戻す（次回が空振りしない）")
    void 上限ちょうどで末尾なら先頭へ戻す() {
        ReflectionTestUtils.setField(service, "reconcileMaxPerRun", 3);
        stubReserved(List.of());
        stubUnreserved(sortedIds(3));
        when(runner.process(any(UUID.class), any(), org.mockito.ArgumentMatchers.eq(true))).thenReturn(Outcome.ELIGIBLE);

        service.reconcileAll();

        verify(runner, times(3)).process(any(UUID.class), any(), org.mockito.ArgumentMatchers.eq(true));
        assertThat(lastSavedFor(captureSaves(), UNRESERVED)).as("末尾に達したのでカーソルは先頭（null）へ戻る").isNull();
    }

    @Test
    @DisplayName("SF-A: 予約中の契約は未予約の上限とカーソルと無関係に毎回すべて評価する")
    void 予約中の契約は上限と無関係に全件評価する() {
        ReflectionTestUtils.setField(service, "reconcileMaxPerRun", 2);
        List<UUID> reserved = sortedIds(5);
        stubReserved(reserved);
        stubUnreserved(List.of());
        when(runner.process(any(UUID.class), any(), org.mockito.ArgumentMatchers.eq(true))).thenReturn(Outcome.ELIGIBLE);

        service.reconcileAll();

        for (UUID id : reserved) {
            verify(runner).process(eq(id), any(), org.mockito.ArgumentMatchers.eq(true));
        }
        assertThat(lastSavedFor(captureSaves(), RESERVED)).as("読み切ったので予約中のカーソルは先頭へ戻る").isNull();
    }

    @Test
    @DisplayName("SF-C/4 回目 SF: 予約中の走査は期限の 2/3 で打ち切って位置を残すが、未予約の走査は残り時間で走る（飢えない）")
    void 予約中の期限で打ち切っても未予約の走査は走る() {
        ReflectionTestUtils.setField(service, "reconcileMaxDuration", Duration.ofMinutes(30));
        List<UUID> reserved = sortedIds(5);
        stubReserved(reserved);
        List<UUID> unreserved = IntStream.range(0, 3).mapToObj(i -> new UUID(1L, i + 1L)).toList();
        stubUnreserved(unreserved);
        // 予約中の 2 件目の処理で 21 分が経過する（予約中の期限は 20 分）
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        when(runner.process(any(UUID.class), any(), org.mockito.ArgumentMatchers.eq(true))).thenAnswer(inv -> {
            if (calls.incrementAndGet() == 2) {
                clock.advance(Duration.ofMinutes(21));
            }
            return Outcome.ELIGIBLE;
        });

        service.reconcileAll();

        // 予約中は 2 件で打ち切り、未予約の 3 件は残り時間（全体の期限 30 分まで）で評価される
        verify(runner, times(5)).process(any(UUID.class), any(), org.mockito.ArgumentMatchers.eq(true));
        for (UUID id : unreserved) {
            verify(runner, times(1)).process(eq(id), any(), org.mockito.ArgumentMatchers.eq(true));
        }
        assertThat(lastSavedFor(captureSaves(), RESERVED)).isEqualTo(reserved.get(1));
        assertThat(lastSavedFor(captureSaves(), UNRESERVED)).as("未予約は読み切ったので先頭へ戻る").isNull();
    }

    @Test
    @DisplayName("SF-C: 全体の期限（30 分）に達したら未予約の走査も打ち切り、位置をカーソルへ残す")
    void 全体の期限で未予約の走査も打ち切る() {
        ReflectionTestUtils.setField(service, "reconcileMaxDuration", Duration.ofMinutes(30));
        stubReserved(List.of());
        List<UUID> unreserved = sortedIds(5);
        stubUnreserved(unreserved);
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        when(runner.process(any(UUID.class), any(), org.mockito.ArgumentMatchers.eq(true))).thenAnswer(inv -> {
            if (calls.incrementAndGet() == 2) {
                clock.advance(Duration.ofMinutes(31));
            }
            return Outcome.ELIGIBLE;
        });

        service.reconcileAll();

        verify(runner, times(2)).process(any(UUID.class), any(), org.mockito.ArgumentMatchers.eq(true));
        assertThat(lastSavedFor(captureSaves(), UNRESERVED)).isEqualTo(unreserved.get(1));
    }

    @Test
    @DisplayName("SF-C: 打ち切りの翌回は残した位置の次から末尾まで、続けて先頭から位置までを読む（全契約へ届く）")
    void 打ち切りの翌回は位置から巡回する() {
        List<UUID> reserved = sortedIds(5);
        var cursor = com.mannschaft.app.payment.entity.MembershipEligibilityReconcileCursorEntity.at(
                RESERVED, reserved.get(2), Instant.now(clock));
        when(cursorRepository.findByCursorKey(RESERVED)).thenReturn(java.util.Optional.of(cursor));
        stubReserved(reserved);
        stubUnreserved(List.of());
        List<UUID> order = new java.util.ArrayList<>();
        when(runner.process(any(UUID.class), any(), org.mockito.ArgumentMatchers.eq(true))).thenAnswer(inv -> {
            order.add(inv.getArgument(0));
            return Outcome.ELIGIBLE;
        });

        service.reconcileAll();

        assertThat(order).containsExactly(reserved.get(3), reserved.get(4), reserved.get(0), reserved.get(1),
                reserved.get(2));
        assertThat(cursor.getLastId()).isNull();
    }

    @Test
    @DisplayName("SF-C: Stripe 呼び出しが閾値を超えて連続で失敗したら、その回の突き合わせを打ち切る（位置はカーソルに残る）")
    void 連続失敗で打ち切る() {
        ReflectionTestUtils.setField(service, "maxConsecutiveStripeFailures", 2);
        List<UUID> reserved = sortedIds(10);
        stubReserved(reserved);
        stubUnreserved(sortedIds(3));
        when(runner.process(any(UUID.class), any(), org.mockito.ArgumentMatchers.eq(true))).thenAnswer(inv -> {
            MembershipEligibilityLossRunner.EvaluationContext context = inv.getArgument(1);
            context.recordStripeFailure();
            return Outcome.ELIGIBLE;
        });

        service.reconcileAll();

        // 失敗 3 回目（> 2）の次の判定の前で止まる＝3 件評価
        verify(runner, times(3)).process(any(UUID.class), any(), org.mockito.ArgumentMatchers.eq(true));
        assertThat(lastSavedFor(captureSaves(), RESERVED)).isEqualTo(reserved.get(2));
        verify(membershipSubscriptionRepository, never()).findUnreservedReconcileCandidateIdsAfter(
                any(UUID.class), anyCollection(), any(org.springframework.data.domain.Pageable.class));
    }

    @Test
    @DisplayName("CMP-261203-2043: 予約中の走査は各契約で利用者解約の意図の整合を適格喪失の再判定より先に呼び、失敗しても再判定は続ける")
    void 利用者解約の意図の整合を先に呼ぶ() {
        List<UUID> reserved = sortedIds(2);
        stubReserved(reserved);
        stubUnreserved(List.of());
        when(runner.process(any(UUID.class), any(), eq(true))).thenReturn(Outcome.NOT_APPLICABLE);
        when(membershipSubscriptionRepository.findIdsWithUserCancelIntent(anyCollection())).thenReturn(reserved);
        when(userCancelRunner.reconcileIntent(eq(reserved.get(0)), any()))
                .thenThrow(new IllegalStateException("Stripe 障害"));

        service.reconcileAll();

        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(userCancelRunner, runner);
        for (UUID id : reserved) {
            inOrder.verify(userCancelRunner).reconcileIntent(eq(id), any());
            inOrder.verify(runner).process(eq(id), any(), eq(true));
        }
    }

    @Test
    @DisplayName("検分 minor: 利用者解約の意図が無い契約では意図の整合を呼ばない（未予約の走査も呼ばない）")
    void 意図の無い契約では呼ばない() {
        List<UUID> reserved = sortedIds(3);
        stubReserved(reserved);
        stubUnreserved(List.of(new UUID(0L, 100L)));
        when(runner.process(any(UUID.class), any(), eq(true))).thenReturn(Outcome.NOT_APPLICABLE);
        when(membershipSubscriptionRepository.findIdsWithUserCancelIntent(anyCollection()))
                .thenReturn(List.of(reserved.get(1)));

        service.reconcileAll();

        verify(userCancelRunner).reconcileIntent(eq(reserved.get(1)), any());
        verify(userCancelRunner, times(1)).reconcileIntent(any(UUID.class), any());
        verify(runner, times(4)).process(any(UUID.class), any(), eq(true));
    }

    @Test
    @DisplayName("検分 minor: 意図の整合で Stripe の連続失敗が閾値を超えたら、その契約の適格の再判定は呼ばず、次の契約の前で打ち切る")
    void 意図の整合の連続失敗で打ち切る() {
        ReflectionTestUtils.setField(service, "maxConsecutiveStripeFailures", 0);
        List<UUID> reserved = sortedIds(3);
        stubReserved(reserved);
        stubUnreserved(List.of());
        when(membershipSubscriptionRepository.findIdsWithUserCancelIntent(anyCollection())).thenReturn(reserved);
        when(userCancelRunner.reconcileIntent(any(UUID.class), any())).thenAnswer(inv -> {
            MembershipEligibilityLossRunner.EvaluationContext context = inv.getArgument(1);
            context.recordStripeFailure();
            throw new IllegalStateException("Stripe 障害");
        });

        service.reconcileAll();

        verify(userCancelRunner, times(1)).reconcileIntent(any(UUID.class), any());
        verify(runner, never()).process(any(UUID.class), any(), eq(true));
        assertThat(lastSavedFor(captureSaves(), RESERVED)).isEqualTo(reserved.get(0));
    }
}
