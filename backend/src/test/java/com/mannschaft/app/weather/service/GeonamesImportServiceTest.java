package com.mannschaft.app.weather.service;

import com.mannschaft.app.weather.entity.GeonamesMetadataEntity;
import com.mannschaft.app.weather.repository.GeonamesMetadataRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link GeonamesImportService} の単体テスト。
 *
 * <p>TSV パース（{@code parseLine}）の正規化挙動を中心に検証する。
 * private メソッドのため {@link ReflectionTestUtils} 経由で呼び出す。</p>
 *
 * <p>2026-05-18 根治治療: マスタ書き込み時に JP 郵便番号が正規化されていなかったため、
 * 引き当てが恒常的に失敗していた。本テストはその回帰防止。</p>
 */
@DisplayName("GeonamesImportService 単体テスト")
@ExtendWith(MockitoExtension.class)
class GeonamesImportServiceTest {

    @Mock private JdbcTemplate jdbcTemplate;
    @Mock private GeonamesMetadataRepository geonamesMetadataRepository;

    /** GeoNames TSV の 12 カラムを生成するヘルパ。 */
    private static String tsvLine(String country, String postal, String place,
                                  String admin1, String admin2, String lat, String lon, String acc) {
        return String.join("\t",
                country, postal, place,
                admin1, "",        // admin1_name, admin1_code
                admin2, "",        // admin2_name, admin2_code
                "", "",            // admin3_name, admin3_code
                lat, lon, acc
        );
    }

    @Test
    @DisplayName("CMP-260910-0045: postal_codes の時刻列は UTC_TIMESTAMP() で充填され、セッションTZ依存の NOW() を使わない")
    void upsertSql_fillsTimeColumnsWithUtcTimestamp() {
        String sql = (String) ReflectionTestUtils.getField(GeonamesImportService.class, "UPSERT_SQL");

        assertThat(sql).doesNotContainIgnoringCase("NOW()");
        assertThat(sql).contains("?, UTC_TIMESTAMP())");
        assertThat(sql).contains("updated_at = UTC_TIMESTAMP()");
    }

    @Test
    @DisplayName("JP の hyphen 入り郵便番号は正規化形（7 桁・ハイフン無）で書き込まれる")
    void parseLine_normalizesJpPostalCode() {
        GeonamesImportService service =
                new GeonamesImportService(jdbcTemplate, geonamesMetadataRepository);
        String line = tsvLine("JP", "490-1401", "AisaiCity", "Aichi", "Aisai-shi",
                "35.16", "136.74", "4");

        Object[] row = ReflectionTestUtils.invokeMethod(service, "parseLine", line);

        assertThat(row).isNotNull();
        assertThat(row[0]).isEqualTo("JP");
        // ハイフン除去された 7 桁
        assertThat(row[1]).isEqualTo("4901401");
        assertThat(row[2]).isEqualTo("AisaiCity");
        assertThat(row[3]).isEqualTo("Aichi");
        assertThat(row[4]).isEqualTo("Aisai-shi");
        assertThat(row[5]).isEqualTo(new BigDecimal("35.16"));
        assertThat(row[6]).isEqualTo(new BigDecimal("136.74"));
        assertThat(row[7]).isEqualTo((short) 4);
    }

    @Test
    @DisplayName("JP の 7 桁未満は左ゼロパディングされる")
    void parseLine_padsShortJpPostalCode() {
        GeonamesImportService service =
                new GeonamesImportService(jdbcTemplate, geonamesMetadataRepository);
        String line = tsvLine("JP", "123", "X", "Y", "Z", "10.0", "20.0", "1");

        Object[] row = ReflectionTestUtils.invokeMethod(service, "parseLine", line);

        assertThat(row).isNotNull();
        assertThat(row[1]).isEqualTo("0000123");
    }

    @Test
    @DisplayName("非 JP は大文字化されるがハイフンは保持される")
    void parseLine_uppercasesNonJpPostalCode() {
        GeonamesImportService service =
                new GeonamesImportService(jdbcTemplate, geonamesMetadataRepository);
        String line = tsvLine("GB", "sw1a 1aa", "London", "England", "Westminster",
                "51.50", "-0.12", "6");

        Object[] row = ReflectionTestUtils.invokeMethod(service, "parseLine", line);

        assertThat(row).isNotNull();
        assertThat(row[0]).isEqualTo("GB");
        assertThat(row[1]).isEqualTo("SW1A 1AA");
    }

    @Test
    @DisplayName("国コード/郵便番号が空白の行は null（スキップ）")
    void parseLine_returnsNullForBlankCountryOrPostal() {
        GeonamesImportService service =
                new GeonamesImportService(jdbcTemplate, geonamesMetadataRepository);

        Object[] r1 = ReflectionTestUtils.invokeMethod(service, "parseLine",
                tsvLine("", "490-1401", "X", "Y", "Z", "1", "2", "3"));
        Object[] r2 = ReflectionTestUtils.invokeMethod(service, "parseLine",
                tsvLine("JP", "", "X", "Y", "Z", "1", "2", "3"));

        assertThat(r1).isNull();
        assertThat(r2).isNull();
    }

    @Test
    @DisplayName("緯度・経度が空白の行は null（スキップ）")
    void parseLine_returnsNullForMissingCoords() {
        GeonamesImportService service =
                new GeonamesImportService(jdbcTemplate, geonamesMetadataRepository);

        Object[] row = ReflectionTestUtils.invokeMethod(service, "parseLine",
                tsvLine("JP", "490-1401", "X", "Y", "Z", "", "", "3"));

        assertThat(row).isNull();
    }

