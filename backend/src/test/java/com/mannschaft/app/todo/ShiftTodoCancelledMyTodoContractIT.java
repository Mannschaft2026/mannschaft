package com.mannschaft.app.todo;

import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.todo.entity.TodoAssigneeEntity;
import com.mannschaft.app.todo.entity.TodoEntity;
import com.mannschaft.app.todo.repository.TodoAssigneeRepository;
import com.mannschaft.app.todo.repository.TodoRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261202-1548 アリシゼーション ALZ-1 是正 — 取り消し済み（CANCELLED）のシフト ToDo の見え方と操作の契約テスト。
 *
 * <p>シフト ToDo は割当解除の後始末・シフト表のアーカイブでシステムが CANCELLED にする。CANCELLED は
 * {@code TodoStatusBucket} に属さず、FE のステータス選択（ラベル）からは選べない「システム専用」の状態であるため:</p>
 * <ul>
 *   <li>マイ TODO 一覧（{@code GET /api/v1/todos/my}）は CANCELLED を返さない（ダッシュボード・マイカレンダーと同じく
 *       取り消し済みを出さない。COMPLETED は従来どおり返す）。</li>
 *   <li>CANCELLED のシフト ToDo（{@code linked_shift_slot_id} あり）は、本人でも状態変更（status / toggle）と
 *       復元（restore）ができない（409 {@code TODO_090}）。削除はマイ TODO から片付ける手段として許す。</li>
 *   <li>CANCELLED のシフト ToDo は内容の更新（PUT / PATCH：タイトル・期限など）も 409 {@code TODO_090}（状態は変わらないが、
 *       システムが取り消した記録を本人が書き換えられるのは不整合）。</li>
 *   <li>境界: シフトに紐づかない ToDo の状態変更・内容更新は従来どおり行える。</li>
 * </ul>
 *
 * <p>金型: {@code TodoPersonalScopeContractIT}（実 MySQL + 手動 SecurityContext）。
 * {@code @TestPropertySource} / {@code @MockitoBean} / {@code @MockitoSpyBean} は使わない。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261202-1548 ALZ-1: 取り消し済みシフトToDoのマイTODO表示と本人操作（実DB）")
class ShiftTodoCancelledMyTodoContractIT extends AbstractMySqlIntegrationTest {

    /** 枠 ID（todos.linked_shift_slot_id はドメイン越境のため FK を持たない。値の一意性だけ確保する）。 */
    private static final long SLOT_ID_BASE = 9_261_202_000L;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private TodoRepository todoRepository;
    @Autowired
    private TodoAssigneeRepository assigneeRepository;
    @PersistenceContext
    private EntityManager em;

    private Long userId;
    private Long openShiftTodoId;
    private Long completedShiftTodoId;
    private Long cancelledShiftTodoId;
    private Long openManualTodoId;
    private Long cancelledManualTodoId;

