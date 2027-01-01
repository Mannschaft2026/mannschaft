package com.mannschaft.app.config;

import com.mannschaft.app.loyalty.openapi.LoyaltyOpenApiNullableCustomizer;
import com.mannschaft.app.ranch.openapi.RanchOpenApiNullableCustomizer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springdoc.core.configuration.SpringDocConfiguration;
import org.springdoc.core.properties.SpringDocConfigProperties;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 本番プロファイル（{@code application-prod.yml} で {@code springdoc.api-docs.enabled: false}）と同じ条件で、
 * アプリが持つ OpenAPI 系の bean（customizer・model converter）が起動を止めないことを確かめる回帰試験。
 *
 * <p>springdoc 2.8.17 の {@link SpringDocConfigProperties} は {@code springdoc.api-docs.enabled}（既定 true）と
 * {@link SpringDocConfiguration} の存在を条件に作られるため、api-docs を無効にすると bean が無い。
 * これを必須で受ける bean があると、CI（api-docs 有効の ci プロファイル）では通っても本番だけ起動に失敗する。
 * springdoc の自動構成を本番と同じく通したうえで、アプリの OpenAPI 系 bean を載せて確かめる。</p>
 */
@DisplayName("OpenAPI 系 bean: springdoc.api-docs.enabled=false でも起動できる")
class OpenApiBeansApiDocsDisabledStartupTest {

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    JacksonAutoConfiguration.class,
                    HttpMessageConvertersAutoConfiguration.class,
                    WebMvcAutoConfiguration.class,
                    SpringDocConfiguration.class,
                    SpringDocConfigProperties.class))
            .withUserConfiguration(
                    OpenApiConfig.class,
                    DeprecatedPropertyModelConverter.class,
                    ReferenceNullTypeOpenApiCustomizer.class,
                    ExtendedScopeViewOpenApiCustomizer.class,
                    LoyaltyOpenApiNullableCustomizer.class,
                    RanchOpenApiNullableCustomizer.class);

    @Test
    @DisplayName("api-docs 無効（本番）: SpringDocConfigProperties が無くても起動し、DeprecatedPropertyModelConverter は作られない")
    void startsWhenApiDocsDisabled() {
        runner.withPropertyValues("springdoc.api-docs.enabled=false").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(SpringDocConfigProperties.class);
            assertThat(context).doesNotHaveBean(DeprecatedPropertyModelConverter.class);
            assertThat(context).hasSingleBean(OpenApiConfig.class);
            assertThat(context).hasSingleBean(ReferenceNullTypeOpenApiCustomizer.class);
            assertThat(context).hasSingleBean(ExtendedScopeViewOpenApiCustomizer.class);
            assertThat(context).hasSingleBean(LoyaltyOpenApiNullableCustomizer.class);
            assertThat(context).hasSingleBean(RanchOpenApiNullableCustomizer.class);
        });
    }

    @Test
    @DisplayName("api-docs 有効（既定・ci / openapi-gen）: DeprecatedPropertyModelConverter が作られる")
    void createsConverterWhenApiDocsEnabledByDefault() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(SpringDocConfigProperties.class);
            assertThat(context).hasSingleBean(DeprecatedPropertyModelConverter.class);
        });
    }
}
