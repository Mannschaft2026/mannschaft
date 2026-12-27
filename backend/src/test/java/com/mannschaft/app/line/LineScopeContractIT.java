package com.mannschaft.app.line;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.line.service.LineMessagingApiClient;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 認可根治戦役 Wave2 トランシェ2C: line ドメイン API 契約テスト（試練）。
 *
 * <p>正本: {@code .claude/campaigns/2026-07-10-authz-idor-audit.md}（line 節: BotConfig / SnsFeed に
 * 認可なし ＋ webhookSecret 平文露出）・{@code AccessControlService}
 * （{@code checkMembership}/{@code checkAdminOrAbove}）。
 * 金型: {@code ParkingScopeContractIT}（{@code @AutoConfigureMockMvc(addFilters=false)} + 実 MySQL・
 * 越境 403/404 はアプリ層例外として認可フィルタ無効でも検証できる）。</p>

 * <p>担当スコープ（他は対象外）:</p>
 * <ul>
 *   <li>LineBotConfigService 全メソッド: BOT 設定は Webhook URL／チャネル資格情報を扱う管理機能のため
 *       閲覧・変更とも {@code checkAdminOrAbove}（先行 #2259 webhook ドメインの listTokens 方針に倣う）。
 *       BOT 設定はスコープ 1:1（path に entity ID を持たない）ため、越境 ADMIN は 403 で拒否される
 *       （ID ベースの BOLA は構造上存在しない）。設定不在は LINE_001 → 404（存在秘匿マッピング）。</li>
 *   <li>SnsFeedConfigService: 閲覧（一覧）= {@code checkMembership}、変更（作成/更新/削除）=
 *       {@code checkAdminOrAbove}。update/delete/preview は path の id から entity を先に fetch し、
 *       entity 由来 scope と path scope の不一致は LINE_007 → 404 で存在秘匿（BOLA 是正）。</li>
 *   <li>webhookSecret は BE が作り、応答では LINE へ貼る {@code webhookUrl} として ADMIN / DEPUTY_ADMIN にだけ返す。
 *       channelSecret・channelAccessToken は返さない。</li>
 * </ul>
 *
 * <p>ADMIN 役の被験者は {@code checkMembership}（memberships 表）と
 * {@code checkAdminOrAbove}（user_roles 表）の両方を満たすよう二重に seed する
 * （認可根治戦役 Wave0+1 で確立した既知の地雷）。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("line ドメイン API 契約テスト（認可根治 Wave2 トランシェ2C）")
class LineScopeContractIT extends AbstractMySqlIntegrationTest {

    /** teamA の BOT 設定 webhookSecret（手入力していた頃の値）。 */
    private static final String TEAM_A_WEBHOOK_SECRET = "wh-team-a-secret-0001";
    private static final String WEBHOOK_PATH = "/api/v1/line/webhook/";
    /** {@link #botConfigBody()} で登録する channel secret（署名の鍵）。 */
    private static final String CHANNEL_SECRET = "channel-secret-raw";

    @Value("${app.base-url}")
    private String baseUrl;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @PersistenceContext
    private EntityManager em;

    private Long teamAId;
    private Long teamBId;
    private Long adminAId;
    private Long adminBId;
    private Long memberAId;
    private Long outsiderId;

    private Long orgId;
    private Long orgAdminId;
    private Long orgMemberId;

    private Long teamAFeedId;

