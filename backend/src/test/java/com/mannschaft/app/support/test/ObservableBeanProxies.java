package com.mannschaft.app.support.test;

import com.mannschaft.app.auth.repository.UserEmailRepositoryImpl;
import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService;
import java.util.List;
import java.util.Set;
import org.mockito.Mockito;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.core.Ordered;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.context.ContextConfigurationAttributes;
import org.springframework.test.context.ContextCustomizer;
import org.springframework.test.context.ContextCustomizerFactory;
import org.springframework.test.context.MergedContextConfiguration;

/**
 * テスト用: AOP proxy にならない実 Bean を、委譲するだけの Spring AOP proxy（advisor なし）で包み、試験が
 * {@link Advised#addAdvisor} で呼出を一時観測できるようにする（CMP-260909-2152 α）。
 *
 * <p>対象は {@link #TARGETS} に列挙した型だけ。{@link ShiftBudgetConsumptionService} は記録・取消の TX を
 * {@code TransactionTemplate}（名前付き REQUIRES_NEW・ロック集合不一致の再試行）で持ち {@code @Transactional} を付けないため、
 * 本番では proxy にならない。{@code ShiftBudgetPublicationGenerationIT} は実 proxy への advisor 追加で配送を観測する。</p>
 *
 * <h2>なぜ BeanOverride（{@code @MockitoSpyBean}）を使わないか</h2>
 * <p>{@link PasswordMatchCounter} と同じ理由。テストクラス固有の {@code @MockitoSpyBean} は構成キーを1つ増やし、規約 31 の
 * ラチェット（{@code ContextOverrideCensusGuardTest}）が red にする。本 customizer は spring.factories で全テストコンテキストに一様に載り、
 * 全インスタンスが等価なので構成キーを増やさない。</p>
 *
 * <h2>挙動</h2>
 * <ul>
 *   <li>advisor を持たないクラス proxy で、全メソッドを実 Bean へそのまま委譲する（自己呼出しは従来どおり proxy を通らない）。</li>
 *   <li>既に proxy（{@link Advised}）の Bean・Mockito の mock / spy は包まない。</li>
 * </ul>
 */
public final class ObservableBeanProxies {

    /** 委譲 proxy で包む型。 */
    static final Set<Class<?>> TARGETS = Set.of(ShiftBudgetConsumptionService.class, UserEmailRepositoryImpl.class,
            // CMP-261218-1621: 公開コメントの作者照会の障害注入（PublicPostCommentAuthorIdContractIT の AC-9）。
            // {@code @Transactional} を持たず本番では proxy にならないため、委譲 proxy で包む。
            UserStatusLookupService.class);

    private ObservableBeanProxies() {
    }

    /** 対象型の実 Bean だけを委譲 proxy で包む。 */
    static final class WrappingPostProcessor implements BeanPostProcessor, Ordered {
        /**
         * 最後に走らせる。プログラムから addBeanPostProcessor した BPP は Ordered を無視して常に先頭で走るため、
         * そのまま登録すると {@code @MockitoSpyBean}（BeanOverride の BPP）より先に実 Bean を包み、spy が proxy の
         * さらに外側に付いて注入物が mock でなくなる。Bean 定義として登録し最低優先にして、spy 化の後に判定させる。
         */
        @Override
        public int getOrder() {
            return Ordered.LOWEST_PRECEDENCE;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
            if (!TARGETS.contains(bean.getClass()) || bean instanceof Advised || Mockito.mockingDetails(bean).isMock()) {
                return bean;
            }
            ProxyFactory factory = new ProxyFactory(bean);
            factory.setProxyTargetClass(true);
            return factory.getProxy(bean.getClass().getClassLoader());
        }
    }

    /** refresh の直前に BeanPostProcessor を登録する customizer。全インスタンス等価で MCC を割らない。 */
    public static final class Customizer implements ContextCustomizer {
        @Override
        public void customizeContext(ConfigurableApplicationContext context, MergedContextConfiguration mergedConfig) {
            ((BeanDefinitionRegistry) context.getBeanFactory()).registerBeanDefinition(
                    WrappingPostProcessor.class.getName(), new RootBeanDefinition(WrappingPostProcessor.class));
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Customizer;
        }

        @Override
        public int hashCode() {
            return Customizer.class.hashCode();
        }
    }

    /** spring.factories（ContextCustomizerFactory）で登録する。 */
    public static final class Factory implements ContextCustomizerFactory {
        @Override
        public ContextCustomizer createContextCustomizer(Class<?> testClass,
                List<ContextConfigurationAttributes> configAttributes) {
            return new Customizer();
        }
    }
}
