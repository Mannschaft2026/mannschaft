package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.admin.service.FeatureFlagService;
import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.resource.ResourceHttpRequestHandler;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * CMP-261012-2339 AC1: {@code @RequireFeature} を MVC の引数解決より前（{@code preHandle}）で評価する
 * 新ゲート Interceptor の単体試験（試練。Spring コンテキストを起動しない）。
 *
 * <h2>前提にする名前と契約（出陣が実装する）</h2>
 * <ul>
 *   <li>{@value #EVALUATOR}: 公開クラス。公開コンストラクタ {@code (FeatureFlagService)}。クラス単位とメソッド単位の
 *       キーを既存 {@link FeatureGateAspect} と同順（メソッド → クラス）・重複排除で合成し、OFF で短絡して
 *       {@code BusinessException(FEATURE_GATE_001)} を投げる評価部品。</li>
 *   <li>{@value #INTERCEPTOR}: 公開クラス。{@link HandlerInterceptor} を実装し、公開コンストラクタ
 *       {@code (FeatureGateEvaluator)}。{@link HandlerMethod} 以外は素通し、実クラスは {@code AopUtils.getTargetClass}、
 *       実メソッドは {@code AopUtils.getMostSpecificMethod} で解決する。</li>
 *   <li>{@link FeatureGateAspect} は二重防御として残り、同じ評価部品（{@value #EVALUATOR} 型のフィールド）で判定する。
 *       既存の {@code new FeatureGateAspect(FeatureFlagService)} は {@code FeatureGateAspectTest} が使うため維持する。</li>
 * </ul>
 *
 * <h2>試験ソースセットを壊さない</h2>
 * <p>新クラスはまだ無いので、名前で引き（{@link Class#forName}）、無ければ理由を書いて fail させる。
 * 直接参照するとテストソースセット全体のコンパイルが落ち、無関係の試験まで走らなくなるため。</p>
 */
@DisplayName("CMP-261012-2339 AC1 新ゲート Interceptor（preHandle での @RequireFeature 評価）")
class FeatureGateHandlerInterceptorTest {

    static final String EVALUATOR = "com.mannschaft.app.common.featuregate.FeatureGateEvaluator";
    static final String INTERCEPTOR = "com.mannschaft.app.common.featuregate.FeatureGateHandlerInterceptor";

    private static final String KEY_A = "FEATURE_SHIFT_ENABLED";
    private static final String KEY_B = "FEATURE_MARKET_ENABLED";
    private static final String KEY_CLOSURE = "FEATURE_EXTENDED_SCOPE_ENABLED";
    private static final String KEY_UNKNOWN = "FEATURE_NO_SUCH_ROW_ENABLED";

    private FeatureFlagService featureFlagService;
    private MockHttpServletRequest request;
    private MockHttpServletResponse response;

    @BeforeEach
    void setUp() {
        featureFlagService = mock(FeatureFlagService.class);
        request = new MockHttpServletRequest("POST", "/api/v1/cmp2339/sample");
        response = new MockHttpServletResponse();
    }

    // =====================================================================
    // 素通し
    // =====================================================================

    @Test
    @DisplayName("HandlerMethod 以外（静的リソース・任意のハンドラ）は素通しし、フラグ Service を呼ばない")
    void HandlerMethod以外は素通し() throws Exception {
        HandlerInterceptor gate = newInterceptor();

        assertThat(gate.preHandle(request, response, new ResourceHttpRequestHandler())).isTrue();
        assertThat(gate.preHandle(request, response, new Object())).isTrue();

        verifyNoInteractions(featureFlagService);
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("ゲート宣言のないハンドラではフラグ Service を呼ばずに通す")
    void 宣言なしはフラグServiceを呼ばない() throws Exception {
        HandlerInterceptor gate = newInterceptor();

        assertThat(gate.preHandle(request, response, handler(new NoGateController(), "plain"))).isTrue();

        verifyNoInteractions(featureFlagService);
    }

    // =====================================================================
    // 合成と短絡
    // =====================================================================

    @Test
    @DisplayName("全キー ON なら通す。キーはメソッド → クラスの順で、重複は1回だけ照会する（既存 Aspect と同順）")
    void 全キーONなら通しメソッドからクラスの順で重複なく照会する() throws Exception {
        when(featureFlagService.isEnabled(anyString())).thenReturn(true);
        HandlerInterceptor gate = newInterceptor();

        assertThat(gate.preHandle(request, response, handler(new OverlapController(), "overlap"))).isTrue();

        // メソッド単位 {A, CLOSURE}、クラス単位 {CLOSURE, B} → A, CLOSURE, B（CLOSURE は1回）
        InOrder order = inOrder(featureFlagService);
        order.verify(featureFlagService).isEnabled(KEY_A);
        order.verify(featureFlagService).isEnabled(KEY_CLOSURE);
        order.verify(featureFlagService).isEnabled(KEY_B);
        verify(featureFlagService, times(1)).isEnabled(KEY_CLOSURE);
        order.verifyNoMoreInteractions();
    }

    @Test
    @DisplayName("クラス単位だけでも、メソッド単位だけでも判定する（クラス × メソッドは AND）")
    void クラス単位とメソッド単位はAND() throws Exception {
        when(featureFlagService.isEnabled(KEY_CLOSURE)).thenReturn(true);
        when(featureFlagService.isEnabled(KEY_A)).thenReturn(false);
        HandlerInterceptor gate = newInterceptor();

        // クラス単位 CLOSURE（ON）× メソッド単位 A（OFF）→ 拒否
        assertGateRejected(() -> gate.preHandle(request, response, handler(new ClassAndMethodController(), "both")));
        // クラス単位だけのメソッド → CLOSURE ON で通す
        assertThat(gate.preHandle(request, response, handler(new ClassAndMethodController(), "classOnly"))).isTrue();
    }

    @Test
    @DisplayName("OFF に当たったら短絡し、残りのキーを照会しない。FEATURE_GATE_001 の BusinessException を投げる")
    void OFFで短絡する() throws Exception {
        when(featureFlagService.isEnabled(KEY_A)).thenReturn(false);
        HandlerInterceptor gate = newInterceptor();

        assertGateRejected(() -> gate.preHandle(request, response, handler(new OverlapController(), "overlap")));

        verify(featureFlagService).isEnabled(KEY_A);
        verify(featureFlagService, never()).isEnabled(KEY_CLOSURE);
        verify(featureFlagService, never()).isEnabled(KEY_B);
    }

    @Test
    @DisplayName("未知キー（行が無く isEnabled が false）は 403 FEATURE_GATE_001（フェイルクローズ）")
    void 未知キーは拒否() throws Exception {
        when(featureFlagService.isEnabled(KEY_UNKNOWN)).thenReturn(false);
        HandlerInterceptor gate = newInterceptor();

        assertGateRejected(() -> gate.preHandle(request, response, handler(new UnknownKeyController(), "unknown")));
    }

    @Test
    @DisplayName("判定中の例外（フラグ取得失敗）では業務へ進ませない（true を返さず例外を既存の例外応答へ渡す）")
    void 判定例外では業務へ進ませない() throws Exception {
        when(featureFlagService.isEnabled(KEY_A)).thenThrow(new IllegalStateException("フラグ取得失敗（試験）"));
        HandlerInterceptor gate = newInterceptor();
        OverlapController target = new OverlapController();

        assertThatThrownBy(() -> gate.preHandle(request, response, handler(target, "overlap")))
                .isInstanceOf(IllegalStateException.class);
        assertThat(target.invocations).isZero();
    }

    // =====================================================================
    // 実クラス・実メソッドの解決（AopUtils）
    // =====================================================================

    @Test
    @DisplayName("CGLIB プロキシの Controller でも、実クラスのクラス単位・メソッド単位の宣言を読む")
    void CGLIBプロキシでも実クラスの宣言を読む() throws Exception {
        when(featureFlagService.isEnabled(KEY_CLOSURE)).thenReturn(false);
        HandlerInterceptor gate = newInterceptor();
        ProxyFactory factory = new ProxyFactory(new ClassAndMethodController());
        factory.setProxyTargetClass(true);
        Object proxy = factory.getProxy();

        assertGateRejected(() -> gate.preHandle(request, response,
                new HandlerMethod(proxy, ClassAndMethodController.class.getMethod("classOnly"))));
    }

    @Test
    @DisplayName("JDK 動的プロキシ（bean 型が $Proxy・メソッドがインターフェース側）でも、AopUtils で実装クラスの宣言へ解決する")
    void JDKプロキシでも実装クラスの宣言へ解決する() throws Exception {
        when(featureFlagService.isEnabled(KEY_A)).thenReturn(true);
        when(featureFlagService.isEnabled(KEY_CLOSURE)).thenReturn(false);
        HandlerInterceptor gate = newInterceptor();
        ProxyFactory factory = new ProxyFactory(new JdkProxiedControllerImpl());
        factory.addInterface(JdkProxiedApi.class);
        Object proxy = factory.getProxy();
        assertThat(proxy.getClass().getSimpleName()).as("前提: JDK 動的プロキシ").startsWith("$Proxy");

        assertGateRejected(() -> gate.preHandle(request, response,
                new HandlerMethod(proxy, JdkProxiedApi.class.getMethod("run"))));
        // メソッド単位（実装側）A → クラス単位（実装側）CLOSURE の順で読めている
        InOrder order = inOrder(featureFlagService);
        order.verify(featureFlagService).isEnabled(KEY_A);
        order.verify(featureFlagService).isEnabled(KEY_CLOSURE);
    }

    // =====================================================================
    // 二重防御: preHandle 通過後に OFF になったら Aspect が拒否する
    // =====================================================================

    @Test
    @DisplayName("preHandle を通過した後にフラグが OFF に変わっても、Aspect（二重防御）が 403 FEATURE_GATE_001 で拒否する")
    void preHandle通過後にOFFならAspectが拒否する() throws Exception {
        // 1 回目（preHandle）は ON、2 回目（Aspect）は OFF
        when(featureFlagService.isEnabled(KEY_UNKNOWN)).thenReturn(true, false);
        HandlerInterceptor gate = newInterceptor();
        UnknownKeyController target = new UnknownKeyController();
        AspectJProxyFactory factory = new AspectJProxyFactory(target);
        factory.setProxyTargetClass(true);
        factory.addAspect(new FeatureGateAspect(featureFlagService));
        UnknownKeyController proxy = factory.getProxy();

        assertThat(gate.preHandle(request, response,
                new HandlerMethod(proxy, UnknownKeyController.class.getMethod("unknown")))).isTrue();
        assertGateRejected(proxy::unknown);
        assertThat(target.invocations).as("Aspect が拒否したので本体は走らない").isZero();
    }

    @Test
    @DisplayName("Aspect と新ゲートは同じ評価部品を使う（FeatureGateAspect が FeatureGateEvaluator 型のフィールドを持つ）")
    void Aspectは同じ評価部品を使う() {
        Class<?> evaluator = requireClass(EVALUATOR);
        boolean shares = Arrays.stream(FeatureGateAspect.class.getDeclaredFields())
                .map(Field::getType)
                .anyMatch(evaluator::equals);
        assertThat(shares)
                .as("FeatureGateAspect が %s を使って判定する（判定の二重実装を作らない）", EVALUATOR)
                .isTrue();
    }

    // =====================================================================
    // helper
    // =====================================================================

    private HandlerInterceptor newInterceptor() {
        Class<?> evaluatorType = requireClass(EVALUATOR);
        Class<?> interceptorType = requireClass(INTERCEPTOR);
        assertThat(HandlerInterceptor.class.isAssignableFrom(interceptorType))
                .as("%s は HandlerInterceptor を実装する", INTERCEPTOR).isTrue();
        Object evaluator = construct(evaluatorType, FeatureFlagService.class, featureFlagService);
        return (HandlerInterceptor) construct(interceptorType, evaluatorType, evaluator);
    }

    static Class<?> requireClass(String fqcn) {
        try {
            return Class.forName(fqcn);
        } catch (ClassNotFoundException e) {
            return fail("CMP-261012-2339 の新ゲート部品 %s が無い（出陣で実装する。preHandle で @RequireFeature を評価する）", fqcn);
        }
    }

    private static Object construct(Class<?> type, Class<?> argType, Object arg) {
        try {
            Constructor<?> ctor = type.getConstructor(argType);
            return ctor.newInstance(arg);
        } catch (NoSuchMethodException e) {
            return fail("%s に公開コンストラクタ (%s) が無い", type.getName(), argType.getSimpleName());
        } catch (InvocationTargetException | InstantiationException | IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private static HandlerMethod handler(Object bean, String methodName) throws NoSuchMethodException {
        return new HandlerMethod(bean, bean.getClass().getMethod(methodName));
    }

    private static void assertGateRejected(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(FeatureGateErrorCode.FEATURE_GATE_001);
    }

    // =====================================================================
    // 試験用ハンドラ（本番の Controller と同じく実装クラスへ注釈を付ける）
    // =====================================================================

    public static class NoGateController {
        public String plain() {
            return "OK";
        }
    }

    @RequireFeature({KEY_CLOSURE, KEY_B})
    public static class OverlapController {
        int invocations;

        @RequireFeature({KEY_A, KEY_CLOSURE})
        public String overlap() {
            invocations++;
            return "OK";
        }
    }

    @RequireFeature(KEY_CLOSURE)
    public static class ClassAndMethodController {
        @RequireFeature(KEY_A)
        public String both() {
            return "OK";
        }

        public String classOnly() {
            return "OK";
        }
    }

    public static class UnknownKeyController {
        int invocations;

        @RequireFeature(KEY_UNKNOWN)
        public String unknown() {
            invocations++;
            return "OK";
        }
    }

    public interface JdkProxiedApi {
        String run();
    }

    @RequireFeature(KEY_CLOSURE)
    public static class JdkProxiedControllerImpl implements JdkProxiedApi {
        @Override
        @RequireFeature(KEY_A)
        public String run() {
            return "OK";
        }
    }
}
