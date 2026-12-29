package com.mannschaft.app.committee.service;

import com.mannschaft.app.committee.dto.CommitteeInvitationRef;
import com.mannschaft.app.committee.dto.CommitteeInviteRequest;
import com.mannschaft.app.committee.entity.CommitteeEntity;
import com.mannschaft.app.committee.entity.CommitteeInvitationEntity;
import com.mannschaft.app.committee.entity.CommitteeInvitationResolution;
import com.mannschaft.app.committee.entity.CommitteeMemberEntity;
import com.mannschaft.app.committee.entity.CommitteeRole;
import com.mannschaft.app.committee.entity.CommitteeStatus;
import com.mannschaft.app.committee.error.CommitteeErrorCode;
import com.mannschaft.app.committee.repository.CommitteeInvitationRepository;
import com.mannschaft.app.committee.repository.CommitteeMemberRepository;
import com.mannschaft.app.committee.repository.CommitteeRepository;
import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.token.IssuedToken;
import com.mannschaft.app.common.token.SecretTokenVault;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy;

/**
 * 委員会招集サービス。招集状の送付・一覧・取り下げ・受諾・辞退を提供する。
 */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class CommitteeInvitationService {

    private final CommitteeRepository committeeRepository;
    private final CommitteeMemberRepository committeeMemberRepository;
    private final CommitteeInvitationRepository committeeInvitationRepository;
    private final AccessControlService accessControlService;
    private final UserRowLockService userRowLockService;
    /** トークンの発行（乱数）と照合用ハッシュ。平文は保存しない（CMP-260826-1457 W2）。 */
    private final SecretTokenVault vault;

    /** 委員会メンバーシップ・委員会内ロール・招集状の宛先本人性に基づく認可判定の一元窓口。 */
    private final CommitteeAccessGuard committeeAccessGuard;

    /** デフォルト有効期間（日数） */
    private static final int DEFAULT_EXPIRES_IN_DAYS = 7;

    // ========================================
    // 招集状送付
    // ========================================

    /**
     * 発行した招集状と、その平文トークン。平文は DB に残らないため、発行応答の1回だけ呼び出し元へ渡す。
     *
     * @param inviteToken 平文の招集トークン（Base64URL 43字）。永続化・ログ出力をしてはならない
     * @param invitation  保存した招集状（ハッシュだけを持つ）
     */
    public record IssuedInvitation(String inviteToken, CommitteeInvitationEntity invitation) {}

    /**
     * 招集状を送付する結果を表す record。
     * スキップ件数をメタデータとして保持する。
     */
    public record SendInvitationsResult(
            List<IssuedInvitation> sentInvitations,
            int skippedExistingMemberCount,
            int skippedExistingInvitationCount
    ) {}

    /**
     * 招集状を送付する。
     * 認可: CHAIR または VICE_CHAIR。
     * 既に現役メンバーの場合はスキップ（エラーにせずメタ情報で報告）。
     * 既に未解決招集がある場合はスキップ（重複招集を防ぐ）。
     */
    @Transactional
    public SendInvitationsResult sendInvitations(Long committeeId, CommitteeInviteRequest request,
                                                  Long currentUserId) {
        // 委員会存在確認
        committeeRepository.findById(committeeId)
                .orElseThrow(() -> new BusinessException(CommitteeErrorCode.NOT_FOUND));

        // 認可チェック: CHAIR または VICE_CHAIR（不可視・非委員の 404 は、Controller が tx の外で通す）
        committeeAccessGuard.requireCommitteeRole(
                committeeId, currentUserId, CommitteeRole.CHAIR, CommitteeRole.VICE_CHAIR);

        // 運営アカウント（SYSTEM_ADMIN）宛ての招集は発行時点で拒否する（戦役 Z-A PR2。1 人でも運営なら全体を 403）。
        // 宛先の判定は認可の後に置く（認可の無い者へ、宛先が運営アカウントかどうかを漏らさない）。
        // 判定は CommitteeInvitationController が取引の外で済ませる（committee の取引を role へ越境させない。D-3T）。
        for (Long inviteeUserId : request.getInviteeUserIds()) {
            PlatformAccountAffiliationPolicy.assertJudgedAffiliatable(inviteeUserId);
        }

        CommitteeRole proposedRole = request.getProposedRole() != null
                ? request.getProposedRole()
                : CommitteeRole.MEMBER;
        int expiresInDays = request.getExpiresInDays() != null
                ? request.getExpiresInDays()
                : DEFAULT_EXPIRES_IN_DAYS;
        LocalDateTime expiresAt = LocalDateTime.now().plusDays(expiresInDays);

        List<IssuedInvitation> sentInvitations = new ArrayList<>();
        int skippedExistingMemberCount = 0;
        int skippedExistingInvitationCount = 0;

        for (Long inviteeUserId : request.getInviteeUserIds()) {
            // 既に現役メンバーの場合はスキップ
            if (committeeMemberRepository.existsByCommitteeIdAndUserIdAndLeftAtIsNull(committeeId, inviteeUserId)) {
                skippedExistingMemberCount++;
                continue;
            }

            // 既に未解決招集がある場合はスキップ
            if (committeeInvitationRepository.existsByCommitteeIdAndInviteeUserIdAndResolvedAtIsNull(
                    committeeId, inviteeUserId)) {
                skippedExistingInvitationCount++;
                continue;
            }

            // 招集状を作成して保存（DB にはハッシュだけを置き、平文は発行応答の1回だけ返す）
            IssuedToken issued = vault.issueBase64Url();
            CommitteeInvitationEntity invitation = CommitteeInvitationEntity.builder()
                    .committeeId(committeeId)
                    .inviteeUserId(inviteeUserId)
                    .proposedRole(proposedRole)
                    .inviteTokenHash(issued.hash())
                    .invitedBy(currentUserId)
                    .message(request.getMessage())
                    .expiresAt(expiresAt)
                    .build();

            sentInvitations.add(new IssuedInvitation(issued.plaintext(), committeeInvitationRepository.save(invitation)));
        }

        return new SendInvitationsResult(sentInvitations, skippedExistingMemberCount, skippedExistingInvitationCount);
    }

    // ========================================
    // 招集中一覧
    // ========================================

    /**
     * 招集中の招集状一覧を取得する。
     * 認可: CHAIR または VICE_CHAIR。
     */
    public List<CommitteeInvitationEntity> listPendingInvitations(Long committeeId, Long currentUserId) {
        // 委員会存在確認
        committeeRepository.findById(committeeId)
                .orElseThrow(() -> new BusinessException(CommitteeErrorCode.NOT_FOUND));

        // 認可チェック: CHAIR または VICE_CHAIR（不可視の 404 は、Controller が tx の外で通す）
        committeeAccessGuard.requireCommitteeRole(
                committeeId, currentUserId, CommitteeRole.CHAIR, CommitteeRole.VICE_CHAIR);

        return committeeInvitationRepository.findByCommitteeIdAndResolvedAtIsNull(committeeId);
    }

    // ========================================
    // 招集取り下げ
    // ========================================

    /**
     * 招集状を取り下げる。
     * 認可: 招集者（invitedBy）または CHAIR。
     * 未解決の招集のみキャンセル可。
     */
    @Transactional
    public void cancelInvitation(Long invitationId, Long currentUserId) {
        CommitteeInvitationEntity invitation = committeeInvitationRepository.findById(invitationId)
                .orElseThrow(() -> new BusinessException(CommitteeErrorCode.INVITATION_NOT_FOUND));

        // 不可視の 404（招集状不在と同じ応答）は、状態判定より前に Controller が tx の外で通している
        // （CMP-261125-2349 X5/X6）。ここでは委員会ドメインだけで、招集者本人かつ現役委員、または CHAIR を再判定する
        // （多層防御。組織の在籍・ロールは読まない＝D-3T に新規違反を出さない）。
        boolean inviterAndMember = Objects.equals(invitation.getInvitedBy(), currentUserId)
                && committeeMemberRepository
                .findByCommitteeIdAndUserIdAndLeftAtIsNull(invitation.getCommitteeId(), currentUserId).isPresent();
        if (!inviterAndMember) {
            committeeAccessGuard.requireCommitteeRole(invitation.getCommitteeId(), currentUserId, CommitteeRole.CHAIR);
        }

        // 未解決チェック
        if (invitation.getResolvedAt() != null) {
            throw new BusinessException(CommitteeErrorCode.INVITATION_ALREADY_RESOLVED);
        }

        invitation.markCancelled();
        committeeInvitationRepository.save(invitation);
    }

    // ========================================
    // 招集受諾・辞退
    // ========================================

    /**
     * 招集状をトークンで受諾する。
     * 冪等: 既に ACCEPTED 済みなら 200 で既存メンバーシップを返す。
     * DECLINED/EXPIRED/CANCELLED なら 410 Gone に相当するエラーをスロー。
     *
     * <p>分離レベルは READ COMMITTED にする。宛先判定（X5/X7）のためロック前にトークンで招集状を読むので、
     * 既定の REPEATABLE READ ではその読み取りで一貫性スナップショットが確定し、利用者行ロックを待つ間に
     * commit された組織脱退（memberships.left_at）がロック後の所属再検査から見えなくなる
     * （脱退済みの利用者が受諾できてしまう）。READ COMMITTED なら再検査はロック取得後の最新 commit を読む。</p>
     */
    @Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = ExpiredPendingInvitationException.class)
    public CommitteeMemberEntity acceptInvitation(String inviteToken, Long currentUserId) {
        // 宛先でない利用者の有効トークンは、無効トークンと同じ応答にする。この判定はロックより前に置く
        // （他人のトークンで利用者行・委員会・招集状のロックを取らない。CMP-261125-2349 X5/X7）。
        // 読むのは id・委員会・宛先だけの射影。Entity を永続化コンテキストへ載せないので、
        // ロック後の findByIdForUpdate は必ず DB の最新行を返す。
        CommitteeInvitationRef initialInvitation = committeeInvitationRepository
                .findRefByInviteTokenHash(vault.hash(inviteToken))
                .orElseThrow(() -> new BusinessException(CommitteeErrorCode.INVITATION_TOKEN_INVALID));
        committeeAccessGuard.requireInviteeUserId(initialInvitation.inviteeUserId(), currentUserId);

        // 組織脱退は user → committee → member → invitation の順にロックするため、同じ順序に揃える。
        userRowLockService.lockAll(currentUserId);
        // 運営アカウント（SYSTEM_ADMIN）は委員会に所属できない（戦役 Z-A PR2。発行済みの招集も受諾させない）。
        // 判定は CommitteeInvitationController が取引の外で済ませる（D-3T）。
        PlatformAccountAffiliationPolicy.assertJudgedAffiliatable(currentUserId);

        CommitteeEntity committee = committeeRepository.findByIdForUpdate(initialInvitation.committeeId())
                .orElseThrow(() -> new BusinessException(CommitteeErrorCode.INVITATION_EXPIRED));
        List<CommitteeMemberEntity> activeMembers = committeeMemberRepository
                .findByCommitteeIdAndLeftAtIsNullOrderByJoinedAtAscIdAsc(committee.getId());
        CommitteeInvitationEntity invitation = committeeInvitationRepository
                .findByIdForUpdate(initialInvitation.id())
                .orElseThrow(() -> new BusinessException(CommitteeErrorCode.INVITATION_TOKEN_INVALID));

        // ロック後の最新行で、委員会状態・親組織所属を再検査する（宛先本人は不変なのでロック前に判定済み）。
        if (committee.getStatus() != CommitteeStatus.DRAFT
                && committee.getStatus() != CommitteeStatus.ACTIVE) {
            throw new BusinessException(CommitteeErrorCode.INVITATION_EXPIRED);
        }
        accessControlService.checkMembership(
                currentUserId, committee.getOrganizationId(), "ORGANIZATION");

        // 既に ACCEPTED 済みの場合は冪等に既存メンバーシップを返す
        if (CommitteeInvitationResolution.ACCEPTED.equals(invitation.getResolution())) {
            return activeMembers.stream()
                    .filter(member -> currentUserId.equals(member.getUserId()))
                    .findFirst()
                    .orElseThrow(() -> new BusinessException(CommitteeErrorCode.NOT_MEMBER));
        }

        // 解決済みの辞退・失効・取り下げは受諾できない
        if (invitation.getResolution() == CommitteeInvitationResolution.DECLINED
                || invitation.getResolution() == CommitteeInvitationResolution.EXPIRED
                || invitation.getResolution() == CommitteeInvitationResolution.CANCELLED) {
            throw new BusinessException(CommitteeErrorCode.INVITATION_EXPIRED);
        }

        // 未解決だが期限切れの場合もエラー
        if (invitation.getResolvedAt() == null && invitation.getExpiresAt().isBefore(LocalDateTime.now())) {
            invitation.markExpired();
            committeeInvitationRepository.save(invitation);
            throw new ExpiredPendingInvitationException();
        }

        // 既に現役メンバーの場合は ACCEPTED にして既存メンバーシップを返す
        Optional<CommitteeMemberEntity> existingMember = activeMembers.stream()
                .filter(member -> currentUserId.equals(member.getUserId()))
                .findFirst();
        if (existingMember.isPresent()) {
            invitation.markAccepted();
            committeeInvitationRepository.save(invitation);
            return existingMember.get();
        }

        // 招集状を受諾済みにしてメンバーを追加
        invitation.markAccepted();
        committeeInvitationRepository.save(invitation);

        CommitteeMemberEntity newMember = CommitteeMemberEntity.builder()
                .committeeId(invitation.getCommitteeId())
                .userId(currentUserId)
                .role(invitation.getProposedRole())
                .joinedAt(LocalDateTime.now())
                .invitedBy(invitation.getInvitedBy())
                .build();

        return committeeMemberRepository.save(newMember);
    }

    /** 期限切れの状態更新だけをコミットし、既存のエラー契約を返す。 */
    private static final class ExpiredPendingInvitationException extends BusinessException {
        private ExpiredPendingInvitationException() {
            super(CommitteeErrorCode.INVITATION_EXPIRED);
        }
    }

    /**
     * 招集状をトークンで辞退する。
     * 冪等: 既に DECLINED でも 200 を返す。
     * EXPIRED/CANCELLED なら 410 Gone に相当するエラーをスロー。
     */
    @Transactional
    public void declineInvitation(String inviteToken, Long currentUserId) {
        CommitteeInvitationEntity invitation = committeeInvitationRepository
                .findByInviteTokenHash(vault.hash(inviteToken))
                .orElseThrow(() -> new BusinessException(CommitteeErrorCode.INVITATION_TOKEN_INVALID));

        // 認可チェック: 被招集者本人のみ辞退できる（冪等応答を返す分岐よりも前に通す）
        committeeAccessGuard.requireInvitee(invitation, currentUserId);

        // 既に DECLINED 済みの場合は冪等に 200 を返す
        if (CommitteeInvitationResolution.DECLINED.equals(invitation.getResolution())) {
            return;
        }

        // EXPIRED または CANCELLED の場合はエラー
        if (invitation.getResolution() == CommitteeInvitationResolution.EXPIRED
                || invitation.getResolution() == CommitteeInvitationResolution.CANCELLED) {
            throw new BusinessException(CommitteeErrorCode.INVITATION_EXPIRED);
        }

        // 未解決だが期限切れの場合もエラー
        if (invitation.getResolvedAt() == null && invitation.getExpiresAt().isBefore(LocalDateTime.now())) {
            invitation.markExpired();
            committeeInvitationRepository.save(invitation);
            throw new BusinessException(CommitteeErrorCode.INVITATION_EXPIRED);
        }

        // 招集状を辞退済みにする
        invitation.markDeclined();
        committeeInvitationRepository.save(invitation);
    }
}
