package com.mannschaft.app.shift.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.shift.ShiftScheduleStatus;
import com.mannschaft.app.common.pdf.PdfGeneratorService;
import com.mannschaft.app.config.PdfFontConfig;
import com.mannschaft.app.shift.dto.ShiftScheduleResponse;
import com.mannschaft.app.shift.dto.ShiftSlotResponse;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * シフト表 PDF（チーム全体表）の出力内容テスト（CMP-261005-2105 ⑦。AC-13〜19）。
 *
 * <p>実テンプレート（pdf/shift-team）を実際にレンダリングし、PDF のテキストを抽出して検証する。
 * 氏名・チーム名は {@link NameResolverService} から一括取得する（外部公開用 displayName は使わない）。</p>
 */
@DisplayName("シフト表 PDF 出力内容テスト（チーム全体表）")
class ShiftPdfTeamContentTest {

    private static final Long SCHEDULE_ID = 10L;
    private static final Long TEAM_ID = 1L;
    private static final String WITHDRAWN = "退会したユーザー";

    private ShiftScheduleService scheduleService;
    private ShiftSlotService slotService;
    private NameResolverService nameResolver;
    private PdfGeneratorService pdfGenerator;
    private ShiftPdfFacade facade;

    @BeforeEach
    void setUp() {
        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCharacterEncoding("UTF-8");
        SpringTemplateEngine engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);
        PdfFontConfig fontConfig = new PdfFontConfig();
        fontConfig.init();

        scheduleService = mock(ShiftScheduleService.class);
        slotService = mock(ShiftSlotService.class);
        nameResolver = mock(NameResolverService.class);
        pdfGenerator = spy(new PdfGeneratorService(engine, fontConfig));
        // 認可は通る前提（管理者の形・在籍あり・非 SUPPORTER）。認可そのものは ShiftPdfFacadeAuthzTest が固定する。
        ShiftManageAccessGate manageGate = mock(ShiftManageAccessGate.class);
        AccessControlService accessControl = mock(AccessControlService.class);
        when(scheduleService.resolveScope(SCHEDULE_ID)).thenReturn(
                new ShiftScheduleScope(SCHEDULE_ID, TEAM_ID, ShiftScheduleStatus.PUBLISHED, true));
        when(manageGate.canView(99L, TEAM_ID)).thenReturn(true);
        when(manageGate.canAccessContent(99L, TEAM_ID)).thenReturn(true);
        facade = new ShiftPdfFacade(scheduleService,
                new ShiftPdfService(scheduleService, slotService, pdfGenerator), accessControl, manageGate,
                nameResolver);

