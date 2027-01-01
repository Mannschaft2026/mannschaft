package com.mannschaft.app.config;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springdoc.core.configuration.SpringDocConfiguration;
import org.springdoc.core.properties.SpringDocConfigProperties;
import org.springdoc.core.properties.SwaggerUiConfigProperties;
import org.springdoc.core.properties.SwaggerUiOAuthProperties;
import org.springdoc.webmvc.core.configuration.SpringDocWebMvcConfiguration;
import org.springdoc.webmvc.ui.SwaggerConfig;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.webjars.WebJarVersionLocator;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261225-2113: springdoc が配る swagger-ui の版と、クラスパス上の swagger-ui webjar の版が一致すること。
 *
 * <p>springdoc 2.8.17 は同梱の {@code springdoc.config.properties} の {@code springdoc.swagger-ui.version}
 * （5.32.2）で {@code META-INF/resources/webjars/swagger-ui/<版>/} を探す。build-logic で webjar だけを上げると
 * 版が食い違い、{@code GET /swagger-ui/index.html} が 404 になる（実機E2Eで検出）。</p>
 *
 * <p>アプリ本体の設定クラスは読み込まず、Web と springdoc の自動設定だけで組んだ最小の文脈を空きポートで立てる。
 * {@code META-INF/spring.factories} の EnvironmentPostProcessor は {@code SpringApplication} 経由なので本番と同じく効く。</p>
 */
@DisplayName("CMP-261225-2113 swagger-ui の webjar の版と springdoc の版が一致する")
class SwaggerUiWebjarVersionTest {

    private static ConfigurableApplicationContext context;
    private static int port;

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration({
            PropertyPlaceholderAutoConfiguration.class,
            ServletWebServerFactoryAutoConfiguration.class,
            DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class,
            JacksonAutoConfiguration.class,
            HttpMessageConvertersAutoConfiguration.class,
            SpringDocConfiguration.class,
            SpringDocConfigProperties.class,
            SpringDocWebMvcConfiguration.class,
            SwaggerConfig.class,
            SwaggerUiConfigProperties.class,
            SwaggerUiOAuthProperties.class,
    })
    static class SwaggerUiOnlyConfig {
    }

    @BeforeAll
    static void 最小の文脈を立てる() {
        context = new SpringApplicationBuilder(SwaggerUiOnlyConfig.class)
                .web(WebApplicationType.SERVLET)
                .properties("server.port=0", "spring.main.banner-mode=off")
                .run();
        port = ((WebServerApplicationContext) context).getWebServer().getPort();
    }

    @AfterAll
    static void 文脈を閉じる() {
        if (context != null) {
            context.close();
        }
    }

    @Test
    @DisplayName("springdoc が使う swagger-ui の版はクラスパス上の webjar の版と同じ")
    void springdocの版がwebjarの版と一致する() {
        String webjarVersion = new WebJarVersionLocator().version("swagger-ui");
        assertThat(webjarVersion).as("クラスパス上の swagger-ui webjar の版").isNotBlank();

        String springdocVersion = context.getBean(SwaggerUiConfigProperties.class).getVersion();
        assertThat(springdocVersion).as("springdoc.swagger-ui.version の解決値").isEqualTo(webjarVersion);
        assertThat(getClass().getResource("/META-INF/resources/webjars/swagger-ui/" + springdocVersion + "/index.html"))
                .as("springdoc が探す版の index.html").isNotNull();
    }

    @Test
    @DisplayName("GET /swagger-ui/index.html が 200 を返す")
    void swaggerUiのindexが200を返す() throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/swagger-ui/index.html")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("swagger-ui");
    }
}
