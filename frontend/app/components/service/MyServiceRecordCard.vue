<script setup lang="ts">
import type { ServiceRecordResponse } from '~/types/service'
import { formatNumericLocalDate } from '~/utils/localDate'

/** マイサービス履歴の 1 件。本人が見るだけで、操作（リアクションなど）は置かない。 */
const props = defineProps<{ record: ServiceRecordResponse }>()

const { t, locale } = useI18n()

type CustomField = NonNullable<ServiceRecordResponse['customFields']>[number]

/** 複数選択の値は JSON 配列の文字列で届く。配列として読めない値（型を変える前に保存された値など）は、そのまま 1 つとして扱う。 */
function parseChoices(value: string): string[] {
  try {
    const parsed: unknown = JSON.parse(value)
    return Array.isArray(parsed) ? parsed.map(String) : [value]
  } catch {
    return [value]
  }
}

function displayValue({ fieldType, value }: CustomField): string {
  if (!value) return ''
  if (fieldType === 'MULTISELECT') return parseChoices(value).join(', ')
  if (fieldType === 'DATE') return formatNumericLocalDate(value, locale.value) || value
  if (fieldType === 'CHECKBOX' && value === 'true') return t('personal_pages.service_records.yes')
  if (fieldType === 'CHECKBOX' && value === 'false') return t('personal_pages.service_records.no')
  return value
}

/** 値のある項目だけを出す。 */
const fields = computed(() =>
  (props.record.customFields ?? [])
    .map(field => ({ id: field.fieldId, name: field.fieldName, value: displayValue(field) }))
    .filter(field => field.value !== ''))
const attachments = computed(() => props.record.attachments ?? [])
</script>

<template>
  <SectionCard data-testid="my-service-record">
    <div class="flex flex-wrap items-center justify-between gap-x-3 text-xs text-surface-500 dark:text-surface-300">
      <span v-if="record.teamName" class="min-w-0 break-words">{{ record.teamName }}</span>
      <time :datetime="record.serviceDate">{{ formatNumericLocalDate(record.serviceDate, locale) }}</time>
    </div>
    <h2 class="mt-1 break-words text-sm font-semibold">{{ record.title }}</h2>
    <p v-if="record.note" class="mt-1 whitespace-pre-wrap break-words text-sm text-surface-600 dark:text-surface-300">{{ record.note }}</p>

    <dl v-if="fields.length > 0" class="mt-3 space-y-1 text-sm">
      <div v-for="field in fields" :key="field.id" class="flex flex-wrap gap-x-2">
        <dt class="min-w-0 break-words text-surface-500 dark:text-surface-300">{{ field.name }}</dt>
        <dd class="min-w-0 whitespace-pre-wrap break-words">{{ field.value }}</dd>
      </div>
    </dl>

    <div v-if="attachments.length > 0" class="mt-3">
      <h3 class="text-xs text-surface-500 dark:text-surface-300">{{ $t('personal_pages.service_records.attachments') }}</h3>
      <ul>
        <li v-for="file in attachments" :key="file.id">
          <a
            v-if="file.downloadUrl"
            :href="file.downloadUrl"
            target="_blank"
            rel="noopener noreferrer"
            class="inline-flex min-h-11 min-w-11 max-w-full items-center text-sm text-primary underline"
          >
            <span class="min-w-0 break-all">{{ file.fileName }}</span>
          </a>
          <span v-else class="flex min-h-11 items-center text-sm"><span class="min-w-0 break-all">{{ file.fileName }}</span></span>
        </li>
      </ul>
    </div>
  </SectionCard>
</template>
