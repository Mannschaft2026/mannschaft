package com.mannschaft.app.publicview;

import com.mannschaft.app.gdpr.snapshotpurge.AuthorSnapshotPurgeScenarioBase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.parallel.Isolated;

import java.util.UUID;

/**
 * CMP-261217-1530（試練B）: public_post_comments.author_real_name_snapshot の退会30日後の匿名化
 * （F19.1 §11.1。Phase 6-B のコメント表も同じ本名漏洩の経路になるため対象に含める）。
 *
 * <p>作者列は {@code author_id}。public_post_comments は publicview ドメインの表で、publicview には退会の強匿名化
 * リスナーが無いため、新しいドメインキー {@code "publicview"} を置く（試練A が担当する
 * team/organization_name_disclosure_change_logs の changed_by の NULL 化と同じ publicview ドメインの1リスナー・
 * 1キーで処理する前提。完了記録・retry もこのキー）。{@code updated_at} 列は無い（created_at を不変検査する）。
 * スコープは対象 BlogPost（post_id）で表す。AC は {@link AuthorSnapshotPurgeScenarioBase}。</p>
 */
@Isolated
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261217-1530 public_post_comments 本名スナップショットの退会匿名化（試練）")
class PublicPostCommentAuthorSnapshotPurgeIT extends AuthorSnapshotPurgeScenarioBase {

    @Override
    protected String table() {
        return "public_post_comments";
    }

    @Override
    protected String authorColumn() {
        return "author_id";
    }

    @Override
    protected String domainKey() {
        return "publicview";
    }

    @Override
    protected boolean stringId() {
        return true;
    }

    @Override
    protected boolean hasUpdatedAt() {
        return false;
    }

    @Override
    protected Object insertRow(long author, String snapshot, int scope, long tenant, String body, boolean deleted) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO public_post_comments (id, post_id, author_id, content, author_real_name_snapshot, "
                + "created_at, deleted_at) VALUES (?, ?, ?, ?, ?, '2019-12-31 00:00:00.123456', "
                + (deleted ? "'2020-01-01 00:00:00.000000'" : "NULL") + ")",
                id, tenant + scope, author, body, snapshot);
        return id;
    }
}
