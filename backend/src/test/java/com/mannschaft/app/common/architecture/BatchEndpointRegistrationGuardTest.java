package com.mannschaft.app.common.architecture;

import static org.assertj.core.api.Assertions.assertThat;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.domain.properties.CanBeAnnotated;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.web.context.annotation.RequestScope;

/**
 * 番人: {@code @BatchEndpoint} を宣言する本番クラスは、注釈が必ず見える形で Bean 登録する（CMP-261004-2047）。
 *
 * <p>{@code BatchEndpointRegistry} は未生成の Bean を作らず、宣言された型だけで調べる。宣言型が interface の
 * 遅延 Bean などは注釈が見えず、警告も出ずに一覧から消える。本番だけの構成で起きると IT でも検出できないため、
 * 登録の形そのものを次の3点に限る。例外リストは持たない。</p>
 * <ul>
 *   <li>(a) 具象クラスである</li>
 *   <li>(b) {@code @Component} 系の注釈か、そのクラス自身を戻り値型にした {@code @Bean} メソッドで登録する</li>
 *   <li>(c) クラス・{@code @Bean} メソッド・その宣言クラスのどれにも {@code @Lazy}・{@code @Scope} が無い</li>
 * </ul>
 */
@DisplayName("番人: @BatchEndpoint を持つクラスは注釈が見える形で Bean 登録する（CMP-261004-2047）")
@Tag(ArchUnitTestTag.ARCHUNIT)
class BatchEndpointRegistrationGuardTest {

    /** 判定結果。対象0件の空振りを見分けるため、違反だけでなく対象のクラス名も返す。 */
    record Result(List<String> targets, List<String> violations) {
    }

    /** 判定コア。本番の走査と検体の試験が同じ処理を通る。 */
    static Result analyze(Iterable<JavaClass> classes) {
        Map<String, List<JavaMethod>> beanMethodsByReturnType = new HashMap<>();
        List<JavaClass> targets = new ArrayList<>();
        for (JavaClass clazz : classes) {
            boolean declaresBatch = false;
            for (JavaMethod method : clazz.getMethods()) {
                declaresBatch |= has(method, BatchEndpoint.class);
                if (has(method, Bean.class)) {
                    beanMethodsByReturnType
                            .computeIfAbsent(method.getRawReturnType().getName(), key -> new ArrayList<>())
                            .add(method);
                }
            }
            if (declaresBatch) {
                targets.add(clazz);
            }
        }
        List<String> violations = new ArrayList<>();
        for (JavaClass target : targets) {
            check(target, beanMethodsByReturnType.getOrDefault(target.getName(), List.of()), violations);
        }
        return new Result(targets.stream().map(JavaClass::getName).toList(), violations);
    }

    private static void check(JavaClass target, List<JavaMethod> beanMethods, List<String> violations) {
        String name = target.getName();
        if (target.isInterface() || target.getModifiers().contains(JavaModifier.ABSTRACT)) {
            violations.add(name + " — 具象クラスではない。@BatchEndpoint は Bean になる具象クラスのメソッドへ移すこと");
            return;
        }
        if (!has(target, Component.class) && beanMethods.isEmpty()) {
            violations.add(name + " — Bean 登録が見つからない。@Component 系の注釈を付けるか、"
                    + "@Bean メソッドの戻り値型をこのクラス自身にすること（interface や FactoryBean で宣言しない）");
        }
        if (isDeferred(target)) {
            violations.add(name + " — クラスに @Lazy または @Scope がある。外して通常の singleton にすること");
        }
        for (JavaMethod beanMethod : beanMethods) {
            if (isDeferred(beanMethod) || isDeferred(beanMethod.getOwner())) {
                violations.add(name + " — @Bean メソッド " + beanMethod.getFullName()
                        + " かその宣言クラスに @Lazy または @Scope がある。外して通常の singleton にすること");
            }
        }
    }

    private static boolean isDeferred(CanBeAnnotated element) {
        return has(element, Lazy.class) || has(element, Scope.class);
    }

    private static boolean has(CanBeAnnotated element, Class<? extends Annotation> annotation) {
        return element.isAnnotatedWith(annotation) || element.isMetaAnnotatedWith(annotation);
    }

