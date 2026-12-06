package com.mannschaft.app.chart.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * カルテの管理経路の認可（CMP-261205-2113）。
 *
 * <p>カルテ（顧客の施術記録・アレルギー等）はチームの管理者だけが扱う。管理者とは
 * チームの ADMIN、または {@code MANAGE_CHARTS} を持つ DEPUTY_ADMIN（既定では DEPUTY_ADMIN は持たない）。
 * MEMBER・SUPPORTER・GUEST・非所属・SYSTEM_ADMIN（チームの管理者でない場合）は 403（COMMON_002）。</p>
 *
 * <p>判定は {@link ScopeContentAccessGate} を通す（中身の読み取り資格 → 管理権限の順）。
 * 呼び出し側は対象カルテを引く前に呼ぶこと（存在の有無で応答を変えないため。他チームのカルテ ID は
 * 自チームの経路で引いても 404 になる）。</p>
 *
 * <p>{@code @Transactional} を持たない（認可の境界は D-3T の走査が止まる門に置く）。</p>
 */
@Component
@RequiredArgsConstructor
public class ChartAccessAuthorizer {

    private static final String SCOPE_TEAM = "TEAM";

    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * カルテの管理経路を要求する。管理者でなければ 403（COMMON_002）。
     *
     * @param userId 操作者
     * @param teamId 経路のチーム ID
     */
    public void requireManage(Long userId, Long teamId) {
        scopeContentAccessGate.checkScopeContentAccess(userId, teamId, SCOPE_TEAM);
        // MANAGE_CHARTS は V285 で登録（ADMIN にだけ既定付与。権限名カタログの番人が文字列リテラルを照合する）
        if (!scopeContentAccessGate.hasScopeAdminOrPermission(userId, teamId, SCOPE_TEAM, "MANAGE_CHARTS")) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /** CMP-261205-2114 試練用の未実装の骨組み（出陣で実装する）。 */
    public void requireCustomerInTeam(Long customerUserId, Long teamId) {
    }
}
