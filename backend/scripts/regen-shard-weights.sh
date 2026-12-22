#!/usr/bin/env bash
# 同一run/attemptの全N（run の job/step 名から導出。6 または 8）fresh runtimeから通常:testのクラス実時間を再生成する。
# 使い方: regen-shard-weights.sh [RUN_ID[,RUN_ID...]] [nightly-full]
#   RUN_ID をカンマ区切りで複数渡すと、クラスごとの「観測できた run」だけで平均する（未観測を 0 秒で薄めない）。
#   全 run を検証し終えてから 1 回だけ原子的に置換する（途中で 1 本でも失敗したら既存の重み表は不変）。
# backend-ciはfull profileの証明不足として拒否し、既定は最新成功nightly。
# runtime artifactは保持7日。XMLへのfallbackやfailed runのwarn続行はしない。
# 未観測/削除/arch/perf/skipと現在sourceとの差は別manifestで検分する。
# historical runと現在HEADの一致は要求しない。割当と4profile guardは既存のまま。
set -euo pipefail
# GITHUB_REPOSITORY（owner/repo）があれば優先する。gh repo view は GraphQL を使うため、GraphQL を通せない環境（プロキシ越し等）で落ちる。
REPO="${GITHUB_REPOSITORY:-$(gh repo view --json nameWithOwner -q .nameWithOwner)}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT_FILE="${SCRIPT_DIR}/../src/test/resources/shard-weights.properties"
GROUPS_FILE="${SCRIPT_DIR}/../src/test/resources/shard-context-groups.properties"
# 重み表と対応表は同じ run・attempt の計測から作り、両方の生成が成功してから置換する（Codex 検分 2026-12-16 の指摘①）。
# 新しい重み表をいったん一時ファイルへ書き、それを来歴に対応表を一時ファイルへ作る。どちらかが失敗したら
# 一時ファイルを消して終わり、既存の両表は変わらない。
WEIGHTS_TMP="$(mktemp "${OUT_FILE}.XXXXXX.tmp")"
GROUPS_TMP="$(mktemp "${GROUPS_FILE}.XXXXXX.tmp")"
trap 'rm -f "$WEIGHTS_TMP" "$GROUPS_TMP"' EXIT
# シグナルで終わっても EXIT の後始末（一時ファイルの削除・下の置換途中の復元）を必ず通す
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP
python3 - "$REPO" "${1:-}" "${2:-nightly-full}" "$WEIGHTS_TMP" <<'PYEOF'
import collections
import datetime
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import re
import stat
import subprocess
import sys
import tempfile
import zipfile

WORKFLOWS = {'nightly-full': 'backend-nightly-full.yml', 'backend-ci': 'backend-ci.yml'}
ALLOWED = {'class-progress.log', 'task-state.log', 'result.json', 'command-exit-code',
           'started-at-epoch', 'case-intervals.log', 'mfa-intervals.log', 'mfa-resources.log', 'worker-resources.log',
           'context-progress.log', 'archunit-execution.json'}  # 補助観測は REQUIRED にせず重み計算にも使わない。
REQUIRED = {'class-progress.log', 'task-state.log', 'result.json', 'command-exit-code', 'started-at-epoch'}
AUXILIARY = {':archTest', ':archUnitTest', ':archUnitFreezeStoreIntegrityTest', ':archSelfTest'}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def safe_zip(meta, data):
    require(len(data) == meta['size_in_bytes'] <= 4 * 1024 * 1024, 'runtime zip size mismatch/limit')
    require(meta.get('digest') == 'sha256:' + hashlib.sha256(data).hexdigest(), 'runtime digest mismatch')
    files = {}
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        require(sum(v.file_size for v in archive.infolist()) <= 12 * 1024 * 1024, 'runtime expanded limit')
        for entry in archive.infolist():
            path = PurePosixPath(entry.filename)
            require(not path.is_absolute() and '..' not in path.parts and '\\' not in entry.filename
                    and ':' not in entry.filename and not stat.S_ISLNK(entry.external_attr >> 16), 'unsafe zip path/type')
            if entry.is_dir():
                continue
            require(path.name in ALLOWED and path.name not in files and entry.file_size <= 2 * 1024 * 1024,
                    'unknown/duplicate/oversized runtime member')
            files[path.name] = archive.read(entry)
    require(REQUIRED <= files.keys(), 'runtime files missing; XML fallback is unsupported')
    return files


