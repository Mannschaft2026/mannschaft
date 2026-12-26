package com.mannschaft.app.membership.service;

import com.mannschaft.app.common.MembershipScopeQueryService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.MembersOnlyTeamEntryGuard;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.membership.domain.EffortShareDisposition;
import com.mannschaft.app.membership.domain.LeaveReason;
import com.mannschaft.app.membership.domain.MembershipBasisErrorCode;
import com.mannschaft.app.membership.domain.MembershipEndCause;
import com.mannschaft.app.membership.domain.MembershipJoinCause;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.dto.AssignPositionRequest;
import com.mannschaft.app.membership.dto.EffortShareQualification;
import com.mannschaft.app.membership.dto.EffortShareQualificationQuery;
import com.mannschaft.app.membership.dto.EndPositionRequest;
import com.mannschaft.app.membership.dto.MemberPositionDto;
import com.mannschaft.app.membership.dto.MembershipCreateRequest;
import com.mannschaft.app.membership.dto.MembershipDto;
import com.mannschaft.app.membership.dto.MembershipLeaveRequest;
import com.mannschaft.app.membership.dto.MembershipUserRoleKind;
import com.mannschaft.app.membership.entity.MemberPositionEntity;
import com.mannschaft.app.membership.entity.MembershipEntity;
import com.mannschaft.app.membership.entity.PositionEntity;
import com.mannschaft.app.membership.event.MemberJoinedReliableEvent;
import com.mannschaft.app.membership.event.MemberLeftReliableEvent;
import com.mannschaft.app.membership.event.MembershipEndedEvent;
import com.mannschaft.app.membership.event.MembershipRoleKindTransferredEvent;
import com.mannschaft.app.membership.event.TeamEffortMembershipRevokedEvent;
import com.mannschaft.app.membership.repository.MemberPositionRepository;
import com.mannschaft.app.membership.repository.MembershipRepository;
import com.mannschaft.app.membership.repository.PositionRepository;
import com.mannschaft.app.role.event.MembershipChangedEvent;
import com.mannschaft.app.role.repository.RoleRepository;
import com.mannschaft.app.role.service.AdminRoleMutationLockService;
import com.mannschaft.app.role.service.RolePermissionCleanupService;
import com.mannschaft.app.team.event.TeamMemberAuditEvent;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import com.mannschaft.app.organization.event.OrganizationMemberAuditEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy;

/**
 * F00.5 メンバーシップ基盤再設計の中核サービス。
 *
 * <p>memberships / member_positions テーブルへの入会・退会・再加入・役職割当・終了の
 * 単一エントリポイント。</p>
 *
 * <p>Phase 4 完了: 二重書き込みコードを物理削除済み。memberships のみへの書き込みに一本化。
 * user_roles は SYSTEM_ADMIN / ADMIN / DEPUTY_ADMIN / GUEST の権限ロール専用に縮退。</p>
 *
 * <p>設計書: docs/features/F00.5_membership_basis.md §7 / §13</p>
 */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
@Slf4j
public class MembershipService {

    private final MembershipRepository membershipRepository;
    private final MembershipScopeQueryService membershipScopeQueryService;
    private final MemberPositionRepository memberPositionRepository;
    private final PositionRepository positionRepository;
    private final RoleRepository roleRepository;
    private final ApplicationEventPublisher eventPublisher;

    private final UserRowLockService userRowLockService;
    private final AdminRoleMutationLockService adminRoleMutationLockService;
    private final EntityManager entityManager;
    private final RolePermissionCleanupService rolePermissionCleanupService;
    private final MembersOnlyTeamEntryGuard membersOnlyTeamEntryGuard;

