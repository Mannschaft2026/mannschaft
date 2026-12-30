package com.mannschaft.app.config;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.webjars.WebJarVersionLocator;

import java.util.Map;

/**
 * springdoc が配る swagger-ui の版（{@code springdoc.swagger-ui.version}）を、クラスパス上にある
 * swagger-ui webjar の実際の版にそろえる（CMP-261225-2113）。
 *
 * <p><b>なぜ要るのか:</b> springdoc 2.8.17 は同梱の {@code springdoc.config.properties} の
 * {@code springdoc.swagger-ui.version=5.32.2} を使って {@code META-INF/resources/webjars/swagger-ui/<版>/} を探す。
 * build-logic（{@code mannschaft.backend-conventions.gradle.kts}）で webjar だけを 5.36.0 に上げると版が食い違い、
 * {@code GET /swagger-ui/index.html} が 404 になる。</p>
 *
 * <p><b>なぜこの方式か:</b> 版の正本は build-logic の依存の上書き1か所だけにしたい。{@code application.yml} に版を
 * 書くと二重管理になり、上書きを外す（springdoc を上げる）ときの消し忘れで逆向きに食い違う。{@code processResources}
 * で設定へ流し込む方式は、{@code ${...}} を使う設定ファイルの置換と衝突しやすく仕組みも増える。ここでは
 * webjars-locator-lite（springdoc-openapi-starter-webmvc-ui の依存）でクラスパス上の webjar の
 * {@code pom.properties} から版を読むので、どの版の webjar が解決されても自動で追従する。</p>
 *
 * <p><b>優先順位:</b> springdoc 2.8.17 の {@code SwaggerUiConfigProperties} は {@code afterPropertiesSet()} の中で、
 * バインドした {@code springdoc.swagger-ui.version} が空のときだけ同梱の {@code springdoc.config.properties} を読んで
 * 既定値を入れる。そのため Environment に値があれば、どの位置にあってもそちらが使われる。ここでは {@code addLast} で
 * 足すので、{@code application.yml}・環境変数・起動引数で明示した値には負ける。ただし {@code SpringApplication} が
 * 後から末尾へ移す {@code defaultProperties} には勝つ（このキーを {@code defaultProperties} で渡している箇所は無い）。
 * 本番は {@code application-prod.yml} で swagger-ui 自体を無効にしており、この版は使われない。</p>
 *
 * <p>番人: {@code SwaggerUiWebjarVersionTest}。</p>
 */
public class SwaggerUiWebjarVersionEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    static final String PROPERTY_SOURCE_NAME = "swaggerUiWebjarVersion";
    static final String VERSION_PROPERTY = "springdoc.swagger-ui.version";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String version = new WebJarVersionLocator().version("swagger-ui");
        if (version == null) {
            // swagger-ui の webjar がクラスパスに無い構成では何もしない（springdoc も UI を配れない）
            return;
        }
        environment.getPropertySources().addLast(
                new MapPropertySource(PROPERTY_SOURCE_NAME, Map.of(VERSION_PROPERTY, version)));
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
