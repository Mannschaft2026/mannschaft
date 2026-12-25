import { describe, it, expect, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import SurveyRespondentsList from '~/components/survey/SurveyRespondentsList.vue'
import AnonymousAvatar from '~/components/AnonymousAvatar.vue'
import { anonymousText } from './fixtures'

/** CMP-261222-2300 AC13（表示）: 名無しの回答者は rowKey で区別し、文言と匿名の絵で出す。 */
const getRespondents = vi.fn()
mockNuxtImport('useSurveyApi', () => () => ({ getRespondents, remindRespondents: vi.fn() }))

const anonymous = (rowKey: string) => ({
  rowKey, userId: null, fullName: null, avatarUrl: null, anonymous: true, hasResponded: true, respondedAt: null,
})

describe('SurveyRespondentsList（名無し）', () => {
  it('名無しが複数いても行が分かれ、リンクを張らない', async () => {
    getRespondents.mockResolvedValue({ data: [anonymous('r1'), anonymous('r2')] })
    const w = await mountSuspended(SurveyRespondentsList, { props: { scopeType: 'TEAM', scopeId: '1', surveyId: 2 } })
    await flushPromises()
    const rows = w.findAll('li')
    expect(rows).toHaveLength(2)
    expect(rows.map(r => r.attributes('data-testid'))).toEqual(['respondent-item-r1', 'respondent-item-r2'])
    for (const row of rows) {
      expect(row.text()).toContain(anonymousText())
      expect(row.find('a').exists()).toBe(false)
    }
    expect(w.findAllComponents(AnonymousAvatar)).toHaveLength(2)
  })
})
