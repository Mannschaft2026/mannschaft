package com.mannschaft.app.common.architecture;

import com.mannschaft.app.bulletin.service.BulletinThreadService;
import com.mannschaft.app.bulletin.service.BulletinReplyResponseEnricher;
import com.mannschaft.app.bulletin.service.BulletinThreadSearchContributor;
import com.mannschaft.app.common.NameResolverService;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 名無しさん第1弾（CMP-261222-2300）AC9 の番人（掲示板・red 先行）。
 *
 * <p>第1弾の面の組立てクラスは、投稿者名・アバターを {@code NameResolverService#resolveUserDisplayNames} /
 * {@code #resolveUserAvatarUrls} で直接引いてはならない（スコープ在籍を見ない本名解決の迂回を塞ぐ）。
 * 名前は正準の入口（スコープ在籍で名無しを決める解決部品）からだけ得る。軍議 正本:
 * {@code .claude/campaigns/2026-12-24-nanashi-gungi.md}「正準の入口」。この面の移行 PR でこの番人が green になる。</p>
 */
@Tag(ArchUnitTestTag.ARCHUNIT)
@DisplayName("名無しさん第1弾 AC9: 掲示板の組立てクラスは本名解決を直接呼ばない（CMP-261222-2300）")
class NanashiBulletinAuthorNameArchTest {

    private static final Set<String> FORBIDDEN = Set.of("resolveUserDisplayNames", "resolveUserAvatarUrls");

    @Test
    @DisplayName("AC9: BulletinThreadService・BulletinReplyResponseEnricher から NameResolverService の本名解決を呼ばない")
    void AC9_本名解決を直接呼ばない() {
        JavaClasses production = ProductionClasses.get();
        List<String> violations = List.of(BulletinThreadService.class, BulletinReplyResponseEnricher.class,
                BulletinThreadSearchContributor.class).stream()
                .flatMap(target -> production.stream()
                        .filter(c -> c.getName().equals(target.getName())
                                || c.getName().startsWith(target.getName() + "$")))
                .flatMap(c -> c.getMethodCallsFromSelf().stream())
                .filter(call -> call.getTargetOwner().getName().equals(NameResolverService.class.getName())
                        && FORBIDDEN.contains(call.getName()))
                .map(call -> call.getOriginOwner().getSimpleName() + "#" + call.getOrigin().getName()
                        + " -> " + call.getName())
                .distinct()
                .sorted()
                .toList();
        assertThat(violations).as("第1弾の面で本名解決を直接呼んでいる箇所").isEmpty();
    }

    @Test
    @DisplayName("AC9 番人の自己検査: 対象クラスが本番の取り込みに含まれている（空振りで緑にならない）")
    void AC9_対象クラスが取り込まれている() {
        JavaClasses production = ProductionClasses.get();
        for (Class<?> target : List.<Class<?>>of(BulletinThreadService.class, BulletinReplyResponseEnricher.class,
                BulletinThreadSearchContributor.class)) {
            JavaClass clazz = production.get(target);
            assertThat(clazz).isNotNull();
        }
    }
}
