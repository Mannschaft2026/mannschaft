import type { FormTemplateResponse } from '~/types/form'

/** 締切を過ぎたか（端末の時計）。表示と画面の案内だけに使う。保存・提出の可否はサーバーが決める。 */
export function isDeadlinePassed(template: FormTemplateResponse): boolean {
  const deadline = template.timeline?.deadline
  return !!deadline && new Date(deadline).getTime() < Date.now()
}
