package com.mannschaft.app.support.test;

import static org.assertj.core.api.Assertions.assertThat;

import com.mannschaft.app.auth.repository.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ConfigurableApplicationContext;

/** Flyway 実スキーマの基底で、Repository の遅延生成が実際に効いていることを確かめる（CMP-261004-2047 1b-2）。構成キーは増やさない。 */
@DisplayName("Repository の遅延生成（Flyway 実スキーマの基底）")
@EnabledIf("com.mannschaft.app.support.test.AbstractFlywaySchemaIntegrationTest#isDockerAvailable")
class RepositoryLazyBootstrapFlywayIT extends AbstractFlywaySchemaIntegrationTest {

    @Autowired
    private ConfigurableApplicationContext context;

    @Autowired
    private UserRepository userRepository;

    @Test
    @DisplayName("全 Repository が遅延指定で、注入されるのは注入箇所ごとの proxy")
    void 全Repositoryが遅延指定() {
        // 生成済みかどうかは同じ文脈を使う他の試験の順序で変わるため、ここでは指定だけを見る。
        RepositoryBootstrapState state = RepositoryBootstrapState.read(context.getBeanFactory());

        assertThat(state.all()).isNotEmpty();
        assertThat(state.lazy()).containsExactlyInAnyOrderElementsOf(state.all());
        assertThat(SharedRepositoryProxy.isInjectionPointProxy(userRepository)).isTrue();
        assertThat(SharedRepositoryProxy.of(context, UserRepository.class)).isNotSameAs(userRepository);
    }
}
