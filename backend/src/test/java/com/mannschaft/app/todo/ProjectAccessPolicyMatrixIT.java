package com.mannschaft.app.todo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.todo.entity.ProjectEntity;
import com.mannschaft.app.todo.entity.ProjectMilestoneEntity;
import com.mannschaft.app.todo.entity.TodoAssigneeEntity;
import com.mannschaft.app.todo.entity.TodoEntity;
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
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * CMP-261230-1946: プロジェクトとマイルストーンに届く全入口の突き合わせ試験。
 *
 * <p>全操作を、全立場・公開範囲・チーム／組織／個人の入口から実 DB で叩き、
 * {@code docs/security/project_access_policy_design.md} §2 の表と、応答・エラーコード・DB の変化を比べる。
 * 期待値は {@link #ALLOWED}（表）と {@link #expect}（断り方）だけに持つ。<b>製品コードの判定
 * （ProjectAccessPolicy）を呼んで期待値を作ってはならない</b>（同じ間違いを両方がしたときに見逃すため）。</p>
 *
 * <p>入口を足したら、登録漏れの検査（{@code common.architecture.TodoEntryPointAuthorizationGuardTest}）が
 * 操作の名前の登録を求める。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("プロジェクトの可否の突き合わせ（全入口 × 主体 × 公開範囲 × スコープ）")
class ProjectAccessPolicyMatrixIT extends AbstractMySqlIntegrationTest {

    // ───────────────────────── 期待値（設計 §2 の表。ここだけが正本）─────────────────────────

    /** 表の列。{@code SUPPORTER} の○は「公開」のプロジェクトだけに効く。 */
    private enum Column { ADMIN, DEPUTY_ADMIN, MEMBER, SUPPORTER }

    /** 表の行。TODO_LIST は「プロジェクトを見る」と「TODO を見る」の両方が要る操作。 */
    private enum Row {
        VIEW, CREATE, EDIT, MILESTONE_EDIT, MILESTONE_COMPLETE, GATE_SETTING, FORCE_UNLOCK, TODO_LIST
    }

    private static final Set<Column> MANAGERS = EnumSet.of(Column.ADMIN, Column.DEPUTY_ADMIN);

    private static final Map<Row, Set<Column>> ALLOWED = new EnumMap<>(Map.of(
            Row.VIEW, EnumSet.allOf(Column.class),
            Row.CREATE, MANAGERS,
            Row.EDIT, MANAGERS,
            Row.MILESTONE_EDIT, MANAGERS,
            Row.MILESTONE_COMPLETE, MANAGERS,
            Row.GATE_SETTING, MANAGERS,
            Row.FORCE_UNLOCK, EnumSet.of(Column.ADMIN),
            Row.TODO_LIST, EnumSet.of(Column.ADMIN, Column.DEPUTY_ADMIN, Column.MEMBER)));

    /** 主体。列が null の人は、いま所属していないか中身を見られない（部外者と同じ）。 */
    private enum Actor {
        ADMIN(Column.ADMIN),
        /** 在籍の種別がサポーターの管理者。正式メンバー以上として扱う。 */
        ADMIN_ENROLLED_AS_SUPPORTER(Column.ADMIN),
        DEPUTY_ADMIN(Column.DEPUTY_ADMIN),
        MEMBER(Column.MEMBER),
        CREATOR(Column.MEMBER),
        SUPPORTER(Column.SUPPORTER),
        /** サポーターとして入っている SYSTEM_ADMIN。閲覧でも免除しない。 */
        SYSTEM_ADMIN_SUPPORTER(Column.SUPPORTER),
        GUEST(null),
        LEFT_CREATOR(null),
        /** 在籍を失い、管理者のロールだけが残った人。 */
        ROLE_ONLY_ADMIN(null),
        OUTSIDER(null),
        SYSTEM_ADMIN(null);

        private final Column column;

        Actor(Column column) {
            this.column = column;
        }

        private boolean isCreator() {
            return this == CREATOR || this == LEFT_CREATOR;
        }
    }

    /** 試す所。非公開チームのサポーターは中身を見られないので、部外者と同じになる。 */
    private enum Place {
        PUBLIC_TEAM(TodoScopeType.TEAM), PRIVATE_TEAM(TodoScopeType.TEAM), ORGANIZATION(TodoScopeType.ORGANIZATION);

        private final TodoScopeType type;

        Place(TodoScopeType type) {
            this.type = type;
        }
    }

    private enum PersonalActor { OWNER, CREATOR_NOT_OWNER, OUTSIDER, SYSTEM_ADMIN }

    private static Column columnOf(Place place, Actor actor) {
        return place == Place.PRIVATE_TEAM && actor.column == Column.SUPPORTER ? null : actor.column;
    }

    /** その人にそのプロジェクトが見えるか（一覧・集約の期待値）。 */
    private static boolean visible(Place place, Actor actor, ProjectVisibility visibility) {
        Column column = columnOf(place, actor);
        return column != null && (column != Column.SUPPORTER || visibility == ProjectVisibility.PUBLIC);
    }

    private record Expected(int status, String code) {
        private static final Expected OK = new Expected(200, null);
        private static final Expected FORBIDDEN = new Expected(403, "COMMON_002");
        private static final Expected PROJECT_NOT_FOUND = new Expected(404, "TODO_001");
        private static final Expected MILESTONE_NOT_FOUND = new Expected(404, "TODO_007");

        private boolean allowed() {
            return status == 200;
        }
    }

    /** 断り方: 所属していない→403、見られない→404、見られるが権限不足→403。 */
    private static Expected expect(Row row, Place place, Actor actor, ProjectVisibility visibility) {
        Column column = columnOf(place, actor);
        if (column == null) {
            return Expected.FORBIDDEN;
        }
        if (row != Row.CREATE && !visible(place, actor, visibility)) {
            return Expected.PROJECT_NOT_FOUND;
        }
        return ALLOWED.get(row).contains(column) ? Expected.OK : Expected.FORBIDDEN;
    }

    // ───────────────────────── 入口の一覧 ─────────────────────────

    private record Target(Long projectId, Long firstId, Long secondId, List<Long> todoIds) {
    }

    /**
     * 入口1つ。{@code path} は {@code /projects} より後ろ。{@code gate} の入口は組織に無い。
     *
     * @param writes 成功したら DB が変わるか
     */
    private record Operation(String name, Row row, String method, String path, boolean gate, boolean writes,
                             Function<Target, Object> body) {
        private boolean onMilestone() {
            return path.contains("{m}");
        }

        private boolean availableAt(TodoScopeType type) {
            return !gate || type != TodoScopeType.ORGANIZATION;
        }
    }

    private static Operation op(String name, Row row, String method, String path, boolean writes,
                                Function<Target, Object> body) {
        return new Operation(name, row, method, path, false, writes, body);
    }

    private static Operation gate(String name, Row row, String method, String path, boolean writes,
                                  Function<Target, Object> body) {
        return new Operation(name, row, method, path, true, writes, body);
    }

    private static final String REOPEN = "再開";
    private static final String INITIALIZE = "ゲートの初期化";

    /** 対象のプロジェクトが決まっている操作。一覧・作成・集約は別の試験で見る。 */
    private static final List<Operation> OPERATIONS = List.of(
            op("詳細", Row.VIEW, "GET", "/{p}", false, t -> null),
            op("更新", Row.EDIT, "PUT", "/{p}", true, t -> Map.of("title", "書き換え")),
            op("完了", Row.EDIT, "PATCH", "/{p}/complete", true, t -> null),
            op(REOPEN, Row.EDIT, "PATCH", "/{p}/reopen", true, t -> null),
            op("削除", Row.EDIT, "DELETE", "/{p}", true, t -> null),
            op("マイルストーンの一覧", Row.VIEW, "GET", "/{p}/milestones", false, t -> null),
            op("マイルストーンの作成", Row.MILESTONE_EDIT, "POST", "/{p}/milestones", true,
                    t -> Map.of("title", "追加")),
            op("マイルストーンの更新", Row.MILESTONE_EDIT, "PUT", "/{p}/milestones/{m}", true,
                    t -> Map.of("title", "改名", "sortOrder", 1)),
            op("マイルストーンの削除", Row.MILESTONE_EDIT, "DELETE", "/{p}/milestones/{m}", true, t -> null),
            op("マイルストーンの完了", Row.MILESTONE_COMPLETE, "PATCH", "/{p}/milestones/{m}/complete", true,
                    t -> null),
            op("プロジェクト内の TODO 一覧", Row.TODO_LIST, "GET", "/{p}/todos", false, t -> null),
            gate("ゲートの状態", Row.VIEW, "GET", "/{p}/gates", false, t -> null),
            gate("完了モード", Row.GATE_SETTING, "PATCH", "/{p}/milestones/{m}/completion-mode", true,
                    t -> Map.of("completionMode", "MANUAL")),
            gate(INITIALIZE, Row.GATE_SETTING, "PATCH", "/{p}/milestones/{m}/initialize-gate", true, t -> null),
            gate("TODO の並び替え", Row.GATE_SETTING, "PATCH", "/{p}/milestones/{m}/todos/reorder", true,
                    t -> Map.of("todoIds", List.of(t.todoIds().get(1), t.todoIds().get(0)))),
            gate("強制解除", Row.FORCE_UNLOCK, "PATCH", "/{p}/milestones/{m}/force-unlock", true,
                    t -> Map.of("reason", "突き合わせ")));

    // ───────────────────────── フィクスチャ ─────────────────────────

    private static final class Scope {
        private Place place;
        private Long id;
        private String slug;
        private final Map<Actor, Long> users = new EnumMap<>(Actor.class);

        private String projects() {
            return (place.type == TodoScopeType.TEAM ? "/api/v1/teams/" : "/api/v1/organizations/") + slug + "/projects";
        }

        /**
         * チームのゲートの入口は数値の ID でも slug でも受ける（{@code config.ScopeSlugIdConverter} が内部 ID に直す）。表の照合は
         * 数値の ID で行い、slug は {@link #gateEntriesAcceptSlug} で見る。それ以外のチームの入口は slug だけを受ける。
         */
        private String base(Operation operation) {
            return operation.gate() ? gates() : projects();
        }

        private String gates() {
            return "/api/v1/teams/" + id + "/projects";
        }

        private String aggregate() {
            return place.type == TodoScopeType.TEAM ? "/api/v1/me/team-projects" : "/api/v1/me/org-projects";
        }
    }

    private static final String PERSONAL_PROJECTS = "/api/v1/users/me/projects";

    @Autowired
    private MockMvc mvc;
    @Autowired
    private ObjectMapper json;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    @Qualifier("event-pool")
    private ThreadPoolTaskExecutor eventPool;
    @PersistenceContext
    private EntityManager em;

    private final Map<Place, Scope> scopes = new EnumMap<>(Place.class);
    private final Map<PersonalActor, Long> personalUsers = new EnumMap<>(PersonalActor.class);
    private final List<Long> allUsers = new ArrayList<>();
    private final Set<Long> allProjects = new HashSet<>();
    /** 食い違いの記録（報告用。build/project-access-matrix-mismatch.tsv へ書き出す）。 */
    private static final Set<String> MISMATCHES = new TreeSet<>();
    private static int requestCount;
    private String marker;
    private long nextUserId;

    @BeforeAll
    void createFixture() {
        marker = "PX" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        inTx(() -> {
            List.of("SYSTEM_ADMIN", "ADMIN", "DEPUTY_ADMIN", "MEMBER", "SUPPORTER", "GUEST")
                    .forEach(name -> RoleSeedSupport.ensureCanonical(em, name));
            for (Place place : Place.values()) {
                scopes.put(place, createScope(place));
            }
            for (PersonalActor actor : PersonalActor.values()) {
                personalUsers.put(actor, newUser());
            }
            MembershipTestHelper.insertUserRole(em, personalUsers.get(PersonalActor.SYSTEM_ADMIN),
                    "SYSTEM_ADMIN", null, null);
            return null;
        });
    }

    private Scope createScope(Place place) {
        Scope scope = new Scope();
        scope.place = place;
        boolean team = place.type == TodoScopeType.TEAM;
        scope.slug = marker.toLowerCase() + "-" + place.ordinal();
        scope.id = team ? TeamOrgFixtureHelper.insertTeam(em, "企画突合" + marker, scope.slug)
                : TeamOrgFixtureHelper.insertOrganization(em, "企画突合" + marker, scope.slug);
        em.createNativeQuery("UPDATE " + (team ? "teams" : "organizations")
                        + " SET visibility = :visibility, supporter_enabled = 1 WHERE id = :id")
                .setParameter("visibility", place == Place.PRIVATE_TEAM ? "MEMBERS_AND_ABOVE" : "PUBLIC")
                .setParameter("id", scope.id).executeUpdate();
        for (Actor actor : Actor.values()) {
            Long userId = newUser();
            scope.users.put(actor, userId);
            switch (actor) {
                case ADMIN, DEPUTY_ADMIN -> {
                    enroll(scope, userId, RoleKind.MEMBER);
                    insertRole(scope, userId, actor.name());
                }
                case ADMIN_ENROLLED_AS_SUPPORTER -> {
                    enroll(scope, userId, RoleKind.SUPPORTER);
                    insertRole(scope, userId, "ADMIN");
                }
                case MEMBER, CREATOR, LEFT_CREATOR -> enroll(scope, userId, RoleKind.MEMBER);
                case SUPPORTER -> enroll(scope, userId, RoleKind.SUPPORTER);
                case SYSTEM_ADMIN_SUPPORTER -> {
                    enroll(scope, userId, RoleKind.SUPPORTER);
                    MembershipTestHelper.insertUserRole(em, userId, "SYSTEM_ADMIN", null, null);
                }
                case GUEST -> insertRole(scope, userId, "GUEST");
                case ROLE_ONLY_ADMIN -> insertRole(scope, userId, "ADMIN");
                case SYSTEM_ADMIN -> MembershipTestHelper.insertUserRole(em, userId, "SYSTEM_ADMIN", null, null);
                case OUTSIDER -> { }
            }
            if (actor == Actor.LEFT_CREATOR) {
                em.createNativeQuery("UPDATE memberships SET left_at = NOW() WHERE user_id = :u")
                        .setParameter("u", userId).executeUpdate();
            }
        }
        return scope;
    }

    private void enroll(Scope scope, Long userId, RoleKind kind) {
        MembershipTestHelper.insertMembership(em, userId, ScopeType.valueOf(scope.place.type.name()), scope.id, kind);
    }

    private void insertRole(Scope scope, Long userId, String role) {
        boolean team = scope.place.type == TodoScopeType.TEAM;
        MembershipTestHelper.insertUserRole(em, userId, role, team ? scope.id : null, team ? null : scope.id);
    }

    private Long newUser() {
        if (nextUserId == 0) {
            nextUserId = 8_600_000_000L + ThreadLocalRandom.current().nextLong(9_000_000L) * 100;
        }
        Long id = nextUserId++;
        MembershipTestHelper.insertActiveUser(em, id);
        allUsers.add(id);
        return id;
    }

    @AfterEach
    void clearProjects() throws Exception {
        SecurityContextHolder.clearContext();
        inTx(() -> {
            deleteProjects();
            return null;
        });
    }

    @AfterAll
    void deleteFixture() throws Exception {
        awaitEventPoolIdle();
        inTx(() -> {
            deleteProjects();
            for (Scope scope : scopes.values()) {
                String type = scope.place.type.name();
                boolean team = scope.place.type == TodoScopeType.TEAM;
                delete("memberships", "scope_type = '" + type + "' AND scope_id = :v", scope.id);
                delete("user_roles", (team ? "team_id" : "organization_id") + " = :v", scope.id);
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, type, scope.id);
                delete(team ? "teams" : "organizations", "id = :v", scope.id);
            }
            delete("notifications", "user_id IN (:v)", allUsers);
            delete("audit_logs", "user_id IN (:v)", allUsers);
            delete("audit_logs", "JSON_EXTRACT(metadata, '$.projectId') IN (:v)", allProjects);
            delete("user_roles", "user_id IN (:v)", allUsers);
            delete("users", "id IN (:v)", allUsers);
            return null;
        });
        Path report = Path.of("build", "project-access-matrix-mismatch.tsv");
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
    private void deleteProjects() {
        List<Object> scopeIds = new ArrayList<>(scopes.values().stream().map(s -> (Object) s.id).toList());
        scopeIds.addAll(allUsers);
        List<Number> projects = em.createNativeQuery("SELECT id FROM projects WHERE scope_id IN (:v)")
                .setParameter("v", scopeIds).getResultList();
        if (projects.isEmpty()) {
            return;
        }
        projects.forEach(id -> allProjects.add(id.longValue()));
        delete("todo_assignees", "todo_id IN (SELECT id FROM todos WHERE project_id IN (:v))", projects);
        delete("todos", "project_id IN (:v)", projects);
        em.createNativeQuery("UPDATE project_milestones SET locked_by_milestone_id = NULL WHERE project_id IN (:v)")
                .setParameter("v", projects).executeUpdate();
        delete("project_milestones", "project_id IN (:v)", projects);
        delete("projects", "id IN (:v)", projects);
    }

    private <T> T inTx(Supplier<T> work) {
        return new TransactionTemplate(transactionManager).execute(status -> work.get());
    }

    /** 監査・通知は event-pool で非同期に書かれるため、投入済みの処理が終わるまで待つ。 */
    private void awaitEventPoolIdle() throws Exception {
        eventPool.submit(() -> { }).get(20, TimeUnit.SECONDS);
        await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(20))
                .until(() -> eventPool.getActiveCount() == 0
                        && eventPool.getThreadPoolExecutor().getQueue().isEmpty());
    }

    private Long persistProject(TodoScopeType type, Long scopeId, Long createdBy, String title,
                                ProjectVisibility visibility) {
        ProjectEntity project = ProjectEntity.builder().scopeType(type).scopeId(scopeId).title(title)
                .visibility(visibility).dueDate(LocalDate.of(2027, 1, 10)).createdBy(createdBy).build();
        em.persist(project);
        return project.getId();
    }

    /**
     * 未完了の先頭と、それに止められた後続からなるプロジェクト。後続に TODO を2件置く。
     * 操作の対象は後続（{@code {m}}）で、初期化のときだけ止める前の状態から始める。
     */
    private Target persistTarget(TodoScopeType type, Long scopeId, Long createdBy, ProjectVisibility visibility,
                                 Operation operation, Collection<Long> assignees) {
        return inTx(() -> {
            boolean locked = operation == null || !operation.name().equals(INITIALIZE);
            Long projectId = persistProject(type, scopeId, createdBy, marker + UUID.randomUUID(), visibility);
            ProjectMilestoneEntity first = ProjectMilestoneEntity.builder()
                    .projectId(projectId).title("先頭").sortOrder((short) 0).isCompleted(false).build();
            em.persist(first);
            ProjectMilestoneEntity second = ProjectMilestoneEntity.builder()
                    .projectId(projectId).title("後続").sortOrder((short) 1).isCompleted(false).build();
            if (locked) {
                second.lockByMilestone(first.getId());
            }
            em.persist(second);
            List<Long> todoIds = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                TodoEntity todo = TodoEntity.builder().scopeType(type).scopeId(scopeId).projectId(projectId)
                        .milestoneId(second.getId()).title(marker).status(TodoStatus.OPEN)
                        .priority(TodoPriority.MEDIUM).sortOrder(0).position(i).createdBy(createdBy).build();
                if (locked) {
                    todo.lockByMilestone();
                }
                em.persist(todo);
                todoIds.add(todo.getId());
            }
            for (Long userId : assignees) {
                em.persist(TodoAssigneeEntity.builder().todoId(todoIds.get(0)).userId(userId)
                        .assignedBy(createdBy).build());
            }
            em.flush();
            if (operation != null && operation.name().equals(REOPEN)) {
                em.createNativeQuery("UPDATE projects SET status = 'COMPLETED', completed_at = NOW() WHERE id = :p")
                        .setParameter("p", projectId).executeUpdate();
            }
            return new Target(projectId, first.getId(), second.getId(), todoIds);
        });
    }

    /** プロジェクト・マイルストーン・TODO と、スコープ内のプロジェクト数を1つの文字列にする（変化の有無を見る）。 */
    private String snapshot(TodoScopeType type, Long scopeId, Target target) {
        StringBuilder out = new StringBuilder();
        out.append(jdbc.queryForObject("SELECT COUNT(*) FROM projects WHERE scope_type = ? AND scope_id = ?",
                Long.class, type.name(), scopeId));
        for (String sql : List.of(
                "SELECT CONCAT_WS('|', title, status, visibility, IFNULL(deleted_at,''), IFNULL(completed_at,'')) "
                        + "FROM projects WHERE id = ?",
                "SELECT CONCAT_WS('|', id, title, sort_order, is_completed + 0, is_locked + 0, force_unlocked + 0, "
                        + "completion_mode) FROM project_milestones WHERE project_id = ? ORDER BY id",
                "SELECT CONCAT_WS('|', id, IFNULL(milestone_id,''), IFNULL(position,''), milestone_locked + 0) "
                        + "FROM todos WHERE project_id = ? ORDER BY id")) {
            out.append('\n').append(jdbc.query(sql, (rs, row) -> rs.getString(1), target.projectId()));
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

    private MockHttpServletResponse perform(Operation operation, Long userId, String base, Target path, Long milestoneId)
            throws Exception {
        String url = base + operation.path().replace("{p}", String.valueOf(path.projectId()))
                .replace("{m}", String.valueOf(milestoneId));
        return call(userId, operation.method(), url, operation.body().apply(path));
    }

    /** 応答・エラーコード・DB の変化を照合し、食い違いがあれば記録する。 */
    private void verify(List<String> problems, String entry, String operation, String actor, String condition,
                        Expected expected, MockHttpServletResponse response, boolean writes, boolean changed)
            throws Exception {
        String code = response.getStatus() < 400 ? null
                : json.readTree(response.getContentAsString()).path("error").path("code").asText();
        boolean statusOk = expected.allowed() ? response.getStatus() >= 200 && response.getStatus() < 300
                : response.getStatus() == expected.status() && expected.code().equals(code);
        if (!statusOk || changed != (expected.allowed() && writes)) {
            record(problems, entry, operation, actor, condition, expected.allowed() ? "2xx"
                            : expected.status() + " " + expected.code(),
                    response.getStatus() + (code == null ? "" : " " + code), changed ? "DB変化あり" : "DB変化なし");
        }
    }

    private static void record(List<String> problems, String entry, String operation, String actor, String condition,
                               String expected, String actual, String change) {
        String line = String.join("\t", entry, operation, actor, condition, "期待=" + expected, "実際=" + actual, change);
        MISMATCHES.add(line);
        problems.add(line);
    }

    // ───────────────────────── 1. 操作 × 主体 × 公開範囲 ─────────────────────────

    @TestFactory
    @DisplayName("チーム・組織のプロジェクト: 全操作が設計の表と一致し、断ったときは何も変えない")
    Stream<DynamicTest> scopedProjectsFollowTheTable() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Scope scope : scopes.values()) {
            for (Operation operation : OPERATIONS) {
                if (!operation.availableAt(scope.place.type)) {
                    continue;
                }
                tests.add(DynamicTest.dynamicTest(scope.place + ": " + operation.name(), () -> {
                    List<String> problems = new ArrayList<>();
                    for (ProjectVisibility visibility : List.of(ProjectVisibility.MEMBERS_ONLY, ProjectVisibility.PUBLIC)) {
                        for (Actor actor : Actor.values()) {
                            Target target = persistTarget(scope.place.type, scope.id,
                                    scope.users.get(actor.isCreator() ? actor : Actor.ADMIN), visibility, operation,
                                    List.of());
                            String before = snapshot(scope.place.type, scope.id, target);
                            MockHttpServletResponse response = perform(operation, scope.users.get(actor),
                                    scope.base(operation), target, target.secondId());
                            boolean changed = !before.equals(snapshot(scope.place.type, scope.id, target));
                            verify(problems, scope.place.name(), operation.name(), actor.name(), visibility.name(),
                                    expect(operation.row(), scope.place, actor, visibility), response,
                                    operation.writes(), changed);
                            clearProjects();
                        }
                    }
                    assertThat(problems).as(operation.name()).isEmpty();
                }));
            }
        }
        return tests.stream();
    }

    @TestFactory
    @DisplayName("作成: 管理者・副管理者だけができ、断ったときは増えない")
    Stream<DynamicTest> onlyManagersCreate() {
        return scopes.values().stream().map(scope -> DynamicTest.dynamicTest(scope.place + ": 作成", () -> {
            List<String> problems = new ArrayList<>();
            for (ProjectVisibility visibility : List.of(ProjectVisibility.MEMBERS_ONLY, ProjectVisibility.PUBLIC)) {
                for (Actor actor : Actor.values()) {
                    MockHttpServletResponse response = call(scope.users.get(actor), "POST", scope.projects(),
                            Map.of("title", marker, "visibility", visibility.name()));
                    boolean changed = countProjects(scope.place.type, scope.id) != 0;
                    verify(problems, scope.place.name(), "作成", actor.name(), visibility.name(),
                            expect(Row.CREATE, scope.place, actor, visibility), response, true, changed);
                    clearProjects();
                }
            }
            assertThat(problems).isEmpty();
        }));
    }

    @TestFactory
    @DisplayName("ゲートの入口は slug でも同じ可否になる（許される人・見られるが権限の無い人・所属していない人）")
    Stream<DynamicTest> gateEntriesAcceptSlug() {
        Scope scope = scopes.get(Place.PUBLIC_TEAM);
        return OPERATIONS.stream().filter(Operation::gate)
                .map(operation -> DynamicTest.dynamicTest("slug: " + operation.name(), () -> {
                    List<String> problems = new ArrayList<>();
                    for (Actor actor : List.of(Actor.ADMIN, Actor.MEMBER, Actor.SUPPORTER, Actor.OUTSIDER)) {
                        Target target = persistTarget(scope.place.type, scope.id, scope.users.get(Actor.ADMIN),
                                ProjectVisibility.MEMBERS_ONLY, operation, List.of());
                        String before = snapshot(scope.place.type, scope.id, target);
                        MockHttpServletResponse response = perform(operation, scope.users.get(actor), scope.projects(),
                                target, target.secondId());
                        boolean changed = !before.equals(snapshot(scope.place.type, scope.id, target));
                        verify(problems, scope.place + "(slug)", operation.name(), actor.name(), "MEMBERS_ONLY",
                                expect(operation.row(), scope.place, actor, ProjectVisibility.MEMBERS_ONLY), response,
                                operation.writes(), changed);
                        clearProjects();
                    }
                    assertThat(problems).as(operation.name()).isEmpty();
                }));
    }

    private long countProjects(TodoScopeType type, Long scopeId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM projects WHERE scope_type = ? AND scope_id = ?",
                Long.class, type.name(), scopeId);
    }

    @TestFactory
    @DisplayName("個人のプロジェクト: 持ち主（scope_id）だけが全操作をでき、他の人には404")
    Stream<DynamicTest> personalProjectsBelongToTheOwner() {
        return OPERATIONS.stream().map(operation -> DynamicTest.dynamicTest("PERSONAL: " + operation.name(), () -> {
            List<String> problems = new ArrayList<>();
            Long owner = personalUsers.get(PersonalActor.OWNER);
            for (ProjectVisibility visibility : ProjectVisibility.values()) {
                for (PersonalActor actor : PersonalActor.values()) {
                    Target target = persistTarget(TodoScopeType.PERSONAL, owner,
                            personalUsers.get(PersonalActor.CREATOR_NOT_OWNER), visibility, operation, List.of());
                    String before = snapshot(TodoScopeType.PERSONAL, owner, target);
                    MockHttpServletResponse response = perform(operation, personalUsers.get(actor),
                            PERSONAL_PROJECTS, target, target.secondId());
                    boolean changed = !before.equals(snapshot(TodoScopeType.PERSONAL, owner, target));
                    verify(problems, "PERSONAL", operation.name(), actor.name(), visibility.name(),
                            actor == PersonalActor.OWNER ? Expected.OK : Expected.PROJECT_NOT_FOUND, response,
                            operation.writes(), changed);
                    clearProjects();
                }
            }
            assertThat(problems).as(operation.name()).isEmpty();
        }));
    }

    // ───────────────────────── 2. 別の所・別のプロジェクト ─────────────────────────

    @TestFactory
    @DisplayName("別の所のプロジェクトは、どの操作でも、両方の管理者にも404")
    Stream<DynamicTest> projectsOfAnotherScopeAreHidden() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Operation operation : OPERATIONS) {
            for (Place entry : Place.values()) {
                if (operation.availableAt(entry.type)) {
                    Place owner = entry == Place.PUBLIC_TEAM ? Place.PRIVATE_TEAM : Place.PUBLIC_TEAM;
                    tests.add(DynamicTest.dynamicTest(entry + " の入口に " + owner + ": " + operation.name(),
                            () -> verifyForeignProject(operation, scopes.get(entry).base(operation), entry.name(),
                                    scopes.get(owner), scopes.get(entry).users.get(Actor.ADMIN))));
                }
            }
            Scope team = scopes.get(Place.PUBLIC_TEAM);
            tests.add(DynamicTest.dynamicTest("個人の入口にチーム: " + operation.name(),
                    () -> verifyForeignProject(operation, PERSONAL_PROJECTS, "PERSONAL", team,
                            team.users.get(Actor.ADMIN))));
        }
        return tests.stream();
    }

    private void verifyForeignProject(Operation operation, String base, String entry, Scope owner, Long userId)
            throws Exception {
        List<String> problems = new ArrayList<>();
        Target target = persistTarget(owner.place.type, owner.id, userId, ProjectVisibility.PUBLIC, operation, List.of());
        String before = snapshot(owner.place.type, owner.id, target);
        MockHttpServletResponse response = perform(operation, userId, base, target, target.secondId());
        boolean changed = !before.equals(snapshot(owner.place.type, owner.id, target));
        verify(problems, entry, operation.name(), "入口の管理者", "別の所のプロジェクト（" + owner.place + "）",
                Expected.PROJECT_NOT_FOUND, response, operation.writes(), changed);
        assertThat(problems).isEmpty();
    }

    @TestFactory
    @DisplayName("同じ所の別のプロジェクトのマイルストーンは404（TODO_007）で、どちらも変えない")
    Stream<DynamicTest> milestonesOfAnotherProjectAreHidden() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Operation operation : OPERATIONS.stream().filter(Operation::onMilestone).toList()) {
            for (Place place : List.of(Place.PUBLIC_TEAM, Place.ORGANIZATION)) {
                if (operation.availableAt(place.type)) {
                    Scope scope = scopes.get(place);
                    tests.add(DynamicTest.dynamicTest(place + ": " + operation.name(),
                            () -> verifyForeignMilestone(operation, scope.base(operation), place.name(), place.type, scope.id,
                                    scope.users.get(Actor.ADMIN))));
                }
            }
            Long owner = personalUsers.get(PersonalActor.OWNER);
            tests.add(DynamicTest.dynamicTest("PERSONAL: " + operation.name(),
                    () -> verifyForeignMilestone(operation, PERSONAL_PROJECTS, "PERSONAL", TodoScopeType.PERSONAL,
                            owner, owner)));
        }
        return tests.stream();
    }

    private void verifyForeignMilestone(Operation operation, String base, String entry, TodoScopeType type, Long scopeId,
                                        Long userId) throws Exception {
        List<String> problems = new ArrayList<>();
        Target own = persistTarget(type, scopeId, userId, ProjectVisibility.MEMBERS_ONLY, operation, List.of());
        Target other = persistTarget(type, scopeId, userId, ProjectVisibility.MEMBERS_ONLY, operation, List.of());
        String before = snapshot(type, scopeId, own) + snapshot(type, scopeId, other);
        MockHttpServletResponse response = perform(operation, userId, base, own, other.secondId());
        boolean changed = !before.equals(snapshot(type, scopeId, own) + snapshot(type, scopeId, other));
        verify(problems, entry, operation.name(), "管理者・持ち主", "別のプロジェクトのマイルストーン",
                Expected.MILESTONE_NOT_FOUND, response, operation.writes(), changed);
        assertThat(problems).isEmpty();
    }

    // ───────────────────────── 3. 一覧・集約 ─────────────────────────

    /** 1ページ1件で最後まで送り、全ページで返った ID と、各ページの total を集める。 */
    private record Listing(List<Long> ids, Set<Long> totals) {
    }

    private Listing walk(Long userId, String url) throws Exception {
        List<Long> ids = new ArrayList<>();
        Set<Long> totals = new HashSet<>();
        for (int page = 0; page < 20; page++) {
            MockHttpServletResponse response = call(userId, "GET", url + "?size=1&page=" + page, null);
            assertThat(response.getStatus()).as(url).isEqualTo(200);
            JsonNode body = json.readTree(response.getContentAsString());
            totals.add(body.path("meta").path("total").asLong(-1));
            if (body.path("data").isEmpty()) {
                return new Listing(ids, totals);
            }
            body.path("data").forEach(item -> ids.add(item.path("id").asLong()));
        }
        throw new AssertionError("ページが終わらない: " + url);
    }

    private void verifyListing(List<String> problems, String entry, String operation, String actor, List<Long> expected,
                               Listing actual) {
        Set<Long> seen = new HashSet<>(actual.ids());
        boolean ok = seen.equals(new HashSet<>(expected)) && actual.ids().size() == seen.size()
                && actual.totals().equals(Set.of((long) expected.size()));
        if (!ok) {
            record(problems, entry, operation, actor, "MEMBERS_ONLY 2件・PUBLIC 2件",
                    expected.size() + "件 total=" + expected.size(), actual.ids().size() + "件（重複を除き "
                            + seen.size() + "件）total=" + actual.totals(), "DB変化なし");
        }
    }

    private Map<Long, ProjectVisibility> persistListed(TodoScopeType type, Long scopeId, Long createdBy) {
        return inTx(() -> {
            Map<Long, ProjectVisibility> projects = new java.util.LinkedHashMap<>();
            for (int i = 0; i < 2; i++) {
                for (ProjectVisibility visibility : List.of(ProjectVisibility.MEMBERS_ONLY, ProjectVisibility.PUBLIC)) {
                    projects.put(persistProject(type, scopeId, createdBy, marker + visibility + i, visibility), visibility);
                }
            }
            return projects;
        });
    }

    private static List<Long> visibleOf(Map<Long, ProjectVisibility> projects, Place place, Actor actor) {
        return projects.entrySet().stream().filter(entry -> visible(place, actor, entry.getValue()))
                .map(Map.Entry::getKey).toList();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Place.class)
    @DisplayName("一覧: 見られるものだけを返し、件数にも含めない")
    void listsShowOnlyVisibleProjects(Place place) throws Exception {
        Scope scope = scopes.get(place);
        Map<Long, ProjectVisibility> projects = persistListed(place.type, scope.id, scope.users.get(Actor.ADMIN));
        List<String> problems = new ArrayList<>();
        for (Actor actor : Actor.values()) {
            Long userId = scope.users.get(actor);
            if (columnOf(place, actor) == null) {
                verify(problems, place.name(), "一覧", actor.name(), "-", Expected.FORBIDDEN,
                        call(userId, "GET", scope.projects(), null), false, false);
            } else {
                MockHttpServletResponse first = call(userId, "GET", scope.projects(), null);
                verify(problems, place.name(), "一覧", actor.name(), "-", Expected.OK, first, false, false);
                if (first.getStatus() == 200) {
                    verifyListing(problems, place.name(), "一覧", actor.name(), visibleOf(projects, place, actor),
                            walk(userId, scope.projects()));
                }
            }
        }
        assertThat(problems).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Place.class)
    @DisplayName("マイページの集約: 正式メンバー以上の所は全件、サポーターの所は公開だけを返す")
    void aggregatesShowOnlyVisibleProjects(Place place) throws Exception {
        Scope scope = scopes.get(place);
        Map<Long, ProjectVisibility> projects = persistListed(place.type, scope.id, scope.users.get(Actor.ADMIN));
        List<String> problems = new ArrayList<>();
        for (Actor actor : Actor.values()) {
            verifyListing(problems, place.name(), "集約", actor.name(), visibleOf(projects, place, actor),
                    walk(scope.users.get(actor), scope.aggregate()));
        }
        assertThat(problems).isEmpty();
    }

    @Test
    @DisplayName("集約: 正式メンバーのチームとサポーターのチームが混ざっても、所ごとに見える範囲が決まる")
    void aggregateMixesScopes() throws Exception {
        Scope publicTeam = scopes.get(Place.PUBLIC_TEAM);
        Scope privateTeam = scopes.get(Place.PRIVATE_TEAM);
        Long memberOfPrivate = inTx(() -> {
            Long userId = newUser();
            enroll(privateTeam, userId, RoleKind.MEMBER);
            enroll(publicTeam, userId, RoleKind.SUPPORTER);
            return userId;
        });
        Map<Long, ProjectVisibility> inPrivate = persistListed(TodoScopeType.TEAM, privateTeam.id, memberOfPrivate);
        Map<Long, ProjectVisibility> inPublic = persistListed(TodoScopeType.TEAM, publicTeam.id, memberOfPrivate);
        List<Long> expected = new ArrayList<>(inPrivate.keySet());
        expected.addAll(visibleOf(inPublic, Place.PUBLIC_TEAM, Actor.SUPPORTER));
        List<String> problems = new ArrayList<>();
        verifyListing(problems, "PRIVATE_TEAM+PUBLIC_TEAM", "集約", "一方の会員で他方のサポーター", expected,
                walk(memberOfPrivate, publicTeam.aggregate()));
        assertThat(problems).isEmpty();
    }

    @Test
    @DisplayName("個人の一覧と作成: 本人のものだけを扱う")
    void personalListAndCreateAreSelfScoped() throws Exception {
        Long owner = personalUsers.get(PersonalActor.OWNER);
        Map<Long, ProjectVisibility> projects = persistListed(TodoScopeType.PERSONAL, owner, owner);
        List<String> problems = new ArrayList<>();
        for (PersonalActor actor : PersonalActor.values()) {
            verifyListing(problems, "PERSONAL", "一覧", actor.name(),
                    actor == PersonalActor.OWNER ? List.copyOf(projects.keySet()) : List.of(),
                    walk(personalUsers.get(actor), PERSONAL_PROJECTS));
        }
        assertThat(problems).isEmpty();
        Long outsider = personalUsers.get(PersonalActor.OUTSIDER);
        assertThat(call(outsider, "POST", PERSONAL_PROJECTS, Map.of("title", marker)).getStatus()).isEqualTo(201);
        assertThat(countProjects(TodoScopeType.PERSONAL, owner)).isEqualTo(projects.size());
        assertThat(countProjects(TodoScopeType.PERSONAL, outsider)).isEqualTo(1);
    }

    // ───────────────────────── 4. マイルストーン解除の通知 ─────────────────────────

    @TestFactory
    @DisplayName("マイルストーン解除の通知は、いまそのプロジェクトを見られる担当者だけに届く")
    Stream<DynamicTest> unlockNotificationReachesOnlyViewers() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Place place : List.of(Place.PUBLIC_TEAM, Place.PRIVATE_TEAM)) {
            for (ProjectVisibility visibility : List.of(ProjectVisibility.MEMBERS_ONLY, ProjectVisibility.PUBLIC)) {
                tests.add(DynamicTest.dynamicTest(place + " " + visibility, () -> {
                    Scope scope = scopes.get(place);
                    Set<Long> expected = new HashSet<>();
                    for (Actor actor : Actor.values()) {
                        if (visible(place, actor, visibility)) {
                            expected.add(scope.users.get(actor));
                        }
                    }
                    assertThat(unlockAndCollectRecipients(scope, scope.users.get(Actor.ADMIN), visibility,
                            scope.users.values())).isEqualTo(expected);
                }));
            }
        }
        return tests.stream();
    }

    @Test
    @DisplayName("見られる担当者がいなければ作成者に送り、作成者も見られなければ誰にも送らない")
    void unlockNotificationFallsBackToVisibleCreator() throws Exception {
        Scope scope = scopes.get(Place.PUBLIC_TEAM);
        Long creator = scope.users.get(Actor.CREATOR);
        Long left = scope.users.get(Actor.LEFT_CREATOR);
        assertThat(unlockAndCollectRecipients(scope, creator, ProjectVisibility.MEMBERS_ONLY, List.of(left)))
                .containsExactly(creator);
        assertThat(unlockAndCollectRecipients(scope, left, ProjectVisibility.MEMBERS_ONLY, List.of())).isEmpty();
    }

    private Set<Long> unlockAndCollectRecipients(Scope scope, Long createdBy, ProjectVisibility visibility,
                                                 Collection<Long> assignees) throws Exception {
        Target target = persistTarget(scope.place.type, scope.id, createdBy, visibility, null, assignees);
        MockHttpServletResponse response = call(scope.users.get(Actor.ADMIN), "PATCH", scope.gates() + "/"
                + target.projectId() + "/milestones/" + target.secondId() + "/force-unlock", Map.of("reason", "通知"));
        assertThat(response.getStatus()).isEqualTo(200);
        awaitEventPoolIdle();
        return new HashSet<>(jdbc.queryForList("SELECT user_id FROM notifications WHERE source_type = 'MILESTONE' "
                + "AND source_id = ?", Long.class, target.secondId()));
    }
}
