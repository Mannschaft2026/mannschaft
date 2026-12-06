package com.mannschaft.app.tournament;

import com.mannschaft.app.common.pdf.PdfGeneratorService;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.config.PdfFontConfig;
import com.mannschaft.app.tournament.controller.TournamentPdfController;
import com.mannschaft.app.tournament.dto.StandingResponse;
import com.mannschaft.app.tournament.entity.TournamentDivisionEntity;
import com.mannschaft.app.tournament.entity.TournamentEntity;
import com.mannschaft.app.tournament.repository.TournamentDivisionRepository;
import com.mannschaft.app.tournament.repository.TournamentRepository;
import com.mannschaft.app.tournament.service.RankingsCalculationService;
import com.mannschaft.app.tournament.service.StandingsQueryService;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 実 Controller のモデルを実テンプレートで PDF 化する契約。認可は ScopeContractIT が検証する。 */
class TournamentStandingsPdfTemplateContractTest {
    private static final String URL = "/api/v1/organizations/1/tournaments/2/divisions/3/standings/pdf";
    private MockMvc mvc;
    private StandingsQueryService standings;

    @BeforeEach
    void setUp() {
        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCharacterEncoding("UTF-8");
        SpringTemplateEngine engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);
        PdfFontConfig fonts = new PdfFontConfig();
        fonts.init();
        TournamentRepository tournaments = mock(TournamentRepository.class);
        TournamentDivisionRepository divisions = mock(TournamentDivisionRepository.class);
        standings = mock(StandingsQueryService.class);
        ContentVisibilityChecker visibility = mock(ContentVisibilityChecker.class);
        when(visibility.canView(eq(ReferenceType.TOURNAMENT), eq(2L), nullable(Long.class))).thenReturn(true);
        TournamentEntity tournament = mock(TournamentEntity.class);
        when(tournament.getOrganizationId()).thenReturn(1L);
        when(tournament.getName()).thenReturn("大会");
        when(tournament.getStartDate()).thenReturn(LocalDate.of(2026, 10, 1));
        TournamentDivisionEntity division = mock(TournamentDivisionEntity.class);
        when(division.getName()).thenReturn("部門");
        when(tournaments.findById(2L)).thenReturn(Optional.of(tournament));
        when(divisions.findByIdAndTournamentId(3L, 2L)).thenReturn(Optional.of(division));
        TournamentPdfController controller = new TournamentPdfController(
                new PdfGeneratorService(engine, fonts), tournaments, divisions, standings,
                mock(RankingsCalculationService.class), visibility);
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    private String render() throws Exception {
        byte[] pdf = mvc.perform(get(URL)).andExpect(status().isOk())
                .andExpect(content().contentType("application/pdf"))
                .andReturn().getResponse().getContentAsByteArray();
        try (PDDocument document = Loader.loadPDF(pdf)) {
            return new PDFTextStripper().getText(document).replaceAll("\\s+", " ");
        }
    }

    @Test
    void 順位がない場合もPDFを生成する() throws Exception {
        when(standings.getStandings(3L)).thenReturn(List.of());
        assertThat(render()).contains("順位表").contains("チーム名");
    }

    @Test
    void ネストされた順位データを列順に描画する() throws Exception {
        StandingResponse entry = StandingResponse.builder()
                .team(new StandingResponse.StandingTeamDto(9L, "青空クラブ", 2))
                .record(new StandingResponse.StandingRecordDto(11, 7, 1, 3))
                .score(new StandingResponse.StandingScoreDto(20, 10, 10, 22, 0, 0, 0))
                .build();
        when(standings.getStandings(3L)).thenReturn(List.of(entry));
        assertThat(render()).contains("2 青空クラブ 11 7 3 1 22");
    }
}
