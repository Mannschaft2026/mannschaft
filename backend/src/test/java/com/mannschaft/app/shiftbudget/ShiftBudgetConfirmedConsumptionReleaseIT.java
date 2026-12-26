package com.mannschaft.app.shiftbudget;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.budget.BudgetCategoryType;
import com.mannschaft.app.budget.BudgetFiscalYearStatus;
import com.mannschaft.app.budget.BudgetTransactionType;
import com.mannschaft.app.budget.entity.BudgetCategoryEntity;
import com.mannschaft.app.budget.entity.BudgetFiscalYearEntity;
import com.mannschaft.app.budget.entity.BudgetTransactionEntity;
import com.mannschaft.app.budget.repository.BudgetCategoryRepository;
import com.mannschaft.app.budget.repository.BudgetFiscalYearRepository;
import com.mannschaft.app.budget.repository.BudgetTransactionRepository;
import com.mannschaft.app.budget.service.ShiftBudgetMonthlyJournalService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetAllocationEntity;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetConsumptionEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-260910-1558 — 壊れた予算割当の後始末（確定済み消化の一覧・解除）を実 JWT・実認可・実 MySQL で固定する。
 *
 * <h2>根本原因</h2>
 * <p>CMP-260910-1556 の月次締め部分適用で「消化は CONFIRMED・{@code allocation.confirmed_amount} は 0・
 * 月次仕訳は 0 円（または無し）」という割当が残った。割当の確定額表示は<b>集計列</b>
 * {@code confirmed_amount}（0 円）を読み、削除判定は<b>消化レコードの状態</b>（CONFIRMED の有無）を読んでいた。
 * 同じ「確定済み」を 2 つの別の定義で判定していたため、「確定額 0 円なのに確定済みだから消せない」という
 * 矛盾が利用者に見え、しかも確定済み消化を一覧・解除する手段が無かったため後始末が詰んでいた。</p>
 *
 * <h2>AC 対応</h2>
 * <ul>
 *   <li>AC-1 定義の統一: 割当の一覧・詳細・消化サマリの確定額と件数は、削除判定と同じ「生存 CONFIRMED 消化」から導く</li>
 *   <li>AC-2 一覧: BUDGET_ADMIN は割当の確定済み消化・確定合計・会計計上額・解除可否を取得できる</li>
 *   <li>AC-3 解除: 会計未計上の確定済み消化を解除（CANCELLED / MANUAL_REVERSE）でき、監査ログが残り、割当を削除できる</li>
 *   <li>AC-4 安全弁: 会計計上済みの割当は解除を 409 で拒否し何も変えない。確定済み消化が無ければ 409。理由は必須</li>
 *   <li>AC-5 認可: 閲覧権限だけ・他組織・未認証・機能無効は拒否する</li>
 *   <li>AC-7 機能フラグ: {@code feature.shift-budget.enabled=true} で走らせる（CMP-260910-1811 の盲点を繰り返さない）。
 *       テスト共通設定（{@code application-test.yml}）の値に加え、各テストの前に {@link ShiftBudgetProperties} を明示的に有効化する。
 *       構成キー（CMP-261111-0508）を増やさないため、{@code @TestPropertySource} や BeanOverride は持たない</li>
 * </ul>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-260910-1558 確定済み消化の一覧・解除による壊れた割当の後始末")
class ShiftBudgetConfirmedConsumptionReleaseIT extends AbstractMySqlIntegrationTest {

    private static final String BASE = "/api/v1/shift-budget/allocations";
    private static final BigDecimal HALF = new BigDecimal("4800");
    private static final BigDecimal TOTAL = new BigDecimal("9600");
    private static final AtomicLong SLOT_SEQ = new AtomicLong(1_558_000);

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private AuthTokenService tokens;
    @Autowired private UserRepository users;
    @Autowired private BudgetFiscalYearRepository years;
    @Autowired private BudgetCategoryRepository categories;
    @Autowired private BudgetTransactionRepository transactions;
    @Autowired private ShiftBudgetAllocationRepository allocations;
    @Autowired private ShiftBudgetConsumptionRepository consumptions;
    @Autowired private FeatureFlagRepository flags;
    @Autowired private CacheManager caches;
    @Autowired private ShiftBudgetProperties properties;
    @PersistenceContext private EntityManager em;

