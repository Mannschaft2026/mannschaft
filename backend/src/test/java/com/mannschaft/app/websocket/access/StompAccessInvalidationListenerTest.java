package com.mannschaft.app.websocket.access;

import com.mannschaft.app.common.websocket.StompAccessInvalidatedEvent;
import com.mannschaft.app.role.event.MembershipChangedEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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

        assertThatThrownBy(() -> a.listener.beforeCommit(Set.of("TEAM:1")))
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
        a.listener.beforeCommit(Set.of("TEAM:1"));
        b.authorizer.allowed.remove(2L);
        shared.unavailable = true;
        a.listener.afterCompletion(Set.of("TEAM:1"), true);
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
        a.listener.beforeCommit(Set.of("TEAM:1"));
        assertThat(b.send("s2", "sub-2")).as("コミット前の DB を読んでも、確定までは送らない").isNull();
        b.authorizer.allowed.remove(2L);
        a.listener.afterCompletion(Set.of("TEAM:1"), true);
        assertThat(b.send("s2", "sub-2")).as("コミット後は資格を失った購読者へ届かない").isNull();
        assertThat(b.send("s3", "sub-3")).as("資格のある購読者には確定後に届く").isNotNull();

        // 別の変更はロールバックした: 失効処理中の印を戻し、元どおり届く
        a.listener.beforeCommit(Set.of("TEAM:1"));
        assertThat(b.send("s3", "sub-3")).isNull();
        a.listener.afterCompletion(Set.of("TEAM:1"), false);
        assertThat(b.send("s3", "sub-3")).as("ロールバック後は元どおり届く").isNotNull();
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
        final StompAccessInvalidationListener listener = new StompAccessInvalidationListener(shared, ledger, revoker,
                new StaticListableBeanFactory().getBeanProvider(StompAccessRevocationRelay.class));

        Node() {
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
