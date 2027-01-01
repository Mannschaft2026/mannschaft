package com.mannschaft.app.config;

import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.oas.models.media.Schema;
import org.junit.jupiter.api.Test;
import org.springdoc.core.converters.SchemaPropertyDeprecatingConverter;

import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link DeprecatedPropertyModelConverter} の単体試験。springdoc と同じく
 * {@link SchemaPropertyDeprecatingConverter} を挟んだ swagger-core 2.2.47 の変換で、
 * 型と名前が同じ非推奨・非推奨でないプロパティが互いの {@code deprecated} を汚さないことを確かめる。
 */
class DeprecatedPropertyModelConverterTest {

    /** 非推奨でないプロパティを持つ入れ子の DTO（先に解決される）。 */
    public record Inner(int childCount, String title) {
    }

    /** 入れ子と同じ型・名前の後方互換ゲッターを非推奨にした DTO。 */
    public static class Outer {
        public Inner getInner() {
            return null;
        }

        /** @deprecated inner.childCount() を使うこと */
        @Deprecated
        public int getChildCount() {
            return 0;
        }

        /** @deprecated inner.title() を使うこと */
        @Deprecated
        public String getTitle() {
            return null;
        }

        public String getName() {
            return null;
        }
    }

    /** 非推奨のプロパティが先に解決される DTO（入れ子より前に同じ型・名前を持つ）。 */
    public static class DeprecatedFirst {
        /** @deprecated inner.childCount() を使うこと */
        @Deprecated
        public int getChildCount() {
            return 0;
        }

        public Inner getInner() {
            return null;
        }
    }

    @Test
    void 後に解決される非推奨プロパティも非推奨になり入れ子は汚れない() {
        Map<String, Schema> schemas = resolve(Outer.class);
        assertThat(deprecated(schemas.get("Outer"))).containsExactlyInAnyOrder("childCount", "title");
        assertThat(deprecated(schemas.get("Inner"))).isEmpty();
    }

    @Test
    void 先に解決された非推奨が非推奨でない側へ漏れない() {
        Map<String, Schema> schemas = resolve(DeprecatedFirst.class);
        assertThat(deprecated(schemas.get("DeprecatedFirst"))).containsExactly("childCount");
        assertThat(deprecated(schemas.get("Inner"))).isEmpty();
    }

    @Test
    void 変換器なしでは共有で非推奨が崩れることを再現する() {
        ModelConverters converters = new ModelConverters(true);
        converters.addConverter(new SchemaPropertyDeprecatingConverter());
        Map<String, Schema> schemas = converters.readAll(Outer.class);
        boolean correct = deprecated(schemas.get("Outer")).equals(Set.of("childCount", "title"))
                && deprecated(schemas.get("Inner")).isEmpty();
        // swagger-core 2.2.47 の不具合の前提。直ったらこの試験と変換器の要否を見直す。
        assertThat(correct).as("変換器なしでも非推奨が正しい（swagger-core 側で直った）").isFalse();
    }

    @SuppressWarnings("rawtypes")
    private static Map<String, Schema> resolve(Class<?> type) {
        ModelConverters converters = new ModelConverters(true);
        converters.addConverter(new SchemaPropertyDeprecatingConverter());
        converters.addConverter(new DeprecatedPropertyModelConverter(true));
        return converters.readAll(type);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Set<String> deprecated(Schema schema) {
        assertThat(schema).isNotNull();
        Set<String> names = new TreeSet<>();
        ((Map<String, Schema>) schema.getProperties()).forEach((name, property) -> {
            if (Boolean.TRUE.equals(property.getDeprecated())) names.add(name);
        });
        return names;
    }
}
