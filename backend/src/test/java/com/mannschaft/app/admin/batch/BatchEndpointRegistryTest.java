package com.mannschaft.app.admin.batch;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.aop.framework.autoproxy.BeanNameAutoProxyCreator;
import org.springframework.aop.scope.ScopedProxyUtils;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.BeanDefinitionHolder;
import org.springframework.beans.factory.support.ChildBeanDefinition;
import org.springframework.beans.factory.support.GenericBeanDefinition;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link BatchEndpointRegistry} の単体テスト。
 *
 * <p>本テストでは Spring の最小コンテナを {@link AnnotationConfigApplicationContext} で起動し、
 * {@link BatchEndpoint} 付きメソッドの収集・重複検出を検証する。</p>
 */
@DisplayName("BatchEndpointRegistry 単体テスト")
class BatchEndpointRegistryTest {

    @Test
    @DisplayName("@BatchEndpoint 付きメソッドが収集される")
    void shouldCollectAnnotatedMethods() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.register(RegistryOnlyConfig.class, SampleBatchBean.class);
            ctx.refresh();

            BatchEndpointRegistry registry = ctx.getBean(BatchEndpointRegistry.class);
            List<BatchEndpointDescriptor> list = registry.listAll();
            assertThat(list).hasSize(2);
            assertThat(registry.find("sample-foo")).isPresent();
            assertThat(registry.find("sample-bar")).isPresent();
            assertThat(registry.find("unknown")).isEmpty();

