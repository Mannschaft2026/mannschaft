package com.mannschaft.app.social.announcement;

import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.BDDMockito.willAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 既読 EP のレートリミットが<b>実 HTTP 経路（Servlet Filter Chain 込み）で結線されている</b>ことの
 * 統合テスト（#2530 ④）。
 *
 * <p><b>なぜ別クラスなのか</b>: 既存の {@link AnnouncementReadUnreadOnlyBulkIT} /
 * {@link SocialAnnouncementScopeContractIT} は {@code @AutoConfigureMockMvc(addFilters = false)}
 * であり、{@link AnnouncementReadRateLimitFilter} を<b>一度も通っていない</b>。
 * 既存 IT を {@code addFilters = true} に切り替えると認証・認可のフィルタが全部乗って
 * 既存ケースが壊れるため、フィルタ有効の IT は本クラスに分離する。</p>
 *
 * <p><b>本 IT が固定すること</b>（{@code AnnouncementReadRateLimitFilterTest} が
 * フィルタ単体で見ているのに対し、こちらは<b>結線</b>を見る）:</p>
 * <ol>
 *   <li>フィルタが実際にサーブレットフィルタチェーンに登録されている
 *       — 通常応答（200）にも {@code X-RateLimit-*} が載ることで裏を取る</li>
 *   <li>対象パス（{@code read-all} / 単件 {@code read}）に効き、超過で
 *       <b>429 + {@code Retry-After}</b> が実 HTTP 応答として返る</li>
 *   <li>非対象パス（お知らせ一覧 {@code GET}）には効かない（ヘッダーが 1 つも載らない）</li>
 * </ol>
 *
 * <p><b>レートリミッタの実体</b>: 本テストコンテキストでは
 * {@link AbstractMySqlIntegrationTest} が {@code StringRedisTemplate} を Mockito Bean に
 * 差し替えている。素の Mock は {@code execute(...)} が {@code null} を返すため
 * {@link com.mannschaft.app.common.ratelimit.ValkeyRateLimiter} が
 * <b>fail-open</b>（可用性優先で通す）に落ち、429 が一度も出ない
 * ＝「常に緑だが何も検証していない」テストになる。
 * {@code AnnouncementReadRateLimitFilterTest} の {@code LimiterBeanAbsent} が固定しているのは
 * まさにこの「Bean 不在なら素通し」という設計なので、本 IT では
 * <b>Lua スクリプトの戻り値をプロセス内カウンタでスタブ</b>して Valkey の代役を務めさせる。
 * これによりフィルタ → {@code ValkeyRateLimiter} → 429 書き出しまでの実経路が
 * 決定論的に通る（Valkey コンテナを増やさずに済む）。</p>
 *
 * <p><b>{@code servletPath} を明示する理由（重要）</b>:
 * {@link AnnouncementReadRateLimitFilter#resolveRule} は
 * {@code HttpServletRequest#getServletPath()} で対象パスを判定する。組み込み Tomcat では
 * {@code DispatcherServlet} が {@code "/"} にマップされるため、これはアプリ内のフルパス
 * （{@code /api/v1/teams/1/announcements/read-all}）を返す。
 * ところが {@code MockMvcRequestBuilders} は {@code servletPath} を既定で <b>空文字</b>のままにし、
 * パスを {@code pathInfo} 側に入れる。何もしないと本番と違ってフィルタが一件も一致せず、
 * <b>「429 が出ないので緑」という偽の合格</b>になる。そこで各リクエストで
 * {@code .servletPath(...)} を本番と同じフルパスに設定する
 * （{@code AnnouncementReadRateLimitFilterTest} が {@code req.setServletPath(path)} を
 * 明示しているのと同じ理由）。フィルタが実際に発火した証跡は
 * {@code X-RateLimit-*} ヘッダーの有無で毎ケース確認する。</p>
 *
 * <p>構成は既存のフィルタ有効 IT（{@code ActivityPublicContractIT} 等）に揃え、
 * {@code @SpringBootTest} / {@code @Testcontainers} / {@code @ActiveProfiles} は
 * <b>再宣言しない</b>（TestContext Cache 分裂＝OOM を避ける）。
 * {@code @EnabledIf} は {@code @Inherited} ではないため再宣言が必須。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("お知らせ既読EP レートリミット 実HTTP経路の結線 統合テスト（#2530 ④）")
class AnnouncementReadRateLimitWiringIT extends AbstractMySqlIntegrationTest {

    /** 認証ユーザー ID。{@code SecurityUtils#getCurrentUserId} が Long にパースするため数字文字列。 */
    private static final String USER_ID = "90211";

    @Autowired
    private MockMvc mockMvc;

    @PersistenceContext
    private EntityManager em;

    /** Valkey の代役（zone+key ごとの固定ウィンドウカウンタ）。 */
    private final Map<String, AtomicLong> counters = new ConcurrentHashMap<>();

    private Long teamId;

    @BeforeEach
    void setUp() {
        counters.clear();
        // StringRedisTemplate（基底クラスの @MockitoBean）に「INCR して現在値を返す」挙動を持たせる。
        // 素の Mock は null を返し ValkeyRateLimiter が fail-open するため 429 に到達できない。
        willAnswer(invocation -> {
            List<?> keys = invocation.getArgument(1);
            String redisKey = String.valueOf(keys.get(0));
            // 時刻依存フレークの根治: redisKey は mannschaft:rate:{zone}:{key}:{windowStart}。連続呼び出しの途中で窓の境界を
            // またぐと windowStart が変わりカウントが1に戻って 429 が出ない。固定ウィンドウ境界の挙動は
            // ValkeyRateLimiterTest の責務なので、本テストは windowStart を落として集計する。
            String counterKey = redisKey.substring(0, redisKey.lastIndexOf(':'));
            return counters.computeIfAbsent(counterKey, k -> new AtomicLong()).incrementAndGet();
        }).given(redisTemplate).execute(any(RedisScript.class), anyList(), any());

        teamId = insertTeam("RATELIMIT チーム");
        // @WithMockUser の username は注釈の制約でコンパイル時定数しか使えないため、
        // ユーザー行の方を固定 ID で作る。実在しない ID のままだと閲覧者ロール解決
        // （RoleResolver → AccessControlService）が何を返すかに本テストの成否が依存してしまい、
        // 「レートリミットの結線を見る」という主旨と無関係な理由で落ちうる。
        insertUserWithFixedId(Long.parseLong(USER_ID), "ratelimit-wiring@example.com");
    }

    // ═════════════════════════════════════════════════════════════════════
    // 1. 対象パスに効く（超過で 429 + Retry-After）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("1. 対象パスに効き、超過で実 HTTP 429 + Retry-After が返る")
    class TargetPaths {

        @Test
        @WithMockUser(username = USER_ID)
        @DisplayName("read-all: 上限まで 200、超過で 429 + Retry-After + X-RateLimit-*")
        void readAllは上限超過で429() throws Exception {
            for (int i = 0; i < AnnouncementReadRateLimitFilter.READ_ALL_LIMIT; i++) {
                MvcResult ok = performReadAll();
                assertThat(ok.getResponse().getStatus())
                        .as("read-all #%d は閾値内なので通ること（非回帰）", i + 1)
                        .isEqualTo(HttpStatus.OK.value());
            }

            MvcResult overLimit = performReadAll();

            assertThat(overLimit.getResponse().getStatus())
                    .as("フィルタが実 HTTP 経路に載っていれば %d 回目は 429 になる",
                            AnnouncementReadRateLimitFilter.READ_ALL_LIMIT + 1)
                    .isEqualTo(HttpStatus.TOO_MANY_REQUESTS.value());
            // フィルタ単体テストではなく実 HTTP 応答として Retry-After が載ること
            assertThat(overLimit.getResponse().getHeader("Retry-After"))
                    .as("429 応答には Retry-After が必須（docs/security/06 §4.3）")
                    .isNotNull()
                    .matches("\\d+");
            assertThat(overLimit.getResponse().getHeader("X-RateLimit-Limit"))
                    .isEqualTo(String.valueOf(AnnouncementReadRateLimitFilter.READ_ALL_LIMIT));
            assertThat(overLimit.getResponse().getHeader("X-RateLimit-Remaining")).isEqualTo("0");
            assertThat(overLimit.getResponse().getHeader("X-RateLimit-Reset")).isNotNull();
            assertThat(overLimit.getResponse().getContentAsString()).contains("Too many requests");
        }

        @Test
        @WithMockUser(username = USER_ID)
        @DisplayName("通常応答（200）にも X-RateLimit-* が載る（フィルタ登録の裏取り）")
        void 成功応答にもレートリミットヘッダが載る() throws Exception {
            MvcResult result = performReadAll();

            assertThat(result.getResponse().getStatus()).isEqualTo(HttpStatus.OK.value());
            assertThat(result.getResponse().getHeader("X-RateLimit-Limit"))
                    .as("フィルタがチェーンに登録されていなければヘッダーは 1 つも付かない")
                    .isEqualTo(String.valueOf(AnnouncementReadRateLimitFilter.READ_ALL_LIMIT));
            assertThat(result.getResponse().getHeader("X-RateLimit-Remaining"))
                    .isEqualTo(String.valueOf(AnnouncementReadRateLimitFilter.READ_ALL_LIMIT - 1));
        }

        @Test
        @WithMockUser(username = USER_ID)
        @DisplayName("単件既読も対象（別 zone なので read-all の枠を食わない）")
        void 単件既読も対象で別zone() throws Exception {
            // read-all の枠を使い切る
            for (int i = 0; i < AnnouncementReadRateLimitFilter.READ_ALL_LIMIT; i++) {
                performReadAll();
            }
            assertThat(performReadAll().getResponse().getStatus())
                    .isEqualTo(HttpStatus.TOO_MANY_REQUESTS.value());

            // 単件既読は別 zone。レート的には通る（存在しないお知らせなので業務上は 4xx でよい）
            MvcResult single = performSingleRead(999_999L);
            assertThat(single.getResponse().getStatus())
                    .as("単件既読が read-all の枠で 429 になってはならない（zone 分離）")
                    .isNotEqualTo(HttpStatus.TOO_MANY_REQUESTS.value());
            assertThat(single.getResponse().getHeader("X-RateLimit-Limit"))
                    .as("単件既読側の上限値でヘッダーが載る（＝単件パターンにも一致している）")
                    .isEqualTo(String.valueOf(AnnouncementReadRateLimitFilter.SINGLE_READ_LIMIT));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 1b. 組織 read-batch（AC-ALIC1-D07・CMP-261011-0035 試練）
    // ═════════════════════════════════════════════════════════════════════

    /**
     * AC-ALIC1-D07 結線: 組織の read-batch（POST /api/v1/organizations/{orgId}/announcements/read-batch）が
     * 実 HTTP 経路で 5 回/分（zone {@code announcement:read-batch}）に制限される。
     * 出陣前は EP もフィルタ規則も無いため red（6 回目が 429 にならず、X-RateLimit-* も載らない）。
     */
    @Nested
    @DisplayName("AC-ALIC1-D07 組織 read-batch は実 HTTP 経路で 5 回/分・組織を跨いで同一枠・別計数")
    class ReadBatch {

        private static final int READ_BATCH_LIMIT = 5;

        @Test
        @WithMockUser(username = USER_ID)
        @DisplayName("AC-ALIC1-D07 6回目が 429 + Retry-After + X-RateLimit-* + 本文、既読行は書かれない")
        void readBatchは6回目で429() throws Exception {
            Long orgId = insertOrganization("rb-a");
            for (int i = 0; i < READ_BATCH_LIMIT; i++) {
                MvcResult ok = performReadBatch(orgId, "[999999001]");
                assertThat(ok.getResponse().getStatus())
                        .as("read-batch #%d は閾値内なので 200（存在しない ID は黙って除外・markedCount=0）", i + 1)
                        .isEqualTo(HttpStatus.OK.value());
            }
            MvcResult over = performReadBatch(orgId, "[999999001]");
            assertThat(over.getResponse().getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS.value());
            assertThat(over.getResponse().getHeader("Retry-After")).isNotNull().matches("\\d+");
            assertThat(over.getResponse().getHeader("X-RateLimit-Limit")).isEqualTo(String.valueOf(READ_BATCH_LIMIT));
            assertThat(over.getResponse().getHeader("X-RateLimit-Remaining")).isEqualTo("0");
            assertThat(over.getResponse().getHeader("X-RateLimit-Reset")).isNotNull();
            assertThat(over.getResponse().getContentAsString()).contains("Too many requests");
            assertThat(counters.keySet()).as("zone 名は announcement:read-batch")
                    .anyMatch(key -> key.contains("announcement:read-batch"));
            assertThat(countReadStatusOfUser()).as("429 では既読行を書かない").isZero();
        }

        @Test
        @WithMockUser(username = USER_ID)
        @DisplayName("AC-ALIC1-D07 組織 ID を変えて呼んでも同一ユーザーの枠を共有する")
        void 組織を変えても同一枠() throws Exception {
            Long orgA = insertOrganization("rb-b");
            Long orgB = insertOrganization("rb-c");
            for (int i = 0; i < READ_BATCH_LIMIT; i++) {
                MvcResult ok = performReadBatch(i % 2 == 0 ? orgA : orgB, "[999999002]");
                assertThat(ok.getResponse().getStatus()).isEqualTo(HttpStatus.OK.value());
            }
            assertThat(performReadBatch(orgB, "[999999002]").getResponse().getStatus())
                    .as("組織を変えれば回避できる、を許さない")
                    .isEqualTo(HttpStatus.TOO_MANY_REQUESTS.value());
        }

        @Test
        @WithMockUser(username = USER_ID)
        @DisplayName("AC-ALIC1-D07 read-batch の枠は単件既読・read-all と別計数")
        void 単件とreadAllとは別計数() throws Exception {
            Long orgId = insertOrganization("rb-d");
            for (int i = 0; i < READ_BATCH_LIMIT; i++) {
                performReadBatch(orgId, "[999999003]");
            }
            MvcResult over = performReadBatch(orgId, "[999999003]");
            assertThat(over.getResponse().getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS.value());

            MvcResult readAll = performReadAll();
            assertThat(readAll.getResponse().getStatus()).isEqualTo(HttpStatus.OK.value());
            assertThat(readAll.getResponse().getHeader("X-RateLimit-Remaining"))
                    .as("read-batch の消費は read-all の枠に入らない")
                    .isEqualTo(String.valueOf(AnnouncementReadRateLimitFilter.READ_ALL_LIMIT - 1));
            MvcResult single = performSingleRead(999_999L);
            assertThat(single.getResponse().getStatus()).isNotEqualTo(HttpStatus.TOO_MANY_REQUESTS.value());
            assertThat(single.getResponse().getHeader("X-RateLimit-Limit"))
                    .isEqualTo(String.valueOf(AnnouncementReadRateLimitFilter.SINGLE_READ_LIMIT));
        }

        private MvcResult performReadBatch(Long orgId, String feedIdsJson) throws Exception {
            String path = "/api/v1/organizations/" + orgId + "/announcements/read-batch";
            return mockMvc.perform(post(path).servletPath(path)
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .content("{\"feedIds\":" + feedIdsJson + "}")).andReturn();
        }

        private Long insertOrganization(String prefix) {
            return com.mannschaft.app.support.test.TeamOrgFixtureHelper.insertOrganization(em,
                    "READ-BATCH 組織 " + prefix, prefix + "-" + java.util.UUID.randomUUID().toString().substring(0, 8));
        }

        private long countReadStatusOfUser() {
            return ((Number) em.createNativeQuery(
                            "SELECT COUNT(*) FROM announcement_read_status WHERE user_id = :uid")
                    .setParameter("uid", Long.parseLong(USER_ID))
                    .getSingleResult()).longValue();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 2. 非対象パスには効かない
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("2. 非対象パスにはフィルタが効かない")
    class NonTargetPaths {

        @Test
        @WithMockUser(username = USER_ID)
        @DisplayName("お知らせ一覧（GET）には X-RateLimit-* が 1 つも載らない")
        void 一覧取得は対象外() throws Exception {
            MvcResult result = performListFeed();

            assertThat(result.getResponse().getHeader("X-RateLimit-Limit"))
                    .as("一覧取得まで既読 EP の枠を消費してはならない")
                    .isNull();
            assertThat(result.getResponse().getHeader("X-RateLimit-Remaining")).isNull();
            assertThat(result.getResponse().getHeader("Retry-After")).isNull();
        }

        @Test
        @WithMockUser(username = USER_ID)
        @DisplayName("一覧 GET を上限超の回数叩いても既読 EP の枠は減らない")
        void 一覧取得は既読の枠を消費しない() throws Exception {
            for (int i = 0; i < AnnouncementReadRateLimitFilter.READ_ALL_LIMIT + 3; i++) {
                performListFeed();
            }

            MvcResult readAll = performReadAll();
            assertThat(readAll.getResponse().getStatus()).isEqualTo(HttpStatus.OK.value());
            assertThat(readAll.getResponse().getHeader("X-RateLimit-Remaining"))
                    .as("既読 zone のカウンタは一覧 GET で 1 も消費されていない")
                    .isEqualTo(String.valueOf(AnnouncementReadRateLimitFilter.READ_ALL_LIMIT - 1));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 一括既読を実行する。{@code servletPath} を組み込み Tomcat と同じフルパスに揃える
     * （クラス Javadoc の「{@code servletPath} を明示する理由」参照）。
     */
    private MvcResult performReadAll() throws Exception {
        String path = "/api/v1/teams/" + teamId + "/announcements/read-all";
        return mockMvc.perform(post(path).servletPath(path)).andReturn();
    }

    /** 単件既読を実行する（{@code servletPath} は本番と同じフルパス）。 */
    private MvcResult performSingleRead(long announcementId) throws Exception {
        String path = "/api/v1/teams/" + teamId + "/announcements/" + announcementId + "/read";
        return mockMvc.perform(post(path).servletPath(path)).andReturn();
    }

    /** お知らせ一覧（フィルタ非対象）を実行する（{@code servletPath} は本番と同じフルパス）。 */
    private MvcResult performListFeed() throws Exception {
        String path = "/api/v1/teams/" + teamId + "/announcements";
        return mockMvc.perform(get(path).servletPath(path)).andReturn();
    }

    /** {@code @WithMockUser} の username と一致する固定 ID のユーザー行を作る。 */
    private void insertUserWithFixedId(Long userId, String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "id, email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:id, :email, :emailLookup, 'RATELIMIT', 'テスト', 'RATELIMIT テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("id", userId)
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
    }

    private Long insertTeam(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('rl-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }
}
