package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 募集（札）とテンプレートの管理の<b>認可ゲート</b>（トランザクションの外。CMP-261217-1436）。
 *
 * <h2>方針（マスター御裁可 2026-12-27）</h2>
 * <ul>
 *   <li>募集の管理（作成・テンプレートからの作成・編集・公開・取り下げ・アーカイブ・配信対象・参加者一覧・出席・申込確定）と
 *       テンプレートの作成・編集・アーカイブは、ADMIN と {@value #MANAGE_RECRUITMENTS} を持つ DEPUTY_ADMIN だけに許可する
 *       （チーム・組織とも）。DEPUTY_ADMIN だというだけでは許可しない。権限を持つ DEPUTY_ADMIN は ADMIN とまったく同じ操作が
 *       できる（他人・ADMIN の札でも。Q1/Q2/Q7/Q10/Q8）。</li>
 *   <li><b>在籍を要求する</b>。ADMIN の判定（{@code AccessControlService#hasAdminOrPermissionInScope}）は user_roles だけを見て
 *       在籍を問わないため、チームは {@link ScopeContentAccessGate#filterActiveMemberKindMembers}（在籍中・MEMBER 種別・在籍の
 *       アーカイブなし・SUPPORTER 行なし・利用者が未削除かつ ACTIVE。予約の門と同じ）、組織は
 *       {@link ScopeContentAccessGate#filterActiveMemberKindOrganizationMembers}（チームと同じ基準の組織版）を AND する。
 *       SUPPORTER 種別の在籍しか無い人は、ロールが ADMIN でも管理者として扱わない（チーム・組織とも）。在籍を失ってロールだけ残った ADMIN は管理者として扱わない。</li>
 *   <li><b>SYSTEM_ADMIN を特別扱いしない</b>（docs/security/03_role_authority_model.md §3.6）。スコープの ADMIN でも権限付きの
 *       DEPUTY_ADMIN でもない SYSTEM_ADMIN は、他の部外者と同じに拒否する（SYSTEM_ADMIN の判定そのものを呼ばない）。</li>
 *   <li>個人札（PERSONAL）・GLOBAL は在籍の概念が無いので常に false。個人札の本人判定は呼び出し側の従来の判定に委ねる。</li>
 * </ul>
 *
 * <h2>拒否の応答</h2>
 * <p>門は真偽だけを返す。403（在籍者・公開中の札）と 404（部外者 × 非公開の札）の書き分けは呼び出し側の Facade が行う。</p>
 *
 * <h2>トランザクションの外で使う（D-3T）</h2>
 * <p>{@code @Transactional} を付けない。tx 本体（募集・参加者・テンプレートの Service）から呼ばず、Facade と Controller
 * （いずれも tx の外）で評価する。</p>
 */
@Component
@RequiredArgsConstructor
public class RecruitmentManageAccessGate {

    /** 募集管理の権限名（V183 で登録済み。ADMIN は自動付与、DEPUTY_ADMIN は権限グループで手動付与）。 */
    public static final String MANAGE_RECRUITMENTS = "MANAGE_RECRUITMENTS";

    private final AccessControlService accessControlService;

    /** チームの在籍の判定（予約の門・管理者宛通知の宛先と同じ正本）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 募集を管理できるか（例外を投げない）。ADMIN、または MANAGE_RECRUITMENTS を持つ DEPUTY_ADMIN で、かつスコープに在籍する人。
     *
     * @param userId    利用者 ID（null は拒否）
     * @param scopeType 募集・テンプレートのスコープ種別（TEAM / ORGANIZATION 以外は拒否）
     * @param scopeId   スコープ ID（null は拒否）
     * @return 管理できるなら true
     */
    public boolean canManage(Long userId, RecruitmentScopeType scopeType, Long scopeId) {
        if (userId == null || scopeId == null) {
            return false;
        }
        if (scopeType == RecruitmentScopeType.TEAM) {
            return accessControlService.hasAdminOrPermissionInScope(userId, scopeId, "TEAM", MANAGE_RECRUITMENTS)
                    && scopeContentAccessGate.filterActiveMemberKindMembers(scopeId, List.of(userId)).contains(userId);
        }
        if (scopeType == RecruitmentScopeType.ORGANIZATION) {
            return accessControlService.hasAdminOrPermissionInScope(
                    userId, scopeId, "ORGANIZATION", MANAGE_RECRUITMENTS)
                    && scopeContentAccessGate.filterActiveMemberKindOrganizationMembers(scopeId, List.of(userId))
                    .contains(userId);
        }
        return false;
    }

    /**
     * 自分が作った下書きを「見るだけ」できる在籍か（CMP-261217-1435。マスター御裁可）。作成者本人かどうかは呼び出し側が
     * 照合する（本メソッドは在籍だけを見る）。
     *
     * <p>在籍はスコープの中身を読める在籍者（{@link ScopeContentAccessGate#canAccessScopeContentWithoutExemption}:
     * {@code isMember}（SUPPORTER を含む）と、非公開チームでは正式メンバー以上の親チーム上限。SYSTEM_ADMIN の上限免除なし）。
     * 管理の権限を失った作成者・サポーターに変わった作成者も在籍中なら真、在籍を失った作成者・上限を越える作成者は偽。
     * {@link #canManage} より緩い（管理には MEMBER 種別の在籍を要求する）のは、見るだけの許可だから。</p>
     *
     * @param userId    利用者 ID（null は拒否）
     * @param scopeType 募集のスコープ種別（TEAM / ORGANIZATION 以外は拒否）
     * @param scopeId   スコープ ID（null は拒否）
     * @return 在籍中なら true
     */
    public boolean isInScopeForOwnDraft(Long userId, RecruitmentScopeType scopeType, Long scopeId) {
        if (userId == null || scopeId == null) {
            return false;
        }
        if (scopeType == RecruitmentScopeType.TEAM) {
            return scopeContentAccessGate.canAccessScopeContentWithoutExemption(userId, scopeId, "TEAM");
        }
        if (scopeType == RecruitmentScopeType.ORGANIZATION) {
            return scopeContentAccessGate.canAccessScopeContentWithoutExemption(userId, scopeId, "ORGANIZATION");
        }
        return false;
    }
}
