package com.mannschaft.app.dashboard.service;

import com.mannschaft.app.contact.service.ContactRelationQueryService;
import com.mannschaft.app.dashboard.dto.ChatHubResponse;
import com.mannschaft.app.dashboard.dto.ChatHubSummaryDto;
import com.mannschaft.app.dashboard.dto.ContactFolderDto;
import com.mannschaft.app.dashboard.dto.ContactItemDto;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Set;

/**
 * チャットハブの唯一の入口（CMP-261231-2005）。
 *
 * <p>{@link ChatHubService#getChatHub} の結果から、閲覧できないチャンネル
 * （{@link DashboardService#hideUnviewableChatChannels}）と、連絡先の関係が無い相手の行を除いて返す。
 * 連絡先の行はカスタム表示名があっても丸ごと除き、連絡先件数は除いた後の数にする。</p>
 *
 * <p>判定は他ドメインを読むためトランザクションの外で行う。本クラスに {@code @Transactional} を付けてはならない。</p>
 */
@Service
@RequiredArgsConstructor
public class ChatHubFacade {

    private final ChatHubService chatHubService;
    private final DashboardService dashboardService;
    private final ContactRelationQueryService contactRelationQueryService;

    /**
     * 指定ユーザーのチャットハブデータを取得する。
     */
    public ChatHubResponse getChatHub(Long userId) {
        ChatHubResponse hub =
                dashboardService.hideUnviewableChatChannels(userId, chatHubService.getChatHub(userId));
        return hideUnrelatedContacts(userId, hub);
    }

    private ChatHubResponse hideUnrelatedContacts(Long userId, ChatHubResponse hub) {
        Set<Long> related = contactRelationQueryService.findRelatedUserIds(userId,
                hub.contacts().stream()
                        .flatMap(folder -> folder.items().stream())
                        .map(ContactItemDto::itemId)
                        .toList());
        List<ContactFolderDto> contacts = hub.contacts().stream()
                .map(folder -> new ContactFolderDto(
                        folder.folderId(), folder.folderName(), folder.folderIcon(), folder.folderColor(),
                        folder.sortOrder(),
                        folder.items().stream().filter(item -> related.contains(item.itemId())).toList()))
                .toList();
        int totalContactCount = contacts.stream().mapToInt(folder -> folder.items().size()).sum();
        return new ChatHubResponse(hub.teamChannels(), hub.directMessages(), contacts,
                new ChatHubSummaryDto(hub.summary().totalUnread(), hub.summary().totalDmCount(), totalContactCount));
    }
}