    /**
     * 入会処理。
     *
     * <p>設計書 §7.1 / §13.7（冪等性保証）に従い:</p>
     * <ol>
     *   <li>既存 active membership があれば、同一 role_kind なら冪等的にそれを返す</li>
     *   <li>異なる role_kind なら 409 ACTIVE_EXISTS</li>
     *   <li>memberships に INSERT</li>
     *   <li>MembershipChangedEvent(ASSIGNED) を発火</li>
     *   <li>正式メンバーの新しい参加（{@link MembershipJoinCause#NEW}）なら {@link MemberJoinedReliableEvent} を発行</li>
     * </ol>
     *
     * <p><b>入口の関所</b>（CMP-261124-0159・F01.2 03「入口の関所」）: 在籍行を作る唯一の場所なので、ここで
     * 「非公開チーム（{@code MEMBERS_AND_ABOVE}）に SUPPORTER 在籍を作らない」を一律に判定する。TEAM の SUPPORTER 入会では、
     * 在籍行を読む前にチーム行を {@code FOR SHARE} で読み（ロック順の規則: memberships より前）、非公開なら 403 TEAM_073。
     * 既に同じ区分で在籍している場合の冪等応答・別区分の 409 は従来どおり先に返す（新しい行を作らない経路の結果を変えない）。
     * MEMBER の入会は判定しない。</p>
     */
    @Transactional
    public MembershipDto join(MembershipCreateRequest req) {
        Objects.requireNonNull(req, "req must not be null");
        Objects.requireNonNull(req.getUserId(), "userId must not be null");
        Objects.requireNonNull(req.getScopeType(), "scopeType must not be null");
        Objects.requireNonNull(req.getScopeId(), "scopeId must not be null");
        lockUser(req.getUserId());
        // 運営アカウント（SYSTEM_ADMIN）はテナントに所属できない（戦役 Z-A PR2）。全入会経路の合流点で拒否する。
        // 判定は呼び出し側が取引の外（role ドメインでは自ドメインの取引）で済ませる（membership の取引を
        // role へ越境させない。D-3T）。判定漏れの経路は IllegalStateException で止まる。
        PlatformAccountAffiliationPolicy.assertJudgedAffiliatable(req.getUserId());
        validateScope(req.getScopeType(), req.getScopeId());
        boolean supporterIntoMembersOnlyTeam = req.getScopeType() == ScopeType.TEAM
                && effectiveRoleKind(req.getRoleKind()) == RoleKind.SUPPORTER
                && membersOnlyTeamEntryGuard.lockAndCheckMembersOnly(req.getScopeId());

        // 冪等性チェック（§13.7）
        Optional<MembershipEntity> existing = membershipRepository.findActiveByUserAndScope(
                req.getUserId(), req.getScopeType(), req.getScopeId());
        if (existing.isPresent()) {
            MembershipEntity active = existing.get();
            if (active.getRoleKind() == effectiveRoleKind(req.getRoleKind())) {
                log.debug("入会冪等処理: 既存 membershipId={}", active.getId());
                return MembershipDto.from(active, false);
            }
            throw new BusinessException(MembershipBasisErrorCode.MEMBERSHIP_ACTIVE_EXISTS);
        }
        if (supporterIntoMembersOnlyTeam) {
            // 入口の関所: 非公開チームには SUPPORTER 在籍を作らない（CMP-261124-0159）
            throw MembersOnlyTeamEntryGuard.rejection();
        }

        // 再加入かどうかを履歴照会で算出
        boolean isRejoin = !membershipRepository.findHistoryByUserAndScope(
                req.getUserId(), req.getScopeType(), req.getScopeId()).isEmpty();

        // memberships に INSERT
        MembershipEntity entity = MembershipEntity.builder()
                .userId(req.getUserId())
                .scopeType(req.getScopeType())
                .scopeId(req.getScopeId())
                .roleKind(effectiveRoleKind(req.getRoleKind()))
                .invitedBy(req.getInvitedBy())
                .build();
        MembershipEntity saved = membershipRepository.save(entity);

        // ダッシュボードキャッシュ無効化用イベント発火
        eventPublisher.publishEvent(new MembershipChangedEvent(
                req.getUserId(), req.getScopeType().name(), req.getScopeId(),
                MembershipChangedEvent.ChangeType.ASSIGNED));

        // 監査ログ用イベント発行（SUPPORTER のフォロー参加は対象外 — MEMBER/ADMIN 等のみ）
        if (saved.getRoleKind() != RoleKind.SUPPORTER) {
            if (req.getScopeType() == ScopeType.TEAM) {
                Long invitedBy = req.getInvitedBy();
                eventPublisher.publishEvent(new TeamMemberAuditEvent(
                        invitedBy != null ? invitedBy : req.getUserId(),
                        req.getUserId(),
                        req.getScopeId(),
                        TeamMemberAuditEvent.SubType.JOINED));
            } else if (req.getScopeType() == ScopeType.ORGANIZATION) {
                Long invitedBy = req.getInvitedBy();
                eventPublisher.publishEvent(new OrganizationMemberAuditEvent(
                        invitedBy != null ? invitedBy : req.getUserId(),
                        req.getUserId(),
                        req.getScopeId(),
                        OrganizationMemberAuditEvent.SubType.JOINED));
            }
        }

        // 外部へ知らせる「参加」（送信 Webhook。F09.9）。正式メンバーの新しい参加だけを対象にし、役割変更に伴う付け替えと
        // 在籍行の補填は理由（joinCause）で除く。監査イベントは役割変更でも JOINED を出すので、参加の判定には使えない。
        if (saved.getRoleKind() == RoleKind.MEMBER && req.getJoinCause() == MembershipJoinCause.NEW) {
            eventPublisher.publishEvent(MemberJoinedReliableEvent.of(
                    saved.getId(), teamIdOf(saved), organizationIdOf(saved), Instant.now()));
        }

        log.info("入会完了: membershipId={}, userId={}, scopeType={}, scopeId={}, roleKind={}, isRejoin={}, source={}",
                saved.getId(), req.getUserId(), req.getScopeType(), req.getScopeId(),
                saved.getRoleKind(), isRejoin, req.getSource());

        return MembershipDto.from(saved, isRejoin);
    }