    @BeforeEach
    void setUp() {
        insertRoleIfAbsent("ADMIN", "管理者", 2, false);

        teamAId = insertTeam("LINE契約テストチームA");
        teamBId = insertTeam("LINE契約テストチームB");

        adminAId = insertUser("line-contract-admin-a@example.com");
        adminBId = insertUser("line-contract-admin-b@example.com");
        memberAId = insertUser("line-contract-member-a@example.com");
        outsiderId = insertUser("line-contract-outsider@example.com");

        // ADMIN 役は checkMembership(memberships) と checkAdminOrAbove(user_roles) の両方を満たす必要がある
        MembershipTestHelper.insertUserRole(em, adminAId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertMembership(em, adminAId,
                com.mannschaft.app.membership.domain.ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminBId, "ADMIN", teamBId, null);
        MembershipTestHelper.insertMembership(em, adminBId,
                com.mannschaft.app.membership.domain.ScopeType.TEAM, teamBId, RoleKind.MEMBER);

        // memberA はチームAの一般メンバー（ADMIN権限なし）
        MembershipTestHelper.insertMembership(em, memberAId,
                com.mannschaft.app.membership.domain.ScopeType.TEAM, teamAId, RoleKind.MEMBER);

        // outsiderId はどちらのチームにも一切所属しない

        orgId = insertOrganization("LINE契約テスト組織");
        orgAdminId = insertUser("line-contract-org-admin@example.com");
        orgMemberId = insertUser("line-contract-org-member@example.com");
        MembershipTestHelper.insertUserRole(em, orgAdminId, "ADMIN", null, orgId);
        MembershipTestHelper.insertMembership(em, orgAdminId,
                com.mannschaft.app.membership.domain.ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, orgMemberId,
                com.mannschaft.app.membership.domain.ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);

        // teamA には BOT 設定＋フィード設定を seed（teamB は未設定のまま）
        insertLineBotConfig("TEAM", teamAId, "ch-team-a", TEAM_A_WEBHOOK_SECRET, adminAId);
        teamAFeedId = insertSnsFeedConfig("TEAM", teamAId, "INSTAGRAM", "team_a_insta", adminAId);

        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // LineBotConfigService（BOT設定・テスト送信・メッセージ履歴）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("LINE BOT設定(config/test/logs)")
    class BotConfig {

        @Test
        @DisplayName("非メンバーのBOT設定取得は403（COMMON_002）")
        void 非メンバーのBOT設定取得は403() throws Exception {
            setAuthentication(outsiderId);

            mockMvc.perform(get("/api/v1/teams/{teamId}/line/config", teamAId))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("一般メンバーのBOT設定取得は403（シークレット含有のため閲覧もADMIN限定）")
        void 一般メンバーのBOT設定取得は403() throws Exception {
            setAuthentication(memberAId);

            mockMvc.perform(get("/api/v1/teams/{teamId}/line/config", teamAId))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("他チームADMINのBOT設定取得は403（越境拒否。BOT設定はスコープ1:1でIDを持たないため404ではなく403）")
        void 他チームADMINのBOT設定取得は403() throws Exception {
            setAuthentication(adminBId); // チームBのADMINがチームAのURLを叩く

            mockMvc.perform(get("/api/v1/teams/{teamId}/line/config", teamAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当ADMINのBOT設定取得は200で、LINEへ貼るwebhookUrlを返し、秘密情報の項目は返さない")
        void 正当ADMINのBOT設定取得は200かつURL() throws Exception {
            setAuthentication(adminAId);

            mockMvc.perform(get("/api/v1/teams/{teamId}/line/config", teamAId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.channelId").value("ch-team-a"))
                    .andExpect(jsonPath("$.data.webhookUrl").value(baseUrl + WEBHOOK_PATH + TEAM_A_WEBHOOK_SECRET))
                    .andExpect(jsonPath("$.data.webhookSecret").doesNotExist())
                    .andExpect(jsonPath("$.data.channelSecret").doesNotExist())
                    .andExpect(jsonPath("$.data.channelAccessToken").doesNotExist());
        }

        @Test
        @DisplayName("設定不在スコープの正当ADMIN取得は404（LINE_001の404マッピング）")
        void 設定不在の正当ADMIN取得は404() throws Exception {
            setAuthentication(adminBId); // teamB には BOT 設定を seed していない

            mockMvc.perform(get("/api/v1/teams/{teamId}/line/config", teamBId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("LINE_001"));
        }

        @Test
        @DisplayName("一般メンバーのBOT設定更新は403（変更系はcheckAdminOrAbove）")
        void 一般メンバーのBOT設定更新は403() throws Exception {
            setAuthentication(memberAId);

            mockMvc.perform(put("/api/v1/teams/{teamId}/line/config", teamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(botConfigBody())))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("一般メンバー・部外者のBOT設定作成は403（COMMON_002）")
        void 権限なしのBOT設定作成は403() throws Exception {
            for (Long userId : List.of(memberAId, outsiderId)) {
                setAuthentication(userId);
                mockMvc.perform(post("/api/v1/teams/{teamId}/line/config", teamBId)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(botConfigBody())))
                        .andExpect(status().isForbidden())
                        .andExpect(jsonPath("$.error.code").value("COMMON_002"));
            }
        }

        @Test
        @DisplayName("webhookSecretを送らない作成は201で、返ったURLのパスへのPOSTを受信でき、更新してもURLは変わらない")
        void 作成で返ったURLで受信でき更新でも変わらない() throws Exception {
            setAuthentication(adminBId); // teamB は未設定なので新規作成できる

            String url = webhookUrlOf(mockMvc.perform(post("/api/v1/teams/{teamId}/line/config", teamBId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(botConfigBody())))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.data.webhookSecret").doesNotExist())
                    .andExpect(jsonPath("$.data.channelSecret").doesNotExist())
                    .andExpect(jsonPath("$.data.channelAccessToken").doesNotExist())
                    .andReturn());
            assertThat(url).startsWith(baseUrl + WEBHOOK_PATH);
            assertThat(url.substring((baseUrl + WEBHOOK_PATH).length())).matches("[0-9a-f]{64}");

            // LINE からの受信: 返ったパスへそのまま POST すると、この設定の受信ログが残る
            assertThat(deliver(url, CHANNEL_SECRET, "{\"events\":[]}").getStatus()).isEqualTo(200);
            em.flush();
            assertThat(((Number) em.createNativeQuery(
                            "SELECT COUNT(*) FROM line_message_logs l JOIN line_bot_configs c "
                                    + "ON c.id = l.line_bot_config_id "
                                    + "WHERE c.scope_type = 'TEAM' AND c.scope_id = :sid AND l.direction = 'INBOUND'")
                    .setParameter("sid", teamBId)
                    .getSingleResult()).longValue()).isEqualTo(1L);

            String updated = webhookUrlOf(mockMvc.perform(put("/api/v1/teams/{teamId}/line/config", teamBId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(botConfigBody())))
                    .andExpect(status().isOk())
                    .andReturn());
            assertThat(updated).isEqualTo(url);
        }

        @Test
        @DisplayName("古いクライアントがwebhookSecretを送っても無視して成功する（作成201・更新200）")
        void 古いクライアントのwebhookSecretは無視する() throws Exception {
            Map<String, Object> body = botConfigBody();
            body.put("webhookSecret", "client-chosen-secret");

            setAuthentication(adminBId);
            assertThat(webhookUrlOf(mockMvc.perform(post("/api/v1/teams/{teamId}/line/config", teamBId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isCreated())
                    .andReturn())).doesNotContain("client-chosen-secret");

            setAuthentication(adminAId);
            assertThat(webhookUrlOf(mockMvc.perform(put("/api/v1/teams/{teamId}/line/config", teamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isOk())
                    .andReturn())).isEqualTo(baseUrl + WEBHOOK_PATH + TEAM_A_WEBHOOK_SECRET);
        }

        @Test
        @DisplayName("秘密情報とbotUserIdを省略した更新は200で、保存済みの値を保つ")
        void 秘密情報省略の更新は200で値を保つ() throws Exception {
            em.createNativeQuery("UPDATE line_bot_configs SET bot_user_id = 'Ubot-a' "
                            + "WHERE scope_type = 'TEAM' AND scope_id = :sid")
                    .setParameter("sid", teamAId)
                    .executeUpdate();
            setAuthentication(adminAId);

            mockMvc.perform(put("/api/v1/teams/{teamId}/line/config", teamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"channelId\":\"ch-renamed\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.channelId").value("ch-renamed"));

            em.flush();
            em.clear();
            Object[] row = (Object[]) em.createNativeQuery(
                            "SELECT channel_id, channel_secret_enc, channel_access_token_enc, "
                                    + "webhook_secret, bot_user_id FROM line_bot_configs "
                                    + "WHERE scope_type = 'TEAM' AND scope_id = :sid")
                    .setParameter("sid", teamAId)
                    .getSingleResult();
            assertThat(row[0]).isEqualTo("ch-renamed");
            assertThat((byte[]) row[1]).containsExactly(1, 2, 3);
            assertThat((byte[]) row[2]).containsExactly(4, 5, 6);
            assertThat(row[3]).isEqualTo(TEAM_A_WEBHOOK_SECRET);
            assertThat(row[4]).isEqualTo("Ubot-a");
        }

        @Test
        @DisplayName("他チームADMINのBOT設定の作成・更新・削除は403で、設定は変わらない")
        void 他チームADMINのBOT設定変更は403() throws Exception {
            setAuthentication(adminBId);
            String url = "/api/v1/teams/" + teamAId + "/line/config";
            for (MockHttpServletRequestBuilder req : List.of(post(url), put(url), delete(url))) {
                mockMvc.perform(req.contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(botConfigBody())))
                        .andExpect(status().isForbidden())
                        .andExpect(jsonPath("$.error.code").value("COMMON_002"));
            }
            assertThat(liveChannelIds("TEAM", teamAId)).isEqualTo(List.of("ch-team-a"));
        }

        @Test
        @DisplayName("一般メンバーのBOT設定削除は403で、設定は残る")
        void 一般メンバーのBOT設定削除は403() throws Exception {
            setAuthentication(memberAId);

            mockMvc.perform(delete("/api/v1/teams/{teamId}/line/config", teamAId))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
            assertThat(liveChannelIds("TEAM", teamAId)).isEqualTo(List.of("ch-team-a"));
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"channelSecret", "channelAccessToken"})
        @DisplayName("秘密情報が未送信・空文字・空白だけの作成は400で、設定を作らない")
        void 秘密情報なしの作成は400(String field) throws Exception {
            setAuthentication(adminBId);
            for (String value : Arrays.asList(null, "", "   ")) {
                Map<String, Object> body = botConfigBody();
                if (value == null) {
                    body.remove(field);
                } else {
                    body.put(field, value);
                }
                mockMvc.perform(post("/api/v1/teams/{teamId}/line/config", teamBId)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(body)))
                        .andExpect(status().isBadRequest());
                assertThat(liveChannelIds("TEAM", teamBId)).isEmpty();
            }
        }

        @Test
        @DisplayName("削除して作り直すと新しいURLになり、新URLのイベントは処理され、旧URLのイベントは処理されない")
        void 削除後の再作成で新しいURLになる() throws Exception {
            // seed の資格情報は復号できずイベント処理まで進まないので、最初の設定も API で作る
            setAuthentication(adminBId);
            String oldUrl = createTeamBConfig(CHANNEL_SECRET);

            // 対照: 削除前は旧URLのイベントが処理される
            assertThat(receiveMessage(oldUrl, "削除前")).isEqualTo(200);
            assertThat(inboundTexts()).isEqualTo(List.of("削除前"));

            mockMvc.perform(delete("/api/v1/teams/{teamId}/line/config", teamBId))
                    .andExpect(status().isNoContent());
            String newUrl = createTeamBConfig(CHANNEL_SECRET);
            assertThat(newUrl).startsWith(baseUrl + WEBHOOK_PATH).isNotEqualTo(oldUrl);

            assertThat(receiveMessage(newUrl, "新URL")).isEqualTo(200);
            assertThat(receiveMessage(oldUrl, "旧URL")).isEqualTo(400);
            assertThat(inboundTexts()).isEqualTo(List.of("削除前", "新URL"));
        }

        /** 正しい署名を付けてメッセージイベントを送り、応答の状態を返す（replyToken を付けないので自動応答はしない）。 */
        private int receiveMessage(String url, String text) throws Exception {
            return deliver(url, CHANNEL_SECRET, "{\"events\":[{\"type\":\"message\",\"source\":{\"userId\":\"U1\"},"
                    + "\"message\":{\"type\":\"text\",\"text\":\"" + text + "\"}}]}").getStatus();
        }

        /** teamB の設定（削除済みを含む）で処理されたメッセージ本文。 */
        private List<?> inboundTexts() {
            em.flush();
            return em.createNativeQuery("SELECT l.content_summary FROM line_message_logs l "
                            + "JOIN line_bot_configs c ON c.id = l.line_bot_config_id "
                            + "WHERE c.scope_type = 'TEAM' AND c.scope_id = :sid "
                            + "AND l.direction = 'INBOUND' AND l.message_type = 'TEXT' ORDER BY l.id")
                    .setParameter("sid", teamBId)
                    .getResultList();
        }

        @Test
        @DisplayName("組織ADMINは作成・取得・更新でwebhookUrlを受け取り、更新でもURLは変わらない")
        void 組織ADMINの作成取得更新はURLを返す() throws Exception {
            setAuthentication(orgAdminId);
            String body = objectMapper.writeValueAsString(botConfigBody());

            String created = webhookUrlOf(mockMvc.perform(post("/api/v1/organizations/{orgId}/line/config", orgId)
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.data.scopeType").value("ORGANIZATION"))
                    .andReturn());
            assertThat(created).startsWith(baseUrl + WEBHOOK_PATH);
            assertThat(created.substring((baseUrl + WEBHOOK_PATH).length())).matches("[0-9a-f]{64}");

            mockMvc.perform(get("/api/v1/organizations/{orgId}/line/config", orgId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.webhookUrl").value(created));

            mockMvc.perform(put("/api/v1/organizations/{orgId}/line/config", orgId)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"channelId\":\"ch-org-renamed\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.channelId").value("ch-org-renamed"))
                    .andExpect(jsonPath("$.data.webhookUrl").value(created));
        }

        @Test
        @DisplayName("組織の一般メンバーのBOT設定の作成・取得・更新・削除は403で、設定は変わらない")
        void 組織の一般メンバーは403() throws Exception {
            insertLineBotConfig("ORGANIZATION", orgId, "ch-org", "wh-org-secret-0001", orgAdminId);
            setAuthentication(orgMemberId);
            String url = "/api/v1/organizations/" + orgId + "/line/config";
            for (MockHttpServletRequestBuilder req : List.of(post(url), get(url), put(url), delete(url))) {
                mockMvc.perform(req.contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(botConfigBody())))
                        .andExpect(status().isForbidden())
                        .andExpect(jsonPath("$.error.code").value("COMMON_002"));
            }
            assertThat(liveChannelIds("ORGANIZATION", orgId)).isEqualTo(List.of("ch-org"));
        }

        /** 削除されていない設定の channel_id。 */
        private List<?> liveChannelIds(String scopeType, Long scopeId) {
            em.flush();
            return em.createNativeQuery("SELECT channel_id FROM line_bot_configs "
                            + "WHERE scope_type = :st AND scope_id = :sid AND deleted_at IS NULL")
                    .setParameter("st", scopeType)
                    .setParameter("sid", scopeId)
                    .getResultList();
        }

        @Test
        @DisplayName("一般メンバーのテストメッセージ送信は403（変更系はcheckAdminOrAbove）")
        void 一般メンバーのテスト送信は403() throws Exception {
            setAuthentication(memberAId);

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("lineUserId", "line-user-001");
            body.put("message", "乗っ取りテスト");

            mockMvc.perform(post("/api/v1/teams/{teamId}/line/test", teamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("一般メンバーのメッセージ履歴取得は403（LINE利用者ID・本文要約を含むためADMIN限定）")
        void 一般メンバーのメッセージ履歴取得は403() throws Exception {
            setAuthentication(memberAId);

            mockMvc.perform(get("/api/v1/teams/{teamId}/line/logs", teamAId))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("正当ADMINのメッセージ履歴取得は200")
        void 正当ADMINのメッセージ履歴取得は200() throws Exception {
            setAuthentication(adminAId);

            mockMvc.perform(get("/api/v1/teams/{teamId}/line/logs", teamAId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // LineWebhookService（LINE からの受信。X-Line-Signature の検証）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("Webhook受信の署名検証")
    class WebhookSignature {

        /** message イベント。replyToken があるので、処理されれば自動応答まで進む。 */
        private static final String MESSAGE = "{\"events\":[{\"type\":\"message\",\"replyToken\":\"rt-1\","
                + "\"source\":{\"userId\":\"U1\"},\"message\":{\"type\":\"text\",\"text\":\"こんにちは😀𠮷野家\"}}]}";

        @Autowired
        private LineMessagingApiClient lineMessagingApiClient;

        /** LINE へ送ろうとした自動応答の本文。実際の通信はしない。 */
        private final List<String> replies = new ArrayList<>();
        private Object originalRestClient;
        private String url;

        @BeforeEach
        void setUpTeamBConfig() throws Exception {
            Object client = AopTestUtils.getTargetObject(lineMessagingApiClient);
            originalRestClient = ReflectionTestUtils.getField(client, "restClient");
            ReflectionTestUtils.setField(client, "restClient", RestClient.builder()
                    .requestInterceptor((request, body, execution) -> {
                        replies.add(new String(body, StandardCharsets.UTF_8));
                        return new MockClientHttpResponse(new byte[0], HttpStatus.OK);
                    }).build());
            setAuthentication(adminBId);
            url = createTeamBConfig(CHANNEL_SECRET);
        }

        @AfterEach
        void restoreRestClient() {
            Object client = AopTestUtils.getTargetObject(lineMessagingApiClient);
            ReflectionTestUtils.setField(client, "restClient", originalRestClient);
        }

        @Test
        @DisplayName("正しい署名は200で処理され、日本語・絵文字の本文がそのまま記録され、自動応答する")
        void 正しい署名は処理される() throws Exception {
            assertThat(deliver(url, CHANNEL_SECRET, MESSAGE).getStatus()).isEqualTo(200);

            assertProcessed(1);
            assertThat(storedSummaries("TEXT")).isEqualTo(List.of("こんにちは😀𠮷野家"));
        }

        @Test
        @DisplayName("記録の上限（500文字）の境目に絵文字がある本文も、正しい署名なら200で処理される")
        void 上限の境目の絵文字も処理される() throws Exception {
            String body = MESSAGE.replace("こんにちは😀𠮷野家", "あ".repeat(499) + "😀");

            assertThat(deliver(url, CHANNEL_SECRET, body).getStatus()).isEqualTo(200);
            assertProcessed(1);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"application/json;charset=Shift_JIS", "application/json;charset=ISO-8859-1", "text/plain"})
        @DisplayName("Content-Typeに別のcharsetが付いても、受け取ったバイト列の署名で通り、本文はUTF-8として読む")
        void 別のcharsetでも生バイトで検証する(String contentType) throws Exception {
            byte[] body = utf8(MESSAGE);

            assertThat(deliver(url, sign(CHANNEL_SECRET, body), body, contentType).getStatus()).isEqualTo(200);

            assertProcessed(1);
            assertThat(storedSummaries("TEXT")).isEqualTo(List.of("こんにちは😀𠮷野家"));
        }

        @Test
        @DisplayName("eventsが空（LINEの「検証」ボタン）でも、正しい署名なら200でログが1件増える")
        void eventsが空でも200() throws Exception {
            assertThat(deliver(url, CHANNEL_SECRET, "{\"destination\":\"U1\",\"events\":[]}").getStatus()).isEqualTo(200);

            assertThat(totalLogs()).isEqualTo(1);
            assertThat(replies).isEmpty();
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(BadDelivery.class)
        @DisplayName("署名が正しくない通信は400（LINE_003）で、記録も自動応答もしない。同じ設定・同じ本文で署名が正しければ処理する")
        void 署名が正しくない通信は拒否する(BadDelivery bad) throws Exception {
            // teamA を復号できる別の鍵で設定し直す（その鍵は teamA の URL では通る＝鍵として有効である）
            setAuthentication(adminAId);
            Map<String, Object> teamA = botConfigBody();
            teamA.put("channelSecret", "team-a-channel-secret");
            mockMvc.perform(put("/api/v1/teams/{teamId}/line/config", teamAId)
                            .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(teamA)))
                    .andExpect(status().isOk());
            assertThat(deliver(baseUrl + WEBHOOK_PATH + TEAM_A_WEBHOOK_SECRET, "team-a-channel-secret",
                    "{\"events\":[]}").getStatus()).isEqualTo(200);
            long before = totalLogs();

            byte[] body = utf8(MESSAGE);
            byte[] sent = body.clone();
            String signature = switch (bad) {
                case MISMATCH -> "INVALID_SIGNATURE";
                case MISSING -> null;
                case EMPTY -> "";
                case BLANK -> "   ";
                case TAMPERED_ONE_BYTE -> {
                    int i = MESSAGE.indexOf("rt-1") + 3;
                    sent[i] = '2';
                    yield sign(CHANNEL_SECRET, body);
                }
                case OTHER_TEAM_KEY -> sign("team-a-channel-secret", body);
            };
            assertRejected(deliver(url, signature, sent, MediaType.APPLICATION_JSON_VALUE));
            assertThat(totalLogs()).isEqualTo(before);
            assertThat(replies).isEmpty();

            assertThat(deliver(url, CHANNEL_SECRET, MESSAGE).getStatus()).isEqualTo(200);
            assertThat(totalLogs()).isEqualTo(before + 2);
            assertThat(replies).hasSize(1);
        }

        @Test
        @DisplayName("存在しないURL・削除済み設定のURL・復号できない設定のURLは、正しい鍵の署名でも、署名の不一致と見分けがつかない400")
        void 拒否の応答は理由によらず同じ() throws Exception {
            MockHttpServletResponse mismatch = deliver(url, "INVALID_SIGNATURE", utf8(MESSAGE), "application/json");
            assertRejected(mismatch);
            // 対照: この鍵と本文の組は、削除前なら通る
            assertThat(deliver(url, CHANNEL_SECRET, MESSAGE).getStatus()).isEqualTo(200);
            assertProcessed(1);

            MockHttpServletResponse unknown = deliver(baseUrl + WEBHOOK_PATH + "0".repeat(64), CHANNEL_SECRET, MESSAGE);
            // seed の teamA は channel secret が復号できない
            MockHttpServletResponse undecryptable =
                    deliver(baseUrl + WEBHOOK_PATH + TEAM_A_WEBHOOK_SECRET, CHANNEL_SECRET, MESSAGE);
            mockMvc.perform(delete("/api/v1/teams/{teamId}/line/config", teamBId)).andExpect(status().isNoContent());
            em.flush();
            em.clear();
            MockHttpServletResponse deleted = deliver(url, CHANNEL_SECRET, MESSAGE);

            for (MockHttpServletResponse other : List.of(unknown, undecryptable, deleted)) {
                assertRejected(other);
                assertThat(other.getContentAsByteArray()).isEqualTo(mismatch.getContentAsByteArray());
                assertThat(headersOf(other)).isEqualTo(headersOf(mismatch));
            }
            assertProcessed(1);
        }

        @Test
        @DisplayName("無効な設定は、正しい署名なら200で何も処理せず、不正な署名なら400")
        void 無効な設定() throws Exception {
            setTeamBActive(false);
            assertThat(deliver(url, CHANNEL_SECRET, MESSAGE).getStatus()).isEqualTo(200);
            assertRejected(deliver(url, "INVALID_SIGNATURE", utf8(MESSAGE), "application/json"));
            assertProcessed(0);

            // 対照: 有効に戻せば同じ通信が処理される
            setTeamBActive(true);
            assertThat(deliver(url, CHANNEL_SECRET, MESSAGE).getStatus()).isEqualTo(200);
            assertProcessed(1);
        }

        @Test
        @DisplayName("channel secretを更新すると、新しい鍵の署名だけが通る")
        void 更新後は新しい鍵だけ通る() throws Exception {
            assertThat(deliver(url, CHANNEL_SECRET, MESSAGE).getStatus()).isEqualTo(200);
            Map<String, Object> body = botConfigBody();
            body.put("channelSecret", "channel-secret-rotated");
            mockMvc.perform(put("/api/v1/teams/{teamId}/line/config", teamBId)
                            .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isOk());

            assertRejected(deliver(url, CHANNEL_SECRET, MESSAGE));
            assertProcessed(1);
            assertThat(deliver(url, "channel-secret-rotated", MESSAGE).getStatus()).isEqualTo(200);
            assertProcessed(2);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"{\"events\":[", "BROKEN", "null", "[]", "{\"events\":[null]}"})
        @DisplayName("正しい署名なら、本文のJSONが壊れていても200で、受信ログだけが1件増える")
        void 壊れたJSONでも200(String broken) throws Exception {
            assertThat(deliver(url, CHANNEL_SECRET, broken).getStatus()).isEqualTo(200);

            assertThat(totalLogs()).isEqualTo(1);
            assertThat(replies).isEmpty();
        }

        @Test
        @DisplayName("受理・拒否のどちらでも、URLの合言葉・署名・本文・postbackのdataをログに出さず、拒否は設定IDと理由をWARNに残す")
        void ログに秘密と本文を出さない() throws Exception {
            String urlSecret = url.substring((baseUrl + WEBHOOK_PATH).length());
            String unknownSecret = "f".repeat(64);
            byte[] message = utf8(MESSAGE.replace("こんにちは", "SENTINEL-TEXT"));
            byte[] postback = utf8("{\"events\":[{\"type\":\"postback\",\"postback\":{\"data\":\"SENTINEL-DATA\"}}]}");
            byte[] broken = utf8("{\"events\":[SENTINEL_BROKEN");
            Number configId = (Number) em.createNativeQuery("SELECT id FROM line_bot_configs WHERE webhook_secret = :s")
                    .setParameter("s", urlSecret).getSingleResult();

            List<String> lines = new ArrayList<>();
            Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
            ListAppender<ILoggingEvent> appender = new ListAppender<>();
            appender.start();
            root.addAppender(appender);
            try {
                for (byte[] body : List.of(message, postback, broken)) {
                    assertThat(deliver(url, sign(CHANNEL_SECRET, body), body, "application/json").getStatus())
                            .isEqualTo(200);
                }
                assertRejected(deliver(url, "SENTINEL-SIGNATURE", message, "application/json"));
                assertRejected(deliver(url, null, message, "application/json"));
                assertRejected(deliver(baseUrl + WEBHOOK_PATH + unknownSecret, "SENTINEL-SIGNATURE", message,
                        "application/json"));
            } finally {
                root.detachAppender(appender);
            }
            appender.list.forEach(e -> lines.add(e.getLevel() + " " + e.getFormattedMessage()
                    + (e.getThrowableProxy() == null ? "" : ThrowableProxyUtil.asString(e.getThrowableProxy()))));

            assertThat(lines).noneMatch(l -> l.contains("SENTINEL") || l.contains(urlSecret) || l.contains(unknownSecret)
                    || l.contains(CHANNEL_SECRET) || l.contains(sign(CHANNEL_SECRET, message)));
            assertThat(lines).filteredOn(l -> l.startsWith("WARN") && l.contains("botConfigId=" + configId)
                    && l.contains("拒否")).hasSize(2);
        }

        /** message イベントが n 回処理された（1回につき受信ログ2件・自動応答1件）。 */
        private void assertProcessed(int times) {
            assertThat(totalLogs()).isEqualTo(2L * times);
            assertThat(replies).hasSize(times);
        }

        private void assertRejected(MockHttpServletResponse response) throws Exception {
            assertThat(response.getStatus()).isEqualTo(400);
            assertThat(objectMapper.readTree(response.getContentAsByteArray()).at("/error/code").asText())
                    .isEqualTo("LINE_003");
        }

        private Map<String, List<String>> headersOf(MockHttpServletResponse response) {
            Map<String, List<String>> headers = new LinkedHashMap<>();
            response.getHeaderNames().forEach(name -> headers.put(name, response.getHeaders(name)));
            return headers;
        }

        private void setTeamBActive(boolean active) {
            em.flush();
            em.createNativeQuery("UPDATE line_bot_configs SET is_active = :a "
                            + "WHERE scope_type = 'TEAM' AND scope_id = :sid")
                    .setParameter("a", active).setParameter("sid", teamBId).executeUpdate();
            em.clear();
        }

        /** 全設定の受信ログの件数（どの設定に付いた記録も見落とさない）。 */
        private long totalLogs() {
            em.flush();
            return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM line_message_logs").getSingleResult())
                    .longValue();
        }

        private List<?> storedSummaries(String messageType) {
            em.flush();
            return em.createNativeQuery("SELECT content_summary FROM line_message_logs WHERE message_type = :t ORDER BY id")
                    .setParameter("t", messageType).getResultList();
        }
    }

    /** 正しい署名が付いていない通信の種類。 */
    enum BadDelivery { MISMATCH, MISSING, EMPTY, BLANK, TAMPERED_ONE_BYTE, OTHER_TEAM_KEY }

    // ═════════════════════════════════════════════════════════════════════
    // SnsFeedConfigService（フィード設定: 閲覧=membership / 変更=ADMIN・id越境はLINE_007→404）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("SNSフィード設定(feeds)")
    class SnsFeed {

        @Test
        @DisplayName("非メンバーのフィード一覧取得は403（COMMON_002）")
        void 非メンバーのフィード一覧取得は403() throws Exception {
            setAuthentication(outsiderId);

            mockMvc.perform(get("/api/v1/teams/{teamId}/sns/feeds", teamAId))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("一般メンバーのフィード一覧取得は200（閲覧はcheckMembership）")
        void 一般メンバーのフィード一覧取得は200() throws Exception {
            setAuthentication(memberAId);

            mockMvc.perform(get("/api/v1/teams/{teamId}/sns/feeds", teamAId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[0].accountUsername").value("team_a_insta"));
        }

        @Test
        @DisplayName("一般メンバーのフィード作成は403（変更系はcheckAdminOrAbove。認可は重複チェックより先）")
        void 一般メンバーのフィード作成は403() throws Exception {
            setAuthentication(memberAId);

            // teamA には INSTAGRAM フィードが seed 済みだが、認可(403)が重複判定(LINE_008)より先に立つこと
            mockMvc.perform(post("/api/v1/teams/{teamId}/sns/feeds", teamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(feedCreateBody("INSTAGRAM"))))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("正当ADMINのフィード作成は201")
        void 正当ADMINのフィード作成は201() throws Exception {
            setAuthentication(adminBId); // teamB にはフィード未設定なので新規作成できる

            mockMvc.perform(post("/api/v1/teams/{teamId}/sns/feeds", teamBId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(feedCreateBody("INSTAGRAM"))))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.data.id").exists());
        }

        @Test
        @DisplayName("他チームADMINが自チームURLで他チームのフィードを更新しようとすると404（BOLA是正: entity由来scope検証・LINE_007）")
        void 他チームADMINによる越境フィード更新は404() throws Exception {
            // チームBのADMINが、自分のチームBのURLパスに「teamAのフィードID」を指定して更新を試みる
            setAuthentication(adminBId);

            mockMvc.perform(put("/api/v1/teams/{teamId}/sns/feeds/{id}", teamBId, teamAFeedId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(feedUpdateBody("hijacked_user"))))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("LINE_007"));
        }

        @Test
        @DisplayName("一般メンバーのフィード削除は403（変更系はcheckAdminOrAbove）")
        void 一般メンバーのフィード削除は403() throws Exception {
            setAuthentication(memberAId);

            mockMvc.perform(delete("/api/v1/teams/{teamId}/sns/feeds/{id}", teamAId, teamAFeedId))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("正当ADMINのフィード更新は200")
        void 正当ADMINのフィード更新は200() throws Exception {
            setAuthentication(adminAId);

            mockMvc.perform(put("/api/v1/teams/{teamId}/sns/feeds/{id}", teamAId, teamAFeedId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(feedUpdateBody("team_a_insta_v2"))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.accountUsername").value("team_a_insta_v2"));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // リクエストボディ組み立て
    // ═════════════════════════════════════════════════════════════════════

    private String createTeamBConfig(String channelSecret) throws Exception {
        Map<String, Object> body = botConfigBody();
        body.put("channelSecret", channelSecret);
        return webhookUrlOf(mockMvc.perform(post("/api/v1/teams/{teamId}/line/config", teamBId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn());
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /** LINE と同じ Base64(HMAC-SHA256) の署名を作る。 */
    private static String sign(String channelSecret, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(utf8(channelSecret), "HmacSHA256"));
            return Base64.getEncoder().encodeToString(mac.doFinal(body));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** LINE からの受信: その鍵で正しく作った署名を付けて送る。 */
    private MockHttpServletResponse deliver(String url, String channelSecret, String body) throws Exception {
        return deliver(url, sign(channelSecret, utf8(body)), utf8(body), MediaType.APPLICATION_JSON_VALUE);
    }

    /** signature が null ならヘッダを付けない。 */
    private MockHttpServletResponse deliver(String url, String signature, byte[] body, String contentType)
            throws Exception {
        MockHttpServletRequestBuilder request = post(URI.create(url).getRawPath())
                .header("Content-Type", contentType).content(body);
        if (signature != null) {
            request.header("X-Line-Signature", signature);
        }
        return mockMvc.perform(request).andReturn().getResponse();
    }

    private String webhookUrlOf(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsByteArray())
                .path("data").path("webhookUrl").asText();
    }

    private Map<String, Object> botConfigBody() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("channelId", "ch-contract");
        body.put("channelSecret", CHANNEL_SECRET);
        body.put("channelAccessToken", "channel-access-token-raw");
        body.put("notificationEnabled", true);
        return body;
    }

    private Map<String, Object> feedCreateBody(String provider) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("provider", provider);
        body.put("accountUsername", "new_account");
        body.put("displayCount", 6);
        return body;
    }

    private Map<String, Object> feedUpdateBody(String accountUsername) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("accountUsername", accountUsername);
        body.put("displayCount", 9);
        body.put("isActive", true);
        return body;
    }

    // ═════════════════════════════════════════════════════════════════════
    // seed ヘルパー（entity の NOT NULL 列と突合済み。roles は name で引く idempotent seed）
    // ═════════════════════════════════════════════════════════════════════

    private void setAuthentication(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    /**
     * roles をグローバル参照テーブルとして扱い、既存があれば触らない idempotent seed。
     * （deleteAll 禁止・他テストとの共存のため name で引いて不在時のみ INSERT する。）
     */
    private void insertRoleIfAbsent(String name, String displayName, int priority, boolean isSystem) {
        Number count = (Number) em.createNativeQuery("SELECT COUNT(*) FROM roles WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult();
        if (count.longValue() > 0) {
            return;
        }
        em.createNativeQuery(
                        "INSERT INTO roles (name, display_name, priority, is_system, created_at, updated_at) "
                                + "VALUES (:name, :dn, :priority, :sys, NOW(), NOW())")
                .setParameter("name", name)
                .setParameter("dn", displayName)
                .setParameter("priority", priority)
                .setParameter("sys", isSystem ? 1 : 0)
                .executeUpdate();
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'LINE契約', 'テスト', 'LINE契約テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('linec-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    private Long insertOrganization(String name) {
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                                + "CONCAT('linec-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    /**
     * line_bot_configs を 1 行 seed する。NOT NULL 列（scope_type/scope_id/channel_id/
     * channel_secret_enc/channel_access_token_enc/encryption_key_version/webhook_secret/
     * is_active/notification_enabled/configured_by）はすべて明示指定する
     * （@Builder.Default は DDL デフォルトを生成しないため省略不可）。
     */
    private void insertLineBotConfig(String scopeType, Long scopeId, String channelId,
                                     String webhookSecret, Long configuredBy) {
        em.createNativeQuery(
                        "INSERT INTO line_bot_configs (scope_type, scope_id, channel_id, "
                                + "channel_secret_enc, channel_access_token_enc, encryption_key_version, "
                                + "webhook_secret, bot_user_id, is_active, notification_enabled, "
                                + "configured_by, created_at, updated_at) "
                                + "VALUES (:st, :sid, :cid, :sec, :tok, 1, :whs, NULL, 1, 1, :by, NOW(), NOW())")
                .setParameter("st", scopeType)
                .setParameter("sid", scopeId)
                .setParameter("cid", channelId)
                .setParameter("sec", new byte[]{1, 2, 3})
                .setParameter("tok", new byte[]{4, 5, 6})
                .setParameter("whs", webhookSecret)
                .setParameter("by", configuredBy)
                .executeUpdate();
    }

    /**
     * sns_feed_configs を 1 行 seed し、その ID を返す。NOT NULL 列（scope_type/scope_id/provider/
     * account_username/encryption_key_version/display_count/is_active/configured_by）は明示指定する。
     */
    private Long insertSnsFeedConfig(String scopeType, Long scopeId, String provider,
                                     String accountUsername, Long configuredBy) {
        em.createNativeQuery(
                        "INSERT INTO sns_feed_configs (scope_type, scope_id, provider, account_username, "
                                + "access_token_enc, encryption_key_version, display_count, is_active, "
                                + "configured_by, created_at, updated_at) "
                                + "VALUES (:st, :sid, :prov, :acct, NULL, 1, 6, 1, :by, NOW(), NOW())")
                .setParameter("st", scopeType)
                .setParameter("sid", scopeId)
                .setParameter("prov", provider)
                .setParameter("acct", accountUsername)
                .setParameter("by", configuredBy)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT MAX(id) FROM sns_feed_configs").getSingleResult()).longValue();
    }
}
