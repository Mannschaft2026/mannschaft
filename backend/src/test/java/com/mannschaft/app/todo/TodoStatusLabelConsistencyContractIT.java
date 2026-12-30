package com.mannschaft.app.todo;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.todo.entity.TodoAssigneeEntity;
import com.mannschaft.app.todo.entity.TodoEntity;
import com.mannschaft.app.todo.entity.TodoStatusLabelEntity;
import com.mannschaft.app.todo.repository.TodoAssigneeRepository;
import com.mannschaft.app.todo.repository.TodoRepository;
import com.mannschaft.app.todo.repository.TodoStatusLabelRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.cache.CacheManager;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * status だけを変えたときの、ステータスラベル（札）との整合の契約テスト（CMP-261227-0056 AC-16・F02.3.1 §5.1）。
 *
 * <p>固定する保証: status のみの変更（PATCH status・個人の toggle・一括変更）のあとに再取得すると、
 * 現ラベルのバケットが新しい status と食い違う TODO は SYSTEM 既定の札になり、同じバケットの独自ラベルは保持される。</p>
 *
 * <p>金型: {@link TodoStatusLabelScopeContractIT}（seed 列・ヘルパーは写経）。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("TODO の status のみの変更とステータスラベルの整合（実DB）")
class TodoStatusLabelConsistencyContractIT extends AbstractMySqlIntegrationTest {

    private static final String REVIEW = "レビュー中";
    private static final String ACCEPTED = "検収済み";
    private static final String BACKLOG = "積み残し";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private TodoRepository todoRepository;
    @Autowired
    private TodoAssigneeRepository assigneeRepository;
    @Autowired
    private TodoStatusLabelRepository labelRepository;
    @Autowired
    private CacheManager cacheManager;
    @PersistenceContext
    private EntityManager em;

    @Autowired private PlatformTransactionManager fixtureTransactionManager;
    private TeamOrgFixtureHelper.CommittedTeam committedTeam;
    private String orgSlug;

    private Long userId;
    private Long teamId;
    private Long orgId;
    private String teamPath;
    private String orgPath;

