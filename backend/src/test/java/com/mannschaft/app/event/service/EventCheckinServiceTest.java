package com.mannschaft.app.event.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.event.CheckinType;
import com.mannschaft.app.event.EventErrorCode;
import com.mannschaft.app.event.EventMapper;
import com.mannschaft.app.event.EventScopeType;
import com.mannschaft.app.event.EventStatus;
import com.mannschaft.app.event.RegistrationStatus;
import com.mannschaft.app.event.TicketStatus;
import com.mannschaft.app.event.dto.CheckinRequest;
import com.mannschaft.app.event.dto.CheckinResponse;
import com.mannschaft.app.event.dto.SelfCheckinRequest;
import com.mannschaft.app.event.entity.EventCheckinEntity;
import com.mannschaft.app.event.entity.EventEntity;
import com.mannschaft.app.event.entity.EventRegistrationEntity;
import com.mannschaft.app.event.entity.EventTicketEntity;
import com.mannschaft.app.event.event.EventCareNotificationTriggerEvent;
import com.mannschaft.app.event.repository.EventCheckinRepository;
import com.mannschaft.app.event.repository.EventRegistrationRepository;
import com.mannschaft.app.event.repository.EventRepository;
import com.mannschaft.app.event.repository.EventTicketRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.util.function.Supplier;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link EventCheckinService} の単体テスト。
 * QRスキャン・セルフチェックインを検証する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("EventCheckinService 単体テスト")
class EventCheckinServiceTest {

    @Mock
    private EventCheckinRepository checkinRepository;

    @Mock
    private EventTicketRepository ticketRepository;

    @Mock
    private EventRepository eventRepository;

    @Mock
    private EventRegistrationRepository registrationRepository;

    @Mock
    private EventTicketService ticketService;

    @Mock
    private EventMapper eventMapper;

    /**
     * F03.12 見守り通知の配送要求 publish 先（Issue #2990 L5）。
     *
     * <p>是正前は {@code CareEventNotificationService} を直接呼んでおり、その Service をモックして
     * いたため、通知が業務トランザクションに参加している事実（= 通知失敗でチケットの使用済み化と
     * チェックイン記録が巻き戻る）を本 UT は一切捕まえられなかった。実際の巻き戻り有無は
     * {@code EventCareNotificationTransactionIT}（実 DB）で測る。</p>
     */
    @Mock
    private ApplicationEventPublisher eventPublisher;

    @Mock
    private EventScopeAccessGuard eventScopeAccessGuard;

    @Mock
    private EventWriteFacade eventWrites;

    @Mock
    private EventWriteTransaction writeTransaction;

    @BeforeEach
    void executeWritesInline() {
        lenient().when(writeTransaction.execute(any(), any()))
                .thenAnswer(invocation -> invocation.<Supplier<?>>getArgument(1).get());
    }

    @InjectMocks
    private EventCheckinService eventCheckinService;

    // ========================================
    // テスト用定数・ヘルパー
    // ========================================

    private static final Long EVENT_ID = 1L;
    private static final ExpectedGeneration SCOPE =
            new ExpectedGeneration(ScopeLifecycleKind.TEAM, 10L, 0L, EventErrorCode.EVENT_NOT_FOUND);
    private static final Long TICKET_ID = 10L;
    private static final Long STAFF_USER_ID = 100L;
    private static final Long SELF_USER_ID = 200L;
    private static final Long REGISTRATION_ID = 5L;
    private static final String QR_TOKEN = "valid-qr-token";

    private EventTicketEntity createValidTicket() {
        return EventTicketEntity.builder()
                .registrationId(5L)
                .eventId(EVENT_ID)
                .ticketTypeId(3L)
                .qrToken(QR_TOKEN)
                .ticketNumber("EVT1-0001")
                .status(TicketStatus.VALID)
                .build();
    }

    private EventTicketEntity createUsedTicket() {
        return EventTicketEntity.builder()
                .registrationId(5L)
                .eventId(EVENT_ID)
                .ticketTypeId(3L)
                .qrToken(QR_TOKEN)
                .ticketNumber("EVT1-0001")
                .status(TicketStatus.USED)
                .build();
    }

