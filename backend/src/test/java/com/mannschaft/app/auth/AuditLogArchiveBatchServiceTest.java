package com.mannschaft.app.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.mannschaft.app.auth.entity.AuditLogEntity;
import com.mannschaft.app.auth.repository.AuditLogRepository;
import com.mannschaft.app.auth.service.AuditLogArchiveBatchService;
import com.mannschaft.app.common.storage.StorageService;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link AuditLogArchiveBatchService} の単体テスト。
 *
 * <p>本テストは監査ログの「アーカイブ内容」と「DB からの削除範囲」が
 * 常に一致することを守る番人である。両者がずれると、監査ログが
 * R2 に残らないまま DB から消え、事後追跡が不可能になる。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AuditLogArchiveBatchService 単体テスト")
class AuditLogArchiveBatchServiceTest {

    /** 本番実装と同じページサイズ（境界値テスト用）。*/
    private static final int PAGE_SIZE = 1000;

    @Mock
    private AuditLogRepository auditLogRepository;

    @Mock
    private StorageService storageService;

    @Mock
    private JdbcTemplate jdbcTemplate;

    @Spy
    private ObjectMapper objectMapper = new ObjectMapper();

    /** 固定時刻 2026-10-12T00:00Z（UTC）。基準日時(UTC)は 2024-10-12T00:00。*/
    private static final Instant NOW = Instant.parse("2026-10-12T00:00:00Z");

    private AuditLogArchiveBatchService sut;

    @BeforeEach
    void setUp() {
        sut = newSut(NOW);
    }

    private AuditLogArchiveBatchService newSut(Instant now) {
        return new AuditLogArchiveBatchService(auditLogRepository, storageService, objectMapper,
                jdbcTemplate, Clock.fixed(now, ZoneOffset.UTC));
    }

    /** DB 格納基準の UTC 壁時計を、JPA が読み戻す値（JVM 既定ゾーン = SERVER_ZONE の壁時計）へ変換する。*/
    private static LocalDateTime readBack(LocalDateTime utcWallClock) {
        return utcWallClock.atOffset(ZoneOffset.UTC)
                .atZoneSameInstant(UserZoneLocalDateTimeParser.SERVER_ZONE).toLocalDateTime();
    }

