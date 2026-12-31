package com.mannschaft.app.dashboard.repository;

import com.mannschaft.app.dashboard.FolderItemType;
import com.mannschaft.app.dashboard.entity.ChatContactFolderItemEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * チャット・連絡先フォルダアイテムのリポジトリ。
 */
public interface ChatContactFolderItemRepository extends JpaRepository<ChatContactFolderItemEntity, Long> {

    /**
     * 指定フォルダのアイテム一覧を取得する。
     */
    List<ChatContactFolderItemEntity> findByFolderId(Long folderId);

    /**
     * 複数フォルダのアイテムを ID 昇順で一括取得する（フォルダ一覧・チャットハブの N+1 解消用）。
     * 呼び出し側は {@code folderIds} が空の場合に本メソッドを呼ばないこと。
     */
    List<ChatContactFolderItemEntity> findByFolderIdInOrderByIdAsc(Collection<Long> folderIds);

    /**
     * フォルダ内アイテムを最終DM日時の降順で取得する。
     * DM_CHANNEL タイプは直接チャネルの last_message_at を参照。
     * CONTACT タイプは対応するDMチャネルの last_message_at を参照。
     * DMチャネルが存在しない（まだDMしていない）場合は末尾に配置。
     */
    @Query("""
        SELECT i FROM ChatContactFolderItemEntity i
        LEFT JOIN ChatChannelEntity ch
            ON ch.channelType IN (com.mannschaft.app.chat.ChannelType.DM, com.mannschaft.app.chat.ChannelType.GROUP_DM)
            AND (
                (i.itemType = com.mannschaft.app.dashboard.FolderItemType.DM_CHANNEL AND ch.id = i.itemId)
                OR (i.itemType = com.mannschaft.app.dashboard.FolderItemType.CONTACT AND EXISTS (
                    SELECT 1 FROM ChatChannelMemberEntity m1
                    JOIN ChatChannelMemberEntity m2 ON m1.channelId = m2.channelId
                    WHERE m1.channelId = ch.id
                      AND m1.userId = :ownerId
                      AND m2.userId = i.itemId
                ))
            )
        WHERE i.folderId = :folderId
        ORDER BY ch.lastMessageAt DESC NULLS LAST, i.createdAt DESC
        """)
    List<ChatContactFolderItemEntity> findByFolderIdOrderByLastMessageAt(
            @Param("folderId") Long folderId,
            @Param("ownerId") Long ownerId);

    /**
     * アイテムをフォルダから外す。
     */
    @Modifying
    @Query("DELETE FROM ChatContactFolderItemEntity e WHERE e.itemType = :itemType AND e.itemId = :itemId")
    void deleteByItemTypeAndItemId(
            @Param("itemType") FolderItemType itemType,
            @Param("itemId") Long itemId);

    /**
     * 指定ユーザー（フォルダ所有者）配下の既存割り当てをアイテム種別×アイテムIDで取得する。
     *
     * <p>BOLA対策: フォルダ所有者を問わずに検索すると、他人のフォルダの同一 itemType/itemId の行を
     * 取得・削除してしまう。リクエストユーザー起点の操作（割り当て・解除・属性更新）は必ずこれを使う。</p>
     */
    @Query("SELECT i FROM ChatContactFolderItemEntity i " +
            "JOIN ChatContactFolderEntity f ON i.folderId = f.id " +
            "WHERE f.userId = :userId AND i.itemType = :itemType AND i.itemId = :itemId")
    Optional<ChatContactFolderItemEntity> findByFolderOwnerAndItemTypeAndItemId(
            @Param("userId") Long userId,
            @Param("itemType") FolderItemType itemType,
            @Param("itemId") Long itemId);

    /**
     * 指定ユーザー（フォルダ所有者）配下の既存割り当てをアイテム種別×アイテムIDで削除する。
     *
     * <p>BOLA対策: {@link #deleteByItemTypeAndItemId} はフォルダ所有者を問わずグローバルに
     * 削除するため、そのまま assignItem/bulkAssignItems の「1アイテム1フォルダ」制約実装に
     * 使うと他人のフォルダから同一 itemType/itemId の行を黙って退避（eviction）させてしまう。
     * owner-scoped 版はリクエストユーザー自身のフォルダ配下の行のみを削除対象にする。</p>
     */
    @Modifying
    @Query("DELETE FROM ChatContactFolderItemEntity e WHERE e.itemType = :itemType AND e.itemId = :itemId " +
            "AND e.folderId IN (SELECT f.id FROM ChatContactFolderEntity f WHERE f.userId = :userId)")
    void deleteByFolderOwnerAndItemTypeAndItemId(
            @Param("userId") Long userId,
            @Param("itemType") FolderItemType itemType,
            @Param("itemId") Long itemId);

    /**
     * 指定ユーザーの連絡先フォルダに対象アイテムが登録されているか確認する（DM受信制限チェック用）。
     */
    @Query("SELECT COUNT(i) > 0 FROM ChatContactFolderItemEntity i " +
            "JOIN ChatContactFolderEntity f ON i.folderId = f.id " +
            "WHERE f.userId = :userId AND i.itemType = :itemType AND i.itemId = :itemId")
    boolean existsByFolderOwnerAndItemTypeAndItemId(
            @Param("userId") Long userId,
            @Param("itemType") FolderItemType itemType,
            @Param("itemId") Long itemId);

    /**
     * {@code ownerIds} のうち、自分のフォルダに {@code itemId} を {@code itemType} として登録している利用者の ID を返す。
     * {@code item_id} に索引が無いので、所有者からフォルダ・行をたどる。{@code ownerIds} は空にしないこと。
     */
    @Query("SELECT f.userId FROM ChatContactFolderEntity f " +
            "JOIN ChatContactFolderItemEntity i ON i.folderId = f.id " +
            "WHERE f.userId IN :ownerIds AND i.itemType = :itemType AND i.itemId = :itemId")
    List<Long> findOwnerIdsRegisteringItem(
            @Param("ownerIds") Collection<Long> ownerIds,
            @Param("itemType") FolderItemType itemType,
            @Param("itemId") Long itemId);

    /**
     * {@code itemIds} のうち、{@code userId} のフォルダに {@code itemType} として登録されている ID を返す。
     * {@code itemIds} は空にしないこと。
     */
    @Query("SELECT i.itemId FROM ChatContactFolderItemEntity i " +
            "JOIN ChatContactFolderEntity f ON i.folderId = f.id " +
            "WHERE f.userId = :userId AND i.itemType = :itemType AND i.itemId IN :itemIds")
    List<Long> findRegisteredItemIds(
            @Param("userId") Long userId,
            @Param("itemType") FolderItemType itemType,
            @Param("itemIds") Collection<Long> itemIds);

    /** 強匿名化専用。対象利用者の行を論理削除済みも含めて物理削除する。 */
    @Modifying
    @Query(value = "DELETE FROM chat_contact_folder_items WHERE folder_id IN (SELECT id FROM chat_contact_folders WHERE user_id = :userId)", nativeQuery = true)
    int deleteAllByFolderOwnerIncludingDeleted(@Param("userId") Long userId);
}
