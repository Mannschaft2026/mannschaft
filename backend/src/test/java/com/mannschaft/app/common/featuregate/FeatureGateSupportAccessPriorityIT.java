package com.mannschaft.app.common.featuregate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.support.test.AbstractFlywaySchemaIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.supportaccess.SupportAccessHeaders;
import com.mannschaft.app.supportaccess.SupportAccessStatus;
import com.mannschaft.app.supportaccess.entity.SupportAccessGrantEntity;
import com.mannschaft.app.supportaccess.repository.SupportAccessGrantRepository;
import com.mannschaft.app.supportaccess.web.SupportAccessDenied;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261012-2339 AC9a・AC9b: 閉鎖ゲートと代理閲覧（F10.9）の優先順位（試練。フィルタ有効・Flyway 実スキーマ）。
 *
 * <ul>
 *   <li>AC9a 前段の維持: 閉鎖キー＋{@link SupportAccessDenied} の PDF 出力（{@code TournamentEntryMemberController}。
 *       {@code SupportAccessPathPolicy} の EXPORT_LIKE で前段拒否）に有効な代理閲覧要求を送ると、閉鎖 OFF・ON の双方で
 *       403 SUPPORT_ACCESS_004、かつ MVC に到達しない（ハンドラ未選択）。現行でも green（現契約の固定）。</li>
 *   <li>AC9b MVC 内の優先順位: テスト専用の両注釈付き HandlerMethod（クラス閉鎖キー＋{@link SupportAccessDenied}、パスは
 *       EXPORT_LIKE に当たらない）を実コンテキストの {@link RequestMappingHandlerMapping} に一時登録し、実際の Interceptor の
 *       登録順序のまま、閉鎖 OFF → 403 FEATURE_GATE_001、閉鎖 ON → 403 SUPPORT_ACCESS_004。現行は Interceptor の
 *       SUPPORT_ACCESS_004 が Aspect より先に確定するため、閉鎖 OFF の側が red。本番 Filter は変えない。</li>
 * </ul>
 *
 * <p>構成キーは {@code SupportAccessHttpIT} と同じ（{@link AbstractFlywaySchemaIntegrationTest} を継承し、override を置かない）。
 * 試験用ハンドラは本番の {@link FeatureGateAspect} Bean を当てたプロキシで包み、本番 Controller と同じく二重防御の Aspect も通す。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractFlywaySchemaIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261012-2339 AC9 閉鎖ゲートと代理閲覧の優先順位")
class FeatureGateSupportAccessPriorityIT extends AbstractFlywaySchemaIntegrationTest {

    private static final String HEADER = SupportAccessHeaders.GRANT_ID;
    private static final String PDF_PATH =
            "/api/v1/organizations/1/tournaments/1/divisions/1/participants/1/entry-members/pdf";
    private static final String PROBE_PATH = "/api/v1/cmp2339-priority-probe/items";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private UserRepository users;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private SupportAccessGrantRepository grants;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private FeatureGateAspect featureGateAspect;
    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;
    @PersistenceContext private EntityManager em;

    private Long operatorId;
    private UUID grantId;

    /** 基底の Redis は素のモック。SupportAccessHttpIT と同じく ValueOperations のモックを返す（構成キーは増やさない）。 */
    @BeforeEach
    void stubRedisValueOperations() {
        @SuppressWarnings("unchecked")
        org.springframework.data.redis.core.ValueOperations<String, String> ops =
                org.mockito.Mockito.mock(org.springframework.data.redis.core.ValueOperations.class);
        org.mockito.Mockito.when(redisTemplate.opsForValue()).thenReturn(ops);
    }