    /**
     * 退会処理。
     *
     * <p>設計書 §7.2 に従い:</p>
     * <ol>
     *   <li>memberships の存在確認、既に退会済なら 409 ALREADY_LEFT</li>
     *   <li>last admin 保護: user_roles 側で当該 user × scope に ADMIN 行があり、
     *       かつ他 ADMIN がいない場合は 409 LAST_ADMIN_BLOCKED</li>
     *   <li>memberships UPDATE SET left_at=NOW(), leave_reason=...</li>
     *   <li>紐付く現役 member_positions を自動 ended_at セット</li>
     *   <li>MembershipChangedEvent(REMOVED) を発火</li>
     *   <li>正式メンバーの在籍が終わったなら {@link MemberLeftReliableEvent} を発行</li>
     * </ol>
     *
     * <p>F06.4.1（データ設計 §8）: 加入期間を終える理由は {@link MembershipLeaveRequest#getEndCause()}（既定は明示終了
     * EXPLICIT_MEMBERSHIP_END）。明示終了なら TEAM の加入期間には {@code effort_share_disposition=REVOKED} を同じ TX で確定し、
     * {@link TeamEffortMembershipRevokedEvent} を発行する（購読側が AFTER_COMMIT で受ける）。
     * 退会処理の所属整理で既に終わった（RETAINED_ACCOUNT_WITHDRAWAL の）同じ加入期間に対しては、
     * left_at を動かさず disposition だけを REVOKED へ上書きして正常終了する（明示終了を優先する）。
     * それ以外の終了済み行は従来どおり ALREADY_LEFT。</p>
     */
    @Transactional
    public MembershipDto leave(Long membershipId, MembershipLeaveRequest req) {
        Objects.requireNonNull(req, "req must not be null");
        // 退会処理の内部経路だけが ACCOUNT_WITHDRAWAL を設定する（MembershipLeaveRequest#endCause は JSON で受け付けない）。
        MembershipEndCause endCause = Objects.requireNonNull(req.getEndCause(), "endCause must not be null");
        Objects.requireNonNull(req.getLeaveReason(), "leaveReason must not be null");
        Long userId = membershipRepository.findUserIdById(membershipId)
                .orElseThrow(() -> new BusinessException(MembershipBasisErrorCode.MEMBERSHIP_NOT_FOUND));

        // Entityを管理状態にする前にuser行をロックし、その後の悲観ロック読取で最新状態を取得する。
        // 通常のfindByIdを先に呼ぶとMySQL RRのsnapshotとL1 cacheが残り、同時二重退会を見落とす。
        lockUser(userId);
        MembershipEntity entity = membershipRepository.findByIdForUpdate(membershipId)
                .orElseThrow(() -> new BusinessException(MembershipBasisErrorCode.MEMBERSHIP_NOT_FOUND));
        // 外側transactionが同じEntityを既に管理していても、DBの最新行で必ず上書きする。
        entityManager.refresh(entity, LockModeType.PESSIMISTIC_WRITE);

        if (!entity.isActive()) {
            if (isRevocableRetainedTeamMembership(entity, endCause)) {
                // F06.4.1 §8: 退会整理が先に left_at を設定していても、同じ加入期間の明示終了は REVOKED を優先する。
                // left_at・leave_reason・在籍系イベントは退会整理のまま動かさない。
                entity.setEffortShareDisposition(EffortShareDisposition.REVOKED);
                membershipRepository.save(entity);
                publishTeamEffortRevoked(entity);
                log.info("加入期間の共有扱いを明示終了で REVOKED へ上書き: membershipId={}, userId={}, teamId={}",
                        entity.getId(), entity.getUserId(), entity.getScopeId());
                return MembershipDto.from(entity, false);
            }
            throw new BusinessException(MembershipBasisErrorCode.MEMBERSHIP_ALREADY_LEFT);
        }

        // 最後の ADMIN 保護（user_roles 側で判定）— RoleService の checkLastAdmin 相当を委譲
        List<Long> lockedAdminUserIds = adminRoleMutationLockService.lockScopeAdminRows(
                entity.getScopeId(), entity.getScopeType().name(), entity.getUserId());
        checkLastAdminProtectedByUserRoles(entity, lockedAdminUserIds);

        // memberships を退会状態に更新
        LocalDateTime now = LocalDateTime.now();
        entity.setLeftAt(now);
        entity.setLeaveReason(req.getLeaveReason());
        // F06.4.1 §8: TEAM の加入期間は終了と同じ TX で共有の扱いを確定する（leaveReason から推測しない）。
        EffortShareDisposition disposition = dispositionFor(entity, endCause);
        entity.setEffortShareDisposition(disposition);
        membershipRepository.save(entity);
        if (disposition == EffortShareDisposition.REVOKED) {
            publishTeamEffortRevoked(entity);
        }
        rolePermissionCleanupService.removeMismatched(
                entity.getUserId(), entity.getScopeId(), entity.getScopeType().name(), null);

        // 紐付く現役役職を自動離任
        List<MemberPositionEntity> activePositions =
                memberPositionRepository.findCurrentByMembership(entity.getId());
        for (MemberPositionEntity mp : activePositions) {
            mp.setEndedAt(now);
            memberPositionRepository.save(mp);
        }

        // ダッシュボードキャッシュ無効化用イベント発火
        if (entity.getUserId() != null) {
            eventPublisher.publishEvent(new MembershipChangedEvent(
                    entity.getUserId(), entity.getScopeType().name(), entity.getScopeId(),
                    MembershipChangedEvent.ChangeType.REMOVED));

            // F15.3 §6.5: マイスコープフォルダ等の dangling 防止用イベント
            eventPublisher.publishEvent(new MembershipEndedEvent(
                    entity.getUserId(), entity.getScopeType(), entity.getScopeId(),
                    now.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant()));
        }

        // 監査ログ用イベント発行（SUPPORTER の退会は対象外 — MEMBER/ADMIN 等のみ）
        if (entity.getUserId() != null && entity.getRoleKind() != RoleKind.SUPPORTER) {
            Long actorId = req.getRemovedBy() != null ? req.getRemovedBy() : entity.getUserId();
            if (entity.getScopeType() == ScopeType.TEAM) {
                eventPublisher.publishEvent(new TeamMemberAuditEvent(
                        actorId,
                        entity.getUserId(),
                        entity.getScopeId(),
                        TeamMemberAuditEvent.SubType.REMOVED));
            } else if (entity.getScopeType() == ScopeType.ORGANIZATION) {
                eventPublisher.publishEvent(new OrganizationMemberAuditEvent(
                        actorId,
                        entity.getUserId(),
                        entity.getScopeId(),
                        OrganizationMemberAuditEvent.SubType.REMOVED));
            }
        }

        // 外部へ知らせる「退出」（送信 Webhook。F09.9）。在籍が実際に終わったここだけで発行し、共有の扱いだけを上書きする
        // 早期 return では出さない。
        if (entity.getUserId() != null && entity.getRoleKind() == RoleKind.MEMBER) {
            eventPublisher.publishEvent(MemberLeftReliableEvent.of(
                    entity.getId(), teamIdOf(entity), organizationIdOf(entity),
                    now.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant()));
        }

        log.info("退会完了: membershipId={}, userId={}, scopeType={}, scopeId={}, leaveReason={}, removedBy={}",
                entity.getId(), entity.getUserId(), entity.getScopeType(), entity.getScopeId(),
                entity.getLeaveReason(), req.getRemovedBy());

        return MembershipDto.from(entity, false);
    }

    /**
     * ユーザー × スコープ指定での退会処理（{@link #leave(Long, MembershipLeaveRequest)} の窓口版）。
     *
     * <p>membershipId ではなく「誰が・どのスコープを」離脱するかしか判らない呼び出し元
     * （role ドメインの除名・退会など）のために、アクティブ membership の解決を membership ドメイン内に
     * 閉じ込める。呼び出し元が {@link MembershipRepository} を直接注入する必要をなくす
     * （D-3 ArchUnit 準拠: {@code @Transactional} クラスは別ドメイン Repository に直接依存しない）。</p>
     *
     * <p>退会本体のロジックは {@link #leave(Long, MembershipLeaveRequest)} に委譲する。left_at /
     * leave_reason の確定・現役役職の自動離任・{@code MembershipChangedEvent(REMOVED)} /
     * {@code MembershipEndedEvent} / 監査イベントの発火はすべて委譲先が担う。</p>
     *
     * @param userId      対象ユーザー ID
     * @param scopeType   スコープ種別（TEAM / ORGANIZATION）
     * @param scopeId     スコープ ID
     * <p>F06.4.1（データ設計 §8）: 本窓口は明示的な加入期間の終了（EXPLICIT_MEMBERSHIP_END）。退会処理の内部経路は
     * {@link #findActiveMembershipIdForUpdate} で加入期間 ID を得て、endCause=ACCOUNT_WITHDRAWAL の
     * {@link #leave(Long, MembershipLeaveRequest)} を呼ぶ（leaveReason=REMOVED は通常除名と同じなので推測に使わない）。</p>
     *
     * @param leaveReason 退会理由
     * @param removedBy   除名を実行した操作者 ID（自主退会・システム処理では null）
     * @return アクティブ membership を退会させた場合 true、対象が無く何もしなかった場合 false
     */
    @Transactional
    public boolean leaveByUserAndScope(Long userId, ScopeType scopeType, Long scopeId,
                                       LeaveReason leaveReason, Long removedBy) {
        Objects.requireNonNull(leaveReason, "leaveReason must not be null");
        lockUser(userId);
        Optional<MembershipEntity> active =
                membershipRepository.findActiveByUserAndScope(userId, scopeType, scopeId);
        if (active.isEmpty()) {
            return false;
        }
        MembershipLeaveRequest req = new MembershipLeaveRequest();
        req.setLeaveReason(leaveReason);
        req.setRemovedBy(removedBy);
        leave(active.get().getId(), req);
        return true;
    }

