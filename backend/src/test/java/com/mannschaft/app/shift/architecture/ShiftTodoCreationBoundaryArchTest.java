package com.mannschaft.app.shift.architecture;

import com.mannschaft.app.common.architecture.ArchUnitTestTag;
import com.mannschaft.app.common.architecture.ProductionClasses;
import com.mannschaft.app.shift.event.ShiftAssignmentAddedListener;
import com.mannschaft.app.shift.event.ShiftToTaskListener;
import com.mannschaft.app.shift.service.ShiftToTaskService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Transactional;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * CMP-261202-1521 AC-8: シフト公開時の ToDo 作成は、shift ドメインが ToDo の Repository・Entity を参照せず、
 * ToDo ドメインの {@code ShiftSlotTodoCreateService} を呼ぶだけであることを固定する。
 *
 * <h2>なぜ名指しの番人が要るか</h2>
 * <p>横断の番人（D-1 / D-3 / D-3T / D-5）は凍結ストア方式で、<b>凍結済みの行は何度増えても同じ名前なら通る</b>が、
 * 新しい種類の到達（例: 1548 で {@code TodoAssigneeRepository} へ触る）は新規違反として落ちる。一方で、
 * 既存の凍結行（{@code ShiftToTaskService} の {@code TodoRepository} 到達）を取り除くことは番人からは検出できない。
 * 是正後に「二度と戻らない」ことをここで固定する。凍結行が減ることの確認は、出陣後に
 * {@code python backend/scripts/collect_archunit_debt.py} の shift の数値を是正前後で比べる（PR 本文に記録）。</p>
 *
 * <h2>例外なし（CMP-261203-1211 で締めた）</h2>
 * <p>以前は {@code ShiftArchivedTodoCancelService}（アーカイブ時の ToDo 取消）だけを例外にしていた。CMP-261203-1211 で
 * CMP-261203-0909 を取り込み、取消を ToDo ドメインの {@code todo.service.ShiftScheduleTodoArchiveService} へ移したので、
 * shift ドメインから {@code todo.repository}・{@code todo.entity} への依存は例外なしで禁止する。</p>
 */
@Tag(ArchUnitTestTag.ARCHUNIT)
@DisplayName("CMP-261202-1521 shift は ToDo の Repository・Entity を参照せず、TX は ToDo ドメインに閉じる")
class ShiftTodoCreationBoundaryArchTest {

    private static final String TODO_REPOSITORY = "com.mannschaft.app.todo.repository..";
    private static final String TODO_ENTITY = "com.mannschaft.app.todo.entity..";

    @Test
    @DisplayName("ShiftToTaskService / ShiftToTaskListener / ShiftAssignmentAddedListener は ToDo の Repository・Entity に依存しない")
    void 公開時のToDo作成経路はTodoのRepositoryとEntityに依存しない() {
        noClasses()
                .that().haveFullyQualifiedName(ShiftToTaskService.class.getName())
                .or().haveFullyQualifiedName(ShiftToTaskListener.class.getName())
                .or().haveFullyQualifiedName(ShiftAssignmentAddedListener.class.getName())
                .should().dependOnClassesThat().resideInAnyPackage(TODO_REPOSITORY, TODO_ENTITY)
                .allowEmptyShould(false)
                .check(ProductionClasses.get());
    }

    @Test
    @DisplayName("shift ドメインは例外なく ToDo の Repository・Entity に依存しない（CMP-261203-1211）")
    void shiftドメインはTodoのRepositoryとEntityを参照しない() {
        noClasses()
                .that().resideInAPackage("com.mannschaft.app.shift..")
                .should().dependOnClassesThat().resideInAnyPackage(TODO_REPOSITORY, TODO_ENTITY)
                .check(ProductionClasses.get());
    }

    @Test
    @DisplayName("ShiftToTaskService に @Transactional を付けない（TX は ToDo ドメインの作成 Service に閉じる）")
    void ShiftToTaskServiceはTransactionalを持たない() {
        classes()
                .that().haveFullyQualifiedName(ShiftToTaskService.class.getName())
                .should().notBeAnnotatedWith(Transactional.class)
                .allowEmptyShould(false)
                .check(ProductionClasses.get());
        methods()
                .that().areDeclaredIn(ShiftToTaskService.class)
                .should().notBeAnnotatedWith(Transactional.class)
                .allowEmptyShould(false)
                .check(ProductionClasses.get());
    }
}
