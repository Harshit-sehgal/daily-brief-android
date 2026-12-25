import { useFocusEffect, useRouter } from "expo-router";
import { memo, useCallback, useRef, useState } from "react";
import {
  ActivityIndicator,
  Platform,
  Pressable,
  ScrollView,
  StyleSheet,
  Text,
  TextInput,
  View,
} from "react-native";

import { MinimumTouchTarget, Radius, Space } from "@/constants/palette";
import { C } from "@/constants/theme";
import { useSessionVersion } from "@/hooks/use-session-version";
import { ApiError, client, mayHaveLanded, savedSession, weekStart } from "@/lib/api";
import { removeReplaceableBlocks, toPlanningItems, toScheduledBlocks, withTask } from "@/lib/planner-contract";
import { savedThenFresh } from "@/lib/saved-first";
import type {
  Board,
  CapacityResponse,
  PlanBlock,
  PlanRun,
  PlanningRequest,
  PortfolioResponse,
  Project,
  Task,
  TodayResponse,
  WorkSchedule,
} from "@/lib/types";

const DAY = 86_400_000;
const WEEK_MS = 7 * DAY;

/** A block's place on the week axis, as percentages. Clamped into the visible
 *  week and given a floor width, so a short block at the week's edge stays a
 *  visible mark rather than vanishing between pixels. */
function barSpan(startAt: number, endAt: number): { left: number; width: number } {
  const left = Math.max(0, Math.min(100, ((startAt - weekStart()) / WEEK_MS) * 100));
  const rawWidth = ((endAt - startAt) / WEEK_MS) * 100;
  return { left, width: Math.max(1, Math.min(100 - left, rawWidth)) };
}

/** The native engine bridge runs only where a native module exists; on web the server
 *  is the only planner. Lazy require so web bundling never touches the native module. */
function engineBridge(): { previewPlan(requestJson: string): Promise<string> } | null {
  if (Platform.OS === "web") return null;
  try {
    // eslint-disable-next-line @typescript-eslint/no-require-imports
    const mod = require("expo-planner-engine").default;
    return typeof mod?.previewPlan === "function" ? mod : null;
  } catch {
    return null;
  }
}

/** The server keys tasks by any unique id; a time+random suffix is enough for a demo task. */
function newTaskId(): string {
  return `t-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`;
}

function defaultProject(projects: Project[]): string | null {
  return projects.find((p) => p.isDefault)?.id ?? projects[0]?.id ?? null;
}

/** Keyed by the session: the tab stays mounted through a sign-out, and nothing one account saw
 *  or half-finished here belongs in front of the next. */
export default function PlannerScreen() {
  return <Planner key={useSessionVersion()} />;
}

