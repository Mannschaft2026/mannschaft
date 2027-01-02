package com.mannschaft.app.todo;

import com.mannschaft.app.schedule.service.CalendarLayerAutoColor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.todo.entity.ProjectEntity;
import com.mannschaft.app.todo.entity.TodoAssigneeEntity;
import com.mannschaft.app.todo.entity.TodoEntity;
import com.mannschaft.app.todo.repository.ProjectRepository;
import com.mannschaft.app.todo.repository.TodoAssigneeRepository;
import com.mannschaft.app.todo.repository.TodoRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 個人スコープ TODO / プロジェクト EP の認可契約テスト
 * （認可根治戦役 第1波・個人領域 ロットA）。
 *
 * <p>本 IT が固定する保証:</p>
 * <ul>
 *   <li><b>TODO ID を受け取る EP</b>（削除・復元・PATCH・子一覧）: 対象 TODO の<b>担当者本人</b>
 *       （子一覧は<b>自分の個人スコープに属すること</b>）に限定する。担当外・他スコープ・不存在はいずれも
 *       404 で存在を秘匿する（{@code TODO_010}）。</li>
 *   <li><b>削除・復元</b>: さらに<b>個人スコープの TODO</b> に限定する。担当しているチーム・組織の TODO は
 *       404 にする（作成者か管理者だけが消せるチーム・組織用 API の認可を迂回させない。CMP-261229-1259）。
 *       詳細・更新・状態変更は、マイTODO が担当中のチーム・組織の TODO に使うため従来どおり通す。</li>
 *   <li><b>個人プロジェクトのマイルストーンゲート EP</b>（サマリー・完了モード・強制アンロック・
 *       ゲート初期化・並び替え）: <b>プロジェクト所有者本人</b>に限定し、他ユーザーの
 *       プロジェクト ID は 404 で存在を秘匿する。</li>
 *   <li><b>自己スコープ EP</b>（自分のTODO一覧・ガント・個人プロジェクト一覧／作成・
 *       所属チーム／組織プロジェクト集約）: スコープは認証主体から解決され、リクエストで
 *       他ユーザーを指定する余地がない。他ユーザーのデータが混入しないことを固定する。</li>
 * </ul>
 *
 * <p>金型: {@code TodoScopeContractIT}（{@code @AutoConfigureMockMvc(addFilters=false)} + 実 MySQL +
 * 手動 SecurityContext + {@code @EnabledIf isDockerAvailable}）。未認証は
 * {@code SecurityUtils} の {@code COMMON_000} → 401。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("個人スコープ TODO/プロジェクト 認可契約テスト（第1波 ロットA）")
class TodoPersonalScopeContractIT extends AbstractMySqlIntegrationTest {

    /** 存在しない TODO の ID（応答の秘匿比較用）。 */
    private static final long ABSENT_TODO_ID = 999_999_999L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private TodoRepository todoRepository;

    @Autowired
    private TodoAssigneeRepository assigneeRepository;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @PersistenceContext
    private EntityManager em;

    private Long ownerId;      // 個人TODO・個人プロジェクトの所有者
    private Long attackerId;   // 無関係な他ユーザー（越境元）

    private Long teamId;       // owner が所属するチーム（集約EPの混入検証用）
    private Long orgId;        // owner が所属する組織

    private Long personalTodoId;         // owner の個人TODO（担当者 = owner）
    private Long personalChildTodoId;    // 上記の子TODO
    private Long ganttTodoId;            // owner の個人TODO（開始日・期限あり = ガント対象）
    private Long deletedPersonalTodoId;  // owner の論理削除済み個人TODO（復元検証用）
    private Long attackerTodoId;         // attacker の個人TODO（owner から見た越境先）

    private Long personalProjectId;      // owner の個人プロジェクト
    private Long attackerProjectId;      // attacker の個人プロジェクト
    private Long teamProjectId;          // チームスコープのプロジェクト（個人URLでの越境検証用）

