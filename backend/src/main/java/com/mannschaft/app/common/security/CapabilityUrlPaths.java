package com.mannschaft.app.common.security;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.modulith.NamedInterface;

/**
 * URL パスに埋め込まれた capability（招待・共有・プレビューのトークン）を伏せる部品（CMP-261212-1303）。
 *
 * <p>CSP 違反レポートの document-uri / blocked-uri のように、ブラウザが文書の URL をそのまま送ってくる値を
 * 保存・集約・ログへ渡す前に通す。query・fragment・userinfo の除去は呼び出し側（例 CspReportService）が行い、
 * 本部品は <b>decode していないパス</b>だけを扱う。</p>
 *
 * <h2>二段構え</h2>
 * <ol>
 *   <li><b>ルート表</b>: FE（{@code frontend/app/pages}）でトークンを URL パスに載せるページのルート
 *       （{@link #routeTemplates()}）に先頭から一致したら、トークンのセグメントを {@value #TOKEN_PLACEHOLDER} にする。
 *       静的セグメントは大文字小文字・percent-encoding を区別せずに比べ（vue-router の既定と同じ）、
 *       出力は表の正準形にそろえる。後続セグメント・末尾スラッシュはそのまま残す。
 *       表の網羅は番人 {@code CapabilityPageRouteCoverageGuardTest} が CI で守る。</li>
 *   <li><b>保険</b>: 表に無いセグメントでも、percent-decode した値の英数字・{@code _}・{@code -} の連なりのどれかが
 *       UUID・16 進 32 字以上（数字と a〜f の両方を含むもの）・英大文字/英小文字/数字をすべて含む 22 字以上の
 *       いずれかに当たれば、
 *       セグメントごと {@value #REDACTED_PLACEHOLDER} にする。小文字だけのスラッグと数値 ID は残る。
 *       短いトークン・小文字だけのトークンは拾えないので、表が主で保険は従である。</li>
 * </ol>
 *
 * <p>セグメントの分割は生の {@code /} で行い、{@code %2F} では分けない。照合は入れ子の量指定子を使わない
 * 線形の走査なので、病的な入力でも時間は入力長に比例する（ReDoS 対策）。</p>
 */
@NamedInterface("capability-path-redaction")
public final class CapabilityUrlPaths {

    /** トークンのセグメントを置き換える固定値。 */
    public static final String TOKEN_PLACEHOLDER = "{token}";

    /** 表に無いパスで高エントロピーのセグメントを置き換える固定値。 */
    public static final String REDACTED_PLACEHOLDER = "{redacted}";

    /** ルート表で「トークン以外の任意の 1 セグメント（値は残す）」を表す記号。 */
    public static final String ANY_SEGMENT = "*";

    /**
     * FE のトークンページのルート表。トークン系パラメータを足したら、ここにも足す。
     * 静的セグメントは小文字で書く。
     */
    private static final List<String> ROUTE_TEMPLATES = List.of(
            "/blog/preview/{token}",
            "/shared/{token}",
            "/invite/{token}",
            "/committee-invitations/{token}",
            "/contact-invite/{token}",
            "/care-links/invitations/{token}");

    private static final List<String[]> PARSED_TEMPLATES =
            ROUTE_TEMPLATES.stream().map(t -> t.split("/", -1)).toList();

    private static final int BASE64URL_MIN_LENGTH = 22;
    private static final int HEX_MIN_LENGTH = 32;

    /** 長さ 36 固定・入れ子の量指定子なし。走査対象は 1 連なり（呼び出し側で 1000 字以下）に限る。 */
    private static final Pattern UUID = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private CapabilityUrlPaths() {
        // ユーティリティクラスのためインスタンス化禁止
    }

    /** FE のトークンページのルート表（番人と共有する）。 */
    public static List<String> routeTemplates() {
        return ROUTE_TEMPLATES;
    }