def parse_shard(files):
    require(REQUIRED <= files.keys(), 'runtime files missing')
    result = json.loads(files['result.json'])
    require(result.get('completed') is True and result.get('cacheHit') is False, 'runtime not fresh/completed')
    for field in ['testStepExitCode', 'commandExitCode', 'shellExitCode']:
        require(type(result.get(field)) is int and result[field] == 0, 'runtime exit invalid: ' + field)
    require(result.get('testStepOutcome') == 'success' and files['command-exit-code'].strip() == b'0', 'step/marker invalid')
    require(type(result.get('startedAtEpoch')) is int and type(result.get('finishedAtEpoch')) is int
            and result['finishedAtEpoch'] >= result['startedAtEpoch'] == int(files['started-at-epoch']), 'runtime epoch invalid')
    terminal = [line for line in files['task-state.log'].decode('utf-8').splitlines() if ' task=:test ' in line]
    require(len(terminal) == 1 and all(flag in terminal[0] for flag in
            ['skipped=false', 'upToDate=false', 'noSource=false', 'failed=false']), 'normal test terminal invalid')
    starts, ends = {}, {}
    pattern = re.compile(r'^(\S+) \[ci-class-(start|end)\] task=(:\S+) class=(\S+)(?: elapsedMs=(\d+) result=(SUCCESS|FAILURE|SKIPPED))?$')
    for line in files['class-progress.log'].decode('utf-8').splitlines():
        match = pattern.fullmatch(line)
        require(match is not None, 'malformed class event')
        stamp, kind, task, name, millis, outcome = match.groups()
        if task != ':test':
            require(task in AUXILIARY, 'unknown runtime task: ' + task)
            continue
        instant = datetime.datetime.fromisoformat(stamp.replace('Z', '+00:00'))
        if kind == 'start':
            require(millis is None and name not in starts, 'duplicate/invalid class start')
            starts[name] = instant
        else:
            require(millis is not None and outcome == 'SUCCESS' and name not in ends, 'duplicate/failed/skipped class end')
            ends[name] = (instant, int(millis))
    require(starts and starts.keys() == ends.keys(), 'empty shard or unmatched class events')
    for name in starts:
        require(starts[name] <= ends[name][0], 'class event time reversed')
    # outerがある場合は子を加算せず、nested-onlyは独立した最外suiteだけを合算する。
    groups = collections.defaultdict(list)
    for name in ends:
        groups[name.split('$')[0]].append(name)
    return {top: sum(ends[name][1] for name in names if not any(
        name.startswith(other + '$') for other in names if other != name)) for top, names in groups.items()}


def expected_shard_total(jobs, kind):
    """run の job 名・step 名から期待 shard 数 N を決める（job 数・step の '/ N' が全て一致しなければ拒否）。"""
    require(kind == 'nightly-full', 'backend-ci full profile cannot be established; use nightly-full')
    prefix = 'Full test' if kind == 'nightly-full' else 'Test'
    job_pattern = re.compile(re.escape(prefix) + r' \(shard (\d+)\)')
    step_pattern = re.compile(r'Run tests \(shard (\d+) / (\d+)\b')
    indexes, totals = [], set()
    for job in jobs:
        match = job_pattern.fullmatch(job['name'])
        if match is None:
            continue
        index = int(match.group(1))
        require(index not in indexes, f'duplicate shard job: {index}')
        indexes.append(index)
        steps = [step_pattern.match(step['name']) for step in job['steps']]
        steps = [m for m in steps if m is not None and int(m.group(1)) == index]
        require(len(steps) == 1, f'shard total mismatch: shard {index} test step missing/duplicate')
        totals.add(int(steps[0].group(2)))
    require(indexes, 'shard total mismatch: no shard job')
    require(len(totals) == 1 and totals == {len(indexes)} and set(indexes) == set(range(len(indexes))),
            f'shard total mismatch: jobs={sorted(indexes)} step totals={sorted(totals)}')
    return len(indexes)


