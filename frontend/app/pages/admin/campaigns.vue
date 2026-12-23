<script setup lang="ts">
import type {
  DiscountCampaignResponse, CampaignCouponResponse, CampaignStatus,
  DiscountType, CampaignTarget, CouponUsageResponse,
} from '~/types/campaign'

definePageMeta({ middleware: ['auth', 'system-admin'] })

const campaignApi = useCampaignApi()
const { t, locale } = useI18n()
const { success, error: showError } = useNotification()
const { formatDate, formatDateTime } = useDatetime()

const activeTab = ref('campaigns')
const loading = ref(false)
const campaigns = ref<DiscountCampaignResponse[]>([])

const showCampaignDialog = ref(false)
const campaignSubmitting = ref(false)
const campaignForm = ref({
  name: '', description: '', discountType: 'PERCENTAGE' as DiscountType,
  discountValue: 10, target: 'ALL' as CampaignTarget,
  targetModuleId: '', targetPackageId: '', startDate: '', endDate: '',
})
const discountTypeOptions = computed(() => [
  { label: t('admin_ads.discount_campaigns.discount_percentage'), value: 'PERCENTAGE' },
  { label: t('admin_ads.discount_campaigns.discount_fixed'), value: 'FIXED_AMOUNT' },
])
const targetOptions = computed(() => [
  { label: t('admin_ads.discount_campaigns.target_all'), value: 'ALL' },
  { label: t('admin_ads.discount_campaigns.target_module_option'), value: 'MODULE' },
  { label: t('admin_ads.discount_campaigns.target_package_option'), value: 'PACKAGE' },
])

const selectedCampaignId = ref<number | null>(null)
const coupons = ref<CampaignCouponResponse[]>([])
const couponsLoading = ref(false)
const showCouponDialog = ref(false)
const couponSubmitting = ref(false)
const couponForm = ref({ code: '', maxRedemptions: '' })

const showUsageDialog = ref(false)
const usageList = ref<CouponUsageResponse[]>([])
const usageLoading = ref(false)

async function loadCampaigns() {
  loading.value = true
  try { campaigns.value = (await campaignApi.getCampaigns()).data }
  catch { showError(t('admin_ads.discount_campaigns.load_failed')) }
  finally { loading.value = false }
}

async function loadCoupons() {
  if (!selectedCampaignId.value) return
  couponsLoading.value = true
  try { coupons.value = (await campaignApi.getCampaignCoupons(selectedCampaignId.value)).data }
  catch { showError(t('admin_ads.discount_campaigns.coupons_load_failed')) }
  finally { couponsLoading.value = false }
}

function openCampaignDialog() {
  campaignForm.value = {
    name: '', description: '', discountType: 'PERCENTAGE', discountValue: 10,
    target: 'ALL', targetModuleId: '', targetPackageId: '', startDate: '', endDate: '',
  }
  showCampaignDialog.value = true
}

async function submitCampaign() {
  const f = campaignForm.value
  if (!f.name || !f.startDate || !f.endDate) return
  campaignSubmitting.value = true
  try {
    await campaignApi.createCampaign({
      name: f.name, description: f.description || undefined,
      discountType: f.discountType, discountValue: f.discountValue, target: f.target,
      targetModuleId: f.targetModuleId || undefined,
      targetPackageId: f.targetPackageId || undefined,
      startDate: f.startDate, endDate: f.endDate,
    })
    success(t('admin_ads.discount_campaigns.created'))
    showCampaignDialog.value = false
    loadCampaigns()
  } catch { showError(t('admin_ads.discount_campaigns.create_failed')) }
  finally { campaignSubmitting.value = false }
}

async function handleDelete(id: number) {
  try { await campaignApi.deleteCampaign(id); success(t('admin_ads.discount_campaigns.deleted')); loadCampaigns() }
  catch { showError(t('admin_ads.discount_campaigns.delete_failed')) }
}

function selectForCoupons(id: number) {
  selectedCampaignId.value = id
  activeTab.value = 'coupons'
  loadCoupons()
}

