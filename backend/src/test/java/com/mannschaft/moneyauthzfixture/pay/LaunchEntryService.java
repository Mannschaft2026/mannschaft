package com.mannschaft.moneyauthzfixture.pay;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.common.batch.BatchEndpointExempt;
import com.mannschaft.app.common.batch.PodLocalScheduled;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.context.event.EventListener;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * fixture（M-A）: γ の起動注釈と付随注釈（陣立て書 §2.5・AC-4・AC-6(c)）。どのメソッドにも呼び出し元は無い。
 *
 * <p>起動注釈（実際に起動の契約がある）が付いたものは違反にしない。付随注釈（{@code @SchedulerLock}・
 * {@code @PodLocalScheduled}・{@code @Async}・{@code @BatchEndpointExempt}）だけのものは違反にする。
 * Spring の走査の外に置くので、{@code @Scheduled} などが実際に動くことはない。</p>
 */
@Service
public class LaunchEntryService {

    /** 起動注釈 {@code @Scheduled} → 違反にしない。 */
    @Scheduled(cron = "-")
    public void scheduledSweep() {
    }

    /** 起動注釈 {@code @Scheduled} ＋ 付随注釈 {@code @SchedulerLock} → 違反にしない。 */
    @Scheduled(cron = "-")
    @SchedulerLock(name = "money-fixture-scheduled")
    public void scheduledWithLock() {
    }

    /** 起動注釈 {@code @BatchEndpoint}（管理コンソールから名前で起動する）→ 違反にしない。 */
    @BatchEndpoint(name = "money-fixture-batch")
    public void batchSweep() {
    }

    /** 起動注釈 {@code @BatchEndpoint} ＋ 付随注釈 {@code @SchedulerLock} → 違反にしない。 */
    @BatchEndpoint(name = "money-fixture-batch-locked")
    @SchedulerLock(name = "money-fixture-batch-locked")
    public void batchWithLock() {
    }

    /** 起動注釈 {@code @TransactionalEventListener} → 違反にしない。 */
    @TransactionalEventListener
    public void onCommitted(MoneyFixtureEvent event) {
    }

    /** 起動注釈 {@code @EventListener} → 違反にしない。 */
    @EventListener
    public void onEvent(MoneyFixtureEvent event) {
    }

    /**
     * 起動注釈 {@code @KafkaListener} → 違反にしない。spring-kafka は依存に無いので、試験のソースに置いた同名の FQN の代役
     * （{@code org.springframework.kafka.annotation.KafkaListener}）を付ける（検分 中-3）。
     */
    @KafkaListener
    public void onKafkaMessage(MoneyFixtureEvent event) {
    }

    /** 起動注釈 {@code @RabbitListener} → 違反にしない（同じく試験のソースに置いた同名の FQN の代役・検分 中-3）。 */
    @RabbitListener
    public void onRabbitMessage(MoneyFixtureEvent event) {
    }

    /** 起動注釈 {@code @PostConstruct} → 違反にしない。 */
    @PostConstruct
    public void warmUp() {
    }

    /** 起動注釈 {@code @PreDestroy} → 違反にしない。 */
    @PreDestroy
    public void shutDown() {
    }

    /** 付随注釈 {@code @SchedulerLock} だけ → 起動の根拠にならない → γ 違反。 */
    @SchedulerLock(name = "money-fixture-lock-only")
    public void lockOnly() {
    }

    /** 付随注釈 {@code @Async} だけ → γ 違反。 */
    @Async
    public void asyncOnly() {
    }

    /** 付随注釈 {@code @PodLocalScheduled} だけ → γ 違反。 */
    @PodLocalScheduled("検体: 起動注釈の無い付随注釈")
    public void podLocalOnly() {
    }

    /** 付随注釈 {@code @BatchEndpointExempt} だけ → γ 違反。 */
    @BatchEndpointExempt("検体: 起動注釈の無い付随注釈")
    public void batchExemptOnly() {
    }
}