    @Test
    @DisplayName("カラム数が 12 未満の行は null（破損行スキップ）")
    void parseLine_returnsNullForTooFewColumns() {
        GeonamesImportService service =
                new GeonamesImportService(jdbcTemplate, geonamesMetadataRepository);

        Object[] row = ReflectionTestUtils.invokeMethod(service, "parseLine",
                "JP\t490-1401\tplace");

        assertThat(row).isNull();
    }

    @Test
    @DisplayName("空行は null（スキップ）")
    void parseLine_returnsNullForEmptyLine() {
        GeonamesImportService service =
                new GeonamesImportService(jdbcTemplate, geonamesMetadataRepository);

        Object[] row = ReflectionTestUtils.invokeMethod(service, "parseLine", "");

        assertThat(row).isNull();
    }

    // ------------------------------------------------------------------
    // CMP-261014-1421: zip ストリームの読み切りと後続処理への到達
    // ------------------------------------------------------------------

    @TempDir
    Path tempDir;

    /** 連番の JP 郵便番号行を {@code count} 行生成する（{@code offset} から採番）。 */
    private static String tsvRows(int offset, int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            sb.append(tsvLine("JP", String.format("%07d", offset + i), "P", "A1", "A2",
                    "35.0", "135.0", "4")).append('\n');
        }
        return sb.toString();
    }

    /** 名前と本文の組を順にエントリとして持つ zip を作る。 */
    private Path writeZip(String... nameAndContent) throws IOException {
        Path zip = tempDir.resolve("allCountries.zip");
        try (OutputStream os = Files.newOutputStream(zip);
             ZipOutputStream zout = new ZipOutputStream(os)) {
            for (int i = 0; i < nameAndContent.length; i += 2) {
                zout.putNextEntry(new ZipEntry(nameAndContent[i]));
                zout.write(nameAndContent[i + 1].getBytes(StandardCharsets.UTF_8));
                zout.closeEntry();
            }
        }
        return zip;
    }

    /** batchUpdate に渡されたバッチの件数を、呼ばれた時点で記録する（呼び出し後に clear されるため）。 */
    private List<Integer> recordBatchSizes() {
        List<Integer> sizes = new ArrayList<>();
        when(jdbcTemplate.batchUpdate(anyString(), anyList())).thenAnswer(inv -> {
            List<?> batch = inv.getArgument(1);
            sizes.add(batch.size());
            return new int[batch.size()];
        });
        return sizes;
    }

    @Test
    @DisplayName("CMP-261014-1421: 5,101 行の zip は端数バッチまで反映され、行数下限チェックを通って geonames_metadata が更新される")
    void importFromZip_5101Rows_flushesTailBatchAndRecordsMetadata() throws IOException {
        GeonamesImportService service =
                new GeonamesImportService(jdbcTemplate, geonamesMetadataRepository);
        List<Integer> batchSizes = recordBatchSizes();
        when(geonamesMetadataRepository.findById((short) 1)).thenReturn(Optional.empty());
        // 単一エントリの zip でも、読み終えた後の getNextEntry で zip ストリームが閉じていてはならない
        // （複数エントリは importFromZip_multipleEntries_readsAllTxtEntries で検証する）
        Path zip = writeZip("allCountries.txt", tsvRows(0, 5_101));

        GeonamesImportService.GeonamesImportResult result = service.importFromZip(zip, 5_101L);

        assertThat(result.rowCount()).isEqualTo(5_101L);
        assertThat(batchSizes).containsExactly(5_000, 101);
        ArgumentCaptor<GeonamesMetadataEntity> captor =
                ArgumentCaptor.forClass(GeonamesMetadataEntity.class);
        verify(geonamesMetadataRepository).save(captor.capture());
        assertThat(captor.getValue().getImportedRowCount()).isEqualTo(5_101L);
        assertThat(captor.getValue().getSourceVersion()).startsWith("allCountries-");
    }

    @Test
    @DisplayName("CMP-261014-1421: 複数エントリ（txt / 非 txt / txt）の zip は全 txt エントリを読み切る")
    void importFromZip_multipleEntries_readsAllTxtEntries() throws IOException {
        GeonamesImportService service =
                new GeonamesImportService(jdbcTemplate, geonamesMetadataRepository);
        List<Integer> batchSizes = recordBatchSizes();
        when(geonamesMetadataRepository.findById((short) 1)).thenReturn(Optional.empty());
        Path zip = writeZip(
                "allCountries.txt", tsvRows(0, 5_000),
                "notes.csv", "ignored\tcontent\n",
                "extra.txt", tsvRows(5_000, 101));

        GeonamesImportService.GeonamesImportResult result = service.importFromZip(zip, 1L);

        assertThat(result.rowCount()).isEqualTo(5_101L);
        assertThat(batchSizes).containsExactly(5_000, 101);
        verify(geonamesMetadataRepository).save(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("CMP-261014-1421: 行数下限未満は読み切った上で行数下限チェックで中止し、geonames_metadata を更新しない")
    void importFromZip_belowMinRowCount_stopsAtRowCountCheck() throws IOException {
        GeonamesImportService service =
                new GeonamesImportService(jdbcTemplate, geonamesMetadataRepository);
        List<Integer> batchSizes = recordBatchSizes();
        Path zip = writeZip("allCountries.txt", tsvRows(0, 5_101));

        assertThatThrownBy(() -> service.importFromZip(zip, 5_102L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("行数が下限 5102 未満: 5101");
        assertThat(batchSizes).containsExactly(5_000, 101);
        verify(geonamesMetadataRepository, never()).save(org.mockito.ArgumentMatchers.any());
    }
}
