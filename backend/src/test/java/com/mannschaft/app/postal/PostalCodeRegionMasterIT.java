package com.mannschaft.app.postal;

import com.mannschaft.app.postal.importer.PostalCodeRegionImportService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.BoundSqlCapture;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261216-1824 郵便番号→地方公共団体コードのマスタ（postal_code_regions）の受け入れテスト（試練 / red 先行）。
 *
 * <p>取り込みは日本郵便 KEN_ALL（utf_ken_all.csv）と同じ形の小さなフィクスチャ
 * （{@code src/test/resources/postal/cmp1824/}）で行う。v1 は 7 行・6 組（100-0005 千代田区丸の内は、
 * 町域名の長い行の分割と同じく同じ (郵便番号, 市区町村) が2行ある）。v2 は v1 から 060-0001 札幌市中央区を消したもの。
 * 取り込みは「今回の CSV に無い行を削除する」ため、表全体が CSV の内容と一致することを検査する。
 * 実コミットを観測するためクラス {@code @Transactional} を付けない（他試験は各自 BeforeEach でマスタを入れ直す）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261216-1824 郵便番号→地域コードのマスタ（試練）")
class PostalCodeRegionMasterIT extends AbstractMySqlIntegrationTest {

    private static final List<String> V1_ROWS = List.of(
            "0600001:01:01101", "1000001:13:13101", "1000005:13:13101",
            "1600022:13:13104", "2300051:14:14101", "2310023:14:14104");

    @Autowired private PostalCodeRegionImportService importService;
    @Autowired private PostalRegionCodeService regionCodeService;
    @Autowired private JdbcTemplate jdbc;

    @Test
    @DisplayName("AC-14: 同じ CSV を2回取り込んでも重複せず、CSV 内の同一 (郵便番号, 市区町村) の重複行も1行にまとまる")
    void ac14_同じCSVの再取り込みで重複しない() throws IOException {
        importFixture("ken_all_v1.csv");
        List<String> first = allRows();
        importFixture("ken_all_v1.csv");

        assertThat(first).as("1回目: 6組").containsExactlyElementsOf(V1_ROWS);
        assertThat(allRows()).as("2回目も同じ6組").containsExactlyElementsOf(V1_ROWS);
    }

    @Test
    @DisplayName("AC-14: CSV から消えた郵便番号（060-0001）は再取り込みで削除される")
    void ac14_CSVから消えた番号は削除される() throws IOException {
        importFixture("ken_all_v1.csv");
        assertThat(allRows()).as("前提: v1 の取り込み").contains("0600001:01:01101");

        importFixture("ken_all_v2.csv");

        assertThat(allRows()).as("v2 に無い 060-0001 は消え、他は残る")
                .containsExactlyElementsOf(V1_ROWS.stream().filter(r -> !r.startsWith("0600001")).toList());
    }

    /**
     * まとめ引き（バックフィルが使う）の SELECT 文の数を、50 件と 500 件の郵便番号で比べる（ドライバ層で捕捉）。
     */
    @Test
    @DisplayName("AC-15: 郵便番号のまとめ引きの問い合わせ回数が件数 N に比例しない（N=50 と N=500）")
    void ac15_マスタ参照の問い合わせ回数はNに比例しない() {
        jdbc.update("INSERT IGNORE INTO postal_code_regions (postal_code, prefecture_code, city_code) VALUES ('1000001', '13', '13101')");

        int selects50 = measureSelects(50);
        int selects500 = measureSelects(500);

        assertThat(selects500 - selects50)
                .as("N=50: %d 文, N=500: %d 文", selects50, selects500)
                .isLessThanOrEqualTo(2);
    }

    // ------------------------------------------------------------------

    private int measureSelects(int n) {
        List<String> codes = new ArrayList<>();
        codes.add("100-0001");
        for (int i = 1; i < n; i++) {
            codes.add(String.format("0001%03d", i));
        }
        Map<String, RegionCodes> result;
        List<String> statements;
        try (BoundSqlCapture.Window window = BoundSqlCapture.open()) {
            result = regionCodeService.resolveJapanesePostalCodes(codes);
            statements = window.statements();
        }
        assertThat(result.get("1000001")).as("N=%d: 収録済みの番号が引ける（前提）", n)
                .isEqualTo(new RegionCodes("13", "13101"));
        return (int) statements.stream().filter(Objects::nonNull)
                .map(s -> s.trim().toLowerCase(Locale.ROOT))
                .filter(s -> s.contains("select"))
                .count();
    }

    private void importFixture(String name) throws IOException {
        try (Reader reader = new InputStreamReader(Objects.requireNonNull(
                getClass().getResourceAsStream("/postal/cmp1824/" + name)), StandardCharsets.UTF_8)) {
            importService.importKenAll(reader);
        }
    }

    private List<String> allRows() {
        return jdbc.queryForList(
                "SELECT CONCAT(postal_code, ':', prefecture_code, ':', city_code) FROM postal_code_regions "
                        + "ORDER BY postal_code, city_code", String.class);
    }
}
