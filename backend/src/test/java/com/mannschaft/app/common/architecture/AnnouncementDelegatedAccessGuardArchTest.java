package com.mannschaft.app.common.architecture;

import com.mannschaft.app.common.architecture.fixtures.alic.AlicAllowedDelegatedCaller;
import com.mannschaft.app.common.architecture.fixtures.alic.AlicDelegatedTarget;
import com.mannschaft.app.common.architecture.fixtures.alic.AlicRogueDelegatedCaller;
import com.mannschaft.app.common.architecture.fixtures.alic.AlicRogueReadWriter;
import com.mannschaft.app.common.architecture.fixtures.alic.AlicTransactionalClassFreshRoleCaller;
import com.mannschaft.app.common.architecture.fixtures.alic.AlicTransactionalMethodFreshRoleCaller;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261011-0035 ALIC-1 の番人（AC-F02・F03・F04。試練 red）。
 *
 * <p>凍結ストアを使わない普通の検査（{@code FreezingArchRule} 不使用・{@code archunit_store} に触れない）。
 * 各規則は「本番に違反がない」に加えて、テスト専用のダミー（{@code fixtures.alic}）で
 * <b>負例を検出できること</b>、本番に<b>許可された辺が実在すること（空振りしない）</b>を確かめる。
 * 規則が参照する出陣で作る型・メソッドは文字列で持つ（コンパイルを壊さない）。</p>
 *
 * <ul>
 *   <li>F02: 委任入口（メソッド名に {@value #DELEGATED_MARK} を含む）は social.announcement の正規経路からだけ呼ぶ。</li>
 *   <li>F03: 既読の書き込み3メソッドは許可された3辺からだけ呼ぶ（辺単位の許可リスト）。</li>
 *   <li>F04: キャッシュなし役割解決と {@code OrgAnnouncementAudienceAccess} を {@code @Transactional} の
 *       クラス・メソッドから呼ばない。</li>
 * </ul>
 *
 * <p>F01（D-1・D-3・D-3T・D-5 の凍結ストア差分が削除行のみ）はここでは検査しない。出陣後の検分で
 * {@code git diff origin/main -- backend/src/test/resources/archunit_store/} が削除行だけであることを確かめる。</p>
 */
@DisplayName("CMP-261011-0035 ALIC-1 委任入口・既読書き込み・tx 境界の番人")
@Tag(ArchUnitTestTag.ARCHUNIT)
class AnnouncementDelegatedAccessGuardArchTest {

    static final String DELEGATED_MARK = "Delegated";

    // ───────── 対象（出陣で作る型は文字列で持つ） ─────────
    static final String RESOLVER = "com.mannschaft.app.common.visibility.AbstractContentVisibilityResolver";
    static final String BLOG_PREVIEW = "com.mannschaft.app.cms.service.BlogPostPreviewService";
    static final String BULLETIN_FACADE = "com.mannschaft.app.bulletin.service.BulletinReadFacade";
    static final String BULLETIN_READER = "com.mannschaft.app.bulletin.service.BulletinAnnouncementPreviewReader";
    static final String FEED_QUERY_SERVICE = "com.mannschaft.app.social.announcement.OrgAnnouncementFeedQueryService";
    static final String FEED_READABILITY = "com.mannschaft.app.social.announcement.OrgAnnouncementFeedReadability";
    static final String PREVIEW_SOURCE = "com.mannschaft.app.social.announcement.AnnouncementPreviewSourceService";

    static final String FEED_SERVICE = "com.mannschaft.app.social.announcement.AnnouncementFeedService";
    static final String READ_SERVICE = "com.mannschaft.app.social.announcement.AnnouncementReadService";
    static final String READ_COMMAND = "com.mannschaft.app.social.announcement.AnnouncementReadCommandService";

    static final String ROLE_RESOLVER = "com.mannschaft.app.dashboard.service.RoleResolver";
    static final String AUDIENCE_ACCESS = "com.mannschaft.app.social.announcement.OrgAnnouncementAudienceAccess";

    private static final Set<String> TX_ANNOTATIONS = Set.of(
            "org.springframework.transaction.annotation.Transactional", "jakarta.transaction.Transactional");

    // ════════════════════════════════════════ F02 ════════════════════════════════════════

    @Nested
    @DisplayName("AC-ALIC1-F02 委任入口は正規経路からだけ呼ぶ")
    class F02 {

        @Test
        @DisplayName("負例: 正規経路以外のダミーから委任入口を呼ぶと検出し、正規経路・委任でない入口は検出しない")
        void 負例を検出する() {
            JavaClasses fixtures = new ClassFileImporter().importClasses(
                    AlicDelegatedTarget.class, AlicAllowedDelegatedCaller.class, AlicRogueDelegatedCaller.class);
            Set<String> violations = callerViolations(fixtures,
                    owner -> owner.getFullName().equals(AlicDelegatedTarget.class.getName()),
                    name -> name.contains(DELEGATED_MARK),
                    Set.of(AlicAllowedDelegatedCaller.class.getName()));
            assertThat(violations).containsExactly(
                    AlicRogueDelegatedCaller.class.getName() + "#detail -> "
                            + AlicDelegatedTarget.class.getName() + "#readDelegated");
        }

        @Test
        @DisplayName("本番: 委任入口を正規経路以外から呼ばない（Resolver・BlogPostPreviewService・BulletinReadFacade・BulletinAnnouncementPreviewReader）")
        void 本番に違反がない() {
            JavaClasses production = ProductionClasses.get();
            Set<String> violations = new TreeSet<>();
            violations.addAll(callerViolations(production, F02::isResolverHierarchy,
                    name -> name.contains(DELEGATED_MARK), Set.of(BLOG_PREVIEW, BULLETIN_FACADE, BULLETIN_READER)));
            violations.addAll(callerViolations(production, owner -> owner.getFullName().equals(BLOG_PREVIEW),
                    name -> name.contains(DELEGATED_MARK), Set.of(PREVIEW_SOURCE)));
            violations.addAll(callerViolations(production, owner -> owner.getFullName().equals(BULLETIN_FACADE),
                    name -> name.contains(DELEGATED_MARK), Set.of(PREVIEW_SOURCE)));
            violations.addAll(callerViolations(production, owner -> owner.getFullName().equals(BULLETIN_READER),
                    name -> !name.startsWith("<"), Set.of(BULLETIN_FACADE)));
            assertThat(violations).as("委任入口の正規経路外の呼び出し").isEmpty();
        }

        @Test
        @DisplayName("正例: 正規経路 AnnouncementPreviewSourceService→Facade/PreviewService→Resolver の委任の辺が本番に実在する（規則が空振りしない）")
        void 正規経路の辺が実在する() {
            JavaClasses production = ProductionClasses.get();
            assertThat(edges(production, owner -> owner.getFullName().equals(BLOG_PREVIEW),
                    name -> name.contains(DELEGATED_MARK)))
                    .as("AnnouncementPreviewSourceService → BlogPostPreviewService#…Delegated…")
                    .anyMatch(edge -> edge.startsWith(PREVIEW_SOURCE + "#"));
            assertThat(edges(production, owner -> owner.getFullName().equals(BULLETIN_FACADE),
                    name -> name.contains(DELEGATED_MARK)))
                    .as("AnnouncementPreviewSourceService → BulletinReadFacade#…Delegated…")
                    .anyMatch(edge -> edge.startsWith(PREVIEW_SOURCE + "#"));
            assertThat(edges(production, owner -> owner.getFullName().equals(BULLETIN_READER), name -> !name.startsWith("<")))
                    .as("BulletinReadFacade → BulletinAnnouncementPreviewReader（bulletin の tx なし読取部品）")
                    .anyMatch(edge -> edge.startsWith(BULLETIN_FACADE + "#"));
            List<String> resolverEdges = edges(production, F02::isResolverHierarchy, name -> name.contains(DELEGATED_MARK));
            assertThat(resolverEdges).as("cms 側: BlogPostPreviewService → Resolver#…Delegated…")
                    .anyMatch(edge -> edge.startsWith(BLOG_PREVIEW + "#"));
            assertThat(resolverEdges).as("bulletin 側: Facade/Reader → Resolver#…Delegated…（F00 を委任役割で評価）")
                    .anyMatch(edge -> edge.startsWith(BULLETIN_FACADE + "#") || edge.startsWith(BULLETIN_READER + "#"));
        }

        private static boolean isResolverHierarchy(JavaClass owner) {
            return owner.getFullName().equals(RESOLVER) || owner.isAssignableTo(RESOLVER);
        }
    }

    // ════════════════════════════════════════ F03 ════════════════════════════════════════

    @Nested
    @DisplayName("AC-ALIC1-F03 既読の書き込みは許可3辺からだけ呼ぶ")
    class F03 {

        /** 許可辺（呼出元クラス#呼出元メソッド（* は任意） -> 呼出先クラス#メソッド）。 */
        static final Set<String> ALLOWED = Set.of(
                READ_COMMAND + "#* -> " + FEED_SERVICE + "#markAsRead",
                FEED_SERVICE + "#markAsRead -> " + READ_SERVICE + "#markAsRead",
                READ_COMMAND + "#* -> " + READ_SERVICE + "#markFeedIdsAsRead");

        @Test
        @DisplayName("負例: 判定部品を経ずに FeedService.markAsRead・ReadService.markAsRead を呼ぶダミーを2辺とも検出する")
        void 負例を検出する() {
            JavaClasses fixtures = new ClassFileImporter().importClasses(AlicRogueReadWriter.class);
            assertThat(violations(fixtures)).containsExactlyInAnyOrder(
                    AlicRogueReadWriter.class.getName() + "#bypass -> " + FEED_SERVICE + "#markAsRead",
                    AlicRogueReadWriter.class.getName() + "#bypass -> " + READ_SERVICE + "#markAsRead");
        }

        @Test
        @DisplayName("本番: 許可3辺以外（コントローラー・他の social サービス等）から既読の書き込みを呼ばない")
        void 本番に違反がない() {
            assertThat(violations(ProductionClasses.get())).as("許可されない既読書き込みの辺").isEmpty();
        }

        @Test
        @DisplayName("正例: 許可3辺が本番に実在する（規則が空振りしない）")
        void 許可3辺が実在する() {
            Set<String> actual = rawEdges(ProductionClasses.get()).stream()
                    .map(F03::generalize).collect(Collectors.toCollection(TreeSet::new));
            assertThat(actual).as("既読書き込みの実在辺").containsAll(ALLOWED);
        }

        private static Set<String> violations(JavaClasses classes) {
            return rawEdges(classes).stream()
                    .filter(edge -> !ALLOWED.contains(generalize(edge)))
                    .collect(Collectors.toCollection(TreeSet::new));
        }

        private static List<String> rawEdges(JavaClasses classes) {
            return calls(classes)
                    .filter(call -> isWriteTarget(call.getTarget().getOwner().getFullName(), call.getTarget().getName()))
                    .map(AnnouncementDelegatedAccessGuardArchTest::edge)
                    .distinct().toList();
        }

        private static boolean isWriteTarget(String owner, String method) {
            return (owner.equals(FEED_SERVICE) && method.equals("markAsRead"))
                    || (owner.equals(READ_SERVICE) && (method.equals("markAsRead") || method.equals("markFeedIdsAsRead")));
        }

        /** 判定部品からの辺は呼出元メソッドを問わない（* に寄せる）。 */
        private static String generalize(String edge) {
            return edge.startsWith(READ_COMMAND + "#") ? READ_COMMAND + "#*" + edge.substring(edge.indexOf(" -> ")) : edge;
        }
    }

    // ════════════════════════════════════════ F04 ════════════════════════════════════════

    @Nested
    @DisplayName("AC-ALIC1-F04 キャッシュなし役割解決と宛先資格判定を @Transactional の中から呼ばない")
    class F04 {

        @Test
        @DisplayName("負例: クラス全体 tx・メソッド tx のダミーからの呼び出しを検出し、tx のないメソッドは検出しない")
        void 負例を検出する() {
            JavaClasses fixtures = new ClassFileImporter().importClasses(
                    AlicTransactionalClassFreshRoleCaller.class, AlicTransactionalMethodFreshRoleCaller.class);
            assertThat(violations(fixtures)).containsExactlyInAnyOrder(
                    AlicTransactionalClassFreshRoleCaller.class.getName() + "#resolve -> "
                            + ROLE_RESOLVER + "#resolveViewerRolesFresh",
                    AlicTransactionalMethodFreshRoleCaller.class.getName() + "#insideTx -> "
                            + ROLE_RESOLVER + "#resolveViewerRoleForPreview");
        }

        @Test
        @DisplayName("本番: @Transactional のクラス・メソッドからキャッシュなし役割解決・OrgAnnouncementAudienceAccess を呼ばない")
        void 本番に違反がない() {
            assertThat(violations(ProductionClasses.get())).as("tx 内からの呼び出し").isEmpty();
        }

        @Test
        @DisplayName("正例: OrgAnnouncementAudienceAccess が本番に実在し、tx を持たず、呼び出し元がある（規則が空振りしない）")
        void 宛先資格判定が実在する() {
            JavaClasses production = ProductionClasses.get();
            assertThat(production.contain(AUDIENCE_ACCESS)).as("出陣で作る %s", AUDIENCE_ACCESS).isTrue();
            JavaClass access = production.get(AUDIENCE_ACCESS);
            assertThat(isTransactional(access)).as("判定部品はクラスに tx を持たない").isFalse();
            assertThat(access.getMethods()).noneMatch(F04::isTransactional);
            assertThat(edges(production, owner -> owner.getFullName().equals(AUDIENCE_ACCESS), name -> !name.startsWith("<")))
                    .as("呼び出し元（プレビュー・既読判定）").isNotEmpty();
            // 組織告知の一覧も同じ判定部品を、tx を持たない部品（OrgAnnouncementFeedReadability）と取りまとめ役
            // （OrgAnnouncementFeedQueryService）経由で呼ぶ（規則が一覧の経路で空振りしていないことの確認）
            assertThat(production.contain(FEED_READABILITY)).isTrue();
            assertThat(isTransactional(production.get(FEED_READABILITY))).as("一覧の判定部品はクラスに tx を持たない").isFalse();
            assertThat(production.get(FEED_READABILITY).getMethods()).noneMatch(F04::isTransactional);
            assertThat(edges(production, owner -> owner.getFullName().equals(AUDIENCE_ACCESS), name -> !name.startsWith("<")))
                    .as("一覧の判定部品 → OrgAnnouncementAudienceAccess").anyMatch(edge -> edge.startsWith(FEED_READABILITY + "#"));
            JavaClass queryService = production.get(FEED_QUERY_SERVICE);
            assertThat(isTransactional(queryService)).as("一覧の取りまとめ役は tx を持たない").isFalse();
            assertThat(queryService.getMethods()).noneMatch(F04::isTransactional);
            assertThat(edges(production, owner -> owner.getFullName().equals(FEED_READABILITY), name -> !name.startsWith("<")))
                    .as("取りまとめ役 → 一覧の判定部品").anyMatch(edge -> edge.startsWith(FEED_QUERY_SERVICE + "#"));
        }

        private static Set<String> violations(JavaClasses classes) {
            return calls(classes)
                    .filter(call -> isFreshTarget(call.getTarget().getOwner().getFullName(), call.getTarget().getName()))
                    .filter(call -> isTransactional(call.getOrigin()) || isTransactional(call.getOrigin().getOwner()))
                    .map(AnnouncementDelegatedAccessGuardArchTest::edge)
                    .collect(Collectors.toCollection(TreeSet::new));
        }

        private static boolean isFreshTarget(String owner, String method) {
            return (owner.equals(ROLE_RESOLVER)
                    && (method.equals("resolveViewerRolesFresh") || method.equals("resolveViewerRoleForPreview")))
                    || (owner.equals(AUDIENCE_ACCESS) && !method.startsWith("<"));
        }

        private static boolean isTransactional(JavaCodeUnit unit) {
            return TX_ANNOTATIONS.stream().anyMatch(unit::isAnnotatedWith);
        }

        private static boolean isTransactional(JavaClass owner) {
            return TX_ANNOTATIONS.stream().anyMatch(owner::isAnnotatedWith);
        }
    }

    // ═══════════════════════════════ CMP-261231-1620 AC-1620-14 ═══════════════════════════════

    static final String SOURCE_READABILITY = "com.mannschaft.app.social.announcement.AnnouncementSourceReadability";
    static final String DASHBOARD_SERVICE = "com.mannschaft.app.dashboard.service.DashboardService";

    /** 負例の材料: ダッシュボードが部品を飛ばして cms の委任入口を直接呼ぶ（F02 の規則が検出すべき辺）。 */
    static class S7RogueDashboardDelegatedCaller {
        private com.mannschaft.app.cms.service.BlogPostPreviewService blogPreviewService;

        Set<Long> bypass(com.mannschaft.app.cms.service.BlogPostPreviewService.PreviewBatch batch) {
            return blogPreviewService.filterPreviewReadableDelegated(batch, List.of(), "MEMBER");
        }
    }

    @Nested
    @DisplayName("CMP-261231-1620 AC-1620-14 ダッシュボードの元の判定の経路（F02 の許可リスト不変・F04・管理者判定を持たない）")
    class S7SourceReadability {

        @Test
        @DisplayName("F02 負例: ダッシュボード相当のクラスが cms の委任入口を直接呼ぶと、本番と同じ許可リストで検出する")
        void 部品を飛ばす委任の呼び出しを検出する() {
            JavaClasses fixtures = new ClassFileImporter().importClasses(S7RogueDashboardDelegatedCaller.class);
            Set<String> violations = callerViolations(fixtures, owner -> owner.getFullName().equals(BLOG_PREVIEW),
                    name -> name.contains(DELEGATED_MARK), Set.of(PREVIEW_SOURCE));
            // 辺の呼出元はトップレベルクラス名で記録する（入れ子の材料は本クラス名になる）
            assertThat(violations).containsExactly(AnnouncementDelegatedAccessGuardArchTest.class.getName()
                    + "#bypass -> " + BLOG_PREVIEW + "#filterPreviewReadableDelegated");
        }

        @Test
        @DisplayName("F02 正例: DashboardService → 部品 → AnnouncementPreviewSourceService → 各ドメインの一括の委任入口 → Resolver の一括判定の辺が実在する")
        void 新しい経路の辺が実在する() {
            JavaClasses production = ProductionClasses.get();
            assertThat(edges(production, owner -> owner.getFullName().equals(SOURCE_READABILITY), name -> name.equals("classify")))
                    .as("DashboardService → AnnouncementSourceReadability#classify")
                    .anyMatch(edge -> edge.startsWith(DASHBOARD_SERVICE + "#"));
            assertThat(edges(production, owner -> owner.getFullName().equals(PREVIEW_SOURCE), name -> name.equals("classifySources")))
                    .as("部品 → AnnouncementPreviewSourceService#classifySources")
                    .anyMatch(edge -> edge.startsWith(SOURCE_READABILITY + "#"));
            assertThat(edges(production, owner -> owner.getFullName().equals(BLOG_PREVIEW),
                    name -> name.equals("filterPreviewReadableDelegated")))
                    .as("AnnouncementPreviewSourceService → BlogPostPreviewService#filterPreviewReadableDelegated")
                    .anyMatch(edge -> edge.startsWith(PREVIEW_SOURCE + "#"));
            assertThat(edges(production, owner -> owner.getFullName().equals(BULLETIN_FACADE),
                    name -> name.equals("filterPreviewReadableDelegated")))
                    .as("AnnouncementPreviewSourceService → BulletinReadFacade#filterPreviewReadableDelegated")
                    .anyMatch(edge -> edge.startsWith(PREVIEW_SOURCE + "#"));
            List<String> resolverEdges = edges(production,
                    owner -> owner.getFullName().equals(RESOLVER) || owner.isAssignableTo(RESOLVER),
                    name -> name.contains(DELEGATED_MARK));
            assertThat(resolverEdges).as("cms: BlogPostPreviewService → Resolver#filterAccessibleForPreviewDelegated（一括）")
                    .anyMatch(edge -> edge.equals(BLOG_PREVIEW + "#filterPreviewReadableDelegated -> "
                            + "com.mannschaft.app.cms.visibility.BlogPostVisibilityResolver#filterAccessibleForPreviewDelegated"));
            assertThat(resolverEdges).as("bulletin: BulletinReadFacade → Resolver#filterAccessibleDelegated（一括）")
                    .anyMatch(edge -> edge.startsWith(BULLETIN_FACADE + "#filterPreviewReadableDelegated -> ")
                            && edge.endsWith("#filterAccessibleDelegated"));
            // 部品・DashboardService は委任入口を直接呼ばない（許可リストを変えていないので、呼べば F02 の本番の試験が赤になる）
            assertThat(edges(production, owner -> true, name -> name.contains(DELEGATED_MARK)))
                    .noneMatch(edge -> edge.startsWith(SOURCE_READABILITY + "#") || edge.startsWith(DASHBOARD_SERVICE + "#"));
        }

        @Test
        @DisplayName("F04 / D-3T: 部品は tx を持たず、部品を呼ぶメソッドも tx の外。部品 → OrgAnnouncementAudienceAccess#evaluateAcross、一覧の判定部品 → OrgAnnouncementAudienceAccess の辺を保つ")
        void 部品はtxの外で呼ぶ() {
            JavaClasses production = ProductionClasses.get();
            JavaClass component = production.get(SOURCE_READABILITY);
            assertThat(TX_ANNOTATIONS.stream().anyMatch(component::isAnnotatedWith)).as("部品のクラスに tx が無い").isFalse();
            assertThat(component.getMethods())
                    .noneMatch(m -> TX_ANNOTATIONS.stream().anyMatch(m::isAnnotatedWith));
            Set<String> txCallers = calls(production)
                    .filter(call -> call.getTarget().getOwner().getFullName().equals(SOURCE_READABILITY)
                            && call.getTarget().getName().equals("classify"))
                    .filter(call -> TX_ANNOTATIONS.stream().anyMatch(call.getOrigin()::isAnnotatedWith)
                            || TX_ANNOTATIONS.stream().anyMatch(call.getOrigin().getOwner()::isAnnotatedWith))
                    .map(AnnouncementDelegatedAccessGuardArchTest::edge)
                    .collect(Collectors.toCollection(TreeSet::new));
            assertThat(txCallers).as("tx の中から部品を呼ぶ辺").isEmpty();
            List<String> accessEdges = edges(production, owner -> owner.getFullName().equals(AUDIENCE_ACCESS),
                    name -> !name.startsWith("<"));
            assertThat(accessEdges).as("部品 → OrgAnnouncementAudienceAccess#evaluateAcross")
                    .contains(SOURCE_READABILITY + "#classify -> " + AUDIENCE_ACCESS + "#evaluateAcross");
            assertThat(accessEdges).as("既存の正例: 一覧の判定部品 → OrgAnnouncementAudienceAccess")
                    .anyMatch(edge -> edge.startsWith(FEED_READABILITY + "#"));
        }

        @Test
        @DisplayName("AC-1620-13(g1): 部品は役割の照会・SYSTEM_ADMIN の判定（isSystemAdmin・existsSystemAdminByUserId・getRoleName）を呼ばない")
        void 部品は管理者判定を持たない() {
            JavaClasses production = ProductionClasses.get();
            Set<String> forbidden = Set.of("isSystemAdmin", "existsSystemAdminByUserId", "getRoleName");
            assertThat(calls(production)
                    .filter(call -> topLevelOf(call).equals(SOURCE_READABILITY))
                    .filter(call -> forbidden.contains(call.getTarget().getName())
                            || call.getTarget().getOwner().getFullName().equals(ROLE_RESOLVER))
                    .map(AnnouncementDelegatedAccessGuardArchTest::edge).toList())
                    .as("部品からの管理者判定・役割の照会").isEmpty();
        }

        @Test
        @DisplayName("合成の規則は 1 か所: ダッシュボードと組織一覧は AnnouncementSourceReadability#compose・FeedGate#of を呼び、独自の課金ロック判定（isAnnouncementLocked・isLocked）を持たない")
        void 合成の規則は1か所() {
            JavaClasses production = ProductionClasses.get();
            List<String> composeEdges = edges(production, owner -> owner.getFullName().equals(SOURCE_READABILITY),
                    name -> name.equals("compose"));
            assertThat(composeEdges).anyMatch(edge -> edge.startsWith(DASHBOARD_SERVICE + "#"))
                    .anyMatch(edge -> edge.startsWith(FEED_QUERY_SERVICE + "#"));
            for (String owner : List.of(DASHBOARD_SERVICE, FEED_QUERY_SERVICE)) {
                assertThat(production.get(owner).getMethods())
                        .as(owner + " に独自の課金ロック判定が無い")
                        .noneMatch(m -> m.getName().equals("isAnnouncementLocked") || m.getName().equals("isLocked"));
            }
        }

        private static String topLevelOf(JavaMethodCall call) {
            String full = call.getOrigin().getOwner().getFullName();
            int dollar = full.indexOf('$');
            return dollar < 0 ? full : full.substring(0, dollar);
        }
    }

    // ═══════════════════ CMP-261231-1620 AC-1620-13(g1) 告知の課金の合成の下の到達可能性 ═══════════════════

    static final String ACCESS_CONTROL = "com.mannschaft.app.common.AccessControlService";
    static final String MEMBERSHIP_BATCH = "com.mannschaft.app.common.visibility.MembershipBatchQueryService";
    static final String USER_ROLE_REPOSITORY = "com.mannschaft.app.role.repository.UserRoleRepository";
    static final String FILTER_GATED = "filterAnnouncementGated";

    /**
     * 負例の材料: 合成（filterAnnouncementGated）の下の補助メソッド・lambda・インタフェースの実装の先と、呼び出し側が渡す関数の
     * lambda の中で、管理者判定・役割の解決・snapshot を呼ぶ（PLATFORM・利用者なしのように SQL を出さない引数を含む）。
     */
    static class S7RogueGatedFilter {
        private com.mannschaft.app.common.AccessControlService accessControlService;
        private com.mannschaft.app.common.visibility.MembershipBatchQueryService membershipBatchQueryService;
        private S7GateStep step;

        List<Long> page(List<Long> feeds, Long userId) {
            // 合成に渡らない lambda（合成の下ではない）は違反にしない
            feeds.forEach(feed -> accessControlService.getRoleName(userId, feed, "TEAM"));
            return filterAnnouncementGated(feeds, userId,
                    feed -> membershipBatchQueryService.snapshotForUser(null, Set.of(), Set.of(), Set.of()));
        }

        List<Long> filterAnnouncementGated(List<Long> feeds, Long userId, java.util.function.Function<Long, Object> ownerRoleOf) {
            helper(userId);
            step.run(userId);
            feeds.forEach(feed -> accessControlService.getRoleName(userId, null, "PLATFORM"));
            feeds.forEach(ownerRoleOf::apply);
            return feeds;
        }

        private void helper(Long userId) {
            accessControlService.isSystemAdmin(userId);
        }

        /** 合成から到達しないメソッドの呼び出しは違反にしない。 */
        void unrelated(Long userId) {
            accessControlService.isSystemAdmin(userId);
        }
    }

    interface S7GateStep {
        void run(Long userId);
    }

    static class S7RogueGateStep implements S7GateStep {
        private com.mannschaft.app.dashboard.service.RoleResolver roleResolver;

        @Override
        public void run(Long userId) {
            roleResolver.resolveViewerRoleForPreview(userId, "TEAM", 1L);
        }
    }

    @Nested
    @DisplayName("CMP-261231-1620 AC-1620-13(g1) 告知の課金と元の判定の合成（DashboardService#filterAnnouncementGated）から管理者判定・役割の解決・F00 の snapshot に到達しない")
    class S7GatedFilterReachability {

        @Test
        @DisplayName("負例: 補助メソッド・合成の中の lambda（PLATFORM の引数）・インタフェースの実装の先・呼び出し側が渡す関数の lambda（利用者なしの snapshot）を検出し、合成に渡らない lambda・到達しないメソッドは検出しない")
        void 負例を検出する() {
            JavaClasses fixtures = new ClassFileImporter().importClasses(
                    S7RogueGatedFilter.class, S7GateStep.class, S7RogueGateStep.class);
            GateRoots roots = gateRoots(fixtures, S7RogueGatedFilter.class);
            assertThat(roots.callSites()).as("合成の呼び出し箇所").isEqualTo(1);
            List<String> violations = new java.util.ArrayList<>(roots.violations());
            violations.addAll(forbiddenReachable(fixtures, roots.units(), new java.util.HashSet<>()));
            assertThat(violations.stream().map(v -> v.substring(v.indexOf(" -> ") + 4)).toList())
                    .containsExactlyInAnyOrder(
                            MEMBERSHIP_BATCH + "#snapshotForUser",
                            ACCESS_CONTROL + "#isSystemAdmin",
                            ROLE_RESOLVER + "#resolveViewerRoleForPreview",
                            ACCESS_CONTROL + "#getRoleName");
        }

        @Test
        @DisplayName("本番: filterAnnouncementGated と、呼び出し側がそれに渡す所有スコープの役割の関数から推移的に到達するどのメソッドも、isSystemAdmin・getRoleName・existsSystemAdminByUserId・RoleResolver の役割の解決・snapshotForUser を（どの引数・どのオーバーロードでも）呼ばない")
        void 本番に違反がない() throws Exception {
            JavaClasses production = ProductionClasses.get();
            GateRoots roots = gateRoots(production, Class.forName(DASHBOARD_SERVICE));
            // 空振りしない: 呼び出し箇所（チーム 2・組織 1）の関数がそれぞれ取れている
            assertThat(roots.callSites()).as("filterAnnouncementGated の呼び出し箇所").isGreaterThanOrEqualTo(3);
            assertThat(roots.functionsPerSite()).as("呼び出し箇所ごとの所有スコープの役割の関数").allMatch(n -> n >= 1);
            assertThat(roots.violations()).as("所有スコープの役割の関数の中の管理者判定・役割の解決・snapshot").isEmpty();

            Set<JavaCodeUnit> reached = new java.util.HashSet<>();
            assertThat(forbiddenReachable(production, roots.units(), reached))
                    .as("合成の下から到達する管理者判定・役割の解決・snapshot").isEmpty();
            // 空振りしない: 合成の下の既知の辺（合成の規則・課金の一括判定）まで実際に辿れている
            Set<String> reachedNames = reached.stream()
                    .map(u -> u.getOwner().getFullName() + "#" + u.getName()).collect(Collectors.toSet());
            assertThat(reachedNames).as("到達したメソッド")
                    .contains(DASHBOARD_SERVICE + "#" + FILTER_GATED, SOURCE_READABILITY + "#compose")
                    .anyMatch(name -> name.startsWith("com.mannschaft.app.payment.service.PaymentGateService")
                            && name.endsWith("#checkAccessBatch"));
        }
    }

    /**
     * 合成の根。{@code units} は filterAnnouncementGated 自身と、呼び出し側が渡す関数（lambda）の本体から呼ぶ本番のメソッド。
     * {@code violations} は関数の本体で直接の禁止の呼び出し。
     */
    record GateRoots(Set<JavaCodeUnit> units, List<String> violations, int callSites, List<Integer> functionsPerSite) {
    }

    /**
     * ArchUnit は lambda の本体の呼び出しを囲むメソッドのものとして取り込むので、呼び出し側（例: getTeamDashboard）で作られ
     * 合成の中で呼ばれる関数（{@code ownerRoleOf}）の中身だけを区別できない。そこでバイトコードを直接読み、filterAnnouncementGated の
     * 呼び出しの直前（その前の最後の通常の呼び出しより後）の invokedynamic が指す実装を、合成に渡る関数として根に加える。
     */
    static GateRoots gateRoots(JavaClasses classes, Class<?> owner) {
        Map<String, List<Object[]>> events = bytecodeEvents(owner);
        String internal = owner.getName().replace('.', '/');
        JavaClass ownerClass = classes.get(owner);
        Set<JavaCodeUnit> units = ownerClass.getMethods().stream().filter(m -> m.getName().equals(FILTER_GATED))
                .collect(Collectors.toCollection(java.util.HashSet::new));
        List<String> violations = new java.util.ArrayList<>();
        List<Integer> perSite = new java.util.ArrayList<>();
        int sites = 0;
        for (List<Object[]> body : events.values()) {
            List<org.springframework.asm.Handle> pending = new java.util.ArrayList<>();
            for (Object[] event : body) {
                if (event[0] instanceof org.springframework.asm.Handle handle) {
                    pending.add(handle);
                    continue;
                }
                if (event[0].equals(internal) && event[1].equals(FILTER_GATED)) {
                    sites++;
                    perSite.add(pending.size());
                    for (org.springframework.asm.Handle handle : pending) {
                        functionBody(classes, events, internal, handle, units, violations, new java.util.HashSet<>());
                    }
                }
                pending.clear();
            }
        }
        return new GateRoots(units, violations, sites, perSite);
    }

    /** 関数の実装（lambda の本体なら中身の呼び出し、メソッド参照ならその先）を根・違反へ振り分ける。 */
    private static void functionBody(JavaClasses classes, Map<String, List<Object[]>> events, String internal,
                                     org.springframework.asm.Handle handle, Set<JavaCodeUnit> units, List<String> violations,
                                     Set<String> seen) {
        String key = handle.getName() + handle.getDesc();
        if (handle.getOwner().equals(internal) && handle.getName().startsWith("lambda$")) {
            if (!seen.add(key)) {
                return;
            }
            for (Object[] event : events.getOrDefault(key, List.of())) {
                if (event[0] instanceof org.springframework.asm.Handle nested) {
                    functionBody(classes, events, internal, nested, units, violations, seen);
                } else {
                    target(classes, (String) event[0], (String) event[1], (String) event[2], handle.getName(), units, violations);
                }
            }
        } else {
            target(classes, handle.getOwner(), handle.getName(), handle.getDesc(), "関数", units, violations);
        }
    }

    private static void target(JavaClasses classes, String owner, String name, String desc, String from,
                               Set<JavaCodeUnit> units, List<String> violations) {
        String ownerName = owner.replace('/', '.');
        if (!ownerName.startsWith(ProductionClasses.PRODUCTION_ROOT)) {
            return;
        }
        if (!classes.contain(ownerName)) {
            // 取り込んでいない型（材料の検査）は型名の一致で判定する
            if (forbiddenName(ownerName, name)) {
                violations.add(from + " -> " + ownerName + "#" + name);
            }
            return;
        }
        JavaClass ownerClass = classes.get(ownerName);
        if (forbiddenTarget(name, ownerClass)) {
            violations.add(from + " -> " + ownerName + "#" + name);
            return;
        }
        java.util.stream.Stream.concat(java.util.stream.Stream.of(ownerClass),
                        java.util.stream.Stream.concat(ownerClass.getAllRawSuperclasses().stream(),
                                ownerClass.getAllRawInterfaces().stream()))
                .flatMap(type -> type.getCodeUnits().stream())
                .filter(unit -> unit.getName().equals(name) && unit.getDescriptor().equals(desc))
                .forEach(units::add);
    }

    /** クラスのバイトコードを読み、メソッドごと（名前＋記述子）に呼び出し（{owner, name, desc}）と invokedynamic の実装を順に並べる。 */
    private static Map<String, List<Object[]>> bytecodeEvents(Class<?> owner) {
        String resource = "/" + owner.getName().replace('.', '/') + ".class";
        try (java.io.InputStream in = owner.getResourceAsStream(resource)) {
            Map<String, List<Object[]>> events = new java.util.LinkedHashMap<>();
            new org.springframework.asm.ClassReader(java.util.Objects.requireNonNull(in, resource)).accept(
                    new org.springframework.asm.ClassVisitor(org.springframework.asm.SpringAsmInfo.ASM_VERSION) {
                        @Override
                        public org.springframework.asm.MethodVisitor visitMethod(int access, String name, String desc,
                                                                               String signature, String[] exceptions) {
                            List<Object[]> body = new java.util.ArrayList<>();
                            events.put(name + desc, body);
                            return new org.springframework.asm.MethodVisitor(org.springframework.asm.SpringAsmInfo.ASM_VERSION) {
                                @Override
                                public void visitMethodInsn(int opcode, String insnOwner, String insnName, String insnDesc,
                                                            boolean isInterface) {
                                    body.add(new Object[] {insnOwner, insnName, insnDesc});
                                }

                                @Override
                                public void visitInvokeDynamicInsn(String indyName, String indyDesc,
                                                                   org.springframework.asm.Handle bootstrap, Object... args) {
                                    for (Object arg : args) {
                                        if (arg instanceof org.springframework.asm.Handle implementation) {
                                            body.add(new Object[] {implementation});
                                        }
                                    }
                                }
                            };
                        }
                    }, org.springframework.asm.ClassReader.SKIP_DEBUG);
            return events;
        } catch (java.io.IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }

    /**
     * 根から推移的に到達するコード（com.mannschaft.app 内。メソッド・コンストラクタの呼び出し、メソッド参照、インタフェース・
     * 親クラスのメソッドの呼び出しはそのすべての実装）を辿り、禁止の呼び出しを「呼出元#メソッド -> 呼出先#メソッド」で返す。
     * 到達したメソッドの中の lambda の本体の呼び出しは、ArchUnit が囲むメソッドの呼び出しとして取り込むので含まれる（過大に取る側）。
     * 辿れない先（JDK・外部ライブラリ）は辿らない。
     */
    static List<String> forbiddenReachable(JavaClasses classes, Set<JavaCodeUnit> roots, Set<JavaCodeUnit> reached) {
        java.util.ArrayDeque<JavaCodeUnit> queue = new java.util.ArrayDeque<>(roots);
        Set<String> violations = new TreeSet<>();
        while (!queue.isEmpty()) {
            JavaCodeUnit unit = queue.poll();
            if (!reached.add(unit)) {
                continue;
            }
            List<com.tngtech.archunit.core.domain.AccessTarget.CodeUnitAccessTarget> targets = new java.util.ArrayList<>();
            unit.getMethodCallsFromSelf().forEach(call -> targets.add(call.getTarget()));
            unit.getConstructorCallsFromSelf().forEach(call -> targets.add(call.getTarget()));
            unit.getMethodReferencesFromSelf().forEach(ref -> targets.add(ref.getTarget()));
            unit.getConstructorReferencesFromSelf().forEach(ref -> targets.add(ref.getTarget()));
            for (var target : targets) {
                JavaClass targetOwner = target.getOwner();
                if (!targetOwner.getPackageName().startsWith(ProductionClasses.PRODUCTION_ROOT)) {
                    continue;
                }
                if (forbiddenTarget(target.getName(), targetOwner)) {
                    violations.add(unit.getOwner().getFullName() + "#" + unit.getName() + " -> "
                            + targetOwner.getFullName() + "#" + target.getName());
                    continue;
                }
                target.resolveMember().ifPresent(resolved -> {
                    queue.add(resolved);
                    overrides(resolved).forEach(queue::add);
                });
            }
        }
        return List.copyOf(violations);
    }

    /** 合成の下で呼んではならない呼び出し先か（引数に依らず、オーバーロードのどれでも）。 */
    private static boolean forbiddenTarget(String name, JavaClass targetOwner) {
        return (isOrImplements(targetOwner, ACCESS_CONTROL) && (name.equals("isSystemAdmin") || name.equals("getRoleName")))
                || (isOrImplements(targetOwner, USER_ROLE_REPOSITORY) && name.equals("existsSystemAdminByUserId"))
                || (isOrImplements(targetOwner, ROLE_RESOLVER) && name.startsWith("resolveViewerRole"))
                || (isOrImplements(targetOwner, MEMBERSHIP_BATCH) && name.equals("snapshotForUser"));
    }

    private static boolean forbiddenName(String ownerName, String name) {
        return (ownerName.equals(ACCESS_CONTROL) && (name.equals("isSystemAdmin") || name.equals("getRoleName")))
                || (ownerName.equals(USER_ROLE_REPOSITORY) && name.equals("existsSystemAdminByUserId"))
                || (ownerName.equals(ROLE_RESOLVER) && name.startsWith("resolveViewerRole"))
                || (ownerName.equals(MEMBERSHIP_BATCH) && name.equals("snapshotForUser"));
    }

    private static boolean isOrImplements(JavaClass owner, String typeName) {
        return owner.getFullName().equals(typeName) || owner.isAssignableTo(typeName);
    }

    /** インタフェース・親クラスのメソッドを上書きする、取り込んだクラスのメソッド（動的な振り分けの先を過大に取る）。 */
    private static java.util.stream.Stream<JavaCodeUnit> overrides(JavaCodeUnit method) {
        if (method.isConstructor() || method.getModifiers().contains(com.tngtech.archunit.core.domain.JavaModifier.STATIC)) {
            return java.util.stream.Stream.empty();
        }
        return method.getOwner().getAllSubclasses().stream()
                .flatMap(sub -> sub.getCodeUnits().stream())
                .filter(u -> u.getName().equals(method.getName()) && u.getDescriptor().equals(method.getDescriptor()));
    }

    // ════════════════════════════════════════ 共通 ════════════════════════════════════════

    private static java.util.stream.Stream<JavaMethodCall> calls(JavaClasses classes) {
        return classes.stream().flatMap(javaClass -> javaClass.getMethodCallsFromSelf().stream());
    }

    /** 「呼出元トップレベルクラス#呼出元メソッド -> 呼出先クラス#メソッド」。lambda は囲むメソッド名に戻す。 */
    static String edge(JavaMethodCall call) {
        return topLevel(call.getOrigin().getOwner().getFullName()) + "#" + originName(call.getOrigin().getName())
                + " -> " + call.getTarget().getOwner().getFullName() + "#" + call.getTarget().getName();
    }

    /** 対象への呼び出し辺のうち、許可呼出元・対象自身（同一クラス階層）以外からのもの。 */
    static Set<String> callerViolations(JavaClasses classes, Predicate<JavaClass> targetOwner,
                                        Predicate<String> methodName, Set<String> allowedCallers) {
        return calls(classes)
                .filter(call -> targetOwner.test(call.getTarget().getOwner()) && methodName.test(call.getTarget().getName()))
                .filter(call -> {
                    String caller = topLevel(call.getOrigin().getOwner().getFullName());
                    return !allowedCallers.contains(caller) && !targetOwner.test(call.getOrigin().getOwner());
                })
                .map(AnnouncementDelegatedAccessGuardArchTest::edge)
                .collect(Collectors.toCollection(TreeSet::new));
    }

    static List<String> edges(JavaClasses classes, Predicate<JavaClass> targetOwner, Predicate<String> methodName) {
        return calls(classes)
                .filter(call -> targetOwner.test(call.getTarget().getOwner()) && methodName.test(call.getTarget().getName()))
                .map(AnnouncementDelegatedAccessGuardArchTest::edge)
                .distinct().toList();
    }

    private static String topLevel(String fullName) {
        int dollar = fullName.indexOf('$');
        return dollar < 0 ? fullName : fullName.substring(0, dollar);
    }

    private static String originName(String name) {
        if (name.startsWith("lambda$")) {
            String[] parts = name.split("\\$");
            return parts.length > 1 ? parts[1] : name;
        }
        return name;
    }
}
