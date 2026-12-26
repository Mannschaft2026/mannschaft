package com.mannschaft.app.moderation.service;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.moderation.AppealStatus;
import com.mannschaft.app.moderation.ModerationExtMapper;
import com.mannschaft.app.moderation.dto.AdminAppealResponse;
import com.mannschaft.app.moderation.entity.ModerationAppealEntity;
import com.mannschaft.app.moderation.repository.ModerationAppealRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * {@link ModerationAppealAdminQueryService} の単体テスト。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ModerationAppealAdminQueryService 単体テスト")
class ModerationAppealAdminQueryServiceTest {

    private static final Long USER_ID = 100L;

    @Mock
    private ModerationAppealRepository appealRepository;

    @Mock
    private ModerationExtMapper mapper;

    @Mock
    private NameResolverService nameResolverService;

    @InjectMocks
    private ModerationAppealAdminQueryService service;

    @Test
    @DisplayName("正常系: 状態の指定が無ければ全件を取得し、申請者の表示名をページ単位で1回だけ解決する")
    void 全件を取得し表示名を一括解決する() {
        // given: 同じ申請者の2件と、名前を解決できない申請者の1件
        ModerationAppealEntity first = appeal(USER_ID, AppealStatus.PENDING);
        ModerationAppealEntity second = appeal(USER_ID, AppealStatus.INVITED);
        ModerationAppealEntity unresolved = appeal(101L, AppealStatus.REJECTED);
        Pageable pageable = PageRequest.of(0, 10);
        given(appealRepository.findAllByOrderByCreatedAtDescIdDesc(pageable))
                .willReturn(new PageImpl<>(List.of(first, second, unresolved), pageable, 3));
        given(nameResolverService.resolveUserDisplayNames(Set.of(USER_ID, 101L)))
                .willReturn(Map.of(USER_ID, "申請者"));
        given(mapper.toAdminAppealResponse(any(), any())).willAnswer(inv -> {
            ModerationAppealEntity e = inv.getArgument(0);
            return new AdminAppealResponse(1L, e.getUserId(), inv.getArgument(1), e.getReportId(),
                    e.getActionId(), e.getStatus(), e.getAppealReason(), null, null, null, null);
        });

        // when
        Page<AdminAppealResponse> result = service.getAppeals(null, pageable);

        // then
        assertThat(result.getContent()).extracting(AdminAppealResponse::getDisplayName)
                .containsExactly("申請者", "申請者", null);
        assertThat(result.getContent()).extracting(AdminAppealResponse::getStatus)
                .containsExactly(AppealStatus.PENDING, AppealStatus.INVITED, AppealStatus.REJECTED);
        assertThat(result.getTotalElements()).isEqualTo(3);
        verify(nameResolverService, times(1)).resolveUserDisplayNames(any());
    }

    @Test
    @DisplayName("正常系: 状態を指定するとその状態だけを検索する")
    void 状態を指定するとその状態だけを検索する() {
        // given
        Pageable pageable = PageRequest.of(0, 10);
        given(appealRepository.findByStatusOrderByCreatedAtDescIdDesc(AppealStatus.INVITED, pageable))
                .willReturn(new PageImpl<>(List.of(), pageable, 0));

        // when
        Page<AdminAppealResponse> result = service.getAppeals(AppealStatus.INVITED, pageable);

        // then
        assertThat(result.getContent()).isEmpty();
        verify(appealRepository, never()).findAllByOrderByCreatedAtDescIdDesc(any());
    }

    private static ModerationAppealEntity appeal(Long userId, AppealStatus status) {
        return ModerationAppealEntity.builder().userId(userId).reportId(10L).actionId(20L).status(status).build();
    }
}
