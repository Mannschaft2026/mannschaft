package com.mannschaft.app.template;

import com.mannschaft.app.template.service.SystemAdminTemplateService;
import com.mannschaft.app.template.service.TemplateService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.Caching;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * テンプレート一覧のキャッシュ名の版分け（陣 A4-7 T1）。値の形を {@code TemplateCatalogEntry} に変えたので、
 * 旧形式（{@code List<TemplateSummaryResponse>}）を置いていた旧名 {@code "templates"} を読まないこと、
 * 更新時の無効化が新しい名前を指すことを固定する。
 */
@DisplayName("テンプレート一覧のキャッシュ名は旧名と分け、無効化も新しい名前を指す（A4-7 T1）")
class TemplateCatalogCacheNameTest {

    @Test
    @DisplayName("getTemplates の @Cacheable は版付きの名前だけで、旧名 templates を含まない")
    void 読み取りは版付きの名前() throws Exception {
        Cacheable cacheable = TemplateService.class.getMethod("getTemplates").getAnnotation(Cacheable.class);
        assertThat(cacheable).isNotNull();
        List<String> names = Arrays.asList(cacheable.value().length > 0 ? cacheable.value() : cacheable.cacheNames());
        assertThat(names).containsExactly(TemplateService.TEMPLATE_CATALOG_CACHE).doesNotContain("templates");
    }

    @Test
    @DisplayName("SystemAdminTemplateService の作成・更新・削除は版付きの名前を全件無効化し、旧名を指さない")
    void 無効化も版付きの名前() {
        List<Method> evicting = Arrays.stream(SystemAdminTemplateService.class.getDeclaredMethods())
                .filter(m -> List.of("createTemplate", "updateTemplate", "deleteTemplate").contains(m.getName()))
                .filter(m -> m.isAnnotationPresent(Caching.class))
                .toList();
        assertThat(evicting).extracting(Method::getName)
                .containsExactlyInAnyOrder("createTemplate", "updateTemplate", "deleteTemplate");
        for (Method m : evicting) {
            List<CacheEvict> evicts = Arrays.asList(m.getAnnotation(Caching.class).evict());
            assertThat(evicts).as(m.getName())
                    .anySatisfy(e -> {
                        assertThat(e.value()).contains(TemplateService.TEMPLATE_CATALOG_CACHE);
                        assertThat(e.allEntries()).isTrue();
                    })
                    .noneSatisfy(e -> assertThat(e.value()).contains("templates"));
        }
    }
}
