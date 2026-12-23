# F3 spike: TypeScript 7 evaluation

Branch `spike/F3-typescript7`, based on `2a1fdec`. Spike only: no TypeScript 7 upgrade is merged. The
`package.json`, lockfile and tsconfig changes made during the spike were reverted.

## Versions tested

| Tool | Version |
| --- | --- |
| TypeScript (baseline) | 5.9.3 |
| TypeScript 7 (`typescript@^7`, resolved) | 7.1.2 (`latest` dist-tag). `7.0.2` also exists. |
| TypeScript 6 (side-by-side check) | 6.0.3 |
| typescript-eslint | 8.76.0 (latest on npm) |
| Node | 26.15.1 |

TypeScript 7 ships a single `tsc` bin (`bin/tsc`). It is the native Go compiler, delivered through
platform optional dependencies (`@typescript/typescript-linux-x64` and others). There is no separate
`tsgo` bin in the package. Running `npx tsc -v` prints `7.1.2`.

## Timing (`npx tsc -b --force`, second run, `frontend/`)

| Setup | Result | Wall time |
| --- | --- | --- |
| TS 5.9.3, unmodified config | exit 0, 0 errors | 61.0 s |
| TS 7.1.2, unmodified config | exit 2, fails at config validation (TS5102, TS5090) | 2.7 s |
| TS 7.1.2, `baseUrl` removed and `paths` changed to `./src/*` | exit 0, 0 errors | 6.4 s |

The TS 7 result is about 9.5x faster than the baseline. To confirm the zero-error result is real, I added
a temporary file with `const x: number = "s"`. TS 7 reported `TS2322` for it, then I deleted the file.

Lint timing: TS 5.9 `npm run lint` passes in 45 s. TS 7 fails in 2.6 s (see below).

## New type errors

- Before the config fix: 2 errors, both configuration errors and no type checking run.
  - `tsconfig.app.json(20,5): TS5102` Option `baseUrl` has been removed.
  - `tsconfig.app.json(22,15): TS5090` Non-relative path `@/*` ... needs a leading `./`.
- After the config fix: 0 type errors across `tsconfig.app.json` and `tsconfig.node.json`.
- The project does not use the `@/` alias at all (zero `from '@/` imports in `src`, and Vite has no
  alias configured), so the path mapping is dead config and can simply be removed.

## typescript-eslint status: blocked

- `typescript-eslint@8.76.0` declares `peerDependencies.typescript: ">=4.8.4 <6.1.0"`, so TypeScript 7 is
  outside the supported range.
- Its entry point throws on TS 7 by design. `dist/index.js` checks `ts.versionMajorMinor` and throws
  `typescript-eslint does not support TS 7.0`. The error message points to tracking issue #10940 for
  TS >= 7.1 support and suggests running typescript-eslint through the TS 6 API.
- `npm run lint` on TS 7 exits 2 immediately, so ESLint cannot run at all. This is a hard failure, not a
  warning.
- npm also reports `ERESOLVE overriding peer dependency` and marks `typescript-eslint` as `invalid` in
  `npm ls`. The install still succeeds.
- TS 6.0.3 is inside the peer range. With TS 6.0.3, `npm run lint` exits 0.

## Build and tests on TS 7 (with the config fix applied)

- `npm run build` (`tsc -b && vite build`): exit 0 in 11.4 s. Vite builds all bundles.
- `npm test` (`vitest run`): exit 0. 10 test files and 101 tests pass in 26 s.
- Both pass, but `npm run lint` in CI would still fail, so CI would be blocked until lint is unblocked.

## TS 6.0.3 side-by-side (interim option)

- `tsc -b --force` on the original config: exit 2, `TS5101`. `baseUrl` is deprecated in TS 6 and stops
  working in TS 7. The message asks for `ignoreDeprecations: "6.0"`.
- With the same config fix as TS 7, `tsc -b` exits 0, 0 errors, and `npm run lint` exits 0.
- TS 6 timing was not measured.

## tsconfig changes needed for TS 7

Checked against `frontend/tsconfig.json`, `tsconfig.app.json` and `tsconfig.node.json`:

1. `tsconfig.app.json`: remove `"baseUrl": "."`. It is removed in TS 7 (TS5102).
2. `tsconfig.app.json`: change `"paths": {"@/*": ["src/*"]}` to `"@/*": ["./src/*"]`, or remove `paths`
   entirely since nothing uses it (TS5090). TS 7 resolves paths relative to the config file.
3. No other option is affected. `moduleResolution: bundler`, `target: ES2022`, `module: ESNext`,
   `isolatedModules`, `noUncheckedSideEffectImports` and `moduleDetection` all pass. No `node10`,
   `es5`, `downlevelIteration` or `esModuleInterop` settings appear in the repo.
4. `tsconfig.node.json`: no changes needed.
5. The root `tsconfig.json` (`files: []` with references) works. `tsc -b` builds both references.

## Recommendation

Wait. Do not upgrade to TypeScript 7 now. The compiler itself works: after the two tsconfig edits, the
project type-checks with zero errors, and `tsc -b` drops from 61 s to 6.4 s. But `typescript-eslint` 8.76.0 hard-throws on
any TypeScript 7 install, so `npm run lint` (which the P1 CI workflow runs) cannot pass. Keep TypeScript on 5.x in the meantime (Dependabot, which held major bumps back, has since been
removed). The upgrade
unblocks when typescript-eslint publishes a release that supports TypeScript 7.1 or later (tracked in
typescript-eslint issue #10940) and its peer range accepts 7.x. At that point, upgrade TypeScript and
make the two tsconfig edits above in one PR. If the team wants the speedup sooner, upgrading to
TypeScript 6.0.x is possible now: lint passes on 6.0.3, but it requires the same `baseUrl` change
(TS 6 deprecates it, TS 7 removes it).
