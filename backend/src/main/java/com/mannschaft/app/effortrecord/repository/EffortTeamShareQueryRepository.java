package com.mannschaft.app.effortrecord.repository;

import com.mannschaft.app.effortrecord.entity.EffortTeamShareEntity;
import com.mannschaft.app.effortrecord.enums.EffortTeamShareState;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.TypedQuery;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * F06.4.1 チーム共有の読み取りクエリ（一覧の走査・定義候補・F00 の owner 照合・チーム削除の後処理・保守の走査）。
 *
 * <p>チーム側の照会はすべて {@code team_id} を必須条件にし（保守の走査を除く）、
 * {@code idx_effort_team_date}（team, deleted_at, state, recorded_on DESC, created_at DESC, id DESC）の範囲で読む。
 * F00 の owner 照合は原本 ID の集合を 1 回で読む専用 native query で、purged 行（tombstone）も読み、
 * JSON 本文列（値・note・snapshot）を SELECT しない（データ設計 §7.1）。</p>
 */
@Repository
public class EffortTeamShareQueryRepository {

    @PersistenceContext
    private EntityManager entityManager;

    /** 一覧の走査位置（この位置より後ろを読む）。 */
    public record After(LocalDate recordedOn, Instant createdAt, UUID id) {
    }

    /**
     * F00 の owner 照合に使う原本の共有列（値・note・snapshot を含まない）。
     *
     * @param purged  退会 purge 後の tombstone か
     * @param deleted 本人が原本を削除済みか（明示削除は deny）
     */
    public record OwnerShareState(UUID recordId, Long ownerUserId, UUID shareId, Long shareTeamId, String shareState,
                                  long shareVersion, long contentRevision, Long syncedSourceVersion,
                                  Long grantMembershipId, String desiredHash, boolean purged, boolean deleted) {
    }

    /**
     * チームの VISIBLE 行を recordedOn DESC, createdAt DESC, id DESC の順で after より後ろから fetchSize 件読む。
     */
    public List<EffortTeamShareEntity> findVisiblePage(Long teamId, LocalDate dateFrom, LocalDate dateTo,
                                                       UUID definitionUuid, Long ownerUserId, After after, int fetchSize) {
        StringBuilder jpql = new StringBuilder("SELECT s FROM EffortTeamShareEntity s WHERE s.teamId = :team "
                + "AND s.state = :state");
        if (ownerUserId != null) {
            jpql.append(" AND s.ownerUserId = :owner");
        }
        if (dateFrom != null) {
            jpql.append(" AND s.recordedOn >= :dateFrom");
        }
        if (dateTo != null) {
            jpql.append(" AND s.recordedOn <= :dateTo");
        }
        if (definitionUuid != null) {
            jpql.append(" AND s.definitionId = :definition");
        }
        if (after != null) {
            jpql.append(" AND (s.recordedOn < :cursorDate"
                    + " OR (s.recordedOn = :cursorDate AND s.createdAt < :cursorCreated)"
                    + " OR (s.recordedOn = :cursorDate AND s.createdAt = :cursorCreated AND s.id < :cursorId))");
        }
        jpql.append(" ORDER BY s.recordedOn DESC, s.createdAt DESC, s.id DESC");
        TypedQuery<EffortTeamShareEntity> query = entityManager.createQuery(jpql.toString(), EffortTeamShareEntity.class)
                .setParameter("team", teamId)
                .setParameter("state", EffortTeamShareState.VISIBLE)
                .setMaxResults(fetchSize);
        if (ownerUserId != null) {
            query.setParameter("owner", ownerUserId);
        }
        if (dateFrom != null) {
            query.setParameter("dateFrom", dateFrom);
        }
        if (dateTo != null) {
            query.setParameter("dateTo", dateTo);
        }
        if (definitionUuid != null) {
            query.setParameter("definition", definitionUuid);
        }
        if (after != null) {
            query.setParameter("cursorDate", after.recordedOn())
                    .setParameter("cursorCreated", after.createdAt())
                    .setParameter("cursorId", after.id());
        }
        return query.getResultList();
    }

