package com.mannschaft.app.supportaccess;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.supportaccess.entity.SupportAccessGrantEntity;
import com.mannschaft.app.supportaccess.entity.SupportAccessLogEntity;
import com.mannschaft.app.supportaccess.repository.SupportAccessGrantRepository;
import com.mannschaft.app.supportaccess.repository.SupportAccessLogRepository;
import com.mannschaft.app.support.test.AbstractFlywaySchemaIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 戦役Z-B 試練（IT）: 実 SecurityConfig・実フィルター順で、依頼→本人の再認証つき許可→閲覧開始→閲覧→取消を通す。
 *
 * <p>S1（無効・取消直後は 403）、S2（未開始は 403）、S3（書込は 003・DB 不変）、S4（/me/support-access・
 * /system-admin は代理中 GET でも 004）、S5（本人の視点・本人の状態ゲート）、S6（他の運営者は 404・DENIED 記録）、
 * S8（理由必須）、S9（再認証なしは許可不可）、S10（閲覧記録）、S13（旧ヘッダー 400）、
 * S15〜S21（匿名のものは許可があっても見せない。CMP-261228-0549）。</p>
 *
 * <p>実スキーマ（Flyway 適用済み）で動かす: 依頼の排他表 {@code support_access_request_locks}・開いている依頼の一意制約
 * （生成列 {@code open_flag}）・logs の CHECK は migration にしか無く、{@code ddl-auto=create} のスキーマでは再現できない。</p>
 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractFlywaySchemaIntegrationTest#isDockerAvailable")
@DisplayName("戦役Z-B サポート閲覧 HTTP IT")
class SupportAccessHttpIT extends AbstractFlywaySchemaIntegrationTest {

    private static final String HEADER = SupportAccessHeaders.GRANT_ID;
    private static final String PASSWORD = "Correct-Horse-9";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private UserRepository users;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private SupportAccessGrantRepository grants;
    @Autowired private SupportAccessLogRepository logs;
    @Autowired private org.springframework.transaction.PlatformTransactionManager transactionManager;
    @jakarta.persistence.PersistenceContext private jakarta.persistence.EntityManager em;

    private Long operatorId;
    private Long otherOperatorId;
    private Long targetId;

    /**
     * 基底（Flyway 実スキーマ）の Redis は素のモックで {@code opsForValue()} が null を返す。再認証の失敗回数などを
     * Valkey で数える本番コードが NPE（500）にならないよう、{@code AbstractMySqlIntegrationTest} と同じく
     * {@code ValueOperations} のモックを返す（get/increment は null＝キー無し）。構成キーは増やさない。
     */
    @BeforeEach
    void stubRedisValueOperations() {
        @SuppressWarnings("unchecked")
        org.springframework.data.redis.core.ValueOperations<String, String> ops =
                org.mockito.Mockito.mock(org.springframework.data.redis.core.ValueOperations.class);
        org.mockito.Mockito.when(redisTemplate.opsForValue()).thenReturn(ops);
    }

