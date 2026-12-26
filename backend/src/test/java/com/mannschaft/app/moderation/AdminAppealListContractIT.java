package com.mannschaft.app.moderation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.moderation.entity.ModerationAppealEntity;
import com.mannschaft.app.moderation.repository.ModerationAppealRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.cache.CacheManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 管理画面 /admin/appeals が読む一覧 API（{@code GET /api/v1/system-admin/appeals}）の契約テスト。
 *
 * <p>FE と BE の項目名・絞り込み・ページングの食い違い（画面の空欄）の再発を防ぐため、実 Security フィルタ・
 * 実 Controller・実 MySQL を通した JSON を検査する。業務 Bean・DB・認可はモックしない。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("異議申立て 管理者一覧 API 契約テスト")
class AdminAppealListContractIT extends AbstractMySqlIntegrationTest {

    private static final String LIST_PATH = "/api/v1/system-admin/appeals";
    private static final Long SYSTEM_ADMIN = 922314001L;
    private static final Long TEAM_ADMIN = 922314002L;
    private static final Long ORDINARY_USER = 922314003L;
    private static final Long APPELLANT = 922314004L;
    private static final Long WITHDRAWN_USER = 922314005L;
    /** users に行の無い（物理削除済みに相当する）ユーザー ID。 */
    private static final Long PURGED_USER = 922314006L;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private ModerationAppealRepository appealRepository;
    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    @PersistenceContext private EntityManager em;

