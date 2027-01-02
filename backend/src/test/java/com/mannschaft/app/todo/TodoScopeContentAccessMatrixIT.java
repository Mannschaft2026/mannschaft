package com.mannschaft.app.todo;

import com.mannschaft.app.todo.entity.ProjectEntity;
import com.mannschaft.app.todo.entity.TodoEntity;
import com.mannschaft.app.todo.repository.ProjectRepository;
import com.mannschaft.app.todo.repository.TodoRepository;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import com.mannschaft.app.support.test.scopecontent.AbstractScopeContentAccessMatrixIT;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentMatrixTable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-D3: TODO・プロジェクト（一覧・詳細・コメント・メモ・引き継ぎ履歴）の閲覧上限 Matrix IT（AC-0159-20）。
 *
 * <p>非公開チーム（MEMBERS_AND_ABOVE）で、権限あり（ADMIN / DEPUTY_ADMIN / MEMBER）は本戦役前どおり、
 * 在籍サポーター（是正前データ）・GUEST・部外者・他チーム・他組織は部外者と同一応答（status・error.code・error.message）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("V-0159-20-1: TODO・プロジェクト（一覧・詳細・コメント・メモ・引き継ぎ履歴）の閲覧上限 Matrix（AC-0159-20）")
class TodoScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private PlatformTransactionManager d3TransactionManager;
    @Autowired private ProjectRepository projectRepository;
    @Autowired private TodoRepository todoRepository;
    private Long projectId;
    private Long todoId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "todo.yaml");
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        LocalDateTime now = LocalDateTime.now();
        // サポーターに見せるのは「公開」のプロジェクトだけ（CMP-261230-1946）。非公開チームで隠れることと、公開チームで
        // 見えることの両方を確かめるため、公開にしておく。「メンバーのみ」は ProjectAccessPolicyMatrixIT が見る
        projectId = projectRepository.save(ProjectEntity.builder().scopeType(TodoScopeType.TEAM).scopeId(fx.teamId)
                .title("PRD3 プロジェクト").description("PR-D3（権限なしに見せてはならない）").status(ProjectStatus.ACTIVE)
                .progressRate(BigDecimal.ZERO).totalTodos((short) 1).completedTodos((short) 0)
                .visibility(ProjectVisibility.PUBLIC).createdBy(fx.user(ScopeContentFixture.Actor.ADMIN))
                .createdAt(now).updatedAt(now).build()).getId();
        todoId = todoRepository.save(TodoEntity.builder().scopeType(TodoScopeType.TEAM).scopeId(fx.teamId)
                .projectId(projectId).title("PRD3 TODO").description("PR-D3 本文（権限なしに見せてはならない）")
                .status(TodoStatus.OPEN).priority(TodoPriority.MEDIUM).sortOrder(0)
                .createdBy(fx.user(ScopeContentFixture.Actor.ADMIN)).createdAt(now).updatedAt(now).build()).getId();
        // R-todo-8（本人の個人メモ）の許可側・公開チーム回帰が 404 TODO_060 にならないよう、閲覧者ごとに本人のメモを置く
        for (ScopeContentFixture.Actor actor : new ScopeContentFixture.Actor[]{ScopeContentFixture.Actor.ADMIN,
                ScopeContentFixture.Actor.DEPUTY_ADMIN, ScopeContentFixture.Actor.MEMBER, ScopeContentFixture.Actor.SUPPORTER}) {
            em.createNativeQuery("INSERT INTO todo_personal_memos (todo_id, user_id, body, created_at, updated_at)"
                            + " VALUES (:todo, :user, :memo, :now, :now)")
                    .setParameter("todo", todoId).setParameter("user", fx.user(actor))
                    .setParameter("memo", "PRD3 本人メモ（権限なしに見せてはならない）").setParameter("now", now).executeUpdate();
        }
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@project" -> String.valueOf(projectId);
            case "@todo" -> String.valueOf(todoId);
            default -> super.resolveParam(name, value);
        };
    }

    @AfterEach
    void deleteD3Rows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(d3TransactionManager).executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM todo_personal_memos WHERE todo_id = :id").setParameter("id", todoId).executeUpdate();
            em.createNativeQuery("DELETE FROM todo_assignees WHERE todo_id = :id").setParameter("id", todoId).executeUpdate();
            em.createNativeQuery("DELETE FROM todos WHERE scope_type = 'TEAM' AND scope_id = :id").setParameter("id", fixture.teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM projects WHERE scope_type = 'TEAM' AND scope_id = :id").setParameter("id", fixture.teamId).executeUpdate();
        });
    }

    @Test
    @DisplayName("V-0159-20-1: TODO・プロジェクト（一覧・詳細・コメント・メモ・引き継ぎ履歴）の全読み取り経路（経路台帳 R-todo-1〜R-todo-14）が Matrix 表に載っている")
    void 表に全読み取り経路が載っている() {
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids())
                .containsExactlyInAnyOrderElementsOf(Set.of("R-todo-1", "R-todo-2", "R-todo-3", "R-todo-4", "R-todo-5", "R-todo-6", "R-todo-7", "R-todo-8", "R-todo-9", "R-todo-10", "R-todo-11", "R-todo-12", "R-todo-13", "R-todo-14"));
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）の在籍サポーター: 公開のプロジェクトは見え、TODO は部外者と同一応答")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    /**
     * TODO は公開チームでもサポーターに見せない（CMP-261230-1248 判断2）。プロジェクトとゲートは「公開」のものだけを
     * サポーターに見せる（CMP-261230-1946）。この表の準備データは「公開」なので、ここには載せない（「メンバーのみ」は
     * {@code ProjectAccessPolicyMatrixIT} が見る）。ラベルの定義は対象外。
     */
    @Override
    protected boolean deniesSupporterEvenInPublicTeam(ScopeContentMatrixTable.Route route) {
        return Set.of("R-todo-4", "R-todo-6", "R-todo-7", "R-todo-8", "R-todo-9", "R-todo-10", "R-todo-11", "R-todo-12",
                "R-todo-13").contains(route.id());
    }
}
