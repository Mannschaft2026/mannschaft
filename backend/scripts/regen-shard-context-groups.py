#!/usr/bin/env python3
"""shard-context-groups.properties を再生成する（CMP-261108-1103）。

shard の割り当て（build-logic の ShardAssignment.assignShards）が「同じ Spring テストコンテキスト構成のクラスを
同じ shard に寄せる」ために使う対応表を、nightly full の CI ログの [ci-ctx] 行から作る。

  - class.<FQCN>=<key>   トップレベルクラス → コンテキスト構成キー（ContextGroupClassOrderer と同じ 12 桁）。
                         複数のキーを持つクラス（ネストごとに構成が違う等）は載せない（単独で割り当てる）。
  - load.<FQCN>=<秒>     そのクラスの実行中に観測したコンテキスト読み込み（load / reload）の合計秒。
                         重み表の値（クラスの実時間）にはこの読み込みが含まれているため、割り当て側は
                         重み − load を「読み込みを除いた正味」とし、読み込みはグループごとに cost で 1 回だけ数える。
  - cost.<key>=<秒>      その構成の読み込み 1 回あたりの所要（観測値の中央値）。

重み表（shard-weights.properties）と同じ run・同じ attempt から作ること。既定では重み表のヘッダーの
`# run=<ID> head=<SHA> attempt=<N>` 行をそのまま使い、その attempt のジョブだけを読む（重みと読み込み時間を
同じ計測から差し引くため。別 run・別 attempt の値を混ぜると正味が狂う）。来歴として同じ形の行を対応表にも書き、
WeightsAndGroupsSameRunTest が run・head・attempt の一致を照合する。
複数 run のときは、クラスごとに「観測できた run」だけで load を平均する（重み表と同じ方針）。

データは各 shard ジョブのログ（GitHub Actions の job logs API）から読む。runtime artifact の zip を
読めない環境（artifact の保存先ホストへ出られないプロキシ越し等）でも再生成できるようにするため。

使い方（backend/ で）:
  GITHUB_REPOSITORY=Mannschaft2026/mannschaft python3 scripts/regen-shard-context-groups.py [--runs RUN_ID[,RUN_ID...]] [--logs-dir DIR]
    --runs     省略時は重み表のヘッダーの run=/head=/attempt= を使う。指定時は各 run の最新 attempt を使う
    --weights  来歴を読む重み表（既定 src/test/resources/shard-weights.properties。regen-shard-weights.sh が
               置換前の新しい重み表を渡す）
    --logs-dir 取得済みのログ（<任意名>.log、1 ファイル = 1 shard ジョブ）から作る（テスト・オフライン用）。
               このときは run の検証（ジョブ名・成否）をしない
全 run の検証が通ってから 1 回だけ原子的に置換する。途中で失敗したら既存の表は変わらない。
"""
import argparse
import collections
import json
import os
import re
import statistics
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
WEIGHTS = ROOT / 'src/test/resources/shard-weights.properties'
OUT = ROOT / 'src/test/resources/shard-context-groups.properties'

# 例: 2026-12-08T06:11:48.53Z [ci-ctx] jvm=2915 seq=1 class=com.x.FooIT key=7b148c5b2713 event=load loadMs=119376 cacheSize=1
CTX = re.compile(r'\[ci-ctx\] jvm=(\d+) seq=\d+ class=(\S+) key=([0-9a-f]{12}) event=(load|reload|hit|error) loadMs=(\d+)')
SHARD_JOB = re.compile(r'Full test \(shard (\d+)\)')
SHARD_STEP = re.compile(r'Run tests \(shard (\d+) / (\d+)\b')


def gh_json(path):
    out = subprocess.run(['gh', 'api', '--paginate', path], check=True, capture_output=True, text=True).stdout
    # --paginate は JSON を連結して返すことがあるため、jobs 配列だけを順に読み出す
    jobs = []
    decoder = json.JSONDecoder()
    idx = 0
    while idx < len(out):
        while idx < len(out) and out[idx].isspace():
            idx += 1
        if idx >= len(out):
            break
        obj, idx = decoder.raw_decode(out, idx)
        jobs.extend(obj.get('jobs', []))
    return jobs


# 数値の直後は空白か行末だけを許す（`attempt=1.5` などを attempt=1 と読まない）。run・attempt は正の整数
PROVENANCE = re.compile(r'^# run=([1-9]\d*) head=([0-9a-f]{40}) attempt=([1-9]\d*)(?=\s|$)')