    private Long org;
    private Long otherOrg;
    private Long admin;
    private Long viewer;
    private Long foreignAdmin;
    private Long year;
    private Long category;
    private boolean oldEnabled;

    @BeforeEach
    void 準備() {
        oldEnabled = properties.isEnabled();
        properties.setEnabled(true);
        clearCaches();
        FeatureFlagTestSupport.enable(flags, caches, "FEATURE_SHIFT_ENABLED");
        org = TeamOrgFixtureHelper.insertOrganization(em, "後始末組織", slug());
        otherOrg = TeamOrgFixtureHelper.insertOrganization(em, "別組織", slug());
        admin = user("予算管理者");
        viewer = user("閲覧のみ");
        foreignAdmin = user("別組織管理者");
        MembershipTestHelper.insertMembership(em, admin, ScopeType.ORGANIZATION, org, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, viewer, ScopeType.ORGANIZATION, org, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, foreignAdmin, ScopeType.ORGANIZATION, otherOrg, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, admin, "ADMIN", null, org);
        MembershipTestHelper.insertUserRole(em, foreignAdmin, "ADMIN", null, otherOrg);
        permission("BUDGET_ADMIN");
        permission("BUDGET_VIEW");
        em.createNativeQuery("INSERT INTO role_permissions (role_id, permission_id, is_default, created_at) "
                + "SELECT r.id, p.id, 1, NOW() FROM roles r CROSS JOIN permissions p "
                + "WHERE r.name = 'ADMIN' AND p.name IN ('BUDGET_ADMIN', 'BUDGET_VIEW') "
                + "AND NOT EXISTS (SELECT 1 FROM role_permissions rp WHERE rp.role_id = r.id AND rp.permission_id = p.id)")
                .executeUpdate();
        grant(viewer, "BUDGET_VIEW");
        year = years.save(BudgetFiscalYearEntity.builder().scopeType("ORGANIZATION").scopeId(org).name("今年度")
                .startDate(LocalDate.of(2026, 4, 1)).endDate(LocalDate.of(2027, 3, 31))
                .status(BudgetFiscalYearStatus.OPEN).createdBy(admin).build()).getId();
        category = categories.saveAndFlush(BudgetCategoryEntity.builder().fiscalYearId(year)
                .name("人件費").categoryType(BudgetCategoryType.EXPENSE).build()).getId();
        em.flush();
    }

    @AfterEach
    void 共有設定を戻す() {
        properties.setEnabled(oldEnabled);
        clearCaches();
    }

