package com.mannschaft.app.dashboard.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.dashboard.DashboardErrorCode;
import com.mannschaft.app.dashboard.DashboardMapper;
import com.mannschaft.app.dashboard.FolderItemType;
import com.mannschaft.app.dashboard.dto.AssignFolderItemRequest;
import com.mannschaft.app.dashboard.dto.BulkAssignFolderItemsRequest;
import com.mannschaft.app.dashboard.dto.BulkAssignResultResponse;
import com.mannschaft.app.dashboard.dto.ChatFolderResponse;
import com.mannschaft.app.dashboard.dto.CreateChatFolderRequest;
import com.mannschaft.app.dashboard.dto.FolderItemResponse;
import com.mannschaft.app.dashboard.dto.UpdateChatFolderRequest;
import com.mannschaft.app.dashboard.dto.UpdateFolderItemRequest;
import com.mannschaft.app.dashboard.entity.ChatContactFolderEntity;
import com.mannschaft.app.dashboard.entity.ChatContactFolderItemEntity;
import com.mannschaft.app.dashboard.repository.ChatContactFolderItemRepository;
import com.mannschaft.app.dashboard.repository.ChatContactFolderRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;

/**
 * チャット・連絡先カスタムフォルダの管理サービス。
 * フォルダのCRUD、アイテム割り当て/解除、一括割り当てを担当する。
 * 1ユーザーあたり最大20フォルダ、フォルダ名はユーザー内一意。
 */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
@Slf4j
public class ChatFolderService {

    private final ChatContactFolderRepository folderRepository;
    private final ChatContactFolderItemRepository folderItemRepository;
    private final DashboardMapper dashboardMapper;

    /**
     * カスタムフォルダ一覧を取得する。
     */
    public List<ChatFolderResponse> getFolders(Long userId) {
        List<ChatContactFolderEntity> folders = folderRepository.findByUserIdOrderBySortOrder(userId);
        if (folders.isEmpty()) {
            return List.of();
        }
        // CMP-261103-1225: フォルダごとの findByFolderId（N+1）を 1 クエリへまとめる（各フォルダ内は ID 昇順）
        List<Long> folderIds = folders.stream().map(ChatContactFolderEntity::getId).toList();
        java.util.Map<Long, List<ChatContactFolderItemEntity>> itemsByFolderId = new java.util.HashMap<>();
        for (ChatContactFolderItemEntity item : folderItemRepository.findByFolderIdInOrderByIdAsc(folderIds)) {
            itemsByFolderId.computeIfAbsent(item.getFolderId(), k -> new java.util.ArrayList<>()).add(item);
        }
        return folders.stream()
                .map(folder -> dashboardMapper.toFolderResponse(
                        folder, itemsByFolderId.getOrDefault(folder.getId(), List.of())))
                .toList();
    }

    /**
     * フォルダ内のアイテム一覧を取得する。
     *
     * @param userId   リクエストユーザーID（フォルダ所有者確認に使用）
     * @param folderId 対象フォルダID
     * @param sort     "LAST_MESSAGE" の場合は最終DM日時降順、それ以外はデフォルト順（作成日時昇順）
     * @return フォルダアイテムのレスポンスリスト
     * @throws BusinessException フォルダ不存在 / 所有者不一致時
     */
    public List<FolderItemResponse> getFolderItems(Long userId, Long folderId, String sort) {
        findOwnedFolder(userId, folderId);
        List<ChatContactFolderItemEntity> items;
        if ("LAST_MESSAGE".equalsIgnoreCase(sort)) {
            items = folderItemRepository.findByFolderIdOrderByLastMessageAt(folderId, userId);
        } else {
            items = folderItemRepository.findByFolderId(folderId);
        }
        return items.stream()
                .map(dashboardMapper::toFolderItemDetailResponse)
                .toList();
    }

    /**
     * カスタムフォルダを作成する。
     *
     * @throws BusinessException フォルダ数上限到達 / 同名フォルダ重複時
     */
    @Transactional
    public ChatFolderResponse createFolder(Long userId, CreateChatFolderRequest request) {
        // フォルダ数上限チェック
        long folderCount = folderRepository.countByUserId(userId);
        if (folderCount >= ChatContactFolderEntity.getMaxFoldersPerUser()) {
            throw new BusinessException(DashboardErrorCode.DASHBOARD_009);
        }

        // 同名チェック
        if (folderRepository.existsByUserIdAndName(userId, request.getName())) {
            throw new BusinessException(DashboardErrorCode.DASHBOARD_008);
        }

        ChatContactFolderEntity folder = ChatContactFolderEntity.builder()
                .userId(userId)
                .name(request.getName())
                .icon(request.getIcon())
                .color(request.getColor())
                .sortOrder((int) folderCount)
                .build();

        folder = folderRepository.save(folder);
        log.info("チャットフォルダ作成 userId={}, folderId={}, name={}", userId, folder.getId(), folder.getName());

        return dashboardMapper.toFolderResponse(folder, List.of());
    }

