package com.mannschaft.app.config;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import java.util.List;
import java.util.stream.Stream;
import org.springframework.modulith.core.ApplicationModuleDetectionStrategy;
import org.springframework.modulith.core.ApplicationModuleInformation;
import org.springframework.modulith.core.JavaPackage;
import org.springframework.modulith.core.NamedInterface;
import org.springframework.modulith.core.NamedInterfaces;

/** 既定のモジュール構成を維持し、共通の公開エンドポイント監査マーカーを型単位で公開する。 */
public final class PublicEndpointMarkerDetectionStrategy implements ApplicationModuleDetectionStrategy {

    private static final String COMMON_PACKAGE = "com.mannschaft.app.common";
    private static final String MARKER_TYPE = COMMON_PACKAGE + ".security.IntentionallyPublic";

    private final ApplicationModuleDetectionStrategy defaults = ApplicationModuleDetectionStrategy.directSubPackage();

    @Override
    public Stream<JavaPackage> getModuleBasePackages(JavaPackage basePackage) {
        return defaults.getModuleBasePackages(basePackage);
    }

    @Override
    public NamedInterfaces detectNamedInterfaces(JavaPackage basePackage, ApplicationModuleInformation information) {
        var interfaces = defaults.detectNamedInterfaces(basePackage, information);
        if (!COMMON_PACKAGE.equals(basePackage.getName())) {
            return interfaces;
        }

        // マーカーへのメタ注釈は、そのマーカーを使用するクラスまで公開対象にする。
        var markerOnly = DescribedPredicate.<JavaClass>describe(
                "公開エンドポイント監査マーカー", type -> MARKER_TYPE.equals(type.getName()));
        return interfaces.and(List.of(NamedInterface.of("public-endpoint-marker", basePackage.that(markerOnly))));
    }
}
