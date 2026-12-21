package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.dto.BlogScopeSettingsResponse;
import com.mannschaft.app.cms.dto.UpdateBlogScopeSettingsRequest;
import com.mannschaft.app.cms.entity.BlogScopeSettingsEntity;
import com.mannschaft.app.cms.repository.BlogScopeSettingsRepository;
import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * CMP-261207-0833: {@link BlogScopeSettingsService} の既定値・version 照合・承認不要の読み出し。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261207-0833 BlogScopeSettingsService")
class BlogScopeSettingsServiceTest {

    @Mock
    private BlogScopeSettingsRepository repository;
    @InjectMocks
    private BlogScopeSettingsService service;

    @Test
    @DisplayName("行が無いチームは OFF・version 0、承認不要の読み出しも false")
    void 行が無ければ既定値() {
        given(repository.findByTeamId(1L)).willReturn(Optional.empty());

        BlogScopeSettingsResponse response = service.get(true, 1L);

        assertThat(response.getPublicationAutoApprove()).isFalse();
        assertThat(response.getVersion()).isZero();
        assertThat(service.isPublicationAutoApprove(true, 1L)).isFalse();
    }

    @Test
    @DisplayName("組織の行が ON なら承認不要の読み出しは true（組織はチームの列を見ない）")
    void 組織の行を読む() {
        given(repository.findByOrganizationId(2L)).willReturn(Optional.of(
                BlogScopeSettingsEntity.builder().organizationId(2L).publicationAutoApprove(true).build()));

        assertThat(service.isPublicationAutoApprove(false, 2L)).isTrue();
        verify(repository, never()).findByTeamId(any());
    }

    @Test
    @DisplayName("行が無いとき version 0 なら組織の行を作る（team_id は null）")
    void 初回保存() {
        given(repository.findByOrganizationId(2L)).willReturn(Optional.empty());
        given(repository.saveAndFlush(any())).willAnswer(inv -> inv.getArgument(0));

        BlogScopeSettingsResponse response = service.update(false, 2L, 9L, new UpdateBlogScopeSettingsRequest(true, 0));

        ArgumentCaptor<BlogScopeSettingsEntity> captor = ArgumentCaptor.forClass(BlogScopeSettingsEntity.class);
        verify(repository).saveAndFlush(captor.capture());
        assertThat(captor.getValue().getOrganizationId()).isEqualTo(2L);
        assertThat(captor.getValue().getTeamId()).isNull();
        assertThat(response.getPublicationAutoApprove()).isTrue();
    }

    @Test
    @DisplayName("version 不一致（行なしで 1・行ありで古い値）は 409 CMS_009 で保存しない")
    void version不一致() {
        given(repository.findByTeamId(1L)).willReturn(Optional.empty());
        assertThatThrownBy(() -> service.update(true, 1L, 9L, new UpdateBlogScopeSettingsRequest(true, 1)))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(CmsErrorCode.VERSION_CONFLICT));

        given(repository.findByTeamId(3L)).willReturn(Optional.of(
                BlogScopeSettingsEntity.builder().teamId(3L).version(4).build()));
        assertThatThrownBy(() -> service.update(true, 3L, 9L, new UpdateBlogScopeSettingsRequest(true, 3)))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(CmsErrorCode.VERSION_CONFLICT));
        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("初回保存の同時実行（一意キー違反）は 409 CMS_009 に写す")
    void 初回保存の競合() {
        given(repository.findByTeamId(1L)).willReturn(Optional.empty());
        given(repository.saveAndFlush(any())).willThrow(new DataIntegrityViolationException("uq_bss_team"));

        assertThatThrownBy(() -> service.update(true, 1L, 9L, new UpdateBlogScopeSettingsRequest(true, 0)))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(CmsErrorCode.VERSION_CONFLICT));
    }
}
