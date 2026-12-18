package com.mannschaft.app.event;

import com.mannschaft.app.gdpr.snapshotpurge.AuthorSnapshotPurgeScenarioBase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.jdbc.support.GeneratedKeyHolder;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.UUID;

/**
 * CMP-261217-1530（試練B）: events.author_real_name_snapshot の退会30日後の匿名化（F19.1 §11.1）。
 *
 * <p>作者列は {@code created_by}（イベントの作成者）。event ドメインには退会の強匿名化リスナーが無いため、
 * 新しいドメインキー {@code "event"} を置く（実装は {@code AccountPurgeService} の対象ドメイン一覧・
 * retry の受け付けドメインにこのキーを登録し、event ドメインに新リスナーを設ける前提）。
 * {@code version}（楽観ロック）も対象外列として不変を検査する。AC は {@link AuthorSnapshotPurgeScenarioBase}。</p>
 */
@Isolated
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261217-1530 events 本名スナップショットの退会匿名化（試練）")
class EventAuthorSnapshotPurgeIT extends AuthorSnapshotPurgeScenarioBase {

    private static final String[] SCOPES = {"TEAM", "ORGANIZATION", "TEAM"};

    @Override
    protected String table() {
        return "events";
    }

    @Override
    protected String authorColumn() {
        return "created_by";
    }

    @Override
    protected String domainKey() {
        return "event";
    }

    @Override
    protected Object insertRow(long author, String snapshot, int scope, long tenant, String body, boolean deleted) {
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement("INSERT INTO events "
                    + "(scope_type, scope_id, slug, summary, status, visibility, is_approval_required, attendance_mode, "
                    + "registration_count, checkin_count, created_by, version, author_real_name_snapshot, public_visible, "
                    + "allow_proxy_attendance, is_proxy_auto_accept, organizer_reminder_sent_count, deleted_at, "
                    + "created_at, updated_at) "
                    + "VALUES (?, ?, ?, ?, 'PUBLISHED', 'PUBLIC', false, 'REGISTRATION', 0, 0, ?, 3, ?, true, "
                    + "false, false, 0, " + (deleted ? "'2020-01-01 00:00:00'" : "NULL")
                    + ", '2019-12-31 00:00:00', '" + FIXED_PAST + "')",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, SCOPES[scope % SCOPES.length]);
            ps.setLong(2, tenant + scope);
            ps.setString(3, "cmp1530b-" + UUID.randomUUID());
            ps.setString(4, body);
            ps.setLong(5, author);
            ps.setString(6, snapshot);
            return ps;
        }, keys);
        return keys.getKey().longValue();
    }
}
