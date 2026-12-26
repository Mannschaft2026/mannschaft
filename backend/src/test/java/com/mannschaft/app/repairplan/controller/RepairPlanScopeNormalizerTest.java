package com.mannschaft.app.repairplan.controller;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.repairplan.RepairPlanErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** スコープ正規化の2種類の内部契約を固定する。HTTP の受理範囲はモジュール Guard が先に判定する。 */
@DisplayName("修繕計画スコープ正規化")
@ResourceLock(Resources.LOCALE)
class RepairPlanScopeNormalizerTest {

    private Locale originalLocale;
    private Locale originalDisplayLocale;
    private Locale originalFormatLocale;

    @BeforeEach
    void setLocale() {
        originalLocale = Locale.getDefault();
        originalDisplayLocale = Locale.getDefault(Locale.Category.DISPLAY);
        originalFormatLocale = Locale.getDefault(Locale.Category.FORMAT);
        Locale.setDefault(Locale.ROOT);
    }

    @AfterEach
    void restoreLocale() {
        Locale.setDefault(originalLocale);
        Locale.setDefault(Locale.Category.DISPLAY, originalDisplayLocale);
        Locale.setDefault(Locale.Category.FORMAT, originalFormatLocale);
    }

    @ParameterizedTest
    @CsvSource({
            "team, TEAM", "teams, TEAM", "TeAm, TEAM", "TEAMS, TEAM",
            "organization, ORGANIZATION", "organizations, ORGANIZATION",
            "OrGaNiZaTiOn, ORGANIZATION", "ORGANIZATIONS, ORGANIZATION",
            "org, ORGANIZATION", "orgs, ORGANIZATION", "OrG, ORGANIZATION", "ORGS, ORGANIZATION"
    })
    @DisplayName("計画編集系は単複形と組織の略称を正規化する")
    void normalizeScope_acceptsSupportedAliases(String raw, String expected) {
        assertThat(RepairPlanScopeNormalizer.normalizeScope(raw)).isEqualTo(expected);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", " team", "teams ", " organization ", "persons", "TEAM/", "orgs\n"})
    @DisplayName("計画編集系は不正値を INVALID_SCOPE で拒否する")
    void normalizeScope_rejectsInvalidInput(String raw) {
        assertThatThrownBy(() -> RepairPlanScopeNormalizer.normalizeScope(raw))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(RepairPlanErrorCode.INVALID_SCOPE);
    }

    @ParameterizedTest
    @CsvSource({
            "team, TEAM", "teams, TEAM", "TeAm, TEAM", "TEAMS, TEAM",
            "organization, ORGANIZATION", "organizations, ORGANIZATION",
            "OrGaNiZaTiOn, ORGANIZATION", "ORGANIZATIONS, ORGANIZATION"
    })
    @DisplayName("表示系はチームと組織の単複形を正規化する")
    void normalizeScopePathSegment_acceptsSupportedAliases(String raw, String expected) {
        assertThat(RepairPlanScopeNormalizer.normalizeScopePathSegment(raw)).isEqualTo(expected);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", " team", "teams ", " organization ", "persons", "org", "orgs", "ORG", "ORGS"})
    @DisplayName("表示系は組織の略称や不正値を COMMON_001 で拒否する")
    void normalizeScopePathSegment_rejectsInvalidInput(String raw) {
        assertThatThrownBy(() -> RepairPlanScopeNormalizer.normalizeScopePathSegment(raw))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.COMMON_001);
    }

    @Test
    @DisplayName("トルコ語ロケールでも編集系は ROOT を使い表示系は既定ロケールを維持する")
    void normalizers_preserveSeparateLocaleContracts() {
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));

        assertThat(RepairPlanScopeNormalizer.normalizeScope("organization")).isEqualTo("ORGANIZATION");
        assertThat(RepairPlanScopeNormalizer.normalizeScope("organizations")).isEqualTo("ORGANIZATION");
        assertThat(RepairPlanScopeNormalizer.normalizeScopePathSegment("organization"))
                .isEqualTo("ORGANIZATION");
        assertThatThrownBy(() -> RepairPlanScopeNormalizer.normalizeScopePathSegment("ORGANIZATION"))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.COMMON_001);
    }
}
