package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.media.BlogBodyMediaResolver;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.payment.dto.GateCheckResponse;
import com.mannschaft.app.payment.service.PaymentGateService;
import com.mannschaft.app.team.service.TeamService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CMP-261124-0159 PR-Z: 下書きのプレビュートークンの親チーム上限（殿の裁定・F00 §20.5.3）。
 *
 * <p>所属チームが非公開なら、正式メンバー以上でログインしている閲覧者だけに見せ、それ以外（未ログインを含む）は
 * 不在のトークンと同一の 404 CMS_001。判定は門の区分 (b)（{@code isBeyondTeamContentCap}。SYSTEM_ADMIN も免除しない）。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("CMP-261124-0159 PR-Z 下書きプレビューの親チーム上限")
class BlogPreviewQueryServiceMembersOnlyCapTest {

    private static final String TOKEN = "A".repeat(43);
    private static final Long TEAM = 501L;
    private static final Long VIEWER = 7L;

    @Mock private BlogPostRepository postRepository;
    @Mock private SecretTokenVault secretTokenVault;
    @Mock private TeamService teamService;
    @Mock private OrganizationService organizationService;
    @Mock private PaymentGateService paymentGateService;
    @Mock private BlogBodyMediaResolver blogBodyMediaResolver;
    @Mock private ScopeContentAccessGate scopeContentAccessGate;

    private BlogPreviewQueryService service;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-12T00:00:00Z"), ZoneId.of("Asia/Tokyo"));
        service = new BlogPreviewQueryService(postRepository, secretTokenVault, teamService, organizationService,
                paymentGateService, blogBodyMediaResolver, clock, scopeContentAccessGate);
        BlogPostEntity post = mock(BlogPostEntity.class);
        when(post.getId()).thenReturn(1L);
        when(post.getTeamId()).thenReturn(TEAM);
        when(post.getTitle()).thenReturn("下書き");
        when(post.getBody()).thenReturn("本文");
        when(post.getStatus()).thenReturn(PostStatus.DRAFT);
        when(post.getPreviewTokenExpiresAt()).thenReturn(LocalDateTime.now(clock).plusHours(1));
        when(secretTokenVault.hash(TOKEN)).thenReturn("h");
        when(postRepository.findByPreviewTokenHash("h")).thenReturn(Optional.of(post));
        GateCheckResponse gate = mock(GateCheckResponse.class);
        when(gate.isAccessible()).thenReturn(true);
        when(paymentGateService.checkAccess(any(), anyLong(), any(), any())).thenReturn(gate);
        when(blogBodyMediaResolver.resolveBody(any(), any(), any(), any())).thenAnswer(i -> i.getArgument(0));
    }

    @Test
    @DisplayName("非公開チームで上限を越える閲覧者（未ログインを含む）は不在のトークンと同一の 404 CMS_001 で、本文を評価しない")
    void 上限を越える閲覧者は不在と同一() {
        when(scopeContentAccessGate.isBeyondTeamContentCap(isNull(), eq(TEAM), eq("TEAM"))).thenReturn(true);
        when(scopeContentAccessGate.isBeyondTeamContentCap(eq(VIEWER), eq(TEAM), eq("TEAM"))).thenReturn(true);
        for (Long viewer : new Long[]{null, VIEWER}) {
            assertThatThrownBy(() -> service.getPreview(TOKEN, viewer))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(CmsErrorCode.POST_NOT_FOUND);
        }
        verify(paymentGateService, never()).checkAccess(any(), anyLong(), any(), any());
    }

    @Test
    @DisplayName("正式メンバー以上（上限の内側）・公開チームの閲覧者は従来どおり読める")
    void 上限の内側は従来どおり() {
        when(scopeContentAccessGate.isBeyondTeamContentCap(eq(VIEWER), eq(TEAM), eq("TEAM"))).thenReturn(false);
        assertThat(service.getPreview(TOKEN, VIEWER).title()).isEqualTo("下書き");
    }
}
