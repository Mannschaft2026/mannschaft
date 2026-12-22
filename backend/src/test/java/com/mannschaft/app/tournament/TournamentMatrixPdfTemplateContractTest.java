package com.mannschaft.app.tournament;

import com.mannschaft.app.common.pdf.PdfGeneratorService;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.config.PdfFontConfig;
import com.mannschaft.app.tournament.controller.TournamentPdfController;
import com.mannschaft.app.tournament.dto.MatrixResponse;
import com.mannschaft.app.tournament.entity.TournamentDivisionEntity;
import com.mannschaft.app.tournament.entity.TournamentEntity;
import com.mannschaft.app.tournament.repository.TournamentDivisionRepository;
import com.mannschaft.app.tournament.repository.TournamentRepository;
import com.mannschaft.app.tournament.service.RankingsCalculationService;
import com.mannschaft.app.tournament.service.StandingsQueryService;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 実 Controller のモデルを実テンプレートと PDF 描画に通す。認可は TournamentPdfScopeContractIT が検証する。 */
class TournamentMatrixPdfTemplateContractTest {
    private static final String URL = "/api/v1/organizations/1/tournaments/2/divisions/3/matrix/pdf";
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
        mvc = MockMvcBuilders.standaloneSetup(new TournamentPdfController(
                new PdfGeneratorService(engine, fonts), tournaments, divisions, standings,
                mock(RankingsCalculationService.class), visibility)).build();
    }

    private byte[] render(MatrixResponse matrix) throws Exception {
        when(standings.getMatrix(3L)).thenReturn(matrix);
        String encodedName = URLEncoder.encode("20261001_対戦表_大会_部門.pdf", StandardCharsets.UTF_8);
        return mvc.perform(get(URL)).andExpect(status().isOk())
                .andExpect(content().contentType("application/pdf"))
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.allOf(
                        org.hamcrest.Matchers.startsWith("attachment;"),
                        org.hamcrest.Matchers.containsString("filename*=UTF-8''" + encodedName))))
                .andReturn().getResponse().getContentAsByteArray();
    }

    @Test
    void 参加者なしでも見出し付きPDFを返す() throws Exception {
        try (PDDocument doc = Loader.loadPDF(render(new MatrixResponse(List.of(), Map.of())))) {
            assertThat(new PDFTextStripper().getText(doc)).contains("対戦表");
        }
    }

    @Test
    void 参加者順の行列にホームとアウェイを区別し未入力を表示する() throws Exception {
        List<MatrixResponse.ParticipantSummary> participants = List.of(
                new MatrixResponse.ParticipantSummary(11L, 7L, "青空甲"),
                new MatrixResponse.ParticipantSummary(12L, 7L, "青空乙"),
                new MatrixResponse.ParticipantSummary(13L, 8L, "赤星組"),
                new MatrixResponse.ParticipantSummary(14L, 9L, "白雲組"));
        Map<String, MatrixResponse.MatrixCell> cells = Map.of(
                "11_12", new MatrixResponse.MatrixCell(1L, 0, 3, "AWAY_WIN"),
                "12_11", new MatrixResponse.MatrixCell(2L, 5, 1, "HOME_WIN"),
                "11_13", new MatrixResponse.MatrixCell(3L, null, null, "PENDING"),
                "12_13", new MatrixResponse.MatrixCell(4L, 2, null, "PENDING"),
                "13_12", new MatrixResponse.MatrixCell(5L, null, 4, "PENDING"));
        try (PDDocument doc = Loader.loadPDF(render(new MatrixResponse(participants, cells)))) {
            MatrixText text = new MatrixText();
            text.getText(doc);
            text.assertMatrix(List.of("青空甲", "青空乙", "赤星組", "白雲組"), List.of(
                    List.of("-", "0 - 3", "-", "-"),
                    List.of("5 - 1", "-", "-", "-"),
                    List.of("-", "-", "-", "-"),
                    List.of("-", "-", "-", "-")));
        }
    }

    /** 文字座標で見出しの列と行名の交点を特定し、逆方向や別セルへの誤配置も検出する。 */
    private static class MatrixText extends PDFTextStripper {
        private final List<TextPosition> glyphs = new ArrayList<>();

        MatrixText() throws IOException { setSortByPosition(true); }

        @Override
        protected void writeString(String text, List<TextPosition> positions) {
            glyphs.addAll(positions);
        }

        void assertMatrix(List<String> names, List<List<String>> expected) {
            List<Float> columns = new ArrayList<>();
            List<Float> rows = new ArrayList<>();
            for (String name : names) {
                List<TextPosition> starts = glyphs.stream().filter(g -> g.getUnicode().equals(name.substring(0, 1)))
                        .filter(g -> matches(g, name)).sorted(Comparator.comparing(TextPosition::getYDirAdj)).toList();
                assertThat(starts).as("列・行の見出し %s", name).hasSize(2);
                columns.add(starts.get(0).getXDirAdj());
                rows.add(starts.get(1).getYDirAdj());
            }
            assertThat(columns).isSorted();
            assertThat(rows).isSorted();
            for (int r = 0; r < rows.size(); r++) {
                for (int c = 0; c < columns.size(); c++) {
                    float left = c == 0 ? columns.get(0) - 25 : (columns.get(c - 1) + columns.get(c)) / 2;
                    float right = c == columns.size() - 1 ? columns.get(c) + 50 : (columns.get(c) + columns.get(c + 1)) / 2;
                    float y = rows.get(r);
                    String actual = glyphs.stream().filter(g -> Math.abs(g.getYDirAdj() - y) < 2)
                            .filter(g -> g.getXDirAdj() >= left && g.getXDirAdj() < right)
                            .sorted(Comparator.comparing(TextPosition::getXDirAdj))
                            .map(TextPosition::getUnicode).reduce("", String::concat).replaceAll("\\s+", "");
                    assertThat(actual).as("ホーム %s × アウェイ %s", names.get(r), names.get(c))
                            .isEqualTo(expected.get(r).get(c).replaceAll("\\s+", ""));
                }
            }
        }

        private boolean matches(TextPosition start, String name) {
            List<TextPosition> line = glyphs.stream().filter(g -> Math.abs(g.getYDirAdj() - start.getYDirAdj()) < 2)
                    .filter(g -> g.getXDirAdj() >= start.getXDirAdj())
                    .sorted(Comparator.comparing(TextPosition::getXDirAdj)).toList();
            return line.stream().limit(name.length()).map(TextPosition::getUnicode).reduce("", String::concat).equals(name);
        }
    }
}
