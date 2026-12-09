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
            "tournament-divisions", "COMMITTEE", "committees", " Village ", "KNOWLEDGE_BASE", "knowledge-base"})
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
    @DisplayName("スコープ種別・原文種別の列挙: 村・大会・委員会・ナレッジベースの定数は全て範囲外、他は範囲内（取りこぼし検知）")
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
                // 陣 A3-5b: 翻訳の原文種別（contentType）。ナレッジベースは範囲外パッケージ
                com.mannschaft.app.translation.TranslationSourceType.class,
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
                    || constant.name().equals("EVENT_CHAT") || constant.name().equals("KNOWLEDGE_BASE");
            assertThat(ExtendedScopeTypeGuard.isOutOfScopeType(constant))
                    .as("%s.%s", constant.getDeclaringClass().getSimpleName(), constant.name())
                    .isEqualTo(expectedOut);
        }
    }
}