    @BeforeEach
    void setUp() {
        userId = insertUser("alz1-" + Long.toString(System.nanoTime(), 36) + "@example.com");
        openShiftTodoId = saveAssigned("ALZ1 未完了のシフトToDo", TodoStatus.OPEN, SLOT_ID_BASE + 1);
        completedShiftTodoId = saveAssigned("ALZ1 完了済みのシフトToDo", TodoStatus.COMPLETED, SLOT_ID_BASE + 2);
        cancelledShiftTodoId = saveAssigned("ALZ1 取り消し済みのシフトToDo", TodoStatus.CANCELLED, SLOT_ID_BASE + 3);
        openManualTodoId = saveAssigned("ALZ1 手動の未完了ToDo", TodoStatus.OPEN, null);
        cancelledManualTodoId = saveAssigned("ALZ1 手動のCANCELLED ToDo", TodoStatus.CANCELLED, null);
        em.flush();
        em.clear();
        setAuth(userId);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("マイTODO一覧は CANCELLED を返さず、未完了と完了済みは返す")
    void マイTODO一覧はCANCELLEDを返さない() throws Exception {
        mockMvc.perform(get("/api/v1/todos/my"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].id").value(hasItems(
                        openShiftTodoId.intValue(), completedShiftTodoId.intValue(), openManualTodoId.intValue())))
                .andExpect(jsonPath("$.data[*].id").value(not(hasItem(cancelledShiftTodoId.intValue()))))
                .andExpect(jsonPath("$.data[*].id").value(not(hasItem(cancelledManualTodoId.intValue()))));
    }

    @Test
    @DisplayName("取り消し済みシフトToDoの詳細は URL 直打ちで取得でき、状態は CANCELLED")
    void 詳細はCANCELLEDとして取得できる() throws Exception {
        mockMvc.perform(get("/api/v1/todos/{id}", cancelledShiftTodoId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CANCELLED"));
    }

    @Test
    @DisplayName("取り消し済みシフトToDoの完了トグルは 409 TODO_090 で拒否し、状態は変わらない")
    void 完了トグルは409() throws Exception {
        mockMvc.perform(patch("/api/v1/todos/{id}/toggle", cancelledShiftTodoId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"completed\":false}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("TODO_090"));
        mockMvc.perform(patch("/api/v1/todos/{id}/toggle", cancelledShiftTodoId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"completed\":true}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("TODO_090"));
        assertStatus(cancelledShiftTodoId, TodoStatus.CANCELLED);
    }

    @Test
    @DisplayName("取り消し済みシフトToDoのステータス変更（status 直指定・ラベル指定）は 409 TODO_090")
    void ステータス変更は409() throws Exception {
        mockMvc.perform(patch("/api/v1/todos/{id}/status", cancelledShiftTodoId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"OPEN\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("TODO_090"));
        // ラベルの存在確認より先に拒否する（実在しないラベル ID でも 404 ではなく 409）。
        mockMvc.perform(patch("/api/v1/todos/{id}/status", cancelledShiftTodoId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"statusLabelId\":999999999}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("TODO_090"));
        assertStatus(cancelledShiftTodoId, TodoStatus.CANCELLED);
    }

    @Test
    @DisplayName("取り消し済みシフトToDoは削除でき、削除後の復元は 409 TODO_090 で拒否する")
    void 削除は許し復元は409() throws Exception {
        mockMvc.perform(delete("/api/v1/todos/{id}", cancelledShiftTodoId))
                .andExpect(status().isNoContent());

        mockMvc.perform(post("/api/v1/todos/{id}/restore", cancelledShiftTodoId))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("TODO_090"));

        em.flush();
        em.clear();
        TodoEntity reloaded = todoRepository.findById(cancelledShiftTodoId).orElseThrow();
        assertThat(reloaded.getDeletedAt()).as("復元は拒否され、論理削除のまま").isNotNull();
        assertThat(reloaded.getStatus()).isEqualTo(TodoStatus.CANCELLED);
    }

    @Test
    @DisplayName("境界: 未完了のシフトToDo・シフトに紐づかないToDoは従来どおり状態変更できる")
    void 取り消し済みシフトToDo以外は従来どおり() throws Exception {
        mockMvc.perform(patch("/api/v1/todos/{id}/toggle", openShiftTodoId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"completed\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("COMPLETED"));
        mockMvc.perform(patch("/api/v1/todos/{id}/toggle", cancelledManualTodoId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"completed\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("OPEN"));
    }

    @Test
    @DisplayName("取り消し済みシフトToDoの内容更新（PUT）は 409 TODO_090 で拒否し、DB の内容は変わらない")
    void 内容更新PUTは409() throws Exception {
        mockMvc.perform(put("/api/v1/todos/{id}", cancelledShiftTodoId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"書き換え\",\"dueDate\":\"2030-01-01\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("TODO_090"));
        assertUnchanged(cancelledShiftTodoId, "ALZ1 取り消し済みのシフトToDo");
    }

    @Test
    @DisplayName("取り消し済みシフトToDoの部分更新（PATCH 期限）は 409 TODO_090 で拒否し、DB の内容は変わらない")
    void 部分更新PATCHは409() throws Exception {
        mockMvc.perform(patch("/api/v1/todos/{id}", cancelledShiftTodoId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"dueDate\":\"2030-01-01\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("TODO_090"));
        assertUnchanged(cancelledShiftTodoId, "ALZ1 取り消し済みのシフトToDo");
    }

    @Test
    @DisplayName("境界: 未完了のシフトToDo・シフトに紐づかないToDoは従来どおり内容更新できる")
    void 取り消し済みシフトToDo以外は内容更新できる() throws Exception {
        mockMvc.perform(put("/api/v1/todos/{id}", openShiftTodoId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"未完了を更新\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.title").value("未完了を更新"));
        mockMvc.perform(put("/api/v1/todos/{id}", cancelledManualTodoId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"手動を更新\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.title").value("手動を更新"));
        mockMvc.perform(patch("/api/v1/todos/{id}", openShiftTodoId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"dueDate\":\"2030-01-01\"}"))
                .andExpect(status().isOk());
    }

    // ── helpers ───────────────────────────────────────────────────────────

    private void assertUnchanged(Long todoId, String expectedTitle) {
        em.flush();
        em.clear();
        TodoEntity reloaded = todoRepository.findById(todoId).orElseThrow();
        assertThat(reloaded.getTitle()).isEqualTo(expectedTitle);
        assertThat(reloaded.getDueDate()).isNull();
    }

    private void assertStatus(Long todoId, TodoStatus expected) {
        em.flush();
        em.clear();
        assertThat(todoRepository.findById(todoId).orElseThrow().getStatus()).isEqualTo(expected);
    }

    private Long saveAssigned(String title, TodoStatus status, Long linkedShiftSlotId) {
        Long id = todoRepository.save(TodoEntity.builder()
                .scopeType(TodoScopeType.PERSONAL)
                .scopeId(userId)
                .title(title)
                .status(status)
                .priority(TodoPriority.MEDIUM)
                .sortOrder(0)
                .createdBy(userId)
                .linkedShiftSlotId(linkedShiftSlotId)
                .build()).getId();
        assigneeRepository.save(TodoAssigneeEntity.builder()
                .todoId(id)
                .userId(userId)
                .assignedBy(userId)
                .build());
        return id;
    }

    private void setAuth(Long uid) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(uid.toString(), null, List.of()));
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
                                + "VALUES (:email, :emailLookup, 'ALZ1', 'テスト', 'ALZ1 テスト', 'ACTIVE', "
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
