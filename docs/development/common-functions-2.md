# 保守用関数共通化 第2段 工程表

戦役は `CMP-261226-1953`、着手台帳は [#6465](https://github.com/Mannschaft2026/mannschaft/pull/6465)。[第1段の工程表](https://github.com/Mannschaft2026/mannschaft/blob/feature/261226-1827-common-functions/docs/development/common-functions.md)で保留した候補を、呼び出し契約と境界条件の確認後に進める。第1段は未マージのため、そのブランチを参照する。

## 工程・仕様差・完了基準

| 順 | 対象・担当 | 維持する契約 | 完了基準と照合先 |
|---|---|---|---|
| 1a | FEスコープ25箇所・FE担当（AC6、FE-0001/0008） | `buildApiScopeBase`へ集約。全25箇所の引数型は同一（`scopeType`は`team`または`organization`、`scopeId`は`string`）。`team`完全一致だけチーム、未知値・大文字は既存どおり組織側。IDは符号化せず連結し、空ID・スラッシュも保持。 | `apiScope.spec.ts`と旧新1,800件以上の比較でURL一致。公開経路の型を変えず、ヘルパ以外の呼出元もAST一致を確認する。 |
| 1b | 村エラー6箇所・FE担当（AC7） | `extractVillageApiError`へ集約。本文は`data ?? response._data`、コードは`errorCode ?? code ?? null`、状態は`status ?? statusCode ?? response.status ?? null`。非オブジェクトは両値null。空文字・0・実行時の型不一致値を補正せず保持し、取得例外を伝搬。既存`parseApiError`とは分離。 | `villageApiError.spec.ts`と旧新114比較で優先順・null・型不一致・入力不変を確認。AC6と合わせた呼出元31ファイルのAST一致を確認する。 |
| 1c | gamification期間ラベル2箇所・BE担当（AC8） | `GamificationRankingService.buildPeriodLabel`と`GamificationRankingBatchService.buildPeriodLabel`を共通化。週はISO週年・週番号、月と年は暦年。公開メソッドとnull時の例外を維持。 | 先行試験`RankingPeriodLabelTest`に合わせて`RankingPeriodLabel.build`へ委譲し、年跨ぎ・閏日・全期間種別・nullを確認。サービスとバッチが同じ関数に到達することも照合する。 |
| 1d | schedule年度範囲2箇所・BE担当（AC9） | `ScheduleService.validateAcademicYearRange`と`ScheduleAnnualCopyService.validateAcademicYearRange`を共通化。4/1から翌年3/31の全時刻を含み、直前・直後は`ACADEMIC_YEAR_DATE_MISMATCH`。null日時と範囲外年度の既存例外・評価順、更新とコピーの呼出順を維持。 | 先行試験`AcademicYearRangeTest`に合わせて`AcademicYearRange.validate`へ委譲。既存`ScheduleAnnualCopyServiceTest`の年度範囲・コピー試験と、更新経路の検証順を照合する。 |
| 2 | FEクエリ8箇所＋村ヘルパ移設・クエリ担当（AC10） | 第1段の`buildApiQuery`を再利用。省略可5箇所は`params ?? {}`を渡し、空でも呼出側の末尾`?`を保持。友達2箇所は`buildApiQuerySuffix`で空文字を保持し、非空時だけ`?`。翻訳は`buildNonEmptyApiQuerySuffix`で空文字も省略し、非空時だけ`?`。村の`buildVillageApiQuery`は同関数の再exportとして既存importを維持。 | `apiQuery.spec.ts`で完成URL、0・false、順序、String変換、符号化、入力不変、変換例外を確認。旧新144比較とAC6との統合後のPromotion46比較を照合。Inboxの配列appendは独立して維持する。 |

## 利用先一覧

パスの基準はFEが`frontend/app/`、BEが`backend/src/main/java/com/mannschaft/app/`。

- AC6（25）: `composables/facility/`の`useFacilityBooking`、`useFacilityCrud`、`useFacilitySettings`、`composables/schedule/`の`useScheduleAnalytics`、`useScheduleAttendance`、`useScheduleCrud`。`composables/`直下の`useAdminDashboardApi`、`useAnalyticsApi`、`useAnnualPlanApi`、`useBudgetApi`、`useDirectMailApi`、`useEquipmentApi`、`useEventApi`、`useEventRsvpApi`、`useExportApi`、`useOnboardingApi`、`usePaymentApi`、`usePromotionApi`、`useResidentApi`、`useTodoApi`、`useTodoGantt`、`useTodoMemo`、`useTodoProgress`、`useTodoScheduleLink`、`useWorkflowApi`（いずれも`.ts`）。
- AC7（6）: `components/VillageEditDialog.vue`、`VillageReportDialog.vue`、`VillageRepresentativeGrantDialog.vue`、`pages/villages/[id]/join-request.vue`、`pages/villages/[id]/members.vue`、`pages/villages/create-request.vue`。
- AC8（2）: `gamification/service/GamificationRankingService.java`、`GamificationRankingBatchService.java`。バッジ側の同名メソッドは対象外。
- AC9（2）: `schedule/service/ScheduleService.java`、`ScheduleAnnualCopyService.java`。
- AC10（8）: `composables/`直下の`usePerformanceApi.ts`、`useTicketApi.ts`、`useReceiptApi.ts`、`usePromotionApi.ts`、`useServiceRecordApi.ts`（省略可5）、`useFriendForwardApi.ts`、`useFriendTeamsApi.ts`（友達2）、`useTranslationApi.ts`（翻訳1）。併せて`composables/village/villageQuery.ts`の実体を`utils/apiQuery.ts`へ移す。村6 APIの呼出契約は第1段を継承する。

## 並行順と検証記録

1. 承認済みの先行実装として、AC6・7とAC8・9を隔離worktreeで並行して進める。認可・DB・I/O・外部APIは変更しない。
2. AC10も独立して実装・試験できるが、第1段とAC6〜9の反映後に追従し、追加差分だけを提出する。共通の`apiQuery.ts`・試験と、両段が触る`usePromotionApi.ts`を統合時に再照合する。
3. 統合検分、実機、探索、台帳反映を経てPRへ進む。実機は利用画面への導線と、権限あり・なし・他テナント・URL直打ちを確認する。

静的照合の基準差分は、AC6・7が`616d28a70..b87829688`、AC10が`23c702198..273595f3c`。BEは先行試験`RankingPeriodLabelTest`、`AcademicYearRangeTest`と既存公開経路を基準にする。上表の比較件数は担当報告と照合する検証項目であり、本工程表の追加作業では試験を再実行していない。最終の単体・関連試験・CI・実機・探索の実施結果、対象SHA、未実施理由と残件は各PRに記録し、未確認の合格を記載しない。
