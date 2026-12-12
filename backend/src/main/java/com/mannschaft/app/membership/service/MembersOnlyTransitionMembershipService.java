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
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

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
 * 単独で呼ばれた場合も自分のトランザクションで完結する（{@code REQUIRED}。D-3P-1 により他ドメインから {@code MANDATORY} を呼ばない）。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MembersOnlyTransitionMembershipService {

    /** GUEST の在籍の照会・終了で 1 文に載せる件数の上限（IN 句を有界にする）。 */
    static final int USER_CHUNK_SIZE = 1000;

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
     * チームの在籍サポーター全員と、GUEST の割当で作られた在籍を外す（問い合わせは人数に比例しない。GUEST は 1,000 人単位）。
     *
     * <p>GUEST の付与（{@code RoleService#changeRole} / {@code #assignRole}）は {@code joinMembershipForRoleGrant} で
     * {@code role_kind=MEMBER} の在籍を作る・維持する。非公開化で GUEST の割当だけを消すとこの在籍が残り、正式メンバーとして
     * 非公開の中身を読めてしまうため、GUEST の割当を持つ利用者の在籍も同じトランザクションで終える。チームでのロールは
     * 1 人 1 つ（{@code user_roles} のロール行）なので、GUEST の割当を持つ利用者の在籍は GUEST 由来であり、正式メンバー
     * （MEMBER / ADMIN / DEPUTY_ADMIN の割当を持つ利用者）を外すことはない。</p>
     *
     * <p>呼び出し側はチーム行を {@code FOR UPDATE} で先に取っていること（ロック順の規則 teams → memberships。
     * 入口の関所は同じチーム行を {@code FOR SHARE} で読むので、この間に新しいサポーター在籍・GUEST は作られない）。</p>
     *
     * @param teamId       チーム ID
     * @param guestUserIds チームの GUEST の割当を持つ利用者（{@code MembersOnlyTransitionRoleService#findGuestUserIds}）
     * @return 外したサポーターと、在籍を終えた GUEST の user_id
     */
    @Transactional
    public Result endForMembersOnlyTransition(Long teamId, Collection<Long> guestUserIds) {
        List<Object[]> supporterRows = membershipRepository.lockActiveIdAndUserIdByScopeAndRoleKind(
                ScopeType.TEAM.name(), teamId, RoleKind.SUPPORTER.name());
        List<Long> guests = new ArrayList<>(new LinkedHashSet<>(guestUserIds));
        List<Object[]> guestRows = new ArrayList<>();
        for (int from = 0; from < guests.size(); from += USER_CHUNK_SIZE) {
            guestRows.addAll(membershipRepository.lockActiveIdAndUserIdByScopeAndUserIds(ScopeType.TEAM.name(), teamId,
                    guests.subList(from, Math.min(from + USER_CHUNK_SIZE, guests.size()))));
        }
        if (supporterRows.isEmpty() && guestRows.isEmpty()) {
            return new Result(List.of(), List.of(), 0);
        }
        List<MembershipsBulkEndedEvent.EndedMembership> ended = new ArrayList<>();
        Map<Long, Long> guestMemberships = new LinkedHashMap<>();
        List<Long> supporterUserIds = new ArrayList<>(supporterRows.size());
        java.util.Set<Long> supporterMembershipIds = new java.util.HashSet<>();
        for (Object[] row : supporterRows) {
            Long membershipId = ((Number) row[0]).longValue();
            supporterMembershipIds.add(membershipId);
            if (row[1] == null) {
                // 匿名化済み（退会処理で user_id を NULL にした）の在籍行も終了の対象に含める（下の一括 UPDATE は述語で拾う）。
                // 利用者がいないので、利用者 ID が要る通知・後始末のイベントからだけ除く
                continue;
            }
            Long userId = ((Number) row[1]).longValue();
            ended.add(new MembershipsBulkEndedEvent.EndedMembership(userId, membershipId));
            supporterUserIds.add(userId);
        }
        for (Object[] row : guestRows) {
            Long membershipId = ((Number) row[0]).longValue();
            if (!supporterMembershipIds.contains(membershipId)) {
                guestMemberships.put(membershipId, ((Number) row[1]).longValue());
            }
        }
        guestMemberships.forEach((membershipId, userId) ->
                ended.add(new MembershipsBulkEndedEvent.EndedMembership(userId, membershipId)));

        // MembershipService#leave と同じ時刻源・同じ値で確定する（役職の離任は在籍中の述語で絞るので在籍の終了より前）
        LocalDateTime now = LocalDateTime.now(wallClock);
        int positions = memberPositionRepository.endCurrentOfActiveMembershipsByScopeAndRoleKind(
                ScopeType.TEAM, teamId, RoleKind.SUPPORTER, now);
        int updated = membershipRepository.endActiveByScopeAndRoleKind(
                ScopeType.TEAM, teamId, RoleKind.SUPPORTER, LeaveReason.REMOVED, EffortShareDisposition.REVOKED, now);
        List<Long> guestMembershipIds = new ArrayList<>(guestMemberships.keySet());
        for (int from = 0; from < guestMembershipIds.size(); from += USER_CHUNK_SIZE) {
            List<Long> ids = guestMembershipIds.subList(from, Math.min(from + USER_CHUNK_SIZE, guestMembershipIds.size()));
            positions += memberPositionRepository.endCurrentByMembershipIds(ids, now);
            updated += membershipRepository.endActiveByIds(ids, LeaveReason.REMOVED, EffortShareDisposition.REVOKED, now);
        }
        int locked = supporterRows.size() + guestMemberships.size();
        if (updated != locked) {
            // チーム行の排他ロックの下では起きない（起きたら後始末の対象と通知の宛先がずれるので止める）
            throw new IllegalStateException("在籍の一括終了件数がロックした行数と一致しない: teamId="
                    + teamId + ", locked=" + locked + ", updated=" + updated);
        }
        if (!ended.isEmpty()) {
            eventPublisher.publishEvent(new MembershipsBulkEndedEvent(
                    ScopeType.TEAM.name(), teamId, ended, MembershipsBulkEndedEvent.Reason.MEMBERS_ONLY_TRANSITION,
                    now.atZone(wallClock.getZone()).toInstant()));
        }
        log.info("非公開化に伴う一括退出: teamId={}, supporters={}, guestMemberships={}, positionsEnded={}",
                teamId, supporterUserIds.size(), guestMemberships.size(), positions);
        return new Result(List.copyOf(supporterUserIds), List.copyOf(new LinkedHashSet<>(guestMemberships.values())),
                supporterRows.size());
    }

    /**
     * 一括退出の結果。
     *
     * @param supporterUserIds   外したサポーターの user_id（在籍 ID の昇順）
     * @param guestMemberUserIds 在籍を終えた GUEST の user_id（GUEST の割当が作った在籍を持っていた人）
     * @param endedSupporterMemberships 一括 UPDATE で実際に終えたサポーター在籍の数（匿名化済みで user_id の無い行も含む。
     *                                  応答の removedSupporters に使う）
     */
    public record Result(List<Long> supporterUserIds, List<Long> guestMemberUserIds, int endedSupporterMemberships) {

        /** 匿名化済みの行が無い場合の形（終えたサポーター在籍の数＝通知の宛先の数）。 */
        public Result(List<Long> supporterUserIds, List<Long> guestMemberUserIds) {
            this(supporterUserIds, guestMemberUserIds, supporterUserIds.size());
        }
    }
}
