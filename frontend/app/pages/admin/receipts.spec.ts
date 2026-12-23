import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'

const source = readFileSync(resolve(process.cwd(), 'app/pages/admin/receipts.vue'), 'utf8').replace(
  /\r\n/g,
  '\n',
)

/** コメント（説明文に旧名 totalAmount が出てくる）を除いた、実際に動くコード部分。 */
const code = source
  .replace(/\/\*[\s\S]*?\*\//g, '')
  .replace(/^\s*\/\/.*$/gm, '')
  .replace(/<!--[\s\S]*?-->/g, '')

/**
 * 領収書一覧画面の表示・送信の契約（CMP-260907-0915）。
 *
 * 壊れていたこと:
 *  - 一覧の金額列が `data.totalAmount.toLocaleString()` を呼んでいたが BE は `amount` を返すため、
 *    全行で `Cannot read properties of undefined` を投げていた。
 *  - 発行フォームが `totalAmount` を送っていたため、BE の `amount` には何も入らなかった。
 *  - `<DataTable>` に横スクロール指定が無く、390px 幅の実機で見出しが 1 文字ずつ改行されて
 *    高さ 145px の短冊になり、操作列のボタンが viewport 右端を 4px（360px 幅では 34px）超過していた。
 */
describe('/admin/receipts の金額契約とモバイル表示', () => {
  it('PDF は Blob を保存し、空または PDF でない応答を成功扱いにしない', () => {
    expect(code).toContain('downloadBlob(')
    expect(code).toContain("type.toLowerCase() !== 'application/pdf'")
    expect(code).toContain('size === 0')
  })

  it('再発行は無効化済みの行だけで、発行せず読み取り専用プレビューを開く', () => {
    expect(code).toContain('v-if="data.isVoided"')
    expect(code).toContain('showReissuePreview')
    expect(code).toContain('reissuePreview')
    expect(code).not.toContain('toast.reissued')
  })

  it('再発行プレビューは仮番号と対象IDが有効な応答だけを開き、DRAFT由来の元番号nullは許容する', () => {
    expect(code).toContain("typeof preview?.receiptNumber === 'string'")
    expect(code).toContain('preview.receiptNumber.trim().length > 0')
    expect(code).toContain("typeof preview.reissueSourceId === 'number'")
    expect(code).toContain('preview.reissueSourceId === sourceReceiptId')
    expect(code).not.toContain('preview.reissueSourceReceiptNumber')
  })

  it('支払日のLocalDateはプロフィールTZへ変換せず暦日として整形する', () => {
    expect(code).toContain('formatLocalDateOnly(value, locale.value)')
    expect(code).not.toContain('return value ? formatDate(value)')
  })

  it('一覧の金額列は BE のフィールド名 amount を読む', () => {
    expect(code).toContain('data.amount.toLocaleString')
    expect(code).not.toContain('data.totalAmount')
  })

  it('金額の単位はロケールファイル経由で出す（直書きしない）', () => {
    expect(code).toContain("t('receipt.list.amountWithUnit'")
    expect(code).not.toContain('円</span>')
  })

  it('発行リクエストは amount という名前で金額を送る', () => {
    expect(code).toContain('amount,')
    // コメント中の説明は除いたうえで、実コードに旧名が 1 箇所も残っていないことを見る。
    expect(code).not.toContain('totalAmount')
  })

  it('BE に存在しない notes は送らない（送っても捨てられるため入力欄ごと置かない）', () => {
    expect(code).not.toContain('issueForm.notes')
  })

  it('無効化済みの行には無効化ボタンを出さない', () => {
    expect(code).toContain('v-if="canVoid && !data.isVoided"')
  })

  it('状態列は一覧 API (ReceiptSummaryResponse) に無い status ではなく isVoided から表示する', () => {
    expect(code).not.toContain('statusLabel(data.status)')
    expect(code).not.toContain('data.status')
    expect(code).toContain('data.isVoided')
    expect(code).toContain('row.isVoided')
    expect(code).toContain('row.receiptNumber')
    expect(code).toContain('v-if="canApprove && isDraft(data)"')
    // 承認は BE（ReceiptManageAccessGuard）と同じ管理権限（allowed）、無効化だけ /me/permissions の scopeAdmin で ADMIN 限定
    // （所属一覧にキャッシュされたロールでは判定しない。CMP-260902-1017）
    expect(code).toContain('const canApprove = computed(() => canManage.value && listReady.value)')
    expect(code).toContain('const canVoid = computed(() => canManage.value && manageAccess.scopeAdmin.value && listReady.value)')
    expect(code).not.toContain('hasScopeRole(')
  })

  it('状態の文言は 6 言語のロケールにある', () => {
    for (const lang of ['ja', 'en', 'zh', 'ko', 'es', 'de']) {
      const json = JSON.parse(
        readFileSync(resolve(process.cwd(), `app/locales/${lang}/receipt.json`), 'utf8'),
      )
      const status = json.receipt.list.status
      expect(status.DRAFT, lang).toBeTruthy()
      expect(status.ISSUED, lang).toBeTruthy()
      expect(status.VOIDED, lang).toBeTruthy()
    }
  })

  it('表は自身のコンテナ内で横スクロールする（ページ本体を横に振らせない）', () => {
    expect(code).toContain('responsive-layout="scroll"')
  })
})
