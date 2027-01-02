package com.mannschaft.app.survey.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.supportaccess.SupportAccessErrorCode;
import com.mannschaft.app.supportaccess.context.SupportAccessContextHolder;
import com.mannschaft.app.survey.ResultsWithheldReason;
import com.mannschaft.app.survey.SurveyErrorCode;
import com.mannschaft.app.survey.entity.SurveyEntity;
import com.mannschaft.app.survey.repository.SurveyResponseRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 「この利用者はこのアンケートの結果を閲覧できるか」の<b>唯一の判定点</b>。
 *
 * <p>結果取得 API が 403 を投げるか否か（{@link SurveyResultService} の結果閲覧ガード）と、
 * アンケート詳細応答が返す {@code viewerCanViewResults} は、必ず本クラスを経由する。
 * 判定点を 1 箇所に閉じ込めることで、<b>応答が「見られる」と言っているのに実際は 403</b>
 * （またはその逆）という食い違いを構造的に起こせなくする（Issue #2779）。</p>
 *
 * <p>判定の前に、サポート閲覧（F10.9）中の匿名アンケートを一律に不可とする
 * （{@link #isConcealedFromSupportAccess}。CMP-261228-0549）。</p>
 *
 * <p>それ以外の判定の中身は以下の 2 段だけであり、独自述語は一切書かない
 * （独自述語は情報漏洩源になるため、可視性の判断は F00 の
 * {@link ContentVisibilityChecker} 経由に統一するのがリポジトリの方針）:</p>
 * <ol>
 *   <li><b>作成者高速パス</b> — 作成者本人は結果公開設定に関わらず常に閲覧可。
 *       {@code SurveyVisibilityResolver} は CUSTOM の意味論を厳密に保つため
 *       この既存挙動を持たないので、ここで担う。</li>
 *   <li>それ以外は {@link ContentVisibilityChecker#canView} へ委譲。
 *       ADMIN+ ・結果閲覧者名簿・{@code ResultsVisibility} × status の合成は
 *       すべて {@code SurveyVisibilityResolver} が一元処理する。</li>
 * </ol>
 *
 * <p>権限があっても、匿名アンケートの結果は締切後かつ回答者
 * {@value #MIN_RESPONDENTS_FOR_DETAIL_EXPORT} 人以上になるまで伏せる（{@link #resultsWithheldReason}。
 * CMP-261231-0026）。回答内容を返す経路は、権限の判定に続けて必ずこれも確かめること。</p>
 *
 * <p>未認証（{@code userId == null}）・実体不在は fail-closed で {@code false} を返す。</p>
 *
 * <p><b>命名について</b>: 末尾の {@code AccessGuard} は飾りではない。
 * {@code AuthzControllerGuardArchTest} は Controller から深さ 2 までの呼び出しを辿って
 * 「認可シグナル」（{@code AccessControlService} / {@code ContentVisibilityChecker} /
 * {@code *AccessGuard} / {@code *AccessService} への呼び出し）を探す番人である。
 * 本クラスは結果閲覧の<b>認可判断そのもの</b>を担うため、番人が認可点として正しく認識できる
 * 名前を与えている（同パッケージの {@code SurveyAccessGuard} と同じ作法）。
 * 認可点でない名前にすると、{@code ContentVisibilityChecker} の呼び出しが深さ 3 に沈み、
 * 実際には守られている EP を番人が「認可シグナル無し」と誤検出する。</p>
 */
@Component
@RequiredArgsConstructor
public class SurveyResultAccessGuard {

    /** 回答の詳細を見せる最小の回答者数（ちょうどこの人数で見せる）。 */
    public static final int MIN_RESPONDENTS_FOR_DETAIL_EXPORT = 5;

    private final ContentVisibilityChecker contentVisibilityChecker;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final SurveyResponseRepository responseRepository;

    /**
     * 匿名アンケートの結果を伏せる理由を返す（CMP-261231-0026）。見せてよければ {@code null}。
     *
     * <p>1人答えるたびに結果と「回答済みの人」が同時に変わると誰の回答か推定できるため、立場による例外は無い。
     * 閲覧者の権限は見ないので、権限が無い者に理由を漏らさないよう権限の判定の後に呼ぶ。
     * 記名アンケートと締切前は問い合わせを発行しない。</p>
     */
    public ResultsWithheldReason resultsWithheldReason(SurveyEntity survey) {
        if (!Boolean.TRUE.equals(survey.getIsAnonymous()) || !survey.isPastClose()) {
            return withheldBeforeClose(survey);
        }
        return responseRepository.countDistinctUsersBySurveyId(survey.getId()) < MIN_RESPONDENTS_FOR_DETAIL_EXPORT
                ? ResultsWithheldReason.FEW_RESPONDENTS : null;
    }

    /**
     * {@link #resultsWithheldReason} のうち、問い合わせの要らない締切前の判定だけを行う。
     * 作成・複製した直後（必ず下書き＝締切前）の応答に使う。予約バッチからも呼ばれる作成処理が回答を読まないようにする。
     */
    public static ResultsWithheldReason withheldBeforeClose(SurveyEntity survey) {
        return Boolean.TRUE.equals(survey.getIsAnonymous()) && !survey.isPastClose()
                ? ResultsWithheldReason.BEFORE_CLOSE : null;
    }

    /** 匿名アンケートの結果を伏せる間は 403 で断る。権限の判定の後に呼ぶ。 */
    public void requireResultsDisclosed(SurveyEntity survey) {
        ResultsWithheldReason reason = resultsWithheldReason(survey);
        if (reason != null) {
            throw new BusinessException(switch (reason) {
                case BEFORE_CLOSE -> SurveyErrorCode.ANONYMOUS_RESULTS_BEFORE_CLOSE;
                case FEW_RESPONDENTS -> SurveyErrorCode.ANONYMOUS_RESULTS_FEW_RESPONDENTS;
            });
        }
    }

    /**
     * 結果を閲覧する<b>権限</b>があるかを判定する。匿名アンケートを伏せる条件は含まないので、
     * 回答内容を返す前に {@link #resultsWithheldReason} も確かめること。
     *
     * <p>可視性基盤の呼び出しは 1 回だけであり、作成者の場合はそれすら発行しない
     * （詳細取得に判定を載せても余分なクエリが増えないようにするため）。</p>
     *
     * @param survey 対象アンケート（{@code null} 可）
     * @param userId 閲覧者ユーザーID（{@code null} 可 = 未認証）
     * @return 閲覧できるなら {@code true}
     */
    public boolean canViewResults(SurveyEntity survey, Long userId) {
        if (survey == null || survey.getId() == null || userId == null) {
            return false;
        }
        if (isConcealedFromSupportAccess(survey)) {
            return false;
        }
        // 作成者の高速パスにも親チーム上限（F00 §20.4・AC-0159-16）を AND する（非公開チームの MEMBER 未満は不可）。
        if (survey.getCreatedBy() != null && survey.getCreatedBy().equals(userId)) {
            return !isBeyondTeamContentCap(survey, userId);
        }
        // 作成者以外: Resolver は user_roles の直接ロールだけで通すため、在籍を失い ADMIN ロールだけ残った利用者は
        // 在籍を含む上限判定で拒否する。例外は SYSTEM_ADMIN（§20.2 規則 6・既存挙動維持）だけ。
        if (isBeyondTeamContentCap(survey, userId)) {
            return false;
        }
        return contentVisibilityChecker.canView(ReferenceType.SURVEY, survey.getId(), userId);
    }

    /**
     * サポート閲覧（F10.9）中に、匿名アンケートの結果・回答者一覧・内訳を断る（403 SUPPORT_ACCESS_004）。
     * 公開範囲・立場・回答の有無で応答が分かれると本人が答えたかどうかが運営に分かるため、
     * ほかの認可判定より前に呼ぶ（CMP-261228-0549）。
     */
    public void requireNotConcealedFromSupportAccess(SurveyEntity survey) {
        if (isConcealedFromSupportAccess(survey)) {
            throw new BusinessException(SupportAccessErrorCode.OPERATION_FORBIDDEN);
        }
    }

    private static boolean isConcealedFromSupportAccess(SurveyEntity survey) {
        return SupportAccessContextHolder.isActive() && Boolean.TRUE.equals(survey.getIsAnonymous());
    }

    /**
     * 親チーム上限を越えるか（非公開チームで正式メンバー以上でない）。作成者・結果閲覧者・管理者の
     * 高速パスにも上限を AND するための照会（F00 §20.4・AC-0159-16。判定は{@link ScopeContentAccessGate#isBeyondTeamContentCap}）。
     * 結果取得・CSV・回答者一覧の各入口がこの 1 箇所を通る。
     */
    public boolean isBeyondTeamContentCap(SurveyEntity survey, Long userId) {
        // 追加した上限判定には一律に SYSTEM_ADMIN 例外（F00 §20.2 規則 6・既存挙動維持）。既存の作成者・管理権限の条件は変えない。
        return scopeContentAccessGate.isBeyondTeamContentCapUnlessSystemAdmin(
                userId, survey.getScopeId(), survey.getScopeType());
    }
}
