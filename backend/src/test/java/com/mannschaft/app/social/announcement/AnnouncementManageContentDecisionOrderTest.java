package com.mannschaft.app.social.announcement;

import com.mannschaft.app.committee.repository.CommitteeMemberRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CMP-261224-0723 お知らせの管理操作の判定順（単体・試練 red）。
 *
 * <p><b>途中失敗</b>: 書き込み取引の前の事前判定（{@link AnnouncementWritePrecheck}）を通った後、取引の中の再判定までの間に
 * MANAGE_CONTENT を剥奪されたら、取引の中の再判定で拒否し、何も書かない。操作別の期待値:
 * ピン留め＝403 ANNOUNCE_002・保存しない／お知らせ化＝404 ANNOUNCE_006・保存しない／解除＝403 ANNOUNCE_002・削除しない
 * （解除には事前判定が無く、取引の中の判定だけ）。永続状態（実 DB）は {@code AnnouncementManageContentAuthorizationIT} の AC7 で見る。</p>
 *
 * <p>MANAGE_CONTENT の実効判定は門 {@link ScopeContentAccessGate#hasScopeAdminOrEffectivePermission}
 * （{@code RoleService#resolveEffectivePermissions} と同源）を「1 回目 true → 2 回目 false」にして再現する。
 * DEPUTY_ADMIN なので旧判定 {@code isAdminOrAbove} は常に true（旧判定のままだと剥奪後も通ってしまう＝穴）。
 * 実効判定を {@code AccessControlService#hasPermission} で直接引く実装でも同じ順序で落ちるよう、そちらも同じ並びにする。</p>
 *
 * <p>組み立ては実装の依存構成に寄らないよう、対象クラスの最大のコンストラクタを反射で呼び、引数は共有モック
 * （お知らせパッケージ直下の具象クラスは同じ共有モックで実物を組む）で埋める。新しい判定部品を足しても組み替え不要。</p>
 *
 * <p>AC9 委員会スコープは判定を変えない（委員会メンバーかどうかだけ。MANAGE_CONTENT の照会をしない）ことも固定する。</p>
 */
@DisplayName("CMP-261224-0723 お知らせ管理操作の判定順（事前判定通過後の剥奪・権限不足が上限より先・委員会不変）")
class AnnouncementManageContentDecisionOrderTest {

    private static final String MANAGE_CONTENT = "MANAGE_CONTENT";
    private static final Long DEPUTY = 501L;
    private static final Long OTHER_AUTHOR = 502L;
    private static final Long SCOPE_ID = 10L;
    private static final Long FEED_ID = 900L;
    private static final Long SOURCE_ID = 77L;

    private Wiring wiring;
    private AnnouncementFeedRepository feedRepository;
    private AnnouncementFeedQueryRepository feedQueryRepository;
    private AccessControlService accessControlService;
    private ScopeContentAccessGate gate;
    private AnnouncementSourceResolver sourceResolver;
    private CommitteeMemberRepository committeeMemberRepository;
    private ExtendedScopeGate extendedScopeGate;

    private AnnouncementWritePrecheck precheck;
    private AnnouncementFeedService feedService;
    private AnnouncementCreationService creationService;

    @BeforeEach
    void setUp() {
        wiring = new Wiring();
        feedRepository = wiring.mock(AnnouncementFeedRepository.class);
        feedQueryRepository = wiring.mock(AnnouncementFeedQueryRepository.class);
        accessControlService = wiring.mock(AccessControlService.class);
        gate = wiring.mock(ScopeContentAccessGate.class);
        sourceResolver = wiring.mock(AnnouncementSourceResolver.class);
        committeeMemberRepository = wiring.mock(CommitteeMemberRepository.class);
        extendedScopeGate = wiring.mock(ExtendedScopeGate.class);
        precheck = wiring.build(AnnouncementWritePrecheck.class);
        feedService = wiring.build(AnnouncementFeedService.class);
        creationService = wiring.build(AnnouncementCreationService.class);
    }

    /** DEPUTY_ADMIN（ロールは管理系・ADMIN ではない）として、実効 MANAGE_CONTENT を「1 回目 true → 以降 false」にする。 */
    private void deputyLosesManageContentAfterFirstCheck(AnnouncementScopeType scopeType) {
        stubDeputyRole(scopeType);
        when(gate.hasScopeAdminOrEffectivePermission(eq(DEPUTY), eq(SCOPE_ID), anyString(), eq(MANAGE_CONTENT)))
                .thenReturn(true, false);
        when(accessControlService.hasPermission(eq(DEPUTY), eq(SCOPE_ID), anyString(), eq(MANAGE_CONTENT)))
                .thenReturn(true, false);
    }

    /** DEPUTY_ADMIN で、実効 MANAGE_CONTENT を最初から持たない。 */
    private void deputyWithoutManageContent(AnnouncementScopeType scopeType) {
        stubDeputyRole(scopeType);
        when(gate.hasScopeAdminOrEffectivePermission(eq(DEPUTY), eq(SCOPE_ID), anyString(), eq(MANAGE_CONTENT)))
                .thenReturn(false);
        when(accessControlService.hasPermission(eq(DEPUTY), eq(SCOPE_ID), anyString(), eq(MANAGE_CONTENT)))
                .thenReturn(false);
    }

    private void stubDeputyRole(AnnouncementScopeType scopeType) {
        String type = scopeType.name();
        when(accessControlService.isAdminOrAbove(DEPUTY, SCOPE_ID, type)).thenReturn(true);
        when(accessControlService.isAdmin(DEPUTY, SCOPE_ID, type)).thenReturn(false);
        when(gate.isScopeAdminOrAbove(DEPUTY, SCOPE_ID, type)).thenReturn(true);
        when(gate.isScopeAdmin(DEPUTY, SCOPE_ID, type)).thenReturn(false);
    }

    private AnnouncementFeedEntity feed(AnnouncementScopeType scopeType, boolean pinned) {
        AnnouncementFeedEntity entity = AnnouncementFeedEntity.builder()
                .scopeType(scopeType).scopeId(SCOPE_ID)
                .sourceType(AnnouncementSourceType.BLOG_POST).sourceId(SOURCE_ID)
                .authorId(OTHER_AUTHOR).titleCache("ANN0723").visibility(AnnouncementVisibility.MEMBERS_AND_ABOVE)
                .build();
        if (pinned) {
            entity.markPinned(OTHER_AUTHOR);
        }
        when(feedRepository.findById(FEED_ID)).thenReturn(Optional.of(entity));
        return entity;
    }

    private static void assertCode(Throwable thrown, AnnouncementErrorCode code) {
        assertThat(thrown).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) thrown).getErrorCode()).isEqualTo(code);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 途中失敗（事前判定通過後に剥奪）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("途中失敗: 事前判定を通った後に MANAGE_CONTENT を剥奪されたら取引の中で拒否し何も書かない")
    class MidFailure {

        @Test
        @DisplayName("ピン留め: 事前判定は通り、取引の中の再判定で 403 ANNOUNCE_002・保存しない・ピン列不変")
        void ピン留めは取引内の再判定で403() {
            AnnouncementFeedEntity entity = feed(AnnouncementScopeType.TEAM, false);
            when(feedQueryRepository.countEffectivePinned(
                    AnnouncementScopeType.TEAM, SCOPE_ID)).thenReturn(0L);
            deputyLosesManageContentAfterFirstCheck(AnnouncementScopeType.TEAM);

            assertThatCode(() -> precheck.assertPinnable(FEED_ID, DEPUTY))
                    .as("剥奪前の事前判定は通る").doesNotThrowAnyException();
            Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(
                    () -> feedService.togglePin(FEED_ID, DEPUTY));
            assertCode(thrown, AnnouncementErrorCode.ANNOUNCE_002);
            verify(feedRepository, never()).save(any());
            assertThat(entity.getIsPinned()).isFalse();
            assertThat(entity.getPinnedBy()).isNull();
        }

        @Test
        @DisplayName("お知らせ化: 事前判定は通り、取引の中の再判定で不在と同一の 404 ANNOUNCE_006・保存しない")
        void お知らせ化は取引内の再判定で404() {
            when(sourceResolver.resolveSourceInfo(eq(AnnouncementScopeType.ORGANIZATION), eq(SCOPE_ID),
                    eq(AnnouncementSourceType.BLOG_POST), eq(SOURCE_ID), anyLong()))
                    .thenReturn(new AnnouncementSourceResolver.SourceInfo(
                            OTHER_AUTHOR, "ANN0723", null, null, AnnouncementVisibility.MEMBERS_AND_ABOVE, null));
            deputyLosesManageContentAfterFirstCheck(AnnouncementScopeType.ORGANIZATION);

            assertThatCode(() -> precheck.assertCreatable(AnnouncementScopeType.ORGANIZATION, SCOPE_ID,
                    AnnouncementSourceType.BLOG_POST, SOURCE_ID, DEPUTY))
                    .as("剥奪前の事前判定は通る").doesNotThrowAnyException();
            Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(
                    () -> creationService.createAnnouncement(AnnouncementScopeType.ORGANIZATION, SCOPE_ID,
                            AnnouncementSourceType.BLOG_POST, SOURCE_ID, DEPUTY));
            assertCode(thrown, AnnouncementErrorCode.ANNOUNCE_006);
            verify(feedRepository, never()).save(any());
        }

        @Test
        @DisplayName("解除: 事前判定は無く、取引の中の判定で 403 ANNOUNCE_002・削除しない")
        void 解除は取引内の判定で403() {
            feed(AnnouncementScopeType.TEAM, false);
            deputyWithoutManageContent(AnnouncementScopeType.TEAM);

            Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(
                    () -> feedService.deleteAnnouncement(FEED_ID, DEPUTY));
            assertCode(thrown, AnnouncementErrorCode.ANNOUNCE_002);
            verify(feedRepository, never()).delete(any());
            verify(feedRepository, never()).deleteById(any());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 権限不足は上限・重複より先
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("判定順: 権限不足（403/404）はピン上限（409）・重複（409）より先")
    class PermissionBeforeConflict {

        @Test
        @DisplayName("ピン上限状態でも MANAGE_CONTENT の無い DEPUTY は事前判定・取引内とも 403 ANNOUNCE_002（409 を出さない）")
        void 上限状態でも権限不足が先() {
            feed(AnnouncementScopeType.ORGANIZATION, false);
            when(feedQueryRepository.countEffectivePinned(
                    AnnouncementScopeType.ORGANIZATION, SCOPE_ID)).thenReturn(5L);
            deputyWithoutManageContent(AnnouncementScopeType.ORGANIZATION);

            assertCode(org.assertj.core.api.Assertions.catchThrowable(
                    () -> precheck.assertPinnable(FEED_ID, DEPUTY)), AnnouncementErrorCode.ANNOUNCE_002);
            assertCode(org.assertj.core.api.Assertions.catchThrowable(
                    () -> feedService.togglePin(FEED_ID, DEPUTY)), AnnouncementErrorCode.ANNOUNCE_002);
            verify(feedRepository, never()).save(any());
        }

        @Test
        @DisplayName("登録済みの元でも MANAGE_CONTENT の無い DEPUTY は事前判定・取引内とも 404 ANNOUNCE_006（409 ANNOUNCE_003 を出さない）")
        void 登録済みでも作成資格なしが先() {
            when(sourceResolver.resolveSourceInfo(eq(AnnouncementScopeType.TEAM), eq(SCOPE_ID),
                    eq(AnnouncementSourceType.BLOG_POST), eq(SOURCE_ID), anyLong()))
                    .thenReturn(new AnnouncementSourceResolver.SourceInfo(
                            OTHER_AUTHOR, "ANN0723", null, null, AnnouncementVisibility.MEMBERS_AND_ABOVE, null));
            AnnouncementFeedEntity existing = AnnouncementFeedEntity.builder()
                    .scopeType(AnnouncementScopeType.TEAM).scopeId(SCOPE_ID)
                    .sourceType(AnnouncementSourceType.BLOG_POST).sourceId(SOURCE_ID).authorId(OTHER_AUTHOR)
                    .titleCache("ANN0723").visibility(AnnouncementVisibility.MEMBERS_AND_ABOVE).build();
            when(feedRepository.findBySourceTypeAndSourceIdAndScopeTypeAndScopeId(
                    AnnouncementSourceType.BLOG_POST, SOURCE_ID, AnnouncementScopeType.TEAM, SCOPE_ID))
                    .thenReturn(Optional.of(existing));
            deputyWithoutManageContent(AnnouncementScopeType.TEAM);

            assertCode(org.assertj.core.api.Assertions.catchThrowable(
                    () -> precheck.assertCreatable(AnnouncementScopeType.TEAM, SCOPE_ID,
                            AnnouncementSourceType.BLOG_POST, SOURCE_ID, DEPUTY)), AnnouncementErrorCode.ANNOUNCE_006);
            assertCode(org.assertj.core.api.Assertions.catchThrowable(
                    () -> creationService.createAnnouncement(AnnouncementScopeType.TEAM, SCOPE_ID,
                            AnnouncementSourceType.BLOG_POST, SOURCE_ID, DEPUTY)), AnnouncementErrorCode.ANNOUNCE_006);
            verify(feedRepository, never()).save(any());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC9 委員会スコープ不変
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC9 委員会スコープ（開放中）は委員会メンバーかどうかだけで判定し、MANAGE_CONTENT を照会しない")
    class CommitteeUnchanged {

        @BeforeEach
        void open() {
            when(extendedScopeGate.isClosed()).thenReturn(false);
        }

        @Test
        @DisplayName("委員会メンバーは他人の告知を解除・ピン留めできる（従来どおり）")
        void 委員会メンバーは解除とピン留めができる() {
            feed(AnnouncementScopeType.COMMITTEE, false);
            when(committeeMemberRepository.existsByCommitteeIdAndUserIdAndLeftAtIsNull(SCOPE_ID, DEPUTY))
                    .thenReturn(true);
            when(feedRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

            assertThatCode(() -> feedService.togglePin(FEED_ID, DEPUTY)).doesNotThrowAnyException();
            assertThatCode(() -> feedService.deleteAnnouncement(FEED_ID, DEPUTY)).doesNotThrowAnyException();
            verify(gate, never()).hasScopeAdminOrEffectivePermission(any(), any(), any(), any());
            verify(accessControlService, never()).hasPermission(any(), any(), any(), any());
        }

        @Test
        @DisplayName("委員会メンバーでない者は 403 ANNOUNCE_002（従来どおり）")
        void 委員会非メンバーは403() {
            feed(AnnouncementScopeType.COMMITTEE, false);
            when(committeeMemberRepository.existsByCommitteeIdAndUserIdAndLeftAtIsNull(SCOPE_ID, DEPUTY))
                    .thenReturn(false);

            assertThatThrownBy(() -> feedService.togglePin(FEED_ID, DEPUTY))
                    .satisfies(t -> assertCode(t, AnnouncementErrorCode.ANNOUNCE_002));
            assertThatThrownBy(() -> feedService.deleteAnnouncement(FEED_ID, DEPUTY))
                    .satisfies(t -> assertCode(t, AnnouncementErrorCode.ANNOUNCE_002));
            verify(feedRepository, never()).save(any());
            verify(feedRepository, never()).delete(any());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // CMP-261231-1138 AC-8b ピン留めの上限は事前判定も取引内も「有効なピン」の集計
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("CMP-261231-1138 AC-1138-8b 事前判定と取引内の上限判定が同じ集計を使う")
    class EffectivePinCount {

        @BeforeEach
        void admin() {
            stubDeputyRole(AnnouncementScopeType.TEAM);
            when(gate.hasScopeAdminOrEffectivePermission(eq(DEPUTY), eq(SCOPE_ID), anyString(), eq(MANAGE_CONTENT)))
                    .thenReturn(true);
            when(accessControlService.hasPermission(eq(DEPUTY), eq(SCOPE_ID), anyString(), eq(MANAGE_CONTENT)))
                    .thenReturn(true);
        }

        @Test
        @DisplayName("有効なピン4件なら両方とも通り、集計をそれぞれ1回呼ぶ")
        void 四件なら通る() {
            feed(AnnouncementScopeType.TEAM, false);
            when(feedQueryRepository.countEffectivePinned(AnnouncementScopeType.TEAM, SCOPE_ID)).thenReturn(4L);
            when(feedRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

            precheck.assertPinnable(FEED_ID, DEPUTY);
            verify(feedQueryRepository).countEffectivePinned(AnnouncementScopeType.TEAM, SCOPE_ID);
            feedService.togglePin(FEED_ID, DEPUTY);
            verify(feedQueryRepository, Mockito.times(2))
                    .countEffectivePinned(AnnouncementScopeType.TEAM, SCOPE_ID);
        }

        @Test
        @DisplayName("有効なピン5件なら両方とも 409 ANNOUNCE_004")
        void 五件なら409() {
            feed(AnnouncementScopeType.TEAM, false);
            when(feedQueryRepository.countEffectivePinned(AnnouncementScopeType.TEAM, SCOPE_ID)).thenReturn(5L);

            assertThatThrownBy(() -> precheck.assertPinnable(FEED_ID, DEPUTY))
                    .satisfies(t -> assertCode(t, AnnouncementErrorCode.ANNOUNCE_004));
            assertThatThrownBy(() -> feedService.togglePin(FEED_ID, DEPUTY))
                    .satisfies(t -> assertCode(t, AnnouncementErrorCode.ANNOUNCE_004));
        }

        @Test
        @DisplayName("ピン留めを外すときは集計を呼ばない")
        void 解除は集計しない() {
            feed(AnnouncementScopeType.TEAM, true);
            when(feedRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

            precheck.assertPinnable(FEED_ID, DEPUTY);
            feedService.togglePin(FEED_ID, DEPUTY);
            verify(feedQueryRepository, never()).countEffectivePinned(any(), any());
        }

        @Test
        @DisplayName("AC-1138-12 お知らせの判定・ピン留めの部品は掲示板の Repository を持たない")
        void 掲示板のリポジトリを直接持たない() {
            for (Class<?> type : java.util.List.of(AnnouncementSourcePublicationGuard.class,
                    AnnouncementFeedService.class, AnnouncementWritePrecheck.class,
                    AnnouncementFeedQueryRepository.class)) {
                assertThat(Arrays.stream(type.getDeclaredFields()).map(f -> f.getType().getPackageName()))
                        .as(type.getSimpleName()).doesNotContain("com.mannschaft.app.bulletin.repository");
            }
        }
    }

    /**
     * 対象クラスを最大のコンストラクタで組む。引数は登録済みの共有モック、お知らせパッケージ直下の具象クラスなら
     * 同じ共有モックで再帰的に組んだ実物、それ以外は新しいモックで埋める。
     */
    private static final class Wiring {

        private static final String PACKAGE = AnnouncementFeedService.class.getPackageName();
        private final Map<Class<?>, Object> instances = new HashMap<>();

        <T> T mock(Class<T> type) {
            T mock = Mockito.mock(type);
            instances.put(type, mock);
            return mock;
        }

        @SuppressWarnings("unchecked")
        <T> T build(Class<T> type) {
            Object existing = instances.get(type);
            if (existing != null) {
                return (T) existing;
            }
            boolean concreteInPackage = PACKAGE.equals(type.getPackageName())
                    && !type.isInterface() && !Modifier.isAbstract(type.getModifiers()) && !type.isEnum();
            if (!concreteInPackage) {
                return mock(type);
            }
            Constructor<?> constructor = Arrays.stream(type.getDeclaredConstructors())
                    .max(Comparator.comparingInt(Constructor::getParameterCount))
                    .orElseThrow();
            Object[] args = Arrays.stream(constructor.getParameterTypes()).map(this::build).toArray();
            try {
                constructor.setAccessible(true);
                T instance = (T) constructor.newInstance(args);
                instances.put(type, instance);
                return instance;
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("組み立てに失敗: " + type.getName(), e);
            }
        }
    }
}
