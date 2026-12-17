package com.mannschaft.app.common.authzpatrol;

import com.mannschaft.app.common.authzpatrol.PatrolEngine.Kind;

import java.util.List;
import java.util.Locale;

/**
 * 正常対照が成立しなかった（認可到達率の分子に入らなかった）GET の理由区分（戦役 CMP-261216-0851 第2段、AC-10）。
 * 未到達の全行にいずれかの区分を付けて報告に出す。区分は応答と行のパスからの<b>推定</b>で、断定ではない。
 */
enum PatrolReachReason {

    /** 資源 ID・値を実在の値で埋められない（ビルダー未対応、または作った値で引けない）。 */
    RESOURCE_UNSUPPORTED("資源未対応"),
    /** 必須の入力（本文・必須クエリ）が足りず、入力検証で止まった。 */
    BODY_REQUIRED("本文必須"),
    /** 外部サービス（OAuth・ストレージ・天気など）や機能ゲートに依存し、試験環境では成功しない。 */
    EXTERNAL("外部依存"),
    /** 5xx、または正常対照の管理者が拒否されたなど、製品側の不具合・設計の不一致が疑われる。 */
    PRODUCT_DEFECT_SUSPECTED("製品の不具合疑い");

    private final String label;

    PatrolReachReason(String label) {
        this.label = label;
    }

    String label() {
        return label;
    }

    private static final List<String> EXTERNAL_HINTS = List.of("oauth", "google", "webauthn", "weather", "download-url", "data-export",
            "storage", "/chat/files", "stripe", "payment", "postal-code", "email-outbox", "push", "sms", "qr");

    /**
     * 理由を決める。
     *
     * @param unresolvedVars 実在の値で埋められなかった資源変数（{@link PatrolResourceValues#unresolvedVars}）。{@code null} は URL を作れなかった行
     */
    static PatrolReachReason classify(PatrolRow row, Kind kind, String evidence, List<String> unresolvedVars) {
        int status = statusOf(evidence);
        if (kind == Kind.SERVER_ERROR || status >= 500) {
            return PRODUCT_DEFECT_SUSPECTED;
        }
        if (unresolvedVars == null || !unresolvedVars.isEmpty()) {
            return RESOURCE_UNSUPPORTED;
        }
        String path = row.path().toLowerCase(Locale.ROOT);
        for (String hint : EXTERNAL_HINTS) {
            if (path.contains(hint)) {
                return EXTERNAL;
            }
        }
        if (kind == Kind.GATE_BLOCKED) {
            return EXTERNAL;
        }
        if (status == 401 || status == 403) {
            return PRODUCT_DEFECT_SUSPECTED;
        }
        if (status == 400 || status == 415 || status == 422) {
            return BODY_REQUIRED;
        }
        return RESOURCE_UNSUPPORTED;
    }

    /** {@code Obs#brief()}（{@code [例外 ]status[ code]…}）から status を読む。読めなければ 0。 */
    static int statusOf(String evidence) {
        if (evidence == null) {
            return 0;
        }
        String s = evidence.startsWith("例外 ") ? evidence.substring(3) : evidence;
        int end = 0;
        while (end < s.length() && Character.isDigit(s.charAt(end))) {
            end++;
        }
        if (end == 0) {
            return 0;
        }
        try {
            return Integer.parseInt(s.substring(0, end));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
