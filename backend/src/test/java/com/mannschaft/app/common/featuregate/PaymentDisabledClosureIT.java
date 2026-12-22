package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 決済無効（範囲外の閉鎖中）の範囲内の振る舞い（戦役 CMP-261201-2347 陣 A3-2）の実 HTTP 統合試験。
 *
 * <ul>
 *   <li>閉鎖中でも退会（範囲内）は成功する。退会受付後の決済連携（{@code WithdrawalStripeHandler}）は
 *       {@code AFTER_COMMIT} の非同期で、Stripe 未設定（試験環境）・決済閉鎖中でも退会そのものを失敗させない。</li>
 *   <li>通知クレジットの購入（パッケージ一覧・Checkout）は閉鎖キーが ON なら従来どおり（回帰）。閉鎖中の 403 は
 *       {@link ExtendedScopeClosureIT} の代表表（AC1/AC2）で三様（権限あり・権限なし・他テナント）を固める。</li>
 * </ul>
 *
 * <h2>構成キーを増やさない（規約31）</h2>
 * <p>override を置かず、基底 {@link AbstractMySqlIntegrationTest} の共有コンテキストに乗る（{@link ExtendedScopeClosureIT} と同じ構成）。</p>
 */
@DisplayName("決済無効（閉鎖中）の範囲内の振る舞い（陣 A3-2）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class PaymentDisabledClosureIT extends AbstractMySqlIntegrationTest {

    private static final long ORG_ADMIN_ID = 926_120_601L;
    private static final long ORG_MEMBER_ID = 926_120_602L;
    private static final long WITHDRAWING_USER_ID = 926_120_603L;
    private static final List<Long> USER_IDS = List.of(ORG_ADMIN_ID, ORG_MEMBER_ID, WITHDRAWING_USER_ID);
    private static final String FIXTURE_SLUG_PREFIX = "a3-2-payment-";

    private static Long orgId;

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    @BeforeEach
    void ensureFixture() {
        if (orgId != null && count("SELECT COUNT(*) FROM organizations WHERE id = ?", orgId) > 0) {
            return;
        }
        orgId = new TransactionTemplate(transactionManager).execute(tx -> {
            Long id = TeamOrgFixtureHelper.insertOrganization(em, "A3-2 決済無効 組織",
                    FIXTURE_SLUG_PREFIX + UUID.randomUUID().toString().substring(0, 8));
            for (long userId : new long[]{ORG_ADMIN_ID, ORG_MEMBER_ID}) {
                MembershipTestHelper.insertActiveUser(em, userId);
            }
            MembershipTestHelper.insertMembership(em, ORG_ADMIN_ID, ScopeType.ORGANIZATION, id, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, ORG_ADMIN_ID, "ADMIN", null, id);
            MembershipTestHelper.insertMembership(em, ORG_MEMBER_ID, ScopeType.ORGANIZATION, id, RoleKind.MEMBER);
            return id;
        });
    }

    /**
     * この試験の利用者（固定 ID）を指す行を、{@code user_id} 列を持つ全テーブルから消す（退会で監査記録などが増えるため）。
     * 組織は slug 接頭辞で自分の行だけを特定する。
     */
    @AfterAll
    static void cleanup(@Autowired JdbcTemplate jdbc) {
        String ids = USER_IDS.stream().map(String::valueOf).reduce((a, b) -> a + "," + b).orElseThrow();
        List<String> tables = jdbc.queryForList(
                "SELECT TABLE_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() "
                        + "AND COLUMN_NAME = 'user_id' AND TABLE_NAME <> 'users' "
                        + "AND TABLE_NAME IN (SELECT TABLE_NAME FROM information_schema.TABLES "
                        + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_TYPE = 'BASE TABLE')", String.class);
        for (String table : tables) {
            jdbc.update("DELETE FROM `" + table + "` WHERE user_id IN (" + ids + ")");
        }
        jdbc.update("DELETE FROM users WHERE id IN (" + ids + ")");
        jdbc.update("DELETE FROM organizations WHERE slug LIKE '" + FIXTURE_SLUG_PREFIX + "%'");
        orgId = null;
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("閉鎖中（決済無効・Stripe 未設定）でも退会の受付は成功し、利用者は退会状態になる")
    void 閉鎖中でも退会は成功する() throws Exception {
        new TransactionTemplate(transactionManager).executeWithoutResult(tx ->
                MembershipTestHelper.insertActiveUser(em, WITHDRAWING_USER_ID));

        mockMvc.perform(delete("/api/v1/users/me").with(as(WITHDRAWING_USER_ID))
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk());

        assertThat(count("SELECT COUNT(*) FROM users WHERE id = ? AND deleted_at IS NOT NULL", WITHDRAWING_USER_ID))
                .as("退会の受付で deleted_at が立つ（決済の閉鎖・Stripe 未設定に巻き込まれない）")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("（回帰）閉鎖キー ON では通知クレジットのパッケージ一覧は認証済みなら 200")
    void 開いていればパッケージ一覧は200() throws Exception {
        mockMvc.perform(get("/api/v1/notification-credits/packages").with(as(ORG_MEMBER_ID)))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("（回帰）閉鎖キー ON では Checkout は従来どおり業務の認可（組織 ADMIN のみ）で拒否される")
    void 開いていればCheckoutは従来の認可() throws Exception {
        mockMvc.perform(post("/api/v1/organizations/" + orgId + "/notification-credits/checkout")
                        .with(as(ORG_MEMBER_ID))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"packageId\":1}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("COMMON_002"));
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("閉鎖中も組織 ADMIN は通知クレジットの残高（無料枠の残量）を見られる。MEMBER は従来どおり拒否")
    void 閉鎖中も残高は見られる() throws Exception {
        mockMvc.perform(get("/api/v1/organizations/" + orgId + "/notification-credits/balance").with(as(ORG_ADMIN_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.freeQuota").value(10000));
        mockMvc.perform(get("/api/v1/organizations/" + orgId + "/notification-credits/balance").with(as(ORG_MEMBER_ID)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value(org.hamcrest.Matchers.not("FEATURE_GATE_001")));
    }

    private static RequestPostProcessor as(long userId) {
        return user(Long.toString(userId)).roles("USER");
    }

    private int count(String sql, Object arg) {
        Integer n = jdbc.queryForObject(sql, Integer.class, arg);
        return n == null ? 0 : n;
    }
}
