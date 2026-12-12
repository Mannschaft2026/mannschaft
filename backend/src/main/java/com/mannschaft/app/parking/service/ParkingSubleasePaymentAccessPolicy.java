package com.mannschaft.app.parking.service;

import com.mannschaft.app.common.AccessControlService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * サブリース決済履歴の閲覧資格のうち、スコープのロールに依存する部分の判定（CMP-261202-0040、2026-12-09 仕様変更）。
 *
 * <p>F09.3 の payments EP の許可主体は「サブリースの提供者 or 借り手 or ADMIN or MANAGE_PARKING を持つ
 * DEPUTY_ADMIN」。提供者・借り手の照合は駐車場ドメインの行だけで決まるため
 * {@link ParkingSubleaseService#getPayments} が行い、スコープの管理者か（ADMIN、または MANAGE_PARKING を持つ
 * DEPUTY_ADMIN）の判定だけを本クラスが受け持つ。MANAGE_PARKING の無い DEPUTY_ADMIN は許可主体に含めない。</p>
 *
 * <p>{@code @Transactional} を付けない入口専用コンポーネント（{@link ParkingApplicationAccessPolicy} と同じ理由）。
 * {@link AccessControlService} は他ドメイン（role / membership）の Repository に到達するため、Controller から
 * tx の外で呼び、結果（boolean）だけを Service へ渡す（D-3T）。</p>
 */
@Component
@RequiredArgsConstructor
public class ParkingSubleasePaymentAccessPolicy {

    private final AccessControlService accessControlService;

    /**
     * 当該スコープの管理者として決済履歴を閲覧できるか（ADMIN、または MANAGE_PARKING を持つ DEPUTY_ADMIN）。
     * 判定は {@link ParkingApplicationAccessPolicy#canViewAll} と同じ。SYSTEM_ADMIN のスコープ外ロールは含めない。
     */
    public boolean canViewAsManager(String scopeType, Long scopeId, Long userId) {
        return accessControlService.hasAdminOrPermissionInScope(userId, scopeId, scopeType,
                ParkingApplicationAccessPolicy.MANAGE_PARKING);
    }
}
