package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.common.featuregate.ExtendedScopeViewTargets.HeaderKind;
import com.mannschaft.app.common.featuregate.ExtendedScopeViewTargets.Target;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 表示版の対象一覧 {@link ExtendedScopeViewTargets}（唯一の一覧）の単体試験（陣 A4-7 T0・S0）。
 */
@DisplayName("ExtendedScopeViewTargets: 表示版ヘッダの対象一覧（A4-7 T0 / S0）")
class ExtendedScopeViewTargetsTest {

    @Test
    @DisplayName("パス変数の名前の違いを吸収して一致を引ける（{slug} と {teamSlug} は同じ型）")
    void パス変数名を正規化する() {
        assertThat(ExtendedScopeViewTargets.normalize("/api/v1/teams/{slug}/modules"))
                .isEqualTo("/api/v1/teams/{}/modules")
                .isEqualTo(ExtendedScopeViewTargets.normalize("/api/v1/teams/{teamSlug}/modules"));
        assertThat(ExtendedScopeViewTargets.find("GET", "/api/v1/teams/{x}/modules")).isPresent();
    }

    @Test
    @DisplayName("一覧に無い API・メソッドは見つからない（認証・公開・ダウンロード等には付けない）")
    void 対象外は見つからない() {
        assertThat(ExtendedScopeViewTargets.find("GET", "/api/v1/auth/login")).isEmpty();
        assertThat(ExtendedScopeViewTargets.find("GET", "/api/v1/notification-settings")).isEmpty();
        assertThat(ExtendedScopeViewTargets.find("GET", "/api/v1/modules")).isEmpty();
        // モジュールの切替は対象外（陣立て書 §2-0）
        assertThat(ExtendedScopeViewTargets.find("PATCH", "/api/v1/teams/{slug}/modules/{moduleId}/toggle")).isEmpty();
        // GET だけの対象に PUT は付かない
        assertThat(ExtendedScopeViewTargets.find("PUT", "/api/v1/permissions")).isEmpty();
        assertThat(ExtendedScopeViewTargets.find("GET", null)).isEmpty();
        assertThat(ExtendedScopeViewTargets.find(null, "/api/v1/permissions")).isEmpty();
    }

    @Test
    @DisplayName("区分 RESPONSE_ONLY: 範囲外を隠す GET（陣立て書 §2-0 の表のとおり）")
    void レスポンスのみの区分() {
        List<String> expected = List.of(
                "/api/v1/teams/{}/modules",
                "/api/v1/teams/{}/modules/catalog",
                "/api/v1/organizations/{}/modules",
                "/api/v1/organizations/{}/modules/catalog",
                "/api/v1/notification-type-preferences",
                "/api/v1/permissions",
                "/api/v1/teams/{}/permission-groups",
                "/api/v1/organizations/{}/permission-groups",
                "/api/v1/admin/permission-groups",
                "/api/v1/admin/member-permissions",
                "/api/v1/teams/{}/feature-display-policies",
                "/api/v1/organizations/{}/feature-display-policies",
                // 陣 A4-7 T14: 横断検索（閉鎖中は範囲外の種別 FILE を結果・件数・種別一覧から外す）
                "/api/v1/search");
        assertThat(patternsOf(HeaderKind.RESPONSE_ONLY, "GET")).containsExactlyInAnyOrderElementsOf(expected);
        assertThat(ExtendedScopeViewTargets.all())
                .filteredOn(t -> t.kind() == HeaderKind.RESPONSE_ONLY)
                .allMatch(t -> t.method().equals("GET"));
    }

    @Test
    @DisplayName("区分 OPTIONAL: 範囲外を保存する書き込み（作成・複製・割当・既定権限・通知種別・表示設定）。グループ更新は REQUIRED（T3b＋T11）")
    void 任意の区分() {
        assertThat(patternsOf(HeaderKind.OPTIONAL, "POST")).containsExactlyInAnyOrder(
                "/api/v1/teams/{}/permission-groups",
                "/api/v1/organizations/{}/permission-groups",
                "/api/v1/admin/permission-groups",
                "/api/v1/admin/permission-groups/{}/duplicate");
        assertThat(patternsOf(HeaderKind.OPTIONAL, "PUT")).containsExactlyInAnyOrder(
                "/api/v1/teams/{}/members/{}/permission-groups",
                "/api/v1/organizations/{}/members/{}/permission-groups",
                "/api/v1/admin/member-permissions",
                "/api/v1/notification-type-preferences",
                "/api/v1/teams/{}/feature-display-policies",
                "/api/v1/organizations/{}/feature-display-policies");
        assertThat(patternsOf(HeaderKind.OPTIONAL, "PATCH")).containsExactlyInAnyOrder(
                "/api/v1/admin/permission-groups/{}/assign/{}",
                "/api/v1/admin/permission-groups/{}/unassign/{}");
    }

