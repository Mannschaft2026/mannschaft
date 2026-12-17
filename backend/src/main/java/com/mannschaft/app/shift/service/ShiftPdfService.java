package com.mannschaft.app.shift.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.pdf.PdfGeneratorService;
import com.mannschaft.app.shift.ShiftErrorCode;
import com.mannschaft.app.shift.dto.ShiftScheduleResponse;
import com.mannschaft.app.shift.dto.ShiftSlotResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * シフト PDF 生成サービス（<b>トランザクション本体</b>）。
 * F03.5 §PDF出力 — チーム全体表 / 個人タイムラインの PDF を生成する。
 * Thymeleaf テンプレートから PdfGeneratorService 経由で PDF を作成する。
 *
 * <p><b>認可はここに無い（CMP-260923-0954 W6a）:</b> 認可（メンバーかつ非 SUPPORTER、越境の 404 隠蔽、
 * SYSTEM_ADMIN の扱い）は {@link ShiftPdfFacade} が行う。本クラスは {@code AccessControlService} に
 * 依存せず、Facade が判定した {@code privileged}（管理者側か）の真偽を受け取って、tx の中の最新の状態で
 * 公開状態（未公開の秘匿）を再判定する。スケジュール・枠の読み直しは認可を持たない
 * {@link ShiftScheduleService#getSchedule(Long, boolean)} / {@link ShiftSlotService#listSlots(Long, boolean)} を通す。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ShiftPdfService {

    /** 氏名を解決できない担当者（退会者・削除済み・存在しない ID）の共通ラベル。ID は出さない。 */
    static final String WITHDRAWN_USER_LABEL = "退会したユーザー";
    /** 値が無いセル（担当者 0 人・時刻欠損など）の表記。 */
    static final String EMPTY_LABEL = "—";
    /** ポジション未設定・参照欠損の枠の役割欄。 */
    static final String NO_POSITION_LABEL = "未設定";
    private static final String NEXT_DAY_SUFFIX = "（翌日）";
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm");

    /**
     * チーム全体表 PDF の 1 行（テンプレートへ渡す表示済みの値。テンプレート側に判定を持たせない）。
     *
     * @param slotDate 日付（ISO）
     * @param start    開始時刻（HH:mm）
     * @param end      終了時刻（HH:mm。翌日終了は「（翌日）」付き）
     * @param role     役割（ポジション名。未設定は「未設定」）
     * @param required 必要人数
     * @param members  割当メンバー（氏名を「, 」区切り。0 人は「—」）
     */
    public record TeamRow(String slotDate, String start, String end, String role, String required, String members) {
    }

    private final ShiftScheduleService scheduleService;
    private final ShiftSlotService shiftSlotService;
    private final PdfGeneratorService pdfGeneratorService;

    /**
     * チーム全体表 PDF の元データ（tx の中で読み直したスケジュールと枠）。
     *
     * <p>氏名・チーム名の解決は他ドメインのリポジトリに届くため、この tx 本体の中では行わない
     * （D-3T）。{@link ShiftPdfFacade} が tx の外で解決し、{@link #generateTeamPdf} へ渡す。</p>
     */
    public record TeamPdfSource(ShiftScheduleResponse schedule, List<ShiftSlotResponse> slots) {

        /** 解決対象のチーム ID（スケジュールの所属チーム。無ければ空）。 */
        public Set<Long> teamIds() {
            return schedule.getTeamId() == null ? Set.of() : Set.of(schedule.getTeamId());
        }

        /** 全枠の担当者 ID（重複なし・出現順）。 */
        public Set<Long> assignedUserIds() {
            Set<Long> ids = new LinkedHashSet<>();
            for (ShiftSlotResponse slot : slots) {
                if (slot.getAssignedUserIds() != null) {
                    ids.addAll(slot.getAssignedUserIds());
                }
            }
            return ids;
        }
    }

    /**
     * 一括解決済みの名前（{@code NameResolverService#resolveTeamNames} / {@code resolveUserFullNames} の結果）。
     * マップに無い ID は、チームは「—」、担当者は「退会したユーザー」として出力する。
     */
    public record TeamPdfNames(Map<Long, String> teamNames, Map<Long, String> userFullNames) {
    }

    /**
     * チーム全体表 PDF の元データを読む（tx の中でスケジュール・枠を読み直し、公開状態を再判定する）。
     *
     * @param scheduleId スケジュール ID
     * @param privileged 管理者の形（ADMIN・MANAGE_SHIFTS 付き DEPUTY_ADMIN・閲覧切替 ON の DEPUTY_ADMIN。ShiftPdfFacade が判定。
     *                   SYSTEM_ADMIN は特別扱いしない）なら true
     * @return 元データ
     */
    public TeamPdfSource loadTeamPdfSource(Long scheduleId, boolean privileged) {
        ShiftScheduleResponse schedule = scheduleService.getSchedule(scheduleId, privileged);
        checkPubliclyReleasable(schedule, privileged);
        List<ShiftSlotResponse> slots = shiftSlotService.listSlots(scheduleId, privileged);
        return new TeamPdfSource(schedule, slots);
    }

    /**
     * チーム全体表 PDF を生成する。氏名は一括解決済みの {@code names} から引く（外部公開用 displayName は使わない）。
     *
     * @param source      {@link #loadTeamPdfSource} の結果
     * @param names       一括解決済みの名前
     * @param requesterId リクエスターのユーザー ID（ログ用）
     * @return PDF の byte[]
     */
    public byte[] generateTeamPdf(TeamPdfSource source, TeamPdfNames names, Long requesterId) {
        ShiftScheduleResponse schedule = source.schedule();
        Map<String, Object> variables = new HashMap<>();
        variables.put("schedule", schedule);
        variables.put("teamName", resolveTeamName(schedule, names));
        variables.put("rows", source.slots().stream().map(slot -> toTeamRow(slot, names)).toList());
        variables.put("layout", "team");

        log.info("チーム全体表 PDF 生成開始: scheduleId={}, requesterId={}", schedule.getId(), requesterId);
        return pdfGeneratorService.generateFromTemplate("pdf/shift-team", variables);
    }

    private String resolveTeamName(ShiftScheduleResponse schedule, TeamPdfNames names) {
        String name = schedule.getTeamId() == null ? null : names.teamNames().get(schedule.getTeamId());
        return name == null || name.isBlank() ? EMPTY_LABEL : name;
    }

    private TeamRow toTeamRow(ShiftSlotResponse slot, TeamPdfNames names) {
        ShiftSlotResponse.ShiftSlotTimeDto time = slot.getTime();
        ShiftSlotResponse.ShiftSlotPositionDto position = slot.getPosition();
        String end = formatTime(time == null ? null : time.endTime());
        if (time != null && time.endsNextDay() && time.endTime() != null) {
            end = end + NEXT_DAY_SUFFIX;
        }
        String role = position == null || position.positionName() == null || position.positionName().isBlank()
                ? NO_POSITION_LABEL : position.positionName();
        String required = position == null || position.requiredCount() == null
                ? EMPTY_LABEL : String.valueOf(position.requiredCount());
        List<Long> assigned = slot.getAssignedUserIds() == null ? List.of() : slot.getAssignedUserIds();
        String members = assigned.isEmpty()
                ? EMPTY_LABEL
                : assigned.stream()
                        .map(id -> names.userFullNames().getOrDefault(id, WITHDRAWN_USER_LABEL))
                        .collect(java.util.stream.Collectors.joining(", "));
        return new TeamRow(
                time == null || time.slotDate() == null ? EMPTY_LABEL : time.slotDate().toString(),
                formatTime(time == null ? null : time.startTime()), end, role, required, members);
    }

    private static String formatTime(LocalTime time) {
        return time == null ? EMPTY_LABEL : time.format(TIME_FORMAT);
    }

    /**
     * 個人タイムライン PDF を生成する。
     *
     * @param scheduleId  スケジュール ID
     * @param requesterId リクエスターのユーザー ID（個人フィルタ用）
     * @param privileged  管理者側なら true
     * @return PDF の byte[]
     */
    public byte[] generatePersonalPdf(Long scheduleId, Long requesterId, boolean privileged) {
        ShiftScheduleResponse schedule = scheduleService.getSchedule(scheduleId, privileged);
        checkPubliclyReleasable(schedule, privileged);
        List<ShiftSlotResponse> slots = shiftSlotService.listSlots(scheduleId, privileged);

        // 個人の割り当てのみにフィルタ
        List<ShiftSlotResponse> mySlots = slots.stream()
                .filter(slot -> slot.getAssignedUserIds().contains(requesterId))
                .toList();

        Map<String, Object> variables = new HashMap<>();
        variables.put("schedule", schedule);
        variables.put("slots", mySlots);
        variables.put("userId", requesterId);
        variables.put("layout", "personal");

        log.info("個人タイムライン PDF 生成開始: scheduleId={}, requesterId={}", scheduleId, requesterId);
        return pdfGeneratorService.generateFromTemplate("pdf/shift-personal", variables);
    }

    /**
     * 非管理者に PDF を発行してよい状態か確認する（CMP-260826-2127 / AC-5）。
     *
     * <p>未公開（{@code DRAFT} / {@code ARCHIVED} かつ {@code publishedAt} が NULL）に加えて、
     * {@code COLLECTING} / {@code ADJUSTING} も 404 とする。割当を伏せたまま流すと
     * 「割当欄が全部空白のシフト表 PDF」という無意味な紙が出るためである
     *（{@code 04_security_operations.md} §6【v2.2】の既存宣言と整合させる）。</p>
     *
     * <p>本サービスはエンティティを持たず DTO しか受け取らない。DTO の {@code status} は
     * 部分的にしか組み立てられていない経路では {@code null} になりうるため、
     * <b>{@code null} は未公開扱い（fail-closed）</b>とする（判定は
     * {@link ShiftScheduleVisibilityPolicy#classifyByStatusName} に閉じる）。</p>
     *
     * @param schedule   対象シフト表
     * @param privileged 管理者側なら true（未公開でも発行できる）
     * @throws BusinessException 非管理者に対して未公開の場合（SHIFT_SCHEDULE_NOT_FOUND / 404）
     */
    private void checkPubliclyReleasable(ShiftScheduleResponse schedule, boolean privileged) {
        if (privileged) {
            return;
        }
        String statusName = schedule.getStatus() != null ? schedule.getStatus().status() : null;
        LocalDateTime publishedAt = schedule.getStatus() != null ? schedule.getStatus().publishedAt() : null;
        ShiftScheduleVisibilityPolicy.Visibility visibility =
                ShiftScheduleVisibilityPolicy.classifyByStatusName(statusName, publishedAt);
        if (visibility != ShiftScheduleVisibilityPolicy.Visibility.FULL) {
            throw new BusinessException(ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
        }
    }
}