    /** 読み戻された値から、DB 上の UTC 壁時計へ戻す。*/
    private static LocalDateTime utcOf(LocalDateTime readBack) {
        return readBack.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE)
                .withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }

    /** 年月 → その月に存在する監査ログ（id 昇順）。{@link #givenLogs} で組み立てる。*/
    private final Map<YearMonth, List<AuditLogEntity>> fixture = new HashMap<>();

    // ─────────────────────────────────────────────
    // archiveOldLogs
    // ─────────────────────────────────────────────

    @Nested
    @DisplayName("archiveOldLogs")
    class ArchiveOldLogs {

        @Test
        @DisplayName("AC-0-3: 対象0件_R2に空ファイルを作らず正常終了する")
        void 対象なし_何もしない() {
            // given: 閾値より古いログが1件も無い
            when(auditLogRepository.findOldestCreatedAtBefore(any())).thenReturn(null);

            // when
            sut.archiveOldLogs();

            // then
            verify(storageService, never()).upload(any(), any(byte[].class), any());
            verify(jdbcTemplate, never()).execute(any(String.class));
        }

        @Test
        @DisplayName("対象あり_月ごとにR2アップロードしてパーティションDROPされる")
        void 対象あり_R2にアップロードしてパーティションDROPされる() {
            // given
            givenLogs(YearMonth.of(2020, 1), 1L, 2);
            givenLogs(YearMonth.of(2020, 2), 3L, 1);
            stubRepository();

            // when
            sut.archiveOldLogs();

            // then: 2020-01 と 2020-02 の2つのオブジェクトがR2にアップロードされる
            ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
            verify(storageService, org.mockito.Mockito.times(2))
                    .upload(keyCaptor.capture(), any(byte[].class), eq("application/json"));

            assertThat(keyCaptor.getAllValues()).containsExactlyInAnyOrder(
                    "audit-archive/2020/01/audit-2020-01.json",
                    "audit-archive/2020/02/audit-2020-02.json"
            );

            // パーティション DROP が月ごとに呼ばれる
            verify(jdbcTemplate).execute(contains("p_2020_01"));
            verify(jdbcTemplate).execute(contains("p_2020_02"));
        }

        @Test
        @DisplayName("AC-0-3: ログが存在しない月のパーティションはDROPも空アップロードもしない")
        void 空の月はDROPもアップロードもしない() {
            // given: 2020-01 のみ存在し、2020-02 は空
            givenLogs(YearMonth.of(2020, 1), 1L, 3);
            stubRepository();

            // when
            sut.archiveOldLogs();

            // then: アップロードは1回だけ、DROP も 2020-01 のみ
            verify(storageService, org.mockito.Mockito.times(1))
                    .upload(any(), any(byte[].class), any());
            verify(jdbcTemplate, org.mockito.Mockito.times(1)).execute(any(String.class));
            verify(jdbcTemplate).execute(contains("p_2020_01"));
        }

        @Test
        @DisplayName("AC-0-1: 1000行超でもR2出力に同一ログIDの重複が0件")
        void 大量件数でもログIDが重複しない() {
            // given: 1ページ (1000) を大きく超える 2500 件
            givenLogs(YearMonth.of(2020, 1), 1L, 2500);
            stubRepository();

            // when
            sut.archiveOldLogs();

            // then
            List<Long> uploadedIds = capturedUploadedIds();
            assertThat(uploadedIds).hasSize(2500);
            assertThat(uploadedIds).doesNotHaveDuplicates();
            assertThat(uploadedIds).containsExactlyInAnyOrderElementsOf(expectedIds(YearMonth.of(2020, 1)));
        }

        @Test
        @DisplayName("AC-0-2: 閾値以前の全対象行をアーカイブしきる（アーカイブ件数＝削除対象件数）")
        void 全対象行をアーカイブしきる() {
            // given: 3ヶ月にまたがる大量データ
            givenLogs(YearMonth.of(2020, 1), 1L, 1500);
            givenLogs(YearMonth.of(2020, 2), 2001L, 700);
            givenLogs(YearMonth.of(2020, 3), 3001L, 1000);
            stubRepository();

            // when
            sut.archiveOldLogs();

            // then: アーカイブされた件数が対象総数と一致し、DROP は3ヶ月分
            List<Long> uploadedIds = capturedUploadedIds();
            assertThat(uploadedIds).hasSize(1500 + 700 + 1000);
            assertThat(uploadedIds).doesNotHaveDuplicates();
            verify(jdbcTemplate).execute(contains("p_2020_01"));
            verify(jdbcTemplate).execute(contains("p_2020_02"));
            verify(jdbcTemplate).execute(contains("p_2020_03"));
        }

        @Test
        @DisplayName("AC-0-4: ちょうどPAGE_SIZE件でも重複なく全件アーカイブされる")
        void 境界値_ちょうど1ページ() {
            // given
            givenLogs(YearMonth.of(2020, 1), 1L, PAGE_SIZE);
            stubRepository();

            // when
            sut.archiveOldLogs();

            // then
            List<Long> uploadedIds = capturedUploadedIds();
            assertThat(uploadedIds).hasSize(PAGE_SIZE);
            assertThat(uploadedIds).doesNotHaveDuplicates();
            verify(jdbcTemplate).execute(contains("p_2020_01"));
        }

        @Test
        @DisplayName("AC-0-4: PAGE_SIZE+1件でも重複なく全件アーカイブされる")
        void 境界値_1ページ超過1件() {
            // given
            givenLogs(YearMonth.of(2020, 1), 1L, PAGE_SIZE + 1);
            stubRepository();

            // when
            sut.archiveOldLogs();

            // then
            List<Long> uploadedIds = capturedUploadedIds();
            assertThat(uploadedIds).hasSize(PAGE_SIZE + 1);
            assertThat(uploadedIds).doesNotHaveDuplicates();
            verify(jdbcTemplate).execute(contains("p_2020_01"));
        }

        @Test
        @DisplayName("AC-0-5: R2アップロード失敗_パーティションDROPを実行せず失敗を呼び手へ伝える")
        void R2アップロード失敗_DB削除を実行しない() {
            // given
            givenLogs(YearMonth.of(2020, 1), 1L, 1);
            stubRepository();
            org.mockito.Mockito.doThrow(new RuntimeException("R2接続失敗"))
                    .when(storageService).upload(any(), any(byte[].class), any());

            // when / then: 失敗を握り潰して正常終了させない
            //（手動起動でも失敗が呼び手へ伝わらなければ、アーカイブ未完了に運用が気付けない）
            assertThatThrownBy(() -> sut.archiveOldLogs())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("2020-01");

            // パーティション DROP は実行されない
            verify(jdbcTemplate, never()).execute(any(String.class));
        }

        @Test
        @DisplayName("AC-0-5: 複数ページの途中でR2アップロードが失敗_パーティションDROPを実行しない")
        void R2アップロード途中失敗_DB削除を実行しない() {
            // given: 2ページ分。2回目のアップロードで失敗させる
            givenLogs(YearMonth.of(2020, 1), 1L, PAGE_SIZE + 10);
            stubRepository();
            org.mockito.Mockito.doNothing().doThrow(new RuntimeException("R2接続失敗"))
                    .when(storageService).upload(any(), any(byte[].class), any());

            // when / then
            assertThatThrownBy(() -> sut.archiveOldLogs())
                    .isInstanceOf(IllegalStateException.class);

            // 一部しかアップロードできていないのでパーティションを落としてはならない
            verify(jdbcTemplate, never()).execute(any(String.class));
        }

        @Test
        @DisplayName("ある月の失敗で後続の月まで打ち切らず、成功した月は削除まで進む")
        void 失敗月があっても後続の月は処理される() {
            // given: 3ヶ月分。最初の月のアップロードだけ失敗させる
            givenLogs(YearMonth.of(2020, 1), 1L, 1);
            givenLogs(YearMonth.of(2020, 2), 11L, 1);
            givenLogs(YearMonth.of(2020, 3), 21L, 1);
            stubRepository();
            org.mockito.Mockito.doThrow(new RuntimeException("R2接続失敗"))
                    .doNothing()
                    .when(storageService).upload(any(), any(byte[].class), any());

            // when / then: 失敗月は集約例外で報告される
            assertThatThrownBy(() -> sut.archiveOldLogs())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("2020-01")
                    .hasMessageNotContaining("2020-02")
                    .hasMessageNotContaining("2020-03");

            // 失敗月は DROP せず、後続の成功月は DROP まで到達する
            verify(jdbcTemplate, never()).execute(contains("p_2020_01"));
            verify(jdbcTemplate).execute(contains("p_2020_02"));
            verify(jdbcTemplate).execute(contains("p_2020_03"));
        }

        @Test
        @DisplayName("閾値と同じ月のパーティションはDROPしない（未経過分を巻き込むため）")
        void 閾値の月はDROPしない() {
            // given: 閾値（now-2年）と同じ月にログがある
            YearMonth cutoffMonth = YearMonth.of(2024, 10);
            givenLogs(cutoffMonth, 1L, 5);
            stubRepository();

            // when
            sut.archiveOldLogs();

            // then: 当該月は次回以降に持ち越すため、アップロードも DROP もしない
            verify(storageService, never()).upload(any(), any(byte[].class), any());
            verify(jdbcTemplate, never()).execute(any(String.class));
        }
    }

    // ─────────────────────────────────────────────
    // CMP-260910-0044: 時刻基準は UTC 壁時計（パーティションと同じ基準）
    // ─────────────────────────────────────────────

    @Nested
    @DisplayName("時刻基準（UTC 壁時計）")
    class UtcBasis {

        @Test
        @DisplayName("基準日時は UTC 壁時計で作り、JPA 束縛値(JST壁時計)へ変換して渡す")
        void 基準日時はUTC基準() {
            when(auditLogRepository.findOldestCreatedAtBefore(any())).thenReturn(null);

            sut.archiveOldLogs();

            // UTC 2024-10-12T00:00 = JST 2024-10-12T09:00
            verify(auditLogRepository).findOldestCreatedAtBefore(LocalDateTime.of(2024, 10, 12, 9, 0));
        }

        @Test
        @DisplayName("月境界: UTC 1/31 16:00(JST 2/1 01:00)の最古ログは UTC の1月として処理し p_2020_01 を DROP する")
        void 最古ログの月はUTCで判定する() {
            LocalDateTime utcCreated = LocalDateTime.of(2020, 1, 31, 16, 0);
            AuditLogEntity e = createAuditLog(1L, readBack(utcCreated));
            fixture.put(YearMonth.of(2020, 1), List.of(e));
            stubRepository();

            sut.archiveOldLogs();

            verify(storageService).upload(eq("audit-archive/2020/01/audit-2020-01.json"),
                    any(byte[].class), any());
            verify(jdbcTemplate).execute(contains("p_2020_01"));
            verify(jdbcTemplate, never()).execute(contains("p_2020_02"));
        }

        @Test
        @DisplayName("月スライスの境界は UTC 月初(JST 09:00)で束縛する")
        void 月スライス境界はUTC月初() {
            givenLogs(YearMonth.of(2020, 1), 1L, 1);
            stubRepository();

            sut.archiveOldLogs();

            verify(auditLogRepository).findMonthSliceAfterId(
                    eq(LocalDateTime.of(2020, 1, 1, 9, 0)),
                    eq(LocalDateTime.of(2020, 2, 1, 9, 0)),
                    eq(0L), any());
        }

        @Test
        @DisplayName("JST では翌月でも UTC ではまだ当月: 閾値月(UTC 2024-09)は DROP しない")
        void 閾値月はUTCで判定する() {
            // UTC 2026-09-30T20:00 = JST 2026-10-01T05:00。JST で数えると閾値月は 2024-10 になり、
            // UTC の 2024-09（閾値より新しい行を含む）を誤って DROP してしまう。
            AuditLogArchiveBatchService boundary = newSut(Instant.parse("2026-09-30T20:00:00Z"));
            givenLogs(YearMonth.of(2024, 9), 1L, 3);
            stubRepository();

            boundary.archiveOldLogs();

            verify(storageService, never()).upload(any(), any(byte[].class), any());
            verify(jdbcTemplate, never()).execute(any(String.class));
        }
    }

    // ─────────────────────────────────────────────
    // CMP-261012-2344: アーカイブ JSON の created_at は ISO-8601 の UTC（ファイル名の月と同じ基準）
    // ─────────────────────────────────────────────

    @Nested
    @DisplayName("created_at の形式（ISO-8601 UTC・Z 付き・秒まで）")
    class CreatedAtFormat {

        /** 閾値は UTC 2027-01-15。処理されるのは 2026-12 以前の月。*/
        private static final Instant FORMAT_NOW = Instant.parse("2029-01-15T00:00:00Z");

        private static final String FORMAT = "^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z$";

        private AuditLogArchiveBatchService target() {
            return newSut(FORMAT_NOW);
        }

        @Test
        @DisplayName("AC-1: 秒が0でも :00 を省かず、秒未満は切り捨てる（翌月へ繰り上がらない）")
        void 秒まで固定で秒未満は切り捨て() {
            givenUtcRows(YearMonth.of(2026, 10), 1L,
                    LocalDateTime.of(2026, 10, 1, 0, 0, 0),
                    LocalDateTime.of(2026, 10, 15, 8, 30, 0),
                    LocalDateTime.of(2026, 10, 31, 23, 59, 59, 900_000_000));
            stubRepository();

            target().archiveOldLogs();

            Map<Long, Object> createdAt = createdAtById(capturedRecordsByKey());
            assertThat(createdAt.values()).allSatisfy(v -> assertThat((String) v).matches(FORMAT));
            assertThat(createdAt).containsExactly(
                    Map.entry(1L, "2026-10-01T00:00:00Z"),
                    Map.entry(2L, "2026-10-15T08:30:00Z"),
                    Map.entry(3L, "2026-10-31T23:59:59Z"));
        }

        @Test
        @DisplayName("AC-2: UTC 10/31 15:30（JST 11/1 00:30）は 10月のファイルに UTC で入り p_2026_10 を DROP する")
        void 月末のJST翌月の行() {
            givenUtcRows(YearMonth.of(2026, 10), 1L, LocalDateTime.of(2026, 10, 31, 15, 30));
            stubRepository();

            target().archiveOldLogs();

            Map<String, List<Map<String, Object>>> byKey = capturedRecordsByKey();
            assertThat(byKey).containsOnlyKeys("audit-archive/2026/10/audit-2026-10.json");
            assertThat(createdAtById(byKey)).containsExactly(Map.entry(1L, "2026-10-31T15:30:00Z"));
            verify(jdbcTemplate).execute(contains("p_2026_10"));
        }

        @Test
        @DisplayName("AC-3: 月の最終秒と翌月の月初は、それぞれ自分の月のファイルに入る")
        void 月末の最終秒と月初() {
            givenUtcRows(YearMonth.of(2026, 10), 1L, LocalDateTime.of(2026, 10, 31, 23, 59, 59));
            givenUtcRows(YearMonth.of(2026, 11), 2L, LocalDateTime.of(2026, 11, 1, 0, 0, 0));
            stubRepository();

            target().archiveOldLogs();

            Map<String, List<Map<String, Object>>> byKey = capturedRecordsByKey();
            assertThat(byKey).containsOnlyKeys(
                    "audit-archive/2026/10/audit-2026-10.json",
                    "audit-archive/2026/11/audit-2026-11.json");
            assertThat(byKey.get("audit-archive/2026/10/audit-2026-10.json"))
                    .extracting(r -> r.get("created_at")).containsExactly("2026-10-31T23:59:59Z");
            assertThat(byKey.get("audit-archive/2026/11/audit-2026-11.json"))
                    .extracting(r -> r.get("created_at")).containsExactly("2026-11-01T00:00:00Z");
        }

        @Test
        @DisplayName("AC-4: UTC 12/31 15:00（JST 翌年 1/1）は前年12月のファイルに入り、閾値の月は対象外")
        void 年末の境界と閾値の月() {
            givenUtcRows(YearMonth.of(2025, 12), 1L, LocalDateTime.of(2025, 12, 31, 15, 0));
            givenUtcRows(YearMonth.of(2027, 1), 2L, LocalDateTime.of(2027, 1, 10, 0, 0));
            stubRepository();

            target().archiveOldLogs();

            Map<String, List<Map<String, Object>>> byKey = capturedRecordsByKey();
            assertThat(byKey).containsOnlyKeys("audit-archive/2025/12/audit-2025-12.json");
            assertThat(createdAtById(byKey)).containsExactly(Map.entry(1L, "2025-12-31T15:00:00Z"));
            verify(jdbcTemplate).execute(contains("p_2025_12"));
            verify(jdbcTemplate, never()).execute(contains("p_2027_01"));
        }

        @Test
        @DisplayName("AC-5: 全パートで created_at の UTC 年月がファイル名と一致し、ID と瞬間に欠落・重複がない")
        void 全パートの不変条件() {
            YearMonth ym = YearMonth.of(2026, 10);
            LocalDateTime[] utc = new LocalDateTime[PAGE_SIZE + 1];
            for (int i = 0; i < PAGE_SIZE; i++) {
                utc[i] = ym.atDay(1).atStartOfDay().plusSeconds(i * 2678L);
            }
            utc[PAGE_SIZE] = LocalDateTime.of(2026, 10, 31, 23, 59, 59);
            givenUtcRows(ym, 1L, utc);
            stubRepository();

            target().archiveOldLogs();

            Map<String, List<Map<String, Object>>> byKey = capturedRecordsByKey();
            assertThat(byKey).containsOnlyKeys(
                    "audit-archive/2026/10/audit-2026-10.json",
                    "audit-archive/2026/10/audit-2026-10.part1.json");
            List<Long> ids = new ArrayList<>();
            byKey.forEach((key, records) -> {
                Matcher m = Pattern.compile("audit-(\\d{4}-\\d{2})").matcher(key);
                assertThat(m.find()).isTrue();
                YearMonth fileMonth = YearMonth.parse(m.group(1));
                records.forEach(r -> {
                    long id = ((Number) r.get("id")).longValue();
                    ids.add(id);
                    Instant instant = Instant.parse((String) r.get("created_at"));
                    assertThat(YearMonth.from(instant.atOffset(ZoneOffset.UTC))).isEqualTo(fileMonth);
                    assertThat(instant).isEqualTo(utc[(int) id - 1].toInstant(ZoneOffset.UTC));
                });
            });
            assertThat(ids).containsExactlyInAnyOrderElementsOf(expectedIds(ym));
        }

        @Test
        @DisplayName("AC-6: createdAt が null の行はキーを残して JSON null にし、DROP まで進む")
        void createdAtがnull() {
            YearMonth ym = YearMonth.of(2026, 10);
            fixture.put(ym, List.of(
                    createAuditLog(1L, readBack(LocalDateTime.of(2026, 10, 5, 1, 2, 3))),
                    createAuditLog(2L, null)));
            stubRepository();

            target().archiveOldLogs();

            List<Map<String, Object>> records =
                    capturedRecordsByKey().get("audit-archive/2026/10/audit-2026-10.json");
            assertThat(records).hasSize(2);
            assertThat(records.get(1)).containsKey("created_at");
            assertThat(records.get(1).get("created_at")).isNull();
            verify(jdbcTemplate).execute(contains("p_2026_10"));
        }

        @Test
        @DisplayName("AC-7: 直列化に失敗したら、アップロードも DROP もせず、失敗した月を例外で伝える")
        void 直列化失敗() throws Exception {
            givenUtcRows(YearMonth.of(2026, 10), 1L, LocalDateTime.of(2026, 10, 5, 0, 0));
            stubRepository();
            doThrow(new RuntimeException("直列化失敗")).when(objectMapper).writeValueAsBytes(any());

            assertThatThrownBy(() -> target().archiveOldLogs())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("2026-10");

            verify(storageService, never()).upload(any(), any(byte[].class), any());
            verify(jdbcTemplate, never()).execute(any(String.class));
        }

        @Test
        @DisplayName("AC-10: metadata は保存済みの文字列とバイト単位で一致して出る")
        void metadataは書き換えない() {
            String metadata = "{\"occurredAt\": \"2026-10-31T15:30:00.123456Z\",  \"note\":\"監査\"}";
            AuditLogEntity entity = createAuditLog(1L, readBack(LocalDateTime.of(2026, 10, 31, 15, 30)));
            ReflectionTestUtils.setField(entity, "metadata", metadata);
            fixture.put(YearMonth.of(2026, 10), List.of(entity));
            stubRepository();

            target().archiveOldLogs();

            Object actual = capturedRecordsByKey()
                    .get("audit-archive/2026/10/audit-2026-10.json").get(0).get("metadata");
            assertThat(((String) actual).getBytes(StandardCharsets.UTF_8))
                    .isEqualTo(metadata.getBytes(StandardCharsets.UTF_8));
        }
    }

    // ─────────────────────────────────────────────
    // buildR2Key
    // ─────────────────────────────────────────────

    @Nested
    @DisplayName("buildR2Key")
    class BuildR2Key {

        @Test
        @DisplayName("年月からR2キーが正しく生成される_1桁月")
        void 年月からR2キーが正しく生成される_1桁月() {
            String key = AuditLogArchiveBatchService.buildR2Key(YearMonth.of(2024, 3), 0);
            assertThat(key).isEqualTo("audit-archive/2024/03/audit-2024-03.json");
        }

        @Test
        @DisplayName("年月からR2キーが正しく生成される_2桁月")
        void 年月からR2キーが正しく生成される_2桁月() {
            String key = AuditLogArchiveBatchService.buildR2Key(YearMonth.of(2025, 12), 0);
            assertThat(key).isEqualTo("audit-archive/2025/12/audit-2025-12.json");
        }

        @Test
        @DisplayName("2ページ目以降は part 付きキーになり先頭ページを上書きしない")
        void パート付きキーが生成される() {
            assertThat(AuditLogArchiveBatchService.buildR2Key(YearMonth.of(2024, 3), 0))
                    .isEqualTo("audit-archive/2024/03/audit-2024-03.json");
            assertThat(AuditLogArchiveBatchService.buildR2Key(YearMonth.of(2024, 3), 1))
                    .isEqualTo("audit-archive/2024/03/audit-2024-03.part1.json");
        }
    }

    // ─────────────────────────────────────────────
    // ヘルパー
    // ─────────────────────────────────────────────

    /**
     * 指定年月に {@code count} 件のログを（id 昇順で）用意する。
     */
    private void givenLogs(YearMonth ym, long startId, int count) {
        List<AuditLogEntity> logs = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            // 月内に収まるよう日付は 1〜28 日で循環させる
            LocalDateTime createdAt = readBack(ym.atDay(1 + (i % 28)).atTime(10, 0));
            logs.add(createAuditLog(startId + i, createdAt));
        }
        fixture.put(ym, logs);
    }

    /**
     * {@link #fixture} を正とする「本物らしい」リポジトリのふるまいを仕込む。
     * キーセットページング（{@code id > cursor}）を忠実に模倣する。
     */
    private void stubRepository() {
        LocalDateTime oldest = fixture.keySet().stream()
                .min(YearMonth::compareTo)
                .map(ym -> fixture.get(ym).get(0).getCreatedAt())
                .orElse(null);
        lenient().when(auditLogRepository.findOldestCreatedAtBefore(any())).thenReturn(oldest);

        lenient().when(auditLogRepository.findMonthSliceAfterId(any(), any(), anyLong(), any()))
                .thenAnswer(invocation -> {
                    LocalDateTime from = invocation.getArgument(0);
                    Long cursor = invocation.getArgument(2);
                    Pageable pageable = invocation.getArgument(3);
                    List<AuditLogEntity> monthLogs =
                            fixture.getOrDefault(YearMonth.from(utcOf(from).toLocalDate()), List.of());
                    return monthLogs.stream()
                            .filter(e -> e.getId() > cursor)
                            .limit(pageable.getPageSize())
                            .toList();
                });
    }

    /**
     * R2 にアップロードされた JSON を全て読み戻し、含まれるログ ID を連結して返す。
     */
    private List<Long> capturedUploadedIds() {
        ArgumentCaptor<byte[]> bodyCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(storageService, org.mockito.Mockito.atLeastOnce())
                .upload(any(), bodyCaptor.capture(), any());

        List<Long> ids = new ArrayList<>();
        for (byte[] body : bodyCaptor.getAllValues()) {
            readRecords(body).forEach(r -> ids.add(((Number) r.get("id")).longValue()));
        }
        return ids;
    }

    /** アップロードされた JSON を、キーごとのレコード一覧として読み戻す。*/
    private Map<String, List<Map<String, Object>>> capturedRecordsByKey() {
        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<byte[]> bodyCaptor = ArgumentCaptor.forClass(byte[].class);
        verify(storageService, org.mockito.Mockito.atLeastOnce())
                .upload(keyCaptor.capture(), bodyCaptor.capture(), eq("application/json"));

        Map<String, List<Map<String, Object>>> byKey = new LinkedHashMap<>();
        for (int i = 0; i < keyCaptor.getAllValues().size(); i++) {
            String key = keyCaptor.getAllValues().get(i);
            assertThat(byKey).as("同一キーへの重複アップロード: %s", key).doesNotContainKey(key);
            byKey.put(key, readRecords(bodyCaptor.getAllValues().get(i)));
        }
        return byKey;
    }

    private List<Map<String, Object>> readRecords(byte[] body) {
        try {
            return objectMapper.readValue(body, new TypeReference<List<Map<String, Object>>>() { });
        } catch (Exception e) {
            throw new IllegalStateException("アップロードされた JSON の読み戻しに失敗", e);
        }
    }

    private static Map<Long, Object> createdAtById(Map<String, List<Map<String, Object>>> byKey) {
        Map<Long, Object> result = new LinkedHashMap<>();
        byKey.values().forEach(records -> records.forEach(
                r -> result.put(((Number) r.get("id")).longValue(), r.get("created_at"))));
        return result;
    }

    /** UTC 壁時計で指定した行を、JPA が読み戻す形で用意する。*/
    private void givenUtcRows(YearMonth ym, long startId, LocalDateTime... utc) {
        List<AuditLogEntity> logs = new ArrayList<>(utc.length);
        for (int i = 0; i < utc.length; i++) {
            logs.add(createAuditLog(startId + i, readBack(utc[i])));
        }
        fixture.put(ym, logs);
    }

    private List<Long> expectedIds(YearMonth ym) {
        return fixture.get(ym).stream().map(AuditLogEntity::getId).toList();
    }

    private AuditLogEntity createAuditLog(Long id, LocalDateTime createdAt) {
        AuditLogEntity entity = AuditLogEntity.builder()
                .eventType("LOGIN_SUCCESS")
                .userId(42L)
                .build();
        ReflectionTestUtils.setField(entity, "id", id);
        ReflectionTestUtils.setField(entity, "createdAt", createdAt);
        return entity;
    }
}
