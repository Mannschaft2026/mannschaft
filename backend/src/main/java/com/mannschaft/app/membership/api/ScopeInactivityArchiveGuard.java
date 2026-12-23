package com.mannschaft.app.membership.api;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.payment.api.OrganizationArchivePaymentCheck;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.modulith.NamedInterface;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.TreeSet;

/** 休止を持つドメインの同一取引で、認証・在籍・支払の判定材料を確保する読取窓口。 */
@Component
@NamedInterface("scope-inactivity-archive")
public class ScopeInactivityArchiveGuard {
    private final JdbcTemplate jdbc;
    private final OrganizationArchivePaymentCheck payments;

    public ScopeInactivityArchiveGuard(JdbcTemplate jdbc, OrganizationArchivePaymentCheck payments) {
        this.jdbc = jdbc;
        this.payments = payments;
    }

    public boolean canArchive(ScopeType scope, long scopeId, LocalDateTime cutoff, LocalDate paymentDate) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                || !Integer.valueOf(java.sql.Connection.TRANSACTION_REPEATABLE_READ)
                        .equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())) {
            throw new IllegalStateException("休止の判定には主DBの REPEATABLE READ 書込み取引が必要です");
        }

        // 仮一覧は取引のスナップショット。ここでは休止を確定しない。
        List<Long> teams = scope == ScopeType.TEAM ? List.of() : affiliatedTeams(scopeId, "");
        List<Long> users = relatedUsers(scope, scopeId, teams, "");
        LocalDateTime latestLogin = null;
        for (long userId : users) {
            var dates = jdbc.query("SELECT last_login_at FROM users WHERE id = ? AND deleted_at IS NULL FOR SHARE",
                    (rs, row) -> rs.getObject(1, LocalDateTime.class), userId);
            if (!dates.isEmpty()) {
                LocalDateTime recorded = dates.get(0);
                if (recorded != null && (latestLogin == null || recorded.isAfter(latestLogin))) {
                    latestLogin = recorded;
                }
            }
        }

        // 在籍の利用者→チーム、加盟のチーム→組織と順序をそろえる。
        for (long teamId : teams) {
            if (readIds("SELECT id FROM teams WHERE id = ? FOR SHARE", teamId).isEmpty()) {
                throw new IllegalStateException("有効加盟先のチームを確認できません");
            }
        }
        String table = scope == ScopeType.TEAM ? "teams" : "organizations";
        if (readIds("SELECT id FROM " + table
                + " WHERE id = ? AND lifecycle_status = 'ACTIVE'"
                + " AND archived_at IS NULL AND deleted_at IS NULL FOR UPDATE", scopeId).isEmpty()) {
            return false;
        }

        // 索引範囲をロックして新規行も抑え、仮一覧以降のコミットで関係者が変わった場合は再試行に委ねる。
        List<Long> currentTeams = scope == ScopeType.TEAM ? List.of() : affiliatedTeams(scopeId, " FOR SHARE");
        if (!teams.equals(currentTeams) || !users.equals(relatedUsers(scope, scopeId, teams, " FOR SHARE"))) {
            throw new IllegalStateException("休止判定中に在籍または加盟が変わりました");
        }
        // JDBC で直接読む last_login_at は UTC 格納値。業務境界と同じ JST の壁時計にそろえる。
        LocalDateTime loginInJapan = latestLogin == null ? null : latestLogin.atOffset(ZoneOffset.UTC)
                .atZoneSameInstant(UserZoneLocalDateTimeParser.SERVER_ZONE).toLocalDateTime();
        return ScopeInactivityArchiveWindow.isInactive(loginInJapan, cutoff)
                && (scope == ScopeType.TEAM || !payments.hasValidPayment(scopeId, paymentDate));
    }

    private List<Long> affiliatedTeams(long organizationId, String locking) {
        return readIds("SELECT team_id FROM team_org_memberships FORCE INDEX (idx_team_org_memberships_org_id_status)"
                + " WHERE organization_id = ? AND status = 'ACTIVE' ORDER BY team_id" + locking, organizationId);
    }

    private List<Long> relatedUsers(ScopeType scope, long scopeId, List<Long> teams, String locking) {
        TreeSet<Long> ids = new TreeSet<>();
        addScopeUsers(ids, scope, scopeId, locking);
        for (long teamId : teams) {
            addScopeUsers(ids, ScopeType.TEAM, teamId, locking);
        }
        return List.copyOf(ids);
    }

    private void addScopeUsers(TreeSet<Long> ids, ScopeType scope, long scopeId, String locking) {
        // 在籍行だけの一般・支援会員と、権限表に記録されるゲスト等を含める。
        String scopeKey = scope == ScopeType.TEAM ? "team_id" : "organization_id";
        String index = scope == ScopeType.TEAM ? "idx_user_roles_team" : "idx_user_roles_org";
        ids.addAll(readIds("SELECT user_id FROM user_roles FORCE INDEX (" + index + ") WHERE " + scopeKey + " = ?"
                + locking, scopeId));
        ids.addAll(readIds("SELECT user_id FROM memberships FORCE INDEX (idx_memberships_scope)"
                + " WHERE scope_type = ? AND scope_id = ? AND left_at IS NULL" + locking, scope.name(), scopeId));
    }

    private List<Long> readIds(String sql, Object... params) {
        return jdbc.query(sql, (rs, row) -> rs.getLong(1), params);
    }
}
