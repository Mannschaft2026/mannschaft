package com.mannschaft.app.cms;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261216-1649 AC-60g-1: 共有の撤去で欠番にしたエラーコードが {@link CmsErrorCode} に残っていないこと（試練）。
 *
 * <p>欠番にするのは {@code CMS_013}（旧 DUPLICATE_SHARE・409）・{@code CMS_019}（旧 SHARE_NOT_FOUND・404）・
 * {@code CMS_026}（旧 SCHEDULED_POST_SHARE_NOT_ALLOWED・409）の 3 つ。投げていたのは共有の 2 メソッドだけで、
 * ほかのドメイン・FE・i18n に参照は無い。番号は再利用しない（{@code CMS_011} と同じ書き方の欠番コメントを残す）。</p>
 *
 * <p>巻き添えで消していないことも確かめる: 掲載申請・名義・掲載先の門が使う {@code CMS_012}・{@code CMS_024}・
 * {@code CMS_025}・{@code CMS_031}〜{@code CMS_034} は残る。</p>
 */
@DisplayName("CMP-261216-1649 AC-60g-1 共有のエラーコードの欠番（試練）")
class CmsErrorCodeRetiredShareCodesTest {

    private static List<String> codes() {
        return Arrays.stream(CmsErrorCode.values()).map(CmsErrorCode::getCode).toList();
    }

    @Test
    @DisplayName("AC-60g-1: CmsErrorCode.values() の getCode() に CMS_013・CMS_019・CMS_026 が含まれない")
    void 共有の3コードは欠番() {
        assertThat(codes()).as("共有の撤去で欠番にしたコード")
                .doesNotContain("CMS_013", "CMS_019", "CMS_026");
    }

    @Test
    @DisplayName("AC-60g-1: CMS_012・CMS_024・CMS_025・CMS_031〜CMS_034 は残っている")
    void 掲載申請が使うコードは残る() {
        assertThat(codes()).as("掲載申請・名義・掲載先の門が使うコード")
                .contains("CMS_012", "CMS_024", "CMS_025", "CMS_031", "CMS_032", "CMS_033", "CMS_034");
    }
}
