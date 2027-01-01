package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.ChatErrorCode;
import com.mannschaft.app.chat.dto.AddMemberRequest;
import com.mannschaft.app.chat.dto.ChangeRoleRequest;
import com.mannschaft.app.chat.dto.ChannelResponse;
import com.mannschaft.app.chat.dto.ChannelSettingsRequest;
import com.mannschaft.app.chat.dto.CreateChannelRequest;
import com.mannschaft.app.chat.dto.InviteToZimmerRequest;
import com.mannschaft.app.chat.dto.MemberResponse;
import com.mannschaft.app.chat.dto.UpdateChannelRequest;
import com.mannschaft.app.chat.dto.UpdateInquiryChannelRequest;
import com.mannschaft.app.chat.dto.UpdateMyChannelSettingsRequest;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.EnumInputParser;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * チャンネルの作成・管理とメンバー操作の認可を、トランザクションの外で済ませるファサード
 * （CMP-261105-1507。型は {@code AuthzTxFacadeRegistryArchTest} の登録表に従う）。
 *
 * <p>流れは「Controller → 本クラス（tx なし・{@link ChatChannelAccessGuard} で認可と存在秘匿）→
 * tx 本体（{@link ChatChannelService} / {@link ChatMemberService}・認可なし）」である。
 * 認可が読む他ドメイン（membership / role）の行を、チャットの書き込みトランザクションに巻き込まない
 * （CLAUDE.md DB 設計の原則 #5・番人 D-3T）。</p>
 *
 * <p>本クラスに {@code @Transactional} を付けてはならない。チャンネルの取得
 * （{@link ChatChannelService#findChannelOrThrow}）は chat ドメインだけを読む短い読み取りであり、
 * 不在なら認可の前に {@link ChatErrorCode#CHANNEL_NOT_FOUND} を返す（越境の拒否と同一応答）。</p>
 */
@Service
@RequiredArgsConstructor
public class ChatChannelFacade {

    private final ChatChannelService channelService;
    private final ChatMemberService memberService;
    private final ChatChannelAccessGuard channelAccessGuard;
    private final ChatGroupDmDerivedNameResolver derivedNameResolver;
    private final ChatChannelLifecycleAccess channelLifecycleAccess;
    private final ChatChannelWriteTransaction channelWriteTransaction;

    /** チャンネルを作成する。作成者の認可前に親の削除世代を固定する。 */
    public ChannelResponse createChannel(CreateChannelRequest request, Long userId) {
        ChannelType channelType = EnumInputParser.parse(ChannelType.class, request.getChannelType(), "channelType");
        var scope = new ChatChannelMutationScope(channelType, request.getTeamId(), request.getOrganizationId());
        long generation = channelLifecycleAccess.captureGeneration(scope);
        channelAccessGuard.requireChannelCreationScope(channelType, request.getTeamId(), request.getOrganizationId(),
                Boolean.TRUE.equals(request.getIsPrivate()), userId);
        if (!scope.hasValidParent()) {
            throw new BusinessException(ChatErrorCode.CHANNEL_ACCESS_DENIED);
        }
        channelLifecycleAccess.requireParentPresent(scope, ChatErrorCode.CHANNEL_NOT_FOUND);
        return channelWriteTransaction.executeCreation(scope, generation, ChatErrorCode.CHANNEL_NOT_FOUND,
                () -> channelService.createChannel(request, userId));
    }

    /**
     * 承諾型招待の発行（F04.12）の入口の存在秘匿。メンバー行で判定しない種別は行を根拠にせず、閲覧できない人には
     * 不在と同一の応答にする（CMP-261230-0000）。メンバーシップ管理種別と不在は素通しし、従来の招待の検証に任せる。
     * 招待の検証は chat の {@code @Transactional} の内側にあるため、他ドメインを読むこの判定は先にここで行う。
     */
    public void requireMembershipInviteEntry(Long channelId, Long userId) {
        channelService.findChannel(channelId)
                .filter(channel -> !channel.getChannelType().isMembershipGated())
                .filter(channel -> !channelAccessGuard.canViewChannel(channel, userId))
                .ifPresent(channel -> {
                    throw new BusinessException(ChatErrorCode.CHANNEL_NOT_FOUND, HttpStatus.NOT_FOUND);
                });
    }

    /**
     * チャンネル詳細を取得する。メンバーシップ管理種別ではチャンネルメンバーであることを要求する
     * （DM の相手・関係グラフの列挙を防ぐ）。
     */
    public ChannelResponse getChannel(Long channelId, Long userId) {
        channelAccessGuard.requireChannelMembership(channelService.findChannelOrThrow(channelId), userId);
        // 名前なし GROUP_DM の導出名は、参加者（auth）の表示名が要るため tx の外で付ける（CMP-261113-0110）
        return derivedNameResolver.withDerivedName(channelService.getChannel(channelId, userId), userId);
    }

    /** チャンネルを更新する（スコープ ADMIN 以上、DM / GROUP_DM はチャンネル OWNER）。 */
    public ChannelResponse updateChannel(Long channelId, UpdateChannelRequest request, Long userId) {
        ChatChannelMutationScope.Snapshot snapshot = authorizeChannelAdminWrite(channelId, userId);
        channelLifecycleAccess.requireParentPresent(snapshot, ChatErrorCode.CHANNEL_NOT_FOUND);
        return channelService.updateChannel(channelId, request, userId, snapshot.scope(), snapshot.generation());
    }

    /** チャンネルを削除する（論理削除。権限は更新と同じ）。 */
    public void deleteChannel(Long channelId, Long userId) {
        writeChannel(authorizeChannelAdminWrite(channelId, userId), () -> {
            channelService.deleteChannel(channelId, userId);
            return null;
        });
    }

    /** チャンネルをアーカイブする（権限は更新と同じ）。 */
    public ChannelResponse archiveChannel(Long channelId, Long userId) {
        return writeChannel(authorizeChannelAdminWrite(channelId, userId),
                () -> channelService.archiveChannel(channelId, userId));
    }

    /** チャンネルのアーカイブを解除する（権限は更新と同じ）。 */
    public ChannelResponse unarchiveChannel(Long channelId, Long userId) {
        return writeChannel(authorizeChannelAdminWrite(channelId, userId),
                () -> channelService.unarchiveChannel(channelId, userId));
    }

    /** DM をグループ DM に変換する（権限は更新と同じ。DM はチャンネル OWNER のみ）。 */
    public ChannelResponse convertToGroup(Long channelId, Long callerId) {
        channelAccessGuard.requireChannelAdminAccess(channelService.findChannelOrThrow(channelId), callerId);
        // 導出名に要る参加者の表示名は書き込み tx の前に引く。取得が失敗すれば変換せずに失敗する（CMP-261113-0110 AC-16）
        Map<Long, String> participantNames =
                derivedNameResolver.prefetchParticipantNames(channelId, callerId, List.of());
        return derivedNameResolver.withDerivedName(
                channelService.convertToGroup(channelId, callerId), callerId, participantNames);
    }

    /**
     * Kabine から Zimmer へ招待する。当事者（チャンネルメンバー）確認を、種別（DM か否か）の判定より先に行う
     * （種別の差で他人のチャンネルの実在が漏れないため）。
     */
    public ChannelResponse inviteToZimmer(Long channelId, Long callerId, InviteToZimmerRequest request) {
        channelAccessGuard.requireMembershipRowOrConceal(
                channelService.findChannelOrThrow(channelId), callerId, ChatErrorCode.CHANNEL_NOT_FOUND);
        // 導出名に要る参加者（Kabine のメンバー＋招待者）の表示名は書き込み tx の前に引く。取得が失敗すれば
        // Zimmer・メンバー・コピー履歴を 1 行も書かずに失敗する（CMP-261113-0110 AC-16）
        Map<Long, String> participantNames =
                derivedNameResolver.prefetchParticipantNames(channelId, callerId, request.getUserIds());
        return derivedNameResolver.withDerivedName(
                channelService.inviteToZimmer(channelId, callerId, request), callerId, participantNames);
    }

    /** F10.7: 問い合わせチャンネル設定を更新する（当該チームの ADMIN / DEPUTY_ADMIN、または SYSTEM_ADMIN）。 */
    public ChannelResponse updateInquiryChannel(Long channelId, UpdateInquiryChannelRequest request, Long userId) {
        ChatChannelEntity channel = channelService.findChannelOrThrow(channelId);
        ChatChannelMutationScope.Snapshot snapshot = channelLifecycleAccess.capture(channel);
        channelAccessGuard.requireInquiryChannelAdmin(channel, userId);
        return writeChannel(snapshot, () -> channelService.updateInquiryChannel(channelId, request, userId));
    }

    /** チャンネルにメンバーを追加する（チャンネルの OWNER / ADMIN のみ）。 */
    public List<MemberResponse> addMembers(Long channelId, Long operatorUserId, AddMemberRequest request) {
        ChatChannelMutationScope.Snapshot snapshot = authorizeChannelManagerWrite(channelId, operatorUserId);
        return writeUnreadChannel(snapshot, () -> memberService.addMembers(channelId, operatorUserId, request));
    }

    /**
     * チャンネルからメンバーを除外する。他人の除外はチャンネルの OWNER / ADMIN のみ、
     * 自分自身の退出は当該チャンネルのメンバーであることのみを要する（メンバー行で判定しない種別は、閲覧できなくなった
     * 後でも自分の行を消せる。CMP-261230-0000）。
     */
    public void removeMember(Long channelId, Long userId, Long operatorUserId) {
        ChatChannelEntity channel = channelService.findChannelOrThrow(channelId);
        ChatChannelMutationScope.Snapshot snapshot = channelLifecycleAccess.capture(channel);
        if (!operatorUserId.equals(userId)) {
            channelAccessGuard.requireChannelManagerRole(channel, operatorUserId, ChatErrorCode.CHANNEL_ACCESS_DENIED);
        } else if (channel.getChannelType().isMembershipGated()) {
            channelAccessGuard.requireMembershipRowOrConceal(channel, operatorUserId, ChatErrorCode.CHANNEL_NOT_FOUND);
        } else {
            channelAccessGuard.requireOwnRowForLeave(channel, operatorUserId);
        }
        writeChannel(snapshot, () -> {
            memberService.removeMember(channelId, userId, operatorUserId);
            return null;
        });
    }

    /**
     * チャンネルに自分で参加する。招待制（DM / GROUP_DM / 非公開）は不可、公開チャンネルはスコープの所属者に限る。
     * スコープ在籍の行ロックつき再確認は tx 本体が行う。
     */
    public MemberResponse joinChannel(Long channelId, Long userId) {
        ChatChannelEntity channel = channelService.findChannelOrThrow(channelId);
        ChatChannelMutationScope.Snapshot snapshot = channelLifecycleAccess.capture(channel);
        channelAccessGuard.requireSelfJoinable(channel, userId);
        return writeUnreadChannel(snapshot, () -> memberService.joinChannel(channelId, userId));
    }

    /** メンバーのロールを変更する（チャンネルの OWNER / ADMIN のみ。権限昇格の防止）。 */
    public MemberResponse changeRole(Long channelId, Long targetUserId, ChangeRoleRequest request,
                                     Long operatorUserId) {
        ChatChannelMutationScope.Snapshot snapshot = authorizeChannelManagerWrite(channelId, operatorUserId);
        return writeChannel(snapshot, () -> memberService.changeRole(channelId, targetUserId, request, operatorUserId));
    }

    /** 自分のメンバー行にあるチャンネル個人設定を更新する。 */
    public MemberResponse updateSettings(Long channelId, Long userId, ChannelSettingsRequest request) {
        return writeOwnMemberState(channelId, userId, () -> memberService.updateSettings(channelId, userId, request));
    }

    /** 自分のメンバー行にある通知・ピン留め・カテゴリの設定を更新する。 */
    public MemberResponse updateMySettings(Long channelId, Long userId, UpdateMyChannelSettingsRequest request) {
        return writeOwnMemberState(channelId, userId, () -> memberService.updateMySettings(channelId, userId, request));
    }

    /** 自分のメンバー行の未読件数をリセットする。 */
    public void markAsRead(Long channelId, Long userId) {
        writeOwnMemberState(channelId, userId, true, () -> {
            memberService.markAsRead(channelId, userId);
            return null;
        });
    }

    private <T> T writeOwnMemberState(Long channelId, Long userId, Supplier<T> write) {
        return writeOwnMemberState(channelId, userId, false, write);
    }

    private <T> T writeOwnMemberState(Long channelId, Long userId, boolean unread, Supplier<T> write) {
        var captured = channelService.findChannel(channelId).map(channelLifecycleAccess::capture);
        // チャンネルが見えない場合も、従来どおり本人のメンバー行が無ければ同じ応答を返す。
        channelAccessGuard.requireOwnMemberForWrite(channelId, userId);
        ChatChannelMutationScope.Snapshot snapshot = captured.orElseThrow(
                () -> new BusinessException(ChatErrorCode.MEMBER_NOT_FOUND));
        channelLifecycleAccess.requireParentPresent(snapshot, ChatErrorCode.MEMBER_NOT_FOUND);
        return unread ? channelWriteTransaction.executeUnread(snapshot, ChatErrorCode.MEMBER_NOT_FOUND, write)
                : channelWriteTransaction.execute(snapshot, ChatErrorCode.MEMBER_NOT_FOUND, write);
    }

    private ChatChannelMutationScope.Snapshot authorizeChannelAdminWrite(Long channelId, Long userId) {
        ChatChannelEntity channel = channelService.findChannelOrThrow(channelId);
        ChatChannelMutationScope.Snapshot snapshot = channelLifecycleAccess.capture(channel);
        channelAccessGuard.requireChannelAdminAccess(channel, userId);
        return snapshot;
    }

    private ChatChannelMutationScope.Snapshot authorizeChannelManagerWrite(Long channelId, Long operatorUserId) {
        ChatChannelEntity channel = channelService.findChannelOrThrow(channelId);
        ChatChannelMutationScope.Snapshot snapshot = channelLifecycleAccess.capture(channel);
        channelAccessGuard.requireChannelManagerRole(channel, operatorUserId, ChatErrorCode.CHANNEL_ACCESS_DENIED);
        return snapshot;
    }

    private <T> T writeUnreadChannel(ChatChannelMutationScope.Snapshot snapshot, Supplier<T> write) {
        channelLifecycleAccess.requireParentPresent(snapshot, ChatErrorCode.CHANNEL_NOT_FOUND);
        return channelWriteTransaction.executeUnread(snapshot, ChatErrorCode.CHANNEL_NOT_FOUND, write);
    }

    private <T> T writeChannel(ChatChannelMutationScope.Snapshot snapshot, Supplier<T> write) {
        channelLifecycleAccess.requireParentPresent(snapshot, ChatErrorCode.CHANNEL_NOT_FOUND);
        return channelWriteTransaction.execute(snapshot, ChatErrorCode.CHANNEL_NOT_FOUND, write);
    }
}
