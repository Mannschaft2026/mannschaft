package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.payment.PaymentItemType;
import com.mannschaft.app.payment.connect.ConnectAccountEntity;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.connect.OnboardingStatus;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.payment.entity.PaymentRequestEntity;
import com.mannschaft.app.payment.repository.PaymentItemRepository;
import com.mannschaft.app.payment.repository.PaymentRequestRepository;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-W4: payment（チームの支払い系の読み取り 13 経路）の親チーム上限の回帰 IT（F00 §20.9 AC-0159-25）。
 *
 * <p>表（{@code payment.yaml}）で 8 区分を固定し、加えて次を個別に検証する。</p>
 * <ul>
 *   <li>在籍を失って {@code user_roles} に ADMIN だけ残った者（管理者専用経路の高速パス）にも上限が掛かる。
 *       公開チームでは従来どおり読める（挙動不変）。</li>
 *   <li>他チームの支払い項目 ID を自チームの URL で引いても CSV・支払い一覧が返らない（越境）。</li>
 * </ul>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-W4 payment 親チーム上限 回帰 IT（AC-0159-25）")
class PaymentScopeContentAccessMatrixIT extends AbstractScopeContentStaleAdminMatrixIT {

    @Autowired private PaymentItemRepository paymentItemRepository;
    @Autowired private PaymentRequestRepository paymentRequestRepository;
    @Autowired private ConnectAccountRepository connectAccountRepository;
    @Autowired private PlatformTransactionManager tm;

