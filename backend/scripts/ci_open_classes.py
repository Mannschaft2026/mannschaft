"""class-progress.log から終わっていないテストクラスを要約して標準出力に出す（CMP-261014-1428）。

run-ci-tests-with-observability.sh の --finalize から呼ぶ。ログは読むだけで、ファイルは作らない。
出すのは固定の語彙・数値と、許可文字だけでできたクラス名に限る（workflow command の注入を防ぐ）。
"""
import re
import sys
from datetime import datetime
from pathlib import Path

# GitHub runner は issue の本文を 4,096 文字で切り詰める。
MAX_BODY = 4096
MAX_NAMES = 20
EVENT = re.compile(
    r"([0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2})(?:\.([0-9]{1,9}))?Z"
    r" \[ci-class-(start|end)\] task=(:\S+) class=(\S+)"
    r"( elapsedMs=\d+ result=(?:SUCCESS|FAILURE|SKIPPED))?"
)
# 照合には使わない。表示してよい名前だけを判定する。
DISPLAYABLE = re.compile(r"[A-Za-z0-9_.$:-]+")


def real_datetime(text):
    """桁が合うだけの実在しない日時（01:99:99 など）は、壊れた行として扱う。"""
    try:
        # fromisoformat は版によって 24:00:00 を受け付けるので使わない。
        datetime.strptime(text, "%Y-%m-%dT%H:%M:%S")
    except ValueError:
        return False
    return True


def scan(lines):
    """(開始件数, {(task, class): 開始順のキー}, 不整合の件数) を返す。"""
    observed = inconsistent = 0
    active = {}
    for index, line in enumerate(lines):
        match = EVENT.fullmatch(line)
        # 開始行は結果欄を持たず、終了行は必ず持つ。どちらでもない行は集合を変えない。
        if match is None or (match[3] == "end") != (match[6] is not None) or not real_datetime(match[1]):
            inconsistent += 1
            continue
        key = (match[4], match[5])
        if match[3] == "start":
            observed += 1
            if key in active:
                inconsistent += 1
            else:
                active[key] = (match[1], (match[2] or "").ljust(9, "0"), index)
        elif active.pop(key, None) is None:
            inconsistent += 1
    return observed, active, inconsistent


def warning_body(names, total):
    """開始の古い順の表示名を、件数と本文長の上限に収まるだけ並べる。"""
    for shown in range(min(len(names), MAX_NAMES), -1, -1):
        parts = [f"open={total}", *names[:shown]]
        if total > shown:
            parts.append(f"他 {total - shown} 件")
        body = ", ".join(parts)
        if len(body) <= MAX_BODY:
            break
    return body


def summarize(path):
    try:
        data = path.read_bytes()
    except FileNotFoundError:
        data = b""
    lines = data.decode("utf-8", errors="replace").split("\n")
    # 改行で終わらない末尾は書きかけなので、どの行とも照合させない。
    tail = lines.pop()
    observed, active, inconsistent = scan(lines)
    inconsistent += bool(tail)

    ordered = sorted(active, key=active.get)
    names = [f"{task} {name}" for task, name in ordered
             if DISPLAYABLE.fullmatch(task) and DISPLAYABLE.fullmatch(name)]
    output = []
    if active:
        output.append(f"::warning title=ci-open-classes::{warning_body(names, len(active))}")
    output.append(f"[ci-open-classes] observed={observed} open={len(active)} "
                  f"hidden={len(active) - len(names)} inconsistent={inconsistent}")
    return "".join(line + "\n" for line in output)


def main(argv):
    try:
        text = summarize(Path(argv[1]) / "class-progress.log")
    except Exception:
        # 例外の内容には入力やパスが混ざりうるので出さない。
        text = "[ci-open-classes] error=1\n"
    # locale に依存せず UTF-8 で出す。
    sys.stdout.buffer.write(text.encode("utf-8"))


if __name__ == "__main__":
    main(sys.argv)
