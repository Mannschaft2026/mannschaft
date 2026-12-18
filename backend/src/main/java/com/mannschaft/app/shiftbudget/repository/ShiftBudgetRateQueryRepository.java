package com.mannschaft.app.shiftbudget.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * F08.7 シフト予算逆算 API 専用の時給集計リポジトリ。
 *
 * <p>F03.5 の {@code ShiftHourlyRateRepository} とは責務分離している（設計書 §3 / 家老案）。
 * F03.5 は CRUD・履歴取得を、本リポジトリは「予算計算用の集計（チーム平均・ポジション平均）」を担当する。</p>
 *
 * <p><strong>スキーマ翻訳の注意 (Phase 9-α 暫定):</strong></p>
 * <ul>
 *   <li>設計書 §4.1 v1.2 確定 SQL は {@code team_members} テーブル + {@code position_id} 参照を前提としているが、
 *       本リポジトリの実 DB スキーマには両者が未導入。Phase 9-β で {@code team_members} を新設し
 *       Phase 9-γ で {@code position_id} を追加する計画。</li>
 *   <li>Phase 9-α 暫定実装として、以下で「アクティブメンバー」を等価判定する:
 *       <ul>
 *         <li><b>チーム所属</b>: {@code user_roles.team_id = :teamId} (設計書の team_members.team_id 相当)</li>
 *         <li><b>退職判定</b>: {@code users.deleted_at IS NULL AND users.status = 'ACTIVE'}
 *             (設計書の team_members.left_at IS NULL 相当)</li>
 *         <li><b>時給有効性</b>: 適用開始日が今日以前の最新時給を採用 (shift_hourly_rates.deleted_at は未導入のため省略)</li>
 *       </ul>
 *   </li>
 *   <li>POSITION_AVG モードは、ポジション別メンバー区分が現スキーマで表現できないため、
 *       Phase 9-α 時点では「指定 position_id の {@code shift_positions} 行が存在することのみ検証」し、
 *       時給平均はチーム全体の MEMBER_AVG にフォールバックする (TODO Phase 9-γ 真の実装)。</li>
 * </ul>
 */
