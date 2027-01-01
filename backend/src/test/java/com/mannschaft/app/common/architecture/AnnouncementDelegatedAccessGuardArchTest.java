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

    /**
     * 呼び出し側の関数の先のインタフェース（実装が禁止の呼び出しをする）。抽象メソッドが 2 つなので lambda では実装できず、
     * 実装は取り込んだクラスの階層で決まる（関数値としてではなく、実装を辿って検出する）。
     */
    interface S7RoleStep {
        Object roleOf(Long feed);

        String label();
    }

    /** 抽象メソッドが 1 つの自前の関数型（@FunctionalInterface は付けない）。 */
    interface S7RoleFunction {
        Object roleOf(Long feed);
    }

    static class S7PlatformRoleStep implements S7RoleStep {
        private com.mannschaft.app.common.AccessControlService accessControlService;

        @Override
        public Object roleOf(Long feed) {
            return accessControlService.getRoleName(feed, null, "PLATFORM");
        }

        @Override
        public String label() {
            return "platform";
        }
    }

    /** 負例: 呼び出し側が渡す lambda の中でインタフェースを呼び、その実装が PLATFORM の getRoleName を呼ぶ。 */
    static class S7CallerLambdaViaInterface {
        private S7RoleStep roleStep;

        List<Long> page(List<Long> feeds, Long userId) {
            return filterAnnouncementGated(feeds, userId, feed -> roleStep.roleOf(feed));
        }

        List<Long> filterAnnouncementGated(List<Long> feeds, Long userId, java.util.function.Function<Long, Object> ownerRoleOf) {
            feeds.forEach(ownerRoleOf::apply);
            return feeds;
        }
    }

    /** 負例: 呼び出し側がインタフェース型のメソッド参照を渡し、その実装が PLATFORM の getRoleName を呼ぶ。 */
    static class S7CallerInterfaceMethodReference {
        private S7RoleStep roleStep;

        List<Long> page(List<Long> feeds, Long userId) {
            return filterAnnouncementGated(feeds, userId, roleStep::roleOf);
        }

        List<Long> filterAnnouncementGated(List<Long> feeds, Long userId, java.util.function.Function<Long, Object> ownerRoleOf) {
            feeds.forEach(ownerRoleOf::apply);
            return feeds;
        }
    }

    /**
     * 負例（引数の取り違え）: 本物の関数を先に変数へ置き、通常の呼び出しを挟み、無関係な lambda を別の変数へ置いてから、本物を渡す。
     * 渡した値（isSystemAdmin）だけを検出し、無関係な lambda（getRoleName）は検出しない。
     */
    static class S7CallerStoredFunction {
        private com.mannschaft.app.common.AccessControlService accessControlService;

        List<Long> page(List<Long> feeds, Long userId) {
            java.util.function.Function<Long, Object> real = feed -> accessControlService.isSystemAdmin(userId);
            feeds.size();
            java.util.function.Function<Long, Object> unrelated = feed -> accessControlService.getRoleName(userId, feed, "TEAM");
            return filterAnnouncementGated(feeds, userId, real);
        }

        List<Long> filterAnnouncementGated(List<Long> feeds, Long userId, java.util.function.Function<Long, Object> ownerRoleOf) {
            feeds.forEach(ownerRoleOf::apply);
            return feeds;
        }
    }

    /** 負例（特定できない値）: 呼び出し側の引数を素通しで渡す。中身を特定できないので fail-closed で違反にする。 */
    static class S7CallerUnresolvedFunction {
        List<Long> page(List<Long> feeds, Long userId, java.util.function.Function<Long, Object> given) {
            return filterAnnouncementGated(feeds, userId, given);
        }

        List<Long> filterAnnouncementGated(List<Long> feeds, Long userId, java.util.function.Function<Long, Object> ownerRoleOf) {
            feeds.forEach(ownerRoleOf::apply);
            return feeds;
        }
    }

    /** 親クラスの具象メソッドが禁止の呼び出しをする（実装クラスは宣言を持たず継承する）。 */
    static class S7RoleBase {
        private com.mannschaft.app.common.AccessControlService accessControlService;

        public Object roleOf(Long feed) {
            return accessControlService.getRoleName(feed, null, "PLATFORM");
        }

        public String label() {
            return "base";
        }
    }

    static class S7InheritedRoleStep extends S7RoleBase implements S7RoleStep {
    }

    /** 負例: 呼び出し側の lambda が、取り込んだ別の関数値を呼ぶ（中身を特定できない）。 */
    static class S7CallerCapturedFunction {
        private com.mannschaft.app.common.AccessControlService accessControlService;

        List<Long> page(List<Long> feeds, Long userId) {
            java.util.function.Function<Long, Object> real = feed -> accessControlService.isSystemAdmin(userId);
            return filterAnnouncementGated(feeds, userId, feed -> real.apply(feed));
        }

        List<Long> filterAnnouncementGated(List<Long> feeds, Long userId, java.util.function.Function<Long, Object> ownerRoleOf) {
            feeds.forEach(ownerRoleOf::apply);
            return feeds;
        }
    }

    /** 負例: 関数値を受け手にするメソッド参照（real::apply）を渡す。 */
    static class S7CallerCapturedMethodReference {
        private com.mannschaft.app.common.AccessControlService accessControlService;

        List<Long> page(List<Long> feeds, Long userId) {
            java.util.function.Function<Long, Object> real = feed -> accessControlService.isSystemAdmin(userId);
            return filterAnnouncementGated(feeds, userId, real::apply);
        }

        List<Long> filterAnnouncementGated(List<Long> feeds, Long userId, java.util.function.Function<Long, Object> ownerRoleOf) {
            feeds.forEach(ownerRoleOf::apply);
            return feeds;
        }
    }

    /** 負例: 片方の分岐だけ lambda を代入し、もう片方は引数のまま渡す（引数の経路を合流で落とさない）。 */
    static class S7CallerBranchParameter {
        List<Long> page(List<Long> feeds, Long userId, java.util.function.Function<Long, Object> given, boolean replace) {
            if (replace) {
                given = feed -> null;
            }
            return filterAnnouncementGated(feeds, userId, given);
        }

        List<Long> filterAnnouncementGated(List<Long> feeds, Long userId, java.util.function.Function<Long, Object> ownerRoleOf) {
            feeds.forEach(ownerRoleOf::apply);
            return feeds;
        }
    }

    /** 負例: 関数の引数が @FunctionalInterface の無い自前のインタフェース（抽象メソッド 1 つ）。 */
    static class S7CallerCustomSam {
        private com.mannschaft.app.common.AccessControlService accessControlService;

        List<Long> page(List<Long> feeds, Long userId) {
            return filterAnnouncementGated(feeds, userId, feed -> accessControlService.getRoleName(feed, null, "PLATFORM"));
        }

        List<Long> filterAnnouncementGated(List<Long> feeds, Long userId, S7RoleFunction ownerRoleOf) {
            feeds.forEach(ownerRoleOf::roleOf);
            return feeds;
        }
    }

    /** 負例: 合成の下の補助メソッドが受け取った関数値を呼ぶ（中身を特定できない）。 */
    static class S7HelperAppliesFunction {
        List<Long> filterAnnouncementGated(List<Long> feeds, Long userId, java.util.function.Function<Long, Object> ownerRoleOf) {
            feeds.forEach(feed -> applyRole(ownerRoleOf, feed));
            return feeds;
        }

        private Object applyRole(java.util.function.Function<Long, Object> function, Long feed) {
            return function.apply(feed);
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
            List<String> violations = allViolations(fixtures, roots);
            assertThat(violations.stream().map(v -> v.substring(v.indexOf(" -> ") + 4)).toList())
                    .containsExactlyInAnyOrder(
                            MEMBERSHIP_BATCH + "#snapshotForUser",
                            ACCESS_CONTROL + "#isSystemAdmin",
                            ROLE_RESOLVER + "#resolveViewerRoleForPreview",
                            ACCESS_CONTROL + "#getRoleName");
        }

        @Test
        @DisplayName("負例: 呼び出し側の lambda の中のインタフェースの呼び出し・インタフェース型のメソッド参照は、その実装（PLATFORM の getRoleName）まで辿って検出する")
        void 呼び出し側の関数の先の実装を検出する() {
            for (Class<?> caller : List.of(S7CallerLambdaViaInterface.class, S7CallerInterfaceMethodReference.class)) {
                JavaClasses fixtures = new ClassFileImporter().importClasses(
                        caller, S7RoleStep.class, S7PlatformRoleStep.class);
                GateRoots roots = gateRoots(fixtures, caller);
                assertThat(roots.functionsPerSite()).as(caller.getSimpleName() + " の呼び出し箇所ごとの関数").containsExactly(1);
                assertThat(allViolations(fixtures, roots)).as(caller.getSimpleName())
                        .containsExactly(S7PlatformRoleStep.class.getName() + "#roleOf -> " + ACCESS_CONTROL + "#getRoleName");
            }
        }

        @Test
        @DisplayName("負例: 渡した値そのものを辿る（先に変数へ置いた本物を検出し、直前の無関係な lambda は検出しない）。特定できない値は fail-closed で違反にする")
        void 渡した値だけを関数とする() {
            JavaClasses stored = new ClassFileImporter().importClasses(S7CallerStoredFunction.class);
            GateRoots storedRoots = gateRoots(stored, S7CallerStoredFunction.class);
            assertThat(storedRoots.functionsPerSite()).containsExactly(1);
            assertThat(allViolations(stored, storedRoots).stream().map(v -> v.substring(v.indexOf(" -> ") + 4)).toList())
                    .containsExactly(ACCESS_CONTROL + "#isSystemAdmin");

            JavaClasses unresolved = new ClassFileImporter().importClasses(S7CallerUnresolvedFunction.class);
            GateRoots unresolvedRoots = gateRoots(unresolved, S7CallerUnresolvedFunction.class);
            assertThat(unresolvedRoots.violations()).singleElement().asString().contains(UNRESOLVED);
        }

        @Test
        @DisplayName("負例: 実装クラスが親クラスから継承した具象メソッド（禁止の呼び出し）まで辿って検出する")
        void 継承した実装を検出する() {
            JavaClasses fixtures = new ClassFileImporter().importClasses(
                    S7CallerLambdaViaInterface.class, S7RoleStep.class, S7RoleBase.class, S7InheritedRoleStep.class);
            GateRoots roots = gateRoots(fixtures, S7CallerLambdaViaInterface.class);
            assertThat(allViolations(fixtures, roots))
                    .containsExactly(S7RoleBase.class.getName() + "#roleOf -> " + ACCESS_CONTROL + "#getRoleName");
        }

        @Test
        @DisplayName("負例（fail-closed）: 取り込んだ関数値の呼び出し・関数値のメソッド参照・どれか 1 つの経路で引数から来る値・補助メソッドでの関数値の呼び出しは、中身を特定できないとして違反にする")
        void 特定できない関数値は違反にする() {
            for (Class<?> caller : List.of(S7CallerCapturedFunction.class, S7CallerCapturedMethodReference.class,
                    S7CallerBranchParameter.class, S7HelperAppliesFunction.class)) {
                JavaClasses fixtures = new ClassFileImporter().importClasses(caller);
                List<String> violations = allViolations(fixtures, gateRoots(fixtures, caller));
                assertThat(violations).as(caller.getSimpleName()).isNotEmpty().allMatch(v -> v.contains(UNRESOLVED));
            }
        }

        @Test
        @DisplayName("負例: @FunctionalInterface の無い自前の関数型（抽象メソッド 1 つ）の引数も関数として辿る")
        void 自前の関数型の引数を辿る() {
            JavaClasses fixtures = new ClassFileImporter().importClasses(S7CallerCustomSam.class, S7RoleFunction.class);
            GateRoots roots = gateRoots(fixtures, S7CallerCustomSam.class);
            assertThat(roots.functionsPerSite()).containsExactly(1);
            assertThat(allViolations(fixtures, roots).stream().map(v -> v.substring(v.indexOf(" -> ") + 4)).toList())
                    .containsExactly(ACCESS_CONTROL + "#getRoleName");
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

    static final String UNRESOLVED = "関数の値を特定できない";

    static List<String> allViolations(JavaClasses classes, GateRoots roots) {
        List<String> violations = new java.util.ArrayList<>(roots.violations());
        violations.addAll(forbiddenReachable(classes, roots.units(), new java.util.HashSet<>()));
        return violations;
    }

    /**
     * ArchUnit は lambda の本体の呼び出しを囲むメソッドのものとして取り込むので、呼び出し側（例: getTeamDashboard）で作られ
     * 合成の中で呼ばれる関数（{@code ownerRoleOf}）の中身だけを区別できない。そこでバイトコードを直接読み（ASM の
     * {@link org.objectweb.asm.tree.analysis.SourceInterpreter} による値の出どころの解析）、filterAnnouncementGated の呼び出しの
     * 関数型（java.util.function・@FunctionalInterface）の引数に実際に渡る値を、局所変数の格納・キャストを遡って invokedynamic の実装
     * まで特定し、根に加える。特定できない値（引数・フィールド・呼び出しの戻り値など）は fail-closed で違反にする。
     */
    static GateRoots gateRoots(JavaClasses classes, Class<?> owner) {
        org.objectweb.asm.tree.ClassNode classNode = classNode(owner);
        Map<String, org.objectweb.asm.tree.MethodNode> methods = new java.util.HashMap<>();
        classNode.methods.forEach(m -> methods.put(m.name + m.desc, m));
        JavaClass ownerClass = classes.get(owner);
        Set<JavaCodeUnit> units = ownerClass.getMethods().stream().filter(m -> m.getName().equals(FILTER_GATED))
                .collect(Collectors.toCollection(java.util.HashSet::new));
        List<String> violations = new java.util.ArrayList<>();
        List<Integer> perSite = new java.util.ArrayList<>();
        int sites = 0;
        for (org.objectweb.asm.tree.MethodNode method : classNode.methods) {
            org.objectweb.asm.tree.analysis.Frame<org.objectweb.asm.tree.analysis.SourceValue>[] frames = frames(classNode, method);
            for (int index = 0; index < method.instructions.size(); index++) {
                if (!(method.instructions.get(index) instanceof org.objectweb.asm.tree.MethodInsnNode call)
                        || !call.owner.equals(classNode.name) || !call.name.equals(FILTER_GATED)) {
                    continue;
                }
                sites++;
                org.objectweb.asm.Type[] arguments = org.objectweb.asm.Type.getArgumentTypes(call.desc);
                var frame = frames[index];
                String site = method.name + "#" + FILTER_GATED;
                Set<org.objectweb.asm.Handle> handles = new java.util.LinkedHashSet<>();
                for (int arg = 0; arg < arguments.length; arg++) {
                    if (!isFunctionType(arguments[arg])) {
                        continue;
                    }
                    var value = frame.getStack(frame.getStackSize() - arguments.length + arg);
                    resolveHandles(method, frames, value, handles, violations, site, new java.util.HashSet<>());
                }
                perSite.add(handles.size());
                for (org.objectweb.asm.Handle handle : handles) {
                    functionBody(classes, methods, classNode.name, handle, units, violations, new java.util.HashSet<>());
                }
            }
        }
        return new GateRoots(units, violations, sites, perSite);
    }

    /** 関数型の引数か（抽象メソッドが 1 つのインタフェース。型を確かめられないものも関数として扱う＝fail-closed）。 */
    private static boolean isFunctionType(org.objectweb.asm.Type type) {
        return type.getSort() == org.objectweb.asm.Type.OBJECT && samMethodName(type.getClassName()) != null;
    }

    /** 関数値を表さない印（確かめられない型）。 */
    private static final String UNKNOWN_SAM = "<不明>";

    /**
     * 抽象メソッドが 1 つのインタフェース（SAM）ならその抽象メソッド名、そうでなければ null。Object の public メソッドの再宣言は
     * 数えない。読み込めない型は {@link #UNKNOWN_SAM}（fail-closed で関数として扱う）。
     */
    static String samMethodName(String className) {
        Class<?> loaded;
        try {
            loaded = Class.forName(className, false, AnnouncementDelegatedAccessGuardArchTest.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError failure) {
            return UNKNOWN_SAM;
        }
        if (!loaded.isInterface()) {
            return null;
        }
        List<String> abstracts = java.util.Arrays.stream(loaded.getMethods())
                .filter(m -> java.lang.reflect.Modifier.isAbstract(m.getModifiers()))
                .filter(m -> !isObjectMethod(m))
                .map(java.lang.reflect.Method::getName).distinct().toList();
        return abstracts.size() == 1 ? abstracts.get(0) : null;
    }

    private static boolean isObjectMethod(java.lang.reflect.Method method) {
        try {
            Object.class.getMethod(method.getName(), method.getParameterTypes());
            return true;
        } catch (NoSuchMethodException notObject) {
            return false;
        }
    }

    /** 関数値（SAM）の抽象メソッドの呼び出しか。中身を特定できないので、合成の下では fail-closed で違反にする。 */
    static boolean isFunctionValueCall(String ownerClassName, String methodName) {
        String sam = samMethodName(ownerClassName);
        return sam != null && (sam.equals(UNKNOWN_SAM) || sam.equals(methodName));
    }

    /** スタック上の値の出どころを、局所変数の格納・キャスト・複製を遡って invokedynamic の実装まで特定する。 */
    private static void resolveHandles(org.objectweb.asm.tree.MethodNode method,
                                       org.objectweb.asm.tree.analysis.Frame<org.objectweb.asm.tree.analysis.SourceValue>[] frames,
                                       org.objectweb.asm.tree.analysis.SourceValue value, Set<org.objectweb.asm.Handle> handles,
                                       List<String> violations, String site, Set<org.objectweb.asm.tree.AbstractInsnNode> seen) {
        if (value.insns.isEmpty()) {
            violations.add(site + " -> " + UNRESOLVED + "（出どころの無い値）");
            return;
        }
        for (org.objectweb.asm.tree.AbstractInsnNode insn : value.insns) {
            if (insn == ENTRY_VALUE) {
                // どれか 1 つの経路でもメソッドの引数・例外から来るなら特定できない（合流で他の経路と和集合になっても落とさない）
                violations.add(site + " -> " + UNRESOLVED + "（メソッドの引数・例外の値）");
                continue;
            }
            if (!seen.add(insn)) {
                continue;
            }
            int opcode = insn.getOpcode();
            var frame = frames[method.instructions.indexOf(insn)];
            if (insn instanceof org.objectweb.asm.tree.InvokeDynamicInsnNode indy) {
                boolean found = false;
                for (Object arg : indy.bsmArgs) {
                    if (arg instanceof org.objectweb.asm.Handle handle) {
                        handles.add(handle);
                        found = true;
                    }
                }
                if (!found) {
                    violations.add(site + " -> " + UNRESOLVED + "（実装の無い invokedynamic）");
                }
            } else if (opcode == org.objectweb.asm.Opcodes.ALOAD) {
                int slot = ((org.objectweb.asm.tree.VarInsnNode) insn).var;
                resolveHandles(method, frames, frame.getLocal(slot), handles, violations, site, seen);
            } else if (opcode == org.objectweb.asm.Opcodes.ASTORE || opcode == org.objectweb.asm.Opcodes.CHECKCAST
                    || opcode == org.objectweb.asm.Opcodes.DUP) {
                resolveHandles(method, frames, frame.getStack(frame.getStackSize() - 1), handles, violations, site, seen);
            } else if (opcode != org.objectweb.asm.Opcodes.ACONST_NULL) {
                violations.add(site + " -> " + UNRESOLVED + "（opcode " + opcode + "）");
            }
        }
    }

    /** メソッドの引数・例外の値の出どころに付ける印（命令列には無い）。 */
    private static final org.objectweb.asm.tree.AbstractInsnNode ENTRY_VALUE =
            new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.NOP);

    /**
     * SourceInterpreter は引数の値の出どころを空集合にするので、合流（和集合）で他の経路の値に紛れて消える。引数・例外の値に
     * 印を付け、どの経路から来ても見分けられるようにする。
     */
    private static final class EntryMarkingInterpreter extends org.objectweb.asm.tree.analysis.SourceInterpreter {
        EntryMarkingInterpreter() {
            super(org.objectweb.asm.Opcodes.ASM9);
        }

        @Override
        public org.objectweb.asm.tree.analysis.SourceValue newParameterValue(boolean isInstanceMethod, int local,
                                                                           org.objectweb.asm.Type type) {
            return new org.objectweb.asm.tree.analysis.SourceValue(type.getSize(), ENTRY_VALUE);
        }

        @Override
        public org.objectweb.asm.tree.analysis.SourceValue newExceptionValue(
                org.objectweb.asm.tree.TryCatchBlockNode tryCatchBlockNode,
                org.objectweb.asm.tree.analysis.Frame<org.objectweb.asm.tree.analysis.SourceValue> handlerFrame,
                org.objectweb.asm.Type exceptionType) {
            return new org.objectweb.asm.tree.analysis.SourceValue(1, ENTRY_VALUE);
        }
    }

    @SuppressWarnings("unchecked")
    private static org.objectweb.asm.tree.analysis.Frame<org.objectweb.asm.tree.analysis.SourceValue>[] frames(
            org.objectweb.asm.tree.ClassNode owner, org.objectweb.asm.tree.MethodNode method) {
        try {
            return new org.objectweb.asm.tree.analysis.Analyzer<>(new EntryMarkingInterpreter()).analyze(owner.name, method);
        } catch (org.objectweb.asm.tree.analysis.AnalyzerException failure) {
            throw new IllegalStateException(owner.name + "#" + method.name + " を解析できない", failure);
        }
    }

    /** 関数の実装（lambda の本体なら中身の呼び出し、メソッド参照ならその先）を根・違反へ振り分ける。 */
    private static void functionBody(JavaClasses classes, Map<String, org.objectweb.asm.tree.MethodNode> methods,
                                     String internal, org.objectweb.asm.Handle handle, Set<JavaCodeUnit> units,
                                     List<String> violations, Set<String> seen) {
        String key = handle.getName() + handle.getDesc();
        if (handle.getOwner().equals(internal) && handle.getName().startsWith("lambda$")) {
            if (!seen.add(key)) {
                return;
            }
            org.objectweb.asm.tree.MethodNode body = methods.get(key);
            if (body == null) {
                violations.add(handle.getName() + " -> " + UNRESOLVED + "（lambda の本体が無い）");
                return;
            }
            for (org.objectweb.asm.tree.AbstractInsnNode insn : body.instructions) {
                if (insn instanceof org.objectweb.asm.tree.InvokeDynamicInsnNode indy) {
                    for (Object arg : indy.bsmArgs) {
                        if (arg instanceof org.objectweb.asm.Handle nested) {
                            functionBody(classes, methods, internal, nested, units, violations, seen);
                        }
                    }
                } else if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call) {
                    if (call.getOpcode() != org.objectweb.asm.Opcodes.INVOKESTATIC
                            && isFunctionValueCall(call.owner.replace('/', '.'), call.name)) {
                        // 取り込んだ別の関数値（例: feed -> real.apply(feed)）の呼び出しは中身を特定できない（fail-closed）
                        violations.add(handle.getName() + " -> " + UNRESOLVED + "（関数値の呼び出し "
                                + call.owner.replace('/', '.') + "#" + call.name + "）");
                        continue;
                    }
                    target(classes, call.owner, call.name, call.desc, handle.getName(), units, violations);
                }
            }
        } else if (handle.getTag() != org.objectweb.asm.Opcodes.H_INVOKESTATIC
                && isFunctionValueCall(handle.getOwner().replace('/', '.'), handle.getName())) {
            // 関数値を受け手にするメソッド参照（例: real::apply）は中身を特定できない（fail-closed）
            violations.add("関数 -> " + UNRESOLVED + "（関数値のメソッド参照 " + handle.getOwner().replace('/', '.') + "#"
                    + handle.getName() + "）");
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
        // 宣言（自身・親・インタフェース）を根に加える。上書きする実装は forbiddenReachable が訪問ごとに加える
        java.util.stream.Stream.concat(java.util.stream.Stream.of(ownerClass),
                        java.util.stream.Stream.concat(ownerClass.getAllRawSuperclasses().stream(),
                                ownerClass.getAllRawInterfaces().stream()))
                .flatMap(type -> type.getCodeUnits().stream())
                .filter(unit -> unit.getName().equals(name) && unit.getDescriptor().equals(desc))
                .forEach(units::add);
    }

    private static org.objectweb.asm.tree.ClassNode classNode(Class<?> owner) {
        String resource = "/" + owner.getName().replace('.', '/') + ".class";
        try (java.io.InputStream in = owner.getResourceAsStream(resource)) {
            org.objectweb.asm.tree.ClassNode node = new org.objectweb.asm.tree.ClassNode();
            new org.objectweb.asm.ClassReader(java.util.Objects.requireNonNull(in, resource)).accept(node, 0);
            return node;
        } catch (java.io.IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }

    /**
     * 根から推移的に到達するコード（com.mannschaft.app 内。メソッド・コンストラクタの呼び出し、メソッド参照、訪問したメソッド
     * （根を含む）を上書きするすべての実装）を辿り、禁止の呼び出しを「呼出元#メソッド -> 呼出先#メソッド」で返す。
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
            // 根を含む訪問したメソッドごとに、それを上書きする実装も辿る（インタフェースのメソッドが根になる場合を含む）
            overrides(unit).forEach(queue::add);
            List<com.tngtech.archunit.core.domain.AccessTarget.CodeUnitAccessTarget> targets = new java.util.ArrayList<>();
            unit.getMethodCallsFromSelf().forEach(call -> targets.add(call.getTarget()));
            // 合成の下の関数値（SAM）の抽象メソッドの呼び出し・メソッド参照は中身を特定できない（fail-closed）。合成そのものの
            // 関数の引数（ownerRoleOf）の呼び出しは gateRoots が渡る値を特定して根に加えているので除く
            if (!unit.getName().equals(FILTER_GATED)) {
                java.util.stream.Stream.concat(
                                unit.getMethodCallsFromSelf().stream().map(call -> call.getTarget()),
                                unit.getMethodReferencesFromSelf().stream().map(ref -> ref.getTarget()))
                        .filter(target -> isFunctionValueCall(target.getOwner().getFullName(), target.getName()))
                        .forEach(target -> violations.add(unit.getOwner().getFullName() + "#" + unit.getName() + " -> "
                                + UNRESOLVED + "（関数値の呼び出し " + target.getOwner().getFullName() + "#"
                                + target.getName() + "）"));
            }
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
                target.resolveMember().ifPresent(queue::add);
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
        // 下位の型ごとに、実際に呼ばれる実装（自身の宣言、無ければ親クラスから継承した宣言）を取る
        return method.getOwner().getAllSubclasses().stream()
                .map(sub -> java.util.stream.Stream.concat(java.util.stream.Stream.of(sub), sub.getAllRawSuperclasses().stream())
                        .flatMap(type -> type.getCodeUnits().stream())
                        .filter(u -> u.getName().equals(method.getName()) && u.getDescriptor().equals(method.getDescriptor()))
                        .findFirst())
                .flatMap(java.util.Optional::stream);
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
