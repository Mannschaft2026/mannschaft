package com.mannschaft.app.safetycheck.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.safetycheck.SafetyCheckErrorCode;
import com.mannschaft.app.safetycheck.SafetyCheckScopeType;
import com.mannschaft.app.safetycheck.entity.SafetyCheckEntity;
import com.mannschaft.app.safetycheck.repository.SafetyCheckRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 安否確認の読み取りに非公開チームの親チーム上限を課す入口（CMP-261124-0159 PR-W2・F00 §20）。
 *
 * <p>判定は Controller 層から呼ぶこの部品に置く。トランザクションを開かない。対象が存在しない場合は何もせず、従来の Service の 404 に任せる。
 * 安否確認の読み取りメソッドの呼び出し元は {@code SafetyCheckController} だけ（バッチ・他ドメインからの
 * 呼び出しは無い）。</p>
 */
@Component
@RequiredArgsConstructor
public class SafetyCheckReadGate {

    private final SafetyCheckRepository safetyCheckRepository;
    private final ScopeContentAccessGate scopeContentAccessGate;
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
        SafetyCheckScopeType scope;
        try {
            scope = SafetyCheckScopeType.valueOf(scopeType);
        } catch (IllegalArgumentException | NullPointerException e) {
            return; // 不正な種別は従来どおり Service が検証する
        }
        if (scope == SafetyCheckScopeType.GROUP
                || !canReadScope(userId, scope, scopeId)) {
            throw new BusinessException(SafetyCheckErrorCode.ACCESS_DENIED);
        }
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
     * 回答: 明示の GUEST ロールを持つ人は在籍行があっても対象外なので、部外者と同一の 404 で拒否する
     * （F03.6。在籍の確認は {@link SafetyResponseService#respond} が行う）。ロールの照会が安否確認の
     * トランザクションから他ドメインの Repository へ届かないよう、Service ではなくここに置く（番人 D-3T）。
     */
    public void requireNotGuest(Long userId, Long safetyCheckId) {
        safetyCheckRepository.findById(safetyCheckId).ifPresent(entity -> {
            if (audienceResolver.isGuest(userId, entity.getScopeType(), entity.getScopeId())) {
                throw new BusinessException(SafetyCheckErrorCode.SAFETY_CHECK_NOT_FOUND);
            }
        });
    }

    /**
     * 結果集計・未回答者: 管理権限だけで通る経路（在籍を失って user_roles に ADMIN だけ残った人）にも上限を AND する。
     * 拒否は管理権限不足と同じ 403（COMMON_002）。
     */
    public void requireWithinContentCap(Long userId, Long safetyCheckId) {
        safetyCheckRepository.findById(safetyCheckId).ifPresent(entity -> {
            if (scopeContentAccessGate.isBeyondTeamContentCapUnlessSystemAdmin(
                    userId, entity.getScopeId(), entity.getScopeType().name())) {
                throw new BusinessException(CommonErrorCode.COMMON_002);
            }
        });
    }
}