def build_weights(run, jobs, shards, kind):
    require(kind == 'nightly-full', 'backend-ci full profile cannot be established; use nightly-full')
    require(kind in WORKFLOWS and run.get('path', '').split('@')[0].split('/')[-1] == WORKFLOWS[kind], 'workflow mismatch')
    require(run['status'] == 'completed' and run['conclusion'] == 'success', 'completed successful run required')
    require(re.fullmatch(r'[0-9a-f]{40}', run['head_sha']) and type(run['run_attempt']) is int and run['run_attempt'] > 0,
            'run head/attempt invalid')
    total = expected_shard_total(jobs, kind)
    require(set(shards) == set(range(total)),
            f'shard index set mismatch: expected 0..{total - 1}, got {sorted(shards)}')
    prefix = 'Full test' if kind == 'nightly-full' else 'Test'
    weights = {}
    for n in range(total):
        selected = [j for j in jobs if j['name'] == f'{prefix} (shard {n})']
        require(len(selected) == 1 and selected[0]['status'] == 'completed' and selected[0]['conclusion'] == 'success', 'shard job invalid')
        require(selected[0]['run_id'] == run['id'] and selected[0]['run_attempt'] == run['run_attempt']
                and selected[0]['head_sha'] == run['head_sha'], 'shard job run/head/attempt mismatch')
        steps = [s for s in selected[0]['steps'] if s['name'].startswith(f'Run tests (shard {n} / {total}')]
        require(len(steps) == 1 and steps[0]['conclusion'] == 'success', 'shard test step invalid')
        meta, files = shards[n]
        expected = (rf'nightly-runtime-diag-shard-{n}-attempt-{run["run_attempt"]}' if kind == 'nightly-full' else
                    rf'backend-runtime-diag-pr-(?:manual|\d+)-shard-{n}-attempt-{run["run_attempt"]}')
        require(re.fullmatch(expected, meta['name']) and not meta['expired'], 'artifact shard/attempt/expiry invalid')
        require(meta['workflow_run']['id'] == run['id'] and meta['workflow_run']['head_sha'] == run['head_sha'], 'artifact run/head mismatch')
        current = parse_shard(files)
        require(not weights.keys() & current.keys(), 'cross-shard class/nested split duplicate')
        weights.update(current)
    require(any(".migration." in name and "Flyway" in name.rsplit(".", 1)[-1] for name in weights),
            "migration/Flyway runtime missing; incomplete input")
    return weights


def build_weights_multi(inputs, kind):
    """複数 run を検証し、クラスごとに「観測できた run」だけで平均する。戻り値は (平均ミリ秒, 観測 run 数)。"""
    require(inputs, 'at least one run required')
    ids = [run['id'] for run, _, _ in inputs]
    require(len(set(ids)) == len(ids), 'duplicate run id')
    sums, observed = collections.defaultdict(float), collections.Counter()
    for run, jobs, shards in inputs:
        try:
            current = build_weights(run, jobs, shards, kind)
        except (ValueError, KeyError) as error:
            raise ValueError(f'run {run.get("id")}: {error}') from error
        for name, millis in current.items():
            sums[name] += millis
            observed[name] += 1
    return {name: sums[name] / observed[name] for name in sums}, dict(observed)


def render(run, weights):
    migration = {k: v for k, v in weights.items() if '.migration.' in k and 'Flyway' in k.rsplit('.', 1)[-1]}
    header = (f'# CI shard weights: metric=class-suite-elapsed-ms (normal :test)\n'
              f'# run={run["id"]} head={run["head_sha"]} attempt={run["run_attempt"]} conclusion=success\n'
              f'# workflow={run["path"]} branch={run["head_branch"]} created={run["created_at"]}\n'
              '# 全 shard fresh runtime。outer suiteは子を二重加算せず、nested-onlyは独立最外suiteを合算。\n'
              '# XML testsuite.timeやMFA内部サービス計測値とは異なる。historical sourceの実測。\n'
              f'# classes={len(weights)} migration+Flyway={len(migration)} seconds={sum(migration.values()) / 1000:.3f}\n'
              '# 現在sourceの未計測/削除/arch/perf/skip分類と適用判断は別manifestで検分する。\n'
              '# backend/build.gradle.ktsの既存LPT/hashと4profile guardを維持する。\n'
              '# 再生成: backend/scripts/regen-shard-weights.sh [RUN_ID] [nightly-full|backend-ci]\n')
    return header + ''.join(f'{name}={weights[name] / 1000:.3f}\n' for name in sorted(weights))


