package com.mannschaft.app.timeline.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard;
import com.mannschaft.app.common.featuregate.FeatureGateErrorCode;
import com.mannschaft.app.timeline.PostScopeType;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import com.mannschaft.app.timeline.repository.TimelinePostRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

@ExtendWith(MockitoExtension.class)
@DisplayName("TimelinePostScopeGate（陣 A3-5）")
class TimelinePostScopeGateTest {

    private static final Long POST_ID = 7L;
    private static final Long USER_ID = 100L;

    @Mock
    private ExtendedScopeTypeGuard scopeTypeGuard;
    @Mock
    private TimelinePostRepository postRepository;
    @Mock
    private TimelinePostVisibilityAccessGuard postVisibilityGuard;

    private TimelinePostScopeGate gate() {
        return new TimelinePostScopeGate(scopeTypeGuard, postRepository, postVisibilityGuard);
    }

    private TimelinePostEntity post(PostScopeType type) {
        return TimelinePostEntity.builder().id(POST_ID).scopeType(type).build();
    }

    @Test
    @DisplayName("閉鎖中、村の投稿が見える人には FEATURE_GATE_001 を投げる")
    void 見える人には閉鎖の403() {
        TimelinePostEntity post = post(PostScopeType.VILLAGE);
        given(scopeTypeGuard.shouldExcludeOutOfScope()).willReturn(true);
        given(postRepository.findById(POST_ID)).willReturn(Optional.of(post));
        given(postVisibilityGuard.isVisible(post, USER_ID)).willReturn(true);
        Mockito.doThrow(new BusinessException(FeatureGateErrorCode.FEATURE_GATE_001))
                .when(scopeTypeGuard).requireInScope(PostScopeType.VILLAGE);

        assertThatThrownBy(() -> gate().requireOpenForViewer(POST_ID, USER_ID))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(FeatureGateErrorCode.FEATURE_GATE_001));
    }

    @Test
    @DisplayName("見えない人（L1）・不在・範囲内・未認証は何も投げない（従来の応答に任せる）")
    void 見えない人は素通し() {
        TimelinePostEntity village = post(PostScopeType.VILLAGE);
        given(scopeTypeGuard.shouldExcludeOutOfScope()).willReturn(true);
        given(postRepository.findById(POST_ID)).willReturn(Optional.of(village));
        given(postVisibilityGuard.isVisible(village, USER_ID)).willReturn(false);
        given(postRepository.findById(8L)).willReturn(Optional.empty());
        given(postRepository.findById(9L)).willReturn(Optional.of(post(PostScopeType.TEAM)));

        assertThatCode(() -> {
            gate().requireOpenForViewer(POST_ID, USER_ID);
            gate().requireOpenForViewer(8L, USER_ID);
            gate().requireOpenForViewer(9L, USER_ID);
            gate().requireOpenForViewer(POST_ID, null);
        }).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("開放中は投稿を引きもしない")
    void 開放中は何もしない() {
        given(scopeTypeGuard.shouldExcludeOutOfScope()).willReturn(false);

        gate().requireOpenForViewer(POST_ID, USER_ID);

        Mockito.verifyNoInteractions(postRepository);
    }

    @Test
    @DisplayName("H-new1: 書き込み経路では、村を抜けて見えなくなった投稿の本人にも FEATURE_GATE_001")
    void 書き込みは見えない本人にも閉鎖の403() {
        TimelinePostEntity post = TimelinePostEntity.builder().id(POST_ID).userId(USER_ID)
                .scopeType(PostScopeType.VILLAGE).build();
        given(scopeTypeGuard.shouldExcludeOutOfScope()).willReturn(true);
        given(postRepository.findById(POST_ID)).willReturn(Optional.of(post));
        Mockito.doThrow(new BusinessException(FeatureGateErrorCode.FEATURE_GATE_001))
                .when(scopeTypeGuard).requireInScope(PostScopeType.VILLAGE);

        assertThatThrownBy(() -> gate().requireOpenForWriter(POST_ID, USER_ID))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(FeatureGateErrorCode.FEATURE_GATE_001));
    }

    @Test
    @DisplayName("H-new1: 読み取り経路では見えない本人は素通し（従来の応答）、書き込みでも本人以外で見えない人は素通し")
    void 見えない本人の読み取りと見えない他人の書き込みは素通し() {
        TimelinePostEntity post = TimelinePostEntity.builder().id(POST_ID).userId(USER_ID)
                .scopeType(PostScopeType.VILLAGE).build();
        given(scopeTypeGuard.shouldExcludeOutOfScope()).willReturn(true);
        given(postRepository.findById(POST_ID)).willReturn(Optional.of(post));
        given(postVisibilityGuard.isVisible(post, USER_ID)).willReturn(false);
        given(postVisibilityGuard.isVisible(post, 999L)).willReturn(false);

        assertThatCode(() -> {
            gate().requireOpenForViewer(POST_ID, USER_ID);
            gate().requireOpenForWriter(POST_ID, 999L);
        }).doesNotThrowAnyException();
        Mockito.verify(scopeTypeGuard, Mockito.never()).requireInScope(Mockito.any());
    }
}
