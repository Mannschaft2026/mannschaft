import { z } from 'zod'
import type { FormFieldType } from '~/types/form'
import { validateOptions } from '~/utils/formOptions'

/** フォームテンプレート編集の検証（CMP-261226-0551）。 */

const CHOICE_TYPES: FormFieldType[] = ['SELECT', 'RADIO', 'MULTI_SELECT']
export const isChoiceType = (type: FormFieldType) => CHOICE_TYPES.includes(type)

export function createFormTemplateSchema(t: (key: string) => string) {
  const field = z.object({
    uid: z.number(),
    fieldKey: z.string(),
    fieldLabel: z.string(),
    fieldType: z.custom<FormFieldType>(),
    isRequired: z.boolean(),
    sortOrder: z.number(),
    autoFillKey: z.string().nullable(),
    placeholder: z.string(),
    options: z.array(z.string()),
    optionsBroken: z.boolean(),
    /** 読み込んだときの種類と選択肢の原文。種類を変えていない非選択式の項目は原文を返す。 */
    originalType: z.custom<FormFieldType | null>(),
    originalOptionsJson: z.string().nullable(),
  }).superRefine((row, ctx) => {
    if (!row.fieldLabel.trim()) {
      ctx.addIssue({ code: 'custom', path: ['fieldLabel'], message: t('forms.editor.label_required') })
    }
    if (isChoiceType(row.fieldType)) {
      const invalid = validateOptions(row.options)
      if (invalid) ctx.addIssue({ code: 'custom', path: ['options'], message: t(`forms.editor.options_${invalid}`) })
    }
  })

  // 0 と空欄は「無制限」「未設定」。負の値だけを止める。
  const count = z.number().min(0, { error: () => t('forms.editor.min_one') }).nullable()

  return z.object({
    name: z.string().refine(value => !!value.trim(), { error: () => t('forms.editor.name_required') }),
    description: z.string(),
    requiresApproval: z.boolean(),
    allowEditAfterSubmit: z.boolean(),
    maxSubmissionsPerUser: count,
    targetCount: count,
    deadline: z.date().nullable(),
    fields: z.array(field).superRefine((rows, ctx) => {
      const keys = new Set<string>()
      rows.forEach((row, index) => {
        const key = row.fieldKey.trim()
        const message = !key ? 'forms.editor.key_required' : keys.has(key) ? 'forms.editor.key_duplicate' : null
        if (message) ctx.addIssue({ code: 'custom', path: [index, 'fieldKey'], message: t(message) })
        keys.add(key)
      })
    }),
  })
}

export type FormTemplateValues = z.infer<ReturnType<typeof createFormTemplateSchema>>
export type FormTemplateFieldValues = FormTemplateValues['fields'][number]
