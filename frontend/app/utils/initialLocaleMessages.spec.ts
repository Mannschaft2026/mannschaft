// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import {
  createI18n,
  type LocaleMessageValue,
  type MessageContext,
  type VueMessageType,
} from 'vue-i18n'
import { baseCompile } from '@intlify/message-compiler'
import { isReactive, nextTick, watch } from 'vue'
import { describe, expect, it, vi } from 'vitest'
import {
  optimizeInitialLocaleMessages,
  restoreInitialLocaleMessages,
} from './initialLocaleMessages'

type Messages = Record<string, LocaleMessageValue<VueMessageType>>

function app(messages: Record<string, Messages> = { ja: {} }) {
  const i18n = createI18n<[Messages], string, false>({
    legacy: false,
    locale: 'ja',
    fallbackLocale: 'en',
    missingWarn: false,
    fallbackWarn: false,
    messages,
  }).global
  const merge = vi.spyOn(i18n, 'mergeLocaleMessage')
  const set = vi.spyOn(i18n, 'setLocaleMessage')
  const context = { $i18n: i18n }
  const event = { context, newLocale: 'ja', initialSetup: true }
  return { i18n, merge, set, context, event }
}

describe('初回の辞書登録だけを plain object 経由にする', () => {
  it('空のリアクティブ辞書では deep merge を呼ばず、入力と参照を分離して登録する', () => {
    const target = app()

    expect(isReactive(target.i18n.getLocaleMessage('ja'))).toBe(true)
    const input = { greeting: { text: 'こんにちは' }, items: ['ひとつ'] }

    optimizeInitialLocaleMessages(target.event)
    target.i18n.mergeLocaleMessage('ja', input)

    expect(target.merge).not.toHaveBeenCalled()
    expect(target.set).toHaveBeenCalledOnce()
    expect(target.i18n.t('greeting.text')).toBe('こんにちは')
    input.greeting.text = '変更'
    input.items.push('ふたつ')

    expect(target.i18n.getLocaleMessage('ja')).toEqual({
      greeting: { text: 'こんにちは' },
      items: ['ひとつ'],
    })

    expect(target.i18n.mergeLocaleMessage).toBe(target.merge)
  })

  it('1件でも既存訳があれば同じ辞書に通常のマージを行う', () => {
    const target = app({ ja: { greeting: { existing: '残す' } } })
    const original = target.i18n.getLocaleMessage('ja')

    optimizeInitialLocaleMessages(target.event)
    target.i18n.mergeLocaleMessage('ja', { greeting: { added: '追加' } })

    expect(target.merge).toHaveBeenCalledOnce()
    expect(target.set).not.toHaveBeenCalled()
    expect(target.i18n.getLocaleMessage('ja')).toBe(original)
    expect(target.i18n.getLocaleMessage('ja')).toEqual({
      greeting: { existing: '残す', added: '追加' },
    })
  })

  it('非同期ロード待ち中の追加を、merge呼出し時点で検知して残す', () => {
    const target = app()

    optimizeInitialLocaleMessages(target.event)
    target.i18n.setLocaleMessage('ja', { addedWhileLoading: '先着' })
    target.set.mockClear()
    target.i18n.mergeLocaleMessage('ja', { loaded: '後着' })

    expect(target.merge).toHaveBeenCalledOnce()
    expect(target.set).not.toHaveBeenCalled()
    expect(target.i18n.getLocaleMessage('ja')).toEqual({
      addedWhileLoading: '先着',
      loaded: '後着',
    })
  })

  it('fallback等の他localeが先着しても対象localeまで待つ', () => {
    const target = app()

    optimizeInitialLocaleMessages(target.event)
    target.i18n.mergeLocaleMessage('en', { fallback: 'Fallback' })

    expect(target.merge).toHaveBeenCalledOnce()
    expect(target.i18n.mergeLocaleMessage).not.toBe(target.merge)
    target.i18n.mergeLocaleMessage('ja', { greeting: 'こんにちは' })

    expect(target.merge).toHaveBeenCalledOnce()
    expect(target.i18n.t('fallback')).toBe('Fallback')
    expect(target.i18n.mergeLocaleMessage).toBe(target.merge)
  })

  it('後続のbeforeLocaleSwitch hookによる対象localeの更新を尊重する', () => {
    const target = app()

    optimizeInitialLocaleMessages(target.event)
    target.event.newLocale = 'de'
    target.i18n.mergeLocaleMessage('de', { greeting: 'Hallo' })

    expect(target.set).toHaveBeenCalledWith('de', { greeting: 'Hallo' })
    expect(target.i18n.mergeLocaleMessage).toBe(target.merge)
  })

  it('initialSetupが後続でもtrueでも再武装せず、切替・HMRのマージを維持する', () => {
    const target = app()

    optimizeInitialLocaleMessages(target.event)
    target.i18n.mergeLocaleMessage('ja', { greeting: '初回' })
    target.i18n.setLocaleMessage('ja', {})
    target.set.mockClear()

    optimizeInitialLocaleMessages(target.event)
    target.i18n.mergeLocaleMessage('ja', { greeting: '更新' })

    expect(target.merge).toHaveBeenCalledOnce()
    expect(target.set).not.toHaveBeenCalled()
    target.i18n.locale.value = 'en'
    target.i18n.mergeLocaleMessage('en', { greeting: 'Hello' })

    expect(target.i18n.t('greeting')).toBe('Hello')
  })

  it('最初のhookが初期化でなければその後も武装しない', () => {
    const target = app()

    optimizeInitialLocaleMessages({ ...target.event, initialSetup: false })

    optimizeInitialLocaleMessages(target.event)

    expect(target.i18n.mergeLocaleMessage).toBe(target.merge)
  })

  it('空入力でも関数を復元し、以後は通常のマージを使う', () => {
    const target = app()

    optimizeInitialLocaleMessages(target.event)
    target.i18n.mergeLocaleMessage('ja', {})

    expect(target.i18n.getLocaleMessage('ja')).toEqual({})
    expect(target.i18n.mergeLocaleMessage).toBe(target.merge)
    target.i18n.mergeLocaleMessage('ja', { greeting: '追加' })

    expect(target.merge).toHaveBeenCalledOnce()
  })

  it('読込未完了でもapp:createdで復元でき、保持された古いラッパも通常マージへ委譲する', () => {
    const target = app()

    optimizeInitialLocaleMessages(target.event)
    const retained = target.i18n.mergeLocaleMessage
    restoreInitialLocaleMessages(target.context)

    expect(target.i18n.mergeLocaleMessage).toBe(target.merge)
    retained('ja', { greeting: '通常' })

    expect(target.merge).toHaveBeenCalledOnce()
    expect(target.set).not.toHaveBeenCalled()
  })

  it('別appの初期化・復元に影響しない', () => {
    const first = app()
    const second = app()

    optimizeInitialLocaleMessages(first.event)

    optimizeInitialLocaleMessages(second.event)
    restoreInitialLocaleMessages(first.context)
    second.i18n.mergeLocaleMessage('ja', { greeting: '2つ目' })
    first.i18n.mergeLocaleMessage('ja', { greeting: '1つ目' })

    expect(first.merge).toHaveBeenCalledOnce()
    expect(first.set).not.toHaveBeenCalled()
    expect(second.merge).not.toHaveBeenCalled()
    expect(second.set).toHaveBeenCalledOnce()
  })

  it('他者の上書きを終了時に元へ戻さず、保持されたラッパを無効化する', () => {
    const target = app()

    optimizeInitialLocaleMessages(target.event)
    const retained = target.i18n.mergeLocaleMessage
    const replacement = vi.fn(target.merge)
    target.i18n.mergeLocaleMessage = replacement
    restoreInitialLocaleMessages(target.context)

    expect(target.i18n.mergeLocaleMessage).toBe(replacement)
    retained('ja', { greeting: '通常' })

    expect(target.merge).toHaveBeenCalledOnce()
    expect(target.set).not.toHaveBeenCalled()
  })

  it('他者がラッパを包んだ場合も最初の対象呼出しで失効し、上書きを維持する', () => {
    const target = app()

    optimizeInitialLocaleMessages(target.event)
    const retained = target.i18n.mergeLocaleMessage
    const replacement = vi.fn(retained)
    target.i18n.mergeLocaleMessage = replacement
    target.i18n.mergeLocaleMessage('ja', {})

    expect(target.i18n.mergeLocaleMessage).toBe(replacement)
    target.i18n.mergeLocaleMessage('ja', { greeting: '2回目' })

    expect(target.merge).toHaveBeenCalledOnce()
    expect(target.set).toHaveBeenCalledOnce()
  })

  it('コピー途中の例外を隠さず、例外前に元関数へ復元する', () => {
    const target = app()

    optimizeInitialLocaleMessages(target.event)
    const message = {
      get broken(): string {
        throw new Error('copy failed')
      },
    }

    expect(() => target.i18n.mergeLocaleMessage('ja', message)).toThrow('copy failed')
    expect(target.i18n.mergeLocaleMessage).toBe(target.merge)
    expect(target.set).not.toHaveBeenCalled()
  })

  it('setの例外も隠さず、元関数を残す', () => {
    const target = app()
    target.set.mockImplementationOnce(() => {
      throw new Error('set failed')
    })

    optimizeInitialLocaleMessages(target.event)

    expect(() => target.i18n.mergeLocaleMessage('ja', {})).toThrow('set failed')
    expect(target.i18n.mergeLocaleMessage).toBe(target.merge)
  })

  it('関数・配列を保持し、通常mergeと同じく__proto__を辞書にコピーしない', () => {
    const target = app()
    const linked = ({ named }: MessageContext): string => `Hello ${named('name')}`
    const input = {
      greeting: linked,
      list: [{ text: 'item' }],
      ...JSON.parse('{"__proto__":{"polluted":true}}'),
    }

    optimizeInitialLocaleMessages(target.event)
    target.i18n.mergeLocaleMessage('ja', input)

    expect(target.i18n.t('greeting', { name: 'Pat' })).toBe('Hello Pat')
    expect(target.i18n.getLocaleMessage<Messages>('ja').greeting).toBe(linked)
    expect(target.i18n.getLocaleMessage<Messages>('ja').list).not.toBe(input.list)
    expect(Object.hasOwn(target.i18n.getLocaleMessage('ja'), '__proto__')).toBe(false)
    expect(Object.hasOwn(Object.prototype, 'polluted')).toBe(false)
  })

  it('コンパイル済みASTも通常mergeと同じ訳を返し、入力と参照を分離する', () => {
    const target = app()
    const reference = app()
    const ast = baseCompile('Hello {name}', { jit: true }).ast
    const input = { greeting: ast }
    reference.i18n.mergeLocaleMessage('ja', input)

    optimizeInitialLocaleMessages(target.event)
    target.i18n.mergeLocaleMessage('ja', input)

    expect(target.i18n.t('greeting', { name: 'Pat' })).toBe('Hello Pat')
    expect(target.i18n.t('greeting', { name: 'Pat' })).toBe(
      reference.i18n.t('greeting', { name: 'Pat' }),
    )

    expect(target.i18n.getLocaleMessage<Messages>('ja').greeting).not.toBe(ast)
  })

  it('辞書置換時のVue watchと翻訳を更新する', async () => {
    const target = app({ ja: { greeting: '準備' } })
    const values: string[] = []
    const stop = watch(
      () => target.i18n.t('greeting'),
      (value) => values.push(value),
    )
    target.i18n.setLocaleMessage('ja', {})

    optimizeInitialLocaleMessages(target.event)
    target.i18n.mergeLocaleMessage('ja', { greeting: 'こんにちは' })
    await nextTick()

    expect(values).toEqual(['こんにちは'])
    stop()
  })

  it.each(['ja', 'en', 'zh', 'ko', 'es', 'de'])('%sの実辞書が通常mergeと同じ値になる', (locale) => {
    const messages = JSON.parse(readFileSync(resolve('app/locales', locale, 'common.json'), 'utf8'))
    const target = app({ [locale]: {} })
    target.event.newLocale = locale
    const reference = app({ [locale]: {} })
    reference.i18n.mergeLocaleMessage(locale, messages)

    optimizeInitialLocaleMessages(target.event)
    target.i18n.mergeLocaleMessage(locale, messages)

    expect(target.i18n.getLocaleMessage(locale)).toEqual(reference.i18n.getLocaleMessage(locale))
    expect(target.merge).not.toHaveBeenCalled()
  })
})
