package com.mannschaft.app.supportaccess.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("閲覧記録のパスの匿名化（退会30日後・許可リスト方式）")
class SupportAccessPathRedactorTest {

    /** ルート表・PathPolicy 由来の固定の語（本番は SupportAccessPathWordCatalog が作る）。 */
    private static final Set<String> WORDS = Set.of(
            "api", "v1", "teams", "schedules", "users", "me", "profile", "organizations", "members", "billing", "charts", "photos");

    @Test
    @DisplayName("固定の語だけを残し、数字・UUID のセグメントは {x} にする")
    void keepsOnlyKnownWords() {
        assertThat(SupportAccessPathRedactor.redact("/api/v1/teams/3/schedules/55", WORDS))
                .isEqualTo("/api/v1/teams/{x}/schedules/{x}");
        assertThat(SupportAccessPathRedactor.redact("/api/v1/me/charts/0190f3a2-7b1c-7d4e-9a10-1234567890ab/photos", WORDS))
                .isEqualTo("/api/v1/me/charts/{x}/photos");
        assertThat(SupportAccessPathRedactor.redact("/api/v1/users/me/profile", WORDS)).isEqualTo("/api/v1/users/me/profile");
    }

    @Test
    @DisplayName("slug・ハンドル・パーセントエンコードした氏名・;jsessionid・トークン・16進・ULID・大文字 UUID・巨大な数字をすべて伏せる")
    void redactsEverythingThatIsNotAKnownWord() {
        String[] unsafe = {
                "tanaka-fc",                                   // slug（小文字とハイフンだけでもルート表に無い）
                "taro_yamada", "@taro", "TaroYamada",          // ハンドル
                "%E7%94%B0%E4%B8%AD%E5%A4%AA%E9%83%8E",        // パーセントエンコードした氏名
                "profile;jsessionid=ABC123",                   // パスパラメータ付きの語
                "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b",    // 16進（ハッシュ・トークン）
                "01ARZ3NDEKTSV4RRFFQ69G5FAV",                  // ULID
                "0190F3A2-7B1C-7D4E-9A10-1234567890AB",        // 大文字 UUID
                "99999999999999999999999",                     // 巨大な数字
                "abc123def456",                                // 英数字混じりのトークン
        };
        for (String segment : unsafe) {
            assertThat(SupportAccessPathRedactor.redact("/api/v1/users/" + segment + "/profile", WORDS))
                    .as(segment).isEqualTo("/api/v1/users/{x}/profile");
        }
    }

    @Test
    @DisplayName("ルート表の語でも大文字・数字混じりは残さない（固定の語は小文字とハイフンだけ、または v1 形式）")
    void wordShapeIsStrict() {
        Set<String> words = Set.of("api", "v1", "teams", "Teams", "t3");
        assertThat(SupportAccessPathRedactor.redact("/api/v1/Teams/t3", words)).isEqualTo("/api/v1/{x}/{x}");
    }

    @Test
    @DisplayName("null は null、空は空、末尾スラッシュ・連続スラッシュの形は保つ")
    void handlesEdgeShapes() {
        assertThat(SupportAccessPathRedactor.redact(null, WORDS)).isNull();
        assertThat(SupportAccessPathRedactor.redact("", WORDS)).isEmpty();
        assertThat(SupportAccessPathRedactor.redact("/api/v1/me", WORDS)).isEqualTo("/api/v1/me");
        assertThat(SupportAccessPathRedactor.redact("/api/v1/users/42/", WORDS)).isEqualTo("/api/v1/users/{x}/");
        assertThat(SupportAccessPathRedactor.redact("/api//v1/teams/x", WORDS)).isEqualTo("/api//v1/teams/{x}");
    }
}
