package com.mannschaft.app.committee;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.util.ClassUtils;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 委員会の存在オラクル契約 IT の網羅を機械で担保する（CMP-261125-2349 S3）。
 *
 * <p>{@code /committees/{committeeId}} 配下と {@code /committee-invitations/**} の Controller マッピングを
 * 注釈の走査で列挙し、{@link CommitteeExistenceOracleContractIT.Ep} と一致することを確かめる。
 * 新しい委員会 EP を足したのに契約 IT の EP 別許可主体表（docs/security/01_authorization_baseline.md §3.3.2）へ
 * 行を足し忘れると、判定の網羅が静かに欠けるため、ここで赤にする。Docker・Spring コンテキストは使わない。</p>
 */
@DisplayName("委員会 EP の網羅（契約 IT の Ep との一致）")
class CommitteeEndpointCoverageTest {

    private static final String API_PREFIX = "/api/v1";

    @Test
    @DisplayName("委員会 ID・招集状を指定する全 Controller マッピングが、契約 IT の Ep と過不足なく一致する")
    void 全マッピングが契約ITのEpと一致する() throws Exception {
        Set<String> actual = scanCommitteeMappings();
        Set<String> covered = new TreeSet<>();
        for (CommitteeExistenceOracleContractIT.Ep ep : CommitteeExistenceOracleContractIT.Ep.values()) {
            covered.add(normalize(ep.label));
        }

        assertThat(actual)
                .as("Controller の委員会マッピングを走査できていること（走査の空振りで偽 green にしない）")
                .hasSizeGreaterThanOrEqualTo(10);
        assertThat(covered)
                .as("契約 IT の Ep に無い委員会 EP がある（EP 別許可主体表と EXPECTATIONS に行を足すこと）")
                .containsAll(actual);
        assertThat(actual)
                .as("契約 IT の Ep にあるが Controller に存在しないマッピングがある（Ep・表を実装に合わせること）")
                .containsAll(covered);
    }

    private static Set<String> scanCommitteeMappings() throws ClassNotFoundException {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        Set<String> result = new TreeSet<>();
        for (BeanDefinition candidate : scanner.findCandidateComponents("com.mannschaft.app")) {
            Class<?> controller = ClassUtils.forName(candidate.getBeanClassName(), CommitteeEndpointCoverageTest.class.getClassLoader());
            RequestMapping classMapping = AnnotatedElementUtils.findMergedAnnotation(controller, RequestMapping.class);
            String[] prefixes = classMapping == null || pathsOf(classMapping).length == 0
                    ? new String[] {""} : pathsOf(classMapping);
            for (Method method : controller.getDeclaredMethods()) {
                RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
                if (mapping == null) {
                    continue;
                }
                String[] suffixes = pathsOf(mapping).length == 0 ? new String[] {""} : pathsOf(mapping);
                for (String prefix : prefixes) {
                    for (String suffix : suffixes) {
                        String path = prefix + suffix;
                        if (!isCommitteePath(path)) {
                            continue;
                        }
                        for (RequestMethod httpMethod : mapping.method()) {
                            result.add(normalize(httpMethod.name() + " " + path));
                        }
                    }
                }
            }
        }
        return result;
    }

    private static String[] pathsOf(RequestMapping mapping) {
        return mapping.path().length > 0 ? mapping.path() : mapping.value();
    }

    /** {@code /committees/{変数}} 配下、または {@code /committee-invitations} 配下か。 */
    private static boolean isCommitteePath(String path) {
        String p = path.startsWith(API_PREFIX) ? path.substring(API_PREFIX.length()) : path;
        return p.startsWith("/committee-invitations") || p.matches("/committees/\\{[^/]+}(/.*)?");
    }

    /** 比較用に、API プレフィックスを除き、パス変数名を {@code {}} へ畳む。 */
    private static String normalize(String methodAndPath) {
        String[] parts = methodAndPath.split(" ", 2);
        String path = parts[1].startsWith(API_PREFIX) ? parts[1].substring(API_PREFIX.length()) : parts[1];
        return parts[0] + " " + path.replaceAll("\\{[^/}]+}", "{}");
    }

    @Test
    @DisplayName("正規化は HTTP メソッドとパス変数名の違いだけを吸収する")
    void 正規化の自己検証() {
        assertThat(normalize("PATCH /api/v1/committees/{committeeId}/members/{userId}"))
                .isEqualTo(normalize("PATCH /committees/{id}/members/{x}"));
        assertThat(Arrays.asList(normalize("GET /a/{b}"), normalize("POST /a/{b}"))).doesNotHaveDuplicates();
    }
}
