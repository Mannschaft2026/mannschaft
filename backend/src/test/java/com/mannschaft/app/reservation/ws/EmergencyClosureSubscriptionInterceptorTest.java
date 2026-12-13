package com.mannschaft.app.reservation.ws;

import com.mannschaft.app.common.ScopeContentAccessGate;
import org.junit.jupiter.api.BeforeEach;
import com.mannschaft.app.common.AccessControlService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessagingException;
import com.mannschaft.app.common.websocket.StompErrorCode;
import com.mannschaft.app.common.websocket.StompRejectedException;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * F03.4+ {@link EmergencyClosureSubscriptionInterceptor} の購読認可 UT（純 UT）。
 *
 * <p>検証観点:</p>
 * <ul>
 *   <li>確認状況トピックの SUBSCRIBE で当該チーム ADMIN（{@code isAdminOrAbove=true}）→ 許可。</li>
 *   <li>確認状況トピックの SUBSCRIBE で当該チーム DEPUTY_ADMIN（{@code isAdminOrAbove=true}）→ 許可。</li>
 *   <li>非 ADMIN/DEPUTY（{@code isAdminOrAbove=false}）→ 拒否。他チーム管理者は teamId 違いで isAdminOrAbove=false に委譲され拒否（IDOR 遮断）。</li>
 *   <li>未認証（session userId=null）→ isAdminOrAbove を呼ばずに拒否（チーム管理者専用）。</li>
 *   <li>確認状況トピック以外（chat/lobby/match live）→ 素通し（isAdminOrAbove を呼ばない）。</li>
 *   <li>臨時休業の名前空間に入るのに確認状況の厳密形に一致しない宛先（confirm・非数値 ID・ワイルドカード）→ INVALID_DESTINATION で拒否（多重防御）。</li>
 *   <li>SUBSCRIBE 以外のコマンド（CONNECT/SEND）→ 素通し。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("EmergencyClosureSubscriptionInterceptor 購読認可 UT (F03.4+)")
class EmergencyClosureSubscriptionInterceptorTest {

    private static final long TEAM_ID = 7L;
    private static final long OTHER_TEAM_ID = 99L;
    private static final long CLOSURE_ID = 12345L;
    private static final long ADMIN_USER_ID = 42L;
    private static final long DEPUTY_USER_ID = 55L;
    private static final long MEMBER_USER_ID = 77L;

    private static final String CONFIRMATIONS_DESTINATION =
            "/topic/teams/" + TEAM_ID + "/emergency-closures/" + CLOSURE_ID + "/confirmations";

    @Mock
    private AccessControlService accessControlService;

    @Mock
    private ScopeContentAccessGate scopeContentAccessGate;

    private EmergencyClosureSubscriptionInterceptor interceptor;

    @BeforeEach
    void setUpInterceptor() {
        // CMP-261124-0159 PR-WS: 判定は送出ガード・再認可と共有する EmergencyClosureStompAccess に置く
        interceptor = new EmergencyClosureSubscriptionInterceptor(
                new EmergencyClosureStompAccess(accessControlService, scopeContentAccessGate));
    }

    @Mock
    private MessageChannel channel;

    // ─────────────────────────────────────────────
    // ヘルパー
    // ─────────────────────────────────────────────

