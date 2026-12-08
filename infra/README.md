# infra/ — インフラ管理の見取り図

## 三行憲法

1. **ローカル開発** = リポジトリルートの `docker-compose.yml`（MySQL / Valkey / Grafana）
2. **本番インフラ（AWS + Cloudflare）** = `infra/terraform/`（このディレクトリ配下・CI で plan/apply）
3. **アプリのデプロイ** = 既存の deploy workflow（`.github/workflows/backend-deploy.yml` 等）— Terraform はインフラだけを持ち、アプリのイメージ更新は持たない

> `infra/grafana/` はローカル監視用の既存資産。Terraform とは無関係（触らない）。

## ディレクトリ構成

```
infra/terraform/
├── bootstrap/          # 土台層（state バケット / 予算 / GitHub OIDC + IAM ロール3種）
│   └── README.md       # ★マスターが最初に読む実行手順書
├── envs/prod/          # 本番環境ルート（module 結線の司令塔・CI の実行対象）
└── modules/
    ├── network/        # VPC / サブネット / SG（app_sg はアウトバウンドのみ）
    ├── data/           # RDS MySQL 8.0 / ElastiCache Valkey
    ├── app/            # ECR / ECS Fargate (Spring Boot + cloudflared サイドカー)
    └── edge/           # Cloudflare DNS / Pages (Nuxt) / R2 / Tunnel
```

> **2026-07-10 コスト削減**: 入口を ALB → Cloudflare Tunnel へ移行（ALB/ACM 撤去で固定費 約$20/月減）、
> ECS を Graviton(ARM64) 化（約2割減）、Container Insights 無効化＋CloudWatch Logs 保持 90→30 日（数ドル/月減）。
> 詳細は各 module のコメントおよび `docs/operations/PRODUCTION_SETUP.md` を参照。

## プロバイダのバージョン

| プロバイダ | 制約 | lock の解決版（2026-12-06） | 使う層 |
|---|---|---|---|
| `hashicorp/aws` | `~> 6.0` | 6.75.0 | bootstrap / envs/prod（network・data・app） |
| `cloudflare/cloudflare` | `~> 5.0` | 5.30.0 | envs/prod（edge） |
| `hashicorp/random` | `~> 3.0` | 3.9.1 | envs/prod（edge の Tunnel シークレット） |

- Terraform 本体は 1.10 以上（CI は 1.15.6）。`.terraform.lock.hcl` は linux_amd64 / windows_amd64 / darwin_amd64 / darwin_arm64 のハッシュを持つ（更新時は `terraform providers lock -platform=...` で4つとも入れる）
- 2026-12 に aws 5.x → 6.x、cloudflare 4.x → 5.x へメジャー更新した。cloudflare v5 で edge module の書き方が変わっている（`cloudflare_record` → `cloudflare_dns_record`、Tunnel の `secret` → `tunnel_secret`、`cname`・`tunnel_token` 属性の廃止〔CNAME は ID から組み立て、run トークンは data source `cloudflare_zero_trust_tunnel_cloudflared_token` で取得〕、ブロック記法 → `= { ... }` の属性記法）。aws v6 では `data.aws_region` の `name` → `region`
- 公式アップグレードガイド: aws v6（https://registry.terraform.io/providers/hashicorp/aws/latest/docs/guides/version-6-upgrade）、cloudflare v5（https://registry.terraform.io/providers/cloudflare/cloudflare/latest/docs/guides/version-5-upgrade）

## 進軍順序（導入ロードマップ）

