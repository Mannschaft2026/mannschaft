package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.common.ErrorCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * Gate 基盤工事③ — {@link RequireFeature} ゲート拒否の専用エラーコード。
 *
 * <p>HTTP ステータスは {@link com.mannschaft.app.common.GlobalExceptionHandler} の
 * {@code ERROR_CODE_STATUS_MAP} で、001 を <b>403 FORBIDDEN</b>（マスター裁可済み）、002 を 409 CONFLICT、003 を 400 BAD_REQUEST にマップする。
 * 未登録のままだと {@code Severity.WARN} 既定の 400 に静かに落ちるため、
 * 登録は必須である（番人 {@code ErrorCodeHttpStatusDeclarationGuardTest} が検出する）。</p>
 */
@Getter
@RequiredArgsConstructor
public enum FeatureGateErrorCode implements ErrorCode {

    /** 要求されたフィーチャーフラグが無効（または未登録＝フェイルクローズ）である。 */
    FEATURE_GATE_001("FEATURE_GATE_001",
            "この機能は現在ご利用いただけません",
            Severity.WARN),

    /**
     * 画面が取得した範囲外機能の表示版（開放中／閉鎖中）と、保存の時点の表示版が違う（陣 A4-7）。409。
     * 範囲外を隠した一覧を取得してから保存するまでの間に開閉が変わったため、更新せずに画面の読み直しを促す。
     */
    FEATURE_GATE_002("FEATURE_GATE_002",
            "提供中の機能が変わりました。画面を読み直してください",
            Severity.WARN),

    /**
     * 表示版の要求ヘッダが必須なのに無い、または値が {@code OPEN}／{@code CLOSED} 以外（陣 A4-7）。400。
     * 古い画面・古い PWA が表示版を送らずに保存しようとしたときの安全な拒否。保存値は変わらない。
     */
    FEATURE_GATE_003("FEATURE_GATE_003",
            "画面が古い可能性があります。読み直してください",
            Severity.WARN);

    private final String code;
    private final String message;
    private final Severity severity;
}
