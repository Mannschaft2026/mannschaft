package com.mannschaft.app.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.support.test.MembershipTestHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261218-1621 PR3（試練・red 先行）: 横断検索 ARTICLE 種別で退会者の旧ユーザー ID を外へ出さない。
 *
 * <p><b>退会者</b>（陣立て書「退会者判定」）: users 行が無い（パージ済み＝物理削除）／{@code deleted_at} あり
 * （退会受付中）／ID 0。凍結（{@code status=FROZEN}・未退会）は対象外。</p>
 *
 * <p>受け入れ条件:</p>
 * <ul>
 *   <li>AC-4: 退会者が書いたチーム/組織記事のヒットの {@code author.id} が null で、表示名・アバターに本人の情報を出さない。
 *       旧 ID を {@code authorId} に指定した作者検索は件数（typeCounts / meta.total）も本体（results）も 0 で一致する。
 *       有効な作者の検索・所属範囲・順序・ページングは従来どおり。</li>
 *   <li>AC-7: 全作者が退会者・0・null のページ、同じ退会者の重複でも 500 にならない。</li>
 *   <li>AC-8: 退会受付→取消→再退会の各時点（取消後は ID が戻る）、凍結は対象外、最終ページ・範囲外ページ。</li>
 *   <li>AC-9（一部欠損）: 退会者と有効作者が混在するページでは退会者だけ匿名化する。照会例外の伝播は
 *       {@link GlobalSearchContributorFailureIT}（構成キーを増やさないため同居）。</li>
 *   <li>AC-10: 未ログイン（401 は現状どおり）・他テナント・SYSTEM_ADMIN の境界は従来どおりで、どの閲覧者にも旧 ID を出さない。</li>
 *   <li>AC-11: 作者の追加照会は返却ページ単位で一括（作者数に比例しない）。作者が全 null・0 のページでは users を照会しない。</li>
 * </ul>
 *
 * <p><b>起動方式</b>: 基底 {@link AbstractGlobalSearchIT}（実 MySQL・{@code @AutoConfigureMockMvc} の実 Security・実 JWT）。
 * 退会状態は users 行への SQL で作る（受付中＝{@code deleted_at} 設定、パージ済み＝行の物理削除）。
 * 照会回数は {@link SqlIntentCounter}（{@code application-test.yml} で常時登録の StatementInspector）の全スレッド捕捉で数える
 * （検索は種別ごとに別スレッドで走るため現在スレッド限定の捕捉は使えない）。全スレッドを数えるので {@link Isolated}。</p>
 */
@Isolated
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261218-1621 PR3 横断検索 ARTICLE の退会者 ID 秘匿（試練）")
class GlobalSearchArticleWithdrawnAuthorIT extends AbstractGlobalSearchIT {