    /**
     * カスタムフォルダを更新する。
     *
     * @throws BusinessException フォルダ不存在 / 所有者不一致 / 同名重複時
     */
    @Transactional
    public ChatFolderResponse updateFolder(Long userId, Long folderId, UpdateChatFolderRequest request) {
        ChatContactFolderEntity folder = findOwnedFolder(userId, folderId);

        // 同名チェック（自身を除外）
        if (folderRepository.existsByUserIdAndNameAndIdNot(userId, request.getName(), folderId)) {
            throw new BusinessException(DashboardErrorCode.DASHBOARD_008);
        }

        folder.update(request.getName(), request.getIcon(), request.getColor(), request.getSortOrder());
        log.info("チャットフォルダ更新 userId={}, folderId={}", userId, folderId);

        List<ChatContactFolderItemEntity> items = folderItemRepository.findByFolderId(folderId);
        return dashboardMapper.toFolderResponse(folder, items);
    }

    /**
     * カスタムフォルダを削除する。配下のアイテムはCASCADE削除される。
     *
     * @throws BusinessException フォルダ不存在 / 所有者不一致時
     */
    @Transactional
    public void deleteFolder(Long userId, Long folderId) {
        ChatContactFolderEntity folder = findOwnedFolder(userId, folderId);
        folderRepository.delete(folder);
        log.info("チャットフォルダ削除 userId={}, folderId={}", userId, folderId);
    }

    /**
     * フォルダにアイテムを割り当てる。既に別フォルダに属している場合は移動。
     *
     * @param relatedContactIds 連絡先の関係がある利用者 ID。{@link ChatFolderAssignmentFacade} がこのトランザクションの
     *                          外で判定して渡す。CONTACT はこの集合に無い ID を登録しない
     * @throws BusinessException フォルダ不存在 / 所有者不一致 / 無効なアイテム種別 / 登録できない連絡先の場合
     */
    @Transactional
    public ChatFolderResponse assignItem(Long userId, Long folderId, AssignFolderItemRequest request,
                                         Set<Long> relatedContactIds) {
        ChatContactFolderEntity folder = findOwnedFolder(userId, folderId);
        FolderItemType itemType = parseFolderItemType(request.getItemType());
        // 拒否する場合は既存の行も消さない（削除より前に判定する）
        requireRegistrable(itemType, request.getItemId(), relatedContactIds);

        // 既存のアイテム割り当てを削除（1アイテム1フォルダの制約）。
        // BOLA対策: owner-scoped 版を使い、リクエストユーザー自身のフォルダ配下の行のみ対象にする
        // （グローバル版だと他人のフォルダの同一 itemType/itemId 行を eviction してしまう）。
        folderItemRepository.findByFolderOwnerAndItemTypeAndItemId(userId, itemType, request.getItemId())
                .ifPresent(existing -> folderItemRepository.deleteByFolderOwnerAndItemTypeAndItemId(
                        userId, itemType, request.getItemId()));

        ChatContactFolderItemEntity item = ChatContactFolderItemEntity.builder()
                .folderId(folderId)
                .itemType(itemType)
                .itemId(request.getItemId())
                .build();
        folderItemRepository.save(item);

        log.info("フォルダアイテム割り当て userId={}, folderId={}, itemType={}, itemId={}",
                userId, folderId, itemType, request.getItemId());

        List<ChatContactFolderItemEntity> items = folderItemRepository.findByFolderId(folderId);
        return dashboardMapper.toFolderResponse(folder, items);
    }

    /**
     * フォルダからアイテムを外す（未分類に戻す）。
     */
    @Transactional
    public void removeItem(Long userId, String itemTypeStr, Long itemId) {
        FolderItemType itemType = parseFolderItemType(itemTypeStr);

        // 自分のフォルダ配下の行だけを対象にする。自分の行が無ければ何もしない（他人の登録の有無を応答に出さない）。
        // 連絡先の関係は問わない（関係の無い行を本人が掃除できるようにする）。
        folderItemRepository.findByFolderOwnerAndItemTypeAndItemId(userId, itemType, itemId)
                .ifPresent(item -> {
                    folderItemRepository.deleteByFolderOwnerAndItemTypeAndItemId(userId, itemType, itemId);
                    log.info("フォルダアイテム解除 userId={}, itemType={}, itemId={}", userId, itemType, itemId);
                });
    }

