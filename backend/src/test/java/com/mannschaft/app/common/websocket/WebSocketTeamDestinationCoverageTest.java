package com.mannschaft.app.common.websocket;

import com.mannschaft.app.chat.ws.ChatChannelStompAccess;
import com.mannschaft.app.chat.ws.ChatChannelSubscriptionInterceptor;
import com.mannschaft.app.common.architecture.ArchUnitTestTag;
import com.mannschaft.app.common.architecture.ProductionClasses;
import com.mannschaft.app.config.WebSocketConfig;
import com.mannschaft.app.corkboard.ws.CorkboardStompAccess;
import com.mannschaft.app.corkboard.ws.CorkboardSubscriptionInterceptor;
import com.mannschaft.app.match.live.MatchLiveStompAccess;
import com.mannschaft.app.match.live.MatchLiveSubscriptionInterceptor;
import com.mannschaft.app.reservation.ws.EmergencyClosureStompAccess;
import com.mannschaft.app.reservation.ws.EmergencyClosureSubscriptionInterceptor;
import com.mannschaft.app.support.test.websocket.TestStompRevocationDelayHook;
import com.mannschaft.app.websocket.access.StompRevocationDelayHook;
import com.mannschaft.app.websocket.access.StompSubscriptionLedger;
import com.mannschaft.app.websocket.access.TeamContentOutboundGuardInterceptor;
import com.tngtech.archunit.core.domain.JavaClass;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Profile;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WebSocket のチームに帰属しうる宛先の網羅番人（CMP-261124-0159 PR-WS・F00 §20.5.5）。
 *
 * <ul>
 *   <li>購読してよい宛先（{@link StompDestinationPolicyInterceptor#SUBSCRIBABLE_DESTINATIONS}）は、チームに帰属しうるもの
 *       ならちょうど 1 つの受信資格の判定器（{@link StompDestinationAuthorizer}）に受け持たれ、帰属しないものは理由つきの
 *       除外表に載っている（新しい宛先を足したら、どちらかに入れないと赤）。</li>
 *   <li>判定器の実装は本番に下表の 4 つだけ（足したら本表と F00 §20.5.5 を更新する）。</li>
 *   <li>{@link WebSocketConfig} が各購読認可・購読台帳・送出ガードを持つ（登録漏れで赤）。</li>
 *   <li>試験用の再認可遅延フック（{@link StompRevocationDelayHook}）の実装は本番のソースに無く、試験用の実装は
 *       {@code test} プロファイル限定。</li>
 * </ul>
 */
@Tag(ArchUnitTestTag.ARCHUNIT)
@DisplayName("PR-WS WebSocket のチーム帰属宛先の網羅番人")
class WebSocketTeamDestinationCoverageTest {

    /** 判定器（handles は宛先の形だけを見るため依存は不要）。 */
    private static final List<StompDestinationAuthorizer> AUTHORIZERS = List.of(
            new ChatChannelStompAccess(null),
            new CorkboardStompAccess(null, null, null),
            new MatchLiveStompAccess(null, null, null),
            new EmergencyClosureStompAccess(null));

    /** チームに帰属しない宛先と、その守り方。 */
    private static final Map<String, String> NOT_TEAM_BOUND = Map.of(
            "/topic/villages/{uuid}/lobby/presence", "VILLAGE スコープ（チームに帰属しない）",
            "/topic/signage/{id}/emergency", "サイネージは SignageDeliveryInterceptor が配送ごとに DB で照合（AC-0159-26b）",
            "/topic/signage/{id}/update", "サイネージは SignageDeliveryInterceptor が配送ごとに DB で照合（AC-0159-26b）",
            "/user/queue/chat-unread", "本人専用の空通知。team識別子を含まず、配送時にChatUnreadLocalDelivery/ChatUnreadNotificationListenerが現在の参加行・閲覧ACLを照合（F04.2）",
            "/user/queue/notifications", "本人宛て。送り元が非公開チームの通知は作成時点で宛先を絞る（F00 §20.5.4）",
            "/user/queue/errors", "メンテナンス中に送信を止めたことを送信元のセッションだけへ知らせる（チームの中身を含まない）");

    @Test
    @DisplayName("購読してよい宛先は、判定器ちょうど 1 つに受け持たれるか、理由つきで除外されている")
    void 宛先の網羅() {
        for (StompDestinationPolicyInterceptor.SubscribableDestination destination
                : StompDestinationPolicyInterceptor.SUBSCRIBABLE_DESTINATIONS) {
            String template = destination.template();
            String sample = template.replace(StompDestinationPolicyInterceptor.ID_PLACEHOLDER, "12")
                    .replace(StompDestinationPolicyInterceptor.UUID_PLACEHOLDER, "0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b");
            long handlers = AUTHORIZERS.stream().filter(a -> a.handles(sample)).count();
            if (NOT_TEAM_BOUND.containsKey(template)) {
                assertThat(handlers).as("除外した宛先は判定器が受け持たない: %s", template).isZero();
            } else {
                assertThat(handlers).as("チームに帰属しうる宛先は判定器ちょうど 1 つ: %s", template).isEqualTo(1);
            }
        }
        Set<String> templates = StompDestinationPolicyInterceptor.SUBSCRIBABLE_DESTINATIONS.stream()
                .map(StompDestinationPolicyInterceptor.SubscribableDestination::template).collect(Collectors.toSet());
        assertThat(templates).as("除外表に死んだ行が無い").containsAll(NOT_TEAM_BOUND.keySet());
    }

    @Test
    @DisplayName("判定器の本番実装は表の 4 つだけ")
    void 判定器の実装() {
        Set<String> implementations = java.util.stream.StreamSupport.stream(ProductionClasses.get().spliterator(), false)
                .filter(c -> !c.isInterface() && c.isAssignableTo(StompDestinationAuthorizer.class))
                .map(JavaClass::getName).collect(Collectors.toSet());
        assertThat(implementations).containsExactlyInAnyOrderElementsOf(
                AUTHORIZERS.stream().map(a -> a.getClass().getName()).toList());
    }

    @Test
    @DisplayName("WebSocketConfig が各購読認可・購読台帳・送出ガードを持つ")
    void 登録漏れが無い() {
        Set<Class<?>> fieldTypes = Arrays.stream(WebSocketConfig.class.getDeclaredFields())
                .map(Field::getType).collect(Collectors.toSet());
        assertThat(fieldTypes).contains(
                ChatChannelSubscriptionInterceptor.class,
                CorkboardSubscriptionInterceptor.class,
                MatchLiveSubscriptionInterceptor.class,
                EmergencyClosureSubscriptionInterceptor.class,
                StompSubscriptionLedger.class,
                TeamContentOutboundGuardInterceptor.class);
    }

    @Test
    @DisplayName("試験用の再認可遅延フックは本番に無く、試験用の実装は test プロファイル限定")
    void 遅延フックは本番に入らない() {
        Set<String> productionHooks = java.util.stream.StreamSupport.stream(ProductionClasses.get().spliterator(), false)
                .filter(c -> !c.isInterface() && c.isAssignableTo(StompRevocationDelayHook.class))
                .map(JavaClass::getName).collect(Collectors.toSet());
        assertThat(productionHooks).isEmpty();
        Profile profile = TestStompRevocationDelayHook.class.getAnnotation(Profile.class);
        assertThat(profile).isNotNull();
        assertThat(profile.value()).containsExactly("test");
    }
}