    private static final String CONSONANTS = "bcdfghjklmnpqrstvwxz";
    private static final String ARTICLE = "ARTICLE";
    private static final ZoneId SERVER_ZONE = ZoneId.of("Asia/Tokyo");
    private static final Pattern SELECT_USERS = Pattern.compile("^\\s*select\\b.*\\b(from|join)\\s+users\\b",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    @Autowired private JdbcTemplate jdbc;

    private final List<Long> createdArticleIds = new ArrayList<>();

    @BeforeEach
    void prepare() {
        ensureFulltextIndex();
        kw = newKeyword();
    }

    @AfterEach
    void cleanUpArticles() {
        inTx(() -> {
            for (Long id : createdArticleIds) {
                em.createNativeQuery("DELETE FROM blog_posts WHERE id = :id").setParameter("id", id).executeUpdate();
            }
            return null;
        });
        createdArticleIds.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-4: author.id を出さない・旧 ID の作者検索で取れない
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-4 退会者の作者 ID")
    class AuthorId {

        @Test
        @DisplayName("AC-4: 退会受付中（deleted_at あり）の作者のチーム記事は、ヒットに出るが author.id は null で本人の表示名も出さない")
        void AC4_受付中の作者はauthorIdがnull() throws Exception {
            Long team = privateTeam("W1-" + kw);
            Long me = viewer("w1-me");
            teamMember(me, team);
            String realName = "受付中作者-" + kw;
            Long author = user(realName, null, false);
            Long article = teamArticle(team, author, Visibility.MEMBERS_ONLY, kw + " 受付中の作者の記事");
            requestWithdrawal(author);

            JsonNode body = search(me, kw, ARTICLE);
            assertVisibleCount(body, article, 1);
            assertAnonymized(hitOf(body, article), author, realName);
        }

        @Test
        @DisplayName("AC-4: パージ済み（users 行が物理削除）の作者の組織記事は、ヒットに出るが author.id は null")
        void AC4_パージ済み作者はauthorIdがnull() throws Exception {
            Long org = privateOrg("W2-" + kw);
            Long me = viewer("w2-me");
            orgMember(me, org);
            String realName = "パージ作者-" + kw;
            Long author = user(realName, null, false);
            Long article = orgArticle(org, author, Visibility.SCOPE_AFFILIATED, kw + " パージ済み作者の記事");
            purge(author);

            JsonNode body = search(me, kw, ARTICLE);
            assertVisibleCount(body, article, 1);
            assertAnonymized(hitOf(body, article), author, realName);
        }

        @Test
        @DisplayName("AC-4: 退会受付中の旧 ID を authorId に指定すると、概要の typeCounts・詳細の typeCounts / meta.total / results がすべて 0（件数と本体の判定が一致）")
        void AC4_受付中の旧IDで作者検索できない() throws Exception {
            Long team = privateTeam("W3-" + kw);
            Long me = viewer("w3-me");
            teamMember(me, team);
            Long author = user("旧ID受付中-" + kw, null, false);
            teamArticle(team, author, Visibility.MEMBERS_ONLY, kw + " 旧IDの記事1");
            teamArticle(team, author, Visibility.MEMBERS_ONLY, kw + " 旧IDの記事2");
            requestWithdrawal(author);

            assertAuthorSearchEmpty(me, author);
        }

        @Test
        @DisplayName("AC-4: パージ済みの旧 ID を authorId に指定しても件数・本体とも 0")
        void AC4_パージ済みの旧IDで作者検索できない() throws Exception {
            Long team = privateTeam("W4-" + kw);
            Long me = viewer("w4-me");
            teamMember(me, team);
            Long author = user("旧IDパージ-" + kw, null, false);
            teamArticle(team, author, Visibility.MEMBERS_ONLY, kw + " パージ旧IDの記事");
            purge(author);

            assertAuthorSearchEmpty(me, author);
        }

        @Test
        @DisplayName("AC-4（対照）: 有効な作者は author.id・表示名が従来どおり出て、authorId 指定の作者検索も件数と本体が一致する")
        void AC4_有効作者は従来どおり() throws Exception {
            Long team = privateTeam("W5-" + kw);
            Long me = viewer("w5-me");
            teamMember(me, team);
            String name = "有効作者-" + kw;
            Long author = user(name, null, false);
            Long other = user("別の有効作者-" + kw, null, false);
            Long a1 = teamArticle(team, author, Visibility.MEMBERS_ONLY, kw + " 有効作者の記事1");
            Long a2 = teamArticle(team, author, Visibility.MEMBERS_ONLY, kw + " 有効作者の記事2");
            teamArticle(team, other, Visibility.MEMBERS_ONLY, kw + " 別作者の記事");

            JsonNode hit = hitOf(search(me, kw, ARTICLE), a1);
            assertThat(hit.path("author").path("id").asLong()).isEqualTo(author);
            assertThat(hit.path("author").path("displayName").asText()).isEqualTo(name);

            JsonNode byAuthor = search(me, Map.of("q", kw, "type", ARTICLE, "authorId", author.toString()));
            assertThat(resultIds(byAuthor, ARTICLE)).containsExactlyInAnyOrder(a1, a2);
            assertThat(typeCount(byAuthor, ARTICLE)).isEqualTo(2);
            assertThat(byAuthor.path("meta").path("total").asLong()).isEqualTo(2);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-7 / AC-9（一部欠損）: 空・null・混在
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-7 / AC-9 空・null・混在")
    class EmptyAndMixed {

        @Test
        @DisplayName("AC-7: 全作者が退会者（受付中・パージ済み・ID 0・作者 null・同じ退会者の重複）のページでも 200 で、どのヒットにも author.id を出さない")
        void AC7_全作者が退会者のページで500にならない() throws Exception {
            Long team = privateTeam("E1-" + kw);
            Long me = viewer("e1-me");
            teamMember(me, team);
            Long pending = user("全退会受付-" + kw, null, false);
            Long purged = user("全退会パージ-" + kw, null, false);
            Set<Long> ids = new HashSet<>();
            ids.add(teamArticle(team, pending, Visibility.MEMBERS_ONLY, kw + " 受付中1"));
            ids.add(teamArticle(team, pending, Visibility.MEMBERS_ONLY, kw + " 受付中2（重複）"));
            ids.add(teamArticle(team, purged, Visibility.MEMBERS_ONLY, kw + " パージ"));
            ids.add(teamArticle(team, 0L, Visibility.MEMBERS_ONLY, kw + " ID0"));
            ids.add(teamArticle(team, null, Visibility.MEMBERS_ONLY, kw + " 作者null"));
            requestWithdrawal(pending);
            purge(purged);

            JsonNode body = search(me, Map.of("q", kw, "type", ARTICLE, "size", "20"));
            assertThat(resultIds(body, ARTICLE)).containsExactlyInAnyOrderElementsOf(ids);
            assertThat(typeCount(body, ARTICLE)).isEqualTo(5);
            for (JsonNode r : body.path("data").path("results")) {
                assertThat(r.path("author").hasNonNull("id"))
                        .as("退会者・0・null の作者は author.id を出さない（ヒット: %s）", r).isFalse();
            }
        }

        @Test
        @DisplayName("AC-9（一部欠損）/AC-4: 退会者と有効作者が混在するページでは退会者のヒットだけ author.id が null、有効作者は ID と表示名が出る")
        void AC9_混在ページは退会者だけ匿名化() throws Exception {
            Long team = privateTeam("E2-" + kw);
            Long me = viewer("e2-me");
            teamMember(me, team);
            String activeName = "混在有効-" + kw;
            Long active = user(activeName, null, false);
            String pendingName = "混在受付-" + kw;
            Long pending = user(pendingName, null, false);
            String purgedName = "混在パージ-" + kw;
            Long purged = user(purgedName, null, false);
            Long aActive = teamArticle(team, active, Visibility.MEMBERS_ONLY, kw + " 有効");
            Long aPending = teamArticle(team, pending, Visibility.MEMBERS_ONLY, kw + " 受付中");
            Long aPurged = teamArticle(team, purged, Visibility.MEMBERS_ONLY, kw + " パージ");
            requestWithdrawal(pending);
            purge(purged);

            JsonNode body = search(me, kw, ARTICLE);
            assertThat(typeCount(body, ARTICLE)).isEqualTo(3);
            JsonNode activeHit = hitOf(body, aActive);
            assertThat(activeHit.path("author").path("id").asLong()).isEqualTo(active);
            assertThat(activeHit.path("author").path("displayName").asText()).isEqualTo(activeName);
            assertAnonymized(hitOf(body, aPending), pending, pendingName);
            assertAnonymized(hitOf(body, aPurged), purged, purgedName);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-8: 境界値
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-8 境界値")
    class Boundaries {

        @Test
        @DisplayName("AC-8: 退会受付→取消→再退会。受付中は ID を出さず作者検索も 0、取消後は author.id が戻り作者検索で取れる、再退会でまた出さない")
        void AC8_受付取消再退会() throws Exception {
            Long team = privateTeam("B1-" + kw);
            Long me = viewer("b1-me");
            teamMember(me, team);
            String name = "取消作者-" + kw;
            Long author = user(name, null, false);
            Long article = teamArticle(team, author, Visibility.MEMBERS_ONLY, kw + " 取消作者の記事");

            requestWithdrawal(author);
            assertAnonymized(hitOf(search(me, kw, ARTICLE), article), author, name);
            assertAuthorSearchEmpty(me, author);

            cancelWithdrawal(author);
            JsonNode restored = search(me, kw, ARTICLE);
            assertThat(hitOf(restored, article).path("author").path("id").asLong())
                    .as("取消後は ID が戻る").isEqualTo(author);
            JsonNode byAuthor = search(me, Map.of("q", kw, "type", ARTICLE, "authorId", author.toString()));
            assertThat(resultIds(byAuthor, ARTICLE)).containsExactly(article);
            assertThat(byAuthor.path("meta").path("total").asLong()).isEqualTo(1);

            requestWithdrawal(author);
            assertAnonymized(hitOf(search(me, kw, ARTICLE), article), author, name);
            assertAuthorSearchEmpty(me, author);
        }

        @Test
        @DisplayName("AC-8: 凍結（FROZEN・未退会）の作者は対象外で、author.id も作者検索も従来どおり")
        void AC8_凍結ユーザーは対象外() throws Exception {
            Long team = privateTeam("B2-" + kw);
            Long me = viewer("b2-me");
            teamMember(me, team);
            Long frozen = user("凍結作者-" + kw, null, false);
            Long article = teamArticle(team, frozen, Visibility.MEMBERS_ONLY, kw + " 凍結作者の記事");
            nativeUpdate("UPDATE users SET status = 'FROZEN' WHERE id = :id", frozen);

            assertThat(hitOf(search(me, kw, ARTICLE), article).path("author").path("id").asLong()).isEqualTo(frozen);
            JsonNode byAuthor = search(me, Map.of("q", kw, "type", ARTICLE, "authorId", frozen.toString()));
            assertThat(resultIds(byAuthor, ARTICLE)).containsExactly(article);
            assertThat(typeCount(byAuthor, ARTICLE)).isEqualTo(1);
        }

        @Test
        @DisplayName("AC-8 / AC-4: 退会者と有効作者が混在する 7 件を size=3 で送ると、各ページの meta.total は 7、最終ページ（1 件）・範囲外ページ（0 件）も 200 で、退会者の ID はどのページにも出ず、ページ間で重複・欠落がない")
        void AC8_最終ページと範囲外ページ() throws Exception {
            Long team = privateTeam("B3-" + kw);
            Long me = viewer("b3-me");
            teamMember(me, team);
            Long active = user("頁有効-" + kw, null, false);
            Long pending = user("頁受付-" + kw, null, false);
            Long purged = user("頁パージ-" + kw, null, false);
            Set<Long> all = new HashSet<>();
            Set<Long> withdrawnArticles = new HashSet<>();
            for (int i = 0; i < 7; i++) {
                Long author = i % 3 == 0 ? active : i % 3 == 1 ? pending : purged;
                Long id = teamArticle(team, author, Visibility.MEMBERS_ONLY, kw + " 頁" + i);
                all.add(id);
                if (!author.equals(active)) {
                    withdrawnArticles.add(id);
                }
            }
            requestWithdrawal(pending);
            purge(purged);

            List<Long> collected = new ArrayList<>();
            for (int page = 0; page < 3; page++) {
                JsonNode detail = search(me, Map.of("q", kw, "type", ARTICLE, "page", String.valueOf(page),
                        "size", "3"));
                assertThat(detail.path("meta").path("total").asLong()).isEqualTo(7);
                for (JsonNode r : detail.path("data").path("results")) {
                    Long id = r.path("id").asLong();
                    collected.add(id);
                    if (withdrawnArticles.contains(id)) {
                        assertThat(r.path("author").hasNonNull("id")).as("退会者のヒット: %s", r).isFalse();
                    } else {
                        assertThat(r.path("author").path("id").asLong()).isEqualTo(active);
                    }
                }
            }
            assertThat(collected).hasSize(7).containsExactlyInAnyOrderElementsOf(all);

            JsonNode outOfRange = search(me, Map.of("q", kw, "type", ARTICLE, "page", "5", "size", "3"));
            assertThat(resultIds(outOfRange, ARTICLE)).isEmpty();
            assertThat(outOfRange.path("meta").path("total").asLong()).isEqualTo(7);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-10: 認可境界（従来どおり＋どの閲覧者にも旧 ID を出さない）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-10 認可境界")
    class Authorization {

        @Test
        @DisplayName("AC-10: 未ログインの横断検索は現状どおり 401（旧 ID を authorId に指定しても同じ）")
        void AC10_未ログインは401() throws Exception {
            Long author = user("未ログイン境界-" + kw, null, false);
            requestWithdrawal(author);
            http(get(SEARCH).param("q", kw), null).andExpect(status().isUnauthorized());
            http(get(SEARCH).param("q", kw).param("type", ARTICLE).param("authorId", author.toString()), null)
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("AC-10: 他テナント（別チームの所属者）は退会者の旧 ID を指定しても記事を件数ごと取れない（所属範囲は従来どおり）。所属者でも作者検索は 0")
        void AC10_他テナントは旧IDで取れない() throws Exception {
            Long team = privateTeam("Z1-" + kw);
            Long otherTeam = privateTeam("Z1O-" + kw);
            Long insider = viewer("z1-insider");
            teamMember(insider, team);
            Long outsider = viewer("z1-outsider");
            teamMember(outsider, otherTeam);
            teamAdmin(outsider, otherTeam);
            Long author = user("他テナント境界-" + kw, null, false);
            Long article = teamArticle(team, author, Visibility.MEMBERS_ONLY, kw + " 他テナント境界の記事");
            requestWithdrawal(author);

            JsonNode outsiderBody = search(outsider, Map.of("q", kw, "type", ARTICLE, "authorId", author.toString()));
            assertNothingVisible(outsiderBody, ARTICLE);
            assertNothingVisible(search(outsider, kw, ARTICLE), ARTICLE);

            assertVisibleCount(search(insider, kw, ARTICLE), article, 1);
            assertAuthorSearchEmpty(insider, author);
        }

        @Test
        @DisplayName("AC-10: SYSTEM_ADMIN は従来どおりバイパスせず（公開チームの PUBLIC 記事だけ見える）、見える記事の退会者 author.id は null・旧 ID の作者検索は 0")
        void AC10_SYSTEM_ADMINにも旧IDを出さない() throws Exception {
            Long pubTeam = publicTeam("Z2P-" + kw);
            Long privTeam = privateTeam("Z2-" + kw);
            Long admin = viewer("z2-sysadmin");
            inTx(() -> {
                MembershipTestHelper.insertUserRole(em, admin, "SYSTEM_ADMIN", null, null);
                return null;
            });
            String name = "SA境界作者-" + kw;
            Long author = user(name, null, false);
            Long open = teamArticle(pubTeam, author, Visibility.PUBLIC, kw + " 公開記事");
            teamArticle(privTeam, author, Visibility.MEMBERS_ONLY, kw + " 非公開チームの記事");
            requestWithdrawal(author);

            JsonNode body = search(admin, kw, ARTICLE);
            assertThat(resultIds(body, ARTICLE)).containsExactly(open);
            assertThat(typeCount(body, ARTICLE)).isEqualTo(1);
            assertAnonymized(hitOf(body, open), author, name);
            assertAuthorSearchEmpty(admin, author);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-11: 照会回数
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-11 照会回数")
    class QueryCount {

        @Test
        @DisplayName("AC-11: 作者 1 人のページと作者 8 人（有効・受付中・パージ済みの混在）のページで users の SELECT 本数が同じ（作者数に比例しない）。"
                + "ヒット 0 件と比べた増分は既存の表示名・アバター解決（2 回）＋退会判定（最大 1 回）以内")
        void AC11_作者数に比例しない() throws Exception {
            Long team = privateTeam("Q1-" + kw);
            Long me = viewer("q1-me");
            teamMember(me, team);

            String none = newKeyword();
            long baseline = usersSelectsOf(me, none);

            String single = newKeyword();
            Long solo = user("単独作者-" + single, null, false);
            for (int i = 0; i < 8; i++) {
                teamArticle(team, solo, Visibility.MEMBERS_ONLY, single + " 単独" + i);
            }
            long one = usersSelectsOf(me, single);

            String many = newKeyword();
            List<Long> authors = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                Long a = user("多作者" + i + "-" + many, null, false);
                authors.add(a);
                teamArticle(team, a, Visibility.MEMBERS_ONLY, many + " 多作者" + i);
            }
            requestWithdrawal(authors.get(1));
            requestWithdrawal(authors.get(2));
            purge(authors.get(3));
            purge(authors.get(4));
            long eight = usersSelectsOf(me, many);

            assertThat(eight).as("作者数に比例しない（1 人: %d, 8 人: %d）", one, eight).isEqualTo(one);
            assertThat(eight - baseline).as("ページ単位の追加照会（基準: %d, 8 人: %d）", baseline, eight)
                    .isLessThanOrEqualTo(3);
        }

        @Test
        @DisplayName("AC-11: 作者が全 null・0 のページでは作者の照会をしない（ヒット 0 件の検索と users の SELECT 本数が同じ）")
        void AC11_全nullと0なら照会しない() throws Exception {
            Long team = privateTeam("Q2-" + kw);
            Long me = viewer("q2-me");
            teamMember(me, team);

            // 閲覧者のロケール・タイムゾーン解決（users の SELECT）はヒットが 1 件以上あるときの初回だけ走るため、
            // 作者と無関係なその初回分が差に混ざらないよう、先にヒットのある検索で温めてから基準を測る
            String warm = newKeyword();
            teamArticle(team, null, Visibility.MEMBERS_ONLY, warm + " 温め");
            search(me, Map.of("q", warm, "type", ARTICLE, "size", "20"));

            String none = newKeyword();
            long baseline = usersSelectsOf(me, none);

            String nulls = newKeyword();
            for (int i = 0; i < 4; i++) {
                teamArticle(team, i % 2 == 0 ? null : 0L, Visibility.MEMBERS_ONLY, nulls + " null作者" + i);
            }
            long allNull = usersSelectsOf(me, nulls);

            assertThat(allNull).isEqualTo(baseline);
        }

        /** 詳細検索（ARTICLE・size=20）1 回で発行された users の SELECT 本数（全スレッド）。 */
        private long usersSelectsOf(Long viewer, String keyword) throws Exception {
            // 直前の fixture の後始末・非同期処理が落ち着くのを待たずに数えないよう、計測窓は検索 1 回だけに絞る
            SqlIntentCounter.reset();
            JsonNode body = search(viewer, Map.of("q", keyword, "type", ARTICLE, "size", "20"));
            List<String> sqls = SqlIntentCounter.capturedSqls();
            assertThat(body.path("data").path("timedOutTypes").size()).as("計測中に種別の打ち切りがない").isZero();
            return sqls.stream().filter(s -> SELECT_USERS.matcher(s.toLowerCase(Locale.ROOT)).find()).count();
        }
    }

    // ------------------------------------------------------------------
    // 判定
    // ------------------------------------------------------------------

    /** 退会者のヒット: author.id が null（キー無しを含む）、本人の表示名・アバターを出さない、旧 ID をヒットのどこにも埋めない。 */
    private void assertAnonymized(JsonNode hit, Long oldId, String realName) {
        JsonNode author = hit.path("author");
        assertThat(author.hasNonNull("id")).as("退会者の author.id は null（ヒット: %s）", hit).isFalse();
        assertThat(author.hasNonNull("avatarUrl")).as("退会者のアバターを出さない（ヒット: %s）", hit).isFalse();
        assertThat(hit.toString()).as("本人の表示名を出さない").doesNotContain(realName);
        assertThat(hit.path("url").asText()).as("遷移先に旧 ID を埋めない").doesNotContain("userId=" + oldId);
    }

    /** 旧 ID の作者検索: 概要の typeCounts・詳細の typeCounts / meta.total / results がすべて 0。 */
    private void assertAuthorSearchEmpty(Long viewer, Long oldId) throws Exception {
        JsonNode overview = search(viewer, Map.of("q", kw, "authorId", oldId.toString()));
        assertThat(resultIds(overview, ARTICLE)).as("概要の結果に出ない").isEmpty();
        assertThat(typeCount(overview, ARTICLE)).as("概要の件数に数えない").isZero();
        JsonNode detail = search(viewer, Map.of("q", kw, "type", ARTICLE, "authorId", oldId.toString()));
        assertThat(resultIds(detail, ARTICLE)).as("詳細の結果に出ない").isEmpty();
        assertThat(typeCount(detail, ARTICLE)).as("詳細の件数に数えない").isZero();
        assertThat(detail.path("meta").path("total").asLong()).as("meta.total も 0（件数と本体の判定一致）").isZero();
    }

    private void assertVisibleCount(JsonNode body, Long id, long expected) {
        assertThat(resultIds(body, ARTICLE)).contains(id);
        assertThat(typeCount(body, ARTICLE)).isEqualTo(expected);
    }

    private JsonNode hitOf(JsonNode body, Long id) {
        for (JsonNode r : body.path("data").path("results")) {
            if (ARTICLE.equals(r.path("type").asText()) && r.path("id").asLong() == id) {
                return r;
            }
        }
        throw new AssertionError("ARTICLE id=" + id + " が結果に無い（応答: " + body + "）");
    }

    // ------------------------------------------------------------------
    // fixture
    // ------------------------------------------------------------------

    /** 退会受付（users.deleted_at を設定。行は残る）。 */
    private void requestWithdrawal(Long userId) {
        nativeUpdate("UPDATE users SET deleted_at = NOW() WHERE id = :id", userId);
    }

    /** 退会取消（users.deleted_at を戻す）。 */
    private void cancelWithdrawal(Long userId) {
        nativeUpdate("UPDATE users SET deleted_at = NULL WHERE id = :id", userId);
    }

    /** パージ（users 行の物理削除。AccountPurgeService と同じ最終状態。記事の author_id は孤児 ID のまま残る）。 */
    private void purge(Long userId) {
        inTx(() -> {
            em.createNativeQuery("DELETE FROM user_roles WHERE user_id = :id").setParameter("id", userId).executeUpdate();
            em.createNativeQuery("DELETE FROM memberships WHERE user_id = :id").setParameter("id", userId).executeUpdate();
            em.createNativeQuery("DELETE FROM users WHERE id = :id").setParameter("id", userId).executeUpdate();
            return null;
        });
    }

    private void teamAdmin(Long userId, Long teamId) {
        inTx(() -> {
            MembershipTestHelper.insertUserRole(em, userId, "ADMIN", teamId, null);
            return null;
        });
    }

    private Long teamArticle(Long teamId, Long authorId, Visibility visibility, String title) {
        return article(teamId, null, authorId, visibility, title);
    }

    private Long orgArticle(Long orgId, Long authorId, Visibility visibility, String title) {
        return article(null, orgId, authorId, visibility, title);
    }

    /** 公開済み（PUBLISHED・公開日時は前日）の記事を commit する。 */
    private Long article(Long teamId, Long orgId, Long authorId, Visibility visibility, String title) {
        Long id = inTx(() -> {
            BlogPostEntity post = BlogPostEntity.builder().teamId(teamId).organizationId(orgId).authorId(authorId)
                    .title(title).slug("gs-" + UUID.randomUUID().toString().substring(0, 12)).body("本文 " + title)
                    .postType(PostType.BLOG).visibility(visibility).status(PostStatus.PUBLISHED)
                    .publishedAt(LocalDateTime.now(SERVER_ZONE).minusDays(1)).build();
            em.persist(post);
            em.flush();
            return post.getId();
        });
        createdArticleIds.add(id);
        return id;
    }

    /** ngram のストップワードを含まない子音だけの一意キーワード。 */
    private static String newKeyword() {
        StringBuilder sb = new StringBuilder("zq");
        for (int i = 0; i < 8; i++) {
            sb.append(CONSONANTS.charAt(ThreadLocalRandom.current().nextInt(CONSONANTS.length())));
        }
        return sb.toString();
    }

    private void ensureFulltextIndex() {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.STATISTICS "
                        + "WHERE table_schema = DATABASE() AND table_name = 'blog_posts' "
                        + "AND index_name = 'ft_bp_title_body'",
                Integer.class);
        if (count == null || count == 0) {
            jdbc.execute("ALTER TABLE blog_posts ADD FULLTEXT INDEX ft_bp_title_body (title, body) WITH PARSER ngram");
        }
    }
}
