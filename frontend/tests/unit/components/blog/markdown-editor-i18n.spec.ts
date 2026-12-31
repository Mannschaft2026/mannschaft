import { afterEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import AnnouncementToggle from '~/components/announcement/AnnouncementToggle.vue'
import MarkdownEditor from '~/components/blog/MarkdownEditor.vue'

// happy-dom では DOMPurify が要素を正しく残せない。目次はプレビューと同じ消毒済み HTML から作るので素通しにする。
vi.mock('dompurify', () => ({ default: () => ({ sanitize: (dirty: string) => dirty, addHook: () => {} }) }))

/**
 * Markdown エディタの文言（CMP-260905-2214）。
 * 本文へ差し込む文言が置き換え前の日本語と同じであることと、6言語で直書き・未解決のキーが残らないことを確かめる。
 */
mockNuxtImport('useMediaQuery', () => () => ref(true))
// 起動プラグイン（extended-scope-closure）が実 API を呼ばないようにする
mockNuxtImport('useFeatureFlagsApi', () => () => ({
  getPublicFlags: () => Promise.resolve([]), getAnonymousFlags: () => Promise.resolve([]),
}))

let wrapper: VueWrapper | undefined
const setLocale = (code: string) => useNuxtApp().$i18n.setLocale(code as 'ja')
const t = (key: string) => useNuxtApp().$i18n.t(`markdown_editor.${key}`)

async function mount(modelValue = '') {
  wrapper = await mountSuspended(MarkdownEditor, { props: { modelValue }, attachTo: document.body })
  await flushPromises()
  return wrapper
}
const inserted = () => wrapper!.emitted('update:modelValue')?.at(-1)?.[0]
const press = (title: string) => wrapper!.find(`button[title="${title}"]`).trigger('click')

afterEach(() => {
  wrapper?.unmount()
  vi.restoreAllMocks()
})

// 言語の切替はロケール一式を読み込むため、混んだ CI では既定の5秒を超える
const SLOW = 60_000

describe('Markdown エディタの文言', () => {
  it('日本語: ツールバーが差し込む文言は置き換え前と同じ', async () => {
    await setLocale('ja')
    await mount()
    const expected: Record<string, string> = {
      '太字 (Ctrl+B)': '**太字テキスト**',
      '斜体 (Ctrl+I)': '*斜体テキスト*',
      打ち消し線: '~~打ち消しテキスト~~',
      インラインコード: '`コード`',
      コードブロック: '```\nコードをここに\n```\n',
      リンク: '[リンクテキスト](https://)',
      画像: '![代替テキスト](https://画像のURL)',
      表を挿入: '| 列1 | 列2 | 列3 |\n| --- | --- | --- |\n| セル | セル | セル |\n',
      '目次ブロックを挿入（現在の見出しから自動生成）':
        '<details>\n<summary>目次</summary>\n\n- 見出しを追加すると自動で目次が入ります\n\n</details>\n',
    }
    for (const [title, text] of Object.entries(expected)) {
      await press(title)
      expect(inserted(), title).toBe(text)
    }
    const textarea = wrapper!.find('textarea')
    expect(textarea.attributes('placeholder')).toBe(
      '✍️ ここから書き始めよう！\n\n# 見出しはシャープ (#) で\n**太字** や *斜体* も使えます\n- リストはハイフンで\n```\nコードブロックはバッククォート3つ\n```',
    )
    await textarea.trigger('keydown', { key: 'b', ctrlKey: true })
    expect(inserted()).toBe('**太字テキスト**')
    // 差し込んだ見本だけが選択され、そのまま打ち替えられる
    await wrapper!.setProps({ modelValue: '**太字テキスト**' })
    await flushPromises()
    const el = textarea.element as HTMLTextAreaElement
    await press('太字 (Ctrl+B)')
    el.setSelectionRange(2, 8)
    await press('斜体 (Ctrl+I)')
    expect(inserted(), '選択中の文字を囲む').toBe('***太字テキスト***')
    await flushPromises()
    expect([el.selectionStart, el.selectionEnd]).toEqual([3, 9])
    await wrapper!.setProps({ modelValue: '' })
    await textarea.trigger('keydown', { key: 'i', ctrlKey: true })
    expect(inserted()).toBe('*斜体テキスト*')
    expect(wrapper!.text()).toContain('0 文字 · 1 行')
  }, SLOW)

  it('日本語: 目次の生成と、目次から外した見出しの退避の文言は置き換え前と同じ', async () => {
    await setLocale('ja')
    await mount('# A\n## B\n')
    await press('目次ブロックを挿入（現在の見出しから自動生成）')
    expect(inserted()).toContain('<details>\n<summary>目次</summary>\n\n- [A](#h-a)\n  - [B](#h-b)\n\n</details>\n')
    expect(wrapper!.text()).toContain('2項目')
    wrapper!.unmount()

    await mount('<details>\n<summary>目次</summary>\n\n- A\n\n</details>\n\n# A\n\na\n\n# B\n\nb\n')
    await press('目次ブロックのリストから見出しを生成')
    expect(inserted()).toContain(
      '---\n\n**── 削除(退避) ──**\n\n> 目次から削除されたセクションです。内容を確認して不要であれば削除してください。\n\n# B\n\nb',
    )
  }, SLOW)

  it('日本語: 使い方と空の目次の文言は置き換え前と同じ', async () => {
    await setLocale('ja')
    await mount()
    await press('使い方ガイド')
    // 期待値は、置き換え前の main の画面を描画して取った全文。要素の端の見えない空白が違うので、空白を除いて比べる
    const text = (selector: string) => wrapper!.find(selector).text().replace(/\s+/g, '')
    expect(text('.toc-pane')).toBe('目次0項目☰まず目次を作りましょう！#大見出し##中見出し###小見出し#はじめに##背景##目的#本題##ポイント1#まとめ')
    expect(text('.help-panel > .overflow-y-auto')).toBe([
      '☰目次ファーストで書く☰ボタンを押して目次ブロックを挿入ブロック内のリストに見出しを書く-大見出し（H1）-中見出し（H2）-小見出し（H3）⚡構成を生成ボタン',
      'を押すと見出しが自動挿入される各見出しの下に本文を書く目次ブロックを編集して再度押すと差分が反映される入力例-はじめに-背景-目的-本題-まとめ↓生成される構成',
      '#はじめに##背景##目的#本題#まとめ⚡構成を生成—押すたびに差分反映目次ブロックの内容を「正」として、ドキュメント側を自動更新します。目次への操作ドキュメン',
      'トの変化項目を追加新しい見出しセクションが追加される項目を削除「削除(退避)」区切りの下に移動（本文は失われない）順番を変更見出し順が目次の順に組み替わる変更な',
      'し何も変わらない（何度押しても安全）※退避されたセクションは──削除(退避)──の区切り線の下にまとめて表示されます。内容を確認して不要なら削除してください。✍',
      '️マークダウン早見表**テキスト**太字*テキスト*斜体~~テキスト~~打ち消し#見出し大見出し(H1)##見出し中見出し(H2)###見出し小見出し(H3)-',
      '項目箇条書き1.項目番号付き-[]タスクチェックボックス`コード`インラインコード>引用引用ブロック[文字](URL)リンク![説明](URL)画像---区切り',
      '線🛠ツールバーBIS太字・斜体・打ち消し線H1H2H3見出しを挿入リスト/1./☑各種リスト`/```コード（インライン/ブロック）❝引用🔗🖼リンク・画像を挿入',
      '⊞表を挿入☰目次ブロックを挿入（現在の見出しから自動生成）⚡目次ブロックから見出しを生成・更新（何度でも押せる）⌨️キーボードショートカットCtrl+B太字Ct',
      'rl+I斜体Ctrl+S保存（エディタ外で有効）',
    ].join(''))
    expect(wrapper!.find('.help-panel').text()).toContain('※ 退避されたセクションは ── 削除(退避) ── の区切り線の下に')
  }, SLOW)

  it('開いたまま言語を切り替えると、ツールバー・見本・プレビューも切り替わる', async () => {
    await setLocale('ja')
    await mount()
    await setLocale('en')
    await flushPromises()
    expect(wrapper!.find('button[title="Strikethrough"]').exists()).toBe(true)
    expect(wrapper!.find('textarea').attributes('placeholder')).toContain('Start writing here!')
    expect(wrapper!.find('.preview-pane').text()).toContain('Nothing written yet.')
  }, SLOW)

  it('ドイツ語: 見出しからの目次の生成と、外した見出しの退避も訳で差し込む', async () => {
    await setLocale('de')
    await mount('# A\n## B\n')
    await press(t('toolbar.insert_toc'))
    expect(inserted()).toContain('<summary>Inhaltsverzeichnis</summary>\n\n- [A](#h-a)\n  - [B](#h-b)\n')
    wrapper!.unmount()
    await mount('<details>\n<summary>Inhaltsverzeichnis</summary>\n\n- A\n\n</details>\n\n# A\n\na\n\n# B\n\nb\n')
    await press(t('toolbar.generate_hint'))
    expect(inserted()).toContain(`**── ${t('sample.removed')} ──**\n\n> ${t('sample.removed_note')}\n\n# B\n\nb`)
  }, SLOW)

  it.each(['en', 'zh', 'ko', 'es', 'de'])('%s: 目次・使い方・プレビューと差し込む文言に日本語や未解決のキーが残らない', async (code) => {
    await setLocale(code)
    await mount()
    await press(t('help.title'))
    await press(t('toolbar.show_preview'))
    await flushPromises()
    for (const key of ['toc.start', 'help.toc_step2', 'help.cheat_heading', 'help.shortcut_save', 'preview.empty', 'sample.removed']) {
      expect(wrapper!.text(), key).toContain(t(key))
    }
    // テンプレートの HTML コメント（日本語）は画面に出ないので除く
    const shown = [wrapper!.html().replace(/<!--[\s\S]*?-->/g, '')]
    for (const key of ['strike', 'inline_code', 'code_block', 'link', 'image', 'table', 'insert_toc']) {
      await press(t(`toolbar.${key}`))
      shown.push(String(inserted()))
    }
    const all = shown.join('\n')
    // 中国語以外は、漢字だけの直書き（目次・引用など）も許さない
    expect(all).not.toMatch(code === 'zh' ? /[\u3041-\u3096\u30a1-\u30fa]/ : /[\u3041-\u3096\u30a1-\u30fa\u4e00-\u9fff]/)
    expect(all).not.toMatch(/markdown_editor\.|\{(button|marker|bold|italic|n|count|chars|lines)\}/)
    // 画像の見本は URL の中に入るので、空白を含めない
    expect(shown[5]).toMatch(/^!\[[^\]]+\]\(https:\/\/\S+\)$/)
  }, SLOW)

  it('お知らせの切替は、オフラインの理由を表示言語で出す', async () => {
    vi.spyOn(navigator, 'onLine', 'get').mockReturnValue(false)
    for (const [code, text] of [['ja', 'オフラインのため設定できません'], ['en', 'You cannot change this while offline']] as const) {
      await setLocale(code)
      wrapper = await mountSuspended(AnnouncementToggle, { props: { modelValue: false } })
      await flushPromises()
      expect((wrapper.vm as unknown as { tooltipText?: string }).tooltipText).toBe(text)
      wrapper.unmount()
    }
  }, SLOW)
})
