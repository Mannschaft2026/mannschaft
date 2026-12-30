package com.mannschaft.app.support.test;

import static org.assertj.core.api.Assertions.assertThat;

import com.mannschaft.app.admin.batch.BatchEndpointRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

/**
 * 本番と同じ生成時期（default）でアプリ全体を起動し、全 Repository を起動時に生成できることを確かめる（CMP-261004-2047 AC-7a / AC-7b / AC-8）。
 *
 * <p>他の結合テストは Repository を遅延生成するので、壊れた {@code @Query} や Repository を通る循環参照は、使われるまで見つからない。
 * 全 Repository を起動時に作ってそれを見つける役目は本クラスが担う。構成キーを増やすのは意図したもので、ここ以外に足さないこと。
 * 欠陥があれば起動が失敗することは {@link RepositoryBootstrapModeSpecimenTest} が検体で示す。</p>
 */
@TestPropertySource(properties = "spring.data.jpa.repositories.bootstrap-mode=default")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@DisplayName("本番と同じ生成時期での全体起動")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class RepositoryDefaultBootstrapIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private ConfigurableApplicationContext context;

    @Autowired
    private BatchEndpointRegistry batchEndpointRegistry;

    @Test
    @DisplayName("全 Repository が遅延指定なしで、起動時に生成済み")
    void 全Repositoryが起動時に生成済み() {
        RepositoryBootstrapState state = RepositoryBootstrapState.read(context.getBeanFactory());

        assertThat(state.all()).as("登録済みの Repository").isNotEmpty();
        assertThat(state.lazy()).as("遅延指定の Repository").isEmpty();
        assertThat(state.notCreated()).as("起動時に生成されなかった Repository").isEmpty();
    }

    @Test
    @DisplayName("バッチ走査は未設定なら有効（既定 true）で、一覧が作られる")
    void バッチ走査は既定で有効() {
        assertThat(context.getEnvironment().getProperty("mannschaft.batch.registry.scan-enabled")).isNull();
        assertThat(batchEndpointRegistry.listAll()).isNotEmpty();
    }
}
