package com.mannschaft.app.filesharing.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.filesharing.FileSharingErrorCode;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.filesharing.repository.SharedFolderRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

/** 認可済みフォルダを、親スコープを保護した取引で検証して保存する。 */
@Component
@RequiredArgsConstructor
public class SharedFolderCreationWriter {

    private final ScopeLifecycleLockService locks;
    private final SharedFolderRepository folderRepository;
    private final SharedFolderAccessGuard folderAccessGuard;
    private final SharedFolderNameValidator folderNameValidator;

    @Transactional
    SharedFolderEntity create(SharedFolderEntity folder, Long scopeId, Optional<ExpectedGeneration> expected) {
        expected.ifPresent(scope -> locks.lockAndCheckGeneration(scope.kind(), scope.id(), scope.generation(),
                scope.rejectionCode()));
        if (folder.getParentId() != null) {
            SharedFolderEntity parent = folderRepository.findById(folder.getParentId())
                    .orElseThrow(() -> new BusinessException(FileSharingErrorCode.FOLDER_NOT_FOUND));
            folderAccessGuard.requireParentWithinScope(parent, folder.getScopeType(), scopeId);
        }
        folderNameValidator.requireUniqueAmongSiblings(folder);
        return folderRepository.save(folder);
    }
}
