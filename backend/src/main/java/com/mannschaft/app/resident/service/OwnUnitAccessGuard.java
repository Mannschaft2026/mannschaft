package com.mannschaft.app.resident.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.resident.repository.ResidentRegistryRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 「自室」の判定（F09.1 §2「閲覧できる範囲」）。
 *
 * <p>自室とは、その居室に、user_id が本人で、退去日がなく、削除されていない居住者がいること。
 * 自室を読めるのは正式な会員だけで、サポーターは居住者として登録されていても読めない。</p>
 */
@Component
@RequiredArgsConstructor
class OwnUnitAccessGuard {

    private final ScopeContentAccessGate scopeContentAccessGate;
    private final ResidentRegistryRepository residentRepository;

    /**
     * 正式な会員が自室を読むことを要求する。違反時は 403（COMMON_002）。
     * 呼び出し側は、在籍と、居室がそのスコープに属することを先に確かめること。
     */
    void checkOwnUnit(Long actorUserId, Long scopeId, String scopeType, Long unitId) {
        if (!scopeContentAccessGate.isScopeRegularMemberOrAbove(actorUserId, scopeId, scopeType)
                || !residentRepository.existsByDwellingUnitIdAndUserIdAndMoveOutDateIsNull(unitId, actorUserId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }
}
