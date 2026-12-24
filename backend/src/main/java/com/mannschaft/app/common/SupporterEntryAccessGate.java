package com.mannschaft.app.common;

import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.organization.OrgErrorCode;
import com.mannschaft.app.team.TeamErrorCode;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import org.hibernate.query.NativeQuery;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * サポーター申請の入口の門（CMP-261010-1128 §2.1-1・2）。
 *
 * <p>限定公開（チーム {@code GUESTS_AND_ABOVE}・{@code SUPPORTERS_AND_ABOVE}、組織 {@code PRIVATE}）のチーム・組織は、管理者が
 * サポーターの受け入れを ON にしている限り、閲覧できない利用者にも名前と申請の入口だけを見せる（入口資格。§2.0）。
 * 入口資格は「未削除・未アーカイブ・プロビジョニング済み（{@code lifecycle_status = 'ACTIVE'}）・{@code supporter_enabled = 1}・
 * メンバー限定（{@code MEMBERS_AND_ABOVE}）でない・呼び出し者がブロックされていない」。資格が無ければ、理由を問わず
 * 不在の slug と同じ 404（チーム {@code TEAM_001}・組織 {@code ORG_001}）にする（公開範囲の段・ブロックの事実を応答に載せない。
 * F00 §20.4）。呼び出し者のロールでは分岐しない（ADMIN 本人・SYSTEM_ADMIN も部外者と同一）。</p>
 *
 * <p>Controller は slug を自分で解決しない（G3。{@code resolveTeamId}・{@code resolveOrgId} を呼ばない）。slug から資格の判定までを
 * この門の固定の問い合わせ 1 本で行う。判定材料（スコープ行の数列とブロックの有無）の読み取りは、公開範囲の読み取り
 * （{@link MembersOnlyTeamEntryGuard}）と同じく common に置く（team・organization の Repository を他ドメインから参照させない）。</p>
 */