def render_multi(runs, weights, observed):
    """複数 run の平均を重み表へ。来歴（全 run の id/head/attempt）と、観測 run が少ないクラスの分母を # 行で残す。"""
    migration = {k: v for k, v in weights.items() if '.migration.' in k and 'Flyway' in k.rsplit('.', 1)[-1]}
    lines = ['# CI shard weights: metric=class-suite-elapsed-ms (normal :test)',
             f'# runs={len(runs)} 各クラスは観測できた run だけで平均（未観測を 0 秒として分母に入れない）']
    for run in runs:
        lines.append(f'# run={run["id"]} head={run["head_sha"]} attempt={run["run_attempt"]} conclusion=success '
                     f'workflow={run["path"]} branch={run["head_branch"]} created={run["created_at"]}')
    lines += ['# 全 shard fresh runtime。outer suiteは子を二重加算せず、nested-onlyは独立最外suiteを合算。',
              '# XML testsuite.timeやMFA内部サービス計測値とは異なる。historical sourceの実測。',
              f'# classes={len(weights)} migration+Flyway={len(migration)} seconds={sum(migration.values()) / 1000:.3f}',
              '# 現在sourceの未計測/削除/arch/perf/skip分類と適用判断は別manifestで検分する。',
              '# 再生成: backend/scripts/regen-shard-weights.sh [RUN_ID[,RUN_ID...]] [nightly-full]']
    partial = sorted(name for name in weights if observed[name] < len(runs))
    for name in partial:
        lines.append(f'# {name} observed={observed[name]}/{len(runs)}')
    lines += [f'{name}={weights[name] / 1000:.3f}' for name in sorted(weights)]
    return '\n'.join(lines) + '\n'


def atomic_write(target, content):
    target = Path(target)
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=target.parent,
                                         prefix=target.name + '.', suffix='.tmp', delete=False) as stream:
            temporary = Path(stream.name)
            stream.write(content)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, target)
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def main(repo, run_ids, kind, target):
    require(kind in WORKFLOWS, 'source kind must be nightly-full or backend-ci')
    require(kind == 'nightly-full', 'backend-ci full profile cannot be established; use nightly-full')
    def gh(*args):
        result = subprocess.run(['gh', *args], stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=False)
        require(result.returncode == 0, 'GitHub read failed')
        return result.stdout
    def api(path):
        return json.loads(gh('api', f'repos/{repo}/{path}'))
    if not run_ids:
        candidates = json.loads(gh('run', 'list', '-R', repo, '--workflow', WORKFLOWS[kind], '--status', 'success',
                                   '--limit', '1', '--json', 'databaseId'))
        require(candidates, 'successful run not found')
        run_ids = str(candidates[0]['databaseId'])
    ids = run_ids.split(',')
    require(all(i.isdecimal() for i in ids), 'numeric run ID required')
    require(len(set(ids)) == len(ids), 'duplicate run ID')
    def fetch(run_id):
        run = api(f'actions/runs/{run_id}')
        require(run['status'] == 'completed' and run['conclusion'] == 'success', 'successful completed run required')
        jobs = api(f'actions/runs/{run_id}/attempts/{run["run_attempt"]}/jobs?per_page=100')['jobs']
        total = expected_shard_total(jobs, kind)
        require(total <= 64, 'shard total implausible')
        artifacts, page = [], 1
        while True:
            response = api(f'actions/runs/{run_id}/artifacts?per_page=100&page={page}')
            artifacts.extend(response['artifacts'])
            if len(artifacts) >= response['total_count']:
                break
            page += 1
        shards = {}
        pattern = re.compile(rf'nightly-runtime-diag-shard-(\d+)-attempt-{run["run_attempt"]}')
        for meta in artifacts:
            match = pattern.fullmatch(meta['name'])
            if match is None:
                continue
            n = int(match.group(1))
            require(n not in shards, f'shard {n} runtime duplicate; no XML fallback')
            require(not meta['expired'] and meta['size_in_bytes'] <= 4 * 1024 * 1024, 'artifact expired/oversized')
            data = gh('api', f'repos/{repo}/actions/artifacts/{meta["id"]}/zip')
            shards[n] = (meta, safe_zip(meta, data))
        return run, jobs, shards
    inputs = []
    for run_id in ids:
        try:
            inputs.append(fetch(run_id))
        except (ValueError, KeyError) as error:
            raise ValueError(f'run {run_id}: {error}') from error
    weights, observed = build_weights_multi(inputs, kind)
    atomic_write(target, render_multi([run for run, _, _ in inputs], weights, observed))
    summary = ' '.join(f'run={r["id"]}/attempt={r["run_attempt"]}' for r, _, _ in inputs)
    print(f'[OK] {summary} classes={len(weights)} metric=class-suite-elapsed-ms')


