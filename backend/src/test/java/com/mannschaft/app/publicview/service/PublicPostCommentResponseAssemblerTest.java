package com.mannschaft.app.publicview.service;

import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.publicview.dto.PublicPostCommentResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** CMP-261218-1621: 公開コメント応答の組み立て（作者 ID を返さず mine を計算する）。 */
@ExtendWith(MockitoExtension.class)
@DisplayName("PublicPostCommentResponseAssembler の著者一括照会と mine")
class PublicPostCommentResponseAssemblerTest {

    @Mock
    private UserStatusLookupService userStatusLookupService;

    private PublicPostCommentResponseAssembler assembler;

    @org.junit.jupiter.api.BeforeEach
    void setUp() {
        var messages = new org.springframework.context.support.ResourceBundleMessageSource();
        messages.setBasename("messages");
        messages.setDefaultEncoding("UTF-8");
        assembler = new PublicPostCommentResponseAssembler(userStatusLookupService,
                new com.mannschaft.app.common.i18n.WithdrawnAuthorLabel(messages));
        org.springframework.context.i18n.LocaleContextHolder.setLocale(java.util.Locale.JAPANESE);
    }

    @org.junit.jupiter.api.AfterEach
    void resetLocale() {
        org.springframework.context.i18n.LocaleContextHolder.resetLocaleContext();
    }

    @Test
    @DisplayName("退会したコメント作者は閲覧言語の共通匿名名で表示し、本人扱いしない")
    void withdrawnAuthor_usesLocalizedAnonymousName() {
        var names = Map.of("ja", "名無しさん", "en", "Anonymous", "zh", "匿名用户",
                "ko", "익명", "es", "Anónimo", "de", "Anonym");
        try {
            names.forEach((language, name) -> {
                org.springframework.context.i18n.LocaleContextHolder.setLocale(java.util.Locale.forLanguageTag(language));
                var response = assembler.toResponses(page(row(0L, "本文")), 0L).getContent().get(0);
                assertThat(response.authorDisplayName()).isEqualTo(name);
                assertThat(response.mine()).isFalse();
                assertThat(response.content()).isEqualTo("本文");
            });
        } finally {
            org.springframework.context.i18n.LocaleContextHolder.resetLocaleContext();
        }
    }

    @Test
    @DisplayName("空ページでは著者を照会しない")
    void emptyPage_doesNotQueryAuthors() {
        Pageable pageable = PageRequest.of(1, 20);

        Page<PublicPostCommentResponse> result = assembler.toResponses(new PageImpl<>(List.of(), pageable, 0), 101L);

        assertThat(result.getContent()).isEmpty();
        assertThat(result.getNumber()).isEqualTo(1);
        verifyNoInteractions(userStatusLookupService);
    }

    @Test
    @DisplayName("作者が全員 ID 0 / null のページは著者を照会せず、全員「名無しさん」・mine=false")
    void allZeroOrNullAuthors_doNotQuery() {
        Page<PublicPostCommentRow> rows = page(row(0L, "zero"), row(null, "null"));

        Page<PublicPostCommentResponse> result = assembler.toResponses(rows, 0L);

        verifyNoInteractions(userStatusLookupService);
        assertThat(result.getContent()).extracting(PublicPostCommentResponse::authorDisplayName)
                .containsOnly("名無しさん");
        assertThat(result.getContent()).extracting(PublicPostCommentResponse::mine).containsOnly(false);
    }

    @Test
    @DisplayName("複数コメントは著者 ID を重複排除して1回で一括照会し、順序とページ情報を維持する")
    void multipleComments_batchesDistinctAuthorsOnce() {
        Pageable pageable = PageRequest.of(2, 3);
        Page<PublicPostCommentRow> rows = new PageImpl<>(
                List.of(row(101L, "first"), row(202L, "second"), row(101L, "third")), pageable, 10);
        given(userStatusLookupService.findDisplayNames(any())).willReturn(Map.of(101L, "Alice", 202L, "Bob"));

        Page<PublicPostCommentResponse> result = assembler.toResponses(rows, null);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<Long>> authorIds = ArgumentCaptor.forClass(Collection.class);
        verify(userStatusLookupService).findDisplayNames(authorIds.capture());
        assertThat(authorIds.getValue()).containsExactlyInAnyOrder(101L, 202L);
        assertThat(result.getContent()).extracting(PublicPostCommentResponse::content)
                .containsExactly("first", "second", "third");
        assertThat(result.getContent()).extracting(PublicPostCommentResponse::authorDisplayName)
                .containsExactly("Alice", "Bob", "Alice");
        assertThat(result.getNumber()).isEqualTo(2);
        assertThat(result.getSize()).isEqualTo(3);
        assertThat(result.getTotalElements()).isEqualTo(10);
    }

    @Test
    @DisplayName("mine は有効な投稿者本人だけ true。他人・未ログイン・照会で欠けた（退会済み）本人は false")
    void mine_onlyForActiveAuthorThemself() {
        Page<PublicPostCommentRow> rows = page(row(101L, "mine"), row(202L, "other"), row(303L, "withdrawn"));
        given(userStatusLookupService.findDisplayNames(any())).willReturn(Map.of(101L, "Alice", 202L, "Bob"));

        assertThat(assembler.toResponses(rows, 101L).getContent()).extracting(PublicPostCommentResponse::mine)
                .containsExactly(true, false, false);
        assertThat(assembler.toResponses(rows, null).getContent()).extracting(PublicPostCommentResponse::mine)
                .containsExactly(false, false, false);
        assertThat(assembler.toResponses(rows, 303L).getContent()).extracting(PublicPostCommentResponse::mine)
                .containsExactly(false, false, false);
    }

    @Test
    @DisplayName("照会で欠けた著者（退会済み）はその著者だけ「名無しさん」")
    void missingAuthor_usesWithdrawnName() {
        given(userStatusLookupService.findDisplayNames(any())).willReturn(Map.of(101L, "Alice"));

        Page<PublicPostCommentResponse> result = assembler.toResponses(page(row(101L, "a"), row(404L, "orphan")), null);

        assertThat(result.getContent()).extracting(PublicPostCommentResponse::authorDisplayName)
                .containsExactly("Alice", "名無しさん");
    }

    @Test
    @DisplayName("著者一括照会の失敗は部分応答にせず伝播する")
    void lookupFails_propagatesFailure() {
        RuntimeException failure = new RuntimeException("database unavailable");
        given(userStatusLookupService.findDisplayNames(any())).willThrow(failure);

        assertThatThrownBy(() -> assembler.toResponses(page(row(101L, "comment")), 101L)).isSameAs(failure);
    }

    private static Page<PublicPostCommentRow> page(PublicPostCommentRow... rows) {
        return new PageImpl<>(List.of(rows), PageRequest.of(0, 20), rows.length);
    }

    private static PublicPostCommentRow row(Long authorId, String content) {
        return new PublicPostCommentRow(UUID.randomUUID().toString(), authorId, content, OffsetDateTime.now());
    }
}
