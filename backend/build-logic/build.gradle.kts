plugins {
    `kotlin-dsl`
}

repositories {
    gradlePluginPortal()
    mavenCentral()
}

// CMP-261111-0508: ShardAssignment / ShardBalanceGuard の単体テスト基盤。
// CI では backend-ci.yml の detect ジョブ（旧 shard-coverage-guard を同居した step）で実行する。
dependencies {
    testImplementation(kotlin("test"))
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    // OwaspSuppressionFileTest は backend/ の抑制ファイルと build.gradle.kts（suppressionFile の配線）を読む。
    // build-logic の外にあるため明示しないとタスク入力にならず、変更しても前回結果が再利用される（CMP-261225-2113）。
    inputs.file(layout.projectDirectory.file("../owasp-suppression.xml"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("owaspSuppressionFile")
    inputs.file(layout.projectDirectory.file("../build.gradle.kts"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("backendBuildScript")
}
