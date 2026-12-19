package com.mannschaft.app.timeline;

import com.mannschaft.app.gdpr.snapshotpurge.AuthorSnapshotPurgeScenarioBase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.jdbc.support.GeneratedKeyHolder;

import java.sql.PreparedStatement;
import java.sql.Statement;

/**
 * CMP-261217-1530（試練B）: timeline_posts.author_real_name_snapshot の退会30日後の匿名化（F19.1 §11.1）。
 *
 * <p>作者列は {@code user_id}。ドメインキーは既存の {@code "timeline"}（既存の timeline の強匿名化リスナーへ足す前提。
 * 完了記録・retry とも同じキーで、ブックマーク等と同じ1TXで処理される）。AC は {@link AuthorSnapshotPurgeScenarioBase}。</p>
 */
@Isolated
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261217-1530 timeline_posts 本名スナップショットの退会匿名化（試練）")
class TimelineAuthorSnapshotPurgeIT extends AuthorSnapshotPurgeScenarioBase {

    private static final String[] SCOPES = {"TEAM", "ORGANIZATION", "PERSONAL"};

    @Override
    protected String table() {
        return "timeline_posts";
    }

    @Override
    protected String authorColumn() {
        return "user_id";
    }

    @Override
    protected String domainKey() {
        return "timeline";
    }

    @Override
    protected Object insertRow(long author, String snapshot, int scope, long tenant, String body, boolean deleted) {
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement("INSERT INTO timeline_posts "
                    + "(scope_type, scope_id, user_id, posted_as_type, content, repost_count, status, is_pinned, "
                    + "reaction_count, reply_count, attachment_count, edit_count, share_with_friends, delivery_scope, "
                    + "is_ranch_origin_known, author_real_name_snapshot, public_visible, deleted_at, created_at, updated_at) "
                    + "VALUES (?, ?, ?, 'USER', ?, 0, 'PUBLISHED', false, 0, 0, 0, 0, false, 'DIRECT', false, ?, true, "
                    + (deleted ? "'2020-01-01 00:00:00'" : "NULL") + ", '2019-12-31 00:00:00', '" + FIXED_PAST + "')",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, SCOPES[scope % SCOPES.length]);
            ps.setLong(2, "PERSONAL".equals(SCOPES[scope % SCOPES.length]) ? author : tenant + scope);
            ps.setLong(3, author);
            ps.setString(4, body);
            ps.setString(5, snapshot);
            return ps;
        }, keys);
        return keys.getKey().longValue();
    }
}
