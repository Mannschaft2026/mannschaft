package com.mannschaft.app.parking.service;

import com.mannschaft.app.common.AccessControlService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * サブリース決済履歴の閲覧資格のうち、スコープのロールに依存する部分の判定（CMP-261202-0040）。
 *
 * <p>F09.3 の payments EP の許可主体は「サブリースの提供者 or 借り手 or ADMIN」。提供者・借り手の照合は
 * 駐車場ドメインの行だけで決まるため {@link ParkingSubleaseService#getPayments} が行い、ADMIN かどうかの
 * 判定だけを本クラスが受け持つ。DEPUTY_ADMIN は {@code MANAGE_PARKING} の有無を問わず許可主体に含めない
 * （設計書は他 EP では「ADMIN / DEPUTY_ADMIN（MANAGE_PARKING）」と併記し、本 EP は ADMIN のみを挙げている）。</p>
 *
 * <p>{@code @Transactional} を付けない入口専用コンポーネント（{@link ParkingApplicationAccessPolicy} と同じ理由）。
 * {@link AccessControlService} は他ドメイン（role / membership）の Repository に到達するため、Controller から
 * tx の外で呼び、結果（boolean）だけを Service へ渡す（D-3T）。</p>
 */
@Component
@RequiredArgsConstructor
public class ParkingSubleasePaymentAccessPolicy {

    private final AccessControlService accessControlService;

    /** 当該スコープの ADMIN か（DEPUTY_ADMIN・SYSTEM_ADMIN のスコープ外ロールは含めない）。 */
    public boolean isScopeAdmin(String scopeType, Long scopeId, Long userId) {
        return accessControlService.isAdmin(userId, scopeId, scopeType);
    }
}
