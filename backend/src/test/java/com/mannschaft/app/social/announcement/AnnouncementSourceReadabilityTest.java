package com.mannschaft.app.social.announcement;

import com.mannschaft.app.payment.dto.GateCheckResponse;
import com.mannschaft.app.social.announcement.AnnouncementSourceReadability.FeedGate;
import com.mannschaft.app.social.announcement.AnnouncementSourceReadability.FinalState;
import com.mannschaft.app.social.announcement.AnnouncementSourceReadability.SourceState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261231-1620 AC-1620-9: 元の判定と告知自身の課金の合成の規則（{@link AnnouncementSourceReadability#compose}。合成の規則の
 * 唯一の置き場所）と、告知の課金の状態の作り方（{@link FeedGate#of}）の単体の表。元の判定そのもの（主体×元）の表は
 * {@code DashboardAnnouncementSourceReadabilityIT} が実データで見る。
 */
@DisplayName("CMP-261231-1620 元の判定と告知の課金の合成の規則")
class AnnouncementSourceReadabilityTest {

    @ParameterizedTest(name = "元={0} 告知={1} → {2}")
    @CsvSource({
            // 告知 HIDDEN は元に関わらず出さない
            "FULL, HIDDEN, OMIT",
            "LOCKED, HIDDEN, OMIT",
            "DENIED, HIDDEN, OMIT",
            "NOT_APPLICABLE, HIDDEN, OMIT",
            // 元 DENIED は告知に関わらず出さない
            "DENIED, LOCKED, OMIT",
            "DENIED, FULL, OMIT",
            // どちらかが LOCKED なら LOCKED（D8: 元 FULL×告知 LOCKED も LOCKED）
            "FULL, LOCKED, LOCKED",
            "LOCKED, LOCKED, LOCKED",
            "LOCKED, FULL, LOCKED",
            "NOT_APPLICABLE, LOCKED, LOCKED",
            // 両方 FULL、元が対象外の種別で告知 FULL なら FULL
            "FULL, FULL, FULL",
            "NOT_APPLICABLE, FULL, FULL",
    })
    @DisplayName("AC-1620-9 合成の規則: 告知 HIDDEN または元 DENIED→出さない、どちらか LOCKED→LOCKED、それ以外→FULL")
    void 合成の規則(SourceState source, FeedGate feedGate, FinalState expected) {
        assertThat(AnnouncementSourceReadability.compose(source, feedGate)).isEqualTo(expected);
    }

    @Test
    @DisplayName("AC-1620-9 判定結果が欠けたとき（元の判定・告知の課金が null）は fail-closed で出さない")
    void 欠けた判定は出さない() {
        assertThat(AnnouncementSourceReadability.compose(null, FeedGate.FULL)).isEqualTo(FinalState.OMIT);
        assertThat(AnnouncementSourceReadability.compose(SourceState.FULL, null)).isEqualTo(FinalState.OMIT);
    }

    @ParameterizedTest(name = "accessible={0} titleHidden={1} 所有スコープのADMIN={2} → {3}")
    @CsvSource({
            "true, false, false, FULL",
            "true, false, true, FULL",
            "false, false, false, LOCKED",
            // 告知の所有スコープの ADMIN だけ LOCKED を素通しする
            "false, false, true, FULL",
            // HIDDEN は ADMIN も素通ししない
            "false, true, false, HIDDEN",
            "false, true, true, HIDDEN",
    })
    @DisplayName("AC-1620-9・13 告知の課金の状態: HIDDEN は管理者も HIDDEN、LOCKED は告知の所有スコープの ADMIN だけ素通し")
    void 告知の課金の状態(boolean accessible, boolean titleHidden, boolean ownerAdmin, FeedGate expected) {
        GateCheckResponse gate = new GateCheckResponse(accessible, titleHidden, List.of());
        assertThat(FeedGate.of(gate, ownerAdmin)).isEqualTo(expected);
    }

    @Test
    @DisplayName("AC-1620-9 告知の課金の判定結果が無い告知は HIDDEN（fail-closed）")
    void 課金の判定結果が無い告知はHIDDEN() {
        assertThat(FeedGate.of(null, true)).isEqualTo(FeedGate.HIDDEN);
    }

    @ParameterizedTest(name = "{0} → {1}")
    @CsvSource({
            "BLOG_POST, true",
            "BULLETIN_THREAD, true",
            "TODO, false",
    })
    @DisplayName("AC-1620-7 元の判定の対象はブログと掲示板だけ（本文プレビューの対象種別）")
    void 元の判定の対象種別(AnnouncementSourceType type, boolean expected) {
        AnnouncementFeedEntity feed = AnnouncementFeedEntity.builder().sourceType(type).sourceId(1L).build();
        assertThat(AnnouncementSourceReadability.isPreviewSource(feed)).isEqualTo(expected);
    }
}
