package com.mannschaft.app.admin.batch;

import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.aop.scope.ScopedProxyUtils;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.core.MethodIntrospector;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.stereotype.Component;
import org.springframework.util.ClassUtils;
import org.springframework.util.ReflectionUtils;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * F10.X 第一陣 — {@link BatchEndpoint} 付きメソッドの登録レジストリ。
 *
 * <p>Spring の全 Bean 定義を起動完了時に走査し、{@link BatchEndpoint} が付いたメソッドを
 * {@link BatchEndpointDescriptor} として収集する。生成済みの singleton は実体のクラスを、未生成の Bean は
 * 生成せずに型だけを調べる。そのため遅延 Bean は一覧に載っていても未生成のことがあり、初回の
 * {@link #invoke(String)} で生成される（生成に失敗する Bean なら、その時点で例外になる）。重複した {@link BatchEndpoint#name()} が
 * 検出された場合は {@link IllegalStateException} で起動失敗させる（FAIL FAST）。</p>
 *
 * <p>運用画面からの実機実行や、第二陣以降の REST 起点呼び出しは {@link #invoke(String)} を経由する。
 * リフレクションで Bean のメソッドを呼ぶため、{@code @Transactional} などの AOP は通常通り効く。</p>
 *
 * <p>{@link SmartInitializingSingleton} を実装するのは、遅延でない全シングルトン Bean が生成された後で
 * 走査するためである。宣言型が interface の {@code @Bean} などは実体が無いと実装クラスの注釈を読めず、
 * {@code @PostConstruct} の時点では走査もれが発生するため避ける。</p>
 *
 * <p>同じ理由で、未生成の Bean と FactoryBean の産物は、宣言された型（{@code getObjectType()}）に
 * {@link BatchEndpoint} が見えなければ登録されない。バッチを持つ Bean をそう定義するときは具象型で宣言すること。</p>
 */
@Slf4j
@Component
public class BatchEndpointRegistry implements SmartInitializingSingleton {

    private final ApplicationContext applicationContext;
    private final Map<String, BatchEndpointDescriptor> endpoints = new LinkedHashMap<>();

    /**
     * 全 Bean 走査を行うか。
     *
     * <p>走査は未生成の Bean を作らないので、{@code spring.main.lazy-initialization=true} を打ち消さない。
     * それでも全 Bean 定義の型とメソッドを調べるため、バッチを一度も実行しない用途
     * （{@code openapi-gen} プロファイルでの {@code generateOpenApiDocs}）では無効化できるようにしてある。
     * 既定は有効。</p>
     */
    private final boolean scanEnabled;

    public BatchEndpointRegistry(
            ApplicationContext applicationContext,
            @Value("${mannschaft.batch.registry.scan-enabled:true}") boolean scanEnabled) {
        this.applicationContext = applicationContext;
        this.scanEnabled = scanEnabled;
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (!scanEnabled) {
            log.info("バッチエンドポイント走査は無効化されています（mannschaft.batch.registry.scan-enabled=false）");
            return;
        }
        ConfigurableListableBeanFactory beanFactory =
                (ConfigurableListableBeanFactory) applicationContext.getAutowireCapableBeanFactory();
        List<String> unresolvedBeanNames = new ArrayList<>();
        for (String beanName : beanFactory.getBeanDefinitionNames()) {
            // abstract な親定義は Bean にならない。scoped proxy の実体は proxy 側の名前で1回だけ調べる
            // （実行時に proxy を経由させるため、登録する Bean 名は proxy 側にする）。
            if (beanFactory.getBeanDefinition(beanName).isAbstract() || ScopedProxyUtils.isScopedTarget(beanName)) {
                continue;
            }
            Class<?> targetClass = resolveTargetClass(beanFactory, beanName);
            if (targetClass == null) {
                unresolvedBeanNames.add(beanName);
                continue;
            }
            Map<Method, BatchEndpoint> annotatedMethods = MethodIntrospector.selectMethods(
                    targetClass,
                    (MethodIntrospector.MetadataLookup<BatchEndpoint>) method ->
                            AnnotatedElementUtils.findMergedAnnotation(method, BatchEndpoint.class));
            if (annotatedMethods.isEmpty()) {
                continue;
            }
            for (Map.Entry<Method, BatchEndpoint> entry : annotatedMethods.entrySet()) {
                Method method = entry.getKey();
                BatchEndpoint annotation = entry.getValue();
                String name = annotation.name();
                if (name == null || name.isBlank()) {
                    throw new IllegalStateException(
                            "@BatchEndpoint.name() が空です: " + targetClass.getName() + "#" + method.getName());
                }
                BatchEndpointDescriptor existing = endpoints.get(name);
                if (existing != null) {
                    throw new IllegalStateException(String.format(
                            "@BatchEndpoint name=\"%s\" が重複しています: %s#%s と %s#%s",
                            name,
                            existing.beanName(),
                            existing.method().getName(),
                            beanName,
                            method.getName()));
                }
                SchedulerLock lockAnnotation = AnnotatedElementUtils.findMergedAnnotation(method, SchedulerLock.class);
                String lockName = lockAnnotation != null ? lockAnnotation.name() : null;
                BatchEndpointDescriptor descriptor = new BatchEndpointDescriptor(
                        name, annotation.description(), beanName, method, lockName);
                endpoints.put(name, descriptor);
                log.info("バッチエンドポイント登録: name={}, bean={}, method={}#{}, lock={}",
                        name, beanName, targetClass.getSimpleName(), method.getName(), lockName);
            }
        }
        if (!unresolvedBeanNames.isEmpty()) {
            // 件数によらず起動ごとに1行にまとめる。
            log.warn("型を判定できず、バッチの有無を調べられなかった Bean があります: {}", unresolvedBeanNames);
        }
        log.info("バッチエンドポイント走査完了: 登録数={}", endpoints.size());
    }

    /**
     * Bean を生成せずに、注釈を調べる対象のクラスを求める。
     *
     * @return 対象クラス。判定できなければ {@code null}
     */
    private static Class<?> resolveTargetClass(ConfigurableListableBeanFactory beanFactory, String beanName) {
        // getSingleton は生成済みの実体だけを返す。FactoryBean は自身ではなく産物の型を調べる。
        Object singleton = beanFactory.getSingleton(beanName);
        if (singleton != null && !(singleton instanceof FactoryBean<?>)) {
            return ClassUtils.getUserClass(AopUtils.getTargetClass(singleton));
        }
        String scopedTargetName = ScopedProxyUtils.getTargetBeanName(beanName);
        String typeSource = beanFactory.containsBeanDefinition(scopedTargetName) ? scopedTargetName : beanName;
        try {
            Class<?> predicted = beanFactory.getType(typeSource, false);
            return predicted == null ? null : ClassUtils.getUserClass(predicted);
        } catch (BeansException ex) {
            log.debug("Bean の型を解決できませんでした: beanName={}, ex={}", beanName, ex.toString());
            return null;
        }
    }

    /**
     * 名前でエンドポイントを検索する。
     *
     * @param name {@link BatchEndpoint#name()}
     * @return 該当ディスクリプタ
     */
    public Optional<BatchEndpointDescriptor> find(String name) {
        return Optional.ofNullable(endpoints.get(name));
    }

    /**
     * 登録済みエンドポイント一覧を返す（登録順）。
     *
     * @return ディスクリプタ一覧（不変ビュー）
     */
    public List<BatchEndpointDescriptor> listAll() {
        return Collections.unmodifiableList(new ArrayList<>(endpoints.values()));
    }

    /**
     * 名前で指定したバッチを実行する。
     *
     * <p>該当 Bean のプロキシ経由でメソッドを呼ぶことで {@code @Transactional} や
     * {@link BatchExecutionAspect} が正しく適用される。引数を持つメソッドはサポート外で、
     * 該当した場合は {@link IllegalStateException} を投げる（運用上、バッチは引数なしの想定）。</p>
     *
     * @param name {@link BatchEndpoint#name()}
     * @throws IllegalArgumentException 未登録の name
     * @throws IllegalStateException    引数を持つメソッドだった場合
     */
    public void invoke(String name) {
        BatchEndpointDescriptor descriptor = endpoints.get(name);
        if (descriptor == null) {
            throw new IllegalArgumentException("未登録のバッチエンドポイントです: name=" + name);
        }
        if (descriptor.method().getParameterCount() > 0) {
            throw new IllegalStateException(
                    "@BatchEndpoint メソッドは引数なしである必要があります: name=" + name);
        }
        Object bean = applicationContext.getBean(descriptor.beanName());
        try {
            Method method = ReflectionUtils.findMethod(bean.getClass(), descriptor.method().getName());
            if (method == null) {
                // プロキシ越しに見つからなければ素のターゲットメソッドを使う
                method = descriptor.method();
            }
            ReflectionUtils.makeAccessible(method);
            method.invoke(bean);
        } catch (RuntimeException ex) {
            // 業務例外はそのまま再投げ（BatchExecutionAspect が捕まえる）
            throw ex;
        } catch (Exception ex) {
            // checked 例外は IllegalStateException でラップ（@BatchEndpoint は checked 想定しない）
            throw new IllegalStateException("バッチ実行に失敗しました: name=" + name, ex);
        }
    }
}
