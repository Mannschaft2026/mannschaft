package com.mannschaft.app.common.featuregate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261012-2339 AC5（HEAD の本文）: 実 Tomcat とフィルタ連鎖で、閉鎖中の HEAD が 403 で本文が空であり、
 * Content-Type・Cache-Control・表示版ヘッダーが同じ要求の GET の 403 {@code FEATURE_GATE_001} と一致することを確かめる。
 *
 * <p>MockMvc は HEAD の本文を捨てない（本文を捨てるのはコンテナの役目。Servlet 6 の {@code HttpServlet#doHead} は
 * 既定で {@code doGet} をそのまま呼ぶ）ため、本文が空であることは実 Tomcat で確かめる。全ハンドラ巡回
 * {@code FeatureGatePreHandlePatrolIT} は MockMvc でヘッダー契約を全件比較し、本文の空はここの代表で固定する。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261012-2339 AC5 閉鎖中の HEAD（実 Tomcat）: 403・本文なし・GET の 403 とヘッダー一致")
class FeatureGateHeadTomcatIT extends AbstractMySqlIntegrationTest {

    private static final long USER_ID = 926_133_921L;
    private static final String GATE_CODE = "FEATURE_GATE_001";
    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    /** 閉鎖キーを持つ GET の代表（引数なし／非数値パス変数＋必須クエリ欠落）。 */
    private static final List<String> PATHS = List.of(
            "/api/v1/ads/active",
            "/api/v1/advertiser/campaigns/cmp2339x/conversions");

    private static boolean userInserted;

    @LocalServerPort
    private int port;
    @Autowired
    private AuthTokenService authTokenService;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private ObjectMapper objectMapper;
    @PersistenceContext
    private EntityManager em;

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(TIMEOUT).version(HttpClient.Version.HTTP_1_1).build();

    @BeforeEach
    void ensureUser() {
        if (userInserted) {
            return;
        }
        new TransactionTemplate(transactionManager).executeWithoutResult(
                tx -> MembershipTestHelper.insertActiveUser(em, USER_ID));
        userInserted = true;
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
    @DisplayName("閉鎖中の HEAD は 403 で本文が空、Content-Type・Cache-Control・表示版ヘッダーが同じ要求の GET（403 FEATURE_GATE_001）と一致")
    void 閉鎖中のHEADは本文なしでGETの403とヘッダー一致() throws Exception {
        String token = authTokenService.issueAccessToken(USER_ID, List.of("USER"));
        for (String path : PATHS) {
            HttpResponse<byte[]> get = send("GET", path, token);
            HttpResponse<byte[]> head = send("HEAD", path, token);

            assertThat(get.statusCode()).as("GET %s: %s", path, new String(get.body())).isEqualTo(403);
            JsonNode code = objectMapper.readTree(get.body()).at("/error/code");
            assertThat(code.asText()).as("GET %s", path).isEqualTo(GATE_CODE);

            assertThat(head.statusCode()).as("HEAD %s", path).isEqualTo(403);
            assertThat(head.body()).as("HEAD %s の本文は空", path).isEmpty();
            for (String name : List.of(HttpHeaders.CONTENT_TYPE, HttpHeaders.CACHE_CONTROL, ExtendedScopeView.HEADER_NAME)) {
                String h = head.headers().firstValue(name).orElse(null);
                String g = get.headers().firstValue(name).orElse(null);
                assertThat(Objects.equals(h, g)).as("HEAD %s の %s（HEAD=%s, GET=%s）", path, name, h, g).isTrue();
            }
        }
    }

    private HttpResponse<byte[]> send(String method, String path, String token) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(TIMEOUT)
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/json")
                .method(method, HttpRequest.BodyPublishers.noBody())
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofByteArray());
    }
}
