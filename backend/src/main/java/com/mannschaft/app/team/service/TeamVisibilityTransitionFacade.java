package com.mannschaft.app.team.service;

import com.mannschaft.app.chat.service.MembersOnlyTransitionChatService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.filesharing.service.SharedFileLinkService;
import com.mannschaft.app.membership.service.MembersOnlyTransitionMembershipService;
import com.mannschaft.app.role.service.MembersOnlyTransitionRoleService;
import com.mannschaft.app.signage.service.SignageAccessTokenService;
import com.mannschaft.app.supporter.service.MembersOnlyTransitionSupporterService;
import com.mannschaft.app.team.TeamErrorCode;
import com.mannschaft.app.team.dto.TeamResponse;
import com.mannschaft.app.team.dto.TeamVisibilityChangePreviewResponse;
import com.mannschaft.app.team.dto.UpdateTeamRequest;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.event.TeamMembersOnlyTransitionedEvent;
import com.mannschaft.app.team.repository.TeamRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;

/**
 * チームの更新と公開範囲の非公開化フロー（CMP-261124-0159・F01.2 02/03「非公開化フロー」）。
 *
 * <p>{@code PATCH /teams/{slug}} の入口。公開範囲を公開側（{@code PUBLIC} / {@code GUESTS_AND_ABOVE} /
 * {@code SUPPORTERS_AND_ABOVE}）から {@code MEMBERS_AND_ABOVE}（メンバー限定）へ変えるときは、
 * 「非公開チームにサポーター・ゲストが在籍しない」不変条件をコミットの時点で成立させるため、
 * 公開範囲の更新と後始末（在籍サポーターの一括退出・ゲストの一括削除・PENDING 申請の一括却下・SUPPORTER 招待トークンの
 * 一括失効・共有リンクとサイネージのトークンの一括無効化）を 1 トランザクションで行う。</p>
 *
 * <h2>{@code @Transactional} の越境（理由の明記。{@code domain_db_design_principles.md} 原則 5 の例外）</h2>
 * <p>{@link #updateTeam} のトランザクションは team・membership・role・supporter・filesharing・signage の各ドメインにまたがる。
 * 後始末が別トランザクションに分かれると、公開範囲だけがメンバー限定になりサポーター・ゲストが残る中間状態がコミットされ、
 * 不変条件（F00 §20.1・F01.2 03）が崩れる。途中の失敗で公開範囲ごと元に戻す（AC-0159-55）ためにも 1 トランザクションに閉じる。
 * 各ドメインには公開 Service メソッド（各ドメインの Repository だけを使う {@code MembersOnlyTransition*Service} と
 * 既存の一括無効化メソッド）経由でのみ触れ、他ドメインの Repository を直接使わない。通知は可用性のため
 * {@link TeamMembersOnlyTransitionedEvent} の {@code AFTER_COMMIT} に分離する（通知が失敗しても後始末は確定済みで、
 * 中身の閲覧は F00 §20 の上限で既に拒否される）。番人 D-3T には、この入口と到達してよい Repository を
 * 理由付きの監査済み例外として登録している（{@code CrossDomainTransactionalTransitiveArchTest}）。</p>
 *
 * <h2>ロック順（F01.2 03 手順 2・PR-E で確定）</h2>
 * <p>最初にチーム行を {@code FOR UPDATE} で取り、その後で memberships・user_roles・invite_tokens・supporter_applications・
 * shared_file_links・signage_access_tokens に触れる。入口の関所（{@code MembersOnlyTeamEntryGuard}）は同じチーム行を
 * これらの行より前に {@code FOR SHARE} で読むため、非公開化と直列化され、逆順の取得による循環待ちを作らない。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class TeamVisibilityTransitionFacade {

    private final TeamRepository teamRepository;
    private final TeamService teamService;
    private final MembersOnlyTransitionMembershipService membershipTransition;
    private final MembersOnlyTransitionRoleService roleTransition;
    private final MembersOnlyTransitionSupporterService supporterTransition;
    private final MembersOnlyTransitionChatService chatTransition;
    private final SharedFileLinkService sharedFileLinkService;
    private final SignageAccessTokenService signageAccessTokenService;
    private final ApplicationEventPublisher eventPublisher;

    /**
     * 公開範囲を変えた場合に外れる人数などを返す（{@code GET /teams/{slug}/visibility-change-preview}。副作用なし）。
     *
     * <p>人数は 4 本の COUNT（集合演算）で返し、対象人数に比例した問い合わせはしない。確認が要らない遷移では数えない。
     * 認可（{@code PATCH} と同じ ADMIN / DEPUTY_ADMIN）は呼び出し側（Controller）が先に行う。</p>
     *
     * @param teamId     チーム ID
     * @param visibility 指定した公開範囲（不正値は 400 {@code COMMON_001}）
     */
    public TeamVisibilityChangePreviewResponse preview(Long teamId, String visibility) {
        TeamEntity.Visibility target = EnumInputParser.parse(TeamEntity.Visibility.class, visibility, "visibility");
        TeamEntity team = teamRepository.findById(teamId)
                .orElseThrow(() -> new BusinessException(TeamErrorCode.TEAM_001));
        boolean requiresConfirmation = isTransitionToMembersOnly(team.getVisibility(), target);
        if (!requiresConfirmation) {
            return new TeamVisibilityChangePreviewResponse(team.getVisibility().name(), target.name(), false,
                    0, 0, 0, 0, team.getVersion());
        }
        return new TeamVisibilityChangePreviewResponse(team.getVisibility().name(), target.name(), true,
                Math.toIntExact(membershipTransition.countActiveSupporters(teamId)),
                Math.toIntExact(roleTransition.countGuests(teamId)),
                Math.toIntExact(supporterTransition.countPendingApplications(teamId)),
                Math.toIntExact(roleTransition.countUnrevokedSupporterInviteTokens(teamId)),
                team.getVersion());
    }

    /**
     * チームを更新する（{@code PATCH /teams/{slug}}）。公開側 → メンバー限定の遷移では確認と後始末を伴う。
     *
     * <ol>
     *   <li>チーム行を {@code FOR UPDATE} で取る（ロック順の先頭）。アーカイブ済みは従来どおり {@code TEAM_002}。</li>
     *   <li>公開範囲か supporterEnabled を指定する要求なら {@code version} を照合し、不一致は既存の楽観ロック競合（409 {@code COMMON_003}）。
     *       同じ {@code version} の二重送信は 2 回目がここで 409 になり、後始末・通知は 1 回だけ（AC-0159-56）。</li>
     *   <li>公開側 → メンバー限定で {@code confirmSupporterRemoval} が true でなければ 409 {@code TEAM_074}（何も変えない）。</li>
     *   <li>後始末を集合演算で行い、既存の {@link TeamService#updateTeam} で公開範囲ほかを更新する（同じトランザクション）。</li>
     *   <li>遷移したときだけ応答の {@code visibilityTransition} に実数を入れ、{@link TeamMembersOnlyTransitionedEvent} を発行する。</li>
     * </ol>
     *
     * <p>認可（ADMIN / DEPUTY_ADMIN）は呼び出し側（Controller）が先に行う。</p>
     *
     * @param teamId      チーム ID
     * @param req         更新内容
     * @param actorUserId 操作者の user_id（通知の実行者）
     */
    // 越境 TX（team・membership・role・supporter・filesharing・signage）: 非公開チームにサポーター・ゲストが在籍しない
    // 不変条件をコミットの時点で成立させ、途中失敗では公開範囲ごとロールバックするため（クラス Javadoc 参照）
    @Transactional
    public ApiResponse<TeamResponse> updateTeam(Long teamId, UpdateTeamRequest req, Long actorUserId) {
        TeamEntity team = teamRepository.findByIdForUpdate(teamId)
                .orElseThrow(() -> new BusinessException(TeamErrorCode.TEAM_001));
        if (team.getArchivedAt() != null) {
            throw new BusinessException(TeamErrorCode.TEAM_002);
        }
        TeamEntity.Visibility current = team.getVisibility();
        TeamEntity.Visibility target = req.getVisibility() != null
                ? EnumInputParser.parse(TeamEntity.Visibility.class, req.getVisibility(), "visibility")
                : null;
        boolean changesVisibility = target != null && target != current;
        // 公開範囲かサポーター受け入れ（CMP-261010-1127 E1）を指定する要求は version を照合する。名前だけの要求は従来どおり照合しない
        boolean versionChecked = target != null || req.getSupporterEnabled() != null;
        if (versionChecked && !Objects.equals(req.getVersion(), team.getVersion())) {
            // 公開範囲・受け入れを指定する要求の古い version（別タブでの変更の後・同じ version の二重送信の 2 回目）。
            // 公開範囲の 2 回目は既にメンバー限定で遷移しないが、送られた version が古いので 409 にして事前問い合わせからやり直させる。
            // 受け入れの変更もチーム行の FOR UPDATE の下で照合するので、同じ版の並行要求は片方だけが通る
            throw new ObjectOptimisticLockingFailureException(TeamEntity.class, teamId);
        }
        boolean toMembersOnly = changesVisibility && isTransitionToMembersOnly(current, target);
        if (toMembersOnly && !Boolean.TRUE.equals(req.getConfirmSupporterRemoval())) {
            throw new BusinessException(TeamErrorCode.TEAM_074);
        }

        TeamResponse.TeamVisibilityTransitionDto transition = null;
        List<Long> removedSupporters = List.of();
        int endedSupporterMemberships = 0;
        List<Long> removedGuests = List.of();
        if (toMembersOnly) {
            // GUEST の割当は在籍（role_kind=MEMBER）を伴うことがある（RoleService#changeRole の joinMembershipForRoleGrant）。
            // GUEST の割当だけを消すと在籍が残り正式メンバーとして読めるため、GUEST の利用者の在籍もサポーターと一緒に終える
            List<Long> guestUserIds = roleTransition.findGuestUserIds(teamId);
            MembersOnlyTransitionMembershipService.Result ended =
                    membershipTransition.endForMembersOnlyTransition(teamId, guestUserIds);
            removedSupporters = ended.supporterUserIds();
            endedSupporterMemberships = ended.endedSupporterMemberships();
            // 1 件ずつの退出なら同期で行う後始末のうち、遅れて届くと再加入と取り違えるものは同じトランザクションで確定する:
            // チーム系チャンネルの参加行（旧在籍由来）。コミット後の再発行イベントは重ねて処理しない
            // サポーターと GUEST は区分ごとに 1,000 人単位で消す（区分をまとめると、サポーター 1,000 人＋GUEST で区切りが増え、
            // 在籍サポーターの人数ぶんの本数が 1,000 人までで一定にならない。AC-0159-106）
            int revokedChatMemberships = chatTransition.revokeTeamChannelMemberships(teamId, removedSupporters)
                    + chatTransition.revokeTeamChannelMemberships(teamId, guestUserIds);
            // role 側にはサポーターだけを渡す。在籍を終えた GUEST は GUEST の割当を持つ利用者そのものなので、role 側が GUEST の
            // 区分として別に掃除する（ここで混ぜると、サポーター 999 人＋在籍付き GUEST で権限グループ割当の削除の区切りが 1 つ増え、
            // 在籍サポーター数ぶんの本数が 1,000 人までで一定にならない。AC-0159-106）
            MembersOnlyTransitionRoleService.Result role =
                    roleTransition.cleanUpForMembersOnlyTransition(teamId, removedSupporters);
            removedGuests = role.removedGuestUserIds();
            // 在籍数は在籍の終了と GUEST の割当の削除の後に、既存の集計（recalculateMemberCounts）と同じ条件で再集計する
            //（チーム行は先頭で FOR UPDATE 済み。反映待ちの加入の AFTER_COMMIT 再集計とも同じ値に収束する）。
            // 公開範囲の書き換え（下の updateTeam）はまだなので、遷移先の公開範囲を明示して数える。チーム行の公開範囲で数えると
            // 変更前の公開範囲で在籍の無い元管理者まで数え、詳細・一覧と食い違う（PR-ALIC-BE。SQL の本数は同じ 1 本）
            teamRepository.setMemberCount(teamId, teamRepository.countLiveMembersAs(teamId, target.name()));
            int rejectedApplications = supporterTransition.rejectPendingApplications(teamId);
            int deactivatedLinks = sharedFileLinkService.deactivateLinksForTeam(teamId);
            int deactivatedSignageTokens = signageAccessTokenService.deactivateTokensForTeam(teamId);
            // 応答の removedSupporters は通知の宛先の数ではなく、実際に終えたサポーター在籍の数（匿名化済みの行も含む）
            transition = new TeamResponse.TeamVisibilityTransitionDto(endedSupporterMemberships, removedGuests.size(),
                    rejectedApplications, role.revokedSupporterInviteTokens());
            log.info("チームをメンバー限定へ変更: teamId={}, actor={}, supporters={}, guests={}, applications={}, "
                            + "supporterTokens={}, sharedLinks={}, signageTokens={}, chatMemberships={}", teamId, actorUserId,
                    removedSupporters.size(), removedGuests.size(), rejectedApplications,
                    role.revokedSupporterInviteTokens(), deactivatedLinks, deactivatedSignageTokens, revokedChatMemberships);
        } else if (changesVisibility && current == TeamEntity.Visibility.MEMBERS_AND_ABOVE) {
            // メンバー限定 → 公開側: 非公開の間は数えなかった在籍の無いロールだけの人（元管理者など）を、公開側の数え方へ戻す。
            // 公開範囲の書き換え（下の updateTeam）はまだなので遷移先の公開範囲を明示して数える（PR-ALIC-BE。チーム行は先頭で
            // FOR UPDATE 済み。非公開化の SQL の本数〔AC-0159-106〕は変わらない）
            teamRepository.setMemberCount(teamId, teamRepository.countLiveMembersAs(teamId, target.name()));
        }

        TeamResponse body = withFlushedVersion(teamId, teamService.updateTeam(teamId, req).getData());
        if (transition == null) {
            return ApiResponse.of(body);
        }
        // 外した人が 0 人でも必ず発行する（WebSocket の既存購読の再認可など、遷移そのものを契機にする後始末がある。F00 §20.5.5）
        eventPublisher.publishEvent(new TeamMembersOnlyTransitionedEvent(teamId, body.getSlug(),
                body.getBasicInfo() != null ? body.getBasicInfo().name() : null, actorUserId,
                removedSupporters, removedGuests));
        return ApiResponse.of(body.toBuilder().visibilityTransition(transition).build());
    }

    /**
     * 応答の {@code metadata.version} を更新後の版にする。{@link TeamService#updateTeam} は {@code save} の直後に応答を組み立てるため、
     * チーム行の UPDATE（楽観ロックの版の加算）がまだ flush されておらず、応答に更新前の版が入る。公開範囲を指定する PATCH は
     * 版を照合するので、応答の版で続けて更新できるよう、ここで flush して確定した版に差し替える（問い合わせは増えない。
     * UPDATE はコミット時に出るものを前倒しするだけで、Entity は永続化コンテキストから得る）。
     */
    private TeamResponse withFlushedVersion(Long teamId, TeamResponse body) {
        teamRepository.flush();
        Long version = teamRepository.findById(teamId).map(TeamEntity::getVersion).orElse(null);
        TeamResponse.TeamMetadataDto metadata = body.getMetadata();
        if (version == null || metadata == null || version.equals(metadata.version())) {
            return body;
        }
        return body.toBuilder().metadata(new TeamResponse.TeamMetadataDto(version, metadata.memberCount(),
                metadata.iconUrl(), metadata.bannerUrl(), metadata.mapEmbedUrl())).build();
    }

    private static boolean isTransitionToMembersOnly(TeamEntity.Visibility current, TeamEntity.Visibility target) {
        return target == TeamEntity.Visibility.MEMBERS_AND_ABOVE && current != TeamEntity.Visibility.MEMBERS_AND_ABOVE;
    }
}
