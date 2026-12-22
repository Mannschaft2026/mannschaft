package com.mannschaft.app.common.architecture;

import com.mannschaft.app.advertising.campaign.service.AdAudienceResolver;
import com.mannschaft.app.advertising.campaign.service.AdCampaignDeliveryDispatcher;
import com.mannschaft.app.advertising.service.AdAgeEligibilityService;
import com.mannschaft.app.advertising.service.SpotlightServingService;
import com.mannschaft.app.promotion.entity.PromotionDeliveryEntity;
import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261216-1823 AC-12 番人: 広告の配信経路は、年齢判定の窓口 {@link AdAgeEligibilityService} を必ず呼ぶ。
 *
 * <h2>強制する契約</h2>
 * <ul>
 *   <li>メッセージ型（F09.17）の対象者解決 {@link AdAudienceResolver} と実配信 {@link AdCampaignDeliveryDispatcher}、
 *       運用型（F09.19）の表示 {@link SpotlightServingService} は、窓口のメソッドを直接呼ぶ。</li>
 *   <li>プロモーション（F09.2）は実配信が未実装（人数見積りのみ）。将来 {@link PromotionDeliveryEntity}
 *       （配信行）を作るクラスが現れたら、そのクラスも窓口を直接呼ばなければならない（いまは該当クラスが無く空で通る）。</li>
 * </ul>
 *
 * <h2>限界（隠さず明記）</h2>
 * <p>「窓口を呼んでいる」ことまでで、「呼んだ結果で実際に除外している」ことは静的には証明できない。それは
 * 受け入れ IT（{@code AdAudienceResolverAgeExclusionIT} ほか）が持つ。委譲（窓口を呼ぶ別 Bean 経由）は追わない。</p>
 */
@Tag(ArchUnitTestTag.ARCHUNIT)
@DisplayName("CMP-261216-1823 AC-12 広告の配信経路は年齢判定の窓口を通る（番人）")
class AdAgeEligibilityGateArchTest {

    private static final String GATE = AdAgeEligibilityService.class.getName();

    @Test
    @DisplayName("AC-12: AdAudienceResolver・AdCampaignDeliveryDispatcher・SpotlightServingService は年齢判定の窓口を呼ぶ")
    void ac12_配信経路は窓口を呼ぶ() {
        JavaClasses production = ProductionClasses.get();
        List<String> missing = List.of(AdAudienceResolver.class, AdCampaignDeliveryDispatcher.class,
                        SpotlightServingService.class).stream()
                .map(c -> production.get(c))
                .filter(c -> !callsGate(c))
                .map(JavaClass::getName)
                .toList();

        assertThat(missing).as("年齢判定の窓口（%s）を呼んでいない広告配信経路", GATE).isEmpty();
    }

    @Test
    @DisplayName("AC-12: プロモーションの配信行（PromotionDeliveryEntity）を作るクラスは年齢判定の窓口を呼ぶ")
    void ac12_プロモーション配信行を作るクラスは窓口を呼ぶ() {
        List<String> violations = ProductionClasses.get().stream()
                .filter(AdAgeEligibilityGateArchTest::createsPromotionDelivery)
                .filter(c -> !callsGate(c))
                .map(JavaClass::getName)
                .sorted()
                .toList();

        assertThat(violations).as("PromotionDeliveryEntity を作るのに年齢判定の窓口を呼ばないクラス").isEmpty();
    }

    @Test
    @DisplayName("AC-12 番人の自己検査: 配信行を作り窓口を呼ばない見本は違反、窓口を呼ぶ見本は適法と判定する")
    void ac12_番人の判定が効いている() {
        JavaClasses samples = new ClassFileImporter().importClasses(
                SampleDeliveryWithoutGate.class, SampleDeliveryWithGate.class, SampleUnrelated.class);
        JavaClass without = samples.get(SampleDeliveryWithoutGate.class);
        JavaClass with = samples.get(SampleDeliveryWithGate.class);
        JavaClass unrelated = samples.get(SampleUnrelated.class);

        assertThat(createsPromotionDelivery(without)).as("builder() は配信行の作成").isTrue();
        assertThat(callsGate(without)).isFalse();
        assertThat(createsPromotionDelivery(with)).isTrue();
        assertThat(callsGate(with)).as("窓口のメソッド呼び出しを検出する").isTrue();
        assertThat(createsPromotionDelivery(unrelated)).isFalse();
    }

    // ------------------------------------------------------------------

    /** 窓口のメソッドを直接呼んでいるか（フィールドに持つだけでは足りない）。 */
    static boolean callsGate(JavaClass clazz) {
        return clazz.getMethodCallsFromSelf().stream()
                .anyMatch(call -> call.getTargetOwner().getName().equals(GATE));
    }

    /** {@link PromotionDeliveryEntity} の builder() か constructor を、エンティティ自身の外から呼んでいるか。 */
    static boolean createsPromotionDelivery(JavaClass clazz) {
        String entity = PromotionDeliveryEntity.class.getName();
        if (clazz.getName().equals(entity) || clazz.getName().startsWith(entity + "$")) {
            return false;
        }
        boolean builder = clazz.getMethodCallsFromSelf().stream()
                .anyMatch(call -> call.getTargetOwner().getName().equals(entity)
                        && call.getName().equals("builder"));
        boolean constructor = clazz.getConstructorCallsFromSelf().stream()
                .map(JavaAccess::getTargetOwner)
                .anyMatch(owner -> owner.getName().equals(entity));
        return builder || constructor;
    }

    /** 見本: 配信行を作るが窓口を呼ばない（違反）。 */
    static final class SampleDeliveryWithoutGate {
        Object create() {
            return PromotionDeliveryEntity.builder();
        }
    }

    /** 見本: 窓口で絞ってから配信行を作る（適法）。 */
    static final class SampleDeliveryWithGate {
        private AdAgeEligibilityService gate;

        Object create(Long userId) {
            if (!gate.isEligible(userId)) {
                return null;
            }
            return PromotionDeliveryEntity.builder();
        }
    }

    /** 見本: 配信行と無関係。 */
    static final class SampleUnrelated {
        Object create() {
            return new Object();
        }
    }
}
