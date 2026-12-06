import { describe, it, expect, expectTypeOf } from 'vitest'
import type { components } from '~/types/generated'
import type {
  ChartPhoto,
  ChartRecordDetail,
  ChartRecordPage,
  ChartRecordSummary,
  CreateChartRecordRequest,
  UpdateChartRecordRequest,
} from '~/types/chart'
import type { useChartApi } from '~/composables/useChartApi'

/**
 * CMP-261204-1816 AC-1: カルテの手書き型が BE の DTO（生成型）と食い違わない。
 *
 * 旧 types/chart.ts は clientName・staffName・status・notes・sections・photoUrl など
 * BE に存在しないキーで書かれており、一覧・詳細・作成・ピン・写真が壊れていた。
 * 型の一致は typecheck（expectTypeOf）で、旧キーが無いことは実行時（サンプルのキー集合）でも検査する。
 */
type Schemas = components['schemas']
type Api = ReturnType<typeof useChartApi>
type Resolved<K extends keyof Api> = Awaited<ReturnType<Api[K]>>

describe('types/chart.ts と生成型の一致（AC-1）', () => {
  it('Summary / Detail / Photo / Create / Update が生成型と一致する（型レベル）', () => {
    expectTypeOf<ChartRecordSummary>().toEqualTypeOf<Schemas['ChartRecordSummaryResponse']>()
    expectTypeOf<ChartRecordDetail>().toEqualTypeOf<Schemas['ChartRecordResponse']>()
    expectTypeOf<ChartPhoto>().toEqualTypeOf<Schemas['ChartPhotoResponse']>()
    expectTypeOf<CreateChartRecordRequest>().toEqualTypeOf<Schemas['CreateChartRecordRequest']>()
    expectTypeOf<UpdateChartRecordRequest>().toEqualTypeOf<Schemas['UpdateChartRecordRequest']>()
    expectTypeOf<ChartRecordPage>().toEqualTypeOf<Schemas['PagedResponseChartRecordSummaryResponse']>()
  })

  it('旧キー（clientName・staffName・sections・notes・status・photoUrl・caption）を持たない', () => {
    expectTypeOf<ChartRecordDetail>().not.toHaveProperty('clientName')
    expectTypeOf<ChartRecordDetail>().not.toHaveProperty('staffName')
    expectTypeOf<ChartRecordDetail>().not.toHaveProperty('sections')
    expectTypeOf<ChartRecordDetail>().not.toHaveProperty('notes')
    expectTypeOf<ChartRecordDetail>().not.toHaveProperty('status')
    expectTypeOf<ChartRecordSummary>().not.toHaveProperty('clientName')
    expectTypeOf<ChartPhoto>().not.toHaveProperty('photoUrl')
    expectTypeOf<ChartPhoto>().not.toHaveProperty('caption')

    const detail: ChartRecordDetail = {
      id: 1,
      customerUserId: 10,
      customerDisplayName: 'x',
      staffUserId: 2,
      staffDisplayName: 'y',
      visitDate: '2026-08-20',
      treatmentNote: 'n',
      nextRecommendation: 'r',
      nextVisitRecommendedDate: '2026-09-01',
      sectionsEnabled: {},
      photos: [],
      version: 0,
    }
    const keys = Object.keys(detail)
    for (const legacy of ['clientName', 'staffName', 'sections', 'notes', 'status', 'nextVisitRecommendation']) {
      expect(keys).not.toContain(legacy)
    }
  })

  it('useChartApi の戻り値が生成型の応答と一致する（list / get / create / update / listMyCharts / getCustomerCharts / copyChart / uploadPhoto）', () => {
    expectTypeOf<Resolved<'list'>>().toEqualTypeOf<Schemas['PagedResponseChartRecordSummaryResponse']>()
    expectTypeOf<Resolved<'listMyCharts'>>().toEqualTypeOf<Schemas['PagedResponseChartRecordSummaryResponse']>()
    expectTypeOf<Resolved<'getCustomerCharts'>>().toEqualTypeOf<Schemas['PagedResponseChartRecordSummaryResponse']>()
    expectTypeOf<Resolved<'get'>>().toEqualTypeOf<Schemas['ApiResponseChartRecordResponse']>()
    expectTypeOf<Resolved<'create'>>().toEqualTypeOf<Schemas['ApiResponseChartRecordResponse']>()
    expectTypeOf<Resolved<'update'>>().toEqualTypeOf<Schemas['ApiResponseChartRecordResponse']>()
    expectTypeOf<Resolved<'copyChart'>>().toEqualTypeOf<Schemas['ApiResponseChartRecordResponse']>()
    expectTypeOf<Resolved<'uploadPhoto'>>().toEqualTypeOf<Schemas['ApiResponseChartPhotoResponse']>()
    expectTypeOf<Resolved<'share'>>().toEqualTypeOf<Schemas['ApiResponseShareResponse']>()
  })

  it('作成・更新・ピン・共有の引数が BE のリクエスト形になっている', () => {
    expectTypeOf<Parameters<Api['create']>[1]>().toEqualTypeOf<Schemas['CreateChartRecordRequest']>()
    expectTypeOf<Parameters<Api['update']>[2]>().toEqualTypeOf<Schemas['UpdateChartRecordRequest']>()
    expectTypeOf<Parameters<Api['togglePin']>[2]>().toEqualTypeOf<Schemas['PinChartRequest']['isPinned']>()
    expectTypeOf<Parameters<Api['share']>[2]>().toEqualTypeOf<Schemas['ShareChartRequest']['isSharedToCustomer']>()
  })
})
