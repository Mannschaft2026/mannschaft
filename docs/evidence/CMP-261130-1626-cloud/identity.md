# 隔離実行とソースの照合

| 項目 | 実測 |
|---|---|
| 照合時刻 UTC | `2026-11-30T08:55:55.244618+00:00` |
| 実行識別子 | `cmp1626-feda370c` |
| FE 固定 SHA | `76a28f2f8a544ed96316cd0d1e4ca716f13bff39` |
| BE ビルド元 SHA | `edbc71120f80d6cd9c3c284c95ac2a89ee28c89e` |
| 両 SHA で一致した BE tree | `49c9dd62c33bf4aa284a1282ed6299ca2c38e9df` |
| 起動 Jar の SHA-256 | `42a3c3d8934efa0ef4558adbaba2f727cf1b427f2f6866fac1221df67f2c2c04` |
| BE 起動実体 | PID 50348、開始 tick 665544、ポート 18083、検証コピー内 `backend` |
| FE 起動実体 | PID 56114、開始 tick 721806、ポート 3000、検証コピー内 `frontend` |
| Health | UP |
| 専用 MySQL 接続 | 8.0.46、UTC `+00:00`、関数作成許可を確認、接続 7 件 |
| 専用 Valkey 接続 | Java PID からの TCP 接続を確認 |