    @BeforeEach
    void setUp() {
        operatorId = saveUser("CMP2339 運営").getId();
        Long targetId = saveUser("CMP2339 本人").getId();
        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                MembershipTestHelper.insertUserRole(em, operatorId, "SYSTEM_ADMIN", null, null));
        Instant now = Instant.now();
        grantId = grants.saveAndFlush(SupportAccessGrantEntity.builder()
                .operatorUserId(operatorId).targetUserId(targetId).status(SupportAccessStatus.APPROVED)
                .requestReason("CMP-261012-2339 閉鎖と代理閲覧の優先順位を確かめるため")
                .requestedAt(now.minus(Duration.ofHours(1))).requestExpiresAt(now.plus(Duration.ofHours(71)))
                .decidedAt(now.minus(Duration.ofMinutes(30))).expiresAt(now.plus(Duration.ofHours(23)))
                .activeSessionStartedAt(now.minus(Duration.ofMinutes(1))).guardianApprovalRequired(false).build()).getId();
    }

    private UserEntity saveUser(String displayName) {
        return users.saveAndFlush(UserEntity.builder().email(UUID.randomUUID() + "@cmp2339-support-access.invalid")
                .passwordHash(passwordEncoder.encode("Correct-Horse-9"))
                .lastName("山田").firstName("太郎").lastNameKana("ヤマダ").firstNameKana("タロウ")
                .birthDate("1990-01-22").displayName(displayName).isSearchable(false)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build());
    }

    private RequestPostProcessor operator() {
        return user(String.valueOf(operatorId)).roles("MEMBER", "SYSTEM_ADMIN");
    }

    // =====================================================================
    // AC9a 前段の維持（PDF 出力）
    // =====================================================================

    @Test
    @ExtendedScopeClosed
    @DisplayName("AC9a 閉鎖 OFF: 代理閲覧中の PDF 出力は前段の 403 SUPPORT_ACCESS_004 で、MVC に到達しない")
    void 閉鎖中のPDFは前段の004() throws Exception {
        MvcResult result = mvc.perform(get(PDF_PATH).with(operator()).header(HEADER, grantId.toString())).andReturn();

        assertThat(statusAndCode(result)).as(body(result)).isEqualTo("403 SUPPORT_ACCESS_004");
        assertThat(result.getHandler()).as("前段（SupportAccessFilter）で終わり、ハンドラは選ばれない").isNull();
    }

    @Test
    @DisplayName("AC9a 閉鎖 ON: 代理閲覧中の PDF 出力は前段の 403 SUPPORT_ACCESS_004 で、MVC に到達しない")
    void 閉鎖ONのPDFも前段の004() throws Exception {
        MvcResult result = mvc.perform(get(PDF_PATH).with(operator()).header(HEADER, grantId.toString())).andReturn();

        assertThat(statusAndCode(result)).as(body(result)).isEqualTo("403 SUPPORT_ACCESS_004");
        assertThat(result.getHandler()).as("前段（SupportAccessFilter）で終わり、ハンドラは選ばれない").isNull();
    }

    // =====================================================================
    // AC9b MVC 内の優先順位（テスト専用の両注釈付き HandlerMethod）
    // =====================================================================

    @Test
    @ExtendedScopeClosed
    @DisplayName("AC9b 閉鎖 OFF: 閉鎖キー＋@SupportAccessDenied のハンドラは、代理閲覧中でも閉鎖の 403 FEATURE_GATE_001 が先")
    void 閉鎖中は代理閲覧拒否より閉鎖403が先() throws Exception {
        PriorityProbeController target = new PriorityProbeController();
        MvcResult result = withProbe(target,
                () -> mvc.perform(get(PROBE_PATH).with(operator()).header(HEADER, grantId.toString())).andReturn());

        assertThat(statusAndCode(result)).as(body(result)).isEqualTo("403 FEATURE_GATE_001");
        assertThat(target.invocations.get()).as("本体は走らない").isZero();
    }

    @Test
    @DisplayName("AC9b 閉鎖 ON: 同じハンドラは代理閲覧中なら 403 SUPPORT_ACCESS_004（代理閲覧の拒否は従来どおり）")
    void 閉鎖ONなら代理閲覧拒否の004() throws Exception {
        PriorityProbeController target = new PriorityProbeController();
        MvcResult result = withProbe(target,
                () -> mvc.perform(get(PROBE_PATH).with(operator()).header(HEADER, grantId.toString())).andReturn());

        assertThat(statusAndCode(result)).as(body(result)).isEqualTo("403 SUPPORT_ACCESS_004");
        assertThat(target.invocations.get()).as("本体は走らない").isZero();
    }

    @Test
    @DisplayName("AC9b 前提: 閉鎖 ON・代理閲覧でない要求なら試験用ハンドラは 200（登録と前段の通過が正しい）")
    void 前提_代理閲覧でなければ200() throws Exception {
        PriorityProbeController target = new PriorityProbeController();
        MvcResult result = withProbe(target, () -> mvc.perform(get(PROBE_PATH).with(operator())).andReturn());

        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
        assertThat(target.invocations.get()).isEqualTo(1);
    }

    // =====================================================================
    // helper
    // =====================================================================

    private interface Call<T> {
        T run() throws Exception;
    }

    /** 試験用ハンドラを本番の FeatureGateAspect を当てたプロキシで包み、実コンテキストの Mapping に一時登録して呼ぶ。 */
    private <T> T withProbe(PriorityProbeController target, Call<T> call) throws Exception {
        AspectJProxyFactory factory = new AspectJProxyFactory(target);
        factory.setProxyTargetClass(true);
        factory.addAspect(featureGateAspect);
        Object proxy = factory.getProxy();
        RequestMappingInfo info = RequestMappingInfo.paths(PROBE_PATH).methods(RequestMethod.GET)
                .options(handlerMapping.getBuilderConfiguration()).build();
        handlerMapping.registerMapping(info, proxy, PriorityProbeController.class.getMethod("probe"));
        try {
            return call.run();
        } finally {
            handlerMapping.unregisterMapping(info);
        }
    }

    private String statusAndCode(MvcResult result) throws Exception {
        String raw = body(result);
        String code;
        if (raw.isBlank()) {
            code = "(本文なし)";
        } else {
            JsonNode node = objectMapper.readTree(raw).at("/error/code");
            code = node.isMissingNode() ? "(コードなし)" : node.asText();
        }
        return result.getResponse().getStatus() + " " + code;
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    /** テスト専用の両注釈付きハンドラ（クラス閉鎖キー＋代理閲覧拒否。パスは EXPORT_LIKE に当たらない）。 */
    @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
    @SupportAccessDenied
    public static class PriorityProbeController {
        final AtomicInteger invocations = new AtomicInteger();

        public ResponseEntity<String> probe() {
            invocations.incrementAndGet();
            return ResponseEntity.ok("probe");
        }
    }
}
