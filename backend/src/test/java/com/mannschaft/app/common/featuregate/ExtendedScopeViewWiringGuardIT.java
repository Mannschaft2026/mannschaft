package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.common.featuregate.ExtendedScopeViewTargets.Target;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 番人: {@code matchWired=true} の対象は、Controller が持つ Service（フィールドの型）のいずれかのソースが
 * {@code requireMatch(} を呼んでいること（陣 A4-7）。OpenAPI は matchWired の操作にだけ要求ヘッダと 400・409 を公開するので、
 * 印だけ true にして Service が照合を呼ばない（契約と動作の食い違い）を防ぐ。静的な検査で、呼び出しの到達性までは見ない。
 */
@DisplayName("表示版の照合の導入印と Service の呼び出しの整合（A4-7 番人）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ExtendedScopeViewWiringGuardIT extends AbstractMySqlIntegrationTest {

    private static final Path MAIN = Paths.get("src", "main", "java");

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    @Test
    @DisplayName("matchWired=true の対象は、Controller の Service のどれかが requireMatch( を呼んでいる")
    void 導入済みの対象はServiceが照合を呼ぶ() throws IOException {
        List<String> violations = new ArrayList<>();
        for (Target target : ExtendedScopeViewTargets.all()) {
            if (!target.matchWired()) {
                continue;
            }
            Class<?> controller = controllerOf(target);
            assertThat(controller).as("実在しないマッピング: %s %s", target.method(), target.pathPattern()).isNotNull();
            if (!controllerCallsRequireMatch(controller)) {
                violations.add(target.method() + " " + target.pathPattern() + " (" + controller.getSimpleName() + ")");
            }
        }
        assertThat(violations).as("matchWired=true なのに Service が requireMatch( を呼ばない対象").isEmpty();
    }

    @Test
    @DisplayName("負例・正例: 照合を呼ばない Service を持つ Controller は違反、呼ぶ Service を持つ Controller は通る（検出器が常に false でも通る状態の防止）")
    void 検出器は違反と適合を区別する() throws IOException {
        Path dir = Files.createTempDirectory("a47-wiring-guard");
        try {
            Files.writeString(dir.resolve("NoMatchService.java"), "class NoMatchService { void save() { } }");
            Files.writeString(dir.resolve("MatchingService.java"),
                    "class MatchingService { ExtendedScopeView view; void save() { view.requireMatch(); } }");
            Files.writeString(dir.resolve("BadController.java"), "class BadController { NoMatchService service; }");
            Files.writeString(dir.resolve("GoodController.java"), "class GoodController { MatchingService service; }");

            assertThat(callsRequireMatch(dir.resolve("BadController.java"), dir, List.of("NoMatchService")))
                    .as("照合を呼ばない Service だけを持つ Controller は違反").isFalse();
            assertThat(callsRequireMatch(dir.resolve("GoodController.java"), dir, List.of("MatchingService")))
                    .as("照合を呼ぶ Service を持つ Controller は適合").isTrue();
        } finally {
            try (var files = Files.walk(dir)) {
                files.sorted(java.util.Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
            }
        }
    }

    /** 実クラスに対する判定: Controller 自身、またはフィールドの型のソースが {@code .requireMatch(} を呼ぶか。 */
    private static boolean controllerCallsRequireMatch(Class<?> controller) throws IOException {
        if (callsRequireMatch(controller)) {
            return true;
        }
        for (Field field : controller.getDeclaredFields()) {
            if (callsRequireMatch(field.getType())) {
                return true;
            }
        }
        return false;
    }

    /**
     * ソースファイルに対する同じ判定ロジック（実クラスの判定と共通の {@link #callsRequireMatchIn(String)} を使う）。
     * 負例・正例の fixture を通すために、ソースのパスと依存の型名を直接渡せる形にしてある。
     */
    private static boolean callsRequireMatch(Path controllerSource, Path sourceDir, List<String> dependencyTypeNames)
            throws IOException {
        if (callsRequireMatchIn(Files.readString(controllerSource))) {
            return true;
        }
        for (String type : dependencyTypeNames) {
            Path file = sourceDir.resolve(type + ".java");
            if (Files.isRegularFile(file) && callsRequireMatchIn(Files.readString(file))) {
                return true;
            }
        }
        return false;
    }

    private Class<?> controllerOf(Target target) {
        for (Map.Entry<RequestMappingInfo, HandlerMethod> e : handlerMapping.getHandlerMethods().entrySet()) {
            RequestMappingInfo info = e.getKey();
            if (info.getPathPatternsCondition() == null) {
                continue;
            }
            for (String pattern : info.getPathPatternsCondition().getPatternValues()) {
                for (RequestMethod method : info.getMethodsCondition().getMethods()) {
                    if (method.name().equals(target.method())
                            && ExtendedScopeViewTargets.normalize(pattern).equals(target.pathPattern())) {
                        return e.getValue().getBeanType();
                    }
                }
            }
        }
        return null;
    }

    private static boolean callsRequireMatch(Class<?> type) throws IOException {
        return callsRequireMatchIn(sourceOf(type));
    }

    private static boolean callsRequireMatchIn(String source) {
        return source.contains(".requireMatch(");
    }

    private static String sourceOf(Class<?> type) throws IOException {
        Class<?> top = type;
        while (top.getEnclosingClass() != null) {
            top = top.getEnclosingClass();
        }
        Path file = MAIN.resolve(top.getName().replace('.', '/') + ".java");
        return Files.isRegularFile(file) ? Files.readString(file) : "";
    }
}
