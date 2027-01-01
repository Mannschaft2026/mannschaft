package com.mannschaft.app.common.featuregate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cache.CacheManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261012-2339 AC5（HEAD・実 Tomcat）: 閉鎖キー OFF・機能別キー OFF の HEAD が、実 Tomcat とフィルタ連鎖で
 * 403 になり、ヘッダーが<b>変更前の同一 HEAD 要求の契約</b>と一致し、本文のバイトを送らないことを確かめる。
 *
 * <h2>変更前の契約（固定値）の出所</h2>
 * <p>base {@code 2ef09b36}（本行の実装前。ゲートは Aspect だけ）の使い捨て worktree で、本試験と同じ構成
 * （RANDOM_PORT、生の Socket で {@code HEAD ... HTTP/1.1}・{@code Accept: application/json}・{@code Connection: close}、
 * 有効な Bearer）で、閉鎖キー OFF（{@code /api/v1/ads/active}・{@code /api/v1/shifts/schedules/1}）と機能別キー OFF
 * （{@code FEATURE_TRANSLATION_SEARCH_ENABLED} の {@code /api/v1/teams/1/translations/config}・{@code FEATURE_SHIFT_ENABLED} の
 * {@code /api/v1/shifts/schedules/1}）に正常な入力を送って実測した（2026-12-30。4 経路とも Aspect の 403）。
 * 4 経路とも {@code Content-Type: application/json}、{@code Cache-Control: no-cache, no-store, max-age=0, must-revalidate}、
 * {@code Pragma: no-cache}、{@code Expires: 0} で、表示版ヘッダー {@value ExtendedScopeView#HEADER_NAME} は無く、
 * ヘッダーの終わり（空行）の後のバイトは 0 だった。
 * 本人 API の経路（{@code GlobalExceptionHandler#isPrivateSelfInput}。閉鎖キー OFF の {@code /api/v1/loyalty/accounts/me}・
 * {@code /api/v1/me/diagnoses/results}・{@code /api/v1/loyalty/award-requests/me}）は {@code Content-Type: application/json}、
 * {@code Cache-Control: no-store} で、{@code Pragma}・{@code Expires}・表示版ヘッダーは無く、空行の後のバイトは 0 だった。
 * 本文の内容は比較しない（改訂第2版）。</p>
 *
 * <h2>生の Socket で測る理由</h2>
 * <p>MockMvc は HEAD の本文を捨てない（捨てるのはコンテナの役目）。Java の {@code HttpClient} は HEAD の応答の本文長を
 * 常に 0 として扱うため、サーバーが余分なバイトを送っても見えない。そこで HTTP/1.1 の生の応答を接続の終わりまで読み、
 * {@code \r\n\r\n} より後にバイトが無いことを見る。同じ要求の GET（403 FEATURE_GATE_001 の補助確認）は本文を読むので {@code HttpClient} で送る。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261012-2339 AC5 閉鎖・機能ゲートの HEAD（実 Tomcat）: 403・変更前のヘッダー契約・本文のバイトなし")
class FeatureGateHeadTomcatIT extends AbstractMySqlIntegrationTest {

    private static final long USER_ID = 926_133_921L;
    private static final String GATE_CODE = "FEATURE_GATE_001";
    private static final int TIMEOUT_MILLIS = 20_000;
    private static final String SHIFT_KEY = "FEATURE_SHIFT_ENABLED";
    private static final String TRANSLATION_KEY = "FEATURE_TRANSLATION_SEARCH_ENABLED";

    /** base 2ef09b36 で実測した HEAD の 403 のヘッダー（値。null は「無いこと」が契約）。 */
    private static final Map<String, String> BASE_HEAD_HEADERS = baseHeadHeaders();

    /** base 2ef09b36 で実測した本人 API の経路の HEAD の 403 のヘッダー。 */
    private static final Map<String, String> BASE_PRIVATE_SELF_HEAD_HEADERS = basePrivateSelfHeadHeaders();

    private static Map<String, String> basePrivateSelfHeadHeaders() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("content-type", "application/json");
        m.put("cache-control", "no-store");
        m.put("pragma", null);
        m.put("expires", null);
        m.put(ExtendedScopeView.HEADER_NAME.toLowerCase(Locale.ROOT), null);
        return m;
    }

    private static Map<String, String> baseHeadHeaders() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("content-type", "application/json");
        m.put("cache-control", "no-cache, no-store, max-age=0, must-revalidate");
        m.put("pragma", "no-cache");
        m.put("expires", "0");
        m.put(ExtendedScopeView.HEADER_NAME.toLowerCase(Locale.ROOT), null);
        return m;
    }

    private static boolean userInserted;

    @LocalServerPort
    private int port;
    @Autowired
    private AuthTokenService authTokenService;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private FeatureFlagRepository featureFlagRepository;
    @Autowired
    private CacheManager cacheManager;
    @Autowired
    private JdbcTemplate jdbc;
    @PersistenceContext
    private EntityManager em;

    private Map<String, Boolean> flagSnapshot;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(TIMEOUT_MILLIS)).version(HttpClient.Version.HTTP_1_1).build();

    @BeforeEach
    void setUp() {
        // 退避はローカル変数で完了させてからフィールドへ入れる（SELECT が途中で失敗したら null のまま＝後始末で何も消さない）
        flagSnapshot = null;
        Map<String, Boolean> snapshot = new HashMap<>();
        jdbc.query("SELECT flag_key, is_enabled FROM feature_flags", rs -> {
            snapshot.put(rs.getString(1), rs.getBoolean(2));
        });
        flagSnapshot = snapshot;
        if (!userInserted) {
            new TransactionTemplate(transactionManager).executeWithoutResult(
                    tx -> MembershipTestHelper.insertActiveUser(em, USER_ID));
            userInserted = true;
        }
    }

    @AfterEach
    void restoreFlags() {
        if (flagSnapshot == null) {
            // 退避が完了していない: 試験前の状態が分からないので、復元も削除もしない
            FeatureFlagTestSupport.clearFlagCaches(cacheManager);
            return;
        }
        for (String key : jdbc.queryForList("SELECT flag_key FROM feature_flags", String.class)) {
            if (!flagSnapshot.containsKey(key)) {
                jdbc.update("DELETE FROM feature_flags WHERE flag_key = ?", key);
            }
        }
        flagSnapshot.forEach((key, enabled) ->
                jdbc.update("UPDATE feature_flags SET is_enabled = ? WHERE flag_key = ?", enabled, key));
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    @AfterAll
    static void cleanup(@Autowired JdbcTemplate jdbc) {
        if (userInserted) {
            jdbc.update("DELETE FROM users WHERE id = ?", USER_ID);
            userInserted = false;
        }
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("閉鎖キー OFF: 正常な入力（base と同じ経路）と引数解決で失敗する入力の HEAD が 403・変更前のヘッダー契約・本文のバイトなし")
    void 閉鎖キーOFFのHEAD() throws Exception {
        assertHeadContract(BASE_HEAD_HEADERS, List.of(
                "/api/v1/ads/active",
                "/api/v1/shifts/schedules/1",
                // 引数解決で失敗する入力（非数値パス変数＋必須クエリ欠落）。変更前は 400 だったので、ヘッダーは閉鎖 403 の契約と比べる
                "/api/v1/advertiser/campaigns/cmp2339x/conversions"));
    }

    @Test
    @DisplayName("機能別キー OFF（閉鎖キー ON）: 正常な入力（base と同じ経路）と非数値パス変数の HEAD が 403・変更前のヘッダー契約・本文のバイトなし")
    void 機能別キーOFFのHEAD() throws Exception {
        setFlag(ExtendedScopeClosed.CLOSURE_KEY, true);
        setFlag(SHIFT_KEY, false);
        setFlag(TRANSLATION_KEY, false);
        assertHeadContract(BASE_HEAD_HEADERS, List.of(
                "/api/v1/teams/1/translations/config",
                "/api/v1/shifts/schedules/1",
                "/api/v1/teams/cmp2339x/translations/config",
                "/api/v1/shifts/schedules/cmp2339x"));
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("本人 API の経路（閉鎖キー OFF）: 正常な入力（base と同じ経路）と非数値パス変数の HEAD が 403・変更前のヘッダー契約（no-store）・本文のバイトなし")
    void 本人APIの閉鎖キーOFFのHEAD() throws Exception {
        assertHeadContract(BASE_PRIVATE_SELF_HEAD_HEADERS, List.of(
                "/api/v1/loyalty/accounts/me",
                "/api/v1/me/diagnoses/results",
                "/api/v1/loyalty/award-requests/me",
                "/api/v1/loyalty/award-requests/cmp2339x/me"));
    }

    private void assertHeadContract(Map<String, String> contract, List<String> paths) throws Exception {
        String token = authTokenService.issueAccessToken(USER_ID, List.of("USER"));
        List<String> failures = new ArrayList<>();
        for (String path : paths) {
            // GET の補助確認は HttpClient で行う（chunked などの転送符号化を解いた本文で error.code を読む）。HEAD は下の生 Socket で検査する
            HttpResponse<byte[]> get = httpClient.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                    .timeout(Duration.ofMillis(TIMEOUT_MILLIS))
                    .header("Authorization", "Bearer " + token)
                    .header("Accept", "application/json")
                    .GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            JsonNode code = get.body().length == 0 ? null : objectMapper.readTree(get.body()).at("/error/code");
            if (get.statusCode() != 403 || code == null || !GATE_CODE.equals(code.asText())) {
                failures.add(path + ": 同じ要求の GET が 403 " + GATE_CODE + " でない（status=" + get.statusCode() + "）");
            }
            RawResponse head = send("HEAD", path, token);
            if (head.status != 403) {
                failures.add(path + ": HEAD の status=" + head.status);
            }
            if (head.afterHeaders.length != 0) {
                failures.add(path + ": HEAD でヘッダーの後に " + head.afterHeaders.length + " バイト送られた");
            }
            contract.forEach((name, expected) -> {
                List<String> actual = head.headers.getOrDefault(name, List.of());
                if (expected == null ? !actual.isEmpty() : !actual.equals(List.of(expected))) {
                    failures.add(path + ": HEAD の " + name + "=" + actual + "（変更前 " + (expected == null ? "なし" : expected) + "）");
                }
            });
        }
        assertThat(failures).as("HEAD の契約違反").isEmpty();
    }

    private void setFlag(String key, boolean enabled) {
        FeatureFlagEntity entity = featureFlagRepository.findByFlagKey(key)
                .orElseGet(() -> FeatureFlagEntity.builder().flagKey(key).description("CMP-261012-2339 HEAD 試験用").build());
        entity.updateFlag(enabled, null);
        featureFlagRepository.save(entity);
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    /** 生の HTTP/1.1 応答（HEAD の検査専用。空行より後のバイトはそのまま持つ）。 */
    private record RawResponse(int status, Map<String, List<String>> headers, byte[] afterHeaders) {
    }

    private RawResponse send(String method, String path, String token) throws Exception {
        byte[] raw;
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(TIMEOUT_MILLIS);
            OutputStream out = socket.getOutputStream();
            out.write((method + " " + path + " HTTP/1.1\r\n"
                    + "Host: localhost:" + port + "\r\n"
                    + "Authorization: Bearer " + token + "\r\n"
                    + "Accept: application/json\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            in.transferTo(buf);
            raw = buf.toByteArray();
        }
        String text = new String(raw, StandardCharsets.ISO_8859_1);
        int sep = text.indexOf("\r\n\r\n");
        assertThat(sep).as("%s %s の応答にヘッダーの終わりがある: %s", method, path, text).isGreaterThan(0);
        String[] lines = text.substring(0, sep).split("\r\n");
        int status = Integer.parseInt(lines[0].split(" ")[1]);
        Map<String, List<String>> headers = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            headers.computeIfAbsent(lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT), k -> new ArrayList<>())
                    .add(lines[i].substring(colon + 1).trim());
        }
        byte[] after = java.util.Arrays.copyOfRange(raw, sep + 4, raw.length);
        return new RawResponse(status, headers, after);
    }
}
