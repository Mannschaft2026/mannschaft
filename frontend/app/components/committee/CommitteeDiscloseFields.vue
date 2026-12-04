<script setup lang="ts">
import type { CommitteeDetail } from '~/types/committee'

/**
 * 委員会ごとに「委員でない組織メンバーへ見せる項目」を選ぶ 4 つのチェック（状態・活動期間・目的タグ・説明文）。
 *
 * 委員会名はいつも見える。公開範囲が NAME_AND_PURPOSE のときは目的タグと説明文が常に見えるため、
 * その 2 つはオンのまま変えられない表示にする（保存される値は変えない）。HIDDEN は非委員に何も見せないので
 * 欄ごと出さない。設立ダイアログと編集ダイアログで共用する。
 */
const props = defineProps<{
  /** 組織メンバーへの公開範囲。 */
  visibility: CommitteeDetail['visibilityToOrg']
  /** 各チェックの data-testid の接頭辞（例: `committee-create-disclose`）。末尾に `-status` 等が付く。 */
  testidPrefix: string
  /** 送信中などで全体を操作不可にする。 */
  disabled?: boolean
}>()

const discloseStatus = defineModel<boolean>('discloseStatus', { required: true })
const disclosePeriod = defineModel<boolean>('disclosePeriod', { required: true })
const disclosePurposeTag = defineModel<boolean>('disclosePurposeTag', { required: true })
const discloseDescription = defineModel<boolean>('discloseDescription', { required: true })

const { t } = useI18n()

/** NAME_AND_PURPOSE では目的タグと説明文が常に見える。 */
const alwaysOn = computed(() => props.visibility === 'NAME_AND_PURPOSE')
</script>

<template>
  <fieldset v-if="visibility !== 'HIDDEN'" class="flex flex-col gap-2" :data-testid="`${testidPrefix}-group`">
    <legend class="mb-1 block text-sm font-medium text-gray-700">
      {{ t('committee.disclose.title') }}
    </legend>
    <p class="text-xs text-gray-500">{{ t('committee.disclose.hint') }}</p>

    <label class="flex items-center gap-2 text-sm">
      <Checkbox
        v-model="discloseStatus"
        binary
        :disabled="disabled"
        :data-testid="`${testidPrefix}-status`"
      />
      {{ t('committee.disclose.status') }}
    </label>
    <label class="flex items-center gap-2 text-sm">
      <Checkbox
        v-model="disclosePeriod"
        binary
        :disabled="disabled"
        :data-testid="`${testidPrefix}-period`"
      />
      {{ t('committee.disclose.period') }}
    </label>
    <label class="flex items-center gap-2 text-sm">
      <Checkbox
        :model-value="alwaysOn || disclosePurposeTag"
        binary
        :disabled="disabled || alwaysOn"
        :data-testid="`${testidPrefix}-purpose-tag`"
        @update:model-value="disclosePurposeTag = $event"
      />
      {{ t('committee.disclose.purpose_tag') }}
    </label>
    <label class="flex items-center gap-2 text-sm">
      <Checkbox
        :model-value="alwaysOn || discloseDescription"
        binary
        :disabled="disabled || alwaysOn"
        :data-testid="`${testidPrefix}-description`"
        @update:model-value="discloseDescription = $event"
      />
      {{ t('committee.disclose.description') }}
    </label>
    <p v-if="alwaysOn" class="text-xs text-gray-500">{{ t('committee.disclose.always_on') }}</p>
  </fieldset>
</template>