    /**
     * F00 の owner 照合（原本 ID の集合を 1 回で読む。purged を含み、本文列を読まない）。
     * 原本 ID は UUID 型の値だけを 16 進リテラルへ写すので、入力文字列を SQL へ埋め込まない。
     */
    public List<OwnerShareState> findOwnerShareStates(Collection<UUID> recordIds) {
        if (recordIds.isEmpty()) {
            return List.of();
        }
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("SELECT LOWER(HEX(id)), owner_user_id, LOWER(HEX(share_id)), "
                        + "share_team_id, share_state, share_version, content_revision, synced_source_version, "
                        + "grant_membership_id, desired_hash, purged_at IS NOT NULL, deleted_at IS NOT NULL "
                        + "FROM effort_records WHERE id IN (" + hexList(recordIds) + ")")
                .getResultList();
        List<OwnerShareState> result = new ArrayList<>(rows.size());
        for (Object[] row : rows) {
            result.add(new OwnerShareState(uuid((String) row[0]), ((Number) row[1]).longValue(), uuid((String) row[2]),
                    row[3] == null ? null : ((Number) row[3]).longValue(), row[4] == null ? null : String.valueOf(row[4]),
                    ((Number) row[5]).longValue(), ((Number) row[6]).longValue(),
                    row[7] == null ? null : ((Number) row[7]).longValue(),
                    row[8] == null ? null : ((Number) row[8]).longValue(), row[9] == null ? null : String.valueOf(row[9]),
                    truthy(row[10]), truthy(row[11])));
        }
        return result;
    }

    /** share UUID の集合のチーム側共有行（未削除）を 1 回で読む（F00 の team 照合）。 */
    public List<EffortTeamShareEntity> findByIds(Collection<UUID> shareIds) {
        if (shareIds.isEmpty()) {
            return List.of();
        }
        return entityManager.createQuery("SELECT s FROM EffortTeamShareEntity s WHERE s.id IN :ids",
                        EffortTeamShareEntity.class)
                .setParameter("ids", shareIds)
                .getResultList();
    }

    /**
     * 定義候補用: チームの VISIBLE 行のうち、候補が確定済みの定義（resolvedDefinitions）を除いたものを、
     * recordedOn DESC, createdAt DESC, id DESC の順で after より後ろから最大 limit 件読む。
     * 呼出し側は 1 チャンクごとに F00 を 1 回だけ掛け、確定した定義を除いて次のチャンクへ進む（定義ごとの照会にしない）。
     */
    public List<EffortTeamShareEntity> findVisibleForCandidates(Long teamId, Collection<UUID> resolvedDefinitions, After after,
                                                                int limit) {
        StringBuilder jpql = new StringBuilder("SELECT s FROM EffortTeamShareEntity s WHERE s.teamId = :team "
                + "AND s.state = :state");
        if (!resolvedDefinitions.isEmpty()) {
            jpql.append(" AND s.definitionId NOT IN :resolved");
        }
        if (after != null) {
            jpql.append(" AND (s.recordedOn < :cursorDate"
                    + " OR (s.recordedOn = :cursorDate AND s.createdAt < :cursorCreated)"
                    + " OR (s.recordedOn = :cursorDate AND s.createdAt = :cursorCreated AND s.id < :cursorId))");
        }
        jpql.append(" ORDER BY s.recordedOn DESC, s.createdAt DESC, s.id DESC");
        TypedQuery<EffortTeamShareEntity> query = entityManager.createQuery(jpql.toString(), EffortTeamShareEntity.class)
                .setParameter("team", teamId)
                .setParameter("state", EffortTeamShareState.VISIBLE)
                .setMaxResults(limit);
        if (!resolvedDefinitions.isEmpty()) {
            query.setParameter("resolved", resolvedDefinitions);
        }
        if (after != null) {
            query.setParameter("cursorDate", after.recordedOn())
                    .setParameter("cursorCreated", after.createdAt())
                    .setParameter("cursorId", after.id());
        }
        return query.getResultList();
    }

