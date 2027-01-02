package com.mannschaft.app.todo.service;

import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** チーム・組織に属するプロジェクト書き込みの共通ロックと業務トランザクション境界。 */
@Service
@RequiredArgsConstructor
public class ProjectWriteTransaction {

    private final TodoService todos;

    @Transactional
    public <T> T write(TodoMutationScope scope, Supplier<T> mutation) {
        todos.lockMutationScope(scope);
        return mutation.get();
    }

    @Transactional
    public void run(TodoMutationScope scope, Runnable mutation) {
        todos.lockMutationScope(scope);
        mutation.run();
    }
}
