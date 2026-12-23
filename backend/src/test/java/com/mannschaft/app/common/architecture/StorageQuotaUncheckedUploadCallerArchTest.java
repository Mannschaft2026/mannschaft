package com.mannschaft.app.common.architecture;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261217-0206 AC-46a 番人: 上限判定の無い加算 API を呼べる呼び出し元を許可リストに限る（論点 1 の御裁可 (a)）。
 *
 * <p><b>なぜ要るか</b>: 上限判定の無い加算（{@code recordUpload} / {@code recordUuidUpload}、共有ファイルの
 * {@code recordFileUpload} / {@code recordVersionUpload}）は、使用量の喪失は直しても上限超過は防げない。新しい機能が
 * 設計書 §4 の古い例（先に {@code checkQuota}、確定時に {@code recordUpload}）を写すと、判定と加算の間に割り込まれて
 * 上限を超える穴がまた開く。「同じメソッドで checkQuota と recordUpload を併用しない」型の番人は、動画の経路
 * （A2・A5）のようにメソッドをまたぐ経路を検出できないので、呼び出し元そのものを許可リストで限る。
 * 新しい呼び出し元を足す者は、ここで判断を強制される（within-quota を使うか、許可リストに理由付きで載せるか）。</p>
 *
 * <p>許可リスト: B 群の 4 経路（写真・掲示板・チャット・時間割メモ。確定時の上限判定は別 CMP＝論点 2）と、
 * 宣言しているクラス自身（内部の呼び出し）。共有ファイルの旧 API は呼び出し元を within-quota の窓口へ移したうえで削除した
 * （窓口が上限判定の無い加算を再び呼べば、{@code StorageQuotaService#recordUpload} の許可リスト違反として検出される）。
 * 呼び出し元はラムダ・内部クラスを外側のトップレベルのクラスに寄せて数える。許可リストに載っているのに呼び出しが
 * 無くなった項目も違反にする（古い許可を残さない）。対照試験は {@link StorageQuotaUncheckedUploadCallerGuardConditionTest}。</p>
 */
@Tag(ArchUnitTestTag.ARCHUNIT)
@DisplayName("CMP-261217-0206 AC-46a 上限判定の無い加算 API の呼び出し元は許可リストに限る")
class StorageQuotaUncheckedUploadCallerArchTest {

    static final String STORAGE_QUOTA_SERVICE = "com.mannschaft.app.common.storage.quota.StorageQuotaService";
    static final String SHARED_FILE_QUOTA_SERVICE = "com.mannschaft.app.filesharing.service.SharedFileQuotaService";

    /** B 群の 4 経路（CMP-261217-0206 論点 2: 確定時の上限判定は別 CMP。それまでは上限判定の無い加算を許す）。 */
    static final Set<String> B_GROUP = Set.of(
            "com.mannschaft.app.gallery.service.PhotoService",
            "com.mannschaft.app.bulletin.service.BulletinAttachmentService",
            "com.mannschaft.app.chat.service.ChatAttachmentService",
            "com.mannschaft.app.timetable.notes.service.TimetableSlotUserNoteAttachmentService");

    /** 上限判定の無い加算 API（"宣言クラス#メソッド名"）→ 呼んでよいトップレベルのクラス。 */
    static final Map<String, Set<String>> ALLOWED_CALLERS = allowedCallers();

    private static Map<String, Set<String>> allowedCallers() {
        Map<String, Set<String>> allowed = new LinkedHashMap<>();
        Set<String> uploadCallers = new TreeSet<>(B_GROUP);
        uploadCallers.add(STORAGE_QUOTA_SERVICE);
        allowed.put(STORAGE_QUOTA_SERVICE + "#recordUpload", Set.copyOf(uploadCallers));
        // B 群は recordUpload だけを呼ぶ（recordUuidUpload は呼ばない）。UUID 版の呼び出し元（ScheduleMediaUploadService）は
        // recordUuidUploadWithinQuota へ移すので、許可するのは宣言クラス自身だけ。
        allowed.put(STORAGE_QUOTA_SERVICE + "#recordUuidUpload", Set.of(STORAGE_QUOTA_SERVICE));
        // 共有ファイルの上限判定の無い旧窓口（recordFileUpload / recordVersionUpload）は削除した（設計 §1.5）。窓口が
        // 再び recordUpload を呼べば、SharedFileQuotaService は上の許可リストに無いので、ここで検出される。
        return Map.copyOf(allowed);
    }

    /** ラムダ・内部クラス・匿名クラスを外側のトップレベルのクラスに寄せる。 */
    static String topLevel(JavaClass javaClass) {
        JavaClass current = javaClass;
        while (current.getEnclosingClass().isPresent()) {
            current = current.getEnclosingClass().get();
        }
        return current.getName();
    }

    /** 許可リストに無い呼び出し元を「呼び出し元 → 対象 (場所)」で返す（並びは決定的）。 */
    static List<String> findViolations(JavaClasses classes, Map<String, Set<String>> allowed) {
        Set<String> violations = new TreeSet<>();
        for (JavaClass javaClass : classes) {
            for (JavaMethodCall call : javaClass.getMethodCallsFromSelf()) {
                String target = call.getTargetOwner().getName() + "#" + call.getName();
                Set<String> callers = allowed.get(target);
                if (callers == null) {
                    continue;
                }
                String caller = topLevel(call.getOriginOwner());
                if (!callers.contains(caller)) {
                    violations.add(caller + " → " + target + " (" + call.getSourceCodeLocation() + ")");
                }
            }
        }
        return new ArrayList<>(violations);
    }

    /** 許可リストに載っているのに呼び出しが無い呼び出し元（宣言クラス自身は内部用の枠なので除く）。 */
    static List<String> findStaleAllowances(JavaClasses classes, Map<String, Set<String>> allowed) {
        Map<String, Set<String>> actual = new LinkedHashMap<>();
        for (JavaClass javaClass : classes) {
            for (JavaMethodCall call : javaClass.getMethodCallsFromSelf()) {
                String target = call.getTargetOwner().getName() + "#" + call.getName();
                if (allowed.containsKey(target)) {
                    actual.computeIfAbsent(target, k -> new TreeSet<>()).add(topLevel(call.getOriginOwner()));
                }
            }
        }
        Set<String> stale = new TreeSet<>();
        allowed.forEach((target, callers) -> {
            String declaring = target.substring(0, target.indexOf('#'));
            for (String caller : callers) {
                if (!caller.equals(declaring) && !actual.getOrDefault(target, Set.of()).contains(caller)) {
                    stale.add(caller + " は " + target + " を呼んでいない（許可リストから外す）");
                }
            }
        });
        return new ArrayList<>(stale);
    }

    @Test
    @DisplayName("AC-46a 上限判定の無い加算 API を、許可リスト（B 群 4 経路・内部）に無いクラスが呼んでいない")
    void AC46a_許可リストに無い呼び出し元が無い() {
        assertThat(findViolations(ProductionClasses.get(), ALLOWED_CALLERS))
                .as("上限判定の無い加算を呼ぶ新しい経路は within-quota（recordUploadWithinQuota / recordUuidUploadWithinQuota / "
                        + "recordUploadsWithinQuota、共有ファイルは recordFileUploadWithinQuota / recordVersionUploadWithinQuota）"
                        + "を使う。B 群のように確定時の判定を別 CMP に回すなら、理由を書いて許可リストに載せる")
                .isEmpty();
    }

    @Test
    @DisplayName("AC-46a 許可リストに、もう呼んでいない呼び出し元が残っていない")
    void AC46a_古い許可が残っていない() {
        assertThat(findStaleAllowances(ProductionClasses.get(), ALLOWED_CALLERS)).isEmpty();
    }
}
