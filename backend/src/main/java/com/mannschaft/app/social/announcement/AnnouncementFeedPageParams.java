package com.mannschaft.app.social.announcement;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import org.springframework.util.NumberUtils;
import org.springframework.util.StringUtils;

/**
 * お知らせ一覧 API（チーム／組織）の {@code cursor}・{@code limit} を、スコープの門を通った後に解釈する（CMP-261206-1822）。
 *
 * <p>{@code @RequestParam Long cursor} / {@code int limit} のままだと、Spring の型変換がハンドラ実行前（門より前）に走る。
 * そのため実在するが見えない slug に {@code ?cursor=abc} を付けると 400、不在 slug は 404 となり、存在オラクルが残る。
 * Controller は両者を文字列で受け、門（{@link AnnouncementScopeAccessGate}）の後にここで解釈する。</p>
 *
 * <p>解釈は従来の型変換と同じにそろえる:</p>
 * <ul>
 *   <li>cursor: 未指定・空白だけは null（先頭から。従来の {@code Long} 引数の空値の扱い）。それ以外は
 *       {@link NumberUtils#parseNumber}（前後の空白除去・16 進表記を含む Spring の数値解釈）で {@code Long} にする</li>
 *   <li>limit: 未指定・空文字は Controller の {@code defaultValue}（10）が入る。それ以外は同じく {@code Integer} にする
 *       （空白だけは従来どおり不正値）。範囲の補正（0 以下は既定・上限 50）は従来どおり Service が行う</li>
 * </ul>
 * <p>不正値は従来の型変換エラー（{@code GlobalExceptionHandler#handleTypeMismatch}）と同じ 400 {@code COMMON_001}
 * 「入力内容に不備があります」（fieldErrors なし）にする。</p>
 */
public final class AnnouncementFeedPageParams {

    private AnnouncementFeedPageParams() {
    }

    /**
     * cursor を解釈する。
     *
     * @param raw クエリの値（null 可）
     * @return カーソル（未指定・空白だけは null）
     * @throws BusinessException 数値として解釈できない場合（400 COMMON_001）
     */
    public static Long parseCursor(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        return parse(raw, Long.class);
    }

    /**
     * limit を解釈する。
     *
     * @param raw クエリの値（Controller の defaultValue 適用後。null は既定と同じ扱いにしない＝不正値）
     * @return 取得件数（範囲の補正は Service が行う）
     * @throws BusinessException 数値として解釈できない場合（400 COMMON_001）
     */
    public static int parseLimit(String raw) {
        if (raw == null) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
        return parse(raw, Integer.class);
    }

    private static <T extends Number> T parse(String raw, Class<T> type) {
        try {
            return NumberUtils.parseNumber(raw, type);
        } catch (IllegalArgumentException e) {
            // 従来の型変換エラーと同じ 400 COMMON_001（入力不備）。値そのものは応答に出さない
            throw new BusinessException(CommonErrorCode.COMMON_001, e);
        }
    }
}
