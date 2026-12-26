# Tasker

Tasker puts your phone's automations on the glasses: open the plugin from the
glasses launcher, swipe through your named Tasker tasks, tap to run one. It
replaces the standalone Tasker Bridge app — the Nexus bus does everything its
custom BLE/RFCOMM transport used to.

## How it works

- `TaskerRepository` talks to Tasker on the phone: it reads the task list and
  preferences through Tasker's content provider and fires tasks with the
  standard `ACTION_TASK` run broadcast.
- `TaskerPluginRuntime` owns the HUD logic (task list, cursor, paging, run
  status) behind a small host interface; `TaskerPluginService` is the
  `NexusPluginService` adapter that renders it through SDK cards.
- `TaskerSettingsActivity` (NexusUi kit) shows the Tasker readiness checklist
  and hosts the run-permission grant and uninstall.

The HUD uses the `surfaces` capability; running a task is a
fire-and-forget broadcast to Tasker, so the card reports "Sent", not task
completion.

## Requirements

- Tasker installed on the phone, with at least one named task.
- **Allow External Access** enabled in Tasker preferences (Tasker → Preferences
  → Misc).
- The Tasker run permission, granted from the plugin settings screen.

## Skills v1

The separate Skills grant and per-caller operation approvals enable phone-only
calls without opening the HUD. Both operations require Tasker to be enabled,
external access allowed and run permission granted.

- `list_tasks` returns up to ten names, optional projects and opaque references.
  Use `query` to filter names by substring. Display names are capped at 128
  characters. Use the reference for a long name.
- `run_task` takes either `task` (a current reference) or `name` (a full,
  case-insensitive match). Ambiguous names require a choice. Tasker's broadcast
  addresses only a name, so identical names across projects cannot be safely
  targeted. A dispatched broadcast returns `accepted`. Tasker controls all
  effects and does not report completion.

References survive service rebinds within the process. List tasks again after
a restart, rename, project change or expired reference.