    /**
     * {@code user_roles} を持たない一般会員が、自分の membership だけを根拠に自主退会する。
     *
     * <p>MEMBER と SUPPORTER は同じ memberships テーブルに格納されるため、この窓口は
     * {@link RoleKind#MEMBER} に限定する。SUPPORTER の解除は支援者専用経路へ残し、
     * 会員退会 API から迂回できないようにする。対象行は user 行ロック後に悲観ロックで取得し、
     * 退会本体は {@link #leave(Long, MembershipLeaveRequest)} に委譲する。</p>
     *
     * @param userId    対象ユーザー ID
     * @param scopeType スコープ種別（TEAM / ORGANIZATION）
     * @param scopeId   スコープ ID
     * @return MEMBER membership を退会させた場合 true、対象が無いか SUPPORTER の場合 false
     */
    @Transactional
    public boolean leaveMemberByUserAndScope(Long userId, ScopeType scopeType, Long scopeId) {
        lockUser(userId);
        Optional<MembershipEntity> active =
                membershipRepository.findActiveByUserAndScopeForUpdate(userId, scopeType, scopeId);
        if (active.isEmpty() || active.get().getRoleKind() != RoleKind.MEMBER) {
            return false;
        }
        MembershipLeaveRequest req = new MembershipLeaveRequest();
        req.setLeaveReason(LeaveReason.SELF);
        leave(active.get().getId(), req);
        return true;
    }

    private static Long teamIdOf(MembershipEntity entity) {
        return entity.getScopeType() == ScopeType.TEAM ? entity.getScopeId() : null;
    }

    private static Long organizationIdOf(MembershipEntity entity) {
        return entity.getScopeType() == ScopeType.ORGANIZATION ? entity.getScopeId() : null;
    }

    private void lockUser(Long userId) {
        userRowLockService.lock(userId);
    }

    /** F06.4.1 §8: 終了する加入期間の共有の扱い。TEAM 以外の所属には付けない。 */
    private static EffortShareDisposition dispositionFor(MembershipEntity entity, MembershipEndCause endCause) {
        if (entity.getScopeType() != ScopeType.TEAM) {
            return null;
        }
        return endCause == MembershipEndCause.ACCOUNT_WITHDRAWAL
                ? EffortShareDisposition.RETAINED_ACCOUNT_WITHDRAWAL
                : EffortShareDisposition.REVOKED;
    }

    /** 退会整理だけで終わった TEAM の加入期間を、明示終了が REVOKED へ上書きできるか。 */
    private static boolean isRevocableRetainedTeamMembership(MembershipEntity entity, MembershipEndCause endCause) {
        return endCause == MembershipEndCause.EXPLICIT_MEMBERSHIP_END
                && entity.getScopeType() == ScopeType.TEAM
                && entity.getEffortShareDisposition() == EffortShareDisposition.RETAINED_ACCOUNT_WITHDRAWAL;
    }

    /**
     * 終了 TX の中で失効イベントを発行する。購読側（PR-3b の coordinator）は AFTER_COMMIT で受け、
     * endedMembershipId に束縛された共有だけを失効させる。ロールバックした TX からは届かない。
     */
    private void publishTeamEffortRevoked(MembershipEntity entity) {
        eventPublisher.publishEvent(new TeamEffortMembershipRevokedEvent(
                entity.getScopeId(), entity.getUserId(), entity.getId()));
    }

    /**
     * 役職割当。
     *
     * <p>設計書 §7.4.2 に従い、スコープ越境を必ず検証する。</p>
     */
    @Transactional
    public MemberPositionDto assignPosition(Long membershipId, AssignPositionRequest req) {
        Objects.requireNonNull(req, "req must not be null");
        Objects.requireNonNull(req.getPositionId(), "positionId must not be null");
        MembershipEntity m = membershipRepository.findById(membershipId)
                .orElseThrow(() -> new BusinessException(MembershipBasisErrorCode.MEMBERSHIP_NOT_FOUND));

        if (!m.isActive()) {
            throw new BusinessException(MembershipBasisErrorCode.MEMBERSHIP_ALREADY_LEFT);
        }

        PositionEntity p = positionRepository.findById(req.getPositionId())
                .orElseThrow(() -> new BusinessException(MembershipBasisErrorCode.MEMBERSHIP_POSITION_CATALOG_NOT_FOUND));

        // スコープ越境検証。他スコープの役職の存在を明かさないため、不在と同一のコードで拒否する（CMP-260821-1027）。
        if (p.getScopeType() != m.getScopeType() || !p.getScopeId().equals(m.getScopeId())) {
            throw new BusinessException(MembershipBasisErrorCode.MEMBERSHIP_POSITION_CATALOG_NOT_FOUND);
        }

        if (!p.isAlive()) {
            throw new BusinessException(MembershipBasisErrorCode.MEMBERSHIP_POSITION_CATALOG_NOT_FOUND);
        }

        LocalDateTime startedAt = req.getStartedAt() != null ? req.getStartedAt() : LocalDateTime.now();

        MemberPositionEntity entity = MemberPositionEntity.builder()
                .membershipId(membershipId)
                .positionId(req.getPositionId())
                .startedAt(startedAt)
                .assignedBy(req.getAssignedBy())
                .build();

        MemberPositionEntity saved;
        try {
            saved = memberPositionRepository.save(entity);
        } catch (org.springframework.dao.DataIntegrityViolationException ex) {
            // uq_member_positions_active 衝突
            throw new BusinessException(
                    MembershipBasisErrorCode.MEMBERSHIP_POSITION_ACTIVE_EXISTS, ex);
        }

        log.info("役職割当完了: memberPositionId={}, membershipId={}, positionId={}, assignedBy={}",
                saved.getId(), membershipId, req.getPositionId(), req.getAssignedBy());

        return MemberPositionDto.from(saved);
    }

    /**
     * 役職終了。
     *
     * <p>設計書 §7.4.3 に従い ended_at をセットする。期間逆転は CHECK 制約で
     * DB が拒否するが、アプリ層でも事前検証する。</p>
     */
    @Transactional
    public MemberPositionDto endPosition(Long memberPositionId, EndPositionRequest req) {
        MemberPositionEntity entity = memberPositionRepository.findById(memberPositionId)
                .orElseThrow(() -> new BusinessException(MembershipBasisErrorCode.MEMBERSHIP_POSITION_NOT_FOUND));

        if (!entity.isActive()) {
            throw new BusinessException(MembershipBasisErrorCode.MEMBERSHIP_POSITION_NOT_FOUND);
        }

        LocalDateTime endedAt = req.getEndedAt() != null ? req.getEndedAt() : LocalDateTime.now();
        if (endedAt.isBefore(entity.getStartedAt())) {
            throw new BusinessException(MembershipBasisErrorCode.MEMBERSHIP_PERIOD_INVERTED);
        }

        entity.setEndedAt(endedAt);
        memberPositionRepository.save(entity);

        log.info("役職終了完了: memberPositionId={}, endedAt={}", memberPositionId, endedAt);

        return MemberPositionDto.from(entity);
    }

