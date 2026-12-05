<script setup lang="ts">
/**
 * 旧「通報・モデレーション」一覧。通報の確認・対応は /admin/reports に一本化した（CMP-260924-0011）。
 * 履歴を汚さない replace で、未対応（PENDING）に絞り込んだ状態の /admin/reports へ転送する。
 * 認可は middleware（auth → system-admin）が先に判定するため、SYSTEM_ADMIN 以外はここへ到達しない。
 */
definePageMeta({ middleware: ['auth', 'system-admin'] })

await navigateTo({ path: '/admin/reports', query: { status: 'PENDING' } }, { replace: true })
</script>

<template>
  <PageLoading size="40px" />
</template>
