package com.mannschaft.app.common.architecture;

import com.mannschaft.app.common.storage.quota.StorageQuotaService;
import com.mannschaft.app.common.uncheckedquota.UncheckedQuotaCallerFixtures;
import com.mannschaft.app.filesharing.service.SharedFileQuotaService;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261217-0206 AC-46b 番人（{@link StorageQuotaUncheckedUploadCallerArchTest}）の対照試験。
 *
 * <p>陽性: 許可リストに無いクラスの直接の呼び出し・ラムダや匿名クラスの中の呼び出し・共有ファイルの窓口の旧 API の
 * 呼び出しを検出する。陰性: within-quota・減算・目安の判定は通し、許可リストに載せたクラスも通す。
 * あわせて、許可リストの対象が本物のメソッドを指していること（改名で番人が黙って効かなくなることを防ぐ）と、
 * 古い許可の検出を確かめる。fixture は {@link UncheckedQuotaCallerFixtures}（Bean にしない素のクラス）。</p>
 */
@Tag(ArchUnitTestTag.ARCHUNIT)
// 取り込み結果をテストクラス内で共有する（backend/.claudecode.md §30。メソッドごとの再取り込みを避ける）。
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("CMP-261217-0206 AC-46b 上限判定の無い加算 API の番人の対照試験")
class StorageQuotaUncheckedUploadCallerGuardConditionTest {

    private static final String FIXTURES = UncheckedQuotaCallerFixtures.class.getName();

    private final JavaClasses fixtureClasses = new ClassFileImporter()
            .importPackages("com.mannschaft.app.common.uncheckedquota");

    private List<String> violations(Map<String, Set<String>> allowed) {
        return StorageQuotaUncheckedUploadCallerArchTest.findViolations(fixtureClasses, allowed);
    }

    @Test
    @DisplayName("AC-46b 陽性: 許可リストに無いクラスの直接・ラムダ・匿名クラスの呼び出しと、共有ファイルの旧 API を検出する（外側のクラスに寄せる）")
    void AC46b_陽性_許可リストに無い呼び出しを検出する() {
        List<String> found = violations(StorageQuotaUncheckedUploadCallerArchTest.ALLOWED_CALLERS);

        // fixture はすべて UncheckedQuotaCallerFixtures の入れ子なので、トップレベルに寄せると外側の 1 クラスになる
        assertThat(found).allSatisfy(v -> assertThat(v).startsWith(FIXTURES + " → "));
        assertThat(found).anyMatch(v -> v.contains("StorageQuotaService#recordUpload ("));
        assertThat(found).anyMatch(v -> v.contains("StorageQuotaService#recordUuidUpload ("));
        assertThat(found).anyMatch(v -> v.contains("SharedFileQuotaService#recordFileUpload ("));
        assertThat(found).anyMatch(v -> v.contains("SharedFileQuotaService#recordVersionUpload ("));
        // recordUpload は直接・匿名クラス・許可リスト用の 3 か所（場所が違うので 3 件）
        assertThat(found.stream().filter(v -> v.contains("StorageQuotaService#recordUpload (")).count())
                .isEqualTo(3);
    }

    @Test
    @DisplayName("AC-46b 陰性: within-quota・減算・目安の判定・共有ファイルの within-quota の呼び出しは違反にしない")
    void AC46b_陰性_withinQuotaや減算は通す() {
        List<String> found = violations(StorageQuotaUncheckedUploadCallerArchTest.ALLOWED_CALLERS);

        assertThat(found).noneMatch(v -> v.contains("WithinQuota") || v.contains("#checkQuota")
                || v.contains("Deletion") || v.contains("recordUploadsWithinQuota"));
    }

    @Test
    @DisplayName("AC-46b 陰性: 許可リストに載せたクラスの呼び出しは違反にしない")
    void AC46b_陰性_許可リストに載せたクラスは通す() {
        Map<String, Set<String>> allowed = new HashMap<>();
        StorageQuotaUncheckedUploadCallerArchTest.ALLOWED_CALLERS.forEach((target, callers) -> {
            Set<String> widened = new HashSet<>(callers);
            widened.add(FIXTURES);
            allowed.put(target, widened);
        });

        assertThat(violations(allowed)).isEmpty();
    }