| # | 作戦 | 内容 | 状態 |
|---|---|---|---|
| 1 | **bootstrap** | マスターの手元で 1 回 apply（`bootstrap/README.md` の手順）| 手順書あり |
| 2 | **CI 有効化** | bootstrap output を GitHub variables/secrets に設定 → `INFRA_CI_ENABLED=true` | 手順書あり |
| 3 | **network** | VPC・サブネット・SG（module 実装 → PR plan → マージ apply）| 実装済み |
| 4 | **data** | RDS + Valkey | 実装済み |
| 5 | **app** | ECR + ECS Fargate（Spring Boot + cloudflared サイドカー）| 実装済み |
| 6 | **edge** | Cloudflare DNS / Pages / R2 / Tunnel・同一オリジン入口の完成 | 実装済み |

module は 3→6 の順に依存する（network の出力を data/app が使う）。
入口は edge の Cloudflare Tunnel が担い、app（ECS）とは Secrets Manager の箱（トークン手動投入）で疎結合。
契約（各 module の variables/outputs）は `envs/prod/main.tf` で確定済み。実装時に勝手に変えないこと。

## CI の仕組み

| workflow | トリガー | 何をするか |
|---|---|---|
| `.github/workflows/infra-plan.yml` | `infra/terraform/**` を触る PR | fmt / validate / plan → 結果を PR コメント |
| `.github/workflows/infra-apply.yml` | main への push（同 paths） | plan → apply -auto-approve（直列実行） |

- どちらも **`INFRA_CI_ENABLED=true` が設定されるまでスキップ**（bootstrap 前に誤作動しない）
- AWS 認証は GitHub OIDC（長期キーなし）。PR は読み取り専用ロール、main は apply ロール

## 必要な GitHub secrets / variables 一覧

| 名前 | 種別 | 値の出どころ |
|---|---|---|
| `CLOUDFLARE_API_TOKEN` | secret | Cloudflare ダッシュボード → API Tokens で作成 |
| `INFRA_CI_ENABLED` | variable | bootstrap 完了後に `true`（最後に設定する） |
| `INFRA_TF_PLAN_ROLE_ARN` | variable | bootstrap output `tf_plan_role_arn` |
| `INFRA_TF_APPLY_ROLE_ARN` | variable | bootstrap output `tf_apply_role_arn` |
| `INFRA_DOMAIN_NAME` | variable | 本番ドメイン名（例: mannschaft.example.com） |
| `INFRA_CLOUDFLARE_ACCOUNT_ID` | variable | Cloudflare アカウント ID |
| `INFRA_CLOUDFLARE_ZONE_ID` | variable | 対象ドメインのゾーン ID |

設定コマンド例は `infra/terraform/bootstrap/README.md` §5 を参照。

## 秘密の置き場所（コードに秘密を書かない原則）

| 秘密 | 置き場所 |
|---|---|
| Cloudflare API トークン | GitHub secret / ローカル環境変数 `CLOUDFLARE_API_TOKEN` |
| DB マスターパスワード | AWS Secrets Manager（RDS の自動管理。Terraform state にも平文を残さない） |
| アプリ秘密（JWT 鍵 / Stripe 鍵 等） | **AWS Secrets Manager**（app module が箱だけ作成。値は手動投入。ECS タスク定義の secrets で参照） |
| Cloudflare Tunnel シークレット | Terraform state（edge module の `random_id` 自動生成。人手管理不要） |
| cloudflared run トークン | **AWS Secrets Manager**（`<prefix>/cloudflared-tunnel-token` の箱は Terraform 作成。値は apply 後に `terraform output -raw cloudflared_tunnel_token` を手動投入。ECS の cloudflared サイドカーが `TUNNEL_TOKEN` で参照） |
| AWS 認証（CI） | なし（GitHub OIDC の短期クレデンシャル） |

> 注意: 旧ドキュメントに「SSM Parameter Store」とあったが、実装は **Secrets Manager** を使用。
> app module に `aws_secretsmanager_secret` リソースが 4 箱（jwt-secret / stripe / internal-tokens / app-keys）あり、
> 値の投入手順は `infra/terraform/bootstrap/README.md` §7 を参照。

詳細は `infra/terraform/envs/prod/variables.tf` 先頭の一覧表を参照。
