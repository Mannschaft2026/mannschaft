package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.admin.service.FeatureFlagService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ExtendedScopeGate}（陣 A3-0）の単体試験。
 *
 * <p>範囲内のコードが「範囲外機能が閉じているか」を尋ねる唯一の入口。判定は既存の閉鎖実装
 * （{@link FeatureGateAspect} のクラス単位 {@code @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")}、
 * {@code BackgroundFeaturePolicyEvaluator}、STOMP の閉鎖）と同じく {@link FeatureFlagService#isEnabled}
 * （{@code featureFlags} キャッシュ経由、行なし＝フェイルクローズ）に委ねる。独自の判定・独自のキャッシュは持たない。</p>
 */
@DisplayName("ExtendedScopeGate: 範囲外機能の閉鎖判定（陣 A3-0）")
class ExtendedScopeGateTest {

    @Test
    @DisplayName("閉鎖キーの名前はテストの札・A1 の閉鎖キーと同じ FEATURE_EXTENDED_SCOPE_ENABLED")
    void 閉鎖キーは一つ() {
        assertThat(ExtendedScopeGate.CLOSURE_KEY)
                .isEqualTo("FEATURE_EXTENDED_SCOPE_ENABLED")
                .isEqualTo(ExtendedScopeClosed.CLOSURE_KEY);
    }

    @ParameterizedTest(name = "isEnabled={0} → isOpen={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("isOpen は FeatureFlagService.isEnabled(閉鎖キー) をそのまま返す（キャッシュ経由の同じ経路）")
    void isOpenはフラグサービスに委ねる(boolean enabled) {
        FeatureFlagService flags = mock(FeatureFlagService.class);
        when(flags.isEnabled(ExtendedScopeGate.CLOSURE_KEY)).thenReturn(enabled);

        ExtendedScopeGate gate = new ExtendedScopeGate(flags);

        assertThat(gate.isOpen()).isEqualTo(enabled);
        assertThat(gate.isClosed()).isEqualTo(!enabled);
        verify(flags, times(2)).isEnabled(ExtendedScopeGate.CLOSURE_KEY);
    }

    @Test
    @DisplayName("閉鎖キー以外のキーを読まない（機能別キーの判定は混ぜない）")
    void 閉鎖キー以外は読まない() {
        FeatureFlagService flags = mock(FeatureFlagService.class);
        when(flags.isEnabled(anyString())).thenReturn(true);

        new ExtendedScopeGate(flags).isOpen();

        verify(flags).isEnabled(ExtendedScopeGate.CLOSURE_KEY);
        verify(flags, never()).isEnabled("FEATURE_BILLING_PAYMENT_ENABLED");
    }

    @ParameterizedTest(name = "閉鎖キー={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("判定は FeatureGateAspect（クラス単位の閉鎖キーだけを持つ Controller）と一致する: 閉じていれば 403、開いていれば通す")
    void FeatureGateAspectと判定が一致する(boolean enabled) throws Throwable {
        FeatureFlagService flags = mock(FeatureFlagService.class);
        when(flags.isEnabled(ExtendedScopeGate.CLOSURE_KEY)).thenReturn(enabled);
        ExtendedScopeGate gate = new ExtendedScopeGate(flags);
        FeatureGateAspect aspect = new FeatureGateAspect(flags);

        ClosedByScopeController target = new ClosedByScopeController();
        Method method = ClosedByScopeController.class.getMethod("handle");
        MethodSignature signature = mock(MethodSignature.class);
        when(signature.getMethod()).thenReturn(method);
        ProceedingJoinPoint pjp = mock(ProceedingJoinPoint.class);
        when(pjp.getSignature()).thenReturn(signature);
        when(pjp.getTarget()).thenReturn(target);
        when(pjp.proceed()).thenReturn("ok");

        if (gate.isOpen()) {
            assertThat(aspect.gate(pjp)).isEqualTo("ok");
        } else {
            assertThatThrownBy(() -> aspect.gate(pjp))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(FeatureGateErrorCode.FEATURE_GATE_001);
        }
    }

    /** 範囲外 Controller と同じ形（クラス単位に閉鎖キーだけ）。 */
    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
    static class ClosedByScopeController {
        public String handle() {
            return "ok";
        }
    }
}
