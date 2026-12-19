package com.mannschaft.app.common.architecture;

import com.mannschaft.app.common.portreadonly.clean.CleanPort;
import com.mannschaft.app.common.portreadonly.lock.LockPort;
import com.mannschaft.app.common.portreadonly.two.TwoPort;
import com.mannschaft.app.common.portreadonly.txclass.TxClassPort;
import com.mannschaft.app.common.portreadonly.txcomposed.TxComposedPort;
import com.mannschaft.app.common.portreadonly.txmethod.TxMethodPort;
import com.mannschaft.app.common.portreadonly.txmethod.TxThroughServiceGate;
import com.mannschaft.app.common.portreadonly.write.WritePortX;
import com.mannschaft.app.common.portreadonly.zero.ZeroPort;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261008-1704 試練（PR-A / BE①）: D-3T の読取側境界の 3 件目（IF {@code FollowBatchService}）と、
 * 読み取り専用ポート番人の拡張（軍議案 §1.4 / §2.2 / §2.3、AC-39〜AC-42、マスター御裁可（最終）1）。
 *
 * <ul>
 *   <li>AC-39: 監査済み例外 2 件（follow・block）の Repository 集合が完全一致。</li>
 *   <li>AC-40: 本番クラスを取り込み、{@code @Transactional} 入口から Resolver の FOLLOWERS_ONLY 経路で
 *       {@code FollowBatchService} を経る到達が、境界ありなら違反にならず、境界を外すと違反として検出される。
 *       駆動する実在の経路は dashboard の {@code ActivityFeedService}（{@code @Transactional(readOnly = true)}）→
 *       具象の {@code ScheduleVisibilityResolver#filterAccessible} → 共通テンプレートの FOLLOWERS_ONLY 判定 →
 *       {@code FollowBatchService#findReadableAuthorIds}。cms の入口は複数実装の IF {@code ContentVisibilityChecker}
 *       経由で Resolver を呼ぶため D-3T がそもそも展開せず（境界の有無で結果が変わらない）、境界が効いていることの
 *       証明には使えない。cms については「境界ありで SPI の先に届かない」側だけを残して確かめる。
 *       実装 {@code FollowReadabilityQueryImpl} は {@code @Transactional} の入口ではない。</li>
 *   <li>AC-41: IF から唯一の具象実装を解決し、0 件・2 件・書き込み・readOnly でない取引（メソッド・クラス・合成注釈）・
 *       悲観ロックのそれぞれで赤になる。既存の門にも推移先の取引検査を当てる。</li>
 * </ul>
 */
@Tag(ArchUnitTestTag.ARCHUNIT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("CMP-261008-1704 FollowBatchService 境界と読み取り専用ポート番人（試練）")
class FollowBatchServiceBoundaryGuardConditionTest {

    private static final String FOLLOW_BATCH_SERVICE = "com.mannschaft.app.common.visibility.FollowBatchService";
    private static final String FOLLOW_IMPL = "com.mannschaft.app.social.visibility.FollowReadabilityQueryImpl";
    private static final String REPOSITORY_FIXTURES = "com.mannschaft.app.common.portreadonly.repository";

    // ---- AC-39 ----

    @Test
    @DisplayName("AC-39: 監査済み例外の follow / block が §2.3 の Repository 集合と完全一致する")
    void ac39_監査済み例外() {
        Map<String, Set<String>> audited = CrossDomainTransactionalTransitiveArchTest.AUDITED_CROSS_DOMAIN_TRANSACTIONS;
        assertThat(audited.get("com.mannschaft.app.social.service.FollowService.follow("
                + "java.lang.String, java.lang.Long, java.lang.Long)"))
            .containsExactlyInAnyOrder("com.mannschaft.app.auth.repository.UserRepository",
                "com.mannschaft.app.user.repository.UserBlockRepository");
        assertThat(audited.get("com.mannschaft.app.user.service.UserBlockService.block("
                + "java.lang.Long, java.lang.Long)"))
            .containsExactlyInAnyOrder("com.mannschaft.app.auth.repository.UserRepository",
                "com.mannschaft.app.social.repository.FollowRepository");
    }

    // ---- AC-40 / AC-42 ----

    @Test
    @DisplayName("AC-42: 認可境界は裁定済みの読み取り専用ポート 3 件（IF の FollowBatchService を含む）")
    void ac42_境界は3件() {
        assertThat(CrossDomainTransactionalTransitiveArchTest.AUTHORIZATION_BOUNDARIES)
            .containsExactlyInAnyOrder("com.mannschaft.app.common.ScopeContentAccessGate",
                "com.mannschaft.app.common.featuregate.ExtendedScopeGate", FOLLOW_BATCH_SERVICE);
    }

    @Test
    @DisplayName("AC-40(a)(b): 実在の取引入口（dashboard の ActivityFeedService）から FOLLOWERS_ONLY 経路で SPI 実装の先へ届く違反は、境界ありでは 0 件、境界を外すと検出される")
    void ac40_境界が実際に効いている() {
        JavaClasses production = ProductionClasses.get();
        Set<String> withoutFollow = new HashSet<>(CrossDomainTransactionalTransitiveArchTest.AUTHORIZATION_BOUNDARIES);
        withoutFollow.remove(FOLLOW_BATCH_SERVICE);

        List<CrossDomainTransactionalTransitiveArchTest.TransitiveViolation> bounded = violationsThroughSpi(
            production, ACTIVITY_FEED_ENTRY, CrossDomainTransactionalTransitiveArchTest.AUTHORIZATION_BOUNDARIES);
        List<CrossDomainTransactionalTransitiveArchTest.TransitiveViolation> unbounded = violationsThroughSpi(
            production, ACTIVITY_FEED_ENTRY, withoutFollow);

        assertThat(bounded).as("境界ありでは SPI の先へ展開しない").isEmpty();
        assertThat(unbounded)
            .as("境界を外すと、実在の取引入口から SPI 実装を経て social / user / auth の Repository への到達が違反として出る")
            .isNotEmpty()
            .allSatisfy(v -> {
                assertThat(v.sourceDomain()).isEqualTo("dashboard");
                assertThat(v.diagnosticPath()).contains("ScheduleVisibilityResolver.", "FollowBatchService.findReadableAuthorIds()");
            })
            .extracting(CrossDomainTransactionalTransitiveArchTest.TransitiveViolation::targetDomain)
            .containsAnyOf("social", "user", "auth");
    }

    @Test
    @DisplayName("AC-40(a): cms の取引入口からも、境界ありでは SPI 実装の先への到達は違反に出ない")
    void ac40_cmsでも境界の先へ展開しない() {
        JavaClasses production = ProductionClasses.get();
        assertThat(production.stream()
            .filter(c -> c.getPackageName().equals("com.mannschaft.app.cms.service"))
            .flatMap(c -> violationsThroughSpi(production, c.getName(),
                CrossDomainTransactionalTransitiveArchTest.AUTHORIZATION_BOUNDARIES).stream())
            .toList()).isEmpty();
    }

    @Test
    @DisplayName("AC-40(c): FollowReadabilityQueryImpl は FollowBatchService の唯一の具象実装で、@Transactional の入口ではない")
    void ac40c_実装は取引の入口ではない() {
        JavaClasses production = ProductionClasses.get();
        JavaClass impl = production.get(FOLLOW_IMPL);
        assertThat(impl.isAssignableTo(FOLLOW_BATCH_SERVICE)).isTrue();
        assertThat(impl.isMetaAnnotatedWith(Transactional.class)).isFalse();
        assertThat(impl.getMethods()).noneMatch(m -> m.isMetaAnnotatedWith(Transactional.class));
        assertThat(production.stream()
            .filter(c -> !c.isInterface() && !c.getModifiers().contains(com.tngtech.archunit.core.domain.JavaModifier.ABSTRACT))
            .filter(c -> c.isAssignableTo(FOLLOW_BATCH_SERVICE))
            .map(JavaClass::getName)
            .collect(Collectors.toSet()))
            .containsExactly(FOLLOW_IMPL);
    }

    // ---- AC-41 ----

    @Test
    @DisplayName("AC-41: 番人の 3 件目の対象は IF の完全修飾名で、本番の FollowBatchService は読み取り専用である")
    void ac41_本番のポートは合格() {
        assertThat(ScopeContentAccessGateReadOnlyArchTest.FOLLOW_BATCH_SERVICE_CLASS_NAME).isEqualTo(FOLLOW_BATCH_SERVICE);
        JavaClasses production = ProductionClasses.get();
        assertThat(ScopeContentAccessGateReadOnlyArchTest.findPortViolations(
            production.get(FOLLOW_BATCH_SERVICE), production)).isEmpty();
    }

    @Test
    @DisplayName("AC-41: readOnly の Service だけを経由する唯一の実装は合格する")
    void ac41_読み取りだけのポートは合格() {
        assertThat(detectPort(CleanPort.class, new ClassFileImporter().importPackages(
            "com.mannschaft.app.common.portreadonly.clean", REPOSITORY_FIXTURES))).isEmpty();
    }

    @Test
    @DisplayName("AC-41: 実装が 0 件なら赤")
    void ac41_実装0件() {
        assertThat(detectPort(ZeroPort.class, new ClassFileImporter().importPackages(
            "com.mannschaft.app.common.portreadonly.zero", REPOSITORY_FIXTURES))).anyMatch(v -> v.contains("0 件") || v.contains("実装が無い"));
    }

    @Test
    @DisplayName("AC-41: 実装が 2 件なら赤")
    void ac41_実装2件() {
        assertThat(detectPort(TwoPort.class, new ClassFileImporter().importPackages(
            "com.mannschaft.app.common.portreadonly.two", REPOSITORY_FIXTURES))).anyMatch(v -> v.contains("2 件") || v.contains("複数"));
    }

    @Test
    @DisplayName("AC-41: 実装に書き込みを混ぜると赤")
    void ac41_書き込み() {
        assertThat(detectPort(WritePortX.class, new ClassFileImporter().importPackages(
            "com.mannschaft.app.common.portreadonly.write", REPOSITORY_FIXTURES))).anyMatch(v -> v.contains("PortFixtureRepository.save()"));
    }

    @Test
    @DisplayName("AC-41: 実装から呼ぶ Service に readOnly でない @Transactional（メソッド・クラス・合成注釈）を混ぜると赤")
    void ac41_readOnlyでない取引() {
        assertThat(detectPort(TxMethodPort.class, new ClassFileImporter().importPackages(
            "com.mannschaft.app.common.portreadonly.txmethod", REPOSITORY_FIXTURES))).anyMatch(v -> v.contains("readOnly"));
        assertThat(detectPort(TxClassPort.class, new ClassFileImporter().importPackages(
            "com.mannschaft.app.common.portreadonly.txclass", REPOSITORY_FIXTURES))).anyMatch(v -> v.contains("readOnly"));
        assertThat(detectPort(TxComposedPort.class, new ClassFileImporter().importPackages(
            "com.mannschaft.app.common.portreadonly.txcomposed", REPOSITORY_FIXTURES))).anyMatch(v -> v.contains("合成注釈"));
    }

    @Test
    @DisplayName("AC-41: 推移先に悲観ロックを混ぜると赤")
    void ac41_悲観ロック() {
        assertThat(detectPort(LockPort.class, new ClassFileImporter().importPackages(
            "com.mannschaft.app.common.portreadonly.lock", REPOSITORY_FIXTURES))).anyMatch(v -> v.contains("@Lock"));
    }

    @Test
    @DisplayName("AC-41: 既存の門にも拡張を当てる — 門から推移的に readOnly でない @Transactional の Service へ届くと赤")
    void ac41_既存の門にも推移先の取引検査() {
        JavaClasses classes = new ClassFileImporter().importPackages(
            "com.mannschaft.app.common.portreadonly.txmethod", REPOSITORY_FIXTURES);
        assertThat(ScopeContentAccessGateReadOnlyArchTest.findViolations(
            classes.get(TxThroughServiceGate.class), classes)).anyMatch(v -> v.contains("readOnly"));
    }

    // ---- 補助 ----

    /** 境界が効いていることを駆動する実在の取引入口（dashboard → 具象 ScheduleVisibilityResolver → SPI）。 */
    private static final String ACTIVITY_FEED_ENTRY = "com.mannschaft.app.dashboard.service.ActivityFeedService";

    /**
     * 入口クラスの D-3T 違反のうち、SPI 実装（FollowReadabilityQueryImpl）を経由したものだけ。
     * 診断経路は「単純名.メソッド() [呼出元のソース位置]」の列なので、実装の中から出た呼び出しは
     * {@code FollowReadabilityQueryImpl.java} の位置を含む。
     */
    private static List<CrossDomainTransactionalTransitiveArchTest.TransitiveViolation> violationsThroughSpi(
            JavaClasses production, String entryClassName, Set<String> boundaries) {
        return CrossDomainTransactionalTransitiveArchTest.findViolations(
                production.get(entryClassName), production, boundaries).stream()
            .filter(v -> v.diagnosticPath().contains("FollowReadabilityQueryImpl"))
            .toList();
    }

    private static List<String> detectPort(Class<?> port, JavaClasses classes) {
        return ScopeContentAccessGateReadOnlyArchTest.findPortViolations(classes.get(port), classes);
    }
}
