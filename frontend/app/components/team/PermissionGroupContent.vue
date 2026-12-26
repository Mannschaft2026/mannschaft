<script setup lang="ts">
/**
 * 同意の対象になる権限グループの内容（陣 A4-7 T8a。CMP-261217-2355）。同意を求める箇所は、これで内容をその場に出す。
 * `previous` は前に同意した（見た）内容の指紋で、渡せば差分も出す。
 */
import { groupContentChange } from '~/utils/permissionGroupFingerprint'
import { permissionLabel, targetRoleLabel } from '~/utils/permissionLabel'

const props = defineProps<{
  group: { id: number, name: string }
  previous?: string
  /** この画面では名前を出さない権限（含まれていれば「表示できない」と出す）。 */
  hideNames?: readonly string[]
}>()

const { t } = useI18n()
const change = computed(() => groupContentChange(props.previous, props.group, props.hideNames))
const labels = (codes: readonly string[]) => codes.map(code => permissionLabel(t, code)).join(', ')
</script>

<template>
  <details open class="rounded-lg bg-surface-50 p-2 text-xs dark:bg-surface-800" :data-testid="`pg-content-${group.id}`">
    <summary class="cursor-pointer font-medium">
      {{ t('teamAffiliations.group_content.title', { name: group.name }) }}
    </summary>
    <p v-if="change.name" :data-testid="`pg-content-name-${group.id}`">
      {{ t('teamAffiliations.group_content.name_changed', { before: change.name[0], after: change.name[1] }) }}
    </p>
    <p v-if="change.targetRole" :data-testid="`pg-content-role-${group.id}`">
      {{ t('teamAffiliations.group_content.role_changed', { before: targetRoleLabel(t, change.targetRole[0]), after: targetRoleLabel(t, change.targetRole[1]) }) }}
    </p>
    <p v-if="change.added.length > 0" class="text-green-700 dark:text-green-400" :data-testid="`pg-content-added-${group.id}`">
      {{ t('teamAffiliations.group_content.added', { permissions: labels(change.added) }) }}
    </p>
    <p v-if="change.removed.length > 0" class="text-red-700 dark:text-red-400" :data-testid="`pg-content-removed-${group.id}`">
      {{ t('teamAffiliations.group_content.removed', { permissions: labels(change.removed) }) }}
    </p>
    <p v-if="change.current" :data-testid="`pg-content-current-${group.id}`">
      {{ change.current.length > 0
        ? t('teamAffiliations.group_content.current', { permissions: labels(change.current) })
        : t('teamAffiliations.group_content.none') }}
    </p>
    <p v-else :data-testid="`pg-content-unknown-${group.id}`">
      {{ t('teamAffiliations.group_content.unknown') }}
    </p>
    <p v-if="change.hidden" class="text-amber-600" :data-testid="`pg-content-hidden-${group.id}`">
      {{ t('teamAffiliations.group_content.hidden') }}
    </p>
  </details>
</template>
