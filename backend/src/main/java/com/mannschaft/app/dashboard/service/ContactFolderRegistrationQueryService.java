package com.mannschaft.app.dashboard.service;

import com.mannschaft.app.dashboard.FolderItemType;
import com.mannschaft.app.dashboard.repository.ChatContactFolderItemRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/**
 * 連絡先フォルダの登録状況を他ドメインへ公開する読み取り専用の窓口。
 */
@Service
@RequiredArgsConstructor
public class ContactFolderRegistrationQueryService {

    private final ChatContactFolderItemRepository folderItemRepository;

    /**
     * {@code ownerIds} のうち、自分のフォルダに {@code contactUserId} を連絡先として登録している利用者を返す。
     *
     * @param ownerIds      候補の利用者（空なら照会しない）
     * @param contactUserId 登録されている側の利用者
     */
    public Set<Long> findOwnersRegistering(Collection<Long> ownerIds, Long contactUserId) {
        if (ownerIds.isEmpty()) {
            return Set.of();
        }
        return new HashSet<>(folderItemRepository.findOwnerIdsRegisteringItem(
                ownerIds, FolderItemType.CONTACT, contactUserId));
    }
}
