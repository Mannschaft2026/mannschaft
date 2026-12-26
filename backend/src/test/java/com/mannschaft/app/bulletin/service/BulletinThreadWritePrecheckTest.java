package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BulletinThreadWritePrecheckTest {
    @Mock private BulletinThreadRepository repository;
    @Mock private BulletinAccessGuard access;
    @Mock private BulletinSurveyDraftGate draft;
    @Mock private BulletinArchiveFolderService folders;
    @InjectMocks private BulletinThreadWritePrecheck precheck;

    @Test
    void unarchivedThreadIsRejectedBeforeFolderLookup() {
        given(repository.findByIdAndScopeTypeAndScopeId(1L, ScopeType.TEAM, 2L))
                .willReturn(Optional.of(BulletinThreadEntity.builder().isArchived(false).build()));
        assertThatThrownBy(() -> precheck.scoped(ScopeType.TEAM, 2L, 1L, 3L,
                BulletinThreadWritePrecheck.Operation.MOVE, true, UUID.randomUUID()))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(folders);
    }

    @Test
    void invalidFolderIsRejectedBeforeAuthorCanBeResolved() {
        var folderId = UUID.randomUUID();
        given(repository.findByIdAndScopeTypeAndScopeId(1L, ScopeType.TEAM, 2L))
                .willReturn(Optional.of(BulletinThreadEntity.builder().isArchived(true).build()));
        var failure = new IllegalStateException("invalid folder");
        doThrow(failure).when(folders).validateFolderInScope(ScopeType.TEAM, 2L, folderId);
        assertThatThrownBy(() -> precheck.scoped(ScopeType.TEAM, 2L, 1L, 3L,
                BulletinThreadWritePrecheck.Operation.MOVE, true, folderId)).isSameAs(failure);
    }
}
