package com.mannschaft.app.dashboard.service;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.ChatGroupDmDerivedName;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.chat.service.ChatMemberBatchQueryService;
import com.mannschaft.app.common.storage.MediaUrlResolver;
import com.mannschaft.app.dashboard.FolderItemType;
import com.mannschaft.app.dashboard.dto.ChatHubResponse;
import com.mannschaft.app.dashboard.dto.ChatHubSummaryDto;
import com.mannschaft.app.dashboard.dto.ContactFolderDto;
import com.mannschaft.app.dashboard.dto.ContactItemDto;
import com.mannschaft.app.dashboard.dto.DirectMessageItemDto;
import com.mannschaft.app.dashboard.dto.TeamChannelItemDto;
import com.mannschaft.app.dashboard.entity.ChatContactFolderEntity;
import com.mannschaft.app.dashboard.entity.ChatContactFolderItemEntity;
import com.mannschaft.app.dashboard.repository.ChatContactFolderItemRepository;
import com.mannschaft.app.dashboard.repository.ChatContactFolderRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * チャットハブサービス。
 * チームチャンネル・DM・連絡先フォルダを集約して {@link ChatHubResponse} を返す。
 */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
@Slf4j
public class ChatHubService {

    private final ChatChannelMemberRepository chatChannelMemberRepository;
    private final ChatMemberBatchQueryService chatMemberBatchQueryService;
    private final ChatChannelRepository chatChannelRepository;
    private final ChatContactFolderRepository chatContactFolderRepository;
    private final ChatContactFolderItemRepository chatContactFolderItemRepository;
    private final UserRepository userRepository;
    private final MediaUrlResolver mediaUrlResolver;

    /**
     * 指定ユーザーのチャットハブデータを取得する。
     *
     * <p><b>ここでは連絡先の関係を判定しない</b>（戻り値は関係の無い相手の氏名も含む）。判定は他ドメインを読むため
     * このトランザクションの外で行う必要があり、入口は {@link ChatHubFacade} の 1 つだけにする。
     * そのため本メソッドは package-private である（public に戻さないこと。CMP-261231-2005）。</p>
     *
     * @param userId ログインユーザーID
     * @return チャットハブ全体レスポンス
     */
    ChatHubResponse getChatHub(Long userId) {

        // ── 1. 自分が参加しているチャンネルのメンバーシップを取得 ──────────────────
        List<ChatChannelMemberEntity> memberships = chatChannelMemberRepository.findByUserId(userId);
        Set<Long> channelIds = memberships.stream()
                .map(ChatChannelMemberEntity::getChannelId)
                .collect(Collectors.toSet());

        // メンバーシップを channelId → entity でマップ化（後続で isPinned / isMuted を参照）
        Map<Long, ChatChannelMemberEntity> membershipByChannelId = memberships.stream()
                .collect(Collectors.toMap(ChatChannelMemberEntity::getChannelId, Function.identity()));

        // ── 2. チャンネルエンティティを一括取得 ──────────────────────────────────
        List<ChatChannelEntity> channels = chatChannelRepository.findByMemberUserId(userId);

        // channelId → channel エンティティのマップ
        Map<Long, ChatChannelEntity> channelMap = channels.stream()
                .collect(Collectors.toMap(c -> c.getId(), Function.identity()));

        // CMP-261124-0159（AC-0159-23）: 親チーム上限を越えるチーム系チャンネル（メンバー行を残したまま外されたサポーター等）を
        // ハブに出さない。判定は chat ドメインの照会 Service で一括（チャンネル数・チーム数に比例しない）。除外は ID の集合で行い、
        // 公開側のチーム・DM の扱いは本戦役前と同じ。
        Set<Long> excludedChannelIds =
                chatMemberBatchQueryService.findChannelIdsBeyondTeamContentCap(userId, channelMap.keySet());
        Set<ChatChannelEntity> excludedChannels = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Long excludedId : excludedChannelIds) {
            ChatChannelEntity excluded = channelMap.get(excludedId);
            if (excluded != null) {
                excludedChannels.add(excluded);
            }
        }
        List<ChatChannelEntity> visibleChannels = excludedChannels.isEmpty()
                ? channels
                : channels.stream().filter(channel -> !excludedChannels.contains(channel)).toList();

