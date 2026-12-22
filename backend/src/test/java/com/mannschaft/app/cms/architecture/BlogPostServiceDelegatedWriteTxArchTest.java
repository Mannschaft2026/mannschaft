package com.mannschaft.app.cms.architecture;

import com.mannschaft.app.cms.service.BlogPostRevisionService;
import com.mannschaft.app.cms.service.BlogPostService;
import com.mannschaft.app.cms.service.BlogPostShareService;
import com.mannschaft.app.common.architecture.ArchUnitTestTag;
import com.mannschaft.app.common.architecture.ProductionClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Transactional;

import java.util.Set;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;

/**
 * {@link BlogPostService} はクラス既定が {@code @Transactional(readOnly = true)} のため、書込サービス
 * （委譲先の {@code @Transactional} は REQUIRED で外側の readOnly 取引に参加する）へ委譲する public メソッドが
 * 自身に書込可能な {@code @Transactional} を持たないと、書込時に「Connection is read-only」で 500 になる
 * （restoreRevision と、撤去した旧共有 API で実機再現）。委譲先が書込可能な取引メソッドなら、呼び出す側にも
 * {@code @Transactional}（readOnly でない）を要求する。
 */
@Tag(ArchUnitTestTag.ARCHUNIT)
@DisplayName("BlogPostService の書込委譲メソッドは readOnly でない @Transactional を持つ")
class BlogPostServiceDelegatedWriteTxArchTest {

    private static final Set<Class<?>> DELEGATES = Set.of(BlogPostRevisionService.class, BlogPostShareService.class);

    @Test
    void 書込委譲メソッドは書込可能なTransactionalを持つ() {
        methods().that().areDeclaredIn(BlogPostService.class).and().arePublic()
                .should(new ArchCondition<JavaMethod>("書込可能な @Transactional の委譲先を呼ぶなら自身も書込可能な @Transactional を持つ") {
                    @Override
                    public void check(JavaMethod method, ConditionEvents events) {
                        boolean callsWriter = method.getMethodCallsFromSelf().stream()
                                .filter(c -> DELEGATES.stream().anyMatch(d -> c.getTargetOwner().isEquivalentTo(d)))
                                .anyMatch(BlogPostServiceDelegatedWriteTxArchTest::isWritableTx);
                        if (callsWriter && !method.isAnnotatedWith(Transactional.class)) {
                            events.add(SimpleConditionEvent.violated(method, method.getFullName()
                                    + " は書込可能な @Transactional の委譲先を呼ぶが @Transactional が無い（readOnly 取引で書込失敗する）"));
                        } else if (callsWriter && method.getAnnotationOfType(Transactional.class).readOnly()) {
                            events.add(SimpleConditionEvent.violated(method, method.getFullName()
                                    + " は @Transactional(readOnly = true) のまま書込可能な委譲先を呼んでいる"));
                        }
                    }
                })
                .check(ProductionClasses.get());
    }

    private static boolean isWritableTx(JavaMethodCall call) {
        return call.getTarget().resolveMember()
                .filter(m -> m.isAnnotatedWith(Transactional.class) && !m.getAnnotationOfType(Transactional.class).readOnly())
                .isPresent();
    }
}
