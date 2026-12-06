# 機能ゲート登録後の隔離実行

| 項目 | 実測 |
|---|---|
| 照合時刻 | 2026-11-30 19:54:18 JST |
| 固定 FE ソース | `66cbe21454f42b150b4ef8d35a9953e9f484f61f` |
| BE ビルド元 | `edbc71120f80d6cd9c3c284c95ac2a89ee28c89e` |
| 両ソースの BE tree | `49c9dd62c33bf4aa284a1282ed6299ca2c38e9df` |
| 起動 Jar の SHA-256 | `42a3c3d8934efa0ef4558adbaba2f727cf1b427f2f6866fac1221df67f2c2c04` |
| 実行識別子 | `cmp1626-feda370c` |
| backend | PID 50348、開始 tick 665544、TCP 18083、検証コピー内 `backend` |
| frontend | PID 81319、開始 tick 1430071、TCP 3000、検証コピー内 `frontend` |
| Health | UP |
| 専用 MySQL | 8.0.46、UTC `+00:00`、専用スキーマの接続 7件 |
| 専用 Valkey | Java の確立済み TCP 接続を確認 |