def provenance_from_header(path):
    """表のヘッダーの `# run=<ID> head=<SHA> attempt=<N>` 行を (run, head, attempt) の一覧で返す。
    `# run=` で始まるのに来歴の形に合わない行（attempt 欠落・head 不正など）は読み飛ばさず拒否する
    （黙って除くと、重み表の平均に入った run が対応表から欠けても照合が通ってしまう）。"""
    runs = []
    for line in Path(path).read_text(encoding='utf-8').splitlines():
        if not line.startswith('#'):
            break
        if not line.startswith('# run='):
            continue
        m = PROVENANCE.match(line)
        if m is None:
            raise SystemExit(f'{path} の来歴行が不正（run=<ID> head=<40桁SHA> attempt=<N> が必要）: {line}')
        runs.append((m.group(1), m.group(2), int(m.group(3))))
    if len(set(r[0] for r in runs)) != len(runs):
        raise SystemExit(f'{path} の来歴に同じ run が重複している')
    return runs


def runs_from_weights_header(weights):
    runs = provenance_from_header(weights)
    if not runs:
        raise SystemExit(f'重み表のヘッダーに run=/head=/attempt= の行が無い: {weights}')
    return runs


def run_provenance(repo, run_id):
    """--runs 指定時: run の最新 attempt と head を API から取る。"""
    out = subprocess.run(['gh', 'api', f'repos/{repo}/actions/runs/{run_id}'], check=True, capture_output=True, text=True).stdout
    run = json.loads(out)
    if run.get('status') != 'completed' or run.get('conclusion') != 'success':
        raise SystemExit(f'run {run_id} が成功で完了していない')
    return (str(run_id), run['head_sha'], int(run['run_attempt']))


def fetch_run_logs(repo, run_id, head, attempt):
    """run の指定 attempt の Full test (shard N) ジョブのログを全部返す。
    shard が欠けている・成功していない・別 attempt / 別 head のジョブが混じっていれば拒否する。"""
    jobs = gh_json(f'repos/{repo}/actions/runs/{run_id}/attempts/{attempt}/jobs?per_page=100')
    shards = {}
    totals = set()
    for job in jobs:
        m = SHARD_JOB.fullmatch(job['name'])
        if m is None:
            continue
        if job.get('run_attempt') != attempt or job.get('head_sha') != head:
            raise SystemExit(f'run {run_id} の {job["name"]} が attempt {attempt} / head {head} のジョブでない')
        index = int(m.group(1))
        if index in shards:
            raise SystemExit(f'run {run_id} の shard {index} のジョブが重複している')
        # 期待 shard 数は step 名の「/ N」から取る（重み表の expected_shard_total と同じ）。attempt 指定の jobs API は
        # 部分再実行ではその attempt で走ったジョブだけを返すため、ジョブの数だけで揃ったと判定しない
        steps = [s for s in (SHARD_STEP.match(step.get('name', '')) for step in job.get('steps', []))
                 if s is not None and int(s.group(1)) == index]
        if len(steps) != 1:
            raise SystemExit(f'run {run_id} の shard {index} にテスト step（Run tests (shard {index} / N)）が無い・重複している')
        totals.add(int(steps[0].group(2)))
        if job.get('conclusion') != 'success':
            raise SystemExit(f'run {run_id} の {job["name"]} が success でない（{job.get("conclusion")}）')
        shards[index] = job['id']
    if not shards or len(totals) != 1 or sorted(shards) != list(range(next(iter(totals)))):
        raise SystemExit(f'run {run_id} attempt {attempt} の shard ジョブが揃っていない: jobs={sorted(shards)} '
                         f'step の総数={sorted(totals)}（部分再実行の attempt は使えない）')
    logs = []
    for index in sorted(shards):
        text = subprocess.run(['gh', 'api', f'repos/{repo}/actions/jobs/{shards[index]}/logs'],
                              check=True, capture_output=True, text=True, errors='replace').stdout
        if '[ci-ctx] ' not in text:
            raise SystemExit(f'run {run_id} shard {index} のログに [ci-ctx] 行が無い')
        logs.append(text)
    return logs


def parse_run(logs):
    """1 run 分のログから (class→keys, class→load 秒, key→load 秒の一覧) を返す。"""
    class_keys = collections.defaultdict(set)
    class_load = collections.Counter()
    key_loads = collections.defaultdict(list)
    for text in logs:
        for line in text.splitlines():
            m = CTX.search(line)
            if m is None:
                continue
            _jvm, cls, key, event, millis = m.groups()
            if event == 'error':
                continue
            top = cls.split('$')[0]
            class_keys[top].add(key)
            if event in ('load', 'reload'):
                seconds = int(millis) / 1000.0
                class_load[top] += seconds
                key_loads[key].append(seconds)
    if not class_keys:
        raise SystemExit('[ci-ctx] 行が 1 件も無い')
    return class_keys, class_load, key_loads