    @BeforeEach
    void setUp() {
        String uniq = Long.toString(System.nanoTime(), 36);
        teamId = insertTeam("PERSAUTHZ チーム", "pt-" + uniq);
        orgId = insertOrganization("PERSAUTHZ 組織", "po-" + uniq);

        ownerId = insertUser("persauthz-owner@example.com");
        attackerId = insertUser("persauthz-attacker@example.com");

        MembershipTestHelper.insertMembership(em, ownerId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, ownerId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        // attacker はどこにも所属させない。

        personalTodoId = savePersonalTodo(ownerId, "PERSAUTHZ 個人TODO", null);
        assigneeRepository.save(TodoAssigneeEntity.builder()
                .todoId(personalTodoId)
                .userId(ownerId)
                .assignedBy(ownerId)
                .build());

        personalChildTodoId = savePersonalTodo(ownerId, "PERSAUTHZ 子TODO", personalTodoId);

        // ガント EP は startDate・dueDate が両方揃った TODO のみ返すため、専用フィクスチャを用意する。
        ganttTodoId = todoRepository.save(TodoEntity.builder()
                .scopeType(TodoScopeType.PERSONAL)
                .scopeId(ownerId)
                .title("PERSAUTHZ ガント対象TODO")
                .status(TodoStatus.OPEN)
                .priority(TodoPriority.MEDIUM)
                .sortOrder(0)
                .createdBy(ownerId)
                .startDate(java.time.LocalDate.of(2030, 1, 1))
                .dueDate(java.time.LocalDate.of(2030, 1, 31))
                .build()).getId();

        TodoEntity deletedTodo = todoRepository.save(TodoEntity.builder()
                .scopeType(TodoScopeType.PERSONAL)
                .scopeId(ownerId)
                .title("PERSAUTHZ 削除済み個人TODO")
                .status(TodoStatus.OPEN)
                .priority(TodoPriority.MEDIUM)
                .sortOrder(0)
                .createdBy(ownerId)
                .build());
        deletedTodo.softDelete();
        deletedPersonalTodoId = todoRepository.save(deletedTodo).getId();
        assigneeRepository.save(TodoAssigneeEntity.builder()
                .todoId(deletedPersonalTodoId)
                .userId(ownerId)
                .assignedBy(ownerId)
                .build());

        attackerTodoId = savePersonalTodo(attackerId, "PERSAUTHZ 攻撃者の個人TODO", null);
        assigneeRepository.save(TodoAssigneeEntity.builder()
                .todoId(attackerTodoId)
                .userId(attackerId)
                .assignedBy(attackerId)
                .build());

        personalProjectId = saveProject(TodoScopeType.PERSONAL, ownerId, "PERSAUTHZ 個人プロジェクト", ownerId);
        attackerProjectId = saveProject(TodoScopeType.PERSONAL, attackerId,
                "PERSAUTHZ 攻撃者の個人プロジェクト", attackerId);
        teamProjectId = saveProject(TodoScopeType.TEAM, teamId, "PERSAUTHZ チームプロジェクト", ownerId);

        em.flush();
        em.clear();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 1. 個人TODO 削除（担当者本人限定・404秘匿）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("1. DELETE /todos/{id}（削除・担当者本人限定）")
    class DeletePersonalTodo {

        @Test
        @DisplayName("未認証は401")
        void 未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(delete("/api/v1/todos/{id}", personalTodoId))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("無関係な他ユーザーが他人のTODOを削除→404秘匿（削除も成立しない）")
        void 他ユーザーは404秘匿() throws Exception {
            setAuth(attackerId);
            mockMvc.perform(delete("/api/v1/todos/{id}", personalTodoId))
                    .andExpect(status().isNotFound());

            // @Transactional 内では findById が1次キャッシュに当たるため entity の状態を見る。
            TodoEntity intact = todoRepository.findById(personalTodoId).orElseThrow();
            assertThat(intact.getDeletedAt()).isNull();
        }

        @Test
        @DisplayName("正常系: 担当者本人は204で論理削除される")
        void 担当者本人は204() throws Exception {
            setAuth(ownerId);
            mockMvc.perform(delete("/api/v1/todos/{id}", personalTodoId))
                    .andExpect(status().isNoContent());

            TodoEntity deleted = todoRepository.findById(personalTodoId).orElseThrow();
            assertThat(deleted.getDeletedAt()).isNotNull();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 2. 個人TODO 復元（担当者本人限定・404秘匿）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("2. POST /todos/{id}/restore（復元・担当者本人限定）")
    class RestorePersonalTodo {

        @Test
        @DisplayName("未認証は401")
        void 未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(post("/api/v1/todos/{id}/restore", deletedPersonalTodoId))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("無関係な他ユーザーが他人の削除済みTODOを復元→404秘匿（復元も成立しない）")
        void 他ユーザーは404秘匿() throws Exception {
            setAuth(attackerId);
            mockMvc.perform(post("/api/v1/todos/{id}/restore", deletedPersonalTodoId))
                    .andExpect(status().isNotFound());

            TodoEntity stillDeleted = todoRepository.findById(deletedPersonalTodoId).orElseThrow();
            assertThat(stillDeleted.getDeletedAt()).isNotNull();
        }

        @Test
        @DisplayName("正常系: 担当者本人は200で復元される")
        void 担当者本人は200() throws Exception {
            setAuth(ownerId);
            mockMvc.perform(post("/api/v1/todos/{id}/restore", deletedPersonalTodoId))
                    .andExpect(status().isOk());

            TodoEntity restored = todoRepository.findById(deletedPersonalTodoId).orElseThrow();
            assertThat(restored.getDeletedAt()).isNull();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 2-b. 担当しているチーム・組織の TODO（削除・復元は404、詳細・更新・状態変更は従来どおり）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("2-b. 担当しているチーム・組織の TODO を個人用 API で操作する（CMP-261229-1259）")
    class SharedScopeTodoAssignedToMember {

        private Long creatorId;

        @BeforeEach
        void setUpCreator() {
            creatorId = insertUser("persauthz-creator@example.com");
            MembershipTestHelper.insertMembership(em, creatorId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, creatorId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        }

        @ParameterizedTest(name = "{0} の TODO（作成者本人={1}）")
        @CsvSource({"TEAM,false", "ORGANIZATION,false", "TEAM,true", "ORGANIZATION,true"})
        @DisplayName("削除: 担当者でも作成者でも404秘匿・deleted_at は NULL のまま")
        void 削除は404秘匿(TodoScopeType scopeType, boolean createdBySelf) throws Exception {
            Long todoId = saveSharedTodo(scopeType, createdBySelf, false);

            setAuth(ownerId);
            String body = mockMvc.perform(delete("/api/v1/todos/{id}", todoId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("TODO_010"))
                    .andReturn().getResponse().getContentAsString();

            assertThat(readDeletedAt(todoId)).isNull();
            String absentBody = mockMvc.perform(delete("/api/v1/todos/{id}", ABSENT_TODO_ID))
                    .andExpect(status().isNotFound())
                    .andReturn().getResponse().getContentAsString();
            assertThat(body).as("不在 ID の応答と区別できない").isEqualTo(absentBody);
        }

        @ParameterizedTest(name = "{0} の TODO（作成者本人={1}）")
        @CsvSource({"TEAM,false", "ORGANIZATION,false", "TEAM,true", "ORGANIZATION,true"})
        @DisplayName("復元: 担当者でも作成者でも404秘匿・deleted_at は変わらない")
        void 復元は404秘匿(TodoScopeType scopeType, boolean createdBySelf) throws Exception {
            Long todoId = saveSharedTodo(scopeType, createdBySelf, true);
            Object deletedAtBefore = readDeletedAt(todoId);
            assertThat(deletedAtBefore).isNotNull();

            setAuth(ownerId);
            String body = mockMvc.perform(post("/api/v1/todos/{id}/restore", todoId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("TODO_010"))
                    .andReturn().getResponse().getContentAsString();

            assertThat(readDeletedAt(todoId)).isEqualTo(deletedAtBefore);
            String absentBody = mockMvc.perform(post("/api/v1/todos/{id}/restore", ABSENT_TODO_ID))
                    .andExpect(status().isNotFound())
                    .andReturn().getResponse().getContentAsString();
            assertThat(body).as("不在 ID の応答と区別できない").isEqualTo(absentBody);
        }

        @ParameterizedTest(name = "{0} の TODO")
        @EnumSource(value = TodoScopeType.class, names = {"TEAM", "ORGANIZATION"})
        @DisplayName("退行の見張り: 詳細・更新・部分更新・状態変更・トグルは担当者なら従来どおり200")
        void 詳細と更新と状態変更は200(TodoScopeType scopeType) throws Exception {
            // 更新・状態変更は親スコープの生存を別TXで確かめるため、確定済みのフィクスチャを使う。
            CommittedSharedTodo fixture = commitSharedTodo(scopeType);
            try {
                Long todoId = fixture.todoId();
                setAuth(fixture.assigneeId());
                mockMvc.perform(get("/api/v1/todos/{id}", todoId))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.id").value(todoId.intValue()));
                mockMvc.perform(put("/api/v1/todos/{id}", todoId)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"title\":\"PERSAUTHZ 更新後\",\"priority\":\"HIGH\"}"))
                        .andExpect(status().isOk());
                // 行動メモの「明日に回す」が使う経路
                mockMvc.perform(patch("/api/v1/todos/{id}", todoId)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"dueDate\":\"2030-01-01\"}"))
                        .andExpect(status().isOk());
                mockMvc.perform(patch("/api/v1/todos/{id}/status", todoId)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"status\":\"IN_PROGRESS\"}"))
                        .andExpect(status().isOk());
                mockMvc.perform(patch("/api/v1/todos/{id}/toggle", todoId)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"completed\":true}"))
                        .andExpect(status().isOk());

                TodoEntity updated = todoRepository.findById(todoId).orElseThrow();
                assertThat(updated.getTitle()).isEqualTo("PERSAUTHZ 更新後");
                assertThat(updated.getDueDate()).isEqualTo(LocalDate.of(2030, 1, 1));
                assertThat(updated.getStatus()).isEqualTo(TodoStatus.COMPLETED);
            } finally {
                deleteCommittedSharedTodo(fixture);
            }
        }

        /** 一般メンバーの owner が担当する、チームまたは組織の TODO を作る。 */
        private Long saveSharedTodo(TodoScopeType scopeType, boolean createdBySelf, boolean deleted) {
            Long scopeId = scopeType == TodoScopeType.TEAM ? teamId : orgId;
            return saveSharedTodo(scopeType, scopeId, createdBySelf ? ownerId : creatorId, ownerId, deleted);
        }

        private Long saveSharedTodo(TodoScopeType scopeType, Long scopeId, Long createdBy,
                                    Long assigneeId, boolean deleted) {
            TodoEntity todo = todoRepository.save(TodoEntity.builder()
                    .scopeType(scopeType)
                    .scopeId(scopeId)
                    .title("PERSAUTHZ 共有スコープTODO")
                    .status(TodoStatus.OPEN)
                    .priority(TodoPriority.MEDIUM)
                    .sortOrder(0)
                    .createdBy(createdBy)
                    .build());
            if (deleted) {
                todo.softDelete();
                todoRepository.save(todo);
            }
            assigneeRepository.save(TodoAssigneeEntity.builder()
                    .todoId(todo.getId())
                    .userId(assigneeId)
                    .assignedBy(createdBy)
                    .build());
            em.flush();
            em.clear();
            return todo.getId();
        }

        /** 試験TXを終えてから、専用の親スコープ・利用者・TODO を独立TXで確定する。 */
        private CommittedSharedTodo commitSharedTodo(TodoScopeType scopeType) {
            TestTransaction.flagForRollback();
            TestTransaction.end();
            String slug = "pa-" + UUID.randomUUID().toString().substring(0, 20);
            return new TransactionTemplate(transactionManager).execute(tx -> {
                Long scopeId = scopeType == TodoScopeType.TEAM
                        ? insertTeam("PERSAUTHZ 確定チーム", slug)
                        : insertOrganization("PERSAUTHZ 確定組織", slug);
                Long assigneeId = insertUser(slug + "-assignee@example.com");
                Long otherId = insertUser(slug + "-creator@example.com");
                ScopeType membershipScope = ScopeType.valueOf(scopeType.name());
                MembershipTestHelper.insertMembership(em, assigneeId, membershipScope, scopeId, RoleKind.MEMBER);
                MembershipTestHelper.insertMembership(em, otherId, membershipScope, scopeId, RoleKind.MEMBER);
                Long todoId = saveSharedTodo(scopeType, scopeId, otherId, assigneeId, false);
                return new CommittedSharedTodo(scopeType, scopeId, assigneeId, otherId, todoId);
            });
        }

        /** 確定したフィクスチャのうち、この試験が作った行だけを消す。 */
        private void deleteCommittedSharedTodo(CommittedSharedTodo fixture) {
            String scopeTable = fixture.scopeType() == TodoScopeType.TEAM ? "teams" : "organizations";
            new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
                em.createNativeQuery("DELETE FROM todos WHERE id = :id")
                        .setParameter("id", fixture.todoId()).executeUpdate();
                em.createNativeQuery("DELETE FROM memberships WHERE scope_type = :type AND scope_id = :id")
                        .setParameter("type", fixture.scopeType().name())
                        .setParameter("id", fixture.scopeId()).executeUpdate();
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(
                        em, fixture.scopeType().name(), fixture.scopeId());
                em.createNativeQuery("DELETE FROM " + scopeTable + " WHERE id = :id")
                        .setParameter("id", fixture.scopeId()).executeUpdate();
                em.createNativeQuery("DELETE FROM users WHERE id IN (:ids)")
                        .setParameter("ids", List.of(fixture.assigneeId(), fixture.creatorId())).executeUpdate();
            });
        }

        private record CommittedSharedTodo(TodoScopeType scopeType, Long scopeId, Long assigneeId,
                                           Long creatorId, Long todoId) {
        }

        /** 1次キャッシュを介さず DB の deleted_at を読む。 */
        private Object readDeletedAt(Long todoId) {
            em.flush();
            return em.createNativeQuery("SELECT deleted_at FROM todos WHERE id = :id")
                    .setParameter("id", todoId)
                    .getSingleResult();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 3. 個人TODO PATCH（担当者本人限定・404秘匿）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("3. PATCH /todos/{id}（部分更新・担当者本人限定）")
    class PatchTodo {

        @Test
        @DisplayName("未認証は401")
        void 未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(patch("/api/v1/todos/{id}", personalTodoId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"dueDate\":\"2030-01-01\"}"))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("無関係な他ユーザーが他人のTODOを部分更新→404秘匿")
        void 他ユーザーは404秘匿() throws Exception {
            setAuth(attackerId);
            mockMvc.perform(patch("/api/v1/todos/{id}", personalTodoId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"dueDate\":\"2030-01-01\"}"))
                    .andExpect(status().isNotFound());

            TodoEntity intact = todoRepository.findById(personalTodoId).orElseThrow();
            assertThat(intact.getDueDate()).isNull();
        }

        @Test
        @DisplayName("正常系: 担当者本人は200で期限が更新される")
        void 担当者本人は200() throws Exception {
            setAuth(ownerId);
            mockMvc.perform(patch("/api/v1/todos/{id}", personalTodoId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"dueDate\":\"2030-01-01\"}"))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 4. 個人TODO 子一覧（自分の個人スコープ束縛・404秘匿）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("4. GET /todos/{id}/children（子一覧・個人スコープ束縛）")
    class GetChildTodos {

        @Test
        @DisplayName("未認証は401")
        void 未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(get("/api/v1/todos/{id}/children", personalTodoId))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("無関係な他ユーザーが他人のTODOの子一覧→404秘匿")
        void 他ユーザーは404秘匿() throws Exception {
            setAuth(attackerId);
            mockMvc.perform(get("/api/v1/todos/{id}/children", personalTodoId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("正常系: 所有者は200で子TODOが返る")
        void 所有者は200() throws Exception {
            setAuth(ownerId);
            mockMvc.perform(get("/api/v1/todos/{id}/children", personalTodoId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[*].id", hasItem(personalChildTodoId.intValue())));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 5. 自己スコープ EP（他ユーザーのデータが混入しないこと）
    // ═════════════════════════════════════════════════════════════════════

    /**
     * PersonalTodoController#getMyTodos・PersonalTodoController#getGanttTodos・
     * PersonalTodoController#createPersonalTodo の自己スコープ性を固定する。
     */
    @Nested
    @DisplayName("5. 自己スコープ EP（一覧・ガント・作成）")
    class SelfScopedEndpoints {

        @Test
        @DisplayName("自分のTODO一覧: 未認証は401")
        void 一覧_未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(get("/api/v1/todos/my"))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("自分のTODO一覧: 他ユーザーのTODOは混入しない")
        void 一覧_他人のTODOは混入しない() throws Exception {
            setAuth(attackerId);
            mockMvc.perform(get("/api/v1/todos/my"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[*].id", not(hasItem(personalTodoId.intValue()))));
        }

        @Test
        @DisplayName("正常系 自分のTODO一覧: 担当TODOが返る")
        void 一覧_担当TODOが返る() throws Exception {
            setAuth(ownerId);
            mockMvc.perform(get("/api/v1/todos/my"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[*].id", hasItem(personalTodoId.intValue())));
        }

        @Test
        @DisplayName("ガント: 未認証は401")
        void ガント_未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(get("/api/v1/todos/gantt")
                            .param("from", "2020-01-01")
                            .param("to", "2040-12-31"))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("ガント: 他ユーザーのTODOは混入しない")
        void ガント_他人のTODOは混入しない() throws Exception {
            setAuth(attackerId);
            mockMvc.perform(get("/api/v1/todos/gantt")
                            .param("from", "2020-01-01")
                            .param("to", "2040-12-31"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[*].id", not(hasItem(ganttTodoId.intValue()))));
        }

        @Test
        @DisplayName("正常系 ガント: 自分の期間内TODOが返る")
        void ガント_自分のTODOが返る() throws Exception {
            setAuth(ownerId);
            mockMvc.perform(get("/api/v1/todos/gantt")
                            .param("from", "2020-01-01")
                            .param("to", "2040-12-31"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[*].id", hasItem(ganttTodoId.intValue())));
        }

        @Test
        @DisplayName("個人TODO作成: 他ユーザーのプロジェクトを指定すると拒否される")
        void 作成_他人のプロジェクト指定は拒否() throws Exception {
            setAuth(ownerId);
            // 他人のプロジェクトは、不存在の ID と同じ 404（TODO_001）で断る（CMP-261230-1248）
            mockMvc.perform(post("/api/v1/todos")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(java.util.Map.of(
                                    "title", "越境作成TODO", "projectId", attackerProjectId))))
                    .andExpect(status().isNotFound());

            // 認可の本質: 越境先プロジェクト配下に TODO が作られていないこと
            assertThat(todoRepository.findByProjectIdAndDeletedAtIsNullOrderBySortOrderAsc(attackerProjectId))
                    .isEmpty();
        }

        @Test
        @DisplayName("正常系 個人TODO作成: 自分のプロジェクト配下に201で作成できる")
        void 作成_自分のプロジェクトは201() throws Exception {
            setAuth(ownerId);
            mockMvc.perform(post("/api/v1/todos")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(java.util.Map.of(
                                    "title", "自分のTODO", "projectId", personalProjectId))))
                    .andExpect(status().isCreated());
        }

        /**
         * PersonalTodoController#getMyCalendarTodos の自己スコープ性と、ダッシュボード向けの
         * 全スコープ横断・期限日ベース表示契約を固定する。
         */
        @Test
        @DisplayName("マイカレンダー: PERSONAL/TEAM/ORGANIZATIONの自分担当・期限のみTODOを返し、完了・削除・他人担当を除外する")
        void マイカレンダー_自分担当の全スコープTODOのみ返す() throws Exception {
            LocalDate from = LocalDate.of(2030, 1, 1);
            LocalDate to = LocalDate.of(2030, 1, 31);
            Long personalCalendarTodoId = saveAssignedCalendarTodo(
                    TodoScopeType.PERSONAL, ownerId, ownerId, "PERSAUTHZ 個人期限のみ", null,
                    LocalDate.of(2030, 1, 10), TodoStatus.OPEN, null, false);
            Long teamCalendarTodoId = saveAssignedCalendarTodo(
                    TodoScopeType.TEAM, teamId, ownerId, "PERSAUTHZ チーム期間TODO",
                    LocalDate.of(2029, 12, 30), LocalDate.of(2030, 1, 3), TodoStatus.IN_PROGRESS, 701L, false);
            Long orgCalendarTodoId = saveAssignedCalendarTodo(
                    TodoScopeType.ORGANIZATION, orgId, ownerId, "PERSAUTHZ 組織期限TODO", null,
                    LocalDate.of(2030, 1, 31), TodoStatus.OPEN, null, false);
            Long otherAssigneeTodoId = saveAssignedCalendarTodo(
                    TodoScopeType.TEAM, teamId, attackerId, "PERSAUTHZ 他人担当", null,
                    LocalDate.of(2030, 1, 15), TodoStatus.OPEN, null, false);
            Long completedTodoId = saveAssignedCalendarTodo(
                    TodoScopeType.PERSONAL, ownerId, ownerId, "PERSAUTHZ 完了", null,
                    LocalDate.of(2030, 1, 16), TodoStatus.COMPLETED, null, false);
            Long deletedTodoId = saveAssignedCalendarTodo(
                    TodoScopeType.PERSONAL, ownerId, ownerId, "PERSAUTHZ 削除", null,
                    LocalDate.of(2030, 1, 17), TodoStatus.OPEN, null, true);
            Long jointlyAssignedTodoId = saveAssignedCalendarTodo(
                    TodoScopeType.ORGANIZATION, orgId, ownerId, "PERSAUTHZ 共同担当", null,
                    LocalDate.of(2030, 1, 18), TodoStatus.OPEN, null, false);
            assigneeRepository.save(TodoAssigneeEntity.builder()
                    .todoId(jointlyAssignedTodoId)
                    .userId(attackerId)
                    .assignedBy(ownerId)
                    .build());
            Long unassignedTodoId = saveAssignedCalendarTodo(
                    TodoScopeType.TEAM, teamId, ownerId, "PERSAUTHZ 担当解除", null,
                    LocalDate.of(2030, 1, 19), TodoStatus.OPEN, null, false);
            assigneeRepository.delete(assigneeRepository.findByTodoIdAndUserId(unassignedTodoId, ownerId).orElseThrow());
            em.flush();
            em.clear();

            setAuth(ownerId);
            mockMvc.perform(get("/api/v1/todos/my/calendar")
                            .param("from", from.toString())
                            .param("to", to.toString())
                            .param("userId", attackerId.toString()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[*].id", hasItem(personalCalendarTodoId.intValue())))
                    .andExpect(jsonPath("$.data[*].id", hasItem(teamCalendarTodoId.intValue())))
                    .andExpect(jsonPath("$.data[*].id", hasItem(orgCalendarTodoId.intValue())))
                    .andExpect(jsonPath("$.data[?(@.id == " + personalCalendarTodoId + ")].scopeAutoColor")
                            .value(org.hamcrest.Matchers.contains(CalendarLayerAutoColor.resolve("PERSONAL", 0L))))
                    .andExpect(jsonPath("$.data[?(@.id == " + teamCalendarTodoId + ")].scopeAutoColor")
                            .value(org.hamcrest.Matchers.contains(CalendarLayerAutoColor.resolve("TEAM", teamId))))
                    .andExpect(jsonPath("$.data[?(@.id == " + orgCalendarTodoId + ")].scopeAutoColor")
                            .value(org.hamcrest.Matchers.contains(CalendarLayerAutoColor.resolve("ORGANIZATION", orgId))))
                    .andExpect(jsonPath("$.data[*].id", not(hasItem(otherAssigneeTodoId.intValue()))))
                    .andExpect(jsonPath("$.data[*].id", not(hasItem(completedTodoId.intValue()))))
                    .andExpect(jsonPath("$.data[*].id", not(hasItem(deletedTodoId.intValue()))))
                    .andExpect(jsonPath("$.data[*].id", hasItem(jointlyAssignedTodoId.intValue())))
                    .andExpect(jsonPath("$.data[?(@.id == " + jointlyAssignedTodoId + ")]", org.hamcrest.Matchers.hasSize(1)))
                    .andExpect(jsonPath("$.data[*].id", not(hasItem(unassignedTodoId.intValue()))))
                    .andExpect(jsonPath("$.data[?(@.id == " + personalCalendarTodoId + ")].startDate")
                            .value(org.hamcrest.Matchers.contains(org.hamcrest.Matchers.nullValue())))
                    .andExpect(jsonPath("$.data[?(@.id == " + teamCalendarTodoId + ")].linkedScheduleId").value(org.hamcrest.Matchers.contains(701)));
        }

        @Test
        @DisplayName("マイカレンダー: 名称を解決できない所属スコープのTODOにも独立自動色を返す")
        void マイカレンダー_名称欠落スコープでも独立自動色を返す() throws Exception {
            Long orphanTodoId = saveAssignedCalendarTodo(
                    TodoScopeType.TEAM, teamId, ownerId, "PERSAUTHZ 名称欠落TODO", null,
                    LocalDate.of(2030, 1, 15), TodoStatus.OPEN, null, false);
            // 担当者であっても無所属なら取得できない陰性対照。
            assigneeRepository.save(TodoAssigneeEntity.builder()
                    .todoId(orphanTodoId).userId(attackerId).assignedBy(ownerId).build());
            em.flush();
            // 専用Testcontainers DBのBeforeEachで生成したこのteamIdだけを変更し、終了時にrollbackする。
            assertThat(em.createNativeQuery("UPDATE teams SET deleted_at = CURRENT_TIMESTAMP WHERE id = :id")
                    .setParameter("id", teamId).executeUpdate()).isEqualTo(1);
            em.clear();

            setAuth(ownerId);
            mockMvc.perform(get("/api/v1/todos/my/calendar")
                            .param("from", "2030-01-01")
                            .param("to", "2030-01-31"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[?(@.id == " + orphanTodoId + ")].scopeName")
                            .value(org.hamcrest.Matchers.contains(org.hamcrest.Matchers.nullValue())))
                    .andExpect(jsonPath("$.data[?(@.id == " + orphanTodoId + ")].scopeAutoColor")
                            .value(org.hamcrest.Matchers.contains(CalendarLayerAutoColor.resolve("TEAM", teamId))));

            setAuth(attackerId);
            mockMvc.perform(get("/api/v1/todos/my/calendar")
                            .param("from", "2030-01-01")
                            .param("to", "2030-01-31"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[*].id", not(hasItem(orphanTodoId.intValue()))));
        }

        @Test
        @DisplayName("マイカレンダー: 未認証は401")
        void マイカレンダー_未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(get("/api/v1/todos/my/calendar")
                            .param("from", "2030-01-01")
                            .param("to", "2030-01-31"))
                    .andExpect(status().isUnauthorized());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 6. 個人プロジェクト 一覧／作成（自己スコープ）
    // ═════════════════════════════════════════════════════════════════════

    /**
     * UserProjectController#listProjects・UserProjectController#createProject の
     * 自己スコープ性を固定する。
     */
    @Nested
    @DisplayName("6. /users/me/projects（個人プロジェクト一覧・作成）")
    class PersonalProjects {

        @Test
        @DisplayName("一覧: 未認証は401")
        void 一覧_未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(get("/api/v1/users/me/projects"))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("一覧: 他ユーザーの個人プロジェクトは混入しない")
        void 一覧_他人のプロジェクトは混入しない() throws Exception {
            setAuth(attackerId);
            mockMvc.perform(get("/api/v1/users/me/projects"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[*].id", not(hasItem(personalProjectId.intValue()))));
        }

        @Test
        @DisplayName("正常系 一覧: 自分の個人プロジェクトが返る")
        void 一覧_所有者は200() throws Exception {
            setAuth(ownerId);
            mockMvc.perform(get("/api/v1/users/me/projects"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[*].id", hasItem(personalProjectId.intValue())));
        }

        @Test
        @DisplayName("正常系 作成: スコープは認証主体に固定される（他ユーザー分は作られない）")
        void 作成_スコープは認証主体に固定() throws Exception {
            setAuth(attackerId);
            mockMvc.perform(post("/api/v1/users/me/projects")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(java.util.Map.of(
                                    "title", "PERSAUTHZ 攻撃者の新規プロジェクト"))))
                    .andExpect(status().isCreated());

            // owner のスコープには増えていないこと
            assertThat(projectRepository
                    .findByScopeTypeAndScopeIdAndStatusAndVisibilityInAndDeletedAtIsNull(
                            TodoScopeType.PERSONAL, ownerId, ProjectStatus.ACTIVE,
                            java.util.EnumSet.allOf(com.mannschaft.app.todo.ProjectVisibility.class),
                            org.springframework.data.domain.PageRequest.of(0, 50))
                    .getContent())
                    .allSatisfy(p -> assertThat(p.getScopeId()).isEqualTo(ownerId))
                    .noneSatisfy(p -> assertThat(p.getTitle()).isEqualTo("PERSAUTHZ 攻撃者の新規プロジェクト"));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 7. マイページ 集約 EP（所属から解決される自己スコープ）
    // ═════════════════════════════════════════════════════════════════════

    /**
     * MyTeamProjectController#listMyTeamProjects・MyOrgProjectController#listMyOrgProjects の
     * 自己スコープ性を固定する。
     */
    @Nested
    @DisplayName("7. /me/team-projects・/me/org-projects（集約）")
    class MyAggregates {

        @Test
        @DisplayName("チーム集約: 未認証は401")
        void チーム集約_未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(get("/api/v1/me/team-projects"))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("チーム集約: 非所属ユーザーには所属チームのプロジェクトが混入しない")
        void チーム集約_非所属は混入しない() throws Exception {
            setAuth(attackerId);
            mockMvc.perform(get("/api/v1/me/team-projects"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[*].id", not(hasItem(teamProjectId.intValue()))));
        }

        @Test
        @DisplayName("正常系 チーム集約: 所属チームのプロジェクトが返る")
        void チーム集約_所属メンバーは200() throws Exception {
            setAuth(ownerId);
            mockMvc.perform(get("/api/v1/me/team-projects"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[*].id", hasItem(teamProjectId.intValue())));
        }

        @Test
        @DisplayName("組織集約: 未認証は401")
        void 組織集約_未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(get("/api/v1/me/org-projects"))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("正常系 組織集約: 非所属ユーザーは自分の所属分のみ（空）")
        void 組織集約_非所属は空() throws Exception {
            setAuth(attackerId);
            mockMvc.perform(get("/api/v1/me/org-projects"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").isArray());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 8. 個人プロジェクトのマイルストーンゲート EP（所有者本人限定・404秘匿）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("8. /users/me/projects/{projectId} ゲート系（所有者本人限定）")
    class PersonalGates {

        @Test
        @DisplayName("ゲートサマリー: 未認証は401")
        void サマリー_未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(get("/api/v1/users/me/projects/{projectId}/gates", personalProjectId))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("ゲートサマリー: 無関係な他ユーザーが他人のプロジェクトID→404秘匿")
        void サマリー_他ユーザーは404秘匿() throws Exception {
            setAuth(attackerId);
            mockMvc.perform(get("/api/v1/users/me/projects/{projectId}/gates", personalProjectId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("ゲートサマリー: チームプロジェクトIDを個人URLで指定→404秘匿")
        void サマリー_チームプロジェクトIDは404秘匿() throws Exception {
            setAuth(ownerId);
            mockMvc.perform(get("/api/v1/users/me/projects/{projectId}/gates", teamProjectId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("正常系 ゲートサマリー: 所有者は200")
        void サマリー_所有者は200() throws Exception {
            setAuth(ownerId);
            mockMvc.perform(get("/api/v1/users/me/projects/{projectId}/gates", personalProjectId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("完了モード切替: 無関係な他ユーザー→404秘匿")
        void 完了モード_他ユーザーは404秘匿() throws Exception {
            setAuth(attackerId);
            mockMvc.perform(patch("/api/v1/users/me/projects/{projectId}/milestones/{mid}/completion-mode",
                            personalProjectId, 999999L)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"completionMode\":\"MANUAL\"}"))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("強制アンロック: 無関係な他ユーザー→404秘匿")
        void 強制アンロック_他ユーザーは404秘匿() throws Exception {
            setAuth(attackerId);
            mockMvc.perform(patch("/api/v1/users/me/projects/{projectId}/milestones/{mid}/force-unlock",
                            personalProjectId, 999999L)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"reason\":\"越境\"}"))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("ゲート初期化: 無関係な他ユーザー→404秘匿")
        void ゲート初期化_他ユーザーは404秘匿() throws Exception {
            setAuth(attackerId);
            mockMvc.perform(patch("/api/v1/users/me/projects/{projectId}/milestones/{mid}/initialize-gate",
                            personalProjectId, 999999L))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("TODO並び替え: 無関係な他ユーザー→404秘匿")
        void 並び替え_他ユーザーは404秘匿() throws Exception {
            setAuth(attackerId);
            mockMvc.perform(patch("/api/v1/users/me/projects/{projectId}/milestones/{mid}/todos/reorder",
                            personalProjectId, 999999L)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"todoIds\":[1]}"))
                    .andExpect(status().isNotFound());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー（金型 TodoScopeContractIT より写経）
    // ═════════════════════════════════════════════════════════════════════

    private Long savePersonalTodo(Long userId, String title, Long parentId) {
        return todoRepository.save(TodoEntity.builder()
                .scopeType(TodoScopeType.PERSONAL)
                .scopeId(userId)
                .title(title)
                .status(TodoStatus.OPEN)
                .priority(TodoPriority.MEDIUM)
                .sortOrder(0)
                .createdBy(userId)
                .parentId(parentId)
                .depth(parentId == null ? 0 : 1)
                .build()).getId();
    }

    private Long saveAssignedCalendarTodo(TodoScopeType scopeType, Long scopeId, Long assigneeId,
                                          String title, LocalDate startDate, LocalDate dueDate,
                                          TodoStatus status, Long linkedScheduleId, boolean deleted) {
        TodoEntity todo = todoRepository.save(TodoEntity.builder()
                .scopeType(scopeType)
                .scopeId(scopeId)
                .title(title)
                .status(status)
                .priority(TodoPriority.MEDIUM)
                .sortOrder(0)
                .createdBy(ownerId)
                .startDate(startDate)
                .dueDate(dueDate)
                .linkedScheduleId(linkedScheduleId)
                .build());
        if (deleted) {
            todo.softDelete();
            todoRepository.save(todo);
        }
        assigneeRepository.save(TodoAssigneeEntity.builder()
                .todoId(todo.getId())
                .userId(assigneeId)
                .assignedBy(ownerId)
                .build());
        return todo.getId();
    }

    private Long saveProject(TodoScopeType scopeType, Long scopeId, String title, Long createdBy) {
        return projectRepository.save(ProjectEntity.builder()
                .scopeType(scopeType)
                .scopeId(scopeId)
                .title(title)
                .createdBy(createdBy)
                .build()).getId();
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
                                + "VALUES (:email, :emailLookup, 'PERSAUTHZ', 'テスト', 'PERSAUTHZ テスト', 'ACTIVE', "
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

    private Long insertOrganization(String name, String slug) {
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
}