    @Test
    @DisplayName("本番の @BatchEndpoint 宣言クラスがすべて規約どおりに登録されている")
    void 本番のバッチ宣言クラスは注釈が見える形で登録されている() {
        Result result = analyze(ProductionClasses.get());

        assertThat(result.targets())
                .as("@BatchEndpoint を宣言する本番クラスが0件。走査が空振りしている")
                .isNotEmpty();
        assertThat(result.violations())
                .as("次のクラスのバッチは、運用画面の一覧から警告なしに消えるおそれがある。各行の直し方に従うこと")
                .isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("違反の検体")
    @DisplayName("違反の検体を捕まえ、クラス名と直し方を示す")
    void 違反の検体を捕まえる(String label, Class<?> batch, Class<?> configuration, String expected) {
        Result result = analyzeSamples(batch, configuration);

        assertThat(result.targets()).containsExactly(batch.getName());
        assertThat(result.violations()).singleElement().asString().contains(batch.getName(), expected);
    }

    static Stream<Arguments> 違反の検体() {
        return Stream.of(
                Arguments.of("interface での宣言", InterfaceBatch.class, null, "具象クラスではない"),
                Arguments.of("abstract クラスでの宣言", AbstractBatch.class, null, "具象クラスではない"),
                Arguments.of("Bean 登録なし", PlainBatch.class, null, "Bean 登録が見つからない"),
                Arguments.of("interface 型の @Bean", ContractBatch.class, InterfaceTypeConfig.class,
                        "Bean 登録が見つからない"),
                Arguments.of("@Lazy のクラス", LazyBatch.class, null, "クラスに @Lazy または @Scope"),
                Arguments.of("@Scope のクラス", ScopedBatch.class, null, "クラスに @Lazy または @Scope"),
                Arguments.of("@Scope の合成注釈のクラス", RequestBatch.class, null, "クラスに @Lazy または @Scope"),
                Arguments.of("@Lazy の @Bean", PlainBatch.class, LazyMethodConfig.class, "@Bean メソッド"),
                Arguments.of("@Scope の @Bean", PlainBatch.class, ScopedMethodConfig.class, "@Bean メソッド"),
                Arguments.of("@Lazy の設定クラスの @Bean", PlainBatch.class, LazyConfig.class, "@Bean メソッド"));
    }

    @Test
    @DisplayName("規約どおりの検体（@Service・自身を戻り値型にした @Bean）は違反にしない")
    void 規約どおりの検体は違反にしない() {
        assertThat(analyzeSamples(ServiceBatch.class, null))
                .isEqualTo(new Result(List.of(ServiceBatch.class.getName()), List.of()));
        assertThat(analyzeSamples(PlainBatch.class, ConcreteTypeConfig.class))
                .isEqualTo(new Result(List.of(PlainBatch.class.getName()), List.of()));
    }

    private static Result analyzeSamples(Class<?> batch, Class<?> configuration) {
        return analyze(configuration == null
                ? new ClassFileImporter().importClasses(batch)
                : new ClassFileImporter().importClasses(batch, configuration));
    }

    interface InterfaceBatch {
        @BatchEndpoint(name = "guard-sample")
        void run();
    }

    abstract static class AbstractBatch {
        @BatchEndpoint(name = "guard-sample")
        public void run() {
        }
    }

    static class PlainBatch {
        @BatchEndpoint(name = "guard-sample")
        public void run() {
        }
    }

    interface Contract {
        void run();
    }

    static class ContractBatch implements Contract {
        @Override
        @BatchEndpoint(name = "guard-sample")
        public void run() {
        }
    }

    @Service
    static class ServiceBatch {
        @BatchEndpoint(name = "guard-sample")
        public void run() {
        }
    }

    @Lazy
    @Component
    static class LazyBatch {
        @BatchEndpoint(name = "guard-sample")
        public void run() {
        }
    }

    @Scope("prototype")
    @Component
    static class ScopedBatch {
        @BatchEndpoint(name = "guard-sample")
        public void run() {
        }
    }

    @RequestScope
    @Component
    static class RequestBatch {
        @BatchEndpoint(name = "guard-sample")
        public void run() {
        }
    }

    @Configuration
    static class InterfaceTypeConfig {
        @Bean
        Contract guardSample() {
            return new ContractBatch();
        }
    }

    @Configuration
    static class ConcreteTypeConfig {
        @Bean
        PlainBatch guardSample() {
            return new PlainBatch();
        }
    }

    @Configuration
    static class LazyMethodConfig {
        @Bean
        @Lazy
        PlainBatch guardSample() {
            return new PlainBatch();
        }
    }

    @Configuration
    static class ScopedMethodConfig {
        @Bean
        @Scope("prototype")
        PlainBatch guardSample() {
            return new PlainBatch();
        }
    }

    @Lazy
    @Configuration
    static class LazyConfig {
        @Bean
        PlainBatch guardSample() {
            return new PlainBatch();
        }
    }
}
