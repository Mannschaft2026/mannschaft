package com.mannschaft.app.common.architecture;

import com.mannschaft.app.common.i18n.SupportedLocalesController;
import com.mannschaft.app.common.security.AccessGuard;
import com.mannschaft.app.common.security.HtmlSanitizer;
import com.mannschaft.app.common.security.IntentionallyPublic;
import com.tngtech.archunit.core.domain.JavaClass;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModules;

import static org.assertj.core.api.Assertions.assertThat;

@Tag(ArchUnitTestTag.ARCHUNIT)
class IntentionallyPublicModulithArchTest {

    @Test
    void 公開統計の認可監査マーカーだけを名前付きインターフェースへ公開する() {
        var modules = ApplicationModules.of("com.mannschaft.app");
        var landing = modules.getModuleByName("landing").orElseThrow();

        assertThat(landing.detectDependencies(modules).getMessages())
                .noneMatch(message -> message.contains(IntentionallyPublic.class.getName()));

        var common = modules.getModuleByType(IntentionallyPublic.class).orElseThrow();
        var marker = common.getNamedInterfaces().getByName("public-endpoint-marker").orElseThrow();
        assertThat(marker.asJavaClasses().map(JavaClass::getName))
                .containsExactly(IntentionallyPublic.class.getName());
        assertThat(common.isExposed(AccessGuard.class)).isFalse();
        assertThat(common.isExposed(HtmlSanitizer.class)).isFalse();
        assertThat(common.isExposed(SupportedLocalesController.class)).isFalse();
    }
}
