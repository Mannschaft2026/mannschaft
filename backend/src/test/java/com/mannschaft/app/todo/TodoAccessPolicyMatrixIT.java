package com.mannschaft.app.todo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.schedule.EventType;
import com.mannschaft.app.schedule.MinViewRole;
import com.mannschaft.app.schedule.ScheduleStatus;
import com.mannschaft.app.schedule.ScheduleVisibility;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.quickmemo.entity.QuickMemoEntity;
import com.mannschaft.app.todo.entity.ProjectEntity;
import com.mannschaft.app.todo.entity.ProjectMilestoneEntity;
import com.mannschaft.app.todo.entity.TodoAssigneeEntity;
import com.mannschaft.app.todo.entity.TodoCommentEntity;
import com.mannschaft.app.todo.entity.TodoEntity;
import com.mannschaft.app.todo.entity.TodoPersonalMemoEntity;
import com.mannschaft.app.todo.entity.TodoSharedMemoEntryEntity;
import com.mannschaft.app.todo.entity.TodoStatusLabelEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * CMP-261230-1248: TODO に届く全入口の突き合わせ試験。
 *
 * <p>同じ TODO・同じ人・同じ操作を、チーム・組織の入口と個人の入口、および他機能から叩き、
 * {@code docs/security/todo_access_policy_design.md} §2.1 の式から作った期待値と、応答・DB の変化を比べる。
 * 期待値は {@link #ALLOWED}（表）と {@link #expectedStatusOfScopeEntry} / {@link #expectedStatusOfPersonalEntry}
 * （入口の条件）だけに持つ。<b>製品コードの判定（TodoAccessPolicy）を呼んで期待値を作ってはならない</b>
 * （同じ間違いを両方がしたときに見逃すため）。</p>
 *
 * <p>入口の一覧は {@link #OPERATIONS}。入口を足したら、登録漏れの検査
 * （{@code common.architecture.TodoEntryPointAuthorizationGuardTest}）が操作の名前の登録を求める。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("TODO の可否の突き合わせ（全入口 × 主体 × スコープ）")
class TodoAccessPolicyMatrixIT extends AbstractMySqlIntegrationTest {

    // ───────────────────────── 期待値（設計 §2.1 の表。ここだけが正本）─────────────────────────

    /** 表の列。作成者かつ担当者の人は両方の列を持つ。空なら「所属していない・サポーター・ゲスト」。 */
    private enum Column { ADMIN, CREATOR, ASSIGNEE, MEMBER }

    /** 表の行。COMMENT_* は「コメント・共有メモの編集は本人、削除は本人か管理者・副管理者」。 */
    private enum Row { VIEW, PROGRESS, ASSIGN, EDIT, DELETE, RESTORE, CREATE, NOTE_EDIT_OTHERS, NOTE_DELETE_OTHERS }

    private static final Map<Row, Set<Column>> ALLOWED = new EnumMap<>(Map.of(
            Row.VIEW, EnumSet.of(Column.ADMIN, Column.CREATOR, Column.ASSIGNEE, Column.MEMBER),
            Row.PROGRESS, EnumSet.of(Column.ADMIN, Column.CREATOR, Column.ASSIGNEE, Column.MEMBER),
            Row.ASSIGN, EnumSet.of(Column.ADMIN, Column.CREATOR, Column.ASSIGNEE, Column.MEMBER),
            Row.EDIT, EnumSet.of(Column.ADMIN, Column.CREATOR, Column.ASSIGNEE),
            Row.DELETE, EnumSet.of(Column.ADMIN, Column.CREATOR),
            Row.RESTORE, EnumSet.of(Column.ADMIN, Column.CREATOR),
            Row.CREATE, EnumSet.of(Column.ADMIN, Column.MEMBER),
            Row.NOTE_EDIT_OTHERS, EnumSet.noneOf(Column.class),
            Row.NOTE_DELETE_OTHERS, EnumSet.of(Column.ADMIN)));

    /** 主体。列は「いま所属していて中身を見られる」人だけが持つ（式の①）。一般の人は全員 MEMBER 列も持つ。 */
    private enum Actor {
        ADMIN(true, false, Column.ADMIN, Column.MEMBER),
        DEPUTY_ADMIN(true, false, Column.ADMIN, Column.MEMBER),
        CREATOR(true, false, Column.CREATOR, Column.MEMBER),
        ASSIGNEE(true, true, Column.ASSIGNEE, Column.MEMBER),
        CREATOR_ASSIGNEE(true, true, Column.CREATOR, Column.ASSIGNEE, Column.MEMBER),
        MEMBER(true, false, Column.MEMBER),
        SUPPORTER(false, false),
        SUPPORTER_ASSIGNEE(false, true),
        GUEST(false, false),
        GUEST_ASSIGNEE(false, true),
        LEFT_ASSIGNEE(false, true),
        LEFT_CREATOR(false, false),
        OUTSIDER(false, false);

        private final boolean belongs;
        private final boolean assignee;
        private final Set<Column> columns;

        Actor(boolean belongs, boolean assignee, Column... columns) {
            this.belongs = belongs;
            this.assignee = assignee;
            this.columns = Set.of(columns);
        }

        private boolean isCreator() {
            return this == CREATOR || this == CREATOR_ASSIGNEE || this == LEFT_CREATOR;
        }

        private boolean allowed(Row row) {
            return columns.stream().anyMatch(ALLOWED.get(row)::contains);
        }
    }

    /** 個人の TODO（持ち主＝scope_id。作成者は別人＝シフト由来の TODO と同じ形）の主体。 */
    private enum PersonalActor { OWNER, NON_OWNER_CREATOR, NON_OWNER_ASSIGNEE, OUTSIDER }

    /** チーム・組織の入口: 表で×なら 403。 */
    private static boolean expectedStatusOfScopeEntry(Row row, Actor actor, int status) {
        return actor.allowed(row) ? is2xx(status) : status == 403;
    }

    /** 個人の入口: 「自分が担当者」かつ「消す・戻すは個人の TODO だけ」。だめなら 404。 */
    private static boolean personalEntryAllowed(Row row, Actor actor) {
        return actor.assignee && row != Row.DELETE && row != Row.RESTORE && actor.allowed(row);
    }

    private static boolean expectedStatusOfPersonalEntry(boolean allowed, int status) {
        return allowed ? is2xx(status) : status == 404;
    }

    private static boolean is2xx(int status) {
        return status >= 200 && status < 300;
    }

    // ───────────────────────── 入口の一覧 ─────────────────────────

    /** 操作ごとの下準備と材料。 */
    private record Case(Scope scope, Long todoId, Long actorId, Long commentId, Long memoId, Long scheduleId) {
    }

    /**
     * 入口1つ。
     *
     * @param scopePath    チーム・組織の入口（{@code /todos} より後ろ）。無ければ null
     * @param personalPath 個人の入口。無ければ null
     * @param writes       成功したら DB が変わるか
     */
    private record Operation(String name, Row row, String method, String scopePath, String personalPath,
                             boolean writes, Function<Case, Object> body) {
    }

    private static final String RANGE = "?from=2026-12-01&to=2027-01-31";

    private static final List<Operation> OPERATIONS = List.of(
            op("一覧", Row.VIEW, "GET", "", null, false, c -> null),
            op("ガント", Row.VIEW, "GET", "/gantt" + RANGE, null, false, c -> null),
            op("プロジェクト配下の一覧", Row.VIEW, "GET", "../projects/{project}/todos", null, false, c -> null),
            op("作成", Row.CREATE, "POST", "", null, true, c -> Map.of("title", "新規", "priority", "MEDIUM")),
            op("詳細", Row.VIEW, "GET", "/{id}", "/{id}", false, c -> null),
            op("子の一覧", Row.VIEW, "GET", "/{id}/children", "/{id}/children", false, c -> null),
            op("状態変更", Row.PROGRESS, "PATCH", "/{id}/status", "/{id}/status", true,
                    c -> Map.of("status", "IN_PROGRESS")),
            op("完了の切替", Row.PROGRESS, "PATCH", null, "/{id}/toggle", true, c -> Map.of("completed", true)),
            op("一括の状態変更", Row.PROGRESS, "PATCH", "/bulk-status", null, true,
                    c -> Map.of("todoIds", List.of(c.todoId()), "status", "IN_PROGRESS")),
            op("進捗率", Row.PROGRESS, "PATCH", "/{id}/progress", "/{id}/progress", true,
                    c -> Map.of("progressRate", 40)),
            op("内容の更新(PUT)", Row.EDIT, "PUT", "/{id}", "/{id}", true,
                    c -> Map.of("title", "書き換え", "priority", "HIGH")),
            op("進捗の計算方法", Row.EDIT, "PATCH", "/{id}/progress-mode", "/{id}/progress-mode", true,
                    c -> Map.of("progressManual", false)),
            op("スケジュール連携", Row.EDIT, "POST", "/{id}/link-schedule", "/{id}/link-schedule", true,
                    c -> Map.of("scheduleId", c.scheduleId())),
            op("スケジュール連携の解除", Row.EDIT, "DELETE", "/{id}/link-schedule", "/{id}/link-schedule", true,
                    c -> null),
            op("削除", Row.DELETE, "DELETE", "/{id}", "/{id}", true, c -> null),
            op("復元", Row.RESTORE, "POST", "/{id}/restore", "/{id}/restore", true, c -> null),
            op("担当者の追加", Row.ASSIGN, "POST", "/{id}/assignees", null, true,
                    c -> Map.of("userId", c.scope().extraMember)),
            op("担当者を外す", Row.ASSIGN, "DELETE", "/{id}/assignees/{actorAssignee}", null, true, c -> null),
            op("引き継ぎ", Row.ASSIGN, "POST", "/{id}/handoff", null, true,
                    c -> Map.of("toUserIds", List.of(c.scope().extraMember), "statusLabelId", c.scope().labelId)),
            op("引き継ぎの履歴", Row.VIEW, "GET", "/{id}/handoffs", null, false, c -> null),
            op("コメント一覧", Row.VIEW, "GET", "/{id}/comments", null, false, c -> null),
            op("コメント追加", Row.PROGRESS, "POST", "/{id}/comments", null, true, c -> Map.of("body", "追加")),
            op("自分のコメントの編集", Row.PROGRESS, "PUT", "/{id}/comments/{comment}", null, true,
                    c -> Map.of("body", "編集")),
            op("他人のコメントの編集", Row.NOTE_EDIT_OTHERS, "PUT", "/{id}/comments/{comment}", null, true,
                    c -> Map.of("body", "編集")),
            op("自分のコメントの削除", Row.PROGRESS, "DELETE", "/{id}/comments/{comment}", null, true, c -> null),
            op("他人のコメントの削除", Row.NOTE_DELETE_OTHERS, "DELETE", "/{id}/comments/{comment}", null, true,
                    c -> null),
            op("共有メモ一覧", Row.VIEW, "GET", "/{id}/memos", null, false, c -> null),
            op("共有メモ追加", Row.PROGRESS, "POST", "/{id}/memos", null, true, c -> Map.of("memo", "追加")),
            op("自分の共有メモの編集", Row.PROGRESS, "PUT", "/{id}/memos/{memo}", null, true,
                    c -> Map.of("memo", "編集")),
            op("他人の共有メモの編集", Row.NOTE_EDIT_OTHERS, "PUT", "/{id}/memos/{memo}", null, true,
                    c -> Map.of("memo", "編集")),
            op("自分の共有メモの削除", Row.PROGRESS, "DELETE", "/{id}/memos/{memo}", null, true, c -> null),
            op("他人の共有メモの削除", Row.NOTE_DELETE_OTHERS, "DELETE", "/{id}/memos/{memo}", null, true, c -> null),
            op("個人メモの閲覧", Row.VIEW, "GET", "/{id}/my-memo", "/{id}/memo", false, c -> null),
            op("個人メモの保存", Row.VIEW, "PUT", "/{id}/my-memo", "/{id}/memo", true, c -> Map.of("memo", "更新")),
            op("個人メモの削除", Row.VIEW, "DELETE", "/{id}/my-memo", "/{id}/memo", true, c -> null));

    /** 部分更新は組織と個人の入口だけにある。 */
    private static final Operation PATCH_ORG = op("部分更新(PATCH)", Row.EDIT, "PATCH", "/{id}", "/{id}", true,
            c -> Map.of("dueDate", "2027-01-05"));

    private static Operation op(String name, Row row, String method, String scopePath, String personalPath,
                                boolean writes, Function<Case, Object> body) {
        return new Operation(name, row, method, scopePath, personalPath, writes, body);
    }

    // ───────────────────────── フィクスチャ ─────────────────────────

    private static final class Scope {
        private TodoScopeType type;
        private Long id;
        private String slug;
        private Long labelId;
        private Long projectId;
        private Long extraMember;
        private final Map<Actor, Long> users = new EnumMap<>(Actor.class);

        private String base() {
            return (type == TodoScopeType.TEAM ? "/api/v1/teams/" + slug : "/api/v1/organizations/" + id);
        }

        private String dashboard() {
            return "/api/v1/dashboard/" + (type == TodoScopeType.TEAM ? "team/" : "organization/") + slug;
        }
    }

    @Autowired
    private MockMvc mvc;
    @Autowired
    private ObjectMapper json;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @PersistenceContext
    private EntityManager em;

    private final Map<TodoScopeType, Scope> scopes = new EnumMap<>(TodoScopeType.class);
    private final Map<PersonalActor, Long> personalUsers = new EnumMap<>(PersonalActor.class);
    private final List<Long> allUsers = new ArrayList<>();
    /** 食い違いの記録（報告用。build/todo-access-matrix-mismatch.tsv へ書き出す）。 */
    private static final Set<String> MISMATCHES = new TreeSet<>();
    private static int requestCount;
    private String marker;

    @BeforeAll
    void createFixture() {
        marker = "MX" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        inTx(() -> {
            seedRoles();
            scopes.put(TodoScopeType.TEAM, createScope(TodoScopeType.TEAM));
            scopes.put(TodoScopeType.ORGANIZATION, createScope(TodoScopeType.ORGANIZATION));
            for (PersonalActor actor : PersonalActor.values()) {
                personalUsers.put(actor, newUser());
            }
            return null;
        });
    }

    private void seedRoles() {
        Map<String, Integer> roles = new LinkedHashMap<>();
        roles.put("ADMIN", 2);
        roles.put("DEPUTY_ADMIN", 3);
        roles.put("MEMBER", 4);
        roles.put("SUPPORTER", 5);
        roles.put("GUEST", 6);
        roles.forEach((name, priority) -> em.createNativeQuery(
                        "INSERT INTO roles (name, display_name, priority, is_system, created_at, updated_at) "
                                + "SELECT :n, :n, :p, 1, NOW(), NOW() FROM DUAL "
                                + "WHERE NOT EXISTS (SELECT 1 FROM roles WHERE name = :n)")
                .setParameter("n", name).setParameter("p", priority).executeUpdate());
    }

    private Scope createScope(TodoScopeType type) {
        Scope scope = new Scope();
        scope.type = type;
        boolean team = type == TodoScopeType.TEAM;
        scope.slug = marker.toLowerCase() + (team ? "-t" : "-o");
        scope.id = team
                ? TeamOrgFixtureHelper.insertTeam(em, "突き合わせ" + marker, scope.slug)
                : TeamOrgFixtureHelper.insertOrganization(em, "突き合わせ" + marker, scope.slug);
        // 公開側のチーム・組織でもサポーターに TODO を見せない（判断2）ことを確かめるため、公開にする。
        em.createNativeQuery("UPDATE " + (team ? "teams" : "organizations")
                        + " SET visibility = 'PUBLIC', supporter_enabled = 1 WHERE id = :id")
                .setParameter("id", scope.id).executeUpdate();
        ScopeType membershipScope = team ? ScopeType.TEAM : ScopeType.ORGANIZATION;
        for (Actor actor : Actor.values()) {
            Long userId = newUser();
            scope.users.put(actor, userId);
            switch (actor) {
                case ADMIN, DEPUTY_ADMIN -> {
                    MembershipTestHelper.insertMembership(em, userId, membershipScope, scope.id, RoleKind.MEMBER);
                    insertRole(scope, userId, actor.name());
                }
                case SUPPORTER, SUPPORTER_ASSIGNEE ->
                        MembershipTestHelper.insertMembership(em, userId, membershipScope, scope.id, RoleKind.SUPPORTER);
                case GUEST, GUEST_ASSIGNEE -> insertRole(scope, userId, "GUEST");
                case OUTSIDER -> { }
                default -> MembershipTestHelper.insertMembership(em, userId, membershipScope, scope.id, RoleKind.MEMBER);
            }
            if (actor == Actor.LEFT_ASSIGNEE || actor == Actor.LEFT_CREATOR) {
                em.createNativeQuery("UPDATE memberships SET left_at = NOW() WHERE user_id = :u")
                        .setParameter("u", userId).executeUpdate();
            }
        }
        scope.extraMember = newUser();
        MembershipTestHelper.insertMembership(em, scope.extraMember, membershipScope, scope.id, RoleKind.MEMBER);
        TodoStatusLabelEntity label = TodoStatusLabelEntity.builder()
                .scopeType(TodoStatusLabelScope.valueOf(type.name())).scopeId(scope.id)
                .name("進行中" + marker).bucket(TodoStatusBucket.IN_PROGRESS).color("#112233").sortOrder(1).build();
        em.persist(label);
        scope.labelId = label.getId();
        ProjectEntity project = ProjectEntity.builder().scopeType(type).scopeId(scope.id)
                .title("企画" + marker).createdBy(scope.users.get(Actor.ADMIN)).build();
        em.persist(project);
        scope.projectId = project.getId();
        return scope;
    }

    private void insertRole(Scope scope, Long userId, String role) {
        boolean team = scope.type == TodoScopeType.TEAM;
        MembershipTestHelper.insertUserRole(em, userId, role, team ? scope.id : null, team ? null : scope.id);
    }

    private long nextUserId;

    private Long newUser() {
        if (nextUserId == 0) {
            nextUserId = 8_700_000_000L + java.util.concurrent.ThreadLocalRandom.current().nextLong(9_000_000L) * 100;
        }
        Long id = nextUserId++;
        MembershipTestHelper.insertActiveUser(em, id);
        allUsers.add(id);
        return id;
    }

    @AfterEach
    void clearTodos() {
        SecurityContextHolder.clearContext();
        inTx(() -> {
            deleteTodos();
            return null;
        });
    }

    @AfterAll
    void deleteFixture() throws Exception {
        inTx(() -> {
            deleteTodos();
            for (Scope scope : scopes.values()) {
                boolean team = scope.type == TodoScopeType.TEAM;
                delete("projects", "id = :v", scope.projectId);
                delete("todo_status_labels", "id = :v", scope.labelId);
                delete("announcement_feeds", "scope_type = '" + scope.type + "' AND scope_id = :v", scope.id);
                delete("memberships", "scope_type = '" + scope.type + "' AND scope_id = :v", scope.id);
                delete("user_roles", (team ? "team_id" : "organization_id") + " = :v", scope.id);
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, scope.type.name(), scope.id);
                delete(team ? "teams" : "organizations", "id = :v", scope.id);
            }
            delete("notifications", "user_id IN (:v)", allUsers);
            delete("audit_logs", "user_id IN (:v)", allUsers);
            delete("users", "id IN (:v)", allUsers);
            return null;
        });
        Path report = Path.of("build", "todo-access-matrix-mismatch.tsv");
        Files.createDirectories(report.getParent());
        List<String> lines = new ArrayList<>();
        lines.add("# requests=" + requestCount + " mismatches=" + MISMATCHES.size());
        lines.addAll(MISMATCHES);
        Files.write(report, lines, StandardCharsets.UTF_8);
    }

    private void delete(String table, String where, Object value) {
        em.createNativeQuery("DELETE FROM " + table + " WHERE " + where).setParameter("v", value).executeUpdate();
    }

    @SuppressWarnings("unchecked")
    private void deleteTodos() {
        List<Object> scopeIds = new ArrayList<>(scopes.values().stream().map(s -> (Object) s.id).toList());
        scopeIds.addAll(allUsers);
        List<Number> ids = em.createNativeQuery("SELECT id FROM todos WHERE scope_id IN (:v)")
                .setParameter("v", scopeIds).getResultList();
        delete("action_memos", "user_id IN (:v)", allUsers);
        delete("quick_memos", "user_id IN (:v)", allUsers);
        delete("schedules", "title = :v", marker);
        if (ids.isEmpty()) {
            deleteReferenceProjects();
            return;
        }
        for (String table : List.of("todo_assignees", "todo_comments", "todo_shared_memo_entries",
                "todo_personal_memos", "todo_handoffs")) {
            delete(table, "todo_id IN (:v)", ids);
        }
        delete("todos", "id IN (:v)", ids);
        deleteReferenceProjects();
    }

    private void deleteReferenceProjects() {
        delete("project_milestones", "project_id IN (SELECT id FROM projects WHERE title = :v)", marker);
        delete("projects", "title = :v", marker);
    }

    private <T> T inTx(Supplier<T> work) {
        return new TransactionTemplate(transactionManager).execute(status -> work.get());
    }

    private TodoEntity persistTodo(TodoScopeType type, Long scopeId, Long createdBy, Long projectId,
                                   Collection<Long> assignees) {
        TodoEntity todo = TodoEntity.builder().scopeType(type).scopeId(scopeId).projectId(projectId)
                .title(marker).status(TodoStatus.OPEN).priority(TodoPriority.MEDIUM).sortOrder(0)
                .progressManual(true).progressRate(BigDecimal.TEN)
                .startDate(LocalDate.now()).dueDate(LocalDate.now()).createdBy(createdBy).build();
        em.persist(todo);
        for (Long userId : assignees) {
            em.persist(TodoAssigneeEntity.builder().todoId(todo.getId()).userId(userId).assignedBy(createdBy).build());
        }
        return todo;
    }

    private ScheduleEntity persistSchedule(TodoEntity todo, Long createdBy) {
        ScheduleEntity schedule = ScheduleEntity.builder()
                .teamId(todo.getScopeType() == TodoScopeType.TEAM ? todo.getScopeId() : null)
                .organizationId(todo.getScopeType() == TodoScopeType.ORGANIZATION ? todo.getScopeId() : null)
                .userId(todo.getScopeType() == TodoScopeType.PERSONAL ? todo.getScopeId() : null)
                .title(marker).startAt(LocalDateTime.now()).endAt(LocalDateTime.now().plusHours(1))
                .eventType(EventType.OTHER).visibility(ScheduleVisibility.MEMBERS_ONLY)
                .minViewRole(MinViewRole.MEMBER_PLUS).status(ScheduleStatus.SCHEDULED).createdBy(createdBy).build();
        em.persist(schedule);
        return schedule;
    }

    /** 1件の照合ごとに TODO を作り直し、操作に要る下準備をする。 */
    private Case prepare(Operation operation, Scope scope, TodoEntity todo, Long actorId, Long otherId) {
        Long noteAuthor = operation.name().startsWith("他人") ? otherId : actorId;
        TodoCommentEntity comment = TodoCommentEntity.builder().todoId(todo.getId()).userId(noteAuthor).body("元").build();
        TodoSharedMemoEntryEntity memo = TodoSharedMemoEntryEntity.builder()
                .todoId(todo.getId()).userId(noteAuthor).memo("元").build();
        em.persist(comment);
        em.persist(memo);
        em.persist(TodoPersonalMemoEntity.builder().todoId(todo.getId()).userId(actorId).memo("元").build());
        ScheduleEntity schedule = persistSchedule(todo, otherId);
        em.flush();
        if (operation.name().equals("スケジュール連携の解除")) {
            em.createNativeQuery("UPDATE todos SET linked_schedule_id = :s WHERE id = :t")
                    .setParameter("s", schedule.getId()).setParameter("t", todo.getId()).executeUpdate();
            em.createNativeQuery("UPDATE schedules SET linked_todo_id = :t WHERE id = :s")
                    .setParameter("s", schedule.getId()).setParameter("t", todo.getId()).executeUpdate();
        }
        if (operation.row() == Row.RESTORE) {
            em.createNativeQuery("UPDATE todos SET deleted_at = NOW() WHERE id = :t")
                    .setParameter("t", todo.getId()).executeUpdate();
        }
        return new Case(scope, todo.getId(), actorId, comment.getId(), memo.getId(), schedule.getId());
    }

    private Case prepareScopeCase(Operation operation, Scope scope, Actor actor) {
        return inTx(() -> {
            Long creator = scope.users.get(actor.isCreator() ? actor : Actor.CREATOR);
            List<Long> assignees = Stream.of(Actor.values())
                    .filter(a -> a.assignee && (a != Actor.CREATOR_ASSIGNEE || a == actor))
                    .map(scope.users::get).toList();
            TodoEntity todo = persistTodo(scope.type, scope.id, creator, scope.projectId, assignees);
            return prepare(operation, scope, todo, scope.users.get(actor), scope.extraMember);
        });
    }

    /** TODO とその付属物・スコープ内の件数を1つの文字列にする（変化の有無を見る）。 */
    /** 文字列として読む（CONCAT の結果はバイト列で返ることがあり、そのまま文字にすると毎回違う値になる）。 */
    private String snapshot(TodoScopeType type, Long scopeId, Long todoId) {
        StringBuilder out = new StringBuilder();
        out.append(jdbc.queryForObject("SELECT COUNT(*) FROM todos WHERE scope_type = ? AND scope_id = ?",
                Long.class, type.name(), scopeId));
        for (String sql : List.of(
                "SELECT CONCAT_WS('|', title, priority, status, progress_rate, progress_manual + 0, "
                        + "IFNULL(deleted_at,''), IFNULL(linked_schedule_id,''), due_date) FROM todos WHERE id = ?",
                "SELECT user_id FROM todo_assignees WHERE todo_id = ? ORDER BY user_id",
                "SELECT CONCAT(id, body) FROM todo_comments WHERE todo_id = ? ORDER BY id",
                "SELECT CONCAT(id, body, IFNULL(deleted_at,'')) FROM todo_shared_memo_entries "
                        + "WHERE todo_id = ? ORDER BY id",
                "SELECT CONCAT(user_id, body) FROM todo_personal_memos WHERE todo_id = ? ORDER BY id",
                "SELECT COUNT(*) FROM todo_handoffs WHERE todo_id = ?")) {
            out.append('\n').append(jdbc.query(sql, (rs, row) -> rs.getString(1), todoId));
        }
        return out.toString();
    }

    private MockHttpServletResponse call(Long userId, String method, String url, Object body) throws Exception {
        requestCount++;
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
        var builder = request(HttpMethod.valueOf(method), url);
        if (body != null) {
            builder.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        }
        MockHttpServletResponse response = mvc.perform(builder).andReturn().getResponse();
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        return response;
    }

    private String url(String path, Case target, String todosBase) {
        String full = path.startsWith("../")
                ? todosBase.substring(0, todosBase.lastIndexOf('/')) + path.substring(2) : todosBase + path;
        return full.replace("{id}", String.valueOf(target.todoId()))
                .replace("{comment}", String.valueOf(target.commentId()))
                .replace("{memo}", String.valueOf(target.memoId()))
                .replace("{project}", target.scope() == null ? "" : String.valueOf(target.scope().projectId))
                .replace("{actorAssignee}", target.scope() == null ? ""
                        : String.valueOf(target.scope().users.get(Actor.LEFT_ASSIGNEE)));
    }

    // ───────────────────────── 1. 操作 × 主体 × 入口 ─────────────────────────

    @TestFactory
    @DisplayName("チーム・組織の TODO: 全入口が設計の式と一致する")
    Stream<DynamicTest> scopedTodosFollowTheFormula() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Scope scope : scopes.values()) {
            List<Operation> operations = new ArrayList<>(OPERATIONS);
            operations.add(PATCH_ORG);
            for (Operation operation : operations) {
                boolean hasScopeEntry = operation.scopePath() != null
                        && (operation != PATCH_ORG || scope.type == TodoScopeType.ORGANIZATION);
                if (hasScopeEntry) {
                    tests.add(DynamicTest.dynamicTest(scope.type + "の入口: " + operation.name(),
                            () -> verifyScopedTodo(operation, scope, false)));
                }
                if (operation.personalPath() != null) {
                    tests.add(DynamicTest.dynamicTest("個人の入口（" + scope.type + " の TODO）: " + operation.name(),
                            () -> verifyScopedTodo(operation, scope, true)));
                }
            }
        }
        return tests.stream();
    }

    private void verifyScopedTodo(Operation operation, Scope scope, boolean personalEntry) throws Exception {
        List<String> problems = new ArrayList<>();
        for (Actor actor : Actor.values()) {
            Case target = prepareScopeCase(operation, scope, actor);
            String before = snapshot(scope.type, scope.id, target.todoId());
            String url = personalEntry ? url(operation.personalPath(), target, "/api/v1/todos")
                    : url(operation.scopePath(), target, scope.base() + "/todos");
            MockHttpServletResponse response = call(target.actorId(), operation.method(), url,
                    operation.body().apply(target));
            boolean changed = !before.equals(snapshot(scope.type, scope.id, target.todoId()));
            boolean allowed = personalEntry ? personalEntryAllowed(operation.row(), actor)
                    : actor.allowed(operation.row());
            boolean statusOk = personalEntry ? expectedStatusOfPersonalEntry(allowed, response.getStatus())
                    : expectedStatusOfScopeEntry(operation.row(), actor, response.getStatus());
            if (!statusOk || changed != (allowed && operation.writes())) {
                String expected = allowed ? "2xx" : personalEntry ? "404" : "403";
                problems.add(record(personalEntry ? "個人の入口" : scope.type + "の入口", scope.type.name(),
                        operation.name(), actor.name(), expected, response.getStatus(), changed));
            }
            clearTodos();
        }
        assertThat(problems).as(operation.name()).isEmpty();
    }

    private static String record(String entry, String scope, String operation, String actor, String expected,
                                 int actual, boolean changed) {
        String line = String.join("\t", entry, scope, operation, actor, "期待=" + expected, "実際=" + actual,
                changed ? "DB変化あり" : "DB変化なし");
        MISMATCHES.add(line);
        return line;
    }

    @TestFactory
    @DisplayName("個人の TODO: 持ち主（scope_id）だけが全操作をできる")
    Stream<DynamicTest> personalTodosBelongToTheOwner() {
        List<Operation> operations = new ArrayList<>(OPERATIONS);
        operations.add(PATCH_ORG);
        return operations.stream().filter(operation -> operation.personalPath() != null)
                .map(operation -> DynamicTest.dynamicTest("個人の入口（個人の TODO）: " + operation.name(), () -> {
                    List<String> problems = new ArrayList<>();
                    Long owner = personalUsers.get(PersonalActor.OWNER);
                    for (PersonalActor actor : PersonalActor.values()) {
                        Case target = inTx(() -> prepare(operation, null,
                                persistTodo(TodoScopeType.PERSONAL, owner,
                                        personalUsers.get(PersonalActor.NON_OWNER_CREATOR), null,
                                        List.of(owner, personalUsers.get(PersonalActor.NON_OWNER_ASSIGNEE))),
                                personalUsers.get(actor), owner));
                        String before = snapshot(TodoScopeType.PERSONAL, owner, target.todoId());
                        MockHttpServletResponse response = call(target.actorId(), operation.method(),
                                url(operation.personalPath(), target, "/api/v1/todos"), operation.body().apply(target));
                        boolean changed = !before.equals(snapshot(TodoScopeType.PERSONAL, owner, target.todoId()));
                        boolean allowed = actor == PersonalActor.OWNER;
                        if (!expectedStatusOfPersonalEntry(allowed, response.getStatus())
                                || changed != (allowed && operation.writes())) {
                            problems.add(record("個人の入口", "PERSONAL", operation.name(), actor.name(),
                                    allowed ? "2xx" : "404", response.getStatus(), changed));
                        }
                        clearTodos();
                    }
                    assertThat(problems).as(operation.name()).isEmpty();
                }));
    }

    @TestFactory
    @DisplayName("パスと違うスコープの TODO は、管理者にも 404（一括変更は対象から外れる）")
    Stream<DynamicTest> todosOfAnotherScopeAreHidden() {
        Scope team = scopes.get(TodoScopeType.TEAM);
        Scope org = scopes.get(TodoScopeType.ORGANIZATION);
        List<Operation> operations = new ArrayList<>(OPERATIONS);
        operations.add(PATCH_ORG);
        return operations.stream()
                .filter(operation -> operation.scopePath() != null && operation.scopePath().contains("{id}"))
                .map(operation -> DynamicTest.dynamicTest("組織の入口にチームの TODO: " + operation.name(), () -> {
                    Long admin = org.users.get(Actor.ADMIN);
                    Case target = inTx(() -> prepare(operation, org, persistTodo(TodoScopeType.TEAM, team.id, admin,
                            null, List.of(admin, team.users.get(Actor.LEFT_ASSIGNEE))), admin, team.extraMember));
                    String before = snapshot(TodoScopeType.TEAM, team.id, target.todoId());
                    int status = call(admin, operation.method(),
                            url(operation.scopePath(), target, org.base() + "/todos"),
                            operation.body().apply(target)).getStatus();
                    boolean changed = !before.equals(snapshot(TodoScopeType.TEAM, team.id, target.todoId()));
                    if (status != 404 || changed) {
                        record("ORGANIZATIONの入口", "TEAM", operation.name(), "別スコープの管理者", "404", status, changed);
                    }
                    assertThat(status).isEqualTo(404);
                    assertThat(changed).isFalse();
                }));
    }

    // ───────────────────────── 2. 担当者に指定できる人 ─────────────────────────

    /** 担当者に指定できるのは、所属者（サポーター・ゲストを除く）だけ。3つの経路で同じ照合になる。 */
    @TestFactory
    @DisplayName("担当者に指定できるのは所属者だけ（作成・追加・引き継ぎ）")
    Stream<DynamicTest> assigneeCandidatesAreMembersOnly() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Scope scope : scopes.values()) {
            for (String path : List.of("作成", "担当者の追加", "引き継ぎ")) {
                tests.add(DynamicTest.dynamicTest(scope.type + ": " + path, () -> {
                    List<String> problems = new ArrayList<>();
                    for (Actor candidate : Actor.values()) {
                        Long candidateId = scope.users.get(candidate);
                        Long admin = scope.users.get(Actor.ADMIN);
                        Long todoId = inTx(() -> persistTodo(scope.type, scope.id, admin, null, List.of()).getId());
                        String base = scope.base() + "/todos";
                        String before = snapshot(scope.type, scope.id, todoId);
                        MockHttpServletResponse response = switch (path) {
                            case "作成" -> call(admin, "POST", base, Map.of("title", marker, "priority", "MEDIUM",
                                    "assigneeIds", List.of(admin, candidateId)));
                            case "担当者の追加" -> call(admin, "POST", base + "/" + todoId + "/assignees",
                                    Map.of("userId", candidateId));
                            default -> call(admin, "POST", base + "/" + todoId + "/handoff",
                                    Map.of("toUserIds", List.of(candidateId), "statusLabelId", scope.labelId));
                        };
                        boolean changed = !before.equals(snapshot(scope.type, scope.id, todoId));
                        boolean ok = candidate.belongs ? response.getStatus() == 201 : response.getStatus() == 400;
                        // 作成で管理者自身を2回渡した場合（candidate=ADMIN）は重複の扱いを見ない
                        if (path.equals("作成") && candidate == Actor.ADMIN) {
                            ok = true;
                            changed = true;
                        }
                        if (!ok || changed != candidate.belongs) {
                            problems.add(record("担当者の指定", scope.type.name(), path, "指定先=" + candidate,
                                    candidate.belongs ? "201" : "400", response.getStatus(), changed));
                        }
                        clearTodos();
                    }
                    assertThat(problems).isEmpty();
                }));
            }
        }
        return tests.stream();
    }

    @Test
    @DisplayName("個人の TODO に他人を担当者として入れる作成要求は拒む（本人だけなら作れる）")
    void personalTodoRejectsOtherAssignees() throws Exception {
        Long owner = personalUsers.get(PersonalActor.OWNER);
        MockHttpServletResponse self = call(owner, "POST", "/api/v1/todos",
                Map.of("title", marker, "priority", "MEDIUM", "assigneeIds", List.of(owner)));
        assertThat(self.getStatus()).isEqualTo(201);
        MockHttpServletResponse others = call(owner, "POST", "/api/v1/todos", Map.of("title", marker,
                "priority", "MEDIUM", "assigneeIds", List.of(personalUsers.get(PersonalActor.OUTSIDER))));
        if (others.getStatus() != 400) {
            record("担当者の指定", "PERSONAL", "作成", "指定先=他人", "400", others.getStatus(), true);
        }
        assertThat(others.getStatus()).isEqualTo(400);
        assertThat(countTodos(TodoScopeType.PERSONAL, owner)).isEqualTo(1);
    }

    // ───────────────────────── 3. 一覧・件数の見え方 ─────────────────────────

    /** 自分の担当を横断で出す入口。担当のままでも、所属が無ければ出さない（判断2・3）。 */
    private enum CrossList {
        MY_TODOS("/api/v1/todos/my"),
        MY_CALENDAR("/api/v1/todos/my/calendar" + "?from={from}&to={to}"),
        INBOX("/api/v1/inbox?sourceType=TODO_DUE&size=50"),
        INBOX_SUMMARY("/api/v1/inbox/summary"),
        DASHBOARD("/api/v1/dashboard"),
        DASHBOARD_TODOS("/api/v1/dashboard/todos");

        private final String url;

        CrossList(String url) {
            this.url = url.replace("{from}", LocalDate.now().minusDays(7).toString())
                    .replace("{to}", LocalDate.now().plusDays(7).toString());
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(CrossList.class)
    @DisplayName("横断の一覧・件数は、いま所属していて見られる TODO だけを出す")
    void crossListsShowOnlyAccessibleTodos(CrossList list) throws Exception {
        List<String> problems = new ArrayList<>();
        for (Scope scope : scopes.values()) {
            for (Actor actor : Actor.values()) {
                Long userId = scope.users.get(actor);
                String withoutTodo = body(call(userId, "GET", list.url, null));
                inTx(() -> persistTodo(scope.type, scope.id, scope.users.get(Actor.CREATOR), null, List.of(userId)));
                String withTodo = body(call(userId, "GET", list.url, null));
                boolean visible = list == CrossList.INBOX_SUMMARY || list == CrossList.DASHBOARD_TODOS
                        ? !withoutTodo.equals(withTodo) : withTodo.contains(marker);
                if (visible != actor.belongs) {
                    problems.add(record("横断の一覧", scope.type.name(), list.name(), actor + "（担当者）",
                            actor.belongs ? "見える" : "見えない", 200, false));
                }
                clearTodos();
            }
        }
        assertThat(problems).isEmpty();
    }

    /** 時刻だけが変わる項目を除いた本文。 */
    private String body(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        return response.getContentAsString().replaceAll("\"(generatedAt|fetchedAt|serverTime|asOf)\":\"[^\"]*\"", "");
    }

    @Test
    @DisplayName("脱退すると担当の TODO が消え、担当の行は残り、再加入すると戻る")
    void rejoiningRestoresAssignedTodos() throws Exception {
        for (Scope scope : scopes.values()) {
            Long userId = scope.users.get(Actor.ASSIGNEE);
            Long todoId = inTx(() -> persistTodo(scope.type, scope.id, scope.users.get(Actor.CREATOR), null,
                    List.of(userId)).getId());
            try {
                inTx(() -> em.createNativeQuery("UPDATE memberships SET left_at = NOW() WHERE user_id = :u")
                        .setParameter("u", userId).executeUpdate());
                assertThat(body(call(userId, "GET", CrossList.MY_TODOS.url, null))).doesNotContain(marker);
                assertThat(call(userId, "GET", "/api/v1/todos/" + todoId, null).getStatus()).isEqualTo(404);
                assertThat(snapshot(scope.type, scope.id, todoId)).contains(userId.toString());
            } finally {
                inTx(() -> em.createNativeQuery("UPDATE memberships SET left_at = NULL WHERE user_id = :u")
                        .setParameter("u", userId).executeUpdate());
            }
            assertThat(body(call(userId, "GET", CrossList.MY_TODOS.url, null))).contains(marker);
            assertThat(call(userId, "GET", "/api/v1/todos/" + todoId, null).getStatus()).isEqualTo(200);
            clearTodos();
        }
    }

    @Test
    @DisplayName("チーム・組織のダッシュボードは、所属者以外に TODO の題名も件数も出さない")
    void scopeDashboardsHideTodosFromNonMembers() throws Exception {
        List<String> problems = new ArrayList<>();
        for (Scope scope : scopes.values()) {
            // 設定で TODO のウィジェットをサポーターへ開けていても、表が優先する（判断2）
            String widget = scope.type == TodoScopeType.TEAM ? "TEAM_TODO" : "ORG_TODO";
            for (Actor actor : Actor.values()) {
                Long userId = scope.users.get(actor);
                MockHttpServletResponse without = call(userId, "GET", scope.dashboard(), null);
                inTx(() -> persistTodo(scope.type, scope.id, scope.users.get(Actor.CREATOR), null, List.of(userId)));
                MockHttpServletResponse with = call(userId, "GET", scope.dashboard(), null);
                if (with.getStatus() == 200) {
                    JsonNode before = json.readTree(without.getContentAsString());
                    JsonNode after = json.readTree(with.getContentAsString());
                    boolean visible = !before.equals(after);
                    if (visible && !actor.belongs) {
                        problems.add(record("ダッシュボード", scope.type.name(), widget, actor.name(), "見えない", 200, false));
                    }
                    if (actor.belongs) {
                        assertThat(visible).as("%s の %s には出る", scope.type, actor).isTrue();
                    }
                } else {
                    assertThat(actor.belongs).as("%s %s status=%s", scope.type, actor, with.getStatus()).isFalse();
                }
                clearTodos();
            }
        }
        assertThat(problems).isEmpty();
    }

    // ───────────────────────── 4. TODO に触れる他機能 ─────────────────────────

    @TestFactory
    @DisplayName("行動メモ: チームの TODO の紐付け・完了・進捗は、表で○の人だけ（だめなら 404）")
    Stream<DynamicTest> actionMemoFollowsTheFormula() {
        Scope scope = scopes.get(TodoScopeType.TEAM);
        Map<String, Map<String, Object>> requests = new LinkedHashMap<>();
        requests.put("紐付け", Map.of());
        requests.put("完了", Map.of("completes_todo", true));
        requests.put("進捗", Map.of("progress_rate", 55));
        List<DynamicTest> tests = new ArrayList<>();
        requests.forEach((name, extra) -> {
            Row row = extra.isEmpty() ? Row.VIEW : Row.PROGRESS;
            for (String mode : List.of("新規メモ", "既存メモの更新", "以前に紐付けたメモの更新")) {
                if (extra.isEmpty() && mode.startsWith("以前")) {
                    continue;
                }
                tests.add(DynamicTest.dynamicTest(mode + "で" + name, () -> {
                    List<String> problems = new ArrayList<>();
                    for (Actor actor : Actor.values()) {
                        Long userId = scope.users.get(actor);
                        Long todoId = inTx(() -> persistTodo(scope.type, scope.id,
                                scope.users.get(actor.isCreator() ? actor : Actor.CREATOR), null,
                                actor.assignee ? List.of(userId) : List.of()).getId());
                        String before = snapshot(scope.type, scope.id, todoId);
                        Map<String, Object> body = new HashMap<>(extra);
                        MockHttpServletResponse response;
                        if (mode.equals("新規メモ")) {
                            body.put("content", marker);
                            body.put("related_todo_id", todoId);
                            response = call(userId, "POST", "/api/v1/action-memos", body);
                        } else {
                            Long memoId = insertMemo(userId, mode.startsWith("以前") ? todoId : null, null, false);
                            if (!mode.startsWith("以前")) {
                                body.put("related_todo_id", todoId);
                            }
                            response = call(userId, "PATCH", "/api/v1/action-memos/" + memoId, body);
                        }
                        boolean changed = !before.equals(snapshot(scope.type, scope.id, todoId));
                        boolean allowed = actor.allowed(row);
                        if (!expectedStatusOfPersonalEntry(allowed, response.getStatus())
                                || changed != (allowed && !extra.isEmpty())) {
                            problems.add(record("行動メモ", scope.type.name(), mode + "で" + name, actor.name(),
                                    allowed ? "2xx" : "404", response.getStatus(), changed));
                        }
                        clearTodos();
                    }
                    assertThat(problems).isEmpty();
                }));
            }
        });
        return tests.stream();
    }

    private Long insertMemo(Long userId, Long relatedTodoId, Long postedTeamId, boolean completesTodo) {
        return inTx(() -> {
            var memo = com.mannschaft.app.actionmemo.entity.ActionMemoEntity.builder()
                    .userId(userId).memoDate(LocalDate.now()).content(marker)
                    .category(com.mannschaft.app.actionmemo.enums.ActionMemoCategory.WORK)
                    .relatedTodoId(relatedTodoId).postedTeamId(postedTeamId).completesTodo(completesTodo).build();
            em.persist(memo);
            return memo.getId();
        });
    }

    @Test
    @DisplayName("行動メモの差し戻しは、投稿先チームの TODO だけを戻せる")
    void revertTouchesOnlyTodosOfThePostedTeam() throws Exception {
        Scope team = scopes.get(TodoScopeType.TEAM);
        Scope org = scopes.get(TodoScopeType.ORGANIZATION);
        Long admin = team.users.get(Actor.ADMIN);
        Long author = team.users.get(Actor.MEMBER);
        Long own = completedTodo(TodoScopeType.TEAM, team.id, author);
        assertThat(call(admin, "DELETE", "/api/v1/action-memos/" + insertMemo(author, own, team.id, true)
                + "/complete-todo", null).getStatus()).isEqualTo(204);
        assertThat(statusOf(own)).isEqualTo("OPEN");
        for (Long foreign : List.of(completedTodo(TodoScopeType.ORGANIZATION, org.id, author),
                completedTodo(TodoScopeType.PERSONAL, author, author))) {
            int status = call(admin, "DELETE", "/api/v1/action-memos/" + insertMemo(author, foreign, team.id, true)
                    + "/complete-todo", null).getStatus();
            if (status != 404 || !"COMPLETED".equals(statusOf(foreign))) {
                record("行動メモ", "投稿先チーム以外", "差し戻し", "ADMIN", "404", status, true);
            }
            assertThat(statusOf(foreign)).as("投稿先チームの TODO ではない").isEqualTo("COMPLETED");
            assertThat(status).isEqualTo(404);
        }
    }

    private Long completedTodo(TodoScopeType type, Long scopeId, Long creator) {
        return inTx(() -> {
            TodoEntity todo = persistTodo(type, scopeId, creator, null, List.of(creator));
            em.flush();
            em.createNativeQuery("UPDATE todos SET status = 'COMPLETED' WHERE id = :t")
                    .setParameter("t", todo.getId()).executeUpdate();
            return todo.getId();
        });
    }

    private String statusOf(Long todoId) {
        return inTx(() -> (String) em.createNativeQuery("SELECT CAST(status AS CHAR) FROM todos WHERE id = :t")
                .setParameter("t", todoId).getSingleResult());
    }

    private long countTodos(TodoScopeType type, Long scopeId) {
        return inTx(() -> ((Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM todos WHERE scope_type = :t AND scope_id = :s")
                .setParameter("t", type.name()).setParameter("s", scopeId).getSingleResult()).longValue());
    }

    @TestFactory
    @DisplayName("告知ウィザードからの TODO 作成は、作成を許された人だけ（だめなら 403）")
    Stream<DynamicTest> broadcastCreatesTodosOnlyForMembers() {
        return scopes.values().stream().map(scope -> DynamicTest.dynamicTest(scope.type.name(), () -> {
            List<String> problems = new ArrayList<>();
            for (Actor actor : Actor.values()) {
                MockHttpServletResponse response = call(scope.users.get(actor), "POST", scope.type == TodoScopeType.TEAM
                                ? "/api/v1/teams/" + scope.id + "/broadcast"
                                : "/api/v1/organizations/" + scope.id + "/broadcast",
                        Map.of("channel", "TODO", "targetRole", "MEMBERS_AND_ABOVE", "priority", "NORMAL",
                                "content", Map.of("title", marker)));
                boolean allowed = actor.allowed(Row.CREATE);
                boolean created = countTodos(scope.type, scope.id) > 0;
                if (!expectedStatusOfScopeEntry(Row.CREATE, actor, response.getStatus()) || created != allowed) {
                    problems.add(record("告知ウィザード", scope.type.name(), "作成", actor.name(),
                            allowed ? "2xx" : "403", response.getStatus(), created));
                }
                clearTodos();
            }
            assertThat(problems).isEmpty();
        }));
    }

    // ───────────────────────── 5. 親・プロジェクト・マイルストーンの照合 ─────────────────────────

    /** 書く側・書かれる側になる場所。personal の base はチーム・組織を含まない。 */
    private record Place(String name, TodoScopeType type, Long scopeId, Long actorId, String base) {
    }

    /** 場所ごとに用意する一式。target は書き換える TODO、他は参照先（すべて同じプロジェクトの中）。 */
    private record References(Long targetId, Long parentId, Long projectId, Long milestoneId, Long scheduleId,
                              Long quickMemoId) {
    }

    private enum ReferenceKind {
        PARENT, PROJECT, MILESTONE;

        private Long of(References references) {
            return switch (this) {
                case PARENT -> references.parentId();
                case PROJECT -> references.projectId();
                case MILESTONE -> references.milestoneId();
            };
        }
    }

    /** 参照を書く入口1つ。body は（書く側の一式・指定する ID）から作る。 */
    private record ReferenceWrite(String name, ReferenceKind kind, String method, Function<References, String> path,
                                  java.util.function.BiFunction<References, Long, Object> body) {
    }

    private static final long MISSING_ID = 9_100_000_000_000L;

    private static final List<ReferenceWrite> TODO_REFERENCE_WRITES = List.of(
            new ReferenceWrite("作成の親", ReferenceKind.PARENT, "POST", own -> "",
                    (own, id) -> Map.of("title", "新規", "projectId", own.projectId(), "parentId", id)),
            new ReferenceWrite("作成のプロジェクト", ReferenceKind.PROJECT, "POST", own -> "",
                    (own, id) -> Map.of("title", "新規", "projectId", id)),
            new ReferenceWrite("作成のマイルストーン", ReferenceKind.MILESTONE, "POST", own -> "",
                    (own, id) -> Map.of("title", "新規", "projectId", own.projectId(), "milestoneId", id)),
            new ReferenceWrite("更新のプロジェクト", ReferenceKind.PROJECT, "PUT", own -> "/" + own.targetId(),
                    (own, id) -> Map.of("title", "更新", "projectId", id)),
            new ReferenceWrite("更新のマイルストーン", ReferenceKind.MILESTONE, "PUT", own -> "/" + own.targetId(),
                    (own, id) -> Map.of("title", "更新", "projectId", own.projectId(), "milestoneId", id)),
            new ReferenceWrite("スケジュール連携の親", ReferenceKind.PARENT, "POST",
                    own -> "/" + own.targetId() + "/link-schedule",
                    (own, id) -> Map.of("scheduleId", own.scheduleId(), "parentId", id)));

    private static final ReferenceWrite QUICK_MEMO_PROJECT = new ReferenceWrite("クイックメモの昇格のプロジェクト",
            ReferenceKind.PROJECT, "POST", own -> "/api/v1/quick-memos/" + own.quickMemoId() + "/convert-to-todo",
            (own, id) -> Map.of("projectId", id));

    private References createReferences(Place place) {
        return inTx(() -> {
            ProjectEntity project = ProjectEntity.builder().scopeType(place.type()).scopeId(place.scopeId())
                    .title(marker).createdBy(place.actorId()).build();
            em.persist(project);
            ProjectMilestoneEntity milestone = ProjectMilestoneEntity.builder().projectId(project.getId())
                    .title(marker).sortOrder((short) 0).isCompleted(false).build();
            em.persist(milestone);
            TodoEntity target = persistTodo(place.type(), place.scopeId(), place.actorId(), project.getId(),
                    List.of(place.actorId()));
            TodoEntity parent = persistTodo(place.type(), place.scopeId(), place.actorId(), project.getId(),
                    List.of(place.actorId()));
            QuickMemoEntity memo = QuickMemoEntity.builder().userId(place.actorId()).title(marker).build();
            em.persist(memo);
            ScheduleEntity schedule = persistSchedule(target, place.actorId());
            em.flush();
            return new References(target.getId(), parent.getId(), project.getId(), milestone.getId(),
                    schedule.getId(), memo.getId());
        });
    }

    private MockHttpServletResponse write(ReferenceWrite write, Place place, References own, Long id) throws Exception {
        String path = write.path().apply(own);
        return call(place.actorId(), write.method(), path.startsWith("/api/") ? path : place.base() + path,
                write.body().apply(own, id));
    }

    /** 指定した参照先を指している、指定した場所の TODO の件数。 */
    private long countReferring(Place place, References references) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM todos WHERE scope_type = ? AND scope_id = ? "
                        + "AND (parent_id = ? OR project_id = ? OR milestone_id = ?)", Long.class, place.type().name(),
                place.scopeId(), references.parentId(), references.projectId(), references.milestoneId());
    }

    private String errorCode(MockHttpServletResponse response) throws Exception {
        return json.readTree(response.getContentAsString()).path("error").path("code").asText();
    }

    @TestFactory
    @DisplayName("別スコープの親・プロジェクト・マイルストーンは、不存在の ID と同じ 404 で断り、書かない")
    Stream<DynamicTest> foreignReferencesAreIndistinguishableFromMissing() {
        Scope team = scopes.get(TodoScopeType.TEAM);
        Scope org = scopes.get(TodoScopeType.ORGANIZATION);
        Long teamAdmin = team.users.get(Actor.ADMIN);
        Long orgAdmin = org.users.get(Actor.ADMIN);
        Long stranger = personalUsers.get(PersonalActor.OWNER);
        // 個人の持ち主はチームの管理者でもある（自分が扱えるチームのものでも、個人の TODO には付けられない）
        List<Place> places = List.of(
                new Place("チーム", team.type, team.id, teamAdmin, team.base() + "/todos"),
                new Place("組織", org.type, org.id, orgAdmin, org.base() + "/todos"),
                new Place("個人", TodoScopeType.PERSONAL, teamAdmin, teamAdmin, "/api/v1/todos"));
        Place others = new Place("他人の個人", TodoScopeType.PERSONAL, stranger, stranger, "/api/v1/todos");
        return places.stream().flatMap(place -> Stream.concat(TODO_REFERENCE_WRITES.stream(),
                        place.type() == TodoScopeType.PERSONAL ? Stream.of(QUICK_MEMO_PROJECT) : Stream.empty())
                .flatMap(write -> Stream.concat(places.stream(), Stream.of(others)).filter(p -> !p.equals(place))
                        .map(foreignPlace -> DynamicTest.dynamicTest(
                                place.name() + " ← " + foreignPlace.name() + ": " + write.name(),
                                () -> verifyForeignReference(write, place, foreignPlace)))));
    }

    private void verifyForeignReference(ReferenceWrite write, Place place, Place foreignPlace) throws Exception {
        try {
            References own = createReferences(place);
            References foreign = createReferences(foreignPlace);
            MockHttpServletResponse missing = write(write, place, own, MISSING_ID);
            MockHttpServletResponse other = write(write, place, own, write.kind().of(foreign));
            assertThat(List.of(other.getStatus(), errorCode(other))).as("別スコープの ID への応答（不存在と同じであること）")
                    .isEqualTo(List.of(missing.getStatus(), errorCode(missing)));
            assertThat(other.getStatus()).isEqualTo(404);
            assertThat(countReferring(place, foreign)).as("別スコープのものを指す TODO").isZero();
            assertThat(write(write, place, own, write.kind().of(own)).getStatus()).as("自分の所の ID").matches(
                    TodoAccessPolicyMatrixIT::is2xx);
        } finally {
            clearTodos();
        }
    }

    @Test
    @DisplayName("スケジュール連携で親を付けると、階層が作成時と同じになり、子の階層も揃う")
    void linkingScheduleUnderParentKeepsDepth() throws Exception {
        Scope team = scopes.get(TodoScopeType.TEAM);
        Long admin = team.users.get(Actor.ADMIN);
        Place place = new Place("チーム", team.type, team.id, admin, team.base() + "/todos");
        References own = createReferences(place);
        MockHttpServletResponse created = call(admin, "POST", place.base(),
                Map.of("title", "子", "projectId", own.projectId(), "parentId", own.targetId()));
        long childId = json.readTree(created.getContentAsString()).path("data").path("id").asLong();

        MockHttpServletResponse linked = call(admin, "POST", place.base() + "/" + own.targetId() + "/link-schedule",
                Map.of("scheduleId", own.scheduleId(), "parentId", own.parentId()));

        assertThat(linked.getStatus()).isEqualTo(200);
        assertThat(jdbc.queryForList("SELECT CONCAT(parent_id, ':', depth) FROM todos WHERE id IN (?, ?) ORDER BY id",
                String.class, own.targetId(), childId)).containsExactly(own.parentId() + ":1", own.targetId() + ":2");
    }

    @TestFactory
    @DisplayName("削除済みプロジェクトの TODO も、紐付けを変えなければ内容を直せる。別スコープへの付け替えは断る")
    Stream<DynamicTest> todoOfDeletedProjectIsStillEditable() {
        Scope team = scopes.get(TodoScopeType.TEAM);
        Scope org = scopes.get(TodoScopeType.ORGANIZATION);
        Long teamAdmin = team.users.get(Actor.ADMIN);
        Place teamPlace = new Place("チーム", team.type, team.id, teamAdmin, team.base() + "/todos");
        Place orgPlace = new Place("組織", org.type, org.id, org.users.get(Actor.ADMIN), org.base() + "/todos");
        Place personal = new Place("個人", TodoScopeType.PERSONAL, teamAdmin, teamAdmin, "/api/v1/todos");
        return Stream.of(teamPlace, orgPlace, personal).map(place -> DynamicTest.dynamicTest(place.name(),
                () -> verifyEditableInDeletedProject(place, place == orgPlace ? teamPlace : orgPlace)));
    }

    private void verifyEditableInDeletedProject(Place place, Place foreignPlace) throws Exception {
        try {
            References own = createReferences(place);
            References foreign = createReferences(foreignPlace);
            jdbc.update("UPDATE todos SET milestone_id = ? WHERE id = ?", own.milestoneId(), own.targetId());
            jdbc.update("UPDATE projects SET deleted_at = NOW() WHERE id = ?", own.projectId());
            String url = place.base() + "/" + own.targetId();
            String expected = own.projectId() + ":" + own.milestoneId() + ":";

            MockHttpServletResponse edited = call(place.actorId(), "PUT", url, Map.of("title", "直した題名",
                    "projectId", own.projectId(), "milestoneId", own.milestoneId()));
            assertThat(edited.getStatus()).as("題名だけの変更").isEqualTo(200);
            assertThat(titleAndReferences(own.targetId())).isEqualTo(expected + "直した題名");

            MockHttpServletResponse moved = call(place.actorId(), "PUT", url,
                    Map.of("title", "付け替え", "projectId", foreign.projectId()));
            assertThat(List.of(moved.getStatus(), errorCode(moved))).as("別スコープへの付け替え")
                    .isEqualTo(List.of(404, "TODO_001"));
            assertThat(titleAndReferences(own.targetId())).isEqualTo(expected + "直した題名");
        } finally {
            clearTodos();
        }
    }

    private String titleAndReferences(Long todoId) {
        return jdbc.queryForObject("SELECT CONCAT(project_id, ':', milestone_id, ':', title) FROM todos WHERE id = ?",
                String.class, todoId);
    }
}
