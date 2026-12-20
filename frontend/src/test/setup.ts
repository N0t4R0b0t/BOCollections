// Vitest setup: jest-dom matchers (toBeInTheDocument, ...) and a clean DOM/storage per test.
// Test files import describe/it/expect/vi from 'vitest' explicitly (no globals), so they
// type-check under tsconfig.app.json without extra "types" entries.
import '@testing-library/jest-dom/vitest';
import { cleanup } from '@testing-library/react';
import { afterEach } from 'vitest';

afterEach(() => {
  cleanup();
  localStorage.clear();
});
