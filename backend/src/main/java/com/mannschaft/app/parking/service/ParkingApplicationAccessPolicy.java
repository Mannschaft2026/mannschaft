package com.mannschaft.app.parking.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.parking.ParkingScopeType;
import com.mannschaft.app.proxy.ProxyInputContext;
import com.mannschaft.app.team.service.TeamOrgMembershipQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 駐車場申請の閲覧範囲・申請資格の判定（CMP-260930-0233）。
 *
 * <p>{@code @Transactional} を付けない入口専用コンポーネント。{@link AccessControlService} は内部で
 * 他ドメイン（role / membership）の Repository に到達するため、{@code @Transactional} な Service /
 * Guard の内側から呼ぶと D-3T（推移的クロスドメイン番人）に新規違反を作る。判定は Controller から
 * 本クラス経由で行い、結果（boolean）だけを Service へ渡す。</p>
 */
@Component
@RequiredArgsConstructor
public class ParkingApplicationAccessPolicy {

    /** 申請の全件閲覧・承認・却下・抽選に要る権限名（ADMIN 自動付与・DEPUTY_ADMIN 手動付与）。 */
    public static final String MANAGE_PARKING = "MANAGE_PARKING";

    private final AccessControlService accessControlService;
    private final ProxyInputContext proxyInputContext;
    private final TeamOrgMembershipQueryService teamOrgMembershipQueryService;

    /**
     * 申請を全件閲覧できるか（ADMIN、または MANAGE_PARKING を持つ DEPUTY_ADMIN）。
     * それ以外は本人分のみ閲覧できる。
     */
    public boolean canViewAll(String scopeType, Long scopeId, Long userId) {
        return accessControlService.hasAdminOrPermissionInScope(userId, scopeId, scopeType, MANAGE_PARKING);
    }

    /** 正式メンバー以上（SUPPORTER を除く）であることを要求する。非該当は 403（COMMON_002）。 */
    public void requireRegularMember(String scopeType, Long scopeId, Long userId) {
        accessControlService.checkRegularMemberOrAbove(userId, scopeId, scopeType);
    }

    /**
     * 承認・却下・抽選の入口で ADMIN または MANAGE_PARKING 保有者であることを要求する。
     * 申請 ID の存在を問わず 403（COMMON_002）にするため、Service の存在確認より前に呼ぶ（存在オラクル解消）。
     */
    public void requireManage(String scopeType, Long scopeId, Long userId) {
        accessControlService.checkAdminOrHasPermissionInScope(userId, scopeId, scopeType, MANAGE_PARKING);
    }

    /**
     * 申請者（車両照合の対象）を解決する。操作者は正式メンバー以上であること。
     * 代理入力時は同意書に {@code PARKING_APPLICATION} スコープが要り、代理対象者も正式メンバー以上であること。
     * 非該当は 403（COMMON_002）。
     *
     * @return 通常は操作者、代理入力時は代理対象者
     */
    public Long resolveApplicant(String scopeType, Long scopeId, Long actorId) {
        requireRegularMember(scopeType, scopeId, actorId);
        if (!proxyInputContext.isProxy()) {
            return actorId;
        }
        if (!proxyInputContext.hasScope("PARKING_APPLICATION")) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        Long subjectId = proxyInputContext.getSubjectUserId();
        requireRegularMember(scopeType, scopeId, subjectId);
        return subjectId;
    }

    /**
     * {@link #resolveApplicant} に加え、代理入力時は同意書の有効範囲（組織）が申込先に及ぶことを要求する（CMP-261124-2329）。
     *
     * <p>同意書の有効範囲は組織単位（F14.1 {@code proxy_input_consents.organization_id}）。操作者と代理対象者が
     * 複数の組織に所属していても、組織 A で承認された同意書で組織 B のスコープへ代理入力させない。
     * 組織スコープは申込先の組織そのもの、チームスコープは対象チームの ACTIVE な親組織のいずれかが同意書の組織と
     * 一致することを要求する。不一致は同意スコープ不足と同じ 403（COMMON_002）にそろえ、拒否理由を区別させない。</p>
     *
     * @return 通常は操作者、代理入力時は代理対象者
     */
    public Long resolveApplicantWithinConsentOrganization(String scopeType, Long scopeId, Long actorId) {
        Long applicantId = resolveApplicant(scopeType, scopeId, actorId);
        if (proxyInputContext.isProxy() && !consentCovers(scopeType, scopeId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        return applicantId;
    }

    /** 同意書の組織が申込先（組織そのもの、またはチームの ACTIVE な親組織）に一致するか。 */
    private boolean consentCovers(String scopeType, Long scopeId) {
        Long consentOrganizationId = proxyInputContext.getConsentOrganizationId();
        if (consentOrganizationId == null || scopeId == null) {
            return false;
        }
        if (ParkingScopeType.ORGANIZATION.name().equals(scopeType)) {
            return consentOrganizationId.equals(scopeId);
        }
        if (ParkingScopeType.TEAM.name().equals(scopeType)) {
            return teamOrgMembershipQueryService.findActiveOrganizationIds(scopeId).contains(consentOrganizationId);
        }
        return false;
    }
}
