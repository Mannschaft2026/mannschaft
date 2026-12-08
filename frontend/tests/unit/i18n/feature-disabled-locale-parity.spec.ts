// @vitest-environment node
import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'

/**
 * CMP-261201-2347 A4-4: 機能の閉鎖（FEATURE_GATE_001 / FEATURE_DISABLED）向け文言が 6 言語に揃うこと。
 * 権限拒否文言と取り違えないよう、各言語で権限拒否（denied 等）の文言と別の値であることも確認する。
 */
const LANGS = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
const here = dirname(fileURLToPath(import.meta.url))
const localesDir = resolve(here, '../../../app/locales')

const KEYS: Array<{ file: string; key: string; deniedKey?: string }> = [
  { file: 'common', key: 'error.featureDisabled', deniedKey: 'error.COMMON_002' },
  { file: 'common', key: 'loadErrorState.states.featureDisabled.title', deniedKey: 'loadErrorState.states.forbidden.title' },
  { file: 'common', key: 'loadErrorState.states.featureDisabled.message', deniedKey: 'loadErrorState.states.forbidden.message' },
  { file: 'common', key: 'chat.connection.closed', deniedKey: 'chat.connection.denied' },
  { file: 'common', key: 'corkboard.ws.closed', deniedKey: 'corkboard.ws.denied' },
  { file: 'match', key: 'match.live.spectator.connection.closed', deniedKey: 'match.live.spectator.connection.denied' },
  { file: 'match', key: 'match.live.spectator.closed.title', deniedKey: 'match.live.spectator.denied.title' },
  { file: 'match', key: 'match.live.spectator.closed.detail', deniedKey: 'match.live.spectator.denied.detail' },
  { file: 'reservation', key: 'emergency_closure.connection.closed', deniedKey: 'emergency_closure.connection.denied' },
]

function load(lang: string, file: string): unknown {
  const text = readFileSync(resolve(localesDir, lang, `${file}.json`), 'utf-8')
  // 一部のロケールファイルは BOM 付きのため取り除いてから解析する。
  return JSON.parse(text.charCodeAt(0) === 0xfeff ? text.slice(1) : text)
}
function get(obj: unknown, path: string): unknown {
  return path.split('.').reduce<unknown>((acc, k) => (acc && typeof acc === 'object' ? (acc as Record<string, unknown>)[k] : undefined), obj)
}
const KANA = /[぀-ヿ]/

describe('機能の閉鎖文言の6言語パリティ', () => {
  for (const { file, key, deniedKey } of KEYS) {
    for (const lang of LANGS) {
      it(`${lang}: ${key}`, () => {
        const json = load(lang, file)
        const value = get(json, key)
        expect(typeof value).toBe('string')
        expect((value as string).trim()).not.toBe('')
        if (lang !== 'ja') expect(KANA.test(value as string)).toBe(false)
        if (deniedKey) expect(value).not.toBe(get(json, deniedKey))
      })
    }
  }
})
