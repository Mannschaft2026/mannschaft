package com.mannschaft.app.payment.service;

import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.payment.BlogPostContentGateResolver;
import com.mannschaft.app.social.announcement.AnnouncementFeedEntity;
import com.mannschaft.app.social.announcement.AnnouncementFeedRepository;
import com.mannschaft.app.social.announcement.AnnouncementScopeType;
import com.mannschaft.app.social.announcement.payment.AnnouncementContentGateResolver;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.service.TeamService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.time.Clock;
import java.time.ZoneId;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ContentGateResolverLifecycleTest {

    private static Clock fixedClock() {
        return Clock.fixed(LocalDateTime.of(2026, 8, 28, 12, 0)
                .atZone(ZoneId.systemDefault()).toInstant(), ZoneId.systemDefault());
    }

    @Mock private BlogPostRepository blogPostRepository;
    @Mock private AnnouncementFeedRepository announcementFeedRepository;
    @Mock private TeamService teamService;
    @Mock private OrganizationService organizationService;

    @Test
    void blogPostResolverReturnsActualScopeAndRejectsDeletedOrMissing() {
        BlogPostContentGateResolver resolver = new BlogPostContentGateResolver(blogPostRepository, teamService, organizationService);
        BlogPostEntity post = BlogPostEntity.builder().id(10L).teamId(3L).organizationId(null)
                .authorId(8L).build();
        when(blogPostRepository.findById(10L)).thenReturn(Optional.of(post));
        assertThat(resolver.resolveForAccess(10L)).get().satisfies(target -> {
            assertThat(target.contentId()).isEqualTo(10L);
            assertThat(target.teamId()).isEqualTo(3L);
            assertThat(target.organizationId()).isNull();
        });

        BlogPostEntity deleted = post.toBuilder().deletedAt(LocalDateTime.now()).build();
        when(blogPostRepository.findById(11L)).thenReturn(Optional.of(deleted));
        when(blogPostRepository.findById(12L)).thenReturn(Optional.empty());
        assertThat(resolver.resolveForAccess(11L)).isEmpty();
        assertThat(resolver.resolveForAccess(12L)).isEmpty();
    }

    @Test
    void announcementResolverUsesFixedLifecycleBoundaryAndActualScope() {
        LocalDateTime now = LocalDateTime.of(2026, 8, 28, 12, 0);
        AnnouncementContentGateResolver resolver = new AnnouncementContentGateResolver(announcementFeedRepository, fixedClock());
        AnnouncementFeedEntity base = AnnouncementFeedEntity.builder().id(20L)
                .scopeType(AnnouncementScopeType.TEAM).scopeId(4L).sourceDeletedAt(null).build();
        when(announcementFeedRepository.findById(20L)).thenReturn(Optional.of(base));
        assertThat(resolver.resolveForAccess(20L)).get().satisfies(target -> {
            assertThat(target.teamId()).isEqualTo(4L);
            assertThat(target.organizationId()).isNull();
        });

        when(announcementFeedRepository.findById(21L)).thenReturn(Optional.of(base.toBuilder()
                .expiresAt(now.minusNanos(1)).build()));
        when(announcementFeedRepository.findById(22L)).thenReturn(Optional.of(base.toBuilder()
                .expiresAt(now).build()));
        when(announcementFeedRepository.findById(23L)).thenReturn(Optional.of(base.toBuilder()
                .expiresAt(now.plusDays(1)).build()));
        when(announcementFeedRepository.findById(24L)).thenReturn(Optional.of(base.toBuilder()
                .sourceDeletedAt(now.minusDays(1)).build()));
        when(announcementFeedRepository.findById(25L)).thenReturn(Optional.empty());
        assertThat(resolver.resolveForAccess(21L)).isEmpty();
        assertThat(resolver.resolveForAccess(22L)).isEmpty();
        assertThat(resolver.resolveForAccess(23L)).isPresent();
        assertThat(resolver.resolveForAccess(24L)).isEmpty();
        assertThat(resolver.resolveForAccess(25L)).isEmpty();
    }

    @Test
    void announcementOrganizationScopeIsPreserved() {
        AnnouncementContentGateResolver resolver = new AnnouncementContentGateResolver(announcementFeedRepository, fixedClock());
        AnnouncementFeedEntity feed = AnnouncementFeedEntity.builder().id(30L)
                .scopeType(AnnouncementScopeType.ORGANIZATION).scopeId(9L).build();
        when(announcementFeedRepository.findById(30L)).thenReturn(Optional.of(feed));
        assertThat(resolver.resolveForAccess(30L)).get().satisfies(target -> {
            assertThat(target.teamId()).isNull();
            assertThat(target.organizationId()).isEqualTo(9L);
        });
    }

    // ── CMP-261125-2120 範囲B: Resolver の存在オラクル封じ ──────────────────────────────

    @Test
    @org.junit.jupiter.api.DisplayName("[P3] POST Resolver: PROVISIONED チームの記事は空（ACTIVE チームの記事は解決する）")
    void p3BlogPostResolverExcludesProvisionedTeam() {
        BlogPostContentGateResolver resolver =
                new BlogPostContentGateResolver(blogPostRepository, teamService, organizationService);
        BlogPostEntity provisioned = BlogPostEntity.builder().id(40L).teamId(5L).authorId(8L).build();
        BlogPostEntity active = BlogPostEntity.builder().id(41L).teamId(6L).authorId(8L).build();
        when(blogPostRepository.findById(40L)).thenReturn(Optional.of(provisioned));
        when(blogPostRepository.findById(41L)).thenReturn(Optional.of(active));
        lenient().when(teamService.isProvisioned(5L)).thenReturn(true);
        lenient().when(teamService.isProvisioned(6L)).thenReturn(false);

        assertThat(resolver.resolveForAccess(40L)).isEmpty();
        assertThat(resolver.resolveForAccess(41L)).get()
                .extracting(t -> t.teamId()).isEqualTo(6L);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("[P3] POST Resolver: PROVISIONED 組織の記事は空（ACTIVE 組織の記事は解決する）")
    void p3BlogPostResolverExcludesProvisionedOrganization() {
        BlogPostContentGateResolver resolver =
                new BlogPostContentGateResolver(blogPostRepository, teamService, organizationService);
        BlogPostEntity provisioned = BlogPostEntity.builder().id(42L).organizationId(9L).authorId(8L).build();
        BlogPostEntity active = BlogPostEntity.builder().id(43L).organizationId(10L).authorId(8L).build();
        when(blogPostRepository.findById(42L)).thenReturn(Optional.of(provisioned));
        when(blogPostRepository.findById(43L)).thenReturn(Optional.of(active));
        lenient().when(organizationService.isProvisioned(9L)).thenReturn(true);
        lenient().when(organizationService.isProvisioned(10L)).thenReturn(false);

        assertThat(resolver.resolveForAccess(42L)).isEmpty();
        assertThat(resolver.resolveForAccess(43L)).get()
                .extracting(t -> t.organizationId()).isEqualTo(10L);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("[P3] POST Resolver: PROVISIONED 判定の例外は空に倒す（fail-closed）")
    void p3BlogPostResolverProvisionedCheckFailureIsEmpty() {
        BlogPostContentGateResolver resolver =
                new BlogPostContentGateResolver(blogPostRepository, teamService, organizationService);
        when(blogPostRepository.findById(44L)).thenReturn(Optional.of(
                BlogPostEntity.builder().id(44L).teamId(5L).authorId(8L).build()));
        lenient().when(teamService.isProvisioned(5L)).thenThrow(new IllegalStateException("db down"));

        // 例外を外へ出す（呼び出し側 check() が 404 に畳む）か空にするかは実装に委ねるが、「解決できた」にはしない
        Optional<com.mannschaft.app.payment.spi.ContentGateTarget> resolved;
        try {
            resolved = resolver.resolveForAccess(44L);
        } catch (IllegalStateException e) {
            resolved = Optional.empty();
        }
        assertThat(resolved).isEmpty();
        org.mockito.Mockito.verify(teamService).isProvisioned(5L);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("[N7] ANNOUNCEMENT Resolver: startsAt が未来なら空（現在・過去・未設定は解決する）")
    void n7AnnouncementResolverHidesNotYetStarted() {
        LocalDateTime now = LocalDateTime.of(2026, 8, 28, 12, 0);
        AnnouncementContentGateResolver resolver =
                new AnnouncementContentGateResolver(announcementFeedRepository, fixedClock());
        AnnouncementFeedEntity base = AnnouncementFeedEntity.builder().id(50L)
                .scopeType(AnnouncementScopeType.TEAM).scopeId(4L).build();
        when(announcementFeedRepository.findById(50L)).thenReturn(Optional.of(base.toBuilder()
                .startsAt(now.plusNanos(1)).build()));
        when(announcementFeedRepository.findById(51L)).thenReturn(Optional.of(base.toBuilder()
                .startsAt(now.plusDays(1)).build()));
        when(announcementFeedRepository.findById(52L)).thenReturn(Optional.of(base.toBuilder()
                .startsAt(now).build()));
        when(announcementFeedRepository.findById(53L)).thenReturn(Optional.of(base.toBuilder()
                .startsAt(now.minusDays(1)).build()));
        when(announcementFeedRepository.findById(54L)).thenReturn(Optional.of(base.toBuilder()
                .startsAt(null).build()));

        assertThat(resolver.resolveForAccess(50L)).isEmpty();
        assertThat(resolver.resolveForAccess(51L)).isEmpty();
        assertThat(resolver.resolveForAccess(52L)).isPresent();
        assertThat(resolver.resolveForAccess(53L)).isPresent();
        assertThat(resolver.resolveForAccess(54L)).isPresent();
    }
}