    /**
     * パス中のトークンを伏せる。
     *
     * @param rawPath decode していないパス（{@code null} 許容。相対値・分類値もそのまま渡してよい）
     * @return 伏せた後のパス。{@code null}・空文字はそのまま返す
     */
    public static String redact(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return rawPath;
        }
        String[] segments = rawPath.split("/", -1);
        boolean[] handled = new boolean[segments.length];
        if (segments[0].isEmpty()) {
            for (String[] template : PARSED_TEMPLATES) {
                applyTemplate(template, segments, handled);
            }
        }
        for (int i = 0; i < segments.length; i++) {
            if (!handled[i] && isHighEntropy(segments[i])) {
                segments[i] = REDACTED_PLACEHOLDER;
            }
        }
        return String.join("/", segments);
    }

    /** 表のルートに先頭から一致したら、静的セグメントを正準形に、トークンを固定値にする。 */
    private static void applyTemplate(String[] template, String[] segments, boolean[] handled) {
        if (segments.length < template.length) {
            return;
        }
        for (int i = 1; i < template.length; i++) {
            String expected = template[i];
            String actual = segments[i];
            if (TOKEN_PLACEHOLDER.equals(expected) || ANY_SEGMENT.equals(expected)) {
                if (actual.isEmpty()) {
                    // /blog/preview/ のような空のトークンは一致させない
                    return;
                }
                continue;
            }
            String decoded = percentDecode(actual);
            if (decoded == null || !expected.equalsIgnoreCase(decoded)) {
                return;
            }
        }
        for (int i = 1; i < template.length; i++) {
            String expected = template[i];
            if (ANY_SEGMENT.equals(expected)) {
                continue;
            }
            segments[i] = expected;
            handled[i] = true;
        }
    }

    /** 保険の判定。percent-decode した値の英数字・_・- の連なりごとに見る。 */
    static boolean isHighEntropy(String segment) {
        if (segment.length() < BASE64URL_MIN_LENGTH) {
            // decode で長さは増えないので、22 字未満は 36 字の UUID・32 字の hex・22 字の base64url のどれにも当たらない
            return false;
        }
        String decoded = percentDecode(segment);
        String value = decoded != null ? decoded : segment;
        int runStart = -1;
        for (int i = 0; i <= value.length(); i++) {
            boolean inRun = i < value.length() && isBase64UrlChar(value.charAt(i));
            if (inRun && runStart < 0) {
                runStart = i;
            } else if (!inRun && runStart >= 0) {
                if (isHighEntropyRun(value, runStart, i)) {
                    return true;
                }
                runStart = -1;
            }
        }
        return false;
    }

    private static boolean isHighEntropyRun(String value, int start, int end) {
        if (end - start < BASE64URL_MIN_LENGTH) {
            return false;
        }
        boolean upper = false;
        boolean lower = false;
        boolean digit = false;
        int hexRun = 0;
        boolean hexRunHasDigit = false;
        boolean hexRunHasLetter = false;
        for (int i = start; i < end; i++) {
            char c = value.charAt(i);
            boolean isDigit = c >= '0' && c <= '9';
            upper |= c >= 'A' && c <= 'Z';
            lower |= c >= 'a' && c <= 'z';
            digit |= isDigit;
            if (isHexChar(c)) {
                hexRun++;
                hexRunHasDigit |= isDigit;
                hexRunHasLetter |= !isDigit;
            } else {
                hexRun = 0;
                hexRunHasDigit = false;
                hexRunHasLetter = false;
            }
            // 数字だけ（長い数値 ID）・a〜f だけ（aaaa… などの繰り返し）は乱数の hex ではないので除く
            if (hexRun >= HEX_MIN_LENGTH && hexRunHasDigit && hexRunHasLetter) {
                return true;
            }
        }
        if (upper && lower && digit) {
            return true;
        }
        return UUID.matcher(value).region(start, end).find();
    }

    private static boolean isBase64UrlChar(char c) {
        return c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '_' || c == '-';
    }

    private static boolean isHexChar(char c) {
        return c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F';
    }

    /**
     * 比較・判定のためだけに percent-decode する（UTF-8、不正なバイト列は置換文字）。
     * {@code %} の後に 16 進 2 字が無い不正な escape は {@code null} を返す。
     */
    private static String percentDecode(String value) {
        if (value.indexOf('%') < 0) {
            return value;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(value.length());
        int i = 0;
        while (i < value.length()) {
            int percent = value.indexOf('%', i);
            int literalEnd = percent < 0 ? value.length() : percent;
            if (literalEnd > i) {
                byte[] literal = value.substring(i, literalEnd).getBytes(StandardCharsets.UTF_8);
                out.write(literal, 0, literal.length);
            }
            if (percent < 0) {
                break;
            }
            if (percent + 2 >= value.length()) {
                return null;
            }
            int hi = hexValue(value.charAt(percent + 1));
            int lo = hexValue(value.charAt(percent + 2));
            if (hi < 0 || lo < 0) {
                return null;
            }
            out.write(hi * 16 + lo);
            i = percent + 3;
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    /** ASCII の 16 進数字だけを受ける（Character.digit は全角数字なども受けるため使わない）。 */
    private static int hexValue(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        return -1;
    }
}
