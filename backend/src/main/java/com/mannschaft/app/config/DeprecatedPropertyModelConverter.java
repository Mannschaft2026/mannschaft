package com.mannschaft.app.config;

import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.introspect.AnnotatedMember;
import com.fasterxml.jackson.databind.introspect.BeanPropertyDefinition;
import io.swagger.v3.core.converter.AnnotatedType;
import io.swagger.v3.core.converter.ModelConverter;
import io.swagger.v3.core.converter.ModelConverterContext;
import io.swagger.v3.core.util.AnnotationsUtils;
import io.swagger.v3.core.util.Json;
import io.swagger.v3.core.util.Json31;
import io.swagger.v3.oas.models.media.Schema;
import org.springdoc.core.converters.SchemaPropertyDeprecatingConverter;
import org.springdoc.core.properties.SpringDocConfigProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * DTO プロパティの {@code deprecated} を、そのプロパティ自身の {@code @Deprecated} に合わせる。
 *
 * <p><b>根本原因:</b> swagger-core 2.2.47 の {@code AnnotatedType#equals} / {@code hashCode} は {@code java.*} の注釈を
 * 比較から外す。{@code ModelConverterContextImpl} は解決済みの schema をこの等価判定で使い回すため、
 * 型と名前が同じで {@code @Deprecated} の有無だけが違うプロパティ（例: {@code TodoResponse#getChildCount()} と
 * {@code TodoHierarchyDto#childCount}）は同じ schema インスタンスを共有する。springdoc の
 * {@link SchemaPropertyDeprecatingConverter} は最初に解決したときだけ動いてそのインスタンスへ {@code deprecated} を書くので、
 * 先に解決した側の有無が後の側へ漏れ、後の側の {@code @Deprecated} は落ちる（CMP-261225-2113）。</p>
 *
 * <p><b>規則:</b> モデル（Bean）を解決し終えたところで、Jackson が見るプロパティごとに
 * {@code @Deprecated}（springdoc が非推奨とみなす注釈）または {@code @Schema(deprecated = true)} の有無を求め、
 * 生成した schema の {@code deprecated} と食い違えば、共有を切るために複製してから直す。
 * 一致していれば何もしないので、何度かけても結果は変わらない。</p>
 *
 * <p><b>bean の条件:</b> springdoc 2.8.17 の {@link SpringDocConfigProperties} は
 * {@code springdoc.api-docs.enabled}（既定 true）が有効なときだけ作られる。本番（{@code application-prod.yml}）は
 * api-docs を無効にするので、条件なしで受けると起動に失敗する。api-docs が無効なら OpenAPI を生成せず
 * この変換も要らないため、springdoc と同じ条件でだけ bean にする（コンポーネントスキャンの bean では
 * {@code @ConditionalOnBean} は登録順に左右されて当てにならないので、プロパティで判定する）。
 * 回帰試験: {@code OpenApiBeansApiDocsDisabledStartupTest}。</p>
 */
@Component
@ConditionalOnProperty(name = "springdoc.api-docs.enabled", havingValue = "true", matchIfMissing = true)
public class DeprecatedPropertyModelConverter implements ModelConverter {

    private static final String COMPONENT_PREFIX = "#/components/schemas/";

    private final boolean openapi31;
    private final ObjectMapper mapper;

    @Autowired
    public DeprecatedPropertyModelConverter(SpringDocConfigProperties properties) {
        this(properties.isOpenapi31());
    }

    DeprecatedPropertyModelConverter(boolean openapi31) {
        this.openapi31 = openapi31;
        // swagger-core の ModelResolver と同じ ObjectMapper でプロパティを数える。
        this.mapper = openapi31 ? Json31.mapper() : Json.mapper();
    }

    @Override
    @SuppressWarnings("rawtypes")
    public Schema resolve(AnnotatedType type, ModelConverterContext context, Iterator<ModelConverter> chain) {
        if (!chain.hasNext()) return null;
        Schema resolved = chain.next().resolve(type, context, chain);
        // 入れ子の DTO はプロパティとして（isSchemaProperty の型で）解決され、その場でモデルが定義されるので、
        // プロパティの解決も対象にする。
        if (resolved == null || type.getType() == null) return resolved;
        Schema model = modelOf(resolved, context);
        if (model == null || model.getProperties() == null || model.getProperties().isEmpty()) return resolved;
        JavaType javaType = mapper.constructType(type.getType());
        if (javaType.isContainerType() || javaType.isPrimitive() || javaType.getRawClass().isEnum()
                || javaType.getRawClass().getName().startsWith("java.")) {
            return resolved;
        }
        alignDeprecated(model, javaType);
        return resolved;
    }

    @SuppressWarnings("rawtypes")
    private static Schema modelOf(Schema resolved, ModelConverterContext context) {
        String ref = resolved.get$ref();
        if (ref == null) return resolved;
        if (!ref.startsWith(COMPONENT_PREFIX) || context.getDefinedModels() == null) return null;
        return context.getDefinedModels().get(ref.substring(COMPONENT_PREFIX.length()));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private void alignDeprecated(Schema model, JavaType javaType) {
        Map<String, Schema> properties = model.getProperties();
        BeanDescription description = mapper.getSerializationConfig().introspect(javaType);
        for (BeanPropertyDefinition definition : description.findProperties()) {
            AnnotatedMember member = definition.getPrimaryMember();
            if (member == null) continue;
            String name = propertyName(definition, member);
            Schema property = properties.get(name);
            if (property == null) continue;
            boolean expected = isDeprecated(member);
            if (expected == Boolean.TRUE.equals(property.getDeprecated())) continue;
            Schema copy = AnnotationsUtils.clone(property, openapi31);
            copy.setDeprecated(expected ? Boolean.TRUE : null);
            properties.put(name, copy);
        }
    }

    private static String propertyName(BeanPropertyDefinition definition, AnnotatedMember member) {
        io.swagger.v3.oas.annotations.media.Schema schema =
                member.getAnnotation(io.swagger.v3.oas.annotations.media.Schema.class);
        if (schema != null && !schema.name().isBlank()) return schema.name();
        return definition.getName();
    }

    private static boolean isDeprecated(AnnotatedMember member) {
        List<Annotation> annotations = new ArrayList<>();
        member.annotations().forEach(annotations::add);
        if (SchemaPropertyDeprecatingConverter.containsDeprecatedAnnotation(annotations.toArray(new Annotation[0]))) {
            return true;
        }
        io.swagger.v3.oas.annotations.media.Schema schema =
                member.getAnnotation(io.swagger.v3.oas.annotations.media.Schema.class);
        return schema != null && schema.deprecated();
    }
}
