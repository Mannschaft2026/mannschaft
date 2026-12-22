package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.admin.service.FeatureFlagService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 先行リリース（戦役 CMP-261201-2347）で範囲外機能をまとめて閉じる閉鎖キー {@value #CLOSURE_KEY} の判定を、
 * 範囲内のコードへ公開する入口（陣 A3-0）。
 *
 * <h2>何のためにあるか</h2>
 * <p>範囲外の API は Controller のクラス単位 {@code @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")}（{@link FeatureGateAspect}）、
 * バックグラウンドは {@code @BackgroundFeaturePolicy} の gateKeys、STOMP は {@code ExtendedScopeStompClosureInterceptor} で閉じている。
 * ところが範囲内の API・ダッシュボード・通知などが、内部で範囲外の機能へ依存している箇所がある（陣 A3-1〜5 で切り離す）。
 * そうした範囲内のコードが「いま範囲外が閉じているか」で振る舞いを変える（例: 範囲外ウィジェットを返さない、
 * 決済無効を無料扱いにする）ときは、閉鎖キーの文字列を各所に書かず、本クラスの {@link #isOpen()} を使う。</p>
 *
 * <h2>判定は既存の閉鎖と一致させる（重複実装をしない）</h2>
 * <p>判定は {@link FeatureFlagService#isEnabled(String)} にそのまま委ねる。{@link FeatureGateAspect}・
 * {@code BackgroundFeaturePolicyEvaluator}・STOMP の閉鎖も同じメソッドで判定しており、次の性質が揃う。</p>
 * <ul>
 *   <li>{@code featureFlags} キャッシュ（{@code @Cacheable}）経由。管理 API で切り替えると evict され、直後から効く。</li>
 *   <li>{@code feature_flags} に行が無い未知キーは false＝<b>閉鎖（フェイルクローズ）</b>。本番・開発 DB は seed で
 *       {@code is_enabled = 0}（閉鎖）。</li>
 *   <li>自動テストでは全体の {@code ExtendedScopeClosureTestExecutionListener} が既定で開き、{@code @ExtendedScopeClosed}
 *       札のテストだけ閉じる。本クラスもその状態をそのまま返す。</li>
 * </ul>
 * <p>{@code @RequireFeature} の値は注釈なので本クラスの定数を参照しない（{@code FeatureGateAnnotationKeyGuardTest} が
 * 定数参照を拒否する）。注釈以外で閉鎖キーの名前が要るコードは {@link #CLOSURE_KEY} を参照する。</p>
 */
@Component
@RequiredArgsConstructor
public class ExtendedScopeGate {

    /** 範囲外機能をまとめて閉じる閉鎖キー（{@code feature_flags.flag_key}。台帳 {@code feature_key} は {@code extended-scope}）。 */
    public static final String CLOSURE_KEY = "FEATURE_EXTENDED_SCOPE_ENABLED";

    private final FeatureFlagService featureFlagService;

    /**
     * 範囲外機能が開いているか。
     *
     * @return 閉鎖キーが有効なら true。閉鎖中（行が無い場合を含む）は false
     */
    public boolean isOpen() {
        return featureFlagService.isEnabled(CLOSURE_KEY);
    }

    /**
     * 範囲外機能が閉じているか（{@link #isOpen()} の否定。呼び出し側の読みやすさのため）。
     *
     * @return 閉鎖中なら true
     */
    public boolean isClosed() {
        return !isOpen();
    }
}
