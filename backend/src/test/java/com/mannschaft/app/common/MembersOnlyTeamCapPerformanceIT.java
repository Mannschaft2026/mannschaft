package com.mannschaft.app.common;

import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.BoundSqlCapture;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-Z: 親チーム上限の性能の番人（F00 §20.7・AC-0159-90）。
 *
 * <p>主手段は問い合わせ本数の番人と EXPLAIN の索引確認（精査 M-7）。</p>
 * <ul>
 *   <li>Resolver の一括判定 {@code filterAccessible} と門の一括判定 {@code filterAccessibleTeamIds} は、対象件数（10 件と 1,000 件）・
 *       チーム数（1 と 100）で発行する問い合わせの本数が変わらず、非公開チームの判定（{@code teams} の主キー IN）は各 1 本。</li>
 *   <li>非公開チームの判定は、実際に束縛された値のまま EXPLAIN して {@code teams} を主キー（{@code PRIMARY}）または可視性索引
 *       （{@code idx_teams_visibility}）のキー検索・範囲検索（{@code const} / {@code eq_ref} / {@code ref} / {@code range}）で引く。</li>
 *   <li>補助: 1,000 チーム × 100 コンテンツの試験データで {@code filterAccessible} の p95 を記録する（閾値は設けない。回帰比較用に
 *       {@code build/scope-content-perf/p95.tsv} へ追記する）。10 万件を作るため {@code @Tag("perf")}（専用タスク {@code perfTest}）
 *       でだけ走らせ、通常の CI の本数・EXPLAIN の番人を重くしない。</li>
 * </ul>
 * <p>通知一覧の本数は {@code NotificationTeamContentCapIT}、検索の母集団解決は {@code GlobalSearchTeamContentMembersOnlyCapIT} が固定する。</p>
 *
 * <p>作ったデータ（チーム・アルバム・在籍・利用者）は slug の接頭辞と利用者 ID で特定し、後始末で全て消す。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-Z 親チーム上限の性能の番人（AC-0159-90）")
class MembersOnlyTeamCapPerformanceIT extends AbstractMySqlIntegrationTest {

    /** 試験データのチーム数（p95 の 1,000 チームと、EXPLAIN の選択率を本番に近づける分を兼ねる）。 */
    private static final int TEAM_COUNT = 3_000;
    /** p95 を測るチーム数とチームあたりのコンテンツ数（F00 AC-0159-90 の 1,000 チーム × 100 コンテンツ）。 */
    private static final int P95_TEAMS = 1_000;
    private static final int P95_CONTENTS_PER_TEAM = 100;
    private static final int P95_RUNS = 30;
    private static final Path P95_OUT = Paths.get("build", "scope-content-perf", "p95.tsv");

    @Autowired private ContentVisibilityChecker contentVisibilityChecker;
    @Autowired private ScopeContentAccessGate scopeContentAccessGate;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
    @PersistenceContext private EntityManager em;