        when(scheduleService.getSchedule(SCHEDULE_ID, true)).thenReturn(ShiftScheduleResponse.builder()
                .id(SCHEDULE_ID).teamId(TEAM_ID)
                .content(new ShiftScheduleResponse.ShiftContentDto("十月前半シフト", "WEEKLY", null))
                .period(new ShiftScheduleResponse.ShiftPeriodDto(
                        LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 15), null))
                .status(new ShiftScheduleResponse.ShiftStatusDto(
                        "PUBLISHED", LocalDateTime.of(2026, 9, 25, 9, 0), 1L))
                .build());
        when(nameResolver.resolveTeamNames(any())).thenReturn(Map.of(TEAM_ID, "青葉サッカークラブ"));
        when(nameResolver.resolveUserFullNames(any())).thenReturn(Map.of());
    }

    private ShiftSlotResponse slot(Long id, LocalTime start, LocalTime end, boolean nextDay,
                                   Long positionId, String positionName, List<Long> users) {
        return ShiftSlotResponse.builder()
                .id(id).scheduleId(SCHEDULE_ID)
                .time(new ShiftSlotResponse.ShiftSlotTimeDto(LocalDate.of(2026, 10, 3), start, end, nextDay))
                .position(new ShiftSlotResponse.ShiftSlotPositionDto(positionId, positionName, 2))
                .assignedUserIds(users)
                .build();
    }

    private String teamPdfText(ShiftSlotResponse... slots) throws Exception {
        when(slotService.listSlots(SCHEDULE_ID, true)).thenReturn(List.of(slots));
        byte[] pdf = facade.generateTeamPdf(SCHEDULE_ID, 99L);
        try (PDDocument document = Loader.loadPDF(pdf)) {
            return new PDFTextStripper().getText(document).replaceAll("\\s+", " ");
        }
    }

    @Test
    @DisplayName("AC-13: PDF にチーム名が出る（resolveTeamNames で一括解決）")
    void チーム名が出る() throws Exception {
        String text = teamPdfText(slot(1L, LocalTime.of(9, 0), LocalTime.of(17, 0), false, 5L, "レジ", List.of()));

        assertThat(text).contains("青葉サッカークラブ");
        verify(nameResolver).resolveTeamNames(any());
    }

    @Test
    @DisplayName("AC-14: 担当者は氏名（resolveUserFullNames）で、複数担当者は全員並ぶ。ID は出ない")
    void 担当者は氏名で全員並ぶ() throws Exception {
        when(nameResolver.resolveUserFullNames(any()))
                .thenReturn(Map.of(7L, "山田 太郎", 8L, "鈴木 花子", 9L, "佐藤 次郎"));

        String text = teamPdfText(slot(1L, LocalTime.of(9, 0), LocalTime.of(17, 0), false, 5L, "レジ",
                List.of(7L, 8L, 9L)));

        assertThat(text).contains("山田 太郎").contains("鈴木 花子").contains("佐藤 次郎");
        assertThat(text).doesNotContain("7, 8");
        verify(nameResolver, never()).resolveUserDisplayNames(any());
        verify(nameResolver, never()).resolveUserDisplayName(any());
    }

    @Test
    @DisplayName("AC-15: 退会者・解決できない ID は「退会したユーザー」（ID を出さない）。担当者 0 人は —")
    void 退会者と未割当() throws Exception {
        when(nameResolver.resolveUserFullNames(any())).thenReturn(Map.of(7L, "山田 太郎"));

        String text = teamPdfText(
                slot(1L, LocalTime.of(9, 0), LocalTime.of(12, 0), false, 5L, "レジ", List.of(7L, 424242L)),
                slot(2L, LocalTime.of(13, 0), LocalTime.of(17, 0), false, 5L, "レジ", List.of()));

        assertThat(text).contains("山田 太郎").contains(WITHDRAWN).doesNotContain("424242");
        // 担当者 0 人の枠は「—」。割当メンバー欄の末尾に出る
        assertThat(text).contains("13:00 17:00 レジ 2 —");
    }

    @Test
    @DisplayName("AC-16: 氏名解決の障害は退会者扱いせず PDF 生成を失敗させる（ID 入り PDF を出さない）")
    void 氏名解決の障害は生成失敗() {
        when(nameResolver.resolveUserFullNames(any())).thenThrow(new IllegalStateException("db down"));
        when(slotService.listSlots(SCHEDULE_ID, true)).thenReturn(List.of(
                slot(1L, LocalTime.of(9, 0), LocalTime.of(17, 0), false, 5L, "レジ", List.of(7L))));

        assertThatThrownBy(() -> facade.generateTeamPdf(SCHEDULE_ID, 99L))
                .isInstanceOf(IllegalStateException.class);
        verify(pdfGenerator, never()).generateFromTemplate(anyString(), any());
    }

    @Test
    @DisplayName("AC-17: 時刻は HH:mm（秒を出さない）。深夜をまたぐ枠 22:00-02:00 も両端が出る")
    void 時刻はHHmm() throws Exception {
        String text = teamPdfText(
                slot(1L, LocalTime.of(9, 30, 15), LocalTime.of(17, 45, 59), false, 5L, "レジ", List.of()),
                slot(2L, LocalTime.of(22, 0), LocalTime.of(2, 0), true, 6L, "夜勤", List.of()));

        assertThat(text).contains("09:30").contains("17:45").doesNotContain("09:30:15").doesNotContain("17:45:59");
        assertThat(text).contains("22:00").contains("02:00");
        // 翌日終了であることが読み取れる
        assertThat(text).contains("02:00（翌日）");
    }

    @Test
    @DisplayName("AC-18: ポジション未設定・参照欠損の枠は役割欄に「未設定」")
    void ポジション未設定() throws Exception {
        String text = teamPdfText(
                slot(1L, LocalTime.of(9, 0), LocalTime.of(12, 0), false, null, null, List.of()),
                slot(2L, LocalTime.of(13, 0), LocalTime.of(17, 0), false, 999L, null, List.of()));

        assertThat(text).contains("09:00 12:00 未設定").contains("13:00 17:00 未設定");
    }

    @Test
    @DisplayName("AC-19: 枠 0 件でも例外なく PDF が生成される（ヘッダーは出る）")
    void 枠0件() throws Exception {
        String text = teamPdfText();

        assertThat(text).contains("十月前半シフト").contains("青葉サッカークラブ");
    }
}
