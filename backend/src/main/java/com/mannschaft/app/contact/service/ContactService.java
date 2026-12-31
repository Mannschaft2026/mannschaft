package com.mannschaft.app.contact.service;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.MediaUrlResolver;
import com.mannschaft.app.contact.ContactErrorCode;
import com.mannschaft.app.contact.dto.ContactResponse;
import com.mannschaft.app.contact.dto.ContactUserDto;
import com.mannschaft.app.contact.entity.ContactRequestEntity;
import com.mannschaft.app.contact.repository.ContactRequestRepository;
import com.mannschaft.app.dashboard.FolderItemType;
import com.mannschaft.app.dashboard.entity.ChatContactFolderEntity;
import com.mannschaft.app.dashboard.entity.ChatContactFolderItemEntity;
import com.mannschaft.app.dashboard.repository.ChatContactFolderItemRepository;
import com.mannschaft.app.dashboard.repository.ChatContactFolderRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 連絡先一覧・削除サービス。
 */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class ContactService {

    private final ChatContactFolderRepository folderRepository;
    private final ChatContactFolderItemRepository folderItemRepository;
    private final UserRepository userRepository;
    private final ContactRequestRepository contactRequestRepository;
    private final MediaUrlResolver mediaUrlResolver;

    /**
     * 連絡先一覧を取得する。
     * デフォルトフォルダ（全フォルダ）またはフォルダIDを指定して取得。
     *
     * <p><b>ここでは連絡先の関係を判定しない</b>（戻り値は関係の無い相手の氏名も含む）。判定は他ドメインを読むため
     * このトランザクションの外で行う必要があり、入口は {@link ContactListFacade} の 1 つだけにする。
     * そのため本メソッドは package-private である（public に戻さないこと。CMP-261231-2005）。</p>
     *
     * @param userId   取得するユーザーID
     * @param folderId フォルダID（null=全フォルダ）
     * @param q        キーワード検索（null=全件）
     * @return 連絡先一覧
     */
    List<ContactResponse> listContacts(Long userId, Long folderId, String q) {
        // ユーザーのフォルダ一覧を取得
        List<ChatContactFolderEntity> folders = folderRepository.findByUserIdOrderBySortOrder(userId);

        // 対象フォルダを絞り込み
        List<Long> targetFolderIds = folderId != null
                ? folders.stream().filter(f -> f.getId().equals(folderId)).map(ChatContactFolderEntity::getId).toList()
                : folders.stream().map(ChatContactFolderEntity::getId).toList();

        if (targetFolderIds.isEmpty()) {
            return List.of();
        }

        // フォルダID→フォルダ のマップ
        Map<Long, ChatContactFolderEntity> folderMap = folders.stream()
                .collect(Collectors.toMap(ChatContactFolderEntity::getId, f -> f));

        // 各フォルダの CONTACT アイテムを取得
        List<ChatContactFolderItemEntity> items = targetFolderIds.stream()
                .flatMap(fid -> folderItemRepository.findByFolderIdOrderByLastMessageAt(fid, userId).stream())
                .filter(item -> FolderItemType.CONTACT == item.getItemType())
                .toList();

        if (items.isEmpty()) {
            return List.of();
        }

        // ユーザー情報を一括取得
        List<Long> userIds = items.stream().map(ChatContactFolderItemEntity::getItemId).distinct().toList();
        Map<Long, UserEntity> userMap = userRepository.findAllById(userIds).stream()
                .collect(Collectors.toMap(UserEntity::getId, u -> u));

        return items.stream()
                .filter(item -> {
                    if (q == null || q.isBlank()) return true;
                    UserEntity u = userMap.get(item.getItemId());
                    if (u == null) return false;
                    String keyword = q.toLowerCase();
                    return (u.getLastName() + " " + u.getFirstName()).toLowerCase().contains(keyword)
                            || (u.getContactHandle() != null && u.getContactHandle().contains(keyword))
                            || (item.getCustomName() != null && item.getCustomName().toLowerCase().contains(keyword));
                })
                .map(item -> {
                    UserEntity u = userMap.get(item.getItemId());
                    return ContactResponse.builder()
                            .folderItemId(item.getId())
                            .folderId(item.getFolderId())
                            .user(u != null ? ContactUserDto.builder()
                                    .id(u.getId())
                                    .fullName(u.getLastName() + " " + u.getFirstName())
                                    .contactHandle(u.getContactHandle())
                                    .avatarUrl(mediaUrlResolver.resolve(u.getAvatarUrl()))
                                    .build() : null)
                            .customName(item.getCustomName())
                            .isPinned(item.getIsPinned())
                            .privateNote(item.getPrivateNote())
                            .addedAt(item.getCreatedAt())
                            .build();
                })
                .toList();
    }

    /**
     * 連絡先を削除する（自分のフォルダからのみ削除）。
     *
     * @param userId       操作するユーザーID
     * @param targetUserId 削除する連絡先のユーザーID
     */
    @Transactional
    public void deleteContact(Long userId, Long targetUserId) {
        // 自分のフォルダに登録されているか確認
        boolean exists = folderItemRepository.existsByFolderOwnerAndItemTypeAndItemId(
                userId, FolderItemType.CONTACT, targetUserId);
        if (!exists) {
            throw new BusinessException(ContactErrorCode.CONTACT_015);
        }
        // 削除
        removeContactFromFolder(userId, targetUserId);
    }

    /**
     * ユーザーAの連絡先フォルダからユーザーBを削除する（内部処理用）。
     */
    @Transactional
    public void removeContactFromFolder(Long ownerId, Long contactUserId) {
        // ownerId のフォルダから contactUserId の CONTACT アイテムを削除
        folderRepository.findByUserIdOrderBySortOrder(ownerId).forEach(folder -> {
            folderItemRepository.findByFolderId(folder.getId()).stream()
                    .filter(item -> FolderItemType.CONTACT == item.getItemType()
                            && contactUserId.equals(item.getItemId()))
                    .forEach(folderItemRepository::delete);
        });
    }

    /**
     * 連絡先を双方のデフォルトフォルダ（sort_order が最小のフォルダ）に追加する。
     * フォルダが存在しない場合はデフォルトフォルダを作成する。
     *
     * @param userA ユーザーAのID
     * @param userB ユーザーBのID
     */
    @Transactional
    public void addContactBidirectional(Long userA, Long userB) {
        addToDefaultFolder(userA, userB);
        addToDefaultFolder(userB, userA);
    }

    /**
     * ユーザーの連絡先フォルダにアイテムを追加する。
     * 既に追加済みの場合は何もしない。
     *
     * @return 今回追加した場合 true、既に追加済みなら false
     */
    @Transactional
    public boolean addToDefaultFolder(Long ownerId, Long contactUserId) {
        // 既に登録されているか確認
        boolean alreadyExists = folderItemRepository.existsByFolderOwnerAndItemTypeAndItemId(
                ownerId, FolderItemType.CONTACT, contactUserId);
        if (alreadyExists) return false;

        // デフォルトフォルダを取得または作成
        List<ChatContactFolderEntity> folders = folderRepository.findByUserIdOrderBySortOrder(ownerId);
        ChatContactFolderEntity folder;
        if (folders.isEmpty()) {
            folder = folderRepository.save(ChatContactFolderEntity.builder()
                    .userId(ownerId)
                    .name("連絡先")
                    .sortOrder(0)
                    .build());
        } else {
            folder = folders.get(0);
        }

        folderItemRepository.save(ChatContactFolderItemEntity.builder()
                .folderId(folder.getId())
                .itemType(FolderItemType.CONTACT)
                .itemId(contactUserId)
                .build());
        return true;
    }

    /**
     * 招待リンクの自動承認で成立した関係を {@code contact_requests} に記録する（CMP-261231-2005）。
     * 記録が連絡先の関係の根拠になるため、どちらかが自分側の行を削除しても関係は残る。
     *
     * <ul>
     *   <li>どちら向きの PENDING も承認する（関係が成立したので未処理の申請を残さない）。</li>
     *   <li>ただし同じ向きに ACCEPTED がある PENDING は触らない。{@code (requester_id, target_id, status)} の
     *       一意制約があるため ACCEPTED へ変えられず、CANCELLED へ変えるのも過去の CANCELLED 行と衝突しうる。
     *       関係は既存の ACCEPTED が示しているので、残しても判定に影響しない。</li>
     *   <li>ACCEPTED も PENDING も無いときだけ、使った人 → 発行者の ACCEPTED を新規に作る。</li>
     * </ul>
     *
     * @param userId   招待リンクを使ったユーザー
     * @param issuerId 招待リンクの発行者
     * @param tokenId  招待トークン ID
     */
    @Transactional
    public void recordInviteAcceptance(Long userId, Long issuerId, Long tokenId) {
        boolean recorded = acceptPendingOrFindAccepted(userId, issuerId);
        recorded = acceptPendingOrFindAccepted(issuerId, userId) || recorded;
        if (!recorded) {
            ContactRequestEntity request = ContactRequestEntity.builder()
                    .requesterId(userId)
                    .targetId(issuerId)
                    .sourceType("INVITE_URL")
                    .sourceId(tokenId)
                    .build();
            // 状態と応答日時は、申請の承認と同じ操作で設定する
            request.accept();
            contactRequestRepository.save(request);
        }
    }

    /**
     * 2 人の間の ACCEPTED を両向きとも削除する（ブロック時。CANCELLED への更新は一意制約に当たりうるので削除する）。
     * ブロックを解除しても戻らず、関係には再申請が必要（F04.8 §4.5）。
     */
    @Transactional
    public void removeAcceptedRelations(Long userA, Long userB) {
        contactRequestRepository.findByRequesterIdAndTargetIdAndStatus(userA, userB, "ACCEPTED")
                .ifPresent(contactRequestRepository::delete);
        contactRequestRepository.findByRequesterIdAndTargetIdAndStatus(userB, userA, "ACCEPTED")
                .ifPresent(contactRequestRepository::delete);
    }

    /** 指定の向きに ACCEPTED があるか、PENDING を承認して ACCEPTED にできれば true。 */
    private boolean acceptPendingOrFindAccepted(Long requesterId, Long targetId) {
        if (contactRequestRepository.findByRequesterIdAndTargetIdAndStatus(requesterId, targetId, "ACCEPTED")
                .isPresent()) {
            return true;
        }
        return contactRequestRepository.findByRequesterIdAndTargetIdAndStatus(requesterId, targetId, "PENDING")
                .map(pending -> {
                    pending.accept();
                    return true;
                })
                .orElse(false);
    }
}
