package com.mannschaft.app.common.architecture.fixtures.todoentry;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.entity.TodoEntity;
import com.mannschaft.app.todo.policy.TodoAction;
import com.mannschaft.app.todo.repository.TodoRepository;
import com.mannschaft.app.todo.security.TodoAccessGuard;
import com.mannschaft.app.todo.security.TodoEntry;
import com.mannschaft.app.todo.service.TodoService;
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
