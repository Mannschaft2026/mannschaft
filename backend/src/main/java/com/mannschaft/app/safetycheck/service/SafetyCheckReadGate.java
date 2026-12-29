package com.mannschaft.app.safetycheck.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeConcealingAccessGate;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.safetycheck.SafetyCheckErrorCode;
import com.mannschaft.app.safetycheck.SafetyCheckScopeType;
import com.mannschaft.app.safetycheck.entity.SafetyCheckEntity;
import com.mannschaft.app.safetycheck.repository.SafetyCheckRepository;
import com.mannschaft.app.safetycheck.repository.SafetyCheckTemplateRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Optional;

/**
 * 安否確認の API を扱ってよい利用者かを、Service のトランザクションの外で判定する入口。
 *
 * <p>非公開チームの親チーム上限（CMP-261124-0159 PR-W2・F00 §20）、明示の GUEST の除外、存在の秘匿
 * （CMP-261226-0028・docs/security/01_authorization_baseline.md §3.3.2）を受け持つ。Controller からだけ呼び、
 * Service からは呼ばない（他ドメインのロール照会を安否確認のトランザクションに入れないため。番人 D-3T）。
 * 自前ではトランザクションを開かない。</p>
 */
@Component
@RequiredArgsConstructor
public class SafetyCheckReadGate {

    private final SafetyCheckRepository safetyCheckRepository;
    private final SafetyCheckTemplateRepository templateRepository;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final ScopeConcealingAccessGate scopeConcealingAccessGate;
    private final SafetyCheckAudienceResolver audienceResolver;

    /**
     * スコープ内容を読める在籍者で、明示の GUEST ロールを持たないこと。GUEST は安否確認の対象外なので、
     * 在籍行が残っていても、在籍の無い GUEST と同じく読めない（読めるのに回答だけ拒否される状態を作らない）。
     */
    private boolean canReadScope(Long userId, SafetyCheckScopeType scopeType, Long scopeId) {
        return scopeContentAccessGate.canAccessScopeContent(userId, scopeId, scopeType.name())
                && !audienceResolver.isGuest(userId, scopeType, scopeId);
    }

    /** 一覧・履歴: スコープ内容を読める在籍者だけ通す。拒否は部外者と同じ ACCESS_DENIED。 */
    public void requireScopeReadable(Long userId, String scopeType, Long scopeId) {
        parseScopeType(scopeType).ifPresent(scope -> {
            if (scope == SafetyCheckScopeType.GROUP || !canReadScope(userId, scope, scopeId)) {
                throw new BusinessException(SafetyCheckErrorCode.ACCESS_DENIED);
            }
        });
    }

    /** 詳細: 上限を越える閲覧者は存在秘匿の 404（部外者と同一）。 */
    public void requireCheckReadable(Long userId, Long safetyCheckId) {
        Optional<SafetyCheckEntity> check = safetyCheckRepository.findById(safetyCheckId);
        if (check.isEmpty()) {
            return;
        }
        SafetyCheckEntity entity = check.get();
        if (entity.getScopeType() == SafetyCheckScopeType.GROUP
                || !canReadScope(userId, entity.getScopeType(), entity.getScopeId())) {
            throw new BusinessException(SafetyCheckErrorCode.SAFETY_CHECK_NOT_FOUND);
        }
    }

    /**
     * 回答: {@code GROUP} の安否確認（所属を解決できない）と、明示の GUEST ロールを持つ人（在籍行があっても対象外）は、
     * 不在・部外者と同一の 404 で拒否する（F03.6。在籍の確認は {@link SafetyResponseService#respond} が行う）。ロールの照会が安否確認の
     * トランザクションから他ドメインの Repository へ届かないよう、Service ではなくここに置く（番人 D-3T）。
     */
    public void requireRespondable(Long userId, Long safetyCheckId) {
        safetyCheckRepository.findById(safetyCheckId).ifPresent(entity -> {
            if (entity.getScopeType() == SafetyCheckScopeType.GROUP
                    || audienceResolver.isGuest(userId, entity.getScopeType(), entity.getScopeId())) {
                throw new BusinessException(SafetyCheckErrorCode.SAFETY_CHECK_NOT_FOUND);
            }
        });
    }

    /**
     * 管理操作（結果集計・未回答者・一括回答・リマインド・終了）: 対象スコープの ADMIN / DEPUTY_ADMIN だけ通す（CMP-261226-0028）。
     * スコープに所属しない人・明示の GUEST・{@code GROUP} の安否確認には、不在と完全に同じ 404 を返して存在を見せない。
     * 存在を既に知っている同じスコープの一般メンバーには 403（COMMON_002）を返す。判定順と親チーム上限の扱いは
     * {@link ScopeConcealingAccessGate#requireAdminOrConceal} に従う。Service の権限検査は二重の防御として残している。
     */
    public void requireManageable(Long userId, Long safetyCheckId) {
        SafetyCheckEntity entity = safetyCheckRepository.findById(safetyCheckId)
                .orElseThrow(() -> new BusinessException(SafetyCheckErrorCode.SAFETY_CHECK_NOT_FOUND));
        if (entity.getScopeType() == SafetyCheckScopeType.GROUP
                || audienceResolver.isGuest(userId, entity.getScopeType(), entity.getScopeId())) {
            throw new BusinessException(SafetyCheckErrorCode.SAFETY_CHECK_NOT_FOUND);
        }
        scopeConcealingAccessGate.requireAdminOrConceal(userId, entity.getScopeId(), entity.getScopeType().name(),
                SafetyCheckErrorCode.SAFETY_CHECK_NOT_FOUND);
    }

    /** テンプレート一覧: 明示の GUEST は在籍行があっても部外者と同じ ACCESS_DENIED。在籍の確認は Service が行う。 */
    public void requireNotGuestForTemplates(Long userId, String scopeType, Long scopeId) {
        parseScopeType(scopeType).filter(scope -> audienceResolver.isGuest(userId, scope, scopeId)).ifPresent(scope -> {
            throw new BusinessException(SafetyCheckErrorCode.ACCESS_DENIED);
        });
    }

    /**
     * テンプレートの詳細・更新: 明示の GUEST は在籍行があっても不在と同じ 404。スコープを持たないシステム既定は
     * 全スコープ共通の文言なので対象外。在籍・管理者の確認は Service が行う。
     */
    public void requireNotGuestForTemplate(Long userId, Long templateId) {
        templateRepository.findById(templateId)
                .filter(template -> template.getScopeType() != null && template.getScopeId() != null)
                .filter(template -> audienceResolver.isGuest(userId, template.getScopeType(), template.getScopeId()))
                .ifPresent(template -> {
                    throw new BusinessException(SafetyCheckErrorCode.TEMPLATE_NOT_FOUND);
                });
    }

    /** 不正な種別は空。従来どおり Service が 400 で拒否する。 */
    private static Optional<SafetyCheckScopeType> parseScopeType(String scopeType) {
        return Arrays.stream(SafetyCheckScopeType.values()).filter(type -> type.name().equals(scopeType)).findFirst();
    }
}
