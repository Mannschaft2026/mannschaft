package com.mannschaft.app.timeline.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.timeline.PostScopeType;
import com.mannschaft.app.timeline.PostStatus;
import com.mannschaft.app.timeline.TimelineErrorCode;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import com.mannschaft.app.timeline.repository.TimelinePostRepository;
import com.mannschaft.app.timeline.service.TimelinePostAccessGuard.ManagementOperation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

/**
 * {@link TimelinePostAccessGuard} の単体試験（CMP-261216-0924）。
 *
 * <p>旧試験は「MEMBER 本人は MANAGE_POSTS が無いと編集不可」「ADMIN・DEPUTY は他人の投稿を編集可」を固定していたが、
 * マスター裁定 D5（本人は権限なしで編集可・編集は本人のみ）に合わせて期待を書き換えた。</p>
 */
@ExtendWith(MockitoExtension.class)
class TimelinePostAccessGuardTest {

    @Mock TimelinePostRepository postRepository;
    @Mock TimelinePostVisibilityAccessGuard postVisibilityGuard;
    @Mock ScopeContentAccessGate gate;
    @InjectMocks TimelinePostAccessGuard guard;

    private static final Long OWNER = 1L;
    private static final Long OTHER = 2L;
    private static final Long TEAM = 10L;

    private TimelinePostEntity teamPost(PostStatus status) {
        return TimelinePostEntity.builder().scopeType(PostScopeType.TEAM).scopeId(TEAM).userId(OWNER)
                .status(status).content("c").build();
    }

    @Test
    @DisplayName("D5: 在籍する本人は MANAGE_POSTS なしで自分の投稿を編集できる（権限照会をしない）")
    void ownerMemberCanEditWithoutManagePosts() {
        given(gate.isMemberForWrite(OWNER, TEAM, "TEAM")).willReturn(true);
        assertThatCode(() -> guard.checkCanEdit(OWNER, teamPost(PostStatus.PUBLISHED))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("AC-6: 他人の投稿は管理権限があっても編集できない（管理権限を照会せずに 403）")
    void othersPostCannotBeEdited() {
        assertThatThrownBy(() -> guard.checkCanEdit(OTHER, teamPost(PostStatus.PUBLISHED)))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode()).isEqualTo(TimelineErrorCode.NOT_POST_OWNER);
    }

    @Test
    @DisplayName("AC-10: 本人でも HIDDEN は編集できない")
    void hiddenCannotBeEditedByOwner() {
        assertThatThrownBy(() -> guard.checkCanEdit(OWNER, teamPost(PostStatus.HIDDEN)))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("AC-8: 本人でも管理資格が無ければ TEAM のピン留めは 403")
    void ownerCannotPinWithoutManagerRole() {
        given(gate.isMemberForWrite(OWNER, TEAM, "TEAM")).willReturn(true);
        given(gate.hasScopeAdminOrPermission(OWNER, TEAM, "TEAM", "MANAGE_POSTS")).willReturn(false);
        assertThatThrownBy(() -> guard.checkCanPin(OWNER, teamPost(PostStatus.PUBLISHED)))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("AC-7: 在籍を外れて user_roles だけが残った管理者は他人の投稿を削除できない")
    void roleOnlyFormerAdminCannotDelete() {
        given(gate.isMemberForWrite(OTHER, TEAM, "TEAM")).willReturn(false);
        assertThatThrownBy(() -> guard.checkCanDelete(OTHER, teamPost(PostStatus.PUBLISHED)))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("D3: 見えない投稿でも本人の削除は到達できるが、編集は不在と同じ 404")
    void invisibleOwnPost_deleteReachable_editNotFound() {
        TimelinePostEntity post = teamPost(PostStatus.PUBLISHED);
        given(postRepository.findById(5L)).willReturn(Optional.of(post));
        given(postVisibilityGuard.isVisible(post, OWNER)).willReturn(false);
        assertThatCode(() -> guard.requireReachableForManagement(5L, OWNER, ManagementOperation.DELETE))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> guard.requireReachableForManagement(5L, OWNER, ManagementOperation.EDIT))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode()).isEqualTo(TimelineErrorCode.POST_NOT_FOUND);
    }

    @Test
    @DisplayName("判定順 1: 不在は POST_NOT_FOUND")
    void absentIsNotFound() {
        given(postRepository.findById(5L)).willReturn(Optional.empty());
        assertThatThrownBy(() -> guard.requireReachableForManagement(5L, OWNER, ManagementOperation.PIN))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode()).isEqualTo(TimelineErrorCode.POST_NOT_FOUND);
        assertThat(ManagementOperation.values()).hasSize(3);
    }
}
