package com.mannschaft.app.gdpr.dto;

import com.mannschaft.app.moduleevent.api.ModuleEventResumeAuditPrivacyApi.ActorStateData;
import com.mannschaft.app.moduleevent.api.ModuleEventResumeAuditPrivacyApi.PersonalData;
import java.util.List;
import java.util.Map;

/**
 * GDPR データエクスポートで、<b>エクスポートのトランザクションに入る前に</b>他ドメインから取得しておく個人データ。
 *
 * <p>{@code DataExportService#processExportAsync} は gdpr ドメインのトランザクションで動く。そこから他ドメインの
 * Repository へ届くと、トランザクションがドメインをまたぐ（CLAUDE.md 原則5・D-3T）。新しく収集対象に加えるカテゴリは、
 * 呼び出し元（{@code GdprController}。トランザクションの外）が {@code PersonalDataPrefetcher} で、各ドメインの
 * 読み取りトランザクションで先に取得し、本レコードで渡す（{@link UserEmailInfo} と同じ設計）。</p>
 *
 * @param teamOrgMemberships {@code memberships} カテゴリ（F01.2.1 §15・AC-G127。team_org_memberships の
 *                           invited_by・responded_by として関わった加盟）。カテゴリが収集対象でなければ {@code null}
 * @param chatMessages 本人のチャット発言。収集対象でなければ {@code null}
 * @param auditLogs 本人が操作者の監査ログ。収集対象でなければ {@code null}
 * @param recruitmentNoShowWaivers 本人の募集欠席免除の事実と結果。収集対象でなければ {@code null}
 * @param moduleEventResumeAudits 本人の再開監査。{@code audit_logs} が対象でなければ {@code null}
 * @param moduleEventResumeActorStates 本人に紐づく再開理由の再生防止状態。{@code audit_logs} が対象でなければ {@code null}
 */
public record PrefetchedPersonalData(
        List<Map<String, Object>> teamOrgMemberships,
        List<Map<String, Object>> chatMessages,
        List<Map<String, Object>> auditLogs,
        List<Map<String, Object>> recruitmentNoShowWaivers,
        List<PersonalData> moduleEventResumeAudits,
        List<ActorStateData> moduleEventResumeActorStates) {

    /** 加盟だけを事前取得する既存の呼び出しとの互換用。 */
    public PrefetchedPersonalData(List<Map<String, Object>> teamOrgMemberships) {
        this(teamOrgMemberships, null, null, null, null, null);
    }

    /** 既存の3カテゴリだけを事前取得する呼び出しとの互換用。 */
    public PrefetchedPersonalData(List<Map<String, Object>> teamOrgMemberships,
                                  List<Map<String, Object>> chatMessages,
                                  List<Map<String, Object>> auditLogs) {
        this(teamOrgMemberships, chatMessages, auditLogs, null, null, null);
    }

    /** 従来の4カテゴリの呼び出しとの互換用。 */
    public PrefetchedPersonalData(List<Map<String, Object>> memberships, List<Map<String, Object>> chat,
                                  List<Map<String, Object>> audits, List<Map<String, Object>> waivers) {
        this(memberships, chat, audits, waivers, null, null);
    }

    /** 何も事前取得していない（事前取得の要るカテゴリは収集できない）。 */
    public static PrefetchedPersonalData none() {
        return new PrefetchedPersonalData(null, null, null, null, null, null);
    }
}
