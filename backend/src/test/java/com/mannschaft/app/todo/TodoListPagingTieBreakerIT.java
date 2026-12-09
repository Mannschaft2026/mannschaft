package com.mannschaft.app.todo;

import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.todo.dto.TodoResponse;
import com.mannschaft.app.todo.entity.TodoEntity;
import com.mannschaft.app.todo.repository.TodoRepository;
import com.mannschaft.app.todo.service.TodoService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261021-0661: TODO 一覧（チーム・組織）の並び替えキーが同値のとき、ページ間で行が重複・欠落しないこと。
 *
 * <p>発見時の再現: 同一秒に作成された 55 件を 3 ページで取ると、重複を除いて 49 件になった
 * （{@code created_at} が同値で、MySQL の ORDER BY ... LIMIT はタイの順序を保証しないため）。
 * 是正は {@code TodoService#buildSort} の末尾に一意な二次キー {@code id DESC} を付けること。</p>
 *
 * <p>本テストは 55 件の {@code created_at}（と PRIORITY の並びに使う優先度・期限）を同値にそろえ、
 * 既定の新着順と優先度順の両方で 3 ページを取り、全件がちょうど 1 回ずつ・id 降順で現れることを確かめる。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261021-0661: TODO 一覧のページングは同一秒作成の行でも重複・欠落しない")
class TodoListPagingTieBreakerIT extends AbstractMySqlIntegrationTest {

    private static final int ROWS = 55;
    private static final int PAGE_SIZE = 20;
    private static final Long CREATOR_ID = 926_102_106_61L;

    @Autowired
    private TodoService todoService;

    @Autowired
    private TodoRepository todoRepository;

    @PersistenceContext
    private EntityManager em;

    private long scopeIdBase;

    @BeforeEach
    void setUp() {
        MembershipTestHelper.insertActiveUser(em, CREATOR_ID);
        // scope_id は多態参照で FK を持たない。他テストのデータと混ざらない値にする。
        scopeIdBase = 9_000_000_000L + (System.nanoTime() % 1_000_000_000L);
    }

    @ParameterizedTest(name = "{0} / sort={1} / status 指定={2}")
    @CsvSource({
            "TEAM, RECENT, false",
            "TEAM, PRIORITY, false",
            "TEAM, RECENT, true",
            "ORGANIZATION, RECENT, false",
            "ORGANIZATION, PRIORITY, true",
    })
    @DisplayName("同一秒に作成された 55 件を 20 件ずつ 3 ページで取ると、全件がちょうど 1 回ずつ id 降順で現れる")
    void 同一秒作成の行_ページ間で重複も欠落もしない(TodoScopeType scopeType, String sort, boolean filterStatus) {
        long scopeId = scopeIdBase + scopeType.ordinal();
        List<Long> inserted = insertTodosAtSameSecond(scopeType, scopeId);

        List<Long> fetched = new ArrayList<>();
        for (int page = 0; page * PAGE_SIZE < ROWS; page++) {
            PagedResponse<TodoResponse> res = todoService.listTodos(
                    scopeType, scopeId, filterStatus ? TodoStatus.OPEN : null, page, PAGE_SIZE, sort);
            assertThat(res.getMeta().getTotal()).isEqualTo(ROWS);
            res.getData().forEach(t -> fetched.add(t.getId()));
        }

        assertThat(fetched)
                .as("ページをまたいで重複・欠落なく、二次キー id の降順で並ぶこと")
                .hasSize(ROWS)
                .doesNotHaveDuplicates()
                .containsExactlyElementsOf(inserted.stream().sorted(Comparator.reverseOrder()).toList());
    }

    private List<Long> insertTodosAtSameSecond(TodoScopeType scopeType, long scopeId) {
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < ROWS; i++) {
            TodoEntity saved = todoRepository.save(TodoEntity.builder()
                    .scopeType(scopeType)
                    .scopeId(scopeId)
                    .title("CMP-261021-0661 同一秒 " + i)
                    .status(TodoStatus.OPEN)
                    .priority(TodoPriority.MEDIUM)
                    .sortOrder(0)
                    .createdBy(CREATOR_ID)
                    .build());
            ids.add(saved.getId());
        }
        em.flush();
        // CSV 取込などの一括作成を模して、作成日時を同一秒にそろえる（期限は全件 NULL で同値）。
        em.createNativeQuery("UPDATE todos SET created_at = '2026-10-21 06:51:00' "
                        + "WHERE scope_type = :scopeType AND scope_id = :scopeId")
                .setParameter("scopeType", scopeType.name())
                .setParameter("scopeId", scopeId)
                .executeUpdate();
        em.clear();
        return ids;
    }
}
