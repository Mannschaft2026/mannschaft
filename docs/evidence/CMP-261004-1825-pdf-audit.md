# CMP-261004-1825 PDFテンプレートの契約調査

調査対象はThymeleaf PDFテンプレート30ファイル。最初の照合は main `7d6f90fd`、残る17件の追加照合は main `e4de2659` を基準に、PDF生成呼び出しが渡す変数の型とテンプレートの参照を静的に確認した。この調査では実PDFを生成していない。

## ネストされたDTOとの不一致

| テンプレート | 現行の参照と型 |
| --- | --- |
| 施設予約 | [テンプレート](../../backend/src/main/resources/templates/pdf/facility-booking.html) が施設名・日付・時間・目的を予約の直下から参照している。[予約詳細DTO](../../backend/src/main/java/com/mannschaft/app/facility/dto/BookingDetailResponse.java) ではそれぞれ `facility.facilityName`、`schedule.bookingDate`、`schedule.timeFrom/timeTo`、`usage.purpose` にある。テンプレートが求める予約者名はDTOに無いため、現行の表示権限と既存の名前取得経路の確認が必要。 |
| 大会順位表 | [テンプレート](../../backend/src/main/resources/templates/pdf/tournament-standings.html) が順位・チーム名・成績・勝ち点を同じ階層から参照している。[順位表DTO](../../backend/src/main/java/com/mannschaft/app/tournament/dto/StandingResponse.java) では `team.rank/teamName`、`record.played/wins/losses/draws`、`score.points` にある。 |
| 大会個人ランキング | [テンプレート](../../backend/src/main/resources/templates/pdf/tournament-rankings.html) の `playerName/teamName/value` と、DTOの `context.displayName`、`stat` 配下の数値項目が一致しない。表示する集計値とチーム名の出所は仕様を確認する。現行のF19.1に沿い、匿名化した選手名を元の名前で置き換えない。 |
| 大会対戦表 | [テンプレート](../../backend/src/main/resources/templates/pdf/tournament-matrix.html) がチームの短縮名と行DTOを前提にしている。生成時のチーム情報は `teamName` を持ち、対戦データはマップとして渡される。出力の行と列に対応するモデルを確認する。 |

別の契約不一致も静的に観測した。施術記録、チケット販売集計、代理投票議事録はフィールド名、チケット領収書は日付型の扱いが一致していない。ネストDTOの修正とは分けて検証する。

## 契約試験と未照合の範囲