    @Test
    @DisplayName("区分 REQUIRED は権限グループの更新（team PATCH・org PATCH・admin PUT）の 3 経路だけ（T3b＋T11。名前の絞り込みと同時に有効にする）")
    void 必須の区分は権限グループの更新だけ() {
        assertThat(ExtendedScopeViewTargets.all().stream().filter(t -> t.kind() == HeaderKind.REQUIRED)
                .map(t -> t.method() + " " + t.pathPattern()).toList())
                .as("必須化は名前の絞り込み（T3b）と同時（T11）。既定権限の PUT（S5e-2）は OPTIONAL のまま")
                .containsExactlyInAnyOrder(
                        "PATCH /api/v1/teams/{}/permission-groups/{}",
                        "PATCH /api/v1/organizations/{}/permission-groups/{}",
                        "PUT /api/v1/admin/permission-groups/{}");
        assertThat(ExtendedScopeViewTargets.all()).filteredOn(t -> t.kind() == HeaderKind.REQUIRED)
                .as("必須の区分は照合を導入済みの操作だけ（契約と動作を一致させる）")
                .allMatch(Target::matchWired);
    }

    @Test
    @DisplayName("matchWired: GET は常に false。書き込みは Service が requireMatch を呼ぶ操作だけ true（T3a: 権限グループ・既定権限、T2: 通知種別、T4: 一般機能の表示）")
    void 照合導入の印() {
        assertThat(ExtendedScopeViewTargets.all())
                .filteredOn(t -> t.kind() == HeaderKind.RESPONSE_ONLY)
                .noneMatch(Target::matchWired);
        // T3a（権限）・T2（通知種別）・T4（一般機能の表示）が照合を入れた操作。
        assertThat(ExtendedScopeViewTargets.all().stream().filter(Target::matchWired)
                .map(t -> t.method() + " " + t.pathPattern()).toList())
                .containsExactlyInAnyOrder(
                        "POST /api/v1/teams/{}/permission-groups",
                        "POST /api/v1/organizations/{}/permission-groups",
                        "POST /api/v1/admin/permission-groups",
                        "POST /api/v1/admin/permission-groups/{}/duplicate",
                        "PUT /api/v1/teams/{}/members/{}/permission-groups",
                        "PUT /api/v1/organizations/{}/members/{}/permission-groups",
                        "PATCH /api/v1/admin/permission-groups/{}/assign/{}",
                        "PATCH /api/v1/admin/permission-groups/{}/unassign/{}",
                        "PUT /api/v1/admin/member-permissions",
                        "PUT /api/v1/notification-type-preferences",
                        "PATCH /api/v1/teams/{}/permission-groups/{}",
                        "PATCH /api/v1/organizations/{}/permission-groups/{}",
                        "PUT /api/v1/admin/permission-groups/{}",
                        "PUT /api/v1/teams/{}/feature-display-policies",
                        "PUT /api/v1/organizations/{}/feature-display-policies");
    }

    @Test
    @DisplayName("一覧は重複しない（メソッドと正規化パスで一意）")
    void 重複しない() {
        List<String> keys = ExtendedScopeViewTargets.all().stream()
                .map(t -> t.method() + " " + t.pathPattern()).toList();
        assertThat(keys).doesNotHaveDuplicates();
        assertThat(ExtendedScopeViewTargets.all()).allSatisfy(t ->
                assertThat(t.pathPattern()).isEqualTo(ExtendedScopeViewTargets.normalize(t.pathPattern())));
    }

    @Test
    @DisplayName("find は区分を返す")
    void findは区分を返す() {
        Optional<Target> put = ExtendedScopeViewTargets.find("PUT", "/api/v1/admin/member-permissions");
        assertThat(put).isPresent();
        assertThat(put.get().kind()).isEqualTo(HeaderKind.OPTIONAL);
        assertThat(ExtendedScopeViewTargets.find("GET", "/api/v1/permissions").orElseThrow().kind())
                .isEqualTo(HeaderKind.RESPONSE_ONLY);
    }

    private static List<String> patternsOf(HeaderKind kind, String method) {
        return ExtendedScopeViewTargets.all().stream()
                .filter(t -> t.kind() == kind && t.method().equals(method))
                .map(Target::pathPattern).toList();
    }
}
