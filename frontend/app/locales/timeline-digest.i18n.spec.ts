// @vitest-environment node
import { createHash } from 'node:crypto'
import { readFileSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { describe, expect, it } from 'vitest'
import { createI18n } from 'vue-i18n'

// CMP-261230-2247 の確定版（元の54キーから cron・匿名メンバーの4キーを削除し、設定画面の21キーを追加。
// 残る50キーの文言は不変）を基準とする。Git blobは一次資料の識別子、意味hashは名前空間を
// 外した辞書のキーと文言を固定する。JSONの改行やindentだけでは保全判定を変えない。
const BASELINE_SOURCE = 'CMP-261230-2247'
const BASELINE = {
  ja: {
    gitBlob: 'f01fb4cc74438908567f549ffdccab478f7af186',
    semanticSha256: 'd18d3c94e1fbac33e22b352903d847dfae63c2ae702a81c105f34acf07474bb6',
  },
  en: {
    gitBlob: '38c5910576c8321bd01f0d0cd8c857fe38ef902b',
    semanticSha256: 'da49a0060aaa8fc5687b0f3fe6b3a21e1a3eb97507e829d439af18a66e807fe4',
  },
  zh: {
    gitBlob: '20ac7aaf9c4cce6fb92c315308b223f6566583ed',
    semanticSha256: 'a31a54be50cfa4d1ab0ba6ac7863ed5dbcc25635be314430da7d8a852a9ac5b8',
  },
  ko: {
    gitBlob: 'dd96ab75c4cae45974f0301639e95024664f45a4',
    semanticSha256: '7945d7e349e9df4d8b06eb54d1d47b1c4aa7645b6f7173607f75e022cf4c9ed3',
  },
  es: {
    gitBlob: '64929320c26ad296c1bc8958202c05c4e52b3a00',
    semanticSha256: '799591a58e0ddf81704e12f6204e86301c6056b776fbb4a468a6334bed45faad',
  },
  de: {
    gitBlob: '72429fe8b30c1a02b2c76bf548891501f307e42e',
    semanticSha256: 'd99621b10baf22fe470b39671170cb1809f7ca32d054249e05aaabd9d16431d5',
  },
} as const

const localesDir = dirname(fileURLToPath(import.meta.url))
type DigestLocale = keyof typeof BASELINE
type DigestMessages = Record<string, string | Record<string, string>>

function readMessages(locale: DigestLocale): DigestMessages {
  return JSON.parse(
    readFileSync(resolve(localesDir, locale, 'timeline_digest.json'), 'utf8'),
  ) as DigestMessages
}

const localeMessages = {
  ja: readMessages('ja'),
  en: readMessages('en'),
  zh: readMessages('zh'),
  ko: readMessages('ko'),
  es: readMessages('es'),
  de: readMessages('de'),
}

function semanticHash(messages: Record<string, string>) {
  const sorted = Object.fromEntries(
    Object.keys(messages)
      .sort()
      .map((key) => [key, messages[key]]),
  )
  return createHash('sha256').update(JSON.stringify(sorted)).digest('hex')
}

describe('CMP-261108-0254 ダイジェストの実ロケール解決', () => {
  it.each(['ja', 'en', 'zh', 'ko', 'es', 'de'] as const)(
    '%s は確定した71キーと文言を保持して名前空間付き翻訳を解決する',
    (locale) => {
      const messages = localeMessages[locale]
      // 実loaderと同じくJSONをrootへ渡す。ファイル名で名前空間を補ったり、tをmockしない。
      const i18n = createI18n<[DigestMessages], DigestLocale, false>({
        legacy: false,
        locale,
        fallbackLocale: false,
        messages: localeMessages,
        missingWarn: false,
        fallbackWarn: false,
      })
      try {
        expect(i18n.global.te('timeline_digest.title', locale)).toBe(true)
        const namespace = messages.timeline_digest
        expect(namespace).toBeTypeOf('object')
        if (typeof namespace !== 'object' || namespace === null) {
          throw new Error('timeline_digest namespace is missing')
        }
        expect(Object.keys(namespace)).toHaveLength(71)
        expect(
          semanticHash(namespace),
          `${BASELINE_SOURCE}:${BASELINE[locale].gitBlob} のキーと文言を保持する`,
        ).toBe(BASELINE[locale].semanticSha256)

        for (const [key, value] of Object.entries(namespace)) {
          const fullKey = `timeline_digest.${key}`
          expect(i18n.global.te(fullKey, locale), fullKey).toBe(true)
          expect(value).toBeTypeOf('string')
          expect(i18n.global.t(fullKey, { remaining: 3, limit: 10 })).toBe(
            value.replaceAll('{remaining}', '3').replaceAll('{limit}', '10'),
          )
        }
        if (locale === 'ja') {
          expect(i18n.global.t('timeline_digest.title')).toBe('タイムラインダイジェスト')
          expect(i18n.global.t('timeline_digest.empty')).toBe('ダイジェストがありません')
          expect(i18n.global.t('timeline_digest.button_config')).toBe('設定')
        }
      } finally {
        i18n.dispose()
      }
    },
  )
})
