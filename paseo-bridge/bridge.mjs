import { createPaseoClient } from "@getpaseo/client";

export const MAX_ACTIVE_WORKSPACE_TABS = 5;
export const BRIDGE_SOURCE_LABEL = "matrix-robobot";
export const CHAT_SHARE_PLUGIN_ID = "chat-share";
export const CHAT_SHARE_SHARE_METHOD = "share-agent";

export function isUsageLimitError(message) {
  return /(?:free\s+usage\s+exceeded|usage\s+(?:limit|quota)\s+(?:exceeded|reached)|quota\s+(?:exceeded|exhausted)|insufficient\s+(?:credits|balance))/i
    .test(message || "");
}

export function extractErrorMessage(event) {
  if (!event) return "";
  if (event.type === "turn_failed") return event.error || "";
  if (event.type === "error") return event.error || "";
  if (event.type === "timeline" && event.item?.type === "error") {
    return event.item.message || "";
  }
  return "";
}

async function defaultStopAgent(agentId) {
  if (!agentId) return;
  try {
    const { createHostClient } = await import("@getpaseo/client/node");
    const wsUrl = process.env.PASEO_WS_URL || "ws://127.0.0.1:6767/ws";
    const url = new URL(wsUrl.replace(/^ws/, "http"));
    const hostClient = createHostClient(url.host, {
      clientId: `cancel-${Date.now()}`,
      connectTimeoutMs: 3000,
    });
    await hostClient.connect();
    await hostClient.cancelAgent(agentId);
    await hostClient.close();
    return;
  } catch {
    // Fall back to CLI
  }
  try {
    const { spawnSync } = await import("node:child_process");
    spawnSync("paseo", ["stop", agentId], { stdio: "ignore", timeout: 5000 });
  } catch {}
}

function parseCreatedAtMs(createdAt) {
  if (typeof createdAt !== "string") return 0;
  const parsed = Date.parse(createdAt);
  return Number.isFinite(parsed) ? parsed : 0;
}

async function defaultShareAgent(agentId) {
  const { createHostClient } = await import("@getpaseo/client/node");
  const wsUrl = process.env.PASEO_WS_URL || "ws://127.0.0.1:6767/ws";
  const url = new URL(wsUrl.replace(/^ws/, "http"));
  const hostClient = createHostClient(url.host, {
    clientId: `chat-share-${Date.now()}`,
    connectTimeoutMs: 3000,
    password: process.env.PASEO_DAEMON_PASSWORD || undefined,
  });
  await hostClient.connect();
  try {
    const result = await hostClient.invokePluginRpc(
      CHAT_SHARE_PLUGIN_ID,
      CHAT_SHARE_SHARE_METHOD,
      { agentId },
    );
    if (result && typeof result.url === "string" && result.url) return result.url;
    if (result && typeof result.error === "string" && result.error) throw new Error(result.error);
    throw new Error("Chat-Share returned no link");
  } finally {
    await hostClient.close().catch(() => {});
  }
}

/**
 * Keeps the active workspace's matrix-robobot agent tab count within maxTabs by
 * archiving the oldest non-running tabs other than keepAgentId.
 */
export async function pruneOlderWorkspaceTabs(
  client,
  { workspaceId, keepAgentId, maxTabs = MAX_ACTIVE_WORKSPACE_TABS, logger = console } = {},
) {
  if (!workspaceId) return { archivedIds: [], totalCount: 0 };

  const agentsById = new Map();
  let cursor;
  do {
    const page = await client.agents.list({
      filter: { labels: { source: BRIDGE_SOURCE_LABEL } },
      sort: [{ key: "created_at", direction: "desc" }],
      page: { limit: 200, ...(cursor ? { cursor } : {}) },
    });
    for (const entry of page?.entries ?? []) {
      const candidate = entry?.agent;
      if (!candidate || candidate.archivedAt) continue;
      if (candidate.workspaceId !== workspaceId) continue;
      if (candidate.labels?.source !== BRIDGE_SOURCE_LABEL) continue;
      agentsById.set(candidate.id, candidate);
    }
    cursor = page?.pageInfo?.nextCursor ?? undefined;
  } while (cursor);

  // Account for the just-created agent even if directory projection lags slightly.
  if (keepAgentId && !agentsById.has(keepAgentId)) {
    agentsById.set(keepAgentId, {
      id: keepAgentId,
      workspaceId,
      status: "idle",
      createdAt: new Date().toISOString(),
      archivedAt: null,
      labels: { source: BRIDGE_SOURCE_LABEL },
    });
  }

  const totalCount = agentsById.size;
  if (totalCount <= maxTabs) {
    return { archivedIds: [], totalCount };
  }

  const excessCount = totalCount - maxTabs;
  const archivable = [...agentsById.values()]
    .filter((candidate) =>
      candidate.id !== keepAgentId
      && candidate.status !== "running"
      && candidate.status !== "initializing")
    .sort((a, b) => {
      const delta = parseCreatedAtMs(a.createdAt) - parseCreatedAtMs(b.createdAt);
      return delta !== 0 ? delta : String(a.id).localeCompare(String(b.id));
    });

  const archivedIds = [];
  for (const candidate of archivable.slice(0, excessCount)) {
    try {
      await client.agents.ref(candidate.id).archive();
      archivedIds.push(candidate.id);
    } catch (error) {
      logger.error(`Failed to archive older Paseo tab ${candidate.id}: ${error?.message || String(error)}`);
    }
  }
  return { archivedIds, totalCount };
}