    private TransactionTemplate tx;
    private String slugPrefix;
    private Long viewer;
    /** slug の連番順のチーム ID（0 番から）。 */
    private List<Long> teams;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        slugPrefix = "c59perf-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10) + "-";
        viewer = 9_597_000_000L + ThreadLocalRandom.current().nextLong(0, 900_000L);
        tx.executeWithoutResult(t -> {
            MembershipTestHelper.insertActiveUser(em, viewer);
            // 連番 0..TEAM_COUNT-1 のチームを 1 文で作る（行ごとの INSERT を TEAM_COUNT 本撃たない）
            em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                            + "created_at, updated_at) "
                            + "SELECT CONCAT('性能試練', s.n), IF(MOD(s.n, 2) = 0, 'MEMBERS_AND_ABOVE', 'SUPPORTERS_AND_ABOVE'), "
                            + "1, 0, 0, CONCAT(:prefix, LPAD(s.n, 5, '0')), UTC_TIMESTAMP(), UTC_TIMESTAMP() "
                            + "FROM (" + sequence() + ") s WHERE s.n < :count")
                    .setParameter("prefix", slugPrefix).setParameter("count", TEAM_COUNT).executeUpdate();
            List<?> ids = em.createNativeQuery("SELECT id FROM teams WHERE slug LIKE :p ORDER BY slug")
                    .setParameter("p", slugPrefix + "%").getResultList();
            teams = ids.stream().map(id -> ((Number) id).longValue()).toList();
            // 閲覧者は先頭 P95_TEAMS チームのサポーター（非公開チームでは上限の判定が要る側）。roles の種行は helper が用意する
            MembershipTestHelper.insertMembership(em, viewer, ScopeType.TEAM, teams.get(0), RoleKind.SUPPORTER);
            em.createNativeQuery("INSERT INTO memberships (user_id, scope_type, scope_id, role_kind, joined_at, created_at, "
                            + "updated_at) SELECT :u, 'TEAM', t.id, 'SUPPORTER', UTC_TIMESTAMP(), UTC_TIMESTAMP(), "
                            + "UTC_TIMESTAMP() FROM teams t WHERE t.id IN (:ids)")
                    .setParameter("u", viewer).setParameter("ids", teams.subList(1, P95_TEAMS)).executeUpdate();
            // 本数の番人用: 先頭 100 チームにそれぞれ 100 件のアルバム（計 1 万件。1 チーム 100 件・100 チーム 1,000 件を取り出せる）
            insertAlbums(teams.subList(0, 100), 0, P95_CONTENTS_PER_TEAM);
        });
        jdbc.execute("ANALYZE TABLE teams");
    }

    @AfterEach
    void tearDown() {
        if (teams == null) {
            return;
        }
        tx.executeWithoutResult(t -> {
            for (List<Long> chunk : chunks(teams, 1_000)) {
                em.createNativeQuery("DELETE FROM photo_albums WHERE team_id IN (:ids)").setParameter("ids", chunk)
                        .executeUpdate();
                em.createNativeQuery("DELETE FROM memberships WHERE scope_type = 'TEAM' AND scope_id IN (:ids)")
                        .setParameter("ids", chunk).executeUpdate();
                em.createNativeQuery("DELETE FROM teams WHERE id IN (:ids)").setParameter("ids", chunk).executeUpdate();
            }
            em.createNativeQuery("DELETE FROM memberships WHERE user_id = :u").setParameter("u", viewer).executeUpdate();
            em.createNativeQuery("DELETE FROM users WHERE id = :u").setParameter("u", viewer).executeUpdate();
        });
    }

    @Test
    @DisplayName("V-0159-90-1: filterAccessible は対象件数（10 件と 1,000 件）・チーム数（1 と 100）で問い合わせの本数が変わらず、非公開チームの判定は各 1 本")
    void filterAccessibleの本数は件数とチーム数に比例しない() {
        List<Long> tenInOne = albums(teams.subList(0, 1), 10);
        List<Long> hundredInOne = albums(teams.subList(0, 1), 100);
        List<Long> hundredInHundred = albums(teams.subList(0, 100), 1);
        List<Long> thousandInHundred = albums(teams.subList(0, 100), 10);
        assertThat(tenInOne).hasSize(10);
        assertThat(hundredInOne).hasSize(100);
        assertThat(thousandInHundred).hasSize(1_000);

        Captured a = capture(() -> contentVisibilityChecker.filterAccessible(ReferenceType.PHOTO_ALBUM, tenInOne, viewer));
        Captured b = capture(() -> contentVisibilityChecker.filterAccessible(ReferenceType.PHOTO_ALBUM, hundredInHundred, viewer));
        Captured c = capture(() -> contentVisibilityChecker.filterAccessible(ReferenceType.PHOTO_ALBUM, thousandInHundred, viewer));
        Captured d = capture(() -> contentVisibilityChecker.filterAccessible(ReferenceType.PHOTO_ALBUM, hundredInOne, viewer));

        for (Captured run : List.of(a, b, c, d)) {
            assertThat(membersOnlyQueries(run.sqls())).as("非公開チームの判定は 1 本").hasSize(1);
        }
        assertThat(c.sqls()).as("10 件・1 チームと 1,000 件・100 チームで本数が同じ").hasSameSizeAs(a.sqls());
        assertThat(b.sqls()).as("チーム数 1 と 100 で本数が同じ").hasSameSizeAs(a.sqls());
        assertThat(d.sqls()).as("同じチームで件数 10 と 100 で本数が同じ").hasSameSizeAs(a.sqls());
        assertIndexedLookup(membersOnlyBound(c));
    }

    @Test
    @DisplayName("V-0159-90-2: filterAccessibleTeamIds はチーム数 1 と 100 で問い合わせの本数が変わらず、非公開チームの判定は 1 本で teams を索引で引く")
    void filterAccessibleTeamIdsの本数はチーム数に比例しない() {
        Captured one = capture(() -> scopeContentAccessGate.filterAccessibleTeamIds(viewer, teams.subList(0, 1)));
        Captured hundred = capture(() -> scopeContentAccessGate.filterAccessibleTeamIds(viewer, teams.subList(0, 100)));
        assertThat(membersOnlyQueries(one.sqls())).as("1 チーム: 非公開チームの判定は 1 本").hasSize(1);
        assertThat(membersOnlyQueries(hundred.sqls())).as("100 チーム: 非公開チームの判定は 1 本").hasSize(1);
        assertThat(hundred.sqls()).as("チーム数 1 と 100 で本数が同じ").hasSameSizeAs(one.sqls());
        assertIndexedLookup(membersOnlyBound(hundred));
        assertIndexedLookup(membersOnlyBound(one));
    }

    @Test
    @Tag("perf")
    @DisplayName("V-0159-90-3: 補助 — 1,000 チーム × 100 コンテンツの試験データで filterAccessible の p95 を記録する（閾値なし）")
    void p95を記録する() {
        // 1,000 チーム × 100 コンテンツ（setUp の 100 チーム分に、残り 900 チーム分の 9 万件を足す）
        tx.executeWithoutResult(t -> insertAlbums(teams.subList(100, P95_TEAMS), 0, P95_CONTENTS_PER_TEAM));
        // 1,000 チームから 1 件ずつ（チーム数を最大にした一括判定）
        List<Long> sample = albums(teams.subList(0, P95_TEAMS), 1);
        assertThat(sample).hasSize(P95_TEAMS);
        List<Long> nanos = new ArrayList<>();
        for (int i = 0; i < P95_RUNS + 3; i++) {
            long start = System.nanoTime();
            contentVisibilityChecker.filterAccessible(ReferenceType.PHOTO_ALBUM, sample, viewer);
            long elapsed = System.nanoTime() - start;
            if (i >= 3) { // 最初の 3 回は暖機として捨てる
                nanos.add(elapsed);
            }
        }
        Collections.sort(nanos);
        long p95 = nanos.get((int) Math.ceil(nanos.size() * 0.95) - 1);
        long p50 = nanos.get(nanos.size() / 2);
        String line = String.join("\t", java.time.Instant.now().toString(), "filterAccessible.PHOTO_ALBUM",
                "teams=" + P95_TEAMS, "contentsPerTeam=" + P95_CONTENTS_PER_TEAM, "ids=" + sample.size(),
                "p50_ms=" + p50 / 1_000_000.0, "p95_ms=" + p95 / 1_000_000.0) + System.lineSeparator();
        System.out.print("[CMP-261124-0159 AC-0159-90 p95] " + line);
        try {
            Files.createDirectories(P95_OUT.getParent());
            Files.writeString(P95_OUT, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        assertThat(p95).as("計測できていること（閾値は設けない）").isPositive();
    }

    // ------------------------------------------------------------------

    /** 各チームに連番 from..to-1 のアルバムを 1 文で作る（行ごとの INSERT を撃たない）。 */
    private void insertAlbums(List<Long> teamIds, int from, int to) {
        em.createNativeQuery("INSERT INTO photo_albums (team_id, title, visibility, allow_member_upload, allow_download, "
                        + "photo_count, created_at, updated_at) "
                        + "SELECT t.id, CONCAT('性能', s.n), 'ALL_MEMBERS', 0, 1, 0, UTC_TIMESTAMP(), UTC_TIMESTAMP() "
                        + "FROM teams t CROSS JOIN (" + sequence() + ") s WHERE t.id IN (:ids) AND s.n >= :from AND s.n < :to")
                .setParameter("ids", teamIds).setParameter("from", from).setParameter("to", to).executeUpdate();
    }

    /** 指定チームそれぞれの先頭 perTeam 件のアルバム ID。 */
    private List<Long> albums(List<Long> teamIds, int perTeam) {
        return tx.execute(t -> {
            List<?> rows = em.createNativeQuery("SELECT id FROM (SELECT id, ROW_NUMBER() OVER (PARTITION BY team_id ORDER BY id) rn "
                            + "FROM photo_albums WHERE team_id IN (:ids)) x WHERE x.rn <= :per ORDER BY id")
                    .setParameter("ids", teamIds).setParameter("per", perTeam).getResultList();
            return rows.stream().map(r -> ((Number) r).longValue()).toList();
        });
    }

    private record Captured(List<String> sqls, List<String> bound) {
    }

    /** 呼び出しスレッドが発行した SQL（Hibernate 層）と、ドライバが送った束縛値入りの文を同時に捕捉する。 */
    private Captured capture(Supplier<?> action) {
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread();
             BoundSqlCapture.Window bound = BoundSqlCapture.open()) {
            action.get();
            return new Captured(capture.capturedSqls(), bound.statements());
        }
    }

    private static List<String> membersOnlyQueries(List<String> sqls) {
        return sqls.stream()
                .filter(s -> s.toLowerCase(Locale.ROOT).contains("from teams"))
                .filter(s -> s.contains("MEMBERS_AND_ABOVE"))
                .toList();
    }

    private static String membersOnlyBound(Captured run) {
        List<String> found = membersOnlyQueries(run.bound());
        assertThat(found).as("ドライバ層で捕捉した非公開チームの判定は 1 本").hasSize(1);
        assertThat(found.get(0)).as("束縛値が埋まっていること").doesNotContain("?");
        return found.get(0);
    }

    /** 実際の束縛値のまま EXPLAIN し、teams を主キーまたは可視性索引のキー検索・範囲検索で引くこと。 */
    private void assertIndexedLookup(String sql) {
        List<Map<String, Object>> plan = jdbc.queryForList("EXPLAIN " + sql);
        assertThat(plan).as("EXPLAIN（%s）", sql).anySatisfy(row -> {
            assertThat(String.valueOf(row.get("table"))).isEqualTo("teams");
            assertThat(String.valueOf(row.get("type"))).as("アクセス種別（ALL / index は全走査）")
                    .isIn("const", "eq_ref", "ref", "range");
            assertThat(String.valueOf(row.get("key"))).as("使う索引（主キーまたは可視性索引）")
                    .isIn("PRIMARY", "idx_teams_visibility");
        });
    }

    /** 0..9999 の連番（派生表。再帰 CTE の深さ上限に掛からない）。 */
    private static String sequence() {
        String digits = "SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 "
                + "UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9";
        return "SELECT a.d + b.d * 10 + c.d * 100 + e.d * 1000 AS n FROM (" + digits + ") a CROSS JOIN (" + digits
                + ") b CROSS JOIN (" + digits + ") c CROSS JOIN (" + digits + ") e";
    }

    private static List<List<Long>> chunks(List<Long> ids, int size) {
        List<List<Long>> out = new ArrayList<>();
        for (int i = 0; i < ids.size(); i += size) {
            out.add(ids.subList(i, Math.min(ids.size(), i + size)));
        }
        return out;
    }
}
