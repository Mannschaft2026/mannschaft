package com.mannschaft.app.common.paging;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonConstants;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ErrorResponse;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

import java.util.List;

/**
 * HTTP リクエスト由来のページング引数（page / size / limit / cursor）を検証してページ要求を組み立てる共通ヘルパ
 * （CMP-261204-1815）。
 *
 * <p><b>なぜ要るか</b>: {@link PageRequest#of(int, int)} は page&lt;0・size&lt;1 で {@link IllegalArgumentException} を投げ、
 * 最終ハンドラで 500 + error_reports HIGH になる。巨大な page では {@code page*size} が int を桁あふれし、
 * SQL の OFFSET が壊れてやはり 500 になる。本ヘルパは利用者の入力誤りとして 400 を返す。</p>
 *
 * <p><b>契約</b>（backend/.claudecode.md §12）:</p>
 * <ul>
 *   <li>page&lt;0・size&lt;1・limit&lt;1・{@code (long) page * size > Integer.MAX_VALUE}・数値でないカーソル →
 *       {@link BusinessException}（{@link CommonErrorCode#COMMON_001}＝400、error_reports 非記録）。
 *       fieldErrors の field は API 引数名、message は訳キーで利用者の言語に解決し、入力値を埋め込まない。</li>
 *   <li>size / limit が上限を超えたら上限へ丸める（既定の上限は {@link CommonConstants#MAX_PAGE_SIZE}。
 *       application.yml の {@code spring.data.web.pageable.max-page-size} と一致することを PageRequestsTest が検査する）。</li>
 * </ul>
 *
 * <p><b>認可が先、検証が後</b>: 呼び出し側は所属・権限の確認を済ませてから本ヘルパを呼ぶ
 * （非所属者に不正値を送られても 403/404 が先に返り、入力検証の応答で存在を漏らさない）。</p>
 *
 * <p>番人 {@code PageRequestConstructionGuardTest} が、本クラス以外での生の {@code PageRequest.of} /
 * {@code ofSize} / offset 手計算の新規追加を禁じる。</p>
 */
public final class PageRequests {

    /** API 引数名（fieldErrors.field）。 */
    public static final String PAGE_FIELD = "page";
    public static final String SIZE_FIELD = "size";
    public static final String LIMIT_FIELD = "limit";
    public static final String CURSOR_FIELD = "cursor";

    /** 訳キー（messages_{lang}.properties）。 */
    public static final String INVALID_PAGE_KEY = "validation.paging.invalid_page";
    public static final String INVALID_SIZE_KEY = "validation.paging.invalid_size";
    public static final String SIZE_TOO_LARGE_KEY = "validation.paging.size_too_large";
    public static final String INVALID_LIMIT_KEY = "validation.paging.invalid_limit";
    public static final String PAGE_OUT_OF_RANGE_KEY = "validation.paging.page_out_of_range";
    public static final String INVALID_CURSOR_KEY = "validation.paging.invalid_cursor";

    /** ja の正本文言。 */
    static final String INVALID_PAGE_MESSAGE = "0 以上の整数を指定してください";
    static final String INVALID_SIZE_MESSAGE = "1 以上の整数を指定してください";
    static final String SIZE_TOO_LARGE_MESSAGE = "100 以下の整数を指定してください";
    static final String INVALID_LIMIT_MESSAGE = "1 以上の整数を指定してください";
    static final String PAGE_OUT_OF_RANGE_MESSAGE = "ページ番号が大きすぎます";
    static final String INVALID_CURSOR_MESSAGE = "カーソルの形式が正しくありません";

    private PageRequests() {
    }

    /** 既定の上限（{@link CommonConstants#MAX_PAGE_SIZE}）で検証・丸めたページ要求。 */
    public static PageRequest of(int page, int size) {
        return of(page, size, CommonConstants.MAX_PAGE_SIZE);
    }

