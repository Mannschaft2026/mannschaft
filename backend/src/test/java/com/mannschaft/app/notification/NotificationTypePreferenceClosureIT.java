package com.mannschaft.app.notification;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.notification.entity.NotificationTypePreferenceEntity;
import com.mannschaft.app.notification.repository.NotificationTypePreferenceRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * 通知種別設定の閉鎖の実 API 試験（陣 A4-7 T2・S4・AC-6。先行リリース 戦役 CMP-261201-2347）。
 *
 * <p>閉鎖中は範囲外の種別を GET から外し、PUT に 1 件でも混ざれば 403 で全体を拒否する。表示版の不一致は 409。
 * 保存値は変えない。対象は常に認証主体自身の行だけ。</p>
 */
@AutoConfigureMockMvc
@Transactional
@DisplayName("通知種別設定の閉鎖（A4-7 T2 / S4）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class NotificationTypePreferenceClosureIT extends AbstractMySqlIntegrationTest {

    private static final String PATH = "/api/v1/notification-type-preferences";
    private static final String HEADER = "X-Extended-Scope-View";
    private static final long ME = 926_122_001L;
    private static final long OTHER = 926_122_002L;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private NotificationTypePreferenceRepository typePreferences;
    @PersistenceContext private EntityManager em;

    @BeforeEach
    void setUp() {
        MembershipTestHelper.insertActiveUser(em, ME);
        MembershipTestHelper.insertActiveUser(em, OTHER);
        save(ME, "CHAT_DM", true);
        save(ME, "RESERVATION_CONFIRMED", false);
        save(OTHER, "CHAT_DM", true);
        save(OTHER, "RESERVATION_CONFIRMED", true);
        em.flush();
        em.clear();
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("閉鎖中の GET は範囲外が 0 件で、範囲内は全件返る")
    void 閉鎖中のGETは範囲外を返さない() throws Exception {
        MvcResult result = mockMvc.perform(get(PATH).with(user(String.valueOf(ME)))).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(result.getResponse().getHeader(HEADER)).isEqualTo("CLOSED");
        List<String> types = types(result);
        assertThat(types).containsExactlyInAnyOrderElementsOf(java.util.Arrays.stream(NotificationType.values())
                .filter(t -> !t.name().startsWith("RESERVATION_") && !t.name().startsWith("BETA_PERK_")
                        && !t.name().startsWith("RECRUITMENT_") && !t.name().startsWith("WEBHOOK_")
                        && !t.name().startsWith("INCIDENT_"))
                .map(Enum::name).toList());
        assertThat(types).contains("MODULE_AVAILABLE", "SAFETY_CHECK");
    }

    @Test
    @DisplayName("開放中の GET は全種別を返し、保存値も出る（回帰）")
    void 開放中のGETは全種別() throws Exception {
        MvcResult result = mockMvc.perform(get(PATH).with(user(String.valueOf(ME)))).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(result.getResponse().getHeader(HEADER)).isEqualTo("OPEN");
        assertThat(types(result)).hasSize(NotificationType.values().length);
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("閉鎖中: 範囲内だけの PUT は 200。範囲外の保存値と他人の行は変わらない")
    void 閉鎖中の範囲内だけの更新は通る() throws Exception {
        Map<String, Boolean> others = rows(OTHER);

        MvcResult result = mockMvc.perform(putBody(ME, entry("CHAT_DM", false))).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        em.flush();
        em.clear();
        assertThat(rows(ME)).containsEntry("CHAT_DM", false).containsEntry("RESERVATION_CONFIRMED", false).hasSize(2);
        assertThat(rows(OTHER)).isEqualTo(others);
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("閉鎖中: 範囲外が 1 件でも混ざれば 403 FEATURE_GATE_001 で、範囲内も含めて更新 0")
    void 範囲外の混在は全体を拒否() throws Exception {
        assertRejected(putBody(ME, entry("CHAT_DM", false), entry("RESERVATION_CONFIRMED", true)),
                403, "FEATURE_GATE_001");
        assertRejected(putBody(ME, entry("CHAT_DM", false), entry("BETA_PERK_GRANTED", false)),
                403, "FEATURE_GATE_001");
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("閉鎖中: ロックされた範囲外種別（URGENT）も、スキップせず 403")
    void ロックされた範囲外種別も拒否() throws Exception {
        assertThat(NotificationType.RECRUITMENT_PENALTY_APPLIED.isLocked()).isTrue();
        assertRejected(putBody(ME, entry("CHAT_DM", false), entry("RECRUITMENT_PENALTY_APPLIED", false)),
                403, "FEATURE_GATE_001");
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("閉鎖中: 表示版が一致し範囲外を含めば 403、範囲内だけなら 200")
    void 表示版が一致する場合() throws Exception {
        assertRejected(putBody(ME, entry("RESERVATION_CONFIRMED", true)).header(HEADER, "CLOSED"),
                403, "FEATURE_GATE_001");

        MvcResult ok = mockMvc.perform(putBody(ME, entry("CHAT_DM", false)).header(HEADER, "CLOSED")).andReturn();
        assertThat(ok.getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("閉鎖中: 開放中の表示版を送ると、範囲外の有無に関係なく 409 で更新 0")
    void 閉鎖中の表示版の不一致() throws Exception {
        assertRejected(putBody(ME, entry("CHAT_DM", false)).header(HEADER, "OPEN"), 409, "FEATURE_GATE_002");
        assertRejected(putBody(ME, entry("RESERVATION_CONFIRMED", true)).header(HEADER, "OPEN"),
                409, "FEATURE_GATE_002");
    }

    @Test
    @DisplayName("開放中: 閉鎖中の表示版を送ると 409。開放中の版なら範囲外も更新できる")
    void 開放中の表示版() throws Exception {
        assertRejected(putBody(ME, entry("CHAT_DM", false)).header(HEADER, "CLOSED"), 409, "FEATURE_GATE_002");

        MvcResult ok = mockMvc.perform(putBody(ME, entry("RESERVATION_CONFIRMED", true)).header(HEADER, "OPEN"))
                .andReturn();
        assertThat(ok.getResponse().getStatus()).isEqualTo(200);
        em.flush();
        em.clear();
        assertThat(rows(ME)).containsEntry("RESERVATION_CONFIRMED", true);
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("表示版の値が不正なら 400 FEATURE_GATE_003 で更新 0")
    void 表示版の不正値() throws Exception {
        assertRejected(putBody(ME, entry("CHAT_DM", false)).header(HEADER, "closed"), 400, "FEATURE_GATE_003");
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("構造の誤り（400）は、表示版の不一致・範囲外の混在より先")
    void 構造の検査が先() throws Exception {
        Map<String, Object> missing = new LinkedHashMap<>();
        missing.put("notificationType", "CHAT_DM");
        missing.put("channelOverride", false);
        assertRejected(putBody(ME, missing, entry("RESERVATION_CONFIRMED", true)).header(HEADER, "OPEN"),
                400, "NOTIFICATION_009");
        assertRejected(putBody(ME, entry("NO_SUCH_TYPE", true), entry("RESERVATION_CONFIRMED", true)),
                400, "NOTIFICATION_009");
        // Bean Validation（空配列）
        assertRejected(putBody(ME).header(HEADER, "OPEN"), 400, "COMMON_001");
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("未認証は閉鎖より先に 401 で、更新 0")
    void 未認証は401() throws Exception {
        Map<String, Boolean> before = rows(ME);
        MvcResult result = mockMvc.perform(put(PATH).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(
                        Map.of("preferences", List.of(entry("RESERVATION_CONFIRMED", true))))))
                .andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(401);
        assertThat(rows(ME)).isEqualTo(before);
    }

    private void assertRejected(MockHttpServletRequestBuilder request, int status, String code) throws Exception {
        Map<String, Boolean> mine = rows(ME);
        Map<String, Boolean> others = rows(OTHER);

        MvcResult result = mockMvc.perform(request).andReturn();

        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as(body).isEqualTo(status);
        assertThat(objectMapper.readTree(body).path("error").path("code").asText()).isEqualTo(code);
        em.flush();
        em.clear();
        assertThat(rows(ME)).isEqualTo(mine);
        assertThat(rows(OTHER)).isEqualTo(others);
    }

    private MockHttpServletRequestBuilder putBody(long userId, Object... entries) throws Exception {
        return put(PATH).with(user(String.valueOf(userId))).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("preferences", List.of(entries))));
    }

    private Map<String, Object> entry(String type, boolean enabled) {
        return Map.of("notificationType", type, "channelOverride", false, "isEnabled", enabled);
    }

    private List<String> types(MvcResult result) throws Exception {
        List<String> types = new ArrayList<>();
        for (JsonNode node : objectMapper.readTree(result.getResponse().getContentAsString()).path("data")) {
            types.add(node.path("notificationType").asText());
        }
        return types;
    }

    private Map<String, Boolean> rows(long userId) {
        return typePreferences.findByUserId(userId).stream().collect(Collectors.toMap(
                NotificationTypePreferenceEntity::getNotificationType,
                NotificationTypePreferenceEntity::getIsEnabled));
    }

    private void save(long userId, String type, boolean enabled) {
        typePreferences.save(NotificationTypePreferenceEntity.builder()
                .userId(userId).notificationType(type).isEnabled(enabled)
                .channelOverride(false).inAppEnabled(true).pushEnabled(true).build());
    }
}
