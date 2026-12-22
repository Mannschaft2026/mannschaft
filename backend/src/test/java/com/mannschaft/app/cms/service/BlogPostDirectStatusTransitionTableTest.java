package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.dto.PublishRequest;
import com.mannschaft.app.cms.dto.SelfReviewRequest;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CMP-261207-0832 チーム・組織の記事（直接記事）の状態遷移表（単体・試練）。
 *
 * <p>正本は F06.1「PATCH /api/v1/blog/posts/{id}/publish」の「全体の遷移表」（CMP-261206-2032 で確定）。
 * 表にある遷移だけを許し、表に無い遷移（同じ状態への遷移を含む）は 409 CMS_008 で、拒否したとき記事は変えない。
 * 旧ワークフローの残り（{@code PENDING_REVIEW}・{@code REJECTED}・{@code PENDING_SELF_REVIEW}）から出られるのは {@code DRAFT} だけで、
 * そのとき {@code published_at} は必ず消す（旧申請の予約で承認を迂回させない）。
 * 役割の判定（403）は書込の門が先に行うので、ここでは遷移だけを見る。</p>
 *
 * <p>個人ブログ（作者本人）の挙動は変えない（{@code UNPUBLISHED} が関わる遷移だけを検証する従来の規則のまま）。</p>
 */
@DisplayName("CMP-261207-0832 直接記事の状態遷移表（単体）")
class BlogPostDirectStatusTransitionTableTest {

    private static final LocalDateTime BASE = LocalDateTime.of(2026, 12, 7, 12, 0, 0);
    private static final LocalDateTime PAST = LocalDateTime.of(2026, 11, 1, 9, 0, 0);

    /** 仕様の遷移表（前の状態 → 許す後の状態）。 */
    private static final Map<PostStatus, Set<PostStatus>> TABLE = Map.of(
            PostStatus.DRAFT, EnumSet.of(PostStatus.PUBLISHED),
            PostStatus.PUBLISHED, EnumSet.of(PostStatus.ARCHIVED, PostStatus.DRAFT, PostStatus.UNPUBLISHED),
            PostStatus.ARCHIVED, EnumSet.of(PostStatus.PUBLISHED),
            PostStatus.UNPUBLISHED, EnumSet.of(PostStatus.PUBLISHED, PostStatus.DRAFT),
            PostStatus.PENDING_REVIEW, EnumSet.of(PostStatus.DRAFT),
            PostStatus.REJECTED, EnumSet.of(PostStatus.DRAFT),
            PostStatus.PENDING_SELF_REVIEW, EnumSet.of(PostStatus.DRAFT));

    enum Scope { TEAM, ORGANIZATION }

    static Stream<Arguments> allPairs() {
        return Arrays.stream(Scope.values()).flatMap(scope -> Arrays.stream(PostStatus.values())
                .flatMap(from -> Arrays.stream(PostStatus.values()).map(to -> Arguments.of(scope, from, to))));
    }

    private static BlogPostEntity post(Scope scope, PostStatus status) {
        return BlogPostEntity.builder()
                .teamId(scope == Scope.TEAM ? 1L : null)
                .organizationId(scope == Scope.ORGANIZATION ? 2L : null)
                .authorId(10L).title("記事").slug("s").body("本文")
                .postType(PostType.BLOG).visibility(Visibility.MEMBERS_ONLY)
                .status(status).publishedAt(status == PostStatus.DRAFT ? null : PAST)
                .readingTimeMinutes((short) 1)
                .build();
    }

    private static PublishRequest request(PostStatus to) {
        return new PublishRequest(to.name(), null, to == PostStatus.REJECTED ? "理由" : null);
    }