export async function runPaseoBridge(request, deps = {}) {
  const createClient = deps.createClient ?? createPaseoClient;
  const stopAgent = deps.stopAgent ?? defaultStopAgent;
  const shareAgent = deps.shareAgent ?? defaultShareAgent;
  const stdout = deps.stdout ?? process.stdout;
  const stderr = deps.stderr ?? process.stderr;
  const exit = deps.exit ?? ((code) => process.exit(code));
  const signalTarget = deps.signalTarget ?? process;
  const maxTabs = deps.maxTabs ?? MAX_ACTIVE_WORKSPACE_TABS;
  const logError = (message) => stderr.write(`${message}\n`);

  const client = createClient({
    url: process.env.PASEO_WS_URL || "ws://127.0.0.1:6767/ws",
    password: process.env.PASEO_DAEMON_PASSWORD || undefined,
  });

  let workspace = null;
  let activeAgent = null;
  let runningAgent = null;
  let prunePromise = null;
  let closePromise = null;
  let shuttingDown = false;

  const pruneOnce = () => {
    if (!prunePromise) {
      const workspaceId = workspace?.id || activeAgent?.workspaceId;
      if (!workspaceId || !activeAgent) {
        prunePromise = Promise.resolve();
      } else {
        prunePromise = pruneOlderWorkspaceTabs(client, {
          workspaceId,
          keepAgentId: activeAgent.id,
          maxTabs,
          logger: { error: logError },
        }).catch((error) => {
          logError(`Failed to prune older Paseo tabs: ${error?.message || String(error)}`);
        });
      }
    }
    return prunePromise;
  };

  const closeClientOnce = () => {
    if (!closePromise) {
      closePromise = Promise.resolve()
        .then(() => client.close())
        .catch(() => {
          // Closing a failed connection must not hide the original error.
        });
    }
    return closePromise;
  };

  const cleanupOnSignal = async () => {
    if (shuttingDown) return;
    shuttingDown = true;
    const active = runningAgent;
    runningAgent = null;
    if (active) {
      try { await stopAgent(active.id); } catch {}
    }
    await pruneOnce();
    await closeClientOnce();
    exit(1);
  };

  const signalListeners = [];
  if (signalTarget) {
    for (const signal of ["SIGTERM", "SIGINT"]) {
      const listener = () => {
        void cleanupOnSignal();
      };
      signalTarget.on(signal, listener);
      signalListeners.push([signal, listener]);
    }
  }

  try {
    await client.connect();
    workspace = await client.workspaces.open({ cwd: request.cwd || process.cwd() });
    const resumeAgentId = typeof request.agentId === "string" && request.agentId.trim()
      ? request.agentId.trim()
      : null;
    const isResume = resumeAgentId !== null;
    if (isResume) {
      const agentRef = client.agents.ref(resumeAgentId);
      const refreshed = await agentRef.refresh();
      const snapshot = refreshed?.agent ?? agentRef.current?.() ?? null;
      if (!snapshot) {
        throw new Error(`Paseo session unavailable: agent ${resumeAgentId} not found`);
      }
      if (snapshot.archivedAt) {
        throw new Error(`Paseo session unavailable: agent ${resumeAgentId} is archived`);
      }
      if (snapshot.labels?.source !== BRIDGE_SOURCE_LABEL) {
        throw new Error(`Paseo session unavailable: agent ${resumeAgentId} is not a ${BRIDGE_SOURCE_LABEL} agent`);
      }
      if (snapshot.status === "running" || snapshot.status === "initializing") {
        throw new Error(`Paseo session unavailable: agent ${resumeAgentId} is ${snapshot.status}`);
      }
      activeAgent = agentRef;
    } else {
      activeAgent = await workspace.agents.create({
        config: {
          provider: request.provider,
          systemPrompt: request.systemPrompt || "",
          options: {
            permission: {
              // read bypasses .gitignore/.ignore (direct path), so keep it
              // scoped to cached images; exact dir entry needed for listing.
              read: { "*": "deny", "data/matrix-images": "allow", "data/matrix-images/**": "allow", "**/data/matrix-images": "allow", "**/data/matrix-images/**": "allow" },
              list: { "*": "deny", "data/matrix-images": "allow", "data/matrix-images/**": "allow", "**/data/matrix-images": "allow", "**/data/matrix-images/**": "allow" },
              // glob/grep run ripgrep, which honors .gitignore/.ignore, so
              // "*" is safe: ignored files (config.json, rest of data/) stay
              // invisible. grep permission checks the regex pattern itself,
              // so a path-scoped allow would block every real search.
              glob: "allow",
              grep: "allow",
              edit: "deny",
              bash: "deny",
              task: "deny",
              external_directory: "deny",
              lsp: "deny",
              skill: { "*": "deny" },
              todowrite: "allow",
              question: "deny",
              webfetch: "deny",
              websearch: "allow",
              codesearch: "allow",
              doom_loop: "deny",
              repo_clone: "deny",
              repo_overview: "deny",
            },
          },
        },
        prompt: request.prompt,
        outputSchema: {
          type: "object",
          properties: { answer: { type: "string" } },
          required: ["answer"],
          additionalProperties: false,
        },
        labels: { source: BRIDGE_SOURCE_LABEL },
      });
    }
    runningAgent = activeAgent;

    let reportUsageLimit;
    const usageLimitFailure = new Promise((resolve) => {
      reportUsageLimit = (message) => resolve({ type: "usage_limit", message });
    });

    const timeline = activeAgent.timeline.subscribe(({ event }) => {
      const message = extractErrorMessage(event);
      if (isUsageLimitError(message)) reportUsageLimit(message);
    });

    let result;
    try {
      await timeline.ready;
      if (isResume) {
        // Subscription live before send; no tail refetch — past turns carry
        // no usage-limit signal for this one.
        await activeAgent.send(request.prompt);
      } else {
        const recent = await activeAgent.timeline.refetch({ direction: "tail", limit: 100 });
        const missedUsageLimit = recent.entries.find(({ item }) =>
          item?.type === "error" && isUsageLimitError(item.message));
        if (missedUsageLimit) reportUsageLimit(missedUsageLimit.item.message);
      }

      const timeoutMs = typeof request.timeoutMs === "number" && request.timeoutMs > 10000
        ? request.timeoutMs - 5000
        : (request.timeoutMs || 1200000);

      while (true) {
        const outcome = await Promise.race([
          activeAgent.waitForFinish(timeoutMs).then((finished) => ({ type: "result", finished })),
          usageLimitFailure,
        ]);

        const usageLimitMessage = outcome.type === "usage_limit"
          ? outcome.message
          : isUsageLimitError(outcome.finished?.error) ? outcome.finished.error : null;

        if (usageLimitMessage) {
          const agentToStop = runningAgent;
          runningAgent = null;
          if (agentToStop) {
            await stopAgent(agentToStop.id);
          }
          throw new Error(usageLimitMessage);
        }

        if (outcome.finished.status !== "timeout") {
          result = outcome.finished;
          if (result.status === "idle" || result.status === "error") {
            runningAgent = null;
          }
          break;
        } else {
          // waitForFinish hit the internal timeoutMs
          throw new Error(`Paseo turn timed out after ${Math.round(timeoutMs / 1000)}s`);
        }
      }
    } finally {
      await timeline.release();
    }

    if (result.status !== "idle" || !result.lastMessage) {
      throw new Error(result.error || `Paseo turn ended with status ${result.status}`);
    }
    let answer = null;
    try {
      const parsed = JSON.parse(result.lastMessage);
      if (typeof parsed.answer === "string" && parsed.answer.trim()) {
        answer = parsed.answer;
      }
    } catch {}
    if (!answer) {
      // Resumed turns have no outputSchema; providers may answer plain text.
      if (typeof result.lastMessage === "string" && result.lastMessage.trim()) {
        answer = result.lastMessage.trim();
      } else {
        throw new Error("Paseo returned no schema answer");
      }
    }

    let shareUrl = null;
    if (request.shareConversation === true) {
      try {
        shareUrl = await shareAgent(activeAgent.id);
      } catch (error) {
        logError(`Chat-Share failed: ${error?.message || String(error)}`);
      }
    }

    await pruneOnce();
    const resultPayload = { answer, agentId: activeAgent.id, ...(shareUrl ? { shareUrl } : {}) };
    stdout.write(JSON.stringify(resultPayload) + "\n");
    return { ok: true, ...resultPayload };
  } catch (error) {
    const message = error?.message || String(error);
    logError(message);
    return { ok: false, error: message };
  } finally {
    if (signalTarget) {
      for (const [signal, listener] of signalListeners) {
        signalTarget.off(signal, listener);
      }
    }
    if (runningAgent && !shuttingDown) {
      const agentToStop = runningAgent;
      runningAgent = null;
      try {
        await stopAgent(agentToStop.id);
      } catch {}
    }
    if (!shuttingDown) {
      await pruneOnce();
      await closeClientOnce();
    }
  }
}
