// 型検査の子プロセスに --require で読み込ませ、終了時に最大 RSS（KB）をファイルへ書く（CMP-261224-2242）。
// ヒープ枯渇などで exit イベントが来ないまま落ちたときは書かれず、run.mjs が「指標なし」の warning にする。
const { writeFileSync } = require('node:fs')

const file = process.env.TYPECHECK_RSS_FILE
if (file) {
  process.on('exit', () => {
    try {
      writeFileSync(file, String(process.resourceUsage().maxRSS))
    } catch (e) {
      process.stderr.write(`[typecheck] 最大 RSS を記録できない: ${e.message}\n`)
    }
  })
}