    private Long itemId;
    private Long otherTeamItemId;
    private UUID requestId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "payment.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@item" -> String.valueOf(itemId);
            case "@request" -> String.valueOf(requestId);
            default -> super.resolveParam(name, value);
        };
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        itemId = paymentItemRepository.save(PaymentItemEntity.builder()
                .teamId(fx.teamId).name("上限試練の年会費").type(PaymentItemType.ANNUAL_FEE)
                .amount(new BigDecimal("3000.00")).currency("JPY").build()).getId();
        otherTeamItemId = paymentItemRepository.save(PaymentItemEntity.builder()
                .teamId(fx.otherTeamId).name("上限試練の他チーム年会費").type(PaymentItemType.ANNUAL_FEE)
                .amount(new BigDecimal("5000.00")).currency("JPY").build()).getId();
        requestId = paymentRequestRepository.save(PaymentRequestEntity.builder()
                .organizationId(fx.parentOrgId).issuerScopeKind(ScopeKind.ORG).issuerScopeId(fx.parentOrgId)
                .payerScopeKind(ScopeKind.TEAM).payerScopeId(fx.teamId).payeeConnectAccountId(UUID.randomUUID())
                .title("上限試練の請求").faceAmount(1000).dueDate(LocalDate.now().plusDays(30)).build()).getId();
        // 月次手数料明細は Connect アカウントが無いと不在（404）になる既存の前提。管理者の 2xx を見るために置く
        connectAccountRepository.save(ConnectAccountEntity.builder()
                .scopeKind(ScopeKind.TEAM).scopeId(fx.teamId).stripeAccountId("acct_c59" + fx.teamId)
                .onboardingStatus(OnboardingStatus.READY).chargesEnabled(true).payoutsEnabled(true)
                .country("JP").defaultCurrency("JPY")
                .createdAt(java.time.LocalDateTime.now()).updatedAt(java.time.LocalDateTime.now()).build());
        seedStaleAdmin(fx);
    }

    /** 作成したテストデータだけを消す（フィクスチャ本体の後始末は基底クラス）。 */
    @AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM payment_items WHERE id IN (:ids)")
                    .setParameter("ids", List.of(itemId, otherTeamItemId)).executeUpdate();
            em.createNativeQuery("DELETE FROM connect_accounts WHERE scope_kind = 'TEAM' AND scope_id = :id")
                    .setParameter("id", fixture.teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM payment_requests WHERE payer_scope_id = :id")
                    .setParameter("id", fixture.teamId).executeUpdate();
        });
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一（AC-0159-25 回帰）")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    @Test
    @DisplayName("AC-0159-25: 在籍なし・ロール残存の ADMIN は、非公開チームでは全 13 経路で部外者と同一応答（高速パスにも上限）")
    void 在籍なしロール残存の管理者は非公開チームで部外者と同一応答() throws Exception {
        ScopeContentMatrixTable table = ScopeContentMatrixTable.load(matrixFile());
        for (ScopeContentMatrixTable.Route route : table.routes()) {
            Response outsider = perform(route, Actor.OUTSIDER);
            assertThat(isRejection(outsider)).as("%s 部外者は拒否: %s", route.id(), outsider).isTrue();
            Response stale = performAsUser(route, staleAdminId);
            assertThat(sameAsOutsider(stale, outsider))
                    .as("%s 在籍なし・ロール残存の ADMIN は部外者と同一応答: stale=%s outsider=%s", route.id(), stale, outsider)
                    .isTrue();
        }
    }

    @Test
    @DisplayName("AC-0159-25 回帰: 公開チームでは在籍なし・ロール残存の ADMIN の管理者専用経路は本戦役前どおり読める（上限は非公開チームだけ）")
    void 公開チームでは従来どおり() throws Exception {
        setTeamVisibility("SUPPORTERS_AND_ABOVE");
        ScopeContentMatrixTable.Route route = new ScopeContentMatrixTable.Route("fee-statement", "GET",
                "/api/v1/teams/{teamId}/fee-statements", Map.of(), Map.of());
        Response stale = performAsUser(route, staleAdminId);
        assertThat(stale.status()).as("公開チームでは従来どおり 2xx: %s", stale).isBetween(200, 299);
    }

    @Test
    @DisplayName("AC-0159-25: 不在 ID への応答は公開範囲によらず一致する（正当な閲覧者についての契約。CSV は上限を存在確認より先に判定するため元管理者を除く）")
    void 不在IDの応答は公開範囲で変わらない() throws Exception {
        List<String> absentPaths = List.of(
                "/api/v1/teams/{teamId}/payment-requests/" + UUID.randomUUID(),
                "/api/v1/teams/{teamId}/payment-items/" + Long.MAX_VALUE + "/payments/export",
                "/api/v1/teams/{teamId}/payment-items/" + Long.MAX_VALUE + "/payments");
        for (String path : absentPaths) {
            ScopeContentMatrixTable.Route route = new ScopeContentMatrixTable.Route("absent", "GET", path, Map.of(), Map.of());
            // 在籍の無い利用者（部外者・在籍なし・ロール残存の ADMIN）。在籍サポーターは公開チームでは会員として扱われるため対象外
            // CSV（R-payment-9）は上限を項目を探すより前に判定する（PR-ALIC-BE の裁定）。元管理者は非公開チームでは
            // 実在・不在によらず部外者と同じ拒否になるため、この契約は正当な閲覧者（MEMBER 以上）について見る
            List<Long> users = path.endsWith("/payments/export")
                    ? List.of(fixture.user(Actor.ADMIN), fixture.user(Actor.DEPUTY_ADMIN), fixture.user(Actor.MEMBER),
                            fixture.user(Actor.OUTSIDER))
                    : List.of(staleAdminId, fixture.user(Actor.OUTSIDER));
            for (Long user : users) {
                Response capped = performAsUser(route, user);
                setTeamVisibility("SUPPORTERS_AND_ABOVE");
                Response open;
                try {
                    open = performAsUser(route, user);
                } finally {
                    setTeamVisibility("MEMBERS_AND_ABOVE");
                }
                assertThat(sameAsOutsider(capped, open))
                        .as("%s 利用者 %s: 不在 ID の応答は公開範囲で変わらない capped=%s open=%s", path, user, capped, open)
                        .isTrue();
            }
        }
    }

    @Test
    @DisplayName("PR-ALIC-BE R-payment-9: 非公開チームの支払い明細 CSV は、元管理者が実在・不在どちらの項目 ID を引いても部外者と同一応答（実在を推測させない）")
    void 元管理者のCSVは実在不在によらず部外者と同一応答() throws Exception {
        String csv = "/api/v1/teams/{teamId}/payment-items/%d/payments/export";
        for (Long id : List.of(itemId, Long.MAX_VALUE)) {
            ScopeContentMatrixTable.Route route = new ScopeContentMatrixTable.Route("csv-" + id, "GET",
                    csv.formatted(id), Map.of(), Map.of());
            Response outsider = perform(route, Actor.OUTSIDER);
            Response stale = performAsUser(route, staleAdminId);
            assertThat(isRejection(stale)).as("項目 %d 元管理者は拒否: %s", id, stale).isTrue();
            assertThat(sameAsOutsider(stale, outsider))
                    .as("項目 %d 元管理者は部外者と同一応答: stale=%s outsider=%s", id, stale, outsider).isTrue();
        }
    }

    @Test
    @DisplayName("越境: 他チームの支払い項目 ID を自チーム URL で引いても CSV・支払い一覧は返らず、存在しない ID と同一応答")
    void 他チームの項目IDは存在しないIDと同一応答() throws Exception {
        String csv = "/api/v1/teams/{teamId}/payment-items/%d/payments/export";
        String list = "/api/v1/teams/{teamId}/payment-items/%d/payments";
        for (String template : List.of(csv, list)) {
            ScopeContentMatrixTable.Route other = new ScopeContentMatrixTable.Route("idor-other", "GET",
                    template.formatted(otherTeamItemId), Map.of(), Map.of());
            ScopeContentMatrixTable.Route absent = new ScopeContentMatrixTable.Route("idor-absent", "GET",
                    template.formatted(Long.MAX_VALUE), Map.of(), Map.of());
            for (Actor actor : List.of(Actor.ADMIN, Actor.DEPUTY_ADMIN)) {
                Response r = perform(other, actor);
                Response a = perform(absent, actor);
                assertThat(isRejection(r)).as("%s 他チーム項目は拒否: %s", actor, r).isTrue();
                assertThat(sameAsOutsider(r, a)).as("%s 他チーム項目は不在 ID と同一応答: %s / %s", actor, r, a).isTrue();
                assertThat(r.body()).as("他チームの項目名を返さない").doesNotContain("上限試練の他チーム年会費");
            }
        }
    }

}
