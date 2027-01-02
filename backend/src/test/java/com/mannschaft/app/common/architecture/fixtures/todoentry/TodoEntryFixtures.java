package com.mannschaft.app.common.architecture.fixtures.todoentry;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.entity.ProjectMilestoneEntity;
import com.mannschaft.app.todo.entity.TodoEntity;
import com.mannschaft.app.todo.policy.ProjectAction;
import com.mannschaft.app.todo.policy.TodoAction;
import com.mannschaft.app.todo.repository.ProjectRepository;
import com.mannschaft.app.todo.repository.TodoRepository;
import com.mannschaft.app.todo.security.ProjectAccessGuard;
import com.mannschaft.app.todo.security.TodoAccessGuard;
import com.mannschaft.app.todo.security.TodoEntry;
import com.mannschaft.app.todo.service.ProjectService;
import com.mannschaft.app.todo.service.TodoService;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.function.Supplier;

/**
 * TODO の入口の番人の自己検査用。正しい書き方と、番人が不合格にすべき崩した書き方を並べる。
 * Controller は抽象クラスにして、試験のアプリ起動時に Bean として拾われないようにする。
 */
public final class TodoEntryFixtures {

    private TodoEntryFixtures() {
    }

    /** 合格: 入口で認可する／Service（ラムダの中を含む）が認可する。 */
    @RestController
    @RequestMapping("/fixtures/todo-entry/compliant")
    public abstract static class CompliantController {
        private final TodoAccessGuard guard;
        private final CompliantService service;

        protected CompliantController(TodoAccessGuard guard, CompliantService service) {
            this.guard = guard;
            this.service = service;
        }

        @GetMapping("/direct")
        public void direct() {
            guard.authorize(TodoAction.VIEW, 1L, TodoEntry.personal(), 1L);
        }

        @GetMapping("/delegated")
        public void delegated() {
            service.edit();
        }
    }

    /** 合格: 認可してから業務処理をする Service。 */
    public static class CompliantService {
        private final TodoAccessGuard guard;

        public CompliantService(TodoAccessGuard guard) {
            this.guard = guard;
        }

        public void edit() {
            Supplier<Object> authorized = () -> guard.authorize(TodoAction.EDIT, 1L, TodoEntry.personal(), 1L);
            authorized.get();
        }
    }

    /** 不合格: 認可を通らない入口と、操作の名前に触れるだけで窓口を呼ばない入口。 */
    @RestController
    @RequestMapping("/fixtures/todo-entry/rogue")
    public abstract static class RogueController {
        private final TodoService todoService;

        protected RogueController(TodoService todoService) {
            this.todoService = todoService;
        }

        @DeleteMapping("/unauthorized")
        public void unauthorized() {
            todoService.deleteTodo(1L);
        }

        @GetMapping("/name-only")
        public String nameOnly() {
            return TodoAction.VIEW.name();
        }
    }

    /** 不合格: 他機能が窓口を通らずに TODO を書き換える／TODO の Repository へ直接届く。 */
    public static class RogueFeature {
        private final TodoService todoService;
        private final TodoRepository todoRepository;

        public RogueFeature(TodoService todoService, TodoRepository todoRepository) {
            this.todoService = todoService;
            this.todoRepository = todoRepository;
        }

        public void write() {
            Runnable delete = () -> todoService.deleteTodo(1L);
            delete.run();
        }

        public void read() {
            todoRepository.findById(1L);
        }
    }

    /** 合格: プロジェクトの操作の名前を窓口に渡す。 */
    @RestController
    @RequestMapping("/fixtures/todo-entry/project-compliant")
    public abstract static class CompliantProjectController {
        private final ProjectAccessGuard guard;
        private final ProjectService projectService;

        protected CompliantProjectController(ProjectAccessGuard guard, ProjectService projectService) {
            this.guard = guard;
            this.projectService = projectService;
        }

        @DeleteMapping("/edit")
        public void edit() {
            guard.authorize(ProjectAction.EDIT, 1L, TodoScopeType.TEAM, 1L, 1L);
            projectService.deleteProject(1L);
        }

        @GetMapping("/list")
        public void list() {
            guard.findViewableScopes(TodoScopeType.TEAM, 1L);
        }
    }

    /** 不合格: 窓口を通らないプロジェクトの入口と、TODO の窓口だけを通るプロジェクトの入口。 */
    @RestController
    @RequestMapping("/fixtures/todo-entry/project-rogue")
    public abstract static class RogueProjectController {
        private final TodoAccessGuard todoGuard;
        private final ProjectService projectService;

