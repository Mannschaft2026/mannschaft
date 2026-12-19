package com.mannschaft.app.common.authzpatrol;

import org.junit.jupiter.api.ClassDescriptor;
import org.junit.jupiter.api.ClassOrderer;
import org.junit.jupiter.api.ClassOrdererContext;

import java.util.Comparator;

/**
 * テストクラスを<b>クラス名の逆順</b>に並べる（巡回の組の実行順に結果が依存しないことの確認用。戦役 CMP-261216-0851 第2段 AC-3）。
 *
 * <p>既定では何も変えない。確認するときだけ、テスト JVM の
 * {@code junit.jupiter.testclass.order.default=com.mannschaft.app.common.authzpatrol.PatrolReverseClassOrderer} で有効にする
 * （Gradle の init script や {@code -D} で渡す。手順は {@code docs/security/authz_matrix_patrol.md}）。</p>
 */
public class PatrolReverseClassOrderer implements ClassOrderer {

    @Override
    public void orderClasses(ClassOrdererContext context) {
        context.getClassDescriptors().sort(Comparator.comparing((ClassDescriptor d) -> d.getTestClass().getName()).reversed());
    }
}
