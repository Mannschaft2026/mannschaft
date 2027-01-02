// @vitest-environment happy-dom
//
// 検査対象は純関数だけで、Nuxt ランタイム（app context）を必要としない
// （surveyDisplayMode.spec.ts と同方針）。
import { describe, it, expect } from 'vitest'
import { resultsWithheldReasonFromError } from '~/utils/surveyResultPrivacy'

/**
 * 匿名アンケートの結果を伏せるかは BE だけが判定する（CMP-261231-0026）。
 * FE は結果・内訳取得の 403 から理由を読み取るだけで、回答数や公開設定からは判定しない。
 */
describe('resultsWithheldReasonFromError（結果を伏せた理由の読み取り）', () => {
  const failure = (statusCode: number, code?: string) => ({
    statusCode,
    data: code ? { error: { code } } : undefined,
  })

  it('403 SURVEY_025 は締切前、SURVEY_026 は5人未満', () => {
    expect(resultsWithheldReasonFromError(failure(403, 'SURVEY_025'))).toBe('BEFORE_CLOSE')
    expect(resultsWithheldReasonFromError(failure(403, 'SURVEY_026'))).toBe('FEW_RESPONDENTS')
  })

  it('ofetch の response.status からも読み取れる', () => {
    expect(
      resultsWithheldReasonFromError({
        response: { status: 403 },
        data: { error: { code: 'SURVEY_025' } },
      }),
    ).toBe('BEFORE_CLOSE')
  })

  it.each([
    ['権限なしの 403', failure(403, 'SURVEY_010')],
    ['コードの無い 403', failure(403)],
    ['403 以外', failure(500, 'SURVEY_025')],
    ['オブジェクトのメンバー名と同じコード', failure(403, 'toString')],
    ['通信断', new TypeError('Failed to fetch')],
    ['null', null],
  ])('%s は伏せた理由として扱わない', (_, error) => {
    expect(resultsWithheldReasonFromError(error)).toBeNull()
  })
})
