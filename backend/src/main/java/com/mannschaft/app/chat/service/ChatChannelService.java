package com.mannschaft.app.chat.service;

import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import org.springframework.beans.factory.annotation.Autowired;

import com.mannschaft.app.auth.DmReceiveFrom;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.chat.ChannelMemberRole;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.ChatErrorCode;
import com.mannschaft.app.chat.ChatMapper;
import com.mannschaft.app.chat.dto.ChannelResponse;
import com.mannschaft.app.chat.dto.CreateChannelRequest;
import com.mannschaft.app.chat.dto.InviteToZimmerRequest;
import com.mannschaft.app.chat.dto.UpdateChannelRequest;
import com.mannschaft.app.chat.dto.UpdateInquiryChannelRequest;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.entity.ChatMessageAttachmentEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.repository.ChatMessageAttachmentRepository;
import com.mannschaft.app.chat.repository.ChatMessageRepository;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.storage.S3ObjectDeleteEvent;
import com.mannschaft.app.dashboard.FolderItemType;
import com.mannschaft.app.dashboard.repository.ChatContactFolderItemRepository;
import com.mannschaft.app.role.repository.UserRoleRepository;
import com.mannschaft.app.user.repository.UserBlockRepository;
import com.mannschaft.app.chat.event.InquiryChannelChangedEvent;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.service.MembershipService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * チャットチャンネルサービス。チャンネルのCRUD・アーカイブを担当する。
 *
 * <p><b>認可の置き場所（CMP-261105-1507）</b>: チャンネル ID を指定する操作（詳細・更新・削除・アーカイブ・
 * グループ変換・Zimmer 招待・問い合わせ設定）の認可と存在秘匿は、tx を持たない {@link ChatChannelFacade} が
 * {@link ChatChannelAccessGuard} で済ませてから本クラスを呼ぶ。本クラスのそれらのメソッドは認可を持たない tx 本体であり、
 * Controller から直接呼んではならない（番人 {@code AuthzTxFacadeRegistryArchTest}）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ChatChannelService {

    /** D-3/D-5の凍結キーに含まれる既存コンストラクタ署名を維持する（TeamServiceと同じ限定注入）。 */
    @Autowired
    private ScopeLifecycleLockService scopeLifecycleLockService;

    private final ChatChannelRepository channelRepository;
    private final ChatChannelMemberRepository memberRepository;
    private final ChatMessageRepository messageRepository;
    private final ChatMessageAttachmentRepository attachmentRepository;
    private final ChatMapper chatMapper;
    private final UserRepository userRepository;
    private final ChatChannelEventPublisher eventPublisher;
    private final ApplicationEventPublisher applicationEventPublisher;
    private final DomainEventPublisher domainEventPublisher;
    /**
     * 未使用（CMP-261105-1507 で認可を {@link ChatChannelFacade} へ移した）。ただしコンストラクタの引数並びが凍結ストア
     * （D-3 / D-5）の照合キーに含まれており、ここで外すと既存の越境依存が新規違反として再計上されるため残している。
     * 凍結ストアの棚卸し（別任務）で、ストアの該当行と一緒に外すこと。
     */
    @SuppressWarnings("unused")
    private final AccessControlService accessControlService;
    private final UserBlockRepository userBlockRepository;
    private final UserRoleRepository userRoleRepository;
    private final ChatContactFolderItemRepository chatContactFolderItemRepository;
    private final ChatChannelAccessGuard channelAccessGuard;
    private final ChatAttachmentService chatAttachmentService;
    private final MembershipService membershipService;

    /** 参加・既読の境界はチャンネル現在行のロック下で確定する。 */
    public Long initialUnreadBoundary(Long channelId) {
        if (!memberRepository.isUnreadCutoverActive()) return null;
        Long sequence = channelRepository.lockUnreadSequence(channelId);
        if (sequence == null) throw new BusinessException(ChatErrorCode.CHANNEL_NOT_FOUND);
        return sequence;
    }

    /**
     * ユーザーが参加しているチャンネル一覧を取得する。
     *
     * <p>各チャンネルに per-user 拡張（memberCount / viewer / dmPartner）を付与する。
     * N+1 を避けるため、メンバー行・メンバー数・DM 相手はいずれもチャンネル数に依存しない
     * 一括クエリで取得する（AC-B7）。</p>
     *
     * <p>CMP-261124-0159（AC-0159-21 (a)）: メンバー行から直接引いたチャンネルのうち、所属チームが非公開チームで
     * 閲覧者が正式メンバー以上でないチーム系チャンネルは出さない（チーム ID をまとめて共通の門で 1 回だけ判定する）。</p>
     *
     * @param userId ユーザーID
     * @return チャンネルレスポンスリスト
     */
    @com.mannschaft.app.config.ReadFromPrimary
    @Transactional(readOnly = true)
    public List<ChannelResponse> listMyChannels(Long userId) {
        List<ChatChannelEntity> channels = channelAccessGuard.filterContentReadable(
                channelRepository.findByMemberUserId(userId), userId);
        if (channels.isEmpty()) {
            return List.of();
        }
        List<Long> channelIds = channels.stream().map(ChatChannelEntity::getId).toList();

        // viewer: 呼出ユーザー自身のメンバー行を一括取得（1 クエリ）
        Map<Long, ChatChannelMemberEntity> myMemberByChannel = memberRepository.findByUserId(userId).stream()
                .filter(m -> m.getChannelId() != null)
                .collect(Collectors.toMap(ChatChannelMemberEntity::getChannelId, m -> m, (a, b) -> a));

        Map<Long, Integer> unreadCounts = memberRepository.effectiveUnreadCounts(
                myMemberByChannel.values().stream().filter(m -> channelIds.contains(m.getChannelId())).toList());

        // memberCount: 一括集計（1 クエリ）
        Map<Long, Integer> memberCountByChannel = new HashMap<>();
        for (ChatChannelMemberRepository.ChannelMemberCount row
                : memberRepository.countGroupedByChannelIds(channelIds)) {
            memberCountByChannel.put(row.getChannelId(), (int) row.getMemberCount());
        }

        // dmPartner: DM チャンネルのみ、相手メンバー＋相手ユーザーを一括取得
        Map<Long, ChannelResponse.DmPartnerDto> dmPartnerByChannel = resolveDmPartners(channels, userId);

        return channels.stream()
                .map(ch -> enrichChannel(ch,
                        myMemberByChannel.get(ch.getId()),
                        memberCountByChannel.get(ch.getId()),
                        dmPartnerByChannel.get(ch.getId()),
                        myMemberByChannel.containsKey(ch.getId())
                                ? unreadCounts.getOrDefault(myMemberByChannel.get(ch.getId()).getId(), 0) : null))
                .toList();
    }

    /**
     * チャンネル詳細を取得する。per-user 拡張（memberCount / viewer / dmPartner）を付与する。
     *
     * <p><b>認可</b>: 本メソッドは認可を持たない tx 本体である。メンバーシップ管理種別でチャンネルメンバーで
     * あることの確認（DM の相手・関係グラフの列挙防止）は {@link ChatChannelFacade#getChannel} が
     * トランザクションの外で済ませる（CMP-261105-1507）。</p>
     *
     * @param channelId チャンネルID
     * @param userId    呼出ユーザーID
     * @return チャンネルレスポンス
     */
    @com.mannschaft.app.config.ReadFromPrimary
    @Transactional(readOnly = true)
    public ChannelResponse getChannel(Long channelId, Long userId) {
        ChatChannelEntity entity = findChannelOrThrow(channelId);

        ChatChannelMemberEntity myMember =
                memberRepository.findByChannelIdAndUserId(channelId, userId).orElse(null);
        int memberCount = (int) memberRepository.countByChannelId(channelId);

        ChannelResponse.DmPartnerDto dmPartner = null;
        if (entity.getChannelType() == ChannelType.DM) {
            dmPartner = memberRepository.findByChannelIdAndUserIdNot(channelId, userId).stream()
                    .findFirst()
                    .map(pm -> toDmPartner(pm, userRepository.findById(pm.getUserId()).orElse(null)))
                    .orElse(null);
        }

        return enrichChannel(entity, myMember, memberCount, dmPartner, effectiveUnreadCount(myMember));
    }

    /**
     * DM チャンネル群の「呼出ユーザー以外の相手」を一括解決する。
     * メンバー行とユーザーをそれぞれ 1 クエリで取得し、N+1 を避ける。
     */
    private Map<Long, ChannelResponse.DmPartnerDto> resolveDmPartners(
            List<ChatChannelEntity> channels, Long callerId) {
        List<Long> dmChannelIds = channels.stream()
                .filter(c -> c.getChannelType() == ChannelType.DM)
                .map(ChatChannelEntity::getId)
                .toList();
        if (dmChannelIds.isEmpty()) {
            return Map.of();
        }

        List<ChatChannelMemberEntity> partnerMembers =
                memberRepository.findByChannelIdInAndUserIdNot(dmChannelIds, callerId);
        List<Long> partnerUserIds = partnerMembers.stream()
                .map(ChatChannelMemberEntity::getUserId)
                .distinct()
                .toList();
        Map<Long, UserEntity> userById = userRepository.findAllById(partnerUserIds).stream()
                .collect(Collectors.toMap(UserEntity::getId, u -> u, (a, b) -> a));

        Map<Long, ChannelResponse.DmPartnerDto> result = new HashMap<>();
        for (ChatChannelMemberEntity pm : partnerMembers) {
            // DM は 2 名構成のため、チャンネルごとに先頭の相手を採用する
            result.putIfAbsent(pm.getChannelId(), toDmPartner(pm, userById.get(pm.getUserId())));
        }
        return result;
    }

    /**
     * ベース変換（{@link ChatMapper#toChannelResponse}）に per-user 拡張を付与する。
     */
    private ChannelResponse enrichChannel(ChatChannelEntity entity,
                                          ChatChannelMemberEntity myMember,
                                          Integer memberCount,
                                          ChannelResponse.DmPartnerDto dmPartner, Integer unreadCount) {
        ChannelResponse base = chatMapper.toChannelResponse(entity);
        if (base == null) {
            return null;
        }
        return base.toBuilder()
                .memberCount(memberCount)
                .viewer(buildViewer(myMember, unreadCount))
                .dmPartner(dmPartner)
                .build();
    }

    /**
     * 作成系（会話開始・Zimmer 招待・グループ変換）の応答に、一覧・詳細と同じ memberCount / viewer を付与する
     * （CMP-261113-0110）。chat ドメインの表だけを読む。DM 相手（dmPartner）と GROUP_DM の導出名（derivedName）は
     * ユーザー（auth ドメイン）の表示名が要るため、トランザクションの外で {@link ChatGroupDmDerivedNameResolver} 等が付ける。
     */
    private ChannelResponse enrichCreated(ChatChannelEntity entity, Long callerId) {
        Long channelId = entity.getId();
        ChatChannelMemberEntity myMember =
                memberRepository.findByChannelIdAndUserId(channelId, callerId).orElse(null);
        int memberCount = (int) memberRepository.countByChannelId(channelId);
        return enrichChannel(entity, myMember, memberCount, null, effectiveUnreadCount(myMember));
    }

    /**
     * 呼出ユーザーのメンバー行から viewer 状態を構築する。非メンバー（null）の場合は null。
     */
    private Integer effectiveUnreadCount(ChatChannelMemberEntity member) {
        return member == null ? null : memberRepository.effectiveUnreadCounts(List.of(member))
                .getOrDefault(member.getId(), 0);
    }

    private ChannelResponse.ViewerStateDto buildViewer(ChatChannelMemberEntity member, Integer unreadCount) {
        if (member == null) {
            return null;
        }
        return new ChannelResponse.ViewerStateDto(
                unreadCount,
                member.getIsMuted(),
                member.getIsPinned(),
                member.getCategory(),
                member.getRole() != null ? member.getRole().name() : null);
    }

    /**
     * 相手メンバー行と相手ユーザーから DmPartnerDto を構築する。
     * 表示名は {@code getDisplayName()}（null の場合は "ユーザー" にフォールバック）。
     */
    private ChannelResponse.DmPartnerDto toDmPartner(ChatChannelMemberEntity partnerMember, UserEntity user) {
        String displayName = (user != null && user.getDisplayName() != null) ? user.getDisplayName() : "ユーザー";
        String avatarUrl = user != null ? user.getAvatarUrl() : null;
        return new ChannelResponse.DmPartnerDto(partnerMember.getUserId(), displayName, avatarUrl);
    }

    /**
     * チャンネルを作成する。
     *
     * @param request   作成リクエスト
     * @param createdBy 作成者ユーザーID
     * @return 作成されたチャンネルレスポンス
     */
    // TODO: chatドメインがauthドメイン（UserRepository）・userドメイン（UserBlockRepository）・roleドメイン（UserRoleRepository）・dashboardドメイン（ChatContactFolderItemRepository）をまたいでいる。将来はそれぞれのQueryService/Eventで分離予定。Phase1-E: 2026-05-09
    @Transactional
    ChannelResponse createChannel(CreateChannelRequest request, Long createdBy) {
        ChannelType channelType = EnumInputParser.parse(ChannelType.class, request.getChannelType(), "channelType");
        boolean isPrivate = Boolean.TRUE.equals(request.getIsPrivate());

        // 作成者の認可と親スコープの共通ロックは ChatChannelFacade の呼出経路で済ませる。

        // CMP-261124-0159: 在籍で作成を認める種別（公開・自己参加型のスコープ連動チャンネル）は、作成者も指定メンバーと同じ集合で
        // 在籍行をロックして再確認する（作成者を集合に入れ、除外対象の作成者を null にして渡す）
        boolean creatorByMembership = channelType.isScopeChannel() && !isPrivate && channelType.isSelfJoinableScopeChannel();
        List<Long> membershipChecked = new java.util.ArrayList<>();
        if (request.getMemberUserIds() != null) {
            membershipChecked.addAll(request.getMemberUserIds());
        }
        if (creatorByMembership) {
            membershipChecked.add(createdBy);
        }
        requireScopeMembershipForRequestedMembers(channelType, request.getTeamId(), request.getOrganizationId(),
                membershipChecked, creatorByMembership ? null : createdBy);

        validateChannelNameUniqueness(request, channelType);

        // DMチャンネル作成時: ブロック・DM受信制限チェック
        if (channelType == ChannelType.DM) {
            validateDmCreation(request, createdBy);
        }

        ChatChannelEntity channel = ChatChannelEntity.builder()
                .channelType(channelType)
                .teamId(request.getTeamId())
                .organizationId(request.getOrganizationId())
                .name(request.getName())
                .description(request.getDescription())
                .iconKey(request.getIconKey())
                .isPrivate(isPrivate)
                .createdBy(createdBy)
                .build();

        ChatChannelEntity saved = channelRepository.save(channel);
        Long savedUnreadBoundary = memberRepository.isUnreadCutoverActive() ? 0L : null;

        // 作成者をOWNERとして追加
        ChatChannelMemberEntity ownerMember = ChatChannelMemberEntity.builder()
                .channelId(saved.getId())
                .lastReadSequence(savedUnreadBoundary)
                .userId(createdBy)
                .role(ChannelMemberRole.OWNER)
                .build();
        memberRepository.save(ownerMember);

        // 追加メンバーを登録
        if (request.getMemberUserIds() != null) {
            for (Long userId : request.getMemberUserIds()) {
                if (!userId.equals(createdBy)) {
                    ChatChannelMemberEntity member = ChatChannelMemberEntity.builder()
                            .channelId(saved.getId())
                .lastReadSequence(savedUnreadBoundary)
                            .userId(userId)
                            .role(ChannelMemberRole.MEMBER)
                            .build();
                    memberRepository.save(member);
                }
            }
        }

        log.info("チャンネル作成完了: channelId={}, type={}, createdBy={}", saved.getId(), channelType, createdBy);
        return enrichCreated(saved, createdBy);
    }

    /**
     * スコープ連動チャネルへ追加する利用者（と、在籍で作成を認める種別の作成者）が、同じスコープに在籍していることを、
     * 離脱と同じ在籍行のロックの下で確認する。
     *
     * <p>CMP-261124-0159: 作成者も在籍行をロックして再確認する（在籍で作れる公開・自己参加型のチャンネルのみ。管理者に限る作成は
     * 権限ロールで判定するので対象外）。在籍の確認の後に非公開化・退会が先にコミットすると、終了した在籍に基づく OWNER 行を
     * 作れてしまう（非公開化は参加行を退出と同じトランザクションで消すため、後から作られた行は残る）。ロックは作成者と
     * 指定メンバーを 1 つの集合にまとめ（作成者を確認する場合は呼び出し側が集合に入れ、除外対象の {@code createdBy} を null にする）、
     * 重複を除いて利用者 ID の昇順で取る（互いを指定した同時作成でも循環待ちを作らない）。チーム系では在籍行より先にチーム行を
     * {@code FOR SHARE} で取る（非公開化との循環待ちを作らない）。</p>
     */
    private void requireScopeMembershipForRequestedMembers(ChannelType channelType, Long teamId,
                                                            Long organizationId, List<Long> userIds, Long createdBy) {
        if (userIds == null || userIds.isEmpty()) {
            return;
        }
        ScopeType scopeType;
        Long scopeId;
        if (channelType == ChannelType.TEAM_PUBLIC || channelType == ChannelType.TEAM_PRIVATE) {
            scopeType = ScopeType.TEAM;
            scopeId = teamId;
        } else if (channelType == ChannelType.ORG_PUBLIC || channelType == ChannelType.ORG_PRIVATE) {
            scopeType = ScopeType.ORGANIZATION;
            scopeId = organizationId;
        } else {
            return;
        }
        java.util.SortedSet<Long> toLock = new java.util.TreeSet<>();
        userIds.stream().filter(id -> id != null && !id.equals(createdBy)).forEach(toLock::add);
        if (scopeType == ScopeType.TEAM && !toLock.isEmpty()) {
            // 在籍行より先にチーム行を FOR SHARE で取り、非公開化（チーム行 FOR UPDATE → 在籍行）と直列化する
            membershipService.lockTeamRowBeforeMembershipCheck(scopeId);
        }
        for (Long userId : toLock) {
            requireActiveMembershipForUpdate(userId, scopeType, scopeId);
        }
    }

    /** 離脱処理と同じ membership 行をロックして、作成時の追加と離脱の競合を直列化する。 */
    private void requireActiveMembershipForUpdate(Long userId, ScopeType scopeType, Long scopeId) {
        if (!membershipService.isActiveMemberForUpdate(userId, scopeType, scopeId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * チャンネルを更新する。
     *
     * @param channelId チャンネルID
     * @param request   更新リクエスト
     * @param userId    操作ユーザーID（監査ログ等に使う。認可は ChatChannelFacade で済んでいる）
     * @return 更新されたチャンネルレスポンス
     */
    @Transactional
    public ChannelResponse updateChannel(Long channelId, UpdateChannelRequest request, Long userId,
            ChatChannelMutationScope expectedScope, long expectedGeneration) {
        if (!expectedScope.hasValidParent()) {
            throw new BusinessException(ChatErrorCode.CHANNEL_NOT_FOUND);
        }
        if (expectedScope.lifecycleKind() != null) {
            scopeLifecycleLockService.lockAndCheckGeneration(expectedScope.lifecycleKind(), expectedScope.lifecycleId(),
                    expectedGeneration, ChatErrorCode.CHANNEL_NOT_FOUND);
        }
        ChatChannelEntity channel = findChannelOrThrow(channelId);
        if (!expectedScope.matches(channel)) {
            throw new BusinessException(ChatErrorCode.CHANNEL_NOT_FOUND);
        }
        validateNotArchived(channel);
        boolean iconChanged = request.getIconKey() != null && !request.getIconKey().equals(channel.getIconKey());

        String previousIconKey = channel.getIconKey();
        channel.updateInfo(
                request.getName() != null ? request.getName() : channel.getName(),
                request.getDescription() != null ? request.getDescription() : channel.getDescription(),
                request.getIconKey() != null ? request.getIconKey() : channel.getIconKey()
        );

        ChatChannelEntity saved = channelRepository.save(channel);
        if (iconChanged) {
            chatAttachmentService.claimChannelIcon(saved, userId, request.getIconKey());
            if (previousIconKey != null && !previousIconKey.isBlank()) {
                chatAttachmentService.releaseChannelIcon(saved, previousIconKey);
                domainEventPublisher.publish(new S3ObjectDeleteEvent(previousIconKey));
            }
        }
        log.info("チャンネル更新完了: channelId={}", channelId);
        return chatMapper.toChannelResponse(saved);
    }

    /**
     * チャンネルを削除する（論理削除）。
     *
     * @param channelId チャンネルID
     * @param userId    操作ユーザーID（監査ログ等に使う。認可は ChatChannelFacade で済んでいる）
     */
    @Transactional
    public void deleteChannel(Long channelId, Long userId) {
        ChatChannelEntity channel = findChannelOrThrow(channelId);
        if (channel.getIconKey() != null && !channel.getIconKey().isBlank()) {
            chatAttachmentService.releaseChannelIcon(channel, channel.getIconKey());
            domainEventPublisher.publish(new S3ObjectDeleteEvent(channel.getIconKey()));
        }
        List<ChatMessageEntity> messages = messageRepository.findByChannelIdOrderByCreatedAtAscIdAsc(channelId);
        if (!messages.isEmpty()) {
            List<Long> messageIds = messages.stream().map(ChatMessageEntity::getId).toList();
            Map<Long, List<ChatMessageAttachmentEntity>> attachmentsByMessage =
                    attachmentRepository.findByMessageIdInOrderByIdAsc(messageIds).stream()
                            .collect(Collectors.groupingBy(ChatMessageAttachmentEntity::getMessageId));
            for (ChatMessageEntity message : messages) {
                for (ChatMessageAttachmentEntity attachment : attachmentsByMessage.getOrDefault(message.getId(), List.of())) {
                    chatAttachmentService.releaseMessageAttachment(attachment);
                    if (attachment.getFileKey() != null && !attachment.getFileKey().isBlank()) {
                        domainEventPublisher.publish(new S3ObjectDeleteEvent(attachment.getFileKey()));
                    }
                }
            }
        }
        channel.softDelete();
        channelRepository.save(channel);
        log.info("チャンネル削除完了: channelId={}, operatorUserId={}", channelId, userId);
        // F04.2.1 §3.10.1: 削除されたチャンネルを開いている全メンバーにタブ自動クローズを通知
        eventPublisher.publishChannelDeleted(channelId);
    }

    /**
     * チャンネルをアーカイブする。
     *
     * @param channelId チャンネルID
     * @param userId    操作ユーザーID（監査ログ等に使う。認可は ChatChannelFacade で済んでいる）
     * @return アーカイブされたチャンネルレスポンス
     */
    @Transactional
    public ChannelResponse archiveChannel(Long channelId, Long userId) {
        ChatChannelEntity channel = findChannelOrThrow(channelId);
        channel.archive();
        ChatChannelEntity saved = channelRepository.save(channel);
        log.info("チャンネルアーカイブ完了: channelId={}, operatorUserId={}", channelId, userId);
        // F04.2.1 §3.10.1: アーカイブされたチャンネルを開いている全メンバーに入力欄無効化を通知
        eventPublisher.publishChannelArchived(channelId);
        return chatMapper.toChannelResponse(saved);
    }

    /**
     * チャンネルのアーカイブを解除する。
     * F04.2.1 §3.10.1: 解除後に全メンバーへ CHANNEL_UNARCHIVED イベントを配信し、フロントエンドのタブを復元する。
     *
     * @param channelId チャンネルID
     * @param userId    操作ユーザーID（監査ログ等に使う。認可は ChatChannelFacade で済んでいる）
     * @return 更新されたチャンネルレスポンス
     */
    @Transactional
    public ChannelResponse unarchiveChannel(Long channelId, Long userId) {
        ChatChannelEntity channel = findChannelOrThrow(channelId);
        if (!Boolean.TRUE.equals(channel.getIsArchived())) {
            throw new BusinessException(ChatErrorCode.CHANNEL_NOT_ARCHIVED);
        }
        channel.unarchive();
        ChatChannelEntity saved = channelRepository.save(channel);
        log.info("チャンネルアーカイブ解除完了: channelId={}, operatorUserId={}", channelId, userId);
        // F04.2.1 §3.10.1: 解除を全メンバーに通知（フロントエンドが自動タブクローズを解除）
        eventPublisher.publishChannelUnarchived(channelId);
        return chatMapper.toChannelResponse(saved);
    }

    /**
     * 会話を開始する。参加者数に応じて Kabine（DM）/ Zimmer（GROUP_DM）を自動振り分け。
     * <ul>
     *   <li>userIds.size == 1 → Kabine: 既存 DM があれば返却（200）、なければ新規作成（201）</li>
     *   <li>userIds.size >= 2 → Zimmer: 常に新規 GROUP_DM を作成（201）</li>
     * </ul>
     *
     * @param callerId 会話開始者のユーザーID
     * @param userIds  会話相手のユーザーIDリスト（1〜9名、自分自身を含まない）
     * @return 会話チャンネルレスポンスと新規作成フラグ
     */
    // TODO: chatドメインがauthドメイン（UserRepository）・userドメイン（UserBlockRepository）・roleドメイン（UserRoleRepository）・dashboardドメイン（ChatContactFolderItemRepository）をまたいでいる。将来はそれぞれのQueryService/Eventで分離予定。Phase1-E: 2026-05-09
    @Transactional
    public ConversationResult startConversation(Long callerId, List<Long> userIds) {
        // 自分自身が含まれていないか検証
        if (userIds.contains(callerId)) {
            throw new BusinessException(ChatErrorCode.CHANNEL_SELF_DM);
        }

        // 相手全員が呼出ユーザーからの DM を受け取れることを、チャンネル作成の副作用より前に保証する。
        // 参加人数（Kabine / Zimmer）によって相手の受信設定が無視される非対称を作らない。
        for (Long partnerId : userIds) {
            requireDmDeliverable(callerId, partnerId);
        }

        if (userIds.size() == 1) {
            return startKabine(callerId, userIds.get(0));
        } else {
            return startZimmer(callerId, userIds);
        }
    }

    /**
     * Kabine（1対1 DM）を開始する。既存があれば返却、なければ新規作成。
     */
    private ConversationResult startKabine(Long callerId, Long partnerId) {
        // 相手の受信可否は startConversation の入口で保証済み。

        // 既存 DM を検索
        return channelRepository.findExistingDm(callerId, partnerId)
                .map(existing -> new ConversationResult(enrichCreated(existing, callerId), false))
                .orElseGet(() -> {
                    // 新規 DM 作成
                    ChatChannelEntity channel = ChatChannelEntity.builder()
                            .channelType(ChannelType.DM)
                            .createdBy(callerId)
                            .build();
                    ChatChannelEntity saved = channelRepository.save(channel);
                    Long savedUnreadBoundary = memberRepository.isUnreadCutoverActive() ? 0L : null;
                    memberRepository.save(ChatChannelMemberEntity.builder()
                            .channelId(saved.getId()).lastReadSequence(savedUnreadBoundary).userId(callerId).role(ChannelMemberRole.OWNER).build());
                    memberRepository.save(ChatChannelMemberEntity.builder()
                            .channelId(saved.getId()).lastReadSequence(savedUnreadBoundary).userId(partnerId).role(ChannelMemberRole.MEMBER).build());
                    log.info("Kabine作成: channelId={}, callerId={}, partnerId={}", saved.getId(), callerId, partnerId);
                    return new ConversationResult(enrichCreated(saved, callerId), true);
                });
    }

    /**
     * Zimmer（グループDM）を開始する。常に新規作成。
     */
    private ConversationResult startZimmer(Long callerId, List<Long> partnerIds) {
        // 全参加者の受信可否は startConversation の入口で保証済み。

        ChatChannelEntity channel = ChatChannelEntity.builder()
                .channelType(ChannelType.GROUP_DM)
                .createdBy(callerId)
                .build();
        ChatChannelEntity saved = channelRepository.save(channel);
        Long savedUnreadBoundary = memberRepository.isUnreadCutoverActive() ? 0L : null;

        // 作成者をOWNERとして追加
        memberRepository.save(ChatChannelMemberEntity.builder()
                .channelId(saved.getId()).lastReadSequence(savedUnreadBoundary).userId(callerId).role(ChannelMemberRole.OWNER).build());

        // 参加者をMEMBERとして追加
        for (Long partnerId : partnerIds) {
            memberRepository.save(ChatChannelMemberEntity.builder()
                    .channelId(saved.getId()).lastReadSequence(savedUnreadBoundary).userId(partnerId).role(ChannelMemberRole.MEMBER).build());
        }

        log.info("Zimmer作成: channelId={}, callerId={}, members={}", saved.getId(), callerId, partnerIds.size() + 1);
        return new ConversationResult(enrichCreated(saved, callerId), true);
    }

    /**
     * 会話開始結果。チャンネルレスポンスと新規作成フラグを保持する。
     */
    public record ConversationResult(ChannelResponse channel, boolean created) {}

    /**
     * KabineからZimmerへの招待。既存のKabine（DM）を維持したまま新しいZimmer（GROUP_DM）を作成する。
     * <ol>
     *   <li>channelId は ChannelType.DM のチャンネルであること</li>
     *   <li>callerId はそのKabineのメンバーであること</li>
     *   <li>Kabineの既存メンバー全員 + inviteeIds で新Zimmerを作成</li>
     *   <li>shareHistory=true の場合、Kabineのトップレベルメッセージを転送コピー</li>
     * </ol>
     *
     * @param channelId Kabine（DM）のチャンネルID
     * @param callerId  招待操作を行うユーザーID
     * @param request   招待リクエスト
     * @return 新しく作成されたZimmerのチャンネルレスポンス
     */
    // TODO: chatドメインがauthドメイン（UserRepository）・userドメイン（UserBlockRepository）・roleドメイン（UserRoleRepository）・dashboardドメイン（ChatContactFolderItemRepository）をまたいでいる。将来はそれぞれのQueryService/Eventで分離予定。Phase1-E: 2026-05-09
    @Transactional
    public ChannelResponse inviteToZimmer(Long channelId, Long callerId, InviteToZimmerRequest request) {
        // 当事者（チャンネルメンバー）確認は種別判定より先に ChatChannelFacade#inviteToZimmer が済ませる
        // （種別の差で他人のチャンネルの実在が漏れないため・CMP-261105-1507）。
        ChatChannelEntity kabine = findChannelOrThrow(channelId);

        if (kabine.getChannelType() != ChannelType.DM) {
            throw new BusinessException(ChatErrorCode.CHANNEL_NOT_DM);
        }

        // 新しいZimmer（GROUP_DM）を作成
        ChatChannelEntity zimmer = ChatChannelEntity.builder()
                .channelType(ChannelType.GROUP_DM)
                .createdBy(callerId)
                .build();
        ChatChannelEntity savedZimmer = channelRepository.save(zimmer);
        Long savedZimmerUnreadBoundary = memberRepository.isUnreadCutoverActive() ? 0L : null;

        // Kabineの既存メンバーを移行（callerIdはOWNER、他はMEMBER）
        List<ChatChannelMemberEntity> kabineMembers =
                memberRepository.findByChannelIdOrderByJoinedAtAsc(channelId);
        for (ChatChannelMemberEntity m : kabineMembers) {
            ChannelMemberRole role = m.getUserId().equals(callerId)
                    ? ChannelMemberRole.OWNER : ChannelMemberRole.MEMBER;
            memberRepository.save(ChatChannelMemberEntity.builder()
                    .channelId(savedZimmer.getId())
                    .lastReadSequence(savedZimmerUnreadBoundary)
                    .userId(m.getUserId())
                    .role(role)
                    .build());
        }

        // 新たに招待するメンバーを追加（ブロックチェック込み）
        for (Long inviteeId : request.getUserIds()) {
            // 招待対象のブロック設定・DM 受信範囲設定を、会話開始（Kabine/Zimmer）と同一の判定で保証する。
            requireDmDeliverable(callerId, inviteeId);
            if (!memberRepository.existsByChannelIdAndUserId(savedZimmer.getId(), inviteeId)) {
                memberRepository.save(ChatChannelMemberEntity.builder()
                        .channelId(savedZimmer.getId())
                        .lastReadSequence(savedZimmerUnreadBoundary)
                        .userId(inviteeId)
                        .role(ChannelMemberRole.MEMBER)
                        .build());
            }
        }

        // 履歴共有: Kabineのトップレベルメッセージを転送コピー
        if (request.isShareHistory()) {
            List<ChatMessageEntity> history =
                    messageRepository.findByChannelIdOrderByCreatedAtAscIdAsc(channelId);
            List<ChatMessageEntity> copies = history.stream()
                    .filter(original -> original.getParentId() == null)
                    .<ChatMessageEntity>map(original -> ChatMessageEntity.builder()
                            .channelId(savedZimmer.getId())
                            .senderId(original.getSenderId())
                            .body(original.getBody())
                            .forwardedFromId(original.getId())
                            .build())
                    .toList();
            if (!copies.isEmpty()) {
                messageRepository.saveAll(copies);
            }
        }

        log.info("Zimmer作成（Kabineから招待）: kabineId={}, zimmerId={}, callerId={}, shareHistory={}",
                channelId, savedZimmer.getId(), callerId, request.isShareHistory());
        return enrichCreated(savedZimmer, callerId);
    }

    /**
     * DMチャンネルをグループDMに変換する。
     * 2者間DMをグループDMに拡張し、追加メンバーを招待可能にする。
     *
     * <p><b>認可</b>: 既存のチャンネル管理操作（更新・削除・アーカイブ）と同じ判定
     * （DM の場合はチャンネル OWNER のみ）を {@link ChatChannelFacade#convertToGroup} がトランザクションの外で済ませる。</p>
     *
     * @param channelId チャンネルID
     * @param callerId  操作ユーザーID（監査ログ等に使う。認可は ChatChannelFacade で済んでいる）
     * @return 変換後のチャンネルレスポンス
     */
    @Transactional
    public ChannelResponse convertToGroup(Long channelId, Long callerId) {
        ChatChannelEntity channel = findChannelOrThrow(channelId);

        // DM・GROUP_DM以外は変換不可
        if (!channel.isDm()) {
            throw new BusinessException(ChatErrorCode.CHANNEL_NOT_DM);
        }

        channel.convertToGroupDm();
        ChatChannelEntity saved = channelRepository.save(channel);
        log.info("DMをグループDMに変換: channelId={}, callerId={}", channelId, callerId);
        return enrichCreated(saved, callerId);
    }

    /**
     * 会話相手が呼出ユーザーからの DM を受け取れることを保証する。
     *
     * <p>判定は {@link ChatDmReceiveAccessGuard#requireDeliverable} に集約し、本メソッドは
     * 判定に要る情報（相手ユーザー・ブロック関係・共通チーム所属・連絡先登録）の取得だけを担う。
     * Kabine（1 対 1）・Zimmer（グループ）・Kabine からの招待・チャンネル作成の全経路がここを通り、
     * 経路によって相手の受信設定が無視される非対称を作らない。</p>
     *
     * @param callerId   会話を開始するユーザー ID
     * @param receiverId 会話相手のユーザー ID
     */
    private void requireDmDeliverable(Long callerId, Long receiverId) {
        UserEntity receiver = userRepository.findById(receiverId)
                .orElseThrow(() -> new BusinessException(ChatErrorCode.CHANNEL_NOT_FOUND));
        DmReceiveFrom setting = receiver.getDmReceiveFrom();
        ChatDmReceiveAccessGuard.requireDeliverable(
                userBlockRepository.existsByBlockerIdAndBlockedId(receiverId, callerId),
                setting,
                () -> userRoleRepository.existsSharedTeam(callerId, receiverId),
                () -> chatContactFolderItemRepository.existsByFolderOwnerAndItemTypeAndItemId(
                        receiverId, FolderItemType.CONTACT, callerId));
    }

    /**
     * チャンネルエンティティを取得する。見つからない場合は例外をスローする。
     *
     * <p>F13 Phase 4-β でパッケージ外（{@link com.mannschaft.app.chat.controller.ChatUploadController}）
     * からも呼ばれるため public とした。</p>
     *
     * @param channelId チャンネルID
     * @return チャンネルエンティティ
     */
    public ChatChannelEntity findChannelOrThrow(Long channelId) {
        return findChannel(channelId)
                .orElseThrow(() -> new BusinessException(ChatErrorCode.CHANNEL_NOT_FOUND));
    }

    Optional<ChatChannelEntity> findChannel(Long channelId) {
        return channelRepository.findById(channelId);
    }

    private void validateNotArchived(ChatChannelEntity channel) {
        if (channel.getIsArchived()) {
            throw new BusinessException(ChatErrorCode.CHANNEL_ARCHIVED);
        }
    }

    /**
     * DM作成時のブロック・受信制限チェック。
     * memberUserIds の最初の要素（送信者以外）を受信者とみなしてチェックする。
     *
     * @param request   チャンネル作成リクエスト
     * @param senderId  送信者ユーザーID（DM開始者）
     */
    private void validateDmCreation(CreateChannelRequest request, Long senderId) {
        if (request.getMemberUserIds() == null || request.getMemberUserIds().isEmpty()) {
            return;
        }

        // 送信者以外の最初のメンバーを受信者とみなす
        Long receiverId = request.getMemberUserIds().stream()
                .filter(id -> !id.equals(senderId))
                .findFirst()
                .orElse(null);

        if (receiverId == null) {
            return;
        }

        // ブロック設定・DM 受信範囲設定は会話開始（Kabine/Zimmer）と同一の判定を通す。
        requireDmDeliverable(senderId, receiverId);
    }

    /**
     * F10.7: 問い合わせチャンネル設定を更新する。
     *
     * <p>バリデーション:</p>
     * <ul>
     *   <li>{@code channelType = TEAM} のみ設定可能（それ以外は 400 Bad Request）</li>
     *   <li>アーカイブ済み（{@code is_archived = TRUE}）には設定不可（400 Bad Request）</li>
     *   <li>{@code is_inquiry_channel = TRUE} にする場合、同チームに既に別の問い合わせチャンネルがあれば 409 Conflict</li>
     * </ul>
     *
     * <p><b>認可の真の強制点</b>: コントローラーの {@code @PreAuthorize("hasRole('ADMIN')")} は
     * per-scope 判定にならないため、per-scope 認可（当該チャンネルが属するチームの ADMIN、
     * または MANAGE_CHAT を持つ DEPUTY_ADMIN）を {@link ChatChannelFacade#updateInquiryChannel}
     * （{@link ChatChannelAccessGuard#requireInquiryChannelAdmin}）が強制する。本メソッドは認可を持たない tx 本体である。</p>
     *
     * @param channelId チャンネルID
     * @param request   更新リクエスト
     * @param userId    操作ユーザー ID（監査ログ等に使う。認可は ChatChannelFacade で済んでいる）
     * @return 更新後のチャンネルレスポンス
     */
    @Transactional
    public ChannelResponse updateInquiryChannel(Long channelId, UpdateInquiryChannelRequest request, Long userId) {
        // per-scope 認可（そのチャンネルのチーム ADMIN、または MANAGE_CHAT を持つ DEPUTY_ADMIN）は
        // ChatChannelFacade#updateInquiryChannel がトランザクションの外で済ませる（CMP-261105-1507）。
        ChatChannelEntity channel = findChannelOrThrow(channelId);

        // TEAM_PUBLIC / TEAM_PRIVATE チャンネルのみ設定可能
        if (channel.getChannelType() != ChannelType.TEAM_PUBLIC
                && channel.getChannelType() != ChannelType.TEAM_PRIVATE) {
            throw new BusinessException(ChatErrorCode.INQUIRY_CHANNEL_TEAM_ONLY);
        }

        // アーカイブ済みには設定不可
        if (Boolean.TRUE.equals(channel.getIsArchived())) {
            throw new BusinessException(ChatErrorCode.INQUIRY_CHANNEL_ARCHIVED);
        }

        // is_inquiry_channel = TRUE にする場合、同チームに既に別の問い合わせチャンネルがあれば 409 Conflict
        if (Boolean.TRUE.equals(request.getIsInquiryChannel())) {
            channelRepository.findByTeamIdAndIsInquiryChannelTrue(channel.getTeamId())
                    .filter(existing -> !existing.getId().equals(channelId))
                    .ifPresent(existing -> {
                        throw new BusinessException(ChatErrorCode.INQUIRY_CHANNEL_ALREADY_EXISTS);
                    });
        }

        channel.updateInquiryChannel(request.getIsInquiryChannel());
        ChatChannelEntity saved = channelRepository.save(channel);
        log.info("問い合わせチャンネル設定更新: channelId={}, isInquiryChannel={}, operatorUserId={}",
                channelId, request.getIsInquiryChannel(), userId);
        // 業務アラートキャッシュを即時無効化するためにイベントを発行する。
        // AdminBusinessAlertService がこのイベントを受信してキャッシュを削除し、
        // ウィジェットに inquiry 設定が即時反映されるようにする（F10.7）。
        applicationEventPublisher.publishEvent(
                new InquiryChannelChangedEvent(saved.getTeamId(), saved.getId()));
        return chatMapper.toChannelResponse(saved);
    }

    private void validateChannelNameUniqueness(CreateChannelRequest request, ChannelType channelType) {
        if (request.getName() == null) {
            return;
        }
        boolean duplicate = false;
        if (request.getTeamId() != null) {
            duplicate = channelRepository.existsByTeamIdAndNameAndDeletedAtIsNull(
                    request.getTeamId(), request.getName());
        } else if (request.getOrganizationId() != null) {
            duplicate = channelRepository.existsByOrganizationIdAndNameAndDeletedAtIsNull(
                    request.getOrganizationId(), request.getName());
        }
        if (duplicate) {
            throw new BusinessException(ChatErrorCode.CHANNEL_NAME_DUPLICATE);
        }
    }
}
