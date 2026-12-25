-- Every request asks "this workspace's rows", and until now no index on these tables began
-- with workspace_id: each read scanned every tenant's tasks and blocks, so one workspace's
-- page got slower as the others grew.
--
-- Plain CREATE INDEX on purpose. It blocks writes to the table while it builds, but Flyway
-- runs before the server starts listening, and the four together took 15 seconds on two
-- million tasks, blocks and proposals. CONCURRENTLY cannot run inside Flyway's transaction, can wait forever on the lock
-- Flyway itself holds, and leaves an INVALID index behind if it fails.

-- The task list, one task by id (PATCH), and the plan cache's MAX(updated_at).
CREATE INDEX tasks_workspace ON tasks (workspace_id, id);

-- The block list in start order, the Today and calendar-push windows, and MAX(updated_at).
CREATE INDEX scheduled_blocks_workspace_start ON scheduled_blocks (workspace_id, start_at);

-- Leads with the run, not the workspace: apply and reject name a run, and deleting a
-- plan_runs row cascades here by plan_run_id alone, one lookup per run.
CREATE INDEX plan_proposals_run ON plan_proposals (plan_run_id);

-- The cascade from workspaces when an account is deleted.
CREATE INDEX plan_runs_workspace ON plan_runs (workspace_id);
