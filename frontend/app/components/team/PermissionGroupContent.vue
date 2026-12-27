<script setup lang="ts">
/**
 * 同意の対象になる権限グループの内容（陣 A4-7 T8a。CMP-261217-2355）。同意を求める箇所は、これで内容をその場に出す。
 * `previous` は前に同意した（見た）内容の指紋で、渡せば差分も出す。
 */
import { FILE_PERMISSION_NAMES, isFileSharingShown, type ExtendedScopeView } from '~/constants/extendedScopeView'
import { groupContentChange } from '~/utils/permissionGroupFingerprint'
import { permissionLabel, targetRoleLabel } from '~/utils/permissionLabel'

const props = defineProps<{
  group: { id: number, name: string }
  previous?: string
  /**
   * `group` を取った応答の表示版。必須（ファイル共有の名前を出すかを、ここだけで決める。出せないときは
   * 「表示できない」と出す）。
   */
  view: ExtendedScopeView | null
}>()

const { t } = useI18n()
const featureFlags = useFeatureFlagStore()
/** 閉鎖中と分かっているときだけ「提供していない機能」と言う。開閉が分からなければ、表示できないことだけを言う。 */
const hiddenKey = computed(() => featureFlags.closureState === 'closed' ? 'hidden' : 'hidden_unconfirmed')
const hideNames = computed(() => isFileSharingShown(featureFlags.closureState, props.view) ? [] : FILE_PERMISSION_NAMES)
const change = computed(() => groupContentChange(props.previous, props.group, hideNames.value))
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
    <p v-if="change.current && change.current.length > 0" :data-testid="`pg-content-current-${group.id}`">
      {{ t('teamAffiliations.group_content.current', { permissions: labels(change.current) }) }}
    </p>
    <!-- 「無い」と言い切るのは、隠れている権限が無いと分かるときだけ -->
    <p v-else-if="change.current && !change.hidden" :data-testid="`pg-content-current-${group.id}`">
      {{ t('teamAffiliations.group_content.none') }}
    </p>
    <p v-else-if="!change.current" :data-testid="`pg-content-unknown-${group.id}`">
      {{ t('teamAffiliations.group_content.unknown') }}
    </p>
    <p v-if="change.hidden" class="text-amber-600" :data-testid="`pg-content-hidden-${group.id}`">
      {{ t(`teamAffiliations.group_content.${hiddenKey}`) }}
    </p>
  </details>
</template>
