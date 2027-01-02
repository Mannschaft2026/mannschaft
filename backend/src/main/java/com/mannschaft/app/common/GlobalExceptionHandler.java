package com.mannschaft.app.common;

import com.mannschaft.app.billing.FeatureNotEntitledException;
import com.mannschaft.app.billing.api.BillingConflictException;
import com.mannschaft.app.billing.api.BillingIdempotencyProcessingException;
import com.mannschaft.app.billing.api.dto.BillingConflictErrorResponse;
import com.mannschaft.app.billing.api.dto.FeatureNotEntitledErrorResponse;
import com.mannschaft.app.common.duplicatename.DuplicateNameConfirmationErrorResponse;
import com.mannschaft.app.common.duplicatename.DuplicateNameConfirmationRequiredException;
import com.mannschaft.app.common.i18n.ErrorMessageResolver;
import com.mannschaft.app.errorreport.ErrorReportSeverity;
import com.mannschaft.app.errorreport.service.ErrorReportNotifier;
import com.mannschaft.app.errorreport.service.ErrorReportService;
import com.mannschaft.app.recruitment.RecruitmentPenaltyActiveException;
import com.mannschaft.app.recruitment.dto.RecruitmentPenaltyActiveErrorResponse;
import com.mannschaft.app.todo.TodoErrorCode;
import com.mannschaft.app.todo.exception.MilestoneLockedException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.List;
import java.util.Map;

/**
 * グローバル例外ハンドラー。
 * 全ての例外を統一された ErrorResponse 形式に変換する。
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /**
     * CMP-261113-1507: 文言解決の正本。全ハンドラはここを通して利用者の言語で message を作る
     * （enum 文言の直使い＝{@code ErrorResponse.of(errorCode)} は使わない）。
     */
    private final ErrorMessageResolver errorMessageResolver;

    /**
     * F10.6 Phase 10-β-1 — error_reports への記録経路。
     * ObjectProvider 経由で遅延解決し、未配線時（既存ユニットテストなど）はスキップする。
     */
    private final ObjectProvider<ErrorReportService> errorReportServiceProvider;

    /**
     * F10.6 Phase 10-β-1 — Slack エスカレーション通知。
     */
    private final ObjectProvider<ErrorReportNotifier> errorReportNotifierProvider;

    /**
     * 既存ユニットテスト互換コンストラクタ（@RequiredArgsConstructor 同等）。
     */
    public GlobalExceptionHandler(MessageSource messageSource) {
        this(messageSource, null, null);
    }

    /**
     * Spring が自動配線するコンストラクタ。
     * 複数コンストラクタがある場合、@Autowired を明示しないと Spring が default constructor を探してしまうため必須。
     */
    @Autowired
    public GlobalExceptionHandler(MessageSource messageSource,
                                  ObjectProvider<ErrorReportService> errorReportServiceProvider,
                                  ObjectProvider<ErrorReportNotifier> errorReportNotifierProvider) {
        this.errorMessageResolver = new ErrorMessageResolver(messageSource);
        this.errorReportServiceProvider = errorReportServiceProvider;
        this.errorReportNotifierProvider = errorReportNotifierProvider;
    }

    /**
     * ErrorCode ごとの HttpStatus 個別マッピング。
     * Severity ベースのデフォルトマッピングを上書きしたい場合にここへ追加する。
     */
    // 型推論限界回避のため明示型指定（エントリ数増加に伴う javac 推論破綻を根治）
    private static final Map<String, HttpStatus> ERROR_CODE_STATUS_MAP = Map.<String, HttpStatus>ofEntries(
            // F18.1: 入力不正400と所有/認可/状態競合を区別する（設計§9）。
            Map.entry("LOYALTY_001", HttpStatus.NOT_FOUND),
            Map.entry("LOYALTY_002", HttpStatus.FORBIDDEN),
            Map.entry("LOYALTY_003", HttpStatus.FORBIDDEN),
            Map.entry("LOYALTY_005", HttpStatus.CONFLICT),
            Map.entry("LOYALTY_006", HttpStatus.CONFLICT),
            Map.entry("LOYALTY_007", HttpStatus.CONFLICT),
            Map.entry("LOYALTY_011", HttpStatus.NOT_FOUND),
            Map.entry("LOYALTY_012", HttpStatus.TOO_MANY_REQUESTS),
            Map.entry("LOYALTY_013", HttpStatus.CONFLICT),
            Map.entry("LOYALTY_014", HttpStatus.CONFLICT),
            Map.entry("LOYALTY_015", HttpStatus.FORBIDDEN),
            // 本人出生・診断の専用コード。既存authコードの意味は変更しない。
            Map.entry("BIRTHPROFILE_001", HttpStatus.BAD_REQUEST),
            Map.entry("BIRTHPROFILE_002", HttpStatus.CONFLICT),
            Map.entry("BIRTHPROFILE_003", HttpStatus.NOT_FOUND),
            Map.entry("BIRTHPROFILE_004", HttpStatus.CONFLICT),
            Map.entry("BIRTHPROFILE_005", HttpStatus.CONFLICT),
            Map.entry("BIRTHPROFILE_006", HttpStatus.CONFLICT),
            Map.entry("BIRTHPROFILE_007", HttpStatus.SERVICE_UNAVAILABLE),
            Map.entry("BIRTHPROFILE_008", HttpStatus.CONFLICT),
            Map.entry("BIRTHPROFILE_009", HttpStatus.CONFLICT),
            Map.entry("DIAGNOSIS_001", HttpStatus.BAD_REQUEST),
            Map.entry("DIAGNOSIS_002", HttpStatus.NOT_FOUND),
            Map.entry("DIAGNOSIS_003", HttpStatus.CONFLICT),
            Map.entry("DIAGNOSIS_004", HttpStatus.CONFLICT),
            Map.entry("DIAGNOSIS_005", HttpStatus.SERVICE_UNAVAILABLE),
            // F06.4.1 個人の頑張り記録: 不在/他人は存在秘匿で 404、状態競合 409、権限 403、基盤障害は 503
            Map.entry("EFFORT_001", HttpStatus.NOT_FOUND),
            Map.entry("EFFORT_002", HttpStatus.CONFLICT),
            Map.entry("EFFORT_003", HttpStatus.FORBIDDEN),
            Map.entry("EFFORT_004", HttpStatus.SERVICE_UNAVAILABLE),
            Map.entry("EFFORT_005", HttpStatus.SERVICE_UNAVAILABLE),
            Map.entry("DIAGNOSIS_006", HttpStatus.BAD_REQUEST),
            // 本人操作の受付拒否と非ACTIVE拒否は既存認証エラーへ転用しない。
            Map.entry("RECALLSESSION_001", HttpStatus.CONFLICT),
            Map.entry("RECALLSESSION_002", HttpStatus.CONFLICT),
            Map.entry("RECALLSESSION_003", HttpStatus.SERVICE_UNAVAILABLE),
            Map.entry("AUTHOPERATION_001", HttpStatus.SERVICE_UNAVAILABLE),
            Map.entry("AUTHOPERATION_002", HttpStatus.FORBIDDEN),
            Map.entry("SOURCEOUTBOX_001", HttpStatus.SERVICE_UNAVAILABLE),
            Map.entry("SOURCEOUTBOX_002", HttpStatus.NOT_FOUND),
            Map.entry("SOURCEOUTBOX_003", HttpStatus.CONFLICT),
            Map.entry("SOURCEOUTBOX_004", HttpStatus.CONFLICT),
            // Storage ACL: 不在は存在秘匿、所有境界違反は権限拒否、claim 状態競合は再試行不能として返す。
            // Storage ACL: existence is hidden; permission, and claim conflicts retain their own statuses.
            Map.entry("STORAGE_005", HttpStatus.NOT_FOUND),
            Map.entry("STORAGE_006", HttpStatus.FORBIDDEN),
            Map.entry("STORAGE_007", HttpStatus.CONFLICT),
            Map.entry("RETURN_STAY_PLAN_001", HttpStatus.NOT_FOUND),
            Map.entry("RETURN_STAY_PLAN_005", HttpStatus.CONFLICT),
            Map.entry("RETURN_STAY_PLAN_006", HttpStatus.CONFLICT),
            Map.entry("RETURN_STAY_PLAN_007", HttpStatus.NOT_FOUND),
            Map.entry("PAYMENT_015", HttpStatus.NOT_FOUND),
            // F00 共通可視性基盤（Severity.WARN デフォルト 400 を設計書 §7.4 の正しい status に上書き）
            Map.entry("VISIBILITY_001", HttpStatus.FORBIDDEN),   // 認可拒否（権限不足）→ 403
            Map.entry("VISIBILITY_004", HttpStatus.NOT_FOUND),  // コンテンツ不在 → 404
            // F03.17 キープ（日付未定の予定）: 認可の 2 コードを宣言どおりの status に上書きする。
            //  - SCHEDULE_KEEP_001 不在・スコープ不一致（IDOR）・非メンバー・応援者を畳んで 404
            //    （403 だと「そのチームにそのキープがある」ことが漏れる。設計書 §4.6.3）
            //  - SCHEDULE_KEEP_005 閲覧はできるが編集権限が無い（作成者でも ADMIN でもない）→ 403
            //  - SCHEDULE_KEEP_006/007/009 状態遷移違反 → 409（設計書 §5.3・§7）
            //  - SCHEDULE_KEEP_008 revert が出欠回答に阻まれる → 409
            //  - SCHEDULE_KEEP_010 スコープあたりの件数上限超過 → 409
            // F03.16 予定コメントスレッド: 400 以外を返すコードを宣言どおりの status に上書きする
            // （設計書 §4 のエラー表。登録漏れは Severity.WARN の既定 400 に静かに落ちる）。
            //  - SCHEDULE_COMMENT_002 予定不在・個人予定・閲覧権限なしを畳んで 404（存在秘匿・§2.2/§4.5）
            //  - SCHEDULE_COMMENT_003 コメント不在・越境・削除済み → 404（IDOR 経路の遮断・§4.1）
            //  - SCHEDULE_COMMENT_004/009/010/011 認可拒否 → 403
            //  - SCHEDULE_COMMENT_005 writable() が false（スレッド閉／予定中止）→ 409（§5.2）
            //  - SCHEDULE_COMMENT_012 レート制限 → 429（§10.2）
            Map.entry("SCHEDULE_COMMENT_002", HttpStatus.NOT_FOUND),
            Map.entry("SCHEDULE_COMMENT_003", HttpStatus.NOT_FOUND),
            Map.entry("SCHEDULE_COMMENT_004", HttpStatus.FORBIDDEN),
            Map.entry("SCHEDULE_COMMENT_005", HttpStatus.CONFLICT),
            Map.entry("SCHEDULE_COMMENT_009", HttpStatus.FORBIDDEN),
            Map.entry("SCHEDULE_COMMENT_010", HttpStatus.FORBIDDEN),
            Map.entry("SCHEDULE_COMMENT_011", HttpStatus.FORBIDDEN),
            Map.entry("SCHEDULE_COMMENT_012", HttpStatus.TOO_MANY_REQUESTS),
            Map.entry("SCHEDULE_KEEP_001", HttpStatus.NOT_FOUND),
            Map.entry("SCHEDULE_KEEP_005", HttpStatus.FORBIDDEN),
            Map.entry("SCHEDULE_KEEP_006", HttpStatus.CONFLICT),
            Map.entry("SCHEDULE_KEEP_007", HttpStatus.CONFLICT),
            Map.entry("SCHEDULE_KEEP_008", HttpStatus.CONFLICT),
            Map.entry("SCHEDULE_KEEP_009", HttpStatus.CONFLICT),
            Map.entry("SCHEDULE_KEEP_010", HttpStatus.CONFLICT),
            // F08.1 マッチング: 認可拒否のステータス。
            //  - MATCHING_010 権限不足 → 404（存在オラクル封じ・PARKING_020 の流儀）。
            //    MatchProposalService の listProposals/acceptProposal/rejectProposal/withdrawProposal/
            //    cancelProposal/agreeCancellation は、募集・応募が不在なら MATCHING_001/002（404）、
            //    越境（他チームのリソース）なら MATCHING_010 を投げる。ここを 403 のままにすると、
            //    攻撃者は応答が 404 か 403 かの差だけで募集ID・応募IDの実在を判別できてしまう
            //    （存在オラクル）。不在側と同じ 404 に揃えて初めて存在秘匿が成立する。
            //    MatchRequestService の updateRequest/deleteRequest、MatchTemplateService の
            //    updateTemplate/deleteTemplate も同一コードを使う越境拒否であり、同じ扱いでよい。
            //  - MATCHING_014 レビュー権限なし（対戦非参加/参加チームの管理者でない）→ 403
            //    （対戦の存在自体は参加チーム双方に既知であり、秘匿対象ではない）
            Map.entry("MATCHING_010", HttpStatus.NOT_FOUND),
            Map.entry("MATCHING_014", HttpStatus.FORBIDDEN),
            // 認可監査 Wave6 ロットC: F08.1 マッチングの残り未登録分。
            //  - MATCHING_001/002 は不在・NGチームブロック・非OPEN非所属を同一コードで返す存在秘匿 → 404
            //    （MatchRequestService.getRequest 114-121行 実測。IDOR/存在秘匿）
            //  - MATCHING_015/018 は自チーム内リソースの単純な not-found → 404
            //  - MATCHING_007 NGチームブロックによる応募拒否 → 403
            //  - MATCHING_003/006/008/009/012/017/021/024 は状態競合 → 409
            //  - MATCHING_013 レビュー投稿期限切れ → 410（COMMITTEE_INVITATION_EXPIRED 等と同流儀）
            Map.entry("MATCHING_001", HttpStatus.NOT_FOUND),
            Map.entry("MATCHING_002", HttpStatus.NOT_FOUND),
            Map.entry("MATCHING_003", HttpStatus.CONFLICT),
            Map.entry("MATCHING_005", HttpStatus.CONFLICT),
            Map.entry("MATCHING_006", HttpStatus.CONFLICT),
            Map.entry("MATCHING_007", HttpStatus.FORBIDDEN),
            Map.entry("MATCHING_008", HttpStatus.CONFLICT),
            Map.entry("MATCHING_009", HttpStatus.CONFLICT),
            Map.entry("MATCHING_012", HttpStatus.CONFLICT),
            Map.entry("MATCHING_013", HttpStatus.GONE),
            Map.entry("MATCHING_015", HttpStatus.NOT_FOUND),
            Map.entry("MATCHING_017", HttpStatus.CONFLICT),
            Map.entry("MATCHING_018", HttpStatus.NOT_FOUND),
            Map.entry("MATCHING_021", HttpStatus.CONFLICT),
            Map.entry("MATCHING_024", HttpStatus.CONFLICT),
            // F00.5 メンバーシップ基盤: サポーター受け入れ無効スコープへの自己登録拒否は 403
            //（Severity.WARN 既定の 400 を上書き。認可根治 Wave6 でサポーター登録ゲートに使用）
            Map.entry("MEMBERSHIP_SUPPORTER_DISABLED", HttpStatus.FORBIDDEN),
            // 未認証は 401 を返す（Severity.WARN のデフォルト 400 を上書き）
            Map.entry(CommonErrorCode.COMMON_000.getCode(), HttpStatus.UNAUTHORIZED),
            Map.entry(CommonErrorCode.COMMON_002.getCode(), HttpStatus.FORBIDDEN),
            Map.entry(CommonErrorCode.COMMON_003.getCode(), HttpStatus.CONFLICT),
            // F04.12 承諾型招待: 宛先照合 IDOR（他人宛て招待を第三者が承諾/辞退）は 403 が既定。
            //（発行時の特権ロール指定は 422 でスロー箇所が httpStatusOverride を明示する。§6）
            Map.entry("ROLE_009", HttpStatus.FORBIDDEN),
            // 未マップAPIパス・staticリソース不在は 404（Severity.WARN デフォルト 400 を上書き）
            Map.entry(CommonErrorCode.COMMON_005.getCode(), HttpStatus.NOT_FOUND),
            // F01.2 オーナー委譲 承諾型オファー（2026-07-18 承諾型化。Severity.WARN 既定 400 を上書き）
            //（ROLE_009 宛先照合失敗=403 は上の F04.12 承諾型招待ブロックで既に定義済みのため重複登録しない。
            //   Map.ofEntries は重複キーで IllegalArgumentException になるため統合時に一本化した）
            Map.entry("ROLE_010", HttpStatus.UNPROCESSABLE_ENTITY), // 承諾者 2FA 未設定 → 422
            Map.entry("ROLE_011", HttpStatus.CONFLICT),             // 重複 PENDING 打診 → 409
            Map.entry("ROLE_012", HttpStatus.CONFLICT),             // オファー状態不整合/期限切れ/発行後状態変化 → 409
            Map.entry("ROLE_013", HttpStatus.NOT_FOUND),            // オファー不在（BOLA）/対象非所属 → 404
            Map.entry("ROLE_014", HttpStatus.UNPROCESSABLE_ENTITY), // 自己委譲など不正対象 → 422
            // CMP-261001-0835: 応援者（SUPPORTER）の /me 自主退会はフォロー解除 API への案内のため 422
            Map.entry("ROLE_015", HttpStatus.UNPROCESSABLE_ENTITY),
            // CMP-261107-1833 PR3: 再招待の受け手側（依頼不在/他スコープ=404・対応済み/競合=409・依頼者が参加不可=409）
            Map.entry("ROLE_016", HttpStatus.NOT_FOUND),
            Map.entry("ROLE_017", HttpStatus.CONFLICT),
            Map.entry("ROLE_018", HttpStatus.CONFLICT),
            // 陣 A4-7 T3a: 閉鎖中に保存済みの範囲外の権限を権限グループから外そうとした（DB 不変）→ 409
            // CMP-261211-1354: 割当を持つメンバーの除名・ロール変更・ブロックを ADMIN 以外が試みた（割当起因の 403）
            Map.entry("ROLE_021", HttpStatus.FORBIDDEN),
            // CMP-261225-1332: ADMIN・別の DEPUTY_ADMIN の除名・降格を DEPUTY_ADMIN が試みた（規則 B。存在は隠さない 403）
            Map.entry("ROLE_022", HttpStatus.FORBIDDEN),
            // F15.4 Phase 5-α: 店舗詳細 Public API（IDOR対策で 404）
            Map.entry("TEAM_001", HttpStatus.NOT_FOUND),
            // 組織不在は 404（Severity.WARN 既定の 400 を上書き）。兄弟の TEAM_001 と流儀を揃える。
            // 認可根治 Wave6: 組織 ID をリクエストボディで受ける経路で「不在は 404 秘匿」を成立させるため必須。
            Map.entry("ORG_001", HttpStatus.NOT_FOUND),
            // F10.1 目安箱: フィードバック不在は 404（Severity.WARN 既定の 400 を上書き）。
            // 認可根治 Wave5 で AdminFeedbackController が「別スコープのフィードバック」を
            // 存在秘匿する際にも本コードを使うため、404 への正規化が必須。
            Map.entry("ADMIN_FB_003", HttpStatus.NOT_FOUND),
            // 認可監査(Wave6 ロットG): F10.1 お知らせ・目安箱・テンプレートの残り未登録分。
            // 001(ANNOUNCEMENT_NOT_FOUND)/006(FEEDBACK_VOTE_NOT_FOUND)/007(ACTION_TEMPLATE_NOT_FOUND)/
            // 009(PERMISSION_GROUP_NOT_FOUND)は単純な not-found → 404。002(ANNOUNCEMENT_ALREADY_PUBLISHED)/
            // 004(FEEDBACK_ALREADY_RESPONDED)/005(FEEDBACK_ALREADY_VOTED)は状態競合 → 409。
            // 010(PERMISSION_GROUP_NAME_DUPLICATE)も同名重複の状態競合 → 409。
            // 008(INVALID_FEEDBACK_STATUS)は入力検証のため 400 のまま。
            Map.entry("ADMIN_FB_001", HttpStatus.NOT_FOUND),             // ANNOUNCEMENT_NOT_FOUND → 404
            Map.entry("ADMIN_FB_002", HttpStatus.CONFLICT),              // ANNOUNCEMENT_ALREADY_PUBLISHED → 409
            Map.entry("ADMIN_FB_004", HttpStatus.CONFLICT),              // FEEDBACK_ALREADY_RESPONDED → 409
            Map.entry("ADMIN_FB_005", HttpStatus.CONFLICT),              // FEEDBACK_ALREADY_VOTED → 409
            Map.entry("ADMIN_FB_006", HttpStatus.NOT_FOUND),             // FEEDBACK_VOTE_NOT_FOUND → 404
            Map.entry("ADMIN_FB_007", HttpStatus.NOT_FOUND),             // ACTION_TEMPLATE_NOT_FOUND → 404
            Map.entry("ADMIN_FB_009", HttpStatus.NOT_FOUND),             // PERMISSION_GROUP_NOT_FOUND → 404
            Map.entry("ADMIN_FB_010", HttpStatus.CONFLICT),              // PERMISSION_GROUP_NAME_DUPLICATE → 409
            // F01.3 テンプレート/モジュール: モジュール不在は「見つからない」ため 404
            //（Severity.WARN 既定の 400 を上書き。SYSTEM_ADMIN トグル API 等で正しい status を返す）
            Map.entry("TMPL_002", HttpStatus.NOT_FOUND),
            // F04.1 タイムライン: 投稿不在は 404（Severity.WARN 既定の 400 を上書き）。
            // 認可根治 Wave3-B7 以降、越境アクセスは「存在しない」と同じ TIMELINE_001 に倒して
            // 対象 ID の実在を秘匿する設計になっているが、status 未登録のため実際には 400 が
            // 返っており、コード内 Javadoc の「404 相当」という記述と乖離していた（認可根治 Wave6 で是正）。
            Map.entry("TIMELINE_001", HttpStatus.NOT_FOUND),
            // F19.1 公開ページ Public API（IDOR / レート制限）
            Map.entry("PUBLIC_001", HttpStatus.NOT_FOUND),         // PUBLIC でないチーム / 組織は 404 で隠蔽
            Map.entry("PUBLIC_002", HttpStatus.TOO_MANY_REQUESTS), // レート制限超過
            Map.entry("PUBLIC_003", HttpStatus.NOT_FOUND),         // 公開投稿不在も 404 で隠蔽
            // F19.1 Phase 2: Admin 切替 API エラーコード
            Map.entry("PUBLIC_004", HttpStatus.NOT_FOUND),         // NAME_DISCLOSURE_NOT_FOUND
            Map.entry("PUBLIC_005", HttpStatus.BAD_REQUEST),       // NAME_DISCLOSURE_CONFIRM_REQUIRED
            Map.entry("PUBLIC_006", HttpStatus.FORBIDDEN),         // NAME_DISCLOSURE_FORBIDDEN
            // F19.1 Phase 6: 公開ユーザープロフィール（IDOR 対策で 404）
            Map.entry("PUBLIC_007", HttpStatus.NOT_FOUND),         // 非公開 / 不在 / 削除済みを 404 で隠蔽
            // F19.1 Phase 6-B: 公開投稿コメント
            Map.entry("PUBLIC_008", HttpStatus.NOT_FOUND),         // 対象投稿が存在しないか非公開
            Map.entry("PUBLIC_009", HttpStatus.NOT_FOUND),         // コメントが見つからない
            Map.entry("PUBLIC_010", HttpStatus.FORBIDDEN),         // コメント削除権限なし
            // F19.1 Phase 7: ブログ投稿 public_visible / 公開設定変更
            Map.entry("PUBLIC_011", HttpStatus.FORBIDDEN),         // 投稿 public_visible 変更権限なし（投稿者本人以外）
            Map.entry("PUBLIC_012", HttpStatus.FORBIDDEN),         // チーム/組織 公開設定変更権限なし
            // F06.4 公開活動記録: 不在 / 非公開 / DRAFT / 削除済み / 親スコープ非公開 / スコープ詐称を
            // すべて 404 に倒して存在秘匿する（403 を返すと存在オラクルになる）
            Map.entry("PUBLIC_013", HttpStatus.NOT_FOUND),
            Map.entry("AD_006", HttpStatus.CONFLICT),
            Map.entry("AD_007", HttpStatus.CONFLICT),
            Map.entry("AD_010", HttpStatus.FORBIDDEN),
            // F09.19.1b: キャンペーン不在は「見つからない」ため 404（審査詳細等。Severity.WARN 既定 400 を上書き）
            Map.entry("AD_021", HttpStatus.NOT_FOUND),
            // F09.19.1 運用型キャンペーン CRUD（正本 §15）: Severity.WARN 既定の 400 を上書き
            Map.entry("AD_027", HttpStatus.CONFLICT),          // 状態遷移違反・編集不可状態/フィールド → 409
            Map.entry("AD_029", HttpStatus.TOO_MANY_REQUESTS), // visit/click の IP レート制限 → 429
            Map.entry("AD_033", HttpStatus.FORBIDDEN),         // 通報自動停止中の resume 拒否 → 403
            Map.entry("AD_034", HttpStatus.CONFLICT),          // 参照中料金カードの削除拒否 → 409
            Map.entry("AD_035", HttpStatus.NOT_FOUND),         // serve 証跡なし / deliveryId 帰属不一致 → 404
            // F09.17 メッセージ型キャンペーン (DRAFT CRUD)
            Map.entry("AD_CAMPAIGN_NOT_FOUND", HttpStatus.NOT_FOUND),
            Map.entry("AD_CAMPAIGN_INVALID_STATE", HttpStatus.CONFLICT),
            Map.entry("AD_CAMPAIGN_NOT_EDITABLE", HttpStatus.CONFLICT),
            Map.entry("AD_CAMPAIGN_FORBIDDEN_TENANT", HttpStatus.NOT_FOUND), // IDOR 対策で 404
            Map.entry("AD_CAMPAIGN_CREDIT_EXCEEDED", HttpStatus.PAYMENT_REQUIRED),
            Map.entry("AD_CAMPAIGN_MODERATION_BLOCKED", HttpStatus.FORBIDDEN),
            Map.entry("AD_AUDIENCE_INVALID", HttpStatus.BAD_REQUEST),
            Map.entry("AD_CHANNEL_REQUIRED", HttpStatus.BAD_REQUEST),
            Map.entry("AD_CHANNEL_DUPLICATE", HttpStatus.CONFLICT),
            // F09.17 Phase 11-b: unsubscribe / 開封ピクセル JWT
            Map.entry("AD_UNSUBSCRIBE_TOKEN_EXPIRED", HttpStatus.GONE),               // 410: 期限切れ・version 不一致
            Map.entry("AD_UNSUBSCRIBE_TOKEN_VERSION_MISMATCH", HttpStatus.GONE),      // 410: ローテート済
            Map.entry("AD_UNSUBSCRIBE_TOKEN_INVALID", HttpStatus.BAD_REQUEST),        // 400: 改竄・形式不正
            // 開封ピクセルは常に 200 で返すため Controller 内で握り潰す。ここで 200 を明示しても到達しない設計。
            Map.entry("AD_OPEN_PIXEL_TOKEN_INVALID", HttpStatus.OK),
            Map.entry("AUTH_033", HttpStatus.NOT_FOUND),
            Map.entry("AUTH_034", HttpStatus.CONFLICT),
            Map.entry("AUTH_044", HttpStatus.TOO_MANY_REQUESTS), // レート制限超過 → 429
            // F01.1 リフレッシュトークン並行更新 競合制御（docs/security/06 §7）:
            //   セッション失効系は 401 で返さないとクライアントが再ログインへ遷移できない
            //   （Severity.WARN 既定の 400 を上書き）。
            Map.entry("AUTH_026", HttpStatus.UNAUTHORIZED), // リプレイ検出・全セッション無効化 → 401
            Map.entry("AUTH_039", HttpStatus.UNAUTHORIZED), // 全デバイスセッション無効化後のアクセス → 401
            // AUTH_007（リフレッシュトークンが無効／リボーク済み）も「認証情報が無効」の意味論であり、
            // 兄弟の AUTH_026 / AUTH_039 と同じく 401 が正しい（Severity.WARN 既定の 400 を上書き）。
            // 400 のままだと監視・アラートで認証失敗として集計できず、クライアント側も
            // 「400 も認証失敗とみなす」特例分岐で補償せざるを得なかった。
            // 使用箇所は AuthTokenRotationService（refresh フロー）のみで他ドメインへの巻き添えは無い。
            Map.entry("AUTH_007", HttpStatus.UNAUTHORIZED), // refresh_token 無効/失効/不在 → 401
            // ErrorCode ステータス写像是正ロットA: AuthTokenService のアクセストークン検証は
            // AUTH_007/026/039 と同じ「認証情報が無効」の意味論であり、兄弟同様 401 が正しい。
            Map.entry("AUTH_036", HttpStatus.UNAUTHORIZED), // アクセストークン期限切れ → 401
            Map.entry("AUTH_037", HttpStatus.UNAUTHORIZED), // アクセストークン不正（署名不一致・フォーマット異常） → 401
            Map.entry("AUTH_038", HttpStatus.UNAUTHORIZED), // アクセストークンがブラックリスト登録済み → 401
            // 自己スコープの「不在」は 404（IDOR ではなく単純な not-found だが、既存 EP 契約と揃える）
            Map.entry("AUTH_029", HttpStatus.NOT_FOUND),    // OAuthプロバイダー未連携（解除対象が存在しない）
            // 状態競合 → 409（AUTH_032 は上記の別ブロックで既に登録済み）
            // AUTH_018 は「TOTPコード使用済み」（リプレイ検出）専用（CMP-261012-0910 で TOTP 設定確定の誤コードは
            // AUTH_074 に分離した）。入力した確認コードの不備として Severity.WARN 既定の 400 のまま据え置く。
            // AUTH_021（バックアップコード全使用済み）は throw 元が存在しない未使用定数のため対象外。
            Map.entry("AUTH_025", HttpStatus.CONFLICT),     // WebAuthnデバイス重複登録
            Map.entry("AUTH_030", HttpStatus.CONFLICT),     // OAuth連携解除時ログイン手段喪失
            // AUTH_001〜044/050〜072 の残り（AUTH_007/026/033/034/039/044 と上記以外）はログイン試行・
            // トークン検証・入力バリデーションの失敗であり、Severity.WARN 既定の 400 が妥当と判定し変更なし
            // （ErrorCode ステータス写像是正ロットA 調査で確認済み。AUTH_003 は要件検討により 423/429 が
            // 候補に挙がるが、既存の返却契約を壊すリスクがあり本ロットでは見送り）。
            // F01.1 退会取消: UserService.cancelWithdrawal() は deleted_at が NULL（＝取消対象の退会申請が
            // 無い）場合に throw する。自分自身の状態に対する操作であり IDOR ではないが、
            // 「取消可能な退会申請という状態が無い」ことを理由に拒否する状態遷移違反のため、
            // 兄弟の SCHEDULE_KEEP_006 等と同じく 409 Conflict が正準（入力不備の 400 ではない）。
            Map.entry("AUTH_032", HttpStatus.CONFLICT), // 退会申請が存在しない状態での取消要求 → 409
            // CMP-261012-0910 多要素認証(2FA)の穴埋め（AUTH_073/074/080/081 は Severity.WARN 既定の 400 のまま）
            Map.entry("PAYMENT_APPROVAL_001", HttpStatus.CONFLICT), // 購入内容に束縛した再認証の要求
            Map.entry("AUTH_075", HttpStatus.TOO_MANY_REQUESTS), // MFA 試行回数上限 → 429
            Map.entry("AUTH_076", HttpStatus.TOO_MANY_REQUESTS), // メールOTP 再送待ち → 429
            Map.entry("AUTH_077", HttpStatus.TOO_MANY_REQUESTS), // メールOTP 送信回数上限 → 429
            Map.entry("AUTH_078", HttpStatus.CONFLICT),          // 2FA 有効化済み → 409
            Map.entry("AUTH_079", HttpStatus.CONFLICT),          // 2FA 未有効 → 409
            // CMP-261107-1833 招待付き新規登録の保留承認
            Map.entry("AUTH_083", HttpStatus.FORBIDDEN),         // 宛先付き招待で新規登録 → 403
            Map.entry("AUTH_084", HttpStatus.NOT_FOUND),         // 自分の保留が無い → 404
            Map.entry("AUTH_085", HttpStatus.CONFLICT),          // 保留の状態不正 → 409
            Map.entry("AUTH_086", HttpStatus.CONFLICT),          // 保留の参加処理が進行中 → 409
            // CMP-261021-1339/1338 パスキー再認証
            Map.entry("AUTH_087", HttpStatus.FORBIDDEN),         // 再認証が必要（未実施・期限切れ・別セッション・別用途）→ 403
            Map.entry("AUTH_088", HttpStatus.CONFLICT),          // 保護者招待は同意待ちの本人のみ → 409
            Map.entry("AUTH_089", HttpStatus.FORBIDDEN),         // 承認者は招待先メールのアカウントのみ → 403
            // F03.3 カレンダー同期: 非メンバーの同期トグルは IDOR 対策で 403 ではなく 404（存在秘匿）
            Map.entry("GCAL_010", HttpStatus.NOT_FOUND),
            // F02.5 行動メモ: IDOR 対策で 403 ではなく 404 を返す
            Map.entry("ACTION_MEMO_001", HttpStatus.NOT_FOUND),
            Map.entry("ACTION_MEMO_006", HttpStatus.NOT_FOUND),
            Map.entry("ACTION_MEMO_008", HttpStatus.NOT_FOUND),
            // F02.5 汎用タグ: スコープ不一致・不在は存在秘匿で 404。TagController の Javadoc は
            // 「他スコープの tagId を指した越境は 404」と宣言しているが未登録のため
            // Severity.WARN 既定の 400 が返っていた（宣言と実挙動の乖離）。宣言どおりに揃える。
            Map.entry("QM_010", HttpStatus.NOT_FOUND),             // TAG_NOT_FOUND（BOLA 秘匿）
            // F16 school 出席要件規程: bare id EP（update/delete）の権限不足は存在秘匿で 404（Severity.WARN 既定 400 を上書き）
            Map.entry("S030", HttpStatus.NOT_FOUND),
            // F16 school 出席要件評価: bare id EP（resolve）の権限不足・不在は存在秘匿で 404
            Map.entry("S034", HttpStatus.NOT_FOUND),
            // F02.5 publish-daily: 対象日0件は 400 を明示（Severity.WARN 既定と同じだが宣言的に）
            Map.entry("ACTION_MEMO_007", HttpStatus.BAD_REQUEST),
            // F02.5 Phase 3: チーム投稿系エラー
            Map.entry("ACTION_MEMO_015", HttpStatus.BAD_REQUEST),    // only_work_can_be_posted
            Map.entry("ACTION_MEMO_016", HttpStatus.CONFLICT),        // already_posted
            Map.entry("ACTION_MEMO_017", HttpStatus.BAD_REQUEST),    // team_id_required
            Map.entry("ACTION_MEMO_018", HttpStatus.BAD_REQUEST),    // no_work_memo_today
            Map.entry("ACTION_MEMO_019", HttpStatus.NOT_FOUND),      // team_not_found (IDOR対策)
            Map.entry("ACTION_MEMO_020", HttpStatus.BAD_REQUEST),    // invalid_default_team
            Map.entry("ACTION_MEMO_021", HttpStatus.NOT_FOUND),      // org_not_found (Phase 4-α, IDOR対策)
            Map.entry("ACTION_MEMO_022", HttpStatus.FORBIDDEN),      // todo_revert_not_allowed (Phase 4-β)
            Map.entry("ACTION_MEMO_023", HttpStatus.BAD_REQUEST),    // todo_not_completed_by_memo (Phase 4-β)
            Map.entry("ACTION_MEMO_024", HttpStatus.FORBIDDEN),      // dashboard_forbidden (Phase 4-β)
            Map.entry("ACTION_MEMO_025", HttpStatus.BAD_REQUEST),    // reminder_time_required (Phase 4-β)
            // F02.3 TODO: 不在 / スコープ不一致は IDOR 対策で 403 ではなく 404 で存在秘匿する
            //（TodoService.assertTodoScope / TodoCommentService.verifyScopeAndMembership 等。
            //  Severity.WARN 既定の 400 のまま未マップだった欠陥を根治。javadoc の「404 で返す」記述と実挙動を一致させる）
            Map.entry("TODO_010", HttpStatus.NOT_FOUND),             // TODO_NOT_FOUND (IDOR/BOLA 秘匿)
            // F05.4 アンケート 督促 API（権限なしのみ 403、その他は Severity.WARN 既定の 400）
            Map.entry("SURVEY_014", HttpStatus.FORBIDDEN),           // REMIND_PERMISSION_DENIED
            // F05.4 アンケート: 不在・スコープ不一致は 404（存在秘匿）、操作権限なしは 403。
            // 設計書 F05.4 のエラー表は全 EP で「404 アンケート不存在」「403 作成者・ADMIN 以外」と
            // 宣言しているが、ERROR_CODE_STATUS_MAP に未登録のため Severity.WARN 既定の 400 が
            // 返っていた（宣言と実挙動の乖離）。認可根治 Wave7 で宣言どおりに揃える。
            Map.entry("SURVEY_001", HttpStatus.NOT_FOUND),           // SURVEY_NOT_FOUND（BOLA 秘匿を含む）
            Map.entry("SURVEY_002", HttpStatus.NOT_FOUND),           // QUESTION_NOT_FOUND
            Map.entry("SURVEY_022", HttpStatus.FORBIDDEN),           // OPERATION_PERMISSION_DENIED
            // ロットD追補: survey の残り未登録分。権限不足は 403、状態競合（期限切れ・重複回答・
            // 設問なしでの公開・督促クールダウン未経過）は 409、指定回答者が未回答なのは 404 に上書きする。
            Map.entry("SURVEY_004", HttpStatus.CONFLICT),            // INVALID_SURVEY_STATUS（現在のステータスでは実行不可 → 409）
            Map.entry("SURVEY_005", HttpStatus.CONFLICT),            // SURVEY_EXPIRED（回答期限切れ → 409）
            Map.entry("SURVEY_006", HttpStatus.CONFLICT),            // DUPLICATE_RESPONSE（既に回答済み → 409）
            Map.entry("SURVEY_007", HttpStatus.FORBIDDEN),           // NOT_TARGET_USER（配信対象外 → 403）
            Map.entry("SURVEY_010", HttpStatus.FORBIDDEN),           // RESULT_ACCESS_DENIED
            Map.entry("SURVEY_012", HttpStatus.CONFLICT),            // NO_QUESTIONS（設問なしで公開不可 → 409）
            Map.entry("SURVEY_013", HttpStatus.FORBIDDEN),           // RESPONDENTS_ACCESS_DENIED
            Map.entry("SURVEY_015", HttpStatus.CONFLICT),            // REMIND_COOLDOWN_NOT_ELAPSED（24時間未経過 → 409）
            Map.entry("SURVEY_018", HttpStatus.FORBIDDEN),           // ANONYMOUS_RESPONSE_FORBIDDEN
            Map.entry("SURVEY_019", HttpStatus.FORBIDDEN),           // RESPONSE_ACCESS_DENIED
            Map.entry("SURVEY_020", HttpStatus.NOT_FOUND),           // USER_RESPONSE_NOT_FOUND（指定ユーザーが未回答 → 404）
            Map.entry("SURVEY_021", HttpStatus.NOT_FOUND),           // SERIES_NOT_FOUND
            // F11.1 オフライン同期
            Map.entry("SYNC_002", HttpStatus.PAYLOAD_TOO_LARGE),
            Map.entry("SYNC_003", HttpStatus.TOO_MANY_REQUESTS),
            Map.entry("SYNC_004", HttpStatus.NOT_FOUND),
            Map.entry("SYNC_005", HttpStatus.FORBIDDEN),
            Map.entry("SYNC_006", HttpStatus.CONFLICT),
            // F01.5 フレンドチーム
            Map.entry("SOCIAL_102", HttpStatus.CONFLICT),          // FRIEND_ALREADY_FOLLOWING
            Map.entry("SOCIAL_103", HttpStatus.NOT_FOUND),         // FRIEND_FOLLOW_NOT_FOUND
            Map.entry("SOCIAL_104", HttpStatus.NOT_FOUND),         // FRIEND_TARGET_TEAM_NOT_FOUND
            Map.entry("SOCIAL_105", HttpStatus.FORBIDDEN),         // FRIEND_INSUFFICIENT_PERMISSION
            Map.entry("SOCIAL_106", HttpStatus.NOT_FOUND),         // FRIEND_RELATION_NOT_FOUND
            Map.entry("SOCIAL_107", HttpStatus.NOT_FOUND),         // FRIEND_VISIBILITY_ADMIN_ONLY（越境の存在秘匿で 404。SOCIAL_106 と同値）
            Map.entry("SOCIAL_108", HttpStatus.CONFLICT),          // FRIEND_NOWAIT_TIMEOUT
            Map.entry("SOCIAL_114", HttpStatus.CONFLICT),          // FRIEND_FOLLOW_OPERATION_INVALID
            Map.entry("SOCIAL_109", HttpStatus.FORBIDDEN),         // FRIEND_FEATURE_DISABLED
            // F01.5 フレンドフォルダ
            Map.entry("SOCIAL_110", HttpStatus.NOT_FOUND),         // FRIEND_FOLDER_NOT_FOUND
            Map.entry("SOCIAL_111", HttpStatus.CONFLICT),          // FRIEND_FOLDER_LIMIT_EXCEEDED
            Map.entry("SOCIAL_112", HttpStatus.CONFLICT),          // FRIEND_FOLDER_MEMBER_ALREADY_EXISTS
            Map.entry("SOCIAL_113", HttpStatus.NOT_FOUND),         // FRIEND_FOLDER_MEMBER_NOT_FOUND
            // F01.5 フレンドコンテンツ転送
            Map.entry("SOCIAL_120", HttpStatus.NOT_FOUND),         // FRIEND_FORWARD_NOT_FOUND
            Map.entry("SOCIAL_121", HttpStatus.CONFLICT),          // FRIEND_FORWARD_ALREADY_EXISTS
            Map.entry("SOCIAL_122", HttpStatus.NOT_FOUND),         // FRIEND_FORWARD_SOURCE_POST_NOT_FOUND
            Map.entry("SOCIAL_123", HttpStatus.BAD_REQUEST),       // FRIEND_FORWARD_NOT_SHARABLE
            Map.entry("SOCIAL_124", HttpStatus.NOT_FOUND),         // FRIEND_FORWARD_RELATION_NOT_FOUND
            Map.entry("SOCIAL_125", HttpStatus.BAD_REQUEST),       // FRIEND_FORWARD_SUPPORTER_NOT_ALLOWED
            // ロットD追補: social（F04.4 ソーシャルプロフィール・フォロー）の残り未登録分。
            // ハンドル/プロフィール重複・既フォローは 409、無効化済みプロフィールは所有者以外に
            // 非公開（PROFILE_NOT_FOUND と同一の存在秘匿）のため 404、フォロー一覧非公開は 403。
            Map.entry("SOCIAL_001", HttpStatus.NOT_FOUND),         // PROFILE_NOT_FOUND
            Map.entry("SOCIAL_002", HttpStatus.CONFLICT),          // HANDLE_ALREADY_TAKEN
            Map.entry("SOCIAL_003", HttpStatus.CONFLICT),          // PROFILE_ALREADY_EXISTS
            Map.entry("SOCIAL_004", HttpStatus.NOT_FOUND),         // PROFILE_INACTIVE（所有者以外は存在秘匿 → 404）
            Map.entry("SOCIAL_006", HttpStatus.CONFLICT),          // FOLLOW_ALREADY_EXISTS
            Map.entry("SOCIAL_007", HttpStatus.NOT_FOUND),         // FOLLOW_NOT_FOUND
            Map.entry("SOCIAL_009", HttpStatus.FORBIDDEN),         // FOLLOW_LIST_NOT_PUBLIC（対象ユーザーの存在は既知・一覧のみ非公開）
            Map.entry("SOCIAL_010", HttpStatus.NOT_FOUND),         // FOLLOW_USER_NOT_FOUND
            Map.entry("SOCIAL_011", HttpStatus.FORBIDDEN),         // FOLLOW_BLOCKED_BY_SELF（自分がブロックしている相手。CMP-261008-1704）
            // F04.10 組織委員会
            Map.entry("COMMITTEE_NOT_FOUND", HttpStatus.NOT_FOUND),
            Map.entry("COMMITTEE_MEMBER_NOT_FOUND", HttpStatus.NOT_FOUND),
            Map.entry("COMMITTEE_NAME_DUPLICATE", HttpStatus.CONFLICT),
            Map.entry("COMMITTEE_INVALID_STATUS_TRANSITION", HttpStatus.BAD_REQUEST),
            Map.entry("COMMITTEE_CHAIR_REQUIRED", HttpStatus.BAD_REQUEST),
            Map.entry("COMMITTEE_LAST_CHAIR_CANNOT_LEAVE", HttpStatus.BAD_REQUEST),
            Map.entry("COMMITTEE_NOT_MEMBER", HttpStatus.FORBIDDEN),
            Map.entry("COMMITTEE_DRAFT_CANNOT_DISTRIBUTE", HttpStatus.BAD_REQUEST),
            Map.entry("COMMITTEE_ALREADY_MEMBER", HttpStatus.CONFLICT),
            Map.entry("COMMITTEE_INVITATION_NOT_FOUND", HttpStatus.NOT_FOUND),
            Map.entry("COMMITTEE_INVITATION_ALREADY_RESOLVED", HttpStatus.CONFLICT),
            Map.entry("COMMITTEE_INVITATION_EXPIRED", HttpStatus.GONE),
            Map.entry("COMMITTEE_INVITATION_TOKEN_INVALID", HttpStatus.BAD_REQUEST),
            Map.entry("COMMITTEE_MINUTES_ALREADY_CONFIRMED", HttpStatus.CONFLICT),
            // MINUTES_NOT_COMMITTEE_SCOPE: 他委員会・非委員会スコープの活動記録 ID を指した越境。
            // 不在（COMMITTEE_NOT_FOUND）が 404 なので、越境を 400 にすると recordId の列挙で
            // 他委員会の議事録の実在が判別できる（存在オラクル）。越境の存在秘匿で 404 固定。
            Map.entry("COMMITTEE_MINUTES_NOT_COMMITTEE_SCOPE", HttpStatus.NOT_FOUND),
            // F01.7 カスタム公開範囲テンプレート
            Map.entry("VT_001", HttpStatus.NOT_FOUND),        // TEMPLATE_NOT_FOUND（IDOR対策で404）
            Map.entry("VT_002", HttpStatus.FORBIDDEN),        // TEMPLATE_LIMIT_EXCEEDED
            Map.entry("VT_003", HttpStatus.CONFLICT),         // TEMPLATE_NAME_CONFLICT
            Map.entry("VT_004", HttpStatus.FORBIDDEN),        // FORBIDDEN_PRESET_MODIFY
            // F13.1 求人マッチング（Phase 13.1.1 MVP）
            Map.entry("JOB_NOT_FOUND", HttpStatus.NOT_FOUND),
            Map.entry("JOB_CAPACITY_FULL", HttpStatus.CONFLICT),
            Map.entry("JOB_ALREADY_APPLIED", HttpStatus.CONFLICT),
            Map.entry("JOB_APPLICATION_NOT_FOUND", HttpStatus.NOT_FOUND),
            Map.entry("JOB_CONTRACT_NOT_FOUND", HttpStatus.NOT_FOUND),
            Map.entry("JOB_PERMISSION_DENIED", HttpStatus.NOT_FOUND),   // 越境の存在秘匿で 404（JOB_CONTRACT_NOT_FOUND と同値）
            Map.entry("JOB_CREATE_PERMISSION_DENIED", HttpStatus.FORBIDDEN), // IDを引かない汎用の権限拒否 → 403据え置き
            // F13.1 Phase 13.1.2: QR チェックイン／アウト
            Map.entry("JOB_QR_TOKEN_INVALID_SIGNATURE", HttpStatus.UNAUTHORIZED),
            Map.entry("JOB_QR_TOKEN_WRONG_WORKER", HttpStatus.FORBIDDEN),
            Map.entry("JOB_QR_TOKEN_EXPIRED", HttpStatus.BAD_REQUEST),
            Map.entry("JOB_QR_TOKEN_REUSED", HttpStatus.BAD_REQUEST),
            Map.entry("JOB_QR_SHORT_CODE_NOT_FOUND", HttpStatus.BAD_REQUEST),
            Map.entry("JOB_CHECK_IN_ALREADY_EXISTS", HttpStatus.BAD_REQUEST),
            Map.entry("JOB_CHECK_OUT_BEFORE_CHECK_IN", HttpStatus.CONFLICT),
            Map.entry("JOB_CHECK_IN_CONCURRENT_CONFLICT", HttpStatus.FORBIDDEN),
            Map.entry("JOB_INVALID_STATE_TRANSITION", HttpStatus.CONFLICT),
            // F03.6 緊急安否確認 / 認可根治 Wave7: bare id EP（詳細・テンプレート・フォローアップ）は
            // 権限が無い場合も不在と同じ 404 に収束させて存在秘匿する。Severity.WARN 既定の 400 のままだと
            // 「404 で秘匿したつもり」が看板倒れになるため、ここで明示的に上書きする。
            Map.entry("SAFETY_001", HttpStatus.NOT_FOUND),           // SAFETY_CHECK_NOT_FOUND（IDOR 秘匿）
            Map.entry("SAFETY_006", HttpStatus.NOT_FOUND),           // TEMPLATE_NOT_FOUND（IDOR 秘匿）
            Map.entry("SAFETY_008", HttpStatus.NOT_FOUND),           // FOLLOWUP_NOT_FOUND（IDOR 秘匿）
            Map.entry("SAFETY_010", HttpStatus.FORBIDDEN),           // ACCESS_DENIED（スコープ宣言型 EP の権限不足）
            // F03.13 学校出欠管理
            Map.entry("SCHOOL_HOMEROOM_NOT_FOUND", HttpStatus.NOT_FOUND),
            Map.entry("SCHOOL_HOMEROOM_ALREADY_EXISTS", HttpStatus.CONFLICT),
            Map.entry("SCHOOL_DAILY_RECORD_NOT_FOUND", HttpStatus.NOT_FOUND),
            Map.entry("SCHOOL_DAILY_RECORD_DUPLICATE", HttpStatus.CONFLICT),
            Map.entry("SCHOOL_INITIAL_ATTENDANCE_SAVE_CONFLICT", HttpStatus.CONFLICT),
            Map.entry("SCHOOL_PERIOD_RECORD_NOT_FOUND", HttpStatus.NOT_FOUND),
            Map.entry("SCHOOL_FAMILY_NOTICE_NOT_FOUND", HttpStatus.NOT_FOUND),
            Map.entry("SCHOOL_FAMILY_NOTICE_ALREADY_APPLIED", HttpStatus.CONFLICT),
            Map.entry("SCHOOL_TRANSITION_ALERT_NOT_FOUND", HttpStatus.NOT_FOUND),
            Map.entry("SCHOOL_TRANSITION_ALERT_ALREADY_RESOLVED", HttpStatus.CONFLICT),
            // 認可監査(Wave6 ロットG): F03.13 学校出欠管理の残り未登録分。S033(出席集計が見つからない)は
            // 単純な not-found → 404。S035(評価は既に解消済み)は兄弟の
            // SCHOOL_TRANSITION_ALERT_ALREADY_RESOLVED と同じ「既に解消済み」の状態競合 → 409。
            // S031(スコープ競合)/S032(日付不正)は入力検証のため 400 のまま。
            // LOCATION_CHANGE_NOT_FOUND/LOCATION_UNCHANGED/LOCATION_CHANGE_NO_DAILY_RECORD/
            // SCHOOL_015(DISCLOSURE_EVALUATION_NOT_FOUND)/SCHOOL_016(DISCLOSURE_TEAM_MISMATCH)は
            // throw 元が存在しない未使用定数のため見送り。
            Map.entry("S033", HttpStatus.NOT_FOUND),                     // SUMMARY_NOT_FOUND → 404
            Map.entry("S035", HttpStatus.CONFLICT),                      // EVALUATION_ALREADY_RESOLVED → 409
            // F03.10 代理出席（スケジュール側 §4.1 / §5.6）
            Map.entry("SCHEDULE_070", HttpStatus.NOT_FOUND),                // SCHEDULE_DELEGATION_NOT_FOUND
            Map.entry("SCHEDULE_071", HttpStatus.FORBIDDEN),                // 委任者がスコープ外
            Map.entry("SCHEDULE_072", HttpStatus.UNPROCESSABLE_ENTITY),     // 代理人がスコープ外
            Map.entry("SCHEDULE_073", HttpStatus.UNPROCESSABLE_ENTITY),     // 自己代理
            Map.entry("SCHEDULE_074", HttpStatus.CONFLICT),                 // アクティブ代理重複
            Map.entry("SCHEDULE_075", HttpStatus.UNPROCESSABLE_ENTITY),     // 連鎖代理禁止
            Map.entry("SCHEDULE_076", HttpStatus.UNPROCESSABLE_ENTITY),     // allow_proxy_attendance=FALSE
            Map.entry("SCHEDULE_077", HttpStatus.UNPROCESSABLE_ENTITY),     // CANCELLED/COMPLETED
            Map.entry("SCHEDULE_078", HttpStatus.UNPROCESSABLE_ENTITY),     // 親スケジュール
            Map.entry("SCHEDULE_079", HttpStatus.FORBIDDEN),                // 代理人本人でない
            Map.entry("SCHEDULE_080", HttpStatus.UNPROCESSABLE_ENTITY),     // PENDING でない
            // 機能55 予約作成（第三陣）予約タスク取消
            Map.entry("SCHEDULE_091", HttpStatus.NOT_FOUND),                // SCHEDULED_TASK_NOT_FOUND（IDOR対策で 404）
            Map.entry("SCHEDULE_092", HttpStatus.CONFLICT),                 // SCHEDULED_TASK_NOT_CANCELLABLE（PENDING 以外）
            Map.entry("SCHEDULE_093", HttpStatus.BAD_REQUEST),              // INVALID_TARGET_SELECTION
            Map.entry("SCHEDULE_094", HttpStatus.NOT_FOUND),                // SCHEDULE_TARGET_MEMBER_NOT_FOUND（存在秘匿）
            // F03.19 統合カレンダービュー カレンダーレイヤー設定（設計書 §7）
            Map.entry("SCHEDULE_100", HttpStatus.NOT_FOUND),                // CALENDAR_LAYER_NOT_FOUND
            Map.entry("SCHEDULE_101", HttpStatus.FORBIDDEN),                // CALENDAR_LAYER_NOT_MEMBER（非所属・存在秘匿で統一）
            Map.entry("SCHEDULE_102", HttpStatus.UNPROCESSABLE_ENTITY),     // CALENDAR_LAYER_INVALID_COLOR
            Map.entry("SCHEDULE_103", HttpStatus.UNPROCESSABLE_ENTITY),     // CALENDAR_LAYER_INVALID_SCOPE
            // SCHEDULE_104 CALENDAR_LAYER_LIMIT_EXCEEDED（行数上限 §10.1）は
            // 「件数の上限超過」であり .claudecode.md §3.2.1 の表どおり既定の 400 が本則。
            // 当初 409 で上書き登録していたが、上書き自体が不要なので登録ごと削除した
            // （回帰固定: GlobalExceptionHandlerTest#resolveHttpStatus_SCHEDULE_104_400）。
            // F03.4 スケジュール本体・クロスチーム招待・アンケート設問の不在 → 404。
            // ErrorCodeHttpStatusDeclarationGuardTest 是正（ロットA）: throw 元
            // （ScheduleService/ScheduleRecurrenceService/ScheduleAttendanceService/
            //   PersonalScheduleService/ScheduleCrossRefService/EventSurveyService）を確認し、
            // いずれも findById 系の解決失敗のみで throw される（SCHEDULE_NOT_FOUND は teamId 非スコープの
            // 単純な findById であり、越境アクセスは別途 checkScopeAdminAccess 等が 403 で弾く）。
            Map.entry("SCHEDULE_001", HttpStatus.NOT_FOUND),                // SCHEDULE_NOT_FOUND
            Map.entry("SCHEDULE_010", HttpStatus.NOT_FOUND),                // CROSS_INVITE_NOT_FOUND
            Map.entry("SCHEDULE_013", HttpStatus.NOT_FOUND),                // SURVEY_NOT_FOUND
            // スケジュール状態競合（キャンセル済みへの操作・クロスチーム招待重複）→ 409。
            // throw 元（ScheduleService.cancel/PersonalScheduleService.cancel/ScheduleCrossRefService）は
            // いずれも既存状態を理由に拒否するガードであり、入力値自体の不備ではない。
            Map.entry("SCHEDULE_005", HttpStatus.CONFLICT),                 // SCHEDULE_ALREADY_CANCELLED
            Map.entry("SCHEDULE_009", HttpStatus.CONFLICT),                 // CROSS_INVITE_ALREADY_EXISTS
            // TodoScheduleLinkService: TODO-スケジュール連携の重複 → 409（TODO_032/033 と同型）。
            Map.entry("SCHEDULE_051", HttpStatus.CONFLICT),                 // TODO_ALREADY_LINKED
            // SCHEDULE_006（ALREADY_COMPLETED）/031（GOOGLE_CALENDAR_ALREADY_CONNECTED）/
            // 040（ICAL_TOKEN_NOT_FOUND）/060（MEDIA_NOT_FOUND）/061・062（MEDIA_FORBIDDEN）は
            // 定義のみで throw 元が存在しない未使用定数のため対象外（既定 400 のまま）。
            // ErrorCode ステータス写像是正ロットA: Schedule 残り。所有権チェック（403）と、
            // 件数上限・期限超過・状態遷移系（既存状態に依存し入力値自体の不備ではない → 409）。
            Map.entry("SCHEDULE_022", HttpStatus.FORBIDDEN),                // NOT_SCHEDULE_OWNER
            Map.entry("SCHEDULE_004", HttpStatus.CONFLICT),                 // ATTENDANCE_DEADLINE_PASSED
            Map.entry("SCHEDULE_007", HttpStatus.CONFLICT),                 // MAX_SURVEYS_EXCEEDED
            // SCHEDULE_008（MAX_REMINDERS_EXCEEDED）は兄弟の RESERVATION_015（enum 定数名まで
            // 同一概念）が既定 400 のままであるため、系統を割らないよう既定 400 のまま据え置く
            // （GlobalExceptionHandlerTest の系統の割れ防止番人が固定）。
            Map.entry("SCHEDULE_011", HttpStatus.CONFLICT),                 // CROSS_INVITE_INVALID_STATUS
            // SCHEDULE_019/020（個人リマインダー・個人予定の件数上限超過）は
            // .claudecode.md §3.2.1 の本則どおり Severity.WARN 既定の 400 とする。
            // 409 への上書き登録は行わない（回帰固定: GlobalExceptionHandlerTest CMP-114）。
            // SCHEDULE_002/003/012/014/015/016/021/030/032/033/041〜044/050/060〜067/090 は
            // 入力バリデーション・未使用定数のいずれかであり Severity.WARN/ERROR 既定が妥当と判定し変更なし。
            // F03.8 / 認可根治 Wave3-B12event: イベント本体・サブリソースの IDOR 秘匿。
            // Javadoc（EventScopeAccessGuard 等）は既に「404 で秘匿する」と明記していたが、
            // このマッピング未登録のため Severity.WARN 既定の 400 のままだった実装漏れを根治する。
            Map.entry("EVENT_001", HttpStatus.NOT_FOUND),                   // EVENT_NOT_FOUND（スコープ帰属不一致含む）
            Map.entry("EVENT_010", HttpStatus.NOT_FOUND),                   // TICKET_TYPE_NOT_FOUND（親子BOLA）
            Map.entry("EVENT_011", HttpStatus.NOT_FOUND),                   // REGISTRATION_NOT_FOUND（親子BOLA）
            Map.entry("EVENT_012", HttpStatus.NOT_FOUND),                   // TICKET_NOT_FOUND（親子BOLA）
            Map.entry("EVENT_014", HttpStatus.NOT_FOUND),                   // TIMETABLE_ITEM_NOT_FOUND（親子BOLA）
            Map.entry("EVENT_015", HttpStatus.NOT_FOUND),                   // INVITE_TOKEN_NOT_FOUND（親子BOLA）
            // F03.10 代理出席（イベント側 §4.2 / §5.6 / §5.7）
            Map.entry("EVENT_030", HttpStatus.NOT_FOUND),                   // DELEGATION_NOT_FOUND
            Map.entry("EVENT_031", HttpStatus.FORBIDDEN),                   // 委任者がスコープ外
            Map.entry("EVENT_032", HttpStatus.UNPROCESSABLE_ENTITY),        // 代理人がスコープ外
            Map.entry("EVENT_033", HttpStatus.UNPROCESSABLE_ENTITY),        // 自己代理
            Map.entry("EVENT_034", HttpStatus.CONFLICT),                    // アクティブ代理重複
            Map.entry("EVENT_035", HttpStatus.UNPROCESSABLE_ENTITY),        // 連鎖代理禁止
            Map.entry("EVENT_036", HttpStatus.UNPROCESSABLE_ENTITY),        // allow_proxy_attendance=FALSE
            Map.entry("EVENT_037", HttpStatus.UNPROCESSABLE_ENTITY),        // CANCELLED/COMPLETED
            Map.entry("EVENT_038", HttpStatus.FORBIDDEN),                   // 代理人本人でない
            Map.entry("EVENT_039", HttpStatus.UNPROCESSABLE_ENTITY),        // PENDING でない
            Map.entry("EVENT_040", HttpStatus.UNPROCESSABLE_ENTITY),        // 投票セッション事前条件違反
            Map.entry("EVENT_041", HttpStatus.UNPROCESSABLE_ENTITY),        // 代理チェックイン: ACCEPTED でない
            Map.entry("EVENT_042", HttpStatus.CONFLICT),                    // 代理チェックイン: 既にチェックイン済み
            Map.entry("EVENT_043", HttpStatus.FORBIDDEN),                   // 代理チェックイン: 権限なし
            Map.entry("EVENT_044", HttpStatus.CONFLICT),                    // slug 自動採番失敗（候補枯渇／同時作成の競合）
            // ロットD追補: event の残り未登録分。存在秘匿系は 404（招待トークンは
            // INVITE_TOKEN_NOT_FOUND(EVENT_015) と流儀を揃え、不正/期限切れ/イベント不一致も同一コードで秘匿）、
            // 状態競合系（登録締切・満席・二重登録・使用済み・スラグ重複・ステータス遷移不正等）は 409。
            Map.entry("EVENT_002", HttpStatus.CONFLICT),                    // INVALID_STATUS_TRANSITION
            Map.entry("EVENT_003", HttpStatus.CONFLICT),                    // REGISTRATION_CLOSED
            Map.entry("EVENT_004", HttpStatus.CONFLICT),                    // CAPACITY_FULL
            Map.entry("EVENT_005", HttpStatus.CONFLICT),                    // ALREADY_REGISTERED
            Map.entry("EVENT_006", HttpStatus.CONFLICT),                    // TICKET_ALREADY_USED
            Map.entry("EVENT_007", HttpStatus.NOT_FOUND),                   // INVALID_INVITE_TOKEN（不在/失効/イベント不一致を同一コードで秘匿 → 404）
            Map.entry("EVENT_013", HttpStatus.NOT_FOUND),                   // CHECKIN_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("EVENT_016", HttpStatus.CONFLICT),                    // SLUG_ALREADY_EXISTS
            Map.entry("EVENT_017", HttpStatus.CONFLICT),                    // INVALID_REGISTRATION_STATUS
            Map.entry("EVENT_018", HttpStatus.CONFLICT),                    // INVALID_TICKET_STATUS
            Map.entry("EVENT_020", HttpStatus.CONFLICT),                    // TICKET_TYPE_SOLD_OUT
            Map.entry("EVENT_021", HttpStatus.CONFLICT),                    // ALREADY_RSVPED
            Map.entry("EVENT_022", HttpStatus.NOT_FOUND),                   // RSVP_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("EVENT_023", HttpStatus.CONFLICT),                    // RSVP_MODE_REQUIRED（イベントのモード設定との競合 → 409）
            Map.entry("EVENT_024", HttpStatus.CONFLICT),                    // ALREADY_DISMISSED
            // F03.5 シフト管理（Phase 11 第二陣で summary / remind 追加）
            Map.entry("SHIFT_001", HttpStatus.NOT_FOUND),                   // SHIFT_SCHEDULE_NOT_FOUND
            Map.entry("SHIFT_002", HttpStatus.NOT_FOUND),                   // SHIFT_SLOT_NOT_FOUND（越境404秘匿にも使用）
            Map.entry("SHIFT_012", HttpStatus.CONFLICT),                    // INVALID_SCHEDULE_STATUS
            Map.entry("SHIFT_019", HttpStatus.FORBIDDEN),                   // ACCESS_DENIED
            // 認可根治 Wave7: 自動割当の越境（他チームの runId / パスの scheduleId 不一致）を
            // 存在秘匿で 404 にするため（Severity.WARN 既定の 400 を上書き）
            Map.entry("SHIFT_024", HttpStatus.NOT_FOUND),                   // ASSIGNMENT_RUN_NOT_FOUND（越境404秘匿にも使用）
            Map.entry("SHIFT_030", HttpStatus.NOT_FOUND),                   // CHANGE_REQUEST_NOT_FOUND（越境404秘匿にも使用）
            // 認可監査 Wave6 ロットC: F03.5 シフト管理の残り未登録分。
            //  - SHIFT_003/004/005/020 は not-found → 404
            //  - SHIFT_022（勤務制約の管理権限なし）は明確な認可拒否 → 403
            //  - SHIFT_011/013/014/015/018/025/026/031 は状態競合（期限超過・ステータス不正・
            //    重複・楽観ロック競合・目視確認未了等）→ 409
            //    （SHIFT_018 OPTIMISTIC_LOCK_CONFLICT は兄弟 SHIFT_BUDGET_014 と同流儀で揃える）
            //  - SHIFT_036（連打防止スロットリング）はレート制限 → 429
            //  - SHIFT_017（SLOT_ASSIGNMENT_EXCEEDED）は既存番人
            //    GlobalExceptionHandlerTest.ClientErrorMustNotBe500#入力不備系は400 の badRequestCases に
            //    「PATCH リクエストボディの割当人数がスロット必要数を超過」という入力値検証として明示分類済み
            //    （ShiftSlotService.java:212-213 実測: 差分パッチ後の件数チェックであり、並行処理起因の
            //    資源競合ではない）。あえて既定の 400 のまま変更しない。
            Map.entry("SHIFT_003", HttpStatus.NOT_FOUND),
            Map.entry("SHIFT_004", HttpStatus.NOT_FOUND),
            Map.entry("SHIFT_005", HttpStatus.NOT_FOUND),
            Map.entry("SHIFT_011", HttpStatus.CONFLICT),
            Map.entry("SHIFT_013", HttpStatus.CONFLICT),
            Map.entry("SHIFT_014", HttpStatus.CONFLICT),
            Map.entry("SHIFT_015", HttpStatus.CONFLICT),
            Map.entry("SHIFT_018", HttpStatus.CONFLICT),
            Map.entry("SHIFT_020", HttpStatus.NOT_FOUND),
            Map.entry("SHIFT_022", HttpStatus.FORBIDDEN),
            Map.entry("SHIFT_025", HttpStatus.CONFLICT),
            Map.entry("SHIFT_026", HttpStatus.CONFLICT),
            Map.entry("SHIFT_031", HttpStatus.CONFLICT),
            Map.entry("SHIFT_036", HttpStatus.TOO_MANY_REQUESTS),
            // F03.5 §11.3.5: 完全一致の重複割当（状態競合）→ 409
            Map.entry("SHIFT_042", HttpStatus.CONFLICT),                    // DUPLICATE_ASSIGNMENT
            // CMP-261010-1432: 自己審査の禁止は明確な認可拒否 → 403、枠間移動の移動元不一致は状態競合 → 409
            Map.entry("SHIFT_045", HttpStatus.FORBIDDEN),                   // SELF_REVIEW_FORBIDDEN
            Map.entry("SHIFT_046", HttpStatus.CONFLICT),                    // MOVE_SOURCE_NOT_ASSIGNED
            Map.entry("SHIFT_048", HttpStatus.CONFLICT),                    // REQUEST_DATE_MOVE_CONFIRMATION_REQUIRED
            // CMP-261203-1211 PR-2: アーカイブ解除の期限切れ・未公開は、シフト表の状態による競合 → 409
            Map.entry("SHIFT_051", HttpStatus.CONFLICT),                    // UNARCHIVE_PERIOD_EXPIRED
            Map.entry("SHIFT_052", HttpStatus.CONFLICT),                    // NEVER_PUBLISHED_SCHEDULE_CANNOT_UNARCHIVE
            // F08.7 シフト予算 (Phase 9-α: 逆算 API)
            Map.entry("SHIFT_BUDGET_001", HttpStatus.SERVICE_UNAVAILABLE),  // FEATURE_DISABLED
            Map.entry("SHIFT_BUDGET_002", HttpStatus.BAD_REQUEST),          // EMPTY_POSITION_LIST
            Map.entry("SHIFT_BUDGET_003", HttpStatus.BAD_REQUEST),          // DUPLICATE_POSITION_ID
            Map.entry("SHIFT_BUDGET_004", HttpStatus.BAD_REQUEST),          // INVALID_REQUIRED_COUNT
            Map.entry("SHIFT_BUDGET_005", HttpStatus.BAD_REQUEST),          // INVALID_SLOT_HOURS
            Map.entry("SHIFT_BUDGET_006", HttpStatus.BAD_REQUEST),          // MISSING_EXPLICIT_RATE
            Map.entry("SHIFT_BUDGET_007", HttpStatus.BAD_REQUEST),          // MISSING_POSITION_COUNTS
            Map.entry("SHIFT_BUDGET_008", HttpStatus.NOT_FOUND),            // TEAM_NOT_FOUND (IDOR対策で404)
            Map.entry("SHIFT_BUDGET_009", HttpStatus.BAD_REQUEST),          // INVALID_BUDGET_AMOUNT
            // F08.7 シフト予算 (Phase 9-β: 割当 / 消化記録 CRUD)
            Map.entry("SHIFT_BUDGET_010", HttpStatus.NOT_FOUND),            // ALLOCATION_NOT_FOUND (IDOR対策で404)
            Map.entry("SHIFT_BUDGET_011", HttpStatus.CONFLICT),             // ALLOCATION_ALREADY_EXISTS
            Map.entry("SHIFT_BUDGET_012", HttpStatus.CONFLICT),             // HAS_CONSUMPTIONS_PLANNED
            Map.entry("SHIFT_BUDGET_013", HttpStatus.CONFLICT),             // HAS_CONSUMPTIONS_CONFIRMED
            Map.entry("SHIFT_BUDGET_014", HttpStatus.CONFLICT),             // OPTIMISTIC_LOCK_CONFLICT
            Map.entry("SHIFT_BUDGET_015", HttpStatus.BAD_REQUEST),          // INVALID_PERIOD
            Map.entry("SHIFT_BUDGET_016", HttpStatus.BAD_REQUEST),          // INVALID_ALLOCATED_AMOUNT
            Map.entry("SHIFT_BUDGET_017", HttpStatus.CONFLICT),             // CONFIRMED_RECORD_IMMUTABLE
            Map.entry("SHIFT_BUDGET_018", HttpStatus.FORBIDDEN),            // BUDGET_VIEW_REQUIRED
            Map.entry("SHIFT_BUDGET_019", HttpStatus.FORBIDDEN),            // BUDGET_MANAGE_REQUIRED
            // F08.7 シフト予算 (Phase 9-γ: TODO/プロジェクト 予算紐付)
            Map.entry("SHIFT_BUDGET_020", HttpStatus.BAD_REQUEST),          // INVALID_LINK_TARGET
            Map.entry("SHIFT_BUDGET_021", HttpStatus.BAD_REQUEST),          // INVALID_LINK_PARAMETER
            Map.entry("SHIFT_BUDGET_022", HttpStatus.CONFLICT),             // LINK_ALREADY_EXISTS
            Map.entry("SHIFT_BUDGET_023", HttpStatus.NOT_FOUND),            // LINK_NOT_FOUND (IDOR 対策で 404)
            Map.entry("SHIFT_BUDGET_024", HttpStatus.NOT_FOUND),            // PROJECT_NOT_FOUND (IDOR 対策で 404)
            Map.entry("SHIFT_BUDGET_025", HttpStatus.NOT_FOUND),            // TODO_NOT_FOUND (IDOR 対策で 404)
            Map.entry("SHIFT_BUDGET_026", HttpStatus.FORBIDDEN),            // LINK_PERMISSION_REQUIRED
            // F08.7 シフト予算 (Phase 9-δ: 警告 / 月次締め / BUDGET_ADMIN クリーンカット)
            Map.entry("SHIFT_BUDGET_027", HttpStatus.FORBIDDEN),            // BUDGET_ADMIN_REQUIRED
            Map.entry("SHIFT_BUDGET_028", HttpStatus.CONFLICT),             // MONTHLY_ALREADY_CLOSED
            Map.entry("SHIFT_BUDGET_029", HttpStatus.NOT_FOUND),            // ALERT_NOT_FOUND (IDOR 対策で 404)
            // F08.7 シフト予算 (Phase 10-β: 通知失敗リトライ + 失敗イベント管理)
            Map.entry("SHIFT_BUDGET_030", HttpStatus.NOT_FOUND),            // FAILED_EVENT_NOT_FOUND (IDOR 対策で 404)
            Map.entry("SHIFT_BUDGET_031", HttpStatus.CONFLICT),             // FAILED_EVENT_NOT_RETRIABLE
            // CMP-261021-0657 → CMP-260909-2152: 締め期間が未終了（036 は欠番）
            Map.entry("SHIFT_BUDGET_032", HttpStatus.CONFLICT),             // CLOSE_PERIOD_NOT_ENDED
            Map.entry("SHIFT_BUDGET_033", HttpStatus.CONFLICT),             // ALERT_ALREADY_ACKNOWLEDGED (CMP-260910-1607)
            Map.entry("SHIFT_BUDGET_034", HttpStatus.CONFLICT),             // CONFIRMED_CONSUMPTIONS_POSTED (CMP-260910-1558)
            Map.entry("SHIFT_BUDGET_035", HttpStatus.CONFLICT),             // NO_CONFIRMED_CONSUMPTIONS (CMP-260910-1558)
            // CMP-260909-2152: 組織の締め日と締め期間（036・039 は欠番）
            Map.entry("SHIFT_BUDGET_037", HttpStatus.BAD_REQUEST),          // CLOSING_DAY_INVALID
            Map.entry("SHIFT_BUDGET_038", HttpStatus.CONFLICT),             // CLOSING_DAY_CHANGE_CONFLICT
            Map.entry("SHIFT_BUDGET_040", HttpStatus.CONFLICT),             // CLOSE_PERIOD_BOUNDARY_CHANGED (CMP-260909-2152 r18。main の 034 と衝突したため 040 へ繰り上げ)
            // CMP-260909-2152 β: 月次締め後の訂正（main の 032〜040 と衝突したため 041〜043 へ繰り上げ。割当削除は α の 034 に一本化）
            Map.entry("SHIFT_BUDGET_041", HttpStatus.NOT_FOUND),            // CORRECTION_SLOT_NOT_FOUND (IDOR 対策で 404)
            Map.entry("SHIFT_BUDGET_042", HttpStatus.NOT_FOUND),            // CORRECTION_USER_NOT_FOUND (IDOR 対策で 404)
            Map.entry("SHIFT_BUDGET_043", HttpStatus.BAD_REQUEST),          // CORRECTION_INVALID_REQUEST
            // F03.15 個人時間割（IDOR 対策で 404 統一、上限・遷移エラーは 409）
            Map.entry("PERSONAL_TIMETABLE_001", HttpStatus.NOT_FOUND),       // PERSONAL_TIMETABLE_NOT_FOUND
            Map.entry("PERSONAL_TIMETABLE_010", HttpStatus.CONFLICT),        // LIMIT_EXCEEDED
            Map.entry("PERSONAL_TIMETABLE_020", HttpStatus.CONFLICT),        // NOT_DRAFT
            Map.entry("PERSONAL_TIMETABLE_021", HttpStatus.CONFLICT),        // NOT_ACTIVE
            Map.entry("PERSONAL_TIMETABLE_022", HttpStatus.CONFLICT),        // NOT_ARCHIVED
            Map.entry("PERSONAL_TIMETABLE_023", HttpStatus.CONFLICT),        // INVALID_STATUS_TRANSITION
            // F03.15 Phase 2 時限定義
            Map.entry("PERSONAL_TIMETABLE_040", HttpStatus.CONFLICT),        // PERIOD_LIMIT_EXCEEDED
            Map.entry("PERSONAL_TIMETABLE_041", HttpStatus.UNPROCESSABLE_ENTITY), // PERIOD_INVALID_TIME_RANGE
            Map.entry("PERSONAL_TIMETABLE_042", HttpStatus.UNPROCESSABLE_ENTITY), // PERIOD_NUMBER_DUPLICATED
            Map.entry("PERSONAL_TIMETABLE_043", HttpStatus.UNPROCESSABLE_ENTITY), // PERIOD_NUMBER_OUT_OF_RANGE
            Map.entry("PERSONAL_TIMETABLE_044", HttpStatus.CONFLICT),        // NOT_EDITABLE (DRAFT のみ)
            // F03.15 Phase 2 コマ
            Map.entry("PERSONAL_TIMETABLE_050", HttpStatus.CONFLICT),        // SLOT_LIMIT_EXCEEDED
            Map.entry("PERSONAL_TIMETABLE_051", HttpStatus.UNPROCESSABLE_ENTITY), // SLOT_BREAK_PERIOD_ASSIGNED
            Map.entry("PERSONAL_TIMETABLE_052", HttpStatus.UNPROCESSABLE_ENTITY), // SLOT_PERIOD_NOT_FOUND
            Map.entry("PERSONAL_TIMETABLE_053", HttpStatus.UNPROCESSABLE_ENTITY), // SLOT_WEEK_PATTERN_CONFLICT
            Map.entry("PERSONAL_TIMETABLE_054", HttpStatus.UNPROCESSABLE_ENTITY), // SLOT_WEEK_PATTERN_NOT_ENABLED
            Map.entry("PERSONAL_TIMETABLE_055", HttpStatus.UNPROCESSABLE_ENTITY), // SLOT_DUPLICATED
            Map.entry("PERSONAL_TIMETABLE_056", HttpStatus.BAD_REQUEST),     // LINK_NOT_SUPPORTED_YET (Phase 4 で対応)
            // F03.15 Phase 3 個人メモ
            Map.entry("PERSONAL_TIMETABLE_060", HttpStatus.NOT_FOUND),       // NOTE_NOT_FOUND
            Map.entry("PERSONAL_TIMETABLE_061", HttpStatus.PRECONDITION_FAILED), // NOTE_PRECONDITION_FAILED
            Map.entry("PERSONAL_TIMETABLE_062", HttpStatus.UNPROCESSABLE_ENTITY), // NOTE_UNSAFE_MARKDOWN
            Map.entry("PERSONAL_TIMETABLE_063", HttpStatus.UNPROCESSABLE_ENTITY), // NOTE_FIELD_TOO_LONG
            Map.entry("PERSONAL_TIMETABLE_064", HttpStatus.BAD_REQUEST),     // NOTE_INVALID_SLOT_KIND
            Map.entry("PERSONAL_TIMETABLE_065", HttpStatus.NOT_FOUND),       // NOTE_SLOT_NOT_OWNED (IDOR対策で404)
            Map.entry("PERSONAL_TIMETABLE_066", HttpStatus.NOT_FOUND),       // NOTE_TEAM_NOT_MEMBER (IDOR対策で404)
            // F03.15 Phase 3 カスタムフィールド
            Map.entry("PERSONAL_TIMETABLE_070", HttpStatus.NOT_FOUND),       // NOTE_FIELD_NOT_FOUND
            Map.entry("PERSONAL_TIMETABLE_071", HttpStatus.CONFLICT),        // NOTE_FIELD_LIMIT_EXCEEDED
            Map.entry("PERSONAL_TIMETABLE_072", HttpStatus.CONFLICT),        // NOTE_FIELD_LABEL_DUPLICATED
            Map.entry("PERSONAL_TIMETABLE_073", HttpStatus.UNPROCESSABLE_ENTITY), // NOTE_FIELD_INVALID_MAX_LENGTH
            // F03.15 Phase 3 添付ファイル
            Map.entry("PERSONAL_TIMETABLE_080", HttpStatus.NOT_FOUND),       // ATTACHMENT_NOT_FOUND
            Map.entry("PERSONAL_TIMETABLE_081", HttpStatus.CONFLICT),        // ATTACHMENT_LIMIT_EXCEEDED
            Map.entry("PERSONAL_TIMETABLE_082", HttpStatus.UNPROCESSABLE_ENTITY), // ATTACHMENT_SIZE_EXCEEDED
            Map.entry("PERSONAL_TIMETABLE_083", HttpStatus.UNPROCESSABLE_ENTITY), // ATTACHMENT_UNSUPPORTED_TYPE
            Map.entry("PERSONAL_TIMETABLE_084", HttpStatus.TOO_MANY_REQUESTS), // ATTACHMENT_QUOTA_EXCEEDED (429)
            Map.entry("PERSONAL_TIMETABLE_085", HttpStatus.UNPROCESSABLE_ENTITY), // ATTACHMENT_MAGIC_BYTE_MISMATCH
            Map.entry("PERSONAL_TIMETABLE_086", HttpStatus.UNPROCESSABLE_ENTITY), // ATTACHMENT_OBJECT_NOT_FOUND
            // F03.15 Phase 4 チームリンク
            Map.entry("PERSONAL_TIMETABLE_090", HttpStatus.NOT_FOUND),       // SLOT_NOT_FOUND
            Map.entry("PERSONAL_TIMETABLE_091", HttpStatus.NOT_FOUND),       // LINK_TARGET_TEAM_NOT_FOUND
            Map.entry("PERSONAL_TIMETABLE_092", HttpStatus.NOT_FOUND),       // LINK_TARGET_TIMETABLE_NOT_FOUND
            Map.entry("PERSONAL_TIMETABLE_093", HttpStatus.NOT_FOUND),       // LINK_TARGET_SLOT_NOT_FOUND
            Map.entry("PERSONAL_TIMETABLE_094", HttpStatus.FORBIDDEN),       // LINK_NOT_TEAM_MEMBER
            Map.entry("PERSONAL_TIMETABLE_095", HttpStatus.CONFLICT),        // LINK_STATUS_INVALID
            Map.entry("PERSONAL_TIMETABLE_096", HttpStatus.CONFLICT),        // LINK_POSITION_MISMATCH
            Map.entry("PERSONAL_TIMETABLE_097", HttpStatus.BAD_REQUEST),     // LINK_TIMETABLE_REQUIRED
            // F03.15 Phase 5 家族共有
            Map.entry("PERSONAL_TIMETABLE_100", HttpStatus.CONFLICT),        // SHARE_TARGET_LIMIT_EXCEEDED
            Map.entry("PERSONAL_TIMETABLE_101", HttpStatus.UNPROCESSABLE_ENTITY), // SHARE_TARGET_NOT_FAMILY_TEAM
            Map.entry("PERSONAL_TIMETABLE_102", HttpStatus.FORBIDDEN),       // SHARE_TARGET_NOT_TEAM_MEMBER
            Map.entry("PERSONAL_TIMETABLE_103", HttpStatus.NOT_FOUND),       // SHARE_TARGET_TEAM_NOT_FOUND
            Map.entry("PERSONAL_TIMETABLE_104", HttpStatus.NOT_FOUND),       // SHARE_TARGET_NOT_FOUND
            Map.entry("PERSONAL_TIMETABLE_105", HttpStatus.CONFLICT),        // SHARE_TARGET_DUPLICATED
            // F03.9 チーム時間割（認可根治Wave2: IDOR対策で 404 統一。従来 WARN 既定の 400 のまま未マップだった欠陥を根治）
            Map.entry("TIMETABLE_001", HttpStatus.NOT_FOUND),                // TIMETABLE_NOT_FOUND
            Map.entry("TIMETABLE_002", HttpStatus.NOT_FOUND),                // TERM_NOT_FOUND
            Map.entry("TIMETABLE_003", HttpStatus.NOT_FOUND),                // SLOT_NOT_FOUND
            Map.entry("TIMETABLE_004", HttpStatus.NOT_FOUND),                // CHANGE_NOT_FOUND
            // F09.5 共用施設予約（認可根治Wave5 早馬: BOLA 対策で 404 統一。従来 WARN 既定の 400 のまま
            //   未マップだったため、越境 facilityId/bookingId が「存在するが 400」で存在を漏らしていた欠陥を根治）
            Map.entry("FACILITY_001", HttpStatus.NOT_FOUND),                 // FACILITY_NOT_FOUND（越境施設は存在秘匿）
            Map.entry("FACILITY_006", HttpStatus.NOT_FOUND),                 // BOOKING_NOT_FOUND（越境予約は存在秘匿）
            // 認可監査 Wave6 ロットC: F09.5 共用施設予約の残り未登録分。
            //  - FACILITY_003/005/017 は not-found → 404
            //  - FACILITY_002/004（施設名/備品名重複）・007（予約ステータス不正）・008（時間帯重複）・
            //    019（施設が無効）は状態競合 → 409
            Map.entry("FACILITY_002", HttpStatus.CONFLICT),
            Map.entry("FACILITY_003", HttpStatus.NOT_FOUND),
            Map.entry("FACILITY_004", HttpStatus.CONFLICT),
            Map.entry("FACILITY_005", HttpStatus.NOT_FOUND),
            Map.entry("FACILITY_007", HttpStatus.CONFLICT),
            Map.entry("FACILITY_008", HttpStatus.CONFLICT),
            Map.entry("FACILITY_017", HttpStatus.NOT_FOUND),
            Map.entry("FACILITY_019", HttpStatus.CONFLICT),
            // F09.8.1 コルクボード ピン止め
            Map.entry("CORKBOARD_011", HttpStatus.FORBIDDEN),                // PIN_PERSONAL_ONLY
            Map.entry("CORKBOARD_012", HttpStatus.BAD_REQUEST),              // PIN_ARCHIVED_NOT_ALLOWED
            Map.entry("CORKBOARD_013", HttpStatus.CONFLICT),                 // PIN_LIMIT_EXCEEDED
            // F09.8 Phase A2 コルクボード詳細取得 — 設計書通り 403/404 を返す
            Map.entry("CORKBOARD_001", HttpStatus.NOT_FOUND),                // BOARD_NOT_FOUND
            Map.entry("CORKBOARD_009", HttpStatus.FORBIDDEN),                // INSUFFICIENT_PERMISSION
            // F13 ストレージクォータ統合機構（Phase 4-α）
            Map.entry("STORAGE_QUOTA_001", HttpStatus.CONFLICT),             // QUOTA_EXCEEDED (容量超過)
            Map.entry("STORAGE_QUOTA_002", HttpStatus.INTERNAL_SERVER_ERROR), // SUBSCRIPTION_NOT_FOUND
            Map.entry("STORAGE_QUOTA_003", HttpStatus.NOT_FOUND),             // PLAN_NOT_FOUND
            Map.entry("STORAGE_QUOTA_004", HttpStatus.CONFLICT),              // PLAN_CONFLICT (編集の競合)
            // F04.2 チャット（認可根治 Wave6: 閲覧・参加・投稿の認可敷設に伴う status 明示。
            //   未マップだと Severity.WARN 既定の 400 になり、403/404 の秘匿が看板倒れになる）
            Map.entry("CHAT_001", HttpStatus.NOT_FOUND),                     // CHANNEL_NOT_FOUND（不在チャンネル → 404）
            Map.entry("CHAT_002", HttpStatus.NOT_FOUND),                     // MESSAGE_NOT_FOUND（不在メッセージ → 404）
            Map.entry("CHAT_005", HttpStatus.FORBIDDEN),                     // CHANNEL_ACCESS_DENIED（非メンバーの閲覧/投稿/参加 → 403）
            Map.entry("CHAT_006", HttpStatus.FORBIDDEN),                     // MESSAGE_EDIT_DENIED（他人のメッセージ編集 → 403）
            Map.entry("CHAT_007", HttpStatus.FORBIDDEN),                     // MESSAGE_DELETE_DENIED（他人のメッセージ削除 → 403）
            Map.entry("CHAT_013", HttpStatus.FORBIDDEN),                     // ROLE_CHANGE_DENIED（権限昇格の拒否 → 403）
            // F04.2 チャット 添付ファイル（F13 Phase 4-β）
            Map.entry("CHAT_015", HttpStatus.PAYLOAD_TOO_LARGE),             // ATTACHMENT_SIZE_EXCEEDED (UX ガード 500MB 超過)
            Map.entry("CHAT_019", HttpStatus.CONFLICT),                      // ATTACHMENT_QUOTA_EXCEEDED (F13 統合クォータ超過)
            // F04.2 Phase 11 第二陣 2-β: チャンネルアイコン Pre-signed URL
            Map.entry("CHAT_022", HttpStatus.PAYLOAD_TOO_LARGE),             // ICON_SIZE_EXCEEDED (2MB 超過)
            Map.entry("CHAT_023", HttpStatus.FORBIDDEN),                     // CHANNEL_ICON_PERMISSION_DENIED (OWNER/ADMIN ではない)
            // F05.5 ファイル共有（F13 Phase 4-epsilon）
            Map.entry("FILE_SHARING_001", HttpStatus.NOT_FOUND),             // FOLDER_NOT_FOUND（IDOR 秘匿・存在隠蔽 → 404）
            Map.entry("FILE_SHARING_002", HttpStatus.NOT_FOUND),             // FILE_NOT_FOUND（IDOR 秘匿・存在隠蔽 → 404。download-url 等で 400 化を防ぐ）
            Map.entry("FILE_SHARING_007", HttpStatus.NOT_FOUND),             // LINK_NOT_FOUND（公開リンク存在秘匿 → 404。総当りに存在を漏らさない）
            Map.entry("FILE_SHARING_011", HttpStatus.GONE),                  // LINK_EXPIRED（期限切れ公開リンク → 410 Gone。マスター確定仕様）
            Map.entry("FILE_SHARING_012", HttpStatus.FORBIDDEN),             // LINK_PASSWORD_INVALID（パスワード不一致 → 403）
            Map.entry("FILE_SHARING_016", HttpStatus.CONFLICT),              // STORAGE_QUOTA_EXCEEDED (F13 統合クォータ超過)
            Map.entry("FILE_SHARING_017", HttpStatus.FORBIDDEN),             // DOWNLOAD_DISABLED（DL 禁止フラグ → 403。閲覧は通し DL URL 発行のみ拒否）
            Map.entry("FILE_SHARING_018", HttpStatus.GONE),                  // LINK_INACTIVE（手動失効した公開リンク → 410 Gone）
            Map.entry("FILE_SHARING_019", HttpStatus.FORBIDDEN),             // LINK_DOWNLOAD_NOT_ALLOWED（DL 未許可リンク → 403）
            Map.entry("FILE_SHARING_021", HttpStatus.FORBIDDEN),             // LINK_MEMBERS_ONLY_TEAM（CMP-261124-0159 非公開チームのファイルに共有リンクを発行しない → 403）
            // FILE_SHARING_020 (LINK_EXPIRY_INVALID) は Severity.WARN 既定の 400 のまま（発行時バリデーション）
            // 認可監査(Wave6 ロットG): F05.5 ファイル共有の残り未登録分。003(バージョン)/004(権限)/
            // 005(スター)/006(コメント)/008(タグ)は各 Service の findById 直後に認可チェックする実装
            // （SharedFileVersionService/FilePermissionService/SharedFileStarService/
            // SharedFileCommentService/SharedFileTagService 実測）であり、兄弟の FOLDER_NOT_FOUND/
            // FILE_NOT_FOUND と同じ存在秘匿の流儀 → 404。009(スター重複)/010(タグ重複)/
            // 013(フォルダ名重複)は状態競合 → 409。014(FILE_SIZE_EXCEEDED)/020 は
            // badRequestCases/javadoc で 400 固定済みのため触らない。015(INSUFFICIENT_PERMISSION)は
            // throw 元が存在しない未使用定数のため見送り。
            Map.entry("FILE_SHARING_003", HttpStatus.NOT_FOUND),             // VERSION_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("FILE_SHARING_004", HttpStatus.NOT_FOUND),             // PERMISSION_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("FILE_SHARING_005", HttpStatus.NOT_FOUND),             // STAR_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("FILE_SHARING_006", HttpStatus.NOT_FOUND),             // COMMENT_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("FILE_SHARING_008", HttpStatus.NOT_FOUND),             // TAG_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("FILE_SHARING_009", HttpStatus.CONFLICT),              // STAR_ALREADY_EXISTS → 409
            Map.entry("FILE_SHARING_010", HttpStatus.CONFLICT),              // TAG_ALREADY_EXISTS → 409
            Map.entry("FILE_SHARING_013", HttpStatus.CONFLICT),              // FOLDER_NAME_DUPLICATE → 409
            // F02.3 プロジェクト管理（IDOR 対策で 404 統一）
            Map.entry("TODO_001", HttpStatus.NOT_FOUND),                     // PROJECT_NOT_FOUND（IDOR 秘匿 → 404）
            // F02.3.1 TODO カスタムステータスラベル
            Map.entry("TODO_070", HttpStatus.CONFLICT),                      // LABEL_NAME_DUPLICATED
            Map.entry("TODO_071", HttpStatus.CONFLICT),                      // LABEL_LIMIT_EXCEEDED
            Map.entry("TODO_072", HttpStatus.CONFLICT),                      // LABEL_IN_USE
            Map.entry("TODO_073", HttpStatus.FORBIDDEN),                     // SYSTEM_LABEL_IMMUTABLE（書き込み禁止リソース → 403）
            Map.entry("TODO_076", HttpStatus.NOT_FOUND),                     // STATUS_LABEL_NOT_FOUND (IDOR 対策)
            // ErrorCode ステータス写像是正ロットA: TODO ドメイン残り34件（他 EP と同じ不在秘匿/状態競合の作法に揃える）
            Map.entry("TODO_007", HttpStatus.NOT_FOUND),                     // MILESTONE_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("TODO_012", HttpStatus.NOT_FOUND),                     // MILESTONE_NOT_IN_PROJECT（他プロジェクトのIDを指した越境を不在と同一視 → 404）
            Map.entry("TODO_015", HttpStatus.NOT_FOUND),                     // ASSIGNEE_NOT_FOUND（割当不在 → 404）
            Map.entry("TODO_016", HttpStatus.NOT_FOUND),                     // COMMENT_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("TODO_050", HttpStatus.NOT_FOUND),                     // SHARED_MEMO_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("TODO_060", HttpStatus.NOT_FOUND),                     // PERSONAL_MEMO_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("TODO_017", HttpStatus.FORBIDDEN),                     // COMMENT_NOT_OWNER（存在は隠さず作成者以外を拒否 → 403）
            Map.entry("TODO_051", HttpStatus.FORBIDDEN),                     // SHARED_MEMO_NOT_OWNER（存在は隠さず作成者以外を拒否 → 403）
            Map.entry("TODO_002", HttpStatus.CONFLICT),                      // PROJECT_TITLE_DUPLICATE（同名重複 → 409）
            Map.entry("TODO_003", HttpStatus.CONFLICT),                      // PROJECT_LIMIT_EXCEEDED（スコープ件数上限 → 409。SCHEDULE_KEEP_010 と同じ作法）
            Map.entry("TODO_005", HttpStatus.CONFLICT),                      // PROJECT_ALREADY_COMPLETED（状態競合 → 409）
            Map.entry("TODO_006", HttpStatus.CONFLICT),                      // PROJECT_NOT_COMPLETED（状態競合 → 409）
            Map.entry("TODO_008", HttpStatus.CONFLICT),                      // MILESTONE_TITLE_DUPLICATE（同名重複 → 409）
            Map.entry("TODO_009", HttpStatus.CONFLICT),                      // MILESTONE_LIMIT_EXCEEDED（件数上限 → 409）
            Map.entry("TODO_014", HttpStatus.CONFLICT),                      // ASSIGNEE_ALREADY_EXISTS（割当重複 → 409）
            Map.entry("TODO_019", HttpStatus.CONFLICT),                      // MILESTONE_ALREADY_COMPLETED（状態競合 → 409）
            Map.entry("TODO_020", HttpStatus.CONFLICT),                      // MAX_DEPTH_EXCEEDED（既存階層深さとの競合 → 409）
            Map.entry("TODO_022", HttpStatus.CONFLICT),                      // CHILD_LIMIT_EXCEEDED（件数上限 → 409）
            Map.entry("TODO_032", HttpStatus.CONFLICT),                      // SCHEDULE_ALREADY_LINKED（連携重複 → 409）
            Map.entry("TODO_033", HttpStatus.CONFLICT),                      // TODO_ALREADY_LINKED（連携重複 → 409）
            Map.entry("TODO_052", HttpStatus.CONFLICT),                      // SHARED_MEMO_LIMIT_EXCEEDED（件数上限 → 409）
            Map.entry("TODO_053", HttpStatus.CONFLICT),                      // SHARED_MEMO_EDIT_EXPIRED（編集可能期間経過という状態競合 → 409）
            Map.entry("TODO_090", HttpStatus.CONFLICT),                      // SHIFT_TODO_CANCELLED（取り消し済みシフトToDoの状態変更・復元という状態競合 → 409）
            // TODO_004/011/013/018/021/030/031/040/074/075/080/081/082 は入力値・組み合わせのバリデーション
            // 違反であり Severity.WARN 既定の 400 が妥当と判定、変更なし（ロットA調査で確認済み）。
            // F14.2 メンバー情報収集
            Map.entry("MEMBER_INFO_002", HttpStatus.FORBIDDEN),              // FIELD_BELONGS_TO_OTHER_TEAM
            Map.entry("MEMBER_INFO_008", HttpStatus.TOO_MANY_REQUESTS),      // REMIND_TOO_SOON
            // F15.2 マイスコープフォルダ（IDOR対策で404統一、所属なしは403）
            Map.entry("SCOPE_FOLDER_NOT_FOUND", HttpStatus.NOT_FOUND),       // フォルダ不存在 / 他ユーザーフォルダ (IDOR対策)
            Map.entry("SCOPE_FOLDER_ACCESS_DENIED", HttpStatus.FORBIDDEN),   // アクセス権限なし
            Map.entry("SCOPE_FOLDER_LIMIT_EXCEEDED", HttpStatus.CONFLICT),   // フォルダ上限超過
            Map.entry("SCOPE_FOLDER_NAME_DUPLICATE", HttpStatus.CONFLICT),   // 同名フォルダ重複
            Map.entry("SCOPE_FOLDER_NOT_MEMBER", HttpStatus.FORBIDDEN),      // スコープ非所属
            // F08.8 Phase 1 案5 修繕計画項目（IDOR 対策で 404、楽観ロック競合は 409）
            Map.entry("REPAIR_PLAN_001", HttpStatus.NOT_FOUND),              // ITEM_NOT_FOUND
            Map.entry("REPAIR_PLAN_002", HttpStatus.CONFLICT),               // ITEM_VERSION_CONFLICT
            Map.entry("REPAIR_PLAN_003", HttpStatus.BAD_REQUEST),            // INVALID_SCOPE
            // F08.8 Phase 2 シミュレーションシナリオ（保存上限・ロック・エンジンバージョン・レートリミット）
            Map.entry("REPAIR_PLAN_005", HttpStatus.CONFLICT),               // SCENARIO_LIMIT_EXCEEDED
            Map.entry("REPAIR_PLAN_006", HttpStatus.CONFLICT),               // SCENARIO_ALREADY_LOCKED
            Map.entry("REPAIR_PLAN_007", HttpStatus.CONFLICT),               // ENGINE_VERSION_MISMATCH
            Map.entry("REPAIR_PLAN_009", HttpStatus.TOO_MANY_REQUESTS),      // RATE_LIMIT_EXCEEDED
            Map.entry("REPAIR_PLAN_012", HttpStatus.UNPROCESSABLE_ENTITY),   // SIMULATION_BASELINE_STALE
            // F08.8 修繕長期計画ダッシュボード — テンプレ/モジュール判定（足軽5）
            Map.entry("REPAIR_PLAN_013", HttpStatus.UNPROCESSABLE_ENTITY),   // TEMPLATE_NOT_APARTMENT
            Map.entry("REPAIR_PLAN_014", HttpStatus.UNPROCESSABLE_ENTITY),   // MODULE_NOT_ENABLED
            // F08.7 大会基本（IDOR 対策で 404 に統一）
            Map.entry("TOUR_001", HttpStatus.NOT_FOUND),              // TOURNAMENT_NOT_FOUND (IDOR対策で404)
            // F08.7 順位UI 項目③ スコアキーパー指名（TOUR_059/060）
            Map.entry("TOUR_059", HttpStatus.FORBIDDEN),              // SCOREKEEPER_MANAGE_FORBIDDEN (管理権限不足→403)
            Map.entry("TOUR_060", HttpStatus.NOT_FOUND),              // SCOREKEEPER_NOT_FOUND (IDOR対策で404)
            // F08.7 Phase 9/9-B エントリー表・テンプレート
            Map.entry("TOUR_019", HttpStatus.NOT_FOUND),              // ENTRY_MEMBER_NOT_FOUND (IDOR対策で404)
            Map.entry("TOUR_020", HttpStatus.CONFLICT),               // ENTRY_LOCKED
            Map.entry("TOUR_021", HttpStatus.UNPROCESSABLE_ENTITY),   // USER_NOT_TEAM_MEMBER
            Map.entry("TOUR_022", HttpStatus.UNPROCESSABLE_ENTITY),   // MIN_ENTRY_COUNT_VIOLATION
            Map.entry("TOUR_023", HttpStatus.UNPROCESSABLE_ENTITY),   // MAX_ENTRY_COUNT_EXCEEDED
            Map.entry("TOUR_024", HttpStatus.NOT_FOUND),              // ENTRY_TEMPLATE_NOT_FOUND (IDOR対策で404)
            Map.entry("TOUR_025", HttpStatus.UNPROCESSABLE_ENTITY),   // MAX_TEMPLATE_COUNT_EXCEEDED
            Map.entry("TOUR_026", HttpStatus.NOT_FOUND),              // TEAM_NOT_IN_ORGANIZATION (IDOR対策で404)
            Map.entry("TOUR_027", HttpStatus.CONFLICT),               // DUPLICATE_ENTRY_MEMBER
            Map.entry("TOUR_028", HttpStatus.FORBIDDEN),              // TEMPLATE_TEAM_MISMATCH
            // F08.7.1/07 大会費用支払い（F08.2 決済基盤 再利用・薄い連結 tournament_fee）
            Map.entry("TOUR_033", HttpStatus.NOT_FOUND),              // FEE_NOT_FOUND（IDOR 対策で 404）
            Map.entry("TOUR_034", HttpStatus.FORBIDDEN),              // FEE_MANAGE_FORBIDDEN
            Map.entry("TOUR_035", HttpStatus.FORBIDDEN),              // FEE_PAY_FORBIDDEN
            Map.entry("TOUR_036", HttpStatus.UNPROCESSABLE_ENTITY),  // FEE_PAYMENT_ITEM_SCOPE_MISMATCH
            Map.entry("TOUR_037", HttpStatus.FORBIDDEN),              // FEE_TEAM_NOT_TARGET
            // F08.7.1/03 リーグ・ピラミッド＋昇降格移籍（league_transfer §7）
            Map.entry("TOUR_038", HttpStatus.NOT_FOUND),              // LEAGUE_TRANSFER_NOT_FOUND（IDOR 対策で 404）
            Map.entry("TOUR_039", HttpStatus.FORBIDDEN),              // LEAGUE_TRANSFER_DISPATCH_FORBIDDEN
            Map.entry("TOUR_040", HttpStatus.FORBIDDEN),              // LEAGUE_TRANSFER_RESPOND_FORBIDDEN
            Map.entry("TOUR_041", HttpStatus.FORBIDDEN),              // LEAGUE_TRANSFER_VIEW_FORBIDDEN
            Map.entry("TOUR_042", HttpStatus.UNPROCESSABLE_ENTITY),   // LEAGUE_TRANSFER_TARGET_NOT_RESOLVABLE
            Map.entry("TOUR_043", HttpStatus.UNPROCESSABLE_ENTITY),   // LEAGUE_TRANSFER_TEAM_NOT_IN_SLOT
            Map.entry("TOUR_044", HttpStatus.CONFLICT),               // LEAGUE_TRANSFER_ALREADY_DISPATCHED
            Map.entry("TOUR_045", HttpStatus.CONFLICT),               // LEAGUE_TRANSFER_NOT_DISPATCHED
            // F08.7.1/05 試合メンバー表（roster）— 採番衝突回避で 046-050 に再配置（旧 038-042）
            Map.entry("TOUR_046", HttpStatus.FORBIDDEN),              // ROSTER_TEAM_NOT_IN_MATCH（対戦当事者でない）
            Map.entry("TOUR_047", HttpStatus.FORBIDDEN),              // ROSTER_EDIT_FORBIDDEN（自チーム ADMIN/DEPUTY 限定）
            Map.entry("TOUR_048", HttpStatus.CONFLICT),               // ROSTER_DEADLINE_PASSED（締切後ロック・409）
            Map.entry("TOUR_049", HttpStatus.FORBIDDEN),              // ROSTER_MANAGE_FORBIDDEN（主催組織 ADMIN 限定）
            Map.entry("TOUR_050", HttpStatus.NOT_FOUND),              // UNIFORM_SET_NOT_FOUND（IDOR 対策で 404）
            Map.entry("TOUR_064", HttpStatus.CONFLICT),               // ROSTER_PLAYER_ALREADY_REGISTERED（相手チームが提出済みの選手・409）
            Map.entry("TOUR_051", HttpStatus.NOT_FOUND),              // SUBMISSION_REQ_NOT_FOUND（IDOR 対策で 404）
            Map.entry("TOUR_052", HttpStatus.FORBIDDEN),              // SUBMISSION_REQ_MANAGE_FORBIDDEN
            Map.entry("TOUR_053", HttpStatus.FORBIDDEN),              // SUBMISSION_REQ_VIEW_FORBIDDEN
            Map.entry("TOUR_054", HttpStatus.FORBIDDEN),              // SUBMISSION_SUBMIT_FORBIDDEN
            Map.entry("TOUR_055", HttpStatus.UNPROCESSABLE_ENTITY),   // SUBMISSION_TEAM_NOT_TARGET
            Map.entry("TOUR_056", HttpStatus.UNPROCESSABLE_ENTITY),   // SUBMISSION_DEADLINE_PASSED
            Map.entry("TOUR_057", HttpStatus.UNPROCESSABLE_ENTITY),   // SUBMISSION_PAYMENT_REQUIRED
            Map.entry("TOUR_058", HttpStatus.UNPROCESSABLE_ENTITY),   // SUBMISSION_TEMPLATE_SCOPE_MISMATCH
            // F17.1 村機能 Phase 1（B2 村CRUD / B3 メンバーシップ / B4 ニックネーム / B5 村作成申請）統合
            Map.entry("VILLAGE_001", HttpStatus.NOT_FOUND),            // VILLAGE_NOT_FOUND（IDOR 対策で 404）
            // VILLAGE_UNLISTED: UNLISTED 村は検索結果から意図的に除外され「存在を隠す」設計。
            // 403 だと不在（VILLAGE_001）の 404 との差で非公開村の実在が漏れ、隠す設計のものだけが
            // 存在オラクルになっていた。越境の存在秘匿で 404 固定。
            // （PUBLIC 村の VILLAGE_024 MODERATION_FORBIDDEN は、公開村が検索で誰でも見つけられ
            //   存在自体が公開情報であるため 403 のままが正しい。ここに巻き込まないこと）
            Map.entry("VILLAGE_002", HttpStatus.NOT_FOUND),            // VILLAGE_UNLISTED（非公開村の存在秘匿で 404）
            Map.entry("VILLAGE_006", HttpStatus.CONFLICT),             // ALREADY_MEMBER
            Map.entry("VILLAGE_007", HttpStatus.NOT_FOUND),            // NOT_MEMBER（IDOR 対策で 404）
            Map.entry("VILLAGE_008", HttpStatus.CONFLICT),             // NICKNAME_TAKEN
            Map.entry("VILLAGE_010", HttpStatus.TOO_MANY_REQUESTS),    // CREATION_REQUEST_THROTTLED
            Map.entry("VILLAGE_011", HttpStatus.TOO_MANY_REQUESTS),    // NICKNAME_CHANGE_THROTTLED
            Map.entry("VILLAGE_012", HttpStatus.TOO_MANY_REQUESTS),    // PARTICIPATION_LIMIT_EXCEEDED
            Map.entry("VILLAGE_014", HttpStatus.UNPROCESSABLE_ENTITY), // GUIDELINE_NOT_AGREED
            Map.entry("VILLAGE_015", HttpStatus.FORBIDDEN),            // REPRESENT_FORBIDDEN
            Map.entry("VILLAGE_016", HttpStatus.FORBIDDEN),            // SUBJECT_NOT_MEMBER
            Map.entry("VILLAGE_017", HttpStatus.CONFLICT),             // HEADMAN_CANNOT_LEAVE
            Map.entry("VILLAGE_018", HttpStatus.CONFLICT),             // VERSION_CONFLICT
            Map.entry("VILLAGE_019", HttpStatus.CONFLICT),             // VILLAGE_JOIN_REQUIRES_APPROVAL
            Map.entry("VILLAGE_022", HttpStatus.FORBIDDEN),            // NEW_ACCOUNT_RESTRICTED
            Map.entry("VILLAGE_024", HttpStatus.FORBIDDEN),            // MODERATION_FORBIDDEN
            Map.entry("VILLAGE_025", HttpStatus.CONFLICT),             // JOIN_RATE_EXCEEDED
            Map.entry("VILLAGE_027", HttpStatus.CONFLICT),             // VILLAGE_ALREADY_ARCHIVED
            Map.entry("VILLAGE_028", HttpStatus.UNPROCESSABLE_ENTITY), // NICKNAME_INVALID
            Map.entry("VILLAGE_031", HttpStatus.FORBIDDEN),            // MEMBER_BANNED
            Map.entry("VILLAGE_032", HttpStatus.NOT_FOUND),            // CREATION_REQUEST_NOT_FOUND
            Map.entry("VILLAGE_033", HttpStatus.CONFLICT),             // CREATION_REQUEST_ALREADY_REVIEWED
            Map.entry("VILLAGE_034", HttpStatus.FORBIDDEN),            // CREATION_REQUEST_REJECTED
            Map.entry("VILLAGE_035", HttpStatus.CONFLICT),             // CREATION_REQUEST_SLUG_TAKEN
            Map.entry("VILLAGE_036", HttpStatus.FORBIDDEN),            // OFFICIAL_VILLAGE_FORBIDDEN
            Map.entry("VILLAGE_037", HttpStatus.FORBIDDEN),            // VILLAGE_CREATE_FORBIDDEN
            // F17.1 Phase 1 B6 — 村参加申請（VILLAGE_038〜041）
            Map.entry("VILLAGE_038", HttpStatus.NOT_FOUND),            // VILLAGE_JOIN_REQUEST_NOT_FOUND
            Map.entry("VILLAGE_039", HttpStatus.CONFLICT),             // VILLAGE_JOIN_REQUEST_PENDING_DUPLICATE
            Map.entry("VILLAGE_040", HttpStatus.CONFLICT),             // VILLAGE_JOIN_REQUEST_ALREADY_REVIEWED
            Map.entry("VILLAGE_041", HttpStatus.UNPROCESSABLE_ENTITY), // VILLAGE_FREE_VILLAGE_DIRECT_JOIN
            // F17.1 Phase 1 B7 — 通報 + モデレーション（設計書 §10 予約 VILLAGE_009/026 + 追加 VILLAGE_042/043）
            Map.entry("VILLAGE_009", HttpStatus.TOO_MANY_REQUESTS),    // VILLAGE_REPORT_RATE_LIMITED
            Map.entry("VILLAGE_026", HttpStatus.UNPROCESSABLE_ENTITY), // VILLAGE_REPORT_INVALID_TARGET
            Map.entry("VILLAGE_042", HttpStatus.NOT_FOUND),            // VILLAGE_REPORT_NOT_FOUND（IDOR 対策で 404）
            Map.entry("VILLAGE_043", HttpStatus.CONFLICT),             // VILLAGE_REPORT_ALREADY_RESOLVED
            // F17.1 Phase 1 B8 — お気に入り村ピン留め（VILLAGE_013 + VILLAGE_044/045/047）
            Map.entry("VILLAGE_013", HttpStatus.UNPROCESSABLE_ENTITY), // VILLAGE_PIN_LIMIT_EXCEEDED
            Map.entry("VILLAGE_044", HttpStatus.NOT_FOUND),            // VILLAGE_PIN_NOT_FOUND
            Map.entry("VILLAGE_045", HttpStatus.CONFLICT),             // VILLAGE_PIN_ALREADY_EXISTS
            Map.entry("VILLAGE_047", HttpStatus.UNPROCESSABLE_ENTITY), // VILLAGE_PIN_ORDER_MISMATCH
            // F17.1 Phase 1 B9 — 井戸端会議 + 投稿主体一覧（VILLAGE_048〜050）
            Map.entry("VILLAGE_048", HttpStatus.FORBIDDEN),            // VILLAGE_POSTING_IDENTITY_FORBIDDEN
            Map.entry("VILLAGE_049", HttpStatus.NOT_FOUND),            // VILLAGE_LOBBY_NOT_FOUND
            Map.entry("VILLAGE_050", HttpStatus.INTERNAL_SERVER_ERROR),// VILLAGE_LOBBY_CHANNEL_INIT_FAILED
            // F17.1 Phase 1 B10 — 村内検索 + ダッシュボード集約（VILLAGE_051）
            Map.entry("VILLAGE_051", HttpStatus.UNPROCESSABLE_ENTITY), // VILLAGE_SEARCH_INVALID_QUERY
            // F17 Phase 2 U3 — 村代表委任（VILLAGE_052〜055）
            Map.entry("VILLAGE_052", HttpStatus.NOT_FOUND),            // REPRESENTATIVE_NOT_FOUND
            Map.entry("VILLAGE_053", HttpStatus.CONFLICT),             // REPRESENTATIVE_ALREADY_GRANTED
            Map.entry("VILLAGE_054", HttpStatus.UNPROCESSABLE_ENTITY), // REPRESENTATIVE_NOT_TEAM_OR_ORG_MEMBERSHIP
            Map.entry("VILLAGE_055", HttpStatus.UNPROCESSABLE_ENTITY), // REPRESENTATIVE_USER_NOT_IN_SUBJECT
            // F17 Phase 2 U4 — 歳時記カレンダー（VILLAGE_056〜058）
            Map.entry("VILLAGE_056", HttpStatus.NOT_FOUND),            // CALENDAR_EVENT_NOT_FOUND
            Map.entry("VILLAGE_057", HttpStatus.UNPROCESSABLE_ENTITY), // CALENDAR_EVENT_INVALID_DATE_RANGE
            Map.entry("VILLAGE_058", HttpStatus.UNPROCESSABLE_ENTITY), // CALENDAR_EVENT_INVALID_COLOR
            // F17 Phase 2 U5 — お祭り（VILLAGE_059〜062）
            Map.entry("VILLAGE_059", HttpStatus.NOT_FOUND),            // FESTIVAL_NOT_FOUND
            Map.entry("VILLAGE_060", HttpStatus.UNPROCESSABLE_ENTITY), // FESTIVAL_INVALID_PERIOD
            Map.entry("VILLAGE_061", HttpStatus.UNPROCESSABLE_ENTITY), // FESTIVAL_INVALID_COLOR
            Map.entry("VILLAGE_062", HttpStatus.CONFLICT),             // FESTIVAL_ALREADY_ENDED
            // F17 Phase 2 U6 — 練習試合・審判募集（VILLAGE_063〜068）
            Map.entry("VILLAGE_063", HttpStatus.NOT_FOUND),            // MATCH_RECRUIT_NOT_FOUND
            Map.entry("VILLAGE_064", HttpStatus.CONFLICT),             // MATCH_RECRUIT_NOT_OPEN
            Map.entry("VILLAGE_065", HttpStatus.UNPROCESSABLE_ENTITY), // MATCH_RECRUIT_TIME_INVALID
            Map.entry("VILLAGE_066", HttpStatus.NOT_FOUND),            // MATCH_APPLICATION_NOT_FOUND
            Map.entry("VILLAGE_067", HttpStatus.CONFLICT),             // MATCH_APPLICATION_DUPLICATE
            Map.entry("VILLAGE_068", HttpStatus.UNPROCESSABLE_ENTITY), // MATCH_APPLICATION_INVALID_STATUS

            // F17 Phase 3-β — 寄合（VILLAGE_069〜074）
            Map.entry("VILLAGE_069", HttpStatus.NOT_FOUND),            // MEETUP_NOT_FOUND
            Map.entry("VILLAGE_070", HttpStatus.CONFLICT),             // MEETUP_ALREADY_CONFIRMED
            Map.entry("VILLAGE_071", HttpStatus.CONFLICT),             // MEETUP_INVALID_STATUS
            Map.entry("VILLAGE_072", HttpStatus.NOT_FOUND),            // CANDIDATE_DATE_NOT_FOUND
            Map.entry("VILLAGE_073", HttpStatus.CONFLICT),             // VOTE_DUPLICATE
            Map.entry("VILLAGE_074", HttpStatus.FORBIDDEN),            // MEETUP_NOT_MEMBER
            // F17 Phase 3-β-E — 村ニュースレター（VILLAGE_078〜080）
            Map.entry("VILLAGE_078", HttpStatus.NOT_FOUND),            // NEWSLETTER_NOT_FOUND
            Map.entry("VILLAGE_079", HttpStatus.CONFLICT),             // NEWSLETTER_ALREADY_OPTED_OUT
            Map.entry("VILLAGE_080", HttpStatus.CONFLICT),             // NEWSLETTER_NOT_OPTED_OUT
            // F17.1 村掲示板グローバル方式 — 掲示板閲覧認可（VILLAGE_081）
            Map.entry("VILLAGE_081", HttpStatus.FORBIDDEN),            // VILLAGE_BULLETIN_VIEW_FORBIDDEN
            // F17.1 村掲示板グローバル方式 — モデレーション認可（VILLAGE_082）
            Map.entry("VILLAGE_082", HttpStatus.FORBIDDEN),            // VILLAGE_BULLETIN_MODERATE_FORBIDDEN
            // F17.1 村長コンソール + 募集カテゴリマスタ（VILLAGE_083〜086）
            Map.entry("VILLAGE_083", HttpStatus.NOT_FOUND),             // RECRUIT_CATEGORY_NOT_FOUND（IDOR 対策で 404）
            Map.entry("VILLAGE_084", HttpStatus.CONFLICT),              // RECRUIT_CATEGORY_NAME_DUPLICATED
            Map.entry("VILLAGE_085", HttpStatus.UNPROCESSABLE_ENTITY),  // RECRUIT_CATEGORY_LIMIT_EXCEEDED
            Map.entry("VILLAGE_086", HttpStatus.CONFLICT),              // RECRUIT_CATEGORY_IN_USE
            // F17.1 ②-4 村ニュースレター コメント/タグ/公開一覧 API（VILLAGE_088〜092）
            Map.entry("VILLAGE_088", HttpStatus.NOT_FOUND),             // NEWSLETTER_ISSUE_NOT_FOUND（IDOR 対策で 404 秘匿）
            Map.entry("VILLAGE_089", HttpStatus.CONFLICT),             // NEWSLETTER_ISSUE_VERSION_CONFLICT（楽観ロック）
            Map.entry("VILLAGE_090", HttpStatus.NOT_FOUND),             // NEWSLETTER_TAG_NOT_FOUND
            Map.entry("VILLAGE_091", HttpStatus.CONFLICT),             // NEWSLETTER_TAG_IN_USE
            Map.entry("VILLAGE_092", HttpStatus.CONFLICT),             // NEWSLETTER_TAG_DUPLICATE
            Map.entry("VILLAGE_093", HttpStatus.CONFLICT),             // NEWSLETTER_TAG_VERSION_CONFLICT（タグ楽観ロック）

            // F17.2 Wave1 ②寄合後半戦・④年輪（VILLAGE_094〜096 / VILLAGE_101）
            Map.entry("VILLAGE_094", HttpStatus.CONFLICT),             // MEETUP_NOT_CONFIRMED（PLANNING 中の出欠）
            Map.entry("VILLAGE_095", HttpStatus.CONFLICT),             // MEETUP_TODO_ALREADY_CLAIMED（割当済み claim）
            Map.entry("VILLAGE_096", HttpStatus.FORBIDDEN),            // MEETUP_TODO_NOT_ASSIGNEE（非手挙げ者の complete/release）
            Map.entry("VILLAGE_101", HttpStatus.FORBIDDEN),            // CALENDAR_LOG_FORBIDDEN（年輪の他人削除）
            // F17.2 Wave2 ③祭の参加レイヤー（VILLAGE_097・098・102）
            Map.entry("VILLAGE_097", HttpStatus.CONFLICT),             // FESTIVAL_RSVP_NOT_OPEN（SCHEDULED/ACTIVE 以外の RSVP）
            Map.entry("VILLAGE_098", HttpStatus.CONFLICT),             // FESTIVAL_LIVE_NOT_ACTIVE（ACTIVE 以外の実況タグ）
            Map.entry("VILLAGE_102", HttpStatus.CONFLICT),             // FESTIVAL_LIVE_POST_DUPLICATE（実況の二重タグ）
            // F17.2 追補 — 寄合定員（VILLAGE_103）
            Map.entry("VILLAGE_103", HttpStatus.CONFLICT),             // MEETUP_CAPACITY_FULL（満席で新規 GOING を拒否）
            // F17.3 村憲章（VILLAGE_104〜108）
            Map.entry("VILLAGE_104", HttpStatus.NOT_FOUND),           // CHARTER_ARTICLE_NOT_FOUND（IDOR 対策で 404 秘匿）
            Map.entry("VILLAGE_105", HttpStatus.CONFLICT),            // CHARTER_ARTICLE_VERSION_CONFLICT（層1 楽観ロック）
            Map.entry("VILLAGE_106", HttpStatus.CONFLICT),            // CHARTER_ORDER_VERSION_CONFLICT（層2 楽観ロック・PATCH order）
            Map.entry("VILLAGE_107", HttpStatus.NOT_FOUND),           // CHARTER_DRAFTER_NOT_FOUND（IDOR 対策で 404 秘匿）
            Map.entry("VILLAGE_108", HttpStatus.CONFLICT),            // CHARTER_DRAFTER_DUPLICATE（二重策定者登録）

            // F17 Phase 3-β — 村史（VILLAGE_075）
            Map.entry("VILLAGE_075", HttpStatus.NOT_FOUND),            // CHRONICLE_NOT_FOUND
            // F17 Phase 3-β — ご縁スコア（VILLAGE_076）
            Map.entry("VILLAGE_076", HttpStatus.NOT_FOUND),            // SERENDIPITY_NOT_FOUND
            // F17 Phase 3-β — 巡礼（VILLAGE_077）
            Map.entry("VILLAGE_077", HttpStatus.NOT_FOUND),            // PILGRIMAGE_NOT_FOUND
            // F17.2 Wave3 ⑤相性表示・⑥所属村一覧（VILLAGE_099〜100）
            Map.entry("VILLAGE_099", HttpStatus.NOT_FOUND),            // AFFINITY_NOT_PUBLIC_VILLAGE（内部予約・通常は 404 存在秘匿）
            Map.entry("VILLAGE_100", HttpStatus.FORBIDDEN),            // PROFILE_VILLAGES_FORBIDDEN（0件は一律 403・§9.4）

            // F18 個人ポイントカードウォレット（設計書 §6.3 整合）
            Map.entry("POINT_CARD_001", HttpStatus.FORBIDDEN),         // WALLET_NOT_ENABLED
            Map.entry("POINT_CARD_002", HttpStatus.BAD_REQUEST),       // INVALID_BARCODE_VALUE（Severity.WARN 既定と同じだが明示）
            Map.entry("POINT_CARD_003", HttpStatus.CONFLICT),          // CARD_LIMIT_EXCEEDED
            Map.entry("POINT_CARD_004", HttpStatus.CONFLICT),          // GROUP_LIMIT_EXCEEDED
            Map.entry("POINT_CARD_005", HttpStatus.CONFLICT),          // GROUP_ITEM_LIMIT_EXCEEDED
            Map.entry("POINT_CARD_006", HttpStatus.NOT_FOUND),         // CARD_NOT_FOUND（IDOR 対策で 403→404）
            Map.entry("POINT_CARD_007", HttpStatus.NOT_FOUND),         // PROVIDER_NOT_FOUND
            Map.entry("POINT_CARD_008", HttpStatus.TOO_MANY_REQUESTS), // RATE_LIMIT_EXCEEDED
            Map.entry("POINT_CARD_009", HttpStatus.UNAUTHORIZED),      // BIOMETRIC_REQUIRED
            // F18 Phase 2 第二陣 2B — 自店プロバイダー CRUD（POINT_CARD_010〜011）
            Map.entry("POINT_CARD_010", HttpStatus.CONFLICT),          // PROVIDER_LIMIT_EXCEEDED (20 個超過)
            Map.entry("POINT_CARD_011", HttpStatus.NOT_FOUND),         // PROVIDER_NOT_OWNED (IDOR 対策で 404)
            // F18 Phase 2 第二陣 2C — スタンプ押印（POINT_CARD_012〜014）
            Map.entry("POINT_CARD_012", HttpStatus.BAD_REQUEST),       // STAMP_INVALID_PROVIDER
            Map.entry("POINT_CARD_013", HttpStatus.BAD_REQUEST),       // STAMP_INVALID_PROVIDER_TYPE
            Map.entry("POINT_CARD_014", HttpStatus.BAD_REQUEST),       // STAMP_DELTA_ZERO
            // F18 Phase 3 — 残高型（POINT_CARD_015〜018）
            Map.entry("POINT_CARD_015", HttpStatus.BAD_REQUEST),       // BALANCE_INVALID_PROVIDER_TYPE
            Map.entry("POINT_CARD_016", HttpStatus.BAD_REQUEST),       // BALANCE_DELTA_ZERO
            Map.entry("POINT_CARD_017", HttpStatus.BAD_REQUEST),       // INSUFFICIENT_BALANCE
            Map.entry("POINT_CARD_018", HttpStatus.CONFLICT),          // BALANCE_LIMIT_EXCEEDED
            // F18 Phase 3 第二陣 2A — QR 自動特定（一時トークン）
            Map.entry("POINT_CARD_019", HttpStatus.NOT_FOUND),         // TOKEN_NOT_FOUND
            // F18 Phase 3 第二陣 2B — 残高型 REFUND 超過
            Map.entry("POINT_CARD_020", HttpStatus.CONFLICT),          // REFUND_EXCEEDS_ORIGINAL
            // F18 Phase 4 第三陣 S3 — 同義語管理 UI
            Map.entry("POINT_CARD_021", HttpStatus.CONFLICT),          // SYNONYM_DUPLICATE
            // F18 Phase 5 — 残高 Permission 駆動化（POINT_CARD_022〜023）
            Map.entry("POINT_CARD_022", HttpStatus.FORBIDDEN),         // BALANCE_OPERATE_PERMISSION_REQUIRED
            Map.entry("POINT_CARD_023", HttpStatus.FORBIDDEN),         // BALANCE_REFUND_PERMISSION_REQUIRED
            // F18 SELF_ISSUED_BALANCE 凍結（資金決済法対応・2026-05-17 マスター御裁可）
            Map.entry("POINT_CARD_024", HttpStatus.SERVICE_UNAVAILABLE), // BALANCE_SERVICE_DISABLED
            // F02.9 お気に入りウィジェット
            Map.entry("FAV_001", HttpStatus.CONFLICT),                  // ALREADY_REGISTERED（重複登録）
            Map.entry("FAV_002", HttpStatus.UNPROCESSABLE_ENTITY),      // LIMIT_EXCEEDED（上限20件超過）
            Map.entry("FAV_003", HttpStatus.NOT_FOUND),                 // ENTITY_NOT_FOUND（IDOR対策で404）
            Map.entry("FAV_004", HttpStatus.FORBIDDEN),                 // ACCESS_DENIED（他ユーザーお気に入り）
            Map.entry("FAV_005", HttpStatus.BAD_REQUEST),               // INVALID_ENTITY_TYPE
            Map.entry("FAV_006", HttpStatus.BAD_REQUEST),               // INVALID_ENTITY_ID
            // F09.17 Phase 11-a モデレーション (AD_CAMPAIGN_NOT_FOUND は §1 Campaign 域で定義済)
            Map.entry("AD_CAMPAIGN_NOT_REVIEWABLE", HttpStatus.BAD_REQUEST),  // 審査対象外状態
            Map.entry("AD_CAMPAIGN_ALREADY_BLOCKED", HttpStatus.CONFLICT),    // 既に BLOCKED
            // F09.17 残課題 3 UNBLOCK
            Map.entry("AD_CAMPAIGN_NOT_UNBLOCKABLE", HttpStatus.BAD_REQUEST), // status != BLOCKED で UNBLOCK 試行
            // F01.10 履歴書・職務経歴書
            Map.entry("RESUME_001", HttpStatus.NOT_FOUND),            // RESUME_NOT_FOUND（IDOR 対策で 404）
            Map.entry("RESUME_006", HttpStatus.PAYLOAD_TOO_LARGE),    // PHOTO_SIZE_EXCEEDED (413)
            Map.entry("RESUME_007", HttpStatus.UNSUPPORTED_MEDIA_TYPE), // PHOTO_UNSUPPORTED_FORMAT (415)
            Map.entry("RESUME_008", HttpStatus.TOO_MANY_REQUESTS),    // EXPORT_RATE_LIMITED (429)
            Map.entry("RESUME_009", HttpStatus.INTERNAL_SERVER_ERROR), // REPORT_GENERATION_FAILED (500)
            Map.entry("RESUME_010", HttpStatus.CONFLICT),             // OPTIMISTIC_LOCK_CONFLICT (409)
            // F05.1 掲示板
            Map.entry("BULLETIN_001", HttpStatus.NOT_FOUND),          // CATEGORY_NOT_FOUND
            Map.entry("BULLETIN_002", HttpStatus.NOT_FOUND),          // THREAD_NOT_FOUND
            Map.entry("BULLETIN_003", HttpStatus.NOT_FOUND),          // REPLY_NOT_FOUND
            Map.entry("BULLETIN_004", HttpStatus.LOCKED),             // THREAD_LOCKED (423)
            Map.entry("BULLETIN_005", HttpStatus.CONFLICT),           // THREAD_ARCHIVED (409)
            Map.entry("BULLETIN_006", HttpStatus.FORBIDDEN),          // INSUFFICIENT_POST_ROLE
            Map.entry("BULLETIN_007", HttpStatus.NOT_FOUND),          // ATTACHMENT_NOT_FOUND
            Map.entry("BULLETIN_008", HttpStatus.NOT_FOUND),          // REACTION_NOT_FOUND
            Map.entry("BULLETIN_009", HttpStatus.CONFLICT),           // DUPLICATE_REACTION
            Map.entry("BULLETIN_010", HttpStatus.CONFLICT),           // DUPLICATE_CATEGORY_NAME
            Map.entry("BULLETIN_011", HttpStatus.FORBIDDEN),          // NOT_AUTHOR
            Map.entry("BULLETIN_013", HttpStatus.BAD_REQUEST),        // INVALID_EMOJI
            Map.entry("BULLETIN_014", HttpStatus.FORBIDDEN),          // SAFETY_THREAD_DELETE_FORBIDDEN
            // F05.1 保管庫フォルダ
            Map.entry("BULLETIN_016", HttpStatus.NOT_FOUND),          // ARCHIVE_FOLDER_NOT_FOUND
            Map.entry("BULLETIN_017", HttpStatus.BAD_REQUEST),        // ARCHIVE_FOLDER_DEPTH_EXCEEDED
            Map.entry("BULLETIN_018", HttpStatus.BAD_REQUEST),        // ARCHIVE_FOLDER_CYCLE
            Map.entry("BULLETIN_019", HttpStatus.CONFLICT),           // ARCHIVE_FOLDER_LIMIT_EXCEEDED
            // ARCHIVE_FOLDER_SCOPE_MISMATCH: 他スコープのフォルダ ID を指した越境。不在（BULLETIN_016）が
            // 404 なので、越境を 409 にすると応答差から他テナントのフォルダ UUID の実在が判別できる
            // （存在オラクル）。PARKING_020 起点の「越境は存在秘匿で 404」の流儀に揃えて 404 固定。
            Map.entry("BULLETIN_020", HttpStatus.NOT_FOUND),          // ARCHIVE_FOLDER_SCOPE_MISMATCH（越境の存在秘匿で 404）
            Map.entry("BULLETIN_021", HttpStatus.CONFLICT),           // THREAD_NOT_ARCHIVED
            // F21.1 §5.5 FAQ駆動GEO（FAQ_001〜005 はバリデーション = Severity.WARN 既定 400 / FAQ_010 は IDOR 対策で 404）
            Map.entry("FAQ_010", HttpStatus.NOT_FOUND),               // 対象チーム / 組織が存在しない（IDOR 対策で 404）
            // F22.1 横スワイプ・ダッシュボード scope-tabs（02_api_design.md §4）
            Map.entry("SCOPE_TAB_001", HttpStatus.FORBIDDEN),         // 非所属スコープ混入 → 全体拒否
            Map.entry("SCOPE_TAB_002", HttpStatus.BAD_REQUEST),      // sortOrder 重複 / 範囲外
            Map.entry("SCOPE_TAB_003", HttpStatus.BAD_REQUEST),      // scopeType 不正
            Map.entry("SCOPE_TAB_004", HttpStatus.NOT_FOUND),         // フォルダ不在 / 他人所有（存在隠蔽）
            // F22.1 市（Market）（02_api_design.md §8）
            Map.entry("MARKET_001", HttpStatus.BAD_REQUEST),         // 地域コード不正 / 不整合
            Map.entry("MARKET_002", HttpStatus.BAD_REQUEST),         // フレンド宛先 0 件
            Map.entry("MARKET_003", HttpStatus.FORBIDDEN),           // フレンド未成立チームを宛先指定
            Map.entry("MARKET_004", HttpStatus.FORBIDDEN),           // 他チーム所有フォルダを宛先指定
            Map.entry("MARKET_005", HttpStatus.BAD_REQUEST),         // FRIEND_TEAMS_ONLY × distribution_targets 併用
            Map.entry("MARKET_006", HttpStatus.BAD_REQUEST),         // 個人札の決済/受領者指定はPhase 5まで禁止
            Map.entry("MARKET_007", HttpStatus.FORBIDDEN),           // 個人札主本人の自己応募
            Map.entry("MARKET_008", HttpStatus.BAD_REQUEST),         // 個人札の公開/フレンド限定はPhase 4まで禁止
            Map.entry("MARKET_404", HttpStatus.NOT_FOUND),           // 非公開 / 不在の札（存在秘匿）
            // F03.11 / F22.1 募集枠 公開（publish）時の配信対象検証
            //   いずれも「入力不備」であり 400（MARKET_002 と対称）。未登録だと Severity.ERROR 既定の 500 になり、
            //   PUBLIC 札の publish 失敗がフロントへ 500 として漏れる（実機 CRUD E2E で発覚）ため明示登録する。
            Map.entry("RECRUITMENT_204", HttpStatus.BAD_REQUEST),    // 配信対象 0 件（EMPTY_DISTRIBUTION_TARGETS）
            Map.entry("RECRUITMENT_207", HttpStatus.BAD_REQUEST),    // visibility と配信対象の不整合（VISIBILITY_TARGETS_INCONSISTENT）
            // F04.11 統合通知インボックス（02_api_design.md §3.6）
            Map.entry("INBOX_LABEL_NOT_FOUND", HttpStatus.NOT_FOUND),           // ラベル不在 / 他人ラベル（IDOR 秘匿）
            Map.entry("INBOX_SOURCE_NOT_FOUND", HttpStatus.NOT_FOUND),          // triage 対象通知が不在 / 本人宛てでない
            Map.entry("INBOX_LABEL_NAME_DUPLICATE", HttpStatus.CONFLICT),       // 現役同名ラベル
            Map.entry("INBOX_LABEL_LIMIT_EXCEEDED", HttpStatus.UNPROCESSABLE_ENTITY),    // ラベル 20 件上限超過
            Map.entry("INBOX_LABEL_PER_ITEM_EXCEEDED", HttpStatus.UNPROCESSABLE_ENTITY),  // 1 通知 10 ラベル上限超過
            // F22.1 謝礼決済 Connect / エスクロー（02_api_design.md §7）
            //   Severity 既定（WARN=400 / ERROR=500）では設計の 403/404/409/422 を満たせないため明示登録する（#1279 前科）。
            Map.entry("PAYMENT_C001", HttpStatus.FORBIDDEN),                  // 認可エラー / IDOR
            Map.entry("PAYMENT_C002", HttpStatus.NOT_FOUND),                 // escrow / connect 不在・scope 不一致で秘匿
            Map.entry("PAYMENT_C010", HttpStatus.UNPROCESSABLE_ENTITY),      // PRICE_REQUIRED
            Map.entry("PAYMENT_C011", HttpStatus.UNPROCESSABLE_ENTITY),      // PAYEE_REQUIRED
            Map.entry("PAYMENT_C012", HttpStatus.UNPROCESSABLE_ENTITY),      // PAYEE_USER_REQUIRED
            Map.entry("PAYMENT_C013", HttpStatus.UNPROCESSABLE_ENTITY),      // PAYEE_NOT_IN_SCOPE
            Map.entry("PAYMENT_C020", HttpStatus.CONFLICT),                  // ALREADY_REFUNDED
            Map.entry("PAYMENT_C021", HttpStatus.UNPROCESSABLE_ENTITY),      // REFUND_AMOUNT_EXCEEDS
            Map.entry("PAYMENT_C030", HttpStatus.CONFLICT),                  // ONBOARDING_NOT_READY
            Map.entry("PAYMENT_C040", HttpStatus.BAD_REQUEST),               // WEBHOOK_SIGNATURE_INVALID
            Map.entry("PAYMENT_C041", HttpStatus.CONFLICT),                  // AUTHORIZATION_FAILED
            Map.entry("PAYMENT_C042", HttpStatus.CONFLICT),                  // INVALID_ESCROW_STATE（払出不能状態）
            Map.entry("PAYMENT_C043", HttpStatus.CONFLICT),                  // CAPTURE_FAILED（払出失敗）
            Map.entry("PAYMENT_C044", HttpStatus.CONFLICT),                  // AUTHORIZATION_NOT_CONFIRMED（札主 confirm 前の capture 拒否・第一陣）
            Map.entry("PAYMENT_C060", HttpStatus.UNPROCESSABLE_ENTITY),      // FEE_EXCEEDS_FACE_AMOUNT（安全ガード・R1・C050/C051-3 と衝突回避）
            Map.entry("PAYMENT_C051", HttpStatus.NOT_FOUND),                 // FEE_POLICY_NOT_FOUND（シスアド CRUD・R2・§11）
            Map.entry("PAYMENT_C052", HttpStatus.CONFLICT),                  // FEE_POLICY_DEFAULT_IMMUTABLE（DEFAULT 削除/無効化禁止・R2）
            Map.entry("PAYMENT_C053", HttpStatus.UNPROCESSABLE_ENTITY),      // FEE_POLICY_INVALID_RATE（率/固定額/キー形式不正・R2）
            Map.entry("PAYMENT_C054", HttpStatus.CONFLICT),                  // FEE_POLICY_ALREADY_EXISTS（POST 重複・PUT へ誘導・R2）
            Map.entry("PAYMENT_C055", HttpStatus.CONFLICT),                  // FEE_POLICY_ASSIGNMENT_DUPLICATE（割当 UNIQUE 違反・R2）
            Map.entry("PAYMENT_C056", HttpStatus.UNPROCESSABLE_ENTITY),      // FEE_POLICY_ASSIGNMENT_POLICY_DISABLED（割当先 policy 無効・R2）
            // F08.9 会費課金・代理払い認可（03_security.md §2）
            //   PAYMENT_Cxxx（F22.1）と衝突しない独立プレフィックス MEMBERSHIP_BILLING_xxx を採用。
            //   Severity.WARN 既定（400）では設計の 403/409 を満たせないため明示登録する。
            Map.entry("MEMBERSHIP_BILLING_001", HttpStatus.FORBIDDEN),       // 代理払い権原なし / IDOR
            Map.entry("MEMBERSHIP_BILLING_002", HttpStatus.CONFLICT),        // 既に有効な支払いが存在（二重課金防止）
            Map.entry("MEMBERSHIP_BILLING_003", HttpStatus.FORBIDDEN),       // 後見切替中の認証クリティカル操作（03_security §3.2 なりすまし防止: パスワード/メール/2FA/退会の代理禁止）
            Map.entry("MEMBERSHIP_BILLING_004", HttpStatus.FORBIDDEN),       // 後見切替の年齢ゲート封印（02_api §2.2 GUARDIANSHIP_SWITCH_AGE_LOCKED）
            Map.entry("MEMBERSHIP_BILLING_005", HttpStatus.FORBIDDEN),       // 後見切替の保護者リンクなし（02_api §2.2 GUARDIANSHIP_LINK_NOT_FOUND / IDOR）
            Map.entry("MEMBERSHIP_BILLING_006", HttpStatus.BAD_REQUEST),     // 自立移行の引き継ぎに子メールが必要 / 既存メール上書き拒否（02_api §2.3 handover/initiate）
            Map.entry("MEMBERSHIP_BILLING_007", HttpStatus.NOT_FOUND),       // 協会請求が見つからない / IDOR 秘匿（02_api §7 PAYMENT_REQUEST_NOT_FOUND）
            Map.entry("MEMBERSHIP_BILLING_008", HttpStatus.CONFLICT),        // 協会請求が現在の状態では操作不可（取消/支払いの状態制約）
            Map.entry("MEMBERSHIP_BILLING_009", HttpStatus.CONFLICT),        // 協会請求が支払い済み（二重支払い防止・02_api §7 PAYMENT_REQUEST_ALREADY_PAID）
            Map.entry("MEMBERSHIP_BILLING_010", HttpStatus.CONFLICT),        // 協会請求の着金口座が未 READY（支払い時に検証・02_api §11）
            Map.entry("MEMBERSHIP_BILLING_011", HttpStatus.FORBIDDEN),       // 協会請求の支払い権限なし / 請求先チーム不一致（IDOR・02_api §7 PAYMENT_REQUEST_NOT_FOR_THIS_TEAM）
            Map.entry("MEMBERSHIP_BILLING_012", HttpStatus.NOT_FOUND),       // 立替記録が見つからない / IDOR 秘匿
            Map.entry("MEMBERSHIP_BILLING_013", HttpStatus.CONFLICT),        // 立替が既に精算済み（重複確認防止・02_api §10 ADVANCE_ALREADY_SETTLED）
            Map.entry("MEMBERSHIP_BILLING_014", HttpStatus.CONFLICT),        // 協会請求の配信で受信者ゼロ（チーム ADMIN 不在・02_api §7 PAYMENT_REQUEST_NO_RECIPIENTS / INVALID_STATUS と分離）
            // F08.9 P5 継続課金（02_api §4）
            Map.entry("MEMBERSHIP_BILLING_015", HttpStatus.NOT_FOUND),       // 継続課金が見つからない / 無権原（受益者本人を含む）も不在と完全一致で秘匿（02_api §4 SUBSCRIPTION_NOT_FOUND）
            Map.entry("MEMBERSHIP_BILLING_016", HttpStatus.CONFLICT),        // 継続課金が ACTIVE でない（スキップ/再開不可・02_api §4.3 SUBSCRIPTION_NOT_ACTIVE）
            Map.entry("MEMBERSHIP_BILLING_017", HttpStatus.CONFLICT),        // 継続課金が既に今月スキップ済み（二重スキップ防止・02_api §4.3 SUBSCRIPTION_ALREADY_SKIPPED）
            // MEMBERSHIP_BILLING_018 は非推奨・未使用（CMP-261203-2305）。継続課金の無権原は不在と完全一致の 015（404）へ統一した。
            Map.entry("MEMBERSHIP_BILLING_018", HttpStatus.FORBIDDEN),       // 非推奨・未使用（互換のため残置・旧 SUBSCRIPTION_NOT_AUTHORIZED）
            Map.entry("MEMBERSHIP_BILLING_019", HttpStatus.CONFLICT),        // 加入対象が継続課金項目でない（02_api §4.1 SUBSCRIPTION_ITEM_NOT_RECURRING）
            Map.entry("MEMBERSHIP_BILLING_020", HttpStatus.CONFLICT),        // 継続課金加入に支払い方法が未保存（SetupIntent 導線へ・02_api §4.1 SUBSCRIPTION_PAYMENT_METHOD_NOT_SAVED）
            Map.entry("MEMBERSHIP_BILLING_021", HttpStatus.CONFLICT),        // 同一受益者・項目に有効な継続課金が既存（二重加入防止・02_api §4.1 SUBSCRIPTION_ALREADY_EXISTS）
            Map.entry("MEMBERSHIP_BILLING_022", HttpStatus.CONFLICT),        // 継続課金がスキップ中でないため再開できない（02_api §4.3 SUBSCRIPTION_NOT_SKIPPED）
            Map.entry("MEMBERSHIP_BILLING_023", HttpStatus.PAYMENT_REQUIRED), // 保存済みカードが off-session 初回課金に使えない（R2-1・02_api §4.1 SUBSCRIPTION_OFF_SESSION_AUTHENTICATION_REQUIRED）
            Map.entry("MEMBERSHIP_BILLING_024", HttpStatus.CONFLICT),        // Idempotency-Key の別要求への再利用
            Map.entry("MEMBERSHIP_BILLING_025", HttpStatus.NOT_FOUND),       // checkout 状態なし/参照権限なし（IDOR 秘匿）
            Map.entry("MEMBERSHIP_BILLING_026", HttpStatus.CONFLICT),        // 期末解約の予約中のため加入し直し・再開できない（CMP-261203-1520 SUBSCRIPTION_ENDING_AT_PERIOD_END）
            Map.entry("MEMBERSHIP_BILLING_027", HttpStatus.CONFLICT),        // 利用者の期末解約を処理中（意図が残存）のためスキップ・再開できない（CMP-261203-2043 SUBSCRIPTION_CANCEL_IN_PROGRESS）
            // セキュリティインシデント（GDPR Article 33）
            Map.entry("SEC_INCIDENT_001", HttpStatus.NOT_FOUND),             // SECURITY_INCIDENT_NOT_FOUND（IDOR 対策で 404）
            // F08.10 試合記録・分析（03 §C.4/C.6: 不在/越境/親子不一致は 404、権限不足は 403、検証系は 400）
            Map.entry("MATCH_001", HttpStatus.NOT_FOUND),                    // 試合不在 / テナント越境 / 削除済み（IDOR 秘匿）
            Map.entry("MATCH_002", HttpStatus.NOT_FOUND),                    // イベント不在 / 親子 match_id 不一致
            Map.entry("MATCH_003", HttpStatus.NOT_FOUND),                    // 出場記録不在 / 親子 match_id 不一致
            Map.entry("MATCH_010", HttpStatus.FORBIDDEN),                    // 操作権限なし
            Map.entry("MATCH_020", HttpStatus.BAD_REQUEST),                  // event_type がカタログ外
            Map.entry("MATCH_021", HttpStatus.BAD_REQUEST),                  // card_reason_code 不正
            Map.entry("MATCH_022", HttpStatus.NOT_FOUND),                    // linked_event_id 越境（親子不一致 → 404 統一）
            Map.entry("MATCH_023", HttpStatus.BAD_REQUEST),                  // COMPLETED に duration_minutes 必須
            Map.entry("MATCH_024", HttpStatus.BAD_REQUEST),                  // 入力値が業務範囲外
            Map.entry("MATCH_025", HttpStatus.FORBIDDEN),                    // team_side↔recorded_by_team_id 不整合（自名義捏造防止・03 §C.4a）
            // F08.10 6-④a ターン制（将棋/囲碁）＋団体戦（01 §B.6 / §D.7・検証系 400 / 不在・親子不一致 404）
            // MATCH_026/MATCH_027（COMPLETED 不可）・MATCH_028（win_method 不正）・MATCH_029（競技不一致）・
            // MATCH_032/033/034（局面写真の MIME/サイズ/件数）は Severity.WARN デフォルト 400 に従う（明示不要）。
            Map.entry("MATCH_030", HttpStatus.NOT_FOUND),                    // 団体戦ボードの帰属不一致 / 親非団体戦 / 親子テナント不整合（IDOR 秘匿）
            Map.entry("MATCH_031", HttpStatus.NOT_FOUND),                    // 局面写真不在 / 親子 match_id 不一致（IDOR 秘匿）
            // チーム/組織 ユーザー任意 slug（村方式統一）。形式不正・予約語は 422、重複は 409
            Map.entry("TEAM_060", HttpStatus.UNPROCESSABLE_ENTITY),          // SLUG_INVALID_FORMAT
            Map.entry("TEAM_061", HttpStatus.UNPROCESSABLE_ENTITY),          // SLUG_RESERVED
            Map.entry("TEAM_062", HttpStatus.CONFLICT),                      // SLUG_ALREADY_TAKEN
            Map.entry("ORG_060", HttpStatus.UNPROCESSABLE_ENTITY),           // SLUG_INVALID_FORMAT
            Map.entry("ORG_061", HttpStatus.UNPROCESSABLE_ENTITY),           // SLUG_RESERVED
            Map.entry("ORG_062", HttpStatus.CONFLICT),                       // SLUG_ALREADY_TAKEN
            // F01.2 §5.9.5 slug リネーム: 他スコープ履歴に予約済み slug は 409（SLUG_RETIRED）
            Map.entry("TEAM_063", HttpStatus.CONFLICT),                      // SLUG_RETIRED（他チーム履歴予約）
            // ロットD追補: team の残り未登録分。organization と同型の兄弟コードのため同一方針で揃える
            // （ORG_003/005/006/007/042/044/048/050/051 と同じ判定基準。
            // ORG_002 は柱③-A で existsByName 一律ブロックごと撤去済み＝DUPNAME_001 に統合）。
            Map.entry("TEAM_002", HttpStatus.CONFLICT),                      // チームはアーカイブ済み（操作不可の状態競合）
            Map.entry("TEAM_003", HttpStatus.CONFLICT),                      // 既にこのチームに所属
            Map.entry("TEAM_004", HttpStatus.FORBIDDEN),                     // ブロックされているため参加できない
            Map.entry("TEAM_005", HttpStatus.FORBIDDEN),                     // この操作を行う権限がありません
            Map.entry("TEAM_006", HttpStatus.CONFLICT),                      // 削除されていないため復元できない
            Map.entry("TEAM_042", HttpStatus.CONFLICT),                      // 役員並び替えリクエストが古い（楽観競合）
            Map.entry("TEAM_044", HttpStatus.CONFLICT),                      // カスタムフィールド並び替えリクエストが古い（楽観競合）
            Map.entry("TEAM_048", HttpStatus.FORBIDDEN),                     // ADMIN/DEPUTY_ADMIN以外は拒否
            Map.entry("TEAM_050", HttpStatus.NOT_FOUND),                     // 役員が見つからない（teamId 束縛・IDOR 秘匿 → 404）
            Map.entry("TEAM_051", HttpStatus.NOT_FOUND),                     // カスタムフィールドが見つからない（teamId 束縛・IDOR 秘匿 → 404）
            Map.entry("ORG_063", HttpStatus.CONFLICT),                       // SLUG_RETIRED（他組織履歴予約）
            // ロットD追補: organization の残り未登録分。権限不足は 403、名称重複・アーカイブ済み・
            // 既加入・並び替え競合等の状態競合は 409、役員/カスタムフィールド not found は
            // organizationId 束縛の IDOR 秘匿のため 404。
            Map.entry("ORG_003", HttpStatus.CONFLICT),                       // 組織はアーカイブ済み（操作不可の状態競合）
            Map.entry("ORG_005", HttpStatus.FORBIDDEN),                      // この操作を行う権限がありません
            Map.entry("ORG_006", HttpStatus.CONFLICT),                       // 削除されていないため復元できない
            Map.entry("ORG_007", HttpStatus.CONFLICT),                       // 既にこの組織に所属
            Map.entry("ORG_042", HttpStatus.CONFLICT),                       // 役員並び替えリクエストが古い（楽観競合）
            Map.entry("ORG_044", HttpStatus.CONFLICT),                       // カスタムフィールド並び替えリクエストが古い（楽観競合）
            Map.entry("ORG_048", HttpStatus.FORBIDDEN),                      // ADMIN/DEPUTY_ADMIN以外は拒否
            Map.entry("ORG_050", HttpStatus.NOT_FOUND),                      // 役員が見つからない（organizationId 束縛・IDOR 秘匿 → 404）
            Map.entry("ORG_051", HttpStatus.NOT_FOUND),                      // カスタムフィールドが見つからない（organizationId 束縛・IDOR 秘匿 → 404）
            // F03.4 予約ライン/スロット/予約本体/営業時間附帯リソースの不在（IDOR 秘匿含む）→ 404。
            // ErrorCodeHttpStatusDeclarationGuardTest 是正（ロットA）: throw 元
            // （ReservationLineService/ReservationSlotService/ReservationService/
            //   ReservationBusinessHourService/EmergencyClosureService）を確認し、いずれも
            // findByIdAndTeamId 系の解決失敗のみで throw されるため、越境アクセスも同一コードに
            // 畳んで 404 で秘匿する（他ドメインの NOT_FOUND 系と同じ作法）。BUSINESS_HOURS_NOT_FOUND
            // （RESERVATION_010）は throw 元が存在しない未使用定数のため対象外（既定 400 のまま）。
            Map.entry("RESERVATION_001", HttpStatus.NOT_FOUND),              // LINE_NOT_FOUND
            Map.entry("RESERVATION_002", HttpStatus.NOT_FOUND),              // SLOT_NOT_FOUND
            Map.entry("RESERVATION_003", HttpStatus.NOT_FOUND),              // RESERVATION_NOT_FOUND
            Map.entry("RESERVATION_011", HttpStatus.NOT_FOUND),              // BLOCKED_TIME_NOT_FOUND
            Map.entry("RESERVATION_012", HttpStatus.NOT_FOUND),              // REMINDER_NOT_FOUND
            Map.entry("RESERVATION_016", HttpStatus.NOT_FOUND),              // CLOSURE_NOT_FOUND
            Map.entry("RESERVATION_017", HttpStatus.NOT_FOUND),              // CLOSURE_CONFIRMATION_NOT_FOUND
            // F03.4 予約ステータス不正操作（確定/キャンセル不可な状態での操作）→ 409。
            // ErrorCodeHttpStatusDeclarationGuardTest 是正（ロットA）: throw 元
            // （ReservationService.confirmReservation/cancelByAdmin/cancelByUser、
            //   ReservationGroupService）を確認し、いずれも isConfirmable()/isCancellable() の
            // 状態ガードのみで throw される状態遷移違反であり、入力不備ではない。
            Map.entry("RESERVATION_006", HttpStatus.CONFLICT),               // INVALID_RESERVATION_STATUS
            // F03.4 予約重複: 同一スロット×同一ユーザーに active 予約が既に存在 → 409（段階拡張 ⑧）
            // Severity.WARN 既定の 400 を上書き。リソース競合（重複作成）の意味論として 409 が正準。
            Map.entry("RESERVATION_013", HttpStatus.CONFLICT),               // DUPLICATE_RESERVATION
            // F03.4 予約スロット削除ガード: active 予約が紐づく枠の削除はオーファン化を招くため 409
            Map.entry("RESERVATION_020", HttpStatus.CONFLICT),               // SLOT_HAS_ACTIVE_RESERVATIONS
            // ErrorCode ステータス写像是正ロットA: SLOT_FULL/SLOT_CLOSED は対象スロットの
            // 現在の空き状況・受付状態という「状態」に起因する確保失敗であり、GROUP_SLOT_UNAVAILABLE
            // （RESERVATION_039・409）と同型の意味論。入力自体の不備ではないため 409 が正しい。
            Map.entry("RESERVATION_004", HttpStatus.CONFLICT),               // SLOT_FULL
            Map.entry("RESERVATION_005", HttpStatus.CONFLICT),               // SLOT_CLOSED
            // F03.4 予約認可ゲート: 非所属者が一般公開OFFのチームに予約 → 403（Severity.WARN 既定の 400 を上書き）
            Map.entry("RESERVATION_021", HttpStatus.FORBIDDEN),              // RESERVATION_PERMISSION_DENIED
            // F03.4 機能B 予約不可枠 409 ガード: overlap する active 予約が存在 → 409（Severity.WARN 既定の 400 を上書き）
            Map.entry("RESERVATION_027", HttpStatus.CONFLICT),               // UNAVAILABILITY_HAS_ACTIVE_RESERVATIONS
            // F03.4 機能D 予約通知メール宛先フリーミアム: 有料必須 → 402、email 重複 → 409、不在 → 404。
            // 028（上限10件超過）は入力上限超過として WARN 既定の 400 のまま（個別 map 不要）。
            Map.entry("RESERVATION_029", HttpStatus.PAYMENT_REQUIRED),       // NOTIFY_RECIPIENT_PAID_PLAN_REQUIRED
            Map.entry("RESERVATION_030", HttpStatus.CONFLICT),               // NOTIFY_RECIPIENT_DUPLICATE
            Map.entry("RESERVATION_031", HttpStatus.NOT_FOUND),              // NOTIFY_RECIPIENT_NOT_FOUND
            // F03.4.1 機能E 予約メニュー: 不在（IDOR 秘匿含む）→ 404。
            // 033（上限20件）/ 034（所要時間不正）/ 035（lineIds 不正）は WARN 既定の 400 のまま（個別 map 不要）。
            Map.entry("RESERVATION_032", HttpStatus.NOT_FOUND),              // MENU_NOT_FOUND
            // F03.4.2 機能F 週間テンプレート: 不在（IDOR 秘匿含む）→ 404、generate レート制限 → 429、
            // ライン削除ガード（active 予約あり）→ 409。037（上限500行）/038（ライン不一致）は WARN 既定の 400。
            Map.entry("RESERVATION_036", HttpStatus.NOT_FOUND),              // TEMPLATE_NOT_FOUND
            // F03.4.3 機能G 予約グループ: 確保失敗（満席/CLOSED・全ロールバック済み）→ 409、
            // グループ不在（IDOR 秘匿含む）→ 404。041（枠数上限）/042（単票操作拒否）/043（提供不可ライン）は
            // WARN 既定の 400 のまま（個別 map 不要）。
            Map.entry("RESERVATION_039", HttpStatus.CONFLICT),               // GROUP_SLOT_UNAVAILABLE
            Map.entry("RESERVATION_040", HttpStatus.NOT_FOUND),              // GROUP_NOT_FOUND
            Map.entry("RESERVATION_044", HttpStatus.TOO_MANY_REQUESTS),      // TEMPLATE_GENERATE_RATE_LIMITED
            Map.entry("RESERVATION_045", HttpStatus.CONFLICT),               // LINE_HAS_ACTIVE_RESERVATIONS
            // F03.4.5 §6.1 キャンセル待ち（048/049 は既定 400・046→404・047→409・050→429）
            Map.entry("RESERVATION_046", HttpStatus.NOT_FOUND),              // WAITLIST_ENTRY_NOT_FOUND（IDOR 秘匿）
            Map.entry("RESERVATION_047", HttpStatus.CONFLICT),               // WAITLIST_ALREADY_REGISTERED
            Map.entry("RESERVATION_050", HttpStatus.TOO_MANY_REQUESTS),      // WAITLIST_RATE_LIMITED
            // F03.4.5 §4 W2-2 定期予約不可枠（052=上限50行は既定400・051→404・027 は既存409を再利用）
            Map.entry("RESERVATION_051", HttpStatus.NOT_FOUND),              // RECURRING_BLOCKED_TIME_NOT_FOUND（IDOR秘匿）
            // F03.4.5 §6.4 W2-6 予約作成レートリミット（単枠・グループ共通バケット）
            Map.entry("RESERVATION_053", HttpStatus.TOO_MANY_REQUESTS),      // RESERVATION_CREATE_RATE_LIMITED
            // CMP-261104-0334 臨時休業通知の冪等性（同じキーで内容が異なる再送は 409。056=キー形式不正は既定 400）
            Map.entry("RESERVATION_055", HttpStatus.CONFLICT),               // CLOSURE_IDEMPOTENCY_KEY_REUSED
            // CMP-261216-1048 予約の担当スタッフに担当者になれない人を指定（カルテ CHART_022・施術記録 SERVICE_RECORD_023 と同じ 422）
            Map.entry("RESERVATION_057", HttpStatus.UNPROCESSABLE_ENTITY),   // STAFF_NOT_ASSIGNABLE
            // F06.5 アクティブリコール学習（IDOR 対策で 404、上限/範囲外は 400、楽観排他/マスク中編集/再輸出は 409）
            Map.entry("REFLECTION_001", HttpStatus.NOT_FOUND),              // NOT_FOUND（他人所有も IDOR 対策で 404）
            Map.entry("REFLECTION_002", HttpStatus.BAD_REQUEST),           // THEME_LIMIT_EXCEEDED
            Map.entry("REFLECTION_003", HttpStatus.BAD_REQUEST),           // REMINDER_LIMIT_EXCEEDED
            Map.entry("REFLECTION_004", HttpStatus.BAD_REQUEST),           // TARGET_DATE_OUT_OF_RANGE
            Map.entry("REFLECTION_005", HttpStatus.CONFLICT),              // VERSION_CONFLICT（楽観排他）
            Map.entry("REFLECTION_006", HttpStatus.CONFLICT),              // ENTRY_MASKED（マスク中直接 PUT）
            Map.entry("REFLECTION_007", HttpStatus.BAD_REQUEST),           // CONTENT_INVALID
            Map.entry("REFLECTION_008", HttpStatus.CONFLICT),              // ALREADY_EXPORTED（再輸出ブロック）
            // Phase 3: アーカイブ＆分類（§12）
            Map.entry("REFLECTION_009", HttpStatus.CONFLICT),              // ALREADY_ARCHIVED（再アーカイブ防止）
            Map.entry("REFLECTION_010", HttpStatus.CONFLICT),              // NOT_ARCHIVED（アクティブへの restore）
            Map.entry("REFLECTION_011", HttpStatus.BAD_REQUEST),          // BULK_ARCHIVE_NO_CONDITION（条件なし）
            Map.entry("REFLECTION_012", HttpStatus.BAD_REQUEST),          // PARENT_DEPTH_EXCEEDED（2階層超過）
            Map.entry("REFLECTION_013", HttpStatus.BAD_REQUEST),          // PARENT_SELF_REFERENCE（自己参照）
            Map.entry("REFLECTION_014", HttpStatus.BAD_REQUEST),          // PARENT_INVALID_STATE（archived/deleted 親）
            // Phase 4: 暗記カード／期間横断 単語帳（§13）
            Map.entry("REFLECTION_015", HttpStatus.BAD_REQUEST),          // DATE_RANGE_INVALID（期間幅 366 日超）
            // F02.12 Phase 4: Google Calendar Webhook 検証（Severity.WARN 既定 400 を上書き）
            Map.entry("GCAL_008", HttpStatus.NOT_FOUND),                  // GOOGLE_WEBHOOK_CHANNEL_NOT_FOUND → 404
            Map.entry("GCAL_009", HttpStatus.FORBIDDEN),                  // GOOGLE_WEBHOOK_TOKEN_INVALID → 403
            // F10.8 チーム/組織アクセス解析（TEAMANALYTICS_xxx）
            Map.entry("TEAMANALYTICS_001", HttpStatus.NOT_FOUND),         // 非メンバー/不在スコープ → 404（IDOR 秘匿）
            Map.entry("TEAMANALYTICS_002", HttpStatus.BAD_REQUEST),       // 日付範囲不正（dateFrom > dateTo）→ 400
            Map.entry("TEAMANALYTICS_003", HttpStatus.BAD_REQUEST),       // ビーコン body 不正（ENUM 外・絶対 URL 等）→ 400
            // F20.1 課金・エンタイトルメント基盤（ENTITLEMENT_xxx・設計書 02 §9）。
            // 402（支払えば解決）は 003 のみ。403 は 004/005。IDOR 秘匿は 007（404）。
            Map.entry("ENTITLEMENT_001", HttpStatus.NOT_FOUND),           // PLAN_NOT_FOUND
            Map.entry("ENTITLEMENT_002", HttpStatus.NOT_FOUND),           // FEATURE_NOT_FOUND
            Map.entry("ENTITLEMENT_003", HttpStatus.PAYMENT_REQUIRED),    // FEATURE_NOT_ENTITLED（購入導線あり・RESERVATION_029 と同型）
            Map.entry("ENTITLEMENT_004", HttpStatus.FORBIDDEN),           // FEATURE_FORBIDDEN_FOR_SCOPE
            Map.entry("ENTITLEMENT_005", HttpStatus.FORBIDDEN),           // SCOPE_FORBIDDEN（IDOR）
            Map.entry("ENTITLEMENT_006", HttpStatus.CONFLICT),            // CONTRACT_ALREADY_ACTIVE
            Map.entry("ENTITLEMENT_007", HttpStatus.NOT_FOUND),           // CONTRACT_NOT_FOUND（スコープ不一致は 404 秘匿）
            Map.entry("ENTITLEMENT_008", HttpStatus.UNPROCESSABLE_ENTITY),// ADDON_NOT_AVAILABLE
            Map.entry("ENTITLEMENT_009", HttpStatus.BAD_REQUEST),         // INVALID_SCOPE_KIND
            Map.entry("ENTITLEMENT_010", HttpStatus.BAD_REQUEST),         // PLAN_MASTER_VALIDATION_FAILED
            Map.entry("ENTITLEMENT_011", HttpStatus.CONFLICT),            // CONTRACT_NOT_CANCELLABLE
            Map.entry("ENTITLEMENT_012", HttpStatus.CONFLICT),            // PLAN_MASTER_IN_USE
            Map.entry("ENTITLEMENT_013", HttpStatus.CONFLICT),            // DUPLICATE_ENTITLEMENT（uk_ent_grant）
            Map.entry("ENTITLEMENT_014", HttpStatus.BAD_REQUEST),         // INVALID_CONTRACT_KIND（contractKind 不正）
            // F20.1 実決済（D-1〜D-4・2026-07-10 御裁可）追補
            Map.entry("ENTITLEMENT_015", HttpStatus.BAD_GATEWAY),         // CHECKOUT_SESSION_FAILED（Stripe 呼び出し失敗 → 502）
            Map.entry("ENTITLEMENT_016", HttpStatus.CONFLICT),           // CONTRACT_PENDING_PAYMENT（PENDING スロット占有中）
            Map.entry("ENTITLEMENT_017", HttpStatus.CONFLICT),           // CONTRACT_CHANGE_REQUIRES_PAYMENT（有償が絡む changePlan 拒否・AC-44）
            Map.entry("ENTITLEMENT_018", HttpStatus.NOT_FOUND),          // INVOICE_NOT_FOUND（IDOR 秘匿）
            Map.entry("ENTITLEMENT_019", HttpStatus.CONFLICT),           // PRICE_NOT_SELLABLE
            Map.entry("ENTITLEMENT_020", HttpStatus.CONFLICT),           // PREVIEW_EXPIRED
            Map.entry("ENTITLEMENT_021", HttpStatus.CONFLICT),           // CHANGE_CONFLICT
            Map.entry("ENTITLEMENT_022", HttpStatus.CONFLICT),           // MONTH_BOUNDARY
            Map.entry("ENTITLEMENT_023", HttpStatus.CONFLICT),           // QUOTE_EXPIRED / QUOTE_STALE
            Map.entry("ENTITLEMENT_024", HttpStatus.CONFLICT),           // MIGRATION_REQUIRED
            Map.entry("ENTITLEMENT_025", HttpStatus.BAD_GATEWAY),        // STRIPE_UNAVAILABLE
            Map.entry("ENTITLEMENT_026", HttpStatus.CONFLICT),           // BILLING_FLOW_REQUIRED
            // 柱③-B PR-2 請求支払者の引継（設計書 billing_payer_handover_design.md）。
            // 登録漏れは Severity 既定 400/500 へ黙ってフォールバックする前科（#1279）ゆえ明示登録。
            Map.entry("ENTITLEMENT_027", HttpStatus.BAD_REQUEST),        // HANDOVER_SCOPE_NOT_SUPPORTED（USER スコープ）
            Map.entry("ENTITLEMENT_028", HttpStatus.CONFLICT),           // HANDOVER_CONTRACT_NOT_ELIGIBLE（PAST_DUE/過去期末・AC-29）
            Map.entry("ENTITLEMENT_029", HttpStatus.CONFLICT),           // HANDOVER_ALREADY_IN_PROGRESS（生成列+UNIQUE）
            Map.entry("ENTITLEMENT_030", HttpStatus.NOT_FOUND),          // HANDOVER_NOT_FOUND（IDOR 秘匿・スコープ越境も404で畳む）
            Map.entry("ENTITLEMENT_031", HttpStatus.CONFLICT),           // HANDOVER_NOT_ACCEPTABLE
            Map.entry("ENTITLEMENT_032", HttpStatus.CONFLICT),           // HANDOVER_NO_CANDIDATE（§5.5 ①②）
            Map.entry("ENTITLEMENT_033", HttpStatus.CONFLICT),           // HANDOVER_EXPIRED
            // 認可境界（Codex検分1巡目 P1-1/P1-2）。対象スコープの管理権限は既に検証済みで契約の存在は
            // 呼び出し元に見えているため、存在オラクルは生じない。よって 404 で畳まず 403 を返す。
            Map.entry("ENTITLEMENT_034", HttpStatus.FORBIDDEN),          // HANDOVER_NOT_OLD_PAYER（申請者は旧 payer 本人のみ）
            Map.entry("ENTITLEMENT_035", HttpStatus.FORBIDDEN),          // HANDOVER_NOT_ELIGIBLE_ACCEPTOR（承諾者は他 ADMIN のみ）
            Map.entry("ENTITLEMENT_036", HttpStatus.CONFLICT),           // HANDOVER_NOT_RESUMABLE（RESUME は MANUAL_INTERVENTION 専用・§3.6.2）
            Map.entry("ENTITLEMENT_037", HttpStatus.SERVICE_UNAVAILABLE), // PORTAL_UNAVAILABLE（Portal configuration 未照合 → 503）
            Map.entry("ENTITLEMENT_038", HttpStatus.TOO_MANY_REQUESTS),  // PORTAL_RATE_LIMITED（scope ごと 10 回/時 → 429）
            Map.entry("ENTITLEMENT_039", HttpStatus.TOO_MANY_REQUESTS),  // CANCEL_RATE_LIMITED（解約/撤回は同一バケットで scope ごと 10 回/時 → 429・AC-55/56）
            // 早馬（課金事故対応）: マスタ価格未設定（NULL）を無償扱いにせず契約拒否する（PLAN_PRICE_NOT_CONFIGURED）。
            Map.entry("ENTITLEMENT_040", HttpStatus.CONFLICT),           // PLAN_PRICE_NOT_CONFIGURED（価格未設定は状態不整合として409）
            Map.entry("ENTITLEMENT_041", HttpStatus.BAD_REQUEST),        // ORGANIZATION_NOT_PARENT_OF_TEAM（F01.2.1 §9.2 #17・手動付与の組織指定が親組織でない）
            // F20.3 ベータ特典（設計書 02 §8）。登録漏れは Severity 既定 400/500 にフォールバックする前科（#1279）ゆえ明示登録。
            Map.entry("BETA_PERK_001", HttpStatus.NOT_FOUND),            // GRANT_NOT_FOUND（IDOR 秘匿含む）
            Map.entry("BETA_PERK_002", HttpStatus.CONFLICT),            // GRANT_ALREADY_EXISTS（uk_bg_scope_phase）
            Map.entry("BETA_PERK_003", HttpStatus.UNPROCESSABLE_ENTITY),// ACTIVITY_CRITERIA_NOT_MET
            Map.entry("BETA_PERK_004", HttpStatus.BAD_REQUEST),         // BETA_PHASE_INVALID
            Map.entry("BETA_PERK_005", HttpStatus.CONFLICT),            // GRANT_ALREADY_REVOKED
            Map.entry("BETA_PERK_006", HttpStatus.CONFLICT),            // REVIEW_NOT_FLAGGED
            Map.entry("BETA_PERK_007", HttpStatus.UNPROCESSABLE_ENTITY),// GRANT_SCOPE_MISMATCH
            Map.entry("BETA_PERK_008", HttpStatus.UNPROCESSABLE_ENTITY),// EXTEND_NOT_APPLICABLE（INDIVIDUAL 無期限）
            Map.entry("BETA_PERK_009", HttpStatus.BAD_REQUEST),         // CRITERIA_VALIDATION_FAILED（無条件付与の防止）
            Map.entry("BETA_PERK_010", HttpStatus.NOT_FOUND),           // CRITERIA_NOT_FOUND（未定義/enabled=false）
            // 認可根治戦役 Wave 2 トランシェ2A #3: F09.15 succession（法的手続き・エスカレーション）は
            // (id, organizationId) 複合キーで取得するため、別テナントの ID 指定は IDOR 秘匿のため 404 とする
            // （Severity.WARN 既定の 400 を上書き）。
            Map.entry("SUCCESSION_016", HttpStatus.NOT_FOUND),           // ESCALATION_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("SUCCESSION_021", HttpStatus.NOT_FOUND),           // LEGAL_FILING_NOT_FOUND（IDOR 秘匿 → 404）
            // ロットD追補: succession の残り未登録分。存在秘匿系（本人以外/他テナントの ID 指定を
            // 同一コードで返す BOLA 対策）は 404、状態競合は 409、権限不足は 403 に上書きする。
            Map.entry("SUCCESSION_001", HttpStatus.NOT_FOUND),           // RESIDENT_REGISTRY_NOT_FOUND（本人以外は秘匿 → 404）
            Map.entry("SUCCESSION_002", HttpStatus.NOT_FOUND),           // DWELLING_UNIT_NOT_FOUND（居住者経由の付随資源 → 404）
            Map.entry("SUCCESSION_003", HttpStatus.NOT_FOUND),           // COVENANT_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("SUCCESSION_005", HttpStatus.CONFLICT),            // COVENANT_ALREADY_SIGNED（多重署名の状態競合 → 409）
            Map.entry("SUCCESSION_007", HttpStatus.CONFLICT),            // COVENANT_ALREADY_REVOKED（状態競合 → 409）
            Map.entry("SUCCESSION_008", HttpStatus.NOT_FOUND),           // COVENANT_FORBIDDEN（越境の存在秘匿で 404。SUCCESSION_003 と同値）
            Map.entry("SUCCESSION_009", HttpStatus.NOT_FOUND),           // PRE_REGISTRATION_NOT_FOUND（organizationId 束縛・IDOR 秘匿 → 404）
            Map.entry("SUCCESSION_010", HttpStatus.NOT_FOUND),           // UNSEAL_REQUEST_NOT_FOUND（organizationId 束縛・IDOR 秘匿 → 404）
            Map.entry("SUCCESSION_011", HttpStatus.CONFLICT),            // PRE_REGISTRATION_NOT_SEALED（状態遷移前提未達 → 409）
            Map.entry("SUCCESSION_012", HttpStatus.CONFLICT),            // APPROVER_CONFLICT（三者別人要件違反 → 409）
            Map.entry("SUCCESSION_013", HttpStatus.CONFLICT),            // FIRST_APPROVER_REQUIRED（承認前提未達 → 409）
            // UNSEAL_EXPIRED_OR_INACTIVE/UNSEAL_ACCESS_DENIED は三層ガード（UnsealedAccessGuard）の
            // Layer1-3 で使われ、既存資源への一時的なアクセス拒否（時間切れ・権限不足）のため 403。
            Map.entry("SUCCESSION_014", HttpStatus.FORBIDDEN),           // UNSEAL_EXPIRED_OR_INACTIVE
            Map.entry("SUCCESSION_015", HttpStatus.FORBIDDEN),           // UNSEAL_ACCESS_DENIED
            Map.entry("SUCCESSION_017", HttpStatus.CONFLICT),            // ESCALATION_ALREADY_RESOLVED（状態競合 → 409）
            Map.entry("SUCCESSION_018", HttpStatus.CONFLICT),            // ESCALATION_FROZEN（凍結中の操作拒否 → 409）
            Map.entry("SUCCESSION_019", HttpStatus.CONFLICT),            // ESCALATION_ALREADY_FINAL_STAGE（状態競合 → 409）
            Map.entry("SUCCESSION_022", HttpStatus.CONFLICT),            // EVIDENCE_NOT_READY（前提未達の状態競合 → 409）
            Map.entry("SUCCESSION_023", HttpStatus.FORBIDDEN),           // COVENANT_LIST_FORBIDDEN（IDを引かない汎用の権限拒否 → 403据え置き）
            // 認可根治戦役 Wave 2 トランシェ2B: F09.3 parking の *_NOT_FOUND は、対象エンティティが
            // 自スコープ外（BOLA）の場合にも同一コードで返す存在秘匿の要。Severity.WARN 既定の 400 のままだと
            // IDOR 秘匿の慣例（他ドメイン同様）に反するため 404 へ上書きする。
            Map.entry("PARKING_001", HttpStatus.NOT_FOUND),              // SPACE_NOT_FOUND
            Map.entry("PARKING_002", HttpStatus.NOT_FOUND),              // VEHICLE_NOT_FOUND
            Map.entry("PARKING_003", HttpStatus.NOT_FOUND),              // ASSIGNMENT_NOT_FOUND
            Map.entry("PARKING_004", HttpStatus.NOT_FOUND),              // APPLICATION_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("PARKING_005", HttpStatus.NOT_FOUND),              // LISTING_NOT_FOUND
            Map.entry("PARKING_006", HttpStatus.NOT_FOUND),              // VISITOR_RESERVATION_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("PARKING_007", HttpStatus.NOT_FOUND),              // WATCHLIST_NOT_FOUND
            Map.entry("PARKING_024", HttpStatus.NOT_FOUND),              // RECURRING_NOT_FOUND
            Map.entry("PARKING_025", HttpStatus.NOT_FOUND),              // SUBLEASE_NOT_FOUND
            Map.entry("PARKING_026", HttpStatus.NOT_FOUND),              // SUBLEASE_APPLICATION_NOT_FOUND（紐付け検証・IDOR 秘匿 → 404）
            // 認可根治戦役 Wave5: F03.7 queue の *_NOT_FOUND は、QueueAccessGuard が
            // 「対象エンティティが URL パスの scope 外（BOLA）」の場合にも同一コードで返す存在秘匿の要。
            // Severity.WARN 既定の 400 のままだと IDOR 秘匿の慣例に反するため 404 へ上書きする。
            Map.entry("QUEUE_001", HttpStatus.NOT_FOUND),                // CATEGORY_NOT_FOUND（scope 外 → 404 秘匿）
            Map.entry("QUEUE_002", HttpStatus.NOT_FOUND),                // COUNTER_NOT_FOUND（scope 外 → 404 秘匿）
            Map.entry("QUEUE_003", HttpStatus.NOT_FOUND),                // TICKET_NOT_FOUND（scope 外・他人所有 → 404 秘匿）
            Map.entry("QUEUE_008", HttpStatus.NOT_FOUND),                // QR_CODE_NOT_FOUND（scope 外 → 404 秘匿）
            // 認可監査(Wave6 ロットG): F03.7 queue の残り未登録分。009(QR_CODE_INACTIVE)は
            // 発行者が deactivateQrCode() で手動失効させた公開QRトークンへの参照
            // （QueueQrCodeService.java:82 実測）であり、FILE_SHARING_018（LINK_INACTIVE）と同一の
            // 「意図的に無効化されたリソースはもう存在しない」セマンティクス → 410 Gone。
            // 006(COUNTER_NOT_ACCEPTING)/007(INVALID_TICKET_TRANSITION)/011(GUEST_NOT_ALLOWED)/
            // 012(COUNTER_INACTIVE)/013(OUTSIDE_OPERATING_HOURS)は QueueTicketService の同一ガード
            // メソッド内の状態/設定ゲートであり 400 のまま。004/005 は上限超過のため 400 のまま。
            // 010/014/015 は throw 元が存在しない未使用定数のため見送り。
            Map.entry("QUEUE_009", HttpStatus.GONE),                     // QR_CODE_INACTIVE（手動失効 → 410 Gone）
            // 認可根治戦役 Wave 2 トランシェ2B: F07.4 chart（要配慮個人情報：健康記録）の
            // NOT_FOUND 系は teamId を跨いだ存在秘匿のため 404（Severity.WARN 既定の 400 を上書き）。
            Map.entry("CHART_001", HttpStatus.NOT_FOUND),                 // CHART_NOT_FOUND
            Map.entry("CHART_002", HttpStatus.NOT_FOUND),                 // PHOTO_NOT_FOUND
            Map.entry("CHART_003", HttpStatus.NOT_FOUND),                 // FORMULA_NOT_FOUND
            Map.entry("CHART_004", HttpStatus.NOT_FOUND),                 // CUSTOM_FIELD_NOT_FOUND
            Map.entry("CHART_005", HttpStatus.NOT_FOUND),                 // INTAKE_FORM_TEMPLATE_NOT_FOUND
            Map.entry("CHART_006", HttpStatus.NOT_FOUND),                 // RECORD_TEMPLATE_NOT_FOUND
            Map.entry("CHART_019", HttpStatus.NOT_FOUND),                 // INTAKE_FORM_NOT_FOUND
            // CMP-261205-2114: カルテの顧客がチームに在籍する有効な正式メンバーでない（存在しない利用者も同一）→ 422
            Map.entry("CHART_015", HttpStatus.UNPROCESSABLE_ENTITY),      // CUSTOMER_NOT_IN_TEAM
            // CMP-261206-1753: カルテの担当者がチームの管理者として在籍する有効な利用者でない（存在しない利用者も同一）→ 422
            Map.entry("CHART_022", HttpStatus.UNPROCESSABLE_ENTITY),      // STAFF_NOT_IN_TEAM
            // 認可根治戦役 Wave 2 トランシェ2B: F07.2 performance の *_NOT_FOUND は、対象エンティティが
            // 自チーム外（BOLA）の場合にも同一コードで返す存在秘匿の要。Severity.WARN 既定の 400 のままだと
            // IDOR 秘匿の慣例（他ドメイン同様）に反するため 404 へ上書きする。
            Map.entry("PERF_001", HttpStatus.NOT_FOUND),                 // METRIC_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("PERF_002", HttpStatus.NOT_FOUND),                 // RECORD_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("PERF_011", HttpStatus.NOT_FOUND),                 // SCHEDULE_NOT_FOUND（scheduleId スコープ整合 → 404）
            Map.entry("PERF_013", HttpStatus.NOT_FOUND),                 // ACTIVITY_NOT_FOUND
            Map.entry("PERF_014", HttpStatus.NOT_FOUND),                 // TEAM_NOT_FOUND
            // 認可監査(Wave6 ロットG): F07.2 パフォーマンス管理の残り未登録分。010(TEMPLATE_NOT_FOUND)は
            // 兄弟の METRIC_NOT_FOUND/RECORD_NOT_FOUND と同じ IDOR 秘匿の流儀 → 404。
            // 004(INSUFFICIENT_PERMISSION)/005(USER_NOT_IN_TEAM)/012(METRIC_INACTIVE)は
            // throw 元が存在しない未使用定数のため見送り。
            Map.entry("PERF_010", HttpStatus.NOT_FOUND),                 // TEMPLATE_NOT_FOUND（IDOR 秘匿 → 404）
            // 認可根治戦役 Wave 2 トランシェ2B: F09.2 promotion（プロモーション・クーポン・セグメントプリセット）は
            // (id, scopeType, scopeId) 複合条件で取得するため、他スコープの ID 指定は IDOR 秘匿のため 404 とする
            // （Severity.WARN 既定の 400 を上書き）。
            Map.entry("PROMOTION_001", HttpStatus.NOT_FOUND),            // PROMOTION_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("PROMOTION_005", HttpStatus.NOT_FOUND),            // COUPON_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("PROMOTION_007", HttpStatus.NOT_FOUND),            // DISTRIBUTION_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("PROMOTION_010", HttpStatus.NOT_FOUND),            // DELIVERY_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("PROMOTION_011", HttpStatus.NOT_FOUND),            // PRESET_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("PROMOTION_015", HttpStatus.NOT_FOUND),            // BILLING_RECORD_NOT_FOUND（IDOR 秘匿 → 404）
            // 認可監査(Wave6 ロットG): F09.2 promotion 残り未登録分は調査済み・変更なし。
            // 002/003/004/008/013(NOT_EDITABLE/NOT_PUBLISHABLE/NOT_CANCELLABLE/COUPON_NOT_REDEEMABLE/
            // NOT_APPROVABLE)は状態遷移ガード、009(COUPON_USE_LIMIT_EXCEEDED)は上限超過であり
            // Severity.WARN 既定の 400 のまま。006/012/014(COUPON_ISSUE_LIMIT_EXCEEDED/
            // INSUFFICIENT_PERMISSION/COUPON_EXPIRED)は throw 元が存在しない未使用定数のため見送り。
            // 認可根治戦役 Wave 2 トランシェ2C: F08.7 tournament の *_NOT_FOUND は、対象エンティティが
            // 親大会/親ディビジョン配下に無い（BOLA・divId/matchId/pId/templateId の親子束縛不一致）場合にも
            // 同一コードで返す存在秘匿の要。Severity.WARN 既定の 400 のままだと IDOR 秘匿の慣例
            // （TOUR_001 と同流儀）に反するため 404 へ上書きする。
            Map.entry("TOUR_002", HttpStatus.NOT_FOUND),                 // DIVISION_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("TOUR_003", HttpStatus.NOT_FOUND),                 // MATCH_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("TOUR_013", HttpStatus.NOT_FOUND),                 // TEMPLATE_NOT_FOUND（org 束縛・IDOR 秘匿 → 404）
            Map.entry("TOUR_014", HttpStatus.NOT_FOUND),                 // PRESET_NOT_FOUND（存在しない ID → 404）
            Map.entry("TOUR_018", HttpStatus.NOT_FOUND),                 // PARTICIPANT_NOT_FOUND（div 束縛・IDOR 秘匿 → 404）
            Map.entry("TOUR_061", HttpStatus.NOT_FOUND),                 // MATCHDAY_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("TOUR_062", HttpStatus.NOT_FOUND),                 // FIXTURE_ROSTER_NOT_FOUND（IDOR 秘匿 → 404）
            // 認可根治戦役 Wave 2 トランシェ2B: F07.3 equipment（備品管理）は
            // (id, teamId)/(id, organizationId) 複合キーで取得するため、他スコープの ID 指定は
            // IDOR 秘匿のため 404 とする（Severity.WARN 既定の 400 を上書き）。
            Map.entry("EQUIPMENT_001", HttpStatus.NOT_FOUND),            // ITEM_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("EQUIPMENT_002", HttpStatus.NOT_FOUND),            // ASSIGNMENT_NOT_FOUND（IDOR 秘匿 → 404）
            // 認可根治戦役 Wave 2 トランシェ2C: F06.3 digest（タイムラインダイジェスト）の *_NOT_FOUND。
            // ID 直指定 URL（/timeline-digest/{id}）のため、不在 ID と越境 ID を区別しない存在秘匿の要
            // （Severity.WARN 既定の 400 を上書き）。
            Map.entry("DIGEST_011", HttpStatus.NOT_FOUND),               // DIGEST_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("DIGEST_014", HttpStatus.NOT_FOUND),               // CONFIG_NOT_FOUND → 404
            // 認可監査 Wave6 ロットC: F06.3 タイムラインダイジェストの残り未登録分。
            // DIGEST_007（同一期間ダイジェスト重複）/009（生成中の重複実行）/012（GENERATED 以外での
            // publish・discard）/013（再生成条件不成立）はいずれも状態競合 → 409。
            Map.entry("DIGEST_007", HttpStatus.CONFLICT),
            Map.entry("DIGEST_009", HttpStatus.CONFLICT),
            Map.entry("DIGEST_012", HttpStatus.CONFLICT),
            Map.entry("DIGEST_013", HttpStatus.CONFLICT),
            // 認可根治戦役 Wave 2 トランシェ2C: F09.6 directmail の *_NOT_FOUND は、対象エンティティが
            // 自スコープ外（BOLA）の場合にも (id, scopeType, scopeId) 複合フェッチで同一コードを返す存在秘匿の要。
            // Severity.WARN 既定の 400 のままだと IDOR 秘匿の慣例（他ドメイン同様）に反するため 404 へ上書きする。
            Map.entry("DM_001", HttpStatus.NOT_FOUND),                   // MAIL_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("DM_002", HttpStatus.NOT_FOUND),                   // TEMPLATE_NOT_FOUND（IDOR 秘匿 → 404）
            // 認可監査(Wave6 ロットG): F09.6 ダイレクトメール配信の残り未登録分。010(INSUFFICIENT_PERMISSION)は
            // 明確な認可拒否 → 403。003(NOT_DRAFT)/004(CANNOT_CANCEL)/005(ALREADY_SENT)は状態遷移
            // ガード、008/009(画像サイズ・形式)/011(予約日時)/012(SES通知形式)は入力検証のため
            // Severity.WARN 既定の 400 のまま。006(SES_SEND_ERROR)/007(IMAGE_UPLOAD_ERROR)は
            // Severity.ERROR 宣言どおり外部サービス障害として 500 が妥当（クライアント起因ではない）。
            Map.entry("DM_010", HttpStatus.FORBIDDEN),                   // INSUFFICIENT_PERMISSION → 403
            // 認可根治戦役 Wave 2 トランシェ2C: line（LINE連携 BotConfig / SnsFeed）の *_NOT_FOUND は、
            // 対象エンティティが自スコープ外（BOLA）の場合にも同一コードで返す存在秘匿の要。
            // Severity.WARN 既定の 400 のまま だと IDOR 秘匿の慣例（他ドメイン同様）に反するため 404 へ上書きする。
            Map.entry("LINE_001", HttpStatus.NOT_FOUND),                 // BOT_CONFIG_NOT_FOUND
            Map.entry("LINE_007", HttpStatus.NOT_FOUND),                 // SNS_FEED_CONFIG_NOT_FOUND（IDOR 秘匿 → 404）
            // 認可根治戦役 Wave 2 トランシェ2C: F01.4/F03.12 family の *_NOT_FOUND は、対象エンティティが
            // 自チーム外（BOLA）の場合にも同一コードで返す存在秘匿の要。Severity.WARN 既定の 400 のままだと
            // IDOR 秘匿の慣例（他ドメイン同様）に反するため 404 へ上書きする。
            // FAMILY_030（ケアリンク操作権限なし）は認可拒否のため 403 へ上書きする（児童 PII 防護）。
            Map.entry("FAMILY_008", HttpStatus.NOT_FOUND),               // COIN_TOSS_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("FAMILY_011", HttpStatus.NOT_FOUND),               // SHOPPING_LIST_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("FAMILY_013", HttpStatus.NOT_FOUND),               // SHOPPING_ITEM_NOT_FOUND（listId 紐付け検証・IDOR 秘匿 → 404）
            Map.entry("FAMILY_016", HttpStatus.NOT_FOUND),               // DUTY_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("FAMILY_018", HttpStatus.NOT_FOUND),               // ANNIVERSARY_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("FAMILY_025", HttpStatus.NOT_FOUND),               // CARE_LINK_NOT_FOUND（存在秘匿 → 404）
            Map.entry("FAMILY_029", HttpStatus.NOT_FOUND),               // 招待トークン不一致（存在秘匿 → 404）
            Map.entry("FAMILY_030", HttpStatus.FORBIDDEN),               // ケアリンク操作権限なし（当事者以外 → 403）
            // 認可監査 Wave6 ロットC: F01.4 family の残り未登録分。
            //  - FAMILY_003 ロール呼称変更不可（SYSTEM_ADMIN/GUEST）は書込禁止リソースへの操作拒否 → 403
            //    （TODO_073 SYSTEM_LABEL_IMMUTABLE と同じ流儀）
            //  - FAMILY_007 コイントス実行回数のレートリミット超過 → 429
            //  - FAMILY_009 コイントス共有済み・FAMILY_022 アーカイブ済みリストへのコピー・
            //    FAMILY_028 同一ペアのケアリンク重複・FAMILY_031 既にアクティブなケアリンクは状態競合 → 409
            //  - FAMILY_010 共有権限（実行者のみ）・FAMILY_015 削除権限（作成者のみ）は認可拒否 → 403
            //  - FAMILY_020 壁紙不在は単純な not-found → 404
            Map.entry("FAMILY_003", HttpStatus.FORBIDDEN),
            Map.entry("FAMILY_007", HttpStatus.TOO_MANY_REQUESTS),
            Map.entry("FAMILY_009", HttpStatus.CONFLICT),
            Map.entry("FAMILY_010", HttpStatus.FORBIDDEN),
            Map.entry("FAMILY_015", HttpStatus.FORBIDDEN),
            Map.entry("FAMILY_020", HttpStatus.NOT_FOUND),
            Map.entry("FAMILY_022", HttpStatus.CONFLICT),
            Map.entry("FAMILY_028", HttpStatus.CONFLICT),
            Map.entry("FAMILY_031", HttpStatus.CONFLICT),
            // CMP-261224-0933: FAMILY_033（当番の担当者が正式メンバーでない）は入力検証 → 400。
            // FAMILY_034（共有先のチャンネルが使えない）は、不在・他チーム・未参加などを区別しない存在秘匿 → 404。
            Map.entry("FAMILY_033", HttpStatus.BAD_REQUEST),
            Map.entry("FAMILY_034", HttpStatus.NOT_FOUND),
            // 認可根治戦役 第2波 ロットA: F04.8 contact の *_NOT_FOUND は、対象が自分のスコープ外
            // （他ユーザーの連絡先・招待トークン・事前拒否・申請）の場合にも同一コードを返す存在秘匿の要。
            // Severity.WARN 既定の 400 では存在秘匿の契約にならないため 404 へ上書きする。
            // CONTACT_007（スコープ参照権限なし）は明確な認可拒否のため 403 へ上書きする。
            Map.entry("CONTACT_006", HttpStatus.NOT_FOUND),              // 申請が見つからない（存在秘匿 → 404）
            Map.entry("CONTACT_007", HttpStatus.FORBIDDEN),              // スコープ参照権限なし → 403
            Map.entry("CONTACT_010", HttpStatus.NOT_FOUND),              // 事前拒否設定が見つからない（存在秘匿 → 404）
            Map.entry("CONTACT_014", HttpStatus.NOT_FOUND),              // 招待トークンが見つからない（存在秘匿 → 404）
            Map.entry("CONTACT_015", HttpStatus.NOT_FOUND),              // 連絡先が見つからない（存在秘匿 → 404）
            // 認可監査(Wave6 ロットG): F04.8 contact の残り未登録分。002(ハンドル重複)/005(既に連絡先)/
            // 011(既に事前拒否リストに登録)は状態競合 → 409。008(拒否から72時間以内の再申請)/
            // 009(同一相手への24時間1回制限)は MEMBER_INFO_008（REMIND_TOO_SOON）と同じ時間ベースの
            // レート制限 → 429。012(招待トークン無効/期限切れ)は ContactInviteTokenService.java:117,120
            // 実測で findByToken 直後に isValid() を判定しており、兄弟 CONTACT_014 と同じ
            // 招待トークン系の存在秘匿（EVENT_007/FAMILY_029/CONTACT_014等と同流儀）→ 404。
            // 001(ハンドル形式)/003(予約語)/004(自分自身への申請)/013(自己発行トークン使用不可)は
            // 入力検証・自己参照チェックのため 400 のまま。
            Map.entry("CONTACT_002", HttpStatus.CONFLICT),               // ハンドル重複 → 409
            Map.entry("CONTACT_005", HttpStatus.CONFLICT),               // 既に連絡先 → 409
            Map.entry("CONTACT_008", HttpStatus.TOO_MANY_REQUESTS),      // 拒否から72時間以内の再申請 → 429
            Map.entry("CONTACT_009", HttpStatus.TOO_MANY_REQUESTS),      // 同一相手への24時間1回制限 → 429
            Map.entry("CONTACT_011", HttpStatus.CONFLICT),               // 事前拒否重複 → 409
            Map.entry("CONTACT_012", HttpStatus.NOT_FOUND),              // 招待トークン無効/期限切れ（存在秘匿 → 404）
            // 認可根治戦役 Wave 2 トランシェ2C: F05.6 workflow（稟議/申請ワークフロー）は
            // entity 由来の scopeType/scopeId で認可判定するため、path/リクエストの scope 不一致・
            // 非所属者アクセスは同一コードで返す存在秘匿の要。Severity.WARN 既定の 400 のままだと
            // IDOR 秘匿の慣例（他ドメイン同様）に反するため 404 へ上書きする。
            Map.entry("WORKFLOW_001", HttpStatus.NOT_FOUND),             // TEMPLATE_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("WORKFLOW_002", HttpStatus.NOT_FOUND),             // REQUEST_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("WORKFLOW_005", HttpStatus.NOT_FOUND),             // COMMENT_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("WORKFLOW_006", HttpStatus.NOT_FOUND),             // ATTACHMENT_NOT_FOUND（IDOR 秘匿 → 404）
            // 承認判断は「指定承認者でない」という明確な認可拒否のため 403（Severity.WARN 既定の 400 を上書き）。
            Map.entry("WORKFLOW_009", HttpStatus.FORBIDDEN),             // NOT_APPROVER → 403
            Map.entry("WORKFLOW_015", HttpStatus.CONFLICT),              // OPTIMISTIC_LOCK_CONFLICT（version の食い違い → 409）
            Map.entry("WORKFLOW_016", HttpStatus.CONFLICT),              // TEMPLATE_STEPS_NOT_READY（提出時の状態の不備 → 409）
            Map.entry("WORKFLOW_017", HttpStatus.CONFLICT),              // APPROVER_UNAVAILABLE（提出時の状態の不備 → 409）
            Map.entry("WORKFLOW_018", HttpStatus.BAD_REQUEST),           // INVALID_SEAL（他人・不在・削除済みを畳む）
            // 認可監査(Wave6 ロットG): F05.6 ワークフローの残り未登録分。003(STEP_NOT_FOUND)は
            // 兄弟 TEMPLATE_NOT_FOUND/REQUEST_NOT_FOUND と同じ IDOR 秘匿の流儀 → 404。
            // 007(INVALID_STATUS_TRANSITION)/008(TEMPLATE_INACTIVE)/010(ALREADY_DECIDED)/
            // 014(SEAL_REQUIRED)は WorkflowRequestService/WorkflowApprovalService の状態/設定ゲート
            // であり Severity.WARN 既定の 400 のまま。012(INVALID_FIELD_VALUE)は badRequestCases で
            // 400 固定済み。004(APPROVER_NOT_FOUND)/013(INVALID_STEP_DEFINITION)は throw 元が
            // 存在しない未使用定数のため見送り。011(REQUIRED_FIELD_MISSING)/015(OPTIMISTIC_LOCK_CONFLICT)
            // は Severity.ERROR 宣言（既定500）のままだが、これは enum 定義側の Severity 是正が
            // 必要な製品欠陥であり本ロットの「ステータス写像とテストのみ」の範囲外のため直さず報告する。
            Map.entry("WORKFLOW_003", HttpStatus.NOT_FOUND),             // STEP_NOT_FOUND（IDOR 秘匿 → 404）
            // Wave3 member BOLA存在秘匿
            Map.entry("MEMBER_001", HttpStatus.NOT_FOUND),               // PAGE_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("MEMBER_002", HttpStatus.NOT_FOUND),               // SECTION_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("MEMBER_003", HttpStatus.NOT_FOUND),               // PROFILE_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("MEMBER_004", HttpStatus.NOT_FOUND),               // FIELD_NOT_FOUND（IDOR 秘匿 → 404）
            // 認可監査(Wave6 ロットG): F06.2 メンバー紹介の残り未登録分。005/006/007/008は
            // TeamPageService/MemberProfileService の作成時重複チェック（スラッグ・年度・
            // メインページ・登録ユーザー）であり、いずれも状態競合 → 409。011(コピー元ページ不正)/
            // 013/014(件数上限)は入力検証・上限超過のため 400 のまま。009/010/012/015は
            // throw 元が存在しない未使用定数のため見送り。
            Map.entry("MEMBER_005", HttpStatus.CONFLICT),                // DUPLICATE_SLUG → 409
            Map.entry("MEMBER_006", HttpStatus.CONFLICT),                // DUPLICATE_YEAR → 409
            Map.entry("MEMBER_007", HttpStatus.CONFLICT),                // DUPLICATE_MAIN_PAGE → 409
            Map.entry("MEMBER_008", HttpStatus.CONFLICT),                // DUPLICATE_USER → 409
            // CMP-260919-1140 Phase 1: メンバーサブタブ可視性 — 一覧タブへの PUBLIC 設定は入力検証エラー → 422
            Map.entry("MEMBER_016", HttpStatus.UNPROCESSABLE_ENTITY),    // MEMBER_LIST_PUBLIC_NOT_ALLOWED → 422
            // 認可根治戦役 Wave3 forms/disclosure BOLA存在秘匿: forms の *_NOT_FOUND は BOLA 存在秘匿のため 404、PDF 権限なしは 403。
            Map.entry("FORM_001", HttpStatus.NOT_FOUND),                 // TEMPLATE_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("FORM_002", HttpStatus.NOT_FOUND),                 // SUBMISSION_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("FORM_003", HttpStatus.NOT_FOUND),                 // PRESET_NOT_FOUND → 404
            Map.entry("FORM_023", HttpStatus.BAD_REQUEST),               // INVALID_FIELD_OPTIONS
            Map.entry("FORM_014", HttpStatus.FORBIDDEN),                 // PDF_ACCESS_DENIED → 403
            // ロットD追補: forms の残り未登録分。テンプレート/提出の状態競合系（ステータス不正・
            // 未公開・締切超過・提出後編集不可・PDF未生成/生成不可）は 409。
            Map.entry("FORM_004", HttpStatus.CONFLICT),                  // INVALID_TEMPLATE_STATUS
            Map.entry("FORM_005", HttpStatus.CONFLICT),                  // INVALID_SUBMISSION_STATUS
            Map.entry("FORM_006", HttpStatus.CONFLICT),                  // TEMPLATE_NOT_PUBLISHED
            Map.entry("FORM_007", HttpStatus.CONFLICT),                  // MAX_SUBMISSIONS_EXCEEDED
            Map.entry("FORM_008", HttpStatus.CONFLICT),                  // EDIT_AFTER_SUBMIT_NOT_ALLOWED
            Map.entry("FORM_010", HttpStatus.BAD_REQUEST),               // REQUIRED_FIELD_MISSING
            Map.entry("FORM_012", HttpStatus.CONFLICT),                  // TEMPLATE_DEADLINE_PASSED
            Map.entry("FORM_013", HttpStatus.CONFLICT),                  // PDF_NOT_GENERATED（前提未達 → 409）
            Map.entry("FORM_015", HttpStatus.CONFLICT),                  // PDF_GENERATION_NOT_ALLOWED（ステータス前提未達 → 409）
            // disclosure の DISCLOSURE_001/002 は cross-scope entity-mismatch 専用のため BOLA 存在秘匿の 404。
            Map.entry("DISCLOSURE_001", HttpStatus.NOT_FOUND),           // リソース不在 → 404
            Map.entry("DISCLOSURE_002", HttpStatus.NOT_FOUND),           // スコープ不一致（IDOR 秘匿 → 404）
            // 認可根治戦役 Wave3-B1: payment の *_NOT_FOUND は itemId 越境等の BOLA 存在秘匿のため 404。
            Map.entry("PAYMENT_001", HttpStatus.NOT_FOUND),              // PAYMENT_ITEM_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("PAYMENT_002", HttpStatus.NOT_FOUND),              // PAYMENT_NOT_FOUND（IDOR 秘匿 → 404）
            // 認可根治戦役 第2波（金銭）: 会費領収書 EP の宣言と実挙動を揃える。
            // ReceiptController / ReceiptService は「払い手または受益者本人のみ取得可・第三者は拒否」と
            // 宣言しているが、両コードが未登録のため Severity.WARN 既定の 400 が返っていた。
            Map.entry("PAYMENT_029", HttpStatus.NOT_FOUND),              // MEMBER_PAYMENT_NOT_FOUND（存在秘匿 → 404）
            Map.entry("PAYMENT_030", HttpStatus.NOT_FOUND),              // PAYMENT_ACCESS_DENIED（越境の存在秘匿で 404。PAYMENT_029 と同値）
            // 認可根治戦役 第2波（金銭）: 領収書マイページは自分宛の領収書のみ取得可。
            // ReceiptMyService は findByIdAndRecipientUserId で宛先本人に絞って引き当てるため、
            // 他人の receiptId は「不在」と区別せず 404 で秘匿するのが宣言どおりの挙動。
            Map.entry("RECEIPT_002", HttpStatus.NOT_FOUND),              // RECEIPT_NOT_FOUND（宛先不一致も含め 404 秘匿）
            // 認可監査 Wave6 ロットC: F08.4 領収書発行の残り未登録分。
            //  - RECEIPT_001/003/021 は単純な not-found → 404
            //  - RECEIPT_005（発行者設定未登録）/008（既に無効化済み）/009（未無効化での再発行）/
            //    019（下書きではない）/024（PENDING でない）はいずれも状態前提違反 → 409
            Map.entry("RECEIPT_001", HttpStatus.NOT_FOUND),
            Map.entry("RECEIPT_003", HttpStatus.NOT_FOUND),
            Map.entry("RECEIPT_005", HttpStatus.CONFLICT),
            Map.entry("RECEIPT_008", HttpStatus.CONFLICT),
            Map.entry("RECEIPT_009", HttpStatus.CONFLICT),
            Map.entry("RECEIPT_019", HttpStatus.CONFLICT),
            Map.entry("RECEIPT_021", HttpStatus.NOT_FOUND),
            Map.entry("RECEIPT_024", HttpStatus.CONFLICT),
            // RECEIPT_020（ロゴアップロード失敗）は Severity.ERROR だが、実際の発生原因は
            // 上限超過・非対応形式・MIME 偽装といった「入力の不備」である（F08.4 §9.4 AC-10）。
            // Severity は変えずに status だけ 400 へ写像する。
            Map.entry("RECEIPT_020", HttpStatus.BAD_REQUEST),
            // F08.12 運営領収書。既定 500 に落ちないよう status を明示する
            // （RECEIPT_020 が未登録で既定 500 になっていた前例を繰り返さない）。
            Map.entry("RECEIPT_025", HttpStatus.NOT_FOUND),              // 運営の発行者設定が未登録
            Map.entry("RECEIPT_026", HttpStatus.BAD_REQUEST),            // source 指定が必須
            Map.entry("RECEIPT_027", HttpStatus.BAD_REQUEST),            // source_ref の形式不正
            Map.entry("RECEIPT_028", HttpStatus.NOT_FOUND),              // 元データ不在
            Map.entry("RECEIPT_029", HttpStatus.CONFLICT),               // 元データが未入金
            Map.entry("RECEIPT_030", HttpStatus.NOT_FOUND),              // PDF 原本不在
            Map.entry("RECEIPT_031", HttpStatus.SERVICE_UNAVAILABLE),    // PDF 再試行上限
            Map.entry("RECEIPT_032", HttpStatus.CONFLICT),               // 未無効化からの再発行
            Map.entry("RECEIPT_033", HttpStatus.INTERNAL_SERVER_ERROR),  // PDF 原本のストレージ書き込み失敗
            Map.entry("RECEIPT_034", HttpStatus.INTERNAL_SERVER_ERROR),  // PDF 原本のハッシュ不一致（改ざんの疑い）
            // 認可根治戦役 Wave3-B3: moderation の createReReview は actionId 所有者検証(BOLA是正)で MODERATION_EXT_001、越境は 404。
            Map.entry("MODERATION_EXT_001", HttpStatus.NOT_FOUND),       // VIOLATION_NOT_FOUND（IDOR 秘匿 → 404）
            // 認可根治戦役 Wave3-B3: incident は entity 由来 scope で認可判定。ID 直指定 EP で scope 非所属は 404。
            Map.entry("INCIDENT_001", HttpStatus.NOT_FOUND),             // カテゴリ不在／越境（IDOR 秘匿 → 404）
            Map.entry("INCIDENT_002", HttpStatus.NOT_FOUND),             // インシデント不在／越境（IDOR 秘匿 → 404）
            Map.entry("INCIDENT_009", HttpStatus.NOT_FOUND),             // スケジュール不在／越境（IDOR 秘匿 → 404）
            // 認可根治戦役 Wave3 トランシェB5: supporter/property/gallery の *_NOT_FOUND は BOLA 存在秘匿のため 404。
            Map.entry("SUPPORTER_003", HttpStatus.NOT_FOUND),            // 申請不在/越境（IDOR 秘匿 → 404）
            Map.entry("PROPERTY_001", HttpStatus.NOT_FOUND),             // パッケージ不在/越境（IDOR 秘匿 → 404）
            Map.entry("PROPERTY_005", HttpStatus.NOT_FOUND),             // 業者不在/越境（IDOR 秘匿 → 404）
            Map.entry("GALLERY_001", HttpStatus.NOT_FOUND),              // ALBUM_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("GALLERY_002", HttpStatus.NOT_FOUND),              // PHOTO_NOT_FOUND（IDOR 秘匿 → 404）
            // GALLERY_007（UPLOAD_NOT_ALLOWED）は member アップロード不許可アルバムへの明確な認可拒否のため 403。
            Map.entry("GALLERY_007", HttpStatus.FORBIDDEN),              // UPLOAD_NOT_ALLOWED → 403
            // 認可監査(Wave6 ロットG): F06.2 ギャラリーの残り未登録分。004(DOWNLOAD_NOT_ALLOWED)は
            // 兄弟 GALLERY_007（UPLOAD_NOT_ALLOWED）と同じ「許可されていないアルバム操作」への
            // 明確な認可拒否 → 403。014(STORAGE_QUOTA_EXCEEDED)は FILE_SHARING_016 と同一の
            // F13 統合クォータ超過機構（GalleryMediaUploadService/SharedFileQuotaService 実測）
            // であり、兄弟コードと同じ状態競合 → 409（系統を割らない）。
            Map.entry("GALLERY_004", HttpStatus.FORBIDDEN),              // DOWNLOAD_NOT_ALLOWED → 403
            Map.entry("GALLERY_014", HttpStatus.CONFLICT),               // STORAGE_QUOTA_EXCEEDED (F13 統合クォータ超過)
            // 認可根治戦役 Wave3-B9: budget flat経路（transaction/category/fiscalYear/report）は
            // entity由来（またはfiscalYearId経由の親子鎖）scope認可。越境IDは既存の *_NOT_FOUND と
            // 同一コードで存在秘匿するため 404（Severity.WARN 既定の 400 を上書き）。
            Map.entry("BUDGET_003", HttpStatus.NOT_FOUND),               // 年度不在／越境（IDOR 秘匿 → 404）
            Map.entry("BUDGET_006", HttpStatus.NOT_FOUND),               // 費目不在／越境（IDOR 秘匿 → 404）
            Map.entry("BUDGET_009", HttpStatus.NOT_FOUND),               // 取引不在／越境（IDOR 秘匿 → 404）
            Map.entry("BUDGET_010", HttpStatus.NOT_FOUND),               // 報告書不在／越境（IDOR 秘匿 → 404）
            Map.entry("BUDGET_021", HttpStatus.NOT_FOUND),               // 添付ファイル不在／越境（IDOR 秘匿 → 404）
            Map.entry("BUDGET_024", HttpStatus.CONFLICT),                // CMP-260909-2152: 期間が未締め
            // 認可根治戦役 Wave3-B9: membership 会員証停止/再開・CheckinLocation は entity 由来 scope 認可。
            Map.entry("MEMBERSHIP_001", HttpStatus.NOT_FOUND),           // 会員証不在（IDOR 秘匿 → 404）
            Map.entry("MEMBERSHIP_019", HttpStatus.NOT_FOUND),           // 拠点不在／越境（IDOR 秘匿 → 404）
            // 認可監査 Wave6 ロットC: F02.1 QR会員証機能の残り未登録分。
            //  - MEMBERSHIP_004（SUPPORTER によるQR再生成拒否）は明確な認可拒否 → 403
            //  - MEMBERSHIP_003/009/010/016/017/018 はいずれも状態競合（非ACTIVE・無効化済み・
            //    二重スキャン・既にSUSPENDED・REVOKED再有効化不可・非SUSPENDED再有効化不可）→ 409
            Map.entry("MEMBERSHIP_003", HttpStatus.CONFLICT),
            Map.entry("MEMBERSHIP_004", HttpStatus.FORBIDDEN),
            Map.entry("MEMBERSHIP_009", HttpStatus.CONFLICT),
            Map.entry("MEMBERSHIP_010", HttpStatus.CONFLICT),
            Map.entry("MEMBERSHIP_016", HttpStatus.CONFLICT),
            Map.entry("MEMBERSHIP_017", HttpStatus.CONFLICT),
            Map.entry("MEMBERSHIP_018", HttpStatus.CONFLICT),
            Map.entry("MEMBERSHIP_023", HttpStatus.BAD_REQUEST),          // INVALID_CALENDAR_COLOR
            Map.entry("MEMBERSHIP_024", HttpStatus.NOT_FOUND),            // SCOPE_MEMBER_NOT_FOUND（存在秘匿）
            // 認可根治戦役 Wave3-B10: knowledgebase の revision/page 親子束縛（pageId/revisionId/
            // parentId/templateId/newParentId）は BOLA 存在秘匿のため 404（Severity.WARN 既定の 400 を上書き）。
            Map.entry("KB_001", HttpStatus.NOT_FOUND),                   // PAGE_NOT_FOUND（親/移動先/revision所属page束縛も同一コード・IDOR秘匿→404）
            Map.entry("KB_007", HttpStatus.NOT_FOUND),                   // REVISION_NOT_FOUND（page束縛・IDOR秘匿→404）
            Map.entry("KB_010", HttpStatus.NOT_FOUND),                   // TEMPLATE_NOT_FOUND（scope束縛・IDOR秘匿→404）
            // 認可監査(Wave6 ロットG): ナレッジベースの残り未登録分。002(アクセス権限がない)は
            // 明確な認可拒否 → 403。003(スラッグ重複)/006(バージョン不一致・楽観排他)は状態競合 → 409。
            // 011(システムテンプレート変更不可)は書込禁止リソースへの操作拒否 → 403。
            // 004(階層深さ上限)/008(お気に入り上限)/009(ピン留め上限)/012(テンプレート上限)は
            // 上限超過のため 400 のまま。005(循環参照検出)は入力検証のため 400 のまま。
            Map.entry("KB_002", HttpStatus.FORBIDDEN),                   // アクセス権限がない → 403
            Map.entry("KB_003", HttpStatus.CONFLICT),                    // スラッグ重複 → 409
            Map.entry("KB_006", HttpStatus.CONFLICT),                    // バージョン不一致（楽観排他） → 409
            Map.entry("KB_011", HttpStatus.FORBIDDEN),                   // システムテンプレート変更不可 → 403
            Map.entry("KB_013", HttpStatus.CONFLICT),                    // ページ作成の混雑（待ち時間超過） → 409
            // 認可根治戦役 Wave3-B10: translation（content/assignment）の *_NOT_FOUND は
            // 対象ID直指定（translationId/assignmentId）に対する scope 束縛不一致（BOLA）を含む
            // 存在秘匿のため 404（Severity.WARN 既定の 400 を上書き）。
            Map.entry("TRANSLATION_002", HttpStatus.NOT_FOUND),          // TRANSLATION_NOT_FOUND（scope束縛・IDOR秘匿→404）
            Map.entry("TRANSLATION_009", HttpStatus.NOT_FOUND),          // ASSIGNMENT_NOT_FOUND（translation/scope束縛・IDOR秘匿→404）
            // 認可根治戦役 Wave3-B7: cms（ブログ）の *_NOT_FOUND は、対象エンティティが自スコープ外
            // （BOLA・revisionId が postId 配下でない場合を含む）でも同一コードで返す存在秘匿の要。
            // Severity.WARN 既定の 400 のままだと IDOR 秘匿の慣例（他ドメイン同様）に反するため 404 へ上書きする。
            Map.entry("CMS_001", HttpStatus.NOT_FOUND),                  // POST_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("CMS_002", HttpStatus.NOT_FOUND),                  // TAG_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("CMS_003", HttpStatus.NOT_FOUND),                  // SERIES_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("CMS_004", HttpStatus.NOT_FOUND),                  // REVISION_NOT_FOUND（親post不一致BOLA → 404）
            // 認可監査 Wave6 ロットC: F06.1 CMS・ブログの残り未登録分。
            //  - CMS_006/008/010/021 は重複・状態遷移違反・既に公開済み・既にリアクション済み等の状態競合 → 409
            //  - CMS_012（ソーシャルプロフィール名義記事の共有不可）は書込禁止リソースへの操作拒否 → 403
            //    （TODO_073 SYSTEM_LABEL_IMMUTABLE と同じ流儀）
            //  - CMS_022（リアクション不在）/024（チーム不在）/025（組織不在）は not-found → 404
            //    （CMS_024/025 は兄弟 TEAM_001/ORG_001 と揃える）
            Map.entry("CMS_005", HttpStatus.CONFLICT),                   // DUPLICATE_SLUG（同一スコープの slug 重複）
            Map.entry("CMS_006", HttpStatus.CONFLICT),
            Map.entry("CMS_008", HttpStatus.CONFLICT),
            Map.entry("CMS_009", HttpStatus.CONFLICT),                   // VERSION_CONFLICT（記事の楽観ロック。PUT・自動保存）
            Map.entry("CMS_010", HttpStatus.CONFLICT),
            Map.entry("CMS_012", HttpStatus.FORBIDDEN),
            Map.entry("CMS_021", HttpStatus.CONFLICT),
            Map.entry("CMS_022", HttpStatus.NOT_FOUND),
            Map.entry("CMS_023", HttpStatus.CONFLICT),
            Map.entry("CMS_024", HttpStatus.NOT_FOUND),
            Map.entry("CMS_025", HttpStatus.NOT_FOUND),
            // CMS_013・019・026（旧共有 API）は欠番（CMP-261216-1649 で撤去。番号は再利用しない）
            // CMS_027（自動採番 slug の割り当てが同時作成と競合し続けた）は再送で解消する競合 → 409
            Map.entry("CMS_027", HttpStatus.CONFLICT),
            // CMS_028（記事作成・複製がデッドロックの再試行上限に達した）は一時的な混雑 → 503（再送で解消）
            Map.entry("CMS_028", HttpStatus.SERVICE_UNAVAILABLE),
            // CMS_029（閲覧できない状態の記事へのプレビュー発行）は記事の状態と操作の競合 → 409
            Map.entry("CMS_029", HttpStatus.CONFLICT),
            // CMS_030（公開中・アーカイブ済みの記事への自動保存・CMP-261206-0729）は記事の状態と操作の競合 → 409
            Map.entry("CMS_030", HttpStatus.CONFLICT),
            // CMP-261207-0834 掲載申請: CMS_031（有料記事の申請不可）・CMS_032（審査待ちの重複）・
            // CMS_034（承認時に申請者が掲載先を脱退済み）は状態と操作の競合 → 409、
            // CMS_033（申請の不存在。他人・審査権の無い申請も同一に畳む）は存在秘匿の 404
            Map.entry("CMS_031", HttpStatus.CONFLICT),
            Map.entry("CMS_032", HttpStatus.CONFLICT),
            Map.entry("CMS_033", HttpStatus.NOT_FOUND),
            Map.entry("CMS_034", HttpStatus.CONFLICT),
            // 認可根治戦役 Wave3-B12notif: confirmable notification（F04.9）の NOT_FOUND は存在秘匿の 404。
            // Severity.WARN 既定の 400 のままだと存在有無が漏れる（他ドメイン同様の慣例に合わせて上書き）。
            // CMP-260923-0954 W3b: 他スコープの通知 ID は不在 ID と同一の NOT_FOUND に畳むため、
            // 専用の SCOPE_MISMATCH コード（と本写像）は廃止した。
            Map.entry("CONFIRMABLE_NOTIFICATION_NOT_FOUND", HttpStatus.NOT_FOUND),
            // 認可根治戦役 Wave7: テンプレートの templateId↔pathスコープ突合の BOLA 対策で
            // TEMPLATE_NOT_FOUND を存在秘匿の404に上書きする（CMS_004 と同様、不存在・スコープ
            // 不一致のいずれも同一コードで返す）。Severity.WARN 既定の 400 のままだと
            // 実在有無が漏れる。
            Map.entry("CONFIRMABLE_NOTIFICATION_TEMPLATE_NOT_FOUND", HttpStatus.NOT_FOUND),
            // 認可根治戦役 Wave5: ticket（F08.5 回数券）の *_NOT_FOUND は、対象エンティティが自チーム外、
            // または顧客面で他人の所有物である場合にも同一コードで返す存在秘匿の要。
            // Severity.WARN 既定の 400 のままだと ID の実在有無が判別でき、購入者の存在が推測可能になる。
            Map.entry("TICKET_001", HttpStatus.NOT_FOUND),               // PRODUCT_NOT_FOUND（teamId 束縛・IDOR 秘匿 → 404）
            Map.entry("TICKET_002", HttpStatus.NOT_FOUND),               // BOOK_NOT_FOUND（teamId 束縛＋所有者不一致 → 404）
            Map.entry("TICKET_003", HttpStatus.NOT_FOUND),               // CONSUMPTION_NOT_FOUND（親book不一致BOLA → 404）
            Map.entry("TICKET_004", HttpStatus.NOT_FOUND),               // PAYMENT_NOT_FOUND（book 経由束縛・IDOR 秘匿 → 404）
            // 認可監査 Wave6 ロットC: F08.5 回数券の残り未登録分。
            // TICKET_007/008/011/012/015/016/018/019/020/021/022 はいずれも「現在の状態では実行できない」
            // 業務ルール違反（残数0・非ACTIVE・取消済み・期限超過・販売停止中等）のため状態競合 → 409。
            // TICKET_023(QR_TOKEN_INVALID)/024(QR_PAYLOAD_INVALID) は兄弟 JOB_QR_TOKEN_EXPIRED/
            // JOB_QR_SHORT_CODE_NOT_FOUND（いずれも400）と揃え、未登録のまま 400 で正しい。
            Map.entry("TICKET_007", HttpStatus.CONFLICT),
            Map.entry("TICKET_008", HttpStatus.CONFLICT),
            Map.entry("TICKET_011", HttpStatus.CONFLICT),
            Map.entry("TICKET_012", HttpStatus.CONFLICT),
            Map.entry("TICKET_015", HttpStatus.CONFLICT),
            Map.entry("TICKET_016", HttpStatus.CONFLICT),
            Map.entry("TICKET_018", HttpStatus.CONFLICT),
            Map.entry("TICKET_019", HttpStatus.CONFLICT),
            Map.entry("TICKET_020", HttpStatus.CONFLICT),
            Map.entry("TICKET_021", HttpStatus.CONFLICT),
            Map.entry("TICKET_022", HttpStatus.CONFLICT),
            // 陣 A2b: 期限後の消化（ACTIVE のまま期限を過ぎた冊）も状態競合として 409。
            Map.entry("TICKET_029", HttpStatus.CONFLICT),
            // 認可根治戦役 Wave7: service（F07.1 カスタムフィールド定義・設定、テンプレート）は
            // teamId/organizationId 束縛で fetch した entity 由来スコープで認可する。他スコープの
            // ID を自スコープの scopeId で叩いた場合（BOLA）も同一コードで返す存在秘匿の要のため 404
            //（Severity.WARN 既定の 400 のままだと「404 で秘匿したつもり」の看板倒れになる）。
            Map.entry("SERVICE_RECORD_002", HttpStatus.NOT_FOUND),       // FIELD_NOT_FOUND（teamId 束縛・IDOR 秘匿 → 404）
            Map.entry("SERVICE_RECORD_003", HttpStatus.NOT_FOUND),       // TEMPLATE_NOT_FOUND（teamId/organizationId 束縛・IDOR 秘匿 → 404）
            // ロットD追補: service（F07.1 サービス履歴）の未登録分。RECORD_NOT_FOUND/ATTACHMENT_NOT_FOUND は
            // findByIdAndTeamId 等で teamId 束縛して fetch した entity 由来スコープであり、越境時も同一コードで
            // 返す存在秘匿の要のため 404（Severity.WARN 既定の 400 を上書き）。
            Map.entry("SERVICE_RECORD_001", HttpStatus.NOT_FOUND),       // RECORD_NOT_FOUND（teamId 束縛・IDOR 秘匿 → 404）
            Map.entry("SERVICE_RECORD_004", HttpStatus.NOT_FOUND),       // ATTACHMENT_NOT_FOUND（recordId 束縛の親子BOLA → 404）
            Map.entry("SERVICE_RECORD_021", HttpStatus.NOT_FOUND),       // SETTINGS_NOT_FOUND（チーム設定未作成 → 404）
            // 既に確定済みの記録を再確定しようとする状態競合 → 409
            Map.entry("SERVICE_RECORD_010", HttpStatus.CONFLICT),        // ALREADY_CONFIRMED
            // ダッシュボード共有・リアクション機能が無効なチームでの操作拒否は権限不足ではなく
            // 機能フラグによる拒否だが、既存の FRIEND_FEATURE_DISABLED（SOCIAL_109）と流儀を揃え 403。
            Map.entry("SERVICE_RECORD_013", HttpStatus.FORBIDDEN),       // DASHBOARD_NOT_ENABLED
            Map.entry("SERVICE_RECORD_014", HttpStatus.FORBIDDEN),       // REACTION_NOT_ENABLED
            // 自分以外の記録へのリアクションは対象の存在を知った上での権限不足 → 403
            Map.entry("SERVICE_RECORD_015", HttpStatus.FORBIDDEN),       // NOT_OWN_RECORD
            // CMP-261216-1048: 施術記録の担当者がチームに MEMBER 種別で在籍する有効な ADMIN / DEPUTY_ADMIN でない → 422
            //（カルテの CHART_022 と同じ判定・同じ扱い。存在しない利用者も同じ 422 にして利用者の有無を漏らさない）。
            Map.entry("SERVICE_RECORD_023", HttpStatus.UNPROCESSABLE_ENTITY), // STAFF_NOT_IN_TEAM
            // サービス記録の対象者がチームに MEMBER 種別で在籍する有効な利用者でない → 422（担当者と同じ扱い。利用者の有無を漏らさない）
            Map.entry("SERVICE_RECORD_024", HttpStatus.UNPROCESSABLE_ENTITY), // TARGET_MEMBER_NOT_ELIGIBLE
            // 認可根治戦役 Wave7: proxyvote（F08.3 議案の投票開始/終了）は motionId → session の
            // entity 由来スコープで認可する。存在しない／越境の議案・セッションは同一コードで
            // 秘匿するため 404（Severity.WARN 既定の 400 を上書き）。
            Map.entry("PROXY_VOTE_001", HttpStatus.NOT_FOUND),           // SESSION_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("PROXY_VOTE_002", HttpStatus.NOT_FOUND),           // MOTION_NOT_FOUND（IDOR 秘匿 → 404）
            // 認可根治戦役 Wave7: onboarding（メンバー本人の進捗詳細取得/ステップ完了）は
            // progress.userId と本人を突合し、不一致は同一コードで返す存在秘匿のため 404
            //（Severity.WARN 既定の 400 のままだと「404 で秘匿したつもり」の看板倒れになる）。
            Map.entry("ONBOARDING_003", HttpStatus.NOT_FOUND),           // PROGRESS_NOT_FOUND（本人以外は IDOR 秘匿 → 404）
            // ─────────────────────────────────────────────────────────────
            // エラーコード HTTP ステータス契約の全数分類（2026-07-29・関連 #2468）
            //
            // Severity.ERROR 既定の 500 を返していたコードのうち「サーバ側の障害ではなく
            // クライアント起因」と分類したものは、定義側の Severity を ERROR → WARN に正した
            // （＝既定 400）。件数上限・入力不備の類は本リポジトリの圧倒的多数が 400 であり
            //（「上限超過」系 154 件中 400 が 113 件・409 は 21 件）、既定 400 で揃うため
            // ここには登録していない。件数上限を 409 に倒すと、enum 定数名まで同一の兄弟コード
            //（例: RESERVATION_015 と SCHEDULE_008 の MAX_REMINDERS_EXCEEDED）と割れる。
            //
            // 下記 1 件のみ、既定 400 では表現できない契約があるため明示登録する。
            //
            // F03.11 市（募集）§5.2 / §17.5: 未払いのキャンセル料が残っている状態での申込は
            // 設計書が 402 Payment Required を契約として明示している（未払い決済リンクを返す前提）。
            // Severity.ERROR 既定の 500 のままでは「サーバ障害」に見え、支払い導線に繋がらなかった。
            Map.entry("RECRUITMENT_300", HttpStatus.FORBIDDEN),          // PENALTY_ACTIVE（募集ペナルティによる申込ブロック）
            Map.entry("RECRUITMENT_301", HttpStatus.PAYMENT_REQUIRED),   // CANCELLATION_PAYMENT_FAILED（未払いキャンセル料による申込ブロック）
            // ─────────────────────────────────────────────────────────────
            // 宣言と実挙動の一致（2026-07-30・#2468 / 番人 ErrorCodeHttpStatusDeclarationGuardTest）
            //
            // 以下は ErrorCode 定義側の Javadoc（および対応する設計書のエラー表）が返すべき
            // HTTP ステータスを明示しているのに本表へ未登録で、実際には Severity 既定
            // （WARN=400 / ERROR=500）が返っていたものである。とくに 404 を宣言している
            // コードが未登録のままだと「不在も越境も同一コードに畳んで存在を秘匿する」という
            // 設計意図が実現されない。以後の取りこぼしは番人テスト
            // {@link com.mannschaft.app.common.architecture.ErrorCodeHttpStatusDeclarationGuardTest}
            // が機械的に検出する。
            //
            // F02.6 お知らせウィジェット §「認可・可視性」: 不在／非帰属／不可視をすべて
            // ANNOUNCE_001 に畳んで存在を秘匿し、権限不足は ANNOUNCE_002 で 403 を返す契約。
            Map.entry("ANNOUNCE_001", HttpStatus.NOT_FOUND),             // 不在・非帰属・不可視を畳んだ存在秘匿 → 404
            Map.entry("ANNOUNCE_002", HttpStatus.FORBIDDEN),             // 操作権限なし（著者でも ADMIN でもない。お知らせ化は除く）→ 403
            Map.entry("ANNOUNCE_003", HttpStatus.CONFLICT),              // 同一コンテンツの重複登録 → 409
            Map.entry("ANNOUNCE_004", HttpStatus.CONFLICT),              // ピン留め上限（5件）到達 → 409
            Map.entry("ANNOUNCE_006", HttpStatus.NOT_FOUND),             // 対象コンテンツ不在（お知らせ化の元の他スコープ・個人ブログ・作成資格なしも畳む。CMP-261202-1137）→ 404
            Map.entry("ANNOUNCE_008", HttpStatus.NOT_FOUND),             // テンプレート不在 → 404
            Map.entry("ANNOUNCE_009", HttpStatus.FORBIDDEN),             // テンプレート操作権限なし → 403
            Map.entry("ANNOUNCE_010", HttpStatus.CONFLICT),              // テンプレート上限超過 → 409
            Map.entry("ANNOUNCE_011", HttpStatus.SERVICE_UNAVAILABLE),  // 組織告知一覧の継続トークン（Valkey）障害 → 503
            Map.entry("BROADCAST_003", HttpStatus.BAD_REQUEST),         // 一斉配信テンプレート不在・他スコープ → 400（F01.2.1 §8.6。存在を区別しない）
            Map.entry("ORG_064", HttpStatus.NOT_FOUND), // F01.2.1 §11 チームグループが見つかりません
            Map.entry("ORG_065", HttpStatus.CONFLICT), // F01.2.1 §11 同じ名前のチームグループがすでにあります
            Map.entry("ORG_066", HttpStatus.UNPROCESSABLE_ENTITY), // F01.2.1 §11 チームグループは1組織あたり100件までです
            Map.entry("ORG_067", HttpStatus.CONFLICT), // F01.2.1 §11 この組織ではチームグループ機能が無効です
            Map.entry("ORG_068", HttpStatus.CONFLICT), // F01.2.1 §11 チームグループの構成が変わっています。画面を更新してください
            Map.entry("ORG_069", HttpStatus.BAD_REQUEST), // F01.2.1 §11 この組織に加盟していないチームが含まれています
            Map.entry("ORG_070", HttpStatus.UNPROCESSABLE_ENTITY), // F01.2.1 §11 グループ選択を必須にするには、グループ機能を有効にしてグループを1件以上作成してください
            Map.entry("TEAM_064", HttpStatus.FORBIDDEN), // F01.2.1 §11 この組織はチームからの加盟申請を受け付けていません
            Map.entry("TEAM_065", HttpStatus.CONFLICT), // F01.2.1 §11 このチームはすでにこの組織に加盟しています
            Map.entry("TEAM_066", HttpStatus.CONFLICT), // F01.2.1 §11 このチームとこの組織の間には、処理中の申請または招待があります
            Map.entry("TEAM_067", HttpStatus.BAD_REQUEST), // F01.2.1 §11 この組織への申請にはチームグループの選択が必要です
            Map.entry("TEAM_068", HttpStatus.FORBIDDEN), // F01.2.1 §11 現在この組織には申請（招待）できません
            Map.entry("TEAM_069", HttpStatus.UNPROCESSABLE_ENTITY), // F01.2.1 §11 同時に申請できる組織は10件までです
            Map.entry("TEAM_070", HttpStatus.NOT_FOUND), // F01.2.1 §11 申請・招待・加盟が見つかりません
            Map.entry("TEAM_071", HttpStatus.CONFLICT), // F01.2.1 §11 この申請・招待はすでに処理されています
            Map.entry("TEAM_072", HttpStatus.BAD_REQUEST), // F01.2.1 §11 指定したチームグループは選択できません
            // CMP-261124-0159 チーム公開範囲によるコンテンツ閲覧上限（F01.2 02）: 非公開チームへのサポーター追加の拒否は 403、
            // 公開→メンバー限定の変更で外れる確認（confirmSupporterRemoval）が無いときは 409（何も変更しない）
            Map.entry("TEAM_073", HttpStatus.FORBIDDEN), // メンバー限定のチームにはサポーターを追加できません
            Map.entry("TEAM_074", HttpStatus.CONFLICT), // 公開範囲をメンバー限定にするには確認が必要です
            Map.entry("TEAM_075", HttpStatus.CONFLICT), // slug 自動採番失敗（候補枯渇／同時作成の競合）
            Map.entry("ORG_071", HttpStatus.CONFLICT), // slug 自動採番失敗（候補枯渇／同時作成の競合）
            Map.entry("BROADCAST_006", HttpStatus.BAD_REQUEST), // F01.2.1 §11 指定したチームグループは選択できません
            Map.entry("BROADCAST_007", HttpStatus.BAD_REQUEST), // F01.2.1 §11 この組織ではチームグループ機能が無効です
            Map.entry("BROADCAST_008", HttpStatus.BAD_REQUEST), // F01.2.1 §11 範囲の指定が正しくありません（開始が終了より後ろです）
            Map.entry("BROADCAST_009", HttpStatus.BAD_REQUEST), // F01.2.1 §11 対象になる人がいません
            Map.entry("BROADCAST_010", HttpStatus.BAD_REQUEST), // F01.2.1 §11 個別に選べるチームは500までです。「すべてのチーム」かチームグループを使ってください
            Map.entry("BROADCAST_011", HttpStatus.BAD_REQUEST), // F01.2.1 §11 チームの個別指定とチームグループ指定は同時に使えません
            Map.entry("BROADCAST_012", HttpStatus.BAD_REQUEST), // F01.2.1 §11 チームの告知ではチームグループを指定できません
            Map.entry("BROADCAST_013", HttpStatus.BAD_REQUEST), // F01.2.1 §11 テンプレートの範囲に削除されたチームグループが含まれています。範囲を選び直してください
            // 405 は handleMethodNotSupported が直接返しており本表を経由しないが、
            // BusinessException 経路で投げられた場合にも宣言どおり 405 になるよう登録する
            //（兄弟の COMMON_005 も同じ理由で登録済み）。
            Map.entry(CommonErrorCode.COMMON_004.getCode(), HttpStatus.METHOD_NOT_ALLOWED),
            // F09.14 重要事項説明書 §4 エラー表: 409/412/422/429/503 を契約として明示している。
            Map.entry("DISCLOSURE_003", HttpStatus.CONFLICT),            // バージョン競合（楽観ロック）→ 409
            Map.entry("DISCLOSURE_005", HttpStatus.PRECONDITION_FAILED), // property_history モジュール未有効 → 412
            Map.entry("DISCLOSURE_006", HttpStatus.UNPROCESSABLE_ENTITY),// 様式の有効期限切れ → 422
            Map.entry("DISCLOSURE_007", HttpStatus.UNPROCESSABLE_ENTITY),// 必須項目未入力 → 422
            Map.entry("DISCLOSURE_008", HttpStatus.UNPROCESSABLE_ENTITY),// 自動引用元データ取得不可 → 422
            Map.entry("DISCLOSURE_009", HttpStatus.TOO_MANY_REQUESTS),   // エクスポート頻度制限 → 429
            Map.entry("DISCLOSURE_010", HttpStatus.SERVICE_UNAVAILABLE), // 生成サービス一時障害 → 503（従来 500）
            Map.entry("DISCLOSURE_011", HttpStatus.UNPROCESSABLE_ENTITY),// 自動削除予定日の延長範囲違反 → 422
            Map.entry("DISCLOSURE_013", HttpStatus.UNPROCESSABLE_ENTITY),// カスタム様式の件数上限超過 → 422
            Map.entry("DISCLOSURE_014", HttpStatus.FORBIDDEN),           // システム提供様式の編集／削除拒否 → 403
            // F09.12 備品ランキング §エラー表: 404/409 を契約として明示している。
            Map.entry("ERANK_002", HttpStatus.CONFLICT),                 // 二重 opt-out → 409
            Map.entry("ERANK_003", HttpStatus.NOT_FOUND),                // opt-out 未設定で DELETE → 404
            Map.entry("ERANK_004", HttpStatus.NOT_FOUND),                // 除外設定不在 → 404
            Map.entry("ERANK_005", HttpStatus.CONFLICT),                 // 集計バッチの二重起動 → 409
            Map.entry("ERANK_006", HttpStatus.CONFLICT),                 // 除外設定の重複 → 409
            // F09.13 物件履歴台帳 §4 エラー表: 409/413/422/429 を契約として明示している。
            Map.entry("PROPERTY_003", HttpStatus.CONFLICT),              // バージョン競合（楽観ロック）→ 409
            Map.entry("PROPERTY_006", HttpStatus.CONFLICT),              // 業者名重複 → 409
            Map.entry("PROPERTY_007", HttpStatus.UNPROCESSABLE_ENTITY),  // BudgetTransaction 連携エラー → 422
            Map.entry("PROPERTY_008", HttpStatus.UNPROCESSABLE_ENTITY),  // SharedFile が他スコープで紐付け不可 → 422
            Map.entry("PROPERTY_009", HttpStatus.PAYLOAD_TOO_LARGE),     // 添付ファイル数上限超過 → 413
            Map.entry("PROPERTY_010", HttpStatus.TOO_MANY_REQUESTS),     // エクスポート頻度制限 → 429
            // F03.11 市（募集）§9.10: 表示済みキャンセル料と実額の乖離は再試算を促す 409。
            Map.entry("RECRUITMENT_308", HttpStatus.CONFLICT),           // CANCELLATION_FEE_MISMATCH → 409
            // F03.11.1 §10.1: 徴収済み（PAID）への免除は「免除」ではなく「返金」の話であり、状態遷移違反 → 409。
            Map.entry("RECRUITMENT_315", HttpStatus.CONFLICT),           // CANCELLATION_FEE_ALREADY_PAID → 409
            Map.entry("RECRUITMENT_320", HttpStatus.CONFLICT),           // CANCELLATION_POLICY_IN_USE → 409
            // F03.11 市（募集）ErrorCodeHttpStatusDeclarationGuardTest 是正（ロットA）:
            // 募集本体・テンプレート・NO_SHOW記録・ペナルティの不在（IDOR 秘匿含む）→ 404。
            // 全 throw 元（RecruitmentListingService/RecruitmentParticipantService/
            // RecruitmentNoShowService/RecruitmentSubcategoryService/RecruitmentCancellationPolicyService/
            // RecruitmentTemplateService）を確認し、いずれも findById 系の解決失敗のみで throw される。
            // PENALTY_SETTING_NOT_FOUND（RECRUITMENT_312）は throw 元が存在しない未使用定数のため対象外。
            Map.entry("RECRUITMENT_001", HttpStatus.NOT_FOUND),          // LISTING_NOT_FOUND
            Map.entry("RECRUITMENT_313", HttpStatus.NOT_FOUND),          // TEMPLATE_NOT_FOUND
            Map.entry("RECRUITMENT_309", HttpStatus.NOT_FOUND),          // NO_SHOW_RECORD_NOT_FOUND
            Map.entry("RECRUITMENT_310", HttpStatus.NOT_FOUND),          // PENALTY_NOT_FOUND
            // DRAFT_VIEW_DENIED: CMP-261217-1435 以降 throw 元なし。下書きを見られない人には存在を知らせないため、
            // 詳細・申込・試算・書き込み系とも不在と同じ RECRUITMENT_001（404）に統一した（判定は RecruitmentListingFacade）。
            // 番号の再利用を避け、古いクライアントの訳（FE ロケール）と対応を保つため、定数と宣言は残す。
            Map.entry("RECRUITMENT_020", HttpStatus.FORBIDDEN),          // DRAFT_VIEW_DENIED
            // 状態遷移違反（不正な状態遷移・DRAFT申込不可・完了済み編集不可・重複申込/キャンセル/異議）→ 409。
            // throw 元（RecruitmentListingService/RecruitmentParticipantService/RecruitmentNoShowService/
            // RecruitmentSubcategoryService/RecruitmentPenaltyService）はいずれも現在の状態を理由に
            // 操作を拒否するガードであり、入力値自体の不備ではない。
            Map.entry("RECRUITMENT_100", HttpStatus.CONFLICT),           // INVALID_STATE_TRANSITION
            Map.entry("RECRUITMENT_102", HttpStatus.CONFLICT),           // ALREADY_CANCELLED
            Map.entry("RECRUITMENT_103", HttpStatus.CONFLICT),           // DRAFT_NOT_APPLICABLE
            Map.entry("RECRUITMENT_104", HttpStatus.CONFLICT),           // COMPLETED_NOT_EDITABLE
            Map.entry("RECRUITMENT_105", HttpStatus.CONFLICT),           // ALREADY_APPLIED
            Map.entry("RECRUITMENT_311", HttpStatus.CONFLICT),           // ALREADY_DISPUTED
            // ErrorCode ステータス写像是正ロットA: 短時間の申込多発はレート制限であり 429 が正しい
            // （他ドメインの *_RATE_LIMITED と同型。RecruitmentParticipantService.apply）。
            Map.entry("RECRUITMENT_208", HttpStatus.TOO_MANY_REQUESTS),  // APPLY_RATE_LIMIT_EXCEEDED
            // 以下は入力値の件数上限・締切超過であり、本表冒頭の「上限超過系は既定 400 に揃える」
            // 方針（本リポジトリの圧倒的多数が 400）に従い据え置く: RECRUITMENT_101
            // （DEADLINE_EXCEEDED、RESERVATION_026 CANCEL_DEADLINE_PASSED と同型）、
            // RECRUITMENT_106（WAITLIST_LIMIT_EXCEEDED、RESERVATION_049 と同型）。
            // F08.8 修繕計画: カンバン／カード／申し送りパック／任期はテナント・スコープ不一致を
            // 同一コードに畳んで存在を秘匿する設計のため 404（定義側 Javadoc が明示）。
            Map.entry("REPAIR_PLAN_017", HttpStatus.NOT_FOUND),          // KANBAN_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("REPAIR_PLAN_018", HttpStatus.NOT_FOUND),          // CARD_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("REPAIR_PLAN_020", HttpStatus.NOT_FOUND),          // PACK_NOT_FOUND（IDOR 秘匿 → 404）
            Map.entry("REPAIR_PLAN_021", HttpStatus.NOT_FOUND),          // TERM_NOT_FOUND（IDOR 秘匿 → 404）
            // F08.7.1 大会連絡スペース: 不在・非参加を同一コードに畳んで秘匿するため 404。
            Map.entry("TOUR_029", HttpStatus.NOT_FOUND),                 // CONTACT_SPACE_NOT_FOUND（IDOR 秘匿 → 404）
            // F17.1 村ニュースレター §4.2: 凍結済み号の集計値更新は状態遷移違反のため 409
            //（兄弟の VILLAGE_086 / VILLAGE_089 と流儀を揃える）。
            Map.entry("VILLAGE_087", HttpStatus.CONFLICT),               // NEWSLETTER_ISSUE_ALREADY_FROZEN → 409
            // F05.2 回覧板: 不在は存在秘匿のため 404、状態不整合・重複登録は 409、
            // 権限拒否は 403（Severity.WARN 既定の 400 を上書き）。CirculationErrorCode の Javadoc に対応。
            Map.entry("CIRCULATION_001", HttpStatus.NOT_FOUND),          // DOCUMENT_NOT_FOUND（スコープ不一致も畳む秘匿）
            Map.entry("CIRCULATION_002", HttpStatus.NOT_FOUND),          // RECIPIENT_NOT_FOUND（本人以外も畳む秘匿）
            Map.entry("CIRCULATION_003", HttpStatus.NOT_FOUND),          // ATTACHMENT_NOT_FOUND
            Map.entry("CIRCULATION_004", HttpStatus.NOT_FOUND),          // COMMENT_NOT_FOUND（他文書も畳む秘匿）
            Map.entry("CIRCULATION_005", HttpStatus.CONFLICT),           // INVALID_DOCUMENT_STATUS
            Map.entry("CIRCULATION_006", HttpStatus.CONFLICT),           // INVALID_RECIPIENT_STATUS
            Map.entry("CIRCULATION_007", HttpStatus.CONFLICT),           // DUPLICATE_RECIPIENT
            Map.entry("CIRCULATION_008", HttpStatus.CONFLICT),           // SEQUENTIAL_ORDER_VIOLATION
            Map.entry("CIRCULATION_009", HttpStatus.CONFLICT),           // DOCUMENT_ALREADY_STAMPED
            Map.entry("CIRCULATION_010", HttpStatus.FORBIDDEN),          // COMMENT_NOT_OWNED
            Map.entry("CIRCULATION_011", HttpStatus.CONFLICT),           // DOCUMENT_OVERDUE
            Map.entry("CIRCULATION_015", HttpStatus.CONFLICT),           // CORRECTION_WINDOW_EXPIRED
            Map.entry("CIRCULATION_016", HttpStatus.CONFLICT),           // NOT_STAMPED_CANNOT_CORRECT
            Map.entry("CIRCULATION_018", HttpStatus.CONFLICT),           // DELEGATION_ALREADY_EXISTS
            Map.entry("CIRCULATION_019", HttpStatus.FORBIDDEN),          // ADMIN_REQUIRED
            Map.entry("CIRCULATION_020", HttpStatus.CONFLICT),           // ATTACHMENT_NOT_DELETABLE
            Map.entry("CIRCULATION_021", HttpStatus.CONFLICT),           // EXPORT_NOT_AVAILABLE_NON_COMPLETED
            Map.entry("CIRCULATION_022", HttpStatus.CONFLICT),           // EXPORT_NOT_REQUESTED
            Map.entry("CIRCULATION_023", HttpStatus.BAD_REQUEST),        // INVALID_SEAL（他人・不在・削除済みを畳む。A4-5 T9）
            Map.entry("CIRCULATION_024", HttpStatus.BAD_REQUEST),        // ATTACHMENT_LIMIT_EXCEEDED（CMP-261227-0758）
            Map.entry("CIRCULATION_025", HttpStatus.PAYLOAD_TOO_LARGE),  // ATTACHMENT_SIZE_EXCEEDED
            Map.entry("CIRCULATION_026", HttpStatus.PAYLOAD_TOO_LARGE),  // ATTACHMENT_TOTAL_SIZE_EXCEEDED
            Map.entry("CIRCULATION_027", HttpStatus.BAD_REQUEST),        // ATTACHMENT_INVALID_CONTENT_TYPE
            Map.entry("CIRCULATION_028", HttpStatus.BAD_REQUEST),        // ATTACHMENT_OBJECT_MISMATCH

            // ─────────────────────────────────────────────────────────────
            // 認可監査 Wave6 ロットB（ErrorCode HTTP ステータス写像是正）
            // F06.4 活動記録: 不在は 404、自分の投稿でない編集拒否は 403、
            // フィールド型の変更は既存フィールドとの状態競合のため 409（Severity.WARN 既定 400 を上書き）
            Map.entry("ACTIVITY_001", HttpStatus.NOT_FOUND),             // ACTIVITY_NOT_FOUND（DRAFT 非公開の秘匿にも使用）
            Map.entry("ACTIVITY_002", HttpStatus.NOT_FOUND),             // TEMPLATE_NOT_FOUND
            Map.entry("ACTIVITY_004", HttpStatus.NOT_FOUND),             // COMMENT_NOT_FOUND
            Map.entry("ACTIVITY_008", HttpStatus.FORBIDDEN),             // NOT_AUTHOR（自分の投稿以外は編集不可）
            Map.entry("ACTIVITY_016", HttpStatus.NOT_FOUND),             // PRESET_NOT_FOUND
            Map.entry("ACTIVITY_018", HttpStatus.CONFLICT),              // FIELD_TYPE_CHANGE_NOT_ALLOWED（既存フィールドとの型競合）
            Map.entry("ACTIVITY_009", HttpStatus.CONFLICT),
            Map.entry("ACTIVITY_022", HttpStatus.CONFLICT),
            Map.entry("ACTIVITY_023", HttpStatus.CONFLICT),
            // CMP-261201-2347 A4-5: 添付の検証。他スコープ・不在・閲覧不可の添付は 403、記録の添付外は 404（重複 ACTIVITY_028 は既定 400）
            Map.entry("ACTIVITY_026", HttpStatus.FORBIDDEN),             // ATTACHMENT_NOT_ALLOWED
            Map.entry("ACTIVITY_027", HttpStatus.NOT_FOUND),             // ATTACHMENT_NOT_FOUND

            // F02.2 ダッシュボード: チャットフォルダの不在/所有者不一致・アイテム不在は 404/403、
            // 同名フォルダ重複は 409（Severity.WARN 既定 400 を上書き）
            Map.entry("DASHBOARD_006", HttpStatus.NOT_FOUND),            // FOLDER_NOT_FOUND
            Map.entry("DASHBOARD_007", HttpStatus.FORBIDDEN),            // FOLDER_NOT_OWNED（存在は隠さず権限拒否）
            Map.entry("DASHBOARD_008", HttpStatus.CONFLICT),             // FOLDER_NAME_DUPLICATE
            Map.entry("DASHBOARD_016", HttpStatus.NOT_FOUND),            // FOLDER_ITEM_NOT_FOUND

            // F09.16 居住実態管理・見守り: 年次更新/訪問記録の不在は 404、閲覧権限拒否は 403、
            // クローズ済み・訂正期限超過は状態競合のため 409。RESIDENCE_STATUS_004 は他居住者の
            // residentRegistryId を指定した越境を「不在」として存在秘匿する（BOLA 対策）。
            Map.entry("RESIDENCE_STATUS_001", HttpStatus.NOT_FOUND),     // ANNUAL_REVIEW_NOT_FOUND
            Map.entry("RESIDENCE_STATUS_002", HttpStatus.CONFLICT),      // ANNUAL_REVIEW_ALREADY_CLOSED
            Map.entry("RESIDENCE_STATUS_003", HttpStatus.CONFLICT),      // ANNUAL_REVIEW_YEAR_CONFLICT
            Map.entry("RESIDENCE_STATUS_004", HttpStatus.NOT_FOUND),     // ANNUAL_REVIEW_RESPONSE_NOT_FOUND（他居住者IDの越境を存在秘匿）
            Map.entry("RESIDENCE_STATUS_007", HttpStatus.FORBIDDEN),     // SNAPSHOT_SELF_ACCESS_FORBIDDEN
            Map.entry("RESIDENCE_STATUS_008", HttpStatus.FORBIDDEN),     // DASHBOARD_ACCESS_FORBIDDEN
            Map.entry("RESIDENCE_STATUS_009", HttpStatus.FORBIDDEN),     // SNAPSHOT_ACCESS_FORBIDDEN
            Map.entry("RESIDENCE_STATUS_011", HttpStatus.CONFLICT),      // MONITORING_CONSENT_REVOKED（同意撤回後の訪問記録）
            Map.entry("RESIDENCE_STATUS_012", HttpStatus.NOT_FOUND),     // MONITORING_VISIT_NOT_FOUND
            Map.entry("RESIDENCE_STATUS_013", HttpStatus.CONFLICT),      // MONITORING_VISIT_UPDATE_EXPIRED（訂正期限超過）
            Map.entry("RESIDENCE_STATUS_016", HttpStatus.NOT_FOUND),     // COMMITTEE_NOT_FOUND（別組織の委員会も同じ応答）
            Map.entry("RESIDENCE_STATUS_018", HttpStatus.NOT_FOUND),     // MONITORING_VISIT_RESIDENT_NOT_FOUND（別組織・チームの住戸も同じ応答）
            Map.entry("RESIDENCE_STATUS_019", HttpStatus.CONFLICT),      // MONITORING_VISIT_DUPLICATED

            // F08.2 支払い管理: 二重支払い・二重返金・返金不可な状態・種別変更は状態競合のため 409
            Map.entry("PAYMENT_004", HttpStatus.CONFLICT),               // ALREADY_PAID
            Map.entry("PAYMENT_007", HttpStatus.CONFLICT),               // TYPE_IMMUTABLE（type 変更は既存記録との競合）
            Map.entry("PAYMENT_009", HttpStatus.CONFLICT),               // ALREADY_REFUNDED
            Map.entry("PAYMENT_010", HttpStatus.CONFLICT),               // MANUAL_PAYMENT_NOT_REFUNDABLE
            Map.entry("PAYMENT_011", HttpStatus.CONFLICT),               // PENDING_PAYMENT_NOT_REFUNDABLE
            Map.entry("PAYMENT_020", HttpStatus.CONFLICT),               // STRIPE_PAYMENT_ONLY（決済手段との不整合）

            // F08.3 議決権行使・委任状: 不在は 404、コメント削除権限拒否は 403、
            // ステータス前提違反・議案未確定・委任状態競合は 409（Severity.WARN 既定 400 を上書き）
            Map.entry("PROXY_VOTE_003", HttpStatus.NOT_FOUND),           // COMMENT_NOT_FOUND
            Map.entry("PROXY_VOTE_004", HttpStatus.NOT_FOUND),           // ATTACHMENT_NOT_FOUND
            Map.entry("PROXY_VOTE_005", HttpStatus.NOT_FOUND),           // DELEGATION_NOT_FOUND
            Map.entry("PROXY_VOTE_006", HttpStatus.NOT_FOUND),           // VOTE_NOT_FOUND
            Map.entry("PROXY_VOTE_015", HttpStatus.FORBIDDEN),           // NOT_COMMENT_OWNER
            Map.entry("PROXY_VOTE_020", HttpStatus.CONFLICT),            // STATUS_MUST_BE_DRAFT
            Map.entry("PROXY_VOTE_021", HttpStatus.CONFLICT),            // STATUS_MUST_BE_OPEN
            Map.entry("PROXY_VOTE_022", HttpStatus.CONFLICT),            // STATUS_MUST_BE_CLOSED
            Map.entry("PROXY_VOTE_023", HttpStatus.CONFLICT),            // STATUS_MUST_BE_CLOSED_OR_FINALIZED
            Map.entry("PROXY_VOTE_024", HttpStatus.CONFLICT),            // STATUS_MUST_BE_FINALIZED
            Map.entry("PROXY_VOTE_025", HttpStatus.CONFLICT),            // SESSION_NOT_UPDATABLE
            Map.entry("PROXY_VOTE_040", HttpStatus.CONFLICT),            // MEETING_MODE_ONLY
            Map.entry("PROXY_VOTE_041", HttpStatus.CONFLICT),            // MOTION_NOT_PENDING
            Map.entry("PROXY_VOTE_042", HttpStatus.CONFLICT),            // MOTION_NOT_VOTING
            Map.entry("PROXY_VOTE_043", HttpStatus.CONFLICT),            // NO_PENDING_MOTIONS
            Map.entry("PROXY_VOTE_044", HttpStatus.CONFLICT),            // NOT_ALL_MOTIONS_VOTED
            Map.entry("PROXY_VOTE_050", HttpStatus.CONFLICT),            // INCOMPLETE_VOTES
            Map.entry("PROXY_VOTE_051", HttpStatus.CONFLICT),            // NON_VOTING_MOTION_INCLUDED
            Map.entry("PROXY_VOTE_052", HttpStatus.CONFLICT),            // ALREADY_VOTED
            Map.entry("PROXY_VOTE_063", HttpStatus.CONFLICT),            // ALREADY_VOTED_CANNOT_DELEGATE
            Map.entry("PROXY_VOTE_064", HttpStatus.CONFLICT),            // ALREADY_DELEGATED
            Map.entry("PROXY_VOTE_065", HttpStatus.CONFLICT),            // DELEGATION_NOT_SUBMITTED
            Map.entry("PROXY_VOTE_066", HttpStatus.CONFLICT),            // DELEGATION_ALREADY_RESOLVED
            Map.entry("PROXY_VOTE_074", HttpStatus.CONFLICT),            // UPLOAD_NOT_ALLOWED（現在ステータスでアップロード不可）

            // 広告（AD_*）: 不在は 404、過去料金テーブル削除・請求書/増額申請のステータス不整合・
            // 終了済みクリエイティブの更新・キャンペーン不一致クリエイティブは状態競合のため 409
            Map.entry("AD_001", HttpStatus.NOT_FOUND),                   // アフィリエイト設定不在
            Map.entry("AD_005", HttpStatus.NOT_FOUND),                   // 広告主アカウント不在
            Map.entry("AD_008", HttpStatus.NOT_FOUND),                   // 料金テーブル不在
            Map.entry("AD_009", HttpStatus.CONFLICT),                    // 過去の料金テーブルは削除不可
            Map.entry("AD_011", HttpStatus.NOT_FOUND),                   // 条件に一致する料金が見つからない
            Map.entry("AD_013", HttpStatus.NOT_FOUND),                   // 請求書不在
            Map.entry("AD_014", HttpStatus.CONFLICT),                    // 請求書のステータスが操作に適合しない
            Map.entry("AD_016", HttpStatus.NOT_FOUND),                   // レポートスケジュール不在
            Map.entry("AD_017", HttpStatus.NOT_FOUND),                   // 増額申請不在
            Map.entry("AD_018", HttpStatus.CONFLICT),                    // 処理中の増額申請が既に存在
            Map.entry("AD_019", HttpStatus.CONFLICT),                    // 増額申請のステータスが操作に適合しない
            Map.entry("AD_024", HttpStatus.NOT_FOUND),                   // クリエイティブ不在
            Map.entry("AD_025", HttpStatus.CONFLICT),                    // 削除済みクリエイティブは更新不可
            Map.entry("AD_026", HttpStatus.NOT_FOUND),                   // キャンペーンとクリエイティブの不一致（越境の存在秘匿）

            // F09.3 駐車場区画管理: 不在は既存 001〜007/024〜026 に揃え、状態競合（占有中・重複・
            // ステータス不整合）は 409、自分の割当てでない操作は 403。SCOPE_MISMATCH は
            // 呼び出し元スコープに属さない区画IDの指定であり、既存の TEAM_001/PAYMENT_ITEM 系と
            // 同じ「越境は存在秘匿」の流儀で 404 に揃える。
            Map.entry("PARKING_009", HttpStatus.CONFLICT),               // SPACE_ALREADY_OCCUPIED
            Map.entry("PARKING_011", HttpStatus.CONFLICT),               // SPACE_NOT_VACANT
            Map.entry("PARKING_013", HttpStatus.CONFLICT),               // NOT_ACCEPTING_APPLICATIONS
            Map.entry("PARKING_014", HttpStatus.CONFLICT),               // APPLICATION_ALREADY_EXISTS
            Map.entry("PARKING_015", HttpStatus.CONFLICT),               // INVALID_APPLICATION_STATUS
            Map.entry("PARKING_018", HttpStatus.CONFLICT),               // TIME_SLOT_CONFLICT
            Map.entry("PARKING_020", HttpStatus.NOT_FOUND),              // SCOPE_MISMATCH（越境区画IDの存在秘匿）
            Map.entry("PARKING_021", HttpStatus.CONFLICT),               // PLATE_NUMBER_DUPLICATE
            Map.entry("PARKING_022", HttpStatus.CONFLICT),               // INVALID_LISTING_STATUS
            Map.entry("PARKING_023", HttpStatus.CONFLICT),               // INVALID_VISITOR_STATUS
            Map.entry("PARKING_027", HttpStatus.CONFLICT),               // INVALID_SUBLEASE_STATUS
            Map.entry("PARKING_028", HttpStatus.CONFLICT),               // INVALID_SUBLEASE_APPLICATION_STATUS
            Map.entry("PARKING_031", HttpStatus.FORBIDDEN),              // NOT_OWN_ASSIGNMENT（存在は隠さず権限拒否）
            Map.entry("PARKING_033", HttpStatus.UNPROCESSABLE_ENTITY),   // NO_LOTTERY_CANDIDATES
            Map.entry("PARKING_039", HttpStatus.CONFLICT),               // APPLICATION_MAX_SPACES_EXCEEDED
            Map.entry("PARKING_040", HttpStatus.CONFLICT),               // VEHICLE_ALREADY_ASSIGNED
            Map.entry("PARKING_041", HttpStatus.CONFLICT),               // LOTTERY_NOT_READY
            Map.entry("PARKING_036", HttpStatus.FORBIDDEN),              // VISITOR_SELF_APPROVAL_FORBIDDEN（自分の予約の承認。存在秘匿は PARKING_006 が先に担う）
            Map.entry("PARKING_037", HttpStatus.FORBIDDEN),              // VISITOR_SELF_CHECK_IN_DISABLED（本人の予約にのみ返す。存在秘匿は PARKING_006 が先に担う）
            Map.entry("PARKING_038", HttpStatus.FORBIDDEN),              // VISITOR_CANCEL_MANAGER_ONLY（本人の予約にのみ返す。他人の予約の取消は COMMON_002 が先に担う）

            // F02.5 ポイっとメモ: メモ/添付/音声同意の不在は既存 QM_010 の流儀（BOLA 秘匿）に揃え 404、
            // 変換済み・タグ使用中・同名重複は状態競合のため 409
            Map.entry("QM_001", HttpStatus.NOT_FOUND),                   // MEMO_NOT_FOUND（findByIdAndUserId で BOLA 秘匿）
            Map.entry("QM_003", HttpStatus.CONFLICT),                    // MEMO_ALREADY_CONVERTED
            Map.entry("QM_011", HttpStatus.CONFLICT),                    // TAG_NAME_DUPLICATE
            Map.entry("QM_013", HttpStatus.CONFLICT),                    // TAG_IN_USE
            Map.entry("QM_020", HttpStatus.NOT_FOUND),                   // ATTACHMENT_NOT_FOUND
            Map.entry("QM_030", HttpStatus.NOT_FOUND),                   // VOICE_CONSENT_NOT_FOUND

            // 認可監査 Wave6 ロットF: 登録ゼロだった未着手 enum の是正。throw 元の実コードを
            // 全て洗い、404=存在秘匿/不在、403=存在を隠さず権限拒否、409=状態競合、
            // 401=認証失敗の観点で判定した。入力検証・上限超過系は既定 400 のまま据え置き。
            //
            // F12.5 エラーレポート: 不在は 404。IGNORED 状態での工程変更拒否・GitHub Issue
            // 作成の重複ロック・二重作成防止は状態競合のため 409。
            Map.entry("ERROR_REPORT_001", HttpStatus.NOT_FOUND),            // ERROR_REPORT_NOT_FOUND
            Map.entry("ERROR_REPORT_005", HttpStatus.CONFLICT),             // IGNORED時の工程更新拒否
            Map.entry("ERROR_REPORT_009", HttpStatus.CONFLICT),             // GitHub Issue作成の重複ロック
            Map.entry("ERROR_REPORT_012", HttpStatus.CONFLICT),             // GitHub Issue二重作成防止
            Map.entry("ERROR_REPORT_013", HttpStatus.CONFLICT),             // 同hashの再活性化競合
            Map.entry("ERROR_REPORT_014", HttpStatus.SERVICE_UNAVAILABLE),  // 管理更新のロック再試行超過

            // Webhook/外部API連携: エンドポイント不在は404。APIキー期限切れは認証失敗のため401。
            // WEBHOOK_005/007 は「受信・認証の失敗」と「管理系CRUDでの不在」の2意味で共用されて
            // いたため、認証失敗側（401）と管理系不在側（404）に分割した（WEBHOOK_013/014 を新設）。
            // WEBHOOK_007 は「キー形式不正」と「BCrypt照合失敗」の両方を担い続けるが、これは
            // 意図的な集約である（区別して返すと値の当否を攻撃者に教えるため。ApiKeyService 参照）。
            Map.entry("WEBHOOK_001", HttpStatus.NOT_FOUND),                 // Webhookエンドポイント不在
            Map.entry("WEBHOOK_005", HttpStatus.UNAUTHORIZED),              // Incomingトークン認証失敗
            Map.entry("WEBHOOK_007", HttpStatus.UNAUTHORIZED),              // APIキー認証失敗（形式不正含む）
            Map.entry("WEBHOOK_011", HttpStatus.UNAUTHORIZED),              // APIキー有効期限切れ（認証失敗）
            Map.entry("WEBHOOK_012", HttpStatus.TOO_MANY_REQUESTS),         // テスト送信の回数超過（宛先ごとに1分5回）
            Map.entry("WEBHOOK_013", HttpStatus.NOT_FOUND),                 // Incomingトークン不在（管理系CRUD）
            Map.entry("WEBHOOK_014", HttpStatus.NOT_FOUND),                 // APIキー不在（管理系CRUD）
            Map.entry("WEBHOOK_017", HttpStatus.CONFLICT),                  // 失敗以外の配信の再送
            Map.entry("WEBHOOK_018", HttpStatus.CONFLICT),                  // 無効・削除済みの宛先への再送

            // F09.1 住民台帳: 不在は404、重複登録・退去済み・確認済み・編集不可等の状態競合は409。
            Map.entry("RESIDENT_001", HttpStatus.NOT_FOUND),                // DWELLING_UNIT_NOT_FOUND
            Map.entry("RESIDENT_002", HttpStatus.CONFLICT),                 // DUPLICATE_UNIT_NUMBER
            Map.entry("RESIDENT_003", HttpStatus.NOT_FOUND),                // RESIDENT_NOT_FOUND
            Map.entry("RESIDENT_004", HttpStatus.NOT_FOUND),                // DOCUMENT_NOT_FOUND
            Map.entry("RESIDENT_005", HttpStatus.NOT_FOUND),                // LISTING_NOT_FOUND
            Map.entry("RESIDENT_006", HttpStatus.CONFLICT),                 // DUPLICATE_INQUIRY
            Map.entry("RESIDENT_008", HttpStatus.CONFLICT),                 // ALREADY_MOVED_OUT
            Map.entry("RESIDENT_009", HttpStatus.CONFLICT),                 // ALREADY_VERIFIED
            Map.entry("RESIDENT_010", HttpStatus.NOT_FOUND),                // MY_UNIT_NOT_FOUND
            Map.entry("RESIDENT_011", HttpStatus.CONFLICT),                 // LISTING_NOT_EDITABLE

            // ゲーミフィケーション: 設定/ルール/バッジ不在は404。システムルールの変更拒否は
            // 存在を隠さず権限拒否のため403（サービス javadoc に既存の意図表記あり）。
            // バージョン不一致（楽観ロック）は409。スコープ不一致は越境の存在秘匿で404。
            Map.entry("GAMIFICATION_001", HttpStatus.NOT_FOUND),            // 設定不在
            Map.entry("GAMIFICATION_002", HttpStatus.NOT_FOUND),            // ポイントルール不在
            Map.entry("GAMIFICATION_003", HttpStatus.NOT_FOUND),            // バッジ不在
            Map.entry("GAMIFICATION_004", HttpStatus.FORBIDDEN),            // システムルールの変更拒否
            Map.entry("GAMIFICATION_006", HttpStatus.CONFLICT),             // バージョン不一致（楽観ロック）
            Map.entry("GAMIFICATION_008", HttpStatus.NOT_FOUND),            // スコープ不一致（越境の存在秘匿）

            // F05.3 電子印鑑: 印鑑/押印ログ不在は404。バリアント重複・取消済み・削除済みは409。
            Map.entry("SEAL_001", HttpStatus.NOT_FOUND),                    // SEAL_NOT_FOUND
            Map.entry("SEAL_002", HttpStatus.CONFLICT),                     // DUPLICATE_VARIANT
            Map.entry("SEAL_005", HttpStatus.NOT_FOUND),                    // STAMP_LOG_NOT_FOUND
            Map.entry("SEAL_006", HttpStatus.CONFLICT),                     // ALREADY_REVOKED
            Map.entry("SEAL_009", HttpStatus.CONFLICT),                     // SEAL_DELETED
            Map.entry("SEAL_011", HttpStatus.TOO_MANY_REQUESTS),            // REGENERATE_RATE_LIMITED（1 時間 3 回。A4-5 T9）

            // F04.3 プッシュ通知: 通知/購読不在は404。購読の重複登録は409。
            Map.entry("NOTIFICATION_001", HttpStatus.NOT_FOUND),            // NOTIFICATION_NOT_FOUND
            Map.entry("NOTIFICATION_004", HttpStatus.NOT_FOUND),            // SUBSCRIPTION_NOT_FOUND
            Map.entry("NOTIFICATION_005", HttpStatus.CONFLICT),             // SUBSCRIPTION_ALREADY_EXISTS

            // 経営分析: アラートルール/スナップショット不在は404。バックフィル多重実行は409。
            Map.entry("ANALYTICS_001", HttpStatus.NOT_FOUND),               // アラートルール不在
            Map.entry("ANALYTICS_002", HttpStatus.NOT_FOUND),               // スナップショット不在
            Map.entry("ANALYTICS_003", HttpStatus.CONFLICT),                // バックフィル実行中の多重実行

            // F01.2 ロール・権限管理: ロール/権限グループ/パーミッション不在は404。招待トークンの
            // 無効/期限切れは既存の招待トークン系（EVENT_007/FAMILY_029/CONTACT_014 等）と流儀を
            // 揃え存在秘匿で404。最後の管理者の除名・変更拒否は状態競合で409。上位ロールの
            // ブロック拒否は存在を隠さず権限拒否のため403。
            Map.entry("ROLE_001", HttpStatus.NOT_FOUND),                    // ロール不在
            Map.entry("ROLE_002", HttpStatus.NOT_FOUND),                    // 招待トークン無効/期限切れ（存在秘匿）
            Map.entry("ROLE_004", HttpStatus.CONFLICT),                     // 最後の管理者の除名・変更拒否
            Map.entry("ROLE_005", HttpStatus.FORBIDDEN),                    // 上位ロールのブロック拒否
            Map.entry("ROLE_006", HttpStatus.NOT_FOUND),                    // 権限グループ不在
            Map.entry("ROLE_007", HttpStatus.NOT_FOUND),                    // パーミッション不在

            // デジタルサイネージ: 画面/スロット/トークン不在は404。アクセストークン検証失敗は
            // GCAL_009（GOOGLE_WEBHOOK_TOKEN_INVALID）と同じ流儀でアクセス拒否として403。
            Map.entry("SIGNAGE_001", HttpStatus.NOT_FOUND),                 // 画面不在
            // SIGNAGE_002 は「無効化済み」「有効期限切れ」「存在しない」を*意図的に*同一コードへ
            // 畳んでいる（SignageAccessTokenService#validateToken の Javadoc に明記）。トークンの
            // 失敗理由を呼び出し側に区別させないための設計判断であり、意味が割れているのではない。
            // ステータスを分ければ「そのトークンは実在するのか」を外部に教える存在オラクルになるため、
            // 分割・ステータス分けを禁ずる。既存の SignageScopeContractIT が3状況とも400を契約として
            // 固定しており、既定 WARN=400 のままが正しい。
            Map.entry("SIGNAGE_003", HttpStatus.NOT_FOUND),                 // スロット不在
            Map.entry("SIGNAGE_005", HttpStatus.NOT_FOUND),                 // トークン不在
            Map.entry("SIGNAGE_009", HttpStatus.FORBIDDEN),                 // CMP-261124-0159 非公開チームの画面へのトークン発行拒否

            // スキル・資格管理: 資格不在は404。重複登録・楽観ロック不一致・承認対象外ステータスは
            // 409。SKILL_001 は「カテゴリ不在」「名称重複」「非アクティブカテゴリ」の3意味で割れて
            // いたため、不在（404・SKILL_001 に限定）／名称重複（409・SKILL_009）／非アクティブ
            // （409・SKILL_010）に分割した。
            // SKILL_003 は非推奨・未使用（CMP-261010-2226）。資格 API の拒否は、同チームの権限不足を
            // COMMON_002（403）、越境（非メンバー）を不在と完全一致の SKILL_002（404）に統一した。
            // 秘匿は status だけでなく error.code・error.message まで不在時と一致して初めて成立する。
            // 写像は互換のため残す。契約は MemberSkillAccessConcealmentContractIT /
            // MemberSkillScopeContractIT / SkillCategoryScopeContractIT が固定している。
            Map.entry("SKILL_001", HttpStatus.NOT_FOUND),                   // カテゴリ不在
            Map.entry("SKILL_002", HttpStatus.NOT_FOUND),                   // 資格不在
            Map.entry("SKILL_003", HttpStatus.NOT_FOUND),                   // 非推奨・未使用（互換のため残置）
            Map.entry("SKILL_009", HttpStatus.CONFLICT),                    // カテゴリ名称の重複
            Map.entry("SKILL_010", HttpStatus.CONFLICT),                    // 非アクティブカテゴリへの登録
            Map.entry("SKILL_005", HttpStatus.CONFLICT),                    // 同一資格の重複登録
            Map.entry("SKILL_006", HttpStatus.CONFLICT),                    // バージョン不一致（楽観ロック）
            Map.entry("SKILL_007", HttpStatus.CONFLICT),                    // 承認対象外ステータスでの承認操作

            // F12.3 GDPR/個人情報管理: エクスポート処理中の多重実行・唯一のSYSTEM_ADMIN退会拒否は
            // 状態競合のため409。GDPR_003 は不在／未完了／期限切れの3経路から投げられていたため
            // 分割した: 不在（404・GDPR_003 に限定・設計書 F12.3 §7 の宣言どおり）／未完了
            // （409・GDPR_009。COMPLETED でない、または S3Key 未設定＝まだ落とせない状態競合）／
            // 期限切れ（410・GDPR_010。かつては存在したが期限で消えた＝GONE が正確）。
            // 旧 GdprControllerTest が 400 を契約として固定していたが、これは「登録漏れで既定 400 に
            // 落ちていた実挙動」を後追いで固定したものであり、設計書の宣言側を正として 404 に改めた。
            Map.entry("GDPR_002", HttpStatus.CONFLICT),                     // エクスポート処理中の多重実行
            Map.entry("GDPR_003", HttpStatus.NOT_FOUND),                    // エクスポートレコード不在
            Map.entry("GDPR_009", HttpStatus.CONFLICT),                     // エクスポート未完了（ダウンロード不可）
            Map.entry("GDPR_010", HttpStatus.GONE),                         // エクスポート期限切れ
            Map.entry("GDPR_006", HttpStatus.CONFLICT),                     // 唯一のSYSTEM_ADMIN退会拒否
            // 柱①ADMINゼロ根治: 他メンバー1人以上のlastAdminスコープが残る退会要求（409・
            // RoleSuccessionService#checkNoLastAdminScopes）／purge開始マーク後のcancel拒否
            // （409・PurgeStartGuard#checkCancelAllowed）。いずれも状態競合。
            Map.entry("GDPR_011", HttpStatus.CONFLICT),
            Map.entry("GDPR_012", HttpStatus.CONFLICT),

            // 認可監査 Wave6 ロットE: 時間割管理（TimetableErrorCode）の残り未登録分。
            // NOT_FOUND 系は既存登録済み。ステータス遷移ガード・学期期間重複・
            // 学期名重複・週パターン競合・休日重複はすべて既存リソースとの状態競合 → 409
            Map.entry("TIMETABLE_011", HttpStatus.CONFLICT),             // TIMETABLE_NOT_DRAFT
            Map.entry("TIMETABLE_012", HttpStatus.CONFLICT),             // TIMETABLE_NOT_ACTIVE
            Map.entry("TIMETABLE_013", HttpStatus.CONFLICT),             // TIMETABLE_NOT_ARCHIVED
            Map.entry("TIMETABLE_020", HttpStatus.CONFLICT),             // DUPLICATE_TERM_NAME
            Map.entry("TIMETABLE_021", HttpStatus.CONFLICT),             // TERM_DATE_OVERLAP
            Map.entry("TIMETABLE_022", HttpStatus.CONFLICT),             // TERM_HAS_TIMETABLES
            Map.entry("TIMETABLE_050", HttpStatus.CONFLICT),             // SLOT_WEEK_PATTERN_CONFLICT
            Map.entry("TIMETABLE_051", HttpStatus.CONFLICT),             // DAY_OFF_ALREADY_EXISTS

            // 認可監査 Wave6 ロットE: チャット（ChatErrorCode）の残り未登録分。
            // CHAT_003（MEMBER_NOT_FOUND）は登録しない: 設計書 F04.2_chat.md §「/members/me」
            // が「チャンネルに参加していない（メンバー行が存在しない／IDOR対策で404と区別せず400に統一）」
            // と明記しており、findMemberOrThrow() の唯一の呼び出し元（updateSettings/updateMySettings/
            // markAsRead）はいずれも認証主体に束縛された自己スコープ検索のため、既定 400 が正。
            // 一度 404 に登録して CI 赤（ChatAuthzScopeContractIT #11/#12/#16）で発覚し撤回した。
            Map.entry("CHAT_004", HttpStatus.CONFLICT),                  // ALREADY_MEMBER
            Map.entry("CHAT_008", HttpStatus.CONFLICT),                  // CHANNEL_NAME_DUPLICATE
            Map.entry("CHAT_009", HttpStatus.CONFLICT),                  // CHANNEL_ARCHIVED（アーカイブ済チャンネルへの操作は状態競合）
            Map.entry("CHAT_010", HttpStatus.CONFLICT),                  // BOOKMARK_ALREADY_EXISTS
            Map.entry("CHAT_011", HttpStatus.CONFLICT),                  // REACTION_ALREADY_EXISTS
            Map.entry("CHAT_012", HttpStatus.NOT_FOUND),                 // REACTION_NOT_FOUND
            Map.entry("CHAT_014", HttpStatus.CONFLICT),                  // OWNER_CANNOT_LEAVE
            Map.entry("CHAT_016", HttpStatus.CONFLICT),                  // CHANNEL_NOT_DM（チャンネル種別と操作の不整合）
            Map.entry("CHAT_017", HttpStatus.FORBIDDEN),                 // DM_RECEIVE_RESTRICTED（相手の受信設定による拒否）
            Map.entry("CHAT_020", HttpStatus.CONFLICT),                  // CHANNEL_NOT_ARCHIVED（CHAT_009 の対称）
            Map.entry("CHAT_024", HttpStatus.CONFLICT),                  // INQUIRY_CHANNEL_TEAM_ONLY
            Map.entry("CHAT_025", HttpStatus.CONFLICT),                  // INQUIRY_CHANNEL_ARCHIVED
            Map.entry("CHAT_026", HttpStatus.CONFLICT),                  // INQUIRY_CHANNEL_ALREADY_EXISTS

            // 認可監査 Wave6 ロットE: 予算・会計（BudgetErrorCode）の残り未登録分。
            Map.entry("BUDGET_001", HttpStatus.NOT_FOUND),               // 予算年度が見つからない
            Map.entry("BUDGET_002", HttpStatus.NOT_FOUND),               // 予算費目が見つからない
            Map.entry("BUDGET_004", HttpStatus.CONFLICT),                // 年度がCLOSED状態（操作不可の状態競合）
            Map.entry("BUDGET_008", HttpStatus.CONFLICT),                // 取引が承認待ち状態（操作不可の状態競合）
            Map.entry("BUDGET_011", HttpStatus.NOT_FOUND),               // 予算報告書が見つからない
            Map.entry("BUDGET_012", HttpStatus.NOT_FOUND),               // 予算設定が見つからない
            // CMP-260909-2152 シフト予算 月次締め後の訂正
            Map.entry("BUDGET_023", HttpStatus.CONFLICT),                // 自動計上仕訳の汎用削除・取消（状態競合）
            // BUDGET_024（未締めの期間）は α の 409 に一本化（CMP-260909-2152 β の旧 404 は持たない）
            Map.entry("BUDGET_025", HttpStatus.CONFLICT),                // 月次締め仕訳が複数ある
            Map.entry("BUDGET_026", HttpStatus.CONFLICT),                // expected_revision 不一致
            Map.entry("BUDGET_027", HttpStatus.NOT_FOUND),               // 訂正対象の明細が無い
            Map.entry("BUDGET_028", HttpStatus.NOT_FOUND),               // 取消対象の訂正が無い（別締めの ID を含む）
            Map.entry("BUDGET_029", HttpStatus.CONFLICT),                // 最新でない訂正の取消
            Map.entry("BUDGET_030", HttpStatus.CONFLICT),                // 同 slot 同人の重複
            Map.entry("BUDGET_031", HttpStatus.CONFLICT),                // PLANNED の消化が残っている
            Map.entry("BUDGET_032", HttpStatus.CONFLICT),                // 同 command で内容違い
            Map.entry("BUDGET_033", HttpStatus.CONFLICT),                // 明細合計が原仕訳と不一致
            Map.entry("BUDGET_034", HttpStatus.CONFLICT),                // 状態遷移として成り立たない訂正
            Map.entry("BUDGET_035", HttpStatus.BAD_REQUEST),             // 訂正の入力が不正

            // 認可監査 Wave6 ロットE: 大会・リーグ管理（TournamentErrorCode）の残り未登録分。
            Map.entry("TOUR_004", HttpStatus.CONFLICT),                  // INVALID_TOURNAMENT_STATUS
            Map.entry("TOUR_009", HttpStatus.CONFLICT),                  // MATCHES_NOT_COMPLETED
            Map.entry("TOUR_011", HttpStatus.CONFLICT),                  // PROMOTION_ALREADY_EXECUTED
            Map.entry("TOUR_030", HttpStatus.FORBIDDEN),                 // CONTACT_SPACE_VIEW_FORBIDDEN（欠番: CMP-261116-0726 で不送出・番号は再利用しない）
            Map.entry("TOUR_031", HttpStatus.FORBIDDEN),                 // CONTACT_SPACE_POST_FORBIDDEN
            Map.entry("TOUR_032", HttpStatus.FORBIDDEN),                 // CONTACT_SPACE_VISIBILITY_FORBIDDEN

            // 認可監査 Wave6 ロットE: タイムライン（TimelineErrorCode）の残り未登録分。
            // TIMELINE_004/005/016 は GlobalExceptionHandlerTest#badRequestCases で 400 固定済みのため対象外。
            Map.entry("TIMELINE_002", HttpStatus.FORBIDDEN),             // NOT_POST_OWNER（存在は隠さず権限拒否）
            Map.entry("TIMELINE_006", HttpStatus.CONFLICT),              // REACTION_ALREADY_EXISTS
            Map.entry("TIMELINE_007", HttpStatus.NOT_FOUND),             // REACTION_NOT_FOUND
            Map.entry("TIMELINE_008", HttpStatus.CONFLICT),              // BOOKMARK_ALREADY_EXISTS
            Map.entry("TIMELINE_009", HttpStatus.NOT_FOUND),             // BOOKMARK_NOT_FOUND
            Map.entry("TIMELINE_010", HttpStatus.NOT_FOUND),             // POLL_NOT_FOUND
            Map.entry("TIMELINE_011", HttpStatus.CONFLICT),              // POLL_ALREADY_VOTED
            Map.entry("TIMELINE_012", HttpStatus.CONFLICT),              // POLL_EXPIRED
            Map.entry("TIMELINE_013", HttpStatus.CONFLICT),              // POLL_CLOSED
            Map.entry("TIMELINE_014", HttpStatus.CONFLICT),              // MUTE_ALREADY_EXISTS
            Map.entry("TIMELINE_015", HttpStatus.NOT_FOUND),             // MUTE_NOT_FOUND

            // 認可監査 Wave6 ロットE: モデレーション拡張（ModerationExtErrorCode）の残り未登録分。
            Map.entry("MODERATION_EXT_002", HttpStatus.NOT_FOUND),       // APPEAL_NOT_FOUND
            Map.entry("MODERATION_EXT_004", HttpStatus.CONFLICT),        // APPEAL_ALREADY_SUBMITTED
            Map.entry("MODERATION_EXT_005", HttpStatus.CONFLICT),        // APPEAL_INVALID_STATUS
            Map.entry("MODERATION_EXT_006", HttpStatus.NOT_FOUND),       // RE_REVIEW_NOT_FOUND
            Map.entry("MODERATION_EXT_007", HttpStatus.CONFLICT),        // RE_REVIEW_ALREADY_EXISTS
            Map.entry("MODERATION_EXT_008", HttpStatus.CONFLICT),        // RE_REVIEW_INVALID_STATUS
            Map.entry("MODERATION_EXT_009", HttpStatus.NOT_FOUND),       // UNFLAG_REQUEST_NOT_FOUND
            Map.entry("MODERATION_EXT_010", HttpStatus.FORBIDDEN),       // UNFLAG_NOT_ELIGIBLE（資格なしは権限拒否）
            Map.entry("MODERATION_EXT_011", HttpStatus.CONFLICT),        // UNFLAG_INVALID_STATUS
            Map.entry("MODERATION_EXT_012", HttpStatus.NOT_FOUND),       // SETTING_NOT_FOUND
            Map.entry("MODERATION_EXT_013", HttpStatus.NOT_FOUND),       // TEMPLATE_NOT_FOUND
            Map.entry("MODERATION_EXT_014", HttpStatus.CONFLICT),        // SELF_CORRECT_EXPIRED（期限超過の状態競合）
            Map.entry("MODERATION_EXT_016", HttpStatus.CONFLICT),        // PENDING_REQUEST_EXISTS

            // 認可監査 Wave6 ロットE: オンボーディング（OnboardingErrorCode）の残り未登録分。
            Map.entry("ONBOARDING_001", HttpStatus.NOT_FOUND),           // テンプレートが見つからない
            Map.entry("ONBOARDING_002", HttpStatus.NOT_FOUND),           // ステップが見つからない
            Map.entry("ONBOARDING_004", HttpStatus.CONFLICT),            // テンプレートはDRAFT状態でない
            Map.entry("ONBOARDING_005", HttpStatus.CONFLICT),            // テンプレートはACTIVE状態でない
            Map.entry("ONBOARDING_008", HttpStatus.CONFLICT),            // 進捗はIN_PROGRESS状態でない
            Map.entry("ONBOARDING_009", HttpStatus.CONFLICT),            // ステップは既に完了済み
            Map.entry("ONBOARDING_010", HttpStatus.CONFLICT),            // 前のステップが未完了（順序制約違反）
            Map.entry("ONBOARDING_012", HttpStatus.NOT_FOUND),           // プリセットが見つからない
            Map.entry("ONBOARDING_014", HttpStatus.NOT_FOUND),           // ACTIVEテンプレートが存在しない
            Map.entry("ONBOARDING_015", HttpStatus.CONFLICT),            // 進行中の進捗がありテンプレート削除不可
            Map.entry("ONBOARDING_016", HttpStatus.BAD_REQUEST),         // プリセットのステップ定義が不正

            // 認可監査 Wave6 ロットE: メンバーシップ基盤（MembershipBasisErrorCode・F00.5）の残り未登録分。
            // 役職割当のスコープ越境は専用コードを廃し、不在と同一の MEMBERSHIP_POSITION_CATALOG_NOT_FOUND で返す（CMP-260821-1027）。
            Map.entry("MEMBERSHIP_LAST_ADMIN_BLOCKED", HttpStatus.CONFLICT),
            Map.entry("MEMBERSHIP_NOT_FOUND", HttpStatus.NOT_FOUND),
            Map.entry("MEMBERSHIP_ACTIVE_EXISTS", HttpStatus.CONFLICT),
            Map.entry("MEMBERSHIP_ALREADY_LEFT", HttpStatus.CONFLICT),
            Map.entry("MEMBERSHIP_POSITION_ACTIVE_EXISTS", HttpStatus.CONFLICT),
            Map.entry("MEMBERSHIP_POSITION_NOT_FOUND", HttpStatus.NOT_FOUND),
            Map.entry("MEMBERSHIP_POSITION_CATALOG_NOT_FOUND", HttpStatus.NOT_FOUND),
            // 戦役 Z-A PR2: 運営アカウント（SYSTEM_ADMIN）はテナントに所属できない。
            Map.entry("MEMBERSHIP_PLATFORM_ACCOUNT_FORBIDDEN", HttpStatus.FORBIDDEN),

            // 認可監査 Wave6 ロットE: 備品管理（EquipmentErrorCode）の残り未登録分。
            // EQUIPMENT_009（SCOPE_MISMATCH）は廃止。他備品の貸出記録は不在と同一の EQUIPMENT_002 で返す（CMP-260821-1027）。
            Map.entry("EQUIPMENT_003", HttpStatus.CONFLICT),             // INSUFFICIENT_STOCK
            Map.entry("EQUIPMENT_004", HttpStatus.CONFLICT),             // ALREADY_RETURNED
            Map.entry("EQUIPMENT_005", HttpStatus.CONFLICT),             // NOT_CONSUMABLE（備品種別と操作の不整合）
            Map.entry("EQUIPMENT_007", HttpStatus.UNPROCESSABLE_ENTITY), // USER_NOT_IN_SCOPE
            Map.entry("EQUIPMENT_008", HttpStatus.CONFLICT),             // HAS_ACTIVE_ASSIGNMENTS
            Map.entry("EQUIPMENT_014", HttpStatus.CONFLICT),             // ITEM_NOT_AVAILABLE
            Map.entry("EQUIPMENT_015", HttpStatus.FORBIDDEN),            // NOT_OWN_ASSIGNMENT

            // ErrorCode ステータス写像是正ロットH: 残り未登録 enum の一括是正。
            // throw 元の実コードを確認し、not-found/存在秘匿は 404、状態競合は 409、
            // 認可拒否は 403 に個別上書きする（既定 400 が妥当な入力検証・上限超過はそのまま）。

            // F04.4 LINE/SNS 連携（LineErrorCode）: 重複登録・連携不在の残り。
            Map.entry("LINE_002", HttpStatus.CONFLICT),                  // BOT_CONFIG_ALREADY_EXISTS
            Map.entry("LINE_005", HttpStatus.NOT_FOUND),                 // USER_LINE_CONNECTION_NOT_FOUND
            Map.entry("LINE_006", HttpStatus.CONFLICT),                  // USER_LINE_ALREADY_CONNECTED
            Map.entry("LINE_008", HttpStatus.CONFLICT),                  // SNS_FEED_CONFIG_DUPLICATE

            // F08.8 修繕計画（RepairPlanErrorCode）カンバン/申し送りパックの状態競合。
            Map.entry("REPAIR_PLAN_015", HttpStatus.CONFLICT),           // COMPLIANCE_EXPIRED（反社チェック期限切れ）
            Map.entry("REPAIR_PLAN_016", HttpStatus.CONFLICT),           // INVALID_STAGE_TRANSITION
            Map.entry("REPAIR_PLAN_023", HttpStatus.CONFLICT),           // PACK_NOT_READY（生成中）
            // REPAIR_PLAN_CSV_001 は import token 未入力（400 相当）とプレビュー期限切れ（404 相当）の
            // 異なる意味で同一コードから投げられているため変更を見送る
            // （RepairPlanItemCsvService.java:195-196 / 201-202 実測）。

            // F03.6 緊急安否確認（SafetyCheckErrorCode）の残り未登録分。
            Map.entry("SAFETY_002", HttpStatus.CONFLICT),                // SAFETY_CHECK_ALREADY_CLOSED
            Map.entry("SAFETY_003", HttpStatus.CONFLICT),                // ALREADY_RESPONDED
            Map.entry("SAFETY_007", HttpStatus.NOT_FOUND),               // PRESET_NOT_FOUND（兄弟 TEMPLATE_NOT_FOUND=SAFETY_006 と同流儀）
            Map.entry("SAFETY_009", HttpStatus.NOT_FOUND),               // RESPONSE_NOT_FOUND
            Map.entry("SAFETY_011", HttpStatus.CONFLICT),                // REMIND_TOO_FREQUENT（クールダウン未経過）

            // F09.8 コルクボード（CorkboardErrorCode）の残り未登録分。
            // CORKBOARD_002（CARD_NOT_FOUND）はロットHで一度404に登録したが、設計書
            // docs/features/F09.8.1_corkboard_pin_dashboard.md §エラーコード表（L162）が
            // 明示的に「400 | CORKBOARD_002 | カードが見つからない（論理削除済み含む）」と規定しており、
            // 既存の契約テスト MyCorkboardPinControllerIT#カード不在_400（L221-235）もこれに
            // 準拠している（ボード不在=CORKBOARD_001 の 404 とは意図的に区別）。
            // 設計書・既存契約が優先するため404登録を撤回し、Severity.WARN既定の400に戻す。
            Map.entry("CORKBOARD_003", HttpStatus.NOT_FOUND),            // GROUP_NOT_FOUND
            Map.entry("CORKBOARD_006", HttpStatus.CONFLICT),             // CARD_ALREADY_IN_GROUP
            Map.entry("CORKBOARD_007", HttpStatus.NOT_FOUND),            // CARD_NOT_IN_GROUP（findByCardAndGroup の解決失敗）

            // インシデント・メンテナンス管理（IncidentErrorCode）の残り未登録分。
            Map.entry("INCIDENT_003", HttpStatus.FORBIDDEN),             // アクセス権限がありません
            Map.entry("INCIDENT_004", HttpStatus.CONFLICT),              // ステータス遷移不許可
            Map.entry("INCIDENT_005", HttpStatus.CONFLICT),              // バージョン不一致（楽観ロック）
            Map.entry("INCIDENT_007", HttpStatus.NOT_FOUND),             // コメントが見つからない
            Map.entry("INCIDENT_008", HttpStatus.NOT_FOUND),             // 担当者が見つからない
            Map.entry("INCIDENT_011", HttpStatus.CONFLICT),              // 既に担当者として割り当て済み

            // F13.1 求人マッチング（JobmatchingErrorCode）の残り未登録分（状態競合のみ）。
            Map.entry("JOB_NOT_OPEN", HttpStatus.CONFLICT),
            Map.entry("JOB_DEADLINE_PASSED", HttpStatus.CONFLICT),
            Map.entry("JOB_APPLICATION_NOT_PENDING", HttpStatus.CONFLICT),
            // JOB_CANNOT_APPLY_SELF は入力制約寄りか認可寄りか判断が割れるため見送り（既定 400 のまま）。

            // F03.3 Google Calendar同期・iCal配信（GoogleCalendarErrorCode）の残り未登録分。
            // GCAL_010（CALENDAR_SYNC_SCOPE_NOT_FOUND）と同じ IDOR 対策方針で未連携/不在は 404 に揃える。
            Map.entry("GCAL_001", HttpStatus.NOT_FOUND),                 // GOOGLE_CALENDAR_NOT_CONNECTED（兄弟 AUTH_029 と同流儀）
            Map.entry("GCAL_002", HttpStatus.CONFLICT),                  // GOOGLE_CALENDAR_INACTIVE
            Map.entry("GCAL_005", HttpStatus.NOT_FOUND),                 // ICAL_TOKEN_NOT_FOUND
            Map.entry("GCAL_006", HttpStatus.NOT_FOUND),                 // ICAL_TOKEN_INVALID（公開iCalフィードの秘匿）
            Map.entry("GCAL_007", HttpStatus.NOT_FOUND),                 // SYNC_SETTING_NOT_FOUND
            // GCAL_003/004 は外部API呼び出し失敗（Severity.ERROR 既定の 500 が妥当）のため変更なし。

            // F03.10 年間行事計画（ScheduleEventCategoryErrorCode、コード文字列は EVTCAT_xxx）。
            Map.entry("EVTCAT_001", HttpStatus.NOT_FOUND),               // CATEGORY_NOT_FOUND
            Map.entry("EVTCAT_002", HttpStatus.CONFLICT),                // DUPLICATE_CATEGORY_NAME
            // EVTCAT_010（CATEGORY_SCOPE_MISMATCH）は一度400へ撤回したが、これは誤りだった
            // （Codexによる独立検分で指摘・殿が実コードで裏取りして確定）。
            // getById（ScheduleEventCategoryService.java:139-143）は不在のcategoryIdに対し
            // EVTCAT_001（CATEGORY_NOT_FOUND）を投げ404を返す。一方 validateCategoryScope
            // （同ファイル296-301行）は「実在するが他チーム/他組織のcategoryId」に対し
            // CATEGORY_SCOPE_MISMATCH を投げる。ここを400のままにすると「404=不在」
            // 「400=実在するがスコープ外」という応答の違いから、IDを連番で試すだけで
            // 実在するcategoryIdを列挙できる存在オラクルになる。docs/security/README.md の
            // 越境404方針（越境はNOT_FOUNDに畳んで不在と区別不能にする）にも反する。
            // 兄弟のEVTCAT_001と同一の404に畳み、存在の有無を判別不能にする。
            Map.entry("EVTCAT_010", HttpStatus.NOT_FOUND),               // CATEGORY_SCOPE_MISMATCH（越境は存在秘匿。EVTCAT_001と同一応答に畳む）
            Map.entry("EVTCAT_021", HttpStatus.NOT_FOUND),               // ANNUAL_COPY_SOURCE_NOT_FOUND
            Map.entry("EVTCAT_022", HttpStatus.CONFLICT),                // ANNUAL_COPY_CONFLICT

            // 多言語翻訳機能（TranslationErrorCode）の残り未登録分。
            Map.entry("TRANSLATION_001", HttpStatus.NOT_FOUND),          // 翻訳設定が見つからない
            Map.entry("TRANSLATION_004", HttpStatus.CONFLICT),           // 同一原文・同一言語の翻訳が既に存在
            Map.entry("TRANSLATION_005", HttpStatus.CONFLICT),           // ステータス遷移不許可
            Map.entry("TRANSLATION_006", HttpStatus.FORBIDDEN),          // アクセス権限がありません
            Map.entry("TRANSLATION_007", HttpStatus.CONFLICT),           // バージョン不一致（楽観ロック）
            Map.entry("TRANSLATION_008", HttpStatus.NOT_FOUND),          // 言語のアサインがない

            // F10.1 管理基盤機能（AdminErrorCode）。SYSTEM_ADMIN 限定コンソールだが not-found/状態競合は素直に是正。
            Map.entry("ADMIN_001", HttpStatus.NOT_FOUND),                // FEATURE_FLAG_NOT_FOUND
            Map.entry("ADMIN_002", HttpStatus.CONFLICT),                 // FEATURE_FLAG_KEY_DUPLICATE
            Map.entry("ADMIN_003", HttpStatus.NOT_FOUND),                // MAINTENANCE_NOT_FOUND
            Map.entry("ADMIN_004", HttpStatus.CONFLICT),                 // INVALID_MAINTENANCE_STATUS（状態遷移）
            Map.entry("ADMIN_006", HttpStatus.NOT_FOUND),                // BATCH_JOB_LOG_NOT_FOUND

            // F05.1 掲示板（BulletinErrorCode）の残り未登録分。
            // BULLETIN_012（PARENT_REPLY_MISMATCH）はロットHで一度 409 に登録したが、
            // throw元（BulletinReplyService#createReply/updateReply等）はクライアントが送った
            // parentId が同一スレッド内に存在しない/一致しないという入力不備であり、状態競合ではない。
            // 番人 GlobalExceptionHandlerTest$ClientErrorMustNotBe500#badRequestCases が
            // 400 固定として明示的に列挙しているとおりが正しいため、409 登録を撤回し
            // Severity.WARN の既定（400）に戻す。
            Map.entry("BULLETIN_025", HttpStatus.NOT_FOUND),             // ATTACHMENT_TARGET_NOT_FOUND

            // 会員台帳カスタムフィールド（MemberInfoErrorCode）の残り未登録分。
            Map.entry("MEMBER_INFO_001", HttpStatus.NOT_FOUND),          // FIELD_NOT_FOUND
            Map.entry("MEMBER_INFO_006", HttpStatus.CONFLICT),           // INACTIVE_FIELD_UPDATE

            // F04.5 通報・モデレーション機能（ModerationErrorCode）。
            Map.entry("MODERATION_001", HttpStatus.NOT_FOUND),           // REPORT_NOT_FOUND
            Map.entry("MODERATION_002", HttpStatus.CONFLICT),            // REPORT_ALREADY_EXISTS
            Map.entry("MODERATION_004", HttpStatus.CONFLICT),            // INVALID_REPORT_STATUS
            Map.entry("MODERATION_007", HttpStatus.TOO_MANY_REQUESTS),
            Map.entry("MODERATION_005", HttpStatus.NOT_FOUND),           // REPORT_TARGET_NOT_FOUND
            // MODERATION_003（自分のコンテンツは通報不可）は入力制約寄りのため見送り（既定 400 のまま）。

            // F04.9 確認通知システム（ConfirmableNotificationErrorCode）の残り未登録分。
            Map.entry("CONFIRMABLE_NOTIFICATION_ALREADY_CANCELLED", HttpStatus.CONFLICT),
            Map.entry("CONFIRMABLE_NOTIFICATION_ALREADY_CONFIRMED", HttpStatus.CONFLICT),
            Map.entry("CONFIRMABLE_NOTIFICATION_INVALID_TOKEN", HttpStatus.NOT_FOUND), // 確認トークンの秘匿
            // CONFIRMABLE_NOTIFICATION_SEND_FAILED は全数調査で再判定: throw元2箇所（受信者リスト空・
            // 受信者数上限超過）とも純粋なクライアント入力検証であり外部送信失敗ではなかった。
            // ConfirmableNotificationErrorCode 側の Severity を ERROR→WARN に是正し、既定の 400 に揃える
            // （STATUS_MAP への 4xx 追加ではなく定義側の誤分類を直す。GlobalExceptionHandler#resolveHttpStatus
            //  javadoc の是正手順どおり）。

            // F04.6 グローバル検索（SearchErrorCode）の残り未登録分。
            Map.entry("SEARCH_003", HttpStatus.NOT_FOUND),               // SAVED_QUERY_NOT_FOUND
            Map.entry("SEARCH_004", HttpStatus.NOT_FOUND),               // HISTORY_NOT_FOUND
            Map.entry("SEARCH_005", HttpStatus.CONFLICT),                // MAX_SAVED_QUERIES_EXCEEDED（CMP-261116-0722: 上限10件・11件目は 409）

            // F01.5 サポーター申請・管理機能（SupporterErrorCode）の残り未登録分。
            Map.entry("SUPPORTER_001", HttpStatus.CONFLICT),             // 既にサポーター申請済み
            Map.entry("SUPPORTER_002", HttpStatus.CONFLICT),             // 既にサポーターとして登録済み
            Map.entry("SUPPORTER_004", HttpStatus.CONFLICT),             // 申請は既に処理済み
            Map.entry("SUPPORTER_005", HttpStatus.FORBIDDEN),            // ブロックされているため申請不可
            Map.entry("SUPPORTER_006", HttpStatus.FORBIDDEN),            // サポーター機能が無効（兄弟 MEMBERSHIP_SUPPORTER_DISABLED と同流儀）
            Map.entry("SUPPORTER_007", HttpStatus.NOT_FOUND),            // フォロー解除対象（SUPPORTER所属/PENDING申請）不在 → 404

            // F01.3 テンプレート・モジュール管理機能（TemplateErrorCode）の残り未登録分。
            Map.entry("TMPL_001", HttpStatus.NOT_FOUND),                 // テンプレートが見つからない（兄弟 TMPL_002 と同流儀）
            Map.entry("TMPL_006", HttpStatus.CONFLICT),                  // DEFAULTモジュールは設定変更不可
            Map.entry("TMPL_007", HttpStatus.CONFLICT),                  // テンプレートの slug 重複
            // TMPL_004/005（プラン/レベル制限）は課金ゲートの意味づけが割れるため見送り（既定 400 のまま）。

            // F05.2 回覧板（CirculationErrorCode）: 兄弟 EVENT_033/SCHEDULE_073（自己代理禁止）と同流儀で 422。
            Map.entry("CIRCULATION_017", HttpStatus.UNPROCESSABLE_ENTITY), // SELF_DELEGATION_NOT_ALLOWED

            // ナビゲーション設定（NavSettingsErrorCode）。
            Map.entry("NAV_SETTINGS_001", HttpStatus.CONFLICT),          // 固定ナビ項目は変更・削除不可
            Map.entry("NAV_SETTINGS_002", HttpStatus.CONFLICT),          // 固定ナビ項目は非表示不可
            Map.entry("NAV_SETTINGS_003", HttpStatus.CONFLICT),          // キー重複
            Map.entry("NAV_SETTINGS_004", HttpStatus.NOT_FOUND),         // ナビ項目が見つからない

            // F09.13 通知プリペイドクレジット機能（NotificationCreditErrorCode）。
            Map.entry("NC_001", HttpStatus.NOT_FOUND),                   // CREDIT_PACKAGE_NOT_FOUND
            Map.entry("NC_002", HttpStatus.PAYMENT_REQUIRED),            // CREDIT_INSUFFICIENT（残高不足・課金ゲート）
            Map.entry("NC_003", HttpStatus.NOT_FOUND),                   // PURCHASE_NOT_FOUND
            // NC_004（Stripe Checkout Session 作成失敗）は Severity.ERROR 既定の 500 のため変更なし。
            Map.entry("NC_005", HttpStatus.NOT_FOUND),
            Map.entry("NC_006", HttpStatus.CONFLICT),

            // 村コミュニティ機能（VillageErrorCode）: VILLAGE_003（村名重複）/ VILLAGE_005
            // （スラッグ重複）を 409 に統一する。従来は設計書 F17.1_village_community.md §10 が
            // 400 と書いていることを理由に登録を見送っていたが、同一 enum 内で「重複」概念の
            // ステータスが 400 と 409 に割れていた（重複系16定数のうち14件は既に409）。
            // 決定的だったのは VILLAGE_005（スラッグ重複）が400、VILLAGE_035
            // （村作成申請のスラッグ重複）が409で、*まったく同じ意味が経路によって別ステータス*に
            // なっていたこと。重複＝既存リソースとの状態競合であり 409 が正しいと判断し、
            // 実装側を 409 に揃えたうえで設計書 §10 の表も 409 へ是正した。
            // VILLAGE_004（スラッグ形式不正）/ VILLAGE_029 は重複ではなく入力形式の
            // バリデーションのため 400 のまま（既定）。
            Map.entry("VILLAGE_003", HttpStatus.CONFLICT),              // 村名重複
            Map.entry("VILLAGE_005", HttpStatus.CONFLICT),              // スラッグ重複

            // ユーザーブロック機能（UserErrorCode）。
            Map.entry("USER_001", HttpStatus.CONFLICT),                  // 既にブロック済み
            Map.entry("USER_002", HttpStatus.NOT_FOUND),                 // ブロックが見つからない
            Map.entry("USER_004", HttpStatus.NOT_FOUND),                 // ブロック相手が有効でない（不在・退会申請中・凍結など。CMP-261008-1704）
            // USER_003（自分自身はブロック不可）は入力制約寄りのため見送り（既定 400 のまま）。

            // 施設機能（VenueErrorCode）。
            Map.entry("VENUE_001", HttpStatus.NOT_FOUND),                // 指定された施設が見つからない
            // VENUE_002 は外部API（Google Places）呼び出し失敗（Severity.ERROR 既定の 500）のため変更なし。

            // F15.2 マイスコープフォルダ機能（ScopeFolderErrorCode）の残り未登録分。
            Map.entry("SCOPE_FOLDER_TYPE_MISMATCH", HttpStatus.CONFLICT),
            Map.entry("SCOPE_FOLDER_DEFAULT_IMMUTABLE", HttpStatus.CONFLICT),

            // F12.5 障害告知バナー（IncidentBannerErrorCode）。
            Map.entry("INCIDENT_BANNER_001", HttpStatus.NOT_FOUND),

            // メンション機能（MentionErrorCode）。
            Map.entry("MENTION_001", HttpStatus.NOT_FOUND),

            // F09.17 メッセージ型キャンペーン（AdCampaignErrorCode）の残り未登録分。
            Map.entry("AD_REPORT_RATE_LIMITED", HttpStatus.TOO_MANY_REQUESTS),
            // AD_PREFERENCES_BLOCKED_LIMIT は上限超過のため変更なし（既定 400 のまま）。

            // ErrorCode ステータス写像 是正戦役 最終ロット（残8件）: 489件全数調査で確定した誤りを是正する。
            //  - NOTIFICATION_006/007（既読/未読の二重操作）は Severity.INFO のため
            //    未登録だと 200 で返っていた。例外を投げているのに成功扱いになる実害があり、
            //    兄弟の SUBSCRIPTION_ALREADY_EXISTS（NOTIFICATION_005）と同じ状態競合として 409 に揃える。
            Map.entry("NOTIFICATION_006", HttpStatus.CONFLICT),
            Map.entry("NOTIFICATION_007", HttpStatus.CONFLICT),
            //  - AUTH_016（2FA設定が存在しないのに2FA操作を呼んだ状態遷移違反）は Severity.ERROR
            //    のため未登録だと 500（サーバ障害）扱いだった。兄弟の AUTH_025/AUTH_030/AUTH_032 と
            //    同じ状態競合系のため 409 へ明示登録する（Severity は敢えて変更しない。ERROR のまま
            //    残すと「TOTPセットアップ失敗」という名前の別の真の外部障害用途と混在しており、
            //    Severity 側の是正は別途要判断のため今回は STATUS_MAP 側のみ是正する）。
            Map.entry("AUTH_016", HttpStatus.CONFLICT),
            //  - CORKBOARD_004/005（ボード/カード数上限超過）は兄弟の CORKBOARD_013
            //    （PIN_LIMIT_EXCEEDED、上記で既に409登録済み）と同一のロジック構造なのに
            //    この2件だけ未登録で400のまま孤立していた。409 に揃える。
            Map.entry("CORKBOARD_004", HttpStatus.CONFLICT),
            Map.entry("CORKBOARD_005", HttpStatus.CONFLICT),
            //  - RECEIPT_004（キューアイテムが見つからない）は ID+スコープ一本クエリの単純な
            //    not-found。同型の TEAM_001/ORG_001/TIMELINE_001/ADMIN_FB_001 と同様に 404 へ揃える。
            Map.entry("RECEIPT_004", HttpStatus.NOT_FOUND),
            //  - CONFIRMABLE_NOTIFICATION_SEND_FAILED は STATUS_MAP ではなく
            //    ConfirmableNotificationErrorCode 側の Severity を ERROR→WARN に是正した
            //    （根本原因が定義側の誤分類のため、対処療法である STATUS_MAP 登録はしない）。
            //  - STORAGE_003（DELETE_FAILED）も同様に StorageErrorCode 側の Severity を WARN→ERROR に
            //    是正した（兄弟の STORAGE_001/002/004 と同じ外部ストレージ障害のため）。
            // Gate 基盤工事③: @RequireFeature ゲート拒否は Severity.WARN 既定の 400 ではなく
            // 403 FORBIDDEN（マスター裁可済み）。
            Map.entry("FEATURE_GATE_001", HttpStatus.FORBIDDEN),
            // 陣 A4-7: 範囲外機能の表示版。取得時と保存時で開閉が違えば 409、ヘッダの欠落・不正は 400。
            Map.entry("FEATURE_GATE_002", HttpStatus.CONFLICT),
            Map.entry("FEATURE_GATE_003", HttpStatus.BAD_REQUEST),

            // 柱②-2 販促プロビジョニング（試練・.claude/campaigns/2026-09-01-org-governance.md）:
            // 招待不在／メール不一致は状態秘匿のため404/403、期限切れ・取消済・二重承諾競合は409、
            // PROVISIONED スコープへの通常導線アクセスは423（Locked）とする。実装は後続 PR（出陣）。
            Map.entry("PROV_001", HttpStatus.NOT_FOUND),
            Map.entry("PROV_002", HttpStatus.CONFLICT),
            Map.entry("PROV_003", HttpStatus.CONFLICT),
            Map.entry("PROV_006", HttpStatus.FORBIDDEN),
            Map.entry("PROV_007", HttpStatus.FORBIDDEN),
            Map.entry("PROV_008", HttpStatus.LOCKED),
            Map.entry("PROV_009", HttpStatus.NOT_FOUND),
            Map.entry("PROV_010", HttpStatus.NOT_FOUND),
            // 検分 P1-3 根治: ACCEPTED 済み招待への resend/cancel は状態競合のため409。
            Map.entry("PROV_011", HttpStatus.CONFLICT),
            // CMP-260901-1538 柱③-A: 組織・チーム名称の同名確認フロー。専用ハンドラ
            // （handleDuplicateNameConfirmationRequired）が優先して処理するが、宣言ステータス
            // 一致番人（ErrorCodeHttpStatusDeclarationGuardTest）は STATUS_MAP 経由の
            // resolveHttpStatus() の結果で判定するため、金型 ENTITLEMENT_003 と同様に登録する。
            Map.entry("DUPNAME_001", HttpStatus.CONFLICT),
            // 検分 P1-2 是正: アドバイザリロック（GET_LOCK）取得タイムアウト。同名同士の
            // 同時作成競合を示す一時的な 409（クライアントは再試行してよい）。
            Map.entry("DUPNAME_002", HttpStatus.CONFLICT),

            // CMP-260901-1538 柱③-A「MEMBER 参加申請（join request）」: 対象スコープ不存在／
            // PRIVATE／PROVISIONED／アーカイブ済みは同一の 404 に畳んで存在を秘匿する
            // （PARKING_020・PROV_001/009/010 と同じ流儀）。申請自体が見つからない場合
            // （IDOR 対策で scope 不一致も含む）も同様に 404。
            Map.entry("JOIN_REQUEST_001", HttpStatus.NOT_FOUND),
            Map.entry("JOIN_REQUEST_003", HttpStatus.NOT_FOUND),

            // 価格改定戦役（price-revisions）出陣隊（第3陣）D/E/F/G/J群: PriceRevisionErrorCode の
            // 宣言どおりの status（正本 .claude/campaigns/price-rev-plan-v3.md）。
            Map.entry("PRICE_REVISION_001", HttpStatus.CONFLICT),   // TAX_CODE_DUPLICATE AC-9
            Map.entry("PRICE_REVISION_002", HttpStatus.CONFLICT),   // TAX_CODE_OVERLAP AC-10
            Map.entry("PRICE_REVISION_013", HttpStatus.CONFLICT),   // FUTURE_REVISION_ALREADY_EXISTS AC-176
            Map.entry("PRICE_REVISION_014", HttpStatus.CONFLICT),   // REVISION_OVERLAP AC-46/AC-49
            Map.entry("PRICE_REVISION_016", HttpStatus.NOT_FOUND),  // REVISION_NOT_FOUND AC-55/56/102
            Map.entry("PRICE_REVISION_017", HttpStatus.CONFLICT),   // LOCK_VERSION_CONFLICT AC-76/103/115
            Map.entry("PRICE_REVISION_018", HttpStatus.CONFLICT),   // STATE_CONFLICT AC-77/78/94/95/105/106/116
            Map.entry("PRICE_REVISION_023", HttpStatus.CONFLICT),   // REVISION_ORDER_CONFLICT
            Map.entry("PRICE_REVISION_020", HttpStatus.CONFLICT),   // PROVISION_IN_PROGRESS AC-104/131
            // CMP-260920-1040 F04.9 確認通知「宛先指定」（軍議第8版確定稿 §3.3・§4・AC-36）。
            // TARGETS_EMPTY / TARGETS_AND_GROUP_BOTH_SPECIFIED / DEADLINE_IN_PAST は
            // Severity.WARN 既定の 400 のまま（登録不要）。
            Map.entry("CONFIRMABLE_NOTIFICATION_TARGET_OUT_OF_SCOPE", HttpStatus.FORBIDDEN),
            Map.entry("CONFIRMABLE_NOTIFICATION_RECIPIENT_GROUP_NOT_FOUND", HttpStatus.NOT_FOUND),
            Map.entry("CONFIRMABLE_NOTIFICATION_RECIPIENTS_EMPTY", HttpStatus.CONFLICT),
            Map.entry("CONFIRMABLE_NOTIFICATION_GROUP_NAME_DUPLICATE", HttpStatus.CONFLICT),
            // NC_002（NotificationCreditErrorCode.CREDIT_INSUFFICIENT）と同じ 402 課金ゲートに統一する。
            Map.entry("CONFIRMABLE_NOTIFICATION_CREDIT_INSUFFICIENT", HttpStatus.PAYMENT_REQUIRED),
            // CMP-261126-1558: 確認通知の下書き。他人・他スコープも不在と同じ 404（存在秘匿）、上限・版競合は 409。
            Map.entry("CONFIRMABLE_NOTIFICATION_DRAFT_NOT_FOUND", HttpStatus.NOT_FOUND),
            Map.entry("CONFIRMABLE_NOTIFICATION_DRAFT_LIMIT_EXCEEDED", HttpStatus.CONFLICT),
            Map.entry("CONFIRMABLE_NOTIFICATION_DRAFT_VERSION_CONFLICT", HttpStatus.CONFLICT),
            // CMP-261113-1507: F02.7 マイルストーンロック（専用ハンドラ handleMilestoneLocked と同じ 423）。
            Map.entry("MILESTONE_LOCKED", HttpStatus.LOCKED),
            // CMP-261113-1507: 早期拒否フィルタの ErrorCode 化（フィルタが書くステータスと一致させる）。
            Map.entry("ADMIN_010", HttpStatus.SERVICE_UNAVAILABLE), // SERVICE_READ_ONLY（閲覧のみのメンテナンス中）
            Map.entry("ADMIN_011", HttpStatus.SERVICE_UNAVAILABLE), // SERVICE_UNDER_MAINTENANCE（全面停止中）
            Map.entry("ADMIN_012", HttpStatus.CONFLICT),        // MAINTENANCE_PERIOD_OVERLAP（予定の期間の重なり）
            Map.entry("ADMIN_013", HttpStatus.CONFLICT),        // MAINTENANCE_ALREADY_IN_EFFECT（実施中・即時切替中の開始）
            Map.entry("PROXY_INPUT_005", HttpStatus.UNAUTHORIZED),
            Map.entry("PROXY_INPUT_006", HttpStatus.FORBIDDEN),
            Map.entry("PROXY_INPUT_007", HttpStatus.FORBIDDEN),
            Map.entry("PROXY_INPUT_009", HttpStatus.UNAUTHORIZED),
            Map.entry("PROXY_INPUT_010", HttpStatus.FORBIDDEN),
            Map.entry("PROXY_INPUT_011", HttpStatus.FORBIDDEN),
            // F10.9 サポート閲覧（戦役Z-B）。フィルターの応答とも一致させる。
            Map.entry("SUPPORT_ACCESS_001", HttpStatus.NOT_FOUND),
            Map.entry("SUPPORT_ACCESS_002", HttpStatus.FORBIDDEN),
            Map.entry("SUPPORT_ACCESS_003", HttpStatus.FORBIDDEN),
            Map.entry("SUPPORT_ACCESS_004", HttpStatus.FORBIDDEN),
            Map.entry("SUPPORT_ACCESS_005", HttpStatus.UNPROCESSABLE_ENTITY),
            Map.entry("SUPPORT_ACCESS_006", HttpStatus.CONFLICT),
            Map.entry("SUPPORT_ACCESS_007", HttpStatus.CONFLICT),
            Map.entry("SUPPORT_ACCESS_010", HttpStatus.FORBIDDEN),
            Map.entry("SUPPORT_ACCESS_011", HttpStatus.TOO_MANY_REQUESTS),
            Map.entry("SUPPORT_ACCESS_014", HttpStatus.SERVICE_UNAVAILABLE),
            Map.entry("SUPPORT_ACCESS_015", HttpStatus.FORBIDDEN)
    );

    /**
     * 業務例外ハンドラー。
     * F11.3: resolveMessage() でロケールに応じた多言語メッセージに解決する。
     *
     * <p>F10.6 Phase 10-β-1: HTTP 5xx を返すケース（ErrorCode.severity=ERROR で
     * 個別マッピングが存在しないか 500 を返す場合）のみ error_reports に severity=MEDIUM で
     * 記録する。4xx を返す通常の業務エラーは記録しない（設計書 §5.2）。</p>
     */
    @ExceptionHandler(RecruitmentPenaltyActiveException.class)
    public ResponseEntity<RecruitmentPenaltyActiveErrorResponse> handleRecruitmentPenaltyActive(
            RecruitmentPenaltyActiveException ex) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(new RecruitmentPenaltyActiveErrorResponse(
                        ex.getErrorCode().getCode(), resolveMessage(ex.getErrorCode()), ex.getExpiresAt()));
    }

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ErrorResponse> handleBusinessException(BusinessException ex,
                                                                  HttpServletRequest request) {
        ErrorCode errorCode = ex.getErrorCode();
        String message = resolveMessage(errorCode, ex.getMessageArgs());
        log.warn("BusinessException: code={}, message={}", errorCode.getCode(), message);

        // スロー箇所固有のステータス上書きがあれば優先する（F04.12 ROLE_009 は
        // 宛先照合 IDOR=403 / 発行時の特権ロール指定=422 と、同一コードで文脈により異なる）。
        HttpStatus status = ex.getHttpStatusOverride() != null
                ? ex.getHttpStatusOverride()
                : resolveHttpStatus(errorCode);

        // F10.6: 5xx を返す BusinessException のみ記録対象（severity=MEDIUM）
        if (status.is5xxServerError()) {
            recordBackendException(ex, request, ErrorReportSeverity.MEDIUM);
        }

        ErrorResponse body;
        if (ex.getFieldErrors().isEmpty()) {
            body = new ErrorResponse(
                    new ErrorResponse.ErrorDetail(errorCode.getCode(), message, List.of()));
        } else {
            body = new ErrorResponse(
                    new ErrorResponse.ErrorDetail(errorCode.getCode(), message,
                            localizeFieldErrors(ex.getFieldErrors())));
        }
        ResponseEntity.BodyBuilder response = ResponseEntity.status(status);
        if (isPrivateSelfInput(request)) response.header(HttpHeaders.CACHE_CONTROL, "no-store");
        return response.body(body);
    }

    /**
     * 既存ユニットテスト互換用 overload。HttpServletRequest を渡せない既存呼び出し向け。
     * 内部的に request=null で本体ハンドラに委譲する。
     */
    public ResponseEntity<ErrorResponse> handleBusinessException(BusinessException ex) {
        return handleBusinessException(ex, null);
    }

    /**
     * F20.1 402 details 追補: {@link FeatureNotEntitledException} 専用ハンドラ（金型:
     * {@link #handleMilestoneLocked}）。
     *
     * <p>共通の {@link ErrorResponse}/{@link ErrorResponse.ErrorDetail}/{@link BusinessException} は
     * 一切変更しない（AC-19 バイト不変）。{@link FeatureNotEntitledException} は {@link BusinessException} の
     * サブクラスだが、Spring は最も具体的な例外型のハンドラを優先して選択するため、本メソッドが
     * {@link #handleBusinessException} より優先して呼ばれる。403（{@code FEATURE_FORBIDDEN_FOR_SCOPE}）は
     * details を持たない素の {@link BusinessException} のままであり、本ハンドラは通らず従来どおり
     * {@link #handleBusinessException} を通る（AC-16）。</p>
     *
     * <p>4xx（402）のため error_reports への記録はしない（{@link #handleBusinessException} と同じ方針）。</p>
     */
    @ExceptionHandler(FeatureNotEntitledException.class)
    public ResponseEntity<FeatureNotEntitledErrorResponse> handleFeatureNotEntitled(
            FeatureNotEntitledException ex) {
        String message = resolveMessage(ex.getErrorCode());
        log.warn("FeatureNotEntitledException: code={}, featureKey={}",
                ex.getErrorCode().getCode(), ex.getDetails().getFeatureKey());
        FeatureNotEntitledErrorResponse body =
                new FeatureNotEntitledErrorResponse(ex.getErrorCode().getCode(), message, ex.getDetails());
        return ResponseEntity.status(HttpStatus.PAYMENT_REQUIRED).body(body);
    }

    /**
     * Billing Center PR6b-1 A群追補: {@link BillingConflictException} 専用ハンドラ（金型:
     * {@link #handleFeatureNotEntitled}）。
     *
     * <p>月境界（{@code ENTITLEMENT_022}）・preview/quote 競合（{@code ENTITLEMENT_020/021/023}）で
     * {@code $.error.details.reason} / {@code $.error.details.availableAt} を返す
     * （AC-18/AC-19b/AC-20/AC-21）。HTTP ステータスは {@link #resolveHttpStatus} に委ねる
     * （全て 4xx のため error_reports への記録はしない）。</p>
     */
    @ExceptionHandler(BillingConflictException.class)
    public ResponseEntity<BillingConflictErrorResponse> handleBillingConflict(BillingConflictException ex) {
        String message = resolveMessage(ex.getErrorCode());
        log.warn("BillingConflictException: code={}, reason={}",
                ex.getErrorCode().getCode(), ex.getDetails().reason());
        BillingConflictErrorResponse body =
                new BillingConflictErrorResponse(ex.getErrorCode().getCode(), message, ex.getDetails());
        return ResponseEntity.status(resolveHttpStatus(ex.getErrorCode())).body(body);
    }

    /**
     * CMP-261115-1821: 公開前の勤務日時給欠落（SHIFT_047・400）。対象者・勤務日を details で返す。
     */
    @ExceptionHandler(com.mannschaft.app.shift.ShiftHourlyRateMissingException.class)
    public ResponseEntity<com.mannschaft.app.shift.ShiftHourlyRateMissingErrorResponse> handleShiftHourlyRateMissing(
            com.mannschaft.app.shift.ShiftHourlyRateMissingException ex) {
        log.warn("ShiftHourlyRateMissingException: missingCount={}", ex.getMissingHourlyRates().size());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(
                new com.mannschaft.app.shift.ShiftHourlyRateMissingErrorResponse(
                        ex.getErrorCode().getCode(), resolveMessage(ex.getErrorCode()), ex.getMissingHourlyRates()));
    }

    /**
     * CMP-261125-2115: 同じシフト表内で時間が重なる割当（SHIFT_042・409）。重なる相手の枠を
     * {@code error.details.conflicts} で返す。4xx のため error_reports への記録はしない。
     */
    @ExceptionHandler(com.mannschaft.app.shift.ShiftAssignmentOverlapException.class)
    public ResponseEntity<com.mannschaft.app.shift.ShiftAssignmentOverlapErrorResponse> handleShiftAssignmentOverlap(
            com.mannschaft.app.shift.ShiftAssignmentOverlapException ex) {
        log.warn("ShiftAssignmentOverlapException: conflictCount={}", ex.getConflicts().size());
        return ResponseEntity.status(HttpStatus.CONFLICT).body(
                new com.mannschaft.app.shift.ShiftAssignmentOverlapErrorResponse(
                        ex.getErrorCode().getCode(), resolveMessage(ex.getErrorCode()), ex.getConflicts()));
    }

    /**
     * CMP-260910-1607 ③: 確認済みの予算警告への再確認（SHIFT_BUDGET_033・409）。既存の確認者・確認時刻を details で返す。
     * 4xx のため error_reports への記録はしない。
     */
    @ExceptionHandler(com.mannschaft.app.shiftbudget.BudgetAlertAlreadyAcknowledgedException.class)
    public ResponseEntity<com.mannschaft.app.shiftbudget.BudgetAlertAlreadyAcknowledgedErrorResponse>
            handleBudgetAlertAlreadyAcknowledged(
                    com.mannschaft.app.shiftbudget.BudgetAlertAlreadyAcknowledgedException ex) {
        log.warn("BudgetAlertAlreadyAcknowledgedException: code={}", ex.getErrorCode().getCode());
        return ResponseEntity.status(HttpStatus.CONFLICT).body(
                new com.mannschaft.app.shiftbudget.BudgetAlertAlreadyAcknowledgedErrorResponse(
                        ex.getErrorCode().getCode(), resolveMessage(ex.getErrorCode()),
                        ex.getAcknowledgedBy(), ex.getAcknowledgedByName(), ex.getAcknowledgedAt()));
    }

    /**
     * CMP-260901-1538 柱③-A 409 details 追補: {@link DuplicateNameConfirmationRequiredException}
     * 専用ハンドラ（金型: {@link #handleFeatureNotEntitled}）。
     *
     * <p>組織・チーム作成時、同名候補が存在し確認未完了（または確認後に fingerprint が不一致 = 確認後に
     * 新たな同名が出現）の場合に 409 として候補一覧・fingerprint を返す。4xx のため error_reports への
     * 記録はしない（{@link #handleBusinessException} と同じ方針）。</p>
     */
    @ExceptionHandler(DuplicateNameConfirmationRequiredException.class)
    public ResponseEntity<DuplicateNameConfirmationErrorResponse> handleDuplicateNameConfirmationRequired(
            DuplicateNameConfirmationRequiredException ex) {
        String message = resolveMessage(ex.getErrorCode());
        log.warn("DuplicateNameConfirmationRequiredException: code={}, visibleCandidateCount={}, hiddenCandidateCount={}",
                ex.getErrorCode().getCode(), ex.getDetails().visibleCandidates().size(),
                ex.getDetails().hiddenCandidateCount());
        DuplicateNameConfirmationErrorResponse body =
                new DuplicateNameConfirmationErrorResponse(ex.getErrorCode().getCode(), message, ex.getDetails());
        return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
    }

    /**
     * F20.1 PR4 BC-23: 同一 {@code Idempotency-Key} の先行要求が処理中の場合のハンドラ。
     *
     * <p>{@link BillingIdempotencyProcessingException} は {@link BusinessException} のサブクラスだが、
     * Spring は最も具体的な例外型のハンドラを優先するため本メソッドが先に選ばれる。
     * 409 の本文は素の {@link ErrorResponse} のまま（既存応答・lease 所有者を漏らさない）で、
     * {@code Retry-After} ヘッダだけを追加する。</p>
     */
    @ExceptionHandler(BillingIdempotencyProcessingException.class)
    public ResponseEntity<ErrorResponse> handleBillingIdempotencyProcessing(
            BillingIdempotencyProcessingException ex) {
        String message = resolveMessage(ex.getErrorCode());
        log.warn("BillingIdempotencyProcessingException: code={}, retryAfterSeconds={}",
                ex.getErrorCode().getCode(), ex.getRetryAfterSeconds());
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .header(HttpHeaders.RETRY_AFTER, Long.toString(ex.getRetryAfterSeconds()))
                .body(new ErrorResponse(
                        new ErrorResponse.ErrorDetail(ex.getErrorCode().getCode(), message, List.of())));
    }

    /**
     * CMP-261012-0910: 「しばらく待てば通る」業務例外（{@link RetryAfterBusinessException}）のハンドラ。
     *
     * <p>本文・ステータスは {@link #handleBusinessException} と同じ（エラーコード既定。メールOTP の
     * 再送待ち AUTH_076 / 送信上限 AUTH_077 は 429）で、{@code Retry-After} ヘッダ（残り秒数）だけを足す。</p>
     */
    @ExceptionHandler(RetryAfterBusinessException.class)
    public ResponseEntity<ErrorResponse> handleRetryAfterBusinessException(
            RetryAfterBusinessException ex, HttpServletRequest request) {
        ResponseEntity<ErrorResponse> base = handleBusinessException(ex, request);
        return ResponseEntity.status(base.getStatusCode())
                .header(HttpHeaders.RETRY_AFTER, Long.toString(ex.getRetryAfterSeconds()))
                .body(base.getBody());
    }

    /**
     * Bean Validation エラー（@Valid 付きリクエストボディ）。
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidationException(
            MethodArgumentNotValidException ex) {
        if (isPrivateSelfInput(null)) return privateInputRejected("BINDING");
        List<ErrorResponse.FieldError> fieldErrors = ex.getBindingResult()
                .getFieldErrors()
                .stream()
                .map(fe -> new ErrorResponse.FieldError(fe.getField(), fe.getDefaultMessage()))
                .toList();

        log.warn("Validation failed: {} field error(s)", fieldErrors.size());
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(localized(CommonErrorCode.COMMON_001, fieldErrors));
    }

    /**
     * リクエストボディのパースエラー（JSON 形式不正など）。
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> handleHttpMessageNotReadable(
            HttpMessageNotReadableException ex) {
        if (isPrivateSelfInput(null)) return privateInputRejected("JSON_PARSE");
        log.warn("Message not readable: {}", ex.getMessage());
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(localized(CommonErrorCode.COMMON_001));
    }

    /**
     * F10.6 Phase 10-β 後続-① — {@code @Validated} 付き controller の引数（path / query / body）の
     * バリデーション失敗で投げられる {@link ConstraintViolationException} のハンドラ。
     *
     * <p>設計書 F10.6 §5.2 表で「バリデーションエラーは error_reports に記録しない」と明示されているため、
     * 既存の {@link MethodArgumentNotValidException} と同じく {@link #recordBackendException} は呼ばない。
     * デフォルトの {@link #handleUnexpectedException} に流して severity=HIGH で記録される事故を防ぐ。</p>
     */
    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ErrorResponse> handleConstraintViolation(ConstraintViolationException ex) {
        if (isPrivateSelfInput(null)) return privateInputRejected("CONSTRAINT");
        List<ErrorResponse.FieldError> fieldErrors = ex.getConstraintViolations()
                .stream()
                .map(GlobalExceptionHandler::toFieldError)
                .toList();
        log.warn("ConstraintViolationException: {} field error(s)", fieldErrors.size());
        ErrorResponse body = localized(CommonErrorCode.COMMON_001, fieldErrors);
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(body);
    }

    /**
     * Spring 6.1+ の宣言的メソッドパラメータ検証で投げられる
     * {@link HandlerMethodValidationException} のハンドラ。
     * controller メソッド引数の {@code @Min} / {@code @NotBlank} 等で発火する。
     *
     * <p>{@link ConstraintViolationException} と同じく error_reports には記録しない。</p>
     */
    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ErrorResponse> handleHandlerMethodValidation(HandlerMethodValidationException ex) {
        if (isPrivateSelfInput(null)) return privateInputRejected("METHOD_PARAMETER");
        List<ErrorResponse.FieldError> fieldErrors = new java.util.ArrayList<>();
        for (org.springframework.validation.method.ParameterValidationResult result
                : ex.getParameterValidationResults()) {
            String paramName = result.getMethodParameter().getParameterName();
            if (result instanceof org.springframework.validation.method.ParameterErrors errors) {
                // @Valid 付きリクエストボディ等: MethodArgumentNotValidException と同じくフィールド名で返す
                errors.getFieldErrors().forEach(fe ->
                        fieldErrors.add(new ErrorResponse.FieldError(fe.getField(), fe.getDefaultMessage())));
                errors.getGlobalErrors().forEach(ge ->
                        fieldErrors.add(new ErrorResponse.FieldError(
                                paramName != null ? paramName : ge.getObjectName(), ge.getDefaultMessage())));
            } else {
                // @Min / @NotBlank 等を付けたパス・クエリ引数: 引数名を field に入れる
                result.getResolvableErrors().forEach(re ->
                        fieldErrors.add(new ErrorResponse.FieldError(
                                paramName != null ? paramName : "parameter", re.getDefaultMessage())));
            }
        }
        log.warn("HandlerMethodValidationException: {} field error(s)", fieldErrors.size());
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(localized(CommonErrorCode.COMMON_001, fieldErrors));
    }

    /**
     * パスパラメータ・リクエストパラメータの型変換エラー。
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ErrorResponse> handleTypeMismatch(
            MethodArgumentTypeMismatchException ex) {
        if (isPrivateSelfInput(null)) return privateInputRejected("TYPE_CONVERSION");
        // (1) 変換器が明示的に 404 を投げ、原因連鎖に残っているケースを honor する。
        ResponseStatusException rse = findResponseStatusExceptionCause(ex);
        boolean notFound = rse != null && rse.getStatusCode().value() == HttpStatus.NOT_FOUND.value();

        // (2) team/organization の slug 解決を許す @PathVariable に非数値 slug が渡り、解決に失敗したケース。
        //     {@link ScopeSlugIdConverter} は不在 slug で 404 を投げるが、Spring の型変換フォールバック
        //     （既定 Long エディタ）が例外を握り潰して NumberFormatException 化するため、原因連鎖からは
        //     404 意図が失われる。ここでパターン上の位置（許可リスト）と値から補完し、400 でなく 404 を返す。
        if (!notFound && isUnresolvedScopeSlug(ex)) {
            notFound = true;
        }

        if (notFound) {
            log.debug("スコープ識別子の解決失敗（404）: parameter={}, value={}", ex.getName(), ex.getValue());
            return ResponseEntity
                    .status(HttpStatus.NOT_FOUND)
                    .body(localized(CommonErrorCode.COMMON_005));
        }
        log.warn("Type mismatch: parameter={}, value={}", ex.getName(), ex.getValue());
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(localized(CommonErrorCode.COMMON_001));
    }

    /**
     * スコープ識別子（team/organization）の slug を解決できる入口に非数値が渡り、解決不能だったかを判定する。
     * 入口の判定は {@link com.mannschaft.app.config.ScopeSlugIdConverter#isSlugResolvable} と同じ規則
     * （パターン上の直前リテラルが teams / organizations の {@code @PathVariable}）。
     * クエリ・ヘッダ・許可外の非数値は slug 解決の対象外（数値のみ）なので false（400 のまま）。
     * 数値であれば本来変換可能（＝別要因の 400）なので false。
     */
    private boolean isUnresolvedScopeSlug(MethodArgumentTypeMismatchException ex) {
        Class<?> required = ex.getRequiredType();
        if (required != Long.class && required != long.class) {
            return false;
        }
        if (!(ex.getValue() instanceof String s)) {
            return false;
        }
        if (!com.mannschaft.app.config.ScopeSlugIdConverter.isSlugResolvable(ex.getParameter())) {
            return false;
        }
        try {
            Long.parseLong(s);
            return false;
        } catch (NumberFormatException e) {
            return true;
        }
    }

    /**
     * 例外の原因連鎖を辿り、最初に見つかった {@link ResponseStatusException} を返す。見つからなければ null。
     */
    private ResponseStatusException findResponseStatusExceptionCause(Throwable ex) {
        Throwable cause = ex;
        while (cause != null) {
            if (cause instanceof ResponseStatusException rse) {
                return rse;
            }
            cause = cause.getCause();
        }
        return null;
    }

    /**
     * 必須リクエストパラメータの欠落。
     */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ErrorResponse> handleMissingParam(
            MissingServletRequestParameterException ex) {
        log.warn("Missing parameter: {}", ex.getParameterName());
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(localized(CommonErrorCode.COMMON_001));
    }

    /**
     * 必須リクエストヘッダの欠落（例: F20.1 契約作成の {@code Idempotency-Key} 必須）。
     *
     * <p>{@code @RestControllerAdvice} の catch-all が先に拾って 500 になるのを防ぎ、
     * クライアントエラーとして 400 を返す（{@link MissingServletRequestParameterException} と同型）。</p>
     */
    @ExceptionHandler(org.springframework.web.bind.MissingRequestHeaderException.class)
    public ResponseEntity<ErrorResponse> handleMissingHeader(
            org.springframework.web.bind.MissingRequestHeaderException ex) {
        log.warn("Missing header: {}", ex.getHeaderName());
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(localized(CommonErrorCode.COMMON_001));
    }

    /**
     * 不正な HTTP メソッド（PUT に対して GET でアクセスするなど）。
     * デフォルトでは Spring が {@link Exception} に流して 500 を返してしまうため、
     * 明示的に 405 METHOD_NOT_ALLOWED へマッピングする。
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ErrorResponse> handleMethodNotSupported(HttpRequestMethodNotSupportedException ex) {
        log.warn("メソッド不一致: {}", ex.getMessage());
        return ResponseEntity
                .status(HttpStatus.METHOD_NOT_ALLOWED)
                .body(localized(CommonErrorCode.COMMON_004));
    }

    /**
     * 未マップAPIパスや static リソース不在（Spring Boot 3.x の
     * {@link NoResourceFoundException}）。
     *
     * <p>Spring Boot 3.x では、ディスパッチャが一致するハンドラを見つけられない場合に
     * {@code NoResourceFoundException} が投げられる。デフォルトでは catch-all
     * {@link #handleUnexpectedException} に落ちて 500 + HIGH 記録されてしまうため、
     * 明示的に 404 NOT_FOUND へマッピングし、エラー集約へは記録しない。</p>
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ErrorResponse> handleNoResourceFound(NoResourceFoundException ex,
                                                               HttpServletRequest request) {
        log.debug("リソース未検出: {}", ex.getMessage());
        return ResponseEntity
                .status(HttpStatus.NOT_FOUND)
                .body(localized(CommonErrorCode.COMMON_005));
    }

    /**
     * 楽観ロック競合。
     */
    @ExceptionHandler(ObjectOptimisticLockingFailureException.class)
    public ResponseEntity<ErrorResponse> handleOptimisticLock(
            ObjectOptimisticLockingFailureException ex) {
        log.warn("Optimistic lock conflict: {}", ex.getMessage());
        return ResponseEntity
                .status(HttpStatus.CONFLICT)
                .body(localized(CommonErrorCode.COMMON_003));
    }

    /**
     * F02.7 マイルストーンロック例外 → 423 Locked にマッピング。
     *
     * <p>ロック中マイルストーン配下の TODO に対するステータス変更・編集等が試みられた際に
     * {@link MilestoneLockedException} が送出される。レスポンスにはエラーコード
     * {@code MILESTONE_LOCKED} とロック解除条件（前マイルストーンタイトル）を含める。</p>
     */
    /** マイルストーンロック応答の解除条件（details.unlock_condition）の訳キーと ja 正本。{0}=前マイルストーンのタイトル。 */
    private static final String MILESTONE_UNLOCK_CONDITION_KEY = "todo.milestone.unlock_condition";
    private static final String MILESTONE_UNLOCK_CONDITION_JA = "前マイルストーン『{0}』を完了";

    @ExceptionHandler(MilestoneLockedException.class)
    public ResponseEntity<ErrorResponse> handleMilestoneLocked(MilestoneLockedException ex) {
        log.warn("MilestoneLockedException: milestoneId={}, lockedBy={}",
                ex.getMilestoneId(), ex.getLockedByMilestoneTitle());
        // CMP-261113-1507: 文言は TodoErrorCode.MILESTONE_LOCKED（ja 正本）と訳 properties から解決する。
        // ID は MessageFormat の桁区切り（1,234）を避けるため文字列で渡す。
        String milestoneId = String.valueOf(ex.getMilestoneId());
        String title = ex.getLockedByMilestoneTitle();
        String message = resolveMessage(TodoErrorCode.MILESTONE_LOCKED, new Object[] {milestoneId, title});
        String unlockCondition = errorMessageResolver.resolveKey(MILESTONE_UNLOCK_CONDITION_KEY,
                MILESTONE_UNLOCK_CONDITION_JA, LocaleContextHolder.getLocale(), title);
        List<ErrorResponse.FieldError> details = List.of(
                new ErrorResponse.FieldError("milestone_id", milestoneId),
                new ErrorResponse.FieldError("unlock_condition", unlockCondition)
        );
        ErrorResponse body = new ErrorResponse(
                new ErrorResponse.ErrorDetail(TodoErrorCode.MILESTONE_LOCKED.getCode(), message, details));
        return ResponseEntity.status(HttpStatus.LOCKED).body(body);
    }

    /**
     * F02.7 ゲート更新時の楽観的ロックリトライ失敗 → 409 Conflict。
     *
     * <p>{@link com.mannschaft.app.todo.service.MilestoneGateService} が
     * リトライ 1 回でも競合を解消できなかった場合 {@link IllegalStateException} を送出する。
     * メッセージに "競合" を含む場合のみ 409 として扱い、それ以外は上位の予期せぬ例外に委ねる。</p>
     *
     * <p>F10.6 Phase 10-β-1: 競合以外（500 を返すケース）は error_reports に記録する（HIGH）。</p>
     */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<ErrorResponse> handleIllegalState(IllegalStateException ex,
                                                             HttpServletRequest request) {
        String msg = ex.getMessage() != null ? ex.getMessage() : "";
        if (msg.contains("競合") || msg.contains("conflict")) {
            log.warn("ゲート更新競合: {}", msg);
            return ResponseEntity
                    .status(HttpStatus.CONFLICT)
                    .body(localized(CommonErrorCode.COMMON_003));
        }
        log.error("IllegalStateException", ex);
        recordBackendException(ex, request, ErrorReportSeverity.HIGH);
        return ResponseEntity
                .status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(localized(CommonErrorCode.COMMON_999));
    }

    /**
     * 既存ユニットテスト互換用 overload。
     */
    public ResponseEntity<ErrorResponse> handleIllegalState(IllegalStateException ex) {
        return handleIllegalState(ex, null);
    }

    /**
     * Spring Security の @PreAuthorize / @PostAuthorize が返す認可拒否例外。
     *
     * <p>Spring Security 6.x では {@code @PreAuthorize} が失敗すると
     * {@code AuthorizationDeniedException}（{@code AccessDeniedException} のサブクラス）が投げられる。
     * {@code ExceptionTranslationFilter} より前に Spring MVC の {@code @RestControllerAdvice} が
     * 捕捉すると 500 になる既知問題のため、ここで明示的に 403 に変換する。</p>
     *
     * <p>SecurityConfig の {@code accessDeniedHandler} はフィルターチェーン外の例外には到達しないため
     * 二重防御として本ハンドラーが必要。</p>
     */
    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ErrorResponse> handleAccessDeniedException(
            AccessDeniedException ex, HttpServletRequest request) {
        log.debug("Access denied: {}", ex.getMessage());
        return ResponseEntity
                .status(HttpStatus.FORBIDDEN)
                .body(localized(CommonErrorCode.COMMON_002));
    }

    /**
     * {@link ResponseStatusException} を、送出時の HTTP ステータスを保ったまま
     * プロジェクト共通の {@link ErrorResponse} 形式へ変換する。
     *
     * <p><b>なぜ必要か:</b> 本ハンドラが無いと {@code ResponseStatusException}
     * （{@code RuntimeException} の子孫）は catch-all の {@link #handleUnexpectedException} に落ち、
     * 本来の 4xx を失って 500 {@code COMMON_999}「システムエラーが発生しました」になる。
     * 実測でブログ画像の枚数上限超過（サービスは 422 を送出）がクライアントには 500 で届いており、
     * フロントエンドが「上限に達しました」と案内できず一律システムエラー扱いになっていた。</p>
     *
     * <p><b>code:</b> 独自形式を作らず、既存の {@link CommonErrorCode} へステータス単位で対応付ける
     * （{@link #handleBusinessException} と同じ envelope に揃えるため）。</p>
     *
     * <p><b>message:</b> {@link ResponseStatusException#getReason()} を優先する。reason は実装者が
     * 利用者向けに書いた日本語文言（例:「画像は 30 枚まで」）であり、汎用のコードメッセージより
     * 具体的で UX 上有用なため。reason が空なら {@link #resolveMessage} の多言語メッセージへ
     * フォールバックする。</p>
     *
     * <p><b>5xx の扱い:</b> reason は内部情報を含み得るため伏せ、{@code COMMON_999} の定型文を返す。
     * あわせて {@link #recordBackendException} へ severity=MEDIUM で記録する
     * （5xx のみ記録する {@link #handleBusinessException} の方針と同一）。</p>
     *
     * <p><b>優先順位:</b> Spring の {@code ExceptionHandlerMethodResolver} は例外型階層で最も近い
     * ハンドラを選ぶため、本ハンドラは {@code @ExceptionHandler(Exception.class)} より優先される
     * （宣言順には依存しない）。</p>
     *
     * <p><b>⚠️ 実装者への注意:</b> 本ハンドラの導入により、<b>4xx の {@code reason} は必ず
     * レスポンス本文としてクライアントへ公開される</b>（従来は 500 に潰れて外へ出なかった）。
     * {@code ResponseStatusException} を新規に書く際は、reason に内部状態・SQL・内部 ID・
     * 他ユーザーの情報などの機微情報を書かないこと。利用者にそのまま見せてよい文言のみを入れる。
     * 5xx の reason のみ本ハンドラが伏せる。</p>
     *
     * <p><b>多言語化（CMP-261113-1507）:</b> reason は実装者が書いた日本語の自由文で訳を持たない。
     * 利用者の言語が ja 以外（en/de/zh/ko/es）で reason が日本語を含むときは、reason を捨てて
     * ステータス別の共通コード（{@link #resolveCommonErrorCode}）の訳文を返す（日本語を混ぜない）。
     * そのため reason にしか無い埋め込み値（上限枚数・Content-Type 等）は ja 以外では失われる。
     * 根治は各 throw を {@link BusinessException}（訳あり ErrorCode・MessageFormat 引数）へ置き換えること
     * （throw 箇所 74 件・17 ファイル。後続の戦役で順次移行する）。新規コードで本例外を書かないこと。</p>
     */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ErrorResponse> handleResponseStatusException(ResponseStatusException ex,
                                                                       HttpServletRequest request) {
        HttpStatusCode status = ex.getStatusCode();
        CommonErrorCode errorCode = resolveCommonErrorCode(status);

        if (status.is5xxServerError()) {
            log.error("ResponseStatusException(5xx): status={}", status.value(), ex);
            recordBackendException(ex, request, ErrorReportSeverity.MEDIUM);
            return ResponseEntity.status(status)
                    .headers(ex.getHeaders())
                    .body(localized(errorCode));
        }

        String reason = ex.getReason();
        String message = usableReason(reason) ? reason : resolveMessage(errorCode);
        log.warn("ResponseStatusException: status={}, code={}, reason={}",
                status.value(), errorCode.getCode(), reason);
        return ResponseEntity.status(status)
                .headers(ex.getHeaders())
                .body(new ErrorResponse(
                        new ErrorResponse.ErrorDetail(errorCode.getCode(), message, List.of())));
    }

    /** 日本語（かな・漢字・半角カナ）を含むか。 */
    private static final java.util.regex.Pattern JAPANESE_TEXT =
            java.util.regex.Pattern.compile("[\u3040-\u30FF\u3400-\u4DBF\u4E00-\u9FFF\uFF66-\uFF9F]");

    /**
     * {@link ResponseStatusException#getReason()} をそのまま利用者へ返してよいか。
     * 空でなく、かつ「利用者の言語が ja 系」または「reason が日本語を含まない」場合に限る。
     */
    private static boolean usableReason(String reason) {
        if (reason == null || reason.isBlank()) return false;
        return !ErrorMessageResolver.isTranslated(LocaleContextHolder.getLocale())
                || !JAPANESE_TEXT.matcher(reason).find();
    }

    /**
     * 既存ユニットテスト互換用 overload。
     */
    public ResponseEntity<ErrorResponse> handleResponseStatusException(ResponseStatusException ex) {
        return handleResponseStatusException(ex, null);
    }

    /**
     * HTTP ステータスに対応する共通エラーコードを返す。
     * 既存の意味づけ（COMMON_000=未認証 / 002=認可 / 003=競合 / 004=メソッド不一致 / 005=不在）に合わせ、
     * 該当しない 4xx は入力不備（COMMON_001）、5xx はシステムエラー（COMMON_999）へ寄せる。
     */
    private static CommonErrorCode resolveCommonErrorCode(HttpStatusCode status) {
        return switch (status.value()) {
            case 401 -> CommonErrorCode.COMMON_000;
            case 403 -> CommonErrorCode.COMMON_002;
            case 404 -> CommonErrorCode.COMMON_005;
            case 405 -> CommonErrorCode.COMMON_004;
            case 409 -> CommonErrorCode.COMMON_003;
            default -> status.is5xxServerError()
                    ? CommonErrorCode.COMMON_999
                    : CommonErrorCode.COMMON_001;
        };
    }

    /**
     * その他の予期しない例外。
     *
     * <p>F10.6 Phase 10-β-1: error_reports に severity=HIGH で記録し、Slack エスカレーション通知を送る。</p>
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleUnexpectedException(Exception ex,
                                                                    HttpServletRequest request) {
        log.error("Unexpected error occurred", ex);
        recordBackendException(ex, request, ErrorReportSeverity.HIGH);
        return ResponseEntity
                .status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(localized(CommonErrorCode.COMMON_999));
    }

    /**
     * 既存ユニットテスト互換用 overload。
     */
    public ResponseEntity<ErrorResponse> handleUnexpectedException(Exception ex) {
        return handleUnexpectedException(ex, null);
    }

    /**
     * F10.6 Phase 10-β-1 — error_reports への記録ヘルパー。
     * Bean 未配線時は静かにスキップする。記録時の例外は元のレスポンスに影響させない。
     *
     * <p>バリデーション系（{@link MethodArgumentNotValidException} /
     * {@link HttpMessageNotReadableException} / {@link MethodArgumentTypeMismatchException} /
     * {@link MissingServletRequestParameterException}）は呼び出し側でこのメソッドを呼ばないことで
     * 設計書 §5.2 「バリデーションエラーは記録しない」方針を実現する。</p>
     */
    private void recordBackendException(Throwable ex, HttpServletRequest request, ErrorReportSeverity severity) {
        if (errorReportServiceProvider == null) return;
        try {
            ErrorReportService service = errorReportServiceProvider.getIfAvailable();
            if (service != null) {
                service.recordBackendException(ex, request, severity);
            }
        } catch (Exception inner) {
            log.warn("recordBackendException failed: severity={}, ex={}", severity, ex.getClass().getName(), inner);
        }
    }

    /**
     * {@link ConstraintViolation} を {@link ErrorResponse.FieldError} に変換する。
     * {@code property path} の最後のノード名をフィールド名として採用する
     * （例: {@code listJobs.page} → {@code page}）。
     */
    private static ErrorResponse.FieldError toFieldError(ConstraintViolation<?> v) {
        String path = v.getPropertyPath() != null ? v.getPropertyPath().toString() : "";
        int lastDot = path.lastIndexOf('.');
        String field = (lastDot >= 0 && lastDot < path.length() - 1)
                ? path.substring(lastDot + 1)
                : path;
        return new ErrorResponse.FieldError(field, v.getMessage());
    }

    /**
     * ErrorCode から多言語メッセージを解決する（規則の正本は {@link ErrorMessageResolver}）。
     * ja・未対応言語は enum 文言、en/de/zh/ko/es は {@code messages_{lang}.properties} の
     * {@code error.{ドメイン小文字}.{番号}}（例: TEAM_001 → error.team.001）。キー欠落・想定外例外は enum 文言へ倒す。
     */
    private String resolveMessage(ErrorCode errorCode) {
        return resolveMessage(errorCode, new Object[0]);
    }

    /**
     * プレースホルダへ値を差し込んで文言を解決する（{@link BusinessException#withMessageArgs}）。
     * 値が空なら MessageFormat を通さず固定文言を返す。
     */
    private String resolveMessage(ErrorCode errorCode, Object[] messageArgs) {
        return errorMessageResolver.resolve(errorCode, messageArgs);
    }

    /**
     * 訳キーを持つフィールドエラー（{@link ErrorResponse.FieldError#ofKey}）の message を利用者の言語へ解決する。
     * キーを持たないものはそのまま返す。
     */
    private List<ErrorResponse.FieldError> localizeFieldErrors(List<ErrorResponse.FieldError> fieldErrors) {
        java.util.Locale locale = org.springframework.context.i18n.LocaleContextHolder.getLocale();
        return fieldErrors.stream()
                .map(fe -> fe.getMessageKey() == null ? fe
                        : fe.withMessage(errorMessageResolver.resolveKey(
                                fe.getMessageKey(), fe.getMessage(), locale)))
                .toList();
    }

    /** 利用者の言語で message を解決した {@link ErrorResponse}（フィールドエラーなし）。 */
    private ErrorResponse localized(ErrorCode errorCode) {
        return localized(errorCode, List.of());
    }

    /** 利用者の言語で message を解決した {@link ErrorResponse}。 */
    private ErrorResponse localized(ErrorCode errorCode, List<ErrorResponse.FieldError> fieldErrors) {
        return new ErrorResponse(new ErrorResponse.ErrorDetail(
                errorCode.getCode(), resolveMessage(errorCode), fieldErrors));
    }

    /**
     * ErrorCode から HttpStatus を解決する。
     * 個別マッピング（ERROR_CODE_STATUS_MAP）が存在すればそちらを優先し、
     * なければ Severity に基づくデフォルトマッピングを返す。
     *
     * <p><strong>{@link ErrorCode.Severity} の唯一の消費者はこのメソッドである。</strong>
     * ログレベルの決定には使われていない（{@link #handleBusinessException} は severity に
     * 関わらず常に {@code log.warn}）。したがって {@code Severity.ERROR} を付けることは
     * 実質的に「既定で HTTP 500 を返す」宣言と同義であり、クライアント起因のエラーに
     * 付けてはならない。500 になると {@code status.is5xxServerError()} 経由で
     * error_reports への記録と Slack エスカレーションまで走るため、入力不備のたびに
     * 障害アラートが鳴る。</p>
     *
     * <p>是正の手順（対処療法の禁止）:</p>
     * <ol>
     *   <li>クライアント起因なら、まず ErrorCode 定義側の {@code Severity} を WARN に正す
     *       （宣言箇所で意図が読めるようになる）。既定の 400 で妥当ならこれで足りる。</li>
     *   <li>既定の 400 では表現できない契約がある場合に限り {@link #ERROR_CODE_STATUS_MAP}
     *       へ明示登録する（不在の秘匿は 404・重複や状態遷移違反・楽観ロック競合は 409・
     *       支払いが必要なら 402 など）。なお「件数上限の超過」は本リポジトリでは 400 が
     *       圧倒的多数派であり、409 に倒すと同一概念の兄弟コードと割れるので注意する。</li>
     * </ol>
     * <p>「Severity.ERROR のまま STATUS_MAP に 4xx を足す」だけの直し方は、定義側に誤分類を
     * 残したまま症状だけを隠すため禁止する。</p>
     *
     * @param errorCode エラーコード
     * @return 対応する HttpStatus
     */
    protected HttpStatus resolveHttpStatus(ErrorCode errorCode) {
        return resolveStatus(errorCode);
    }

    /**
     * {@link #resolveHttpStatus(ErrorCode)} の static 版。価格改定戦役（price-revisions）
     * 出陣隊（第3陣）D/I群: Controller 側で「業務上想定される4xx（400/404/409）は冪等台帳へ
     * complete として保存し再送で再生する・真に予期しない例外だけ fail() する」を判定するために、
     * インスタンスを介さず ErrorCode → HttpStatus を解決できる必要がある（決定2b）。
     */
    public static HttpStatus resolveStatus(ErrorCode errorCode) {
        // 個別マッピングを優先
        HttpStatus mapped = ERROR_CODE_STATUS_MAP.get(errorCode.getCode());
        if (mapped != null) {
            return mapped;
        }

        // Severity ベースのデフォルトマッピング
        return switch (errorCode.getSeverity()) {
            case ERROR -> HttpStatus.INTERNAL_SERVER_ERROR;
            case WARN -> HttpStatus.BAD_REQUEST;
            case INFO -> HttpStatus.OK;
        };
    }

    /** 本人機密入力とloyaltyのQR/照合コードだけを値なし拒否へ限定する。 */
    private static boolean isPrivateSelfInput(HttpServletRequest explicitRequest) {
        HttpServletRequest request = explicitRequest;
        if (request == null && RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            request = attributes.getRequest();
        }
        if (request == null) return false;
        String path = request.getRequestURI();
        if (path == null) return false;
        if (path.equals("/api/v1/loyalty") || path.startsWith("/api/v1/loyalty/")
                || path.matches("/api/v1/teams/[^/]+/loyalty(?:/.*)?")) return true;
        if (path.matches("/api/v1/me/reflections/entries/[^/]+/recall-sessions")) return true;
        for (String prefix : List.of("/api/v1/me/birth-profile", "/api/v1/me/diagnoses", "/api/v1/me/ranch",
                "/api/v1/me/reflections/recall-sessions", "/api/v1/effort-records/me")) {
            if (path.equals(prefix) || path.startsWith(prefix + "/")) return true;
        }
        return false;
    }

    /** 例外message・cause・入力値・URIをログや応答へコピーしない。 */
    private ResponseEntity<ErrorResponse> privateInputRejected(String category) {
        log.warn("本人APIの入力を拒否: classification={}", category);
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(localized(CommonErrorCode.COMMON_001));
    }
}
