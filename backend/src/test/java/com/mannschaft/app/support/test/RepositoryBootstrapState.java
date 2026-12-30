package com.mannschaft.app.support.test;

import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.BeanFactoryUtils;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactoryBean;
import org.springframework.test.util.ReflectionTestUtils;

/** 登録済みの全 JPA Repository について、遅延指定と生成済みかどうかを、何も生成せずに読む。 */
record RepositoryBootstrapState(List<String> all, List<String> lazy, List<String> notCreated) {

    static RepositoryBootstrapState read(ConfigurableListableBeanFactory beans) {
        List<String> all = new ArrayList<>();
        List<String> lazy = new ArrayList<>();
        List<String> notCreated = new ArrayList<>();
        for (String factoryName : beans.getBeanNamesForType(JpaRepositoryFactoryBean.class, true, false)) {
            String name = BeanFactoryUtils.transformedBeanName(factoryName);
            all.add(name);
            if (beans.getMergedBeanDefinition(name).isLazyInit()) {
                lazy.add(name);
            }
            // FactoryBean 自体があっても中の Repository は未生成のことがあるため、中身の解決済みまで見る。
            Object factory = beans.getSingleton(name);
            Object repository = factory == null ? null : ReflectionTestUtils.getField(factory, "repository");
            if (repository == null || !Boolean.TRUE.equals(ReflectionTestUtils.getField(repository, "resolved"))) {
                notCreated.add(name);
            }
        }
        return new RepositoryBootstrapState(List.copyOf(all), List.copyOf(lazy), List.copyOf(notCreated));
    }
}