    // ========================================
    // ヘルパー（private）
    // ========================================

    /** 既定 MEMBER。 */
    private RoleKind effectiveRoleKind(RoleKind requested) {
        return requested != null ? requested : RoleKind.MEMBER;
    }

    /** scope_type と scope_id の整合性を簡易検証する。 */
    private void validateScope(ScopeType scopeType, Long scopeId) {
        if (scopeType == null || scopeId == null || scopeId <= 0) {
            throw new BusinessException(MembershipBasisErrorCode.MEMBERSHIP_INVALID_SCOPE);
        }
    }

    /**
     * 最後の ADMIN 保護を user_roles 側で判定する。memberships の MEMBER/SUPPORTER 退会には影響しない（FR-11）。
     */
    private void checkLastAdminProtectedByUserRoles(
            MembershipEntity entity, List<Long> lockedAdminUserIds) {
        if (entity.getUserId() == null) {
            return;
        }
        boolean isAdmin = lockedAdminUserIds.contains(entity.getUserId());
        if (isAdmin && lockedAdminUserIds.size() <= 1) {
            throw new BusinessException(MembershipBasisErrorCode.MEMBERSHIP_LAST_ADMIN_BLOCKED);
        }
    }

    /**
     * 同一scopeのADMIN行を先にID順でロックし、最新のロック読取集合をlast-admin判定へ渡す。
     * 通常の find / exists / COUNT は MySQL REPEATABLE READ でロック待機前の snapshot を
     * 再利用し得るため、安全判定には使わない。対象 user が ADMIN でなくても ADMIN 定義行と
     * scope 内の ADMIN 行をロック読取し、同一の最新集合から退会可否を判定する。
     */

    /**
     * 指定ユーザーがアクティブ（退会していない）に所属するチームの ID 一覧を返す。
     *
     * <p>マイページ チームプロジェクト集約（{@code GET /api/v1/me/team-projects}）が
     * 所属チーム ID 集合を取得する際、{@code todo} ドメインの {@code ProjectService} が
     * {@code membership} ドメインの {@code MembershipRepository} を直接注入することを避けるために
     * 本メソッドを提供する（D-3 ArchUnit 準拠: @Transactional クラスは別ドメイン Repository に
     * 直接依存しない）。プリミティブ（{@code List<Long>}）のみを返し、Entity を漏らさない。</p>
     *
     * @param userId 対象ユーザー ID
     * @return アクティブに所属するチームの scopeId 一覧（退会済みは除外）
     */
    public List<Long> getActiveTeamIdsByUser(Long userId) {
        return membershipScopeQueryService.findCurrentMembershipTeamIds(userId);
    }

    public List<Long> getActiveTeamIdsIncludingRoleAssignments(Long userId) {
        return java.util.stream.Stream.concat(
                        membershipScopeQueryService.findActiveTeamIds(userId).stream(),
                        membershipScopeQueryService.findCurrentMembershipTeamIds(userId).stream())
                .distinct()
                .toList();
    }

    /**
     * 指定ユーザーがアクティブ（退会していない）に所属する組織の ID 一覧を返す。
     *
     * <p>マイページ 組織プロジェクト集約（{@code GET /api/v1/me/org-projects}）が
     * 所属組織 ID 集合を取得する際、{@code todo} ドメインの {@code ProjectService} が
     * {@code membership} ドメインの {@code MembershipRepository} を直接注入することを避けるために
     * 本メソッドを提供する（D-3 ArchUnit 準拠）。プリミティブ（{@code List<Long>}）のみを返し、
     * Entity を漏らさない。</p>
     *
     * <p>{@link #getActiveTeamIdsByUser(Long)} の {@code ScopeType.ORGANIZATION} 版。</p>
     *
     * @param userId 対象ユーザー ID
     * @return アクティブに所属する組織の scopeId 一覧（退会済みは除外）
     */
    public List<Long> getActiveOrgIdsByUser(Long userId) {
        return membershipScopeQueryService.findCurrentMembershipOrganizationIds(userId);
    }

    public List<Long> getActiveOrgIdsIncludingRoleAssignments(Long userId) {
        return java.util.stream.Stream.concat(
                        membershipScopeQueryService.findActiveOrganizationIds(userId).stream(),
                        membershipScopeQueryService.findCurrentMembershipOrganizationIds(userId).stream())
                .distinct()
                .toList();
    }

    /**
     * 指定ユーザーが指定スコープ（単一）のアクティブメンバーかどうかを返す。
     *
     * <p>{@code schedule} ドメインの {@code GoogleCalendarService}（{@code @Transactional} クラス）が
     * 同期トグルの IDOR 閉塞（非メンバー拒否）でメンバーシップを確認する際、
     * {@code membership} ドメインの {@link MembershipRepository} を直接注入することを避けるための
     * 公開窓口（D-3 ArchUnit 準拠: @Transactional クラスは別ドメイン Repository に直接依存しない）。
     * {@code boolean} のみを返し、Entity を漏らさない。</p>
     *
     * @param userId    対象ユーザー ID
     * @param scopeType スコープ種別（TEAM / ORGANIZATION）
     * @param scopeId   スコープ ID（team_id または organization_id）
     * @return アクティブメンバーなら true（退会済み・非メンバーは false）
     */
    public boolean isActiveMember(Long userId, ScopeType scopeType, Long scopeId) {
        return membershipRepository.existsActiveByUserAndScope(userId, scopeType, scopeId);
    }

    /**
     * CMP-261002-1602: 指定ユーザーが指定スコープを最後に脱退した時刻（{@code left_at} の最大値）を返す。
     *
     * <p>確認通知の受信者本人向けの取得・確認（notification ドメイン）が、「脱退より前に届いた確認通知は、
     * 脱退後（再加入後も）見せない」を判定するために使う。一度も脱退していなければ空。{@code left_at} は
     * サーバの壁時計（{@link UserZoneLocalDateTimeParser#SERVER_ZONE}）なので、その瞬間（{@link Instant}）で返す。
     * Entity を漏らさない（D-3/D-5 準拠の公開窓口）。</p>
     *
     * @param userId    対象ユーザー ID
     * @param scopeType スコープ種別（TEAM / ORGANIZATION）
     * @param scopeId   スコープ ID
     * @return 最後の脱退時刻（脱退履歴が無ければ空）
     */
    public Optional<Instant> findLastLeftAt(Long userId, ScopeType scopeType, Long scopeId) {
        return membershipRepository.findHistoryByUserAndScope(userId, scopeType, scopeId).stream()
                .map(MembershipEntity::getLeftAt)
                .filter(Objects::nonNull)
                .max(Comparator.naturalOrder())
                .map(leftAt -> leftAt.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant());
    }

