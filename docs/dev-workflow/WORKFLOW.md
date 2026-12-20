# Development workflow: parallel lanes with Claude Code sub-agents

This describes how work on BOCollections is split across sub-agents ("lanes") that run in
parallel. The main Claude Code session acts as **coordinator**, and a human approves merges.
The task list itself lives in [TASKS.md](TASKS.md).

## Lanes

| Lane | Agent (`.claude/agents/`) | Owns | Verifies with |
|---|---|---|---|
| backend | `backend-engineer` | `backend/src/main/**` | `./gradlew test`, boot against a throwaway DB |
| frontend | `frontend-engineer` | `frontend/src/**`, `vite.config.ts` | lint, build, `npm test`, dev server at mobile and desktop widths |
| mobile | `mobile-engineer` | `frontend/android/**`, Capacitor config and plugins, native camera hooks | `assembleDebug` plus a device checklist handed to a human |
| platform | `platform-engineer` | `.github/**`, Gradle build, dependency versions, compose, `install/`, `ct/` | full local CI equivalent |
| qa | `test-engineer` | `backend/src/test/**`, frontend tests, `e2e/**` | new tests seen failing, then passing |
| review | `code-reviewer` (read-only) | nothing | APPROVE / CHANGES REQUESTED verdict |

Each agent definition spells out its own rules. Lane ownership is what lets lanes run in
parallel without merge conflicts: two tasks in the same wave never own the same file.

## Lifecycle of one task

```
 TASKS.md (status: ready)
      │  coordinator picks every ready task whose dependencies are done
      ▼
 implement ── lane agent, isolated git worktree, branch lane/<lane>/<task-id>
      │        commits locally; never pushes or merges
      ▼
 test ─────── the lane's own definition of done, plus a test-engineer pass when the task
      │        is marked "qa follow-up"
      ▼
 review ───── code-reviewer on the branch (or /code-review in the main session)
      │        CHANGES REQUESTED → back to the same lane agent with the findings
      ▼
 integrate ── coordinator merges approved branches into an integration branch, in
      │        dependency order, and reruns both full suites
      ▼
 human ────── a person reviews the PR and merges it. Agents never merge to main or push tags.
```

## Running a wave from the main session

Ask the coordinator in plain words, for example:

> Run wave 1 from docs/dev-workflow/TASKS.md

The coordinator then:

1. Reads TASKS.md and picks the tasks whose `deps` are all done.
2. Starts one sub-agent per task in a single message so they run in parallel, each with
   `subagent_type` set to the lane's agent and `isolation: "worktree"`. The prompt gives the
   task id, its full text from TASKS.md, and the branch name.
3. When a lane reports done, starts `code-reviewer` on that branch.
4. Sends review findings back to the same lane agent (SendMessage keeps its context).
5. Merges approved branches into `integration/wave-<n>`, reruns all suites, and updates
   TASKS.md statuses.
6. Reports to the human: what merged, what was blocked, and any device checklists.

## Shared verification commands

```bash
# backend
cd backend && ./gradlew test

# frontend
cd frontend && npm ci && npm run lint && npm run build   # + npm test once Q4 lands

# Android
cd frontend && npx cap sync android && (cd android && ./gradlew assembleDebug)

# infrastructure for integration/e2e work
docker compose up -d
```

Boot checks always run against a throwaway database. The dev `collections` database holds
real data, and the background shelf-photo task can call paid vision APIs.

## Conflict rules

- If a task needs a file outside its lane, the agent stops and reports. The coordinator either
  splits the work into a task for the owning lane or widens the task's "owns" list explicitly.
- `package-lock.json` is never hand-merged: take the merged `package.json` and rerun
  `npm install`.
- Flyway versions are numbered at merge time. If two backend branches both add `V19__…`,
  the later one is renumbered before merging.
