<script setup lang="ts">
import { escapeJsonLdForHtml } from '~/utils/escapeJsonLdForHtml'

const { t, locale } = useI18n()

definePageMeta({
  layout: 'landing',
  middleware: 'guest',
})

// 閉鎖中・閉鎖状態が未取得のあいだは、範囲外機能（決済など）に触れない説明文にする（OGP は SSR で出るので SSR の閉鎖状態で決まる）。
const scopeOpen = useExtendedScopeOpen()

useSeoMeta({
  title: () => t('landing.seo.title'),
  ogTitle: () => t('landing.seo.og_title'),
  description: () => t(scopeOpen.value ? 'landing.seo.description' : 'landing.seo.description_closed'),
  ogDescription: () => t(scopeOpen.value ? 'landing.seo.og_description' : 'landing.seo.og_description_closed'),
  ogType: 'website',
  ogLocale: () => locale.value,
  twitterCard: 'summary_large_image',
})

useHead({
  script: [
    {
      type: 'application/ld+json',
      // F21.1 セキュリティ（XSS 対策）: 現状は静的値のみだが、JSON-LD 注入箇所は
      // 一律で小なり記号をエスケープし、将来の動的化でもブレイクアウトを防ぐ。
      innerHTML: escapeJsonLdForHtml(JSON.stringify({
        '@context': 'https://schema.org',
        '@type': 'SoftwareApplication',
        'name': 'Mannschaft',
        'applicationCategory': 'BusinessApplication',
        'operatingSystem': 'Web',
        'offers': {
          '@type': 'Offer',
          'price': '0',
          'priceCurrency': 'JPY',
        },
      })),
    },
  ],
})
</script>

<template>
  <div>
    <!-- pageTransition out-in の制約により template 直下はこの <div> 1ノードのみ（コメントも置くと非要素根で遷移先が空白になる） -->
    <LpSectionNav />
    <LpHero />
    <LpSectionDivider />
    <LpScopeSection />
    <LpSectionDivider />
    <LpVision />
    <LpSectionDivider />
    <LpFeatureChips />
    <LpSectionDivider />
    <LpUseCaseRow />
    <LpSectionDivider />
    <LpPwaInstall />
    <LpSectionDivider />
    <LpTrustBadges />
    <LpSectionDivider />
    <LpFinalCta />
  </div>
</template>