    /**
     * CMP-261002-1602: 指定ユーザーが、指定の瞬間以降に脱退したスコープ（TEAM / ORGANIZATION）を返す。
     *
     * <p>確認通知の受信者本人向けの取得・確認（notification ドメイン）が、「受信者行が届いた後に、その確認通知の宛先の
     * 経路だったスコープを抜けたか」を判定するために使う。{@code since} が null なら脱退履歴のすべて。{@code left_at} は
     * サーバの壁時計（{@link UserZoneLocalDateTimeParser#SERVER_ZONE}）なので、その壁時計へ直して比べる（同じ秒は「以降」に含む。
     * {@link #findLastLeftAt} を使う判定の「届いた時刻が脱退時刻以前なら隠す」と同じ向き）。Entity を漏らさない。</p>
     *
     * @param userId 対象ユーザー ID
     * @param since  この瞬間以降の脱退だけを返す（null なら全履歴）
     * @return 脱退したスコープ（重複なし）
     */
    public List<LeftScope> findScopesLeftSince(Long userId, Instant since) {
        LocalDateTime from = since == null
                ? LocalDateTime.of(1970, 1, 1, 0, 0)
                : LocalDateTime.ofInstant(since, UserZoneLocalDateTimeParser.SERVER_ZONE);
        return membershipRepository.findScopesLeftSince(userId, from).stream()
                .map(row -> new LeftScope((ScopeType) row[0], (Long) row[1]))
                .toList();
    }

    /**
     * 脱退したスコープ（{@link #findScopesLeftSince} の結果）。
     *
     * @param scopeType スコープ種別（TEAM / ORGANIZATION）
     * @param scopeId   スコープ ID
     */
    public record LeftScope(ScopeType scopeType, Long scopeId) {
    }

    /**
     * 指定スコープのアクティブなサポーター（{@code role_kind = SUPPORTER} かつ {@code left_at IS NULL}）の人数を返す。
     *
     * <p>CMP-261004-1942: 組織詳細のヘッダ表示（{@code social.supporterCount}）用の集計窓口。
     * 他ドメイン（organization 等）が {@link MembershipRepository} を直接注入せずに済むよう、
     * プリミティブの件数だけを返す（D-5 ArchUnit 準拠）。</p>
     *
     * @param scopeType スコープ種別（TEAM / ORGANIZATION）
     * @param scopeId   スコープ ID
     * @return アクティブなサポーター数（0 以上）
     */
    public long countActiveSupporters(ScopeType scopeType, Long scopeId) {
        return membershipRepository.countActiveByScopeAndRoleKind(scopeType, scopeId, RoleKind.SUPPORTER);
    }

    /**
     * チーム系の在籍確認（{@link #isActiveMemberForUpdate}）を複数人ぶん続けて行う前に、チーム行を {@code FOR SHARE} で読む
     * （CMP-261124-0159。ロック順の規則 teams → memberships）。
     *
     * <p>非公開化（チーム行 {@code FOR UPDATE} の後にサポーター・GUEST の在籍行を区分ごとにロックする）と、チャットの作成・参加者追加
     * （在籍行を利用者 ID の昇順でロックする）は、在籍行の順だけでは逆順になり得て循環待ちになる。チーム行を先に取ってそろえる。</p>
     *
     * @param teamId チーム ID（null なら何もしない）
     */
    @Transactional
    public void lockTeamRowBeforeMembershipCheck(Long teamId) {
        membersOnlyTeamEntryGuard.lockAndCheckMembersOnly(teamId);
    }

    /** user行ロック後の変更処理向けに、RR snapshotへ依存しない現在の在籍有無を返す。 */
    @Transactional
    public boolean isActiveMemberForUpdate(Long userId, ScopeType scopeType, Long scopeId) {
        return membershipRepository.findActiveByUserAndScopeForUpdate(userId, scopeType, scopeId).isPresent();
    }

    /**
     * F06.4.1（データ設計 §8）: user 行ロック後の終了処理向けに、現在の在籍行 ID を悲観ロック読取で返す。
     * 退会処理の内部経路が endCause=ACCOUNT_WITHDRAWAL で {@link #leave(Long, MembershipLeaveRequest)} を呼ぶために使う。
     */
    @Transactional
    public Optional<Long> findActiveMembershipIdForUpdate(Long userId, ScopeType scopeType, Long scopeId) {
        return membershipRepository.findActiveByUserAndScopeForUpdate(userId, scopeType, scopeId)
                .map(MembershipEntity::getId);
    }

    /**
     * user 行ロック後の変更処理向けに、現在の在籍の区分（{@code role_kind}）を最新の行で返す（CMP-261124-0159 PR-RC）。
     *
     * <p>ロール変更（{@code RoleService#changeRole}）が在籍の区分をロールにそろえるために使う。呼び出し側は対象の users 行を
     * 既にロックしている（在籍行を作る経路はすべて users 行をロックするので、在籍が無いことはスナップショットで確定できる）。
     * 在籍が無いときに {@code FOR UPDATE} で検索すると挿入先のギャップをロックし、同じチームで在籍の無い GUEST を並行して
     * 昇格したときに挿入どうしが循環待ちになる。そのため、在籍があるときだけ主キーで行をロックして最新の状態を読み直す
     * （非公開化が users 行をロックせずに在籍を終えた場合は空）。TEAM では呼び出し側が先にチーム行を {@code FOR SHARE} で取る。</p>
     */
    @Transactional
    public Optional<RoleKind> findActiveRoleKindForUpdate(Long userId, ScopeType scopeType, Long scopeId) {
        return lockActiveWithoutGapLock(userId, scopeType, scopeId).map(MembershipEntity::getRoleKind);
    }