    // ═══════════════════════════════════════════════════════════════
    // AC-1 確定額の表示と削除判定を同じ定義に揃える
    // ═══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-1 壊れた割当の詳細・一覧は、削除判定と同じ確定済み消化から確定額と件数を返す")
    void 壊れた割当の確定額は削除判定と同じ定義で返る() throws Exception {
        Long allocationId = seedBrokenAllocation(BigDecimal.ZERO);

        http(get(BASE + "/" + allocationId).header("X-Organization-Id", org), admin)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.confirmed_amount").value(9600))
                .andExpect(jsonPath("$.data.confirmed_consumption_count").value(2));

        JsonNode list = data(get(BASE).header("X-Organization-Id", org), admin);
        JsonNode row = rowOf(list.path("items"), allocationId);
        assertThat(row.path("confirmed_amount").decimalValue())
                .as("集計列の 0 円を出すと『確定額0円なのに確定済み』の矛盾が再発する")
                .isEqualByComparingTo(TOTAL);
        assertThat(row.path("confirmed_consumption_count").asLong()).isEqualTo(2);

        http(delete(BASE + "/" + allocationId).header("X-Organization-Id", org), admin)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("SHIFT_BUDGET_013"));
    }

    @Test
    @DisplayName("AC-1 消化サマリの確定額・見込額も確定済み消化から導く")
    void 消化サマリも同じ定義() throws Exception {
        Long allocationId = seedBrokenAllocation(BigDecimal.ZERO);

        http(get(BASE + "/" + allocationId + "/consumption-summary").header("X-Organization-Id", org), admin)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.confirmed_amount").value(9600))
                .andExpect(jsonPath("$.data.planned_amount").value(0));
    }

    // ═══════════════════════════════════════════════════════════════
    // AC-2 確定済み消化の一覧
    // ═══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-2 会計未計上（0 円仕訳）の割当は、確定済み消化の一覧と『解除できる』が返る")
    void 会計未計上の割当は解除可能として一覧される() throws Exception {
        Long allocationId = seedBrokenAllocation(BigDecimal.ZERO);

        JsonNode data = data(confirmedList(allocationId, org), admin);

        assertThat(data.path("allocation_id").asLong()).isEqualTo(allocationId);
        assertThat(data.path("confirmed_count").asLong()).isEqualTo(2);
        assertThat(data.path("confirmed_amount").decimalValue()).isEqualByComparingTo(TOTAL);
        assertThat(data.path("posted_amount").decimalValue()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(data.path("releasable").asBoolean()).isTrue();
        assertThat(data.path("items")).hasSize(2);
        JsonNode first = data.path("items").get(0);
        assertThat(first.path("id").isNumber()).isTrue();
        assertThat(first.path("user_id").asLong()).isEqualTo(admin);
        assertThat(first.path("amount").decimalValue()).isEqualByComparingTo(HALF);
        assertThat(first.path("confirmed_at").asText())
                .as("起きた瞬間は UTC の Instant（Z 付き）で返す。サーバー既定ゾーンの壁時計 7/1 02:00 は UTC 6/30 17:00")
                .isEqualTo("2026-06-30T17:00:00Z");
    }

    @Test
    @DisplayName("AC-2 会計計上済み（実額の月次仕訳あり）の割当は『解除できない』として一覧される")
    void 会計計上済みの割当は解除不可として一覧される() throws Exception {
        Long allocationId = seedClosedAllocation();

        JsonNode data = data(confirmedList(allocationId, org), admin);

        assertThat(data.path("confirmed_amount").decimalValue()).isEqualByComparingTo(TOTAL);
        assertThat(data.path("posted_amount").decimalValue()).isEqualByComparingTo(TOTAL);
        assertThat(data.path("releasable").asBoolean()).isFalse();
    }

    // ═══════════════════════════════════════════════════════════════
    // AC-3 解除 → 監査ログ → 削除できる
    // ═══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-3 会計未計上の確定済み消化を解除すると取消になり、監査ログが残り、割当を削除できる")
    void 解除すると割当を削除できる() throws Exception {
        Long allocationId = seedBrokenAllocation(BigDecimal.ZERO);
        List<Long> consumptionIds = consumptionIds(allocationId);

        http(release(allocationId, org, "{\"reason\":\"月次締め失敗の後始末\"}"), admin)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allocation_id").value(allocationId))
                .andExpect(jsonPath("$.data.released_count").value(2))
                .andExpect(jsonPath("$.data.released_amount").value(9600));

        em.clear();
        for (Long id : consumptionIds) {
            ShiftBudgetConsumptionEntity c = consumptions.findById(id).orElseThrow();
            assertThat(c.getStatus()).isEqualTo(ShiftBudgetConsumptionStatus.CANCELLED);
            assertThat(c.getCancelReason()).isEqualTo(ShiftBudgetCancelReason.MANUAL_REVERSE);
            assertThat(c.getCancelledAt()).isNotNull();
        }
        ShiftBudgetAllocationEntity after = allocations.findById(allocationId).orElseThrow();
        assertThat(after.getConfirmedAmount()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(after.getConsumedAmount())
                .as("取消した消化の金額は消化額からも外れる（取消経路と同じ扱い）")
                .isEqualByComparingTo(BigDecimal.ZERO);

        List<Object[]> audits = releaseAudits();
        assertThat(audits).as("解除の監査ログが応答時点で同期に1件残る").hasSize(1);
        Object[] audit = audits.get(0);
        assertThat(((Number) audit[0]).longValue()).isEqualTo(admin);
        assertThat(audit[1]).as("組織直下の割当なので team_id は無い").isNull();
        JsonNode metadata = mapper.readTree((String) audit[2]);
        assertThat(metadata.fieldNames()).toIterable()
                .as("解除額はキーも値も監査ログに残さない")
                .containsExactlyInAnyOrder("allocation_id", "released_count", "consumption_ids", "reason");
        assertThat(metadata.path("allocation_id").isIntegralNumber()).as("allocation_id は数値").isTrue();
        assertThat(metadata.path("released_count").isIntegralNumber()).as("released_count は数値").isTrue();
        assertThat(metadata.path("allocation_id").asLong()).isEqualTo(allocationId);
        assertThat(metadata.path("released_count").asInt()).isEqualTo(2);
        assertThat(metadata.path("reason").asText()).isEqualTo("月次締め失敗の後始末");
        assertThat(metadata.path("consumption_ids").toString())
                .isEqualTo(mapper.writeValueAsString(consumptionIds));

        http(delete(BASE + "/" + allocationId).header("X-Organization-Id", org), admin)
                .andExpect(status().isNoContent());
    }

    // ═══════════════════════════════════════════════════════════════
    // AC-4 安全弁
    // ═══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-4 会計計上済みの割当の解除は 409 で拒否し、消化も確定額も変えない")
    void 会計計上済みは解除を拒否する() throws Exception {
        Long allocationId = seedClosedAllocation();

        http(release(allocationId, org, "{\"reason\":\"誤操作\"}"), admin)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("SHIFT_BUDGET_034"));

        em.clear();
        assertThat(statuses(allocationId)).containsOnly(ShiftBudgetConsumptionStatus.CONFIRMED);
        assertThat(allocations.findById(allocationId).orElseThrow().getConfirmedAmount())
                .isEqualByComparingTo(TOTAL);
        assertThat(releaseAudits()).as("拒否された解除は監査ログを残さない").isEmpty();
    }

    @Test
    @DisplayName("AC-4 確定済み消化が無い割当の解除は 409")
    void 確定済み消化が無ければ409() throws Exception {
        Long allocationId = allocation(BigDecimal.ZERO, BigDecimal.ZERO);

        http(release(allocationId, org, "{\"reason\":\"不要\"}"), admin)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("SHIFT_BUDGET_035"));
    }

    @Test
    @DisplayName("AC-4 × CMP-260909-2152 締め済み期間（CLOSED の締めイベントあり）は、月次仕訳が 0 円でも解除不可として一覧し、解除は 409 で何も変えない")
    void 締め済み期間は0円仕訳でも解除しない() throws Exception {
        Long allocationId = allocation(TOTAL, BigDecimal.ZERO);
        confirmed(allocationId, HALF);
        confirmed(allocationId, HALF);
        Long journalId = journal(allocationId, BigDecimal.ZERO);
        closedEvent(allocationId, journalId);
        em.flush();

        JsonNode data = data(confirmedList(allocationId, org), admin);
        assertThat(data.path("posted_amount").decimalValue()).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(data.path("releasable").asBoolean())
                .as("締め済み期間は不変。0 円仕訳でも CLOSED のイベントがあれば解除できない")
                .isFalse();

        http(release(allocationId, org, "{\"reason\":\"締め済み期間の解除\"}"), admin)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("SHIFT_BUDGET_034"));

        em.clear();
        assertThat(statuses(allocationId)).containsOnly(ShiftBudgetConsumptionStatus.CONFIRMED);
        assertThat(releaseAudits()).as("拒否された解除は監査ログを残さない").isEmpty();
    }

    @Test
    @DisplayName("AC-4 解除理由が空なら 400 で、何も変えない")
    void 理由が空なら400() throws Exception {
        Long allocationId = seedBrokenAllocation(BigDecimal.ZERO);

        http(release(allocationId, org, "{\"reason\":\"  \"}"), admin).andExpect(status().isBadRequest());
        http(release(allocationId, org, "{}"), admin).andExpect(status().isBadRequest());

        em.clear();
        assertThat(statuses(allocationId)).containsOnly(ShiftBudgetConsumptionStatus.CONFIRMED);
    }

    // ═══════════════════════════════════════════════════════════════
    // AC-5 認可
    // ═══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-5 閲覧権限だけの利用者は一覧も解除も 403")
    void 閲覧権限だけなら403() throws Exception {
        Long allocationId = seedBrokenAllocation(BigDecimal.ZERO);

        http(confirmedList(allocationId, org), viewer)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("SHIFT_BUDGET_027"));
        http(release(allocationId, org, "{\"reason\":\"権限なし\"}"), viewer)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("SHIFT_BUDGET_027"));

        em.clear();
        assertThat(statuses(allocationId)).containsOnly(ShiftBudgetConsumptionStatus.CONFIRMED);
    }

    @Test
    @DisplayName("AC-5 他組織の管理者が自組織のヘッダで他組織の割当を指しても 404（存在を漏らさない）")
    void 他組織の割当は404() throws Exception {
        Long allocationId = seedBrokenAllocation(BigDecimal.ZERO);

        http(confirmedList(allocationId, otherOrg), foreignAdmin)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("SHIFT_BUDGET_010"));
        http(release(allocationId, otherOrg, "{\"reason\":\"越境\"}"), foreignAdmin)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("SHIFT_BUDGET_010"));
        http(confirmedList(allocationId, org), foreignAdmin).andExpect(status().isForbidden());

        em.clear();
        assertThat(statuses(allocationId)).containsOnly(ShiftBudgetConsumptionStatus.CONFIRMED);
    }

    @Test
    @DisplayName("AC-5 未認証は 401")
    void 未認証は401() throws Exception {
        Long allocationId = seedBrokenAllocation(BigDecimal.ZERO);

        http(confirmedList(allocationId, org), null).andExpect(status().isUnauthorized());
        http(release(allocationId, org, "{\"reason\":\"未認証\"}"), null).andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("AC-5 シフト予算機能が無効なら 503")
    void 機能無効は503() throws Exception {
        Long allocationId = seedBrokenAllocation(BigDecimal.ZERO);
        properties.setEnabled(false);

        http(confirmedList(allocationId, org), admin)
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("SHIFT_BUDGET_001"));
        http(release(allocationId, org, "{\"reason\":\"無効\"}"), admin)
                .andExpect(status().isServiceUnavailable());
    }

    // ═══════════════════════════════════════════════════════════════
    // ヘルパー
    // ═══════════════════════════════════════════════════════════════

    /**
     * CMP-260910-1556 の部分適用が残した姿を作る: 消化は CONFIRMED・集計列の確定額は 0・
     * 月次仕訳は {@code journalAmount}（0 円仕訳。再実行で 200 を得た現場で最も普通の姿）。
     */
    private Long seedBrokenAllocation(BigDecimal journalAmount) {
        Long allocationId = allocation(TOTAL, BigDecimal.ZERO);
        confirmed(allocationId, HALF);
        confirmed(allocationId, HALF);
        journal(allocationId, journalAmount);
        em.flush();
        return allocationId;
    }

    /** 正常に締め済みの割当: 消化 CONFIRMED・確定額 9,600・月次仕訳 9,600。 */
    private Long seedClosedAllocation() {
        Long allocationId = allocation(TOTAL, TOTAL);
        confirmed(allocationId, HALF);
        confirmed(allocationId, HALF);
        journal(allocationId, TOTAL);
        em.flush();
        return allocationId;
    }

    private Long allocation(BigDecimal consumed, BigDecimal confirmedAmount) {
        return allocations.saveAndFlush(ShiftBudgetAllocationEntity.builder()
                .organizationId(org)
                .fiscalYearId(year)
                .budgetCategoryId(category)
                .periodStart(LocalDate.of(2026, 6, 1))
                .periodEnd(LocalDate.of(2026, 6, 30))
                .allocatedAmount(new BigDecimal("500000"))
                .consumedAmount(consumed)
                .confirmedAmount(confirmedAmount)
                .currency("JPY")
                .createdBy(admin)
                .version(0L)
                .build()).getId();
    }

    private void confirmed(Long allocationId, BigDecimal amount) {
        consumptions.saveAndFlush(ShiftBudgetConsumptionEntity.builder()
                .allocationId(allocationId)
                .shiftId(1L)
                .slotId(SLOT_SEQ.getAndIncrement())
                .userId(admin)
                .hourlyRateSnapshot(new BigDecimal("1200.00"))
                .hours(new BigDecimal("4.00"))
                .amount(amount)
                .currency("JPY")
                .status(ShiftBudgetConsumptionStatus.CONFIRMED)
                .workDate(LocalDate.of(2026, 6, 1))
                .recordedAt(LocalDateTime.of(2026, 6, 1, 9, 0))
                .confirmedAt(LocalDateTime.of(2026, 7, 1, 2, 0))
                .build());
    }

    private Long journal(Long allocationId, BigDecimal amount) {
        return transactions.saveAndFlush(BudgetTransactionEntity.builder()
                .fiscalYearId(year)
                .categoryId(category)
                .scopeType("ORGANIZATION")
                .scopeId(org)
                .transactionType(BudgetTransactionType.EXPENSE)
                .amount(amount)
                .transactionDate(LocalDate.of(2026, 6, 30))
                .title("2026年6月 シフト人件費（自動集計）")
                .isAutoRecorded(true)
                .sourceType(ShiftBudgetMonthlyJournalService.SOURCE_TYPE_SHIFT_BUDGET_MONTHLY)
                .sourceId(allocationId)
                .recordedBy(admin)
                .build()).getId();
    }

    /** 割当の 2026-06 期間を CLOSED にする（旧締めの取り込み LEGACY_IMPORT と同じ形。CMP-260909-2152）。 */
    private void closedEvent(Long allocationId, Long journalId) {
        em.createNativeQuery("INSERT INTO shift_budget_close_periods "
                        + "(id, organization_id, period_key, period_start, period_end, closing_day, created_at) "
                        + "SELECT UUID_TO_BIN(UUID(), 1), :org, '2026-06', '2026-06-01', '2026-06-30', 0, UTC_TIMESTAMP(6) FROM DUAL "
                        + "WHERE NOT EXISTS (SELECT 1 FROM shift_budget_close_periods p "
                        + "WHERE p.organization_id = :org AND p.period_key = '2026-06')")
                .setParameter("org", org).executeUpdate();
        em.createNativeQuery("INSERT INTO shift_budget_monthly_close_events "
                        + "(id, allocation_id, target_month, close_period_id, journal_date, state, origin, line_count, "
                        + "planned_total, actor_kind, actor_user_id, prepared_at, closed_at, journal_transaction_id) "
                        + "SELECT UUID_TO_BIN(UUID(), 1), :allocationId, '2026-06', p.id, '2026-06-30', 'CLOSED', "
                        + "'LEGACY_IMPORT', 0, 0, 'UNKNOWN', NULL, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), :journalId "
                        + "FROM shift_budget_close_periods p WHERE p.organization_id = :org AND p.period_key = '2026-06'")
                .setParameter("allocationId", allocationId)
                .setParameter("journalId", journalId)
                .setParameter("org", org)
                .executeUpdate();
    }

    private List<Long> consumptionIds(Long allocationId) {
        return consumptions.findByAllocationIdAndStatusInAndDeletedAtIsNull(
                        allocationId, List.of(ShiftBudgetConsumptionStatus.CONFIRMED))
                .stream().map(ShiftBudgetConsumptionEntity::getId).sorted().toList();
    }

    private List<ShiftBudgetConsumptionStatus> statuses(Long allocationId) {
        return consumptions.findByAllocationIdAndStatusInAndDeletedAtIsNull(allocationId,
                        List.of(ShiftBudgetConsumptionStatus.values()))
                .stream().map(ShiftBudgetConsumptionEntity::getStatus).toList();
    }

    private MockHttpServletRequestBuilder confirmedList(Long allocationId, Long headerOrg) {
        return get(BASE + "/" + allocationId + "/confirmed-consumptions").header("X-Organization-Id", headerOrg);
    }

    private MockHttpServletRequestBuilder release(Long allocationId, Long headerOrg, String body) {
        return post(BASE + "/" + allocationId + "/confirmed-consumptions/release")
                .header("X-Organization-Id", headerOrg)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
    }

    private ResultActions http(MockHttpServletRequestBuilder request, Long actor) throws Exception {
        if (actor != null) {
            request.header("Authorization", "Bearer " + tokens.issueAccessToken(actor, List.of("MEMBER")));
        }
        return mvc.perform(request);
    }

    private JsonNode data(MockHttpServletRequestBuilder request, Long actor) throws Exception {
        String json = http(request, actor).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return mapper.readTree(json).path("data");
    }

    private JsonNode rowOf(JsonNode items, Long id) {
        for (JsonNode item : items) {
            if (item.path("id").asLong() == id) {
                return item;
            }
        }
        throw new AssertionError("一覧に割当 " + id + " がない: " + items);
    }

    private Long user(String label) {
        return users.save(UserEntity.builder().email(slug() + "@example.com").lastName("後始末試練")
                .firstName(label).displayName(label).status(UserEntity.UserStatus.ACTIVE)
                .locale("ja").timezone("Asia/Tokyo").isSearchable(false).build()).getId();
    }

    private void permission(String name) {
        em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                + "SELECT :name, :name, 'ORGANIZATION', NOW(), NOW() FROM DUAL "
                + "WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = :name)")
                .setParameter("name", name).executeUpdate();
    }

    private void grant(Long actor, String permission) {
        String name = slug();
        em.createNativeQuery("INSERT INTO permission_groups (organization_id, target_role, name, created_at, updated_at) "
                + "VALUES (:org, 'MEMBER', :name, NOW(), NOW())").setParameter("org", org).setParameter("name", name)
                .executeUpdate();
        Long group = ((Number) em.createNativeQuery("SELECT id FROM permission_groups WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
        em.createNativeQuery("INSERT INTO permission_group_permissions (group_id, permission_id, created_at) "
                + "SELECT :group, id, NOW() FROM permissions WHERE name = :permission")
                .setParameter("group", group).setParameter("permission", permission).executeUpdate();
        em.createNativeQuery("INSERT INTO user_permission_groups (user_id, group_id, created_at) "
                + "VALUES (:actor, :group, NOW())")
                .setParameter("actor", actor).setParameter("group", group).executeUpdate();
    }

    private void clearCaches() {
        for (String name : caches.getCacheNames()) {
            var cache = caches.getCache(name);
            if (cache != null) {
                cache.clear();
            }
        }
    }

    private static String slug() {
        return "cmp1558-" + UUID.randomUUID().toString().substring(0, 18);
    }

    /** 本組織の解除監査ログ（user_id, team_id, metadata）。記録は同期（{@code recordSync}）なのでテストのトランザクション内に見える。 */
    @SuppressWarnings("unchecked")
    private List<Object[]> releaseAudits() {
        return em.createNativeQuery("SELECT user_id, team_id, metadata FROM audit_logs"
                        + " WHERE event_type = 'SHIFT_BUDGET_CONFIRMED_CONSUMPTIONS_RELEASED' AND organization_id = ?1")
                .setParameter(1, org)
                .getResultList();
    }
}