async function submitCoupon() {
  if (!selectedCampaignId.value || !couponForm.value.code) return
  couponSubmitting.value = true
  try {
    await campaignApi.createCampaignCoupon(selectedCampaignId.value, {
      code: couponForm.value.code,
      maxRedemptions: couponForm.value.maxRedemptions ? Number(couponForm.value.maxRedemptions) : undefined,
    })
    success(t('admin_ads.discount_campaigns.coupon_issued'))
    showCouponDialog.value = false
    loadCoupons()
  } catch { showError(t('admin_ads.discount_campaigns.coupon_issue_failed')) }
  finally { couponSubmitting.value = false }
}

async function viewUsage(couponId: number) {
  if (!selectedCampaignId.value) return
  usageLoading.value = true
  showUsageDialog.value = true
  try { usageList.value = (await campaignApi.getCouponUsage(selectedCampaignId.value, couponId)).data }
  catch { showError(t('admin_ads.discount_campaigns.usage_load_failed')) }
  finally { usageLoading.value = false }
}

const statusMap = computed<Record<CampaignStatus, { label: string; severity: string }>>(() => ({
  DRAFT: { label: t('admin_ads.discount_campaigns.status_draft'), severity: 'secondary' },
  ACTIVE: { label: t('admin_ads.discount_campaigns.status_active'), severity: 'success' },
  PAUSED: { label: t('admin_ads.discount_campaigns.status_paused'), severity: 'warning' },
  ENDED: { label: t('admin_ads.discount_campaigns.status_ended'), severity: 'info' },
  CANCELLED: { label: t('admin_ads.discount_campaigns.status_cancelled'), severity: 'danger' },
}))
function discountLabel(type: DiscountType, v: number) {
  return type === 'PERCENTAGE' ? `${v}%` : t('admin_ads.discount_campaigns.amount_yen', { amount: v.toLocaleString(locale.value) })
}
const targetMap = computed<Record<CampaignTarget, string>>(() => ({ ALL: t('admin_ads.discount_campaigns.target_all'), MODULE: t('admin_ads.discount_campaigns.target_module'), PACKAGE: t('admin_ads.discount_campaigns.target_package') }))

