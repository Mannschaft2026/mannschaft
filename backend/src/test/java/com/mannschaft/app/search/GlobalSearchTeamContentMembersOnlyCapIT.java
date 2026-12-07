package com.mannschaft.app.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.activity.ActivityScopeType;
import com.mannschaft.app.activity.ActivityStatus;
import com.mannschaft.app.activity.ActivityVisibility;
import com.mannschaft.app.activity.entity.ActivityResultEntity;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.chat.ChannelMemberRole;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.filesharing.FileScopeType;
import com.mannschaft.app.filesharing.entity.SharedFileEntity;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.search.service.SearchViewerResolver;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.timeline.PostScopeType;
import com.mannschaft.app.timeline.PostStatus;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 全体検索の母集団に「チームの公開範囲を中身の閲覧上限にする」を課す回帰固定（CMP-261124-0159 PR-S）。
 *
 * <p>正本: {@code docs/features/F00_content_visibility_resolver.md} §20.9「S. 全体検索」AC-0159-30〜32、
 * {@code docs/features/F04.6_search.md}「チーム公開範囲による上限」。</p>
 *
 * <ul>
 *   <li>AC-0159-30: 非公開チーム（{@code MEMBERS_AND_ABOVE}）の権限なし（在籍サポーター＝是正前データを模したフィクスチャ・
 *       GUEST・部外者）は、そのチームの中身（POST / THREAD / FILE / ACTIVITY / MESSAGE / ARTICLE）を結果にも件数にも
 *       得ず、応答は部外者と同一。{@code scopeType=TEAM&scopeId={そのチーム}} 指定は存在しない scopeId と同一の全種別 0 件。</li>
 *   <li>AC-0159-31: 権限あり（ADMIN / DEPUTY_ADMIN / MEMBER）は従来どおり全種別が出る。公開チームのサポーターも従来どおり。</li>
 *   <li>AC-0159-32: サジェストも同じ母集団で絞られる（部外者と同一）。</li>
 *   <li>AC-0159-90（検索の母集団解決）: 非公開チームの数で問い合わせ本数が変わらない。</li>
 * </ul>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@Import(GlobalSearchTeamContentMembersOnlyCapIT.BindCaptureConfig.class)
@DisplayName("全体検索の母集団とチーム公開範囲の上限（CMP-261124-0159 PR-S・AC-0159-30〜32）")
class GlobalSearchTeamContentMembersOnlyCapIT extends AbstractGlobalSearchIT {

    private static final String CONSONANTS = "bcdfghjklmnpqrstvwxz";
    private static final ZoneId SERVER_ZONE = ZoneId.of("Asia/Tokyo");
    private static final String MISSING_SCOPE_ID = "987654321987";

    /** 中身の種別（AC-0159-30 の列挙順）。 */
    private static final List<String> CONTENT_TYPES = List.of("POST", "THREAD", "FILE", "ACTIVITY", "MESSAGE", "ARTICLE");

    @Autowired private JdbcTemplate jdbc;
    @Autowired private SearchViewerResolver viewerResolver;

    private final List<Long> postIds = new ArrayList<>();
    private final List<Long> threadIds = new ArrayList<>();
    private final List<Long> channelIds = new ArrayList<>();
    private final List<Long> fileIds = new ArrayList<>();
    private final List<Long> folderIds = new ArrayList<>();
    private final List<Long> activityIds = new ArrayList<>();
    private final List<Long> articleIds = new ArrayList<>();

    /** 閲覧者の立場。 */
    enum Role { ADMIN, DEPUTY_ADMIN, MEMBER, SUPPORTER, GUEST, OUTSIDER }

    @BeforeEach
    void prepare() {
        ensureFulltextIndex("timeline_posts", "ft_timeline_posts_content", "(content)");
        ensureFulltextIndex("bulletin_threads", "ft_bulletin_threads_title_body", "(title, body)");
        ensureFulltextIndex("chat_messages", "ft_msg_body", "(body)");
        ensureFulltextIndex("shared_files", "ft_shared_files_name_description", "(name, description)");
        ensureFulltextIndex("blog_posts", "ft_bp_title_body", "(title, body)");
        StringBuilder sb = new StringBuilder("zq");
        for (int i = 0; i < 8; i++) {
            sb.append(CONSONANTS.charAt(ThreadLocalRandom.current().nextInt(CONSONANTS.length())));
        }
        kw = sb.toString();
    }