    private EventCheckinEntity createCheckinEntity() {
        return EventCheckinEntity.builder()
                .eventId(EVENT_ID)
                .ticketId(TICKET_ID)
                .checkinType(CheckinType.STAFF_SCAN)
                .checkedInBy(STAFF_USER_ID)
                .build();
    }

    private CheckinResponse createCheckinResponse() {
        return new CheckinResponse(
                1L, EVENT_ID, TICKET_ID, "STAFF_SCAN", STAFF_USER_ID,
                LocalDateTime.now(), null, LocalDateTime.now()
        );
    }

    /**
     * EventCheckinEntity は @PrePersist で createdAt を設定するため、
     * save モック内で onCreate() をリフレクションで呼び出す。
     */
    private EventCheckinEntity invokeOnCreate(EventCheckinEntity entity) {
        try {
            Method onCreate = EventCheckinEntity.class.getDeclaredMethod("onCreate");
            onCreate.setAccessible(true);
            onCreate.invoke(entity);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return entity;
    }

    // ========================================
    // listCheckins
    // ========================================

    @Nested
    @DisplayName("listCheckins")
    class ListCheckins {

        @Test
        @DisplayName("チェックイン一覧取得_正常_ページ返却")
        void チェックイン一覧取得_正常_ページ返却() {
            // Given
            Pageable pageable = PageRequest.of(0, 10);
            EventCheckinEntity entity = createCheckinEntity();
            Page<EventCheckinEntity> page = new PageImpl<>(List.of(entity), pageable, 1);
            CheckinResponse response = createCheckinResponse();

            given(checkinRepository.findByEventIdOrderByCheckedInAtDesc(EVENT_ID, pageable))
                    .willReturn(page);
            given(eventMapper.toCheckinResponse(entity)).willReturn(response);

            // When
            Page<CheckinResponse> result = eventCheckinService.listCheckins(EVENT_ID, pageable);

            // Then
            assertThat(result.getContent()).hasSize(1);
        }
    }

    // ========================================
    // staffCheckin
    // ========================================

    @Nested
    @DisplayName("staffCheckin")
    class StaffCheckin {

        @Test
        @DisplayName("スタッフチェックイン_正常_レスポンス返却")
        void スタッフチェックイン_正常_レスポンス返却() {
            // Given
            CheckinRequest request = new CheckinRequest(QR_TOKEN, "備考");
            EventTicketEntity ticket = createValidTicket();
            EventEntity event = EventEntity.builder()
                    .scopeType(EventScopeType.TEAM).scopeId(10L).slug("ev")
                    .status(EventStatus.REGISTRATION_OPEN)
                    .visibility(com.mannschaft.app.event.entity.EventVisibility.MEMBERS_ONLY)
                    .isApprovalRequired(false).build();
            CheckinResponse response = createCheckinResponse();

            given(ticketService.findTicketByQrTokenOrThrow(QR_TOKEN)).willReturn(ticket);
            given(eventWrites.captureEvent(EVENT_ID)).willReturn(SCOPE);
            given(checkinRepository.existsByTicketId(any())).willReturn(false);
            given(ticketRepository.save(any(EventTicketEntity.class))).willReturn(ticket);
            given(checkinRepository.save(any(EventCheckinEntity.class))).willAnswer(inv -> {
                EventCheckinEntity saved = inv.getArgument(0);
                invokeOnCreate(saved);
                return saved;
            });
            given(eventRepository.findById(EVENT_ID)).willReturn(Optional.of(event));
            given(eventRepository.save(any(EventEntity.class))).willReturn(event);
            given(eventMapper.toCheckinResponse(any(EventCheckinEntity.class))).willReturn(response);

            // When
            CheckinResponse result = eventCheckinService.staffCheckin(STAFF_USER_ID, request);

            // Then
            assertThat(result.getCheckinType()).isEqualTo("STAFF_SCAN");
            verify(ticketRepository).save(any(EventTicketEntity.class));
            verify(checkinRepository).save(any(EventCheckinEntity.class));
        }

        @Test
        @DisplayName("スタッフチェックイン_正常_見守り通知トリガーをpublishする")
        void スタッフチェックイン_正常_見守り通知トリガーをpublishする() {
            // Given
            CheckinRequest request = new CheckinRequest(QR_TOKEN, "備考");
            EventTicketEntity ticket = createValidTicket();
            EventEntity event = EventEntity.builder()
                    .scopeType(EventScopeType.TEAM).scopeId(10L).slug("ev")
                    .status(EventStatus.REGISTRATION_OPEN)
                    .visibility(com.mannschaft.app.event.entity.EventVisibility.MEMBERS_ONLY)
                    .isApprovalRequired(false).build();
            EventRegistrationEntity registration = EventRegistrationEntity.builder()
                    .eventId(EVENT_ID).userId(SELF_USER_ID).ticketTypeId(3L)
                    .status(RegistrationStatus.APPROVED).quantity(1).build();

            given(ticketService.findTicketByQrTokenOrThrow(QR_TOKEN)).willReturn(ticket);
            given(eventWrites.captureEvent(EVENT_ID)).willReturn(SCOPE);
            given(registrationRepository.findById(REGISTRATION_ID)).willReturn(Optional.of(registration));
            given(checkinRepository.existsByTicketId(any())).willReturn(false);
            given(ticketRepository.save(any(EventTicketEntity.class))).willReturn(ticket);
            given(checkinRepository.save(any(EventCheckinEntity.class))).willAnswer(inv -> {
                EventCheckinEntity saved = inv.getArgument(0);
                invokeOnCreate(saved);
                return saved;
            });
            given(eventRepository.findById(EVENT_ID)).willReturn(Optional.of(event));
            given(eventRepository.save(any(EventEntity.class))).willReturn(event);
            given(eventMapper.toCheckinResponse(any(EventCheckinEntity.class)))
                    .willReturn(createCheckinResponse());

            // When
            eventCheckinService.staffCheckin(STAFF_USER_ID, request);

            // Then: eventId / Kind / 通知対象ユーザーIDまで検証する
            verifyCareCheckinTriggerPublished(SELF_USER_ID);
        }

        @Test
        @DisplayName("スタッフチェックイン_ゲスト参加(userId無し)_見守り通知トリガーをpublishしない")
        void スタッフチェックイン_ゲスト参加_見守り通知トリガーをpublishしない() {
            // Given
            CheckinRequest request = new CheckinRequest(QR_TOKEN, null);
            EventTicketEntity ticket = createValidTicket();
            EventEntity event = EventEntity.builder()
                    .scopeType(EventScopeType.TEAM).scopeId(10L).slug("ev")
                    .status(EventStatus.REGISTRATION_OPEN)
                    .visibility(com.mannschaft.app.event.entity.EventVisibility.MEMBERS_ONLY)
                    .isApprovalRequired(false).build();
            EventRegistrationEntity guestRegistration = EventRegistrationEntity.builder()
                    .eventId(EVENT_ID).guestName("ゲスト").guestEmail("guest@example.com").ticketTypeId(3L)
                    .status(RegistrationStatus.APPROVED).quantity(1).build();

            given(ticketService.findTicketByQrTokenOrThrow(QR_TOKEN)).willReturn(ticket);
            given(eventWrites.captureEvent(EVENT_ID)).willReturn(SCOPE);
            given(registrationRepository.findById(REGISTRATION_ID)).willReturn(Optional.of(guestRegistration));
            given(checkinRepository.existsByTicketId(any())).willReturn(false);
            given(ticketRepository.save(any(EventTicketEntity.class))).willReturn(ticket);
            given(checkinRepository.save(any(EventCheckinEntity.class))).willAnswer(inv -> {
                EventCheckinEntity saved = inv.getArgument(0);
                invokeOnCreate(saved);
                return saved;
            });
            given(eventRepository.findById(EVENT_ID)).willReturn(Optional.of(event));
            given(eventRepository.save(any(EventEntity.class))).willReturn(event);
            given(eventMapper.toCheckinResponse(any(EventCheckinEntity.class)))
                    .willReturn(createCheckinResponse());

            // When
            eventCheckinService.staffCheckin(STAFF_USER_ID, request);

            // Then: ケア対象者を特定できないため発火しない
            verify(eventPublisher, never())
                    .publishEvent(any(EventCareNotificationTriggerEvent.class));
        }

        @Test
        @DisplayName("スタッフチェックイン_チケット使用済み_例外スロー")
        void スタッフチェックイン_チケット使用済み_例外スロー() {
            // Given
            CheckinRequest request = new CheckinRequest(QR_TOKEN, null);
            EventTicketEntity ticket = createUsedTicket();

            given(ticketService.findTicketByQrTokenOrThrow(QR_TOKEN)).willReturn(ticket);
            given(eventWrites.captureEvent(EVENT_ID)).willReturn(SCOPE);

            // When & Then
            assertThatThrownBy(() -> eventCheckinService.staffCheckin(STAFF_USER_ID, request))
                    .isInstanceOf(BusinessException.class);
        }

        @Test
        @DisplayName("スタッフチェックイン_既にチェックイン済み_例外スロー")
        void スタッフチェックイン_既にチェックイン済み_例外スロー() {
            // Given
            CheckinRequest request = new CheckinRequest(QR_TOKEN, null);
            EventTicketEntity ticket = createValidTicket();

            given(ticketService.findTicketByQrTokenOrThrow(QR_TOKEN)).willReturn(ticket);
            given(eventWrites.captureEvent(EVENT_ID)).willReturn(SCOPE);
            given(checkinRepository.existsByTicketId(any())).willReturn(true);

            // When & Then
            assertThatThrownBy(() -> eventCheckinService.staffCheckin(STAFF_USER_ID, request))
                    .isInstanceOf(BusinessException.class);
        }
    }

    // ========================================
    // selfCheckin
    // ========================================

    @Nested
    @DisplayName("selfCheckin")
    class SelfCheckin {

        @Test
        @DisplayName("セルフチェックイン_正常_レスポンス返却")
        void セルフチェックイン_正常_レスポンス返却() {
            // Given
            SelfCheckinRequest request = new SelfCheckinRequest(QR_TOKEN);
            EventTicketEntity ticket = createValidTicket();
            EventEntity event = EventEntity.builder()
                    .scopeType(EventScopeType.TEAM).scopeId(10L).slug("ev")
                    .status(EventStatus.REGISTRATION_OPEN)
                    .visibility(com.mannschaft.app.event.entity.EventVisibility.MEMBERS_ONLY)
                    .isApprovalRequired(false).build();
            CheckinResponse response = new CheckinResponse(
                    2L, EVENT_ID, TICKET_ID, "SELF", null,
                    LocalDateTime.now(), null, LocalDateTime.now()
            );

            EventRegistrationEntity registration = EventRegistrationEntity.builder()
                    .eventId(EVENT_ID).userId(SELF_USER_ID).ticketTypeId(3L)
                    .status(RegistrationStatus.APPROVED).quantity(1).build();

            given(ticketService.findTicketByQrTokenOrThrow(QR_TOKEN)).willReturn(ticket);
            given(eventWrites.captureEvent(EVENT_ID)).willReturn(SCOPE);
            given(registrationRepository.findById(REGISTRATION_ID)).willReturn(Optional.of(registration));
            given(checkinRepository.existsByTicketId(any())).willReturn(false);
            given(ticketRepository.save(any(EventTicketEntity.class))).willReturn(ticket);
            given(checkinRepository.save(any(EventCheckinEntity.class))).willAnswer(inv -> {
                EventCheckinEntity saved = inv.getArgument(0);
                invokeOnCreate(saved);
                return saved;
            });
            given(eventRepository.findById(EVENT_ID)).willReturn(Optional.of(event));
            given(eventRepository.save(any(EventEntity.class))).willReturn(event);
            given(eventMapper.toCheckinResponse(any(EventCheckinEntity.class))).willReturn(response);

            // When
            CheckinResponse result = eventCheckinService.selfCheckin(SELF_USER_ID, request);

            // Then
            assertThat(result.getCheckinType()).isEqualTo("SELF");
            // eventId / Kind / 通知対象ユーザーIDまで検証する（publish 行を消せば赤くなる）
            verifyCareCheckinTriggerPublished(SELF_USER_ID);
        }

        @Test
        @DisplayName("セルフチェックイン_本人でない_例外スロー")
        void セルフチェックイン_本人でない_例外スロー() {
            // Given
            SelfCheckinRequest request = new SelfCheckinRequest(QR_TOKEN);
            EventTicketEntity ticket = createValidTicket();
            EventRegistrationEntity registration = EventRegistrationEntity.builder()
                    .eventId(EVENT_ID).userId(SELF_USER_ID).ticketTypeId(3L)
                    .status(RegistrationStatus.APPROVED).quantity(1).build();

            given(ticketService.findTicketByQrTokenOrThrow(QR_TOKEN)).willReturn(ticket);
            given(eventWrites.captureEvent(EVENT_ID)).willReturn(SCOPE);
            given(registrationRepository.findById(REGISTRATION_ID)).willReturn(Optional.of(registration));

            // When & Then: 実行者(999L)がチケットの本人(SELF_USER_ID)と異なる
            assertThatThrownBy(() -> eventCheckinService.selfCheckin(999L, request))
                    .isInstanceOf(BusinessException.class);
        }

        @Test
        @DisplayName("セルフチェックイン_ゲスト参加(userId無し)_例外スロー")
        void セルフチェックイン_ゲスト参加_例外スロー() {
            // Given
            SelfCheckinRequest request = new SelfCheckinRequest(QR_TOKEN);
            EventTicketEntity ticket = createValidTicket();
            EventRegistrationEntity guestRegistration = EventRegistrationEntity.builder()
                    .eventId(EVENT_ID).guestName("ゲスト").guestEmail("guest@example.com").ticketTypeId(3L)
                    .status(RegistrationStatus.APPROVED).quantity(1).build();

            given(ticketService.findTicketByQrTokenOrThrow(QR_TOKEN)).willReturn(ticket);
            given(eventWrites.captureEvent(EVENT_ID)).willReturn(SCOPE);
            given(registrationRepository.findById(REGISTRATION_ID)).willReturn(Optional.of(guestRegistration));

            // When & Then
            assertThatThrownBy(() -> eventCheckinService.selfCheckin(SELF_USER_ID, request))
                    .isInstanceOf(BusinessException.class);
        }
    }

    /**
     * F03.12 見守り通知トリガーが「業務TX内では publish されるだけ」であることを検証する（Issue #2990 L5）。
     *
     * <p>呼ばれたかどうかだけでは publish 行の消失を捕まえられないため、
     * イベントID・種別・通知対象ユーザーIDの中身まで突き合わせる。</p>
     *
     * @param expectedCareRecipientUserId 通知対象として載っているはずのユーザーID
     */
    private void verifyCareCheckinTriggerPublished(Long expectedCareRecipientUserId) {
        ArgumentCaptor<EventCareNotificationTriggerEvent> captor =
                ArgumentCaptor.forClass(EventCareNotificationTriggerEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        EventCareNotificationTriggerEvent published = captor.getValue();
        assertThat(published.eventId()).isEqualTo(EVENT_ID);
        assertThat(published.kind()).isEqualTo(EventCareNotificationTriggerEvent.Kind.CHECKIN);
        assertThat(published.careRecipientUserIds()).containsExactly(expectedCareRecipientUserId);
    }

    // ========================================
    // getCheckinCount
    // ========================================

    @Nested
    @DisplayName("getCheckinCount")
    class GetCheckinCount {

        @Test
        @DisplayName("チェックイン数取得_正常_カウント返却")
        void チェックイン数取得_正常_カウント返却() {
            // Given
            given(checkinRepository.countByEventId(EVENT_ID)).willReturn(5L);

            // When
            long result = eventCheckinService.getCheckinCount(EVENT_ID);

            // Then
            assertThat(result).isEqualTo(5L);
        }
    }
}
