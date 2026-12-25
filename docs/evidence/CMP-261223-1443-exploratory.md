# CMP-261223-1443 探索（番人が退行を捕まえるか）

## 目的

今回足した `docker-image` ジョブ（`.github/workflows/backend-ci.yml`）が、今回直した3つの欠陥の再発を本当に検出するかを確かめる。
決めた手順をなぞる実機検証とは別に、わざと壊したときにどこで・どう失敗するかを観察した。

## 方法

使い捨ての draft PR https://github.com/Mannschaft2026/mannschaft/pull/6292 （マージせずに閉じた）で、main（#6271 マージ後）に退行を1つずつ入れて CI にかけた。
それぞれの差分は main との1行だけ。

## 結果

| 退行 | 入れた変更 | 赤になった手順 | エラー | run |
|---|---|---|---|---|
| 1 | `backend/Dockerfile` から `COPY build-logic/` を外す | 「Dockerfile（マルチステージ）をビルド」 | `Included build '/workspace/build-logic' does not exist.` | https://github.com/Mannschaft2026/mannschaft/actions/runs/51585978339/job/159441610538 |
| 2 | `backend/Dockerfile` から `COPY lombok.config` を外す | 「lombok.config の効き目を検査」（イメージ2種のビルドは成功） | `コンストラクタ引数に @Qualifier が無い。lombok.config がイメージのビルドに含まれていない` | https://github.com/Mannschaft2026/mannschaft/actions/runs/51586918673/job/159444798451 |
| 3 | `backend/.dockerignore` の `!build/libs/` に行内コメントを戻す | 「Dockerfile.deploy（runtime-only）をビルド」 | `"/build/libs/app-0.0.1-SNAPSHOT.jar": not found` | https://github.com/Mannschaft2026/mannschaft/actions/runs/51589096778/job/159451901672 |

- 3通りとも、期待した手順で `Backend Docker image build` が赤になり、後続の手順は skip された。
- 退行1・2では、必須チェック `Compile & Test` も `docker-image=failure` を理由に赤になった（例: https://github.com/Mannschaft2026/mannschaft/actions/runs/51585978339/job/159442706767 のログ `[NG] ... docker-image=failure ...`）。

## 気づいたこと

- 退行2は、ビルドだけを見ていると緑のまま見逃す種類の欠陥。`javap` による検査が無ければ検出できなかった。
- 探索と並行したコードレビューで、BuildKit の GHA キャッシュがほぼ再利用されないまま毎回書き出される問題と、起動検証が prod プロファイルを対象にしていない点が見つかった。前者は #6296 でキャッシュを外し、後者は #6296 で検証の範囲をコメントに明記した（prod での起動は未検証のまま）。