function Planner() {
  const router = useRouter();
  const [session, setSession] = useState<{ token: string; workspaceId: string } | null>(null);
  const [projects, setProjects] = useState<Project[]>([]);
  const [tasks, setTasks] = useState<Task[] | null>(null);
  const [schedule, setSchedule] = useState<WorkSchedule | null>(null);
  const [loadedBoard, setBoard] = useState<Board | null>(null);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [run, setRun] = useState<PlanRun | null>(null);
  const [isPreview, setIsPreview] = useState(false);
  const [entryId, setEntryId] = useState<string | null>(null);
  const [title, setTitle] = useState("");
  const [pending, setPending] = useState<Task[]>([]);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [portfolio, setPortfolio] = useState<PortfolioResponse | null>(null);
  const [planBlocks, setPlanBlocks] = useState<PlanBlock[]>([]);
  const [planBlocksFresh, setPlanBlocksFresh] = useState(false);
  const [stale, setStale] = useState(false);
  const [capacityHours, setCapacityHours] = useState("8");
  const [capacity, setCapacity] = useState<CapacityResponse | null>(null);
  const [capacityBusy, setCapacityBusy] = useState(false);

  // Which project the reader is on, readable from a request that started before they moved.
  const selected = useRef<string | null>(null);
  const shownBoard = useRef<string | null>(null);
  const latestRefresh = useRef(0);
  // An add nobody answered. The same words sent again reuse its id, which the server treats as
  // the same task, so a reply lost on the way cannot turn into a second copy.
  const unanswered = useRef<{ task: Task; notice: string } | null>(null);

  // Until the chosen project's own board is here, the last project's must not stand in for it:
  // its tasks would sit under the wrong name and an added task would get a stage from it.
  const board = loadedBoard?.project.id === selectedId ? loadedBoard : null;

  const select = useCallback((id: string | null) => {
    selected.current = id;
    setSelectedId(id);
  }, []);

  /** A slow answer for a project the reader has since left must not replace the one they are on. */
  const showBoard = useCallback((projectId: string, next: Board) => {
    if (selected.current !== projectId) return;
    shownBoard.current = projectId;
    setBoard(next);
    const waiting = unanswered.current;
    if (waiting && next.tasks.some((t) => t.id === waiting.task.id)) {
      // It had been saved after all, so the words and the warning have nothing left to do.
      unanswered.current = null;
      setTitle((current) => (current.trim() === waiting.task.title ? "" : current));
      setError((current) => (current === waiting.notice ? null : current));
    }
  }, []);

  const loadBoard = useCallback(
    async (projectId: string) => {
      const cached = await savedThenFresh(
        () => (shownBoard.current === projectId ? Promise.resolve(null) : client.boardSaved(projectId)),
        () => client.boardCached(projectId),
        (copy) => showBoard(projectId, copy),
      );
      showBoard(projectId, cached.data);
      return cached.stale;
    },
    [showBoard],
  );

  const refresh = useCallback(async () => {
    // Coming back to the tab starts a second load beside a slow first one. Only the last one
    // started may say whether the page is offline or in error.
    const turn = ++latestRefresh.current;
    const isLatest = () => turn === latestRefresh.current;
    let s: Awaited<ReturnType<typeof savedSession>>;
    try {
      s = await savedSession();
    } catch {
      setError("This device would not open the saved sign-in. Close the app and try again.");
      return;
    }
    if (!s) {
      router.replace("/");
      return;
    }
    setSession(s);
    // None of these reads needs another's answer, and on a phone every wait is a round trip,
    // so they leave together.
    const projectList = client.listProjectsCached();
    const planning = Promise.all([
      projectList,
      client.listTasksCached(),
      client.planningSettingsCached(),
    ]);
    const blocks = client.planBlocks();
    const strip = client.portfolioCached();
    // Each is awaited below; this only keeps an early failure from being reported as unhandled.
    for (const read of [projectList, planning, blocks, strip]) read.catch(() => undefined);
    try {
      // On the first open, show the pages this device kept. The task set, the schedule and
      // the blocks deliberately do not come from there: Plan stays off until they are read.
      if (selected.current === null) {
        const [keptProjects, keptStrip] = await Promise.all([client.projectsSaved(), client.portfolioSaved()]);
        if (keptProjects) {
          setProjects(keptProjects);
          select(defaultProject(keptProjects));
          setPortfolio(keptStrip);
        }
      }
      // Nothing kept: the board needs only the project list, not the larger reads beside it.
      if (selected.current === null) {
        const first = await projectList;
        setProjects(first.data);
        select(defaultProject(first.data));
      }
      const early = selected.current;
      const earlyBoard = early ? loadBoard(early) : null;
      earlyBoard?.catch(() => undefined);

      const [ps, workspaceTasks, planningSettings] = await planning;
      setProjects(ps.data);
      setTasks(workspaceTasks.data);
      setSchedule(planningSettings.data);
      const current = selected.current;
      const open = current && ps.data.some((p) => p.id === current) ? current : defaultProject(ps.data);
      if (open !== current) select(open);
      let staleNow = ps.stale || workspaceTasks.stale || planningSettings.stale;
      if (open) staleNow = (await (open === early && earlyBoard ? earlyBoard : loadBoard(open))) || staleNow;
      try {
        const fresh = await blocks;
        if (isLatest()) {
          setPlanBlocks(fresh);
          setPlanBlocksFresh(true);
        }
      } catch (e) {
        // A missing/stale block snapshot must never be used for a server Apply. Keep
        // the last in-memory snapshot for local preview, but mark it non-authoritative.
        if (e instanceof ApiError && e.status < 500) throw e;
        if (isLatest()) setPlanBlocksFresh(false);
        staleNow = true;
      }
      // The strip is a view, not a control: a portfolio failure must not blank the board.
      try {
        const portfolio = await strip;
        setPortfolio(portfolio.data);
        staleNow = portfolio.stale || staleNow;
      } catch {
        if (isLatest()) setPortfolio(null);
      }
      if (isLatest()) setStale(staleNow);
    } catch (e) {
      if (isLatest()) setError(e instanceof Error ? e.message : "load failed");
    }
  }, [router, loadBoard, select]);

  useFocusEffect(
    useCallback(() => {
      refresh();
    }, [refresh]),
  );

  /** The row appears as it is typed, marked "saving…" until the server has it. A refusal takes
   *  the row away and puts the words back in the box, so nothing pretends to be saved. No
   *  answer at all does the same, but says the task may be there and looks for it. */
  async function addTask() {
    // The board says which stage a new task belongs in; without one it would be saved unseen.
    if (!title.trim() || !selectedId || !board || busy) return;
    const projectId = selectedId;
    const words = title.trim();
    const earlier = unanswered.current?.task;
    const task: Task = {
      id: earlier && earlier.title === words && earlier.boardId === projectId ? earlier.id : newTaskId(),
      boardId: projectId,
      columnId: board.stages[0]?.id ?? null,
      title: words,
      rank: board.tasks.length + pending.length + 1,
    };
    setTitle("");
    setPending((rows) => [...rows, task]);
    setBusy(true);
    setError(null);
    try {
      await client.addProjectTask(projectId, task);
    } catch (e) {
      setPending((rows) => rows.filter((row) => row.id !== task.id));
      // Words typed while this one was on its way are the reader's newer thought.
      setTitle((current) => current || task.title);
      setBusy(false);
      if (!mayHaveLanded(e)) {
        setError(e instanceof Error ? e.message : "add failed");
        return;
      }
      const notice = `The server did not answer, so “${task.title}” may or may not be saved. Adding it again will not make a second copy.`;
      unanswered.current = { task, notice };
      setError(notice);
      // Reading is safe to repeat where adding is not. Finding the task clears the notice.
      loadBoard(projectId).catch(() => undefined);
      return;
    }
    if (unanswered.current?.task.id === task.id) unanswered.current = null;
    setPending((rows) => rows.filter((row) => row.id !== task.id));
    setBoard((current) => withTask(current, projectId, task));
    try {
      const [nextBoard, workspaceTasks] = await Promise.allSettled([
        client.boardCached(projectId),
        client.listTasksCached(),
      ]);
      // A kept copy predates this task, so it must not replace the board that shows it.
      if (nextBoard.status === "fulfilled" && !nextBoard.value.stale) showBoard(projectId, nextBoard.value.data);
      if (workspaceTasks.status === "fulfilled") {
        setTasks(workspaceTasks.value.data);
        setStale((current) => current || workspaceTasks.value.stale);
      }
      // Without a task set the next successful workspace read restores the planning set.
      if (nextBoard.status === "rejected") throw nextBoard.reason;
    } catch (e) {
      setError(e instanceof Error ? e.message : "add failed");
    } finally {
      setBusy(false);
    }
  }

  async function selectProject(id: string) {
    select(id);
    setRun(null);
    setError(null);
    try {
      const staleBoard = await loadBoard(id);
      if (selected.current === id) setStale(staleBoard || !planBlocksFresh);
    } catch (e) {
      // A project the reader has already left has nothing to report.
      if (selected.current === id) setError(e instanceof Error ? e.message : "load failed");
    }
  }

  function planRequest(tasks: Task[], now: number, blocks = planBlocks): PlanningRequest {
    const rangeStart = now - (now % DAY);
    return {
      v: 1,
      workspaceId: session!.workspaceId,
      rangeStartMs: rangeStart,
      rangeEndMs: rangeStart + 7 * DAY,
      nowMs: rangeStart,
      items: toPlanningItems(tasks),
      blocks: toScheduledBlocks(blocks),
      fixedCommitments: [],
      dependencies: [],
      scheduleIdByTaskId: {},
      preferredOrder: [],
      schedules: schedule ? [schedule] : [],
      deadlinePolicy: "HARD",
    };
  }

  /** The server removes replaceable target blocks before planning. Mirror that behavior
   *  for a native preview so an offline preview does not promise a different schedule. */
  function nativePlanRequest(request: PlanningRequest, replaceExisting: boolean): PlanningRequest {
    if (!replaceExisting) return request;
    const targetIds = new Set(request.items.map((item) => item.id));
    return {
      ...request,
      blocks: removeReplaceableBlocks(request.blocks, targetIds),
    };
  }

  async function refreshPlanBlocks(): Promise<{ blocks: PlanBlock[]; fresh: boolean }> {
    try {
      const blocks = await client.planBlocks();
      setPlanBlocks(blocks);
      setPlanBlocksFresh(true);
      return { blocks, fresh: true };
    } catch (e) {
      if (e instanceof ApiError && e.status < 500) throw e;
      setPlanBlocksFresh(false);
      setStale(true);
      return { blocks: planBlocks, fresh: false };
    }
  }

  /** The client composes fixedCommitments from Today's events, as the web client does:
   *  the server stays a pure planner, and the calendar's busy time is the client's reading.
   *  When the server is unreachable, the same computation runs locally through the native
   *  bridge (same Mapping, same engine) — preview only: Apply needs the server. */
  async function planMyWeek() {
    if (!session || !board || tasks === null || schedule === null) return;
    setBusy(true);
    setError(null);
    setRun(null);
    setIsPreview(false);
    try {
      let today: TodayResponse;
      try {
        const cached = await client.todayCached();
        today = cached.data;
      } catch {
        today = { date: "", events: [], blocks: [], conflicts: [], busyMinutes: 0, freeMinutes: 0 };
      }
      const blockSnapshot = await refreshPlanBlocks();
      const now = Date.now();
      const request = planRequest(tasks, now, blockSnapshot.blocks);
      request.fixedCommitments = today.events.map((e) => ({ startAt: e.startTime, endAt: e.endTime }));
      const replaceExisting = blockSnapshot.blocks.length > 0;
      let nextRun: PlanRun;
      try {
        if (!blockSnapshot.fresh) throw new Error("schedule snapshot unavailable");
        nextRun = await client.plan(request, replaceExisting);
      } catch (serverError) {
        const bridge = engineBridge();
        if (!bridge) throw serverError;
        const raw = await bridge.previewPlan(JSON.stringify(nativePlanRequest(request, replaceExisting)));
        nextRun = JSON.parse(raw) as PlanRun;
        setIsPreview(true);
      }
      setRun(nextRun);
    } catch (e) {
      setError(e instanceof Error ? e.message : "planning failed");
    } finally {
      setBusy(false);
    }
  }

  /** The capacity question (Stage 4.1): the same plan plus a client load to test. The
   *  answer is the engine's own verdict — three numbers and one sentence. */
  async function askCapacity() {
    if (!session || !board || tasks === null || schedule === null) return;
    const hours = Math.max(1, Math.min(168, Number(capacityHours) || 8));
    setCapacityHours(String(hours));
    setCapacityBusy(true);
    setError(null);
    try {
      let today: TodayResponse;
      try {
        const cached = await client.todayCached();
        today = cached.data;
      } catch {
        today = { date: "", events: [], blocks: [], conflicts: [], busyMinutes: 0, freeMinutes: 0 };
      }
      const blockSnapshot = await refreshPlanBlocks();
      const request = planRequest(tasks, Date.now(), blockSnapshot.blocks);
      request.fixedCommitments = today.events.map((e) => ({ startAt: e.startTime, endAt: e.endTime }));
      setCapacity(await client.capacity(request, hours));
    } catch (e) {
      setError(e instanceof Error ? e.message : "capacity failed");
    } finally {
      setCapacityBusy(false);
    }
  }

  async function apply() {
    if (!run || isPreview) return;
    setBusy(true);
    setError(null);
    try {
      const res = await client.apply(run.runId);
      setEntryId(res.entryId);
      setRun(null);
      try {
        const blocks = await client.planBlocks();
        setPlanBlocks(blocks);
        setPlanBlocksFresh(true);
        const cached = await client.portfolioCached();
        setPortfolio(cached.data);
      } catch {
        // The strip can stay stale; the undo button already proves the apply landed.
        setPlanBlocksFresh(false);
        setStale(true);
      }
    } catch (e) {
      if (!mayHaveLanded(e)) {
        setError(e instanceof Error ? e.message : "apply failed");
        return;
      }
      // Applying one run twice can place its blocks twice, so the button goes away. Planning
      // again reads the week first and works from whatever is there.
      setRun(null);
      setPlanBlocksFresh(false);
      setError("The server did not answer, so this plan may or may not be on your week. Plan again to see.");
    } finally {
      setBusy(false);
    }
  }

  async function undo() {
    if (!entryId) return;
    setBusy(true);
    setError(null);
    try {
      await client.undo(entryId);
      setEntryId(null);
      try {
        setPlanBlocks(await client.planBlocks());
        setPlanBlocksFresh(true);
        const cached = await client.portfolioCached();
        setPortfolio(cached.data);
      } catch {
        setPlanBlocksFresh(false);
        setStale(true);
      }
    } catch (e) {
      setError(e instanceof Error ? e.message : "undo failed");
    } finally {
      setBusy(false);
    }
  }

  if (!session) {
    return (
      <View style={styles.center}>
        <ActivityIndicator />
        {error ? <Text style={styles.error}>{error}</Text> : null}
      </View>
    );
  }

  return (
    <ScrollView style={styles.scroll} contentContainerStyle={styles.content}>
      <ScrollView horizontal showsHorizontalScrollIndicator={false} style={styles.projectRow}>
        {projects.map((p) => (
          <Pressable
            key={p.id}
            style={[styles.projectChip, p.id === selectedId && styles.projectChipActive]}
            onPress={() => selectProject(p.id)}
            disabled={busy}
          >
            <Text style={[styles.projectChipText, p.id === selectedId && styles.projectChipTextActive]}>
              {p.name}
            </Text>
          </Pressable>
        ))}
      </ScrollView>

      {board && board.tasks.length === 0 && pending.length === 0 ? <Text style={styles.empty}>No tasks yet</Text> : null}
      {stale ? (
        <Text style={styles.stale}>Offline — showing saved data. Plan, Apply and edits need the server.</Text>
      ) : null}
      {board ? <BoardTasks board={board} pending={pending} /> : null}

      {portfolio ? <PortfolioWeek portfolio={portfolio} /> : null}

      {portfolio && board ? <WeekGantt tasks={board.tasks} portfolio={portfolio} projectId={selectedId} /> : null}

      <View style={styles.addRow}>
        <TextInput
          style={styles.input}
          value={title}
          onChangeText={setTitle}
          placeholder={selectedId ? "Add a task…" : "Pick a project first"}
          placeholderTextColor={C.onFaint}
          onSubmitEditing={addTask}
          editable={!!selectedId}
        />
        <Pressable style={styles.addButton} onPress={addTask} disabled={busy || !board}>
          <Text style={styles.addButtonText}>Add</Text>
        </Pressable>
      </View>

      <Pressable
        style={styles.primary}
        onPress={planMyWeek}
        disabled={busy || (tasks?.length ?? 0) === 0}
      >
        <Text style={styles.primaryText}>
          {busy
            ? "Planning…"
            : board && tasks === null && !error
              ? "Updating…"
              : planBlocksFresh && planBlocks.length > 0
                ? "Replan my week"
                : "Plan my week"}
        </Text>
      </Pressable>

      {isPreview ? (
        <Text style={styles.previewNote}>
          Offline preview — the local engine planned this. Apply needs the server.
        </Text>
      ) : null}

      {run ? (
        <View style={styles.proposal}>
          <Text style={styles.sectionTitle}>Proposal</Text>
          <ProposalRows run={run} tasks={tasks} boardTasks={board?.tasks ?? null} />
          <Text style={styles.health}>{run.result.health.assessment}</Text>
          <View style={styles.proposalActions}>
            {!isPreview ? (
              <Pressable style={styles.applyButton} onPress={apply} disabled={busy}>
                <Text style={styles.applyText}>Apply</Text>
              </Pressable>
            ) : null}
            <Pressable
              style={isPreview ? styles.rejectFull : styles.rejectButton}
              onPress={() => setRun(null)}
              disabled={busy}
            >
              <Text style={styles.rejectText}>
                {isPreview ? "Dismiss preview" : "Reject"}
              </Text>
            </Pressable>
          </View>
        </View>
      ) : null}

      {entryId ? (
        <View style={styles.applied}>
          <Text style={styles.appliedNote}>Plan applied to your week.</Text>
          <Pressable style={styles.undoButton} onPress={undo} disabled={busy}>
            <Text style={styles.undoText}>Undo last apply</Text>
          </Pressable>
        </View>
      ) : null}

      <View style={styles.capacity}>
        <Text style={styles.sectionTitle}>Can I take another client?</Text>
        <View style={styles.capacityRow}>
          <TextInput
            style={styles.capacityInput}
            value={capacityHours}
            onChangeText={setCapacityHours}
            keyboardType="number-pad"
            accessibilityLabel="New client hours per week"
          />
          <Text style={styles.capacityHint}>hours/week</Text>
          <Pressable
            style={styles.capacityButton}
            onPress={askCapacity}
            disabled={capacityBusy || tasks === null || (board?.tasks.length ?? 0) === 0}
          >
            <Text style={styles.capacityButtonText}>{capacityBusy ? "Checking…" : "Check"}</Text>
          </Pressable>
        </View>
        {capacity ? (
          <View style={styles.capacityResult}>
            <Text style={styles.capacitySentence}>{capacity.sentence}</Text>
            <Text style={styles.capacityNumbers}>
              {fmtHours(capacity.availableMinutes)} available · {fmtHours(capacity.plannedMinutes)} planned ·{" "}
              {fmtHours(capacity.spareMinutes)} spare
            </Text>
            {capacity.moves.length > 0 ? (
              <View style={styles.capacityMoves}>
                {capacity.moves.map((m) => (
                  <Text key={m.itemId} style={styles.capacityMove}>
                    {m.title}: {m.unscheduledMinutes}m would move
                  </Text>
                ))}
              </View>
            ) : null}
          </View>
        ) : null}
      </View>

      {error ? <Text style={styles.error}>{error}</Text> : null}
    </ScrollView>
  );
}

