# 最新 main 取り込み後の隔離実行

| 項目 | 実測 |
|---|---|
| 照合時刻 | 2026-11-30 22:22:52 JST |
| BE／FE 固定 SHA | `104cc5fd779335ef6e3bad312947adadb1027e6c` |
| BE tree SHA | `8f67c9ed96a238e44120f8a0ee0bb6baccaa76b0` |
| 起動 Jar の SHA-256 | `55d4ba0e3f6c3a765dd0bacf5de0a707fd76ec59e96572334c90833290336268` |
| 実行識別子 | `cmp1626-feda370c` |
| backend | PID 109817、開始 tick 2310222、TCP 18083、同一検証コピーの `backend` |
| frontend | PID 108740、開始 tick 2287969、TCP 3000、同一検証コピーの `frontend` |
| Health | UP |
| 専用 MySQL | 8.0.46、UTC `+00:00`、専用スキーマの接続 7件 |
| 専用 Valkey | Java の確立済み TCP 接続を確認 |