onMounted(loadCampaigns)
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <PageHeader :title="$t('admin_ads.discount_campaigns.title')" />
    <PageLoading v-if="loading" />
    <template v-else>
      <Tabs v-model:value="activeTab">
        <TabList>
          <Tab value="campaigns">{{ $t('admin_ads.discount_campaigns.tab_campaigns') }}</Tab>
          <Tab value="coupons">{{ $t('admin_ads.discount_campaigns.tab_coupons') }}</Tab>
        </TabList>
        <TabPanels>
          <TabPanel value="campaigns">
            <div class="mb-3 flex justify-end">
              <Button :label="$t('admin_ads.discount_campaigns.create_new')" icon="pi pi-plus" @click="openCampaignDialog" />
            </div>
            <DataTable :value="campaigns" data-key="id" striped-rows>
              <template #empty>
                <div class="py-12 text-center"><p class="text-surface-400">{{ $t('admin_ads.discount_campaigns.empty') }}</p></div>
              </template>
              <Column field="name" :header="$t('admin_ads.discount_campaigns.name')" />
              <Column :header="$t('label.status')" style="width: 110px">
                <template #body="{ data }">
                  <Tag :value="statusMap[data.status as CampaignStatus]?.label ?? data.status" :severity="statusMap[data.status as CampaignStatus]?.severity ?? 'secondary'" />
                </template>
              </Column>
              <Column :header="$t('admin_ads.discount_campaigns.column_discount')" style="width: 110px">
                <template #body="{ data }"><span class="text-sm font-medium">{{ discountLabel(data.discountType, data.discountValue) }}</span></template>
              </Column>
              <Column :header="$t('admin_ads.discount_campaigns.target')" style="width: 100px">
                <template #body="{ data }"><span class="text-sm">{{ targetMap[data.target as CampaignTarget] ?? data.target }}</span></template>
              </Column>
              <Column :header="$t('admin_ads.discount_campaigns.column_period')" style="width: 220px">
                <template #body="{ data }"><span class="text-sm">{{ $t('admin_ads.discount_campaigns.period_range', { from: formatDate(data.startDate), until: formatDate(data.endDate) }) }}</span></template>
              </Column>
              <Column :header="$t('label.actions')" style="width: 170px">
                <template #body="{ data }">
                  <div class="flex gap-1">
                    <Button :label="$t('admin_ads.discount_campaigns.tab_coupons')" size="small" severity="info" outlined @click="selectForCoupons(data.id)" />
                    <Button v-tooltip="$t('button.delete')" icon="pi pi-trash" size="small" severity="danger" text @click="handleDelete(data.id)" />
                  </div>
                </template>
              </Column>
            </DataTable>
          </TabPanel>

          <TabPanel value="coupons">
            <div v-if="!selectedCampaignId" class="py-12 text-center">
              <p class="text-surface-400">{{ $t('admin_ads.discount_campaigns.select_campaign') }}</p>
            </div>
            <template v-else>
              <div class="mb-3 flex items-center justify-between">
                <span class="text-sm text-surface-500">{{ $t('admin_ads.discount_campaigns.campaign_id') }} {{ selectedCampaignId }}</span>
                <Button :label="$t('admin_ads.discount_campaigns.issue_coupon')" icon="pi pi-plus" @click="couponForm = { code: '', maxRedemptions: '' }; showCouponDialog = true" />
              </div>
              <PageLoading v-if="couponsLoading" />
              <DataTable v-else :value="coupons" data-key="id" striped-rows>
                <template #empty>
                  <div class="py-12 text-center"><p class="text-surface-400">{{ $t('admin_ads.discount_campaigns.coupons_empty') }}</p></div>
                </template>
                <Column field="code" :header="$t('admin_ads.discount_campaigns.column_code')" />
                <Column :header="$t('admin_ads.discount_campaigns.column_usage')" style="width: 140px">
                  <template #body="{ data }"><span class="text-sm">{{ data.currentRedemptions }} / {{ data.maxRedemptions ?? $t('admin_ads.discount_campaigns.unlimited') }}</span></template>
                </Column>
                <Column :header="$t('admin_ads.discount_campaigns.column_state')" style="width: 90px">
                  <template #body="{ data }"><Tag :value="data.isActive ? $t('admin_ads.discount_campaigns.coupon_active') : $t('admin_ads.discount_campaigns.coupon_inactive')" :severity="data.isActive ? 'success' : 'secondary'" /></template>
                </Column>
                <Column :header="$t('admin_ads.discount_campaigns.column_issued_at')" style="width: 140px">
                  <template #body="{ data }"><span class="text-sm">{{ formatDate(data.createdAt) }}</span></template>
                </Column>
                <Column :header="$t('label.actions')" style="width: 110px">
                  <template #body="{ data }"><Button :label="$t('admin_ads.discount_campaigns.usage_history')" size="small" severity="secondary" outlined @click="viewUsage(data.id)" /></template>
                </Column>
              </DataTable>
            </template>
          </TabPanel>
        </TabPanels>
      </Tabs>
    </template>

    <!-- Campaign Create -->
    <Dialog v-model:visible="showCampaignDialog" :header="$t('admin_ads.discount_campaigns.create_dialog_title')" :style="{ width: '560px' }" modal :draggable="false">
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.discount_campaigns.name') }} <span class="text-red-500">*</span></label>
          <InputText v-model="campaignForm.name" class="w-full" :placeholder="$t('admin_ads.discount_campaigns.name_placeholder')" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.discount_campaigns.description') }}</label>
          <Textarea v-model="campaignForm.description" class="w-full" rows="2" :placeholder="$t('admin_ads.discount_campaigns.description_placeholder')" />
        </div>
        <div class="grid grid-cols-2 gap-3">
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.discount_campaigns.discount_type') }}</label>
            <Select v-model="campaignForm.discountType" :options="discountTypeOptions" option-label="label" option-value="value" class="w-full" />
          </div>
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.discount_campaigns.discount_value') }}</label>
            <InputNumber v-model="campaignForm.discountValue" :min="1" class="w-full" />
          </div>
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.discount_campaigns.target') }}</label>
          <Select v-model="campaignForm.target" :options="targetOptions" option-label="label" option-value="value" class="w-full" />
        </div>
        <div v-if="campaignForm.target === 'MODULE'">
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.discount_campaigns.module_id') }}</label>
          <InputText v-model="campaignForm.targetModuleId" class="w-full" :placeholder="$t('admin_ads.discount_campaigns.module_id_placeholder')" />
        </div>
        <div v-if="campaignForm.target === 'PACKAGE'">
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.discount_campaigns.package_id') }}</label>
          <InputText v-model="campaignForm.targetPackageId" class="w-full" :placeholder="$t('admin_ads.discount_campaigns.package_id_placeholder')" />
        </div>
        <div class="grid grid-cols-2 gap-3">
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.discount_campaigns.start_date') }} <span class="text-red-500">*</span></label>
            <InputText v-model="campaignForm.startDate" type="date" class="w-full" />
          </div>
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.discount_campaigns.end_date') }} <span class="text-red-500">*</span></label>
            <InputText v-model="campaignForm.endDate" type="date" class="w-full" />
          </div>
        </div>
      </div>
      <template #footer>
        <Button :label="$t('button.cancel')" severity="secondary" text @click="showCampaignDialog = false" />
        <Button :label="$t('admin_ads.discount_campaigns.create_submit')" icon="pi pi-check" :loading="campaignSubmitting" :disabled="!campaignForm.name || !campaignForm.startDate || !campaignForm.endDate" @click="submitCampaign" />
      </template>
    </Dialog>

    <!-- Coupon Create -->
    <Dialog v-model:visible="showCouponDialog" :header="$t('admin_ads.discount_campaigns.issue_dialog_title')" :style="{ width: '440px' }" modal :draggable="false">
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.discount_campaigns.coupon_code') }} <span class="text-red-500">*</span></label>
          <InputText v-model="couponForm.code" class="w-full" :placeholder="$t('admin_ads.discount_campaigns.coupon_code_placeholder')" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.discount_campaigns.max_redemptions') }}</label>
          <InputText v-model="couponForm.maxRedemptions" type="number" class="w-full" :placeholder="$t('admin_ads.discount_campaigns.max_redemptions_placeholder')" />
        </div>
      </div>
      <template #footer>
        <Button :label="$t('button.cancel')" severity="secondary" text @click="showCouponDialog = false" />
        <Button :label="$t('admin_ads.discount_campaigns.issue_submit')" icon="pi pi-check" :loading="couponSubmitting" :disabled="!couponForm.code" @click="submitCoupon" />
      </template>
    </Dialog>

    <!-- Usage -->
    <Dialog v-model:visible="showUsageDialog" :header="$t('admin_ads.discount_campaigns.usage_dialog_title')" :style="{ width: '520px' }" modal :draggable="false">
      <PageLoading v-if="usageLoading" />
      <DataTable v-else :value="usageList" data-key="id" striped-rows>
        <template #empty><div class="py-8 text-center"><p class="text-surface-400">{{ $t('admin_ads.discount_campaigns.usage_empty') }}</p></div></template>
        <Column field="userDisplayName" :header="$t('admin_ads.discount_campaigns.column_user')" />
        <Column :header="$t('admin_ads.discount_campaigns.column_redeemed_at')" style="width: 180px">
          <template #body="{ data }"><span class="text-sm">{{ formatDateTime(data.redeemedAt) }}</span></template>
        </Column>
      </DataTable>
    </Dialog>
  </div>
</template>
