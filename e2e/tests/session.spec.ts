import { expect, test } from '@playwright/test';
import { login, newUser, register } from './helpers';

test('logout, login again, and keep the server URL and theme across logout', async ({ page }) => {
  const user = newUser();
  await register(page, user);

  // Settings → choose the dark theme.
  await page.getByRole('link', { name: 'Settings' }).first().click();
  await page.getByRole('button', { name: 'Dark', exact: true }).click();
  await expect(page.locator('html')).toHaveClass(/dark/);

  // A configured server address (what the native app stores) must also survive logout.
  await page.evaluate(() => localStorage.setItem('apiServerUrl', 'https://example.test'));

  await page.getByRole('button', { name: 'Sign out' }).click();
  await expect(page).toHaveURL(/\/login$/);

  expect(await page.evaluate(() => localStorage.getItem('accessToken'))).toBeNull();
  expect(await page.evaluate(() => localStorage.getItem('apiServerUrl'))).toBe('https://example.test');
  expect(await page.evaluate(() => localStorage.getItem('theme'))).toBe('dark');
  await expect(page.locator('html')).toHaveClass(/dark/);

  // Protected pages bounce to login while signed out.
  await page.goto('/collections');
  await expect(page).toHaveURL(/\/login$/);

  // The web build never talks to the stored address (it only gates native), so login works.
  await login(page, user);
  await expect(page.getByText(user.name)).toBeVisible();
  await expect(page.locator('html')).toHaveClass(/dark/);
});

test('wrong password is rejected and stays on the login page', async ({ page }) => {
  const user = newUser();
  await register(page, user);
  await page.getByRole('button', { name: 'Sign out' }).click();
  await page.getByPlaceholder('you@example.com').fill(user.email);
  await page.getByPlaceholder('••••••••').fill('definitely-wrong');
  await page.getByRole('button', { name: /sign in/i }).click();
  await expect(page).toHaveURL(/\/login$/);
  await expect(page.locator('.text-red-600').first()).toBeVisible();
});
