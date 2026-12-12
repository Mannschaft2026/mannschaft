package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.dto.PublishRequest;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CMP-261202-1047 非公開状態 UNPUBLISHED の遷移規則（単体・試練）。
 *
 * <p>対象は {@link BlogRanchNativeMutationRules#changeStatus}（通常の公開切替と牧場の本人保護付き公開切替が
 * 同じ規則を使う唯一の入口）と {@link BlogPostEntity} の遷移。時刻は固定入力（{@link #BASE}）を引数で渡す
 * （TEST_CONVENTION §2.4 の 3）。</p>
 *
 * <ul>
 *   <li>AC-1: PUBLISHED → UNPUBLISHED。published_at・first_published_at を保持し、プレビュートークンを消す。</li>
 *   <li>AC-3: UNPUBLISHED への遷移は PUBLISHED からのみ。UNPUBLISHED からは PUBLISHED・DRAFT 以外へ遷移できない
 *       （409 CMS_008）。拒否したとき記事は変わらない。</li>
 *   <li>AC-5: 再公開（UNPUBLISHED → PUBLISHED）は即時で、published_at は元の値。publishedAt 指定（予約再公開）は
 *       400 COMMON_001。</li>
 *   <li>AC-6: UNPUBLISHED → DRAFT は可能で、到来済みの published_at は NULL（#2616 と同じ）。</li>
 * </ul>
 */
@DisplayName("CMP-261202-1047 UNPUBLISHED の遷移規則（単体）")
class BlogPostUnpublishedTransitionTest {

    private static final String UNPUBLISHED = "UNPUBLISHED";
    private static final LocalDateTime BASE = LocalDateTime.of(2026, 12, 4, 12, 0, 0);
    private static final LocalDateTime ORIGINAL_PUBLISHED_AT = LocalDateTime.of(2026, 11, 1, 9, 30, 0);
    private static final Instant FIRST_PUBLISHED_AT = Instant.parse("2026-11-01T00:30:00Z");

    private static PostStatus unpublished() {
        return PostStatus.valueOf(UNPUBLISHED);
    }

    private static BlogPostEntity post(PostStatus status, LocalDateTime publishedAt) {
        BlogPostEntity entity = BlogPostEntity.builder()
                .teamId(1L).authorId(10L).title("記事").slug("s").body("本文")
                .postType(PostType.BLOG).visibility(Visibility.PUBLIC)
                .status(status).publishedAt(publishedAt)
                .firstPublishedAt(FIRST_PUBLISHED_AT).firstPublishedAuthorUserId(10L)
                .readingTimeMinutes((short) 1)
                .build();
        entity.issuePreviewToken("token-hash", BASE.plusHours(1));
        return entity;
    }

    private static PublishRequest request(String status) {
        return new PublishRequest(status, null, null);
    }

    private static String code(Throwable thrown) {
        return ((BusinessException) thrown).getErrorCode().getCode();
    }

    @Test
    @DisplayName("AC-1: PUBLISHED → UNPUBLISHED は published_at・first_published_at を保持し、プレビュートークンを消す")
    void ac1_公開中を非公開にすると公開日時を保ちトークンを消す() {
        BlogPostEntity entity = post(PostStatus.PUBLISHED, ORIGINAL_PUBLISHED_AT);

        PostStatus result = BlogRanchNativeMutationRules.changeStatus(entity, request(UNPUBLISHED), BASE);

        assertThat(result).isEqualTo(unpublished());
        assertThat(entity.getStatus()).isEqualTo(unpublished());
        assertThat(entity.getPublishedAt()).isEqualTo(ORIGINAL_PUBLISHED_AT);
        assertThat(entity.getFirstPublishedAt()).isEqualTo(FIRST_PUBLISHED_AT);
        assertThat(entity.getPreviewTokenHash()).isNull();
        assertThat(entity.getPreviewTokenExpiresAt()).isNull();
    }

    @ParameterizedTest(name = "{0} → UNPUBLISHED")
    @ValueSource(strings = {"DRAFT", "PENDING_REVIEW", "PENDING_SELF_REVIEW", "REJECTED", "ARCHIVED", UNPUBLISHED})
    @DisplayName("AC-3: PUBLISHED 以外から UNPUBLISHED へは 409 CMS_008。記事は変わらない")
    void ac3_公開中以外からは非公開にできない(String from) {
        PostStatus fromStatus = PostStatus.valueOf(from);
        BlogPostEntity entity = post(fromStatus, ORIGINAL_PUBLISHED_AT);

        assertThatThrownBy(() -> BlogRanchNativeMutationRules.changeStatus(entity, request(UNPUBLISHED), BASE))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(code(e)).isEqualTo("CMS_008"));
        assertThat(entity.getStatus()).isEqualTo(fromStatus);
        assertThat(entity.getPublishedAt()).isEqualTo(ORIGINAL_PUBLISHED_AT);
        assertThat(entity.getPreviewTokenHash()).isEqualTo("token-hash");
    }

    @ParameterizedTest(name = "UNPUBLISHED → {0}")
    @ValueSource(strings = {"PENDING_REVIEW", "PENDING_SELF_REVIEW", "ARCHIVED", "REJECTED"})
    @DisplayName("AC-3: UNPUBLISHED から PUBLISHED・DRAFT 以外へは 409 CMS_008（却下理由付きでも）。記事は変わらない")
    void ac3_非公開からは再公開と下書き以外へ遷移できない(String to) {
        BlogPostEntity entity = post(unpublished(), ORIGINAL_PUBLISHED_AT);

        assertThatThrownBy(() -> BlogRanchNativeMutationRules.changeStatus(
                entity, new PublishRequest(to, null, "理由"), BASE))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(code(e)).isEqualTo("CMS_008"));
        assertThat(entity.getStatus()).isEqualTo(unpublished());
        assertThat(entity.getPublishedAt()).isEqualTo(ORIGINAL_PUBLISHED_AT);
        assertThat(entity.getRejectionReason()).isNull();
    }

    @Test
    @DisplayName("AC-5: 再公開は即時で PUBLISHED、published_at は元の値のまま")
    void ac5_再公開は元の公開日時で即時公開() {
        BlogPostEntity entity = post(unpublished(), ORIGINAL_PUBLISHED_AT);

        PostStatus result = BlogRanchNativeMutationRules.changeStatus(entity, request("PUBLISHED"), BASE);

        assertThat(result).isEqualTo(PostStatus.PUBLISHED);
        assertThat(entity.getStatus()).isEqualTo(PostStatus.PUBLISHED);
        assertThat(entity.getPublishedAt()).isEqualTo(ORIGINAL_PUBLISHED_AT);
        assertThat(entity.getFirstPublishedAt()).isEqualTo(FIRST_PUBLISHED_AT);
    }

    @Test
    @DisplayName("AC-5: published_at が NULL の非公開記事を再公開すると、基準時刻が公開日時になる")
    void ac5_公開日時が無ければ基準時刻で再公開() {
        BlogPostEntity entity = post(unpublished(), null);

        BlogRanchNativeMutationRules.changeStatus(entity, request("PUBLISHED"), BASE);

        assertThat(entity.getStatus()).isEqualTo(PostStatus.PUBLISHED);
        assertThat(entity.getPublishedAt()).isEqualTo(BASE);
    }

    @Test
    @DisplayName("AC-5: 再公開で publishedAt を指定する（予約再公開）と 400 COMMON_001。記事は変わらない")
    void ac5_予約再公開はできない() {
        BlogPostEntity entity = post(unpublished(), ORIGINAL_PUBLISHED_AT);

        assertThatThrownBy(() -> BlogRanchNativeMutationRules.changeStatus(
                entity, new PublishRequest("PUBLISHED", BASE.plusDays(1), null), BASE))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(code(e)).isEqualTo("COMMON_001"));
        assertThat(entity.getStatus()).isEqualTo(unpublished());
        assertThat(entity.getPublishedAt()).isEqualTo(ORIGINAL_PUBLISHED_AT);
    }

    @Test
    @DisplayName("AC-6: UNPUBLISHED → DRAFT は可能で、到来済みの published_at は NULL になる")
    void ac6_非公開から下書きへ戻すと公開日時を消す() {
        BlogPostEntity entity = post(unpublished(), ORIGINAL_PUBLISHED_AT);

        BlogRanchNativeMutationRules.changeStatus(entity, request("DRAFT"), BASE);

        assertThat(entity.getStatus()).isEqualTo(PostStatus.DRAFT);
        assertThat(entity.getPublishedAt()).isNull();
    }

    @Test
    @DisplayName("AC-7: 既存の PUBLISHED → DRAFT は互換のまま（到来済み published_at を NULL にする）")
    void ac7_公開中から下書きは従来どおり() {
        BlogPostEntity entity = post(PostStatus.PUBLISHED, ORIGINAL_PUBLISHED_AT);

        BlogRanchNativeMutationRules.changeStatus(entity, request("DRAFT"), BASE);

        assertThat(entity.getStatus()).isEqualTo(PostStatus.DRAFT);
        assertThat(entity.getPublishedAt()).isNull();
    }
}
