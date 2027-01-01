package com.mannschaft.app.common.storage;

import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * CMP-261225-1536 試練: 保存名つき署名ダウンロード URL（AC-7a・7b・7c・13・16）。
 *
 * <p>実物の {@link S3Presigner} で署名する（署名は計算だけで通信しない）。R2 と S3 の両実装を同じ条件で検査し、
 * 署名 URL の {@code response-content-disposition} を RFC 5987 として厳密に復号して元の名前と比べる。</p>
 */
@DisplayName("CMP-261225-1536: 保存名つき署名ダウンロード URL（R2・S3）")
class StorageDownloadFileNamePresignTest {

    private static final String KEY = "circulation/TEAM/1/2/0f8c2f1e-0000-0000-0000-000000000000";
    private static final Duration TTL = Duration.ofMinutes(5);
    private static final Pattern EXT_VALUE = Pattern.compile("filename\\*=UTF-8''([^;]*)");
    private static final Pattern PLAIN_VALUE = Pattern.compile("filename=\"?([^\";]*)\"?");

    private static S3Presigner presigner() {
        return S3Presigner.builder()
                .region(Region.of("auto"))
                .endpointOverride(URI.create("http://localhost:9000"))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create("minioadmin", "minioadmin")))
                .build();
    }

    private static final Map<String, Function<S3Presigner, StorageService>> IMPLEMENTATIONS = implementations();

    private static Map<String, Function<S3Presigner, StorageService>> implementations() {
        Map<String, Function<S3Presigner, StorageService>> map = new LinkedHashMap<>();
        StorageProperties props = new StorageProperties("test-bucket", 900, 3600);
        map.put("R2", p -> new R2StorageService(mock(S3Client.class), p, props));
        map.put("S3", p -> new S3StorageService(mock(S3Client.class), p, props));
        return map;
    }

    static Stream<Arguments> implementationsOnly() {
        return IMPLEMENTATIONS.entrySet().stream()
                .map(e -> Arguments.of(Named.of(e.getKey(), e.getValue())));
    }

    private static Stream<Arguments> cross(List<Arguments> cases) {
        return IMPLEMENTATIONS.entrySet().stream().flatMap(impl -> cases.stream().map(c -> {
            Object[] values = c.get();
            return Arguments.of(Named.of(impl.getKey(), impl.getValue()), values[0], values[1]);
        }));
    }

    static Stream<Arguments> preservedNames() {
        return cross(List.of(
                name("日本語", "議事録.pdf"),
                name("空白", "第 1 回　議事録 最終版.pdf"),
                name("パーセント", "達成率100%_%20.pdf"),
                name("プラス", "A+B 案.pdf"),
                name("アスタリスク", "重要*資料.pdf"),
                name("引用符", "\"確定\"版 'final'.pdf"),
                name("セミコロン", "案1;案2; filename=x.pdf"),
                name("サロゲートペア", "春の𠮷野家😀.pdf"),
                name("255文字", "あ".repeat(251) + ".pdf")));
    }

    private static Arguments name(String label, String fileName) {
        return Arguments.of(Named.of(label, fileName), fileName);
    }

    static Stream<Arguments> replacedNames() {
        return cross(List.of(
                Arguments.of(Named.of("改行", "a\r\nb\nc.pdf"), "a__b_c.pdf"),
                Arguments.of(Named.of("タブ・NUL・DEL", "a\tb\u0000c\u007Fd.pdf"), "a_b_c_d.pdf"),
                Arguments.of(Named.of("スラッシュ", "../../etc/passwd"), ".._.._etc_passwd"),
                Arguments.of(Named.of("バックスラッシュ", "C:\\temp\\a.pdf"), "C:_temp_a.pdf")));
    }

    @ParameterizedTest(name = "[{0}] {1}")
    @MethodSource("preservedNames")
    @DisplayName("AC-7a/7b: attachment で、filename* を RFC 5987 として復号すると元の名前に戻る")
    void 元の名前で戻る(Function<S3Presigner, StorageService> factory, String original, String expected) {
        assertDisposition(factory, original, expected);
    }

    @ParameterizedTest(name = "[{0}] {1}")
    @MethodSource("replacedNames")
    @DisplayName("AC-7c: 制御文字と / \\ は _ に置き換わる")
    void 危険な文字は置き換わる(Function<S3Presigner, StorageService> factory, String original, String expected) {
        assertDisposition(factory, original, expected);
    }

    private void assertDisposition(Function<S3Presigner, StorageService> factory, String original, String expected) {
        try (S3Presigner presigner = presigner()) {
            String url = factory.apply(presigner).generateDownloadUrl(KEY, TTL, original);
            String disposition = query(url).get("response-content-disposition");

            assertThat(disposition).as("署名 URL の response-content-disposition").isNotNull();
            assertThat(disposition).startsWith("attachment;");
            assertThat(disposition.chars()).as("ヘッダ値は印字可能な ASCII だけ: %s", disposition)
                    .allMatch(c -> c >= 0x20 && c < 0x7F);

            Matcher plain = PLAIN_VALUE.matcher(disposition);
            assertThat(plain.find()).as("固定 ASCII の filename がある: %s", disposition).isTrue();
            String otherUrl = factory.apply(presigner).generateDownloadUrl(KEY, TTL, "別の名前.docx");
            Matcher otherPlain = PLAIN_VALUE.matcher(query(otherUrl).get("response-content-disposition"));
            assertThat(otherPlain.find()).isTrue();
            assertThat(plain.group(1)).as("filename（ASCII の代替名）は元の名前に依存しない固定値")
                    .isEqualTo(otherPlain.group(1));

            Matcher ext = EXT_VALUE.matcher(disposition);
            assertThat(ext.find()).as("filename*=UTF-8''… がある: %s", disposition).isTrue();
            // RFC 5987 の attr-char と %XX だけ。+ と * は使わない（空白は %20、+ は %2B、* は %2A）。
            assertThat(ext.group(1)).matches("(?:[A-Za-z0-9!#$&\\-.^_`|~]|%[0-9A-Fa-f]{2})+");
            assertThat(percentDecode(ext.group(1))).isEqualTo(expected);
            // S3 互換の実装が + を空白と解釈しないよう、URL のクエリ側でも + を素で出さない
            assertThat(URI.create(url).getRawQuery()).doesNotContain("+");
        }
    }

    @ParameterizedTest(name = "[{0}]")
    @MethodSource("implementationsOnly")
    @DisplayName("名前が null・空でも失敗せず、固定名の attachment になる")
    void 名前が無い(Function<S3Presigner, StorageService> factory) {
        try (S3Presigner presigner = presigner()) {
            for (String fileName : new String[] {null, ""}) {
                String url = factory.apply(presigner).generateDownloadUrl(KEY, TTL, fileName);
                assertThat(query(url)).containsEntry("response-content-disposition",
                        "attachment; filename=\"download\"");
            }
        }
    }

    @ParameterizedTest(name = "[{0}]")
    @MethodSource("implementationsOnly")
    @DisplayName("AC-16: 署名の X-Amz-Expires は指定した TTL（300 秒）になる")
    void 署名の有効期限(Function<S3Presigner, StorageService> factory) {
        try (S3Presigner presigner = presigner()) {
            String url = factory.apply(presigner).generateDownloadUrl(KEY, TTL, "a.pdf");
            assertThat(query(url)).containsEntry("X-Amz-Expires", "300");
        }
    }

    @ParameterizedTest(name = "[{0}]")
    @MethodSource("implementationsOnly")
    @DisplayName("AC-15: 保存名つきでも署名の失敗は PRESIGNED_URL_FAILED（STORAGE_004）で伝わる")
    void 署名の失敗(Function<S3Presigner, StorageService> factory) {
        S3Presigner failing = mock(S3Presigner.class);
        when(failing.presignGetObject(any(GetObjectPresignRequest.class)))
                .thenThrow(new IllegalStateException("署名できない"));

        assertThatThrownBy(() -> factory.apply(failing).generateDownloadUrl(KEY, TTL, "a.pdf"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(StorageErrorCode.PRESIGNED_URL_FAILED));
    }

    @ParameterizedTest(name = "[{0}]")
    @MethodSource("implementationsOnly")
    @DisplayName("AC-13: 既存の2引数の署名 URL には response-content-disposition が付かない（回帰）")
    void 二引数は従来どおり(Function<S3Presigner, StorageService> factory) {
        try (S3Presigner presigner = presigner()) {
            String url = factory.apply(presigner).generateDownloadUrl(KEY, TTL);
            assertThat(query(url)).doesNotContainKey("response-content-disposition")
                    .containsEntry("X-Amz-Expires", "300");
        }
    }

    private static Map<String, String> query(String url) {
        Map<String, String> result = new LinkedHashMap<>();
        for (String pair : URI.create(url).getRawQuery().split("&")) {
            int eq = pair.indexOf('=');
            result.put(percentDecode(pair.substring(0, eq)), percentDecode(pair.substring(eq + 1)));
        }
        return result;
    }

    /** %XX だけを復号する（{@code URLDecoder} と違い + を空白にしない）。 */
    private static String percentDecode(String value) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '%') {
                bytes.write(Integer.parseInt(value.substring(i + 1, i + 3), 16));
                i += 2;
            } else {
                bytes.write(c);
            }
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
