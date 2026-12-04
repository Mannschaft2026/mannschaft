package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.admin.service.FeatureFlagService;
import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.core.annotation.OrderUtils;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.authorization.method.AuthorizationInterceptorsOrder;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link FeatureGateAspect} がメソッドセキュリティ（{@code @PreAuthorize}）より先に評価されることの固定
 * （先行リリース戦役 陣 A1・D1）。
 *
 * <p>閉じた機能は誰が叩いても {@code FEATURE_GATE_001} にする（権限の有無・対象の存在を漏らさない）。
 * 本番と同じ構成要素（{@code @EnableAspectJAutoProxy(proxyTargetClass = true)}・{@code @EnableMethodSecurity}
 * （offset 0）・{@link FeatureGateAspect}）だけを載せた最小コンテキストで、拒否されるはずの {@code @PreAuthorize}
 * より先にフラグの拒否が出ることを実測する。</p>
 */
@DisplayName("FeatureGateAspect はメソッドセキュリティより先に評価される（陣A1 D1）")
class FeatureGateMethodSecurityOrderTest {

    private static final String FLAG = "FEATURE_SHIFT_ENABLED";

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("順序の実値: FeatureGateAspect の order は PRE_FILTER・PRE_AUTHORIZE より小さい（外側）")
    void orderValueIsBeforeMethodSecurity() {
        Integer gateOrder = OrderUtils.getOrder(FeatureGateAspect.class);
        assertThat(gateOrder).isNotNull();
        assertThat(gateOrder)
                .isLessThan(AuthorizationInterceptorsOrder.PRE_FILTER.getOrder())
                .isLessThan(AuthorizationInterceptorsOrder.PRE_AUTHORIZE.getOrder());
    }

    @Test
    @DisplayName("フラグ無効なら @PreAuthorize が拒否する主体（権限なし）でも FEATURE_GATE_001 になり、本体は呼ばれない")
    void closedFlagWinsOverPreAuthorizeDenial() {
        try (AnnotationConfigApplicationContext ctx = context(false)) {
            SecurityContextHolder.getContext().setAuthentication(
                    new TestingAuthenticationToken("member", "n/a", "ROLE_USER"));
            GatedTarget target = ctx.getBean(GatedTarget.class);

            assertThatThrownBy(target::adminOnly)
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(FeatureGateErrorCode.FEATURE_GATE_001);
            assertThat(target.invocations).isZero();
        }
    }

    @Test
    @DisplayName("フラグ無効なら未認証でもメソッドセキュリティの認証エラーより先に FEATURE_GATE_001")
    void closedFlagWinsOverMissingAuthentication() {
        try (AnnotationConfigApplicationContext ctx = context(false)) {
            GatedTarget target = ctx.getBean(GatedTarget.class);

            assertThatThrownBy(target::adminOnly)
                    .isInstanceOf(BusinessException.class)
                    .extracting("errorCode")
                    .isEqualTo(FeatureGateErrorCode.FEATURE_GATE_001);
        }
    }

    @Test
    @DisplayName("フラグ有効なら従来どおり @PreAuthorize が拒否する（ゲートは認可を緩めない）")
    void openFlagFallsThroughToPreAuthorize() {
        try (AnnotationConfigApplicationContext ctx = context(true)) {
            SecurityContextHolder.getContext().setAuthentication(
                    new TestingAuthenticationToken("member", "n/a", "ROLE_USER"));
            GatedTarget target = ctx.getBean(GatedTarget.class);

            assertThatThrownBy(target::adminOnly).isInstanceOf(AccessDeniedException.class);
            assertThat(target.invocations).isZero();

            SecurityContextHolder.getContext().setAuthentication(
                    new TestingAuthenticationToken("admin", "n/a", "ROLE_ADMIN"));
            assertThat(target.adminOnly()).isEqualTo("EXECUTED");
        }
    }

    private static AnnotationConfigApplicationContext context(boolean flagEnabled) {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        FeatureFlagService flags = mock(FeatureFlagService.class);
        when(flags.isEnabled(FLAG)).thenReturn(flagEnabled);
        ctx.registerBean(FeatureFlagService.class, () -> flags);
        ctx.register(OrderConfig.class);
        ctx.refresh();
        return ctx;
    }

    @Configuration
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    @EnableMethodSecurity(prePostEnabled = true)
    static class OrderConfig {

        @Bean
        FeatureGateAspect featureGateAspect(FeatureFlagService featureFlagService) {
            return new FeatureGateAspect(featureFlagService);
        }

        @Bean
        GatedTarget gatedTarget() {
            return new GatedTarget();
        }
    }

    @RequireFeature("FEATURE_SHIFT_ENABLED")
    static class GatedTarget {
        int invocations;

        @PreAuthorize("hasRole('ADMIN')")
        public String adminOnly() {
            invocations++;
            return "EXECUTED";
        }
    }
}
