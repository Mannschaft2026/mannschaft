package com.mannschaft.app.common.paging;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonConstants;
import com.mannschaft.app.common.CommonErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CMP-261204-1815 AC-10: ページング引数ヘルパ {@link PageRequests} の単体テスト（試練）。
 *
 * <p>境界（page=0 / size=1 / 上限ちょうど）、丸め（上限超は上限へ）、独自上限、桁あふれ
 * （{@code (long) page * size > Integer.MAX_VALUE}）、offset の long 計算を固定する。
 * 不正値はすべて {@link BusinessException}（{@link CommonErrorCode#COMMON_001}）で、
 * fieldErrors の field は API 引数名（page / size / limit / cursor）、message に入力値を含めない。</p>
 */
@DisplayName("PageRequests（ページング引数ヘルパ）AC-10")
class PageRequestsTest {

    @Nested
    @DisplayName("of(page, size)")
    class OfPageSize {

        @Test
        @DisplayName("境界内（page=0,size=1 / size=上限ちょうど）はそのまま")
        void 境界内はそのまま() {
            assertThat(PageRequests.of(0, 1)).isEqualTo(PageRequest.of(0, 1));
            assertThat(PageRequests.of(3, CommonConstants.MAX_PAGE_SIZE))
                    .isEqualTo(PageRequest.of(3, CommonConstants.MAX_PAGE_SIZE));
        }

        @Test
        @DisplayName("size が上限超なら上限（CommonConstants.MAX_PAGE_SIZE）へ丸める")
        void 上限超は丸める() {
            assertThat(PageRequests.of(0, CommonConstants.MAX_PAGE_SIZE + 1).getPageSize())
                    .isEqualTo(CommonConstants.MAX_PAGE_SIZE);
            assertThat(PageRequests.of(2, 100_000).getPageSize()).isEqualTo(CommonConstants.MAX_PAGE_SIZE);
            assertThat(PageRequests.of(2, 100_000).getPageNumber()).isEqualTo(2);
        }

        @ParameterizedTest
        @ValueSource(ints = {-1, -100, Integer.MIN_VALUE})
        @DisplayName("page<0 は 400（field=page）")
        void 負のpageは400(int page) {
            assertInvalid(() -> PageRequests.of(page, 20), "page", PageRequests.INVALID_PAGE_KEY);
        }

        @ParameterizedTest
        @ValueSource(ints = {0, -5, Integer.MIN_VALUE})
        @DisplayName("size<1 は 400（field=size）")
        void 一未満のsizeは400(int size) {
            assertInvalid(() -> PageRequests.of(0, size), "size", PageRequests.INVALID_SIZE_KEY);
        }

        @Test
        @DisplayName("page と size が両方不正なら fieldErrors は page を先に報告する")
        void 両方不正() {
            assertInvalid(() -> PageRequests.of(-1, 0), "page", PageRequests.INVALID_PAGE_KEY);
        }

        @Test
        @DisplayName("桁あふれ（page*size > Integer.MAX_VALUE）は 400（field=page）")
        void 桁あふれは400() {
            assertInvalid(() -> PageRequests.of(Integer.MAX_VALUE, 20), "page", PageRequests.PAGE_OUT_OF_RANGE_KEY);
            assertInvalid(() -> PageRequests.of(21_474_837, 100), "page", PageRequests.PAGE_OUT_OF_RANGE_KEY);
            // 丸め後の size で判定する（size=100000 は 100 に丸めたうえで 21474837*100 があふれる）
            assertInvalid(() -> PageRequests.of(21_474_837, 100_000), "page", PageRequests.PAGE_OUT_OF_RANGE_KEY);
        }

        @Test
        @DisplayName("桁あふれ直前（page*size == Integer.MAX_VALUE 以下）は通る")
        void 桁あふれ直前は通る() {
            // 21474836 * 100 = 2147483600 <= 2147483647
            PageRequest pr = PageRequests.of(21_474_836, 100);
            assertThat(pr.getOffset()).isEqualTo(2_147_483_600L);
            // Integer.MAX_VALUE * 1 はちょうど上限で通る
            assertThat(PageRequests.of(Integer.MAX_VALUE, 1).getOffset()).isEqualTo(Integer.MAX_VALUE);
        }
    }

    @Nested
    @DisplayName("of(page, size, sort) / of(page, size, maxSize)")
    class OfVariants {

        @Test
        @DisplayName("Sort 付きは Sort を保ったまま検証・丸めを行う")
        void sort付き() {
            Sort sort = Sort.by(Sort.Order.desc("createdAt"));
            PageRequest pr = PageRequests.of(1, 500, sort);
            assertThat(pr.getSort()).isEqualTo(sort);
            assertThat(pr.getPageSize()).isEqualTo(CommonConstants.MAX_PAGE_SIZE);
            assertInvalid(() -> PageRequests.of(-1, 20, sort), "page", PageRequests.INVALID_PAGE_KEY);
            assertInvalid(() -> PageRequests.of(0, 0, sort), "size", PageRequests.INVALID_SIZE_KEY);
        }

        @Test
        @DisplayName("独自 maxSize で丸める（上限ちょうどは丸めない）")
        void 独自上限() {
            assertThat(PageRequests.of(0, 50, 50).getPageSize()).isEqualTo(50);
            assertThat(PageRequests.of(0, 51, 50).getPageSize()).isEqualTo(50);
            assertThat(PageRequests.of(0, 10, 50).getPageSize()).isEqualTo(10);
            assertInvalid(() -> PageRequests.of(0, 0, 50), "size", PageRequests.INVALID_SIZE_KEY);
        }
    }

    @Nested
    @DisplayName("offset(page, size)")
    class Offset {

        @Test
        @DisplayName("long で計算し、丸め後の size を使う")
        void longで計算() {
            assertThat(PageRequests.offset(3, 20)).isEqualTo(60L);
            assertThat(PageRequests.offset(3, 100_000)).isEqualTo(300L);
            assertThat(PageRequests.offset(21_474_836, 100)).isEqualTo(2_147_483_600L);
        }

        @Test
        @DisplayName("不正値と桁あふれは 400")
        void 不正値は400() {
            assertInvalid(() -> PageRequests.offset(-1, 20), "page", PageRequests.INVALID_PAGE_KEY);
            assertInvalid(() -> PageRequests.offset(0, 0), "size", PageRequests.INVALID_SIZE_KEY);
            assertInvalid(() -> PageRequests.offset(Integer.MAX_VALUE, 20), "page", PageRequests.PAGE_OUT_OF_RANGE_KEY);
        }

        @Test
        @DisplayName("上限を超える size を 400 にする版（丸めない）。上限ちょうどは通し、ほかの検証は offset と同じ")
        void offsetRejectingLargeSize() {
            assertThat(PageRequests.offsetRejectingLargeSize(2, 100)).isEqualTo(200L);
            assertInvalid(() -> PageRequests.offsetRejectingLargeSize(0, 101), "size",
                    PageRequests.SIZE_TOO_LARGE_KEY);
            assertInvalid(() -> PageRequests.offsetRejectingLargeSize(-1, 20), "page", PageRequests.INVALID_PAGE_KEY);
            assertInvalid(() -> PageRequests.offsetRejectingLargeSize(0, 0), "size", PageRequests.INVALID_SIZE_KEY);
        }
    }

    @Nested
    @DisplayName("limit(limit, default, max)")
    class Limit {

        @Test
        @DisplayName("null は既定値、範囲内はそのまま、上限超は上限へ丸める")
        void 正常系() {
            assertThat(PageRequests.limit(null, 20, 50)).isEqualTo(20);
            assertThat(PageRequests.limit(1, 20, 50)).isEqualTo(1);
            assertThat(PageRequests.limit(50, 20, 50)).isEqualTo(50);
            assertThat(PageRequests.limit(51, 20, 50)).isEqualTo(50);
            assertThat(PageRequests.limit(Integer.MAX_VALUE, 20, 50)).isEqualTo(50);
        }

        @ParameterizedTest
        @ValueSource(ints = {0, -1, Integer.MIN_VALUE})
        @DisplayName("1 未満は 400（field=limit）")
        void 一未満は400(int limit) {
            assertInvalid(() -> PageRequests.limit(limit, 20, 50), "limit", PageRequests.INVALID_LIMIT_KEY);
        }
    }

    @Nested
    @DisplayName("cursorId(cursor)")
    class CursorId {

        @Test
        @DisplayName("null・空白は先頭（null）、数字は Long")
        void 正常系() {
            assertThat(PageRequests.cursorId(null)).isNull();
            assertThat(PageRequests.cursorId("  ")).isNull();
            assertThat(PageRequests.cursorId("12345")).isEqualTo(12345L);
        }

        @ParameterizedTest
        @ValueSource(strings = {"abc", "1.5", "99999999999999999999", "-1", "0", "1e3"})
        @DisplayName("数字でない・桁あふれ・正でないカーソルは 400（field=cursor）")
        void 不正カーソルは400(String cursor) {
            assertInvalid(() -> PageRequests.cursorId(cursor), "cursor", PageRequests.INVALID_CURSOR_KEY);
        }

        @ParameterizedTest
        @ValueSource(strings = {"１２３", "12３", "٣"})
        @DisplayName("全角数字・ASCII 以外の Unicode 数字は 400（ASCII の 0-9 だけを許す）")
        void 全角数字のカーソルは400(String cursor) {
            assertInvalid(() -> PageRequests.cursorId(cursor), "cursor", PageRequests.INVALID_CURSOR_KEY);
        }
    }

    @Test
    @DisplayName("Pageable の自動丸め上限（application.yml max-page-size）と CommonConstants.MAX_PAGE_SIZE が一致する")
    void ymlの上限と定数が一致する() throws IOException {
        Path yml = Path.of("src", "main", "resources", "application.yml");
        if (!Files.isRegularFile(yml)) {
            yml = Path.of("backend").resolve(yml);
        }
        String text = Files.readString(yml, StandardCharsets.UTF_8);
        Matcher m = Pattern.compile("(?m)^\\s*max-page-size:\\s*(\\d+)\\s*$").matcher(text);
        assertThat(m.find()).as("application.yml に max-page-size が見つからない").isTrue();
        assertThat(Integer.parseInt(m.group(1)))
                .as("ページサイズ上限の二重管理がずれている（正本は CommonConstants.MAX_PAGE_SIZE）")
                .isEqualTo(CommonConstants.MAX_PAGE_SIZE);
    }

    private static void assertInvalid(Executable call, String field, String messageKey) {
        assertThatThrownBy(call::execute)
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    BusinessException be = (BusinessException) ex;
                    assertThat(be.getErrorCode()).isEqualTo(CommonErrorCode.COMMON_001);
                    assertThat(be.getHttpStatusOverride()).isNull();
                    assertThat(be.getFieldErrors()).singleElement().satisfies(fe -> {
                        assertThat(fe.getField()).isEqualTo(field);
                        assertThat(fe.getMessageKey()).isEqualTo(messageKey);
                        assertThat(fe.getMessage()).isNotBlank();
                    });
                });
    }
}
