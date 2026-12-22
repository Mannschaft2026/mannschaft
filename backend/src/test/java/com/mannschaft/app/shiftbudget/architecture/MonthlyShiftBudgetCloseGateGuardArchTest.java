package com.mannschaft.app.shiftbudget.architecture;

import com.mannschaft.app.common.architecture.ArchUnitTestTag;
import com.mannschaft.app.common.architecture.ProductionClasses;
import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 番人: 月次締めの入口と判定順（CMP-261021-0657 の AC-2 を CMP-260909-2152 α の締め期間で引き継ぐ・凍結なし）。
 *
 * <p>0657 は入口を {@code MonthlyShiftBudgetCloseGate} に限っていた。α では締めの本体を段取り役
 * {@code MonthlyShiftBudgetCloseCoordinator} が持ち、手動締め（API #11）は Facade、日次締めはバッチジョブが入口になる。
 * 未終了の期間を締めない判定（409 SHIFT_BUDGET_032）は段取り役の締め経路（対象の選定と期間行の確定）にあるので、
 * 新しい入口がその経路や判定順を素通りしないよう、次を本番人で固定する。</p>
 * <ul>
 *   <li>段取り役の手動入口 {@code close} を呼べるのは Facade だけ。バッチ入口 {@code closeAll}／{@code closeFromBatch} を
 *       呼べるのはバッチジョブだけ。</li>
 *   <li>締めの段（Prepare／Commit／Abort）と期間行の確定（終了の再検証）を呼べるのは段取り役だけ。</li>
 *   <li>Facade は 機能フラグ → 権限（BUDGET_ADMIN）→ 段取り役（期間判定）の順に呼ぶ。</li>
 *   <li>段取り役で3段締め（closeOne）を呼ぶメソッドは、その前に期間行の確定（ensureFixed）を呼ぶ。</li>
 * </ul>
 */
@DisplayName("CMP-261021-0657 月次締めの入口と判定順の番人（α の締め期間・凍結なし）")
@Tag(ArchUnitTestTag.ARCHUNIT)
class MonthlyShiftBudgetCloseGateGuardArchTest {

    private static final String SB = "com.mannschaft.app.shiftbudget.";
    private static final String COORDINATOR = SB + "service.MonthlyShiftBudgetCloseCoordinator";
    private static final String FACADE = SB + "service.MonthlyShiftBudgetCloseFacade";
    private static final String BATCH_JOB = SB + "batch.MonthlyShiftBudgetCloseBatchJob";
    private static final String STAGE = SB + "service.ShiftBudgetCloseStageService";
    private static final String RESOLVER = SB + "service.ShiftBudgetClosePeriodResolver";
    private static final String FEATURE = SB + "ShiftBudgetFeatureService";
    private static final String POLICY = SB + "service.ShiftBudgetScopeAccessPolicy";

    /** 対象メソッド（所有クラス → メソッド名）と、それを呼んでよい本番クラス。 */
    private static final Map<String, Map<Set<String>, Set<String>>> ALLOWED = Map.of(
            COORDINATOR, Map.of(
                    Set.of("close"), Set.of(FACADE),
                    Set.of("closeAll", "closeFromBatch"), Set.of(BATCH_JOB)),
            STAGE, Map.of(Set.of("prepare", "commit", "abort"), Set.of(COORDINATOR)),
            RESOLVER, Map.of(Set.of("ensureFixed"), Set.of(COORDINATOR)));

    private final JavaClasses classes = ProductionClasses.get();

    @Test
    @DisplayName("締めの入口・段・期間行の確定は、決められたクラスからだけ呼ばれる（判定を素通りする入口が無い）")
    void 締めの入口は限られる() {
        List<String> violations = new ArrayList<>();
        for (JavaClass clazz : classes) {
            accesses(clazz).forEach(access -> {
                Map<Set<String>, Set<String>> byOwner = ALLOWED.get(access.getTargetOwner().getName());
                if (byOwner == null) {
                    return;
                }
                byOwner.forEach((methods, allowedOrigins) -> {
                    if (methods.contains(access.getTarget().getName())
                            && !allowedOrigins.contains(access.getOriginOwner().getName())) {
                        violations.add(access.getDescription());
                    }
                });
            });
        }
        assertThat(violations)
                .as("未終了の期間の判定（409 SHIFT_BUDGET_032）を素通りする締めの入口がある")
                .isEmpty();
    }

