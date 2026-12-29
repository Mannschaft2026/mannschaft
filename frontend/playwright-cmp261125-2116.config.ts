import { defineConfig, devices } from '@playwright/test'
import base from './playwright-real.config'

// 共通setupはstorageStateをファイル保存するため使わない。認証情報はこの試験のメモリ内だけで扱う。
export default defineConfig({
  ...base,
  testDir: './tests',
  use: { ...base.use, trace: 'off', screenshot: 'off', video: 'off' },
  projects: [{
    name: 'chromium-real',
    use: { ...devices['Desktop Chrome'], storageState: { cookies: [], origins: [] } },
    testMatch: 'cmp-261125-2116-shift-mobile-entries.real.ts',
  }],
})
