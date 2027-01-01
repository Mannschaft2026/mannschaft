package com.mannschaft.app.publicview.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.event.dto.EventPublicView;
import com.mannschaft.app.event.service.EventPublicViewService;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.publicview.dto.PublicEventResponse;
import com.mannschaft.app.publicview.dto.PublicScopeRef;
import com.mannschaft.app.publicview.error.PublicViewErrorCode;
import com.mannschaft.app.schedule.dto.SchedulePublicPeriod;
import com.mannschaft.app.schedule.service.SchedulePublicPeriodService;
import com.mannschaft.app.team.service.TeamService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * F19.1 Phase 7 公開イベントクエリサービス。
 *
 * <p>設計書: docs/features/F19.1_public_pages_identity_disclosure.md §6.2 Phase 7</p>
 *
 * <p>チームの {@code public_events_enabled} フラグ、
 * または組織の {@code public_events_enabled} フラグが {@code true} の場合のみ
 * 未ログインユーザーへのイベント一覧を返す。
 * フラグが {@code false}、またはチーム / 組織が PRIVATE / archived / 削除済 / 不在の場合は
 * {@link PublicViewErrorCode#PUBLIC_001}（404 へ正規化）を返す（IDOR 対策）。</p>
 *
 * <p><strong>クロスドメイン注意</strong>: 公開設定は team / organization、イベントは event、その日時は schedule が持つため、
 * それぞれの公開 Service へ ID で問い合わせる（Repository・Entity は触らない）。日時を公開してよいかの判定は schedule 側だけが持つ。
 * 複数ドメインの読み取りを並べるだけなので、このクラスではトランザクションを開始しない
 * （CLAUDE.md アーキテクチャ原則 §5。各ドメインの Service がそれぞれ自分の readOnly トランザクションで読む）。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PublicEventQueryService {

    private final TeamService teamService;
    private final OrganizationService organizationService;
    private final EventPublicViewService eventPublicViewService;
    private final SchedulePublicPeriodService schedulePublicPeriodService;

    // ────────────────────────────────────────────────────────────
    // チームスコープ
    // ────────────────────────────────────────────────────────────

    /**
     * チームの公開イベント一覧を取得する。
     *
     * <p>チームが PUBLIC かつ {@code public_events_enabled=true} の場合のみ返す。
     * そうでない場合は {@link PublicViewErrorCode#PUBLIC_001}（404）を投げる。</p>
     *
     * @param teamId   対象チーム ID
     * @param pageable ページネーション
     * @return 公開イベントのページ
     * @throws BusinessException チームが PUBLIC でないか public_events_enabled=false の場合
     */
    public Page<PublicEventResponse> getTeamEvents(Long teamId, Pageable pageable) {
        // PUBLIC かつ public_events_enabled=true を確認（PRIVATE / 不在 / フラグ無効は 404 で隠蔽）
        PublicScopeRef scopeRef = teamService.findNameIfPublicEventsEnabled(teamId)
                .map(name -> PublicScopeRef.ofTeam(teamId, name))
                .orElseThrow(() -> new BusinessException(PublicViewErrorCode.PUBLIC_001));
        return toResponses(eventPublicViewService.findByTeam(teamId, pageable), scopeRef,
                scheduleIds -> schedulePublicPeriodService.findTeamPeriods(teamId, scheduleIds));
    }

    // ────────────────────────────────────────────────────────────
    // 組織スコープ
    // ────────────────────────────────────────────────────────────

    /**
     * 組織の公開イベント一覧を取得する。
     *
     * <p>組織が PUBLIC かつ {@code public_events_enabled=true} の場合のみ返す。
     * そうでない場合は {@link PublicViewErrorCode#PUBLIC_001}（404）を投げる。</p>
     *
     * @param orgId    対象組織 ID
     * @param pageable ページネーション
     * @return 公開イベントのページ
     * @throws BusinessException 組織が PUBLIC でないか public_events_enabled=false の場合
     */
    public Page<PublicEventResponse> getOrganizationEvents(Long orgId, Pageable pageable) {
        // PUBLIC かつ public_events_enabled=true を確認（PRIVATE / 不在 / フラグ無効は 404 で隠蔽）
        PublicScopeRef scopeRef = organizationService.findNameIfPublicEventsEnabled(orgId)
                .map(name -> PublicScopeRef.ofOrganization(orgId, name))
                .orElseThrow(() -> new BusinessException(PublicViewErrorCode.PUBLIC_001));
        return toResponses(eventPublicViewService.findByOrganization(orgId, pageable), scopeRef,
                scheduleIds -> schedulePublicPeriodService.findOrganizationPeriods(orgId, scheduleIds));
    }

    // ────────────────────────────────────────────────────────────
    // 内部ヘルパ
    // ────────────────────────────────────────────────────────────

    /**
     * 1ページ分のイベントを応答へ変換する。予定の日時は1件ずつ引かず、ページ分をまとめて1回だけ照会する。
     */
    private static Page<PublicEventResponse> toResponses(
            Page<EventPublicView> events, PublicScopeRef scopeRef,
            Function<Collection<Long>, Map<Long, SchedulePublicPeriod>> periodLookup) {
        Map<Long, SchedulePublicPeriod> periods = periodLookup.apply(
                events.stream().map(EventPublicView::scheduleId).filter(Objects::nonNull).distinct().toList());
        return events.map(event -> toResponse(event, scopeRef,
                event.scheduleId() == null ? null : periods.get(event.scheduleId())));
    }

    /**
     * 応答へ変換する。summary は 200 文字でトリミングする（パフォーマンス）。
     *
     * @param period 公開してよい予定の日時。無い・公開できない場合は null（日時の3項目がすべて null になる）
     */
    private static PublicEventResponse toResponse(
            EventPublicView event, PublicScopeRef scopeRef, SchedulePublicPeriod period) {
        return new PublicEventResponse(
                event.eventId(),
                event.slug(),
                event.title(),
                event.subtitle(),
                truncate(event.summary(), 200),
                event.status(),
                period == null ? null : period.startAt(),
                period == null ? null : period.endAt(),
                period == null ? null : period.allDay(),
                event.venueName(),
                event.venueAddress(),
                event.maxCapacity(),
                event.registrationCount(),
                scopeRef,
                event.createdAt()
        );
    }

    /**
     * 文字列を指定の最大文字数でトリミングする。
     */
    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