    @Test
    @DisplayName("入口は締めを実際に呼んでいる（空虚な緑の防止）: Facade → close、バッチジョブ → closeAll")
    void 入口は締めを呼ぶ() {
        assertThat(callsTo(classes.get(FACADE), COORDINATOR)).contains("close");
        assertThat(callsTo(classes.get(BATCH_JOB), COORDINATOR)).contains("closeAll");
    }

    @Test
    @DisplayName("Facade.close は 機能フラグ（requireEnabled）→ 権限（requireBudgetAdmin）→ 段取り役 close の順に呼ぶ")
    void Facadeの判定順() {
        JavaMethod close = method(classes.get(FACADE), "close");
        int feature = firstLine(close, FEATURE, "requireEnabled").orElseThrow(
                () -> new AssertionError("Facade.close が機能フラグを判定していない"));
        int policy = firstLine(close, POLICY, "requireBudgetAdmin").orElseThrow(
                () -> new AssertionError("Facade.close が権限を判定していない"));
        int coordinator = firstLine(close, COORDINATOR, "close").orElseThrow(
                () -> new AssertionError("Facade.close が段取り役を呼んでいない"));
        assertThat(feature).as("機能フラグは権限より先").isLessThan(policy);
        assertThat(policy).as("権限は期間判定（段取り役）より先").isLessThan(coordinator);
    }

    @Test
    @DisplayName("段取り役のバッチ入口は機能フラグ（isEnabled）を見てから締める")
    void バッチ入口は機能フラグを見る() {
        JavaClass coordinator = classes.get(COORDINATOR);
        for (String name : List.of("closeAll", "closeFromBatch")) {
            assertThat(firstLine(method(coordinator, name), FEATURE, "isEnabled"))
                    .as("%s は機能フラグを判定する", name).isPresent();
        }
    }

    @Test
    @DisplayName("段取り役で3段締め（closeOne）を呼ぶメソッドは、その前に期間行の確定（ensureFixed・終了の再検証）を呼ぶ")
    void 締めの前に期間を確定する() {
        JavaClass coordinator = classes.get(COORDINATOR);
        List<String> callers = new ArrayList<>();
        for (JavaMethod m : coordinator.getMethods()) {
            OptionalInt closeOne = firstLine(m, COORDINATOR, "closeOne");
            if (closeOne.isEmpty()) {
                continue;
            }
            callers.add(m.getName());
            OptionalInt ensure = firstLine(m, COORDINATOR, "ensureFixed");
            assertThat(ensure).as("%s は closeOne の前に ensureFixed を呼ぶ", m.getFullName()).isPresent();
            assertThat(ensure.getAsInt()).as("%s の ensureFixed は closeOne より前", m.getFullName())
                    .isLessThan(closeOne.getAsInt());
        }
        assertThat(callers).as("closeOne の呼出元（手動・日次バッチ）").isNotEmpty();
    }

    private static JavaMethod method(JavaClass clazz, String name) {
        return clazz.getMethods().stream().filter(m -> m.getName().equals(name)).findFirst()
                .orElseThrow(() -> new AssertionError(clazz.getName() + "#" + name + " が無い"));
    }

    private static OptionalInt firstLine(JavaMethod m, String owner, String name) {
        return m.getMethodCallsFromSelf().stream()
                .filter(c -> c.getTargetOwner().getName().equals(owner) && c.getName().equals(name))
                .mapToInt(JavaMethodCall::getLineNumber)
                .min();
    }

    private static List<String> callsTo(JavaClass clazz, String owner) {
        return accesses(clazz).filter(a -> a.getTargetOwner().getName().equals(owner))
                .map(a -> a.getTarget().getName()).toList();
    }

    private static Stream<JavaAccess<?>> accesses(JavaClass clazz) {
        Stream<JavaAccess<?>> calls = clazz.getMethodCallsFromSelf().stream().map(a -> (JavaAccess<?>) a);
        Stream<JavaAccess<?>> references = clazz.getMethodReferencesFromSelf().stream().map(a -> (JavaAccess<?>) a);
        return Stream.concat(calls, references);
    }
}