@Component
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class SupporterEntryAccessGate {

    private static final String TEAM = "TEAM";
    private static final String ORGANIZATION = "ORGANIZATION";

    private final ContentVisibilityChecker contentVisibilityChecker;

    @PersistenceContext
    private EntityManager entityManager;

    /** 入口資格のあるスコープ（名前だけを外へ出す。中身は返さない）。 */
    public record SupporterEntryTarget(String scopeType, Long scopeId, String name) {
    }

    /** 申請者がスコープへ申請してよい理由。 */
    public enum ApplicantAccess {
        /** 閲覧できる（従来の経路。受け入れ OFF の拒否 {@code MEMBERSHIP_SUPPORTER_DISABLED} は呼び出し側が従来どおり行う）。 */
        VIEWER,
        /** 閲覧はできないが、入口資格のスコープ（受け入れ ON の限定公開）へ申請する。 */
        ENTRY
    }

    /**
     * slug の入口資格を判定し、資格があれば名前を返す（入口 API {@code GET …/{slug}/supporter-entry}）。
     *
     * @param scopeType {@code TEAM} または {@code ORGANIZATION}
     * @param slug      URL の slug
     * @param userId    呼び出し者のユーザー ID
     * @return 入口資格のあるスコープ
     * @throws BusinessException 資格が無いとき（不在の slug と同じ 404）
     */
    public SupporterEntryTarget requireEntry(String scopeType, String slug, Long userId) {
        boolean team = isTeam(scopeType);
        String table = team ? "teams" : "organizations";
        String blocks = team
                ? "SELECT 1 FROM team_blocks b WHERE b.team_id = s.id AND b.user_id = :userId"
                : "SELECT 1 FROM organization_blocks b WHERE b.organization_id = s.id AND b.user_id = :userId";
        List<?> rows = entityManager.createNativeQuery("SELECT s.id, s.name, s.visibility, s.supporter_enabled, "
                        + "s.archived_at, EXISTS (" + blocks + ") FROM " + table + " s "
                        + "WHERE s.slug = :slug AND s.deleted_at IS NULL AND s.lifecycle_status = 'ACTIVE'")
                .setParameter("slug", slug)
                .setParameter("userId", userId)
                .unwrap(NativeQuery.class)
                .addSynchronizedQuerySpace(table)
                .addSynchronizedQuerySpace(team ? "team_blocks" : "organization_blocks")
                .getResultList();
        if (rows.isEmpty()) {
            throw notFound(team);
        }
        Object[] row = (Object[]) rows.get(0);
        if (!isOpen(team, row[2], row[3], row[4]) || isTrue(row[5])) {
            throw notFound(team);
        }
        return new SupporterEntryTarget(scopeType, ((Number) row[0]).longValue(), String.valueOf(row[1]));
    }

    /**
     * 自己登録（{@code POST …/follow}）の事前検査（§2.1-2）。閲覧できれば {@link ApplicantAccess#VIEWER}、閲覧できなくても
     * 受け入れ ON の限定公開なら {@link ApplicantAccess#ENTRY}、どちらでもなければ従来どおりの閲覧拒否（403 {@code VISIBILITY_001}）。
     *
     * <p>ブロックはここでは見ない。自己登録の関所（{@link MembersOnlyTeamEntryGuard#lockUsersThenAssertSelfRegistrationAllowed}）が
     * users 行のロック後に読み、限定公開なら同じ 403 {@code VISIBILITY_001} に変換する（ブロックの照会を 1 本に保つ。AC-1128-29）。
     * 公開範囲・受け入れの最終判定も関所がロックして読んだ値で行う（ここは競合の窓を閉じない事前検査）。</p>
     *
     * @param scopeType {@code TEAM} または {@code ORGANIZATION}
     * @param scopeId   解決済みのチーム ID・組織 ID
     * @param userId    申請者のユーザー ID
     * @return 申請してよい理由
     * @throws BusinessException 閲覧できず入口資格も無いとき（403 {@code VISIBILITY_001}）
     */
    public ApplicantAccess requireViewerOrEntryEligible(String scopeType, Long scopeId, Long userId) {
        boolean team = isTeam(scopeType);
        ReferenceType type = team ? ReferenceType.TEAM : ReferenceType.ORGANIZATION;
        if (contentVisibilityChecker.canView(type, scopeId, userId)) {
            return ApplicantAccess.VIEWER;
        }
        String table = team ? "teams" : "organizations";
        List<?> rows = entityManager.createNativeQuery("SELECT visibility, supporter_enabled, archived_at FROM " + table
                        + " WHERE id = :id AND deleted_at IS NULL AND lifecycle_status = 'ACTIVE'")
                .setParameter("id", scopeId)
                .unwrap(NativeQuery.class)
                .addSynchronizedQuerySpace(table)
                .getResultList();
        if (!rows.isEmpty()) {
            Object[] row = (Object[]) rows.get(0);
            if (isOpen(team, row[0], row[1], row[2])) {
                return ApplicantAccess.ENTRY;
            }
        }
        // 閲覧できず資格も無い: 従来の閲覧拒否（拒否の監査記録を含む）に委ねる
        contentVisibilityChecker.assertCanView(type, scopeId, userId);
        return ApplicantAccess.VIEWER;
    }

    /** 未アーカイブ・受け入れ ON・メンバー限定でない（PUBLIC または限定公開）。 */
    private static boolean isOpen(boolean team, Object visibility, Object supporterEnabled, Object archivedAt) {
        if (archivedAt != null || !isTrue(supporterEnabled) || visibility == null) {
            return false;
        }
        return !(team && MembersOnlyTeamEntryGuard.isMembersOnlyVisibility(String.valueOf(visibility)));
    }

    private static BusinessException notFound(boolean team) {
        return new BusinessException(team ? TeamErrorCode.TEAM_001 : OrgErrorCode.ORG_001);
    }

    private static boolean isTeam(String scopeType) {
        if (TEAM.equals(scopeType)) {
            return true;
        }
        if (ORGANIZATION.equals(scopeType)) {
            return false;
        }
        throw new IllegalArgumentException("未知のスコープ種別: " + scopeType);
    }

    private static boolean isTrue(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.intValue() != 0;
        }
        return value != null && "true".equalsIgnoreCase(String.valueOf(value));
    }
}
