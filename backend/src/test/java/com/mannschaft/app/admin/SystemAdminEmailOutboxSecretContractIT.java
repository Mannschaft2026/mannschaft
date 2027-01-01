package com.mannschaft.app.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.mail.outbox.EmailOutboxRequest;
import com.mannschaft.app.mail.outbox.EmailOutboxService;
import com.mannschaft.app.mail.outbox.EmailTemplateKind;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261230-1648 試練: SYSTEM_ADMIN 向けメール受け箱 API（{@code /api/v1/system-admin/email-outbox}）が
 * メール本文の秘密（再設定 URL・OTP・回復 URL・ZIP パスワード等）と宛先の平文を返さないこと。
 *
 * <h2>受け入れ条件</h2>
 * <ul>
 *   <li>AC-1: 詳細の応答 JSON に payload の値が一切含まれない（{@link EmailTemplateKind} の全値で検査）</li>
 *   <li>AC-2: 一覧の応答 JSON にも payload の値が含まれない</li>
 *   <li>AC-3: 詳細は {@code maskedToAddress}（先頭最大2文字＋***@ドメイン）を返し、宛先全体を返さない</li>
 *   <li>AC-4: payload が NULL の行の詳細は 200 で {@code payloadState=PURGED}、ある行は {@code PRESENT}</li>
 *   <li>AC-6: cancel API で payload_json が NULL になる</li>
 *   <li>AC-8（後半）: payload が NULL の DEAD_LETTER 行の retry API は 409 で、行は DEAD_LETTER のまま</li>
 *   <li>ALIC-1: 一覧は {@code toAddress}（完全一致。正規化は enqueue と同じ）で絞り込め、応答に平文を返さない</li>
 *   <li>ALIC-3: 一覧の各行は {@code payloadState}（PRESENT / PURGED）を返す</li>
 * </ul>
 *
 * <h2>起動方式（TEST_CONVENTION §3.1.2）</h2>
 * <p>基底の MOCK 設定を継承し、実 Controller・実 Security フィルタ・実 MySQL を通す。SYSTEM_ADMIN は
 * {@code SecurityConfig} のパス単位認可（{@code hasRole("SYSTEM_ADMIN")}）を {@code @WithMockUser} の権限で満たす。
 * 行は実 {@link EmailOutboxService#enqueue} で作り（暗号化も実物）、テスト全体を {@code @Transactional} で包まず
 * 自分の {@code source_domain} の行だけ後始末する。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261230-1648 メール受け箱の管理 API は秘密と宛先の平文を返さない")
class SystemAdminEmailOutboxSecretContractIT extends AbstractMySqlIntegrationTest {

    private static final String BASE = "/api/v1/system-admin/email-outbox";
    private static final String SENTINEL_PREFIX = "SENTINEL-SECRET-";

    /** payload に入りうる秘密のキー（本文・件名・各種 URL・コード・パスワード等）。 */
    private static final String[] SECRET_KEYS = {
            "body", "subject", "verifyUrl", "resetUrl", "code", "displayName",
            "recoveryUrl", "confirmUrl", "zipPassword", "token"};

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private EmailOutboxService emailOutboxService;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    /** このテストの行だけを識別・後始末する送信元ドメイン（VARCHAR(32) に収める）。 */
    private String sourceDomain;

    @BeforeEach
    void setUp() {
        sourceDomain = "t1648-" + UUID.randomUUID().toString().substring(0, 8);
    }

    @AfterEach
    void cleanup() {
        jdbcTemplate.update("DELETE FROM email_outbox WHERE source_domain = ?", sourceDomain);
    }

    // ═════════════════════════════════════════════════════════════
    // AC-1 詳細に payload の値が出ない（全テンプレート種別）
    // ═════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "AC-1 {0}")
    @EnumSource(EmailTemplateKind.class)
    @WithMockUser(username = "1", roles = "SYSTEM_ADMIN")
    @DisplayName("AC-1 詳細の応答に payload の全キーの値（目印）が含まれない")
    void 詳細にpayloadの値が出ない(EmailTemplateKind kind) throws Exception {
        UUID id = enqueue(kind, "ac1-" + kind.name().toLowerCase() + "@example.com", sentinelPayload(kind));

        String body = mockMvc.perform(get(BASE + "/" + id))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(body).as("AC-1 詳細に payload の値が出ない（" + kind + "）")
                .doesNotContain(SENTINEL_PREFIX);
        JsonNode data = objectMapper.readTree(body).path("data");
        assertThat(data.has("payloadVars")).as("AC-1 payloadVars は返さない").isFalse();
        assertThat(data.path("payloadState").asText()).as("AC-1 payload があれば PRESENT").isEqualTo("PRESENT");
    }

    // ═════════════════════════════════════════════════════════════
    // AC-2 一覧にも出ない
    // ═════════════════════════════════════════════════════════════

    @Test
    @WithMockUser(username = "1", roles = "SYSTEM_ADMIN")
    @DisplayName("AC-2 一覧の応答に payload の値（目印）が含まれない")
    void 一覧にpayloadの値が出ない() throws Exception {
        for (EmailTemplateKind kind : EmailTemplateKind.values()) {
            enqueue(kind, "ac2-" + kind.name().toLowerCase() + "@example.com", sentinelPayload(kind));
        }

        String body = mockMvc.perform(get(BASE).param("sourceDomain", sourceDomain).param("size", "100"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        JsonNode content = objectMapper.readTree(body).path("data").path("content");
        assertThat(content.size()).as("AC-2 自分の行が一覧に出ている（空で通る偽 green を防ぐ）")
                .isEqualTo(EmailTemplateKind.values().length);
        assertThat(body).as("AC-2 一覧に payload の値が出ない").doesNotContain(SENTINEL_PREFIX);
        assertThat(body).as("AC-2 一覧に宛先の平文が出ない").doesNotContain("@example.com");
    }

    // ═════════════════════════════════════════════════════════════
    // AC-3 詳細はマスク済み宛先だけを返す
    // ═════════════════════════════════════════════════════════════

    @Test
    @WithMockUser(username = "1", roles = "SYSTEM_ADMIN")
    @DisplayName("AC-3 詳細は maskedToAddress を返し、宛先全体の文字列を含まない")
    void 詳細はマスク済み宛先だけ() throws Exception {
        String address = "taroplainaddr@example.com";
        UUID id = enqueue(EmailTemplateKind.PASSWORD_RESET, address, sentinelPayload(EmailTemplateKind.PASSWORD_RESET));

        String body = mockMvc.perform(get(BASE + "/" + id))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        JsonNode data = objectMapper.readTree(body).path("data");
        assertThat(data.path("maskedToAddress").asText()).as("AC-3 マスク済み宛先").isEqualTo("ta***@example.com");
        assertThat(data.has("toAddress")).as("AC-3 toAddress は返さない").isFalse();
        assertThat(body).as("AC-3 宛先全体・ローカル部全体を含まない")
                .doesNotContain(address)
                .doesNotContain("taroplainaddr");
    }

    // ═════════════════════════════════════════════════════════════
    // AC-4 payload の有無は状態だけで示す
    // ═════════════════════════════════════════════════════════════

    @Test
    @WithMockUser(username = "1", roles = "SYSTEM_ADMIN")
    @DisplayName("AC-4 payload が NULL の行の詳細は 200 で payloadState=PURGED、ある行は PRESENT")
    void payloadの有無は状態で示す() throws Exception {
        UUID present = enqueue(EmailTemplateKind.VERIFICATION, "ac4-present@example.com",
                sentinelPayload(EmailTemplateKind.VERIFICATION));
        UUID purged = enqueue(EmailTemplateKind.VERIFICATION, "ac4-purged@example.com",
                sentinelPayload(EmailTemplateKind.VERIFICATION));
        jdbcTemplate.update("UPDATE email_outbox SET payload_json = NULL, status = 'SENT' WHERE id = ?",
                uuidBytes(purged));

        JsonNode presentData = detail(present);
        JsonNode purgedData = detail(purged);

        assertThat(presentData.path("payloadState").asText()).as("AC-4 payload あり").isEqualTo("PRESENT");
        assertThat(purgedData.path("payloadState").asText()).as("AC-4 payload NULL").isEqualTo("PURGED");
    }

    // ═════════════════════════════════════════════════════════════
    // AC-6 cancel で payload を消す
    // ═════════════════════════════════════════════════════════════

    @Test
    @WithMockUser(username = "1", roles = "SYSTEM_ADMIN")
    @DisplayName("AC-6 cancel API で行が CANCELLED になり payload_json が NULL になる")
    void cancelでpayloadを消す() throws Exception {
        UUID id = enqueue(EmailTemplateKind.GDPR_EXPORT_READY, "ac6-cancel@example.com",
                sentinelPayload(EmailTemplateKind.GDPR_EXPORT_READY));
        assertThat(payloadIsNull(id)).as("前提: enqueue 直後は payload あり").isFalse();

        mockMvc.perform(post(BASE + "/" + id + "/cancel")).andExpect(status().isNoContent());

        assertThat(statusOf(id)).as("AC-6 CANCELLED").isEqualTo("CANCELLED");
        assertThat(payloadIsNull(id)).as("AC-6 cancel で payload_json が NULL").isTrue();
    }

    // ═════════════════════════════════════════════════════════════
    // AC-8（後半） payload を失った DEAD_LETTER は再送できない
    // ═════════════════════════════════════════════════════════════

    @Test
    @WithMockUser(username = "1", roles = "SYSTEM_ADMIN")
    @DisplayName("AC-8 payload が NULL の DEAD_LETTER 行の retry は 409 で、行は DEAD_LETTER のまま")
    void payloadなしのDEAD_LETTERはretryできない() throws Exception {
        UUID id = enqueue(EmailTemplateKind.PASSWORD_RESET, "ac8-retry@example.com",
                sentinelPayload(EmailTemplateKind.PASSWORD_RESET));
        jdbcTemplate.update("UPDATE email_outbox SET payload_json = NULL, status = 'DEAD_LETTER' WHERE id = ?",
                uuidBytes(id));

        String body = mockMvc.perform(post(BASE + "/" + id + "/retry"))
                .andExpect(status().isConflict())
                .andReturn().getResponse().getContentAsString();

        assertThat(objectMapper.readTree(body).path("error").path("code").asText())
                .as("AC-8 FE が理由を出し分ける error.code").isEqualTo("EMAIL_OUTBOX_PAYLOAD_PURGED");

        assertThat(statusOf(id)).as("AC-8 PENDING に戻さない（送れない行を再キューしない）").isEqualTo("DEAD_LETTER");
    }

    // ═════════════════════════════════════════════════════════════
    // ALIC-1 宛先の完全一致で絞り込める
    // ═════════════════════════════════════════════════════════════

    @Test
    @WithMockUser(username = "1", roles = "SYSTEM_ADMIN")
    @DisplayName("ALIC-1 toAddress で絞るとその宛先の行だけが返る（前後空白は除く・大小文字は enqueue と同じく区別・該当なしは0件で200）")
    void 宛先の完全一致で絞り込める() throws Exception {
        String address = "Alic1.Target@example.com";
        UUID target = enqueue(EmailTemplateKind.VERIFICATION, address,
                sentinelPayload(EmailTemplateKind.VERIFICATION));
        enqueue(EmailTemplateKind.VERIFICATION, "alic1.other@example.com",
                sentinelPayload(EmailTemplateKind.VERIFICATION));

        for (String query : new String[] {address, "  " + address + " "}) {
            String body = list(query);
            JsonNode content = objectMapper.readTree(body).path("data").path("content");
            assertThat(content.size()).as("ALIC-1 宛先の行だけ: [" + query + "]").isEqualTo(1);
            assertThat(content.get(0).path("id").asText()).isEqualTo(target.toString());
            assertThat(body).as("ALIC-1 応答に宛先の平文を返さない").doesNotContain("@example.com");
        }
        for (String query : new String[] {"alic1.target@example.com", "nobody@example.com", "Alic1"}) {
            assertThat(objectMapper.readTree(list(query)).path("data").path("content").size())
                    .as("ALIC-1 完全一致しない宛先は0件: " + query).isZero();
        }
    }

    // ═════════════════════════════════════════════════════════════
    // ALIC-3 一覧の行が payload の状態を返す
    // ═════════════════════════════════════════════════════════════

    @Test
    @WithMockUser(username = "1", roles = "SYSTEM_ADMIN")
    @DisplayName("ALIC-3 一覧の行は payload があれば PRESENT、NULL なら PURGED を返す")
    void 一覧の行はpayloadStateを返す() throws Exception {
        UUID present = enqueue(EmailTemplateKind.VERIFICATION, "alic3-present@example.com",
                sentinelPayload(EmailTemplateKind.VERIFICATION));
        UUID purged = enqueue(EmailTemplateKind.VERIFICATION, "alic3-purged@example.com",
                sentinelPayload(EmailTemplateKind.VERIFICATION));
        jdbcTemplate.update("UPDATE email_outbox SET payload_json = NULL, status = 'DEAD_LETTER' WHERE id = ?",
                uuidBytes(purged));

        String body = mockMvc.perform(get(BASE).param("sourceDomain", sourceDomain))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        Map<String, String> states = new LinkedHashMap<>();
        for (JsonNode row : objectMapper.readTree(body).path("data").path("content")) {
            states.put(row.path("id").asText(), row.path("payloadState").asText());
        }
        assertThat(states).containsEntry(present.toString(), "PRESENT").containsEntry(purged.toString(), "PURGED");
    }

    // ── helpers ────────────────────────────────────────────────

    private String list(String toAddress) throws Exception {
        return mockMvc.perform(get(BASE).param("sourceDomain", sourceDomain).param("toAddress", toAddress))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private JsonNode detail(UUID id) throws Exception {
        String body = mockMvc.perform(get(BASE + "/" + id))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body).path("data");
    }

    /** 全キーに目印 {@code SENTINEL-SECRET-<kind>-<key>} を入れた payload。 */
    static Map<String, String> sentinelPayload(EmailTemplateKind kind) {
        Map<String, String> vars = new LinkedHashMap<>();
        for (String key : SECRET_KEYS) {
            String mark = SENTINEL_PREFIX + kind.name() + "-" + key;
            vars.put(key, "body".equals(key) ? "<p>" + mark + " https://example.com/r/" + mark + "</p>" : mark);
        }
        return vars;
    }

    private UUID enqueue(EmailTemplateKind kind, String to, Map<String, String> payload) {
        return emailOutboxService.enqueue(new EmailOutboxRequest(
                kind.name(), "ja", to, payload, sourceDomain,
                "ev-" + UUID.randomUUID(), null, null, null));
    }

    private String statusOf(UUID id) {
        return jdbcTemplate.queryForObject("SELECT status FROM email_outbox WHERE id = ?", String.class, uuidBytes(id));
    }

    private boolean payloadIsNull(UUID id) {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM email_outbox WHERE id = ? AND payload_json IS NULL", Integer.class, uuidBytes(id));
        return n != null && n == 1;
    }

    private static byte[] uuidBytes(UUID id) {
        ByteBuffer bb = ByteBuffer.allocate(16);
        bb.putLong(id.getMostSignificantBits());
        bb.putLong(id.getLeastSignificantBits());
        return bb.array();
    }
}