        // ── 3. チームチャンネルと DM に振り分け ──────────────────────────────────
        List<ChatChannelEntity> teamChannelEntities = visibleChannels.stream()
                .filter(c -> !isDm(c.getChannelType()))
                .toList();

        List<ChatChannelEntity> dmChannelEntities = visibleChannels.stream()
                .filter(c -> isDm(c.getChannelType()))
                .toList();

        // ── 4. DM のパートナーユーザーを解決 ────────────────────────────────────
        // DM チャンネルのメンバーを一括取得し、自分以外のユーザーIDを集める
        Set<Long> dmChannelIdSet = dmChannelEntities.stream()
                .map(c -> c.getId())
                .collect(Collectors.toSet());

        // DM パートナーユーザーID収集 (チャンネルごとに自分以外で参加日時が最も古いメンバーを使用)
        // CMP-261103-1225: DM チャンネルごとのメンバー取得（N+1）を、全 DM チャンネル分の 1 クエリへまとめる
        //（chat ドメインの照会 Service 経由。参加日時の古い順・同時刻は ID 順で、自分以外の先頭を相手とする）
        Map<Long, Long> firstOtherMemberByChannel =
                chatMemberBatchQueryService.findFirstOtherMemberUserIdByChannel(dmChannelIdSet, userId);
        Map<Long, Long> dmChannelToPartnerUserId = new HashMap<>();
        for (Long channelId : dmChannelIdSet) {
            // フォールバック: 自分自身（1人チャンネル等の異常系）
            dmChannelToPartnerUserId.put(channelId, firstOtherMemberByChannel.getOrDefault(channelId, userId));
        }

        // ── 7 の準備. フォルダとアイテムを一括取得（CMP-261103-1225: フォルダごとの取得を 1 クエリへ） ──
        List<ChatContactFolderEntity> folders =
                chatContactFolderRepository.findByUserIdOrderBySortOrder(userId);
        Map<Long, List<ChatContactFolderItemEntity>> itemsByFolderId = new HashMap<>();
        if (!folders.isEmpty()) {
            List<Long> folderIds = folders.stream().map(ChatContactFolderEntity::getId).toList();
            for (ChatContactFolderItemEntity item : chatContactFolderItemRepository.findByFolderIdInOrderByIdAsc(folderIds)) {
                itemsByFolderId.computeIfAbsent(item.getFolderId(), k -> new ArrayList<>()).add(item);
            }
        }
        Set<Long> contactUserIds = itemsByFolderId.values().stream()
                .flatMap(List::stream)
                .filter(item -> FolderItemType.CONTACT.equals(item.getItemType()))
                .map(ChatContactFolderItemEntity::getItemId)
                .collect(Collectors.toSet());

        // CMP-261113-0110: 名前なし GROUP_DM の導出名を、チャンネル一覧・詳細と同じ規則で一括解決する
        //（chat ドメインの照会 Service 経由。チャンネル数に比例する SQL を発行しない）
        Map<Long, String> derivedNameByChannel = chatMemberBatchQueryService.findGroupDmDerivedNameByChannel(
                ChatGroupDmDerivedName.targetChannelIds(dmChannelEntities), userId, Map.of());

        // パートナー・連絡先ユーザーを 1 クエリで一括取得
        Set<Long> userIdsToResolve = new HashSet<>(dmChannelToPartnerUserId.values());
        userIdsToResolve.addAll(contactUserIds);
        Map<Long, UserEntity> userMap = userIdsToResolve.isEmpty()
                ? Map.of()
                : userRepository.findAllById(userIdsToResolve).stream()
                        .collect(Collectors.toMap(u -> u.getId(), Function.identity(), (a, b) -> a));
        Map<Long, UserEntity> partnerUserMap = userMap;