    @ParameterizedTest(name = "{0} {1} → {2}")
    @MethodSource("allPairs")
    @DisplayName("表にある遷移は通り、表に無い遷移は 409 CMS_008 で記事を変えない")
    void 遷移表(Scope scope, PostStatus from, PostStatus to) {
        BlogPostEntity entity = post(scope, from);
        PublishRequest request = request(to);

        if (TABLE.get(from).contains(to)) {
            BlogRanchNativeMutationRules.changeStatus(entity, request, BASE);
            assertThat(entity.getStatus()).as(from + " → " + to).isEqualTo(to);
        } else {
            assertThatThrownBy(() -> BlogRanchNativeMutationRules.changeStatus(entity, request, BASE))
                    .as(from + " → " + to)
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode().getCode())
                    .isEqualTo("CMS_008");
            assertThat(entity.getStatus()).as(from + " → " + to + " は記事を変えない").isEqualTo(from);
            assertThat(entity.getRejectionReason()).isNull();
        }
    }

    @Test
    @DisplayName("予約公開（DRAFT → PUBLISHED で未来の publishedAt）は表の DRAFT → PUBLISHED として通り、DRAFT のまま予約される")
    void 予約公開は通る() {
        BlogPostEntity entity = post(Scope.TEAM, PostStatus.DRAFT);

        BlogRanchNativeMutationRules.changeStatus(entity,
                new PublishRequest("PUBLISHED", BASE.plusDays(1), null), BASE);

        assertThat(entity.getStatus()).isEqualTo(PostStatus.DRAFT);
        assertThat(entity.getPublishedAt()).isEqualTo(BASE.plusDays(1));
    }

    @Test
    @DisplayName("個人ブログは従来どおり（ARCHIVED → DRAFT・DRAFT → ARCHIVED も通る。UNPUBLISHED の規則だけを検証）")
    void 個人ブログは従来どおり() {
        BlogPostEntity archived = BlogPostEntity.builder()
                .userId(10L).authorId(10L).title("記事").slug("s").body("本文")
                .postType(PostType.BLOG).visibility(Visibility.PUBLIC)
                .status(PostStatus.ARCHIVED).publishedAt(PAST).readingTimeMinutes((short) 1).build();
        BlogRanchNativeMutationRules.changeStatus(archived, request(PostStatus.DRAFT), BASE);
        assertThat(archived.getStatus()).isEqualTo(PostStatus.DRAFT);

        BlogPostEntity draft = BlogPostEntity.builder()
                .userId(10L).authorId(10L).title("記事").slug("s2").body("本文")
                .postType(PostType.BLOG).visibility(Visibility.PUBLIC)
                .status(PostStatus.DRAFT).readingTimeMinutes((short) 1).build();
        BlogRanchNativeMutationRules.changeStatus(draft, request(PostStatus.ARCHIVED), BASE);
        assertThat(draft.getStatus()).isEqualTo(PostStatus.ARCHIVED);

        BlogPostEntity personalDraft = BlogPostEntity.builder()
                .userId(10L).authorId(10L).title("記事").slug("s3").body("本文")
                .postType(PostType.BLOG).visibility(Visibility.PUBLIC)
                .status(PostStatus.DRAFT).readingTimeMinutes((short) 1).build();
        assertThatThrownBy(() -> BlogRanchNativeMutationRules.changeStatus(
                personalDraft, request(PostStatus.UNPUBLISHED), BASE))
                .extracting(e -> ((BusinessException) e).getErrorCode().getCode())
                .isEqualTo("CMS_008");
    }

    static Stream<Arguments> legacyStatesWithSchedule() {
        return Arrays.stream(Scope.values()).flatMap(scope -> Stream.of(
                PostStatus.PENDING_REVIEW, PostStatus.REJECTED, PostStatus.PENDING_SELF_REVIEW)
                .flatMap(from -> Stream.of(Arguments.of(scope, from, PAST), Arguments.of(scope, from, BASE.plusDays(3)))));
    }

    @ParameterizedTest(name = "{0} {1}（published_at={2}）→ DRAFT")
    @MethodSource("legacyStatesWithSchedule")
    @DisplayName("旧ワークフローの残りを DRAFT へ戻すと published_at は過去・未来とも必ず NULL（旧申請の予約で承認を迂回させない）")
    void 旧状態から下書きへ戻すと公開日時を消す(Scope scope, PostStatus from, LocalDateTime publishedAt) {
        BlogPostEntity entity = BlogPostEntity.builder()
                .teamId(scope == Scope.TEAM ? 1L : null)
                .organizationId(scope == Scope.ORGANIZATION ? 2L : null)
                .authorId(10L).title("記事").slug("s").body("本文")
                .postType(PostType.BLOG).visibility(Visibility.MEMBERS_ONLY)
                .status(from).publishedAt(publishedAt).readingTimeMinutes((short) 1).build();

        BlogRanchNativeMutationRules.changeStatus(entity, request(PostStatus.DRAFT), BASE);

        assertThat(entity.getStatus()).isEqualTo(PostStatus.DRAFT);
        assertThat(entity.getPublishedAt()).as(from + " → DRAFT").isNull();
    }

    @ParameterizedTest(name = "{0} {1} → PUBLISHED（publishedAt 指定）")
    @MethodSource("nonDraftPublishSources")
    @DisplayName("DRAFT 以外から PUBLISHED へ publishedAt を指定すると 400 COMMON_001（予約は DRAFT からだけ）。記事は変えない")
    void 下書き以外からの予約公開は400(Scope scope, PostStatus from) {
        BlogPostEntity entity = post(scope, from);
        LocalDateTime before = entity.getPublishedAt();

        assertThatThrownBy(() -> BlogRanchNativeMutationRules.changeStatus(entity,
                new PublishRequest("PUBLISHED", BASE.plusDays(1), null), BASE))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode().getCode())
                .isEqualTo("COMMON_001");
        assertThat(entity.getStatus()).isEqualTo(from);
        assertThat(entity.getPublishedAt()).isEqualTo(before);
    }

    static Stream<Arguments> nonDraftPublishSources() {
        return Arrays.stream(Scope.values()).flatMap(scope -> Stream.of(PostStatus.ARCHIVED, PostStatus.UNPUBLISHED)
                .map(from -> Arguments.of(scope, from)));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("selfReviewActions")
    @DisplayName("チーム・組織の記事のセルフレビューは操作に関わらず 409 CMS_008（旧データは publish の DRAFT 戻しで救済）。記事は変えない")
    void 直接記事のセルフレビューは409(Scope scope, String action) {
        BlogPostEntity entity = post(scope, PostStatus.PENDING_SELF_REVIEW);

        assertThatThrownBy(() -> BlogRanchNativeMutationRules.selfReview(entity, new SelfReviewRequest(action), BASE))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode().getCode())
                .isEqualTo("CMS_008");
        assertThat(entity.getStatus()).isEqualTo(PostStatus.PENDING_SELF_REVIEW);
        assertThat(entity.getDeletedAt()).isNull();
    }

    static Stream<Arguments> selfReviewActions() {
        return Arrays.stream(Scope.values()).flatMap(scope -> Stream.of("PUBLISH", "DRAFT", "DELETE")
                .map(action -> Arguments.of(scope, action)));
    }

    @Test
    @DisplayName("個人ブログのセルフレビューは従来どおり（PUBLISH で公開できる）")
    void 個人ブログのセルフレビューは従来どおり() {
        BlogPostEntity personal = BlogPostEntity.builder()
                .userId(10L).authorId(10L).title("記事").slug("s4").body("本文")
                .postType(PostType.BLOG).visibility(Visibility.PUBLIC)
                .status(PostStatus.PENDING_SELF_REVIEW).readingTimeMinutes((short) 1).build();

        BlogRanchNativeMutationRules.selfReview(personal, new SelfReviewRequest("PUBLISH"), BASE);

        assertThat(personal.getStatus()).isEqualTo(PostStatus.PUBLISHED);
    }
}