def build(parsed_runs):
    keys_union = collections.defaultdict(set)
    load_sum = collections.Counter()
    observed = collections.Counter()
    key_loads = collections.defaultdict(list)
    for class_keys, class_load, run_key_loads in parsed_runs:
        for top, keys in class_keys.items():
            keys_union[top] |= keys
            observed[top] += 1
            load_sum[top] += class_load.get(top, 0.0)
        for key, values in run_key_loads.items():
            key_loads[key].extend(values)
    class_key = {top: next(iter(keys)) for top, keys in keys_union.items() if len(keys) == 1}
    # load は対応表に載せる（構成キーが 1 つの）クラスだけ。割り当て側は load を重みから差し引き、構成の cost を
    # グループごとに 1 回足し戻す。複数キーのクラスは cost が足し戻されないので、load を載せると読み込み分だけ
    # 予測が過小になる（Codex 検分 2026-12-16 の指摘②）。単独割当のクラスは実測の重みをそのまま使う。
    load = {top: load_sum[top] / observed[top] for top in class_key if load_sum[top] > 0}
    cost = {key: statistics.median(values) for key, values in key_loads.items()}
    # 載せたキーには必ず cost がある（読み込みを 1 回も観測しなかったキーは hit だけ＝別クラスが先に読んだ。
    # 同じ run で必ずどこかで load されているが、念のため欠けたら拒否する）
    missing = sorted({k for k in class_key.values() if k not in cost})
    if missing:
        raise SystemExit(f'cost の無い構成キー: {missing[:5]}')
    return class_key, load, cost


def render(class_key, load, cost, provenance, multi_key, runs=()):
    lines = [
        '# CI shard context groups: Spring テストコンテキスト構成キーとクラスの対応（[ci-ctx] 実測、CMP-261108-1103）',
        f'# {provenance}',
    ]
    lines += [f'# run={run} head={head} attempt={attempt}' for run, head, attempt in runs]
    lines += [
        f'# classes={len(class_key)} keys={len(cost)} multi-key-classes(未掲載・単独割当)={multi_key}',
        '# class.<FQCN>=<構成キー> / load.<FQCN>=<そのクラスで観測した読み込み秒の合計> / cost.<構成キー>=<読み込み1回の中央値秒>',
        '# 再生成: cd backend && python3 scripts/regen-shard-context-groups.py（重み表と同じ run から作る）',
    ]
    lines += [f'class.{top}={class_key[top]}' for top in sorted(class_key)]
    lines += [f'load.{top}={load[top]:.3f}' for top in sorted(load)]
    lines += [f'cost.{key}={cost[key]:.3f}' for key in sorted(cost)]
    return '\n'.join(lines) + '\n'


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--runs')
    parser.add_argument('--logs-dir')
    parser.add_argument('--out', default=str(OUT))
    parser.add_argument('--weights', default=str(WEIGHTS))
    args = parser.parse_args()

    if args.logs_dir:
        files = sorted(Path(args.logs_dir).glob('*.log'))
        if not files:
            raise SystemExit(f'{args.logs_dir} に *.log が無い')
        parsed = [parse_run([f.read_text(encoding='utf-8', errors='replace') for f in files])]
        provenance = f'source=logs-dir files={len(files)}'
        runs = []
    else:
        repo = os.environ.get('GITHUB_REPOSITORY')
        if not repo:
            raise SystemExit('GITHUB_REPOSITORY（owner/repo）を指定すること')
        if args.runs:
            ids = args.runs.split(',')
            if not all(i.isdecimal() for i in ids) or len(set(ids)) != len(ids):
                raise SystemExit(f'--runs は重複の無い数値の run ID が必要: {args.runs}')
        runs = ([run_provenance(repo, run) for run in args.runs.split(',')] if args.runs
                else runs_from_weights_header(args.weights))
        parsed = [parse_run(fetch_run_logs(repo, run, head, attempt)) for run, head, attempt in runs]
        provenance = (f'runs={",".join(run for run, _, _ in runs)} '
                      'workflow=.github/workflows/backend-nightly-full.yml（重み表と同じ run・attempt）')

    class_key, load, cost = build(parsed)
    observed_classes = set().union(*[set(p[0]) for p in parsed])
    multi_key = sum(1 for top in observed_classes if top not in class_key)
    content = render(class_key, load, cost, provenance, multi_key, runs)
    out = Path(args.out)
    with tempfile.NamedTemporaryFile('w', encoding='utf-8', dir=out.parent, delete=False) as tmp:
        tmp.write(content)
    os.replace(tmp.name, out)
    print(f'書き出した: {out}（classes={len(class_key)} keys={len(cost)} load={len(load)}）')


if __name__ == '__main__':
    sys.exit(main())
