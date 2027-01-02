package com.mannschaft.app.committee.service;

import com.mannschaft.app.committee.entity.CommitteeEntity;
import com.mannschaft.app.committee.error.CommitteeErrorCode;
import com.mannschaft.app.committee.repository.CommitteeRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 招集状の宛先の表示名（実名）を、見せてよい相手の分だけ一括で解決する。
 *
 * <p>招集の発行は宛先が親組織に在籍するかを検査しない。宛先の実名を無条件に返すと、委員長・副委員長が
 * 任意のユーザー ID を招集するだけで組織の外の利用者の実名を読めてしまう。そのため<b>委員会の親組織に
 * 在籍中の宛先だけ</b>を解決し、それ以外は結果に含めない（呼び出し側は null として返す）。</p>
 *
 * <p>組織側のロール・在籍を読むため、{@code @Transactional} な業務サービスの中からは呼ばない
 * （D-3T。Controller がトランザクションの外で呼ぶ。{@link CommitteeAccessGuard} の「呼び出し位置」と同じ）。
 * 照会数は宛先の件数に依らず一定（委員会・権限ロール・所属ロール・利用者の各 1 本）。</p>
 */
@Service
@RequiredArgsConstructor
public class CommitteeInviteeNameResolver {

    private static final String ORGANIZATION = "ORGANIZATION";

    /**
     * 親組織に在籍しているとみなす有効ロール。GUEST は在籍を伴わないため含めない。SYSTEM_ADMIN は組織のロール行を
     * 持たず {@link AccessControlService#resolveEffectiveRoleNames} に現れないので、運営であるだけでは在籍扱いにならない。
     */
    private static final Set<String> ENROLLED_ROLES = Set.of("ADMIN", "DEPUTY_ADMIN", "MEMBER", "SUPPORTER");

    private final CommitteeRepository committeeRepository;
    private final AccessControlService accessControlService;
    private final NameResolverService nameResolverService;

    /**
     * 宛先の実名（姓 名）を一括で返す。
     *
     * @param committeeId    委員会 ID（認可判定を通過済みであること）
     * @param inviteeUserIds 宛先ユーザー ID
     * @return Map(userId → 実名)。親組織に在籍しない宛先・解決できない宛先は含まれない
     * @throws BusinessException 委員会が不在の場合（{@code NOT_FOUND}）
     */
    public Map<Long, String> resolve(Long committeeId, Collection<Long> inviteeUserIds) {
        if (inviteeUserIds.isEmpty()) {
            return Map.of();
        }
        Long organizationId = committeeRepository.findById(committeeId)
                .map(CommitteeEntity::getOrganizationId)
                .orElseThrow(() -> new BusinessException(CommitteeErrorCode.NOT_FOUND));
        Set<Long> enrolledUserIds = accessControlService
                .resolveEffectiveRoleNames(inviteeUserIds, organizationId, ORGANIZATION).entrySet().stream()
                .filter(entry -> ENROLLED_ROLES.contains(entry.getValue()))
                .map(Map.Entry::getKey)
                .collect(Collectors.toSet());
        return nameResolverService.resolveUserFullNames(enrolledUserIds);
    }
}
