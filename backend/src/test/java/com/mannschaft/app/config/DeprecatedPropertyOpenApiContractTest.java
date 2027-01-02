package com.mannschaft.app.config;

import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.introspect.AnnotatedMember;
import com.fasterxml.jackson.databind.introspect.BeanPropertyDefinition;
import io.swagger.v3.core.util.Json31;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.AnnotatedBeanDefinition;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.TypeFilter;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 番人: ソースの {@code @Deprecated}（DTO のゲッター・フィールド・レコード要素）と、正規生成物 {@code docs/openapi.json} の
 * プロパティの {@code deprecated: true} が一致することを守る。
 *
 * <p>swagger-core 2.2.47 の {@code AnnotatedType} は等価判定で {@code java.*} の注釈を無視するため、型と名前が同じで
 * {@code @Deprecated} の有無だけが違うプロパティが同じ schema を共有する。springdoc 2.8.17 で再生成した生成物では
 * {@code TodoResponse}（非推奨のゲッター 28 個）の {@code deprecated: true} が 4 個に減り、{@code ProjectDetailResponse} の
 * 12 個がすべて消え、非推奨でない {@code TodoHierarchyDto.childCount} 等に付いた（CMP-261225-2113）。</p>
 */
class DeprecatedPropertyOpenApiContractTest {
    private static JsonNode schemas;

    @BeforeAll
    static void 正規生成物を読む() throws Exception {
        schemas = new ObjectMapper().readTree(Files.readString(Path.of("../docs/openapi.json")))
                .path("components").path("schemas");
    }

    @Test
    void TodoResponseの後方互換プロパティはすべて非推奨() {
        assertThat(deprecatedProperties("TodoResponse")).containsExactlyInAnyOrder(
                "scopeType", "scopeId", "projectId", "milestoneId", "title", "description", "startDate",
                "progressRate", "progressManual", "sortOrder", "dueDate", "dueTime", "daysRemaining",
                "linkedScheduleId", "status", "priority", "completedAt", "statusLabel", "parentId", "depth",
                "children", "childCount", "descendantCompletedCount", "descendantTotalCount", "createdAt",
                "updatedAt", "createdBy", "completedBy");
    }

    @Test
    void ProjectDetailResponseの後方互換プロパティはすべて非推奨() {
        assertThat(deprecatedProperties("ProjectDetailResponse")).containsExactlyInAnyOrder(
                "status", "visibility", "title", "description", "emoji", "color", "dueDate", "daysRemaining",
                "progressRate", "totalTodos", "completedTodos", "createdBy");
    }

    @Test
    void 非推奨でないTodoHierarchyDtoには非推奨が付かない() {
        assertThat(deprecatedProperties("TodoHierarchyDto")).isEmpty();
        assertThat(deprecatedProperties("TodoContentDto")).isEmpty();
        assertThat(deprecatedProperties("ProjectContentDto")).isEmpty();
    }

    /**
     * 全体照合: schema 名と単純名が一意に対応する本番クラスについて、Jackson が見るプロパティの {@code @Deprecated} と
     * 生成物の {@code deprecated} を突き合わせる。
     */
    @Test
    void ソースの非推奨と生成物の非推奨が一致する() {
        Map<String, List<Class<?>>> classesBySimpleName = new HashMap<>();
        for (Class<?> type : productionClasses()) {
            classesBySimpleName.computeIfAbsent(type.getSimpleName(), k -> new ArrayList<>()).add(type);
        }
        ObjectMapper mapper = Json31.mapper();
        Set<String> mismatches = new TreeSet<>();
        int checkedDeprecated = 0;
        for (Map.Entry<String, JsonNode> schema : schemas.properties()) {
            List<Class<?>> candidates = classesBySimpleName.get(schema.getKey());
            JsonNode properties = schema.getValue().path("properties");
            if (candidates == null || candidates.size() != 1 || !properties.isObject()) continue;
            BeanDescription description = mapper.getSerializationConfig()
                    .introspect(mapper.constructType(candidates.get(0)));
            for (BeanPropertyDefinition property : description.findProperties()) {
                JsonNode generated = properties.path(property.getName());
                if (generated.isMissingNode()) continue;
                boolean expected = isDeprecated(property.getPrimaryMember());
                if (expected) checkedDeprecated++;
                if (expected != generated.path("deprecated").asBoolean(false)) {
                    mismatches.add(schema.getKey() + "." + property.getName() + " ソース=" + expected);
                }
            }
        }
        assertThat(checkedDeprecated).as("照合した非推奨プロパティの数").isGreaterThanOrEqualTo(40);
        assertThat(mismatches).as("ソースの @Deprecated と生成物の deprecated が食い違うプロパティ").isEmpty();
    }

    private static boolean isDeprecated(AnnotatedMember member) {
        if (member == null) return false;
        if (member.hasAnnotation(Deprecated.class)) return true;
        io.swagger.v3.oas.annotations.media.Schema schema =
                member.getAnnotation(io.swagger.v3.oas.annotations.media.Schema.class);
        return schema != null && schema.deprecated();
    }

    private static List<Class<?>> productionClasses() {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false) {
            @Override
            protected boolean isCandidateComponent(AnnotatedBeanDefinition beanDefinition) {
                return beanDefinition.getMetadata().isIndependent() && !beanDefinition.getMetadata().isInterface()
                        && !beanDefinition.getMetadata().isAnnotation();
            }
        };
        TypeFilter dtoLike = (reader, factory) -> reader.getClassMetadata().getClassName().contains(".dto.");
        scanner.addIncludeFilter(dtoLike);
        List<Class<?>> classes = new ArrayList<>();
        for (BeanDefinition definition : scanner.findCandidateComponents("com.mannschaft.app")) {
            String location = String.valueOf(definition.getResourceDescription());
            if (location.contains("test-classes") || location.contains("/test/")) continue;
            try {
                classes.add(Class.forName(definition.getBeanClassName(), false,
                        DeprecatedPropertyOpenApiContractTest.class.getClassLoader()));
            } catch (ClassNotFoundException | LinkageError e) {
                throw new IllegalStateException(definition.getBeanClassName(), e);
            }
        }
        return classes;
    }

    private static Set<String> deprecatedProperties(String schemaName) {
        JsonNode properties = schemas.path(schemaName).path("properties");
        assertThat(properties.isObject()).as(schemaName + " の properties").isTrue();
        Set<String> deprecated = new TreeSet<>();
        for (Map.Entry<String, JsonNode> property : properties.properties()) {
            if (property.getValue().path("deprecated").asBoolean(false)) deprecated.add(property.getKey());
        }
        return deprecated;
    }
}
