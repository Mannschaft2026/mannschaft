# CMP-261028-1554 公開診断ゲートの検分

## 回帰と互換性

旧 Backend CI `d6eb3f2f0ea1884df86d43b93c801399c52374ac` から集約ステップの Bash を抽出し、detect、8シャード、タイムゾーン、ArchUnit、同居検査の成功を与えた。公開診断にアクセスせず exit 0 になった。公開診断の検証を要求する追加の静的試験を旧workflowに対して実行すると、必須のステップと権限がなく失敗した。

修正側の `test_rejects_no_inventory_or_one_selected_artifact_missing` は、同じ成功ジョブ条件に相当する検体で公開診断の全件欠損と1件欠損をそれぞれ拒否した。加えて空・切断・CRC違反、必須ファイルやTest終端の欠損、異なるrun/head/attemptとシャード重複、API・upload/取得異常を個別に検証した。

集約Bashはdocs-onlyで exit 0。detect失敗・出力欠落、shard失敗・取消、同居検査の出力欠落はいずれも exit 1。検証器は正当なキャッシュ結果を受け付ける。先行の公開診断単体試験65件と統合側の既存・追加試験46件が成功した。統合差分はworkflow・試験・計画書の3ファイルで、既存のGradle設定・診断producer・夜間の重み再生成は同じ。

## 独立検分

集約ゲートは `actions: read` と `contents: read`。バックエンド変更があり直前の既存判定が成功した場合に限り、先行PRの採用済み完全SHAから検証器を取得して実行する。採用コミットの4ファイルについて、先行PRの検分済みHEADとblob IDを照合した。ジョブの checkout はその4ファイルに限定し資格情報の永続化を無効にした。通常のAPI認証情報はGitHub APIのスコープ内に限り、署名付きストレージGETには渡さない。API・ZIPの読み取り上限、最大取得時間、ログ出力を独立に確認した。

失敗ジョブだけの再試行で、引き継いだ成功ジョブを元のpublisher stepと照合する経路はfixtureで検証した。過去のマージキュー実行2本（46432090777、46561149364）から採取した公開診断16件はオフラインの契約検証に通過した。実行世代や欠損の負例はテスト用に構成し、GitHub上の公開診断の削除や改変はしていない。

先行PR #5053 の [Backend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/46644806708) でも同じ検証器を使い、実際の公開診断のジョブ・upload記録・ID・サイズ・SHA-256・ZIPの契約を照合した。8件すべてがfresh。入力のコピーから1件だけ除いた再確認では拒否した。この確認には GitHub connector で取得したデータを使用した。

#5079 の初回CIでは、変更対象外の通知連携テストがロック待ちの確認でタイムアウトし、集約は失敗した。同HEADの失敗ジョブのみを再実行すると8シャードが成功した。検証器はGitHub APIに接続する前に新形式の認証情報を拒否し、集約は失敗した。GitHubの新形式を正規のBearer値として受け付ける回帰試験は旧実装で失敗し、#5088 の修正後に成功した。修正後の単体試験67件が成功した。 [初回失敗](https://github.com/Mannschaft2026/mannschaft/actions/runs/46711609267/job/142874072470) · [認証書式の失敗](https://github.com/Mannschaft2026/mannschaft/actions/runs/46711609267/job/142997940090) · [GitHub公式告知](https://github.blog/changelog/2026-10-02-stateless-github-app-installation-tokens-rolled-out/)

#5079 の実際の再試行からGitHub APIのジョブ一覧、upload記録15件、公開ZIP8件を取得し、修正済み検証器の照合処理をオフラインで実行した。対象8件すべてが合格し、前回から引き継いだ7件を試行1の元ジョブに、再実行した1件を試行2のジョブに対応付けた。 [再試行](https://github.com/Mannschaft2026/mannschaft/actions/runs/46711609267/attempts/2)

## 実Actions

実装PR [#5079](https://github.com/Mannschaft2026/mannschaft/pull/5079) の最終HEADは `3ffa6fc60e017908a9493e2d1e526d73c1f9ce05`。先行検証器の固定SHAは `bf3d3a797017a8cc8ef67253e56d6f75768c5b99`。

- PRの集約ゲートは公開診断検証ステップを成功で終えた。監査ログのrun・head・試行を照合し、シャード0〜7の公開診断8件を確認した（fresh 8 件）。 [PR CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/46774214111/job/143137939603)
- マージキューの集約ゲートも公開診断検証ステップを成功で終えた。合成SHAは `d5a2bca06a72f19d710fe285a44db2b65d643356`。監査ログのrun・head・試行を照合し、シャード0〜7の公開診断8件を確認した（fresh 8 件）。 [マージキューCI](https://github.com/Mannschaft2026/mannschaft/actions/runs/46786766635/job/143178783643)
- `d5a2bca06a72f19d710fe285a44db2b65d643356` の main への到達と実装PR変更3ファイルの一致、Issue #4200 のクローズを確認した。 [Issue #4200](https://github.com/Mannschaft2026/mannschaft/issues/4200)
