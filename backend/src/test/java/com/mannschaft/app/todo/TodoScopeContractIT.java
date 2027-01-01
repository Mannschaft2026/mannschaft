package com.mannschaft.app.todo;

import org.springframework.test.context.transaction.AfterTransaction;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.organization.service.OrganizationService;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.test.web.servlet.MvcResult;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.todo.entity.ProjectEntity;
import com.mannschaft.app.todo.entity.ProjectMilestoneEntity;
import com.mannschaft.app.todo.entity.TodoEntity;
import com.mannschaft.app.todo.entity.TodoSharedMemoEntryEntity;
import com.mannschaft.app.todo.repository.ProjectMilestoneRepository;
import com.mannschaft.app.todo.repository.ProjectRepository;
import com.mannschaft.app.todo.repository.TodoRepository;
import com.mannschaft.app.todo.repository.TodoSharedMemoEntryRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

/**
 * 認可根治戦役 Wave5 — todo 硬化 PR-A（{@link com.mannschaft.app.todo.security.TodoAccessGuard}）
 * の scope 束縛＋membership／owner-or-admin 認可 契約テスト（試練 / red 先行）。
 *
 * <p>真の穴: {@code TodoService} は {@code AccessControlService} を注入すらしておらず、
 * TEAM / ORGANIZATION スコープの todo EP（一覧・詳細・子一覧・更新・ステータス変更・担当者・削除・復元・
 * 一括変更）が membership 認可を一切行っていなかった。Controller が呼ぶ {@code assertTodoScope} は
 * scope 束縛（IDOR 秘匿 404）しか行わず、非メンバーが正しい teamId/orgId を推測して叩くと通ってしまう
 * BOLA/IDOR が成立していた（Team/Org 両側）。本テストは:</p>
 * <ul>
 *   <li>scope 級 EP（listTodos / getGanttTodos / createTodo / bulkChangeStatus）: {@code requireScopeMember}
 *       （非メンバー 403 / メンバー 200・201）</li>
 *   <li>todo 指定 EP（getTodo / getChildTodos / updateTodo / changeStatus / addAssignee / removeAssignee）:
 *       {@code TodoAccessGuard#authorize}（非メンバー 403 / 他 scope todoId 404 秘匿 / 正当メンバー 200）</li>
 *   <li>削除・復元 EP（deleteTodo / restoreTodo）: {@code verifyScopeAndOwnerOrAdmin}
 *       （作成者 200・ADMIN 200・非作成者の一般メンバー 403・非メンバー 403・他 scope 404）</li>
 *   <li>bulkChangeStatus: 他 scope の todoId を混入させても対象外（scope 絞りで変更されない）</li>
 * </ul>
 * を Team（スラッグ path）／Org（数値 path）の両系統で検証する。
 *
 * <p>金型: {@code TodoCommentScopeContractIT}（{@code @AutoConfigureMockMvc(addFilters=false)}
 * + 実 MySQL + 手動 SecurityContext + {@code @EnabledIf isDockerAvailable}）。seed 列は同 IT を
 * verbatim 写経して整合を保証する。越境 403/404 は Service/Guard のアプリケーション層例外
 * （{@code COMMON_002} → 403 / {@code TODO_010 NOT_FOUND} → 404）として発生するためフィルタ無効でも検証できる。
 * 未認証は {@code SecurityUtils} の {@code COMMON_000} → 401。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("todo scope 束縛＋membership／owner-or-admin 認可契約テスト（試練 Wave5 PR-A）")
class TodoScopeContractIT extends AbstractMySqlIntegrationTest {
    @Autowired private PlatformTransactionManager lifecycleFixtureTransactionManager;
    private final java.util.Map<Long, String> committedParentTeams = new java.util.LinkedHashMap<>();
    private final java.util.Map<Long, String> committedParentOrganizations = new java.util.LinkedHashMap<>();


    @Autowired private PlatformTransactionManager lifecycleTransactionManager;
    @Autowired private TeamService lifecycleTeamService;
    @Autowired private OrganizationService lifecycleOrganizationService;


    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private TodoRepository todoRepository;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private ProjectMilestoneRepository milestoneRepository;

    @Autowired
    private TodoSharedMemoEntryRepository sharedMemoRepository;

    @PersistenceContext
    private EntityManager em;

    private Long teamAId;
    private Long teamBId;
    private String teamASlug;   // team todo API はスラッグ受け（resolveTeamId(slug)）。path にはこれを渡す
    private String teamBSlug;
    private Long orgAId;
    private Long orgBId;

    private Long ownerTeamAId;   // team A の TODO 作成者（MEMBER）
    private Long memberTeamAId;  // team A の別 MEMBER（非作成者）
    private Long adminTeamAId;   // team A の ADMIN（user_roles）
    private Long memberTeamBId;  // team B のメンバー（team A に対しては非メンバー＝越境攻撃者）
    private Long ownerOrgAId;    // org A の TODO 作成者（MEMBER）
    private Long memberOrgBId;   // org B のメンバー（org A に対しては非メンバー＝越境攻撃者）
    private Long outsiderId;     // どこにも所属しない非メンバー

    private Long todoTeamAId;         // team A の TODO（createdBy = ownerTeamA）
    private Long todoTeamBId;         // team B の TODO（bulk 越境絞りの検証用）
    private Long deletedTodoTeamAId;  // team A の論理削除済み TODO（restore 検証用・createdBy = ownerTeamA）
    private Long todoOrgAId;          // org A の TODO（createdBy = ownerOrgA）

    private Long projectTeamAId;      // team A のプロジェクト（createdBy = ownerTeamA）
    private Long projectTeamBId;      // team B のプロジェクト（他プロジェクトの mid 越境検証用）
    private Long milestoneTeamAId;    // projectTeamA のマイルストーン
    private Long sharedMemoTeamAId;   // todoTeamA の共有メモ（createdBy = ownerTeamA）

    @BeforeEach
    void setUp() {
        // slug は teams/organizations とも @Column(length = 30) のため 30 字以内に収める。
        // base36 圧縮した nanoTime（約12字・英数字）＋ 2字接頭辞で一意化（"ta-"/"tb-"/"oa-"/"ob-" ≤ 30 字）。
        String uniq = Long.toString(System.nanoTime(), 36);
        teamASlug = "ta-" + uniq;
        teamBSlug = "tb-" + uniq;
        String orgASlug = "oa-" + uniq;
        String orgBSlug = "ob-" + uniq;
        teamAId = insertTeam("TODOAUTHZ チームA", teamASlug);
        teamBId = insertTeam("TODOAUTHZ チームB", teamBSlug);
        orgAId = insertOrganization("TODOAUTHZ 組織A", orgASlug);
        orgBId = insertOrganization("TODOAUTHZ 組織B", orgBSlug);

        ownerTeamAId = insertUser("todoauthz-owner-team-a@example.com");
        memberTeamAId = insertUser("todoauthz-member-team-a@example.com");
        adminTeamAId = insertUser("todoauthz-admin-team-a@example.com");
        memberTeamBId = insertUser("todoauthz-member-team-b@example.com");
        ownerOrgAId = insertUser("todoauthz-owner-org-a@example.com");
        memberOrgBId = insertUser("todoauthz-member-org-b@example.com");
        outsiderId = insertUser("todoauthz-outsider@example.com");

        MembershipTestHelper.insertMembership(em, ownerTeamAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, memberTeamAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, memberTeamBId, ScopeType.TEAM, teamBId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, ownerOrgAId, ScopeType.ORGANIZATION, orgAId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, memberOrgBId, ScopeType.ORGANIZATION, orgBId, RoleKind.MEMBER);
        // adminTeamA は user_roles で ADMIN を付与（checkAdminOrAbove が見るのは user_roles 由来のロール）。
        MembershipTestHelper.insertUserRole(em, adminTeamAId, "ADMIN", teamAId, null);
        // 所属の無い（ロールだけ残った）管理者は何もできない（CMP-261230-1248 式の①）ので、所属も付ける。
        MembershipTestHelper.insertMembership(em, adminTeamAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        // outsiderId はどこにも所属させない。

        TodoEntity todoTeamA = todoRepository.save(TodoEntity.builder()
                .scopeType(TodoScopeType.TEAM)
                .scopeId(teamAId)
                .title("TODOAUTHZ チームTODO")
                .status(TodoStatus.OPEN)
                .priority(TodoPriority.MEDIUM)
                .sortOrder(0)
                .createdBy(ownerTeamAId)
                .build());
        todoTeamAId = todoTeamA.getId();

        TodoEntity todoTeamB = todoRepository.save(TodoEntity.builder()
                .scopeType(TodoScopeType.TEAM)
                .scopeId(teamBId)
                .title("TODOAUTHZ チームB TODO")
                .status(TodoStatus.OPEN)
                .priority(TodoPriority.MEDIUM)
                .sortOrder(0)
                .createdBy(memberTeamBId)
                .build());
        todoTeamBId = todoTeamB.getId();

        TodoEntity deletedTodoTeamA = todoRepository.save(TodoEntity.builder()
                .scopeType(TodoScopeType.TEAM)
                .scopeId(teamAId)
                .title("TODOAUTHZ 削除済みチームTODO")
                .status(TodoStatus.OPEN)
                .priority(TodoPriority.MEDIUM)
                .sortOrder(0)
                .createdBy(ownerTeamAId)
                .build());
        deletedTodoTeamA.softDelete();
        deletedTodoTeamA = todoRepository.save(deletedTodoTeamA);
        deletedTodoTeamAId = deletedTodoTeamA.getId();

        TodoEntity todoOrgA = todoRepository.save(TodoEntity.builder()
                .scopeType(TodoScopeType.ORGANIZATION)
                .scopeId(orgAId)
                .title("TODOAUTHZ 組織TODO")
                .status(TodoStatus.OPEN)
                .priority(TodoPriority.MEDIUM)
                .sortOrder(0)
                .createdBy(ownerOrgAId)
                .build());
        todoOrgAId = todoOrgA.getId();

        ProjectEntity projectTeamA = projectRepository.save(ProjectEntity.builder()
                .scopeType(TodoScopeType.TEAM)
                .scopeId(teamAId)
                .title("TODOAUTHZ プロジェクトA")
                .status(com.mannschaft.app.todo.ProjectStatus.ACTIVE)
                .visibility(com.mannschaft.app.todo.ProjectVisibility.MEMBERS_ONLY)
                .createdBy(ownerTeamAId)
                .build());
        projectTeamAId = projectTeamA.getId();

        ProjectEntity projectTeamB = projectRepository.save(ProjectEntity.builder()
                .scopeType(TodoScopeType.TEAM)
                .scopeId(teamBId)
                .title("TODOAUTHZ プロジェクトB")
                .status(com.mannschaft.app.todo.ProjectStatus.ACTIVE)
                .visibility(com.mannschaft.app.todo.ProjectVisibility.MEMBERS_ONLY)
                .createdBy(memberTeamBId)
                .build());
        projectTeamBId = projectTeamB.getId();

        ProjectMilestoneEntity milestoneTeamA = milestoneRepository.save(ProjectMilestoneEntity.builder()
                .projectId(projectTeamAId)
                .title("TODOAUTHZ マイルストーンA")
                .sortOrder((short) 0)
                .isCompleted(false)
                .build());
        milestoneTeamAId = milestoneTeamA.getId();

        TodoSharedMemoEntryEntity sharedMemoTeamA = sharedMemoRepository.save(TodoSharedMemoEntryEntity.builder()
                .todoId(todoTeamAId)
                .userId(ownerTeamAId)
                .memo("TODOAUTHZ 共有メモA")
                .build());
        sharedMemoTeamAId = sharedMemoTeamA.getId();

        em.flush();
        em.clear();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @ParameterizedTest
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @DisplayName("CMP-261004-1821 TODO作成本体入口で親削除がcommitしたら403・TODO不変")
    void scopeLifecycle_TODO削除先行は保存を拒否する(String kind) throws Exception {
        LifecycleTodoFixture fixture = committedLifecycleTodoFixture(kind);
        AtomicBoolean deleted = new AtomicBoolean();
        try {
            MvcResult result;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                String normalized = sql.toLowerCase(Locale.ROOT).stripLeading();
                if ((normalized.startsWith("insert into todos")
                        || normalized.startsWith("insert into scope_lifecycle_locks"))
                        && deleted.compareAndSet(false, true)) {
                    var deletion = new TransactionTemplate(lifecycleTransactionManager);
                    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    deletion.executeWithoutResult(status -> deleteLifecycleScope(fixture));
                }
            })) {
                result = createLifecycleTodo(fixture);
            }
            assertThat(deleted).as("認可後・業務DML前に親削除がcommitした").isTrue();
            assertThat(result.getResponse().getStatus()).isEqualTo(403);
            assertThat(objectMapper.readTree(result.getResponse().getContentAsString())
                    .path("error").path("code").asText()).isEqualTo("COMMON_002");
            assertThat(countLifecycleTodos(fixture)).isZero();
            assertLifecycleScopeDeleted(fixture);
        } finally {
            cleanLifecycleTodoFixture(fixture);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @DisplayName("CMP-261004-1821 TODO保存先行では別接続の親削除が共通行をcommitまで待つ")
    void scopeLifecycle_TODO保存先行は親削除を待たせる(String kind) throws Exception {
        LifecycleTodoFixture fixture = committedLifecycleTodoFixture(kind);
        var executor = Executors.newFixedThreadPool(2);
        try {
            MvcResult result = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor,
                    lifecycleTransactionManager, em, sql -> sql.stripLeading().startsWith("insert into todos"),
                    () -> createLifecycleTodo(fixture), () -> deleteLifecycleScope(fixture));
            assertThat(result.getResponse().getStatus()).isEqualTo(201);
            assertThat(countLifecycleTodos(fixture)).isEqualTo(1);
            assertLifecycleScopeDeleted(fixture);
        } finally {
            executor.shutdownNow();
            cleanLifecycleTodoFixture(fixture);
        }
    }

    private enum StatusMutation {
        TEAM_SINGLE("TEAM"), TEAM_BULK("TEAM"),
        ORG_SINGLE("ORGANIZATION"), ORG_BULK("ORGANIZATION"),
        ASSIGNEE_STATUS("TEAM"), ASSIGNEE_TOGGLE("ORGANIZATION");

        private final String kind;

        StatusMutation(String kind) {
            this.kind = kind;
        }

        private boolean throughAssignee() {
            return this == ASSIGNEE_STATUS || this == ASSIGNEE_TOGGLE;
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(StatusMutation.class)
    @DisplayName("TODO状態変更の認可後・書込前に親削除がcommitしたら既存の拒否コードで状態不変")
    void scopeLifecycleStatus_削除先行の状態変更は保存しない(StatusMutation mutation) throws Exception {
        LifecycleTodoFixture fixture = committedLifecycleTodoFixture(mutation.kind);
        AtomicBoolean deleted = new AtomicBoolean();
        try {
            Long todoId = seedStatusTodo(fixture, mutation);
            MvcResult result;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                String normalized = sql.toLowerCase(Locale.ROOT).stripLeading();
                if ((normalized.startsWith("update todos") || normalized.startsWith("insert into scope_lifecycle_locks"))
                        && deleted.compareAndSet(false, true)) {
                    var deletion = new TransactionTemplate(lifecycleTransactionManager);
                    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    deletion.executeWithoutResult(status -> deleteLifecycleScope(fixture));
                }
            })) {
                result = changeLifecycleTodoStatus(fixture, todoId, mutation);
            }
            assertThat(deleted).as("実認可後、状態更新前に親削除を確定した").isTrue();
            assertLifecycleScopeDeleted(fixture);
            assertThat(result.getResponse().getStatus()).isEqualTo(mutation.throughAssignee() ? 404 : 403);
            assertThat(objectMapper.readTree(result.getResponse().getContentAsString())
                    .path("error").path("code").asText())
                    .isEqualTo(mutation.throughAssignee() ? TodoErrorCode.TODO_NOT_FOUND.getCode() : "COMMON_002");
            assertThat(readLifecycleTodoStatus(todoId)).isEqualTo("OPEN");
        } finally {
            cleanLifecycleTodoFixture(fixture);
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(StatusMutation.class)
    @DisplayName("TODO状態変更が先行したとき、親削除が共通行の実ロックを待つ")
    void scopeLifecycleStatus_状態変更が先なら親削除を待たせる(StatusMutation mutation) throws Exception {
        LifecycleTodoFixture fixture = committedLifecycleTodoFixture(mutation.kind);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Long todoId = seedStatusTodo(fixture, mutation);
            MvcResult result = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor,
                    lifecycleTransactionManager, em, sql -> sql.stripLeading().startsWith("update todos"),
                    () -> changeLifecycleTodoStatus(fixture, todoId, mutation), () -> deleteLifecycleScope(fixture));
            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            assertThat(readLifecycleTodoStatus(todoId)).isEqualTo(mutation == StatusMutation.ASSIGNEE_TOGGLE ? "COMPLETED" : "IN_PROGRESS");
            assertLifecycleScopeDeleted(fixture);
        } finally {
            cleanLifecycleTodoFixture(fixture);
        }
    }

    private Long seedStatusTodo(LifecycleTodoFixture fixture, StatusMutation mutation) throws Exception {
        MvcResult result = createLifecycleTodo(fixture);
        assertThat(result.getResponse().getStatus()).isEqualTo(201);
        Long todoId = objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path("id").longValue();
        if (mutation.throughAssignee()) {
            new TransactionTemplate(lifecycleTransactionManager).executeWithoutResult(status ->
                    em.createNativeQuery("""
                            INSERT INTO todo_assignees (todo_id, user_id, assigned_by, created_at)
                            VALUES (:todoId, :actor, :actor, CURRENT_TIMESTAMP)
                            """).setParameter("todoId", todoId).setParameter("actor", fixture.actor()).executeUpdate());
        }
        return todoId;
    }

    private MvcResult changeLifecycleTodoStatus(LifecycleTodoFixture fixture, Long todoId, StatusMutation mutation) {
        String scopePath = fixture.kind().equals("TEAM")
                ? "/api/v1/teams/" + fixture.slug() + "/todos"
                : "/api/v1/organizations/" + fixture.scopeId() + "/todos";
        String path = switch (mutation) {
            case TEAM_BULK, ORG_BULK -> scopePath + "/bulk-status";
            case TEAM_SINGLE, ORG_SINGLE -> scopePath + "/" + todoId + "/status";
            case ASSIGNEE_STATUS -> "/api/v1/todos/" + todoId + "/status";
            case ASSIGNEE_TOGGLE -> "/api/v1/todos/" + todoId + "/toggle";
        };
        Map<String, ?> request = switch (mutation) {
            case TEAM_BULK, ORG_BULK -> Map.of("todoIds", List.of(todoId), "status", "IN_PROGRESS");
            case ASSIGNEE_TOGGLE -> Map.of("completed", true);
            default -> Map.of("status", "IN_PROGRESS");
        };
        setAuth(fixture.actor());
        try {
            return mockMvc.perform(patch(path)
                    .contentType(MediaType.APPLICATION_JSON).content(json(request))).andReturn();
        } catch (Exception failure) {
            throw new IllegalStateException("実HTTPでTODO状態を変更する試験に失敗", failure);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    @DisplayName("行動メモ起因のTODO完了は親削除が先行したらメモとTODOを更新しない")
    void scopeLifecycleMemo_削除先行では保存しない(boolean edit) throws Exception {
        LifecycleTodoFixture fixture = committedLifecycleTodoFixture("TEAM");
        try {
            Long todoId = seedStatusTodo(fixture, StatusMutation.TEAM_SINGLE);
            Long memoId = edit ? seedLifecycleMemo(fixture, todoId) : null;
            AtomicBoolean deleted = new AtomicBoolean();
            MvcResult result;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                String normalized = sql.toLowerCase(Locale.ROOT).stripLeading();
                if ((normalized.startsWith("update todos") || normalized.startsWith("insert into scope_lifecycle_locks"))
                        && deleted.compareAndSet(false, true)) {
                    var deletion = new TransactionTemplate(lifecycleTransactionManager);
                    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    deletion.executeWithoutResult(status -> deleteLifecycleScope(fixture));
                }
            })) {
                result = writeLifecycleMemo(fixture, todoId, memoId, true);
            }
            assertThat(deleted).as("行動メモの認可からTODO保存までの間に親を削除した").isTrue();
            assertLifecycleScopeDeleted(fixture);
            assertThat(result.getResponse().getStatus()).isEqualTo(404);
            assertThat(readLifecycleTodoStatus(todoId)).isEqualTo("OPEN");
            assertThat(countLifecycleMemos(fixture, true)).isZero();
            assertThat(countLifecycleMemos(fixture, false)).isEqualTo(edit ? 1 : 0);
        } finally {
            cleanLifecycleTodoFixture(fixture);
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    @DisplayName("行動メモ起因のTODO完了が先行したら親削除が共通行の実ロックを待つ")
    void scopeLifecycleMemo_保存先行では親削除が待つ(boolean edit) throws Exception {
        LifecycleTodoFixture fixture = committedLifecycleTodoFixture("TEAM");
        try (var executor = Executors.newFixedThreadPool(2)) {
            Long todoId = seedStatusTodo(fixture, StatusMutation.TEAM_SINGLE);
            Long memoId = edit ? seedLifecycleMemo(fixture, todoId) : null;
            MvcResult result = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor,
                    lifecycleTransactionManager, em, sql -> sql.stripLeading().startsWith("update todos"),
                    () -> writeLifecycleMemo(fixture, todoId, memoId, true), () -> deleteLifecycleScope(fixture));
            assertThat(result.getResponse().getStatus()).isEqualTo(edit ? 200 : 201);
            assertThat(readLifecycleTodoStatus(todoId)).isEqualTo("COMPLETED");
            assertThat(countLifecycleMemos(fixture, true)).isEqualTo(1);
            assertLifecycleScopeDeleted(fixture);
        } finally {
            cleanLifecycleTodoFixture(fixture);
        }
    }

    @Test
    @DisplayName("行動メモ管理者のTODO差し戻しは親削除が先行したら状態を変えない")
    void scopeLifecycleMemoRevert_削除先行では保存しない() throws Exception {
        LifecycleTodoFixture fixture = committedLifecycleTodoFixture("TEAM");
        try {
            Long todoId = seedStatusTodo(fixture, StatusMutation.TEAM_SINGLE);
            Long memoId = seedPostedLifecycleMemo(fixture, todoId);
            AtomicBoolean deleted = new AtomicBoolean();
            MvcResult result;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                String normalized = sql.toLowerCase(Locale.ROOT).stripLeading();
                if ((normalized.startsWith("update todos") || normalized.startsWith("insert into scope_lifecycle_locks"))
                        && deleted.compareAndSet(false, true)) {
                    var deletion = new TransactionTemplate(lifecycleTransactionManager);
                    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    deletion.executeWithoutResult(status -> deleteLifecycleScope(fixture));
                }
            })) {
                result = revertLifecycleMemo(fixture, memoId);
            }
            assertThat(deleted).as("差し戻しの認可からTODO保存までの間に親を削除した").isTrue();
            assertLifecycleScopeDeleted(fixture);
            assertThat(result.getResponse().getStatus()).isEqualTo(403);
            assertThat(readLifecycleTodoStatus(todoId)).isEqualTo("COMPLETED");
        } finally {
            cleanLifecycleTodoFixture(fixture);
        }
    }

    @Test
    @DisplayName("行動メモ管理者のTODO差し戻しが先行したら親削除が共通行の実ロックを待つ")
    void scopeLifecycleMemoRevert_保存先行では親削除が待つ() throws Exception {
        LifecycleTodoFixture fixture = committedLifecycleTodoFixture("TEAM");
        try (var executor = Executors.newFixedThreadPool(2)) {
            Long todoId = seedStatusTodo(fixture, StatusMutation.TEAM_SINGLE);
            Long memoId = seedPostedLifecycleMemo(fixture, todoId);
            MvcResult result = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor,
                    lifecycleTransactionManager, em, sql -> sql.stripLeading().startsWith("update todos"),
                    () -> revertLifecycleMemo(fixture, memoId), () -> deleteLifecycleScope(fixture));
            assertThat(result.getResponse().getStatus()).isEqualTo(204);
            assertThat(readLifecycleTodoStatus(todoId)).isEqualTo("OPEN");
            assertLifecycleScopeDeleted(fixture);
        } finally {
            cleanLifecycleTodoFixture(fixture);
        }
    }

    private Long seedPostedLifecycleMemo(LifecycleTodoFixture fixture, Long todoId) throws Exception {
        MvcResult result = writeLifecycleMemo(fixture, todoId, null, true);
        assertThat(result.getResponse().getStatus()).isEqualTo(201);
        Long memoId = objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path("id").longValue();
        new TransactionTemplate(lifecycleTransactionManager).executeWithoutResult(status -> {
            MembershipTestHelper.insertUserRole(em, fixture.actor(), "ADMIN", fixture.scopeId(), null);
            em.createNativeQuery("UPDATE action_memos SET posted_team_id=:team WHERE id=:memoId AND user_id=:actor")
                    .setParameter("team", fixture.scopeId()).setParameter("memoId", memoId)
                    .setParameter("actor", fixture.actor()).executeUpdate();
        });
        return memoId;
    }

    private MvcResult revertLifecycleMemo(LifecycleTodoFixture fixture, Long memoId) {
        setAuth(fixture.actor());
        try {
            return mockMvc.perform(delete("/api/v1/action-memos/{id}/complete-todo", memoId)).andReturn();
        } catch (Exception failure) {
            throw new IllegalStateException("実HTTPで行動メモのTODOを差し戻す試験に失敗", failure);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private Long seedLifecycleMemo(LifecycleTodoFixture fixture, Long todoId) throws Exception {
        MvcResult result = writeLifecycleMemo(fixture, todoId, null, false);
        assertThat(result.getResponse().getStatus()).isEqualTo(201);
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path("id").longValue();
    }

    private MvcResult writeLifecycleMemo(LifecycleTodoFixture fixture, Long todoId, Long memoId, boolean complete) {
        setAuth(fixture.actor());
        try {
            var http = memoId == null ? post("/api/v1/action-memos") : patch("/api/v1/action-memos/{id}", memoId);
            Map<String, ?> request = memoId == null
                    ? Map.of("content", "CMP1821 TODO race", "related_todo_id", todoId, "completes_todo", complete)
                    : Map.of("completes_todo", complete);
            return mockMvc.perform(http.contentType(MediaType.APPLICATION_JSON).content(json(request))).andReturn();
        } catch (Exception failure) {
            throw new IllegalStateException("実HTTPで行動メモを保存する試験に失敗", failure);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private long countLifecycleMemos(LifecycleTodoFixture fixture, boolean completed) {
        return new TransactionTemplate(lifecycleTransactionManager).execute(status -> ((Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM action_memos WHERE user_id=:actor AND completes_todo=:completed")
                .setParameter("actor", fixture.actor()).setParameter("completed", completed).getSingleResult()).longValue());
    }

    private String readLifecycleTodoStatus(Long todoId) {
        return new TransactionTemplate(lifecycleTransactionManager).execute(status -> (String) em.createNativeQuery(
                        "SELECT status FROM todos WHERE id=:id")
                .setParameter("id", todoId).getSingleResult());
    }

    /** 既存fixtureをrollbackしてから、この試験が必要とする親・操作者・在籍だけcommitする。 */
    private LifecycleTodoFixture committedLifecycleTodoFixture(String kind) {
        assertThat(TestTransaction.isActive()).isTrue();
        TestTransaction.flagForRollback();
        TestTransaction.end();
        String slug = "c1821-" + java.util.UUID.randomUUID().toString().substring(0, 22);
        return new TransactionTemplate(lifecycleTransactionManager).execute(status -> {
            Long ownerId = kind.equals("TEAM")
                    ? insertTeam("CMP1821 TODO", slug) : insertOrganization("CMP1821 TODO", slug);
            Long actor = insertUser(slug + "@example.com");
            MembershipTestHelper.insertMembership(em, actor, ScopeType.valueOf(kind), ownerId, RoleKind.MEMBER);
            return new LifecycleTodoFixture(kind, ownerId, slug, actor);
        });
    }

    private MvcResult createLifecycleTodo(LifecycleTodoFixture fixture) {
        setAuth(fixture.actor());
        String path = fixture.kind().equals("TEAM")
                ? "/api/v1/teams/" + fixture.slug() + "/todos"
                : "/api/v1/organizations/" + fixture.scopeId() + "/todos";
        try {
            return mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("title", "CMP1821 TODO race")))).andReturn();
        } catch (Exception failure) {
            throw new IllegalStateException("実HTTPのTODO作成に失敗", failure);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private void deleteLifecycleScope(LifecycleTodoFixture fixture) {
        if (fixture.kind().equals("TEAM")) {
            lifecycleTeamService.deleteTeam(fixture.scopeId(), fixture.actor());
        } else {
            lifecycleOrganizationService.deleteOrganization(fixture.scopeId(), fixture.actor());
        }
    }

    private long countLifecycleTodos(LifecycleTodoFixture fixture) {
        return new TransactionTemplate(lifecycleTransactionManager).execute(status -> ((Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM todos WHERE scope_type=:kind AND scope_id=:id")
                .setParameter("kind", fixture.kind()).setParameter("id", fixture.scopeId()).getSingleResult()).longValue());
    }

    private void assertLifecycleScopeDeleted(LifecycleTodoFixture fixture) {
        String table = fixture.kind().equals("TEAM") ? "teams" : "organizations";
        Long count = new TransactionTemplate(lifecycleTransactionManager).execute(status -> ((Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM " + table + " WHERE id=:id AND slug=:slug AND deleted_at IS NOT NULL")
                .setParameter("id", fixture.scopeId()).setParameter("slug", fixture.slug()).getSingleResult()).longValue());
        assertThat(count).isEqualTo(1);
    }

    private void cleanLifecycleTodoFixture(LifecycleTodoFixture fixture) {
        new TransactionTemplate(lifecycleTransactionManager).executeWithoutResult(status -> {
            String table = fixture.kind().equals("TEAM") ? "teams" : "organizations";
            long owned = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM " + table + " WHERE id=:id AND slug=:slug")
                    .setParameter("id", fixture.scopeId()).setParameter("slug", fixture.slug()).getSingleResult()).longValue();
            assertThat(owned).as("この試験の親IDとslugだけを削除する").isEqualTo(1);
            em.createNativeQuery("DELETE FROM todos WHERE scope_type=:kind AND scope_id=:id AND created_by=:actor")
                    .setParameter("kind", fixture.kind()).setParameter("id", fixture.scopeId())
                    .setParameter("actor", fixture.actor()).executeUpdate();
            em.createNativeQuery("DELETE FROM memberships WHERE user_id=:actor AND scope_type=:kind AND scope_id=:id")
                    .setParameter("actor", fixture.actor()).setParameter("kind", fixture.kind())
                    .setParameter("id", fixture.scopeId()).executeUpdate();
            if (fixture.kind().equals("TEAM")) {
                em.createNativeQuery("DELETE FROM user_roles WHERE user_id=:actor AND team_id=:id")
                        .setParameter("actor", fixture.actor()).setParameter("id", fixture.scopeId()).executeUpdate();
            }
            ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, fixture.kind(), fixture.scopeId());
            em.createNativeQuery("DELETE FROM " + table + " WHERE id=:id AND slug=:slug")
                    .setParameter("id", fixture.scopeId()).setParameter("slug", fixture.slug()).executeUpdate();
            em.createNativeQuery("DELETE FROM users WHERE id=:actor").setParameter("actor", fixture.actor()).executeUpdate();
        });
    }

    private record LifecycleTodoFixture(String kind, Long scopeId, String slug, Long actor) {
    }

    // ═════════════════════════════════════════════════════════════════════
    // 1. getTodo（TodoAccessGuard#authorize・最重点: 現状生 IDOR）— Team + Org
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("1. GET /todos/{id}（詳細取得・scope 束縛＋membership）")
    class GetTodo extends CommittedParentCleanup {

        @Test
        @DisplayName("Team: 未認証は401")
        void team_未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(get("/api/v1/teams/{teamId}/todos/{id}", teamASlug, todoTeamAId))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("Team: 非メンバー(outsider)は403")
        void team_非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/todos/{id}", teamASlug, todoTeamAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("Team: 別scopeメンバー(teamBメンバーがteamAのURL)は403")
        void team_別scopeメンバーは403() throws Exception {
            setAuth(memberTeamBId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/todos/{id}", teamASlug, todoTeamAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("Team: 正当メンバーは200")
        void team_正当メンバーは200() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/todos/{id}", teamASlug, todoTeamAId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("Team: BOLA 他scope todoId を自チームURLで指定→404秘匿（生IDOR根治）")
        void team_BOLAは404秘匿() throws Exception {
            setAuth(memberTeamBId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/todos/{id}", teamBSlug, todoTeamAId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("Org: 非メンバーは403")
        void org_非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/organizations/{orgId}/todos/{id}", orgAId, todoOrgAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("Org: 別scopeメンバー(orgBメンバー)は403")
        void org_別scopeメンバーは403() throws Exception {
            setAuth(memberOrgBId);
            mockMvc.perform(get("/api/v1/organizations/{orgId}/todos/{id}", orgAId, todoOrgAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("Org: 正当メンバーは200")
        void org_正当メンバーは200() throws Exception {
            setAuth(ownerOrgAId);
            mockMvc.perform(get("/api/v1/organizations/{orgId}/todos/{id}", orgAId, todoOrgAId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("Org: BOLA orgBメンバーが自組織URLでorgAのtodoId→404秘匿")
        void org_BOLAは404秘匿() throws Exception {
            setAuth(memberOrgBId);
            mockMvc.perform(get("/api/v1/organizations/{orgId}/todos/{id}", orgBId, todoOrgAId))
                    .andExpect(status().isNotFound());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 2. getChildTodos（TodoAccessGuard#authorize・GET）— Team
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("2. GET /todos/{id}/children（子一覧・scope 束縛＋membership）")
    class GetChildTodos extends CommittedParentCleanup {

        @Test
        @DisplayName("非メンバーは403")
        void 非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/todos/{id}/children", teamASlug, todoTeamAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("BOLA 他scope todoId→404秘匿")
        void BOLAは404秘匿() throws Exception {
            setAuth(memberTeamBId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/todos/{id}/children", teamBSlug, todoTeamAId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("正当メンバーは200")
        void 正当メンバーは200() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/todos/{id}/children", teamASlug, todoTeamAId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 3. changeStatus / addAssignee（TodoAccessGuard#authorize・変更系）— Team + Org
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("3. 変更系 EP（changeStatus / addAssignee・scope 束縛＋membership）")
    class WriteWithMembership extends CommittedParentCleanup {

        @Test
        @DisplayName("changeStatus Team: 非メンバーは403")
        void changeStatus_team_非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(patch("/api/v1/teams/{teamId}/todos/{id}/status", teamASlug, todoTeamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("status", "IN_PROGRESS"))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("changeStatus Team: BOLA 他scope todoId→404秘匿")
        void changeStatus_team_BOLAは404秘匿() throws Exception {
            setAuth(memberTeamBId);
            mockMvc.perform(patch("/api/v1/teams/{teamId}/todos/{id}/status", teamBSlug, todoTeamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("status", "IN_PROGRESS"))))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("changeStatus Team: 正当メンバーは200")
        void changeStatus_team_正当メンバーは200() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(patch("/api/v1/teams/{teamId}/todos/{id}/status", teamASlug, todoTeamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("status", "IN_PROGRESS"))))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("changeStatus Org: 非メンバーは403")
        void changeStatus_org_非メンバーは403() throws Exception {
            setAuth(memberOrgBId);
            mockMvc.perform(patch("/api/v1/organizations/{orgId}/todos/{id}/status", orgAId, todoOrgAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("status", "IN_PROGRESS"))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("changeStatus Org: 正当メンバーは200")
        void changeStatus_org_正当メンバーは200() throws Exception {
            setAuth(ownerOrgAId);
            mockMvc.perform(patch("/api/v1/organizations/{orgId}/todos/{id}/status", orgAId, todoOrgAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("status", "IN_PROGRESS"))))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("addAssignee Team: 非メンバーは403")
        void addAssignee_team_非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/todos/{id}/assignees", teamASlug, todoTeamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("userId", memberTeamAId))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("addAssignee Team: BOLA 他scope todoId→404秘匿")
        void addAssignee_team_BOLAは404秘匿() throws Exception {
            setAuth(memberTeamBId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/todos/{id}/assignees", teamBSlug, todoTeamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("userId", memberTeamBId))))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("addAssignee Team: 正当メンバーは201")
        void addAssignee_team_正当メンバーは201() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/todos/{id}/assignees", teamASlug, todoTeamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("userId", memberTeamAId))))
                    .andExpect(status().isCreated());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 4. scope 級 EP（requireScopeMember: listTodos / createTodo / gantt）— Team + Org
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("4. scope 級 EP（listTodos / createTodo / gantt・membership のみ）")
    class ScopeLevel extends CommittedParentCleanup {

        @Test
        @DisplayName("listTodos Team: 非メンバーは403")
        void listTodos_team_非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/todos", teamASlug))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("listTodos Team: 正当メンバーは200")
        void listTodos_team_正当メンバーは200() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/todos", teamASlug))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("listTodos Org: 非メンバーは403 / 正当メンバーは200")
        void listTodos_org() throws Exception {
            setAuth(memberOrgBId);
            mockMvc.perform(get("/api/v1/organizations/{orgId}/todos", orgAId))
                    .andExpect(status().isForbidden());
            setAuth(ownerOrgAId);
            mockMvc.perform(get("/api/v1/organizations/{orgId}/todos", orgAId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("createTodo Team: 非メンバーは403")
        void createTodo_team_非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/todos", teamASlug)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("title", "越境作成"))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("createTodo Team: 正当メンバーは201")
        void createTodo_team_正当メンバーは201() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/todos", teamASlug)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("title", "正当な作成"))))
                    .andExpect(status().isCreated());
        }

        @Test
        @DisplayName("createTodo Org: 非メンバーは403")
        void createTodo_org_非メンバーは403() throws Exception {
            setAuth(memberOrgBId);
            mockMvc.perform(post("/api/v1/organizations/{orgId}/todos", orgAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("title", "越境作成"))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("gantt Team: 非メンバーは403")
        void gantt_team_非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/todos/gantt", teamASlug)
                            .param("from", "2999-01-01").param("to", "2999-12-31"))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("gantt Team: 正当メンバーは200（0件でも404化せず空で返る）")
        void gantt_team_正当メンバーは空でも200() throws Exception {
            setAuth(memberTeamAId);
            // 未来日レンジ → 該当 TODO なし。requireScopeMember は todo 件数に依存しないため 200。
            mockMvc.perform(get("/api/v1/teams/{teamId}/todos/gantt", teamASlug)
                            .param("from", "2999-01-01").param("to", "2999-12-31"))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 5. 削除・復元（verifyScopeAndOwnerOrAdmin: 作成者 or ADMIN）— Team 全マトリクス + Org
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("5. deleteTodo / restoreTodo（作成者 or ADMIN）")
    class OwnerOrAdmin extends CommittedParentCleanup {

        @Test
        @DisplayName("deleteTodo Team: 作成者本人は204")
        void delete_team_作成者は204() throws Exception {
            setAuth(ownerTeamAId);
            mockMvc.perform(delete("/api/v1/teams/{teamId}/todos/{id}", teamASlug, todoTeamAId))
                    .andExpect(status().isNoContent());
        }

        @Test
        @DisplayName("deleteTodo Team: ADMIN(非作成者)は204")
        void delete_team_ADMINは204() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(delete("/api/v1/teams/{teamId}/todos/{id}", teamASlug, todoTeamAId))
                    .andExpect(status().isNoContent());
        }

        @Test
        @DisplayName("deleteTodo Team: 非作成者の一般メンバーは403")
        void delete_team_非作成者メンバーは403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(delete("/api/v1/teams/{teamId}/todos/{id}", teamASlug, todoTeamAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("deleteTodo Team: 非メンバーは403")
        void delete_team_非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(delete("/api/v1/teams/{teamId}/todos/{id}", teamASlug, todoTeamAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("deleteTodo Team: BOLA 他scope todoId→404秘匿")
        void delete_team_BOLAは404秘匿() throws Exception {
            setAuth(memberTeamBId);
            mockMvc.perform(delete("/api/v1/teams/{teamId}/todos/{id}", teamBSlug, todoTeamAId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("deleteTodo Org: 作成者本人は204")
        void delete_org_作成者は204() throws Exception {
            setAuth(ownerOrgAId);
            mockMvc.perform(delete("/api/v1/organizations/{orgId}/todos/{id}", orgAId, todoOrgAId))
                    .andExpect(status().isNoContent());
        }

        @Test
        @DisplayName("restoreTodo Team: 作成者本人は200")
        void restore_team_作成者は200() throws Exception {
            setAuth(ownerTeamAId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/todos/{id}/restore", teamASlug, deletedTodoTeamAId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("restoreTodo Team: 非作成者の一般メンバーは403")
        void restore_team_非作成者メンバーは403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/todos/{id}/restore", teamASlug, deletedTodoTeamAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("restoreTodo Team: 非メンバーは403")
        void restore_team_非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/todos/{id}/restore", teamASlug, deletedTodoTeamAId))
                    .andExpect(status().isForbidden());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 6. bulkChangeStatus（requireScopeMember ＋ 内部 scope 絞り・越境 BOLA 根治）— Team
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("6. PATCH /todos/bulk-status（membership ＋ scope 絞り）")
    class BulkChangeStatus extends CommittedParentCleanup {

        @Test
        @DisplayName("非メンバーは403")
        void 非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(patch("/api/v1/teams/{teamId}/todos/bulk-status", teamASlug)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("todoIds", List.of(todoTeamAId), "status", "IN_PROGRESS"))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("越境 id 混入: 自 scope の todo のみ変更され、他 scope の todo は変更されない")
        void 越境id混入は対象外() throws Exception {
            setAuth(ownerTeamAId);
            mockMvc.perform(patch("/api/v1/teams/{teamId}/todos/bulk-status", teamASlug)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of(
                                    "todoIds", List.of(todoTeamAId, todoTeamBId),
                                    "status", "IN_PROGRESS"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[0].id").value(todoTeamAId.intValue()))
                    .andExpect(jsonPath("$.skippedLockedIds.length()").value(0));

            em.flush();
            em.clear();
            // 自 scope（teamA）の todo は IN_PROGRESS に変更される。
            assertThat(todoRepository.findById(todoTeamAId).orElseThrow().getStatus())
                    .isEqualTo(TodoStatus.IN_PROGRESS);
            // 他 scope（teamB）の todo は scope 絞りで対象外 → 変更されない（OPEN のまま）。
            assertThat(todoRepository.findById(todoTeamBId).orElseThrow().getStatus())
                    .isEqualTo(TodoStatus.OPEN);
        }

        @Test
        @DisplayName("ロック済みだけ返し、越境と論理削除 ID は応答に漏らさない")
        void ロック済みと越境と論理削除は区別される() throws Exception {
            TodoEntity locked = todoRepository.findById(todoTeamAId).orElseThrow();
            locked.lockByMilestone();
            todoRepository.saveAndFlush(locked);
            setAuth(ownerTeamAId);

            mockMvc.perform(patch("/api/v1/teams/{teamId}/todos/bulk-status", teamASlug)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("todoIds", List.of(todoTeamAId, todoTeamBId,
                                            deletedTodoTeamAId), "status", "IN_PROGRESS"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(0))
                    .andExpect(jsonPath("$.skippedLockedIds.length()").value(1))
                    .andExpect(jsonPath("$.skippedLockedIds[0]").value(todoTeamAId.intValue()));

            em.flush();
            em.clear();
            assertThat(todoRepository.findById(todoTeamAId).orElseThrow().getStatus())
                    .isEqualTo(TodoStatus.OPEN);
            assertThat(todoRepository.findById(todoTeamBId).orElseThrow().getStatus())
                    .isEqualTo(TodoStatus.OPEN);
        }

        @Test
        @DisplayName("組織一括変更もロック済み ID を返す")
        void 組織一括変更も同じ応答形式() throws Exception {
            TodoEntity locked = todoRepository.findById(todoOrgAId).orElseThrow();
            locked.lockByMilestone();
            todoRepository.saveAndFlush(locked);
            setAuth(ownerOrgAId);

            mockMvc.perform(patch("/api/v1/organizations/{orgId}/todos/bulk-status", orgAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("todoIds", List.of(todoOrgAId),
                                    "status", "IN_PROGRESS"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(0))
                    .andExpect(jsonPath("$.skippedLockedIds[0]").value(todoOrgAId.intValue()));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 7. ErrorCode ステータス写像是正ロットA — 追加登録した 404 秘匿の契約固定
    //    （TODO_007/012/015/016/050/060。TODO_016 は TodoCommentScopeContractIT で既に固定済み）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("7. ロットA追加404: milestone / assignee / shared-memo / personal-memo")
    class LotAAdditionalNotFound extends CommittedParentCleanup {

        @Test
        @DisplayName("MILESTONE_NOT_FOUND(TODO_007): 他プロジェクトのmidを指定した削除は404")
        void milestone_他プロジェクトのmidは404() throws Exception {
            setAuth(memberTeamBId);
            // マイルストーンを消せない一般メンバーには、照合より先に権限で断る（CMP-261230-1946）
            mockMvc.perform(delete("/api/v1/teams/{teamId}/projects/{id}/milestones/{mid}",
                            teamBSlug, projectTeamBId, milestoneTeamAId))
                    .andExpect(status().isForbidden());

            MembershipTestHelper.insertUserRole(em, memberTeamBId, "ADMIN", teamBId, null);
            mockMvc.perform(delete("/api/v1/teams/{teamId}/projects/{id}/milestones/{mid}",
                            teamBSlug, projectTeamBId, milestoneTeamAId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("TODO_007"));
        }

        @Test
        @DisplayName("ASSIGNEE_NOT_FOUND(TODO_015): 割り当てられていないuserIdの削除は404")
        void assignee_未割当ユーザーの削除は404() throws Exception {
            setAuth(ownerTeamAId);
            mockMvc.perform(delete("/api/v1/teams/{teamId}/todos/{id}/assignees/{userId}",
                            teamASlug, todoTeamAId, memberTeamAId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("SHARED_MEMO_NOT_FOUND(TODO_050): 存在しないmemoIdの削除は404")
        void sharedMemo_他todoのmemoIdは404() throws Exception {
            setAuth(memberTeamBId);
            mockMvc.perform(delete("/api/v1/teams/{teamId}/todos/{id}/memos/{memoId}",
                            teamBSlug, todoTeamBId, sharedMemoTeamAId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("PERSONAL_MEMO_NOT_FOUND(TODO_060): 未作成の個人メモ取得は404")
        void personalMemo_未作成は404() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/todos/{id}/my-memo", teamASlug, todoTeamAId))
                    .andExpect(status().isNotFound());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー（seed 列は TodoCommentScopeContractIT を verbatim 写経）
    // ═════════════════════════════════════════════════════════════════════

    private String json(Object body) throws Exception {
        return objectMapper.writeValueAsString(body);
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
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
                                + "VALUES (:email, :emailLookup, 'TODOAUTHZ', 'テスト', 'TODOAUTHZ テスト', 'ACTIVE', "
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
        if (!TestTransaction.isActive()) {
            return insertTeamRow(name, slug);
        }
        Long id = committedParentFixture().execute(status -> insertTeamRow(name, slug));
        committedParentTeams.put(id, slug);
        return id;
    }

    private Long insertTeamRow(String name, String slug) {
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

    private Long insertOrganization(String name, String slug) {
        if (!TestTransaction.isActive()) {
            return insertOrganizationRow(name, slug);
        }
        Long id = committedParentFixture().execute(status -> insertOrganizationRow(name, slug));
        committedParentOrganizations.put(id, slug);
        return id;
    }

    private Long insertOrganizationRow(String name, String slug) {
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, :slug, NOW(), NOW())")
                .setParameter("name", name)
                .setParameter("slug", slug)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE slug = :slug")
                .setParameter("slug", slug)
                .getSingleResult()).longValue();
    }
    /** owner PRIMARY照会に必要な親だけcommitする。その他のfixtureは従来のrollbackを保つ。 */
    private TransactionTemplate committedParentFixture() {
        TransactionTemplate tx = new TransactionTemplate(lifecycleFixtureTransactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return tx;
    }

    abstract class CommittedParentCleanup {
        @AfterTransaction
        void cleanupParentsAfterNestedRollback() {
            TodoScopeContractIT.this.cleanupCommittedParents();
        }
    }

    @AfterTransaction
    void cleanupCommittedParents() {
        committedParentFixture().executeWithoutResult(status -> {
            for (var entry : committedParentTeams.entrySet()) {
                long owned = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM teams WHERE id=:id AND slug=:slug")
                        .setParameter("id", entry.getKey()).setParameter("slug", entry.getValue()).getSingleResult()).longValue();
                assertThat(owned).as("自作親のIDとslugが一致する").isEqualTo(1);
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, "TEAM", entry.getKey());
                em.createNativeQuery("DELETE FROM teams WHERE id=:id AND slug=:slug")
                        .setParameter("id", entry.getKey()).setParameter("slug", entry.getValue()).executeUpdate();
            }
            for (var entry : committedParentOrganizations.entrySet()) {
                long owned = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM organizations WHERE id=:id AND slug=:slug")
                        .setParameter("id", entry.getKey()).setParameter("slug", entry.getValue()).getSingleResult()).longValue();
                assertThat(owned).as("自作親のIDとslugが一致する").isEqualTo(1);
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, "ORGANIZATION", entry.getKey());
                em.createNativeQuery("DELETE FROM organizations WHERE id=:id AND slug=:slug")
                        .setParameter("id", entry.getKey()).setParameter("slug", entry.getValue()).executeUpdate();
            }
        });
        committedParentTeams.clear();
        committedParentOrganizations.clear();
    }

}