/*
 * The lists below are memoised, and the rows take only the words they print. The screen holds
 * the add box's text, so without this one letter typed redrew every task, bar and proposal,
 * and a server answer identical to the kept copy redrew them all again.
 */

const TaskRow = memo(function TaskRow({ title, meta }: { title: string; meta: string }) {
  return (
    <View style={styles.taskRow}>
      <Text style={styles.taskTitle}>{title}</Text>
      <Text style={styles.taskMeta}>{meta}</Text>
    </View>
  );
});

const BoardTasks = memo(function BoardTasks({ board, pending }: { board: Board; pending: Task[] }) {
  return board.stages.map((stage) => {
    const inStage = (t: Task) => (t.columnId ?? null) === stage.id;
    const stageTasks = board.tasks.filter(inStage);
    // A read can bring a task back before the answer to its own add does.
    const saving = pending.filter(
      (t) => t.boardId === board.project.id && inStage(t) && !board.tasks.some((kept) => kept.id === t.id),
    );
    if (stageTasks.length + saving.length === 0) return null;
    return (
      <View key={stage.id}>
        <Text style={styles.stageTitle}>{stage.name}</Text>
        {stageTasks.map((t) => (
          <TaskRow
            key={t.id}
            title={t.title}
            meta={t.effortMinutes != null ? `${t.effortMinutes}m` : "no estimate"}
          />
        ))}
        {saving.map((t) => (
          <TaskRow key={t.id} title={t.title} meta="saving…" />
        ))}
      </View>
    );
  });
});

