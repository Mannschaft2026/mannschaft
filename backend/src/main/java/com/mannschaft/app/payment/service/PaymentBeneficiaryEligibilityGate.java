package com.mannschaft.app.payment.service;

import com.mannschaft.app.auth.service.ParentalConsentService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.family.service.CareLinkService;
import com.mannschaft.app.organization.service.OrganizationMembershipService;
import com.mannschaft.app.payment.PaymentErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 会費項目の<b>受益者スコープ適格</b>の判定（CMP-261202-0850・fail-closed）。
 *
 * <p>会費・支払い項目を購入（加入・単発決済）できるのは、<b>項目のスコープ（TEAM / ORGANIZATION）に所属する受益者</b>だけである。
 * これは {@link PaymentAuthorizationService#authorizePayment}（<b>払い手</b>が受益者の分を払う権原）とは別の軸で、
 * 認可は「払い手の権原 → 受益者のスコープ所属」の 2 段になる。権原側は解約・スキップにも流用されるため
 * （子の退会後も保護者が解約できる必要がある）、所属を権原側へ混ぜてはならない。</p>
 *
 * <h2>判定内容（旧 {@code MemberPaymentService#isBeneficiaryMember} をそのまま移設・判定は不変）</h2>
 * <p>チーム/組織別の「受益者は会員のみ」設定（{@link PaymentBeneficiarySettingService}・既定 ON）で分岐する。</p>
 * <ul>
 *   <li><b>設定 OFF</b>: {@link AccessControlService#isMemberOrDescendant}（{@code includeSupporters=false}）。
 *       TEAM は応援者も所属していれば可、ORGANIZATION は配下チームの応援者を除外する。</li>
 *   <li><b>設定 ON（既定）</b>: 全スコープで純 SUPPORTER を除外する。TEAM は {@code hasRoleOrAbove(.., "TEAM", "MEMBER")}。
 *       ORGANIZATION は {@code hasRoleOrAbove(.., "ORGANIZATION", "MEMBER")} または
 *       {@link OrganizationMembershipService#isInOrgDistributionAudience}（配下チームの MEMBER を許容）。</li>
 *   <li>退会済み・inactive は上記の判定が {@code left_at IS NULL} 等で除外する。</li>
 *   <li>スコープ（team / org）が未設定の不整合データは判定不能のため<b>非適格</b>（fail-closed・症状を隠さない）。</li>
 * </ul>
 *
 * <h2>エラー契約（docs/security/01_authorization_baseline.md §3.3.2）</h2>
 * <p>非適格は 404 {@link PaymentErrorCode#PAYMENT_ITEM_NOT_FOUND}（PAYMENT_001）で、<b>不在の項目 ID と
 * status・code・message が完全に一致</b>する（項目の存在を非所属者に教えない）。{@code USER_NOT_MEMBER}
 * （PAYMENT_027）は管理者の手動入金専用で、本ゲートでは使わない。</p>
 *
 * <h2>{@code @Transactional} を付けない理由</h2>
 * <p>本クラスは認可判定（読み取りのみ）で、トランザクション境界を持たない。購入・取得の入口
 * （{@link PaymentItemAccessFacade}）から呼ばれ、課金・起票を行う {@code @Transactional} のサービスより前で評価される
 * （認可を {@code @Transactional} の外へ出す W6a の方針・D-3T）。{@link MemberPaymentService} の手動入金（単一・一括）は
 * 従来の判定を本ゲートへ委譲する。</p>
 *
 * <p>公開メソッドは Entity を受け取らない（サービス API の Entity 露出禁止）ため、項目のスコープ
 * （{@code teamId} / {@code organizationId}）を値で受け取る。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentBeneficiaryEligibilityGate {

    private final PaymentBeneficiaryBatchEligibility batchEligibility;
    private final AccessControlService accessControlService;
    private final PaymentBeneficiarySettingService paymentBeneficiarySettingService;
    private final OrganizationMembershipService organizationMembershipService;
    private final ParentalConsentService parentalConsentService;
    private final CareLinkService careLinkService;

    public record EligibilitySubject(Long userId, Long teamId, Long organizationId) { }

    /** 全件を要求ごとに再評価し、未判定は false として返す。 */
    public java.util.Map<EligibilitySubject, Boolean> isBeneficiaryEligibleBatch(java.util.List<EligibilitySubject> subjects) {
        return batchEligibility.evaluate(subjects);
    }

    /**
     * 受益者が項目スコープの適格者（所属する受益者）かを返す。
     *
     * @param beneficiaryUserId 受益者
     * @param teamId            項目の team_id（組織スコープの項目は {@code null}）
     * @param organizationId    項目の organization_id（チームスコープの項目は {@code null}）
     */
    public boolean isBeneficiaryEligible(Long beneficiaryUserId, Long teamId, Long organizationId) {
        if (beneficiaryUserId == null || resolveScopeType(teamId, organizationId) == null) {
            // 判定不能（4 引数版が警告ログを出して false を返す。設定は引かない）。
            return isBeneficiaryEligible(beneficiaryUserId, teamId, organizationId, true);
        }
        return isBeneficiaryEligible(beneficiaryUserId, teamId, organizationId,
                paymentBeneficiarySettingService.isMemberOnly(teamId, organizationId));
    }

    /**
     * {@link #isBeneficiaryEligible(Long, Long, Long)} の、「会員のみ」設定を呼び出し側が解決済みの版。
     *
     * <p>同じスコープの契約を多数評価する再判定（適格喪失の日次バッチ・CMP-261203-1520）が、契約ごとに設定を
     * 引き直さない（N+1）ためのもの。判定内容は 3 引数版と同一で、設定値だけを引数で受ける。</p>
     *
     * @param memberOnly スコープの「受益者は会員のみ」設定（{@link PaymentBeneficiarySettingService#isMemberOnly}）
     */
    public boolean isBeneficiaryEligible(Long beneficiaryUserId, Long teamId, Long organizationId,
                                         boolean memberOnly) {
        String scopeType = resolveScopeType(teamId, organizationId);
        Long scopeId = teamId != null ? teamId : organizationId;
        if (beneficiaryUserId == null || scopeType == null || scopeId == null) {
            log.warn("受益者の所属を判定できません（スコープ未設定または受益者不明）: userId={}, teamId={}, organizationId={}",
                    beneficiaryUserId, teamId, organizationId);
            return false;
        }

        if (!memberOnly) {
            // 設定 OFF: 従来挙動（応援者も受益者可。TEAM は SUPPORTER 許容・ORG は配下 SUPPORTER 除外）。
            return accessControlService.isMemberOrDescendant(beneficiaryUserId, scopeId, scopeType, false);
        }

        // 設定 ON（既定・会員のみ）: 全スコープで純 SUPPORTER を除外し、組織配下 MEMBER は許容する。
        if ("ORGANIZATION".equals(scopeType)) {
            return accessControlService.hasRoleOrAbove(beneficiaryUserId, scopeId, "ORGANIZATION", "MEMBER")
                    || organizationMembershipService.isInOrgDistributionAudience(scopeId, beneficiaryUserId, false);
        }
        return accessControlService.hasRoleOrAbove(beneficiaryUserId, scopeId, "TEAM", "MEMBER");
    }

    /**
     * 受益者が適格でなければ {@link PaymentErrorCode#PAYMENT_ITEM_NOT_FOUND}（404・不在と同一）を投げる。
     *
     * <p>呼び出し側は<b>払い手の権原検証（authorizePayment）の後</b>、課金・起票・二重判定の<b>前</b>に呼ぶこと
     * （権原より先に呼ぶと、任意のユーザー ID の所属有無を 403/404 の差で探れてしまう）。</p>
     */
    public void requireBeneficiaryEligible(Long beneficiaryUserId, Long teamId, Long organizationId) {
        if (!isBeneficiaryEligible(beneficiaryUserId, teamId, organizationId)) {
            log.info("会費受益者がスコープ非所属（購入拒否）: userId={}, teamId={}, organizationId={}",
                    beneficiaryUserId, teamId, organizationId);
            throw new BusinessException(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND);
        }
    }

    /**
     * 閲覧者が項目を開いてよいか（項目取得 GET の許可条件）を返す。
     *
     * <p>閲覧者本人が適格、または閲覧者の承認済み保護者リンク（parental_consent_links=APPROVED・
     * user_care_links=ACTIVE の PARENT）の子のいずれかが適格なら true。非所属の保護者が所属の子のために
     * 加入ページを開けるようにするためで、{@link PaymentAuthorizationService#authorizePayment} の GUARDIAN と同じ
     * 保護者リンクを根拠にする（開けるなら加入もできる、で一致する）。</p>
     */
    public boolean canViewAsBeneficiaryOrGuardian(Long viewerUserId, Long teamId, Long organizationId) {
        if (viewerUserId == null) {
            return false;
        }
        if (isBeneficiaryEligible(viewerUserId, teamId, organizationId)) {
            return true;
        }
        Set<Long> childUserIds = new LinkedHashSet<>();
        childUserIds.addAll(parentalConsentService.listApprovedChildUserIds(viewerUserId));
        childUserIds.addAll(careLinkService.listActiveParentWatchedRecipientIds(viewerUserId));
        childUserIds.remove(viewerUserId);
        return childUserIds.stream().anyMatch(childId -> isBeneficiaryEligible(childId, teamId, organizationId));
    }

    /** スコープ種別を解決する（team_id 優先・いずれも未設定なら {@code null}）。 */
    private static String resolveScopeType(Long teamId, Long organizationId) {
        if (teamId != null) {
            return "TEAM";
        }
        if (organizationId != null) {
            return "ORGANIZATION";
        }
        return null;
    }
}
