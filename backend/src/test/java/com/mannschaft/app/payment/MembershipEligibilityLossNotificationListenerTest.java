package com.mannschaft.app.payment;

import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationDeliveryRequest;
import com.mannschaft.app.notification.service.NotificationDeliveryResult;
import com.mannschaft.app.notification.service.NotificationDeliveryRunner;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.event.MembershipEligibilityLossNotificationEvent;
import com.mannschaft.app.payment.event.MembershipEligibilityLossNotificationListener;
import com.mannschaft.app.role.service.RoleService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.context.MessageSource;
import org.springframework.scheduling.annotation.Async;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.lang.reflect.Method;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * CMP-261203-1520 AC10（通知の宛先と文面）: {@link MembershipEligibilityLossNotificationListener} の単体テスト。
 *
 * <p>宛先は払い手・受益者（別人なら両方）・スコープ ADMIN。同じ人は 1 通だけ（個人向け文面を優先）。
 * 管理者向けは別キー（{@code notification.membership.eligibility_lost.admin.*}）の文面を使う。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("MembershipEligibilityLossNotificationListener 単体テスト（CMP-261203-1520・AC10）")
class MembershipEligibilityLossNotificationListenerTest {

    private static final UUID SUBSCRIPTION_ID = UUID.fromString("00000000-0000-0000-0000-0000000000cc");
    private static final Long BENEFICIARY = 4002L;
    private static final Long PAYER = 4001L;
    private static final Long ADMIN_1 = 5001L;
    private static final Long ADMIN_2 = 5002L;
    private static final Long SCOPE_ID = 30L;

    @Mock private NotificationDeliveryRunner notificationDeliveryRunner;
    @Mock private RoleService roleService;
    @Mock private UserLocaleCache userLocaleCache;
    @Mock private MessageSource messageSource;

    @InjectMocks
    private MembershipEligibilityLossNotificationListener listener;

    private static MembershipEligibilityLossNotificationEvent event(ScopeKind kind, Long payer, Long beneficiary) {
        return new MembershipEligibilityLossNotificationEvent(
                SUBSCRIPTION_ID, beneficiary, payer, kind, SCOPE_ID, LocalDate.of(2026, 12, 31));
    }

    private void givenInfrastructure() {
        given(userLocaleCache.getLocales(any())).willReturn(Map.of());
        // 既定メッセージ（第 3 引数）をそのまま返し、どのキーで引いたかは別途検証する。
        given(messageSource.getMessage(anyString(), any(), anyString(), any(Locale.class)))
                .willAnswer(inv -> inv.getArgument(2));
        given(notificationDeliveryRunner.sendOne(any())).willReturn(NotificationDeliveryResult.DELIVERED);
    }

    private List<NotificationDeliveryRequest> delivered() {
        ArgumentCaptor<NotificationDeliveryRequest> captor = ArgumentCaptor.forClass(NotificationDeliveryRequest.class);
        verify(notificationDeliveryRunner, atLeastOnce()).sendOne(captor.capture());
        return captor.getAllValues();
    }

    @Test
    @DisplayName("AC10: 払い手・受益者（別人）・スコープ ADMIN の全員へ、同じ人は 1 通だけ配送する")
    void 払い手と受益者と管理者へ配送する() {
        givenInfrastructure();
        // ADMIN_1 は払い手を兼ねる（個人向けを優先して 1 通だけ）。
        given(roleService.getAdminUserIdsByTeamId(SCOPE_ID)).willReturn(List.of(ADMIN_1, PAYER, ADMIN_2));

        listener.onMembershipEligibilityLossNotification(event(ScopeKind.TEAM, PAYER, BENEFICIARY));

        List<NotificationDeliveryRequest> requests = delivered();
        assertThat(requests).extracting(NotificationDeliveryRequest::recipientUserId)
                .containsExactlyInAnyOrder(PAYER, BENEFICIARY, ADMIN_1, ADMIN_2);
        assertThat(requests).allSatisfy(request -> {
            assertThat(request.notificationType()).isEqualTo("MEMBERSHIP_ELIGIBILITY_LOST");
            assertThat(request.scopeType()).isEqualTo(NotificationScopeType.TEAM);
            assertThat(request.scopeId()).isEqualTo(SCOPE_ID);
            assertThat(request.body()).contains("2026-12-31");
        });
    }

