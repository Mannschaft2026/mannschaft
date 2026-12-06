package com.mannschaft.app.config.websocket;

import com.mannschaft.app.admin.service.FeatureFlagService;
import com.mannschaft.app.common.websocket.StompErrorCode;
import com.mannschaft.app.common.websocket.StompRejectedException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 範囲外機能の STOMP 閉鎖インターセプタの単体試験（陣 A2・受け入れ条件 AC6〜AC9 の判定層）。
 *
 * <p>実接続（ERROR フレームの {@code x-error-code}・配信の破棄）は
 * {@code ExtendedScopeStompClosureIT} が見る。本クラスは判定そのもの:
 * 閉鎖キーが無効なとき範囲外宛先の SUBSCRIBE / SEND を {@link StompErrorCode#FEATURE_DISABLED} で拒否し、
 * 配信（broker からの MESSAGE）を破棄する。範囲内宛先・UNSUBSCRIBE・DISCONNECT・CONNECT では
 * {@code isEnabled} を<b>一度も呼ばない</b>（全フレームでキャッシュを叩かない）。</p>
 *
 * <p>インターセプタは inbound（認証の直後）と outbound（先頭）の両方に同じインスタンスを登録する前提で、
 * inbound の SEND（{@code stompCommand=SEND}）と broker からの配信（{@code stompCommand} なし・
 * {@code simpMessageType=MESSAGE}）を見分ける。</p>
 */
@DisplayName("範囲外機能の STOMP 閉鎖インターセプタ（陣 A2）")
class ExtendedScopeStompClosureInterceptorTest {

    private static final String CLOSURE_KEY = "FEATURE_EXTENDED_SCOPE_ENABLED";
    private static final String VILLAGE = UUID.randomUUID().toString();
    private static final String MATCH = UUID.randomUUID().toString();

    private FeatureFlagService featureFlagService;
    private ExtendedScopeStompClosureInterceptor interceptor;
    private ExtendedScopeStompClosureInterceptor outbound;
    private final MessageChannel channel = mock(MessageChannel.class);

    @BeforeEach
    void setUp() {
        featureFlagService = mock(FeatureFlagService.class);
        interceptor = new ExtendedScopeStompClosureInterceptor(featureFlagService);
        outbound = interceptor.forOutbound();
    }

    private void closure(boolean enabled) {
        given(featureFlagService.isEnabled(CLOSURE_KEY)).willReturn(enabled);
    }

    private static Message<byte[]> inbound(StompCommand command, String destination) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(command);
        accessor.setSessionId("s1");
        if (destination != null) {
            accessor.setDestination(destination);
        }
        if (command == StompCommand.SUBSCRIBE || command == StompCommand.UNSUBSCRIBE) {
            accessor.setSubscriptionId("sub-1");
        }
        accessor.setLeaveMutable(true);
        return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }

    /** SimpleBroker が clientOutboundChannel へ流す配信（stompCommand なし・simpMessageType=MESSAGE）。 */
    private static Message<byte[]> brokerDelivery(String destination) {
        SimpMessageHeaderAccessor accessor = SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE);
        accessor.setSessionId("s1");
        accessor.setSubscriptionId("sub-1");
        accessor.setDestination(destination);
        accessor.setLeaveMutable(true);
        return MessageBuilder.createMessage("{}".getBytes(), accessor.getMessageHeaders());
    }

    // ─── AC6: 範囲外 5 系統の SUBSCRIBE ─────────────────────────────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "/topic/corkboard/42",
            "/topic/matches/MATCH/live",
            "/topic/teams/7/emergency-closures/9/confirmations",
            "/topic/signage/5/update",
            "/topic/signage/5/emergency",
            "/topic/villages/VILLAGE/lobby/presence"})
    @DisplayName("(AC6) 閉鎖OFF: 範囲外宛先の SUBSCRIBE は FEATURE_DISABLED で拒否")
    void 閉鎖OFFで範囲外のSUBSCRIBEを拒否(String template) {
        closure(false);
        String destination = template.replace("MATCH", MATCH).replace("VILLAGE", VILLAGE);

        StompRejectedException rejected = catchThrowableOfType(StompRejectedException.class,
                () -> interceptor.preSend(inbound(StompCommand.SUBSCRIBE, destination), channel));

        assertThat(rejected).as("%s の購読は閉鎖で拒否される", destination).isNotNull();
        assertThat(rejected.getErrorCode()).isEqualTo(StompErrorCode.FEATURE_DISABLED);
        assertThat(rejected.getMessage()).as("ERROR フレームの message ヘッダ（人間向け文言）").isNotBlank();
        verify(featureFlagService, atLeastOnce()).isEnabled(CLOSURE_KEY);
    }

    // ─── AC7: 村ロビー在席の SEND ─────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"join", "heartbeat", "leave"})
    @DisplayName("(AC7) 閉鎖OFF: /app/villages/{id}/lobby/presence/{join|heartbeat|leave} の SEND は FEATURE_DISABLED で拒否")
    void 閉鎖OFFで村ロビーのSENDを拒否(String action) {
        closure(false);
        String destination = "/app/villages/" + VILLAGE + "/lobby/presence/" + action;

        StompRejectedException rejected = catchThrowableOfType(StompRejectedException.class,
                () -> interceptor.preSend(inbound(StompCommand.SEND, destination), channel));

        assertThat(rejected).as("%s の SEND は閉鎖で拒否される", destination).isNotNull();
        assertThat(rejected.getErrorCode()).isEqualTo(StompErrorCode.FEATURE_DISABLED);
    }

    // ─── AC9: 既存購読への配信の破棄 ───────────────────────────────

    @Test
    @DisplayName("(AC9) 閉鎖OFF: 範囲外宛先への配信（broker → client）は破棄（null）")
    void 閉鎖OFFで範囲外への配信は破棄() {
        closure(false);

        assertThat(outbound.preSend(brokerDelivery("/topic/corkboard/42"), channel)).isNull();
        assertThat(outbound.preSend(brokerDelivery("/topic/villages/" + VILLAGE + "/lobby/presence"), channel))
                .isNull();
        assertThat(outbound.preSend(brokerDelivery("/topic/matches/" + MATCH + "/live"), channel)).isNull();
    }

    @Test
    @DisplayName("(AC9) outbound に購読 ID なしの MESSAGE が来ても例外を投げず、範囲外宛先なら破棄する")
    void outboundは購読IDなしでも例外を投げず破棄() {
        closure(false);
        SimpMessageHeaderAccessor accessor = SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE);
        accessor.setSessionId("s1");
        accessor.setDestination("/topic/corkboard/42");
        accessor.setLeaveMutable(true);
        Message<byte[]> noSubscriptionId = MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());

        assertThat(outbound.preSend(noSubscriptionId, channel)).isNull();
        // 対照: 同じフレームを inbound に流せば SEND として拒否される（向きはチャンネルで決まる）
        assertThat(catchThrowableOfType(StompRejectedException.class,
                () -> interceptor.preSend(noSubscriptionId, channel))).isNotNull();
        assertThat(interceptor.direction()).isEqualTo(ExtendedScopeStompClosureInterceptor.Direction.INBOUND);
        assertThat(outbound.direction()).isEqualTo(ExtendedScopeStompClosureInterceptor.Direction.OUTBOUND);
    }

    @Test
    @DisplayName("(AC9 対照) 閉鎖ON: 範囲外宛先への配信・購読・送信はそのまま通す")
    void 閉鎖ONなら範囲外も通す() {
        closure(true);
        Message<byte[]> delivery = brokerDelivery("/topic/corkboard/42");
        Message<byte[]> subscribe = inbound(StompCommand.SUBSCRIBE, "/topic/signage/5/update");
        Message<byte[]> send = inbound(StompCommand.SEND, "/app/villages/" + VILLAGE + "/lobby/presence/join");

        assertThat(outbound.preSend(delivery, channel)).isSameAs(delivery);
        assertThat(interceptor.preSend(subscribe, channel)).isSameAs(subscribe);
        assertThat(interceptor.preSend(send, channel)).isSameAs(send);
    }

    // ─── AC8: 範囲内は従来どおり・isEnabled を呼ばない ───────────────────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/topic/channels/12", "/user/queue/notifications", "/queue/notifications",
            "/topic/teams/7/emergency-closures/9"})
    @DisplayName("(AC8) 範囲内宛先（と範囲外パターンの途中までの宛先）の SUBSCRIBE・配信は閉鎖OFFでも通し、isEnabled を呼ばない")
    void 範囲内宛先は通しisEnabledを呼ばない(String destination) {
        Message<byte[]> subscribe = inbound(StompCommand.SUBSCRIBE, destination);
        Message<byte[]> delivery = brokerDelivery(destination);

        assertThat(interceptor.preSend(subscribe, channel)).isSameAs(subscribe);
        assertThat(outbound.preSend(delivery, channel)).isSameAs(delivery);
        verifyNoInteractions(featureFlagService);
    }

    @Test
    @DisplayName("(AC8) 範囲内の @MessageMapping 宛先（/app/chat.send）の SEND は通し、isEnabled を呼ばない")
    void 範囲内のSENDは通す() {
        Message<byte[]> send = inbound(StompCommand.SEND, "/app/chat.send");

        assertThat(interceptor.preSend(send, channel)).isSameAs(send);
        verifyNoInteractions(featureFlagService);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = StompCommand.class, names = {"CONNECT", "STOMP", "UNSUBSCRIBE", "DISCONNECT"})
    @DisplayName("CONNECT・UNSUBSCRIBE・DISCONNECT は閉鎖OFFでも通し、isEnabled を呼ばない（購読解除・切断を妨げない）")
    void 接続系と購読解除は通す(StompCommand command) {
        String destination = command == StompCommand.UNSUBSCRIBE ? "/topic/corkboard/42" : null;
        Message<byte[]> frame = inbound(command, destination);

        assertThat(interceptor.preSend(frame, channel)).isSameAs(frame);
        verifyNoInteractions(featureFlagService);
    }
}
