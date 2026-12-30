package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.admin.service.FeatureFlagService;
import com.mannschaft.app.common.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.annotation.AnnotationUtils;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * {@link RequireFeature} の判定部品（CMP-261012-2339）。
 *
 * <p>主の {@link FeatureGateHandlerInterceptor}（{@code preHandle}）と二重防御の {@link FeatureGateAspect} が共用する。
 * 判定の二重実装を作らないため、キーの合成と照会はここだけに置く。</p>
 *
 * <ul>
 *   <li>メソッド単位とクラス単位の {@link RequireFeature#value()} を AND で評価する（メソッド単位がクラス単位を上書きしない）。</li>
 *   <li>評価順はメソッド単位 → クラス単位。重複キーは1回だけ照会する。</li>
 *   <li>OFF に当たったら短絡し、残りのキーを照会せず {@code BusinessException(FEATURE_GATE_001)} を投げる。</li>
 *   <li>行が無い未知キーは {@link FeatureFlagService#isEnabled(String)} が false を返す＝フェイルクローズ。</li>
 *   <li>フラグ取得中の例外はそのまま投げる（業務へ進ませず、既存の例外応答に乗せる）。</li>
 * </ul>
 *
 * <p>Bean ではなく {@link FeatureGateWebConfig}・{@link FeatureGateAspect} が生成する
 * （{@code @WebMvcTest} のスライスに新たな Bean 依存を持ち込まないため）。</p>
 */
@Slf4j
public class FeatureGateEvaluator {

    private final FeatureFlagService featureFlagService;

    public FeatureGateEvaluator(FeatureFlagService featureFlagService) {
        this.featureFlagService = featureFlagService;
    }

    /**
     * 実クラスと実メソッドからゲート宣言のキーを合成する（メソッド単位 → クラス単位、重複除外）。
     *
     * @param targetClass  プロキシを剥がした実クラス
     * @param targetMethod 実クラス側に解決したメソッド
     * @return 評価順のキー集合（宣言が無ければ空）
     */
    public Set<String> resolveKeys(Class<?> targetClass, Method targetMethod) {
        Set<String> keys = new LinkedHashSet<>();
        RequireFeature methodLevel = AnnotationUtils.findAnnotation(targetMethod, RequireFeature.class);
        if (methodLevel != null) {
            keys.addAll(Arrays.asList(methodLevel.value()));
        }
        RequireFeature classLevel = AnnotationUtils.findAnnotation(targetClass, RequireFeature.class);
        if (classLevel != null) {
            keys.addAll(Arrays.asList(classLevel.value()));
        }
        return keys;
    }

    /**
     * ゲート宣言を評価し、閉じていれば {@code FEATURE_GATE_001} で拒否する。宣言が無ければフラグを照会しない。
     *
     * @param targetClass  プロキシを剥がした実クラス
     * @param targetMethod 実クラス側に解決したメソッド
     * @throws BusinessException いずれかのキーが無効（未知キーを含む）
     */
    public void requireEnabled(Class<?> targetClass, Method targetMethod) {
        for (String key : resolveKeys(targetClass, targetMethod)) {
            if (!featureFlagService.isEnabled(key)) {
                if (log.isDebugEnabled()) {
                    log.debug("FeatureGate: 拒否 class={}, method={}, key={}",
                            targetClass.getSimpleName(), targetMethod.getName(), key);
                }
                throw new BusinessException(FeatureGateErrorCode.FEATURE_GATE_001);
            }
        }
    }
}
