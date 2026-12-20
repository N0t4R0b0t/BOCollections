import { expect, test } from '@playwright/test';
import { createCollection, formField, newUser, register } from './helpers';

// One user walks the whole catalogue flow; the steps depend on each other, so they run serially
// in one browser context/page.
test.describe.serial('catalogue golden path', () => {
  const user = newUser();
  const suffix = Date.now().toString(36);
  const bookTitle = `E2E Dune ${suffix}`;
  const vinylTitle = `E2E Kind of Blue ${suffix}`;
  const collectionName = `E2E Shelf ${suffix}`;
  let page: import('@playwright/test').Page;

  test.beforeAll(async ({ browser }) => {
    page = await (await browser.newContext()).newPage();
  });
  test.afterAll(async () => {
    await page.context().close();
  });

  test('register lands on an empty collections page', async () => {
    await register(page, user);
    await expect(page.getByRole('heading', { name: 'Collections', level: 1 })).toBeVisible();
    await expect(page.getByText(user.name)).toBeVisible();
  });

  test('create a collection', async () => {
    await createCollection(page, collectionName);
    await expect(page.getByText('0 items')).toBeVisible();
  });

  test('add two items manually through the item form', async () => {
    await page.goto('/items/new');
    await expect(page.getByRole('heading', { name: 'Add item to catalogue' })).toBeVisible();

    // Defaults to the first category (Print / Book).
    await formField(page, 'Title *').fill(bookTitle);
    await formField(page, 'Subtitle').fill('Frank Herbert');
    await formField(page, 'Publisher / Label / Studio').fill('Chilton Books');
    await formField(page, 'Release year').fill('1965');
    await page.getByRole('button', { name: 'Add to catalogue' }).click();
    await expect(page).toHaveURL(/\/items\/\d+$/);
    await expect(page.getByRole('heading', { name: bookTitle, level: 1 })).toBeVisible();

    await page.goto('/items/new');
    await formField(page, 'Category', 'select').selectOption({ label: 'Audio' });
    await formField(page, 'Format', 'select').selectOption('Vinyl LP');
    await formField(page, 'Title *').fill(vinylTitle);
    await formField(page, 'Publisher / Label / Studio').fill('Columbia');
    await formField(page, 'Release year').fill('1959');
    await page.getByRole('button', { name: 'Add to catalogue' }).click();
    await expect(page.getByRole('heading', { name: vinylTitle, level: 1 })).toBeVisible();
  });

  test('find items in the catalogue with search and filters, open detail', async () => {
    await page.goto('/items');
    const rows = page.locator('a[href^="/items/"]').filter({ hasText: /E2E / });

    // Free-text search narrows to one.
    await page.getByPlaceholder(/Search by title/).fill(`Dune ${suffix}`);
    await page.getByRole('button', { name: 'Search' }).click();
    await expect(rows).toHaveCount(1);
    await expect(rows.first()).toContainText(bookTitle);

    // Category filter (the selects have no accessible name, so locate by their "Any category" option).
    await page.getByPlaceholder(/Search by title/).fill(suffix);
    await page.getByRole('button', { name: 'Search' }).click();
    await expect(rows).toHaveCount(2);
    const category = page.locator('select').filter({ has: page.locator('option', { hasText: 'Any category' }) });
    await category.selectOption({ label: 'Audio' });
    await expect(rows).toHaveCount(1);
    await expect(rows.first()).toContainText(vinylTitle);
    await expect(page).toHaveURL(/category=AUDIO/);

    // Clear filters brings the other item back.
    await page.getByRole('button', { name: 'Clear' }).click();
    await expect(rows).toHaveCount(2);

    // Nothing matches a nonsense query.
    await page.getByPlaceholder(/Search by title/).fill(`zzz-no-such-${suffix}`);
    await page.getByRole('button', { name: 'Search' }).click();
    await expect(page.getByText('No items found')).toBeVisible();

    // Open detail from the list.
    await page.getByPlaceholder(/Search by title/).fill(`Dune ${suffix}`);
    await page.getByRole('button', { name: 'Search' }).click();
    await rows.first().click();
    await expect(page).toHaveURL(/\/items\/\d+$/);
    await expect(page.getByRole('heading', { name: bookTitle, level: 1 })).toBeVisible();
    await expect(page.getByText('Chilton Books')).toBeVisible();
    await expect(page.getByText('1965').first()).toBeVisible();
  });

  test('add a catalogue item to the collection', async () => {
    await page.goto('/collections');
    await page.getByRole('link', { name: new RegExp(collectionName) }).click();
    await page.getByRole('button', { name: 'Add item' }).click();
    await page.getByPlaceholder('Search the whole catalogue by title…').fill(`Dune ${suffix}`);
    await page.getByRole('button', { name: 'Search' }).click();
    await page.getByRole('button', { name: 'Add', exact: true }).click();
    await expect(page.getByRole('heading', { name: bookTitle, level: 3 })).toBeVisible();

    await page.goto('/collections');
    await expect(page.getByText('1 item', { exact: true })).toBeVisible();
  });

  test('collection settings: rename, then wishlist add and remove', async () => {
    await page.getByRole('link', { name: new RegExp(collectionName) }).click();
    await page.getByTitle('Collection settings').click();
    await expect(page.getByRole('heading', { name: `${collectionName} — Settings` })).toBeVisible();

    const renamed = `${collectionName} renamed`;
    await page.getByPlaceholder('Collection name').fill(renamed);
    await page.getByRole('button', { name: 'Save changes' }).click();
    await expect(page.getByText('Saved.')).toBeVisible();
    await expect(page.getByRole('heading', { name: `${renamed} — Settings` })).toBeVisible();

    await expect(page.getByText('Nothing on the wishlist yet.')).toBeVisible();
    const wish = `Neuromancer ${suffix}`;
    await page.getByPlaceholder('e.g. Harry Potter, Tom Hanks…').fill(wish);
    await page.getByPlaceholder('e.g. Harry Potter, Tom Hanks…').press('Enter');
    await expect(page.getByText(wish)).toBeVisible();
    await expect(page.getByText('Nothing on the wishlist yet.')).toBeHidden();

    // Persisted server-side: survives a reload.
    await page.reload();
    await expect(page.getByText(wish)).toBeVisible();

    await page.getByTitle('Remove from wishlist').click();
    await expect(page.getByText(wish)).toBeHidden();
    await expect(page.getByText('Nothing on the wishlist yet.')).toBeVisible();
  });
});