        // ── 5. チームチャンネル DTO 組み立て ──────────────────────────────────────
        List<TeamChannelItemDto> teamChannels = teamChannelEntities.stream()
                .map(channel -> {
                    ChatChannelMemberEntity membership = membershipByChannelId.get(channel.getId());
                    // TODO: 未読数は別フェーズで実装予定。現在は 0 を返す。
                    int unreadCount = (membership != null) ? membership.getUnreadCount() : 0;
                    boolean isPinned = (membership != null) && Boolean.TRUE.equals(membership.getIsPinned());
                    boolean isMuted  = (membership != null) && Boolean.TRUE.equals(membership.getIsMuted());
                    return new TeamChannelItemDto(
                            channel.getId(),
                            channel.getName(),
                            channel.getChannelType().name(),
                            channel.getTeamId(),
                            channel.getOrganizationId(),
                            unreadCount,
                            isPinned,
                            isMuted,
                            channel.getLastMessageAt()
                    );
                })
                .sorted(Comparator.comparing(TeamChannelItemDto::isPinned).reversed()
                        .thenComparing(Comparator.comparing(TeamChannelItemDto::lastMessageAt,
                                Comparator.nullsLast(Comparator.reverseOrder()))))
                .toList();

        // ── 6. DM DTO 組み立て ────────────────────────────────────────────────
        List<DirectMessageItemDto> directMessages = dmChannelEntities.stream()
                .map(channel -> {
                    ChatChannelMemberEntity membership = membershipByChannelId.get(channel.getId());
                    // TODO: 未読数は別フェーズで実装予定。現在は 0 を返す。
                    int unreadCount = (membership != null) ? membership.getUnreadCount() : 0;
                    boolean isPinned = (membership != null) && Boolean.TRUE.equals(membership.getIsPinned());
                    boolean isMuted  = (membership != null) && Boolean.TRUE.equals(membership.getIsMuted());

                    Long partnerUserId = dmChannelToPartnerUserId.getOrDefault(channel.getId(), null);
                    UserEntity partner = (partnerUserId != null) ? partnerUserMap.get(partnerUserId) : null;
                    String partnerDisplayName = (partner != null) ? partner.getLastName() + " " + partner.getFirstName() : "";
                    // 画像 URL 根治 Phase 2: 生 R2 キーを署名付き表示 URL へ解決
                    String partnerAvatarUrl   = (partner != null) ? mediaUrlResolver.resolve(partner.getAvatarUrl()) : null;

                    // lastMessagePreview: クエリコスト削減のため channel エンティティのプレビューを流用
                    // 最大50文字にトリム
                    String preview = null;
                    if (channel.getLastMessageAt() != null && channel.getLastMessagePreview() != null) {
                        String raw = channel.getLastMessagePreview();
                        preview = raw.length() > 50 ? raw.substring(0, 50) : raw;
                    }

                    return new DirectMessageItemDto(
                            channel.getId(),
                            partnerUserId,
                            partnerDisplayName,
                            partnerAvatarUrl,
                            unreadCount,
                            isPinned,
                            isMuted,
                            channel.getLastMessageAt(),
                            preview,
                            ChatGroupDmDerivedName.groupDmDisplayName(channel, derivedNameByChannel)
                    );
                })
                .sorted(Comparator.comparing(DirectMessageItemDto::isPinned).reversed()
                        .thenComparing(Comparator.comparing(DirectMessageItemDto::lastMessageAt,
                                Comparator.nullsLast(Comparator.reverseOrder()))))
                .toList();

        // ── 7. フォルダ別連絡先 DTO 組み立て ──────────────────────────────────────