    /** SUBSCRIBE フレームのメッセージを組み立てる（session 属性に userId をセット可能）。 */
    private Message<byte[]> subscribeMessage(String destination, Long sessionUserId) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(StompCommand.SUBSCRIBE);
        accessor.setDestination(destination);
        Map<String, Object> sessionAttributes = new HashMap<>();
        if (sessionUserId != null) {
            sessionAttributes.put("userId", sessionUserId);
        }
        accessor.setSessionAttributes(sessionAttributes);
        return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }

    private Message<byte[]> message(StompCommand command, String destination) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(command);
        if (destination != null) {
            accessor.setDestination(destination);
        }
        accessor.setSessionAttributes(new HashMap<>());
        return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }

    // ─────────────────────────────────────────────
    // 購読認可（isAdminOrAbove 委譲）
    // ─────────────────────────────────────────────

    @Test
    @DisplayName("当該チーム ADMIN → 購読許可（メッセージはそのまま通過）")
    void 当該チームADMINで許可() {
        when(accessControlService.isAdminOrAbove(eq(ADMIN_USER_ID), eq(TEAM_ID), eq("TEAM"))).thenReturn(true);
        Message<byte[]> msg = subscribeMessage(CONFIRMATIONS_DESTINATION, ADMIN_USER_ID);

        Message<?> result = interceptor.preSend(msg, channel);

        assertThat(result).isSameAs(msg);
        verify(accessControlService).isAdminOrAbove(ADMIN_USER_ID, TEAM_ID, "TEAM");
    }

    @Test
    @DisplayName("当該チーム DEPUTY_ADMIN → 購読許可（予約一覧 canManage と権限基準統一）")
    void 当該チームDEPUTY_ADMINで許可() {
        when(accessControlService.isAdminOrAbove(eq(DEPUTY_USER_ID), eq(TEAM_ID), eq("TEAM"))).thenReturn(true);
        Message<byte[]> msg = subscribeMessage(CONFIRMATIONS_DESTINATION, DEPUTY_USER_ID);

        Message<?> result = interceptor.preSend(msg, channel);

        assertThat(result).isSameAs(msg);
        verify(accessControlService).isAdminOrAbove(DEPUTY_USER_ID, TEAM_ID, "TEAM");
    }

    @Test
    @DisplayName("MEMBER（isAdminOrAbove=false）→ 購読拒否（MessagingException）")
    void MEMBERで拒否() {
        when(accessControlService.isAdminOrAbove(eq(MEMBER_USER_ID), eq(TEAM_ID), eq("TEAM"))).thenReturn(false);
        Message<byte[]> msg = subscribeMessage(CONFIRMATIONS_DESTINATION, MEMBER_USER_ID);

        assertThatThrownBy(() -> interceptor.preSend(msg, channel))
                .isInstanceOf(MessagingException.class);
        verify(accessControlService).isAdminOrAbove(MEMBER_USER_ID, TEAM_ID, "TEAM");
    }

    @Test
    @DisplayName("他チーム ADMIN が別チームの closure を購読 → isAdminOrAbove(他teamId)=false に委譲され拒否（IDOR 遮断）")
    void 他チームADMINは別チームで拒否() {
        String otherDest = "/topic/teams/" + OTHER_TEAM_ID + "/emergency-closures/" + CLOSURE_ID + "/confirmations";
        // 操作者は TEAM_ID の ADMIN だが、購読先は OTHER_TEAM_ID。OTHER_TEAM_ID に対しては isAdminOrAbove=false。
        when(accessControlService.isAdminOrAbove(eq(ADMIN_USER_ID), eq(OTHER_TEAM_ID), eq("TEAM"))).thenReturn(false);
        Message<byte[]> msg = subscribeMessage(otherDest, ADMIN_USER_ID);

        assertThatThrownBy(() -> interceptor.preSend(msg, channel))
                .isInstanceOf(MessagingException.class);
        verify(accessControlService).isAdminOrAbove(ADMIN_USER_ID, OTHER_TEAM_ID, "TEAM");
    }

    @Test
    @DisplayName("未認証（userId=null）→ isAdmin を呼ばずに購読拒否（チーム管理者専用）")
    void 未認証で拒否() {
        Message<byte[]> msg = subscribeMessage(CONFIRMATIONS_DESTINATION, null);

        assertThatThrownBy(() -> interceptor.preSend(msg, channel))
                .isInstanceOf(MessagingException.class);
        verifyNoInteractions(accessControlService);
    }

    // ─────────────────────────────────────────────
    // 宛先判定（確認状況トピック以外は素通し＝既存topic非破壊）
    // ─────────────────────────────────────────────

    @Test
    @DisplayName("chat トピックの SUBSCRIBE → 素通し（isAdmin を呼ばない）")
    void chat宛先は素通し() {
        Message<byte[]> msg = subscribeMessage("/topic/chat/channels/123", ADMIN_USER_ID);

        Message<?> result = interceptor.preSend(msg, channel);

        assertThat(result).isSameAs(msg);
        verifyNoInteractions(accessControlService);
    }

    @Test
    @DisplayName("match live トピックの SUBSCRIBE → 素通し（他インターセプタの管轄・isAdmin を呼ばない）")
    void matchLive宛先は素通し() {
        Message<byte[]> msg = subscribeMessage(
                "/topic/matches/01890000-0000-7000-8000-000000000001/live", ADMIN_USER_ID);

        Message<?> result = interceptor.preSend(msg, channel);

        assertThat(result).isSameAs(msg);
        verifyNoInteractions(accessControlService);
    }

    @Test
    @DisplayName("emergency-closures 配下でも confirmations 以外（confirm 等）の宛先は INVALID_DESTINATION で拒否（多重防御）")
    void confirmations以外は拒否() {
        Message<byte[]> msg = subscribeMessage(
                "/topic/teams/" + TEAM_ID + "/emergency-closures/" + CLOSURE_ID + "/confirm", ADMIN_USER_ID);

        assertThatThrownBy(() -> interceptor.preSend(msg, channel))
                .isInstanceOfSatisfying(StompRejectedException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(StompErrorCode.INVALID_DESTINATION));
        verifyNoInteractions(accessControlService);
    }

    @Test
    @DisplayName("teamId が数値でない confirmations 宛先 → INVALID_DESTINATION で拒否（isAdmin を呼ばない）")
    void 非数値teamIdは拒否() {
        Message<byte[]> msg = subscribeMessage(
                "/topic/teams/abc/emergency-closures/" + CLOSURE_ID + "/confirmations", ADMIN_USER_ID);

        assertThatThrownBy(() -> interceptor.preSend(msg, channel))
                .isInstanceOfSatisfying(StompRejectedException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(StompErrorCode.INVALID_DESTINATION));
        verifyNoInteractions(accessControlService);
    }

    @Test
    @DisplayName("closureId が数値でない confirmations 宛先 → INVALID_DESTINATION で拒否（isAdmin を呼ばない）")
    void 非数値closureIdは拒否() {
        Message<byte[]> msg = subscribeMessage(
                "/topic/teams/" + TEAM_ID + "/emergency-closures/xyz/confirmations", ADMIN_USER_ID);

        assertThatThrownBy(() -> interceptor.preSend(msg, channel))
                .isInstanceOfSatisfying(StompRejectedException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(StompErrorCode.INVALID_DESTINATION));
        verifyNoInteractions(accessControlService);
    }

    // ─────────────────────────────────────────────
    // コマンド判定（SUBSCRIBE 以外は素通し）
    // ─────────────────────────────────────────────

    @Test
    @DisplayName("CONNECT コマンド → 素通し（isAdmin を呼ばない）")
    void CONNECTは素通し() {
        Message<byte[]> msg = message(StompCommand.CONNECT, null);

        Message<?> result = interceptor.preSend(msg, channel);

        assertThat(result).isSameAs(msg);
        verifyNoInteractions(accessControlService);
    }

    @Test
    @DisplayName("SEND コマンド（確認状況宛先でも）→ 素通し（購読のみ認可対象）")
    void SENDは素通し() {
        Message<byte[]> msg = message(StompCommand.SEND, CONFIRMATIONS_DESTINATION);

        Message<?> result = interceptor.preSend(msg, channel);

        assertThat(result).isSameAs(msg);
        verify(accessControlService, never()).isAdminOrAbove(anyLong(), anyLong(), any());
    }

    @Test
    @DisplayName("destination が null の SUBSCRIBE → 素通し（NPE 回避）")
    void destinationなしSUBSCRIBEは素通し() {
        Message<byte[]> msg = subscribeMessage(null, ADMIN_USER_ID);

        assertThatCode(() -> interceptor.preSend(msg, channel)).doesNotThrowAnyException();
        verifyNoInteractions(accessControlService);
    }

    @Test
    @DisplayName("ワイルドカード宛先 /topic/teams/*/emergency-closures/*/confirmations 等は INVALID_DESTINATION で拒否（isAdmin を呼ばない）")
    void ワイルドカードは拒否() {
        for (String destination : new String[] {
                "/topic/teams/*/emergency-closures/*/confirmations",
                "/topic/teams/" + TEAM_ID + "/emergency-closures/**",
                "/topic/teams/**/emergency-closures"}) {
            Message<byte[]> msg = subscribeMessage(destination, ADMIN_USER_ID);

            assertThatThrownBy(() -> interceptor.preSend(msg, channel))
                    .as(destination)
                    .isInstanceOfSatisfying(StompRejectedException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo(StompErrorCode.INVALID_DESTINATION));
        }
        verifyNoInteractions(accessControlService);
    }

    @Test
    @DisplayName("臨時休業の名前空間外の teams 配下（将来の別トピック）は素通し（isAdmin を呼ばない）")
    void 臨時休業名前空間外のteams配下は素通し() {
        Message<byte[]> msg = subscribeMessage("/topic/teams/" + TEAM_ID + "/other", ADMIN_USER_ID);

        Message<?> result = interceptor.preSend(msg, channel);

        assertThat(result).isSameAs(msg);
        verifyNoInteractions(accessControlService);
    }
}