    @BeforeEach
    void setUp() {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_EXTENDED_SCOPE_ENABLED");
        // ロールバック後にフラグの真値がキャッシュへ残らないようにする
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                FeatureFlagTestSupport.clearFlagCaches(cacheManager);
            }
        });
        // 件数を厳密に検査するため、他テストの残存行をこのトランザクション内だけ除く（終了時にロールバックされる）
        em.createNativeQuery("DELETE FROM moderation_appeals").executeUpdate();

        for (Long id : List.of(SYSTEM_ADMIN, TEAM_ADMIN, ORDINARY_USER, APPELLANT, WITHDRAWN_USER)) {
            MembershipTestHelper.insertActiveUser(em, id);
        }
        String nonce = Long.toUnsignedString(System.nanoTime(), Character.MAX_RADIX);
        Long teamId = TeamOrgFixtureHelper.insertTeam(em, "異議一覧" + nonce, "appeal-" + nonce);
        MembershipTestHelper.insertUserRole(em, SYSTEM_ADMIN, "SYSTEM_ADMIN", null, null);
        MembershipTestHelper.insertMembership(em, TEAM_ADMIN, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, TEAM_ADMIN, "ADMIN", teamId, null);
        em.createNativeQuery("UPDATE users SET display_name = 'アピール太郎' WHERE id = :id")
                .setParameter("id", APPELLANT).executeUpdate();
        em.createNativeQuery("UPDATE users SET display_name = '退会済みユーザー', deleted_at = NOW(6) WHERE id = :id")
                .setParameter("id", WITHDRAWN_USER).executeUpdate();
    }

    @Test
    @DisplayName("(a) 申立ての各項目と申請者の表示名が実値で返る")
    void 一覧の項目が実値で返る() throws Exception {
        ModerationAppealEntity saved = saveAppeal(APPELLANT, 5101L, 6101L, AppealStatus.PENDING, "規約違反ではありません");

        JsonNode body = list(get(LIST_PATH));

        assertThat(body.at("/data")).hasSize(1);
        JsonNode row = body.at("/data/0");
        assertThat(row.fieldNames()).toIterable().containsExactlyInAnyOrder(
                "id", "userId", "displayName", "reportId", "actionId", "status", "appealReason",
                "reviewedBy", "reviewNote", "reviewedAt", "createdAt");
        assertThat(row.get("id").asLong()).isEqualTo(saved.getId());
        assertThat(row.get("userId").asLong()).isEqualTo(APPELLANT);
        assertThat(row.get("displayName").asText()).isEqualTo("アピール太郎");
        assertThat(row.get("reportId").asLong()).isEqualTo(5101L);
        assertThat(row.get("actionId").asLong()).isEqualTo(6101L);
        assertThat(row.get("status").asText()).isEqualTo("PENDING");
        assertThat(row.get("appealReason").asText()).isEqualTo("規約違反ではありません");
        assertThat(row.get("reviewedBy").isNull()).isTrue();
        assertThat(row.get("reviewNote").isNull()).isTrue();
        assertThat(row.get("reviewedAt").isNull()).isTrue();
        assertThat(row.get("createdAt").asText()).isNotBlank();
    }

    @Test
    @DisplayName("(a) 判定済みの行はレビュー情報が返り、日時は DB（UTC 格納）の値と同じ瞬間を指す")
    void 判定済みの行はレビュー情報が返る() throws Exception {
        ModerationAppealEntity saved = saveAppeal(APPELLANT, 5102L, 6102L, AppealStatus.ACCEPTED, "再確認してください");
        em.createNativeQuery("UPDATE moderation_appeals SET created_at = '2026-04-02 10:00:00', "
                        + "reviewed_at = '2026-04-03 00:30:00', reviewed_by = :by, review_note = '承認します' WHERE id = :id")
                .setParameter("by", SYSTEM_ADMIN).setParameter("id", saved.getId()).executeUpdate();
        em.clear();

        JsonNode row = list(get(LIST_PATH)).at("/data/0");

        assertThat(row.get("reviewedBy").asLong()).isEqualTo(SYSTEM_ADMIN);
        assertThat(row.get("reviewNote").asText()).isEqualTo("承認します");
        assertThat(OffsetDateTime.parse(row.get("createdAt").asText()).toInstant())
                .isEqualTo(Instant.parse("2026-04-02T10:00:00Z"));
        assertThat(OffsetDateTime.parse(row.get("reviewedAt").asText()).toInstant())
                .isEqualTo(Instant.parse("2026-04-03T00:30:00Z"));
    }

    @Test
    @DisplayName("(b) status で絞ると該当状態の行だけになり、総件数も一致する")
    void 各状態で絞り込める() throws Exception {
        // 状態ごとに件数を変え、別の状態の件数と取り違えても気づけるようにする
        int count = 1;
        for (AppealStatus s : AppealStatus.values()) {
            for (int i = 0; i < count; i++) {
                saveAppeal(APPELLANT, 5200L + i, 6200L + i, s, s == AppealStatus.INVITED ? null : "理由");
            }
            count++;
        }

        int expected = 1;
        for (AppealStatus s : AppealStatus.values()) {
            JsonNode body = list(get(LIST_PATH).param("status", s.name()));
            assertThat(body.at("/data").findValuesAsText("status")).as(s.name())
                    .hasSize(expected).containsOnly(s.name());
            assertThat(body.at("/meta/total").asInt()).as(s.name() + " total").isEqualTo(expected);
            expected++;
        }
    }

    @Test
    @DisplayName("(b) status の未指定・空文字は INVITED を含む全件")
    void 未指定と空文字は全件() throws Exception {
        for (AppealStatus s : AppealStatus.values()) {
            saveAppeal(APPELLANT, 5300L, 6300L, s, null);
        }

        assertThat(list(get(LIST_PATH)).at("/data").findValuesAsText("status"))
                .containsExactlyInAnyOrder("INVITED", "PENDING", "ACCEPTED", "REJECTED");
        JsonNode blank = list(get(LIST_PATH).param("status", ""));
        assertThat(blank.at("/data")).hasSize(4);
        assertThat(blank.at("/meta/total").asInt()).isEqualTo(4);
    }

    @Test
    @DisplayName("(c) 列挙に無い status は 400")
    void 不正な状態は400() throws Exception {
        for (String invalid : List.of("NEW", "pending")) {
            mockMvc.perform(get(LIST_PATH).param("status", invalid).with(authentication(systemAdmin())))
                    .andExpect(status().isBadRequest());
        }
    }

    @Test
    @DisplayName("(d) 作成日時が同じ行がページをまたいでも重複・欠落せず、id の降順で並ぶ（全件・状態絞り込みの両方）")
    void 同時刻の行がページ境界で重複も欠落もしない() throws Exception {
        List<Long> expected = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            expected.add(saveAppeal(APPELLANT, 5400L + i, 6400L + i, AppealStatus.PENDING, "理由" + i).getId());
        }
        em.createNativeQuery("UPDATE moderation_appeals SET created_at = '2026-04-02 10:00:00'").executeUpdate();
        em.clear();
        expected.sort(Collections.reverseOrder());

        for (String filter : new String[]{"", "PENDING"}) {
            // size は省き、BE の既定 20 件（画面が送る size=20 と同じ件数）で区切る
            JsonNode first = list(get(LIST_PATH).param("status", filter).param("page", "0"));
            JsonNode second = list(get(LIST_PATH).param("status", filter).param("page", "1"));

            assertThat(ids(first)).as("1ページ目 status=" + filter).isEqualTo(expected.subList(0, 20));
            assertThat(ids(second)).as("2ページ目 status=" + filter).isEqualTo(expected.subList(20, 25));
            assertThat(second.at("/meta/total").asInt()).isEqualTo(25);
            assertThat(second.at("/meta/page").asInt()).isEqualTo(1);
            assertThat(second.at("/meta/size").asInt()).isEqualTo(20);
            assertThat(second.at("/meta/totalPages").asInt()).isEqualTo(2);
        }
    }

    @Test
    @DisplayName("(d) 作成日時が異なる行は、id の大小によらず新しい順に並ぶ")
    void 作成日時の新しい順に並ぶ() throws Exception {
        Long newer = saveAppeal(APPELLANT, 5501L, 6501L, AppealStatus.PENDING, "新しい").getId();
        Long older = saveAppeal(APPELLANT, 5502L, 6502L, AppealStatus.PENDING, "古い").getId();
        em.createNativeQuery("UPDATE moderation_appeals SET created_at = '2026-04-03 10:00:00' WHERE id = :id")
                .setParameter("id", newer).executeUpdate();
        em.createNativeQuery("UPDATE moderation_appeals SET created_at = '2026-04-02 10:00:00' WHERE id = :id")
                .setParameter("id", older).executeUpdate();
        em.clear();

        assertThat(ids(list(get(LIST_PATH)))).containsExactly(newer, older);
    }

    @Test
    @DisplayName("(e) 退会済み・物理削除済みの申請者が混ざっても 200 で、その行の表示名だけ null（固定文言も返さない）")
    void 解決できない申請者の表示名はnull() throws Exception {
        saveAppeal(APPELLANT, 5601L, 6601L, AppealStatus.PENDING, "在籍");
        saveAppeal(WITHDRAWN_USER, 5602L, 6602L, AppealStatus.PENDING, "退会");
        saveAppeal(PURGED_USER, 5603L, 6603L, AppealStatus.PENDING, "削除");

        JsonNode data = list(get(LIST_PATH)).at("/data");

        assertThat(data).hasSize(3);
        for (JsonNode row : data) {
            assertThat(row.has("displayName")).isTrue();
            if (row.get("userId").asLong() == APPELLANT) {
                assertThat(row.get("displayName").asText()).isEqualTo("アピール太郎");
            } else {
                assertThat(row.get("displayName").isNull()).as("userId=" + row.get("userId")).isTrue();
            }
        }
    }

    @Test
    @DisplayName("(f) 理由が未送信の INVITED は appealReason が null")
    void 理由未送信はnull() throws Exception {
        saveAppeal(APPELLANT, 5701L, 6701L, AppealStatus.INVITED, null);

        JsonNode row = list(get(LIST_PATH).param("status", "INVITED")).at("/data/0");

        assertThat(row.get("status").asText()).isEqualTo("INVITED");
        assertThat(row.has("appealReason")).isTrue();
        assertThat(row.get("appealReason").isNull()).isTrue();
    }

    @Test
    @DisplayName("(g) 一般ユーザーとチーム ADMIN は 403、未認証は 401")
    void システム管理者以外は拒否される() throws Exception {
        for (Long caller : List.of(ORDINARY_USER, TEAM_ADMIN)) {
            for (String filter : List.of("", "PENDING", "NEW")) {
                mockMvc.perform(get(LIST_PATH).param("status", filter).with(authentication(auth(caller, List.of()))))
                        .andExpect(status().isForbidden());
            }
        }
        mockMvc.perform(get(LIST_PATH)).andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("(h) トークン認証側の詳細 API には displayName が増えていない")
    void トークン認証側の応答は変わらない() throws Exception {
        ModerationAppealEntity saved = saveAppeal(APPELLANT, 5801L, 6801L, AppealStatus.PENDING, "理由");

        JsonNode body = perform(get("/api/v1/appeals/" + saved.getId()).param("token", saved.getAppealToken())
                .with(authentication(auth(APPELLANT, List.of()))));

        assertThat(body.get("data").fieldNames()).toIterable().containsExactlyInAnyOrder(
                "id", "userId", "reportId", "actionId", "status", "appealReason",
                "reviewedBy", "reviewNote", "reviewedAt", "createdAt");
    }

    // ── helpers ──

    private ModerationAppealEntity saveAppeal(Long userId, Long reportId, Long actionId, AppealStatus status,
                                              String reason) {
        ModerationAppealEntity saved = appealRepository.saveAndFlush(ModerationAppealEntity.builder()
                .userId(userId).reportId(reportId).actionId(actionId)
                .appealToken(UUID.randomUUID().toString().replace("-", ""))
                .appealTokenExpiresAt(LocalDateTime.now().plusDays(7))
                .appealReason(reason).status(status).build());
        em.clear();
        return saved;
    }

    private JsonNode list(MockHttpServletRequestBuilder request) throws Exception {
        return perform(request.with(authentication(systemAdmin())));
    }

    private JsonNode perform(MockHttpServletRequestBuilder request) throws Exception {
        String json = mockMvc.perform(request).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(json);
    }

    private static List<Long> ids(JsonNode body) {
        List<Long> ids = new ArrayList<>();
        body.at("/data").forEach(row -> ids.add(row.get("id").asLong()));
        return ids;
    }

    private static UsernamePasswordAuthenticationToken systemAdmin() {
        return auth(SYSTEM_ADMIN, List.of(new SimpleGrantedAuthority("ROLE_SYSTEM_ADMIN")));
    }

    private static UsernamePasswordAuthenticationToken auth(Long userId, List<SimpleGrantedAuthority> authorities) {
        return new UsernamePasswordAuthenticationToken(userId.toString(), null, authorities);
    }
}
