package com.mannschaft.app.ticket.controller;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.pdf.PdfGeneratorService;
import com.mannschaft.app.ticket.repository.TicketBookRepository;
import com.mannschaft.app.ticket.repository.TicketProductRepository;
import com.mannschaft.app.ticket.service.TicketBookService;
import com.mannschaft.app.ticket.service.TicketContentAccessGate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 認可根治戦役 束A（Wave 0）: {@link MyTicketController} の {@code return 1L} スタブ除去検証。
 *
 * <p>従来 {@code getCurrentUserId()} が常に {@code 1L} を返すスタブだったため、認証済みの別ユーザーが
 * {@code GET /api/v1/teams/{teamId}/my-tickets} を叩くと <b>userId=1 のチケット</b>が返る BOLA だった。
 * スタブを撤去し {@code SecurityUtils.getCurrentUserId()}（SecurityContext の principal＝userId）へ
 * 置換することで、サービス層へ渡す userId がログイン主体の ID になることを担保する（AC-0-3）。</p>
 *
 * <p>{@code SecurityUtils.getCurrentUserId()} は {@code SecurityContextHolder}（スレッドローカル）から
 * principal を読むため、Spring コンテキスト無しの純ユニットで SecurityContext を差し込めば検証できる。</p>
 */
@DisplayName("束A: MyTicketController の userId は SecurityContext 由来（return 1L スタブ除去）")
class MyTicketControllerAuthzTest {

    private final TicketBookService bookService = mock(TicketBookService.class);
    private final TicketContentAccessGate contentGate = mock(TicketContentAccessGate.class);
    private final MyTicketController controller = new MyTicketController(
            bookService,
            mock(PdfGeneratorService.class),
            mock(NameResolverService.class),
            mock(TicketProductRepository.class),
            mock(TicketBookRepository.class),
            contentGate);

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private void loginAs(long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        String.valueOf(userId), "n/a",
                        AuthorityUtils.createAuthorityList("ROLE_MEMBER")));
    }

    @Test
    @DisplayName("AC-0-3: ログイン主体(userId=42)で叩くと service へ 42 が渡る（1L 固定でない）")
    void getMyTickets_passesAuthenticatedUserId_notHardcodedOne() {
        loginAs(42L);
        when(bookService.getMyTickets(eq(42L), eq(42L), isNull())).thenReturn(List.of());

        controller.getMyTickets(42L, null);

        // スタブ時代は常に 1L が渡っていた。除去後は SecurityContext の 42 が渡ること。
        verify(bookService).getMyTickets(eq(42L), eq(42L), isNull());
    }

    @Test
    @DisplayName("CMP-261124-0159: 親チーム上限を越える閲覧者のマイチケット一覧は、service を引かず空（部外者と同一応答）")
    void getMyTickets_beyondContentCap_returnsEmptyWithoutQuery() {
        loginAs(42L);
        when(contentGate.isBeyondContentCap(7L, 42L)).thenReturn(true);

        var response = controller.getMyTickets(7L, null);

        assertThat(response.getBody().getData()).isEmpty();
        verify(bookService, never()).getMyTickets(any(), any(), any());
    }

    @Test
    @DisplayName("CMP-261124-0159: 親チーム上限を越える閲覧者のウィジェットは、service を引かず 0 件")
    void getWidget_beyondContentCap_returnsZeroWithoutQuery() {
        loginAs(42L);
        when(contentGate.isBeyondContentCap(7L, 42L)).thenReturn(true);

        var response = controller.getWidget(7L);

        assertThat(response.getBody().getData().getTickets()).isEmpty();
        verify(bookService, never()).getWidget(any(), any());
    }
}