- 領収書と招待QRには実描画・テキスト抽出の契約試験がある。取消済み領収書は既存の実描画試験で扱う。シフト2件は既存試験と別担当の作業がある。 [シフトPDF PR #3615](https://github.com/Mannschaft2026/mannschaft/pull/3615)

残る17件について、呼び出し元の供給値とテンプレートの参照を追加照合した。項目の存在を静的に確認した結果であり、実描画・テキスト抽出や全データ条件での動作は未検証である。以下のパスは `backend/src/main/` からの相対パスを示す。

| テンプレート | 呼び出し元・モデルと照合結果 |
| --- | --- |
| `pdf/circulation-export` | `java/com/mannschaft/app/circulation/service/CirculationExportAsyncExecutor.java` が受信者 Map と訂正履歴エンティティを供給。参照する受信者フィールドおよび訂正の `reason`・`createdAt` が存在する。 |
| `pdf/disclosure/common` | `disclosure/service/DisclosureExportFileService.java` がスキーマと回答を Map に変換。標準 seed `resources/db/migration/V61.014__seed_disclosure_template_mlit_standard_2024.sql` の `sections`・`fields`・各フィールド定義と参照が対応し、`disclosure/autofill/AutoFillSource.java` は AUTO_TABLE を `List<Map<String,Object>>` とする。DB の `pdfTemplatePath` は動的に指定できるため、common 以外の運用中の指定すべては未照合。可変スキーマの実描画も未検証。 |
| `pdf/fee-statement` | `payment/controller/TeamFeeStatementController.java` が `FeeStatementResponse` を渡す。参照する期間・金額・通貨・発行者名が存在する。 |
| `pdf/form-submission` | `forms/service/FormPdfService.java` の `buildTemplateVars` が基本変数と `fieldLabel`・`value` の行 Map を供給し、参照名が対応する。 |
| `pdf/legal-filing-absentee-property-manager` | `succession/service/LegalFilingService.java` が申立書用変数 Map を供給し、参照名が対応する。 |
| `pdf/legal-filing-inheritance-liquidator` | 同サービスが申立書種別に応じたテンプレートと変数 Map を使い、参照名が対応する。 |
| `pdf/legal-filing-evidence-timeline` | 同サービスの時系列変数 Map と参照名が対応する。escalation がない場合の変数は未設定で、テンプレートに null 分岐があるが実評価は未検証。 |
| `pdf/legal-filing-art8-evidence-cover` | 同サービスの証拠表紙変数 Map と参照名が対応する。 |
| `pdf/property-work-history` | `property/service/PropertyWorkExportService.java` がマスク済みの工事情報と文書情報を Map として供給し、参照名が対応する。 |
| `pdf/property-work-history-list` | 同サービスが `PackageRow` record を供給し、行の参照名が対応する。金額表示は行ごとの `amountMasked` を使う。 |
| `pdf/proxy-monthly-summary` | `proxy/service/ProxyMonthlySummaryService.java` が年月・対象者・件数・機能別集計・生成日を Map で供給する。 |
| `pdf/resume-rirekisho` | `resume/service/ResumeExportService.java` が共通変数と学歴・職歴・資格の行 Map を構築し、参照名が対応する。 |
| `pdf/resume-shokumukeirekisho` | 同サービスが共通変数と経歴詳細・スキルの行 Map を構築し、参照名が対応する。 |
| `pdf/succession-covenant` | `common/pdf/PdfGeneratorService.java` が `SuccessionCovenantContext` から変数 Map を構築し、ハッシュ等を二段階で供給する。参照名が対応する。 |
| `pdf/tournament-bracket` | `tournament/controller/TournamentPdfController.java` は `rounds` に空リストを固定で渡す。テンプレートの `round.matches` 等は非空のモデルが供給されないため契約を照合できない。非空データの出力仕様とモデルは未確定。 |
| `pdf/tournament-entry-members` | `tournament/entry/TournamentEntryMemberService.java` が `EntryMemberResponse` の一覧を供給し、氏名・ポジション・背番号・備考の参照先が存在する。 |
| `repair-handover-pack` | `repairplan/service/BoardHandoverPackService.java` は通常時に `RepairPlanItem`、匿名化時に Map を供給し、両方に参照フィールドが存在する。`repairplan/entity/RepairPlanItem.java` では予定年・見積額は `nullable=false`。通常の永続データについて null 起因の不具合は確認していない。両分岐の実描画は未検証。 |

既存の `DisclosureExportServiceTest`、`FormPdfServiceTest`、`CirculationExportServiceTest`、`PropertyWorkExportServiceTest`、`LegalFilingServiceTest` は PDF 生成器をモックするため、テンプレートの実評価や PDF のテキスト抽出を検証しない。認可テストや PDF ヘッダの確認も、非空データの各項目が出力されることを証明しない。

## 先行する試験

1. 大会順位表は実DTOに日本語のチーム名と区別できる成績を入れ、実描画したPDFから順位・チーム名・試合数・勝敗分・勝ち点を抽出する。空一覧も確認する。
2. 施設予約は既存DTOで施設名・日付・時間・目的・備品がPDFに出ることを確認する。備品なしと任意項目が空の場合も扱う。予約者名は既存の表示契約を確認してから試験条件に含める。
3. 既存の [招待QRの契約試験](../../backend/src/test/java/com/mannschaft/app/role/InviteQrPdfTemplateContractTest.java) と [領収書の契約試験](../../backend/src/test/java/com/mannschaft/app/receipt/ReceiptPdfTemplateContractTest.java) を参照し、Thymeleafと実PDF生成を通してPDFBoxで本文を照合する。
4. テストには実際のコントローラーが生成器に渡す変数を使う。テンプレートの都合に合わせた試験専用の変数を用意すると、呼び出し元との不一致を検出できない。
