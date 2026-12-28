package com.mannschaft.app.support.test;

import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.ReflectionUtils;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

/** 実Bean・実SQLを保ち、認可成功直後に1回だけ介入する競合試験用の道具。 */
public final class ScopeLifecycleRaceProbe {
    private ScopeLifecycleRaceProbe() {
    }

    /** context構成を変えず、指定フィールドの実呼出しが成功した後だけ1回介入する。closeで必ず元へ戻す。 */
    public static Interception afterCall(Object owner, String field, String method,
            Predicate<Object[]> matches, Runnable after) {
        Object target = AopTestUtils.getUltimateTargetObject(owner);
        Object original = ReflectionTestUtils.getField(target, field);
        AtomicBoolean invoked = new AtomicBoolean();
        ProxyFactory factory = new ProxyFactory(original);
        factory.setProxyTargetClass(!ReflectionUtils.findField(target.getClass(), field).getType().isInterface());
        factory.addAdvice((MethodInterceptor) call -> {
            Object result = call.proceed();
            if (call.getMethod().getName().equals(method) && matches.test(call.getArguments())
                    && invoked.compareAndSet(false, true)) {
                after.run();
            }
            return result;
        });
        ReflectionTestUtils.setField(target, field, factory.getProxy());
        return new Interception(target, field, original, invoked);
    }

    public record Interception(Object target, String field, Object original, AtomicBoolean invoked)
            implements AutoCloseable {
        @Override
        public void close() {
            ReflectionTestUtils.setField(target, field, original);
        }
    }
}
