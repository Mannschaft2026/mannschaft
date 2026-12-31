package com.mannschaft.app.todo;

import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.todo.entity.ProjectEntity;
import com.mannschaft.app.todo.entity.ProjectMilestoneEntity;
import com.mannschaft.app.todo.entity.TodoEntity;
import com.mannschaft.app.todo.repository.ProjectMilestoneRepository;
import com.mannschaft.app.todo.repository.ProjectRepository;
import com.mannschaft.app.todo.repository.TodoRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/**
 * マイルストーンの強制アンロック・ゲート初期化が、パスのプロジェクトに属するマイルストーンだけを
 * 対象にすることを固定する契約テスト（CMP-261230-1946）。
 *
 * <p>プロジェクトへの権限があっても、そのプロジェクトに属さないマイルストーン ID を指した要求は
 * 404（{@code MILESTONE_NOT_FOUND}）とし、マイルストーン・配下 TODO・監査ログを変えない。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("マイルストーンゲート 所属プロジェクト照合 契約テスト")
class MilestoneGateScopeContractIT extends AbstractMySqlIntegrationTest {

    private static final Duration ASYNC_LIMIT = Duration.ofSeconds(10);

    /** 要求の入口と、パスのプロジェクトに属さない標的の組み合わせ。 */
    enum Attack {
        個人入口から他チーム(false, Target.OTHER_TEAM),
        個人入口から他人の個人(false, Target.OTHER_PERSONAL),
        個人入口から不存在(false, Target.ABSENT),
        チーム入口から同じチームの別プロジェクト(true, Target.SAME_TEAM_OTHER_PROJECT),
        チーム入口から別チーム(true, Target.OTHER_TEAM),
        チーム入口から不存在(true, Target.ABSENT);

        private final boolean viaTeam;
        private final Target target;

        Attack(boolean viaTeam, Target target) {
            this.viaTeam = viaTeam;
            this.target = target;
        }
    }

    enum Target { OTHER_TEAM, OTHER_PERSONAL, SAME_TEAM_OTHER_PROJECT, ABSENT }

    enum Entry { 個人, チーム }

    /** 未完了の先頭と後続1件からなるプロジェクト。TODO は後続に属する。 */
    private record Fixture(Long projectId, Long firstId, Long secondId, Long todoId) {
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private TodoRepository todoRepository;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private ProjectMilestoneRepository milestoneRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    @Qualifier("event-pool")
    private ThreadPoolTaskExecutor eventPool;

    @PersistenceContext
    private EntityManager em;

    private Long actorId;   // 自分の個人プロジェクトの所有者で、teamId の ADMIN
    private Long victimId;  // actor と無関係な利用者
    private Long teamId;
    private Long otherTeamId;

    private final List<Long> projectIds = new java.util.ArrayList<>();

    @BeforeEach
    void setUp() {
        String uniq = Long.toString(System.nanoTime(), 36);
        teamId = insertTeam("GATEIDOR チーム", "ga-" + uniq);
        otherTeamId = insertTeam("GATEIDOR 別チーム", "gb-" + uniq);
        actorId = insertUser("gateidor-actor-" + uniq + "@example.com");
        victimId = insertUser("gateidor-victim-" + uniq + "@example.com");
        MembershipTestHelper.insertMembership(em, actorId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, actorId, "ADMIN", teamId, null);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(actorId.toString(), null, List.of()));
    }

    @AfterEach
    void tearDown() throws Exception {
        SecurityContextHolder.clearContext();
        // 監査ログは別スレッドで確定するため、テストのロールバックでは消えない。
        awaitAuditIdle();
        newTransaction().executeWithoutResult(status -> em.createNativeQuery(
                        "DELETE FROM audit_logs WHERE JSON_EXTRACT(metadata, '$.projectId') IN (:ids)")
                .setParameter("ids", projectIds)
                .executeUpdate());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Attack.class)
    @DisplayName("強制アンロック: パスのプロジェクトに属さないマイルストーンは404で何も変えない")
    void 強制アンロック_別プロジェクトは404(Attack attack) throws Exception {
        Fixture own = saveOwn(attack.viaTeam, true);
        Fixture victim = saveTarget(attack.target, true);
        String before = state(own) + state(victim);

        MockHttpServletResponse response = forceUnlock(attack.viaTeam, own.projectId(), targetId(victim));

        assertRejectedWithoutChange(response, before, own, victim);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Attack.class)
    @DisplayName("ゲート初期化: パスのプロジェクトに属さないマイルストーンは404で何も変えない")
    void ゲート初期化_別プロジェクトは404(Attack attack) throws Exception {
        Fixture own = saveOwn(attack.viaTeam, false);
        Fixture victim = saveTarget(attack.target, false);
        String before = state(own) + state(victim);

        MockHttpServletResponse response = initializeGate(attack.viaTeam, own.projectId(), targetId(victim));

        assertRejectedWithoutChange(response, before, own, victim);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("正常系 強制アンロック: 同じプロジェクトのマイルストーンは200で解除され監査が残る")
    void 強制アンロック_同じプロジェクトは200(Entry entry) throws Exception {
        boolean viaTeam = entry == Entry.チーム;
        Fixture own = saveOwn(viaTeam, true);

        MockHttpServletResponse response = forceUnlock(viaTeam, own.projectId(), own.secondId());

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(state(own)).isEqualTo(expectedState(false, true, false));
        assertThat(auditEvents(own)).containsExactly("MILESTONE_FORCE_UNLOCKED");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("正常系 ゲート初期化: 同じプロジェクトのマイルストーンは200で後続がロックされ監査が残る")
    void ゲート初期化_同じプロジェクトは200(Entry entry) throws Exception {
        boolean viaTeam = entry == Entry.チーム;
        Fixture own = saveOwn(viaTeam, false);

        MockHttpServletResponse response = initializeGate(viaTeam, own.projectId(), own.firstId());

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(state(own)).isEqualTo(expectedState(true, false, true));
        assertThat(auditEvents(own)).containsExactlyInAnyOrder("MILESTONE_LOCKED", "MILESTONE_CHAIN_REBUILT");
    }

    // ── 要求と検証 ─────────────────────────────────────────────

    private MockHttpServletResponse forceUnlock(boolean viaTeam, Long projectId, Long milestoneId) throws Exception {
        return mockMvc.perform(patch(basePath(viaTeam) + "/projects/{p}/milestones/{m}/force-unlock",
                        projectId, milestoneId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"照合の確認\"}"))
                .andReturn().getResponse();
    }

    private MockHttpServletResponse initializeGate(boolean viaTeam, Long projectId, Long milestoneId)
            throws Exception {
        return mockMvc.perform(patch(basePath(viaTeam) + "/projects/{p}/milestones/{m}/initialize-gate",
                        projectId, milestoneId))
                .andReturn().getResponse();
    }

    private String basePath(boolean viaTeam) {
        return viaTeam ? "/api/v1/teams/" + teamId : "/api/v1/users/me";
    }

    private void assertRejectedWithoutChange(MockHttpServletResponse response, String before,
                                             Fixture own, Fixture victim) throws Exception {
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        String after = state(own) + state(victim);
        List<String> audits = auditEvents(own, victim);
        assertSoftly(softly -> {
            softly.assertThat(response.getStatus()).as("応答").isEqualTo(404);
            softly.assertThat(body).as("エラーコード")
                    .contains("\"code\":\"" + TodoErrorCode.MILESTONE_NOT_FOUND.getCode() + "\"");
            softly.assertThat(after).as("マイルストーンと TODO の状態").isEqualTo(before);
            softly.assertThat(audits).as("監査ログ").isEmpty();
        });
    }

    /** 後続マイルストーンと配下 TODO の状態を DB から読む。標的が不存在なら空。 */
    private String state(Fixture fixture) {
        if (fixture == null) {
            return "";
        }
        em.flush();
        em.clear();
        Object[] row = (Object[]) em.createNativeQuery(
                        "SELECT m.is_locked + 0, m.force_unlocked + 0, t.milestone_locked + 0 "
                                + "FROM project_milestones m JOIN todos t ON t.milestone_id = m.id WHERE t.id = :id")
                .setParameter("id", fixture.todoId())
                .getSingleResult();
        return expectedState(isOne(row[0]), isOne(row[1]), isOne(row[2]));
    }

    private static boolean isOne(Object value) {
        return ((Number) value).intValue() == 1;
    }

    private static String expectedState(boolean locked, boolean forceUnlocked, boolean todoLocked) {
        return "[is_locked=" + locked + ", force_unlocked=" + forceUnlocked
                + ", milestone_locked=" + todoLocked + "]";
    }

    @SuppressWarnings("unchecked")
    private List<String> auditEvents(Fixture... fixtures) throws Exception {
        awaitAuditIdle();
        List<Long> ids = java.util.Arrays.stream(fixtures)
                .filter(java.util.Objects::nonNull).map(Fixture::projectId).toList();
        // テストのトランザクションは古いスナップショットを読むため、新しいトランザクションで数える。
        return newTransaction().execute(status -> (List<String>) em.createNativeQuery(
                        "SELECT event_type FROM audit_logs WHERE JSON_EXTRACT(metadata, '$.projectId') IN (:ids)")
                .setParameter("ids", ids)
                .getResultList());
    }

    /** 監査は event-pool で非同期に書かれるため、投入済みの処理が終わるまで待つ。 */
    private void awaitAuditIdle() throws Exception {
        eventPool.submit(() -> { }).get(ASYNC_LIMIT.toMillis(), TimeUnit.MILLISECONDS);
        await().atMost(ASYNC_LIMIT).pollInterval(Duration.ofMillis(20))
                .until(() -> eventPool.getActiveCount() == 0
                        && eventPool.getThreadPoolExecutor().getQueue().isEmpty());
    }

    private TransactionTemplate newTransaction() {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }

    // ── フィクスチャ ───────────────────────────────────────────

    private Fixture saveOwn(boolean viaTeam, boolean locked) {
        return viaTeam
                ? saveFixture(TodoScopeType.TEAM, teamId, actorId, locked)
                : saveFixture(TodoScopeType.PERSONAL, actorId, actorId, locked);
    }

    private Fixture saveTarget(Target target, boolean locked) {
        return switch (target) {
            case OTHER_TEAM -> saveFixture(TodoScopeType.TEAM, otherTeamId, victimId, locked);
            case OTHER_PERSONAL -> saveFixture(TodoScopeType.PERSONAL, victimId, victimId, locked);
            case SAME_TEAM_OTHER_PROJECT -> saveFixture(TodoScopeType.TEAM, teamId, victimId, locked);
            case ABSENT -> null;
        };
    }

    private static Long targetId(Fixture victim) {
        return victim == null ? 999_999_999L : victim.secondId();
    }

    private Fixture saveFixture(TodoScopeType scopeType, Long scopeId, Long createdBy, boolean locked) {
        Long projectId = projectRepository.save(ProjectEntity.builder()
                .scopeType(scopeType)
                .scopeId(scopeId)
                .title("GATEIDOR プロジェクト")
                .createdBy(createdBy)
                .build()).getId();
        projectIds.add(projectId);
        Long firstId = milestoneRepository.save(ProjectMilestoneEntity.builder()
                .projectId(projectId).title("先頭").sortOrder((short) 0).isCompleted(false).build()).getId();
        ProjectMilestoneEntity second = ProjectMilestoneEntity.builder()
                .projectId(projectId).title("後続").sortOrder((short) 1).isCompleted(false).build();
        TodoEntity todo = TodoEntity.builder()
                .scopeType(scopeType)
                .scopeId(scopeId)
                .projectId(projectId)
                .title("GATEIDOR TODO")
                .status(TodoStatus.OPEN)
                .priority(TodoPriority.MEDIUM)
                .sortOrder(0)
                .createdBy(createdBy)
                .build();
        if (locked) {
            second.lockByMilestone(firstId);
            todo.lockByMilestone();
        }
        Long secondId = milestoneRepository.save(second).getId();
        Long todoId = todoRepository.save(todo.toBuilder().milestoneId(secondId).build()).getId();
        em.flush();
        em.clear();
        return new Fixture(projectId, firstId, secondId, todoId);
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'GATEIDOR', 'テスト', 'GATEIDOR テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name, String slug) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, :slug, NOW(), NOW())")
                .setParameter("name", name)
                .setParameter("slug", slug)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                .setParameter("slug", slug)
                .getSingleResult()).longValue();
    }
}
