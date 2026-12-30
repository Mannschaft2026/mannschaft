package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.admin.service.FeatureFlagService;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.aop.support.AopUtils;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.lang.reflect.Method;

/**
 * {@link RequireFeature} 付きメソッドに対する事前ガード AOP（Gate 基盤工事③）。
 *
 * <p>{@code @Order(10)} を指定し、Spring の {@code @Transactional}
 * （既定 {@code Ordered.LOWEST_PRECEDENCE}）より十分先に走らせる。
 * これによりトランザクション開始前に拒否が確定し、拒否時に DB 書き込みが一切発生しない
 * （金型: {@code RepairPlanModuleGuardAspect}）。</p>
 *
 * <h2>メソッドセキュリティより先に評価する（陣 A1・D1）</h2>
 * <p>閉じた機能は誰が叩いても同じ {@code FEATURE_GATE_001} の 403 にし、権限の有無や対象の存在を応答で漏らさない。
 * そのため本 Aspect は {@code @PreAuthorize} 等のメソッドセキュリティより<b>外側</b>（先）に居なければならない。
 * 実値（Spring Security 6.5 の {@code AuthorizationInterceptorsOrder}、{@code SecurityConfig} の
 * {@code @EnableMethodSecurity} は {@code offset} 未指定＝0）: {@code PRE_FILTER}=100、{@code PRE_AUTHORIZE}=200、
 * {@code SECURED}=300、{@code JSR250}=400、{@code POST_AUTHORIZE}=500。本 Aspect の 10 はこれらより小さいので、
 * 同じプロキシの advisor 連鎖で先に評価される。順序は {@code FeatureGateMethodSecurityOrderTest} が実測で固定する。
 * {@code @Order} を 100 以上へ動かす・{@code @EnableMethodSecurity} に負の {@code offset} を足す変更はこの前提を壊す。</p>
 * <h2>主のゲートは Interceptor、本 Aspect は二重防御（CMP-261012-2339）</h2>
 * <p>引数の解決・変換失敗（{@code @Valid} 本文の 400、JSON 読取失敗、型変換、必須パラメータ欠落、パス変数 Converter の 404）は
 * Spring MVC が Controller プロキシを呼ぶ前に決まるため、AOP の順序では本 Aspect より先に効いてしまう。
 * そこで判定の主は {@link FeatureGateHandlerInterceptor}（{@code preHandle}。ハンドラ決定後・引数解決前）が担い、
 * 閉鎖中は入力の妥当性に関わらず 403 {@code FEATURE_GATE_001} を返す。本 Aspect は、{@code preHandle} 通過後にフラグが
 * 切り替わった場合や MVC を経ない呼び出しに備える二重防御として残す。判定は両者とも {@link FeatureGateEvaluator} を共用する。</p>
 * <p>前段フィルタ・Security（未認証の 401、URL 単位の認可）の応答と、ハンドラ決定前の不一致（対応しない HTTP メソッドは
 * 405 {@code COMMON_004}、内容交渉・{@code consumes} の不一致＝406・415 相当は現行 500 {@code COMMON_999}）は
 * Interceptor よりも先に決まる（優先順位の正本は {@code backend/BACKEND_CODING_CONVENTION.md} の {@code @RequireFeature} の項）。</p>
 *
 * <h2>クラス単位とメソッド単位は AND（陣 A1・AC7）</h2>
 * <p>メソッド単位とクラス単位の {@link RequireFeature#value()} を合わせ、すべて有効なときだけ通す。
 * メソッド単位の注釈がクラス単位を上書きすることはない。</p>
 *
 * <h2>{@code @RequireFeature} をインターフェースへ付与してはならない（Codex 検分指摘①）</h2>
 * <p>Spring AOP の pointcut マッチング（{@code @annotation()}・{@code @within()}含む）は
 * 内部で {@code ClassUtils.getMostSpecificMethod(method, targetClass)} により<b>実装クラス側の
 * オーバーライドメソッド</b>へ解決してから注釈の有無を判定する。Java の注釈はインターフェースから
 * オーバーライドメソッドへ継承されないため、{@code @RequireFeature} をインターフェース
 * （型またはメソッド）にのみ付与すると、<b>JDK 動的プロキシ・CGLIB のどちらでも pointcut が
 * 一致せず本 Aspect が一切発火しない</b>（{@code FeatureGateAspectTest} の AC-13a〜d で
 * 実測固定済み）。これは pointcut 表現をどう書き足しても構造上回避できない
 * （{@code execution()} を足しても同じ理由で一致しない）。</p>
 * <p>したがって本 Aspect 側にこの迂回への対策コードを持たせることはできない。
 * 唯一の防御は {@code RequireFeatureInterfaceGuardTest}（インターフェースへの付与自体を
 * CI で拒否する）であり、<b>{@code @RequireFeature} は実装クラス（またはその public
 * メソッド）にのみ付与すること</b>。</p>
 */
@Aspect
@Component
@Order(10)
public class FeatureGateAspect {

    /** 新ゲート Interceptor と共用する判定部品。 */
    private final FeatureGateEvaluator evaluator;

    public FeatureGateAspect(FeatureFlagService featureFlagService) {
        this.evaluator = new FeatureGateEvaluator(featureFlagService);
    }

    @Around("@annotation(com.mannschaft.app.common.featuregate.RequireFeature)"
            + " || @within(com.mannschaft.app.common.featuregate.RequireFeature)")
    public Object gate(ProceedingJoinPoint pjp) throws Throwable {
        MethodSignature signature = (MethodSignature) pjp.getSignature();
        Method method = signature.getMethod();
        Class<?> targetClass = pjp.getTarget().getClass();
        // JDK プロキシではインターフェースのメソッドが渡るためアノテーションが取れない。
        // 実装クラスの対応メソッドを解決してから探す。
        Method targetMethod = AopUtils.getMostSpecificMethod(method, targetClass);

        // メソッド単位とクラス単位の value を合わせて AND 評価する（陣 A1・範囲外 API の閉鎖で改訂）。
        // 評価順はメソッド単位 → クラス単位（どちらで拒否しても応答は同じ FEATURE_GATE_001）。
        evaluator.requireEnabled(targetClass, targetMethod);

        return pjp.proceed();
    }
}
