package com.mannschaft.app.admin.batch;

import com.mannschaft.app.membership.domain.ScopeType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/** 現在開いているスコープを順に取得する。業務条件の確定は所有側の書込みトランザクションで行う。 */
@Component
public class ScopeInactivityArchiveCandidateReader {
    private final JdbcTemplate jdbc;

    public ScopeInactivityArchiveCandidateReader(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long upperBound(ScopeType scopeType) {
        return jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM " + table(scopeType), Long.class);
    }

    public List<Long> findAfter(ScopeType scopeType, long afterId, long upperBound, int limit) {
        if (afterId < 0 || upperBound < 0 || limit < 1) {
            throw new IllegalArgumentException("候補ページの指定が不正です");
        }
        return jdbc.query("SELECT id FROM " + table(scopeType)
                        + " WHERE id > ? AND id <= ? AND lifecycle_status = 'ACTIVE'"
                        + " AND archived_at IS NULL AND deleted_at IS NULL ORDER BY id LIMIT ?",
                (rs, row) -> rs.getLong(1), afterId, upperBound, limit);
    }

    private static String table(ScopeType scope) {
        return switch (scope) {
            case TEAM -> "teams";
            case ORGANIZATION -> "organizations";
        };
    }
}
