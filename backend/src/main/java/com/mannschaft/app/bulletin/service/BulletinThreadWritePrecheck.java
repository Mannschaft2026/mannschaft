package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.BulletinErrorCode;
import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.tournament.ContactSpaceScopeType;
import com.mannschaft.app.tournament.service.TournamentContactAccessService;
import com.mannschaft.app.village.service.VillageBulletinAccessService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.UUID;

/** 書込前の認可・帰属・状態確認。作者照会と同じく業務取引の外で実行する。 */
@Service
@RequiredArgsConstructor
public class BulletinThreadWritePrecheck {
    public enum Operation { EDIT, MODERATE, ARCHIVE, MOVE }

    private final BulletinThreadRepository repository;
    private final BulletinSurveyDraftGate draftGate;
    private final BulletinAccessGuard accessGuard;
    private final BulletinCategoryService categoryService;
    private final BulletinArchiveFolderService folders;
    private final VillageBulletinAccessService villageAccess;
    private final TournamentContactAccessService tournamentAccess;

    /** チーム・組織の掲示板へ移行するとき、親のロックより先に作成資格を確かめる。 */
    public void requireCreate(ScopeType type, Long scopeId, Long userId, Long categoryId) {
        accessGuard.checkMembershipForWrite(userId, type, scopeId);
        String minimumRole = categoryId == null ? null
                : categoryService.findCategoryOrThrow(type, scopeId, categoryId).getPostMinRole();
        accessGuard.requireCanCreateThread(userId, type, scopeId, minimumRole);
    }

    public Long scoped(ScopeType type, Long scopeId, Long threadId, Long userId,
                       Operation operation, boolean archive, UUID folderId) {
        accessGuard.checkScopeContentAccess(userId, type, scopeId);
        if (operation != Operation.EDIT) accessGuard.requireManageContent(userId, type, scopeId);
        BulletinThreadEntity entity = repository.findByIdAndScopeTypeAndScopeId(threadId, type, scopeId)
                .orElseThrow(() -> new BusinessException(BulletinErrorCode.THREAD_NOT_FOUND));
        draftGate.requireVisible(entity, BulletinErrorCode.THREAD_NOT_FOUND);
        if (operation == Operation.EDIT) {
            boolean owner = entity.getAuthorId() != null && entity.getAuthorId().equals(userId);
            boolean admin = accessGuard.isAdminOrAbove(userId, type, scopeId);
            if (!owner && !admin) throw new BusinessException(BulletinErrorCode.NOT_AUTHOR);
            if (Boolean.TRUE.equals(entity.getIsLocked()) && !admin)
                throw new BusinessException(BulletinErrorCode.THREAD_LOCKED);
        }
        if (operation == Operation.MOVE && !Boolean.TRUE.equals(entity.getIsArchived()))
            throw new BusinessException(BulletinErrorCode.THREAD_NOT_ARCHIVED);
        if (folderId != null && (operation == Operation.MOVE || (operation == Operation.ARCHIVE && archive)))
            folders.validateFolderInScope(type, scopeId, folderId);
        return entity.getAuthorId();
    }

    public Long global(Long threadId, Long userId, boolean edit) {
        BulletinThreadEntity entity = repository.findById(threadId)
                .orElseThrow(() -> new BusinessException(BulletinErrorCode.THREAD_NOT_FOUND));
        draftGate.requireVisible(entity, BulletinErrorCode.THREAD_NOT_FOUND);
        ScopeType type = entity.getScopeType();
        boolean owner = entity.getAuthorId() != null && entity.getAuthorId().equals(userId);
        if (type == ScopeType.TOURNAMENT || type == ScopeType.TOURNAMENT_DIVISION) {
            if (!edit || !owner) tournamentAccess.checkPost(type == ScopeType.TOURNAMENT
                    ? ContactSpaceScopeType.TOURNAMENT : ContactSpaceScopeType.TOURNAMENT_DIVISION,
                    entity.getScopeId(), userId);
        } else if (type == ScopeType.VILLAGE) {
            if (!edit || !owner || Boolean.TRUE.equals(entity.getIsLocked()))
                villageAccess.checkVillageBulletinModerator(entity.getScopeVillageId(), userId);
        } else {
            return scoped(type, entity.getScopeId(), threadId, userId,
                    edit ? Operation.EDIT : Operation.MODERATE, false, null);
        }
        return entity.getAuthorId();
    }
}
