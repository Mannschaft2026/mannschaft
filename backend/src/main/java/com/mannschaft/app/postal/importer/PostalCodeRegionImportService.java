package com.mannschaft.app.postal.importer;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 日本郵便 KEN_ALL（utf_ken_all.csv）を {@code postal_code_regions} へ取り込む（CMP-261216-1824）。
 *
 * <p>先頭列＝5桁の全国地方公共団体コード、3列目＝7桁郵便番号。同じ (郵便番号, 市区町村) の重複行
 * （町域名の長い行の分割など）は1行にまとめて upsert し、今回の CSV に無い行を削除する。
 * 取り込み全体は1トランザクションで、不正な行や空の CSV は例外にして何も変えない
 * （壊れたファイルでマスタが欠けないようにする）。約12万行を想定し JDBC バッチで書く。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PostalCodeRegionImportService {

    /** JDBC バッチ 1 回あたりの件数。 */
    private static final int BATCH_SIZE = 5_000;

    private static final Pattern CITY_CODE = Pattern.compile("^[0-9]{5}$");
    private static final Pattern POSTAL_CODE = Pattern.compile("^[0-9]{7}$");

    private static final String UPSERT_SQL = """
            INSERT INTO postal_code_regions (postal_code, prefecture_code, city_code)
            VALUES (?, ?, ?) AS new
            ON DUPLICATE KEY UPDATE prefecture_code = new.prefecture_code
            """;

    private static final String DELETE_SQL =
            "DELETE FROM postal_code_regions WHERE postal_code = ? AND city_code = ?";

    private final JdbcTemplate jdbcTemplate;

    /**
     * KEN_ALL の CSV（UTF-8）を取り込む。
     *
     * @param csv utf_ken_all.csv の内容
     * @return 取り込み結果
     * @throws IllegalStateException 不正な行がある、または1行も無い
     */
    @Transactional
    public ImportResult importKenAll(Reader csv) {
        Map<Key, Object[]> rows = parse(csv);
        if (rows.isEmpty()) {
            throw new IllegalStateException("KEN_ALL に取り込める行がありません");
        }
        batch(UPSERT_SQL, new ArrayList<>(rows.values()));

        List<Object[]> stale = new ArrayList<>();
        jdbcTemplate.query("SELECT postal_code, city_code FROM postal_code_regions", rs -> {
            String postalCode = rs.getString(1);
            String cityCode = rs.getString(2);
            if (!rows.containsKey(new Key(postalCode, cityCode))) {
                stale.add(new Object[] {postalCode, cityCode});
            }
        });
        batch(DELETE_SQL, stale);

        log.info("KEN_ALL 取り込み完了: upsert={}, delete={}", rows.size(), stale.size());
        return new ImportResult(rows.size(), stale.size());
    }

    private void batch(String sql, List<Object[]> params) {
        for (int from = 0; from < params.size(); from += BATCH_SIZE) {
            jdbcTemplate.batchUpdate(sql, params.subList(from, Math.min(from + BATCH_SIZE, params.size())));
        }
    }

    private Map<Key, Object[]> parse(Reader csv) {
        Map<Key, Object[]> rows = new LinkedHashMap<>();
        try {
            BufferedReader reader = new BufferedReader(csv);
            String line;
            int lineNumber = 0;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                if (lineNumber == 1 && line.startsWith("\uFEFF")) {
                    line = line.substring(1);
                }
                if (line.isBlank()) {
                    continue;
                }
                // 先頭3列（団体コード・旧郵便番号・郵便番号）はカンマを含まない。
                String[] columns = line.split(",", 4);
                String cityCode = columns.length < 3 ? "" : unquote(columns[0]);
                String postalCode = columns.length < 3 ? "" : unquote(columns[2]);
                if (!CITY_CODE.matcher(cityCode).matches() || !POSTAL_CODE.matcher(postalCode).matches()) {
                    throw new IllegalStateException("KEN_ALL の形式が不正です: line=" + lineNumber);
                }
                rows.putIfAbsent(new Key(postalCode, cityCode),
                        new Object[] {postalCode, cityCode.substring(0, 2), cityCode});
            }
        } catch (IOException e) {
            throw new UncheckedIOException("KEN_ALL の読み込みに失敗", e);
        }
        return rows;
    }

    private static String unquote(String value) {
        return value.replace("\"", "").trim();
    }

    private record Key(String postalCode, String cityCode) {
    }

    /**
     * 取り込み結果。
     *
     * @param upsertedRows 今回の CSV から upsert した (郵便番号, 市区町村) の行数
     * @param deletedRows  今回の CSV に無かったため削除した行数
     */
    public record ImportResult(int upsertedRows, int deletedRows) {
    }
}