    /**
     * ロール変更に伴う在籍の区分の付け替えで、現在の在籍を {@link LeaveReason#TRANSFER} で終える（CMP-261124-0159 PR-RC・
     * F00.5 EC-10「旧行を TRANSFER で終え、新しい行を INSERT」）。新しい区分の行は呼び出し側が {@link #join} で作る。
     *
     * <p>前提: 呼び出し側（{@code RoleService#changeRole}）が対象の users 行・（TEAM なら）チーム行のロック、最後の ADMIN 保護、
     * 権限グループの除去を同じトランザクションで済ませている。本メソッドは在籍の行と、在籍の終了に伴うイベントだけを扱う
     * （ロール・利用者の Repository に触れない）。</p>
     *
     * <ul>
     *   <li>TEAM の加入期間は明示終了として共有の扱いを REVOKED にし、{@link TeamEffortMembershipRevokedEvent} を発行する</li>
     *   <li>現役の役職は {@link MembershipRoleKindTransferredEvent} を受ける membership ドメインのリスナーが同じトランザクションで離任させる</li>
     *   <li>メンバー・サポーターの資格を失う変更（{@code nextKind} が MEMBER 以外。降格・GUEST への変更）は、退出と同じく
     *       {@link MembershipChangedEvent}（REMOVED）・{@link MembershipEndedEvent}・監査（MEMBER 区分の REMOVED）を発行する
     *       （チャット参加行・個人時間割のリンク・キャッシュ等の後始末を退出と同じにする）</li>
     *   <li>昇格（SUPPORTER → MEMBER）は利用者がスコープを離れないので REMOVED・{@link MembershipEndedEvent} を発行しない
     *       （後始末で昇格した人の状態を消さない）。開始側のイベントは {@link #join} が発行する</li>
     * </ul>
     *
     * @param nextKind 付け替え後の区分（GUEST への変更なら null）
     * @return 在籍を終えたら true、在籍が無く何もしなかったら false
     */
    @Transactional
    public boolean endForRoleKindChange(Long userId, ScopeType scopeType, Long scopeId, RoleKind nextKind,
                                        Long changedBy) {
        Optional<MembershipEntity> active = lockActiveWithoutGapLock(userId, scopeType, scopeId);
        if (active.isEmpty() || active.get().getRoleKind() == nextKind) {
            return false;
        }
        MembershipEntity entity = active.get();
        // left_at はサーバの壁時計（leave と同じ値の意味）。引数なしの now() は使わない（時刻の番人 CMP-023）
        LocalDateTime now = LocalDateTime.now(UserZoneLocalDateTimeParser.SERVER_ZONE);
        entity.setLeftAt(now);
        entity.setLeaveReason(LeaveReason.TRANSFER);
        EffortShareDisposition disposition = dispositionFor(entity, MembershipEndCause.EXPLICIT_MEMBERSHIP_END);
        entity.setEffortShareDisposition(disposition);
        // 管理状態の行を終えるだけなので保存の呼び出し（所属行の生成シンク・番人 G4）は使わない。続いて呼び出し側が
        // join で新しい在籍行を INSERT するため、ここで UPDATE を先に確定させる（Hibernate は INSERT を UPDATE より先に
        // 発行するので、flush しないと在籍中の行の一意制約 uq_memberships_active に旧行が当たる）。
        membershipRepository.flush();
        if (disposition == EffortShareDisposition.REVOKED) {
            publishTeamEffortRevoked(entity);
        }
        eventPublisher.publishEvent(new MembershipRoleKindTransferredEvent(
                entity.getId(), now.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant()));

        if (nextKind != RoleKind.MEMBER) {
            eventPublisher.publishEvent(new MembershipChangedEvent(
                    userId, scopeType.name(), scopeId, MembershipChangedEvent.ChangeType.REMOVED));
            eventPublisher.publishEvent(new MembershipEndedEvent(
                    userId, scopeType, scopeId, now.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant()));
            if (entity.getRoleKind() != RoleKind.SUPPORTER) {
                Long actorId = changedBy != null ? changedBy : userId;
                if (scopeType == ScopeType.TEAM) {
                    eventPublisher.publishEvent(new TeamMemberAuditEvent(
                            actorId, userId, scopeId, TeamMemberAuditEvent.SubType.REMOVED));
                } else if (scopeType == ScopeType.ORGANIZATION) {
                    eventPublisher.publishEvent(new OrganizationMemberAuditEvent(
                            actorId, userId, scopeId, OrganizationMemberAuditEvent.SubType.REMOVED));
                }
            }
        }
        log.info("区分の付け替えで在籍を終了: membershipId={}, userId={}, scopeType={}, scopeId={}, roleKind={}, nextKind={}",
                entity.getId(), userId, scopeType, scopeId, entity.getRoleKind(), nextKind);
        return true;
    }

    /**
     * 在籍中の行を、挿入先のギャップをロックせずに最新の状態で読む（PR-RC）。スナップショットで行が見えたときだけ主キーで
     * {@code FOR UPDATE} し、永続化コンテキストの古い値を DB の最新行で上書きしてから在籍中かを判定する。
     */
    private Optional<MembershipEntity> lockActiveWithoutGapLock(Long userId, ScopeType scopeType, Long scopeId) {
        Optional<Long> id = membershipRepository.findActiveByUserAndScope(userId, scopeType, scopeId)
                .map(MembershipEntity::getId);
        if (id.isEmpty()) {
            return Optional.empty();
        }
        Optional<MembershipEntity> locked = membershipRepository.findByIdForUpdate(id.get());
        if (locked.isEmpty()) {
            return Optional.empty();
        }
        MembershipEntity entity = locked.get();
        entityManager.refresh(entity, LockModeType.PESSIMISTIC_WRITE);
        return entity.isActive() ? Optional.of(entity) : Optional.empty();
    }

    /**
     * 指定スコープでの複数ユーザーのアクティブ在籍の所属ロール種別を 1 本の問い合わせで返す（CMP-261010-1128）。
     *
     * <p>サポーター申請の承認・一括承認が、申請者の在籍の分岐（SUPPORTER 在籍なら在籍を作らず承認・正規在籍なら 409）を
     * 件数によらず 1 本で判定するための窓口。呼び出し側の取引の中で読む（READ COMMITTED なら users のロック後のコミット済みの在籍）。</p>
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープ ID
     * @param userIds   ユーザー ID（空なら問い合わせない）
     * @return ユーザー ID → 所属ロール種別（在籍の無いユーザーは含まない）
     */
    public Map<Long, RoleKind> findActiveRoleKinds(ScopeType scopeType, Long scopeId, Collection<Long> userIds) {
        if (userIds.isEmpty()) {
            return Map.of();
        }
        return membershipRepository.findActiveUserRoleKindsByScopeAndUsers(scopeType, scopeId, userIds).stream()
                .collect(Collectors.toMap(MembershipUserRoleKind::userId, MembershipUserRoleKind::roleKind));
    }

    /** authz統合用にactive direct membershipのrole_kindだけを返す。 */
    public Optional<RoleKind> findActiveRoleKind(Long userId, ScopeType scopeType, Long scopeId) {
        return membershipRepository.findActiveByUserAndScope(userId, scopeType, scopeId)
                .map(MembershipEntity::getRoleKind);
    }