    @BeforeEach
    void setUp() {
        operatorId = saveUser("運営担当", UserEntity.UserStatus.ACTIVE).getId();
        otherOperatorId = saveUser("別の運営", UserEntity.UserStatus.ACTIVE).getId();
        targetId = saveUser("本人", UserEntity.UserStatus.ACTIVE).getId();
        // 検証側（SupportAccessGrantValidator）は JWT のロールに頼らず、運営者が今も SYSTEM_ADMIN かを DB（user_roles）で
        // 毎回確かめる。運営者には JWT だけでなく実際の SYSTEM_ADMIN 行を張る（本番の運営アカウントと同じ状態）。
        new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            com.mannschaft.app.support.test.MembershipTestHelper.insertUserRole(em, operatorId, "SYSTEM_ADMIN", null, null);
            com.mannschaft.app.support.test.MembershipTestHelper.insertUserRole(em, otherOperatorId, "SYSTEM_ADMIN", null, null);
        });
    }

    private UserEntity saveUser(String displayName, UserEntity.UserStatus status) {
        return users.saveAndFlush(UserEntity.builder().email(UUID.randomUUID() + "@support-access.invalid")
                .passwordHash(passwordEncoder.encode(PASSWORD))
                .lastName("山田").firstName("太郎").lastNameKana("ヤマダ").firstNameKana("タロウ")
                .birthDate("1990-01-22").displayName(displayName).isSearchable(false)
                .locale("ja").timezone("Asia/Tokyo").status(status).build());
    }

    private RequestPostProcessor operator() {
        return user(String.valueOf(operatorId)).roles("MEMBER", "SYSTEM_ADMIN");
    }

    private RequestPostProcessor target() {
        return user(String.valueOf(targetId)).roles("MEMBER");
    }

    /** DB に直接、承認済み・閲覧開始済みの grant を置く（状態ごとの試験用）。 */
    private UUID approvedStartedGrant(Long op, Long tgt) {
        Instant now = Instant.now();
        return grants.saveAndFlush(SupportAccessGrantEntity.builder()
                .operatorUserId(op).targetUserId(tgt).status(SupportAccessStatus.APPROVED)
                .requestReason("問い合わせの表示崩れを本人の画面で確認するため")
                .requestedAt(now.minus(java.time.Duration.ofHours(1))).requestExpiresAt(now.plus(java.time.Duration.ofHours(71)))
                .decidedAt(now.minus(java.time.Duration.ofMinutes(30))).expiresAt(now.plus(java.time.Duration.ofHours(23)))
                .activeSessionStartedAt(now.minus(java.time.Duration.ofMinutes(1))).guardianApprovalRequired(false).build()).getId();
    }

    private static String errorCode(MvcResult r) throws Exception {
        return r.getResponse().getContentAsString();
    }

    @Test
    @DisplayName("S1/S2/S5/S9/S10 依頼→再認証つき許可→閲覧開始→本人の視点で閲覧→本人の取消で次リクエストから 403")
    void S1_一連の流れ() throws Exception {
        MvcResult created = mvc.perform(post("/api/v1/system-admin/support-access/grants").with(operator())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUserId\":" + targetId + ",\"reason\":\"問い合わせ #123 の表示崩れを確認するため\","
                                + "\"referenceType\":\"FEEDBACK\",\"referenceId\":123}"))
                .andExpect(status().isCreated()).andReturn();
        JsonNode body = objectMapper.readTree(created.getResponse().getContentAsString());
        String grantId = body.at("/data/id").asText();
        assertThat(grantId).isNotBlank();
        assertThat(body.at("/data/status").asText()).isEqualTo("PENDING");

        // S2: 許可前・開始前のヘッダーは 403
        mvc.perform(get("/api/v1/users/me").with(operator()).header(HEADER, grantId)).andExpect(status().isForbidden());

        // S9: 再認証なしの許可は通らない
        mvc.perform(post("/api/v1/me/support-access/grants/" + grantId + "/approve").with(target())
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(r -> assertThat(r.getResponse().getStatus()).isBetween(400, 499));
        mvc.perform(post("/api/v1/me/support-access/grants/" + grantId + "/approve").with(target())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"currentPassword\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("APPROVED"));

        // S2: 許可済みでも閲覧開始前は 403
        mvc.perform(get("/api/v1/users/me").with(operator()).header(HEADER, grantId)).andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/system-admin/support-access/grants/" + grantId + "/sessions").with(operator()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.targetUserId").value(targetId));

        // S5: 本人の視点で閲覧できる
        mvc.perform(get("/api/v1/users/me").with(operator()).header(HEADER, grantId))
                .andExpect(status().isOk())
                // プロフィール応答（UserProfileResponse）に displayName は無い。返るのが本人（運営者ではない）の id であることで確かめる
                .andExpect(jsonPath("$.data.id").value(targetId));

        // S10: 閲覧記録が残り、本人が自分の設定画面で見られる（運営者は表示名のみ・メールなし）
        assertThat(logs.findByGrantIdOrderByOccurredAtAsc(UUID.fromString(grantId)))
                .extracting(SupportAccessLogEntity::getEventKind)
                .contains(SupportAccessEventKind.SESSION_START, SupportAccessEventKind.VIEW);
        MvcResult myLogs = mvc.perform(get("/api/v1/me/support-access/logs").with(target()))
                .andExpect(status().isOk()).andReturn();
        String myLogsJson = myLogs.getResponse().getContentAsString();
        assertThat(myLogsJson).contains("運営担当").contains("/api/v1/users/me").doesNotContain("@support-access.invalid");

        // S1: 本人の取消の直後、次のリクエストから 403
        mvc.perform(post("/api/v1/me/support-access/grants/" + grantId + "/revoke").with(target()))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/users/me").with(operator()).header(HEADER, grantId)).andExpect(status().isForbidden());
    }

    @Test
    @com.mannschaft.app.support.test.ExtendedScopeClosed
    @DisplayName("S14 先行リリースの閉鎖中も本人側・運営側ともに開く（機能全体が範囲内。マスター裁可 2026-12-06/07）。運営側の認可（SYSTEM_ADMIN のみ）は閉鎖中も変わらない")
    void S14_閉鎖中も本人側と運営側が開く() throws Exception {
        UUID grantId = approvedStartedGrant(operatorId, targetId);

        // 運営側: 依頼（新規）・一覧・詳細・閲覧終了・閲覧開始・閲覧記録が閉鎖中もそのまま使える（403 FEATURE_GATE_001 にならない）
        Long newTargetId = saveUser("閉鎖中の依頼先", UserEntity.UserStatus.ACTIVE).getId();
        MvcResult created = mvc.perform(post("/api/v1/system-admin/support-access/grants").with(operator())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUserId\":" + newTargetId + ",\"reason\":\"閉鎖中の問い合わせの表示崩れを確認するため\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andExpect(jsonPath("$.data.targetUserId").value(newTargetId))
                .andReturn();
        String createdId = objectMapper.readTree(created.getResponse().getContentAsString()).at("/data/id").asText();
        assertThat(createdId).isNotBlank();
        assertThat(grants.findById(UUID.fromString(createdId)).orElseThrow().getOperatorUserId())
                .as("依頼が保存されている").isEqualTo(operatorId);

        String listJson = mvc.perform(get("/api/v1/system-admin/support-access/grants").with(operator()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(listJson).contains(grantId.toString()).contains(createdId);
        mvc.perform(get("/api/v1/system-admin/support-access/grants/" + grantId).with(operator()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(grantId.toString()))
                .andExpect(jsonPath("$.data.status").value("APPROVED"))
                .andExpect(jsonPath("$.data.targetUserId").value(targetId));
        mvc.perform(post("/api/v1/system-admin/support-access/grants/" + grantId + "/sessions/end").with(operator()))
                .andExpect(status().isNoContent());
        mvc.perform(post("/api/v1/system-admin/support-access/grants/" + grantId + "/sessions").with(operator()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.grantId").value(grantId.toString()))
                .andExpect(jsonPath("$.data.targetUserId").value(targetId));
        String operatorLogs = mvc.perform(get("/api/v1/system-admin/support-access/grants/" + grantId + "/logs").with(operator()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(operatorLogs).contains("SESSION_START");

        // 運営側の認可は閉鎖中も変わらない: SYSTEM_ADMIN でない利用者は 403 COMMON_002 で依頼を作れない（DB 不変）
        long before = grants.count();
        mvc.perform(post("/api/v1/system-admin/support-access/grants").with(target())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUserId\":" + operatorId + ",\"reason\":\"一般利用者からの依頼は通らないことを確かめる\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        mvc.perform(get("/api/v1/system-admin/support-access/grants").with(target()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        assertThat(grants.count()).as("一般利用者の依頼は保存されない").isEqualTo(before);

        // 本人側: 一覧・閲覧記録・取消がそのまま使える（閉鎖キーより前で落ちない）
        MvcResult list = mvc.perform(get("/api/v1/me/support-access/grants").with(target()))
                .andExpect(status().isOk()).andReturn();
        assertThat(list.getResponse().getContentAsString()).contains(grantId.toString());
        mvc.perform(get("/api/v1/me/support-access/logs").with(target())).andExpect(status().isOk());
        mvc.perform(post("/api/v1/me/support-access/grants/" + grantId + "/revoke").with(target()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("REVOKED"));
    }

    @Test
    @DisplayName("S8理由なし・短すぎる依頼は 400 SUPPORT_ACCESS_008")
    void S8_理由必須() throws Exception {
        MvcResult r = mvc.perform(post("/api/v1/system-admin/support-access/grants").with(operator())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetUserId\":" + targetId + ",\"reason\":\"短い\"}"))
                .andExpect(status().isBadRequest()).andReturn();
        assertThat(errorCode(r)).contains("SUPPORT_ACCESS_008");
    }

    @Test
    @DisplayName("S3 代理中の PUT は 403 SUPPORT_ACCESS_003 で、本人のプロフィールは変わらない")
    void S3_書込は003でDB不変() throws Exception {
        UUID grantId = approvedStartedGrant(operatorId, targetId);

        MvcResult r = mvc.perform(put("/api/v1/users/me").with(operator()).header(HEADER, grantId.toString())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"displayName\":\"書き換え\"}"))
                .andExpect(status().isForbidden()).andReturn();

        assertThat(errorCode(r)).contains("SUPPORT_ACCESS_003");
        assertThat(users.findById(targetId).orElseThrow().getDisplayName()).isEqualTo("本人");
    }

    @Test
    @DisplayName("S4 代理中は本人承認の API と運営 API を GET でも 004 で拒否する（自己許可の抜け道を塞ぐ）")
    void S4_本人承認と運営APIは代理中GETでも拒否() throws Exception {
        UUID grantId = approvedStartedGrant(operatorId, targetId);

        for (String path : new String[]{"/api/v1/me/support-access/grants", "/api/v1/system-admin/support-access/grants"}) {
            MvcResult r = mvc.perform(get(path).with(operator()).header(HEADER, grantId.toString()))
                    .andExpect(status().isForbidden()).andReturn();
            assertThat(errorCode(r)).as(path).contains("SUPPORT_ACCESS_004");
        }
    }

    @Test
    @DisplayName("S4 代理中は送信 Webhook の一覧・取得・配信ログ（宛先の URL は資格情報に当たる）を GET でも 004 で拒否する")
    void S4_送信Webhookは代理中GETでも拒否() throws Exception {
        UUID grantId = approvedStartedGrant(operatorId, targetId);

        for (String path : new String[]{"/api/webhooks/endpoints?scopeType=TEAM&scopeId=1",
                "/api/webhooks/endpoints/1", "/api/webhooks/endpoints/1/deliveries"}) {
            MvcResult r = mvc.perform(get(path).with(operator()).header(HEADER, grantId.toString())).andReturn();
            assertThat(r.getResponse().getStatus()).as(path).isEqualTo(403);
            assertThat(errorCode(r)).as(path).contains("SUPPORT_ACCESS_004");
        }
    }

    @Test
    @DisplayName("S5 本人が保護者同意待ち・凍結なら、許可が有効でも代理閲覧は 403（本人の状態ゲートが毎回効く）")
    void S5_本人の状態ゲート() throws Exception {
        for (UserEntity.UserStatus status : new UserEntity.UserStatus[]{
                UserEntity.UserStatus.PENDING_PARENTAL_CONSENT, UserEntity.UserStatus.FROZEN}) {
            Long gated = saveUser("状態ゲートの本人", status).getId();
            UUID grantId = approvedStartedGrant(operatorId, gated);

            mvc.perform(get("/api/v1/users/me").with(operator()).header(HEADER, grantId.toString()))
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    @DisplayName("S6 他の運営者の grant ID は 404 で、閲覧記録に DENIED が残る")
    void S6_他の運営者のgrantは404() throws Exception {
        UUID grantId = approvedStartedGrant(otherOperatorId, targetId);

        mvc.perform(get("/api/v1/users/me").with(operator()).header(HEADER, grantId.toString()))
                .andExpect(status().isNotFound());

        assertThat(logs.findByGrantIdOrderByOccurredAtAsc(grantId))
                .anySatisfy(l -> {
                    assertThat(l.getEventKind()).isEqualTo(SupportAccessEventKind.DENIED);
                    assertThat(l.getOperatorUserId()).isEqualTo(operatorId);
                    assertThat(l.getDenyCode()).isEqualTo("SUPPORT_ACCESS_001");
                });
    }

    @Test
    @DisplayName("S1 期限切れ（APPROVED のまま expires_at 経過）の grant は 403")
    void S1_期限切れは403() throws Exception {
        UUID grantId = approvedStartedGrant(operatorId, targetId);
        SupportAccessGrantEntity g = grants.findById(grantId).orElseThrow();
        grants.saveAndFlush(g.toBuilder().expiresAt(Instant.now().minus(java.time.Duration.ofSeconds(1))).build());

        mvc.perform(get("/api/v1/users/me").with(operator()).header(HEADER, grantId.toString()))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("S13 旧ヘッダー X-Admin-Impersonate-User-Id は 400 SUPPORT_ACCESS_012")
    void S13_旧ヘッダーは400() throws Exception {
        MvcResult r = mvc.perform(get("/api/v1/users/me").with(operator())
                        .header(SupportAccessHeaders.LEGACY_IMPERSONATE, targetId.toString()))
                .andExpect(status().isBadRequest()).andReturn();
        assertThat(errorCode(r)).contains("SUPPORT_ACCESS_012");
    }

    // ── 匿名のものは許可があっても見せない（CMP-261228-0549） ──

    @org.junit.jupiter.params.ParameterizedTest(name = "匿名={0}")
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    @DisplayName("S15 目安箱の自分の投稿一覧は、匿名・記名を問わず代理中は 403 で、投稿の中身を返さず閲覧記録に残る。本人は見られる")
    void S15_目安箱の自分の投稿は代理中に見せない(boolean anonymous) throws Exception {
        postGeneralFeedback("秘密の題", anonymous);
        UUID grantId = approvedStartedGrant(operatorId, targetId);

        String own = mvc.perform(get("/api/v1/feedbacks/me").with(target()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(own).contains("秘密の題");

        MvcResult denied = mvc.perform(get("/api/v1/feedbacks/me").with(operator()).header(HEADER, grantId.toString()))
                .andExpect(status().isForbidden()).andReturn();
        assertThat(errorCode(denied)).contains("SUPPORT_ACCESS_004").doesNotContain("秘密の題");
        assertForbiddenViewLogged(grantId, "/api/v1/feedbacks/me");
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "匿名={0} 削除済み={1}")
    @org.junit.jupiter.params.provider.CsvSource({"true,false", "true,true", "false,false"})
    @DisplayName("S16 自分のアンケート回答は、匿名アンケートのときだけ代理中は 403 で回答を返さない。記名と本人は従来どおり")
    void S16_匿名アンケートの回答は代理中に見せない(boolean anonymous, boolean deleted) throws Exception {
        String path = "/api/v1/surveys/" + answeredSurvey(anonymous, deleted, "秘密の回答") + "/responses/me";
        UUID grantId = approvedStartedGrant(operatorId, targetId);

        String own = mvc.perform(get(path).with(target()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(own).contains("秘密の回答");

        MvcResult viewed = mvc.perform(get(path).with(operator()).header(HEADER, grantId.toString())).andReturn();
        if (anonymous) {
            assertThat(viewed.getResponse().getStatus()).as(errorCode(viewed)).isEqualTo(403);
            assertThat(errorCode(viewed)).contains("SUPPORT_ACCESS_004").doesNotContain("秘密の回答");
            assertForbiddenViewLogged(grantId, path);
        } else {
            assertThat(viewed.getResponse().getStatus()).isEqualTo(200);
            JsonNode answers = objectMapper.readTree(errorCode(viewed)).at("/data");
            assertThat(answers).hasSize(1);
            assertThat(answers.at("/0/textResponse").asText()).isEqualTo("秘密の回答");
            assertThat(answers.at("/0/userId").asLong()).isEqualTo(targetId);
        }
    }

    @Test
    @DisplayName("S16 匿名アンケートに未回答でも代理中は 403（回答の有無を明かさない）。存在しないアンケートは本人と同じ応答")
    void S16_未回答と不在() throws Exception {
        long surveyId = answeredSurvey(true, false, "秘密の回答");
        Long unansweredId = saveUser("未回答の本人", UserEntity.UserStatus.ACTIVE).getId();
        UUID unanswered = approvedStartedGrant(operatorId, unansweredId);
        MvcResult denied = mvc.perform(get("/api/v1/surveys/" + surveyId + "/responses/me").with(operator())
                .header(HEADER, unanswered.toString())).andExpect(status().isForbidden()).andReturn();
        assertThat(errorCode(denied)).contains("SUPPORT_ACCESS_004");

        String missing = "/api/v1/surveys/987654321012/responses/me";
        MvcResult own = mvc.perform(get(missing).with(target())).andReturn();
        MvcResult viewed = mvc.perform(get(missing).with(operator())
                .header(HEADER, approvedStartedGrant(operatorId, targetId).toString())).andReturn();
        assertThat(viewed.getResponse().getStatus()).isEqualTo(own.getResponse().getStatus());
        assertThat(errorCode(viewed)).isEqualTo(errorCode(own));
    }

    @Test
    @DisplayName("S17 代理中の目安箱への投票は、投稿者本人として見ていても別人として見ていても同じ 403 で、票は増えない")
    void S17_投票の応答から投稿者が分からない() throws Exception {
        long feedbackId = postGeneralFeedback("秘密の題", true);
        Long otherId = saveUser("別人", UserEntity.UserStatus.ACTIVE).getId();
        String path = "/api/v1/feedbacks/" + feedbackId + "/votes";

        MvcResult asSubmitter = mvc.perform(post(path).with(operator())
                .header(HEADER, approvedStartedGrant(operatorId, targetId).toString())).andReturn();
        MvcResult asOther = mvc.perform(post(path).with(operator())
                .header(HEADER, approvedStartedGrant(operatorId, otherId).toString())).andReturn();

        assertThat(asSubmitter.getResponse().getStatus()).isEqualTo(403);
        assertThat(errorCode(asSubmitter)).contains("SUPPORT_ACCESS_003");
        assertThat(asOther.getResponse().getStatus()).isEqualTo(403);
        assertThat(errorCode(asOther)).isEqualTo(errorCode(asSubmitter));
        Number votes = (Number) em.createNativeQuery("SELECT COUNT(*) FROM feedback_votes WHERE feedback_id = :id")
                .setParameter("id", feedbackId).getSingleResult();
        assertThat(votes.longValue()).isZero();
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "{0}・{1}・閲覧される人={2}")
    @org.junit.jupiter.params.provider.CsvSource({
            "AFTER_RESPONSE,PUBLISHED,MEMBER,true,false", "ALWAYS,PUBLISHED,MEMBER,true,true",
            "AFTER_CLOSE,CLOSED,MEMBER,true,true", "ADMINS_ONLY,PUBLISHED,MEMBER,false,false",
            "AFTER_RESPONSE,PUBLISHED,ADMIN,true,true", "AFTER_RESPONSE,PUBLISHED,CREATOR,true,true"})
    @DisplayName("S18 匿名アンケートの結果と viewerCanViewResults は、代理中は公開設定・立場・回答の有無によらず同じ拒否になる。本人には権限に応じた応答（匿名の結果を伏せる条件を含む）")
    void S18_匿名アンケートの結果は代理中に見せない(String visibility, String surveyStatus, String role,
            boolean ownAnswered, boolean ownUnanswered) throws Exception {
        for (boolean answered : new boolean[]{true, false}) {
            SurveyCase c = surveyCase(true, visibility, surveyStatus, "HIDDEN", role, answered);
            boolean ownCanView = answered ? ownAnswered : ownUnanswered;

            MvcResult own = getAs(c.viewerId(), c.path("/results"));
            // 回答者が1人なので本人にも結果は伏せる（CMP-261231-0026）。見る権限の有無はコードと理由で分かれる
            boolean closed = "CLOSED".equals(surveyStatus);
            assertThat(own.getResponse().getStatus()).as(errorCode(own)).isEqualTo(403);
            assertThat(errorCode(own)).contains(!ownCanView ? "SURVEY_010" : closed ? "SURVEY_026" : "SURVEY_025");
            JsonNode ownDetail = data(getAs(c.viewerId(), c.scopedPath("")));
            assertThat(ownDetail.at("/viewerCanViewResults").asBoolean()).isFalse();
            assertThat(ownDetail.at("/resultsWithheldReason").asText(null))
                    .isEqualTo(!ownCanView ? null : closed ? "FEW_RESPONDENTS" : "BEFORE_CLOSE");

            assertAnonymousDenied(viewAs(c, c.path("/results")));
            JsonNode detail = data(viewAs(c, c.scopedPath("")));
            assertThat(detail.at("/viewerCanViewResults").isBoolean()).isTrue();
            assertThat(detail.at("/viewerCanViewResults").asBoolean()).isFalse();
            assertThat(detail.at("/resultsWithheldReason").asText(null)).isNull();
            assertThat(detail.at("/viewerCanManage")).isEqualTo(ownDetail.at("/viewerCanManage"));
            assertThat(detail.at("/viewerCanViewTeamBreakdown")).isEqualTo(ownDetail.at("/viewerCanViewTeamBreakdown"));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "未回答者の公開範囲={0}・閲覧される人={1}")
    @org.junit.jupiter.params.provider.CsvSource({
            "ALL_MEMBERS,MEMBER,200", "HIDDEN,MEMBER,403", "HIDDEN,ADMIN,200", "HIDDEN,CREATOR,200"})
    @DisplayName("S19 匿名アンケートの回答者一覧は、代理中は公開範囲・立場・回答の有無によらず同じ拒否になる。本人は従来どおり")
    void S19_匿名アンケートの回答者一覧は代理中に見せない(String unresponded, String role, int ownStatus) throws Exception {
        for (boolean answered : new boolean[]{true, false}) {
            SurveyCase c = surveyCase(true, "ADMINS_ONLY", "PUBLISHED", unresponded, role, answered);
            MvcResult own = getAs(c.viewerId(), c.scopedPath("/respondents"));
            assertThat(own.getResponse().getStatus()).as(errorCode(own)).isEqualTo(ownStatus);
            assertAnonymousDenied(viewAs(c, c.scopedPath("/respondents")));
        }
    }

    @Test
    @DisplayName("S20 匿名アンケートのチーム別内訳（全体集計を含む）も代理中は見せない。本人には匿名の結果を伏せる条件の応答")
    void S20_匿名アンケートの内訳は代理中に見せない() throws Exception {
        SurveyCase c = surveyCase(true, "ADMINS_ONLY", "PUBLISHED", "HIDDEN", "ADMIN", true);
        MvcResult own = getAs(c.viewerId(), c.path("/results/team-breakdown"));
        assertThat(own.getResponse().getStatus()).isEqualTo(403);
        assertThat(errorCode(own)).contains("SURVEY_025");
        assertAnonymousDenied(viewAs(c, c.path("/results/team-breakdown")));
    }

    @Test
    @DisplayName("S21 記名アンケートの結果・可否・回答者一覧・内訳は、代理中も本人と同じに見える（未回答なら結果は従来の拒否）")
    void S21_記名アンケートは従来どおり() throws Exception {
        SurveyCase admin = surveyCase(false, "AFTER_RESPONSE", "PUBLISHED", "HIDDEN", "ADMIN", true);
        MvcResult results = viewAs(admin, admin.path("/results"));
        assertThat(results.getResponse().getStatus()).isEqualTo(200);
        assertThat(errorCode(results)).contains("秘密の回答");
        assertThat(data(viewAs(admin, admin.scopedPath(""))).at("/viewerCanViewResults").asBoolean()).isTrue();
        JsonNode respondents = data(viewAs(admin, admin.scopedPath("/respondents")));
        assertThat(respondents).anySatisfy(r -> {
            assertThat(r.at("/userId").asLong()).isEqualTo(admin.viewerId());
            assertThat(r.at("/hasResponded").asBoolean()).isTrue();
        });
        assertThat(viewAs(admin, admin.path("/results/team-breakdown")).getResponse().getStatus()).isEqualTo(200);

        SurveyCase unanswered = surveyCase(false, "AFTER_RESPONSE", "PUBLISHED", "HIDDEN", "MEMBER", false);
        MvcResult own = getAs(unanswered.viewerId(), unanswered.path("/results"));
        MvcResult viewed = viewAs(unanswered, unanswered.path("/results"));
        assertThat(own.getResponse().getStatus()).isEqualTo(403);
        assertThat(viewed.getResponse().getStatus()).isEqualTo(403);
        assertThat(errorCode(viewed)).isEqualTo(errorCode(own)).doesNotContain("SUPPORT_ACCESS_");
    }

    /** 閲覧される人・許可・アンケートの組。scopedPath はスコープ付き、path は ID だけの API の入口。 */
    private record SurveyCase(String teamSlug, long surveyId, Long viewerId, UUID grantId) {
        String path(String suffix) {
            return "/api/v1/surveys/" + surveyId + suffix;
        }

        String scopedPath(String suffix) {
            return "/api/v1/teams/" + teamSlug + "/surveys/" + surveyId + suffix;
        }
    }

    /** 拒否の本文は全ケースで同一（回答の有無・設定・立場で分かれない）。基準は匿名アンケートの /responses/me の拒否。 */
    private void assertAnonymousDenied(MvcResult denied) throws Exception {
        assertThat(denied.getResponse().getStatus()).as(errorCode(denied)).isEqualTo(403);
        SurveyCase base = surveyCase(true, "ALWAYS", "PUBLISHED", "HIDDEN", "MEMBER", true);
        MvcResult reference = viewAs(base, base.path("/responses/me"));
        assertThat(errorCode(reference)).contains("SUPPORT_ACCESS_004");
        assertThat(errorCode(denied)).isEqualTo(errorCode(reference));
    }

    private MvcResult getAs(Long userId, String path) throws Exception {
        return mvc.perform(get(path).with(user(String.valueOf(userId)).roles("MEMBER"))).andReturn();
    }

    private MvcResult viewAs(SurveyCase c, String path) throws Exception {
        return mvc.perform(get(path).with(operator()).header(HEADER, c.grantId().toString())).andReturn();
    }

    private JsonNode data(MvcResult result) throws Exception {
        assertThat(result.getResponse().getStatus()).as(errorCode(result)).isEqualTo(200);
        return objectMapper.readTree(result.getResponse().getContentAsString()).at("/data");
    }

    /** 在籍 2 人（閲覧される人と別の会員）のチームに、どちらか 1 人だけが答えたアンケートを置く。 */
    private SurveyCase surveyCase(boolean anonymous, String visibility, String surveyStatus, String unresponded,
            String role, boolean viewerAnswered) {
        Long viewerId = saveUser("閲覧される人", UserEntity.UserStatus.ACTIVE).getId();
        Long otherId = saveUser("別の会員", UserEntity.UserStatus.ACTIVE).getId();
        String slug = "sa-" + UUID.randomUUID().toString().substring(0, 18);
        long surveyId = new org.springframework.transaction.support.TransactionTemplate(transactionManager).execute(tx -> {
            Long teamId = com.mannschaft.app.support.test.TeamOrgFixtureHelper.insertTeam(em, "調査" + slug, slug);
            for (Long member : new Long[]{viewerId, otherId}) {
                com.mannschaft.app.support.test.MembershipTestHelper.insertMembership(em, member,
                        com.mannschaft.app.membership.domain.ScopeType.TEAM, teamId,
                        com.mannschaft.app.membership.domain.RoleKind.MEMBER);
            }
            if ("ADMIN".equals(role)) {
                com.mannschaft.app.support.test.MembershipTestHelper.insertUserRole(em, viewerId, "ADMIN", teamId, null);
            }
            long id = insertAnsweredSurvey(teamId, anonymous, false,
                    "CREATOR".equals(role) ? viewerId : otherId, viewerAnswered ? viewerId : otherId, "秘密の回答");
            em.createNativeQuery("UPDATE surveys SET results_visibility = :visibility, status = :status, "
                            + "unresponded_visibility = :unresponded WHERE id = :id")
                    .setParameter("visibility", visibility).setParameter("status", surveyStatus)
                    .setParameter("unresponded", unresponded).setParameter("id", id).executeUpdate();
            return id;
        });
        return new SurveyCase(slug, surveyId, viewerId, approvedStartedGrant(operatorId, viewerId));
    }

    private void assertForbiddenViewLogged(UUID grantId, String path) {
        assertThat(logs.findByGrantIdOrderByOccurredAtAsc(grantId)).singleElement().satisfies(l -> {
            assertThat(l.getRequestPath()).isEqualTo(path);
            assertThat(l.getHttpStatus()).isEqualTo((short) 403);
        });
    }

    private long postGeneralFeedback(String title, boolean anonymous) throws Exception {
        MvcResult created = mvc.perform(post("/api/v1/feedbacks").with(target()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scopeType\":\"GENERAL\",\"category\":\"IDEA\",\"title\":\"" + title
                                + "\",\"body\":\"本文\",\"isAnonymous\":" + anonymous + "}"))
                .andExpect(status().isCreated()).andReturn();
        return objectMapper.readTree(created.getResponse().getContentAsString()).at("/data/id").asLong();
    }

    /** 本人（targetId）が自由記述で回答したアンケートを置き、その ID を返す。 */
    private long answeredSurvey(boolean anonymous, boolean deleted, String answer) {
        return new org.springframework.transaction.support.TransactionTemplate(transactionManager).execute(
                tx -> insertAnsweredSurvey(1L, anonymous, deleted, targetId, targetId, answer));
    }

    /** respondentId が自由記述で回答したアンケートを置く（呼び出し側のトランザクションで動く）。 */
    private long insertAnsweredSurvey(Long teamId, boolean anonymous, boolean deleted, Long creatorId,
            Long respondentId, String answer) {
        String marker = "調査" + UUID.randomUUID();
        em.createNativeQuery("INSERT INTO surveys (scope_type, scope_id, title, status, is_anonymous, created_by, deleted_at) "
                        + "VALUES ('TEAM', :teamId, :title, 'PUBLISHED', :anonymous, :creatorId, "
                        + (deleted ? "NOW()" : "NULL") + ")")
                .setParameter("teamId", teamId).setParameter("title", marker).setParameter("anonymous", anonymous)
                .setParameter("creatorId", creatorId).executeUpdate();
        long surveyId = ((Number) em.createNativeQuery("SELECT id FROM surveys WHERE title = :title")
                .setParameter("title", marker).getSingleResult()).longValue();
        em.createNativeQuery("INSERT INTO survey_questions (survey_id, question_type, question_text) "
                + "VALUES (:surveyId, 'FREE_TEXT', '質問')").setParameter("surveyId", surveyId).executeUpdate();
        em.createNativeQuery("INSERT INTO survey_responses (survey_id, question_id, user_id, text_response) "
                        + "SELECT survey_id, id, :userId, :answer FROM survey_questions WHERE survey_id = :surveyId")
                .setParameter("userId", respondentId).setParameter("answer", answer)
                .setParameter("surveyId", surveyId).executeUpdate();
        return surveyId;
    }
}
