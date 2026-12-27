<script setup lang="ts">
import type { EquipmentType } from '~/types/equipment'

definePageMeta({ layout: 'team', middleware: 'auth' })
const { t } = useI18n()
const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const { canManageScope, loadPermissions } = useRoleAccess('team', teamSlug)
const { createEquipment } = useEquipmentApi()
const notification = useNotification()

const selectedEquipmentId = ref<number | null>(null)
const loading = ref(true)
const showCreateDialog = ref(false)
const saving = ref(false)
const listRef = ref<{ refresh: () => void } | null>(null)

const form = ref({
  name: '',
  quantity: 1,
  equipmentType: 'REUSABLE' as EquipmentType,
  category: '',
  description: '',
})

onGateOk(async () => {
  try {
    await loadPermissions()
  } finally {
    loading.value = false
  }
})

function openCreateDialog() {
  form.value = { name: '', quantity: 1, equipmentType: 'REUSABLE', category: '', description: '' }
  showCreateDialog.value = true
}

async function handleCreate() {
  if (!form.value.name.trim()) return
  saving.value = true
  try {
    await createEquipment('team', teamSlug, {
      name: form.value.name,
      quantity: form.value.quantity,
      equipmentType: form.value.equipmentType,
      category: form.value.category || undefined,
      description: form.value.description || undefined,
    })
    notification.success(t('teamBusiness.equipment.created'))
    showCreateDialog.value = false
    listRef.value?.refresh()
  } catch {
    notification.error(t('teamBusiness.equipment.create_failed'))
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
        <PageLoading v-if="loading" />
        <div v-else>
          <!-- デスクトップ: サイドパネルレイアウト -->
          <div class="flex gap-4">
            <div class="min-w-0 flex-1">
              <EquipmentList
                ref="listRef"
                scope-type="team"
                scope-not-found-on-denied
                :scope-id="teamSlug"
                :can-manage="canManageScope"
                @select="selectedEquipmentId = $event.id"
                @create="openCreateDialog"
              />
            </div>
            <!-- デスクトップのみサイドパネル表示 -->
            <aside class="hidden w-80 shrink-0 lg:block">
              <EquipmentTrending :team-id="teamSlug" />
            </aside>
          </div>
          <!-- モバイル・タブレット: 下部表示 -->
          <div class="mt-4 lg:hidden">
            <EquipmentTrending :team-id="teamSlug" />
          </div>

          <EquipmentDetail v-if="selectedEquipmentId !== null" scope-type="team" :scope-id="teamSlug" :equipment-id="selectedEquipmentId" :can-manage="canManageScope" @changed="listRef?.refresh()" @close="selectedEquipmentId = null; listRef?.refresh()" />

          <Dialog v-model:visible="showCreateDialog" modal :header="$t('teamBusiness.equipment.form.title')" :style="{ width: '28rem' }">
            <div class="flex flex-col gap-4 py-2">
              <div class="flex flex-col gap-1">
                <label class="text-sm font-medium">{{ $t('teamBusiness.equipment.form.name') }} <span class="text-red-500">*</span></label>
                <InputText v-model="form.name" :placeholder="$t('teamBusiness.equipment.form.name_placeholder')" class="w-full" />
              </div>
              <div class="grid grid-cols-2 gap-3">
                <div class="flex flex-col gap-1">
                  <label class="text-sm font-medium">{{ $t('teamBusiness.equipment.form.quantity') }} <span class="text-red-500">*</span></label>
                  <InputNumber v-model="form.quantity" :min="1" class="w-full" />
                </div>
                <div class="flex flex-col gap-1">
                  <label class="text-sm font-medium">{{ $t('teamBusiness.equipment.form.type') }}</label>
                  <Select
                    v-model="form.equipmentType"
                    :options="[
                      { label: $t('teamBusiness.equipment.type.REUSABLE'), value: 'REUSABLE' },
                      { label: $t('teamBusiness.equipment.type.CONSUMABLE'), value: 'CONSUMABLE' },
                    ]"
                    option-label="label"
                    option-value="value"
                    class="w-full"
                  />
                </div>
              </div>
              <div class="flex flex-col gap-1">
                <label class="text-sm font-medium">{{ $t('teamBusiness.equipment.form.category') }}</label>
                <InputText v-model="form.category" :placeholder="$t('teamBusiness.equipment.form.category_placeholder')" class="w-full" />
              </div>
              <div class="flex flex-col gap-1">
                <label class="text-sm font-medium">{{ $t('teamBusiness.common.description') }}</label>
                <Textarea v-model="form.description" rows="2" class="w-full" />
              </div>
            </div>
            <template #footer>
              <Button :label="$t('button.cancel')" text :disabled="saving" @click="showCreateDialog = false" />
              <Button :label="$t('teamBusiness.common.register')" icon="pi pi-check" :loading="saving" @click="handleCreate" />
            </template>
          </Dialog>
        </div>
    </template>
  </div>
</template>