    @BeforeEach
    void setUp() {
        String uniq = Long.toString(System.nanoTime(), 36);
        committedTeam = TeamOrgFixtureHelper.commitTeam(fixtureTransactionManager, em, "LABELSYNC チーム");
        teamId = committedTeam.id();
        orgSlug = "lso-" + uniq;
        TransactionTemplate fixtureTx = new TransactionTemplate(fixtureTransactionManager);
        fixtureTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        orgId = fixtureTx.execute(status -> TeamOrgFixtureHelper.insertOrganization(em, "LABELSYNC 組織", orgSlug));
        teamPath = "/api/v1/teams/" + committedTeam.slug() + "/todos";
        orgPath = "/api/v1/organizations/" + orgId + "/todos";
        userId = insertUser("labelsync-member@example.com");
        MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, userId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        // IT のスキーマは Hibernate 生成（Flyway 無効）で V19.009 の seed が無いため、SYSTEM 既定ラベルを自前で入れる。
        if (labelRepository.findAllSystemDefaults().isEmpty()) {
            saveSystemLabel("未着手", TodoStatusBucket.OPEN, 0);
            saveSystemLabel("着手中", TodoStatusBucket.IN_PROGRESS, 1);
            saveSystemLabel("完了", TodoStatusBucket.COMPLETED, 2);
        }
        em.flush();
        // 共有コンテキストのキャッシュを、今回のトランザクション内で用意したラベルから読み直す。
        clearSystemDefaultLabelCache();
        setAuth(userId);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        clearSystemDefaultLabelCache();
        if (committedTeam != null) {
            committedTeam.rollbackAndDelete(fixtureTransactionManager, em);
        }
        if (orgId != null) {
            new TransactionTemplate(fixtureTransactionManager).executeWithoutResult(status -> {
                assertThat(em.createNativeQuery("SELECT id FROM organizations WHERE id=:id AND slug=:slug")
                        .setParameter("id", orgId).setParameter("slug", orgSlug).getResultList()).hasSize(1);
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, "ORGANIZATION", orgId);
                em.createNativeQuery("DELETE FROM organizations WHERE id=:id AND slug=:slug")
                        .setParameter("id", orgId).setParameter("slug", orgSlug).executeUpdate();
            });
        }
    }

    private void clearSystemDefaultLabelCache() {
        Objects.requireNonNull(cacheManager.getCache("systemDefaultLabels")).clear();
    }

    @Test
    @DisplayName("PATCH status（チーム）: 食い違うと SYSTEM 既定、独自ラベル→完了→解除で「未着手」")
    void patchStatus_チーム_食い違うとSYSTEM既定() throws Exception {
        Long id = newTodo(TodoScopeType.TEAM, teamId, REVIEW, TodoStatusBucket.IN_PROGRESS);
        expectLabel(teamPath, id, "IN_PROGRESS", REVIEW);

        patchStatus(teamPath, id, "COMPLETED");
        expectLabel(teamPath, id, "COMPLETED", "完了");

        patchStatus(teamPath, id, "OPEN");
        expectLabel(teamPath, id, "OPEN", "未着手");
    }

    @Test
    @DisplayName("PATCH status（組織）: 食い違うと SYSTEM 既定、同じバケットの独自ラベルは保持")
    void patchStatus_組織_食い違いと保持() throws Exception {
        Long mismatched = newTodo(TodoScopeType.ORGANIZATION, orgId, BACKLOG, TodoStatusBucket.OPEN);
        Long matched = newTodo(TodoScopeType.ORGANIZATION, orgId, ACCEPTED, TodoStatusBucket.COMPLETED);

        patchStatus(orgPath, mismatched, "IN_PROGRESS");
        patchStatus(orgPath, matched, "COMPLETED");

        expectLabel(orgPath, mismatched, "IN_PROGRESS", "着手中");
        expectLabel(orgPath, matched, "COMPLETED", ACCEPTED);
    }

    @Test
    @DisplayName("PATCH status: SYSTEM ラベルを明示した TODO（看板で動かしたもの）も、完了にすると「完了」になる")
    void patchStatus_SYSTEMラベルも食い違えば外れる() throws Exception {
        Long id = newTodo(TodoScopeType.TEAM, teamId, REVIEW, TodoStatusBucket.IN_PROGRESS);
        Long systemInProgress = labelRepository.findAllSystemDefaults().stream()
                .filter(l -> l.getBucket() == TodoStatusBucket.IN_PROGRESS).findFirst().orElseThrow().getId();
        mockMvc.perform(patch(teamPath + "/" + id + "/status").contentType(MediaType.APPLICATION_JSON)
                .content(json(Map.of("statusLabelId", systemInProgress)))).andExpect(status().isOk());
        expectLabel(teamPath, id, "IN_PROGRESS", "着手中");

        patchStatus(teamPath, id, "COMPLETED");

        expectLabel(teamPath, id, "COMPLETED", "完了");
    }

    @Test
    @DisplayName("個人の toggle: 独自ラベル→完了→解除で「未着手」。一覧（/my）の札も同じ")
    void toggle_個人_食い違うとSYSTEM既定() throws Exception {
        Long id = newTodo(TodoScopeType.PERSONAL, userId, REVIEW, TodoStatusBucket.IN_PROGRESS);

        toggle(id, true);
        expectLabel("/api/v1/todos", id, "COMPLETED", "完了");
        expectMyListLabel(id, "完了");

        toggle(id, false);
        expectLabel("/api/v1/todos", id, "OPEN", "未着手");
        expectMyListLabel(id, "未着手");
    }

    @Test
    @DisplayName("個人の toggle: 同じバケットの独自ラベルは保持する")
    void toggle_個人_同じバケットは保持() throws Exception {
        Long id = newTodo(TodoScopeType.PERSONAL, userId, BACKLOG, TodoStatusBucket.OPEN);

        toggle(id, false);

        expectLabel("/api/v1/todos", id, "OPEN", BACKLOG);
    }

    @Test
    @DisplayName("一括変更（チーム・組織）: 食い違う TODO だけ SYSTEM 既定になり、同じバケットの独自ラベルとラベル無しは変わらない")
    void bulkStatus_食い違うものだけSYSTEM既定() throws Exception {
        verifyBulk(teamPath, TodoScopeType.TEAM, teamId);
        verifyBulk(orgPath, TodoScopeType.ORGANIZATION, orgId);
    }

    private void saveSystemLabel(String name, TodoStatusBucket bucket, int sortOrder) {
        labelRepository.save(TodoStatusLabelEntity.builder()
                .scopeType(TodoStatusLabelScope.SYSTEM).name(name).bucket(bucket)
                .sortOrder(sortOrder).isSystemDefault(true).build());
    }

    private void verifyBulk(String path, TodoScopeType scopeType, Long scopeId) throws Exception {
        Long mismatched = newTodo(scopeType, scopeId, REVIEW, TodoStatusBucket.IN_PROGRESS);
        Long matched = newTodo(scopeType, scopeId, ACCEPTED, TodoStatusBucket.COMPLETED);
        Long unlabeled = newTodo(scopeType, scopeId, null, TodoStatusBucket.OPEN);

        mockMvc.perform(patch(path + "/bulk-status").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("todoIds", List.of(mismatched, matched, unlabeled),
                                "status", "COMPLETED"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(3));

        expectLabel(path, mismatched, "COMPLETED", "完了");
        expectLabel(path, matched, "COMPLETED", ACCEPTED);
        expectLabel(path, unlabeled, "COMPLETED", "完了");
    }

    private void patchStatus(String path, Long id, String newStatus) throws Exception {
        mockMvc.perform(patch(path + "/" + id + "/status").contentType(MediaType.APPLICATION_JSON)
                .content(json(Map.of("status", newStatus)))).andExpect(status().isOk());
    }

    private void toggle(Long id, boolean completed) throws Exception {
        mockMvc.perform(patch("/api/v1/todos/" + id + "/toggle").contentType(MediaType.APPLICATION_JSON)
                .content(json(Map.of("completed", completed)))).andExpect(status().isOk());
    }

    /** DB から読み直した応答の status と札を確かめる。 */
    private void expectLabel(String path, Long id, String expectedStatus, String expectedLabel) throws Exception {
        em.flush();
        em.clear();
        mockMvc.perform(get(path + "/" + id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value(expectedStatus))
                .andExpect(jsonPath("$.data.statusLabel.name").value(expectedLabel))
                .andExpect(jsonPath("$.data.statusLabel.bucket").value(expectedStatus));
    }

    private void expectMyListLabel(Long id, String expectedLabel) throws Exception {
        mockMvc.perform(get("/api/v1/todos/my"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id == " + id + ")].statusLabel.name").value(expectedLabel));
    }

    /** 独自ラベル（labelName が NULL ならラベル無し）を付け、status をバケットに合わせた TODO を作る。 */
    private Long newTodo(TodoScopeType scopeType, Long scopeId, String labelName, TodoStatusBucket bucket) {
        Long labelId = labelName == null ? null : labelRepository.save(TodoStatusLabelEntity.builder()
                .scopeType(TodoStatusLabelScope.valueOf(scopeType.name()))
                .scopeId(scopeId).name(labelName).bucket(bucket).color("#123456")
                .sortOrder(1).isSystemDefault(false).createdBy(userId).build()).getId();
        Long id = todoRepository.save(TodoEntity.builder()
                .scopeType(scopeType).scopeId(scopeId).title("LABELSYNC TODO")
                .status(bucket.toTodoStatus()).statusLabelId(labelId)
                .priority(TodoPriority.MEDIUM).sortOrder(0).createdBy(userId).build()).getId();
        assigneeRepository.save(TodoAssigneeEntity.builder()
                .todoId(id).userId(userId).assignedBy(userId).build());
        return id;
    }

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
                                + "VALUES (:email, :emailLookup, 'LABELSYNC', 'テスト', 'LABELSYNC テスト', 'ACTIVE', "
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

}
