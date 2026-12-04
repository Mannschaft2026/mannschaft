package com.mannschaft.app.supportaccess.service;

import java.util.regex.Pattern;

/**
 * 退会30日後の閲覧記録（support_access_logs）の匿名化で、{@code request_path} から ID を伏せる。
 *
 * <p>パスの数字だけのセグメント（本人のリソース ID・利用者 ID など）と UUID のセグメントを {@code {id}} に置き換える。
 * どの ID が本人のものかはパスだけでは分からないため、本人のものに限らず ID らしいセグメントはすべて伏せる
 * （{@code route_pattern} が持つ {@code {id}} の表記と揃う）。語のセグメント（{@code teams}・{@code schedules} 等）は
 * 「どの種類の画面を見たか」を残すため変えない。</p>
 */
public final class SupportAccessPathRedactor {

    /** 数字だけ、または UUID のセグメント（前後は区切りの / か端）。 */
    private static final Pattern ID_SEGMENT = Pattern.compile(
            "(?<=/)(?:\\d+|[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})(?=/|$)");

    private SupportAccessPathRedactor() {
    }

    /** ID らしいセグメントを {@code {id}} にしたパスを返す。null は null。 */
    public static String redact(String requestPath) {
        if (requestPath == null) {
            return null;
        }
        return ID_SEGMENT.matcher(requestPath).replaceAll("{id}");
    }
}
