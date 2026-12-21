package com.mannschaft.app.common.architecture;

import com.tngtech.archunit.core.domain.JavaClass;
import org.junit.jupiter.api.Tag;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * recruitment W4 の金銭・制裁の tx 分離を検査する。
 *
 * <p>W4 の現存公開 5 入口と C09 の免除 4 入口は
 * {@link AuthzTxFacadeRegistryArchTest} で検査する。
 * 旧手動解除は HTTP 退役後も内部 Facade から実 tx 本体を検査する。</p>
 */
@DisplayName("recruitment 金銭・制裁の認可ファサード型（W4）の固有項目の ArchUnit 固定")
@Tag(ArchUnitTestTag.ARCHUNIT)
class RecruitmentMoneyTxFacadeArchTest {

    private static final String PKG = "com.mannschaft.app.recruitment";

    /** W4 で Facade 経由に移した Controller メソッド（クラス FQN, メソッド名）。 */
    private static final List<String[]> TARGETS = List.of(
            new String[]{PKG + ".controller.RecruitmentCancellationRecordController", "waive"},
            new String[]{PKG + ".controller.RecruitmentListingController", "confirmApplication"},
            new String[]{PKG + ".controller.CancellationPolicyController", "get"},
            new String[]{PKG + ".controller.CancellationPolicyController", "update"},
            new String[]{PKG + ".controller.CancellationPolicyController", "archive"});

    private final JavaClasses classes = ProductionClasses.get();

    @Test
    @DisplayName("AC-15: W4 の公開 5 入口と旧内部解除から 6 本の tx 本体へ届く")
    void 移したtx本体メソッドが全て検査対象に入っている() {
        Set<JavaMethod> txBodies = new LinkedHashSet<>();
        for (String[] t : TARGETS) {
            for (JavaMethod m : controllerMethods(t)) {
                for (JavaMethodCall call : m.getMethodCallsFromSelf()) {
                    if (isRecruitmentFacade(call.getTargetOwner())) {
                        call.getTarget().resolveMember().ifPresent(fm -> collectTxBodyCalls(fm.getOwner(), fm, 0, txBodies));
                    }
                }
            }
        }
        JavaClass moneyFacade = classes.get(PKG + ".service.RecruitmentMoneyFacade");
        JavaMethod legacyLift = moneyFacade.getMethod(
                "liftPenalty", String.class, Long.class, Long.class, Long.class);
        collectTxBodyCalls(moneyFacade, legacyLift, 0, txBodies);
        assertThat(AuthzTxFacadeRegistryArchTest.r4InternalFacadeTxBodiesDoNotReachAuthz(
                legacyLift, AuthzTxFacadeRegistryArchTest.RULES)).isEmpty();

        Set<String> bodyNames = new LinkedHashSet<>();
        txBodies.forEach(b -> bodyNames.add(b.getName()));
        assertThat(bodyNames).as("移した tx 本体メソッドが全て検査対象に入っていること")
                .contains("waive", "liftPenalty", "confirmApplication", "getPolicy", "updatePolicy", "archivePolicy");
    }

    private List<JavaMethod> controllerMethods(String[] target) {
        if (!classes.contain(target[0])) {
            return List.of();
        }
        return classes.get(target[0]).getMethods().stream()
                .filter(m -> m.getName().equals(target[1]))
                .toList();
    }

    private static boolean isRecruitmentFacade(JavaClass owner) {
        return owner.getName().startsWith(PKG + ".") && owner.getSimpleName().endsWith("Facade");
    }

    /** Facade のメソッド（と同クラスの private 等）から呼ばれる、recruitment の非 Facade クラスの tx メソッドを集める。 */
    private static void collectTxBodyCalls(JavaClass facade, JavaMethod method, int depth, Set<JavaMethod> out) {
        if (depth > 2) {
            return;
        }
        for (JavaMethodCall call : method.getMethodCallsFromSelf()) {
            JavaClass owner = call.getTargetOwner();
            Optional<JavaMethod> resolved = call.getTarget().resolveMember();
            if (resolved.isEmpty()) {
                continue;
            }
            if (owner.equals(facade)) {
                if (!resolved.get().equals(method)) {
                    collectTxBodyCalls(facade, resolved.get(), depth + 1, out);
                }
            } else if (owner.getName().startsWith(PKG + ".service.") && !isRecruitmentFacade(owner)
                    && (owner.isAnnotatedWith(Transactional.class)
                    || resolved.get().isAnnotatedWith(Transactional.class))) {
                out.add(resolved.get());
            }
        }
    }
}
