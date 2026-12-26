package com.mannschaft.app.publicview.visibility;

import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.publicview.enums.NameDisclosureMode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 公開ページでの支援者（サポーター）名の開示の閉鎖（戦役 CMP-261201-2347 陣 A3-4。マスター裁可 2026-12-06）。
 *
 * <p>閉鎖中は SUPPORTER の閲覧者にも、未ログイン・非メンバーと同じ汎用ラベル「投稿者」を返し、投稿者の表示名・本名を返さない
 * （スコープ設定が DISPLAY_NAME・REAL_NAME のどちらでも）。開放中は従来どおり §4.6.1 の「サポーター」行を適用する。
 * MEMBER・本人・SYSTEM_ADMIN・MINOR 上書き・退会済みの扱いは閉鎖の影響を受けない。</p>
 */
@DisplayName("IdentityVisibilityResolver: 支援者名の開示の閉鎖（陣 A3-4）")
class IdentityVisibilityResolverClosureTest {

    private static final Long TEAM_ID = 20L;
    private static final Long SUPPORTER_ID = 10L;
    private static final Long AUTHOR_ID = 99L;

    private static final PostAuthor AUTHOR = new PostAuthor(AUTHOR_ID, "やまだ", "山田 太郎", "山田 太郎",
            "https://example.test/a.png", false);
    private static final PostAuthor MINOR_AUTHOR = new PostAuthor(AUTHOR_ID, "やまだ", "山田 太郎", "山田 太郎",
            "https://example.test/a.png", true);

    private static IdentityVisibilityResolver resolverWithGate(boolean open) {
        ExtendedScopeGate gate = mock(ExtendedScopeGate.class);
        when(gate.isOpen()).thenReturn(open);
        when(gate.isClosed()).thenReturn(!open);
        return new IdentityVisibilityResolver(gate, mock(com.mannschaft.app.common.i18n.WithdrawnAuthorLabel.class));
    }

    private static DisplayIdentity resolve(IdentityVisibilityResolver resolver, PostAuthor author,
                                           ViewerContext viewer, NameDisclosureMode mode) {
        return resolver.resolveIdentityForViewer(author, viewer, ScopeRef.ofTeam(TEAM_ID), new ScopeSettings(mode));
    }

    @Nested
    @DisplayName("閉鎖中")
    class Closed {

        private final IdentityVisibilityResolver resolver = resolverWithGate(false);

        @Test
        @DisplayName("支援者の閲覧者にも表示名・本名・実アバターを返さず、汎用ラベル「投稿者」になる（両モード）")
        void 支援者にも氏名を返さない() {
            ViewerContext supporter = ViewerContext.supporter(SUPPORTER_ID, Set.of(TEAM_ID));

            for (NameDisclosureMode mode : NameDisclosureMode.values()) {
                DisplayIdentity identity = resolve(resolver, AUTHOR, supporter, mode);

                assertThat(identity.anonymized()).as("mode=%s", mode).isTrue();
                assertThat(identity.displayLabel()).as("mode=%s", mode).isEqualTo(AnonymousLabels.POSTER);
                assertThat(identity.avatarUrl()).as("mode=%s", mode).isEqualTo(DisplayIdentity.ANONYMOUS_AVATAR_URL);
                assertThat(identity.teamAffiliationVisible()).as("mode=%s", mode).isFalse();
            }
        }

        @Test
        @DisplayName("MEMBER の閲覧者は従来どおり本名を見られる")
        void メンバーは影響を受けない() {
            DisplayIdentity identity = resolve(resolver, AUTHOR, ViewerContext.member(SUPPORTER_ID, Set.of(TEAM_ID)),
                    NameDisclosureMode.DISPLAY_NAME);

            assertThat(identity.displayLabel()).isEqualTo("山田 太郎");
            assertThat(identity.anonymized()).isFalse();
        }

        @Test
        @DisplayName("運営アカウント（非所属）は非所属者と同じ汎用ラベル（戦役 Z-C1・§3.6）、未ログインは従来どおり汎用ラベル")
        void 非所属の運営アカウントと未ログインは汎用ラベル() {
            // 戦役 Z-C1: ViewerStatus.SYSTEM_ADMIN の列挙値を削除した。運営アカウントは公開ページで非所属者（NON_MEMBER）として扱う
            assertThat(resolve(resolver, AUTHOR, ViewerContext.nonMember(1L), NameDisclosureMode.DISPLAY_NAME)
                    .displayLabel()).isEqualTo(AnonymousLabels.POSTER);
            assertThat(resolve(resolver, AUTHOR, ViewerContext.anonymous(), NameDisclosureMode.REAL_NAME)
                    .displayLabel()).isEqualTo(AnonymousLabels.POSTER);
        }

        @Test
        @DisplayName("投稿者本人が支援者であっても自分の投稿は本名のまま（本人判定は従来どおり）")
        void 本人は影響を受けない() {
            DisplayIdentity identity = resolve(resolver, AUTHOR, ViewerContext.supporter(AUTHOR_ID, Set.of(TEAM_ID)),
                    NameDisclosureMode.DISPLAY_NAME);

            assertThat(identity.displayLabel()).isEqualTo("山田 太郎");
        }
    }

    @Nested
    @DisplayName("開放中（回帰）")
    class Open {

        private final IdentityVisibilityResolver resolver = resolverWithGate(true);

        @Test
        @DisplayName("DISPLAY_NAME モードの支援者には表示名（やまだ）を開示する")
        void 支援者に表示名を開示() {
            DisplayIdentity identity = resolve(resolver, AUTHOR, ViewerContext.supporter(SUPPORTER_ID, Set.of(TEAM_ID)),
                    NameDisclosureMode.DISPLAY_NAME);

            assertThat(identity.displayLabel()).isEqualTo("やまだ");
            assertThat(identity.anonymized()).isFalse();
        }

        @Test
        @DisplayName("REAL_NAME モードの支援者には本名を開示する")
        void 支援者に本名を開示() {
            DisplayIdentity identity = resolve(resolver, AUTHOR, ViewerContext.supporter(SUPPORTER_ID, Set.of(TEAM_ID)),
                    NameDisclosureMode.REAL_NAME);

            assertThat(identity.displayLabel()).isEqualTo("山田 太郎");
        }

        @Test
        @DisplayName("MINOR 上書きは支援者にも従来どおり効く")
        void 未成年は匿名のまま() {
            DisplayIdentity identity = resolve(resolver, MINOR_AUTHOR,
                    ViewerContext.supporter(SUPPORTER_ID, Set.of(TEAM_ID)), NameDisclosureMode.REAL_NAME);

            assertThat(identity.anonymized()).isTrue();
        }
    }

    @Test
    @DisplayName("閉鎖判定を持たない既定構成（単体試験用）は従来どおり支援者に開示する")
    void 既定構成は従来どおり() {
        DisplayIdentity identity = resolve(resolverWithGate(true), AUTHOR,
                ViewerContext.supporter(SUPPORTER_ID, Set.of(TEAM_ID)), NameDisclosureMode.DISPLAY_NAME);

        assertThat(identity.displayLabel()).isEqualTo("やまだ");
    }
}
