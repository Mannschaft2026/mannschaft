package com.mannschaft.app.payment;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.event.MembershipEndedEvent;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.entity.MembershipPayerWithdrawalCancellationEntity;
import com.mannschaft.app.payment.entity.MembershipPayerWithdrawalCancellationStatus;
import com.mannschaft.app.payment.entity.MembershipSubscriptionEntity;
import com.mannschaft.app.payment.event.MembershipEligibilityLossNotificationEvent;
import com.mannschaft.app.payment.repository.MembershipPayerWithdrawalCancellationRepository;
import com.mannschaft.app.payment.repository.MembershipSubscriptionRepository;
import com.mannschaft.app.payment.service.MembershipEligibilityLossService;
import com.mannschaft.app.payment.service.MembershipEligibilityLossTxService;
import com.mannschaft.app.payment.service.MembershipEligibilityReconcileBatchService;
import com.mannschaft.app.payment.service.MembershipSubscriptionService;
import com.mannschaft.app.payment.service.PaymentBeneficiarySettingService;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CMP-261203-1520（P1）: 受益者が項目スコープの適格を失ったら会費契約を「今の請求期間の終わり」で期末解約する
 * ことを<b>実 MySQL・実 Spring プロキシ</b>で検証する統合テスト（AC1〜AC7・AC10 の発行側）。
 *
 * <p>所属は {@code memberships}（{@link MembershipTestHelper#insertMembership}）で表現し、判定は本番の
 * {@code PaymentBeneficiaryEligibilityGate} をそのまま通す（モックにしない）。Stripe だけをモックし、
 * 呼び出し回数と冪等キーを検証する。</p>
 *
 * <p>クラスに {@code @Transactional} を付けない。契約ごとの独立トランザクション（{@code REQUIRES_NEW}）と
 * Stripe 呼び出しの境界こそが検証対象だからである（金型: {@link MembershipPayerWithdrawalCancelIT}）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@RecordApplicationEvents
@DisplayName("CMP-261203-1520 受益者の適格喪失による会費契約の期末解約（実 MySQL）")
class MembershipEligibilityLossIT extends AbstractMySqlIntegrationTest {

    /** Stripe が返す期末（2027-01-31T00:00:00Z 相当の unix 秒）。 */
    private static final long PERIOD_END_EPOCH = 1_801_440_000L;

    @Autowired private MembershipEligibilityLossService eligibilityLossService;
    @Autowired private MembershipEligibilityReconcileBatchService reconcileBatchService;
    @Autowired private MembershipEligibilityLossTxService eligibilityLossTxService;
    @Autowired private com.mannschaft.app.payment.service.MembershipPayerWithdrawalTxService payerWithdrawalTxService;
    @Autowired private MembershipSubscriptionService membershipSubscriptionService;
    @Autowired private MembershipSubscriptionRepository membershipSubscriptionRepository;
    @Autowired private MembershipPayerWithdrawalCancellationRepository cancellationRepository;
    @Autowired private PaymentBeneficiarySettingService beneficiarySettingService;
    @Autowired private UserRepository userRepository;
    @Autowired private TransactionTemplate transactionTemplate;
    @Autowired private ApplicationEventPublisher eventPublisher;
    @Autowired private ApplicationEvents applicationEvents;
    @PersistenceContext private EntityManager em;

    @MockitoBean private StripePaymentProvider stripePaymentProvider;
    /** 退会イベントの非同期ハンドラが本 IT の検証と競合しないよう無効化する（金型 IT と同じ構成）。 */
    @MockitoBean private com.mannschaft.app.gdpr.service.WithdrawalStripeHandler withdrawalStripeHandler;

    private Long teamId;
    private Long otherTeamId;
    private Long orgId;
    private Long descendantTeamId;
    private final List<UUID> createdContracts = new ArrayList<>();
    private final List<Long> createdUsers = new ArrayList<>();
    private final List<Long> createdTeams = new ArrayList<>();
    private final List<Long> createdOrgs = new ArrayList<>();

    @BeforeEach
    void setUp() {
        Mockito.reset(stripePaymentProvider);
        when(stripePaymentProvider.cancelSubscriptionAtPeriodEnd(anyString(), anyString()))
                .thenAnswer(inv -> new StripePaymentProvider.SubscriptionInfo(
                        inv.getArgument(0), "active", PERIOD_END_EPOCH));
        transactionTemplate.executeWithoutResult(tx -> {
            teamId = insertTeam("EL チームA");
            otherTeamId = insertTeam("EL チームB");
            descendantTeamId = insertTeam("EL 配下チーム");
            orgId = insertOrganization("EL 組織");
            em.createNativeQuery("INSERT INTO team_org_memberships (team_id, organization_id, status, invited_at, "
                            + "created_at) VALUES (:tid, :oid, 'ACTIVE', NOW(), NOW())")
                    .setParameter("tid", descendantTeamId).setParameter("oid", orgId).executeUpdate();
        });
        applicationEvents.clear();
    }

    @AfterEach
    void tearDown() {
        transactionTemplate.executeWithoutResult(tx -> {
            for (UUID id : createdContracts) {
                em.createNativeQuery("DELETE FROM membership_payer_withdrawal_cancellations "
                                + "WHERE subscription_id = :id")
                        .setParameter("id", id).executeUpdate();
                em.createNativeQuery("DELETE FROM membership_subscriptions WHERE id = :id")
                        .setParameter("id", id).executeUpdate();
            }
            for (Long id : createdUsers) {
                em.createNativeQuery("DELETE FROM memberships WHERE user_id = :id").setParameter("id", id)
                        .executeUpdate();
                em.createNativeQuery("DELETE FROM users WHERE id = :id").setParameter("id", id).executeUpdate();
            }
            for (Long id : createdTeams) {
                em.createNativeQuery("DELETE FROM payment_beneficiary_settings WHERE team_id = :id")
                        .setParameter("id", id).executeUpdate();
                em.createNativeQuery("DELETE FROM team_org_memberships WHERE team_id = :id")
                        .setParameter("id", id).executeUpdate();
                em.createNativeQuery("DELETE FROM teams WHERE id = :id").setParameter("id", id).executeUpdate();
            }
            for (Long id : createdOrgs) {
                em.createNativeQuery("DELETE FROM payment_beneficiary_settings WHERE organization_id = :id")
                        .setParameter("id", id).executeUpdate();
                em.createNativeQuery("DELETE FROM organizations WHERE id = :id").setParameter("id", id)
                        .executeUpdate();
            }
        });
    }

    // ════════════════════════════════════════════════════════════════
    // AC1: 退会・除名
    // ════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC1: 退会で ACTIVE 契約が期末解約（ELIGIBILITY_LOST）になり、Stripe は 1 回だけ・再判定しても増えない")
    void AC1_退会で期末解約_Stripeは1回() {
        Long bene = newUser("ac1");
        member(bene, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        UUID sub = newContract(ScopeKind.TEAM, teamId, bene, bene, MembershipSubscriptionStatus.ACTIVE, "sub_el_ac1");

        // 所属が残っている間は何も起きない（適格のまま）。
        assertThat(eligibilityLossService.reevaluateBeneficiary(bene)).isEmpty();
        assertThat(reload(sub).getCancelAtPeriodEnd()).isFalse();
        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(anyString(), anyString());

        leaveScope(bene, teamId);

        List<UUID> scheduled = eligibilityLossService.reevaluateBeneficiary(bene);

        assertThat(scheduled).containsExactly(sub);
        MembershipSubscriptionEntity reloaded = reload(sub);
        assertThat(reloaded.getCancelAtPeriodEnd()).isTrue();
        assertThat(reloaded.getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.ELIGIBILITY_LOST);
        assertThat(reloaded.getStatus()).isEqualTo(MembershipSubscriptionStatus.ACTIVE);
        assertThat(reloaded.getCurrentPeriodEnd()).isEqualTo(LocalDate.ofInstant(
                Instant.ofEpochSecond(PERIOD_END_EPOCH),
                com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser.SERVER_ZONE));
        verify(stripePaymentProvider, times(1)).cancelSubscriptionAtPeriodEnd(
                eq("sub_el_ac1"), startsWith("sub-elig-cancel-"));
        assertThat(lossNotifications()).singleElement().satisfies(event -> {
            assertThat(event.subscriptionId()).isEqualTo(sub);
            assertThat(event.beneficiaryUserId()).isEqualTo(bene);
            assertThat(event.payerUserId()).isEqualTo(bene);
            assertThat(event.scopeKind()).isEqualTo(ScopeKind.TEAM);
            assertThat(event.scopeId()).isEqualTo(teamId);
            assertThat(event.currentPeriodEnd()).isEqualTo(reloaded.getCurrentPeriodEnd());
        });

        // 冪等: 再判定しても Stripe は呼ばれず、通知も増えない。
        assertThat(eligibilityLossService.reevaluateBeneficiary(bene)).isEmpty();
        verify(stripePaymentProvider, times(1)).cancelSubscriptionAtPeriodEnd(anyString(), anyString());
        assertThat(lossNotifications()).hasSize(1);
    }

    @Test
    @DisplayName("AC1: 本人の明示解約（USER）は適格を失っても上書きせず、Stripe も通知もしない")
    void AC1_本人の明示解約は上書きしない() {
        Long bene = newUser("ac1-user");
        member(bene, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        UUID sub = newContract(ScopeKind.TEAM, teamId, bene, bene, MembershipSubscriptionStatus.ACTIVE, "sub_el_user");
        markScheduled(sub, MembershipSubscriptionCancelReason.USER);
        leaveScope(bene, teamId);

        assertThat(eligibilityLossService.reevaluateBeneficiary(bene)).isEmpty();

        assertThat(reload(sub).getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.USER);
        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(anyString(), anyString());
        assertThat(lossNotifications()).isEmpty();
    }

    @Test
    @DisplayName("AC1: 受益者本人に GDPR 退会が保留中なら処理しない（即時解約が優先される）")
    void AC1_受益者の退会保留中は処理しない() {
        Long bene = newUser("ac1-gdpr");
        member(bene, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        UUID sub = newContract(ScopeKind.TEAM, teamId, bene, bene, MembershipSubscriptionStatus.ACTIVE, "sub_el_gdpr");
        leaveScope(bene, teamId);
        transactionTemplate.executeWithoutResult(tx -> {
            UserEntity user = userRepository.findById(bene).orElseThrow();
            user.requestDeletion();
            userRepository.saveAndFlush(user);
        });

        assertThat(eligibilityLossService.reevaluateBeneficiary(bene)).isEmpty();

        assertThat(reload(sub).getCancelAtPeriodEnd()).isFalse();
        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(anyString(), anyString());
    }

    // ════════════════════════════════════════════════════════════════
    // AC2: 降格（会員のみ設定）
    // ════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC2: MEMBER→SUPPORTER は「会員のみ」ON（既定）なら予約、OFF なら予約しない")
    void AC2_降格は会員のみ設定で分岐する() {
        Long demotedOn = newUser("ac2-on");
        member(demotedOn, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        UUID subOn = newContract(ScopeKind.TEAM, teamId, demotedOn, demotedOn,
                MembershipSubscriptionStatus.ACTIVE, "sub_el_ac2_on");
        // 別チーム（会員のみ OFF）。同じく MEMBER→SUPPORTER に降格する。
        Long demotedOff = newUser("ac2-off");
        member(demotedOff, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        UUID subOff = newContract(ScopeKind.TEAM, otherTeamId, demotedOff, demotedOff,
                MembershipSubscriptionStatus.ACTIVE, "sub_el_ac2_off");
        setMemberOnly(otherTeamId, null, false);

        demoteToSupporter(demotedOn, teamId);
        demoteToSupporter(demotedOff, otherTeamId);

        assertThat(eligibilityLossService.reevaluateBeneficiary(demotedOn)).containsExactly(subOn);
        assertThat(eligibilityLossService.reevaluateBeneficiary(demotedOff)).isEmpty();

        assertThat(reload(subOn).getCancelAtPeriodEnd()).isTrue();
        assertThat(reload(subOn).getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.ELIGIBILITY_LOST);
        assertThat(reload(subOff).getCancelAtPeriodEnd()).isFalse();
        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(eq("sub_el_ac2_off"), anyString());
    }

    @Test
    @DisplayName("AC2(d): 「会員のみ」を ON に切り替えると、純 SUPPORTER の受益者の契約がスコープ全体の再判定で予約される（イベント経由）")
    void AC2_設定ONへの切替でスコープ全体を再判定する() throws Exception {
        Long supporter = newUser("ac2-switch-s");
        member(supporter, ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
        UUID subSupporter = newContract(ScopeKind.TEAM, teamId, supporter, supporter,
                MembershipSubscriptionStatus.ACTIVE, "sub_el_switch_s");
        Long member = newUser("ac2-switch-m");
        member(member, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        UUID subMember = newContract(ScopeKind.TEAM, teamId, member, member,
                MembershipSubscriptionStatus.ACTIVE, "sub_el_switch_m");
        // 会員のみ OFF の間は応援者も加入できた（既存契約が生まれた状況）。
        setMemberOnly(teamId, null, false);
        assertThat(eligibilityLossService.reevaluateScope(ScopeKind.TEAM, teamId)).isEmpty();

        // 本番の更新経路（Service）を通す。commit 後に MembershipEligibilityScopeChangedEvent が非同期で処理される。
        transactionTemplate.executeWithoutResult(tx ->
                beneficiarySettingService.updateSetting(teamId, null, true));

        awaitUntil(() -> reload(subSupporter).getCancelAtPeriodEnd());
        assertThat(reload(subSupporter).getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.ELIGIBILITY_LOST);
        assertThat(reload(subMember).getCancelAtPeriodEnd()).isFalse();
    }

    // ════════════════════════════════════════════════════════════════
    // AC3: ORG 項目は配下チーム MEMBER でも適格
    // ════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC3: チームを抜けても、ORG 直接 MEMBER／他の配下チーム MEMBER で適格が残る ORG 契約は予約しない。何も残らなければ予約する")
    void AC3_ORG契約は他の経路で適格が残れば予約しない() {
        Long direct = newUser("ac3-direct");
        member(direct, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        member(direct, ScopeType.TEAM, descendantTeamId, RoleKind.MEMBER);
        UUID subDirect = newContract(ScopeKind.ORG, orgId, direct, direct,
                MembershipSubscriptionStatus.ACTIVE, "sub_el_ac3_direct");

        Long viaTeam = newUser("ac3-via-team");
        member(viaTeam, ScopeType.TEAM, descendantTeamId, RoleKind.MEMBER);
        UUID subViaTeam = newContract(ScopeKind.ORG, orgId, viaTeam, viaTeam,
                MembershipSubscriptionStatus.ACTIVE, "sub_el_ac3_team");

        Long nothingLeft = newUser("ac3-none");
        member(nothingLeft, ScopeType.TEAM, descendantTeamId, RoleKind.MEMBER);
        UUID subNone = newContract(ScopeKind.ORG, orgId, nothingLeft, nothingLeft,
                MembershipSubscriptionStatus.ACTIVE, "sub_el_ac3_none");

        // direct: 配下チームを抜けても ORG 直接 MEMBER が残る。
        leaveScope(direct, descendantTeamId);
        assertThat(eligibilityLossService.reevaluateBeneficiary(direct)).isEmpty();
        // viaTeam: 配下チーム MEMBER のまま（無関係なチームの所属が増減しても）適格が残る。
        member(viaTeam, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        leaveScope(viaTeam, otherTeamId);
        assertThat(eligibilityLossService.reevaluateBeneficiary(viaTeam)).isEmpty();
        // nothingLeft: 配下チームを抜けると ORG 内の所属が無くなる。
        leaveScope(nothingLeft, descendantTeamId);
        assertThat(eligibilityLossService.reevaluateBeneficiary(nothingLeft)).containsExactly(subNone);

        assertThat(reload(subDirect).getCancelAtPeriodEnd()).isFalse();
        assertThat(reload(subViaTeam).getCancelAtPeriodEnd()).isFalse();
        assertThat(reload(subNone).getCancelAtPeriodEnd()).isTrue();
        verify(stripePaymentProvider, times(1)).cancelSubscriptionAtPeriodEnd(anyString(), anyString());
    }

    // ════════════════════════════════════════════════════════════════
    // AC4: スコープの削除・アーカイブ
    // ════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC4: チーム削除でそのスコープの全契約が期末解約になり、他チームの契約には触れない")
    void AC4_チーム削除で全契約が予約される() {
        Long a = newUser("ac4-del-a");
        Long b = newUser("ac4-del-b");
        Long other = newUser("ac4-del-other");
        member(a, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        member(b, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        member(other, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        UUID subA = newContract(ScopeKind.TEAM, teamId, a, a, MembershipSubscriptionStatus.ACTIVE, "sub_el_del_a");
        UUID subB = newContract(ScopeKind.TEAM, teamId, b, b, MembershipSubscriptionStatus.PAST_DUE, "sub_el_del_b");
        UUID subOther = newContract(ScopeKind.TEAM, otherTeamId, other, other,
                MembershipSubscriptionStatus.ACTIVE, "sub_el_del_other");

        // 所属（memberships）は残ったまま、チームが論理削除される。
        transactionTemplate.executeWithoutResult(tx ->
                em.createNativeQuery("UPDATE teams SET deleted_at = NOW() WHERE id = :id")
                        .setParameter("id", teamId).executeUpdate());

        assertThat(eligibilityLossService.reevaluateScope(ScopeKind.TEAM, teamId))
                .containsExactlyInAnyOrder(subA, subB);

        assertThat(reload(subA).getCancelAtPeriodEnd()).isTrue();
        assertThat(reload(subB).getCancelAtPeriodEnd()).isTrue();
        assertThat(reload(subA).getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.ELIGIBILITY_LOST);
        assertThat(reload(subOther).getCancelAtPeriodEnd()).isFalse();
        assertThat(lossNotifications()).hasSize(2);
    }

    @Test
    @DisplayName("AC4: チームのアーカイブでもそのスコープの全契約が期末解約になる（アーカイブ中は非適格）")
    void AC4_チームのアーカイブで全契約が予約される() {
        Long a = newUser("ac4-arc-a");
        member(a, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        UUID subA = newContract(ScopeKind.TEAM, teamId, a, a, MembershipSubscriptionStatus.ACTIVE, "sub_el_arc_a");
        assertThat(eligibilityLossService.reevaluateScope(ScopeKind.TEAM, teamId)).isEmpty();

        transactionTemplate.executeWithoutResult(tx ->
                em.createNativeQuery("UPDATE teams SET archived_at = NOW() WHERE id = :id")
                        .setParameter("id", teamId).executeUpdate());

        assertThat(eligibilityLossService.reevaluateScope(ScopeKind.TEAM, teamId)).containsExactly(subA);
        assertThat(reload(subA).getCancelAtPeriodEnd()).isTrue();
        assertThat(reload(subA).getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.ELIGIBILITY_LOST);
    }

    @Test
    @DisplayName("AC4: 組織削除で ORG スコープの全契約が期末解約になる")
    void AC4_組織削除で全契約が予約される() {
        Long a = newUser("ac4-org-a");
        member(a, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        UUID subA = newContract(ScopeKind.ORG, orgId, a, a, MembershipSubscriptionStatus.ACTIVE, "sub_el_org_a");

        transactionTemplate.executeWithoutResult(tx ->
                em.createNativeQuery("UPDATE organizations SET deleted_at = NOW() WHERE id = :id")
                        .setParameter("id", orgId).executeUpdate());

        assertThat(eligibilityLossService.reevaluateScope(ScopeKind.ORG, orgId)).containsExactly(subA);
        assertThat(reload(subA).getCancelAtPeriodEnd()).isTrue();
    }

    // ════════════════════════════════════════════════════════════════
    // AC5: 日次整合バッチ
    // ════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC5: イベントの出ない直接 UPDATE（所属の消失）は日次バッチが予約し、再実行しても Stripe を呼ばない")
    void AC5_日次バッチが取りこぼしを予約し再実行は冪等() {
        Long gone = newUser("ac5-gone");
        member(gone, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        UUID subGone = newContract(ScopeKind.TEAM, teamId, gone, gone,
                MembershipSubscriptionStatus.ACTIVE, "sub_el_ac5_gone");
        Long stay = newUser("ac5-stay");
        member(stay, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        UUID subStay = newContract(ScopeKind.TEAM, teamId, stay, stay,
                MembershipSubscriptionStatus.ACTIVE, "sub_el_ac5_stay");
        Long userCancelled = newUser("ac5-user");
        UUID subUser = newContract(ScopeKind.TEAM, teamId, userCancelled, userCancelled,
                MembershipSubscriptionStatus.ACTIVE, "sub_el_ac5_user");
        markScheduled(subUser, MembershipSubscriptionCancelReason.USER);
        Long pendingOnly = newUser("ac5-pending");
        UUID subPending = newContract(ScopeKind.TEAM, teamId, pendingOnly, pendingOnly,
                MembershipSubscriptionStatus.PENDING, "sub_el_ac5_pending");

        // イベントを一切発行せず、所属だけを DB 上で消す。
        leaveScope(gone, teamId);

        reconcileBatchService.reconcile();

        assertThat(reload(subGone).getCancelAtPeriodEnd()).isTrue();
        assertThat(reload(subGone).getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.ELIGIBILITY_LOST);
        assertThat(reload(subStay).getCancelAtPeriodEnd()).isFalse();
        assertThat(reload(subUser).getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.USER);
        assertThat(reload(subPending).getCancelAtPeriodEnd()).isFalse();
        verify(stripePaymentProvider, times(1)).cancelSubscriptionAtPeriodEnd(
                eq("sub_el_ac5_gone"), startsWith("sub-elig-cancel-"));
        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(eq("sub_el_ac5_stay"), anyString());
        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(eq("sub_el_ac5_user"), anyString());
        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(eq("sub_el_ac5_pending"), anyString());

        // 再実行: 予約済みは対象外で、Stripe の呼び出しは増えない。
        reconcileBatchService.reconcile();
        verify(stripePaymentProvider, times(1)).cancelSubscriptionAtPeriodEnd(
                eq("sub_el_ac5_gone"), anyString());
    }

    @Test
    @DisplayName("AC5: Stripe 失敗では DB を変えず（予約なし）、次回のバッチが拾い直して予約できる")
    void AC5_Stripe失敗は次回バッチで回復する() {
        Long gone = newUser("ac5-retry");
        member(gone, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        UUID sub = newContract(ScopeKind.TEAM, teamId, gone, gone,
                MembershipSubscriptionStatus.ACTIVE, "sub_el_ac5_retry");
        leaveScope(gone, teamId);
        when(stripePaymentProvider.cancelSubscriptionAtPeriodEnd(eq("sub_el_ac5_retry"), anyString()))
                .thenThrow(new IllegalStateException("stripe down"))
                .thenAnswer(inv -> new StripePaymentProvider.SubscriptionInfo(
                        "sub_el_ac5_retry", "active", PERIOD_END_EPOCH));

        assertThat(eligibilityLossService.reevaluateBeneficiary(gone)).isEmpty();
        assertThat(reload(sub).getCancelAtPeriodEnd()).isFalse();
        assertThat(lossNotifications()).isEmpty();

        reconcileBatchService.reconcile();

        assertThat(reload(sub).getCancelAtPeriodEnd()).isTrue();
        assertThat(lossNotifications()).hasSize(1);
    }

    // ════════════════════════════════════════════════════════════════
    // AC6: PAST_DUE・スキップ中
    // ════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC6: PAST_DUE とスキップ中の契約も期末解約になり、スキップ（pause_collection）には触れない")
    void AC6_PAST_DUEとスキップ中も予約される() {
        Long pastDue = newUser("ac6-pd");
        UUID subPastDue = newContract(ScopeKind.TEAM, teamId, pastDue, pastDue,
                MembershipSubscriptionStatus.PAST_DUE, "sub_el_ac6_pd");
        Long skipping = newUser("ac6-skip");
        UUID subSkip = newContract(ScopeKind.TEAM, teamId, skipping, skipping,
                MembershipSubscriptionStatus.ACTIVE, "sub_el_ac6_skip");
        transactionTemplate.executeWithoutResult(tx ->
                em.createNativeQuery("UPDATE membership_subscriptions SET skip_until = :d WHERE id = :id")
                        .setParameter("d", LocalDate.of(2027, 3, 1)).setParameter("id", subSkip).executeUpdate());

        eligibilityLossService.reevaluateBeneficiary(pastDue);
        eligibilityLossService.reevaluateBeneficiary(skipping);

        assertThat(reload(subPastDue).getCancelAtPeriodEnd()).isTrue();
        assertThat(reload(subPastDue).getStatus()).isEqualTo(MembershipSubscriptionStatus.PAST_DUE);
        assertThat(reload(subSkip).getCancelAtPeriodEnd()).isTrue();
        assertThat(reload(subSkip).getSkipUntil()).isEqualTo(LocalDate.of(2027, 3, 1));
        verify(stripePaymentProvider, never()).pauseSubscriptionCollection(anyString(), Mockito.anyLong(), anyString());
        verify(stripePaymentProvider, never()).resumeSubscriptionCollection(anyString(), anyString());
    }

    // ════════════════════════════════════════════════════════════════
    // AC7: 払い手退会の予約との相互作用
    // ════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC7: 払い手退会の予約後に受益者が適格を失うと由来が ELIGIBILITY_LOST に上書きされ、退会取消で予約が復活（解除）しない")
    void AC7_払い手退会の予約は退会取消で解除されない() {
        Long payer = newUser("ac7-payer");
        Long bene = newUser("ac7-bene");
        member(bene, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        UUID sub = newContract(ScopeKind.TEAM, teamId, bene, payer, MembershipSubscriptionStatus.ACTIVE, "sub_el_ac7");
        markScheduled(sub, MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL);
        insertPayerWithdrawalRecord(sub, payer, "sub_el_ac7");
        leaveScope(bene, teamId);

        assertThat(eligibilityLossService.reevaluateBeneficiary(bene)).containsExactly(sub);

        assertThat(reload(sub).getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.ELIGIBILITY_LOST);
        assertThat(reload(sub).getCancelAtPeriodEnd()).isTrue();
        assertThat(cancellationRepository.findBySubscriptionId(sub)).isPresent().get().satisfies(record ->
                assertThat(record.getStatus()).isEqualTo(MembershipPayerWithdrawalCancellationStatus.SUPERSEDED));

        // 払い手が退会を取り消した（復旧処理）。予約は解除されない。
        membershipSubscriptionService.restoreAllForPayerOnWithdrawalCancelled(payer);

        assertThat(reload(sub).getCancelAtPeriodEnd()).isTrue();
        assertThat(reload(sub).getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.ELIGIBILITY_LOST);
        verify(stripePaymentProvider, never()).revertSubscriptionCancelAtPeriodEnd(anyString(), anyString());
    }

    @Test
    @DisplayName("AC7(b): 払い手退会由来の予約を上書きするときも、Stripe へ cancel_at_period_end=true を発行し直す")
    void AC7_由来の上書きでもStripeへ発行し直す() {
        Long payer = newUser("ac7b-payer");
        Long bene = newUser("ac7b-bene");
        member(bene, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        UUID sub = newContract(ScopeKind.TEAM, teamId, bene, payer, MembershipSubscriptionStatus.ACTIVE, "sub_el_ac7b");
        markScheduled(sub, MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL);
        insertPayerWithdrawalRecord(sub, payer, "sub_el_ac7b");
        leaveScope(bene, teamId);

        assertThat(eligibilityLossService.reevaluateBeneficiary(bene)).containsExactly(sub);

        verify(stripePaymentProvider, times(1)).cancelSubscriptionAtPeriodEnd(
                eq("sub_el_ac7b"), startsWith("sub-elig-cancel-"));
    }

    // ════════════════════════════════════════════════════════════════
    // 検分指摘 M1: 払い手退会の復旧（RESTORING）の最中は由来を上書きしない
    // ════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("M1: 復旧（RESTORING）の最中は由来を上書きも作業行の無効化もせず、次回の再判定へ回す（Stripe も呼ばない）")
    void M1_復旧中は上書きせず次回へ回す() {
        Long payer = newUser("m1-payer");
        Long bene = newUser("m1-bene");
        member(bene, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        UUID sub = newContract(ScopeKind.TEAM, teamId, bene, payer, MembershipSubscriptionStatus.ACTIVE, "sub_el_m1");
        markScheduled(sub, MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL);
        insertPayerWithdrawalRecord(sub, payer, "sub_el_m1", MembershipPayerWithdrawalCancellationStatus.RESTORING);
        leaveScope(bene, teamId);

        assertThat(eligibilityLossService.reevaluateBeneficiary(bene)).isEmpty();

        assertThat(reload(sub).getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL);
        assertThat(cancellationRepository.findBySubscriptionId(sub)).isPresent().get().satisfies(record ->
                assertThat(record.getStatus()).isEqualTo(MembershipPayerWithdrawalCancellationStatus.RESTORING));
        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(anyString(), anyString());

        // 復旧が完了して DB の予約が解除されたあとの再判定では、通常どおり予約される。
        transactionTemplate.executeWithoutResult(tx -> {
            em.createNativeQuery("UPDATE membership_subscriptions SET cancel_at_period_end = 0, cancel_reason = NULL "
                    + "WHERE id = :id").setParameter("id", sub).executeUpdate();
            em.createNativeQuery("UPDATE membership_payer_withdrawal_cancellations SET status = 'RESTORED' "
                    + "WHERE subscription_id = :id").setParameter("id", sub).executeUpdate();
        });
        assertThat(eligibilityLossService.reevaluateBeneficiary(bene)).containsExactly(sub);
        assertThat(reload(sub).getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.ELIGIBILITY_LOST);
    }

    @Test
    @DisplayName("M1: 判定から確定までの間に復旧が始まっても、行ロックの下で再検証して再試行（RETRY_LATER）を返し、何も変えない")
    void M1_確定時に復旧が始まっていたら再試行を返す() {
        Long payer = newUser("m1r-payer");
        Long bene = newUser("m1r-bene");
        UUID sub = newContract(ScopeKind.TEAM, teamId, bene, payer, MembershipSubscriptionStatus.ACTIVE, "sub_el_m1r");
        markScheduled(sub, MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL);
        insertPayerWithdrawalRecord(sub, payer, "sub_el_m1r", MembershipPayerWithdrawalCancellationStatus.RESTORING);

        MembershipEligibilityLossTxService.ApplyOutcome outcome =
                eligibilityLossTxService.apply(sub, bene, PERIOD_END_EPOCH, UUID.randomUUID());

        assertThat(outcome).isEqualTo(MembershipEligibilityLossTxService.ApplyOutcome.RETRY_LATER);
        assertThat(reload(sub).getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL);
        assertThat(cancellationRepository.findBySubscriptionId(sub)).isPresent().get().satisfies(record ->
                assertThat(record.getStatus()).isEqualTo(MembershipPayerWithdrawalCancellationStatus.RESTORING));
        assertThat(lossNotifications()).isEmpty();
    }

    @Test
    @DisplayName("M1: Stripe へ発行せずに判定した契約の予約が確定までに外れていたら、DB だけを予約せず再試行を返す")
    void M1_Stripe未発行で予約が外れていたら再試行を返す() {
        Long bene = newUser("m1s-bene");
        UUID sub = newContract(ScopeKind.TEAM, teamId, bene, bene, MembershipSubscriptionStatus.ACTIVE, "sub_el_m1s");

        // Stripe へ発行していない（intentId=null）のに DB だけ予約すると、Stripe と DB がずれる。
        MembershipEligibilityLossTxService.ApplyOutcome outcome =
                eligibilityLossTxService.apply(sub, bene, null, null);

        assertThat(outcome).isEqualTo(MembershipEligibilityLossTxService.ApplyOutcome.RETRY_LATER);
        assertThat(reload(sub).getCancelAtPeriodEnd()).isFalse();
    }

    // ════════════════════════════════════════════════════════════════
    // 検分指摘 S1/S2: Stripe 発行前に意図を永続化し、世代付きの冪等キーを使う
    // ════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("S1: Stripe 成功後に DB 確定が失敗して意図が残り、そのあと適格を取り戻したら、Stripe へ false を発行して揃える")
    void S1_意図が残ったまま適格を取り戻したらStripeを戻す() {
        Long bene = newUser("s1-bene");
        member(bene, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        UUID sub = newContract(ScopeKind.TEAM, teamId, bene, bene, MembershipSubscriptionStatus.ACTIVE, "sub_el_s1");
        // Stripe 呼び出し前に意図が永続化された直後、DB 確定に至らなかった状態を作る。
        UUID intent = eligibilityLossTxService.prepareIntent(sub).orElseThrow();
        assertThat(eligibilityLossTxService.snapshot(sub).orElseThrow().eligibilityCancelIntentId())
                .isEqualTo(intent);
        when(stripePaymentProvider.revertSubscriptionCancelAtPeriodEnd(anyString(), anyString()))
                .thenAnswer(inv -> new StripePaymentProvider.SubscriptionInfo(
                        inv.getArgument(0), "active", PERIOD_END_EPOCH));

        // 受益者は適格のまま（所属が残っている）。再判定で Stripe 側の予約を取り消して意図を消す。
        assertThat(eligibilityLossService.reevaluateBeneficiary(bene)).isEmpty();

        verify(stripePaymentProvider, times(1)).revertSubscriptionCancelAtPeriodEnd(
                eq("sub_el_s1"), anyString());
        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(anyString(), anyString());
        assertThat(eligibilityLossTxService.snapshot(sub).orElseThrow().eligibilityCancelIntentId()).isNull();
        assertThat(reload(sub).getCancelAtPeriodEnd()).isFalse();
    }

    // ════════════════════════════════════════════════════════════════
    // 検分指摘 S3: 組織のアーカイブも非適格
    // ════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("S3: 組織のアーカイブで ORG スコープの全契約が期末解約になる（チームのアーカイブと対称）")
    void S3_組織のアーカイブで全契約が予約される() {
        Long a = newUser("s3-org-a");
        member(a, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        UUID subA = newContract(ScopeKind.ORG, orgId, a, a, MembershipSubscriptionStatus.ACTIVE, "sub_el_s3");
        assertThat(eligibilityLossService.reevaluateScope(ScopeKind.ORG, orgId)).isEmpty();

        transactionTemplate.executeWithoutResult(tx ->
                em.createNativeQuery("UPDATE organizations SET archived_at = NOW() WHERE id = :id")
                        .setParameter("id", orgId).executeUpdate());

        assertThat(eligibilityLossService.reevaluateScope(ScopeKind.ORG, orgId)).containsExactly(subA);
        assertThat(reload(subA).getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.ELIGIBILITY_LOST);
    }

    // ════════════════════════════════════════════════════════════════
    // 再検分 MF1: 冪等キーは試行ごとに新しい（Stripe 側で戻されたあとの再送が実際に届く）
    // ════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("MF1: 試行ごとに新しい冪等キー。応答消失のあと Stripe 側が false に戻されても、再送の true が実際に届く（同じキーなら Stripe は前回の応答を返すだけ）")
    void MF1_間にStripeを戻されても再送のtrueが届く() {
        Long bene = newUser("mf1-bene");
        member(bene, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        UUID sub = newContract(ScopeKind.TEAM, teamId, bene, bene, MembershipSubscriptionStatus.ACTIVE, "sub_el_mf1");
        leaveScope(bene, teamId);
        java.util.concurrent.atomic.AtomicBoolean stripeFlag = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.Set<String> seenKeys = java.util.concurrent.ConcurrentHashMap.newKeySet();
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        // 本物の Stripe と同じく、同じ冪等キーは副作用を再実行せず前回の応答を返す。1 回目は応答が失われる。
        when(stripePaymentProvider.cancelSubscriptionAtPeriodEnd(eq("sub_el_mf1"), anyString()))
                .thenAnswer(inv -> {
                    if (seenKeys.add(inv.getArgument(1))) {
                        stripeFlag.set(true);
                    }
                    if (calls.incrementAndGet() == 1) {
                        throw new IllegalStateException("応答の消失");
                    }
                    return new StripePaymentProvider.SubscriptionInfo("sub_el_mf1", "active", PERIOD_END_EPOCH);
                });

        eligibilityLossService.reevaluateBeneficiary(bene);
        UUID intent = eligibilityLossTxService.snapshot(sub).orElseThrow().eligibilityCancelIntentId();
        assertThat(intent).isNotNull();
        assertThat(stripeFlag).isTrue();
        stripeFlag.set(false); // 間に、別経路（復旧など）が Stripe 側を false に戻した。

        assertThat(eligibilityLossService.reevaluateBeneficiary(bene)).containsExactly(sub);

        org.mockito.ArgumentCaptor<String> keys = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(stripePaymentProvider, times(2)).cancelSubscriptionAtPeriodEnd(eq("sub_el_mf1"), keys.capture());
        assertThat(keys.getAllValues()).allSatisfy(key -> assertThat(key).startsWith("sub-elig-cancel-" + intent));
        assertThat(keys.getAllValues()).doesNotHaveDuplicates();
        assertThat(stripeFlag).as("2 回目の true が実際に届いた").isTrue();
        assertThat(eligibilityLossTxService.snapshot(sub).orElseThrow().eligibilityCancelIntentId()).isNull();
    }

    // ════════════════════════════════════════════════════════════════
    // 再検分 MF2: 意図の世代検査（(a) 復旧中は意図を作らない (b) 復旧着手で意図を振り直す (c) 確定時に意図の一致を検査）
    // ════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("MF2(a): 復旧（RESTORING）の最中は、行ロックの下で意図を作らず空を返す")
    void MF2a_復旧中は意図を作らない() {
        Long payer = newUser("mf2a-payer");
        Long bene = newUser("mf2a-bene");
        UUID sub = newContract(ScopeKind.TEAM, teamId, bene, payer, MembershipSubscriptionStatus.ACTIVE, "sub_el_mf2a");
        markScheduled(sub, MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL);
        insertPayerWithdrawalRecord(sub, payer, "sub_el_mf2a", MembershipPayerWithdrawalCancellationStatus.RESTORING);

        assertThat(eligibilityLossTxService.prepareIntent(sub)).isEmpty();
        assertThat(eligibilityLossTxService.snapshot(sub).orElseThrow().eligibilityCancelIntentId()).isNull();
    }

    @Test
    @DisplayName("MF2(b): 復旧の着手は、残っている意図を消さずに新しく振り直す")
    void MF2b_復旧の着手は意図を振り直す() {
        Long payer = newUser("mf2b-payer");
        Long bene = newUser("mf2b-bene");
        UUID sub = newContract(ScopeKind.TEAM, teamId, bene, payer, MembershipSubscriptionStatus.ACTIVE, "sub_el_mf2b");
        UUID before = eligibilityLossTxService.prepareIntent(sub).orElseThrow();
        markScheduled(sub, MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL);
        insertPayerWithdrawalRecord(sub, payer, "sub_el_mf2b");

        assertThat(payerWithdrawalTxService.prepareRestore(sub, payer)).isPresent();

        UUID after = eligibilityLossTxService.snapshot(sub).orElseThrow().eligibilityCancelIntentId();
        assertThat(after).isNotNull().isNotEqualTo(before);
    }

    @Test
    @DisplayName("MF2(c): 確定時に、渡された意図が契約の現在の意図と一致しなければ再試行を返し、何も変えない")
    void MF2c_意図が一致しなければ再試行() {
        Long bene = newUser("mf2c-bene");
        UUID sub = newContract(ScopeKind.TEAM, teamId, bene, bene, MembershipSubscriptionStatus.ACTIVE, "sub_el_mf2c");
        eligibilityLossTxService.prepareIntent(sub).orElseThrow();

        MembershipEligibilityLossTxService.ApplyOutcome outcome =
                eligibilityLossTxService.apply(sub, bene, PERIOD_END_EPOCH, UUID.randomUUID());

        assertThat(outcome).isEqualTo(MembershipEligibilityLossTxService.ApplyOutcome.RETRY_LATER);
        assertThat(reload(sub).getCancelAtPeriodEnd()).isFalse();
    }

    @Test
    @DisplayName("MF2 到着順: Stripe の true のあとに復旧の false が届き、確定が復旧の DB 解除のあとに来ても、DB だけ予約中にならず、次回の再判定で揃う")
    void MF2_Stripeの到着順の窓() {
        Long payer = newUser("mf2o-payer");
        Long bene = newUser("mf2o-bene");
        UUID sub = newContract(ScopeKind.TEAM, teamId, bene, payer, MembershipSubscriptionStatus.ACTIVE, "sub_el_mf2o");
        markScheduled(sub, MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL);
        insertPayerWithdrawalRecord(sub, payer, "sub_el_mf2o");
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        when(stripePaymentProvider.cancelSubscriptionAtPeriodEnd(eq("sub_el_mf2o"), anyString()))
                .thenAnswer(inv -> {
                    if (calls.incrementAndGet() == 1) {
                        // Stripe の true が返ったあと、確定（apply）の前に、復旧が着手して Stripe を false にし DB まで戻す。
                        var prepared = payerWithdrawalTxService.prepareRestore(sub, payer).orElseThrow();
                        payerWithdrawalTxService.applyRestore(sub, payer, prepared.withdrawalAttemptId());
                    }
                    return new StripePaymentProvider.SubscriptionInfo("sub_el_mf2o", "active", PERIOD_END_EPOCH);
                });

        assertThat(eligibilityLossService.reevaluateBeneficiary(bene)).isEmpty();
        assertThat(reload(sub).getCancelAtPeriodEnd()).as("確定は意図の不一致で見送られ、復旧の結果（予約なし）が残る").isFalse();

        assertThat(eligibilityLossService.reevaluateBeneficiary(bene)).containsExactly(sub);

        org.mockito.ArgumentCaptor<String> keys = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(stripePaymentProvider, times(2)).cancelSubscriptionAtPeriodEnd(eq("sub_el_mf2o"), keys.capture());
        assertThat(keys.getAllValues()).doesNotHaveDuplicates();
        assertThat(reload(sub).getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.ELIGIBILITY_LOST);
    }

    // ════════════════════════════════════════════════════════════════
    // 再検分 SF1/SF2: revert の後に読み直し、予約中なら true を送り直して補償する
    // ════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("SF1: Stripe を false に戻している間に、別経路が適格喪失で予約を確定させたら、true を送り直して揃える")
    void SF1_revertの間に適格喪失が確定したらtrueを送り直す() {
        reassertAfterRevert(MembershipSubscriptionCancelReason.ELIGIBILITY_LOST, "sub_el_sf1");
    }

    @Test
    @DisplayName("SF2: Stripe を false に戻している間に、本人が明示解約したら、true を送り直して本人の意思を守る")
    void SF2_revertの間に本人が解約したらtrueを送り直す() {
        reassertAfterRevert(MembershipSubscriptionCancelReason.USER, "sub_el_sf2");
    }

    private void reassertAfterRevert(MembershipSubscriptionCancelReason concurrentReason, String stripeSubId) {
        Long bene = newUser("sf-" + stripeSubId);
        member(bene, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        UUID sub = newContract(ScopeKind.TEAM, teamId, bene, bene, MembershipSubscriptionStatus.ACTIVE, stripeSubId);
        eligibilityLossTxService.prepareIntent(sub).orElseThrow();
        when(stripePaymentProvider.revertSubscriptionCancelAtPeriodEnd(eq(stripeSubId), anyString()))
                .thenAnswer(inv -> {
                    markScheduled(sub, concurrentReason); // revert の最中に DB が予約中になった
                    return new StripePaymentProvider.SubscriptionInfo(stripeSubId, "active", PERIOD_END_EPOCH);
                });

        eligibilityLossService.reevaluateBeneficiary(bene);

        verify(stripePaymentProvider, times(1)).revertSubscriptionCancelAtPeriodEnd(eq(stripeSubId), anyString());
        verify(stripePaymentProvider, times(1)).cancelSubscriptionAtPeriodEnd(
                eq(stripeSubId), startsWith("sub-elig-reassert-"));
        assertThat(reload(sub).getCancelReason()).isEqualTo(concurrentReason);
    }

    // ════════════════════════════════════════════════════════════════
    // 再検分 安全網: 日次バッチが DB 予約中の契約の Stripe 実状態と突き合わせ、ずれを収束させる
    // ════════════════════════════════════════════════════════════════

    private void stubStripeDetail(String stripeSubId, boolean cancelAtPeriodEnd) {
        // 前のスタブ（窓を再現する Answer など）を呼ばずに上書きできるよう doReturn で差し替える。
        Mockito.doReturn(new StripePaymentProvider.SubscriptionDetail(stripeSubId, "active", cancelAtPeriodEnd, null,
                        PERIOD_END_EPOCH, null, java.util.Map.of()))
                .when(stripePaymentProvider).retrieveSubscriptionDetail(stripeSubId);
    }

    @Test
    @DisplayName("安全網: DB=予約中（ELIGIBILITY_LOST）・Stripe=予約なしのずれを、日次バッチが新しいキーの true で収束させる。揃ったあとは何もしない")
    void 安全網_適格喪失のずれを収束させる() {
        Long bene = newUser("net-el");
        UUID sub = newContract(ScopeKind.TEAM, teamId, bene, bene, MembershipSubscriptionStatus.ACTIVE, "sub_el_net1");
        markScheduled(sub, MembershipSubscriptionCancelReason.ELIGIBILITY_LOST);
        stubStripeDetail("sub_el_net1", false);

        reconcileBatchService.reconcile();

        verify(stripePaymentProvider, times(1)).cancelSubscriptionAtPeriodEnd(
                eq("sub_el_net1"), startsWith("sub-elig-resync-"));
        assertThat(reload(sub).getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.ELIGIBILITY_LOST);

        stubStripeDetail("sub_el_net1", true);
        reconcileBatchService.reconcile();
        verify(stripePaymentProvider, times(1)).cancelSubscriptionAtPeriodEnd(eq("sub_el_net1"), anyString());
    }

    @Test
    @DisplayName("安全網: DB=予約中（USER）・Stripe=予約なしでも、本人の意思として Stripe を true に揃える")
    void 安全網_本人解約のずれも収束させる() {
        Long bene = newUser("net-user");
        UUID sub = newContract(ScopeKind.TEAM, teamId, bene, bene, MembershipSubscriptionStatus.ACTIVE, "sub_el_net2");
        markScheduled(sub, MembershipSubscriptionCancelReason.USER);
        stubStripeDetail("sub_el_net2", false);

        reconcileBatchService.reconcile();

        verify(stripePaymentProvider, times(1)).cancelSubscriptionAtPeriodEnd(
                eq("sub_el_net2"), startsWith("sub-elig-resync-"));
    }

    @Test
    @DisplayName("安全網: 払い手退会の復旧（RESTORING）の最中は、Stripe が false でも突き合わせない（復旧の意図した状態）")
    void 安全網_復旧中は突き合わせない() {
        Long payer = newUser("net-rest-payer");
        Long bene = newUser("net-rest-bene");
        member(bene, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        UUID sub = newContract(ScopeKind.TEAM, teamId, bene, payer, MembershipSubscriptionStatus.ACTIVE, "sub_el_net3");
        markScheduled(sub, MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL);
        insertPayerWithdrawalRecord(sub, payer, "sub_el_net3", MembershipPayerWithdrawalCancellationStatus.RESTORING);
        stubStripeDetail("sub_el_net3", false);

        reconcileBatchService.reconcile();

        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(eq("sub_el_net3"), anyString());
    }

    @Test
    @DisplayName("安全網: Stripe の状態を取得できない（null）ときは何もしない。DB=予約中で Stripe=予約中なら何もしない")
    void 安全網_取得できないか揃っていれば何もしない() {
        Long a = newUser("net-null");
        newContract(ScopeKind.TEAM, teamId, a, a, MembershipSubscriptionStatus.ACTIVE, "sub_el_net4");
        markScheduledByStripeId("sub_el_net4", MembershipSubscriptionCancelReason.USER);
        Long b = newUser("net-same");
        newContract(ScopeKind.TEAM, teamId, b, b, MembershipSubscriptionStatus.ACTIVE, "sub_el_net5");
        markScheduledByStripeId("sub_el_net5", MembershipSubscriptionCancelReason.ELIGIBILITY_LOST);
        stubStripeDetail("sub_el_net5", true);

        reconcileBatchService.reconcile();

        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(eq("sub_el_net4"), anyString());
        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(eq("sub_el_net5"), anyString());
    }

    @Test
    @DisplayName("SF3: 未予約の走査の開始位置は前回の終了位置（永続化したカーソル）。上限 2 件でも ceil(4/2)+1 回以内に全契約が評価される")
    void SF3_カーソルで全契約が巡る() {
        transactionTemplate.executeWithoutResult(tx ->
                em.createNativeQuery("DELETE FROM membership_eligibility_reconcile_cursors").executeUpdate());
        List<UUID> contracts = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Long u = newUser("cur" + i); // どのスコープにも所属しない＝非適格（未予約のまま残る）
            contracts.add(newContract(ScopeKind.TEAM, teamId, u, u, MembershipSubscriptionStatus.ACTIVE, "sub_el_cur" + i));
        }
        int cap = 2;
        Object target = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(eligibilityLossService);
        Object original = org.springframework.test.util.ReflectionTestUtils.getField(target, "reconcileMaxPerRun");
        org.springframework.test.util.ReflectionTestUtils.setField(target, "reconcileMaxPerRun", cap);
        int runs = (int) Math.ceil(contracts.size() / (double) cap) + 1;
        try {
            for (int run = 0; run < runs; run++) {
                reconcileBatchService.reconcile();
            }
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(target, "reconcileMaxPerRun", original);
        }

        for (UUID id : contracts) {
            assertThat(reload(id).getCancelReason()).as("上限 2 件でも %d 回以内に全契約が評価され予約された", runs)
                    .isEqualTo(MembershipSubscriptionCancelReason.ELIGIBILITY_LOST);
        }
        Number cursorRows = (Number) transactionTemplate.execute(tx ->
                em.createNativeQuery("SELECT COUNT(*) FROM membership_eligibility_reconcile_cursors "
                        + "WHERE cursor_key IN ('ELIGIBILITY_RECONCILE', 'ELIGIBILITY_RECONCILE_RESERVED')")
                        .getSingleResult());
        assertThat(cursorRows.longValue()).as("カーソルはキーごとに 1 行（UNIQUE）").isEqualTo(2L);
        Number unreservedPosition = (Number) transactionTemplate.execute(tx ->
                em.createNativeQuery("SELECT COUNT(*) FROM membership_eligibility_reconcile_cursors "
                        + "WHERE cursor_key = 'ELIGIBILITY_RECONCILE' AND last_id IS NULL").getSingleResult());
        assertThat(unreservedPosition.longValue()).as("末尾まで読み切ったので先頭へ戻っている").isEqualTo(1L);
    }

    @Test
    @DisplayName("SF-A: 予約中の契約は未予約の上限（1 件）と無関係に、1 回のバッチですべて Stripe と突き合わせて収束させる")
    void SFA_予約中の契約は上限と無関係に毎回すべて突き合わせる() {
        List<String> stripeIds = List.of("sub_el_sfa0", "sub_el_sfa1", "sub_el_sfa2");
        for (String stripeId : stripeIds) {
            Long u = newUser(stripeId);
            newContract(ScopeKind.TEAM, teamId, u, u, MembershipSubscriptionStatus.ACTIVE, stripeId);
            markScheduledByStripeId(stripeId, MembershipSubscriptionCancelReason.USER);
            stubStripeDetail(stripeId, false);
        }
        Object target = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(eligibilityLossService);
        Object original = org.springframework.test.util.ReflectionTestUtils.getField(target, "reconcileMaxPerRun");
        org.springframework.test.util.ReflectionTestUtils.setField(target, "reconcileMaxPerRun", 1);
        try {
            reconcileBatchService.reconcile();
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(target, "reconcileMaxPerRun", original);
        }

        for (String stripeId : stripeIds) {
            verify(stripePaymentProvider, times(1)).cancelSubscriptionAtPeriodEnd(
                    eq(stripeId), startsWith("sub-elig-resync-"));
        }
    }

    @Test
    @DisplayName("MF-A: 突き合わせの true 送信の最中に払い手退会の復旧が着手して Stripe=false・DB=解除になっても、DB=解除・Stripe=true・意図なしを永続させず、次回に収束する（適格）")
    void MFA_突き合わせの最中に復旧が着手しても次回に収束する_適格() {
        Long payer = newUser("mfa-payer");
        Long bene = newUser("mfa-bene");
        member(bene, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        UUID sub = windowedResync(payer, bene, "sub_el_mfa1");

        MembershipSubscriptionEntity afterWindow = reload(sub);
        assertThat(afterWindow.getCancelAtPeriodEnd()).as("復旧が DB の予約を外した").isFalse();
        assertThat(afterWindow.getEligibilityCancelIntentId())
                .as("復旧の着手が意図を振り直した＝遅れて届く true の痕跡が残る").isNotNull();

        stubStripeDetail("sub_el_mfa1", true); // 窓なしの 2 回目
        reconcileBatchService.reconcile();

        verify(stripePaymentProvider, times(1)).revertSubscriptionCancelAtPeriodEnd(
                eq("sub_el_mfa1"), startsWith("sub-elig-revert-"));
        MembershipSubscriptionEntity converged = reload(sub);
        assertThat(converged.getEligibilityCancelIntentId()).isNull();
        assertThat(converged.getCancelAtPeriodEnd()).isFalse();
    }

    @Test
    @DisplayName("MF-A: 同じ窓で受益者が非適格なら、次回に新しい意図で true を発行して DB も予約する（Stripe=true・DB=予約が揃う）")
    void MFA_突き合わせの最中に復旧が着手しても次回に収束する_非適格() {
        Long payer = newUser("mfa2-payer");
        Long bene = newUser("mfa2-bene"); // どのスコープにも所属しない＝非適格
        UUID sub = windowedResync(payer, bene, "sub_el_mfa2");

        // 同じ回の残りの判定（非適格）が、振り直された意図を引き継いで true を発行し DB も予約する場合もある。
        // どちらでも、次回までに「DB=予約・Stripe=予約中」で揃い、意図は残らない。
        stubStripeDetail("sub_el_mfa2", true);
        reconcileBatchService.reconcile();

        MembershipSubscriptionEntity converged = reload(sub);
        assertThat(converged.getCancelAtPeriodEnd()).isTrue();
        assertThat(converged.getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.ELIGIBILITY_LOST);
        assertThat(converged.getEligibilityCancelIntentId()).isNull();
    }

    /**
     * 払い手退会由来で予約中の契約に対して日次バッチを 1 回走らせる。突き合わせは Stripe を先に読み（予約なしのずれ）、
     * 意図を記録して true を送る。その送信の最中（Stripe の true が届く前後）に払い手退会の復旧が着手・確定する窓を、
     * モックの中で復旧の 2 段（prepareRestore・applyRestore）を実行して再現する（復旧は Stripe を false にして DB を外す）。
     */
    private UUID windowedResync(Long payer, Long bene, String stripeSubId) {
        UUID sub = newContract(ScopeKind.TEAM, teamId, bene, payer, MembershipSubscriptionStatus.ACTIVE, stripeSubId);
        markScheduled(sub, MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL);
        insertPayerWithdrawalRecord(sub, payer, stripeSubId);
        stubStripeDetail(stripeSubId, false);
        when(stripePaymentProvider.cancelSubscriptionAtPeriodEnd(eq(stripeSubId), startsWith("sub-elig-resync-")))
                .thenAnswer(inv -> {
                    var prepared = payerWithdrawalTxService.prepareRestore(sub, payer).orElseThrow();
                    payerWithdrawalTxService.applyRestore(sub, payer, prepared.withdrawalAttemptId());
                    return new StripePaymentProvider.SubscriptionInfo(stripeSubId, "active", PERIOD_END_EPOCH);
                });

        reconcileBatchService.reconcile();

        verify(stripePaymentProvider, times(1)).cancelSubscriptionAtPeriodEnd(
                eq(stripeSubId), startsWith("sub-elig-resync-"));
        return sub;
    }

    @Test
    @DisplayName("4 回目 SF: 突き合わせの意図は、自分で作ったときだけ created=true。既存の意図を使い回したときは created=false で、契約の意図は変わらない")
    void SF_突き合わせは既存の意図を使い回したら自分のものとして扱わない() {
        Long bene = newUser("tkt-bene");
        UUID sub = newContract(ScopeKind.TEAM, teamId, bene, bene, MembershipSubscriptionStatus.ACTIVE, "sub_el_tkt");
        markScheduled(sub, MembershipSubscriptionCancelReason.USER);

        var first = eligibilityLossTxService.prepareResync(sub).orElseThrow();
        var second = eligibilityLossTxService.prepareResync(sub).orElseThrow();

        assertThat(first.created()).isTrue();
        assertThat(second.created()).as("既存の意図（別の発行が使っている可能性がある）は自分で作ったものではない").isFalse();
        assertThat(second.intentId()).isEqualTo(first.intentId());
        assertThat(reload(sub).getEligibilityCancelIntentId()).isEqualTo(first.intentId());
    }

    @Test
    @DisplayName("4 回目 SF: 突き合わせの準備は、DB が未予約のとき・復旧（RESTORING）の最中は空を返し、意図を作らない")
    void SF_突き合わせの準備は予約が外れていたら空() {
        Long payer = newUser("tkt2-payer");
        Long bene = newUser("tkt2-bene");
        UUID unscheduled = newContract(ScopeKind.TEAM, teamId, bene, payer, MembershipSubscriptionStatus.ACTIVE, "sub_el_tkt2");
        assertThat(eligibilityLossTxService.prepareResync(unscheduled)).isEmpty();
        assertThat(reload(unscheduled).getEligibilityCancelIntentId()).isNull();

        Long bene3 = newUser("tkt3-bene");
        UUID restoring = newContract(ScopeKind.TEAM, teamId, bene3, payer, MembershipSubscriptionStatus.ACTIVE, "sub_el_tkt3");
        markScheduled(restoring, MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL);
        insertPayerWithdrawalRecord(restoring, payer, "sub_el_tkt3", MembershipPayerWithdrawalCancellationStatus.RESTORING);
        assertThat(eligibilityLossTxService.prepareResync(restoring)).isEmpty();
        assertThat(reload(restoring).getEligibilityCancelIntentId()).isNull();
    }

    @Test
    @DisplayName("4 回目 SF: Stripe と揃っている予約中の契約には、意図を記録しない（書き込みもロックも掛けない）")
    void SF_揃っている契約には意図を記録しない() {
        Long bene = newUser("same-bene");
        UUID sub = newContract(ScopeKind.TEAM, teamId, bene, bene, MembershipSubscriptionStatus.ACTIVE, "sub_el_same");
        markScheduled(sub, MembershipSubscriptionCancelReason.USER);
        stubStripeDetail("sub_el_same", true);
        // 記録されたかを見るため、突き合わせの最中の契約の意図を観測する
        java.util.concurrent.atomic.AtomicReference<UUID> seen = new java.util.concurrent.atomic.AtomicReference<>();
        Mockito.doAnswer(inv -> {
            seen.set(reload(sub).getEligibilityCancelIntentId());
            return new StripePaymentProvider.SubscriptionDetail("sub_el_same", "active", true, null,
                    PERIOD_END_EPOCH, null, java.util.Map.of());
        }).when(stripePaymentProvider).retrieveSubscriptionDetail("sub_el_same");

        reconcileBatchService.reconcile();

        assertThat(seen.get()).isNull();
        assertThat(reload(sub).getEligibilityCancelIntentId()).isNull();
        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(eq("sub_el_same"), anyString());
    }

    @Test
    @DisplayName("SF-E: 突き合わせで Stripe が incomplete_expired なら true を送らず、404 でも送らない。どちらも意図は残さない")
    void SFE_終端のStripeには送らない() {
        Long a = newUser("sfe-a");
        UUID subA = newContract(ScopeKind.TEAM, teamId, a, a, MembershipSubscriptionStatus.ACTIVE, "sub_el_sfe1");
        markScheduled(subA, MembershipSubscriptionCancelReason.USER);
        when(stripePaymentProvider.retrieveSubscriptionDetail("sub_el_sfe1")).thenReturn(
                new StripePaymentProvider.SubscriptionDetail("sub_el_sfe1", "incomplete_expired", false, null,
                        PERIOD_END_EPOCH, null, java.util.Map.of()));
        Long b = newUser("sfe-b");
        UUID subB = newContract(ScopeKind.TEAM, teamId, b, b, MembershipSubscriptionStatus.ACTIVE, "sub_el_sfe2");
        markScheduled(subB, MembershipSubscriptionCancelReason.USER);
        when(stripePaymentProvider.retrieveSubscriptionDetail("sub_el_sfe2")).thenThrow(
                new com.mannschaft.app.common.BusinessException(
                        com.mannschaft.app.payment.PaymentErrorCode.STRIPE_API_ERROR,
                        new com.stripe.exception.InvalidRequestException("No such subscription", null, "req_1",
                                "resource_missing", 404, null)));

        reconcileBatchService.reconcile();

        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(eq("sub_el_sfe1"), anyString());
        verify(stripePaymentProvider, never()).cancelSubscriptionAtPeriodEnd(eq("sub_el_sfe2"), anyString());
        assertThat(reload(subA).getEligibilityCancelIntentId()).isNull();
        assertThat(reload(subB).getEligibilityCancelIntentId()).isNull();
    }

    @Test
    @DisplayName("SF-D: 突き合わせの Stripe 取得が失敗しても、払い手退会由来の予約の ELIGIBILITY_LOST への上書き（適格の判定）は続く")
    void SFD_突き合わせの失敗は適格の判定を止めない() {
        Long payer = newUser("sfd-payer");
        Long bene = newUser("sfd-bene"); // 非適格
        UUID sub = newContract(ScopeKind.TEAM, teamId, bene, payer, MembershipSubscriptionStatus.ACTIVE, "sub_el_sfd");
        markScheduled(sub, MembershipSubscriptionCancelReason.PAYER_WITHDRAWAL);
        insertPayerWithdrawalRecord(sub, payer, "sub_el_sfd");
        when(stripePaymentProvider.retrieveSubscriptionDetail("sub_el_sfd")).thenThrow(
                new com.mannschaft.app.common.BusinessException(
                        com.mannschaft.app.payment.PaymentErrorCode.STRIPE_API_ERROR));

        reconcileBatchService.reconcile();

        assertThat(reload(sub).getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.ELIGIBILITY_LOST);
    }

    private void markScheduledByStripeId(String stripeSubId, MembershipSubscriptionCancelReason reason) {
        transactionTemplate.executeWithoutResult(tx ->
                em.createNativeQuery("UPDATE membership_subscriptions SET cancel_at_period_end = 1, "
                                + "cancel_reason = :r WHERE stripe_subscription_id = :s")
                        .setParameter("r", reason.name()).setParameter("s", stripeSubId).executeUpdate());
    }

    // ════════════════════════════════════════════════════════════════
    // 配線（イベント → リスナー → 再判定）
    // ════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("配線: 所属終了イベント（MembershipEndedEvent）の commit 後に、非同期リスナーが契約を期末解約する")
    void 配線_所属終了イベントで予約される() throws Exception {
        Long bene = newUser("wire-ended");
        member(bene, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        UUID sub = newContract(ScopeKind.TEAM, teamId, bene, bene, MembershipSubscriptionStatus.ACTIVE, "sub_el_wire");
        leaveScope(bene, teamId);

        transactionTemplate.executeWithoutResult(tx ->
                eventPublisher.publishEvent(new MembershipEndedEvent(bene, ScopeType.TEAM, teamId)));

        awaitUntil(() -> reload(sub).getCancelAtPeriodEnd());
        assertThat(reload(sub).getCancelReason()).isEqualTo(MembershipSubscriptionCancelReason.ELIGIBILITY_LOST);
    }

    // ════════════════════════════════════════════════════════════════
    // フィクスチャ
    // ════════════════════════════════════════════════════════════════

    private List<MembershipEligibilityLossNotificationEvent> lossNotifications() {
        return applicationEvents.stream(MembershipEligibilityLossNotificationEvent.class).toList();
    }

    private void awaitUntil(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 20_000L;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(200L);
        }
        assertThat(condition.getAsBoolean()).as("非同期リスナーの処理が 20 秒以内に完了しなかった").isTrue();
    }

    private void member(Long userId, ScopeType scopeType, Long scopeId, RoleKind roleKind) {
        transactionTemplate.executeWithoutResult(tx ->
                MembershipTestHelper.insertMembership(em, userId, scopeType, scopeId, roleKind));
    }

    private void leaveScope(Long userId, Long scopeId) {
        transactionTemplate.executeWithoutResult(tx ->
                em.createNativeQuery("UPDATE memberships SET left_at = NOW() WHERE user_id = :uid "
                                + "AND scope_id = :sid AND left_at IS NULL")
                        .setParameter("uid", userId).setParameter("sid", scopeId).executeUpdate());
    }

    private void demoteToSupporter(Long userId, Long scopeId) {
        transactionTemplate.executeWithoutResult(tx ->
                em.createNativeQuery("UPDATE memberships SET role_kind = 'SUPPORTER' WHERE user_id = :uid "
                                + "AND scope_id = :sid AND left_at IS NULL")
                        .setParameter("uid", userId).setParameter("sid", scopeId).executeUpdate());
    }

    private void setMemberOnly(Long team, Long org, boolean memberOnly) {
        transactionTemplate.executeWithoutResult(tx -> {
            em.createNativeQuery("DELETE FROM payment_beneficiary_settings WHERE "
                            + (team != null ? "team_id" : "organization_id") + " = :id")
                    .setParameter("id", team != null ? team : org).executeUpdate();
            em.createNativeQuery("INSERT INTO payment_beneficiary_settings "
                            + "(id, team_id, organization_id, beneficiary_member_only, created_at, updated_at) "
                            + "VALUES (UNHEX(REPLACE(UUID(),'-','')), :t, :o, :m, NOW(), NOW())")
                    .setParameter("t", team).setParameter("o", org).setParameter("m", memberOnly ? 1 : 0)
                    .executeUpdate();
        });
    }

    private void markScheduled(UUID subscriptionId, MembershipSubscriptionCancelReason reason) {
        transactionTemplate.executeWithoutResult(tx ->
                em.createNativeQuery("UPDATE membership_subscriptions SET cancel_at_period_end = 1, "
                                + "cancel_reason = :r WHERE id = :id")
                        .setParameter("r", reason.name()).setParameter("id", subscriptionId).executeUpdate());
    }

    private void insertPayerWithdrawalRecord(UUID subscriptionId, Long payer, String stripeSubId) {
        insertPayerWithdrawalRecord(subscriptionId, payer, stripeSubId,
                MembershipPayerWithdrawalCancellationStatus.SUCCEEDED);
    }

    private void insertPayerWithdrawalRecord(UUID subscriptionId, Long payer, String stripeSubId,
                                             MembershipPayerWithdrawalCancellationStatus status) {
        transactionTemplate.executeWithoutResult(tx ->
                cancellationRepository.saveAndFlush(MembershipPayerWithdrawalCancellationEntity.builder()
                        .subscriptionId(subscriptionId)
                        .payerUserId(payer)
                        .withdrawalAttemptAt(Instant.now())
                        .withdrawalAttemptId(UUID.randomUUID())
                        .withdrawalAttemptToken(UUID.randomUUID())
                        .stripeSubscriptionId(stripeSubId)
                        .status(status)
                        .attemptCount(1)
                        .scheduledAt(Instant.now())
                        .createdAt(Instant.now())
                        .updatedAt(Instant.now())
                        .build()));
    }

    private UUID newContract(ScopeKind kind, Long scopeId, Long beneficiary, Long payer,
                             MembershipSubscriptionStatus status, String stripeSubId) {
        UUID id = transactionTemplate.execute(tx -> membershipSubscriptionRepository.saveAndFlush(
                MembershipSubscriptionEntity.builder()
                        .paymentItemId(900_520L)
                        .beneficiaryUserId(beneficiary)
                        .payerUserId(payer)
                        .scopeKind(kind)
                        .scopeId(scopeId)
                        .payeeConnectAccountId(UUID.randomUUID())
                        .billingInterval(BillingInterval.MONTHLY)
                        .status(status)
                        .feePolicyKey("DEFAULT")
                        .faceAmount(3_000)
                        .currency("JPY")
                        .stripeSubscriptionId(stripeSubId)
                        .currentPeriodStart(LocalDate.of(2026, 12, 1))
                        .currentPeriodEnd(LocalDate.of(2026, 12, 31))
                        .cancelAtPeriodEnd(false)
                        .build()).getId());
        createdContracts.add(id);
        return id;
    }

    private MembershipSubscriptionEntity reload(UUID id) {
        return transactionTemplate.execute(tx -> {
            em.clear();
            return membershipSubscriptionRepository.findById(id).orElseThrow();
        });
    }

    private Long newUser(String tag) {
        Long id = transactionTemplate.execute(tx -> {
            String email = "elig-loss-" + tag + "-" + System.nanoTime() + "@example.com";
            var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
            em.createNativeQuery(
                            "INSERT INTO users ("
                                    + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                    + "is_searchable, handle_searchable, contact_approval_required, "
                                    + "online_visibility, dm_receive_from, encryption_key_version, "
                                    + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                    + "care_notification_enabled, offline_only, "
                                    + "created_at, updated_at) "
                                    + "VALUES (:email, :emailLookup, 'EL', 'テスト', 'EL テスト', 'ACTIVE', "
                                    + "1, 1, 1, 'NOBODY', 'ANYONE', 1, "
                                    + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                    .setParameter("email", emailColumns.ciphertext())
                    .setParameter("emailLookup", emailColumns.lookup())
                    .executeUpdate();
            return MembershipTestHelper.findUserIdByEmail(em, email);
        });
        createdUsers.add(id);
        return id;
    }

    private Long insertTeam(String name) {
        String unique = name + "-" + System.nanoTime();
        em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "created_at, updated_at) VALUES (:name, 'PUBLIC', 1, 0, 0, "
                        + "CONCAT('t-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", unique).executeUpdate();
        Long id = ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", unique).getSingleResult()).longValue();
        createdTeams.add(id);
        return id;
    }

    private Long insertOrganization(String name) {
        String unique = name + "-" + System.nanoTime();
        em.createNativeQuery("INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                        + "supporter_enabled, version, slug, created_at, updated_at) "
                        + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                        + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", unique).executeUpdate();
        Long id = ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", unique).getSingleResult()).longValue();
        createdOrgs.add(id);
        return id;
    }
}