    @AfterEach
    void cleanUpContents() {
        inTx(() -> {
            for (Long id : postIds) {
                em.createNativeQuery("DELETE FROM timeline_posts WHERE id = :id").setParameter("id", id).executeUpdate();
            }
            for (Long id : threadIds) {
                em.createNativeQuery("DELETE FROM bulletin_replies WHERE thread_id = :id").setParameter("id", id)
                        .executeUpdate();
                em.createNativeQuery("DELETE FROM bulletin_threads WHERE id = :id").setParameter("id", id)
                        .executeUpdate();
            }
            for (Long id : channelIds) {
                for (String sql : List.of(
                        "DELETE FROM chat_messages WHERE channel_id = :id",
                        "DELETE FROM chat_channel_members WHERE channel_id = :id",
                        "DELETE FROM chat_channels WHERE id = :id")) {
                    em.createNativeQuery(sql).setParameter("id", id).executeUpdate();
                }
            }
            for (Long id : fileIds) {
                em.createNativeQuery("DELETE FROM shared_files WHERE id = :id").setParameter("id", id).executeUpdate();
            }
            for (Long id : folderIds) {
                em.createNativeQuery("DELETE FROM shared_folders WHERE id = :id").setParameter("id", id).executeUpdate();
            }
            for (Long id : activityIds) {
                em.createNativeQuery("DELETE FROM activity_results WHERE id = :id").setParameter("id", id)
                        .executeUpdate();
            }
            for (Long id : articleIds) {
                em.createNativeQuery("DELETE FROM blog_posts WHERE id = :id").setParameter("id", id).executeUpdate();
            }
            return null;
        });
        postIds.clear();
        threadIds.clear();
        channelIds.clear();
        fileIds.clear();
        folderIds.clear();
        activityIds.clear();
        articleIds.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-0159-30 / 31: 結果・件数
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-0159-30/31: 結果と件数（typeCounts・meta.total）")
    class Results {

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Role.class, names = {"SUPPORTER", "GUEST", "OUTSIDER"})
        @DisplayName("AC-0159-30: 非公開チームの権限なしは中身が結果にも件数にも出ず、応答は部外者と同一")
        void AC_0159_30_非公開チームの権限なしは部外者と同一(Role role) throws Exception {
            Long team = privateTeam("T-" + UUID.randomUUID().toString().substring(0, 8));
            Fixture fx = contents(team);
            Long viewer = viewerAs(role, team);
            Long baseline = viewerAs(Role.OUTSIDER, team);

            JsonNode overview = search(viewer, kw);
            for (String type : CONTENT_TYPES) {
                assertNothingVisible(overview, type);
            }
            assertThat(overview.path("meta").path("total").asLong()).as("meta.total").isZero();
            assertSameResponse(overview, search(baseline, kw));

            for (String type : CONTENT_TYPES) {
                JsonNode detail = search(viewer, Map.of("q", kw, "type", type, "size", "50"));
                assertNothingVisible(detail, type);
                assertThat(detail.path("meta").path("total").asLong()).as("%s 詳細の meta.total", type).isZero();
                assertSameResponse(detail, search(baseline, Map.of("q", kw, "type", type, "size", "50")));
            }
            assertThat(fx.ids()).as("フィクスチャは 6 種別すべて作れている").hasSize(CONTENT_TYPES.size());
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Role.class, names = {"ADMIN", "DEPUTY_ADMIN", "MEMBER"})
        @DisplayName("AC-0159-31: 非公開チームの権限あり（ADMIN / DEPUTY_ADMIN / MEMBER）は従来どおり全種別が出る")
        void AC_0159_31_非公開チームの権限ありは従来どおり(Role role) throws Exception {
            Long team = privateTeam("T-" + UUID.randomUUID().toString().substring(0, 8));
            Fixture fx = contents(team);
            Long viewer = viewerAs(role, team);

            JsonNode overview = search(viewer, kw);
            for (String type : CONTENT_TYPES) {
                assertVisible(overview, type, fx.ids().get(type), 1);
            }
        }

        @Test
        @DisplayName("AC-0159-31: 公開チーム（SUPPORTERS_AND_ABOVE / PUBLIC）のサポーターの結果は従来どおり（上限を課さない）")
        void AC_0159_31_公開チームのサポーターは従来どおり() throws Exception {
            for (TeamEntity.Visibility visibility : List.of(
                    TeamEntity.Visibility.SUPPORTERS_AND_ABOVE, TeamEntity.Visibility.PUBLIC)) {
                Long team = team("P-" + UUID.randomUUID().toString().substring(0, 8), visibility);
                Fixture fx = contents(team);
                Long supporter = viewerAs(Role.SUPPORTER, team);
                Long member = viewerAs(Role.MEMBER, team);

                JsonNode supporterView = search(supporter, kw);
                JsonNode memberView = search(member, kw);
                for (String type : CONTENT_TYPES) {
                    assertVisible(supporterView, type, fx.ids().get(type), 1);
                    assertVisible(memberView, type, fx.ids().get(type), 1);
                }
                cleanUpContents();
                prepare();
            }
        }

        @Test
        @DisplayName("AC-0159-30: 公開チームと非公開チームを兼ねるサポーターは、公開チーム側だけが出る（スコープ単位で判定）")
        void AC_0159_30_兼任サポーターは公開チーム側だけ() throws Exception {
            Long hidden = privateTeam("H-" + UUID.randomUUID().toString().substring(0, 8));
            Long open = team("O-" + UUID.randomUUID().toString().substring(0, 8),
                    TeamEntity.Visibility.SUPPORTERS_AND_ABOVE);
            Fixture hiddenFx = contents(hidden);
            Fixture openFx = contents(open);
            Long supporter = viewer("dual-supporter");
            teamSupporter(supporter, hidden);
            teamSupporter(supporter, open);
            joinAllChannels(supporter);

            JsonNode body = search(supporter, kw);
            for (String type : CONTENT_TYPES) {
                assertThat(resultIds(body, type)).as("%s", type)
                        .contains(openFx.ids().get(type)).doesNotContain(hiddenFx.ids().get(type));
                assertThat(typeCount(body, type)).as("%s の typeCounts", type).isEqualTo(1);
            }
        }

        @Test
        @DisplayName("AC-0159-30: 公開→非公開に変えた直後の検索から上限が効き、戻すと従来どおり出る（キャッシュしない）")
        void AC_0159_30_公開範囲の変更は即時に効く() throws Exception {
            Long team = team("C-" + UUID.randomUUID().toString().substring(0, 8),
                    TeamEntity.Visibility.SUPPORTERS_AND_ABOVE);
            Fixture fx = contents(team);
            Long supporter = viewerAs(Role.SUPPORTER, team);
            assertVisible(search(supporter, kw), "POST", fx.ids().get("POST"), 1);

            setVisibility(team, TeamEntity.Visibility.MEMBERS_AND_ABOVE);
            JsonNode capped = search(supporter, kw);
            for (String type : CONTENT_TYPES) {
                assertNothingVisible(capped, type);
            }

            setVisibility(team, TeamEntity.Visibility.SUPPORTERS_AND_ABOVE);
            assertVisible(search(supporter, kw), "POST", fx.ids().get("POST"), 1);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-0159-30: scopeType=TEAM&scopeId 指定
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-0159-30: scopeType=TEAM&scopeId={非公開チーム} 指定")
    class ScopeRestricted {

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Role.class, names = {"SUPPORTER", "GUEST", "OUTSIDER"})
        @DisplayName("権限なしの指定は存在しない scopeId と同一の全種別 0 件応答（存在を明かさない）")
        void 権限なしのスコープ指定は不在と同一(Role role) throws Exception {
            Long team = privateTeam("S-" + UUID.randomUUID().toString().substring(0, 8));
            contents(team);
            Long viewer = viewerAs(role, team);

            JsonNode scoped = search(viewer, Map.of("q", kw, "scopeType", "TEAM", "scopeId", team.toString()));
            JsonNode missing = search(viewer, Map.of("q", kw, "scopeType", "TEAM", "scopeId", MISSING_SCOPE_ID));
            for (String type : ALL_TYPES) {
                assertThat(typeCount(scoped, type)).as("%s", type).isZero();
            }
            assertThat(scoped.path("data").path("results")).isEmpty();
            assertSameResponse(scoped, missing);

            for (String type : CONTENT_TYPES) {
                Map<String, String> params = Map.of("q", kw, "type", type, "scopeType", "TEAM", "scopeId", team.toString());
                Map<String, String> missingParams =
                        Map.of("q", kw, "type", type, "scopeType", "TEAM", "scopeId", MISSING_SCOPE_ID);
                assertSameResponse(search(viewer, params), search(viewer, missingParams));
            }
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Role.class, names = {"ADMIN", "DEPUTY_ADMIN", "MEMBER"})
        @DisplayName("AC-0159-31: 権限ありの指定は従来どおり全種別が出る")
        void 権限ありのスコープ指定は従来どおり(Role role) throws Exception {
            Long team = privateTeam("S-" + UUID.randomUUID().toString().substring(0, 8));
            Fixture fx = contents(team);
            Long viewer = viewerAs(role, team);

            JsonNode scoped = search(viewer, Map.of("q", kw, "scopeType", "TEAM", "scopeId", team.toString()));
            for (String type : CONTENT_TYPES) {
                assertVisible(scoped, type, fx.ids().get(type), 1);
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-0159-32: サジェスト
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-0159-32: サジェスト（/search/suggestions）")
    class Suggestions {

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Role.class, names = {"SUPPORTER", "GUEST", "OUTSIDER"})
        @DisplayName("権限なしのサジェストに非公開チームの仲間・チームが出ず、部外者と同一")
        void 権限なしのサジェストは部外者と同一(Role role) throws Exception {
            Long team = privateTeam(kw + " 非公開");
            Long mate = user(kw + " 仲間");
            teamMember(mate, team);
            Long viewer = viewerAs(role, team);
            Long baseline = viewerAs(Role.OUTSIDER, team);

            JsonNode body = suggest(viewer, kw);
            assertThat(suggestionIds(body, "USER", "userId")).doesNotContain(mate);
            assertThat(suggestionIds(body, "TEAM", "teamId")).doesNotContain(team);
            assertThat(body.path("data")).isEqualTo(suggest(baseline, kw).path("data"));
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Role.class, names = {"ADMIN", "DEPUTY_ADMIN", "MEMBER"})
        @DisplayName("権限ありのサジェストには従来どおり仲間とチームが出る")
        void 権限ありのサジェストは従来どおり(Role role) throws Exception {
            Long team = privateTeam(kw + " 非公開");
            Long mate = user(kw + " 仲間");
            teamMember(mate, team);
            Long viewer = viewerAs(role, team);

            JsonNode body = suggest(viewer, kw);
            assertThat(suggestionIds(body, "USER", "userId")).contains(mate);
            assertThat(suggestionIds(body, "TEAM", "teamId")).contains(team);
        }

        @Test
        @DisplayName("公開チームのサポーターのサジェストは従来どおり（仲間が出る）")
        void 公開チームのサポーターは従来どおり() throws Exception {
            Long team = team(kw + " 公開", TeamEntity.Visibility.SUPPORTERS_AND_ABOVE);
            Long mate = user(kw + " 仲間");
            teamMember(mate, team);
            Long supporter = viewerAs(Role.SUPPORTER, team);

            assertThat(suggestionIds(suggest(supporter, kw), "USER", "userId")).contains(mate);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 未ログイン・問い合わせ本数
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("未ログイン・問い合わせ本数")
    class Others {

        @Test
        @DisplayName("未ログインは検索・サジェストとも 401（中身を返さない）")
        void 未ログインは401() throws Exception {
            Long team = privateTeam("A-" + UUID.randomUUID().toString().substring(0, 8));
            contents(team);
            http(get(SEARCH).param("q", kw), null).andExpect(status().isUnauthorized());
            http(get(SEARCH + "/suggestions").param("q", kw), null).andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("AC-0159-90: 母集団解決で上限判定が足す問い合わせは非公開チーム 1 件でも 100 件でも 1 本以内で、teams の PRIMARY を引く")
        void 母集団解決の問い合わせ本数は定数() {
            // 基準: 上限判定の材料が要らない閲覧者（全チームで MEMBER 以上 → 非公開チームの判定を撃たない）
            Long baseline = viewer("sql-base");
            teamMember(baseline, team("QB-" + UUID.randomUUID().toString().substring(0, 8),
                    TeamEntity.Visibility.SUPPORTERS_AND_ABOVE));
            Long one = viewer("sql-one");
            List<Long> oneTeams = new ArrayList<>();
            oneTeams.add(privateTeam("Q1-" + UUID.randomUUID().toString().substring(0, 8)));
            oneTeams.add(team("QP-" + UUID.randomUUID().toString().substring(0, 8),
                    TeamEntity.Visibility.SUPPORTERS_AND_ABOVE));
            oneTeams.forEach(teamId -> teamSupporter(one, teamId));
            Long many = viewer("sql-many");
            List<Long> manyTeams = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                manyTeams.add(privateTeam("Q100-" + i + "-" + UUID.randomUUID().toString().substring(0, 8)));
            }
            manyTeams.add(team("QP-" + UUID.randomUUID().toString().substring(0, 8),
                    TeamEntity.Visibility.SUPPORTERS_AND_ABOVE));
            manyTeams.forEach(teamId -> teamSupporter(many, teamId));

            Captured base = captureResolve(baseline);
            Captured oneRun = captureResolve(one);
            Captured manyRun = captureResolve(many);
            List<String> baseSql = base.sqls();
            List<String> oneSql = oneRun.sqls();
            List<String> manySql = manyRun.sqls();

            // (1) 計測が効いている: SQL を捕捉し、非公開チームの判定（teams の主キー IN）を捕捉できている
            assertThat(baseSql).as("基準の計測が SQL を捕捉していること").isNotEmpty();
            assertThat(membersOnlyQueries(baseSql)).as("全チームで MEMBER 以上なら非公開チームの判定を撃たない").isEmpty();
            assertThat(membersOnlyQueries(oneSql)).as("非公開チーム 1 件: 判定の問い合わせは 1 本").hasSize(1);
            assertThat(membersOnlyQueries(manySql)).as("非公開チーム 100 件: 判定の問い合わせは 1 本").hasSize(1);

            // (2) 上限判定による追加は 1 本以内で、非公開チームの数に比例しない
            assertThat(oneSql.size() - baseSql.size()).as("1 件での追加本数").isBetween(0, 1);
            assertThat(manySql.size() - baseSql.size()).as("100 件での追加本数").isBetween(0, 1);
            assertThat(manySql).as("1 件と 100 件で本数が同じ").hasSameSizeAs(oneSql);

            // 判定の問い合わせに実際に束縛された ID が、閲覧者の MEMBER 未満のチーム（＝判定対象）そのものであること
            BoundStatement oneBound = membersOnlyBound(oneRun);
            BoundStatement manyBound = membersOnlyBound(manyRun);
            assertThat(oneBound.longParams()).as("1 件側の束縛値").containsExactlyInAnyOrderElementsOf(oneTeams);
            assertThat(manyBound.longParams()).as("100 件側の束縛値").containsExactlyInAnyOrderElementsOf(manyTeams);

            // (3) 捕捉した判定の問い合わせを、実際の束縛値のまま EXPLAIN し、索引によるキー検索・範囲検索であること
            //     （全走査 ALL・全索引走査 index は不合格）。
            //     試験 DB の teams は数百行しかなく、IN の 100 件がほぼ全行になると最適化器が全走査を選ぶ
            //     （本番の数十万チームとは選択率が違う）。本番に近い選択率にするため無関係なチームを足して
            //     統計を取り直してから EXPLAIN し、足した行は後で消す。
            List<Long> filler = fillerTeams(3_000);
            try {
                jdbc.execute("ANALYZE TABLE teams");
                assertIndexedLookup(oneBound);
                assertIndexedLookup(manyBound);
            } finally {
                inTx(() -> em.createNativeQuery("DELETE FROM teams WHERE id IN (:ids)")
                        .setParameter("ids", filler).executeUpdate());
            }

            assertThat(viewerResolver.resolve(many).teamIds()).as("公開チームだけが母集団に残る")
                    .containsExactly(manyTeams.get(manyTeams.size() - 1));
        }

        /** 統計の選択率を本番に近づけるための無関係なチーム（検索にも母集団にも関わらない）。 */
        private List<Long> fillerTeams(int count) {
            return inTx(() -> {
                List<TeamEntity> entities = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    entities.add(TeamEntity.builder().slug("gsf-" + UUID.randomUUID().toString().substring(0, 12))
                            .name("filler-" + i).visibility(TeamEntity.Visibility.PUBLIC).supporterEnabled(false).build());
                }
                return teams.saveAll(entities).stream().map(TeamEntity::getId).toList();
            });
        }

        /** 1 回の母集団解決で発行された SQL（Hibernate 層）と、JDBC 層で束縛値付きの文を同時に捕捉する。 */
        private Captured captureResolve(Long userId) {
            try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread();
                 BindCapture binds = BindCapture.open()) {
                viewerResolver.resolve(userId);
                return new Captured(capture.capturedSqls(), binds.statements());
            }
        }

        private List<String> membersOnlyQueries(List<String> sqls) {
            return sqls.stream()
                    .filter(s -> s.toLowerCase(java.util.Locale.ROOT).contains("from teams"))
                    .filter(s -> s.contains("MEMBERS_AND_ABOVE"))
                    .toList();
        }

        private BoundStatement membersOnlyBound(Captured run) {
            List<BoundStatement> found = run.bound().stream()
                    .filter(b -> b.sql().toLowerCase(java.util.Locale.ROOT).contains("from teams"))
                    .filter(b -> b.sql().contains("MEMBERS_AND_ABOVE"))
                    .toList();
            assertThat(found).as("JDBC 層で捕捉した非公開判定の文は 1 本").hasSize(1);
            return found.get(0);
        }

        /** 実際の束縛値を埋めた判定の問い合わせを EXPLAIN し、teams を索引のキー検索・範囲検索で引くこと。 */
        private void assertIndexedLookup(BoundStatement bound) {
            String sql = bound.inlined();
            List<Map<String, Object>> plan = jdbc.queryForList("EXPLAIN " + sql);
            assertThat(plan).as("EXPLAIN（%s）", sql).anySatisfy(row -> {
                assertThat(String.valueOf(row.get("table"))).isEqualTo("teams");
                assertThat(String.valueOf(row.get("type"))).as("アクセス種別（ALL / index は全走査）")
                        .isIn("const", "eq_ref", "ref", "range");
                assertThat(String.valueOf(row.get("key"))).as("使う索引（主キーまたは可視性索引）")
                        .isIn("PRIMARY", "idx_teams_visibility");
            });
        }
    }

    // ------------------------------------------------------------------
    // fixture
    // ------------------------------------------------------------------

    /** 種別ごとの中身 ID。 */
    record Fixture(Map<String, Long> ids) {
    }

    /** チームに、サポーター以上が読める中身を 6 種別 1 件ずつ作る（作成者は検索に出ない ADMIN）。 */
    private Fixture contents(Long teamId) {
        Long author = viewer("author");
        teamAdmin(author, teamId);
        teamMember(author, teamId);
        Map<String, Long> ids = new LinkedHashMap<>();
        ids.put("POST", post(teamId, author, kw + " チームの投稿"));
        ids.put("THREAD", thread(teamId, author, kw + " チームのスレッド", "本文"));
        ids.put("FILE", file(teamId, author, kw + "-資料.pdf"));
        ids.put("ACTIVITY", activity(teamId, author, kw + " チームの活動記録"));
        ids.put("MESSAGE", message(teamId, author, kw + " チームのメッセージ"));
        ids.put("ARTICLE", article(teamId, author, kw + " チームの記事"));
        return new Fixture(ids);
    }

    /** 指定の立場の閲覧者を作る（OUTSIDER は別チームの正式メンバー）。 */
    private Long viewerAs(Role role, Long teamId) {
        Long id = viewer(role.name().toLowerCase(java.util.Locale.ROOT));
        switch (role) {
            case ADMIN -> {
                teamAdmin(id, teamId);
                teamMember(id, teamId);
            }
            case DEPUTY_ADMIN -> {
                userRole(id, "DEPUTY_ADMIN", teamId);
                teamMember(id, teamId);
            }
            case MEMBER -> teamMember(id, teamId);
            case SUPPORTER -> teamSupporter(id, teamId);
            case GUEST -> teamGuest(id, teamId);
            case OUTSIDER -> teamMember(id, privateTeam("X-" + UUID.randomUUID().toString().substring(0, 8)));
            default -> throw new IllegalArgumentException(role.name());
        }
        joinAllChannels(id);
        return id;
    }

    /**
     * これまでに作ったチャンネルすべてに参加させる（MESSAGE はチャンネル参加が前提。権限なし側にも参加行を残し、
     * チャンネル参加が残っていても母集団の上限で出ないことを確かめる）。
     */
    private void joinAllChannels(Long userId) {
        List<Long> channels = List.copyOf(channelIds);
        inTx(() -> {
            for (Long channelId : channels) {
                em.persist(ChatChannelMemberEntity.builder().channelId(channelId).userId(userId)
                        .role(ChannelMemberRole.MEMBER).build());
            }
            return null;
        });
    }

    private void teamAdmin(Long userId, Long teamId) {
        userRole(userId, "ADMIN", teamId);
    }

    private void userRole(Long userId, String roleName, Long teamId) {
        inTx(() -> {
            MembershipTestHelper.insertUserRole(em, userId, roleName, teamId, null);
            return null;
        });
    }

    private void setVisibility(Long teamId, TeamEntity.Visibility visibility) {
        inTx(() -> em.createNativeQuery("UPDATE teams SET visibility = :v WHERE id = :id")
                .setParameter("v", visibility.name()).setParameter("id", teamId).executeUpdate());
    }

    private Long post(Long teamId, Long authorId, String content) {
        Long id = inTx(() -> {
            TimelinePostEntity post = TimelinePostEntity.builder().scopeType(PostScopeType.TEAM).scopeId(teamId)
                    .userId(authorId).content(content).status(PostStatus.PUBLISHED).build();
            em.persist(post);
            em.flush();
            return post.getId();
        });
        postIds.add(id);
        return id;
    }

    private Long thread(Long teamId, Long authorId, String title, String body) {
        Long id = inTx(() -> {
            BulletinThreadEntity thread = BulletinThreadEntity.builder()
                    .scopeType(com.mannschaft.app.bulletin.ScopeType.TEAM).scopeId(teamId)
                    .authorId(authorId).title(title).body(body).build();
            em.persist(thread);
            em.flush();
            return thread.getId();
        });
        threadIds.add(id);
        return id;
    }

    private Long file(Long teamId, Long uploaderId, String name) {
        Long folderId = inTx(() -> {
            SharedFolderEntity folder = SharedFolderEntity.builder().scopeType(FileScopeType.TEAM).teamId(teamId)
                    .name("フォルダ-" + UUID.randomUUID().toString().substring(0, 8)).build();
            em.persist(folder);
            em.flush();
            return folder.getId();
        });
        folderIds.add(folderId);
        Long id = inTx(() -> {
            SharedFileEntity file = SharedFileEntity.builder().folderId(folderId).name(name)
                    .fileKey("shared/test/" + UUID.randomUUID()).fileSize(1024L).contentType("application/pdf")
                    .createdBy(uploaderId).build();
            em.persist(file);
            em.flush();
            return file.getId();
        });
        fileIds.add(id);
        return id;
    }

    private Long activity(Long teamId, Long authorId, String title) {
        Long id = inTx(() -> {
            ActivityResultEntity entity = ActivityResultEntity.builder().scopeType(ActivityScopeType.TEAM)
                    .scopeId(teamId).createdBy(authorId).title(title).activityDate(LocalDate.of(2026, 10, 15))
                    .visibility(ActivityVisibility.PUBLIC).status(ActivityStatus.PUBLISHED).build();
            em.persist(entity);
            em.flush();
            return entity.getId();
        });
        activityIds.add(id);
        return id;
    }

    private Long message(Long teamId, Long senderId, String body) {
        Long channelId = inTx(() -> {
            ChatChannelEntity channel = ChatChannelEntity.builder().channelType(ChannelType.TEAM_PUBLIC)
                    .teamId(teamId).name("ch-" + kw).isPrivate(false).createdBy(senderId).build();
            em.persist(channel);
            em.flush();
            em.persist(ChatChannelMemberEntity.builder().channelId(channel.getId()).userId(senderId)
                    .role(ChannelMemberRole.OWNER).build());
            return channel.getId();
        });
        channelIds.add(channelId);
        return inTx(() -> {
            ChatMessageEntity message = ChatMessageEntity.builder().channelId(channelId).senderId(senderId)
                    .body(body).build();
            em.persist(message);
            em.flush();
            return message.getId();
        });
    }

    private Long article(Long teamId, Long authorId, String title) {
        Long id = inTx(() -> {
            BlogPostEntity post = BlogPostEntity.builder().teamId(teamId).authorId(authorId).title(title)
                    .slug("gs-" + UUID.randomUUID().toString().substring(0, 12)).body("本文")
                    .postType(PostType.BLOG).visibility(Visibility.SUPPORTERS_AND_ABOVE)
                    .status(com.mannschaft.app.cms.PostStatus.PUBLISHED)
                    .publishedAt(LocalDateTime.now(SERVER_ZONE).minusDays(1)).build();
            em.persist(post);
            em.flush();
            return post.getId();
        });
        articleIds.add(id);
        return id;
    }

    /** 結果・件数・メタ・打ち切り種別が同一（存在オラクルを残さない）。 */
    private void assertSameResponse(JsonNode actual, JsonNode expected) {
        assertThat(actual.path("data").path("typeCounts")).isEqualTo(expected.path("data").path("typeCounts"));
        assertThat(actual.path("data").path("results")).isEqualTo(expected.path("data").path("results"));
        assertThat(actual.path("data").path("timedOutTypes")).isEqualTo(expected.path("data").path("timedOutTypes"));
        assertThat(actual.path("meta")).isEqualTo(expected.path("meta"));
    }

    private void ensureFulltextIndex(String table, String index, String columns) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.STATISTICS "
                        + "WHERE table_schema = DATABASE() AND table_name = ? AND index_name = ?",
                Integer.class, table, index);
        if (count == null || count == 0) {
            jdbc.execute("ALTER TABLE " + table + " ADD FULLTEXT INDEX " + index + " " + columns + " WITH PARSER ngram");
        }
    }

    // ------------------------------------------------------------------
    // JDBC 層の束縛値の捕捉（AC-0159-90 の EXPLAIN を、実際に束縛された値で行うため）
    // ------------------------------------------------------------------

    /** 1 回の母集団解決の捕捉結果。 */
    record Captured(List<String> sqls, List<BoundStatement> bound) {
    }

    /** JDBC で実行された文と、その実行時点の束縛値（パラメータ番号順）。 */
    record BoundStatement(String sql, java.util.SortedMap<Integer, Object> params) {

        List<Long> longParams() {
            return params.values().stream().map(v -> ((Number) v).longValue()).toList();
        }

        /** プレースホルダを実際の束縛値で置き換えた文（数値以外は文字列リテラルとして埋める）。 */
        String inlined() {
            StringBuilder out = new StringBuilder();
            int index = 0;
            for (char c : sql.toCharArray()) {
                if (c == '?') {
                    index++;
                    Object value = params.get(index);
                    if (value == null) {
                        throw new IllegalStateException(index + " 番目の束縛値がない: " + sql);
                    }
                    out.append(value instanceof Number ? value.toString()
                            : "'" + value.toString().replace("'", "''") + "'");
                } else {
                    out.append(c);
                }
            }
            assertThat(index).as("束縛値の数とプレースホルダの数が一致すること（%s）", sql).isEqualTo(params.size());
            return out.toString();
        }
    }

    /** 現在スレッドで実行された PreparedStatement を束縛値付きで記録する測定窓。 */
    static final class BindCapture implements AutoCloseable {
        private static final ThreadLocal<List<BoundStatement>> ACTIVE = new ThreadLocal<>();
        private final List<BoundStatement> statements = new ArrayList<>();

        static BindCapture open() {
            if (ACTIVE.get() != null) {
                throw new IllegalStateException("束縛値の捕捉は入れ子にできない");
            }
            BindCapture capture = new BindCapture();
            ACTIVE.set(capture.statements);
            return capture;
        }

        List<BoundStatement> statements() {
            return List.copyOf(statements);
        }

        @Override
        public void close() {
            ACTIVE.remove();
        }

        static void record(String sql, java.util.SortedMap<Integer, Object> params) {
            List<BoundStatement> sink = ACTIVE.get();
            if (sink != null && sql != null) {
                sink.add(new BoundStatement(sql, new java.util.TreeMap<>(params)));
            }
        }
    }

    /** DataSource を包み、PreparedStatement の束縛値を {@link BindCapture} へ流す（測定窓の外では何もしない）。 */
    @TestConfiguration
    static class BindCaptureConfig {

        @Bean
        static BeanPostProcessor globalSearchBindCaptureDataSourceWrapper() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    if (bean instanceof DataSource ds && !(bean instanceof BindCapturingDataSource)) {
                        return new BindCapturingDataSource(ds);
                    }
                    return bean;
                }
            };
        }
    }

    /** 束縛値を捕捉する DataSource（標準 JDK の動的プロキシだけで包む。二重に包まれた接続は記録しない）。 */
    static final class BindCapturingDataSource extends org.springframework.jdbc.datasource.DelegatingDataSource {

        BindCapturingDataSource(DataSource delegate) {
            super(delegate);
        }

        @Override
        public Connection getConnection() throws SQLException {
            return wrap(super.getConnection());
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return wrap(super.getConnection(username, password));
        }

        private static Connection wrap(Connection real) {
            if (Proxy.isProxyClass(real.getClass()) && Proxy.getInvocationHandler(real) instanceof ConnectionHandler) {
                return real;
            }
            return (Connection) Proxy.newProxyInstance(BindCapturingDataSource.class.getClassLoader(),
                    new Class<?>[] {Connection.class}, new ConnectionHandler(real));
        }
    }

    private record ConnectionHandler(Connection real) implements InvocationHandler {
        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            Object result = invokeReal(real, method, args);
            if (method.getName().equals("prepareStatement") && args != null && args.length > 0
                    && args[0] instanceof String sql && result instanceof PreparedStatement ps) {
                return Proxy.newProxyInstance(BindCapturingDataSource.class.getClassLoader(),
                        new Class<?>[] {PreparedStatement.class}, new StatementHandler(ps, sql));
            }
            return result;
        }
    }

    private static final class StatementHandler implements InvocationHandler {
        private final PreparedStatement real;
        private final String sql;
        private final java.util.SortedMap<Integer, Object> params = new java.util.TreeMap<>();

        StatementHandler(PreparedStatement real, String sql) {
            this.real = real;
            this.sql = sql;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if (name.startsWith("set") && args != null && args.length >= 2 && args[0] instanceof Integer index
                    && !name.equals("setNull")) {
                params.put(index, args[1]);
            } else if (name.equals("clearParameters")) {
                params.clear();
            } else if (name.startsWith("execute")) {
                BindCapture.record(sql, params);
            }
            return invokeReal(real, method, args);
        }
    }

    private static Object invokeReal(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
