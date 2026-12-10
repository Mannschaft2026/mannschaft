package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

@DisplayName("ExtendedScopeTypeBodyAdvice（陣 A3-5）")
class ExtendedScopeTypeBodyAdviceTest {

    /** scopeType と配列を持つ本文（一括振り分け等の形）。 */
    record Body(Long folderId, List<Long> scopeIds, String scopeType) {
    }

    private static ObjectProvider<ExtendedScopeTypeGuard> noGuard() {
        return new StaticListableBeanFactory().getBeanProvider(ExtendedScopeTypeGuard.class);
    }

    private static ObjectProvider<ExtendedScopeTypeGuard> guardClosed() {
        ExtendedScopeGate gate = mock(ExtendedScopeGate.class);
        given(gate.isClosed()).willReturn(true);
        StaticListableBeanFactory factory = new StaticListableBeanFactory();
        factory.addBean("guard", new ExtendedScopeTypeGuard(gate));
        return factory.getBeanProvider(ExtendedScopeTypeGuard.class);
    }

    @Test
    @DisplayName("範囲内の scopeType は判定 Bean が無くても素通し（スライス試験で 500 にしない）")
    void 範囲内は判定Bean不要() {
        ExtendedScopeTypeBodyAdvice advice = new ExtendedScopeTypeBodyAdvice(noGuard());
        Body body = new Body(10L, List.of(100L, 101L), "TEAM");

        assertThat(advice.afterBodyRead(body, null, null, Body.class, null)).isSameAs(body);
    }

    @Test
    @DisplayName("範囲外の scopeType で判定 Bean が無ければ例外（閉鎖側に倒れる）")
    void 範囲外で判定Beanなしは例外() {
        ExtendedScopeTypeBodyAdvice advice = new ExtendedScopeTypeBodyAdvice(noGuard());
        Body body = new Body(10L, List.of(100L), "VILLAGE");

        assertThatThrownBy(() -> advice.afterBodyRead(body, null, null, Body.class, null))
                .isInstanceOf(NoSuchBeanDefinitionException.class);
    }

    @Test
    @DisplayName("閉鎖中に範囲外の scopeType は FEATURE_GATE_001")
    void 閉鎖中の範囲外は拒否() {
        ExtendedScopeTypeBodyAdvice advice = new ExtendedScopeTypeBodyAdvice(guardClosed());
        Body body = new Body(10L, List.of(100L), "VILLAGE");

        assertThatThrownBy(() -> advice.afterBodyRead(body, null, null, Body.class, null))
                .isInstanceOf(BusinessException.class);
    }
}
