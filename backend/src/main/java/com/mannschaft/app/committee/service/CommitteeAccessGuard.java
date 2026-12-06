package com.mannschaft.app.committee.service;

import com.mannschaft.app.committee.entity.CommitteeEntity;
import com.mannschaft.app.committee.entity.CommitteeInvitationEntity;
import com.mannschaft.app.committee.entity.CommitteeMemberEntity;
import com.mannschaft.app.committee.entity.CommitteeRole;
import com.mannschaft.app.committee.entity.CommitteeStatus;
import com.mannschaft.app.committee.entity.CommitteeVisibility;
import com.mannschaft.app.committee.error.CommitteeErrorCode;
import com.mannschaft.app.committee.repository.CommitteeInvitationRepository;
import com.mannschaft.app.committee.repository.CommitteeMemberRepository;
import com.mannschaft.app.committee.repository.CommitteeRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

import java.util.HashSet;

/**
 * 委員会ドメインの認可判定を一元化するガード。
 *
 * <p>委員会の認可は<b>委員会メンバーシップと委員会内ロール</b>（{@code committee_members} の現役行）
 * に基づく。組織のロールとは独立した軸であり、組織 ADMIN であることが委員会内の権限を意味しない
 * （組織 ADMIN が加わる判定は委員会サービス側で明示的に併記する）。</p>
 *
 * <p>判定はすべて<b>対象エンティティを取得したうえで、そのエンティティが属する委員会</b>で行う。
 * パス変数の委員会 ID は照合の対象であって判定の根拠にはしない。これにより、別委員会に属する
 * 招集状・伝達ログの識別子を差し込む経路を構造的に塞ぐ。</p>
 *
 * <h2>存在の秘匿（CMP-261125-2349・docs/security/01_authorization_baseline.md §3.3.2）</h2>
 * <p>委員会 ID・招集状 ID を指定する API は、「見えない」利用者への応答を<b>不在 ID への応答と完全に同一</b>
 * （404 {@code COMMITTEE_NOT_FOUND} 等）にする。{@code ScopeConcealingAccessGate} の判定順
 * （生存確認 → 管理者 → 所属）に準拠し、委員会側の軸（{@code committee_members}）を足したものが
 * {@link #requireVisible} / {@link #requireWritable} / {@link #requireInvitationCanceller} である。</p>
 * <ul>
 *   <li>生存確認が先（不在は {@code NOT_FOUND}）。</li>
 *   <li><b>SYSTEM_ADMIN の短絡は置かない</b>（戦役Z・docs/security/03_role_authority_model.md §3.6）。
 *       組織に所属しない SYSTEM_ADMIN は他テナントの利用者と同じく不可視（404）。</li>
 *   <li>可視 = 親組織の ADMIN/DEPUTY_ADMIN（{@code isAdminOrAbove}。user_roles のみの者を含む）、または
 *       親組織の在籍メンバーで「委員会の現役メンバー・草案の作成者・HIDDEN でも草案でもない委員会」のいずれか。
 *       委員会の現役メンバーでも親組織に在籍しなければ不可視（残存所属。PR #4424）。</li>
 *   <li>書込の入口 = 親組織の ADMIN/DEPUTY_ADMIN、または親組織に在籍する委員会の現役メンバー。
 *       委員会の非メンバー（組織の一般メンバー）は、委員会が組織に見えていても不在と同じ 404。</li>
 *   <li>可視の利用者の権限不足だけを 403（{@code COMMON_002}）にする（これは呼び出し側が
 *       {@link #requireCommitteeRole} 等で行う）。</li>
 * </ul>
 *
 * <h2>呼び出し位置（D-3T・CLAUDE.md DB 設計の原則 #5）</h2>
 * <p>{@link #requireVisible} / {@link #requireWritable} / {@link #requireInvitationCanceller} は組織の在籍・ロールを
 * 読む（{@code AccessControlService}）ため、<b>{@code @Transactional} な業務サービスの中からは呼ばない</b>。
 * Controller が tx の外で、行ロック・通知・保存を伴うサービス呼び出しより<b>前</b>に通す（不可視の要求で
 * ロックも副作用も起こさない）。業務サービス内には、委員会のメンバーシップとロールだけを見る
 * {@link #requireCommitteeMember} / {@link #requireCommitteeRole} を残す（同一ドメイン内で完結する多層防御）。
 * 例外は {@code CommitteeService#getCommittee} の読み取り（凍結済みの既存の到達経路）のみ。</p>
 *
 * <p>本クラスはリポジトリと {@link AccessControlService} のみに依存し、委員会の業務サービスには依存しない。
 * 循環依存を作らずに全経路が同一の判定を通ることを保証するための構成である。</p>
 */
