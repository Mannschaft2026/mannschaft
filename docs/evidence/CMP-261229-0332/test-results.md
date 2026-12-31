# テストの red / green（CMP-261229-0332）

本書は実装セッションの実行記録を転記したもの。件数は実行時の値で、本書の作成時には流し直していない。

## red（`d29b2c796`、本体を直す前）

単体テスト 3 件が失敗した。

| 対象 | 失敗の内容 |
|---|---|
| `DigestGenerationServiceTest.AC1_生成_門が拒否_403で副作用なし` | generate が 403 でなく `DIGEST_008` |
| `DigestConfigServiceTest.AC2_作成更新_門が拒否_403で副作用なし` | PUT config が 403 でなく NPE |
| `DigestConfigServiceTest.AC3_削除_門が拒否_403で副作用なし` | DELETE config が 403 でなく `DIGEST_014` |

## green（`5c0cf9462`、2026-12-29、Linux コンテナで dockerd + Testcontainers）

| 対象 | 件数 | 失敗 | skip |
|---|---|---|---|
| `DigestScopeContractIT`（うち `RoleOnlyFormerAdminWrites` 14） | 53 | 0 | 0 |
| `ModuleExtendedScopeCoverageIT` | 1 | 0 | — |
| `PermissionExtendedScopeCoverageIT` | 2 | 0 | — |
| `DigestScopeContentAccessMatrixIT` | 26 | 0 | — |
| 単体（Digest / Gate） | 299 | 0 | — |
| `archUnitTest` | 40 | 0 | — |

PR head `5c0cf9462` の Backend — CI（PR Check）は run 52540741216 が success。