    /**
     * 保守の走査: 失効の対象または後処理の残りがあり得る共有行（VISIBLE・PENDING・REVOKED）を id 昇順で after より後ろから
     * limit 件。REVOKED は team 行の失効を commit した後に owner・timeline の後処理が欠けた行を拾うために含める
     * （後処理が残っているかは呼出元が owner 行・timeline をチャンク単位で一括照会して絞る）。
     */
    public List<EffortTeamShareEntity> findReconcilableAfter(UUID afterId, int limit) {
        String jpql = "SELECT s FROM EffortTeamShareEntity s WHERE s.state IN :states"
                + (afterId == null ? "" : " AND s.id > :after") + " ORDER BY s.id ASC";
        TypedQuery<EffortTeamShareEntity> query = entityManager.createQuery(jpql, EffortTeamShareEntity.class)
                .setParameter("states", List.of(EffortTeamShareState.VISIBLE, EffortTeamShareState.PENDING,
                        EffortTeamShareState.REVOKED))
                .setMaxResults(limit);
        if (afterId != null) {
            query.setParameter("after", afterId);
        }
        return query.getResultList();
    }

    /**
     * 加入期間の終了: そのチームで endedMembershipId に束縛された VISIBLE・PENDING・REVOKED の行（REVOKED は後処理の
     * 再実行のため。MODERATED は終端で後処理を別経路で持つため含めない）。
     */
    public List<EffortTeamShareEntity> findBoundToMembership(Long teamId, Long ownerUserId, Long grantMembershipId) {
        return entityManager.createQuery("SELECT s FROM EffortTeamShareEntity s WHERE s.teamId = :team "
                        + "AND s.ownerUserId = :owner AND s.grantMembershipId = :grant AND s.state IN :states",
                        EffortTeamShareEntity.class)
                .setParameter("team", teamId)
                .setParameter("owner", ownerUserId)
                .setParameter("grant", grantMembershipId)
                .setParameter("states", List.of(EffortTeamShareState.VISIBLE, EffortTeamShareState.PENDING,
                        EffortTeamShareState.REVOKED))
                .getResultList();
    }

    /** チーム削除の後処理: そのチームの共有行を論理削除する（物理削除しない）。冪等。 */
    public int softDeleteByTeam(Long teamId, Instant now) {
        // JPQL の一括更新にする（生 SQL で時刻列へ Java 側の値を束縛しない。@SQLRestriction が deleted_at IS NULL を足す）。
        return entityManager.createQuery("UPDATE EffortTeamShareEntity s SET s.deletedAt = :now, s.updatedAt = :now "
                        + "WHERE s.teamId = :team")
                .setParameter("now", now)
                .setParameter("team", teamId)
                .executeUpdate();
    }

    private static String hexList(Collection<UUID> ids) {
        StringBuilder sql = new StringBuilder();
        for (UUID id : ids) {
            if (!sql.isEmpty()) {
                sql.append(',');
            }
            sql.append("UNHEX('").append(id.toString().replace("-", "")).append("')");
        }
        return sql.toString();
    }

    private static UUID uuid(String hex) {
        if (hex == null) {
            return null;
        }
        byte[] bytes = HexFormat.of().parseHex(hex);
        long msb = 0;
        long lsb = 0;
        for (int i = 0; i < 8; i++) {
            msb = (msb << 8) | (bytes[i] & 0xff);
        }
        for (int i = 8; i < 16; i++) {
            lsb = (lsb << 8) | (bytes[i] & 0xff);
        }
        return new UUID(msb, lsb);
    }

    private static boolean truthy(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        return value != null && ((Number) value).intValue() == 1;
    }
}
