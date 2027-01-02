package com.mannschaft.app.admin.batch;

import static org.assertj.core.api.Assertions.assertThat;

import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.core.MethodIntrospector;
import org.springframework.core.annotation.AnnotatedElementUtils;

/**
 * 実コンテキストのバッチ登録一覧が、全 Bean を生成して調べる集め方の結果と完全に一致することを固定する。
 *
 * <p>生成前の型だけでは判定できないバッチ（宣言型が interface の遅延 Bean など）が将来増えて
 * 登録から漏れた場合も、ここで差として現れる。</p>
 */
@DisplayName("BatchEndpointRegistry 実コンテキストの登録一覧")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BatchEndpointRegistryCatalogIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private BatchEndpointRegistry registry;

    @Autowired
    private ApplicationContext applicationContext;

    @Test
    @DisplayName("name・説明・bean名・メソッド・lock名・登録順が、全 Bean を生成して集めた結果と一致する")
    void shouldMatchCatalogCollectedFromInstantiatedBeans() {
        // 基準側の走査は未生成の Bean を作るため、比較対象の一覧を先に取り出す。
        List<BatchEndpointDescriptor> actual = registry.listAll();

        List<BatchEndpointDescriptor> expected = collectFromInstantiatedBeans();

        assertThat(expected).isNotEmpty();
        assertThat(actual).containsExactlyElementsOf(expected);
    }

    /** 全 Bean を getBean して実体のクラスを調べる、基準となる集め方。 */
    private List<BatchEndpointDescriptor> collectFromInstantiatedBeans() {
        List<BatchEndpointDescriptor> collected = new ArrayList<>();
        for (String beanName : applicationContext.getBeanDefinitionNames()) {
            Object bean;
            try {
                bean = applicationContext.getBean(beanName);
            } catch (BeansException ex) {
                // request スコープの実体など、ここで取得できない Bean は基準側でも対象外。
                continue;
            }
            Map<Method, BatchEndpoint> methods = MethodIntrospector.selectMethods(
                    AopUtils.getTargetClass(bean),
                    (MethodIntrospector.MetadataLookup<BatchEndpoint>) method ->
                            AnnotatedElementUtils.findMergedAnnotation(method, BatchEndpoint.class));
            methods.forEach((method, endpoint) -> {
                SchedulerLock lock = AnnotatedElementUtils.findMergedAnnotation(method, SchedulerLock.class);
                collected.add(new BatchEndpointDescriptor(endpoint.name(), endpoint.description(),
                        beanName, method, lock == null ? null : lock.name()));
            });
        }
        return collected;
    }
}
