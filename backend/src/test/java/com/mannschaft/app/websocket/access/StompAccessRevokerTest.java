package com.mannschaft.app.websocket.access;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.broker.SimpleBrokerMessageHandler;
import org.springframework.messaging.support.MessageBuilder;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 既存購読の再認可 {@link StompAccessRevoker} の単体試験（CMP-261124-0159 PR-WS・AC-0159-37・AC-0159-100）。
 */
@DisplayName("PR-WS 既存購読の再認可と解除")
class StompAccessRevokerTest {

    private final TeamContentOutboundGuardInterceptorTest.CountingAuthorizer authorizer =
            new TeamContentOutboundGuardInterceptorTest.CountingAuthorizer();
    private final StompSubscriptionLedger ledger = new StompSubscriptionLedger(List.of(authorizer));

    @Test
    @DisplayName("V-0159-37-8: 失効キーに依存する全購読（匿名を含む）を宛先ごとに一括で再認可し、資格の無い購読だけを外す")
    void 資格の無い購読だけを外す() {
        authorizer.allowed.add(1L);
        subscribe("s1", "a", "/topic/channels/10", 1L);
        subscribe("s2", "b", "/topic/channels/10", 2L);
        subscribe("s3", "c", "/topic/channels/10", null);

        int revoked = revoker(true).revokeNow(Set.of("TEAM:1"));

        assertThat(revoked).isEqualTo(2);
        assertThat(authorizer.filterCalls.get()).as("宛先ごとに 1 回の一括判定").isEqualTo(1);
        assertThat(authorizer.permitsCalls.get()).as("購読者ごとの判定はしない").isZero();
        assertThat(ledger.binding("s1", "a", "/topic/channels/10")).isPresent();
        assertThat(ledger.binding("s2", "b", "/topic/channels/10")).isEmpty();
        assertThat(ledger.binding("s3", "c", "/topic/channels/10")).isEmpty();
    }

    @Test
    @DisplayName("V-0159-100-3: 解除は購読単位。失効キーに依存しない同じ利用者の別の宛先は外さない")
    void 別の宛先は受信を続ける() {
        subscribe("s2", "b", "/topic/channels/10", 2L);
        subscribe("s2", "other", "/topic/channels/20", 2L);
        authorizer.allowed.add(2L);

        // チャンネル 10 のメンバー行だけを削除した（チャンネル 10 のキーだけ失効）
        authorizer.allowed.remove(2L);
        revoker(true).revokeNow(Set.of("CHANNEL:10"));

        assertThat(ledger.binding("s2", "b", "/topic/channels/10")).isEmpty();
        assertThat(ledger.binding("s2", "other", "/topic/channels/20")).as("キーが違う宛先は再認可の対象外").isPresent();
    }

    @Test
    @DisplayName("V-0159-95-4: 失効通知が欠落（差し込み口で再認可を止める）しても台帳は変えない（送出ガードが世代で止める）")
    void 欠落時は何もしない() {
        subscribe("s2", "b", "/topic/channels/10", 2L);

        int revoked = revoker(false).revokeNow(Set.of("TEAM:1"));

        assertThat(revoked).isZero();
        assertThat(ledger.binding("s2", "b", "/topic/channels/10")).isPresent();
    }

    @Test
    @DisplayName("V-0159-100-4: 受信資格が残る購読は、宛先の帰属の変更（試合の対戦相手の変更など）に合わせて失効キーを引き直す")
    void 失効キーを引き直す() {
        authorizer.allowed.add(1L);
        subscribe("s1", "a", "/topic/channels/10", 1L);
        authorizer.extraKey = "TEAM:9";

        revoker(true).revokeNow(Set.of("CHANNEL:10"));

        assertThat(ledger.binding("s1", "a", "/topic/channels/10").orElseThrow().keys()).contains("TEAM:9");
        assertThat(ledger.bindingsFor(Set.of("TEAM:9"))).hasSize(1);
    }

    private StompAccessRevoker revoker(boolean proceed) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("hook", (StompRevocationDelayHook) keys -> proceed);
        return new StompAccessRevoker(ledger, beans.getBeanProvider(SimpleBrokerMessageHandler.class),
                beans.getBeanProvider(StompRevocationDelayHook.class));
    }

    private void subscribe(String sessionId, String subscriptionId, String destination, Long userId) {
        SimpMessageHeaderAccessor accessor = SimpMessageHeaderAccessor.create(SimpMessageType.SUBSCRIBE);
        accessor.setSessionId(sessionId);
        accessor.setSubscriptionId(subscriptionId);
        accessor.setDestination(destination);
        Map<String, Object> attributes = new HashMap<>();
        if (userId != null) {
            attributes.put("userId", userId);
        }
        accessor.setSessionAttributes(attributes);
        ledger.preSend(MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders()), null);
    }
}