const PortfolioWeek = memo(function PortfolioWeek({ portfolio }: { portfolio: PortfolioResponse }) {
  return (
    <View style={styles.portfolio}>
      <Text style={styles.sectionTitle}>This week</Text>
      {portfolio.rows
        .filter((r) => r.weekBlocks.length > 0)
        .map((r) => (
          <View key={r.projectId} style={styles.portfolioRow}>
            <Text numberOfLines={1} style={styles.portfolioLabel}>
              {r.projectName}
            </Text>
            <View style={styles.portfolioStrip}>
              {r.weekBlocks.map((b) => {
                const { left, width } = barSpan(b.startAt, b.endAt);
                return (
                  <View
                    key={`${b.itemId}-${b.startAt}`}
                    style={[styles.portfolioBar, { left: `${left}%`, width: `${width}%` }]}
                  />
                );
              })}
            </View>
          </View>
        ))}
      <Text style={styles.portfolioNote}>{portfolio.note}</Text>
    </View>
  );
});

const ProposalRows = memo(function ProposalRows({
  run,
  tasks,
  boardTasks,
}: {
  run: PlanRun;
  tasks: Task[] | null;
  boardTasks: Task[] | null;
}) {
  // The workspace's own set is written last, so it wins where both name a task.
  const titles = new Map([...(boardTasks ?? []), ...(tasks ?? [])].map((t) => [t.id, t.title]));
  return (
    <>
      {run.result.proposals.map((p) => (
        <View key={p.itemId} style={styles.card}>
          <Text style={styles.cardTime}>
            {formatTime(p.startAt)}–{formatTime(p.endAt)}
          </Text>
          <View style={styles.cardBody}>
            <Text style={styles.cardTitle}>{titles.get(p.itemId) ?? p.itemId}</Text>
            <Text style={styles.cardReason}>{p.reason}</Text>
          </View>
        </View>
      ))}
      {run.result.unplaced.map((u) => (
        <Text key={u.itemId} style={styles.unplaced}>
          {titles.get(u.itemId) ?? u.itemId}: {u.reason}
        </Text>
      ))}
    </>
  );
});

