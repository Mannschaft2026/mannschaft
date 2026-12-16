<script setup lang="ts">
import type {
  CampaignPerformanceResponse,
  CreativeComparisonResponse,
  BreakdownResponse,
} from '~/types/advertiser'

const { t } = useI18n()
const TABLE_PT = {
  table: {
    class: [
      'max-md:table-fixed max-md:[overflow-wrap:anywhere]',
      'max-md:[&_th]:!px-1 max-md:[&_td]:!px-1',
      'max-md:[&_th]:text-sm max-md:[&_td]:text-sm max-md:[&_th:first-child]:w-[32%]',
    ].join(' '),
  },
}

defineProps<{
  points: CampaignPerformanceResponse['points']
  creatives: CreativeComparisonResponse | null
  breakdown: BreakdownResponse | null
}>()
</script>

<template>
  <div class="min-w-0 break-words">
    <SectionCard v-if="points.length" :title="t('advertising.campaign_performance.daily')" class="mb-6">
      <DataTable :value="points" :rows="10" paginator :pt="TABLE_PT" striped-rows>
        <Column field="period" :header="t('advertising.campaign_performance.period')" />
        <Column field="impressions" :header="t('advertising.campaign_performance.impressions_column')" class="text-right">
          <template #body="{ data }">{{ data.impressions.toLocaleString() }}</template>
        </Column>
        <Column field="clicks" :header="t('advertising.campaign_performance.clicks_column')" class="text-right">
          <template #body="{ data }">{{ data.clicks.toLocaleString() }}</template>
        </Column>
        <Column field="ctr" :header="t('advertising.campaign_performance.ctr')">
          <template #body="{ data }">{{ data.ctr }}%</template>
        </Column>
        <Column field="cost" :header="t('advertising.campaign_performance.cost')" class="text-right">
          <template #body="{ data }">¥{{ data.cost.toLocaleString() }}</template>
        </Column>
      </DataTable>
    </SectionCard>

    <SectionCard v-if="creatives && creatives.creatives.length" :title="t('advertising.campaign_performance.creative_comparison')" class="mb-6">
      <Message v-if="creatives.winner" severity="success" :closable="false" class="mb-3">
        {{ t('advertising.campaign_performance.winner', { adId: creatives.winner.adId, reason: creatives.winner.reason }) }}
      </Message>
      <DataTable :value="creatives.creatives" :pt="TABLE_PT" striped-rows>
        <Column field="title" :header="t('advertising.campaign_performance.creative')" />
        <Column field="impressions" :header="t('advertising.campaign_performance.impressions_column')" class="text-right">
          <template #body="{ data }">{{ data.impressions.toLocaleString() }}</template>
        </Column>
        <Column field="clicks" :header="t('advertising.campaign_performance.clicks_column')" class="text-right">
          <template #body="{ data }">{{ data.clicks.toLocaleString() }}</template>
        </Column>
        <Column field="ctr" :header="t('advertising.campaign_performance.ctr')">
          <template #body="{ data }">{{ data.ctr }}%</template>
        </Column>
        <Column field="cost" :header="t('advertising.campaign_performance.cost')" class="text-right">
          <template #body="{ data }">¥{{ data.cost.toLocaleString() }}</template>
        </Column>
      </DataTable>
    </SectionCard>

    <SectionCard v-if="breakdown && breakdown.items.length" :title="t('advertising.campaign_performance.breakdown', { group: breakdown.breakdownBy })" class="mb-6">
      <DataTable :value="breakdown.items" :pt="TABLE_PT" striped-rows>
        <Column :header="t('advertising.campaign_performance.segment')">
          <template #body="{ data }">{{ data.prefecture || data.template || '-' }}</template>
        </Column>
        <Column field="impressions" :header="t('advertising.campaign_performance.impressions_column')" class="text-right">
          <template #body="{ data }">{{ data.impressions.toLocaleString() }}</template>
        </Column>
        <Column field="clicks" :header="t('advertising.campaign_performance.clicks_column')" class="text-right">
          <template #body="{ data }">{{ data.clicks.toLocaleString() }}</template>
        </Column>
        <Column field="ctr" :header="t('advertising.campaign_performance.ctr')">
          <template #body="{ data }">{{ data.ctr }}%</template>
        </Column>
        <Column field="cost" :header="t('advertising.campaign_performance.cost')" class="text-right">
          <template #body="{ data }">¥{{ data.cost.toLocaleString() }}</template>
        </Column>
      </DataTable>
    </SectionCard>
  </div>
</template>
