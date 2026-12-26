import type { components } from '~/types/generated'

/**
 * オンボーディングの API 応答のフィクスチャを、OpenAPI の生成型に結ぶための型。
 * 応答の項目が増減・改名されたら、フィクスチャ側が型検査で落ちる。
 * 生成型は全項目が省略可能なので必須にし、BE が null を返す項目のために null を許す。
 */
type Schemas = components['schemas']
type Wire<T> = { [K in keyof T]-?: T[K] | null }

export type WireTemplateStep = Wire<Schemas['StepResponse']>
export type WireTemplate = Wire<Omit<Schemas['OnboardingTemplateResponse'], 'steps'>> & { steps: WireTemplateStep[] }
export type WireProgressSummary = Wire<Omit<Schemas['OnboardingProgressResponse'], 'user'>> & { user: Wire<Schemas['OnboardingUserSummary']> }
export type WireStepProgress = Wire<Schemas['StepProgressResponse']>
export type WireProgressDetail = Wire<Omit<Schemas['OnboardingProgressDetailResponse'], 'steps'>> & { steps: WireStepProgress[] }
export type WirePreset = Wire<Omit<Schemas['PresetCatalogResponse'], 'steps'>> & { steps: Wire<Schemas['PresetStepResponse']>[] }
export type WirePageMeta = Wire<Schemas['PageMeta']>
