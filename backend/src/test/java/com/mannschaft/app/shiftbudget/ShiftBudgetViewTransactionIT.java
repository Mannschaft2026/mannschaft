package com.mannschaft.app.shiftbudget;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shiftbudget.dto.AllocationListResponse;
import com.mannschaft.app.shiftbudget.dto.AllocationResponse;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetAllocationEntity;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetConsumptionEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetAllocationReadFacade;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetSummaryFacade;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetSummaryService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.BoundSqlCapture;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** VIEW のみの会員が実認可プロキシを経由して外側の読み取り TX を正常にコミットできる。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ShiftBudgetViewTransactionIT extends AbstractMySqlIntegrationTest {
    @Autowired private ShiftBudgetSummaryService summary;
    /** 消化サマリの公開入口（認可は Facade、計算は Service。CMP-260910-1559）。 */
    @Autowired private ShiftBudgetSummaryFacade summaryFacade;
    /** 割当一覧の公開入口（CMP-261225-1730 のページ送り）。 */
    @Autowired private ShiftBudgetAllocationReadFacade allocationFacade;
    @Autowired private ShiftBudgetProperties properties;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private UserRepository users;
    @Autowired private ShiftBudgetAllocationRepository allocations;
    @Autowired private ShiftBudgetConsumptionRepository consumptions;
    @Autowired private ShiftScheduleRepository schedules;
    @Autowired private JdbcTemplate jdbc;
    @PersistenceContext private EntityManager em;
    private Long org, user, group, allocation, schedule;
    private Long otherOrg;
    private boolean enabled;
    private Long createdViewPermissionId;
    private Long createdAdminPermissionId;
    private static final long PROJECT = 987654321L;

    @BeforeEach
    void prepare() {
        enabled = properties.isEnabled();
        properties.setEnabled(true);
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            String nonce = UUID.randomUUID().toString().substring(0, 16);
            org = TeamOrgFixtureHelper.insertOrganization(em, "予算検証", "budget-" + nonce);
            user = users.saveAndFlush(UserEntity.builder().email(nonce + "@example.com").lastName("検証")
                    .firstName("会員").displayName("会員").status(UserEntity.UserStatus.ACTIVE)
                    .locale("ja").timezone("Asia/Tokyo").isSearchable(false).build()).getId();
            MembershipTestHelper.insertMembership(em, user, ScopeType.ORGANIZATION, org, RoleKind.MEMBER);
            int createdPermission = em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                    + "SELECT 'BUDGET_VIEW', 'BUDGET_VIEW', 'ORGANIZATION', NOW(), NOW() FROM DUAL "
                    + "WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'BUDGET_VIEW')").executeUpdate();
            if (createdPermission == 1) {
                createdViewPermissionId = ((Number) em.createNativeQuery("SELECT id FROM permissions WHERE name = 'BUDGET_VIEW'")
                        .getSingleResult()).longValue();
            }
            String groupName = "budget-" + nonce;
            em.createNativeQuery("INSERT INTO permission_groups (organization_id, target_role, name, created_at, updated_at) "
                    + "VALUES (:org, 'MEMBER', :name, NOW(), NOW())").setParameter("org", org).setParameter("name", groupName).executeUpdate();
            group = ((Number) em.createNativeQuery("SELECT id FROM permission_groups WHERE name = :name")
                    .setParameter("name", groupName).getSingleResult()).longValue();
            em.createNativeQuery("INSERT INTO permission_group_permissions (group_id, permission_id, created_at) "
                    + "SELECT :group, id, NOW() FROM permissions WHERE name = 'BUDGET_VIEW'").setParameter("group", group).executeUpdate();
            em.createNativeQuery("INSERT INTO user_permission_groups (user_id, group_id, created_at) VALUES (:user, :group, NOW())")
                    .setParameter("user", user).setParameter("group", group).executeUpdate();
            allocation = allocations.saveAndFlush(ShiftBudgetAllocationEntity.builder().organizationId(org)
                    .fiscalYearId(1L).budgetCategoryId(1L).periodStart(LocalDate.of(2026, 6, 1))
                    .periodEnd(LocalDate.of(2026, 6, 30)).allocatedAmount(new BigDecimal("10000"))
                    .consumedAmount(new BigDecimal("1200")).confirmedAmount(BigDecimal.ZERO).currency("JPY")
                    .createdBy(user).build()).getId();
            schedule = schedules.saveAndFlush(ShiftScheduleEntity.builder().teamId(1L).title("予算検証")
                    .startDate(LocalDate.of(2026, 6, 1)).endDate(LocalDate.of(2026, 6, 7))
                    .linkedProjectId(PROJECT).build()).getId();
            consumptions.saveAndFlush(ShiftBudgetConsumptionEntity.builder().allocationId(allocation).shiftId(schedule)
                    .slotId(1L).userId(user).workDate(LocalDate.of(2026, 6, 1)).hourlyRateSnapshot(new BigDecimal("1200"))
                    .hours(BigDecimal.ONE).amount(new BigDecimal("1200")).currency("JPY")
                    .status(ShiftBudgetConsumptionStatus.PLANNED).recordedAt(LocalDateTime.of(2026, 6, 1, 9, 0)).build());
        });
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(user.toString(), null, List.of()));
    }

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        properties.setEnabled(enabled);
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            if (allocation != null) jdbc.update("DELETE FROM shift_budget_consumptions WHERE allocation_id = ?", allocation);
            if (org != null) jdbc.update("DELETE FROM shift_budget_allocations WHERE organization_id = ?", org);
            if (otherOrg != null) jdbc.update("DELETE FROM shift_budget_allocations WHERE organization_id = ?", otherOrg);
            if (schedule != null) jdbc.update("DELETE FROM shift_schedules WHERE id = ?", schedule);
            if (group != null) jdbc.update("DELETE FROM user_permission_groups WHERE group_id = ?", group);
            if (group != null) jdbc.update("DELETE FROM permission_group_permissions WHERE group_id = ?", group);
            if (group != null) jdbc.update("DELETE FROM permission_groups WHERE id = ?", group);
            if (createdViewPermissionId != null) jdbc.update("DELETE FROM permissions WHERE id = ?", createdViewPermissionId);
            if (createdAdminPermissionId != null) jdbc.update("DELETE FROM permissions WHERE id = ?", createdAdminPermissionId);
            if (user != null && org != null) jdbc.update("DELETE FROM memberships WHERE user_id = ? AND scope_type = 'ORGANIZATION' AND scope_id = ?", user, org);
            if (user != null) jdbc.update("DELETE FROM users WHERE id = ?", user);
            if (org != null) jdbc.update("DELETE FROM organizations WHERE id = ?", org);
            if (otherOrg != null) jdbc.update("DELETE FROM organizations WHERE id = ?", otherOrg);
        });
    }

    @Test
    void 割当一覧の合計は生存割当の実件数で全ページを通して重複も欠けも無い() {
        seedAllocationsForPaging();

        List<AllocationResponse> seen = new ArrayList<>();
        for (int page = 0; page < 3; page++) {
            AllocationListResponse response = allocationFacade.list(org, page, 10);
            // 生存 26 件（同じ期間 24 件＋新しい期間 1 件＋古い期間 1 件）。削除済みと別組織は数えない
            assertThat(response.total()).isEqualTo(26);
            assertThat(response.items()).hasSize(page < 2 ? 10 : 6);
            seen.addAll(response.items());
        }

        List<Long> expected = jdbc.queryForList("SELECT id FROM shift_budget_allocations "
                + "WHERE organization_id = ? AND deleted_at IS NULL", Long.class, org);
        assertThat(seen).extracting(AllocationResponse::id)
                .doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(expected);
        // 期間の開始日の降順、同じ開始日は id の降順
        assertThat(seen).isSortedAccordingTo(Comparator.comparing(AllocationResponse::periodStart)
                .thenComparing(AllocationResponse::id).reversed());
    }

    @Test
    void 割当の一覧と件数は同じ読み取り専用トランザクションで読む() {
        List<String> statements;
        // ドライバが実際に送った文を順に捕捉する（認可・取得は実 Bean の proxy 越し。テストのコンテキスト構成は変えない）
        try (BoundSqlCapture.Window window = BoundSqlCapture.open()) {
            allocationFacade.list(org, 0, 10);
            statements = window.statements().stream()
                    .map(sql -> sql.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim()).toList();
        }

        // 一覧は訂正番号の照合のため読み直すことがあるので、読み取りのたびに確かめる
        List<Integer> lists = indexes(statements, sql -> sql.startsWith("select")
                && sql.contains("from shift_budget_allocations") && sql.contains("order by"));
        List<Integer> counts = indexes(statements, sql -> sql.startsWith("select count(")
                && sql.contains("from shift_budget_allocations"));
        assertThat(lists).as("一覧の問い合わせ: %s", statements).isNotEmpty();
        assertThat(counts).as("件数の問い合わせは一覧と同じ回数").hasSameSizeAs(lists);
        for (int i = 0; i < lists.size(); i++) {
            int first = Math.min(lists.get(i), counts.get(i));
            assertThat(statements.subList(first, Math.max(lists.get(i), counts.get(i))))
                    .as("一覧と件数の間でトランザクションが切れていない")
                    .noneMatch(sql -> sql.startsWith("commit") || sql.startsWith("rollback")
                            || sql.startsWith("set autocommit"));
            List<String> before = statements.subList(0, first);
            assertThat(before.stream().filter(sql -> sql.startsWith("set autocommit")).reduce((x, y) -> y))
                    .as("明示のトランザクション内で読む").hasValue("set autocommit=0");
            assertThat(before.stream().filter(sql -> sql.startsWith("set session transaction read"))
                    .reduce((x, y) -> y))
                    .as("読み取り専用で読む").hasValue("set session transaction read only");
        }
    }

    private static List<Integer> indexes(List<String> statements, Predicate<String> predicate) {
        return IntStream.range(0, statements.size())
                .filter(i -> predicate.test(statements.get(i))).boxed().toList();
    }

    @Test
    void 範囲外のページは空で合計は実件数のまま() {
        seedAllocationsForPaging();

        AllocationListResponse response = allocationFacade.list(org, 3, 10);

        assertThat(response.items()).isEmpty();
        assertThat(response.page()).isEqualTo(3);
        assertThat(response.total()).isEqualTo(26);
    }

    @Test
    void 予算の閲覧権限が無い会員は割当一覧を拒否される() {
        new TransactionTemplate(transactionManager).executeWithoutResult(tx ->
                jdbc.update("DELETE FROM user_permission_groups WHERE group_id = ?", group));

        assertThatThrownBy(() -> allocationFacade.list(org, 0, 10))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(ShiftBudgetErrorCode.BUDGET_VIEW_REQUIRED));
    }

    /** 同じ期間の生存割当を 23 件（prepare の 1 件と合わせて 24 件）、前後の期間を 1 件ずつ、削除済みと別組織を足す。 */
    private void seedAllocationsForPaging() {
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            String nonce = UUID.randomUUID().toString().substring(0, 16);
            otherOrg = TeamOrgFixtureHelper.insertOrganization(em, "別組織", "budget-other-" + nonce);
            for (long category = 2; category <= 24; category++) {
                allocations.save(pagingAllocation(org, category, LocalDate.of(2026, 6, 1)));
            }
            allocations.save(pagingAllocation(org, 1L, LocalDate.of(2026, 7, 1)));
            allocations.save(pagingAllocation(org, 1L, LocalDate.of(2026, 5, 1)));
            for (long category = 25; category <= 27; category++) {
                ShiftBudgetAllocationEntity deleted = pagingAllocation(org, category, LocalDate.of(2026, 6, 1));
                deleted.markDeleted();
                allocations.save(deleted);
            }
            allocations.save(pagingAllocation(otherOrg, 1L, LocalDate.of(2026, 6, 1)));
        });
    }

    private ShiftBudgetAllocationEntity pagingAllocation(Long organizationId, Long category, LocalDate start) {
        return ShiftBudgetAllocationEntity.builder().organizationId(organizationId)
                .fiscalYearId(1L).budgetCategoryId(category).periodStart(start)
                .periodEnd(start.plusMonths(1).minusDays(1)).allocatedAmount(new BigDecimal("10000"))
                .consumedAmount(BigDecimal.ZERO).confirmedAmount(BigDecimal.ZERO).currency("JPY")
                .createdBy(user).build();
    }

    private TransactionTemplate readOnly() {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setReadOnly(true);
        return tx;
    }

    @Test
    void 閲覧専用会員の消化サマリが人別明細を隠して正常コミットする() {
        var result = readOnly().execute(tx -> summaryFacade.getConsumptionSummary(org, allocation));
        assertThat(result.byUser()).isEmpty();
        assertThat(result.flags()).containsExactly("BY_USER_HIDDEN");
        assertThat(result.consumedAmount()).isEqualByComparingTo("1200");
    }

    @Test
    void 予算管理者の消化サマリが人別明細を返し正常コミットする() {
        grantBudgetAdmin();
        var result = readOnly().execute(tx -> summaryFacade.getConsumptionSummary(org, allocation));
        assertThat(result.byUser()).singleElement().satisfies(row ->
                assertThat(row.workDateBreakdown()).singleElement()
                        .satisfies(day -> assertThat(day.workDate()).isEqualTo(LocalDate.of(2026, 6, 1))));
        assertThat(result.flags()).isEmpty();
    }

    /** 同じ権限グループに BUDGET_ADMIN を足す（後始末はグループ単位の削除と、作った権限の削除）。 */
    private void grantBudgetAdmin() {
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            int created = em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                    + "SELECT 'BUDGET_ADMIN', 'BUDGET_ADMIN', 'ORGANIZATION', NOW(), NOW() FROM DUAL "
                    + "WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'BUDGET_ADMIN')").executeUpdate();
            if (created == 1) {
                createdAdminPermissionId = ((Number) em.createNativeQuery("SELECT id FROM permissions WHERE name = 'BUDGET_ADMIN'")
                        .getSingleResult()).longValue();
            }
            em.createNativeQuery("INSERT INTO permission_group_permissions (group_id, permission_id, created_at) "
                    + "SELECT :group, id, NOW() FROM permissions WHERE name = 'BUDGET_ADMIN'").setParameter("group", group).executeUpdate();
        });
    }

    @Test
    void 閲覧専用会員の案件別合計が正常コミットする() {
        BigDecimal result = readOnly().execute(tx -> summary.getProjectConsumedAmount(org, PROJECT));
        assertThat(result).isEqualByComparingTo("1200");
    }
}
