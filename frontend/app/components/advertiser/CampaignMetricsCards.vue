<script setup lang="ts">
import type { CampaignPerformanceResponse } from '~/types/advertiser'

const { t } = useI18n()

defineProps<{
  performance: CampaignPerformanceResponse
}>()
</script>

<template>
  <div class="min-w-0 break-words">
    <div class="mb-6 grid grid-cols-2 gap-4 lg:grid-cols-5">
      <SectionCard>
        <p class="text-sm text-surface-500">{{ t('advertising.campaign_performance.impressions') }}</p>
        <p class="text-2xl font-bold">
          {{ performance.summary.totalImpressions.toLocaleString() }}
        </p>
      </SectionCard>
      <SectionCard>
        <p class="text-sm text-surface-500">{{ t('advertising.campaign_performance.clicks') }}</p>
        <p class="text-2xl font-bold">{{ performance.summary.totalClicks.toLocaleString() }}</p>
      </SectionCard>
      <SectionCard>
        <p class="text-sm text-surface-500">{{ t('advertising.campaign_performance.ctr') }}</p>
        <p class="text-2xl font-bold">{{ performance.summary.avgCtr }}%</p>
      </SectionCard>
      <SectionCard>
        <p class="text-sm text-surface-500">{{ t('advertising.campaign_performance.spend') }}</p>
        <p class="text-2xl font-bold">¥{{ performance.summary.totalCost.toLocaleString() }}</p>
      </SectionCard>
      <SectionCard>
        <p class="text-sm text-surface-500">
          {{ performance.pricingModel === 'CPM' ? t('advertising.campaign_performance.average_cpm') : t('advertising.campaign_performance.average_cpc') }}
        </p>
        <p class="text-2xl font-bold">
          ¥{{
            (performance.pricingModel === 'CPM'
              ? performance.summary.avgCpm
              : performance.summary.avgCpc
            )?.toLocaleString() ?? '-'
          }}
        </p>
      </SectionCard>
    </div>

    <div
      v-if="performance.summary.conversions != null"
      class="mb-6 grid grid-cols-2 gap-4 lg:grid-cols-3"
    >
      <SectionCard>
        <p class="text-sm text-surface-500">{{ t('advertising.campaign_performance.conversions') }}</p>
        <p class="text-2xl font-bold">{{ performance.summary.conversions?.toLocaleString() }}</p>
      </SectionCard>
      <SectionCard>
        <p class="text-sm text-surface-500">{{ t('advertising.campaign_performance.cvr') }}</p>
        <p class="text-2xl font-bold">{{ performance.summary.conversionRate ?? '-' }}%</p>
      </SectionCard>
      <SectionCard>
        <p class="text-sm text-surface-500">{{ t('advertising.campaign_performance.cpa') }}</p>
        <p class="text-2xl font-bold">
          ¥{{ performance.summary.costPerConversion?.toLocaleString() ?? '-' }}
        </p>
      </SectionCard>
    </div>

    <SectionCard
      v-if="performance.benchmark"
      :title="t('advertising.campaign_performance.benchmark')"
      class="mb-6"
    >
      <div class="grid grid-cols-2 gap-4 lg:grid-cols-4">
        <div>
          <p class="text-sm text-surface-500">{{ t('advertising.campaign_performance.platform_average_ctr') }}</p>
          <p class="text-lg font-bold">{{ performance.benchmark.platformAvgCtr ?? '-' }}%</p>
        </div>
        <div>
          <p class="text-sm text-surface-500">{{ t('advertising.campaign_performance.your_ctr_percentile') }}</p>
          <p class="text-lg font-bold">{{ performance.benchmark.yourCtrPercentile ?? '-' }}%</p>
        </div>
        <div>
          <p class="text-sm text-surface-500">{{ t('advertising.campaign_performance.same_template_average_ctr') }}</p>
          <p class="text-lg font-bold">{{ performance.benchmark.sameTemplateAvgCtr ?? '-' }}%</p>
        </div>
        <div>
          <p class="text-sm text-surface-500">{{ t('advertising.campaign_performance.same_template_average_cpc') }}</p>
          <p class="text-lg font-bold">
            ¥{{ performance.benchmark.sameTemplateAvgCpc?.toLocaleString() ?? '-' }}
          </p>
        </div>
      </div>
    </SectionCard>
  </div>
</template>
