package com.mannschaft.app.common.architecture;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaConstructorCall;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261216-0924 検分の指摘「編集・削除・ピンで同じ投稿を 2 回取得している」の是正の構造番人。
 *
 * <p>凍結ストアを使わない普通の検査（{@code archunit_store} に触れない）。</p>
 *
 * <h2>なぜ Controller の判定を残したか</h2>
 * <p>到達判定（不在・削除済み→404、見えない→404）は配下配信（組織階層）と村の在籍を引く。{@code TimelinePostService} は
 * クラス単位の {@code @Transactional(readOnly = true)} を持つため、そこに入口を置くとどのメソッドも番人 D-3T の入口になり、
 * organization・team・village の Repository への新しい違反が増える。そこで判定は Controller が書き込みトランザクションの外で
 * 行い、取得した投稿を {@code ReachableTimelinePost} に包んで Service へ渡す（Service は取り直さない）。</p>
 *
 * <h2>固定すること</h2>
 * <ul>
 *   <li>{@code ReachableTimelinePost} を作るのは {@code TimelinePostAccessGuard#requireReachableForManagement} だけ
 *       （判定を通っていない投稿を Service の管理操作へ渡せない）。</li>
 *   <li>{@code TimelinePostService} の管理操作（{@code updatePost}・{@code deletePost}・{@code togglePin}）を呼ぶのは
 *       {@code TimelinePostController} だけ。</li>
 *   <li>{@code TimelinePostController} の各入口は、到達判定を Service の管理操作より前に呼ぶ。</li>
 * </ul>
 */
@DisplayName("CMP-261216-0924 タイムライン投稿の管理操作の入口（到達判定を通った投稿だけを Service へ渡す）")
@Tag(ArchUnitTestTag.ARCHUNIT)
class TimelinePostManagementEntryArchTest {

    static final String PACKAGE = "com.mannschaft.app.timeline";
    static final String REACHABLE = PACKAGE + ".service.ReachableTimelinePost";
    static final String GUARD = PACKAGE + ".service.TimelinePostAccessGuard";
    static final String SERVICE = PACKAGE + ".service.TimelinePostService";
    static final String CONTROLLER = PACKAGE + ".controller.TimelinePostController";
    static final Set<String> MANAGEMENT_METHODS = Set.of("updatePost", "deletePost", "togglePin");

    private static JavaClasses classes() {
        return ProductionClasses.get();
    }

    @Test
    @DisplayName("ReachableTimelinePost を作るのは TimelinePostAccessGuard#requireReachableForManagement だけ")
    void 到達判定の結果を作るのはガードだけ() {
        JavaClass reachable = classes().get(REACHABLE);
        Set<String> creators = reachable.getConstructorCallsToSelf().stream()
                .map(JavaConstructorCall::getOrigin)
                .map(origin -> origin.getOwner().getFullName() + "#" + origin.getName())
                .collect(Collectors.toSet());
        assertThat(creators).as("作る場所が無ければ規則が空振りしている").isNotEmpty();
        assertThat(creators).containsOnly(GUARD + "#requireReachableForManagement");
    }

    @Test
    @DisplayName("TimelinePostService の管理操作は ReachableTimelinePost を受け取り、呼ぶのは TimelinePostController だけ")
    void 管理操作を呼ぶのはControllerだけ() {
        JavaClass service = classes().get(SERVICE);
        List<JavaMethod> management = service.getMethods().stream()
                .filter(method -> MANAGEMENT_METHODS.contains(method.getName()))
                .toList();
        assertThat(management).extracting(JavaMethod::getName)
                .as("管理操作が 1 つずつ実在すること").containsExactlyInAnyOrderElementsOf(MANAGEMENT_METHODS);
        for (JavaMethod method : management) {
            assertThat(method.getRawParameterTypes()).extracting(JavaClass::getFullName)
                    .as("%s は到達判定の結果を受け取る（投稿 ID では呼べない）", method.getName())
                    .contains(REACHABLE);
            Set<String> callers = method.getCallsOfSelf().stream()
                    .map(call -> call.getOrigin().getOwner().getFullName())
                    .collect(Collectors.toSet());
            assertThat(callers).as("%s の呼び出し元", method.getName()).containsOnly(CONTROLLER);
        }
    }

    @Test
    @DisplayName("TimelinePostController の各入口は到達判定を Service の管理操作より前に呼ぶ")
    void Controllerは到達判定を先に呼ぶ() {
        JavaClass controller = classes().get(CONTROLLER);
        for (String entry : MANAGEMENT_METHODS) {
            List<JavaMethod> candidates = controller.getMethods().stream()
                    .filter(method -> method.getName().equals(entry)).toList();
            assertThat(candidates).as("%s#%s が一意に実在すること", CONTROLLER, entry).hasSize(1);
            List<JavaMethodCall> calls = List.copyOf(candidates.get(0).getMethodCallsFromSelf());
            int guardLine = calls.stream()
                    .filter(call -> call.getTarget().getOwner().getFullName().equals(GUARD)
                            && call.getTarget().getName().equals("requireReachableForManagement"))
                    .mapToInt(JavaMethodCall::getLineNumber).min().orElse(Integer.MAX_VALUE);
            int serviceLine = calls.stream()
                    .filter(call -> call.getTarget().getOwner().getFullName().equals(SERVICE)
                            && call.getTarget().getName().equals(entry))
                    .mapToInt(JavaMethodCall::getLineNumber).min().orElse(Integer.MIN_VALUE);
            assertThat(guardLine).as("%s は到達判定を呼ぶ", entry).isLessThan(Integer.MAX_VALUE);
            assertThat(serviceLine).as("%s は Service#%s を呼ぶ", entry, entry).isGreaterThan(Integer.MIN_VALUE);
            assertThat(guardLine).as("%s は到達判定を Service より前に呼ぶ", entry).isLessThan(serviceLine);
        }
    }
}
