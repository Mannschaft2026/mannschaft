package com.mannschaft.app.websocket.access;

import com.mannschaft.app.common.websocket.StompAccessInvalidatedEvent;
import com.mannschaft.app.role.event.MembershipChangedEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.messaging.Message;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.broker.SimpleBrokerMessageHandler;
import org.springframework.messaging.support.MessageBuilder;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 失効の契機 {@link StompAccessInvalidationListener} の単体試験（CMP-261124-0159 PR-WS・AC-0159-95）。
 *
 * <p>共有ストア（Valkey）を 1 つの偽物で共有するノード A（失効を起こす）とノード B（購読者がいる）を模し、
 * 世代更新が共有ストアへ届かない障害の後に、ノード B が旧許可を再利用しないことを確かめる。</p>
 */
@DisplayName("PR-WS 失効の契機（共有ストア障害・一括退出の再発行）")
class StompAccessInvalidationListenerTest {

    private static final String DEST = "/topic/channels/10";

    /** ノード A・B が共有する世代番号（Valkey の代わり）。 */
    private final TeamContentOutboundGuardInterceptorTest.CountingStore shared =
            new TeamContentOutboundGuardInterceptorTest.CountingStore();
    private final List<StompAccessInvalidationListener> listeners = new ArrayList<>();

    @AfterEach
    void stop() {
        listeners.forEach(StompAccessInvalidationListener::destroy);
    }

