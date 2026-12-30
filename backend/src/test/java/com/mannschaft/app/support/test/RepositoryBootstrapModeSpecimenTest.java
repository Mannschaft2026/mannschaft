package com.mannschaft.app.support.test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mannschaft.repositorybootstrapfixture.brokenquery.BrokenQueryRepository;
import com.mannschaft.repositorybootstrapfixture.cycle.CyclicRepository;
import com.mannschaft.repositorybootstrapfixture.cycle.CyclicService;
import com.mannschaft.repositorybootstrapfixture.healthy.HealthyRepository;
import com.mannschaft.repositorybootstrapfixture.healthy.HealthyService;
import com.mannschaft.repositorybootstrapfixture.model.BootstrapSampleEntity;
import java.util.concurrent.atomic.AtomicInteger;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.beans.factory.BeanCurrentlyInCreationException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.AutoConfigurationPackage;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.data.jpa.JpaRepositoriesAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Import;

/**
 * Repository を起動時に全て生成する構成（default）だけが見つける欠陥を、小さな検体で固定する（CMP-261004-2047 AC-7a / AC-7b）。
 *
 * <p>アプリ全体を default で起動するのは {@link RepositoryDefaultBootstrapIT}。本テストは、その起動が壊れた {@code @Query} と
 * 循環参照を実際に赤にできること、lazy では同じ欠陥が起動時に見えないことの両方を示す。</p>
 */
@DisplayName("Repository の生成時期と起動時の検出")
class RepositoryBootstrapModeSpecimenTest {

    private static final String MODE = "spring.data.jpa.repositories.bootstrap-mode=";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class,
                    HibernateJpaAutoConfiguration.class, JpaRepositoriesAutoConfiguration.class))
            .withPropertyValues("spring.datasource.generate-unique-name=true",
                    "spring.jpa.hibernate.ddl-auto=create-drop",
                    "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect");

    @ParameterizedTest
    @ValueSource(strings = {"default", ""})
    @DisplayName("AC-7a: default と未設定では、壊れた @Query が起動を失敗させる")
    void 壊れたQueryは起動時に失敗する(String mode) {
        withMode(mode).withUserConfiguration(BrokenQueryConfig.class).run(context ->
                assertThat(context).getFailure().hasStackTraceContaining("findByMissingAttribute")
                        .hasStackTraceContaining("noSuchAttribute"));
    }

    @Test
    @DisplayName("AC-7a: lazy では、壊れた @Query は最初に使うまで見つからない")
    void lazyでは壊れたQueryが起動時に見えない() {
        withMode("lazy").withUserConfiguration(BrokenQueryConfig.class).run(context -> {
            assertThat(context).hasNotFailed();
            assertThatThrownBy(() -> context.getBean(BrokenQueryRepository.class))
                    .hasStackTraceContaining("noSuchAttribute");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"default", ""})
    @DisplayName("AC-7b: default と未設定では、Repository を通る循環参照が起動を失敗させる")
    void 循環参照は起動時に失敗する(String mode) {
        withMode(mode).withUserConfiguration(CycleConfig.class).run(context ->
                assertThat(context).getFailure()
                        .hasRootCauseInstanceOf(BeanCurrentlyInCreationException.class));
    }

    @Test
    @DisplayName("AC-7b: lazy では、同じ循環参照が起動時に見えない")
    void lazyでは循環参照が起動時に見えない() {
        withMode("lazy").withUserConfiguration(CycleConfig.class).run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    @DisplayName("AC-7c: lazy で足した advisor は、注入された proxy からは Service に届かず、Bean 本体からは届く")
    void advisorはBean本体に足したときだけ届く() {
        withMode("lazy").withUserConfiguration(HealthyConfig.class).run(context -> {
            HealthyRepository injected = context.getBean(Injected.class).repository;
            HealthyService service = context.getBean(HealthyService.class);
            AtomicInteger calls = new AtomicInteger();
            DefaultPointcutAdvisor observer = new DefaultPointcutAdvisor((MethodInterceptor) invocation -> {
                calls.incrementAndGet();
                return invocation.proceed();
            });

            assertThat(SharedRepositoryProxy.isInjectionPointProxy(injected)).isTrue();
            ((Advised) injected).addAdvisor(0, observer);
            service.count();
            assertThat(calls).as("注入箇所ごとの proxy に足しても届かない").hasValue(0);

            Advised shared = SharedRepositoryProxy.of(context, HealthyRepository.class);
            shared.addAdvisor(0, observer);
            service.count();
            assertThat(calls).as("Bean 本体に足せば届く").hasValue(1);

            assertThat(shared.removeAdvisor(observer)).isTrue();
            service.count();
            assertThat(calls).as("除いた後は届かない").hasValue(1);
        });
    }

    private ApplicationContextRunner withMode(String mode) {
        return mode.isEmpty() ? runner : runner.withPropertyValues(MODE + mode);
    }

    // 検体の構成。@Configuration を付けると @SpringBootTest の部品走査に拾われるため付けない。

    @AutoConfigurationPackage(basePackageClasses = {BootstrapSampleEntity.class, BrokenQueryRepository.class})
    static class BrokenQueryConfig {
    }

    @AutoConfigurationPackage(basePackageClasses = {BootstrapSampleEntity.class, CyclicRepository.class})
    @Import(CyclicService.class)
    static class CycleConfig {
    }

    @AutoConfigurationPackage(basePackageClasses = {BootstrapSampleEntity.class, HealthyRepository.class})
    @Import({HealthyService.class, Injected.class})
    static class HealthyConfig {
    }

    static class Injected {
        @Autowired
        private HealthyRepository repository;
    }
}