        protected RogueProjectController(TodoAccessGuard todoGuard, ProjectService projectService) {
            this.todoGuard = todoGuard;
            this.projectService = projectService;
        }

        @DeleteMapping("/unauthorized")
        public String unauthorized() {
            projectService.deleteProject(1L);
            return ProjectAction.EDIT.name();
        }

        @GetMapping("/wrong-window")
        public void wrongWindow() {
            todoGuard.authorizeScope(TodoAction.VIEW, TodoScopeType.TEAM, 1L, 1L);
            projectService.getProject(1L);
        }
    }

    /** 不合格: 窓口を通らずにプロジェクトを読む他機能。 */
    public static class RogueProjectFeature {
        private final ProjectRepository projectRepository;

        public RogueProjectFeature(ProjectRepository projectRepository) {
            this.projectRepository = projectRepository;
        }

        public Object read() {
            Supplier<Object> title = () -> projectRepository.findByIdAndDeletedAtIsNull(1L);
            return title.get();
        }
    }

    /** {@code read} は合格、{@code leak} は不合格: 窓口を呼ぶクラスに、窓口の無いメソッドを足す。 */
    public static class PartlyRogueProjectFeature {
        private final ProjectAccessGuard guard;
        private final ProjectRepository projectRepository;

        public PartlyRogueProjectFeature(ProjectAccessGuard guard, ProjectRepository projectRepository) {
            this.guard = guard;
            this.projectRepository = projectRepository;
        }

        public Object read() {
            guard.authorize(ProjectAction.VIEW, 1L, TodoScopeType.TEAM, 1L, 1L);
            return load();
        }

        public Object leak() {
            return load();
        }

        private Object load() {
            return projectRepository.findByIdAndDeletedAtIsNull(1L);
        }
    }

    /** 新設: マイルストーンの Entity を扱う Repository（入れ子なので Spring Data は拾わない）。 */
    public interface NewProjectBoardRepository extends Repository<ProjectMilestoneEntity, Long> {
        long countByProjectId(Long projectId);
    }

    /** 新設: Entity に触れず、SQL でマイルストーンの表を読む Repository。 */
    public interface NewNativeProjectRepository extends Repository<TodoEntity, Long> {
        @Query(value = "SELECT COUNT(*) FROM project_milestones", nativeQuery = true)
        long countAllMilestones();
    }

    /** 新設: プロジェクトを読む Service。呼ぶ側にも窓口を求める。 */
    @Service
    public abstract static class NewProjectSummaryService {
        private final ProjectRepository projectRepository;

        protected NewProjectSummaryService(ProjectRepository projectRepository) {
            this.projectRepository = projectRepository;
        }

        public Object summarize() {
            return projectRepository.findByIdAndDeletedAtIsNull(1L);
        }
    }

    /** 不合格: 新設した Service・Repository を窓口なしで使う。 */
    public static class RogueNewProjectDataUser {
        private final NewProjectBoardRepository boardRepository;
        private final NewNativeProjectRepository nativeRepository;
        private final NewProjectSummaryService summaryService;

        public RogueNewProjectDataUser(NewProjectBoardRepository boardRepository,
                                       NewNativeProjectRepository nativeRepository,
                                       NewProjectSummaryService summaryService) {
            this.boardRepository = boardRepository;
            this.nativeRepository = nativeRepository;
            this.summaryService = summaryService;
        }

        public long byEntity() {
            return boardRepository.countByProjectId(1L);
        }

        public long byNativeQuery() {
            return nativeRepository.countAllMilestones();
        }

        public Object byService() {
            return summaryService.summarize();
        }
    }

    /** 不合格: TODO の処理が、窓口を使わず所属・担当者を自前で照合する。 */
    public static class RogueSelfCheck {
        private final ScopeContentAccessGate gate;

        public RogueSelfCheck(ScopeContentAccessGate gate) {
            this.gate = gate;
        }

        public boolean check() {
            return gate.isScopeRegularMemberOrAbove(1L, 1L, "TEAM");
        }
    }

    /** 不合格: プロジェクトは照合するが、親を照合せずに書く。 */
    public static class RogueReferenceWriter {
        private final TodoAccessGuard guard;

        public RogueReferenceWriter(TodoAccessGuard guard) {
            this.guard = guard;
        }

        public TodoEntity build() {
            guard.requireProject(TodoScopeType.TEAM, 1L, 2L);
            return TodoEntity.builder().projectId(2L).parentId(3L).build();
        }
    }
}
