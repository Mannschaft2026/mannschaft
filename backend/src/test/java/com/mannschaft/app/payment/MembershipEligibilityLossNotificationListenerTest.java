package com.mannschaft.app.payment;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationDeliveryRequest;
import com.mannschaft.app.notification.service.NotificationDeliveryResult;
import com.mannschaft.app.notification.service.NotificationDeliveryRunner;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.event.MembershipEligibilityLossNotificationEvent;
import com.mannschaft.app.payment.event.MembershipEligibilityLossNotificationListener;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.team.service.TeamService;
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
import java.util.Optional;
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
    @Mock private TeamService teamService;
    @Mock private OrganizationService organizationService;
    @Mock private NameResolverService nameResolverService;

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
        // 既定: 存続中のチーム／組織。名前・slug・受益者の表示名を引ける。
        given(teamService.findTeamClosureSummaryIncludingDeleted(SCOPE_ID))
                .willReturn(Optional.of(new TeamService.TeamClosureSummary("桜FC", false)));
        given(teamService.getSlugsByIds(any())).willReturn(Map.of(SCOPE_ID, "sakura-fc"));
        given(organizationService.findOrganizationClosureSummaryIncludingDeleted(SCOPE_ID))
                .willReturn(Optional.of(new OrganizationService.OrganizationClosureSummary("北区協会", false)));
        given(organizationService.getSlugsByIds(any())).willReturn(Map.of(SCOPE_ID, "kita-assoc"));
        given(nameResolverService.resolveUserDisplayNames(any())).willReturn(Map.of(BENEFICIARY, "太郎"));
    }

    private String keyOf(String role, String cause, String part) {
        return "notification.membership.eligibility_lost." + role + "." + cause + "." + part;
    }

    private void verifyKeyUsed(String key, int times) {
        verify(messageSource, times(times)).getMessage(eq(key), any(), anyString(), any(Locale.class));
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
    @DisplayName("AC10/ALC-3: 受益者・払い手・管理者は役ごとの別キーで文面を引く（所属の終了がきっかけ）")
    void 宛先ごとに訳キーを分ける() {
        givenInfrastructure();
        given(roleService.getAdminUserIdsByTeamId(SCOPE_ID)).willReturn(List.of(ADMIN_1));

        listener.onMembershipEligibilityLossNotification(event(ScopeKind.TEAM, PAYER, BENEFICIARY));

        for (String part : List.of("title", "body")) {
            verifyKeyUsed(keyOf("beneficiary", "membership_ended", part), 1);
            verifyKeyUsed(keyOf("payer", "membership_ended", part), 1);
            verifyKeyUsed(keyOf("admin", "membership_ended", part), 1);
            verifyKeyUsed(keyOf("payer", "scope_ended", part), 0);
        }
    }

    @Test
    @DisplayName("ALC-3: 団体がアーカイブ済みなら scope_ended の文面（団体のアーカイブ・削除に伴い）を引く")
    void アーカイブ済みなら団体終了の文面() {
        givenInfrastructure();
        given(teamService.findTeamClosureSummaryIncludingDeleted(SCOPE_ID))
                .willReturn(Optional.of(new TeamService.TeamClosureSummary("桜FC", true)));
        given(roleService.getAdminUserIdsByTeamId(SCOPE_ID)).willReturn(List.of(ADMIN_1));

        listener.onMembershipEligibilityLossNotification(event(ScopeKind.TEAM, PAYER, BENEFICIARY));

        for (String role : List.of("beneficiary", "payer", "admin")) {
            verifyKeyUsed(keyOf(role, "scope_ended", "body"), 1);
            verifyKeyUsed(keyOf(role, "membership_ended", "body"), 0);
        }
        // D1: アーカイブ済みのチームは管理者でもメンバー管理が 403 になるため、管理者の遷移先は通知一覧（slug は引けても使わない）。
        assertThat(delivered()).filteredOn(r -> ADMIN_1.equals(r.recipientUserId()))
                .singleElement().satisfies(r -> assertThat(r.actionUrl()).isEqualTo("/notifications"));
        // 既定本文（訳が無いときの退避）も「所属の終了」と書かない。
        assertThat(delivered()).allSatisfy(r -> assertThat(r.body())
                .contains("団体のアーカイブ・削除に伴い").doesNotContain("所属の終了"));
    }

    @Test
    @DisplayName("D1: アーカイブ済みの組織でも、管理者の遷移先は通知一覧（組織のメンバー管理へ導かない）")
    void アーカイブ済み組織の管理者は通知一覧へ() {
        givenInfrastructure();
        given(organizationService.findOrganizationClosureSummaryIncludingDeleted(SCOPE_ID))
                .willReturn(Optional.of(new OrganizationService.OrganizationClosureSummary("北区協会", true)));
        given(roleService.getAdminUserIdsByOrganizationId(SCOPE_ID)).willReturn(List.of(ADMIN_1));

        listener.onMembershipEligibilityLossNotification(event(ScopeKind.ORG, PAYER, BENEFICIARY));

        assertThat(delivered()).filteredOn(r -> ADMIN_1.equals(r.recipientUserId()))
                .singleElement().satisfies(r -> assertThat(r.actionUrl()).isEqualTo("/notifications"));
    }

    @Test
    @DisplayName("S2: チーム削除（論理削除）がきっかけでも団体名が出る。scope_ended の文面で、管理者の遷移先は通知一覧へ退避する")
    void 削除済みでも団体名が出る() {
        givenInfrastructure();
        // 論理削除済み: 名前は引け、終了扱い。存続中の slug だけの getSlugsByIds は空。
        given(teamService.findTeamClosureSummaryIncludingDeleted(SCOPE_ID))
                .willReturn(Optional.of(new TeamService.TeamClosureSummary("桜FC", true)));
        given(teamService.getSlugsByIds(any())).willReturn(Map.of());
        given(roleService.getAdminUserIdsByTeamId(SCOPE_ID)).willReturn(List.of(ADMIN_1));

        listener.onMembershipEligibilityLossNotification(event(ScopeKind.TEAM, PAYER, BENEFICIARY));

        verifyKeyUsed(keyOf("admin", "scope_ended", "body"), 1);
        // 団体名は既定語（所属先）に落ちない。
        verifyKeyUsed("notification.membership.eligibility_lost.scope_unknown", 0);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(messageSource).getMessage(eq(keyOf("payer", "scope_ended", "body")), args.capture(),
                anyString(), any(Locale.class));
        assertThat(args.getValue()).containsExactly("太郎", "桜FC", "2026-12-31");
        NotificationDeliveryRequest admin = delivered().stream()
                .filter(r -> ADMIN_1.equals(r.recipientUserId())).findFirst().orElseThrow();
        assertThat(admin.actionUrl()).isEqualTo("/notifications");
    }

    @Test
    @DisplayName("S2: 行そのものが無い（物理削除）ときだけ団体名は既定語。scope_ended")
    void 行が無ければ既定語() {
        givenInfrastructure();
        given(teamService.findTeamClosureSummaryIncludingDeleted(SCOPE_ID)).willReturn(Optional.empty());
        given(teamService.getSlugsByIds(any())).willReturn(Map.of());
        given(roleService.getAdminUserIdsByTeamId(SCOPE_ID)).willReturn(List.of(ADMIN_1));

        listener.onMembershipEligibilityLossNotification(event(ScopeKind.TEAM, PAYER, BENEFICIARY));

        verifyKeyUsed(keyOf("admin", "scope_ended", "body"), 1);
        verifyKeyUsed("notification.membership.eligibility_lost.scope_unknown", 3);
    }

    @Test
    @DisplayName("S1: 払い手でない受益者（保護者払いの子）の遷移先は通知一覧。払い手は継続課金一覧")
    void 払い手でない受益者は通知一覧へ() {
        givenInfrastructure();
        given(roleService.getAdminUserIdsByTeamId(SCOPE_ID)).willReturn(List.of());

        listener.onMembershipEligibilityLossNotification(event(ScopeKind.TEAM, PAYER, BENEFICIARY));

        List<NotificationDeliveryRequest> requests = delivered();
        assertThat(requests).filteredOn(r -> BENEFICIARY.equals(r.recipientUserId()))
                .allSatisfy(r -> assertThat(r.actionUrl()).isEqualTo("/notifications"));
        assertThat(requests).filteredOn(r -> PAYER.equals(r.recipientUserId()))
                .allSatisfy(r -> assertThat(r.actionUrl()).isEqualTo("/me/payments/subscriptions"));
    }

    @Test
    @DisplayName("S1: 払い手＝受益者（本人払い）なら継続課金一覧")
    void 本人払いは継続課金一覧() {
        givenInfrastructure();
        given(roleService.getAdminUserIdsByTeamId(SCOPE_ID)).willReturn(List.of());

        listener.onMembershipEligibilityLossNotification(event(ScopeKind.TEAM, BENEFICIARY, BENEFICIARY));

        assertThat(delivered()).singleElement()
                .satisfies(r -> assertThat(r.actionUrl()).isEqualTo("/me/payments/subscriptions"));
    }

    @Test
    @DisplayName("ALC-3: 払い手向けの引数は {受益者名, 団体名, 期末}、受益者向けは {団体名, 期末}、管理者向けは {会員名, 団体名, 期末}")
    void 文面の引数に名前と団体名を入れる() {
        givenInfrastructure();
        given(roleService.getAdminUserIdsByTeamId(SCOPE_ID)).willReturn(List.of(ADMIN_1));

        listener.onMembershipEligibilityLossNotification(event(ScopeKind.TEAM, PAYER, BENEFICIARY));

        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(messageSource).getMessage(eq(keyOf("payer", "membership_ended", "body")), args.capture(),
                anyString(), any(Locale.class));
        assertThat(args.getValue()).containsExactly("太郎", "桜FC", "2026-12-31");
        verify(messageSource).getMessage(eq(keyOf("admin", "membership_ended", "body")), args.capture(),
                anyString(), any(Locale.class));
        assertThat(args.getValue()).containsExactly("太郎", "桜FC", "2026-12-31");
        verify(messageSource).getMessage(eq(keyOf("beneficiary", "membership_ended", "body")), args.capture(),
                anyString(), any(Locale.class));
        assertThat(args.getValue()).containsExactly("桜FC", "2026-12-31");
    }

    @Test
    @DisplayName("ALC-1: 遷移先は FE に実在するページ。払い手・受益者は自分の継続課金一覧、管理者はスコープのメンバー管理（slug 付き）")
    void 遷移先はFEの実在ページ() {
        givenInfrastructure();
        given(roleService.getAdminUserIdsByTeamId(SCOPE_ID)).willReturn(List.of(ADMIN_1));

        listener.onMembershipEligibilityLossNotification(event(ScopeKind.TEAM, PAYER, BENEFICIARY));

        List<NotificationDeliveryRequest> requests = delivered();
        assertThat(requests).filteredOn(r -> PAYER.equals(r.recipientUserId()))
                .allSatisfy(r -> assertThat(r.actionUrl()).isEqualTo("/me/payments/subscriptions"));
        assertThat(requests).filteredOn(r -> ADMIN_1.equals(r.recipientUserId()))
                .allSatisfy(r -> assertThat(r.actionUrl()).isEqualTo("/teams/sakura-fc/members"));
    }

    @Test
    @DisplayName("ALC-1: ORG スコープの管理者の遷移先は組織のメンバー管理（slug 付き）")
    void ORG管理者の遷移先は組織メンバー管理() {
        givenInfrastructure();
        given(roleService.getAdminUserIdsByOrganizationId(SCOPE_ID)).willReturn(List.of(ADMIN_1));

        listener.onMembershipEligibilityLossNotification(event(ScopeKind.ORG, PAYER, BENEFICIARY));

        assertThat(delivered()).filteredOn(r -> ADMIN_1.equals(r.recipientUserId()))
                .allSatisfy(r -> assertThat(r.actionUrl()).isEqualTo("/organizations/kita-assoc/members"));
    }

    @Test
    @DisplayName("スコープ・受益者名の解決に失敗しても配送は止めない（既定語・通知一覧で継続）")
    void 名前解決の失敗は配送を止めない() {
        givenInfrastructure();
        given(teamService.findTeamClosureSummaryIncludingDeleted(SCOPE_ID))
                .willThrow(new IllegalStateException("team 障害"));
        given(nameResolverService.resolveUserDisplayNames(any())).willThrow(new IllegalStateException("name 障害"));
        given(roleService.getAdminUserIdsByTeamId(SCOPE_ID)).willReturn(List.of(ADMIN_1));

        listener.onMembershipEligibilityLossNotification(event(ScopeKind.TEAM, PAYER, BENEFICIARY));

        assertThat(delivered()).hasSize(3);
        verifyKeyUsed("notification.membership.eligibility_lost.member_unknown", 3);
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