    @Test
    @DisplayName("V-0159-95-6: コミット前の世代更新が共有ストアへ届かなければ例外で発行元を巻き戻す（DB だけをコミットしない）")
    void コミット前に書けなければ巻き戻す() {
        Node a = new Node();
        shared.unavailable = true;

        assertThatThrownBy(() -> a.listener.beforeCommit(Set.of("TEAM:1"), "t-1"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("V-0159-95-7: 二ノードで、コミット後の世代更新が共有ストアに届かなくても、復旧直後にノード B は旧許可を再利用せず、未送の失効は再送される")
    void 復旧直後に旧許可を再利用しない() {
        Node a = new Node();
        Node b = new Node();
        b.authorizer.allowed.add(2L);
        b.subscribe("s2", "sub-2", 2L);
        assertThat(b.send("s2", "sub-2")).as("前提: 失効前は届く").isNotNull();

        // ノード A: コミット直前に失効処理中にし、DB をコミット（資格を失う）、確定後の更新は届かない
        String token = java.util.UUID.randomUUID().toString();
        a.listener.beforeCommit(Set.of("TEAM:1"), token);
        b.authorizer.allowed.remove(2L);
        shared.unavailable = true;
        a.listener.afterCompletion(Set.of("TEAM:1"), token, true);
        assertThat(a.listener.pendingKeys()).containsExactly("TEAM:1");
        assertThat(b.send("s2", "sub-2")).as("不通の間は送らない").isNull();

        // 復旧直後（再送より前）でも、ノード B は旧許可を使わない（キーは失効処理中のまま）
        shared.unavailable = false;
        assertThat(b.send("s2", "sub-2")).as("復旧直後も資格を失った購読者へは届かない").isNull();

        assertThat(a.listener.retryPending()).as("未送の失効は届くまで再送する").isEqualTo(1);
        assertThat(a.listener.pendingKeys()).isEmpty();
        assertThat(b.send("s2", "sub-2")).as("再送後も、資格を失った購読者へは届かない").isNull();
    }

    @Test
    @DisplayName("V-0159-95-8: 二ノードで、コミット直前〜確定の間はノード B が旧資格の許可メモで送らない。確定後は新しい資格で判定し、ロールバックなら元どおり届く")
    void 確定までは旧資格で送らない() {
        Node a = new Node();
        Node b = new Node();
        b.authorizer.allowed.addAll(Set.of(2L, 3L));
        b.subscribe("s2", "sub-2", 2L);
        b.subscribe("s3", "sub-3", 3L);
        assertThat(b.send("s2", "sub-2")).isNotNull();
        assertThat(b.send("s3", "sub-3")).isNotNull();

        // 除名のトランザクション: コミット直前に失効処理中。コミット前の DB では利用者 2 はまだ資格がある
        String token = java.util.UUID.randomUUID().toString();
        a.listener.beforeCommit(Set.of("TEAM:1"), token);
        assertThat(b.send("s2", "sub-2")).as("コミット前の DB を読んでも、確定までは送らない").isNull();
        b.authorizer.allowed.remove(2L);
        a.listener.afterCompletion(Set.of("TEAM:1"), token, true);
        assertThat(b.send("s2", "sub-2")).as("コミット後は資格を失った購読者へ届かない").isNull();
        assertThat(b.send("s3", "sub-3")).as("資格のある購読者には確定後に届く").isNotNull();

        // 別の変更はロールバックした: 失効処理中の印を戻し、元どおり届く
        String rolledBack = java.util.UUID.randomUUID().toString();
        a.listener.beforeCommit(Set.of("TEAM:1"), rolledBack);
        assertThat(b.send("s3", "sub-3")).isNull();
        a.listener.afterCompletion(Set.of("TEAM:1"), rolledBack, false);
        assertThat(b.send("s3", "sub-3")).as("ロールバック後は元どおり届く").isNotNull();
    }

    @Test
    @DisplayName("V-0159-95-9: 同じキーへの資格変更が重なり、先の処理だけが確定しても、未確定の処理の印が残る間は送らない")
    void 重なった処理の片方だけ確定しても送らない() {
        Node a = new Node();
        Node b = new Node();
        b.authorizer.allowed.add(2L);
        b.subscribe("s2", "sub-2", 2L);
        assertThat(b.send("s2", "sub-2")).isNotNull();

        String first = java.util.UUID.randomUUID().toString();
        a.listener.beforeCommit(Set.of("TEAM:1"), first);
        String second = java.util.UUID.randomUUID().toString();
        a.listener.beforeCommit(Set.of("TEAM:1"), second);
        // 先の処理（利用者 2 に関係しない変更）だけが確定。後の処理（利用者 2 の除名）は未確定で、DB はまだ資格がある
        a.listener.afterCompletion(Set.of("TEAM:1"), first, true);
        assertThat(b.send("s2", "sub-2")).as("未確定の処理の印が残る間は、コミット前の DB を読んだ旧資格で送らない").isNull();

        b.authorizer.allowed.remove(2L);
        a.listener.afterCompletion(Set.of("TEAM:1"), second, true);
        assertThat(b.send("s2", "sub-2")).as("両方の確定後は新しい資格で判定する").isNull();
    }

    @Test
    @DisplayName("V-0159-95-10: 失効処理中の印は処理ごとに有効時間で数え、時間切れの印だけを数えない（残る印があれば失効処理中のまま）")
    void 印の有効時間は印ごと() {
        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
        LocalStompAccessGenerationStore store = new LocalStompAccessGenerationStore(clock::get);
        String stale = "stale";
        store.beginPending(Set.of("TEAM:1"), stale);
        clock.addAndGet(StompAccessGenerationStore.PENDING_TTL_MILLIS - 1_000);
        store.beginPending(Set.of("TEAM:1"), "fresh");
        clock.addAndGet(2_000);

        assertThat(store.current(java.util.List.of("TEAM:1")).get(0))
                .as("古い印は時間切れでも、新しい印が残る間は失効処理中").isEqualTo(StompAccessGenerationStore.PENDING_PREFIX + 1);

        clock.addAndGet(StompAccessGenerationStore.PENDING_TTL_MILLIS);
        assertThat(StompAccessGenerationStore.isPending(store.current(java.util.List.of("TEAM:1")).get(0)))
                .as("全ての印が時間切れなら配信を止めない").isFalse();
        store.endPending(Set.of("TEAM:1"), stale);
    }

    @Test
    @DisplayName("V-0159-95-11: 印を足すときに世代も上げるので、印が失われても（期限切れでも）印を足す前の世代の許可メモには二度と一致しない")
    void 印が失われても旧世代に戻らない() {
        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
        LocalStompAccessGenerationStore store = new LocalStompAccessGenerationStore(clock::get);
        String before = store.current(java.util.List.of("TEAM:1")).get(0);

        store.beginPending(Set.of("TEAM:1"), "lost");
        clock.addAndGet(StompAccessGenerationStore.PENDING_TTL_MILLIS + 1);
        String afterLoss = store.current(java.util.List.of("TEAM:1")).get(0);

        assertThat(StompAccessGenerationStore.isPending(afterLoss)).as("印は失われた").isFalse();
        assertThat(afterLoss).as("印を足す前の世代には戻らない").isNotEqualTo(before);
    }

    @Test
    @DisplayName("V-0159-95-13: 実際のトランザクションで、印の書き込みが届いたのに結果が分からない（タイムアウト）とき、巻き戻した後に同期コールバックが同じ印を取り除き、印を残さない")
    void 書き込み結果が不明でも同じ印で後始末する() {
        Node a = new Node();
        Node b = new Node();
        b.authorizer.allowed.add(2L);
        b.subscribe("s2", "sub-2", 2L);
        assertThat(b.send("s2", "sub-2")).isNotNull();
        shared.timeoutAfterWrite = true;

        assertThatThrownBy(() -> new TransactionTemplate(new NoOpTransactionManager()).executeWithoutResult(status ->
                a.listener.on(new StompAccessInvalidatedEvent(Set.of("TEAM:1")))))
                .as("結果が分からなければ発行元を巻き戻す").isInstanceOf(IllegalStateException.class);

        shared.timeoutAfterWrite = false;
        assertThat(StompAccessGenerationStore.isPending(shared.current(java.util.List.of("TEAM:1")).get(0)))
                .as("巻き戻しの同期コールバックが同じ印を取り除いている").isFalse();
        assertThat(a.listener.retryEntryCount()).isZero();
        assertThat(b.send("s2", "sub-2")).as("印を残さないので元どおり届く").isNotNull();
    }

    @Test
    @DisplayName("V-0159-95-14: 実際のトランザクションで、印の書き込みが実行されずに失敗したら巻き戻し、後始末・再送の対象にしない")
    void 書き込みが実行されなければ再送しない() {
        Node a = new Node();
        shared.unavailable = true;

        assertThatThrownBy(() -> new TransactionTemplate(new NoOpTransactionManager()).executeWithoutResult(status ->
                a.listener.on(new StompAccessInvalidatedEvent(Set.of("TEAM:1")))))
                .isInstanceOf(IllegalStateException.class);

        assertThat(a.listener.retryEntryCount()).as("書かれていない印の再送は積まない").isZero();
        shared.unavailable = false;
    }

    @Test
    @DisplayName("V-0159-95-15: ロールバック分の印の再送は有効期限で打ち切り、復旧時の再認可・配信はコミット済みの処理に限る。再送待ちは上限付き")
    void ロールバック分の再送は期限で打ち切る() {
        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
        Node a = new Node(clock::get);
        shared.unavailable = true;
        a.listener.afterCompletion(Set.of("TEAM:1"), "rolled-back", false);
        a.listener.afterCompletion(Set.of("TEAM:2"), "committed", true);
        assertThat(a.listener.retryEntryCount()).isEqualTo(2);

        clock.addAndGet(StompAccessGenerationStore.PENDING_TTL_MILLIS + 1);
        shared.unavailable = false;
        int before = shared.bumpCalls.get();

        assertThat(a.listener.retryPending()).as("コミット済みの処理だけを再送する").isEqualTo(1);
        assertThat(a.listener.retryEntryCount()).isZero();
        assertThat(shared.bumpCalls.get()).isEqualTo(before);

        shared.unavailable = true;
        for (int i = 0; i < StompAccessInvalidationListener.MAX_RETRY_ENTRIES + 5; i++) {
            a.listener.afterCompletion(Set.of("TEAM:3"), "t-" + i, true);
        }
        assertThat(a.listener.retryEntryCount()).as("再送待ちは上限付き").isEqualTo(StompAccessInvalidationListener.MAX_RETRY_ENTRIES);
        shared.unavailable = false;
    }

    /** 同期コールバック（beforeCommit / afterCompletion）だけを動かす、何もしないトランザクション管理（構成キーを増やさない）。 */
    private static final class NoOpTransactionManager extends AbstractPlatformTransactionManager {
        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }
    }

    @Test
    @DisplayName("V-0159-37-10: 一括退出の再発行（appliedInIssuingTransaction）では世代を上げない（一括イベントで失効済み）")
    void 一括退出の再発行は重ねない() {
        Node a = new Node();
        int before = shared.bumpCalls.get();
        MembershipChangedEvent reissued = new MembershipChangedEvent(5L, "TEAM", 1L,
                MembershipChangedEvent.ChangeType.REMOVED, true);

        a.listener.on(reissued);
        assertThat(shared.bumpCalls.get()).isEqualTo(before);

        MembershipChangedEvent single = new MembershipChangedEvent(5L, "TEAM", 1L,
                MembershipChangedEvent.ChangeType.REMOVED);
        a.listener.on(single);
        assertThat(shared.bumpCalls.get()).as("トランザクションの外では、その場で 1 回失効させる").isEqualTo(before + 1);
    }

    /** 1 ノード分の台帳・送出ガード・失効の契機。 */
    private final class Node {
        final TeamContentOutboundGuardInterceptorTest.CountingAuthorizer authorizer =
                new TeamContentOutboundGuardInterceptorTest.CountingAuthorizer();
        final StompSubscriptionLedger ledger = new StompSubscriptionLedger(List.of(authorizer));
        final StompAccessRevoker revoker = new StompAccessRevoker(ledger,
                new StaticListableBeanFactory().getBeanProvider(SimpleBrokerMessageHandler.class),
                new StaticListableBeanFactory().getBeanProvider(StompRevocationDelayHook.class));
        final TeamContentOutboundGuardInterceptor guard = new TeamContentOutboundGuardInterceptor(ledger, shared,
                revoker, new StaticListableBeanFactory().getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class),
                System::nanoTime, Duration.ofSeconds(60));
        final StompAccessInvalidationListener listener;

        Node() {
            this(System::currentTimeMillis);
        }

        Node(java.util.function.LongSupplier clock) {
            listener = new StompAccessInvalidationListener(shared, ledger, revoker,
                    new StaticListableBeanFactory().getBeanProvider(StompAccessRevocationRelay.class), clock);
            listeners.add(listener);
        }

        void subscribe(String sessionId, String subscriptionId, Long userId) {
            SimpMessageHeaderAccessor accessor = SimpMessageHeaderAccessor.create(SimpMessageType.SUBSCRIBE);
            accessor.setSessionId(sessionId);
            accessor.setSubscriptionId(subscriptionId);
            accessor.setDestination(DEST);
            Map<String, Object> attributes = new HashMap<>();
            attributes.put("userId", userId);
            accessor.setSessionAttributes(attributes);
            ledger.preSend(MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders()), null);
        }

        Message<?> send(String sessionId, String subscriptionId) {
            SimpMessageHeaderAccessor accessor = SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE);
            accessor.setSessionId(sessionId);
            accessor.setSubscriptionId(subscriptionId);
            accessor.setDestination(DEST);
            return guard.preSend(MessageBuilder.createMessage("body".getBytes(), accessor.getMessageHeaders()), null);
        }
    }
}