@Repository
public interface ShiftBudgetRateQueryRepository
        extends JpaRepository<com.mannschaft.app.shift.entity.ShiftHourlyRateEntity, Long> {

    /**
     * 指定チームの「アクティブメンバー」現行平均時給を返す。
     *
     * <p>計算ロジック:</p>
     * <ol>
     *   <li>memberships.scope_type='TEAM' AND scope_id=:teamId AND left_at IS NULL でアクティブメンバーを絞る (F00.5 Phase 6)</li>
     *   <li>各ユーザーの最新有効時給 (effective_from <= :today で最大の effective_from) を抽出</li>
     *   <li>その時給の AVG と COUNT を返す</li>
     * </ol>
     *
     * @param teamId チームID
     * @param today  基準日 (通常 {@link java.time.LocalDate#now()})
     * @return 平均時給と対象人数。対象 0 人時は avgRate=null / memberCount=0 を保証
     */
    @Query(value =
            "SELECT COALESCE(AVG(rate.hourly_rate), NULL) AS avg_rate, " +
            "       COUNT(rate.user_id)                  AS member_count " +
            "FROM ( " +
            "    SELECT h1.user_id, h1.hourly_rate " +
            "    FROM shift_hourly_rates h1 " +
            "    INNER JOIN ( " +
            "        SELECT user_id, MAX(effective_from) AS max_from " +
            "        FROM shift_hourly_rates " +
            "        WHERE team_id = :teamId AND effective_from <= :today " +
            "        GROUP BY user_id " +
            "    ) latest ON latest.user_id = h1.user_id AND latest.max_from = h1.effective_from " +
            "    WHERE h1.team_id = :teamId " +
            ") rate " +
            "JOIN memberships m ON m.user_id = rate.user_id " +
            "WHERE m.scope_type = 'TEAM' AND m.scope_id = :teamId AND m.left_at IS NULL",
            nativeQuery = true)
    List<Object[]> findTeamAverageRate(@Param("teamId") Long teamId, @Param("today") LocalDate today);

    /**
     * 指定 position_id が指定チームに紐付いて存在するかを返す。
     *
     * <p>POSITION_AVG モードのバリデーション用。</p>
     */
    @Query(value =
            "SELECT COUNT(*) FROM shift_positions sp " +
            "WHERE sp.id = :positionId AND sp.team_id = :teamId",
            nativeQuery = true)
    long countPositionInTeam(@Param("positionId") Long positionId, @Param("teamId") Long teamId);

    /**
     * 指定チームが存在し、指定組織に所属していることを返す。
     *
     * <p>多テナント分離: {@code team_org_memberships} ACTIVE 行で組織所属を厳密検証する。
     * 設計書 §9.5 「team_id の組織所属を必ず検証」に対応。</p>
     */
    @Query(value =
            "SELECT COUNT(*) FROM teams t " +
            "INNER JOIN team_org_memberships tom ON tom.team_id = t.id " +
            "WHERE t.id = :teamId " +
            "  AND t.deleted_at IS NULL " +
            "  AND tom.organization_id = :organizationId " +
            "  AND tom.status = 'ACTIVE'",
            nativeQuery = true)
    long countTeamInOrganization(@Param("teamId") Long teamId,
                                 @Param("organizationId") Long organizationId);

    /**
     * 指定チームの {@code teams} 行を排他ロック（{@code SELECT ... FOR UPDATE}、JPA でいう
     * {@code PESSIMISTIC_WRITE}）して、存在を返す。
     *
     * <p>F01.2.1 AC-N15: 期間の重なるシフト予算割当の重複確認と INSERT を、同じチームへの作成同士で
     * 直列化するためのロック。チームは複数の組織に加盟しうるため、組織単位のロックでは別々の組織が
     * 並行に作る競合を防げない。両者が共通して触れるチーム行をロックする。
     * 呼び出しは書き込みトランザクションの<b>先頭</b>で行うこと。</p>
     *
     * <p>対象組織への ACTIVE 加盟を条件に含める。加盟していない組織のリクエストが、無関係なチームの
     * 行ロックを取って他組織の作成を待たせる（ロックの空打ち）ことを防ぐ。条件を満たさなければ空。</p>
     *
     * <p>{@code teams} は team ドメインのテーブルだが、ロックのためだけに読む（書き込みはしない）。
     * 同リポジトリの他クエリと同じく read-only 参照の前例に倣い、Entity へは依存しない。</p>
     */
    @Query(value =
            "SELECT t.id FROM teams t WHERE t.id = :teamId AND t.deleted_at IS NULL "
                    + "AND EXISTS (SELECT 1 FROM team_org_memberships tom "
                    + "            WHERE tom.team_id = t.id AND tom.organization_id = :organizationId "
                    + "              AND tom.status = 'ACTIVE') "
                    + "FOR UPDATE",
            nativeQuery = true)
    Optional<Long> lockTeamForUpdate(@Param("teamId") Long teamId,
                                     @Param("organizationId") Long organizationId);

    /**
     * 指定チームの slug を返す（CMP-260910-1555）。
     *
     * <p>時給未設定警告の通知から「チーム設定 &gt; 時給設定」画面へ遷移させるための
     * アクション URL 組み立てに使う。FE のルートは URL 識別子として slug 一本化されており
     * 数値 ID では到達できないため、ここで解決する。</p>
     *
     * @param teamId チームID
     * @return slug（チームが存在しない / 論理削除済なら空）
     */
    @Query(value =
            "SELECT t.slug FROM teams t " +
            "WHERE t.id = :teamId AND t.deleted_at IS NULL",
            nativeQuery = true)
    Optional<String> findTeamSlugByTeamId(@Param("teamId") Long teamId);

    // ====================================================================
    // CMP-260909-2152 月次締め後訂正: 勤務枠・時給の読取（他ドメインの表を read-only で参照する。上の teams と同じ前例）
    // ====================================================================

    /** 勤務枠の勤務月（yyyy-MM）。論理削除済みの枠は空。再公開時に「締め済みの月か」を判定する。 */
    @Query(value = "SELECT DATE_FORMAT(sl.slot_date, '%Y-%m') FROM shift_slots sl "
            + "WHERE sl.id = :slotId AND sl.deleted_at IS NULL", nativeQuery = true)
    Optional<String> findSlotMonth(@Param("slotId") Long slotId);

    /**
     * 勤務枠×人の計上を排他する直列化点（CMP-260909-2152 Codex r3 P1-C）: 勤務枠の行を FOR UPDATE で取る。
     * 公開・再公開の予定記録（記録 TX）と、budget の締め後追加・取消の取消（訂正 TX）の両方が、自分の検査より前に
     * この行を取る（新しい表は作らない）。行ロックを取るだけで書き込まない（上の teams と同じく他ドメインの表を参照する前例）。
     */
    @Query(value = "SELECT id FROM shift_slots WHERE id = :slotId FOR UPDATE", nativeQuery = true)
    List<Long> lockSlotForCounting(@Param("slotId") Long slotId);

    /** 勤務枠の持ち主（[チームID, シフトID, 勤務日(yyyy-MM-dd)]）。論理削除済みの枠・シフトは空。 */
    @Query(value = "SELECT sch.team_id, sl.schedule_id, DATE_FORMAT(sl.slot_date, '%Y-%m-%d') FROM shift_slots sl "
            + "INNER JOIN shift_schedules sch ON sch.id = sl.schedule_id "
            + "WHERE sl.id = :slotId AND sl.deleted_at IS NULL AND sch.deleted_at IS NULL", nativeQuery = true)
    List<Object[]> findSlotOwner(@Param("slotId") Long slotId);

    /**
     * チームの公開済みシフトの勤務枠のうち、期間内で担当者が割り当たっているもの。
     * 戻り値は [枠ID, シフトID, 勤務日(yyyy-MM-dd), 開始(HH:mm:ss), 終了(HH:mm:ss), 担当者ID の JSON 配列]。
     */
    @Query(value = "SELECT sl.id, sl.schedule_id, DATE_FORMAT(sl.slot_date, '%Y-%m-%d'), "
            + "TIME_FORMAT(sl.start_time, '%H:%i:%s'), TIME_FORMAT(sl.end_time, '%H:%i:%s'), "
            + "CAST(sl.assigned_user_ids AS CHAR) "
            + "FROM shift_slots sl INNER JOIN shift_schedules sch ON sch.id = sl.schedule_id "
            + "WHERE sch.team_id = :teamId AND sch.status = 'PUBLISHED' "
            + "  AND sl.deleted_at IS NULL AND sch.deleted_at IS NULL "
            + "  AND sl.slot_date BETWEEN :fromDate AND :toDate AND sl.assigned_user_ids IS NOT NULL "
            + "ORDER BY sl.slot_date, sl.start_time, sl.id", nativeQuery = true)
    List<Object[]> findPublishedSlotsOfTeam(@Param("teamId") Long teamId, @Param("fromDate") LocalDate fromDate,
                                            @Param("toDate") LocalDate toDate);

    /**
     * 組織全体の割当（組織 {@code :organizationId}）が、勤務枠 {@code sl}（スケジュール {@code s}）を計上先とするかの条件
     * （CMP-260909-2152 Codex r3 P2-D）。公開の計上先の解決（{@code ShiftBudgetConsumptionRecordListener#resolveAllocationForSlot}）
     * と同じ規則を<b>勤務日ごとに</b>適用する: その勤務日を含むチーム個別の生存割当（チームが ACTIVE 加盟する組織のもの）が
     * あればそちらが計上先、無ければ組織全体の割当を持つ ACTIVE 加盟組織がこの組織ただ1つのときだけこの組織が計上先。
     * 未計上一覧（{@link #findPublishedSlotsForOrganization}）と締め後追加の枠の検証（{@link #countOrgWideSlot}）が
     * 同じ条件を使い、一覧に出た勤務は追加でき、出ない勤務は追加できない。
     */
    String ORG_WIDE_OWNS_SLOT = " NOT EXISTS (SELECT 1 FROM shift_budget_allocations ta "
            + "     INNER JOIN team_org_memberships ttom ON ttom.team_id = ta.team_id "
            + "       AND ttom.organization_id = ta.organization_id AND ttom.status = 'ACTIVE' "
            + "     WHERE ta.team_id = s.team_id AND ta.deleted_at IS NULL "
            + "       AND ta.period_start <= sl.slot_date AND ta.period_end >= sl.slot_date) "
            + "AND NOT EXISTS (SELECT 1 FROM shift_budget_allocations oa "
            + "     INNER JOIN team_org_memberships otom ON otom.organization_id = oa.organization_id "
            + "       AND otom.team_id = s.team_id AND otom.status = 'ACTIVE' "
            + "     WHERE oa.team_id IS NULL AND oa.organization_id <> :organizationId AND oa.deleted_at IS NULL "
            + "       AND oa.period_start <= sl.slot_date AND oa.period_end >= sl.slot_date) ";

    /**
     * 勤務枠が組織全体の割当（組織 {@code :organizationId}）の計上先か（1 なら計上先、0 なら違う）。勤務枠のチームが組織に
     * ACTIVE 加盟し、{@link #ORG_WIDE_OWNS_SLOT} を満たすこと。論理削除済みの枠・シフトは 0。
     */
    @Query(value = "SELECT COUNT(*) FROM shift_slots sl INNER JOIN shift_schedules s ON s.id = sl.schedule_id "
            + "WHERE sl.id = :slotId AND sl.deleted_at IS NULL AND s.deleted_at IS NULL "
            + "AND s.team_id IN (SELECT tom.team_id FROM team_org_memberships tom "
            + "     WHERE tom.organization_id = :organizationId AND tom.status = 'ACTIVE') "
            + "AND" + ORG_WIDE_OWNS_SLOT, nativeQuery = true)
    long countOrgWideSlot(@Param("organizationId") Long organizationId, @Param("slotId") Long slotId);

    /** チーム内の指定ユーザーの時給履歴。戻り値は [ユーザーID, 時給, 適用開始日(yyyy-MM-dd)]。 */
    @Query(value = "SELECT r.user_id, r.hourly_rate, DATE_FORMAT(r.effective_from, '%Y-%m-%d') "
            + "FROM shift_hourly_rates r WHERE r.team_id = :teamId AND r.user_id IN (:userIds) "
            + "ORDER BY r.user_id, r.effective_from", nativeQuery = true)
    List<Object[]> findRatesOfUsers(@Param("teamId") Long teamId,
                                    @Param("userIds") java.util.Collection<Long> userIds);

    /**
     * 指定チームの平均時給（POSITION_AVG フォールバック用）。
     *
     * <p>Phase 9-α 暫定: 真のポジション別集計が未実装のため、
     * 同一の MEMBER_AVG クエリを別名でラップして提供する。</p>
     *
     * @see #findTeamAverageRate(Long, LocalDate)
     */
    default BigDecimal averageRateForPositionFallback(Long teamId, LocalDate today) {
        List<Object[]> rows = findTeamAverageRate(teamId, today);
        if (rows.isEmpty() || rows.get(0)[0] == null) {
            return null;
        }
        return new BigDecimal(rows.get(0)[0].toString());
    }

    // ───────────────────────── CMP-260909-2152 公開状態の正本・勤務枠の現在値（read-only ネイティブ） ─────────────────────────

    // 公開状態の正本（スケジュール行）は、記録・取消の TX の最初に ShiftBudgetPublicationPort#lockPublication で
    // FOR UPDATE して読む（CMP-261021-0718 とのロック順統一。旧 lockScheduleStatusForShare は廃止）。

    /**
     * 勤務枠の現在日付（Prepare の勤務枠日付追従。列は {@code id, slot_date}）。
     *
     * <p>論理削除済み（{@code shift_slots.deleted_at IS NOT NULL}）の勤務枠は返さない。ネイティブ SQL には
     * {@code @SQLRestriction} が効かないため明示する。削除済みの勤務枠は「枠なし」と同じに扱われ、Prepare の締め対象から
     * 外れて整合バッチの取消に回り、記録のやり直しは計上先を解決せずに終わる。</p>
     */
    @Query(value = "SELECT sl.id, sl.slot_date FROM shift_slots sl WHERE sl.id IN (:slotIds) AND sl.deleted_at IS NULL",
            nativeQuery = true)
    List<Object[]> findSlotDates(@Param("slotIds") java.util.Collection<Long> slotIds);

/**
     * 勤務枠の現在の勤務日・開始・終了時刻（列は {@code slot_date, start_time, end_time}）。論理削除済みの枠は返さない。
     *
     * <p>CMP-260909-2152 Codex 検分 P2: 記録のやり直しでは勤務日だけでなく時刻も読み直し、勤務時間を再計算する
     * （勤務日と時刻が同時に変わったとき、最初に読んだ枠の時間を新しい勤務日の時給に掛けない）。</p>
     */
    @Query(value = "SELECT sl.slot_date, sl.start_time, sl.end_time FROM shift_slots sl "
            + "WHERE sl.id = :slotId AND sl.deleted_at IS NULL", nativeQuery = true)
    List<Object[]> findSlotScheduleRows(@Param("slotId") Long slotId);

    /** 勤務枠の現在の勤務日・時刻を1件読む（記録時の照合と計上先の解決のやり直し用）。枠が無い・論理削除済みなら空。 */
    default Optional<SlotSchedule> findSlotSchedule(Long slotId) {
        List<Object[]> rows = findSlotScheduleRows(slotId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Object[] r = rows.get(0);
        return Optional.of(new SlotSchedule(toLocalDate(r[0]), toLocalTime(r[1]), toLocalTime(r[2])));
    }

    /** 勤務枠の現在の勤務日と開始・終了時刻。 */
    record SlotSchedule(LocalDate slotDate, java.time.LocalTime startTime, java.time.LocalTime endTime) {
    }

    private static LocalDate toLocalDate(Object v) {
        if (v instanceof LocalDate d) {
            return d;
        }
        if (v instanceof java.sql.Date d) {
            return d.toLocalDate();
        }
        return LocalDate.parse(String.valueOf(v));
    }

    private static java.time.LocalTime toLocalTime(Object v) {
        if (v instanceof java.time.LocalTime t) {
            return t;
        }
        if (v instanceof java.sql.Time t) {
            return t.toLocalTime();
        }
        return java.time.LocalTime.parse(String.valueOf(v));
    }

    /**
     * シフトの現在の勤務枠と担当（整合取消の「現在の有効な (slot, user) 集合」。列は {@code id, assigned_user_ids}）。
     *
     * <p>論理削除済みの勤務枠は除く。{@code ShiftSlotService.deleteSlot} は担当者 JSON を残したまま
     * {@code deleted_at} を設定するため、除かないと削除済みの担当を有効と判定し PLANNED を取り消さない。</p>
     */
    @Query(value = "SELECT sl.id, sl.assigned_user_ids FROM shift_slots sl WHERE sl.schedule_id = :scheduleId "
            + "AND sl.deleted_at IS NULL", nativeQuery = true)
    List<Object[]> findSlotAssignments(@Param("scheduleId") Long scheduleId);

    /**
     * シフトのすべての勤務枠 ID（論理削除済みを含む）。公開失効・担当外の整合取消が、締め後訂正の状態（取り消し済みの
     * 原明細・締め後追加）を勤務枠でまとめ引きするために使う（CMP-260909-2152 Codex r10 P2）。
     */
    @Query(value = "SELECT sl.id FROM shift_slots sl WHERE sl.schedule_id = :scheduleId", nativeQuery = true)
    List<Number> findAllSlotIdsBySchedule(@Param("scheduleId") Long scheduleId);

    /**
     * シフトの属するチームと公開状態（再実行がイベントを組み立てるため。列は {@code team_id, status, deleted, publication_generation}）。
     * 公開世代は再実行の記録・取消を現在の公開に対応付けるために読む（CMP-261021-0718）。
     */
    @Query(value = "SELECT s.team_id, s.status, (s.deleted_at IS NOT NULL), s.publication_generation FROM shift_schedules s "
            + "WHERE s.id = :scheduleId",
            nativeQuery = true)
    List<Object[]> findScheduleBasics(@Param("scheduleId") Long scheduleId);

    /**
     * 未計上候補の元になる勤務枠（チーム個別の割当用。公開済み・未削除のスケジュールの、未削除の枠。列は
     * {@code slot_id, slot_date, assigned_user_ids, schedule_id, start_time, end_time, team_id}）。
     *
     * <p>チームが割当の組織に<b>現在 ACTIVE で加盟</b>していることを必須にする（CMP-260909-2152 r13 P1）。離脱・除名の後も
     * 過去の割当が残るが、それをチームの現在の勤務枠・担当ユーザー ID へのアクセス権にしない（割当と締めの履歴は残る）。</p>
     */
    @Query(value = "SELECT sl.id, sl.slot_date, sl.assigned_user_ids, sl.schedule_id, sl.start_time, sl.end_time, "
            + "s.team_id FROM shift_slots sl "
            + "JOIN shift_schedules s ON s.id = sl.schedule_id "
            + "WHERE s.status = 'PUBLISHED' AND s.deleted_at IS NULL AND sl.deleted_at IS NULL AND s.team_id = :teamId "
            + "AND EXISTS (SELECT 1 FROM team_org_memberships tom WHERE tom.team_id = :teamId "
            + "     AND tom.organization_id = :organizationId AND tom.status = 'ACTIVE') "
            + "AND sl.slot_date BETWEEN :from AND :to ORDER BY sl.slot_date, sl.id", nativeQuery = true)
    List<Object[]> findPublishedSlotsForTeam(@Param("organizationId") Long organizationId, @Param("teamId") Long teamId,
                                             @Param("from") LocalDate from, @Param("to") LocalDate to);

    /**
     * 未計上候補の元になる勤務枠（組織全体の割当用。組織に ACTIVE 加盟するチームの公開済み・未削除のスケジュールの、未削除の枠のうち、
     * 勤務日ごとの計上先がこの組織全体の割当になるもの＝{@link #ORG_WIDE_OWNS_SLOT}）。
     * 列は {@code slot_id, slot_date, assigned_user_ids, schedule_id, start_time, end_time, team_id}。
     */
    @Query(value = "SELECT sl.id, sl.slot_date, sl.assigned_user_ids, sl.schedule_id, sl.start_time, sl.end_time, "
            + "s.team_id FROM shift_slots sl "
            + "JOIN shift_schedules s ON s.id = sl.schedule_id "
            + "WHERE s.status = 'PUBLISHED' AND s.deleted_at IS NULL AND sl.deleted_at IS NULL AND s.team_id IN ("
            + "     SELECT tom.team_id FROM team_org_memberships tom WHERE tom.organization_id = :organizationId "
            + "     AND tom.status = 'ACTIVE') "
            + "AND sl.slot_date BETWEEN :from AND :to AND" + ORG_WIDE_OWNS_SLOT
            + "ORDER BY sl.slot_date, sl.id", nativeQuery = true)
    List<Object[]> findPublishedSlotsForOrganization(@Param("organizationId") Long organizationId,
                                                     @Param("from") LocalDate from, @Param("to") LocalDate to);

    /**
     * 未計上候補の初期値に使う時給履歴（CMP-260909-2152 AC21）。チーム×ユーザーの組をまとめ引きする
     * （チーム数・ユーザー数に依らず1クエリ）。列は {@code team_id, user_id, hourly_rate, effective_from}、
     * チーム・ユーザー・適用開始日の昇順。
     */
    @Query(value = "SELECT r.team_id, r.user_id, r.hourly_rate, r.effective_from FROM shift_hourly_rates r "
            + "WHERE r.team_id IN (:teamIds) AND r.user_id IN (:userIds) "
            + "ORDER BY r.team_id, r.user_id, r.effective_from", nativeQuery = true)
    List<Object[]> findRatesOfTeamsAndUsers(@Param("teamIds") java.util.Collection<Long> teamIds,
                                            @Param("userIds") java.util.Collection<Long> userIds);
}
