#!/usr/bin/env node
/**
 * PreToolUse フック: 本陣（メイン作業ディレクトリ）での git 変更操作を拒否する（CMP-261202-0404）。
 *
 * 判定は block-honjin-git-core.mjs にある。ここは標準入力を読んで結果を書くだけの入口。
 * 登録方法・失敗時の挙動は docs/development/honjin_protection_setup.md を参照。
 *
 * 終了コードは常に 0。deny は JSON（permissionDecision: deny）で返す。
 * 登録に onFailure: "block" を付けるため、0 / 2 以外で終わると Claude Code が呼び出しを止める。
 * 想定外の例外は ps1 と同じく許可側に倒し（fail-open）、理由を標準エラーに残す
 * （git の commit は pre-commit フックが最終防衛線として別途拒否する）。
 */
import { evaluatePayload } from './block-honjin-git-core.mjs';

async function readStdin() {
  const chunks = [];
  for await (const chunk of process.stdin) chunks.push(chunk);
  return Buffer.concat(chunks).toString('utf8');
}

try {
  const output = evaluatePayload(await readStdin());
  if (output) process.stdout.write(output + '\n');
} catch (error) {
  process.stderr.write('block-honjin-git: 判定中に例外が発生したため許可側に倒しました: ' + (error?.message ?? error) + '\n');
}
process.exitCode = 0;
