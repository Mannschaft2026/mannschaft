package com.mannschaft.app.dashboard.service;

import com.mannschaft.app.contact.service.ContactRelationQueryService;
import com.mannschaft.app.dashboard.FolderItemType;
import com.mannschaft.app.dashboard.dto.AssignFolderItemRequest;
import com.mannschaft.app.dashboard.dto.BulkAssignFolderItemsRequest;
import com.mannschaft.app.dashboard.dto.BulkAssignResultResponse;
import com.mannschaft.app.dashboard.dto.ChatFolderResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Set;

/**
 * フォルダへのアイテム割り当ての入口（CMP-261231-2005）。
 *
 * <p>CONTACT として登録できる利用者（連絡先の関係がある相手）をトランザクションの外で判定し、
 * 結果を {@link ChatFolderService} へ渡す。本クラスに {@code @Transactional} を付けてはならない
 * （判定は他ドメインを読む）。</p>
 */
@Service
@RequiredArgsConstructor
public class ChatFolderAssignmentFacade {

    private final ChatFolderService chatFolderService;
    private final ContactRelationQueryService contactRelationQueryService;

    /** フォルダにアイテムを割り当てる。 */
    public ChatFolderResponse assignItem(Long userId, Long folderId, AssignFolderItemRequest request) {
        return chatFolderService.assignItem(userId, folderId, request, relatedContactIds(userId, List.of(request)));
    }

    /** フォルダにアイテムを一括割り当てする。 */
    public BulkAssignResultResponse bulkAssignItems(Long userId, Long folderId,
                                                    BulkAssignFolderItemsRequest request) {
        return chatFolderService.bulkAssignItems(userId, folderId, request,
                relatedContactIds(userId, request.getItems()));
    }

    private Set<Long> relatedContactIds(Long userId, List<AssignFolderItemRequest> items) {
        return contactRelationQueryService.findRelatedUserIds(userId, items.stream()
                .filter(item -> FolderItemType.parse(item.getItemType()).orElse(null) == FolderItemType.CONTACT)
                .map(AssignFolderItemRequest::getItemId)
                .toList());
    }
}
