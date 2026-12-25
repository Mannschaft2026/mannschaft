package com.mannschaft.app.auth.service;

import com.mannschaft.app.admin.SystemOperationMode;
import com.mannschaft.app.admin.maintenance.MaintenanceModeFixture;
import com.mannschaft.app.auth.entity.WebAuthnCredentialEntity;
import com.mannschaft.app.auth.mfa.MfaItSupport;
import com.mannschaft.app.auth.repository.WebAuthnCredentialRepository;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * CMP-261224-2207 試練: ログアウト済みの運営者が入り直して復旧できること（AC-6）。
 *
 * <p>ログインから切替までを実際の API だけでつなぐ（トークンを試験側で作らない）。パスキーの実署名を作る
 * {@link PasskeyAssertionFixture} が本パッケージ限定のため、ここに置く。</p>
 */
@DisplayName("稼働モード: 運営者の入り直しと復旧（AC-6）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class MaintenanceModeRecoveryLoginIT extends MfaItSupport {

    private static final String MODE_API = "/api/v1/system-admin/maintenance-mode";
    private static final String LOCKED_API = "/api/v1/todos/my";

    @Autowired private ApplicationContext context;
    @Autowired private WebAuthnCredentialRepository credentials;
    @Autowired private TransactionTemplate transaction;
    @PersistenceContext private EntityManager em;
    @Value("${mannschaft.webauthn.rp-id:mannschaft.app}") private String rpId;
    @Value("${mannschaft.webauthn.origin:https://mannschaft.app}") private String origin;

    private final List<Long> operators = new ArrayList<>();
    private MaintenanceModeFixture mode;

    @BeforeEach
    void startNormal() {
        mode = new MaintenanceModeFixture(context);
        mode.enter(SystemOperationMode.NORMAL);
    }

    @AfterEach
    void restoreNormal() {
        mode.restoreNormal();
        for (Long id : operators) {
            jdbcTemplate.update("DELETE FROM webauthn_credentials WHERE user_id = ?", id);
            jdbcTemplate.update("DELETE FROM user_roles WHERE user_id = ?", id);
            jdbcTemplate.update("DELETE FROM audit_logs WHERE user_id = ?", id);
        }
        operators.clear();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = SystemOperationMode.class, names = {"READ_ONLY", "MAINTENANCE"})
    @DisplayName("AC-6: 両モードで、パスワード＋2FA で入り直して通常へ戻せる")
    void AC6_パスワードと2FAで復旧できる(SystemOperationMode target) throws Exception {
        MfaUser operator = createTotpUser();
        makeOperator(operator.userId());
        enterAndProve(target);

        String mfaSession = loginForMfaSession(operator);
        MvcResult validated = validate(mfaSession, "TOTP", currentTotp(operator.totpSecret()));

        assertThat(validated.getResponse().getStatus()).as("2FA: %s", body(validated)).isEqualTo(200);
        recoverWith(json(validated).path("data").path("accessToken").asText());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = SystemOperationMode.class, names = {"READ_ONLY", "MAINTENANCE"})
    @DisplayName("AC-6: 両モードで、パスキーで入り直して通常へ戻せる")
    void AC6_パスキーで復旧できる(SystemOperationMode target) throws Exception {
        long operatorId = createPlainUser();
        makeOperator(operatorId);
        PasskeyAssertionFixture authenticator = new PasskeyAssertionFixture();
        credentials.save(WebAuthnCredentialEntity.builder().userId(operatorId)
                .credentialId(authenticator.credentialId()).publicKey(authenticator.publicKey()).signCount(0L)
                .deviceName("試験用認証器").build());
        enterAndProve(target);

        String email = userRepository.findById(operatorId).orElseThrow().getEmail();
        MvcResult begun = mockMvc.perform(request(HttpMethod.POST, "/api/v1/auth/webauthn/login/begin")
                .param("email", email)).andReturn();
        assertThat(begun.getResponse().getStatus()).as("開始: %s", body(begun)).isEqualTo(200);
        String challenge = json(begun).path("data").path("challenge").asText();
        MvcResult completed = send(HttpMethod.POST, "/api/v1/auth/webauthn/login/complete", null,
                objectMapper.writeValueAsString(authenticator.assertion(challenge, origin, rpId, 5, 1, 1)));

        assertThat(completed.getResponse().getStatus()).as("完了: %s", body(completed)).isEqualTo(200);
        recoverWith(json(completed).path("data").path("accessToken").asText());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = SystemOperationMode.class, names = {"READ_ONLY", "MAINTENANCE"})
    @DisplayName("AC-6: 両モードで、メールの2FA コード送信・トークン更新・ログアウトも遮断されない")
    void AC6_入り直しに使う他の入口も通る(SystemOperationMode target) throws Exception {
        MfaUser operator = createEmailUser();
        makeOperator(operator.userId());
        enterAndProve(target);

        String mfaSession = loginForMfaSession(operator);
        MvcResult sent = send(HttpMethod.POST, "/api/v1/auth/2fa/email/send", null,
                "{\"mfaSessionToken\":\"" + mfaSession + "\"}");
        assertThat(sent.getResponse().getStatus()).as("コード送信: %s", body(sent)).isBetween(200, 299);
        for (String path : List.of("/api/v1/auth/refresh", "/api/v1/auth/logout")) {
            assertThat(send(HttpMethod.POST, path, null, "{}").getResponse().getStatus())
                    .as("%s は従来の応答のまま", path).isNotEqualTo(503);
        }
    }

    private void makeOperator(long userId) {
        operators.add(userId);
        transaction.executeWithoutResult(tx -> {
            RoleSeedSupport.ensureCanonical(em, "SYSTEM_ADMIN");
            MembershipTestHelper.insertUserRole(em, userId, "SYSTEM_ADMIN", null, null);
        });
    }

    /** 前提: モードが実際に効いている（効いていなければログインできても復旧の検査にならない）。 */
    private void enterAndProve(SystemOperationMode target) throws Exception {
        mode.enter(target);
        assertThat(send(HttpMethod.POST, "/api/v1/todos", null, "{\"title\":\"x\"}").getResponse().getStatus())
                .as("前提: %s が効いている", target).isEqualTo(503);
    }

    private void recoverWith(String accessToken) throws Exception {
        assertThat(accessToken).as("ログインで得たアクセストークン").isNotBlank();
        // 画面は、運営者かどうかをこの応答だけから知る。止めると、入り直しても切替の画面へ進めない。
        MvcResult me = send(HttpMethod.GET, "/api/v1/users/me", accessToken, null);
        assertThat(me.getResponse().getStatus()).as("GET /users/me: %s", body(me)).isEqualTo(200);
        assertThat(json(me).path("data").path("systemRole").asText()).isEqualTo("SYSTEM_ADMIN");
        MvcResult recovered = send(HttpMethod.PUT, MODE_API, accessToken, "{\"mode\":\"NORMAL\"}");
        assertThat(recovered.getResponse().getStatus()).as("PUT NORMAL: %s", body(recovered)).isEqualTo(200);
        assertThat(mode.modeInDb()).isEqualTo("NORMAL");
        assertThat(send(HttpMethod.GET, LOCKED_API, accessToken, null).getResponse().getStatus())
                .as("復旧後の業務 API").isEqualTo(200);
    }

    private MvcResult send(HttpMethod method, String path, String token, String json) throws Exception {
        var builder = request(method, path).servletPath(path).header(HttpHeaders.USER_AGENT, USER_AGENT);
        if (token != null) {
            builder.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        }
        if (json != null) {
            builder.contentType(MediaType.APPLICATION_JSON).content(json);
        }
        return mockMvc.perform(builder).andReturn();
    }
}
