package com.mannschaft.app.template;

import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.common.featuregate.ExtendedScopeView;
import com.mannschaft.app.template.service.ModuleScopeView;
import org.mockito.Mockito;
import org.mockito.quality.Strictness;

/**
 * Controller の単体試験で使う、実物の {@link ModuleScopeView}（陣 A4-7 T1）。
 * 閉鎖キーの門だけを差し替え、開放中・閉鎖中のどちらかに固定する（絞り込みの規則は実物のまま）。
 */
public final class ModuleScopeViewTestSupport {

    private ModuleScopeViewTestSupport() {
    }

    /** 開放中に固定した {@link ModuleScopeView}（範囲外もそのまま返す。既存の単体試験の前提）。 */
    public static ModuleScopeView open() {
        return fixed(true);
    }

    /** 閉鎖中に固定した {@link ModuleScopeView}。 */
    public static ModuleScopeView closed() {
        return fixed(false);
    }

    private static ModuleScopeView fixed(boolean open) {
        ExtendedScopeGate gate = Mockito.mock(ExtendedScopeGate.class,
                Mockito.withSettings().strictness(Strictness.LENIENT));
        Mockito.when(gate.isOpen()).thenReturn(open);
        return new ModuleScopeView(new ExtendedScopeView(gate));
    }
}