    /**
     * 認可根治 Wave6: 指定スコープ集合（TEAM / ORGANIZATION 混在）に在籍する利用者の ID 一覧を返す。
     *
     * <p>{@code search} ドメインの横断検索が「閲覧者と同一スコープに所属する利用者」だけを
     * 利用者検索の候補に絞る際に用いる公開窓口。{@code search} ドメインが {@code membership}
     * ドメインの Repository を直接注入することを避ける（D-3 ArchUnit 準拠）。
     * プリミティブ（{@code List<Long>}）のみを返し、Entity を漏らさない。</p>
     *
     * <p>呼び出し側は {@code teamIds} / {@code orgIds} が空の場合、{@code IN ()} の発行を避けるため
     * ダミー値（{@code -1L}）で埋めること。</p>
     *
     * @param teamIds 対象チーム scopeId 集合（非空・空ならダミー値）
     * @param orgIds  対象組織 scopeId 集合（非空・空ならダミー値）
     * @return 在籍者の user_id 一覧（DISTINCT・退会済みは除外）
     */
    public List<Long> getActiveUserIdsInScopes(Collection<Long> teamIds, Collection<Long> orgIds) {
        return membershipRepository.findActiveDistinctUserIdsByScopes(teamIds, orgIds);
    }

    /**
     * 指定スコープ（単一）に在籍するアクティブメンバーの user_id 一覧を joined_at 昇順で返す。
     *
     * <p>{@code schedule} ドメインの {@code ScheduleCommentService} がメンション候補の母集団
     * （親スコープの直属メンバー）を取得する際、{@code membership} ドメインの
     * {@link MembershipRepository} を直接注入することを避けるための公開窓口
     * （D-5 ArchUnit 準拠: 別ドメインの Repository へ直接依存しない）。
     * プリミティブ（{@code List<Long>}）のみを返し、Entity を漏らさない
     * （{@link #getActiveUserIdsInScopes(Collection, Collection)} の単一スコープ版）。</p>
     *
     * @param scopeType スコープ種別（TEAM / ORGANIZATION）
     * @param scopeId   スコープ ID
     * @return 在籍者の user_id 一覧（joined_at 昇順・退会済みは除外）
     */
    public List<Long> getActiveMemberUserIds(ScopeType scopeType, Long scopeId) {
        return membershipRepository.findAllActiveByScope(scopeType, scopeId).stream()
                .map(MembershipEntity::getUserId)
                .toList();
    }

    /**
     * F06.4.1: チーム共有資格を一括で判定する（データ設計 §8。内部専用・Controller へ公開しない）。
     *
     * <p>呼出元の read TX・REPLICA・先に開いた REPEATABLE READ snapshot を使わず、PRIMARY へ接続する
     * 独立した新 TX（REQUIRES_NEW・readOnly=false・READ_COMMITTED）で最新の committed 状態を読む。
     * 1 回の呼び出しの照会数は件数 N に比例させない。資格は「grantMembershipId がその user/team の現在有効な
     * 直接所属 ID と一致する」ことで、ロール（SUPPORTER を含む）では除外せず、所属していない SYSTEM_ADMIN は資格なし。</p>
     *
     * @param queries (teamId, userId, grantMembershipId) の組
     * @return 照会と同じ組ごとの判定結果
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED, readOnly = false)
    public List<EffortShareQualification> getEffortShareQualificationsBatch(
            Collection<EffortShareQualificationQuery> queries) {
        Objects.requireNonNull(queries, "queries must not be null");
        if (queries.isEmpty()) {
            return List.of();
        }
        if (queries.size() > MAX_EFFORT_SHARE_QUALIFICATION_BATCH) {
            // 呼出元は scope/ページ単位の bounded batch で呼ぶ契約（データ設計 §8）。上限超過は呼出元の不具合。
            throw new IllegalArgumentException("資格 batch の件数が上限を超えています: " + queries.size());
        }
        List<Long> grantIds = queries.stream()
                .map(EffortShareQualificationQuery::grantMembershipId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<Long, MembershipRepository.EffortShareMembershipRow> rows = grantIds.isEmpty()
                ? Map.of()
                : membershipRepository.findEffortShareRowsByIds(grantIds).stream()
                        .collect(Collectors.toMap(MembershipRepository.EffortShareMembershipRow::getId,
                                Function.identity()));
        // 加入期間 ID が null の組は照会の有無（rows の実装）によらず行なし＝資格なしとして組み立てる。
        return queries.stream()
                .map(q -> judgeEffortShareQualification(q,
                        q.grantMembershipId() == null ? null : rows.get(q.grantMembershipId())))
                .toList();
    }

    /**
     * F06.4.1: 共有許可に束縛する加入期間 ID（その user/team の現在有効な直接 TEAM 所属の memberships.id）を返す
     * （データ設計 §8。preview・共有 PUT で token / desired command へ束縛する）。
     *
     * <p>{@link #getEffortShareQualificationsBatch} と同じく、呼出元の read TX・REPLICA を使わず PRIMARY の独立した新 TX
     * （REQUIRES_NEW・READ_COMMITTED）で最新の committed 状態を読む。ロールでは除外しない（SUPPORTER を含む）。
     * 在籍していなければ empty。</p>
     *
     * @param userId 本人
     * @param teamId チーム ID
     * @return 現在の加入期間 ID
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED, readOnly = false)
    public Optional<Long> findActiveEffortGrantMembershipId(Long userId, Long teamId) {
        return membershipRepository.findActiveByUserAndScope(userId, ScopeType.TEAM, teamId).map(MembershipEntity::getId);
    }

    /** 資格 batch 1 回あたりの照会件数の上限（呼出元はページ単位で区切る）。 */
    static final int MAX_EFFORT_SHARE_QUALIFICATION_BATCH = 500;

    /**
     * 加入期間 ID がその user/team の行であり、かつ現在も在籍中（left_at IS NULL）のときだけ資格あり。
     * 別人・別チーム・架空の ID は資格なしで、disposition も返さない（ID だけでは許可しない）。
     * ロール（SUPPORTER・ADMIN 等）では区別せず、SYSTEM_ADMIN でも所属していなければ資格なし。
     */
    private static EffortShareQualification judgeEffortShareQualification(
            EffortShareQualificationQuery q, MembershipRepository.EffortShareMembershipRow row) {
        boolean sameGrant = row != null
                && row.getScopeType() == ScopeType.TEAM
                && Objects.equals(row.getScopeId(), q.teamId())
                && Objects.equals(row.getUserId(), q.userId());
        boolean eligible = sameGrant && Boolean.TRUE.equals(row.getActive());
        EffortShareDisposition disposition = sameGrant ? row.getDisposition() : null;
        return new EffortShareQualification(q.teamId(), q.userId(), q.grantMembershipId(), eligible, disposition);
    }

}

