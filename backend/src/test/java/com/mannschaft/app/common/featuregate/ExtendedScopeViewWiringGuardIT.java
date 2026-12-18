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
            boolean calls = callsRequireMatch(controller);
            for (Field field : controller.getDeclaredFields()) {
                calls |= callsRequireMatch(field.getType());
            }
            if (!calls) {
                violations.add(target.method() + " " + target.pathPattern() + " (" + controller.getSimpleName() + ")");
            }
        }
        assertThat(violations).as("matchWired=true なのに Service が requireMatch( を呼ばない対象").isEmpty();
    }

    @Test
    @DisplayName("検出器の自己確認: requireMatch を持つ ExtendedScopeView 自身は検出され、無関係のクラスは検出されない")
    void 検出器は動く() throws IOException {
        assertThat(callsRequireMatch(ExtendedScopeViewInterceptor.class)).isFalse();
        assertThat(sourceOf(ExtendedScopeView.class)).contains("requireMatch(");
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
        return sourceOf(type).contains(".requireMatch(");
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
