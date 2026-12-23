import { describe, expect, it, vi } from 'vitest'

type Rule = { urlPattern: RegExp; handler: string; method?: string }

async function loadRules(): Promise<Rule[]> {
  vi.stubGlobal('defineNuxtConfig', (config: unknown) => config)
  try {
    const config = (await import('../../../nuxt.config')).default as unknown as {
      pwa?: { workbox?: { runtimeCaching?: Rule[] } }
    }
    return config.pwa?.workbox?.runtimeCaching ?? []
  } finally {
    vi.unstubAllGlobals()
  }
}

/** workbox は先勝ち。URL に最初に一致するルールの handler を返す。 */
function firstHandler(rules: Rule[], url: string): string | undefined {
  return rules.find((r) => r.urlPattern.test(url))?.handler
}

describe('PWA ランタイムキャッシュ（CMP-261218-1621）', () => {
  it('閲覧者ごとに mine が変わる公開コメント一覧は NetworkOnly（汎用の public ルールより前）', async () => {
    const rules = await loadRules()
    expect(rules.length).toBeGreaterThan(0)
    expect(firstHandler(rules, 'https://example.com/api/v1/public/blog-posts/123/comments')).toBe('NetworkOnly')
    expect(firstHandler(rules, 'https://example.com/api/v1/public/blog-posts/123/comments?page=2')).toBe('NetworkOnly')
  })

  it('他の公開 API は従来どおり NetworkFirst のまま', async () => {
    const rules = await loadRules()
    expect(firstHandler(rules, 'https://example.com/api/v1/public/blog-posts/123')).toBe('NetworkFirst')
    expect(firstHandler(rules, 'https://example.com/api/v1/public/blog-posts/123/comments-extra')).toBe('NetworkFirst')
  })
})
