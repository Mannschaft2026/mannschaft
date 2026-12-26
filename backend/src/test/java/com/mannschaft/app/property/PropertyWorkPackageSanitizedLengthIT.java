package com.mannschaft.app.property;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.security.HtmlSanitizer;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * 物件履歴パッケージの手動作成・更新で、サニタイズ後の文字列が DB の列の上限を超える場合の契約（F09.13 §6.6）。
 *
 * <p>更新の書き込みはコミット時に流れるため、テスト側ではトランザクションを張らず、実際にコミットさせて確かめる。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("物件履歴パッケージ: サニタイズ後の長さと列の上限")
class PropertyWorkPackageSanitizedLengthIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private PlatformTransactionManager txManager;

    @PersistenceContext
    private EntityManager em;

    private TransactionTemplate tx;
    private Long userId;
    private Long teamId;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(txManager);
        tx.executeWithoutResult(s -> {
            em.createNativeQuery("INSERT INTO roles (name, display_name, priority, is_system, created_at, updated_at) "
                    + "SELECT 'ADMIN', '管理者', 2, 1, NOW(), NOW() FROM DUAL "
                    + "WHERE NOT EXISTS (SELECT 1 FROM roles WHERE name = 'ADMIN')").executeUpdate();
            userId = insertUser("pwp-len-" + System.nanoTime() + "@example.com");
            teamId = insertTeam();
            MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, userId, "ADMIN", teamId, null);
        });
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
        tx.executeWithoutResult(s -> {
            delete("DELETE FROM timeline_posts WHERE user_id = :id", userId);
            delete("DELETE FROM audit_logs WHERE team_id = :id", teamId);
            delete("DELETE FROM property_work_packages WHERE scope_id = :id AND scope_type = 'TEAM'", teamId);
            delete("DELETE FROM user_roles WHERE user_id = :id", userId);
            delete("DELETE FROM memberships WHERE user_id = :id", userId);
            delete("DELETE FROM teams WHERE id = :id", teamId);
            delete("DELETE FROM users WHERE id = :id", userId);
        });
    }

    /** 入力の上限（200 / 10,000 / 5,000 文字）は守っているが、サニタイズ後に列の上限を超える値。 */
    static Stream<Arguments> overflowing() {
        return Stream.of(
                Arguments.of("title 196字＋&", "title", "あ".repeat(196) + "&"),
                Arguments.of("title & 200字", "title", "&".repeat(200)),
                Arguments.of("description <a> の繰り返し", "description", fill("<a>", 10_000)),
                Arguments.of("description 閉じない装飾タグ＋段落", "description",
                        "<p><b><i><u><em><strong>" + fill("<p>x", 9_900)),
                Arguments.of("incidentNarrative 閉じない装飾タグ＋段落", "incidentNarrative",
                        "<p><b><i><u><em><strong>" + fill("<p>x", 4_900)));
    }

    /** 入力の上限いっぱいで、サニタイズ後も列に収まる値。 */
    static Stream<Arguments> fitting() {
        return Stream.of(
                Arguments.of("title 195字＋&（ちょうど 200字）", "title", "あ".repeat(195) + "&"),
                Arguments.of("description 日本語 10,000字", "description", "あ".repeat(10_000)),
                Arguments.of("description & 10,000字", "description", "&".repeat(10_000)),
                Arguments.of("description NBSP 10,000字", "description", "\u00a0".repeat(10_000)),
                Arguments.of("incidentNarrative & 5,000字", "incidentNarrative", "&".repeat(5_000)),
                Arguments.of("incidentNarrative <a> の繰り返し", "incidentNarrative", fill("<a>", 5_000)));
    }

    @ParameterizedTest(name = "作成: {0}")
    @MethodSource("overflowing")
    void 作成で上限を超えたら入力エラーにして保存しない(String label, String field, String value) throws Exception {
        assertInputError(create(field, value), field, value);
        List<?> packageIds = tx.execute(s -> em.createNativeQuery(
                        "SELECT id FROM property_work_packages WHERE scope_type = 'TEAM' AND scope_id = :id")
                .setParameter("id", teamId).getResultList());
        assertThat(packageIds).isEmpty();
    }

    @ParameterizedTest(name = "更新: {0}")
    @MethodSource("overflowing")
    void 更新で上限を超えたら入力エラーにして元の値を残す(String label, String field, String value) throws Exception {
        Long id = createdId(create("title", "元のタイトル"));
        Object before = stored(id, field);

        assertInputError(update(id, field, value), field, value);

        assertThat(stored(id, field)).isEqualTo(before);
    }

    @ParameterizedTest(name = "作成・更新: {0}")
    @MethodSource("fitting")
    void 上限に収まる値は欠けずに保存する(String label, String field, String value) throws Exception {
        MockHttpServletResponse created = create(field, value);
        assertThat(created.getStatus()).isEqualTo(201);
        Long id = createdId(created);
        assertThat(stored(id, field)).isEqualTo(sanitized(field, value));

        assertThat(update(id, field, value).getStatus()).isEqualTo(200);
        assertThat(stored(id, field)).isEqualTo(sanitized(field, value));
    }

    private void assertInputError(MockHttpServletResponse response, String field, String value) throws Exception {
        assertThat(response.getStatus()).as(sizes(field, value)).isEqualTo(400);
        assertThat(objectMapper.readTree(response.getContentAsString(StandardCharsets.UTF_8))
                .at("/error/code").asText()).isEqualTo("PROPERTY_004");
    }

    /** 失敗時に、入力とサニタイズ後の大きさを示す。 */
    private static String sizes(String field, String value) {
        String s = sanitized(field, value);
        return "%s: 入力 %d 文字 → サニタイズ後 %d 文字 / %d バイト".formatted(field, value.length(),
                s.codePointCount(0, s.length()), s.getBytes(StandardCharsets.UTF_8).length);
    }

    private static String fill(String unit, int maxLength) {
        return unit.repeat(maxLength / unit.length());
    }

    private static String sanitized(String field, String value) {
        return "title".equals(field) ? HtmlSanitizer.sanitizePlainText(value) : HtmlSanitizer.sanitizeBasic(value);
    }

    private MockHttpServletResponse create(String field, String value) throws Exception {
        return mockMvc.perform(post("/api/v1/teams/{scopeId}/property-history", teamId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(field, value))).andReturn().getResponse();
    }

    private MockHttpServletResponse update(Long id, String field, String value) throws Exception {
        return mockMvc.perform(put("/api/v1/teams/{scopeId}/property-history/{id}", teamId, id)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(field, value))).andReturn().getResponse();
    }

    private Long createdId(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).isEqualTo(201);
        return objectMapper.readTree(response.getContentAsString(StandardCharsets.UTF_8))
                .at("/data/id").asLong();
    }

    private String body(String field, String value) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("workType", "RENOVATION");
        body.put("title", "外壁塗装");
        body.put("isDisclosable", true);
        body.put("visibility", "MEMBERS_MASKED");
        body.put("version", 0);
        body.put(field, value);
        return objectMapper.writeValueAsString(body);
    }

    private Object stored(Long id, String field) {
        String column = "incidentNarrative".equals(field) ? "incident_narrative" : field;
        return tx.execute(s -> em.createNativeQuery(
                        "SELECT " + column + " FROM property_work_packages WHERE id = :id")
                .setParameter("id", id).getSingleResult());
    }

    private void delete(String sql, Long id) {
        em.createNativeQuery(sql).setParameter("id", id).executeUpdate();
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, '物件長さ', 'テスト', '物件長さテスト', 'ACTIVE', "
                                + "1, 1, 1, 'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam() {
        em.createNativeQuery(
                "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "created_at, updated_at) VALUES ('物件長さチーム', 'PUBLIC', 1, 0, 0, "
                        + "CONCAT('pwp-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())").executeUpdate();
        return ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
    }
}
