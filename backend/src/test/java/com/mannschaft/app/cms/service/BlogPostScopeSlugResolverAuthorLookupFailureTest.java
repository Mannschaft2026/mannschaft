package com.mannschaft.app.cms.service;

import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.cms.dto.BlogPostResponse;
import com.mannschaft.app.cms.dto.BlogPostResponse.BlogPostScopeDto;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * CMP-261218-1621 PR2 試練 AC-9（途中失敗）: 作者の一括照会そのものが例外になったら、握りつぶさず伝播させ、
 * 旧 ID も本文も返さない。
 *
 * <p><b>設計の前提</b>: 陣立て書の裁可どおり、ブログ応答の退会者 ID の秘匿は Controller 層で
 * {@code BlogPostService} の取引の外にある {@link BlogPostScopeSlugResolver}（attach / attachAll）で行い、
 * 照会は auth の窓口 {@link UserStatusLookupService} を使う（TX 内から auth Service を新たに呼び足さない・D-3T）。
 * 実装の置き場所を変える場合は本試練も移すこと。</p>
 *
 * <p><b>なぜ単体テストで例外を注入するか</b>: 共有コンテキストの IT で {@code @MockitoSpyBean} を足すと構成キーが
 * 1つ増え、{@code ContextOverrideCensusGuardTest} の distinct key ラチェットが red になる（規約 31）。例外注入は
 * 自分で制御できない障害の再現に限り、照会窓口の1点だけをモックする。正常系・部分欠損（その作者だけ null）は
 * {@code BlogAuthorIdWithdrawnContractIT}（実 MySQL）で検査する。</p>
 *
 * <p>コンストラクタの引数は型ごとにモックで埋める（引数の増減に追随し、試練がコンパイルを壊さないため）。
 * {@link UserStatusLookupService} の引数だけは、どのメソッドを呼んでも例外を投げるモックにする。</p>
 */
@DisplayName("CMP-261218-1621 PR2 AC-9 作者照会の例外は伝播する（試練）")
class BlogPostScopeSlugResolverAuthorLookupFailureTest {

    private static final RuntimeException LOOKUP_FAILURE = new IllegalStateException("作者照会の障害（試練の注入）");

    @Test
    @DisplayName("AC-9: 作者の一括照会が例外なら attachAll は同じ例外を伝播する（旧 ID を素通しした応答を返さない）")
    void 照会例外は一覧で伝播する() throws Exception {
        BlogPostScopeSlugResolver resolver = resolverWithFailingLookup();
        List<BlogPostResponse> posts = List.of(post(1L, 10L, 501L), post(2L, 10L, 502L));

        assertThatThrownBy(() -> resolver.attachAll(posts))
                .as("照会の例外を握りつぶして旧 ID のまま返してはならない（照会の窓口が未結線でも red）")
                .isSameAs(LOOKUP_FAILURE);
    }

    @Test
    @DisplayName("AC-9: 作者の照会が例外なら attach（詳細）も同じ例外を伝播する")
    void 照会例外は詳細で伝播する() throws Exception {
        BlogPostScopeSlugResolver resolver = resolverWithFailingLookup();

        assertThatThrownBy(() -> resolver.attach(post(3L, 10L, 503L))).isSameAs(LOOKUP_FAILURE);
    }

    @Test
    @DisplayName("AC-11: 作者が全員 null・0 なら照会しない（照会が例外を投げる状態でも 200 相当で返る）")
    void 全null0なら照会しない() throws Exception {
        BlogPostScopeSlugResolver resolver = resolverWithFailingLookup();

        List<BlogPostResponse> result = resolver.attachAll(List.of(post(4L, 10L, null), post(5L, 10L, 0L)));

        assertThat(result).hasSize(2);
    }

    private static BlogPostResponse post(long id, Long teamId, Long authorId) {
        return BlogPostResponse.builder().id(id).scope(new BlogPostScopeDto(teamId, null, null, authorId)).build();
    }

    /** 公開コンストラクタのうち引数の最も多いものを、型ごとのモックで呼ぶ。照会窓口だけ常に例外。 */
    private static BlogPostScopeSlugResolver resolverWithFailingLookup() throws Exception {
        Constructor<?> constructor = Arrays.stream(BlogPostScopeSlugResolver.class.getConstructors())
                .max((a, b) -> Integer.compare(a.getParameterCount(), b.getParameterCount()))
                .orElseThrow();
        Object[] args = Arrays.stream(constructor.getParameterTypes())
                .map(type -> type == UserStatusLookupService.class
                        ? mock(UserStatusLookupService.class, invocation -> {
                            throw LOOKUP_FAILURE;
                        })
                        : mock(type))
                .toArray();
        return (BlogPostScopeSlugResolver) constructor.newInstance(args);
    }
}