@Service
@RequiredArgsConstructor
public class CommitteeAccessGuard {

    private static final String ORGANIZATION = "ORGANIZATION";

    private final CommitteeMemberRepository committeeMemberRepository;
    private final CommitteeRepository committeeRepository;
    private final CommitteeInvitationRepository committeeInvitationRepository;
    private final AccessControlService accessControlService;
    /** 親組織の中身を読めるか（在籍）の判定は共通の門に寄せる（F00 §20.5.1。isMember の直呼び禁止）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 閲覧者から見た委員会との関係（判定の材料）。
     *
     * @param myRole    委員会での現役ロール（現役メンバーでなければ {@code null}）
     * @param orgAdmin  親組織の ADMIN / DEPUTY_ADMIN か（user_roles のみの者を含む。SYSTEM_ADMIN は含まない）
     * @param orgMember 親組織に在籍しているか（{@code orgAdmin} なら在籍の有無を問わず true として扱う）
     * @param ownDraft  自分が作成した草案か
     */
    public record Viewer(CommitteeRole myRole, boolean orgAdmin, boolean orgMember, boolean ownDraft) {

        /** 現役委員・ADMIN・草案の作成者のいずれか（HIDDEN・草案でも存在を知り得る者）。 */
        public boolean privileged() {
            return myRole != null || orgAdmin || ownDraft;
        }
    }

    /**
     * 委員会が閲覧者に<b>見える</b>ことを保証する（読取・メンバー向け機能の入口）。
     *
     * @param committeeId 対象委員会 ID
     * @param userId      操作者ユーザー ID
     * @return 閲覧者と委員会の関係
     * @throws BusinessException 委員会が不在、または不可視なら不在と同一の {@code NOT_FOUND}（404）
     */
    public Viewer requireVisible(Long committeeId, Long userId) {
        CommitteeEntity committee = findCommittee(committeeId, CommitteeErrorCode.NOT_FOUND);
        Viewer viewer = resolveViewer(committee, userId);
        boolean visible = viewer.orgAdmin()
                || (viewer.orgMember()
                && (viewer.privileged() || !(isHidden(committee) || isDraft(committee))));
        if (!visible) {
            throw new BusinessException(CommitteeErrorCode.NOT_FOUND);
        }
        return viewer;
    }

    /**
     * 委員会への<b>書込の入口</b>に立てることを保証する（親組織 ADMIN、または親組織に在籍する委員会の現役メンバー）。
     *
     * <p>委員会の非メンバー（組織の一般メンバー）は、委員会が組織に見えていても不在と同じ 404 とする。
     * 立てた後の役職不足（403）は、呼び出し側のサービスが {@link #requireCommitteeRole} で行う。</p>
     *
     * @param committeeId 対象委員会 ID
     * @param userId      操作者ユーザー ID
     * @return 閲覧者と委員会の関係
     * @throws BusinessException 委員会が不在、または入口に立てなければ不在と同一の {@code NOT_FOUND}（404）
     */
    public Viewer requireWritable(Long committeeId, Long userId) {
        CommitteeEntity committee = findCommittee(committeeId, CommitteeErrorCode.NOT_FOUND);
        Viewer viewer = resolveViewer(committee, userId);
        if (!isWriteEntrant(viewer)) {
            throw new BusinessException(CommitteeErrorCode.NOT_FOUND);
        }
        return viewer;
    }