            BatchEndpointDescriptor foo = registry.find("sample-foo").orElseThrow();
            assertThat(foo.name()).isEqualTo("sample-foo");
            assertThat(foo.description()).isEqualTo("foo desc");
            assertThat(foo.method().getName()).isEqualTo("foo");
        }
    }

    @Test
    @DisplayName("重複 name で FAIL FAST する")
    void shouldFailFastOnDuplicateName() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.register(RegistryOnlyConfig.class, DuplicateNameBeanA.class, DuplicateNameBeanB.class);
            assertThatThrownBy(ctx::refresh)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("dup-name");
        }
    }

    @Test
    @DisplayName("invoke で対象メソッドが呼ばれる")
    void shouldInvokeMethodByName() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.register(RegistryOnlyConfig.class, SampleBatchBean.class);
            ctx.refresh();
            SampleBatchBean bean = ctx.getBean(SampleBatchBean.class);
            BatchEndpointRegistry registry = ctx.getBean(BatchEndpointRegistry.class);

            registry.invoke("sample-foo");
            assertThat(bean.fooCalled).isTrue();
        }
    }

    @Test
    @DisplayName("未登録 name の invoke は IllegalArgumentException")
    void shouldThrowOnUnknownInvoke() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.register(RegistryOnlyConfig.class, SampleBatchBean.class);
            ctx.refresh();
            BatchEndpointRegistry registry = ctx.getBean(BatchEndpointRegistry.class);
            assertThatThrownBy(() -> registry.invoke("ghost"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    /**
     * 走査無効化のプロパティキー。
     *
     * <p>{@link BatchEndpointRegistry} の {@code @Value} 式と
     * {@code application-openapi-gen.yml} の両方と突き合わせるため、ここで定数化する。</p>
     */
    private static final String SCAN_ENABLED_KEY = "mannschaft.batch.registry.scan-enabled";

    /** {@code openapi-gen} プロファイルの設定ファイル（走査無効化の正本）。 */
    private static final String OPENAPI_GEN_YAML = "application-openapi-gen.yml";

    @Test
    @DisplayName("プロパティで false を与えると走査せず、遅延 Bean も生成しない")
    void shouldSkipScanWhenDisabledByProperty() {
        LazyProbeBean.instantiated = false;
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            // コンストラクタに直接 false を渡すのではなく、プロパティのバインドから通して検証する。
            // こうしないと @Value 式のキー名が誤っていてもテストが通ってしまう。
            ctx.getEnvironment().getPropertySources().addFirst(
                    new MapPropertySource("test", Map.of(SCAN_ENABLED_KEY, "false")));
            ctx.register(PlaceholderConfig.class, LazyProbeConfig.class,
                    BatchEndpointRegistry.class, SampleBatchBean.class);
            ctx.refresh();

            BatchEndpointRegistry registry = ctx.getBean(BatchEndpointRegistry.class);
            assertThat(registry.listAll()).isEmpty();
            assertThat(registry.find("sample-foo")).isEmpty();
            // 走査が @Lazy Bean を強制生成していないこと（起動時間削減の実体はここ）
            assertThat(LazyProbeBean.instantiated).isFalse();
        }
    }

    @Test
    @DisplayName("実ファイル application-openapi-gen.yml の設定で走査が止まる（キー名の綴り違いを検出する）")
    void shouldSkipScanWithActualOpenapiGenYaml() throws IOException {
        LazyProbeBean.instantiated = false;
        List<PropertySource<?>> yaml = new YamlPropertySourceLoader()
                .load(OPENAPI_GEN_YAML, new ClassPathResource(OPENAPI_GEN_YAML));
        assertThat(yaml).as("%s が読み込めること", OPENAPI_GEN_YAML).isNotEmpty();

        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            // 設定ファイルの実体をそのまま環境に載せる。
            // yml 側のキーを書き間違えたり消したりすると、既定 true にフォールバックして
            // このテストが落ちる（= 起動 30 分のうち 22 分の削減が静かに失われる経路を検出する）。
            yaml.forEach(ps -> ctx.getEnvironment().getPropertySources().addFirst(ps));
            ctx.register(PlaceholderConfig.class, LazyProbeConfig.class,
                    BatchEndpointRegistry.class, SampleBatchBean.class);
            ctx.refresh();

            BatchEndpointRegistry registry = ctx.getBean(BatchEndpointRegistry.class);
            assertThat(registry.listAll())
                    .as("%s が %s=false を与えていること", OPENAPI_GEN_YAML, SCAN_ENABLED_KEY)
                    .isEmpty();
            assertThat(LazyProbeBean.instantiated).isFalse();
        }
    }

    @Test
    @DisplayName("プロパティで true を与えると走査するが、@Lazy Bean は生成しない")
    void shouldScanWithoutCreatingLazyBeansWhenEnabledByProperty() {
        LazyProbeBean.instantiated = false;
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.getEnvironment().getPropertySources().addFirst(
                    new MapPropertySource("test", Map.of(SCAN_ENABLED_KEY, "true")));
            ctx.register(PlaceholderConfig.class, LazyProbeConfig.class,
                    BatchEndpointRegistry.class, SampleBatchBean.class);
            ctx.refresh();

            BatchEndpointRegistry registry = ctx.getBean(BatchEndpointRegistry.class);
            assertThat(registry.listAll()).hasSize(2);
            // 未生成の Bean は型だけで調べるため、走査が有効でも @Lazy Bean は未生成のまま
            assertThat(LazyProbeBean.instantiated).isFalse();
        }
    }

    @Test
    @DisplayName("対象が0件なら空一覧で起動する")
    void shouldStartWithEmptyListWhenNoBatchExists() {
        try (AnnotationConfigApplicationContext ctx = start(LazyProbeConfig.class)) {
            assertThat(ctx.getBean(BatchEndpointRegistry.class).listAll()).isEmpty();
        }
    }

    @Test
    @DisplayName("lock名は @SchedulerLock の name、注釈が無ければ null になる")
    void shouldResolveSchedulerLockName() {
        try (AnnotationConfigApplicationContext ctx = start(LockedBatchBean.class)) {
            BatchEndpointRegistry registry = ctx.getBean(BatchEndpointRegistry.class);
            assertThat(registry.find("locked").orElseThrow().schedulerLockName()).isEqualTo("locked-lock");
            assertThat(registry.find("unlocked").orElseThrow().schedulerLockName()).isNull();
        }
    }

    @Test
    @DisplayName("登録順は Bean 定義順で、生成済みと未生成が混ざっても変わらない")
    void shouldKeepBeanDefinitionOrder() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.registerBean("registry", BatchEndpointRegistry.class, () -> new BatchEndpointRegistry(ctx, true));
            ctx.registerBean("first", DuplicateNameBeanA.class);
            ctx.registerBean("second", OnDemandBatch.class, definition -> definition.setLazyInit(true));
            ctx.registerBean("third", ThirdBatch.class);
            ctx.refresh();

            assertThat(ctx.getBean(BatchEndpointRegistry.class).listAll())
                    .extracting(BatchEndpointDescriptor::beanName)
                    .containsExactly("first", "second", "third");
        }
    }

    @ParameterizedTest
    @ValueSource(classes = {EmptyNameBean.class, BlankNameBean.class})
    @DisplayName("name が空文字・空白だけなら起動失敗する")
    void shouldFailFastOnBlankName(Class<?> beanClass) {
        assertThatThrownBy(() -> start(beanClass))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("name() が空");
    }

    @Test
    @DisplayName("引数ありメソッドの invoke は IllegalStateException")
    void shouldRejectInvokeWithParameters() {
        try (AnnotationConfigApplicationContext ctx = start(ParameterizedBatchBean.class)) {
            BatchEndpointRegistry registry = ctx.getBean(BatchEndpointRegistry.class);
            assertThatThrownBy(() -> registry.invoke("with-argument"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("引数なし");
        }
    }

    @Test
    @DisplayName("遅延 Bean のバッチは生成せずに登録し、初回の invoke で生成して AOP 経由で動かす")
    void shouldCreateLazyBatchOnFirstInvokeThroughAop() {
        OnDemandBatch.created.set(0);
        try (AnnotationConfigApplicationContext ctx =
                     start(ClassProxyConfig.class, LazyBatchConfig.class)) {
            BatchEndpointRegistry registry = ctx.getBean(BatchEndpointRegistry.class);
            CallCounter counter = ctx.getBean(CallCounter.class);
            assertThat(registry.find("on-demand")).isPresent();
            assertThat(OnDemandBatch.created).hasValue(0);

            registry.invoke("on-demand");

            assertThat(OnDemandBatch.created).hasValue(1);
            assertThat(counter.calls).hasValue(1);
            assertThat(AopUtils.isCglibProxy(ctx.getBean("proxiedLazyBatch"))).isTrue();
        }
    }

    @Test
    @DisplayName("CGLIB proxy の Bean からバッチを拾い、proxy 経由で実行する")
    void shouldCollectFromCglibProxy() {
        try (AnnotationConfigApplicationContext ctx =
                     start(ClassProxyConfig.class, ProxiedBatchConfig.class)) {
            assertThat(AopUtils.isCglibProxy(ctx.getBean("proxiedBatch"))).isTrue();
            assertCollectedAndInvokedThroughProxy(ctx);
        }
    }

    @Test
    @DisplayName("JDK proxy の Bean から実装クラス側のバッチを拾い、proxy 経由で実行する")
    void shouldCollectFromJdkProxy() {
        try (AnnotationConfigApplicationContext ctx =
                     start(InterfaceProxyConfig.class, ProxiedBatchConfig.class)) {
            assertThat(AopUtils.isJdkDynamicProxy(ctx.getBean("proxiedBatch"))).isTrue();
            assertCollectedAndInvokedThroughProxy(ctx);
        }
    }

    private static void assertCollectedAndInvokedThroughProxy(AnnotationConfigApplicationContext ctx) {
        BatchEndpointRegistry registry = ctx.getBean(BatchEndpointRegistry.class);
        BatchEndpointDescriptor descriptor = registry.find("contract-batch").orElseThrow();
        assertThat(descriptor.beanName()).isEqualTo("proxiedBatch");
        assertThat(descriptor.method().getDeclaringClass()).isEqualTo(ContractBatchImpl.class);

        registry.invoke("contract-batch");

        assertThat(ctx.getBean(CallCounter.class).calls).hasValue(1);
    }

    @Test
    @DisplayName("@Bean の宣言型が interface でも、生成済みなら実体のクラスからバッチを拾う")
    void shouldCollectFromBeanMethodDeclaringInterface() {
        try (AnnotationConfigApplicationContext ctx = start(ProxiedBatchConfig.class)) {
            assertThat(ctx.getBean(BatchEndpointRegistry.class).find("contract-batch").orElseThrow().beanName())
                    .isEqualTo("proxiedBatch");
        }
    }

    @Test
    @DisplayName("FactoryBean の産物からバッチを拾い、実行できる")
    void shouldCollectFromFactoryBeanProduct() {
        try (AnnotationConfigApplicationContext ctx = start(BatchFactory.class)) {
            assertFactoryProductCollected(ctx);
        }
    }

    @Test
    @DisplayName("未生成の FactoryBean は生成せず、宣言された産物の型からバッチを拾う")
    void shouldCollectFromLazyFactoryBeanWithoutCreatingIt() {
        BatchFactory.created.set(0);
        FactoryProduct.created.set(0);
        try (AnnotationConfigApplicationContext ctx = start(LazyFactoryConfig.class)) {
            BatchEndpointRegistry registry = ctx.getBean(BatchEndpointRegistry.class);
            assertThat(registry.find("factory-product")).isPresent();
            assertThat(BatchFactory.created).hasValue(0);
            assertThat(FactoryProduct.created).hasValue(0);

            registry.invoke("factory-product");

            assertThat(BatchFactory.created).hasValue(1);
            assertThat(FactoryProduct.created).hasValue(1);
            assertThat(ctx.getBean(FactoryProduct.class).calls).hasValue(1);
        }
    }

    private static void assertFactoryProductCollected(AnnotationConfigApplicationContext ctx) {
        BatchEndpointRegistry registry = ctx.getBean(BatchEndpointRegistry.class);
        BatchEndpointDescriptor descriptor = registry.find("factory-product").orElseThrow();
        FactoryProduct product = (FactoryProduct) ctx.getBean(descriptor.beanName());

        registry.invoke("factory-product");

        assertThat(product.calls).hasValue(1);
    }

    @Test
    @DisplayName("scoped proxy は実体と二重に数えず、proxy 側の Bean 名で1件だけ登録する")
    void shouldCollectScopedProxyOnceUnderProxyName() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            // 実体のスコープは有効でないため、変更前は実体側の取得に失敗し proxy 側だけが載っていた。
            RootBeanDefinition target = new RootBeanDefinition(OnDemandBatch.class);
            target.setScope("request");
            BeanDefinitionHolder proxy = ScopedProxyUtils.createScopedProxy(
                    new BeanDefinitionHolder(target, "scopedBatch"), ctx, true);
            ctx.registerBeanDefinition(proxy.getBeanName(), proxy.getBeanDefinition());
            ctx.register(RegistryOnlyConfig.class);
            ctx.refresh();

            assertThat(ctx.getBean(BatchEndpointRegistry.class).listAll())
                    .extracting(BatchEndpointDescriptor::beanName)
                    .containsExactly("scopedBatch");
        }
    }

    @Test
    @DisplayName("abstract な定義は登録せず、具体の子だけを登録する")
    void shouldIgnoreAbstractDefinition() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            RootBeanDefinition template = new RootBeanDefinition(OnDemandBatch.class);
            template.setAbstract(true);
            ctx.registerBeanDefinition("template", template);
            ctx.registerBeanDefinition("concrete", new ChildBeanDefinition("template"));
            ctx.register(RegistryOnlyConfig.class);
            ctx.refresh();

            assertThat(ctx.getBean(BatchEndpointRegistry.class).listAll())
                    .extracting(BatchEndpointDescriptor::beanName)
                    .containsExactly("concrete");
        }
    }

    @Test
    @DisplayName("型が判定できない Bean があっても起動し、その Bean 名を1行にまとめて記録する")
    void shouldLogBeanNamesWhoseTypeIsUnknown() {
        Logger logger = (Logger) LoggerFactory.getLogger(BatchEndpointRegistry.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        // クラスを読めない定義は、注釈処理を持つコンテキストでは Spring 自身の型検索が先に失敗する。
        // 走査の扱いだけを見るため、注釈処理の無いコンテキストに直接登録する。
        try (GenericApplicationContext ctx = new GenericApplicationContext()) {
            ctx.registerBean("registry", BatchEndpointRegistry.class, () -> new BatchEndpointRegistry(ctx, true));
            ctx.registerBean("sample", SampleBatchBean.class);
            // 型 null（産物の型を宣言しない FactoryBean）と、型の解決で例外になる定義の両方を置く。
            ctx.registerBean("unknownProduct", UnknownProductFactory.class);
            GenericBeanDefinition missingClass = new GenericBeanDefinition();
            missingClass.setBeanClassName("com.mannschaft.app.admin.batch.MissingBatchClass");
            missingClass.setLazyInit(true);
            ctx.registerBeanDefinition("missingClassBean", missingClass);
            ctx.refresh();

            assertThat(ctx.getBean("registry", BatchEndpointRegistry.class).listAll()).hasSize(2);
            assertThat(appender.list)
                    .filteredOn(event -> event.getLevel() == Level.WARN)
                    .singleElement()
                    .satisfies(event -> assertThat(event.getFormattedMessage())
                            .contains("unknownProduct", "missingClassBean"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private static AnnotationConfigApplicationContext start(Class<?>... beanClasses) {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        try {
            ctx.register(RegistryOnlyConfig.class);
            ctx.register(beanClasses);
            ctx.refresh();
            return ctx;
        } catch (RuntimeException ex) {
            ctx.close();
            throw ex;
        }
    }

    @Test
    @DisplayName("scan-enabled 未指定なら既定 true として走査する")
    void shouldDefaultToEnabledWhenPropertyAbsent() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.register(PlaceholderConfig.class, BatchEndpointRegistry.class, SampleBatchBean.class);
            ctx.refresh();

            BatchEndpointRegistry registry = ctx.getBean(BatchEndpointRegistry.class);
            assertThat(registry.listAll()).hasSize(2);
        }
    }

    /** {@code @Value} のプロパティ解決を有効にするための設定。 */
    @Configuration
    static class PlaceholderConfig {
        @Bean
        public static PropertySourcesPlaceholderConfigurer propertySourcesPlaceholderConfigurer() {
            return new PropertySourcesPlaceholderConfigurer();
        }
    }

    /** 走査が遅延 Bean を強制生成するかどうかを観測するための設定。 */
    @Configuration
    static class LazyProbeConfig {
        @Bean
        @Lazy
        public LazyProbeBean lazyProbeBean() {
            return new LazyProbeBean();
        }
    }

    /** 走査が遅延 Bean を強制生成するかどうかを観測するための Bean。 */
    static class LazyProbeBean {
        static boolean instantiated = false;

        LazyProbeBean() {
            instantiated = true;
        }
    }

    /** Registry だけを Bean 登録する最小コンテナ設定。 */
    @Configuration
    static class RegistryOnlyConfig {
        @Bean
        public BatchEndpointRegistry batchEndpointRegistry(GenericApplicationContext context) {
            return new BatchEndpointRegistry(context, true);
        }
    }

    @Component
    static class SampleBatchBean {
        boolean fooCalled = false;
        boolean barCalled = false;

        @Scheduled(fixedDelay = Long.MAX_VALUE)
        @BatchEndpoint(name = "sample-foo", description = "foo desc")
        public void foo() {
            fooCalled = true;
        }

        @Scheduled(fixedDelay = Long.MAX_VALUE)
        @BatchEndpoint(name = "sample-bar")
        public void bar() {
            barCalled = true;
        }
    }

    /** proxy を通った呼び出しの回数。 */
    static class CallCounter implements MethodInterceptor {
        final AtomicInteger calls = new AtomicInteger();

        @Override
        public Object invoke(MethodInvocation invocation) throws Throwable {
            calls.incrementAndGet();
            return invocation.proceed();
        }
    }

    @Configuration
    static class ClassProxyConfig {
        @Bean
        static CallCounter callCounter() {
            return new CallCounter();
        }

        @Bean
        static BeanNameAutoProxyCreator autoProxyCreator() {
            return proxyCreator(true);
        }
    }

    @Configuration
    static class InterfaceProxyConfig {
        @Bean
        static CallCounter callCounter() {
            return new CallCounter();
        }

        @Bean
        static BeanNameAutoProxyCreator autoProxyCreator() {
            return proxyCreator(false);
        }
    }

    private static BeanNameAutoProxyCreator proxyCreator(boolean proxyTargetClass) {
        BeanNameAutoProxyCreator creator = new BeanNameAutoProxyCreator();
        creator.setBeanNames("proxied*");
        creator.setInterceptorNames("callCounter");
        creator.setProxyTargetClass(proxyTargetClass);
        return creator;
    }

    interface ContractBatch {
        void run();
    }

    static class ContractBatchImpl implements ContractBatch {
        @Override
        @BatchEndpoint(name = "contract-batch")
        public void run() {
        }
    }

    @Configuration
    static class ProxiedBatchConfig {
        @Bean
        ContractBatch proxiedBatch() {
            return new ContractBatchImpl();
        }
    }

    static class OnDemandBatch {
        static final AtomicInteger created = new AtomicInteger();

        @BatchEndpoint(name = "on-demand")
        public void run() {
        }
    }

    @Configuration
    static class LazyBatchConfig {
        @Bean
        @Lazy
        OnDemandBatch proxiedLazyBatch() {
            OnDemandBatch.created.incrementAndGet();
            return new OnDemandBatch();
        }
    }

    static class FactoryProduct {
        static final AtomicInteger created = new AtomicInteger();
        final AtomicInteger calls = new AtomicInteger();

        FactoryProduct() {
            created.incrementAndGet();
        }

        @BatchEndpoint(name = "factory-product")
        public void run() {
            calls.incrementAndGet();
        }
    }

    static class BatchFactory implements FactoryBean<FactoryProduct> {
        static final AtomicInteger created = new AtomicInteger();

        BatchFactory() {
            created.incrementAndGet();
        }

        @Override
        public FactoryProduct getObject() {
            return new FactoryProduct();
        }

        @Override
        public Class<?> getObjectType() {
            return FactoryProduct.class;
        }
    }

    @Configuration
    static class LazyFactoryConfig {
        @Bean
        @Lazy
        BatchFactory lazyFactory() {
            return new BatchFactory();
        }
    }

    static class UnknownProductFactory implements FactoryBean<Object> {
        @Override
        public Object getObject() {
            return new Object();
        }

        @Override
        public Class<?> getObjectType() {
            return null;
        }
    }

    static class LockedBatchBean {
        @BatchEndpoint(name = "locked")
        @SchedulerLock(name = "locked-lock")
        public void locked() {
        }

        @BatchEndpoint(name = "unlocked")
        public void unlocked() {
        }
    }

    static class ThirdBatch {
        @BatchEndpoint(name = "third-batch")
        public void run() {
        }
    }

    static class EmptyNameBean {
        @BatchEndpoint(name = "")
        public void run() {
        }
    }

    static class BlankNameBean {
        @BatchEndpoint(name = "  ")
        public void run() {
        }
    }

    static class ParameterizedBatchBean {
        @BatchEndpoint(name = "with-argument")
        public void run(String argument) {
        }
    }

    @Component
    static class DuplicateNameBeanA {
        @BatchEndpoint(name = "dup-name")
        public void a() {
        }
    }

    @Component
    static class DuplicateNameBeanB {
        @BatchEndpoint(name = "dup-name")
        public void b() {
        }
    }

    // Spring が @Configuration をスキャンしなくても Bean Definition を持つよう、Component を Bean 登録するためのヘルパー。
    static {
        // no-op: 何もしない (register() で直接渡しているため不要)
    }

    // BeanDefinition の存在を assert したい時に使う static helper (今回未使用)
    @SuppressWarnings("unused")
    private static void assertHasBean(GenericApplicationContext ctx, String name) {
        BeanDefinition def = ctx.getBeanDefinition(name);
        assertThat(def).isNotNull();
    }
}