if __name__ == '__main__':
    try:
        main(*sys.argv[1:])
    except (ValueError, KeyError, OSError, zipfile.BadZipFile) as error:
        print('[ERROR] ' + str(error), file=sys.stderr)
        sys.exit(1)
PYEOF
# 新しい重み表と同じ run・attempt から Spring テストコンテキストの対応表も作る（CMP-261108-1103）。
# 割り当ては「重み − そのクラスで観測した読み込み秒」を使うため、両表は同じ run・attempt の計測でなければならない
# （scripts/test_regen_shard_context_groups.py の WeightsAndGroupsSameRunTest が CI で照合する）。
GITHUB_REPOSITORY="$REPO" python3 "${SCRIPT_DIR}/regen-shard-context-groups.py" --weights "$WEIGHTS_TMP" --out "$GROUPS_TMP"
# 両方そろったので置換する（同じディレクトリ内の mv は原子的。対応表を先に置き、重み表を後に置く）。
# 対応表を置いてから重み表を置くまでの間に失敗・中断（SIGINT/SIGTERM/SIGHUP を含む）したら、退避しておいた元の
# 対応表へ戻し、両表を古い世代のまま揃える。SWAP_STATE で置換の進み具合を持ち、後始末（trap）がそれを見て戻す。
GROUPS_BACKUP="$(mktemp "${GROUPS_FILE}.XXXXXX.bak")"
SWAP_STATE=prepared
restore_or_cleanup() {
  # 重み表の mv（同じディレクトリ内の rename）が済んでいれば一時ファイルはもう無い。その直後に中断されても
  # 両表とも新しい世代で揃っているので戻さない（SWAP_STATE=done の代入前のシグナルでも世代を揃えるため）。
  if [ "$SWAP_STATE" = groups-replaced ] && [ -e "$WEIGHTS_TMP" ]; then
    if [ "$HAD_GROUPS" = 1 ]; then mv -f "$GROUPS_BACKUP" "$GROUPS_FILE"; else rm -f "$GROUPS_FILE"; fi
    echo '[ERROR] 重み表を置換する前に終了したため、対応表を元に戻した（両表とも変更なし）' >&2
  fi
  rm -f "$WEIGHTS_TMP" "$GROUPS_TMP" "$GROUPS_BACKUP"
}
HAD_GROUPS=0
trap restore_or_cleanup EXIT
if [ -e "$GROUPS_FILE" ]; then HAD_GROUPS=1; cp -p "$GROUPS_FILE" "$GROUPS_BACKUP"; fi
SWAP_STATE=groups-replaced
mv -f "$GROUPS_TMP" "$GROUPS_FILE"
mv -f "$WEIGHTS_TMP" "$OUT_FILE"
SWAP_STATE=done
