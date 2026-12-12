package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.acl.StorageAclScopeType;
import com.mannschaft.app.filesharing.FileScopeType;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.activity.ActivityScopeType;
import com.mannschaft.app.timeline.PostScopeType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

@ExtendWith(MockitoExtension.class)
@DisplayName("ExtendedScopeTypeGuard（陣 A3-5）")
class ExtendedScopeTypeGuardTest {

    @Mock
    private ExtendedScopeGate gate;

    @ParameterizedTest
    @ValueSource(strings = {"VILLAGE", "village", "villages", "TOURNAMENT", "tournaments", "TOURNAMENT_DIVISION",
            "tournament-divisions", "COMMITTEE", "committees", " Village "})
    @DisplayName("閉鎖中は範囲外スコープ種別を FEATURE_GATE_001 で拒否する（大文字小文字・複数形・ハイフンを吸収）")
    void 閉鎖中は範囲外を拒否(String value) {
        given(gate.isClosed()).willReturn(true);
        ExtendedScopeTypeGuard guard = new ExtendedScopeTypeGuard(gate);

        assertThatThrownBy(() -> guard.requireInScope(value))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(FeatureGateErrorCode.FEATURE_GATE_001));
    }

    @ParameterizedTest
    @ValueSource(strings = {"TEAM", "teams", "ORGANIZATION", "organizations", "PERSONAL", "PUBLIC", "FRIEND_TEAM",
            "FRIEND_FORWARD", "FRIEND_ARCHIVE", "FRIEND_FOLDER", "SYSTEM", "PLATFORM", "GROUP", "DEFAULT", ""})
    @DisplayName("範囲内のスコープ種別・空は閉鎖中でも拒否しない（閉鎖状態も照会しない）")
    void 範囲内は拒否しない(String value) {
        ExtendedScopeTypeGuard guard = new ExtendedScopeTypeGuard(gate);

        assertThatCode(() -> guard.requireInScope(value)).doesNotThrowAnyException();
        assertThatCode(() -> guard.requireInScope(null)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("開放中は範囲外スコープ種別でも拒否しない")
    void 開放中は拒否しない() {
        given(gate.isClosed()).willReturn(false);
        ExtendedScopeTypeGuard guard = new ExtendedScopeTypeGuard(gate);

        assertThatCode(() -> guard.requireInScope("VILLAGE")).doesNotThrowAnyException();
        assertThat(guard.shouldExcludeOutOfScope()).isFalse();
    }

    /**
     * 列挙の取りこぼし検知: スコープ種別の列挙のうち、範囲外パッケージ（村・大会・委員会）を指す定数は
     * すべて範囲外として判定され、それ以外（範囲内）は 1 つも範囲外にならない。新しい範囲外の定数が増えて
     * {@link ExtendedScopeTypeGuard#OUT_OF_SCOPE} へ足し忘れると、ここで赤になる。
     */
    @Test
    @DisplayName("スコープ種別の列挙: 村・大会・委員会の定数は全て範囲外、他は範囲内（取りこぼし検知。ナレッジベースはスコープ種別としては範囲内）")
    void 列挙の取りこぼし検知() {
        List<Enum<?>> all = new ArrayList<>();
        for (Class<? extends Enum<?>> type : List.of(
                com.mannschaft.app.bulletin.ScopeType.class, PostScopeType.class, StorageAclScopeType.class,
                FileScopeType.class, ActivityScopeType.class, NotificationScopeType.class,
                com.mannschaft.app.membership.ScopeType.class,
                com.mannschaft.app.social.announcement.AnnouncementScopeType.class,
                com.mannschaft.app.tournament.ContactSpaceScopeType.class,
                com.mannschaft.app.favorite.FavoriteEntityType.class,
                com.mannschaft.app.chat.ChannelType.class,
                // 陣 A3-5b: 翻訳の原文種別（contentType）。スコープ種別の判定には掛からない（コンテンツ種別は別集合）
                com.mannschaft.app.translation.TranslationSourceType.class,
                // 同名の別列挙を巻き込まないこと（OnboardingStepType.KNOWLEDGE_BASE 等）
                com.mannschaft.app.onboarding.OnboardingStepType.class,
                // 陣 A3-5b: ID 指定経路が範囲外を取り得ないことの根拠（スケジュール・ファイル・ToDo・キープ）。全て範囲内
                com.mannschaft.app.common.storage.quota.StorageScopeType.class,
                com.mannschaft.app.schedule.CalendarSyncScopeType.class,
                com.mannschaft.app.schedule.ScheduleKeepScopeType.class,
                com.mannschaft.app.schedule.CrossRefTargetType.class,
                com.mannschaft.app.todo.TodoScopeType.class)) {
            all.addAll(List.of(type.getEnumConstants()));
        }
        assertThat(all).isNotEmpty();
        for (Enum<?> constant : all) {
            boolean expectedOut = constant.name().contains("VILLAGE") || constant.name().contains("TOURNAMENT")
                    || constant.name().contains("COMMITTEE") || constant.name().equals("ADVERTISER_AD")
                    || constant.name().equals("EVENT_CHAT");
            assertThat(ExtendedScopeTypeGuard.isOutOfScopeType(constant))
                    .as("%s.%s", constant.getDeclaringClass().getSimpleName(), constant.name())
                    .isEqualTo(expectedOut);
        }
    }

    // =====================================================================
    // コンテンツ種別（陣 A3-5b。スコープ種別とは別集合）
    // =====================================================================

    @ParameterizedTest
    @ValueSource(strings = {"KNOWLEDGE_BASE", "knowledge_base", "knowledge-base", " Knowledge_Base "})
    @DisplayName("閉鎖中は範囲外のコンテンツ種別（ナレッジベース）を FEATURE_GATE_001 で拒否する（表記揺れを吸収）")
    void 閉鎖中は範囲外のコンテンツ種別を拒否(String value) {
        given(gate.isClosed()).willReturn(true);
        ExtendedScopeTypeGuard guard = new ExtendedScopeTypeGuard(gate);

        assertThatThrownBy(() -> guard.requireContentTypeInScope(value))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(FeatureGateErrorCode.FEATURE_GATE_001);
    }

    @ParameterizedTest
    @ValueSource(strings = {"KNOWLEDGE_BASE", "knowledge-base"})
    @DisplayName("スコープ種別の判定（インターセプタ・ボディ検査が使う requireInScope）は KNOWLEDGE_BASE を拒否しない")
    void スコープ種別としてのナレッジベースは拒否しない(String value) {
        ExtendedScopeTypeGuard guard = new ExtendedScopeTypeGuard(gate);

        assertThat(ExtendedScopeTypeGuard.isOutOfScopeType(value)).isFalse();
        assertThatCode(() -> guard.requireInScope(value)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("範囲外のスコープ種別（VILLAGE 等）はコンテンツ種別としては範囲外ではない（集合を混ぜない）")
    void コンテンツ種別の判定はスコープ種別を見ない() {
        ExtendedScopeTypeGuard guard = new ExtendedScopeTypeGuard(gate);

        assertThat(ExtendedScopeTypeGuard.isOutOfScopeContentType("VILLAGE")).isFalse();
        assertThat(ExtendedScopeTypeGuard.isOutOfScopeContentType("BLOG_POST")).isFalse();
        assertThat(ExtendedScopeTypeGuard.isOutOfScopeContentType(null)).isFalse();
        assertThatCode(() -> guard.requireContentTypeInScope("BLOG_POST")).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("開放中は範囲外のコンテンツ種別でも拒否せず、一覧の除外集合も空")
    void 開放中はコンテンツ種別も拒否しない() {
        given(gate.isClosed()).willReturn(false);
        ExtendedScopeTypeGuard guard = new ExtendedScopeTypeGuard(gate);

        assertThatCode(() -> guard.requireContentTypeInScope("KNOWLEDGE_BASE")).doesNotThrowAnyException();
        assertThat(guard.closedContentTypesOf(com.mannschaft.app.translation.TranslationSourceType.class)).isEmpty();
    }

    @Test
    @DisplayName("閉鎖中の一覧の除外集合: 原文種別は KNOWLEDGE_BASE だけ。スコープ種別の除外集合には入らない")
    void 閉鎖中の除外集合() {
        given(gate.isClosed()).willReturn(true);
        ExtendedScopeTypeGuard guard = new ExtendedScopeTypeGuard(gate);

        assertThat(guard.closedContentTypesOf(com.mannschaft.app.translation.TranslationSourceType.class))
                .containsExactly(com.mannschaft.app.translation.TranslationSourceType.KNOWLEDGE_BASE);
        assertThat(guard.closedConstantsOf(com.mannschaft.app.translation.TranslationSourceType.class)).isEmpty();
        assertThat(guard.closedConstantsOf(com.mannschaft.app.onboarding.OnboardingStepType.class)).isEmpty();
    }

    @Test
    @DisplayName("正規化: 前後空白・ハイフン・小文字を吸収し、列挙は名前で比べる")
    void 正規化() {
        assertThat(ExtendedScopeTypeGuard.normalize(" knowledge-base ")).isEqualTo("KNOWLEDGE_BASE");
        assertThat(ExtendedScopeTypeGuard.normalize(com.mannschaft.app.translation.TranslationSourceType.KNOWLEDGE_BASE))
                .isEqualTo("KNOWLEDGE_BASE");
        assertThat(ExtendedScopeTypeGuard.normalize(null)).isNull();
    }
}
