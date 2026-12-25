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

  // 陣 A4-7 T8b（CMP-261217-2355）: 表示版を返す GET は、キャッシュから応答されない。
  it.each([
    'teams/a/modules', 'teams/a/modules/catalog', 'organizations/a/modules', 'organizations/a/modules/catalog',
    'notification-type-preferences', 'permissions', 'teams/a/permission-groups', 'organizations/a/permission-groups',
    'admin/permission-groups', 'admin/member-permissions?scopeType=TEAM&scopeId=1',
    'teams/a/feature-display-policies', 'organizations/a/feature-display-policies',
  ])('表示版を返す %s は先勝ちの規則が NetworkOnly', async (path) => {
    const rules = await loadRules()
    expect(firstHandler(rules, `https://example.com/api/v1/${path}`)).toBe('NetworkOnly')
  })
})
