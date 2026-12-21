import { expect, type Page } from '@playwright/test'

export const PRICE_REVISIONS_PATH = '/api/v1/system-admin/billing/price-revisions'

/** JSTの壁時計で何分後かを datetime-local の形式で返す。 */
export function jstLocalAfterMinutes(minutes: number): string {
  const time = Math.ceil((Date.now() + minutes * 60_000) / 60_000) * 60_000
  return new Date(time + 9 * 3_600_000).toISOString().slice(0, 16)
}

export function toDisplay(local: string): string {
  return local.replaceAll('-', '/').replace('T', ' ')
}

export async function selectDropdown(page: Page, id: string, option: string | RegExp): Promise<void> {
  await page.locator(`#${id}`).click()
  await page.getByRole('option', { name: option, exact: typeof option === 'string' }).click()
}

export async function fillPriceRevisionCreateDialog(
  page: Page,
  fields: { productKey: string; scopeKind: string; effectiveFrom: string; amount: number; taxCode: RegExp },
): Promise<void> {
  await page.getByRole('button', { name: 'create-price-revision', exact: true }).click()
  const dialog = page.getByRole('dialog', { name: '価格改定を作成' })
  await expect(dialog).toBeVisible()
  await selectDropdown(page, 'pr-product-key', fields.productKey)
  await selectDropdown(page, 'pr-scope-kind', fields.scopeKind)
  await dialog.locator('#pr-effective-from').fill(fields.effectiveFrom)
  await selectDropdown(page, 'pr-tax-mode', 'EXCLUSIVE')
  const input = dialog.locator('#pr-input-amount input, input#pr-input-amount').first()
  await input.click()
  await input.pressSequentially(String(fields.amount))
  await input.press('Tab')
  // 税コードの選択肢は開始日時に対応するものだけが表示される。
  await selectDropdown(page, 'pr-tax-code', fields.taxCode)
}

export function priceRevisionPost(page: Page, path: string) {
  return page.waitForResponse(response =>
    response.request().method() === 'POST' && new URL(response.url()).pathname === path,
    { timeout: 120_000 },
  )
}

export async function submitPriceRevisionCreate(page: Page) {
  const created = priceRevisionPost(page, PRICE_REVISIONS_PATH)
  await page.getByRole('button', { name: 'submit-create-price-revision', exact: true }).click()
  return created
}

export async function acceptPriceRevisionConfirm(page: Page): Promise<void> {
  const dialog = page.locator('.p-confirmdialog, [role="alertdialog"]').first()
  await expect(dialog).toBeVisible()
  await dialog.locator('.p-button-danger, button.p-confirmdialog-accept-button').last().click()
}