    @Test
    @DisplayName("AC10: 個人向け（払い手・受益者）と管理者向けは別の訳キーで文面を引く")
    void 宛先ごとに訳キーを分ける() {
        givenInfrastructure();
        given(roleService.getAdminUserIdsByTeamId(SCOPE_ID)).willReturn(List.of(ADMIN_1));

        listener.onMembershipEligibilityLossNotification(event(ScopeKind.TEAM, PAYER, BENEFICIARY));

        verify(messageSource, atLeastOnce()).getMessage(
                eq("notification.membership.eligibility_lost.title"), any(), anyString(), any(Locale.class));
        verify(messageSource, atLeastOnce()).getMessage(
                eq("notification.membership.eligibility_lost.body"), any(), anyString(), any(Locale.class));
        verify(messageSource, atLeastOnce()).getMessage(
                eq("notification.membership.eligibility_lost.admin.title"), any(), anyString(), any(Locale.class));
        verify(messageSource, atLeastOnce()).getMessage(
                eq("notification.membership.eligibility_lost.admin.body"), any(), anyString(), any(Locale.class));
        // 管理者 1 名ぶんの管理者向け文面が 1 回、個人向けが払い手・受益者の 2 回。
        verify(messageSource, times(2)).getMessage(
                eq("notification.membership.eligibility_lost.title"), any(), anyString(), any(Locale.class));
        verify(messageSource, times(1)).getMessage(
                eq("notification.membership.eligibility_lost.admin.title"), any(), anyString(), any(Locale.class));
    }

    @Test
    @DisplayName("AC10: 払い手＝受益者なら本人へ 1 通。ORG スコープは組織の管理者を引き、ORGANIZATION へ綴り変換する")
    void 払い手と受益者が同一ならORG管理者を引く() {
        givenInfrastructure();
        given(roleService.getAdminUserIdsByOrganizationId(SCOPE_ID)).willReturn(List.of(ADMIN_1));

        listener.onMembershipEligibilityLossNotification(event(ScopeKind.ORG, BENEFICIARY, BENEFICIARY));

        List<NotificationDeliveryRequest> requests = delivered();
        assertThat(requests).extracting(NotificationDeliveryRequest::recipientUserId)
                .containsExactlyInAnyOrder(BENEFICIARY, ADMIN_1);
        assertThat(requests).allSatisfy(request ->
                assertThat(request.scopeType()).isEqualTo(NotificationScopeType.ORGANIZATION));
        verify(roleService, never()).getAdminUserIdsByTeamId(any());
    }

    @Test
    @DisplayName("管理者の解決に失敗しても、払い手・受益者への配送は止めない")
    void 管理者解決の失敗は個人向けを止めない() {
        givenInfrastructure();
        given(roleService.getAdminUserIdsByTeamId(SCOPE_ID)).willThrow(new IllegalStateException("role 障害"));

        listener.onMembershipEligibilityLossNotification(event(ScopeKind.TEAM, PAYER, BENEFICIARY));

        assertThat(delivered()).extracting(NotificationDeliveryRequest::recipientUserId)
                .containsExactlyInAnyOrder(PAYER, BENEFICIARY);
    }

    @Test
    @DisplayName("1 人への配送失敗は他の宛先を止めず、呼び出し元へ伝播しない")
    void 配送失敗は他の宛先を止めない() {
        givenInfrastructure();
        given(roleService.getAdminUserIdsByTeamId(SCOPE_ID)).willReturn(List.of(ADMIN_1));
        willThrow(new IllegalStateException("通知基盤障害"))
                .given(notificationDeliveryRunner)
                .sendOne(org.mockito.ArgumentMatchers.argThat(r -> r != null && PAYER.equals(r.recipientUserId())));

        assertThatCode(() -> listener.onMembershipEligibilityLossNotification(
                event(ScopeKind.TEAM, PAYER, BENEFICIARY))).doesNotThrowAnyException();

        verify(notificationDeliveryRunner, times(3)).sendOne(any());
    }

    @Test
    @DisplayName("契約: AFTER_COMMIT かつ event-pool で非同期に発火する")
    void コミット後に非同期で発火する() throws NoSuchMethodException {
        Method method = MembershipEligibilityLossNotificationListener.class.getMethod(
                "onMembershipEligibilityLossNotification", MembershipEligibilityLossNotificationEvent.class);

        assertThat(method.getAnnotation(TransactionalEventListener.class)).isNotNull();
        assertThat(method.getAnnotation(TransactionalEventListener.class).phase())
                .isEqualTo(TransactionPhase.AFTER_COMMIT);
        assertThat(method.getAnnotation(Async.class)).isNotNull();
        assertThat(method.getAnnotation(Async.class).value()).isEqualTo("event-pool");
    }
}