        // DM チャンネルを userId でマップ化（パートナーユーザーID → チャンネル）
        // userId が連絡先 itemId としてそのまま使われる
        // FolderItemType.CONTACT を想定（アイテムIDはユーザーID）
        // 同じ相手が複数の DM 系チャンネルの「相手」になりうる（例: 同じ顔ぶれの GROUP_DM が2つ、1対1 DM と GROUP_DM）。
        // 重複キーで例外（500）にせず、1対1 DM を優先し、残りはチャンネル ID の小さい方を採る（CMP-261113-0110 で顕在化）。
        Set<Long> groupDmChannelIds = ChatGroupDmDerivedName.groupDmChannelIds(dmChannelEntities);
        Map<Long, ChatChannelEntity> dmByPartnerId = dmChannelToPartnerUserId.entrySet().stream()
                .sorted(Comparator.comparing((Map.Entry<Long, Long> e) -> groupDmChannelIds.contains(e.getKey()))
                        .thenComparing(Map.Entry::getKey))
                .collect(Collectors.toMap(
                        Map.Entry::getValue,
                        e -> channelMap.get(e.getKey()),
                        (first, second) -> first
                ));

        List<ContactFolderDto> contacts = folders.stream()
                .map(folder -> {
                    List<ChatContactFolderItemEntity> folderItems =
                            itemsByFolderId.getOrDefault(folder.getId(), List.of());
                    Map<Long, UserEntity> folderUserMap = userMap;

                    // USER（CONTACT）タイプのアイテムのみ対象とする
                    List<ContactItemDto> items = folderItems.stream()
                            .filter(item -> FolderItemType.CONTACT.equals(item.getItemType()))
                            .map(item -> {
                                Long contactUserId = item.getItemId();
                                UserEntity user = folderUserMap.get(contactUserId);
                                String displayName = (item.getCustomName() != null && !item.getCustomName().isBlank())
                                        ? item.getCustomName()
                                        : (user != null ? user.getLastName() + " " + user.getFirstName() : "");
                                // 画像 URL 根治 Phase 2: 生 R2 キーを署名付き表示 URL へ解決
                                String avatarUrl = (user != null) ? mediaUrlResolver.resolve(user.getAvatarUrl()) : null;

                                // アクティブ DM の有無と最終メッセージ日時
                                ChatChannelEntity activeDm = dmByPartnerId.get(contactUserId);
                                boolean hasActiveDm = (activeDm != null);

                                return new ContactItemDto(
                                        contactUserId,
                                        displayName,
                                        avatarUrl,
                                        Boolean.TRUE.equals(item.getIsPinned()),
                                        hasActiveDm,
                                        hasActiveDm ? activeDm.getLastMessageAt() : null
                                );
                            })
                            // isPinned=true を先頭にソート
                            .sorted(Comparator.comparing(ContactItemDto::isPinned).reversed()
                                    .thenComparing(Comparator.comparing(ContactItemDto::lastMessageAt,
                                            Comparator.nullsLast(Comparator.reverseOrder()))))
                            .toList();

                    return new ContactFolderDto(
                            folder.getId(),
                            folder.getName(),
                            folder.getIcon(),
                            folder.getColor(),
                            folder.getSortOrder(),
                            items
                    );
                })
                .toList();

        // ── 8. サマリー算出 ───────────────────────────────────────────────────
        // TODO: totalUnread は未読数集計フェーズで正確な値に置き換える予定。現在はメンバーシップの合計値を使用。
        // CMP-261124-0159（AC-0159-23）: 親チーム上限で除いたチャンネルの未読は件数バッジに含めない。
        int totalUnread = membershipByChannelId.entrySet().stream()
                .filter(entry -> !excludedChannelIds.contains(entry.getKey()))
                .map(Map.Entry::getValue)
                .mapToInt(ChatChannelMemberEntity::getUnreadCount)
                .sum();
        int totalDmCount = directMessages.size();
        int totalContactCount = contacts.stream()
                .mapToInt(f -> f.items().size())
                .sum();

        ChatHubSummaryDto summary = new ChatHubSummaryDto(totalUnread, totalDmCount, totalContactCount);

        return new ChatHubResponse(teamChannels, directMessages, contacts, summary);
    }

    /**
     * チャンネルタイプが DM 系か判定する。
     *
     * @param type チャンネルタイプ
     * @return DM または GROUP_DM の場合 true
     */
    private boolean isDm(ChannelType type) {
        return type == ChannelType.DM || type == ChannelType.GROUP_DM;
    }
}
