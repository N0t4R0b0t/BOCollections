import { expect, type Locator, type Page } from '@playwright/test';

export const PASSWORD = 'e2e-password-1';

export interface TestUser {
  name: string;
  email: string;
}

/** A unique user per call, so tests never collide on the shared database. */
export function newUser(): TestUser {
  const id = `${Date.now().toString(36)}${Math.random().toString(36).slice(2, 6)}`;
  return { name: `E2E ${id}`, email: `e2e-${id}@example.com` };
}

export async function register(page: Page, user: TestUser): Promise<void> {
  await page.goto('/register');
  await page.getByPlaceholder('Your name').fill(user.name);
  await page.getByPlaceholder('you@example.com').fill(user.email);
  await page.getByPlaceholder('Min 8 characters').fill(PASSWORD);
  await page.getByRole('button', { name: 'Create account' }).click();
  await expect(page).toHaveURL(/\/collections$/);
}

export async function login(page: Page, user: TestUser): Promise<void> {
  await page.getByPlaceholder('you@example.com').fill(user.email);
  await page.getByPlaceholder('••••••••').fill(PASSWORD);
  await page.getByRole('button', { name: /sign in/i }).click();
  await expect(page).toHaveURL(/\/collections$/);
}

export async function createCollection(page: Page, name: string): Promise<void> {
  await page.getByRole('button', { name: 'New collection' }).click();
  await page.getByPlaceholder('Collection name').fill(name);
  await page.getByRole('button', { name: 'Create', exact: true }).click();
  await expect(page.getByRole('heading', { name, level: 3 })).toBeVisible();
}

/**
 * The form labels are not associated with their inputs (no htmlFor / nesting), so getByLabel
 * cannot be used. This finds the control inside the same wrapper div as the label text.
 */
export function formField(page: Page, labelText: string, control: 'input' | 'select' = 'input'): Locator {
  return page
    .locator('div')
    .filter({ has: page.locator(`> label:text-is("${labelText}")`) })
    .last()
    .locator(control)
    .first();
}
