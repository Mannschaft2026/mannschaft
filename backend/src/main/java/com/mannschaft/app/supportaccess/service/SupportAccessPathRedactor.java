package com.mannschaft.app.supportaccess.service;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * 退会30日後の閲覧記録（support_access_logs）の匿名化で、route_pattern が無い行（DENIED 行など）の
 * {@code request_path} から、本人に繋がり得るセグメントを伏せる。
 *
 * <p><b>許可リスト方式</b>: 残すのは「固定の語」だけ。固定の語とは、(1) 小文字とハイフンだけの語（または {@code v1} のような
 * バージョン）であって、(2) {@link SupportAccessPathWordCatalog}（実際のルート表のリテラルセグメント＋
 * {@code SupportAccessPathPolicy} が名前を挙げる語＋{@code api}・{@code v1}）に載っているもの。
 * それ以外はすべて {@value #PLACEHOLDER} にする（数字・UUID・ULID・16進・トークンに加え、slug・ハンドル・
 * パーセントエンコードした氏名・{@code ;jsessionid=...} 付きの語も、ルート表に無いので伏せられる）。
 * ブロックリスト（ID らしい形を探す方式）は、形を外した値がそのまま残るので採らない。</p>
 *
 * <p>route_pattern がある行は、パス変数がすでに {@code {id}} 等の名前に置き換わっているので、
 * 呼び出し側（{@code SupportAccessRetentionService}）が request_path を route_pattern に置き換える（本クラスは通らない）。</p>
 */
public final class SupportAccessPathRedactor {

    /** 伏せたセグメントの代わりに入れる印。 */
    public static final String PLACEHOLDER = "{x}";

    /** 固定の語になり得る形: 小文字とハイフンだけ、または v1 のようなバージョン。数字を含む語は v\d+ 以外は固定の語にしない。 */
    private static final Pattern WORD_SHAPE = Pattern.compile("[a-z]+(?:-[a-z]+)*|v\\d+");

    private SupportAccessPathRedactor() {
    }

    /** 語が固定の語の形か（カタログへ載せる時の入口でも使う）。 */
    static boolean isWordShape(String segment) {
        return WORD_SHAPE.matcher(segment).matches();
    }

    /** 許可リスト（{@code knownWords}）に載った固定の語以外のセグメントを {@code {x}} にしたパスを返す。null は null。 */
    public static String redact(String requestPath, Set<String> knownWords) {
        if (requestPath == null) {
            return null;
        }
        String[] segments = requestPath.split("/", -1);
        StringBuilder sb = new StringBuilder(requestPath.length());
        for (int i = 0; i < segments.length; i++) {
            if (i > 0) {
                sb.append('/');
            }
            String segment = segments[i];
            if (segment.isEmpty()) {
                continue;
            }
            sb.append(isWordShape(segment) && knownWords.contains(segment) ? segment : PLACEHOLDER);
        }
        return sb.toString();
    }
}
