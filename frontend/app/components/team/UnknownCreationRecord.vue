<script setup lang="ts">
/**
 * 反映されたか分からない作成・複製の 1 件（陣 A4-7 T8a。CMP-261217-2355）。どれを消すか選べるように、送ったときの
 * 対象ロールと権限を示す。一覧で確認できた記録は消えるので、出ている記録はまだ確認できていない。
 */
import type { UnknownCreation } from '~/composables/unknownCreations'
import { OUT_OF_SCOPE_PERMISSION_NAMES } from '~/constants/permissionExtendedScope.generated'
import type { ExtendedScopeView } from '~/constants/extendedScopeView'
import { targetRoleLabel } from '~/utils/permissionLabel'

const props = defineProps<{
  record: UnknownCreation
  /** 画面の表示版（`PermissionGroupContent` と同じ）。 */
  view: ExtendedScopeView | null
  label: string
  dismissTestid: string
  disabled?: boolean
}>()
const emit = defineEmits<{ dismiss: [] }>()

const { t } = useI18n()
const featureFlags = useFeatureFlagStore()
/** 記録は画面が持つ写しなので、一覧の応答（BE が隠す）と同じように、開放が確かめられないときは範囲外の名前を外す。 */
const content = computed(() => {
  const open = featureFlags.closureState === 'open' && props.view === 'OPEN'
  const permissions = props.record.permissions.filter(name => open || !OUT_OF_SCOPE_PERMISSION_NAMES.includes(name))
  return {
    id: -props.record.id,
    name: props.record.name,
    targetRole: props.record.targetRole,
    permissions,
    restrictedByExtendedScope: permissions.length !== props.record.permissions.length,
  }
})
</script>

<template>
  <div class="space-y-1">
    <div class="flex items-center justify-between gap-2">
      <span>{{ label }}</span>
      <Button
        :label="t('teamAffiliations.unknown_outcome.dismiss')"
        size="small"
        text
        :disabled="disabled"
        :data-testid="dismissTestid"
        @click="emit('dismiss')"
      />
    </div>
    <p class="text-xs">
      {{ targetRoleLabel(t, record.targetRole) }} / {{ t('teamAffiliations.unknown_outcome.record_unconfirmed') }}
    </p>
    <PermissionGroupContent :group="content" :view="view" />
  </div>
</template>
