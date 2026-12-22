package com.mannschaft.app.social;

import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261008-1704 試練（PR-A / BE①）: ブロックと併存するフォロー行を削除する Flyway DML（軍議案 §2.5、AC-18）。
 *
 * <p>本番の migration ファイル {@code V{major}.{UTC}__delete_follows_coexisting_with_user_blocks.sql} を classpath から読み、
 * その SQL をそのまま実 MySQL に流す。ブロックと併存していた USER→USER フォローを両方向とも消し、数値 ID が同じ TEAM の
 * フォロー（follower 側・followed 側とも）と無関係な USER のフォローは残す。2 回流しても結果は同じ（冪等）。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261008-1704 Flyway: ブロックと併存するフォローの削除（試練）")
class FollowsCoexistingWithBlocksMigrationIT extends AbstractMySqlIntegrationTest {

    private static final Pattern MIGRATION_NAME =
            Pattern.compile("^V\\d+\\.\\d{14}__delete_follows_coexisting_with_user_blocks\\.sql$");

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    @DisplayName("AC-18: 採番規則どおりの migration が 1 本だけあり、rollback で復元しない旨を明記している")
    void migrationExists() throws IOException {
        List<Resource> found = migrations();
        assertThat(found).as("db/migration に削除 DML がある").hasSize(1);
        String sql = read(found.get(0));
        assertThat(sql).containsIgnoringCase("DELETE");
        assertThat(sql).containsIgnoringCase("user_blocks");
        assertThat(sql).as("rollback では復元しない旨を明記").contains("復元");
    }

    @Test
    @DisplayName("AC-18: ブロックと併存する USER→USER フォローを両方向とも消し、TEAM のフォローと無関係な USER のフォローは残す。2 回流しても同じ")
    void deletesOnlyCoexistingUserFollows() throws IOException {
        List<Resource> found = migrations();
        assertThat(found).as("前提: migration がある").hasSize(1);
        String sql = read(found.get(0));

        long base = 9_100_000_000L + (System.nanoTime() % 1_000_000L) * 10;
        long a = base + 1;
        long b = base + 2;
        long c = base + 3;
        long d = base + 4;
        jdbc.update("INSERT INTO user_blocks (blocker_id, blocked_id, created_at) VALUES (?, ?, NOW())", a, b);
        jdbc.update("INSERT INTO user_blocks (blocker_id, blocked_id, created_at) VALUES (?, ?, NOW())", d, c);
        insertFollow("USER", b, "USER", a);   // ブロックされた側 → ブロックした側（消す）
        insertFollow("USER", a, "USER", b);   // ブロックした側 → ブロックされた側（消す）
        insertFollow("USER", c, "USER", d);   // 別のブロック組（消す）
        insertFollow("TEAM", b, "USER", a);   // follower 側が数値 ID の同じ TEAM（残す）
        insertFollow("USER", b, "TEAM", a);   // followed 側が数値 ID の同じ TEAM（残す）
        insertFollow("USER", a, "USER", c);   // 無関係の USER フォロー（残す）
        insertFollow("USER", c, "USER", b);   // 無関係の USER フォロー（残す）

        execute(sql);
        List<String> afterFirst = snapshot(base);
        execute(sql);
        List<String> afterSecond = snapshot(base);

        assertThat(afterFirst).containsExactlyInAnyOrder(
                "TEAM:" + b + "->USER:" + a,
                "USER:" + b + "->TEAM:" + a,
                "USER:" + a + "->USER:" + c,
                "USER:" + c + "->USER:" + b);
        assertThat(afterSecond).as("冪等").isEqualTo(afterFirst);
    }

    private List<Resource> migrations() throws IOException {
        Resource[] all = new PathMatchingResourcePatternResolver().getResources("classpath*:db/migration/*.sql");
        return Arrays.stream(all)
                .filter(r -> r.getFilename() != null && MIGRATION_NAME.matcher(r.getFilename()).matches())
                .toList();
    }

    private static String read(Resource resource) throws IOException {
        return new String(resource.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }

    private void execute(String script) {
        StringBuilder withoutComments = new StringBuilder();
        for (String line : script.split("\n")) {
            if (!line.trim().startsWith("--")) {
                withoutComments.append(line).append('\n');
            }
        }
        for (String statement : withoutComments.toString().split(";")) {
            if (!statement.isBlank()) {
                jdbc.execute(statement);
            }
        }
    }

    private void insertFollow(String followerType, long followerId, String followedType, long followedId) {
        jdbc.update("INSERT INTO follows (follower_type, follower_id, followed_type, followed_id, created_at) "
                + "VALUES (?, ?, ?, ?, NOW())", followerType, followerId, followedType, followedId);
    }

    private List<String> snapshot(long base) {
        List<String> rows = new ArrayList<>();
        jdbc.query("SELECT follower_type, follower_id, followed_type, followed_id FROM follows "
                        + "WHERE follower_id BETWEEN ? AND ? AND followed_id BETWEEN ? AND ? ORDER BY id",
                rs -> {
                    rows.add(rs.getString(1) + ":" + rs.getLong(2) + "->" + rs.getString(3) + ":" + rs.getLong(4));
                }, base, base + 9, base, base + 9);
        return rows;
    }
}
