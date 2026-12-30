# 実行原本

`.txt` は今回実行した一時Playwright補助の原本であり、自動収集される恒久回帰テストではない。相対importは当時のリポジトリ内private配置を基準にする。資格manifest本体、JWT、raw HTTP、DB全量、他担当の資格は添付しない。

実行時は固定BE18083/FE13083、専用DB/container、引渡しguardを必須にした。fixture/cleanup側も専用DB名を照合し、cleanupはRoot終了通知guardを別に要求する。既定値で共有開発DBへ実行する用途は認めない。準備・試験・独立探索・後始末の担当所有を区別する。

`normal-ui.spec.ts.txt` は訂正後の最終原本。全ファイルを単一の最終runで実行したという意味ではない。本文のattempt別成功と停止履歴を参照する。探索住民へ具体的な操作順として渡したものでもない。
