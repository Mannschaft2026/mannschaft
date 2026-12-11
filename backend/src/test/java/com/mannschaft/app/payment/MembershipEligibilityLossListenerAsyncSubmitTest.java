package com.mannschaft.app.payment;

import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.event.MembershipEndedEvent;
import com.mannschaft.app.membership.event.MembershipsBulkEndedEvent;
import com.mannschaft.app.payment.event.MembershipEligibilityLossListener;
import com.mannschaft.app.payment.service.MembershipEligibilityLossService;
import com.mannschaft.app.role.event.MembershipChangedEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * CMP-261124-0159: 非公開化の一括退出で 1 件ずつ再発行されるイベントが、{@code event-pool} へタスクとして投入されないこと
 * （Spring のイベント配送・{@code @Async} プロキシを通して、executor への投入回数で固定する）。
 *
 * <p>{@code @Async} はメソッド本体より前にタスクを投入するため、本体の早期 return では 1,000 人で最大 2,000 件の
 * 空タスクが積まれる。{@code @TransactionalEventListener} の condition で投入前に除くことを確かめる。</p>
 */
@DisplayName("MembershipEligibilityLossListener: 一括退出の再発行を event-pool へ投入しない（CMP-261124-0159）")
class MembershipEligibilityLossListenerAsyncSubmitTest {

    /** 投入回数を数え、その場で実行する executor（{@code event-pool} の代わり）。 */
    static final class CountingExecutor implements Executor {
        final AtomicInteger submitted = new AtomicInteger();

        @Override
        public void execute(Runnable command) {
            submitted.incrementAndGet();
            command.run();
        }
    }

    // @Configuration は付けない（付けると他テストの SpringApplicationBuilder 直起動のスキャンに拾われ、event-pool が二重登録になる）。
    // テストごとに AnnotationConfigApplicationContext へ明示登録する（SpringExtension の構成キーを増やさない）。
    @EnableAsync
    @EnableTransactionManagement
    static class Config {

        @Bean("event-pool")
        CountingExecutor eventPool() {
            return new CountingExecutor();
        }

        /**
         * サービスのモックは Bean にしない（Bean にすると @Value の注入がモックのフィールドにも走り、変換器の無い
         * 最小のコンテキストでは失敗する）。リスナーへ直接渡す。
         */
        @Bean
        MembershipEligibilityLossListener listener() {
            return new MembershipEligibilityLossListener(SERVICE);
        }
    }

    private AnnotationConfigApplicationContext context;
    private ApplicationEventPublisher publisher;
    private CountingExecutor eventPool;
    private static final MembershipEligibilityLossService SERVICE = Mockito.mock(MembershipEligibilityLossService.class);

    private final MembershipEligibilityLossService service = SERVICE;

    @BeforeEach
    void startContext() {
        Mockito.reset(service);
        context = new AnnotationConfigApplicationContext(Config.class);
        publisher = context;
        eventPool = context.getBean(CountingExecutor.class);
    }

    @AfterEach
    void closeContext() {
        context.close();
    }

    /** トランザクション内で発行し、コミット後（AFTER_COMMIT）の配送まで進める。 */
    private void publishInCommittedTransaction(List<Object> events) {
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            events.forEach(publisher::publishEvent);
            List<TransactionSynchronization> synchronizations = TransactionSynchronizationManager.getSynchronizations();
            synchronizations.forEach(TransactionSynchronization::afterCommit);
            synchronizations.forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_COMMITTED));
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("1,000 人ぶんの再発行（終了・変更）は 1 件も投入せず、一括退出のイベント 1 件だけを投入する")
    void 再発行は投入しない() {
        List<Object> events = new java.util.ArrayList<>();
        List<MembershipsBulkEndedEvent.EndedMembership> ended = LongStream.rangeClosed(1, 1000)
                .mapToObj(u -> new MembershipsBulkEndedEvent.EndedMembership(u, 10_000 + u)).toList();
        events.add(new MembershipsBulkEndedEvent("TEAM", 50L, ended,
                MembershipsBulkEndedEvent.Reason.MEMBERS_ONLY_TRANSITION));
        for (long u = 1; u <= 1000; u++) {
            events.add(new MembershipChangedEvent(u, "TEAM", 50L, MembershipChangedEvent.ChangeType.REMOVED, true));
            events.add(new MembershipEndedEvent(u, ScopeType.TEAM, 50L, null, true));
        }

        publishInCommittedTransaction(events);

        assertThat(eventPool.submitted.get()).as("event-pool への投入回数").isEqualTo(1);
        verify(service).reevaluateBeneficiaries(Mockito.anyCollection());
        verify(service, never()).reevaluateBeneficiary(anyLong());
    }

    @Test
    @DisplayName("1 件ずつの通常の退出・変更は従来どおり投入して見直す")
    void 通常の退出は投入する() {
        publishInCommittedTransaction(List.of(
                new MembershipEndedEvent(11L, ScopeType.TEAM, 50L),
                new MembershipChangedEvent(12L, "TEAM", 50L, MembershipChangedEvent.ChangeType.REMOVED)));

        assertThat(eventPool.submitted.get()).isEqualTo(2);
        verify(service).reevaluateBeneficiary(11L);
        verify(service).reevaluateBeneficiary(12L);
    }
}
