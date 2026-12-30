package com.mannschaft.app.gdpr;

import com.mannschaft.app.gdpr.service.PersonalDataCollector;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 起動時GDPR網羅性チェック。
 * {@link PersonalData} アノテーションが付与されたエンティティのカテゴリキーが
 * {@link PersonalDataCollector} に全て登録されていることを検証する。
 */
@Slf4j
@Component
public class PersonalDataCoverageValidator implements ApplicationRunner {

    /** クラスパスは JVM の実行中に変わらないため、走査結果は同じ JVM の全起動で共有する。 */
    private static final CategoryScan SHARED_SCAN =
            new CategoryScan(PersonalDataCoverageValidator::findCandidateClassNames);

    private final PersonalDataCollector personalDataCollector;
    private final CategoryScan categoryScan;

    @Autowired
    public PersonalDataCoverageValidator(PersonalDataCollector personalDataCollector) {
        this(personalDataCollector, SHARED_SCAN);
    }

    /** テストで走査を差し替えるためのコンストラクタ。 */
    PersonalDataCoverageValidator(PersonalDataCollector personalDataCollector, CategoryScan categoryScan) {
        this.personalDataCollector = personalDataCollector;
        this.categoryScan = categoryScan;
    }

    @Override
    public void run(ApplicationArguments args) {
        Set<String> registeredCategories = personalDataCollector.getCategoryKeys();

        // @PersonalData付きエンティティのカテゴリ（クラスパス走査の結果）
        Set<String> annotatedCategories = categoryScan.categories();

        Set<String> missing = new HashSet<>(annotatedCategories);
        missing.removeAll(registeredCategories);
        if (!missing.isEmpty()) {
            log.error("【GDPR網羅性チェック失敗】PersonalDataCollectorに未登録のカテゴリ: {}", missing);
        } else {
            log.info("【GDPR網羅性チェック】全カテゴリが登録済みです: {}件", annotatedCategories.size());
        }
    }

    static Collection<String> findCandidateClassNames() {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(PersonalData.class));
        return scanner.findCandidateComponents("com.mannschaft.app").stream()
                .map(BeanDefinition::getBeanClassName)
                .toList();
    }

    /**
     * カテゴリの走査と、その結果の保持。
     * 全クラスを読めた回の結果だけを保持し、読めないクラスがあった回や例外の回は次回に走査し直す。
     */
    static final class CategoryScan {

        private final Supplier<Collection<String>> candidateClassNames;
        private Set<String> completed;

        CategoryScan(Supplier<Collection<String>> candidateClassNames) {
            this.candidateClassNames = candidateClassNames;
        }

        /** 同時に呼ばれても走査を重ねず、集め途中の結果を見せないよう synchronized にする。 */
        synchronized Set<String> categories() {
            if (completed != null) {
                return completed;
            }
            Set<String> categories = new HashSet<>();
            boolean allLoaded = true;
            for (String className : candidateClassNames.get()) {
                try {
                    PersonalData annotation = Class.forName(className).getAnnotation(PersonalData.class);
                    if (annotation != null) {
                        categories.add(annotation.category());
                    }
                } catch (ClassNotFoundException e) {
                    allLoaded = false;
                    log.warn("クラスロード失敗: {}", className);
                }
            }
            Set<String> result = Set.copyOf(categories);
            if (allLoaded) {
                completed = result;
            }
            return result;
        }
    }
}