    /** Sort 付き。既定の上限で検証・丸める。 */
    public static PageRequest of(int page, int size, Sort sort) {
        return PageRequest.of(page, validatedSize(page, size, CommonConstants.MAX_PAGE_SIZE), sort);
    }

    /** 独自の上限 {@code maxSize} で検証・丸めたページ要求。 */
    public static PageRequest of(int page, int size, int maxSize) {
        return PageRequest.of(page, validatedSize(page, size, maxSize));
    }

    /** SQL の OFFSET（{@code page * 丸め後 size}）を long で返す。不正値・桁あふれは 400。 */
    public static long offset(int page, int size) {
        return of(page, size).getOffset();
    }

    /**
     * {@link #offset} の、上限（{@link CommonConstants#MAX_PAGE_SIZE}）を超える size を丸めずに 400 にする版。
     * 丸めた size を応答に返さない API（受け取った size をそのまま返し、次のページもその値で数える API）で使う。
     */
    public static long offsetRejectingLargeSize(int page, int size) {
        if (size > CommonConstants.MAX_PAGE_SIZE) {
            throw invalid(SIZE_FIELD, SIZE_TOO_LARGE_KEY, SIZE_TOO_LARGE_MESSAGE);
        }
        return offset(page, size);
    }

    /**
     * カーソル方式の取得件数。null は既定値、1 未満は 400、上限超は上限へ丸める。
     *
     * @param limit        リクエストの limit（null 可）
     * @param defaultLimit 未指定時の件数
     * @param maxLimit     上限
     */
    public static int limit(Integer limit, int defaultLimit, int maxLimit) {
        if (limit == null) {
            return Math.min(defaultLimit, maxLimit);
        }
        if (limit < 1) {
            throw invalid(LIMIT_FIELD, INVALID_LIMIT_KEY, INVALID_LIMIT_MESSAGE);
        }
        return Math.min(limit, maxLimit);
    }

    /**
     * 前ページ末尾の id を表すカーソルを解釈する。null・空白は先頭（null）。
     * 正の整数（long）でなければ 400。
     */
    public static Long cursorId(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        String s = cursor.strip();
        // Character.isDigit は全角数字（"１２３"）等の Unicode 数字も真にするため、ASCII の 0-9 だけを許す。
        if (!s.chars().allMatch(c -> c >= '0' && c <= '9')) {
            throw invalid(CURSOR_FIELD, INVALID_CURSOR_KEY, INVALID_CURSOR_MESSAGE);
        }
        long id;
        try {
            id = Long.parseLong(s);
        } catch (NumberFormatException ex) {
            // 数字だけだが long を桁あふれした値。利用者の入力誤りとして 400 にする。
            throw invalid(CURSOR_FIELD, INVALID_CURSOR_KEY, INVALID_CURSOR_MESSAGE);
        }
        if (id < 1) {
            throw invalid(CURSOR_FIELD, INVALID_CURSOR_KEY, INVALID_CURSOR_MESSAGE);
        }
        return id;
    }

    private static int validatedSize(int page, int size, int maxSize) {
        if (page < 0) {
            throw invalid(PAGE_FIELD, INVALID_PAGE_KEY, INVALID_PAGE_MESSAGE);
        }
        if (size < 1) {
            throw invalid(SIZE_FIELD, INVALID_SIZE_KEY, INVALID_SIZE_MESSAGE);
        }
        int effective = Math.min(size, maxSize);
        // JPA の setFirstResult(int) と SQL の OFFSET を壊さないため、丸め後の size で桁あふれを判定する。
        if ((long) page * effective > Integer.MAX_VALUE) {
            throw invalid(PAGE_FIELD, PAGE_OUT_OF_RANGE_KEY, PAGE_OUT_OF_RANGE_MESSAGE);
        }
        return effective;
    }

    private static BusinessException invalid(String field, String key, String jaMessage) {
        return new BusinessException(CommonErrorCode.COMMON_001,
                List.of(ErrorResponse.FieldError.ofKey(field, key, jaMessage)));
    }
}
