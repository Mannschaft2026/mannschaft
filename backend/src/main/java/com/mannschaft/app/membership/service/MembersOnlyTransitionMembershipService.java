package com.mannschaft.app.membership.service;

import com.mannschaft.app.membership.domain.EffortShareDisposition;
import com.mannschaft.app.membership.domain.LeaveReason;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.event.MembershipsBulkEndedEvent;
import com.mannschaft.app.membership.repository.MemberPositionRepository;
import com.mannschaft.app.membership.repository.MembershipRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 非公開化フローの membership ドメイン側（CMP-261124-0159・F01.2 03「非公開化フロー」手順 5）。
 *
 * <p>チームの公開範囲を「メンバー限定」へ変えるとき、そのチームの在籍サポーター全員を集合演算で外す。
 * 1 件ずつの {@link MembershipService#leave} と同じ列を同じ値で確定し（退会理由 {@code REMOVED}・
 * 加入期間の共有の扱い {@code REVOKED}・現役役職の自動離任）、後始末のイベントは人数に比例させず
 * {@link MembershipsBulkEndedEvent} を 1 件だけ発行する（精査 M-4）。</p>
 *
 * <p>このクラスは membership ドメインの Repository だけを使う（他ドメインの Repository に触れない）。
 * 呼び出し元（team ドメインの {@code TeamVisibilityTransitionFacade}）のトランザクションに参加し、
 * 単独では動かない（{@link Propagation#MANDATORY}）。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MembersOnlyTransitionMembershipService {

    private final MembershipRepository membershipRepository;
    private final MemberPositionRepository memberPositionRepository;
    private final ApplicationEventPublisher eventPublisher;
    /** {@link MembershipService#leave} と同じ JVM 既定ゾーン基準の壁時計（left_at 等の LocalDateTime 列と突き合わせる）。 */
    @Qualifier("wallClock")
    private final Clock wallClock;

    /**
     * チームの在籍サポーター数（事前問い合わせの {@code supportersToRemove}。COUNT 1 本）。
     */
    @Transactional(readOnly = true)
    public long countActiveSupporters(Long teamId) {
        return membershipRepository.countActiveByScopeAndRoleKind(ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
    }

    /**
     * チームの在籍サポーター全員を外す（問い合わせは人数に比例しない 3 本: 在籍行のロック・役職の離任・在籍の終了）。
     *
     * <p>呼び出し側はチーム行を {@code FOR UPDATE} で先に取っていること（ロック順の規則 teams → memberships。
     * 入口の関所は同じチーム行を {@code FOR SHARE} で読むので、この間に新しいサポーター在籍は作られない）。</p>
     *
     * @param teamId チーム ID
     * @return 外したサポーターの user_id（在籍 ID の昇順）。いなければ空
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<Long> endActiveSupporters(Long teamId) {
        List<Object[]> rows = membershipRepository.lockActiveIdAndUserIdByScopeAndRoleKind(
                ScopeType.TEAM.name(), teamId, RoleKind.SUPPORTER.name());
        if (rows.isEmpty()) {
            return List.of();
        }
        List<MembershipsBulkEndedEvent.EndedMembership> ended = new ArrayList<>(rows.size());
        List<Long> userIds = new ArrayList<>(rows.size());
        for (Object[] row : rows) {
            Long membershipId = ((Number) row[0]).longValue();
            Long userId = ((Number) row[1]).longValue();
            ended.add(new MembershipsBulkEndedEvent.EndedMembership(userId, membershipId));
            userIds.add(userId);
        }
        // MembershipService#leave と同じ時刻源・同じ値で確定する（役職の離任は在籍中の述語で絞るので在籍の終了より前）
        LocalDateTime now = LocalDateTime.now(wallClock);
        int positions = memberPositionRepository.endCurrentOfActiveMembershipsByScopeAndRoleKind(
                ScopeType.TEAM, teamId, RoleKind.SUPPORTER, now);
        int updated = membershipRepository.endActiveByScopeAndRoleKind(
                ScopeType.TEAM, teamId, RoleKind.SUPPORTER, LeaveReason.REMOVED, EffortShareDisposition.REVOKED, now);
        if (updated != rows.size()) {
            // チーム行の排他ロックの下では起きない（起きたら後始末の対象と通知の宛先がずれるので止める）
            throw new IllegalStateException("在籍サポーターの一括終了件数がロックした行数と一致しない: teamId="
                    + teamId + ", locked=" + rows.size() + ", updated=" + updated);
        }
        eventPublisher.publishEvent(new MembershipsBulkEndedEvent(
                ScopeType.TEAM.name(), teamId, ended, MembershipsBulkEndedEvent.Reason.MEMBERS_ONLY_TRANSITION));
        log.info("非公開化に伴うサポーター一括退出: teamId={}, supporters={}, positionsEnded={}", teamId, updated, positions);
        return List.copyOf(userIds);
    }
}
