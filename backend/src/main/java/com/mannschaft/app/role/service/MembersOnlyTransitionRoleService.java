package com.mannschaft.app.role.service;

import com.mannschaft.app.role.entity.PermissionGroupEntity;
import com.mannschaft.app.role.entity.RoleEntity;
import com.mannschaft.app.role.repository.InviteTokenRepository;
import com.mannschaft.app.role.repository.PermissionGroupRepository;
import com.mannschaft.app.role.repository.RoleRepository;
import com.mannschaft.app.role.repository.UserPermissionGroupRepository;
import com.mannschaft.app.role.repository.UserRoleRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 非公開化フローの role ドメイン側（CMP-261124-0159・F01.2 03「非公開化フロー」手順 5）。
 *
 * <p>チームの公開範囲を「メンバー限定」へ変えるとき、同じトランザクションで次を集合演算で行う。</p>
 * <ul>
 *   <li>GUEST の割当を一括 DELETE（最後の ADMIN 保護の対象外。GUEST は在籍を持たないので在籍系イベントは発行しない）</li>
 *   <li>外したサポーター・ゲストのパーミッショングループ割当を削除（{@link RolePermissionCleanupService#removeMismatched}
 *       が 1 人ずつ行う離脱時の掃除の一括版）</li>
 *   <li>未失効の SUPPORTER 招待トークンを一括失効（MEMBER のトークンは触らない）</li>
 *   <li>チーム単位の認可キャッシュ世代を 1 回だけ進める</li>
 * </ul>
 *
 * <p>このクラスは role ドメインの Repository だけを使う。呼び出し元（team ドメインの
 * {@code TeamVisibilityTransitionFacade}）のトランザクションに参加する（{@code REQUIRED}。D-3P-1 により他ドメインから {@code MANDATORY} を呼ばない）。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MembersOnlyTransitionRoleService {

    static final String GUEST_ROLE = "GUEST";
    private static final String TEAM_SCOPE = "TEAM";
    /** パーミッショングループ割当の削除で 1 文に載せる利用者数の上限（IN 句の大きさを有界にする）。 */
    static final int USER_CHUNK_SIZE = 1000;

    private final RoleRepository roleRepository;
    private final UserRoleRepository userRoleRepository;
    private final PermissionGroupRepository permissionGroupRepository;
    private final UserPermissionGroupRepository userPermissionGroupRepository;
    private final InviteTokenRepository inviteTokenRepository;
    private final RolePermissionCacheGenerationService generationService;

    /** チームの GUEST 数（事前問い合わせの {@code guestsToRemove}）。 */
    @Transactional(readOnly = true)
    public long countGuests(Long teamId) {
        return roleRepository.findByName(GUEST_ROLE)
                .map(guest -> userRoleRepository.countByTeamIdAndRoleId(teamId, guest.getId()))
                .orElse(0L);
    }

    /**
     * チームの GUEST の割当を持つ利用者（非公開化で GUEST 由来の在籍も終えるために、在籍の終了より前に引く。1 本＋ロール名の解決）。
     * 呼び出し側がチーム行を {@code FOR UPDATE} で取っているので、この後に GUEST が増えることはない。
     */
    @Transactional
    public List<Long> findGuestUserIds(Long teamId) {
        return roleRepository.findByName(GUEST_ROLE)
                .map(guest -> userRoleRepository.findUserIdsByTeamIdAndRoleId(teamId, guest.getId()))
                .orElse(List.of());
    }

    /** チームの未失効の SUPPORTER 招待トークン数（事前問い合わせの {@code supporterInviteTokensToRevoke}）。 */
    @Transactional(readOnly = true)
    public long countUnrevokedSupporterInviteTokens(Long teamId) {
        return inviteTokenRepository.countUnrevokedSupporterTokensByTeam(teamId);
    }

    /**
     * 非公開化の role 側の後始末を行う。
     *
     * @param teamId             チーム ID（呼び出し側がチーム行を {@code FOR UPDATE} で取っていること）
     * @param removedSupporterIds 同じトランザクションで在籍を終えたサポーターの user_id（パーミッショングループ割当の掃除に使う）
     * @return 外したゲストの user_id と失効させた SUPPORTER 招待トークン数
     */
    @Transactional
    public Result cleanUpForMembersOnlyTransition(Long teamId, Collection<Long> removedSupporterIds) {
        Long guestRoleId = roleRepository.findByName(GUEST_ROLE).map(RoleEntity::getId).orElse(null);
        List<Long> guestUserIds = guestRoleId == null
                ? List.of()
                : userRoleRepository.findUserIdsByTeamIdAndRoleId(teamId, guestRoleId);

        Set<Long> removedUsers = new LinkedHashSet<>(removedSupporterIds);
        removedUsers.addAll(guestUserIds);
        int permissionAssignments = removePermissionGroupAssignments(teamId, removedSupporterIds, guestUserIds);

        int guests = 0;
        if (!guestUserIds.isEmpty()) {
            guests = userRoleRepository.deleteAllByTeamIdAndRoleId(teamId, guestRoleId);
        }
        int revokedTokens = inviteTokenRepository.revokeUnrevokedSupporterTokensByTeam(teamId);
        if (!removedUsers.isEmpty() || revokedTokens > 0) {
            // 権限キャッシュの無効化はチーム単位で 1 回だけ（人数に比例させない）
            generationService.incrementGeneration(TEAM_SCOPE, teamId);
        }
        log.info("非公開化に伴うロール側の後始末: teamId={}, guests={}, permissionAssignments={}, revokedSupporterTokens={}",
                teamId, guests, permissionAssignments, revokedTokens);
        return new Result(List.copyOf(guestUserIds), revokedTokens);
    }

    /**
     * 外したサポーター・ゲストのパーミッショングループ割当を削除する。区分（サポーター・ゲスト）ごとに 1,000 人単位で 1 文
     * （区分をまとめると、サポーター 1,000 人＋ゲストで区切りが 1 つ増え、在籍サポーター数ぶんの本数が一定にならない。AC-0159-106）。
     */
    private int removePermissionGroupAssignments(Long teamId, Collection<Long> supporterIds, Collection<Long> guestIds) {
        if (supporterIds.isEmpty() && guestIds.isEmpty()) {
            return 0;
        }
        List<Long> groupIds = permissionGroupRepository.findByTeamId(teamId).stream()
                .map(PermissionGroupEntity::getId)
                .toList();
        if (groupIds.isEmpty()) {
            return 0;
        }
        Set<Long> guestsOnly = new LinkedHashSet<>(guestIds);
        guestsOnly.removeAll(new LinkedHashSet<>(supporterIds));
        return deleteAssignmentsInChunks(groupIds, new ArrayList<>(new LinkedHashSet<>(supporterIds)))
                + deleteAssignmentsInChunks(groupIds, new ArrayList<>(guestsOnly));
    }

    private int deleteAssignmentsInChunks(List<Long> groupIds, List<Long> userIds) {
        int removed = 0;
        for (int from = 0; from < userIds.size(); from += USER_CHUNK_SIZE) {
            removed += userPermissionGroupRepository.deleteByGroupIdInAndUserIdIn(
                    groupIds, userIds.subList(from, Math.min(from + USER_CHUNK_SIZE, userIds.size())));
        }
        return removed;
    }

    /**
     * role 側の後始末の結果。
     *
     * @param removedGuestUserIds          外したゲストの user_id
     * @param revokedSupporterInviteTokens 失効させた SUPPORTER 招待トークン数
     */
    public record Result(List<Long> removedGuestUserIds, int revokedSupporterInviteTokens) { }
}
