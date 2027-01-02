package com.mannschaft.app.support.test;

import org.springframework.aop.framework.Advised;
import org.springframework.beans.factory.BeanFactory;

/**
 * 全ての注入先が最後に通る、Repository Bean 本体の proxy を取り出す。
 *
 * <p>test プロファイルは Repository を遅延生成する（{@code bootstrap-mode: lazy}）。このとき {@code @Autowired} で受け取るのは
 * 注入箇所ごとに別の遅延 proxy で、そこへ advisor を足しても Service の呼び出しには届かない。呼び出しを観測・停止する
 * 試験は、必ずこの道具で取った本体へ足し、同じ本体から除くこと。</p>
 */
public final class SharedRepositoryProxy {

    private SharedRepositoryProxy() {
    }

    /** {@code repositoryType} の Bean 本体を {@link Advised} として返す。遅延 proxy や proxy でない Bean なら失敗する。 */
    public static Advised of(BeanFactory beanFactory, Class<?> repositoryType) {
        Object bean = beanFactory.getBean(repositoryType);
        if (!(bean instanceof Advised advised)) {
            throw new IllegalStateException("Repository が Spring の proxy ではありません: " + repositoryType.getName());
        }
        if (isInjectionPointProxy(bean)) {
            throw new IllegalStateException("注入箇所ごとの遅延 proxy です: " + repositoryType.getName());
        }
        return advised;
    }

    /** 注入箇所ごとの遅延 proxy か（呼び出しのたびに本体を引くため、TargetSource が静的でない）。 */
    static boolean isInjectionPointProxy(Object candidate) {
        return candidate instanceof Advised advised && !advised.getTargetSource().isStatic();
    }
}