    /**
     * 招集状の取り下げ権限（招集者本人 または 当該招集状が属する委員会の CHAIR）を保証する。
     *
     * <p>判定に用いる委員会は<b>招集状エンティティ由来</b>である。招集状 ID は連番のため、委員会に見えない利用者・
     * 委員会の非メンバーへ 403 を返すと実在を列挙できる。招集者本人も例外とせず、書込の入口
     * （親組織 ADMIN、または親組織に在籍する委員会の現役メンバー）に立てない利用者には招集状不在と同じ
     * {@code INVITATION_NOT_FOUND}（404）を返す（CMP-261125-2349 X6）。</p>
     *
     * @param invitationId 招集状 ID
     * @param userId       操作者ユーザー ID
     * @throws BusinessException 招集状・委員会が不在、または入口に立てなければ {@code INVITATION_NOT_FOUND}（404）、
     *                           立てたが招集者でも CHAIR でもなければ {@code COMMON_002}（403）
     */
    public void requireInvitationCanceller(Long invitationId, Long userId) {
        CommitteeInvitationEntity invitation = committeeInvitationRepository.findById(invitationId)
                .orElseThrow(() -> new BusinessException(CommitteeErrorCode.INVITATION_NOT_FOUND));
        CommitteeEntity committee = findCommittee(invitation.getCommitteeId(), CommitteeErrorCode.INVITATION_NOT_FOUND);
        Viewer viewer = resolveViewer(committee, userId);
        if (!isWriteEntrant(viewer)) {
            throw new BusinessException(CommitteeErrorCode.INVITATION_NOT_FOUND);
        }
        // 招集者本人も、親組織在籍・委員会可視・現役委員の関門を通ったうえで許す（組織を離れた招集者は 404）。
        boolean inviterAndMember = viewer.myRole() != null && Objects.equals(invitation.getInvitedBy(), userId);
        if (!inviterAndMember && viewer.myRole() != CommitteeRole.CHAIR) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    private CommitteeEntity findCommittee(Long committeeId, ErrorCode notFoundCode) {
        return committeeRepository.findById(committeeId)
                .orElseThrow(() -> new BusinessException(notFoundCode));
    }

    private Viewer resolveViewer(CommitteeEntity committee, Long userId) {
        Long organizationId = committee.getOrganizationId();
        CommitteeRole myRole = committeeMemberRepository
                .findByCommitteeIdAndUserIdAndLeftAtIsNull(committee.getId(), userId)
                .map(CommitteeMemberEntity::getRole)
                .orElse(null);
        boolean orgAdmin = accessControlService.isAdminOrAbove(userId, organizationId, ORGANIZATION);
        boolean orgMember = orgAdmin || scopeContentAccessGate.canAccessScopeContent(userId, organizationId, ORGANIZATION);
        boolean ownDraft = isDraft(committee) && userId != null && Objects.equals(committee.getCreatedBy(), userId);
        return new Viewer(myRole, orgAdmin, orgMember, ownDraft);
    }

    private static boolean isWriteEntrant(Viewer viewer) {
        return viewer.orgAdmin() || (viewer.orgMember() && viewer.myRole() != null);
    }

    private static boolean isDraft(CommitteeEntity committee) {
        return committee.getStatus() == CommitteeStatus.DRAFT
                || committee.getStatus() == CommitteeStatus.CANCELLED_DRAFT;
    }

    private static boolean isHidden(CommitteeEntity committee) {
        return CommitteeVisibility.HIDDEN.equals(committee.getVisibilityToOrg());
    }

    /**
     * 委員会の現役メンバーであることを保証し、そのメンバー行を返す。
     *
     * <p>メンバー一覧の閲覧・伝達履歴の閲覧・自発的離脱など「委員会の内部情報に触れる操作」の
     * 最低要件として用いる。</p>
     *
     * @param committeeId 対象委員会 ID
     * @param userId      操作者ユーザー ID
     * @return 操作者の現役メンバー行
     * @throws BusinessException 現役メンバーでない場合（{@code COMMON_002} / 403）
     */
    public CommitteeMemberEntity requireCommitteeMember(Long committeeId, Long userId) {
        return committeeMemberRepository.findByCommitteeIdAndUserIdAndLeftAtIsNull(committeeId, userId)
                .orElseThrow(() -> new BusinessException(CommonErrorCode.COMMON_002));
    }

    /**
     * 委員会内で指定ロールのいずれかを保持していることを保証し、そのメンバー行を返す。
     *
     * @param committeeId  対象委員会 ID
     * @param userId       操作者ユーザー ID
     * @param allowedRoles 許可するロール（1 つ以上）
     * @return 操作者の現役メンバー行
     * @throws BusinessException 現役メンバーでない、またはロールが不足する場合（{@code COMMON_002} / 403）
     */
    public CommitteeMemberEntity requireCommitteeRole(Long committeeId, Long userId, CommitteeRole... allowedRoles) {
        CommitteeMemberEntity member = requireCommitteeMember(committeeId, userId);
        Set<CommitteeRole> allowed = EnumSet.noneOf(CommitteeRole.class);
        for (CommitteeRole role : allowedRoles) {
            allowed.add(role);
        }
        if (!allowed.contains(member.getRole())) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        return member;
    }

    /**
     * 委員会内で指定ロールのいずれかを保持しているかを真偽で返す（組織ロールとの OR 判定が要る経路向け）。
     *
     * @param committeeId  対象委員会 ID
     * @param userId       判定対象ユーザー ID
     * @param allowedRoles 対象ロール
     * @return いずれかのロールを持つ現役メンバーなら {@code true}
     */
    public boolean hasCommitteeRole(Long committeeId, Long userId, CommitteeRole... allowedRoles) {
        return committeeMemberRepository.findByCommitteeIdAndUserIdAndLeftAtIsNull(committeeId, userId)
                .map(member -> {
                    for (CommitteeRole role : allowedRoles) {
                        if (member.getRole() == role) {
                            return true;
                        }
                    }
                    return false;
                })
                .orElse(false);
    }

    /**
     * ユーザーが現役として所属する委員会 ID を一括で返す（他ドメインからの越境窓口・N+1 回避用）。
     *
     * <p>通知設定（notification ドメイン）の一覧 API など、複数行の所属可否をまとめて判定したい
     * 呼び出し元向け。1 行ずつ {@link #requireCommitteeMember} を呼ぶと行数ぶんクエリが増えるため、
     * まとめて 1 クエリで取得する集合版を用意する。</p>
     *
     * @param userId 判定対象ユーザー ID
     * @return 現役として所属する委員会 ID の集合（重複なし。所属が無ければ空集合）
     */
    public Set<Long> findActiveCommitteeIds(Long userId) {
        return new HashSet<>(committeeMemberRepository.findActiveCommitteeIdsByUserId(userId));
    }

    /**
     * 招集状の宛先本人であることを保証する。
     *
     * <p>受諾・辞退はいずれも<b>その招集状の被招集者本人</b>のみが行える。冪等応答を返す分岐より
     * 前に本判定を通すことで、宛先でない利用者が招集状の状態を観測する経路を作らない。</p>
     *
     * <p>宛先でない利用者の<b>有効なトークン</b>は、存在しないトークンと同じ応答（400
     * {@code COMMITTEE_INVITATION_TOKEN_INVALID}）にする。403 にすると「そのトークンは実在する招集状のもの」と
     * 判別できてしまう（CMP-261125-2349 X7）。</p>
     *
     * @param invitation  対象招集状
     * @param userId      操作者ユーザー ID
     * @throws BusinessException 被招集者本人でない場合（{@code INVITATION_TOKEN_INVALID} / 400）
     */
    public void requireInvitee(CommitteeInvitationEntity invitation, Long userId) {
        requireInviteeUserId(invitation == null ? null : invitation.getInviteeUserId(), userId);
    }

    /**
     * 招集状の宛先ユーザー ID だけで宛先本人であることを保証する（Entity を読まないロック前判定用）。
     * 判定結果と応答は {@link #requireInvitee} と同じ。
     *
     * @param inviteeUserId 招集状の被招集者 ID（招集状が無い場合は null）
     * @param userId        操作者ユーザー ID
     * @throws BusinessException 被招集者本人でない場合（{@code INVITATION_TOKEN_INVALID} / 400）
     */
    public void requireInviteeUserId(Long inviteeUserId, Long userId) {
        if (inviteeUserId == null || !Objects.equals(inviteeUserId, userId)) {
            throw new BusinessException(CommitteeErrorCode.INVITATION_TOKEN_INVALID);
        }
    }

    /**
     * 子リソースが<b>パスで指定された委員会に属している</b>ことを保証する。
     *
     * <p>伝達ログのように、実体が自身の所属委員会を持つリソースについて、パス変数の委員会 ID と
     * 実体の委員会 ID が食い違う要求を遮断する。</p>
     *
     * @param pathCommitteeId   パスで指定された委員会 ID
     * @param entityCommitteeId 実体が保持する委員会 ID
     * @throws BusinessException 一致しない場合（{@code NOT_FOUND} / 404）
     */
    public void requireSameCommittee(Long pathCommitteeId, Long entityCommitteeId) {
        if (!Objects.equals(pathCommitteeId, entityCommitteeId)) {
            throw new BusinessException(CommitteeErrorCode.NOT_FOUND);
        }
    }
}