/** A week Gantt for the selected project: one row per task, bars placed across the week by
 *  the portfolio's weekBlocks, joined to task titles from the board. A view only — nothing
 *  here writes; a portfolio failure leaves it absent. */
const WeekGantt = memo(function WeekGantt({
  tasks,
  portfolio,
  projectId,
}: {
  tasks: Task[];
  portfolio: PortfolioResponse;
  projectId: string | null;
}) {
  const row = portfolio.rows.find((r) => r.projectId === projectId);
  const blocks = row?.weekBlocks ?? [];
  const projectName = row?.projectName ?? "This project";
  const weekLabels = ["Mo", "Tu", "We", "Th", "Fr", "Sa", "Su"];
  const byTask = new Map<string, typeof blocks>();
  for (const b of blocks) {
    const list = byTask.get(b.itemId) ?? [];
    list.push(b);
    byTask.set(b.itemId, list);
  }
  const rows = tasks.filter((t) => byTask.has(t.id));
  if (rows.length === 0) return null;
  return (
    <View style={styles.gantt}>
      <Text style={styles.ganttTitle}>{projectName} — this week</Text>
      <View style={styles.ganttHeader}>
        {weekLabels.map((d, i) => (
          <Text key={d} style={[styles.ganttDay, { left: `${(i / 7) * 100}%` }]}>
            {d}
          </Text>
        ))}
      </View>
      {rows.map((t) => (
        <View key={t.id} style={styles.ganttRow}>
          <Text numberOfLines={1} style={styles.ganttTask}>
            {t.title}
          </Text>
          <View style={styles.ganttTrack}>
            {byTask.get(t.id)!.map((b) => {
              const { left, width } = barSpan(b.startAt, b.endAt);
              return (
                <View
                  key={`${b.itemId}-${b.startAt}`}
                  style={[styles.ganttBar, { left: `${left}%`, width: `${width}%` }]}
                />
              );
            })}
          </View>
        </View>
      ))}
    </View>
  );
});