    @Test
    @DisplayName("AC-46b 許可リストに載せたのに呼んでいないクラスは「古い許可」として検出する")
    void AC46b_古い許可を検出する() {
        Map<String, Set<String>> allowed = Map.of(
                StorageQuotaUncheckedUploadCallerArchTest.STORAGE_QUOTA_SERVICE + "#recordUuidUpload",
                Set.of(FIXTURES, "com.mannschaft.app.example.NeverCalls"));

        assertThat(StorageQuotaUncheckedUploadCallerArchTest.findStaleAllowances(fixtureClasses, allowed))
                .containsExactly("com.mannschaft.app.example.NeverCalls は "
                        + StorageQuotaUncheckedUploadCallerArchTest.STORAGE_QUOTA_SERVICE
                        + "#recordUuidUpload を呼んでいない（許可リストから外す）");
    }

    @Test
    @DisplayName("AC-46b 許可リストの対象は本物のクラス・メソッドを指す（改名で番人が黙って効かなくならない）")
    void AC46b_対象は本物のメソッドを指す() {
        assertThat(StorageQuotaUncheckedUploadCallerArchTest.STORAGE_QUOTA_SERVICE)
                .isEqualTo(StorageQuotaService.class.getName());
        assertThat(StorageQuotaUncheckedUploadCallerArchTest.SHARED_FILE_QUOTA_SERVICE)
                .isEqualTo(SharedFileQuotaService.class.getName());
        for (String target : StorageQuotaUncheckedUploadCallerArchTest.ALLOWED_CALLERS.keySet()) {
            String owner = target.substring(0, target.indexOf('#'));
            String method = target.substring(target.indexOf('#') + 1);
            Class<?> type = owner.equals(StorageQuotaService.class.getName())
                    ? StorageQuotaService.class : SharedFileQuotaService.class;
            assertThat(Arrays.stream(type.getMethods()).map(Method::getName)).as(target).contains(method);
        }
    }

    @Test
    @DisplayName("AC-46b 本番の許可リストは B 群の 4 経路と宣言クラス自身だけ（共有ファイルの旧 API は外部の呼び出し元 0 件）")
    void AC46b_本番の許可リストの中身を固定する() {
        Set<String> uploadCallers = new HashSet<>(StorageQuotaUncheckedUploadCallerArchTest.B_GROUP);
        uploadCallers.add(StorageQuotaUncheckedUploadCallerArchTest.STORAGE_QUOTA_SERVICE);
        String sqs = StorageQuotaUncheckedUploadCallerArchTest.STORAGE_QUOTA_SERVICE;
        String sfqs = StorageQuotaUncheckedUploadCallerArchTest.SHARED_FILE_QUOTA_SERVICE;

        assertThat(StorageQuotaUncheckedUploadCallerArchTest.ALLOWED_CALLERS).containsOnlyKeys(
                sqs + "#recordUpload", sqs + "#recordUuidUpload",
                sfqs + "#recordFileUpload", sfqs + "#recordVersionUpload");
        assertThat(StorageQuotaUncheckedUploadCallerArchTest.ALLOWED_CALLERS.get(sqs + "#recordUpload"))
                .containsExactlyInAnyOrderElementsOf(uploadCallers);
        assertThat(StorageQuotaUncheckedUploadCallerArchTest.ALLOWED_CALLERS.get(sqs + "#recordUuidUpload"))
                .containsExactly(sqs);
        assertThat(StorageQuotaUncheckedUploadCallerArchTest.ALLOWED_CALLERS.get(sfqs + "#recordFileUpload"))
                .containsExactly(sfqs);
        assertThat(StorageQuotaUncheckedUploadCallerArchTest.ALLOWED_CALLERS.get(sfqs + "#recordVersionUpload"))
                .containsExactly(sfqs);
    }
}
