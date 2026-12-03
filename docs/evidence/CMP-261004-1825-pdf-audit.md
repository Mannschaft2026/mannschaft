# CMP-261004-1825 PDFテンプレートの契約調査

調査対象は main `7d6f90fd` のThymeleaf PDFテンプレート30ファイル。PDF生成呼び出しが渡す変数の型とテンプレートの参照を静的に照合した。この段階では実PDFを生成していない。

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
- 残る17件は呼び出しや既存試験を追加照合する。回覧、情報開示、費用明細、フォーム回答、法務書類4件、物件工事履歴2件、代理月次集計、履歴書・職務経歴書、大会組合せ・エントリー、承継契約、修繕引継ぎ資料が対象。情報開示は動的にパスを指定するため、運用で使うテンプレートも確認する。

## 先行する試験

1. 大会順位表は実DTOに日本語のチーム名と区別できる成績を入れ、実描画したPDFから順位・チーム名・試合数・勝敗分・勝ち点を抽出する。空一覧も確認する。
2. 施設予約は既存DTOで施設名・日付・時間・目的・備品がPDFに出ることを確認する。備品なしと任意項目が空の場合も扱う。予約者名は既存の表示契約を確認してから試験条件に含める。
3. 既存の [招待QRの契約試験](../../backend/src/test/java/com/mannschaft/app/role/InviteQrPdfTemplateContractTest.java) と [領収書の契約試験](../../backend/src/test/java/com/mannschaft/app/receipt/ReceiptPdfTemplateContractTest.java) を参照し、Thymeleafと実PDF生成を通してPDFBoxで本文を照合する。
4. テストには実際のコントローラーが生成器に渡す変数を使う。テンプレートの都合に合わせた試験専用の変数を用意すると、呼び出し元との不一致を検出できない。