function formatTime(epochMs: number): string {
  const d = new Date(epochMs);
  return `${String(d.getHours()).padStart(2, "0")}:${String(d.getMinutes()).padStart(2, "0")}`;
}

function fmtHours(minutes: number): string {
  const h = Math.round(minutes / 60);
  return `${h}h`;
}

/*
 * Same keys the JSX already uses, rebuilt on the design tokens.
 *
 * Two things were quietly off-system before: radii of 16/12/10/3 chosen ad hoc
 * rather than the app's four, and `opacity` standing in for muted ink — which
 * over a warm ground washes the hue out instead of using the neutral that was
 * designed for it. Everything the planner draws is work you own, so the accent
 * is right throughout; there are no commitments on this screen to mark.
 */
const styles = StyleSheet.create({
  center: { flex: 1, alignItems: "center", justifyContent: "center", padding: Space.xl },
  scroll: { flex: 1, backgroundColor: C.base },
  content: { padding: Space.lg, gap: Space.sm, paddingBottom: 96 },

  projectRow: { flexGrow: 0, marginBottom: Space.xs },
  projectChip: {
    paddingHorizontal: 14,
    paddingVertical: Space.sm,
    borderRadius: Radius.control,
    borderWidth: 1,
    borderColor: C.outline,
    marginRight: Space.sm,
    minHeight: MinimumTouchTarget,
    justifyContent: "center",
  },
  projectChipActive: { backgroundColor: C.accent, borderColor: C.accent },
  projectChipText: { fontSize: 14, fontWeight: "500", color: C.on },
  projectChipTextActive: { color: C.onAccent, fontWeight: "600" },

  sectionTitle: { fontSize: 15, lineHeight: 20, fontWeight: "600", letterSpacing: -0.1, color: C.on, marginTop: Space.sm, marginBottom: Space.xs },
  stageTitle: {
    fontSize: 11,
    lineHeight: 14,
    fontWeight: "600",
    letterSpacing: 0.4,
    textTransform: "uppercase",
    color: C.onFaint,
    marginTop: Space.md,
    marginBottom: 2,
  },
  previewNote: { fontSize: 13, lineHeight: 18, marginTop: Space.md, color: C.urgent },

  addRow: { flexDirection: "row", gap: Space.sm, alignItems: "center" },
  input: {
    flex: 1,
    borderWidth: 1,
    borderColor: C.outline,
    borderRadius: Radius.control,
    backgroundColor: C.pure,
    paddingHorizontal: Space.md,
    fontSize: 15,
    color: C.on,
    minHeight: MinimumTouchTarget,
  },
  addButton: {
    backgroundColor: C.surfaceHighest,
    borderRadius: Radius.control,
    paddingHorizontal: Space.lg,
    justifyContent: "center",
    minHeight: MinimumTouchTarget,
  },
  addButtonText: { fontSize: 15, fontWeight: "600", color: C.on },

  taskRow: {
    flexDirection: "row",
    justifyContent: "space-between",
    alignItems: "center",
    gap: Space.md,
    paddingVertical: Space.md,
    borderBottomWidth: 1,
    borderBottomColor: C.outlineSoft,
  },
  taskTitle: { fontSize: 15, lineHeight: 21, flex: 1, fontWeight: "500", color: C.on },
  taskMeta: { fontSize: 13, color: C.onMuted, fontVariant: ["tabular-nums"] },
  empty: { fontSize: 14, lineHeight: 20, color: C.onFaint, paddingVertical: 6 },
  stale: { fontSize: 13, lineHeight: 18, color: C.urgent, marginTop: Space.xs },

  primary: {
    marginTop: Space.xl,
    backgroundColor: C.accent,
    borderRadius: Radius.control,
    alignItems: "center",
    justifyContent: "center",
    minHeight: MinimumTouchTarget,
  },
  primaryText: { color: C.onAccent, fontSize: 15, fontWeight: "600" },

  /* Analysis never writes: the proposal is shown, and Apply is the only thing
     that commits it. */
  proposal: { marginTop: Space.xl, gap: Space.sm },
  card: {
    flexDirection: "row",
    gap: Space.md,
    padding: 14,
    alignItems: "flex-start",
    borderWidth: 1,
    borderColor: C.outlineSoft,
    borderRadius: Radius.block,
    backgroundColor: C.pure,
  },
  cardTime: { fontSize: 12.5, color: C.onMuted, minWidth: 92, fontVariant: ["tabular-nums"], marginTop: 1 },
  cardBody: { flex: 1, minWidth: 0 },
  cardTitle: { fontSize: 14.5, lineHeight: 20, fontWeight: "600", color: C.on },
  cardReason: { fontSize: 12.5, lineHeight: 18, color: C.onMuted, marginTop: 2 },
  unplaced: { fontSize: 13, lineHeight: 18, color: C.deadline, paddingVertical: Space.xs },
  health: { fontSize: 13, lineHeight: 18, marginTop: Space.sm, color: C.onMuted },

  proposalActions: { flexDirection: "row", gap: Space.sm, marginTop: Space.md },
  applyButton: {
    flex: 1,
    backgroundColor: C.accent,
    borderRadius: Radius.control,
    alignItems: "center",
    justifyContent: "center",
    minHeight: MinimumTouchTarget,
  },
  applyText: { color: C.onAccent, fontSize: 15, fontWeight: "600" },
  rejectButton: {
    flex: 1,
    borderWidth: 1,
    borderColor: C.outline,
    borderRadius: Radius.control,
    backgroundColor: C.pure,
    alignItems: "center",
    justifyContent: "center",
    minHeight: MinimumTouchTarget,
  },
  rejectFull: {
    flex: 1,
    borderWidth: 1,
    borderColor: C.outline,
    borderRadius: Radius.control,
    backgroundColor: C.pure,
    alignItems: "center",
    justifyContent: "center",
    minHeight: MinimumTouchTarget,
  },
  rejectText: { fontSize: 15, fontWeight: "500", color: C.on },
  undoButton: {
    borderWidth: 1,
    borderColor: C.accent,
    borderRadius: Radius.control,
    alignItems: "center",
    justifyContent: "center",
    minHeight: MinimumTouchTarget,
  },
  applied: { marginTop: Space.xl, gap: Space.sm },
  appliedNote: { fontSize: 14, lineHeight: 20, fontWeight: "600", color: C.positive },
  undoText: { color: C.accent, fontSize: 15, fontWeight: "600" },

  portfolio: { marginTop: Space.xl, gap: 6 },
  portfolioRow: { flexDirection: "row", alignItems: "center", gap: Space.sm },
  portfolioLabel: { width: 84, fontSize: 13, fontWeight: "500", color: C.onSoft },
  portfolioStrip: {
    flex: 1,
    height: 14,
    borderRadius: Radius.mark,
    backgroundColor: C.surfaceHighest,
    overflow: "hidden",
  },
  portfolioBar: { position: "absolute", top: 0, bottom: 0, borderRadius: Radius.mark, backgroundColor: C.accent },
  portfolioNote: { fontSize: 12, lineHeight: 17, color: C.onMuted, marginTop: 2 },

  gantt: { marginTop: Space.xl, gap: Space.xs },
  ganttTitle: {
    fontSize: 11,
    lineHeight: 14,
    fontWeight: "600",
    letterSpacing: 0.4,
    textTransform: "uppercase",
    color: C.onFaint,
    marginBottom: 2,
  },
  ganttHeader: { height: 16, position: "relative" },
  ganttDay: { position: "absolute", fontSize: 10, color: C.onFaint },
  ganttRow: { flexDirection: "row", alignItems: "center", gap: Space.sm, minHeight: 28 },
  ganttTask: { width: 84, fontSize: 12, color: C.onSoft, fontWeight: "500" },
  ganttTrack: { flex: 1, height: 12, borderRadius: Radius.mark, backgroundColor: C.surfaceHighest, overflow: "hidden" },
  ganttBar: { position: "absolute", top: 0, bottom: 0, borderRadius: Radius.mark, backgroundColor: C.accent },

  capacity: { marginTop: Space.xl, gap: 6 },
  capacityRow: { flexDirection: "row", alignItems: "center", gap: Space.sm },
  capacityInput: {
    borderWidth: 1,
    borderColor: C.outline,
    borderRadius: Radius.control,
    backgroundColor: C.pure,
    paddingHorizontal: Space.md,
    fontSize: 15,
    color: C.on,
    minWidth: 72,
    minHeight: MinimumTouchTarget,
    textAlign: "center",
  },
  capacityHint: { fontSize: 13, color: C.onMuted },
  capacityButton: {
    flex: 1,
    borderWidth: 1,
    borderColor: C.accent,
    borderRadius: Radius.control,
    alignItems: "center",
    justifyContent: "center",
    minHeight: MinimumTouchTarget,
  },
  capacityButtonText: { color: C.accent, fontSize: 15, fontWeight: "600" },
  capacityResult: { marginTop: Space.sm, gap: Space.xs },
  capacitySentence: { fontSize: 15, lineHeight: 21, fontWeight: "600", color: C.on },
  capacityNumbers: { fontSize: 13, color: C.onMuted, fontVariant: ["tabular-nums"] },
  capacityMoves: { marginTop: Space.xs, gap: 2 },
  capacityMove: { fontSize: 13, lineHeight: 18, color: C.onMuted },

  error: { color: C.deadline, fontSize: 14, lineHeight: 20, marginTop: Space.md },
});