    /**
     * フォルダにアイテムを一括割り当てする。不正なアイテムはスキップ。
     *
     * @param relatedContactIds 連絡先の関係がある利用者 ID（{@link #assignItem} と同じ）。
     *                          登録できない連絡先はスキップする
     * @throws BusinessException フォルダ不存在 / 所有者不一致時
     */
    @Transactional
    public BulkAssignResultResponse bulkAssignItems(Long userId, Long folderId, BulkAssignFolderItemsRequest request,
                                                    Set<Long> relatedContactIds) {
        findOwnedFolder(userId, folderId);

        int assignedCount = 0;
        int skippedCount = 0;

        for (AssignFolderItemRequest itemRequest : request.getItems()) {
            try {
                FolderItemType itemType = parseFolderItemType(itemRequest.getItemType());
                requireRegistrable(itemType, itemRequest.getItemId(), relatedContactIds);

                // 既存割り当ての削除（BOLA対策: owner-scoped 版。assignItem と同様の理由）
                folderItemRepository.findByFolderOwnerAndItemTypeAndItemId(userId, itemType, itemRequest.getItemId())
                        .ifPresent(existing -> folderItemRepository.deleteByFolderOwnerAndItemTypeAndItemId(
                                userId, itemType, itemRequest.getItemId()));

                ChatContactFolderItemEntity item = ChatContactFolderItemEntity.builder()
                        .folderId(folderId)
                        .itemType(itemType)
                        .itemId(itemRequest.getItemId())
                        .build();
                folderItemRepository.save(item);
                assignedCount++;
            } catch (BusinessException e) {
                skippedCount++;
                log.debug("一括割り当てスキップ userId={}, folderId={}, itemType={}, itemId={}, reason={}",
                        userId, folderId, itemRequest.getItemType(), itemRequest.getItemId(), e.getMessage());
            }
        }

        log.info("フォルダアイテム一括割り当て userId={}, folderId={}, assigned={}, skipped={}",
                userId, folderId, assignedCount, skippedCount);

        return new BulkAssignResultResponse(assignedCount, skippedCount);
    }

    /**
     * フォルダアイテムの属性（カスタム表示名・ピン留め・メモ）を更新する。
     * CONTACT タイプのみ対象。itemType と itemId でアイテムを特定する。
     *
     * @throws BusinessException 自分のアイテムに不存在 / CONTACT 以外のアイテム種別時
     */
    @Transactional
    public FolderItemResponse updateItemAttributes(Long userId, String itemTypeStr, Long itemId, UpdateFolderItemRequest request) {
        FolderItemType itemType = parseFolderItemType(itemTypeStr);

        // CONTACT 以外のアイテム種別は属性更新不可
        if (itemType != FolderItemType.CONTACT) {
            throw new BusinessException(DashboardErrorCode.DASHBOARD_010);
        }

        // 自分のフォルダ配下の行だけを取得する（他人だけが登録している場合も、未登録と同じ応答にする）
        ChatContactFolderItemEntity item = folderItemRepository
                .findByFolderOwnerAndItemTypeAndItemId(userId, itemType, itemId)
                .orElseThrow(() -> new BusinessException(DashboardErrorCode.DASHBOARD_016));

        // 属性を更新
        item.updateAttributes(request.getCustomName(), request.getIsPinned(), request.getPrivateNote());

        log.info("フォルダアイテム属性更新 userId={}, itemType={}, itemId={}, customName={}, isPinned={}",
                userId, itemType, itemId, request.getCustomName(), request.getIsPinned());

        return dashboardMapper.toFolderItemDetailResponse(item);
    }

    /**
     * ユーザー所有のフォルダを取得する。不存在/所有者不一致時は例外。
     */
    private ChatContactFolderEntity findOwnedFolder(Long userId, Long folderId) {
        return folderRepository.findByIdAndUserId(folderId, userId)
                .orElseThrow(() -> {
                    if (folderRepository.existsById(folderId)) {
                        return new BusinessException(DashboardErrorCode.DASHBOARD_007);
                    }
                    return new BusinessException(DashboardErrorCode.DASHBOARD_006);
                });
    }

    /**
     * 関係の無い利用者は連絡先として登録させない。不在・自分自身・ブロック中も同じ応答にする（存在を明かさない）。
     */
    private void requireRegistrable(FolderItemType itemType, Long itemId, Set<Long> relatedContactIds) {
        if (itemType == FolderItemType.CONTACT && !relatedContactIds.contains(itemId)) {
            throw new BusinessException(DashboardErrorCode.DASHBOARD_016);
        }
    }

    /**
     * アイテム種別文字列をEnumにパースする。
     */
    private FolderItemType parseFolderItemType(String itemTypeStr) {
        return FolderItemType.parse(itemTypeStr)
                .orElseThrow(() -> new BusinessException(DashboardErrorCode.DASHBOARD_010));
    }
}
