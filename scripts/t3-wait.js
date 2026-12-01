// Load this function expression in functions.exec. It only waits or reads T3 metadata.
(async function waitForT3({ tools, terminal, checkpoint, checkpointKey, nextCycle = false }) {
  const pollMs = 300_000;
  const cycleMs = 45 * 60 * 1000;
  const logLimit = 4096;
  const errorLimit = 1024;
  const saved = checkpoint ?? (checkpointKey ? load(checkpointKey) : null) ?? {};
  let current = terminal ?? {};
  const state = {
    ...saved,
    status: saved.status ?? "unknown",
    session_id: saved.session_id ?? current.session_id ?? null,
    threadId: saved.threadId ?? null,
    runId: saved.runId ?? null,
    deadlineAt: saved.deadlineAt ?? null,
    result: saved.result ?? null,
    logTail: saved.logTail ?? "",
    droppedLogChars: saved.droppedLogChars ?? 0,
    toolOutputTruncated: saved.toolOutputTruncated ?? false,
    lastError: saved.lastError ?? null,
    lastChunkId: saved.lastChunkId ?? null,
    pendingResult: saved.pendingResult ?? "",
    logContinuation: saved.logContinuation ?? false,
  };
  delete state.output;
  const persist = () => { if (checkpointKey) store(checkpointKey, state); };
  const finish = (status, runState = null) => {
    state.status = status;
    state.runState = runState;
    persist();
    return { status, checkpoint: state };
  };
  const rememberError = (error) => { state.lastError = String(error?.message ?? error).slice(-errorLimit); };
  const addLog = (line) => {
    const combined = state.logTail + line;
    state.droppedLogChars += Math.max(0, combined.length - logLimit);
    state.logTail = combined.slice(-logLimit);
    if (/\b(fatal|failed|error|exception|traceback)\b/i.test(line)) rememberError(line);
  };

  function recordResult(line) {
    try {
      const result = JSON.parse(line);
      if (!result.threadId || !result.runId || typeof result.status !== "string" ||
          (state.threadId && state.threadId !== result.threadId) ||
          (state.runId && state.runId !== result.runId)) return false;
      state.threadId = result.threadId;
      state.runId = result.runId;
      state.result = result;
      if (result.error) rememberError(result.error);
      return true;
    } catch {
      return false;
    }
  }

  function collect(chunk) {
    state.lastChunkId = chunk.chunk_id ?? state.lastChunkId;
    state.toolOutputTruncated ||= chunk.original_token_count > 16_000;
    const lines = (state.pendingResult + (chunk.output ?? "")).split("\n");
    const tail = lines.pop();
    state.pendingResult = "";
    for (const line of lines) {
      if (state.logContinuation || !recordResult(line)) addLog(line + "\n");
      state.logContinuation = false;
    }
    if (!tail) return;
    // T3 emits an envelope on one line. Keep its fragments separately from ordinary logs.
    const prefix = '{"threadId"';
    const start = tail.trimStart();
    if (!state.logContinuation && (start.startsWith(prefix) || (start && prefix.startsWith(start)))) {
      if (!recordResult(tail)) state.pendingResult = tail;
    } else {
      addLog(tail);
      state.logContinuation = true;
    }
  }

  const terminalStatus = (status) => ({
    completed: "completed",
    waiting: "blocked",
    blocked: "blocked",
    awaiting_input: "blocked",
    failed: "error",
    error: "error",
    cancelled: "error",
    interrupted: "error",
    rolled_back: "error",
  })[status];

  async function readOriginalRun() {
    if (!state.threadId && (!state.project || !state.title || !state.marker)) return null;
    const quote = (value) => "'" + String(value ?? "").replaceAll("'", "''") + "'";
    const cmd = [
      "$ErrorActionPreference = 'Stop'",
      '$t3 = "$env:USERPROFILE/.t3/bin/t3.cmd"',
      "$thread = " + quote(state.threadId),
      "$project = " + quote(state.project),
      "$title = " + quote(state.title),
      "$marker = " + quote(state.marker),
      "$run = " + quote(state.runId),
      "if (!$thread) {",
      "  $raw = & $t3 thread list --json --project $project",
      "  if ($LASTEXITCODE) { throw 'T3 thread list failed' }",
      "  $threads = @(($raw -join [char]10) | ConvertFrom-Json | Where-Object { $_.title -ceq $title })",
      "  if ($threads.Count -ne 1) { throw 'Expected one thread with the dispatch title' }",
      "  $thread = $threads[0].threadId",
      "}",
      "$raw = & $t3 thread show --json --messages 30 $thread",
      "if ($LASTEXITCODE) { throw 'T3 thread show failed' }",
      "$record = ($raw -join [char]10) | ConvertFrom-Json",
      "if (!$run -and $marker) {",
      "  $runs = @($record.messages | Where-Object { $_.role -eq 'user' -and $_.runId -and ($_.text -split '\\r?\\n')[0] -ceq $marker } | Select-Object -ExpandProperty runId -Unique)",
      "  if ($runs.Count -eq 1) { $run = $runs[0] }",
      "}",
      "$latest = $run -and $run -ceq $record.thread.latestRunId",
      "$active = $run -and $run -ceq $record.thread.activeRunId",
      "$status = if ($latest) { $record.thread.status } elseif ($active) { 'running' } else { 'unknown' }",
      "if ($active -and $record.thread.pendingRequestCount -gt 0) { $status = 'blocked' }",
      "$reply = $null",
      "if ($status -ceq 'completed') { $reply = ($record.messages | Where-Object { $_.role -eq 'assistant' -and $_.runId -ceq $run } | Select-Object -Last 1).text }",
      "[pscustomobject]@{ threadId = $record.thread.threadId; runId = $run; status = $status; active = [bool]$active; reply = $reply; error = if ($latest) { $record.error } else { $null } } | ConvertTo-Json -Compress",
    ].join("\n");
    const receipt = await tools.exec_command({
      cmd,
      ...(state.project ? { workdir: state.project } : {}),
      sandbox_permissions: "require_escalated",
      justification: "允许只读查看原 T3 Thread 与 Run 的状态和结果吗？",
      max_output_tokens: 16_000,
    });
    if (receipt.exit_code !== 0) throw new Error(receipt.output || "Cannot read original T3 run.");
    const run = JSON.parse(receipt.output.trim());
    if ((state.threadId && state.threadId !== run.threadId) ||
        (state.runId && state.runId !== run.runId)) return null;
    state.threadId ??= run.threadId;
    state.runId ??= run.runId || null;
    return run.runId ? run : null;
  }

  if (saved.session_id && current.session_id && saved.session_id !== current.session_id) {
    rememberError("The supplied terminal session differs from the original session.");
    return finish("error", saved.runState ?? null);
  }
  if (saved.output) collect({ output: saved.output });
  if (state.result && terminalStatus(state.result.status) && terminalStatus(state.result.status) !== "blocked") {
    return finish(terminalStatus(state.result.status), state.result.status);
  }
  if (nextCycle) {
    if (saved.status !== "checkpoint" || !Number.isFinite(saved.deadlineAt) || Date.now() < saved.deadlineAt) {
      rememberError("A new cycle requires an expired health checkpoint.");
      return finish("error", saved.runState ?? null);
    }
    state.deadlineAt = Date.now() + cycleMs;
    state.status = "unknown";
  } else if (!Number.isFinite(state.deadlineAt) && terminal && !saved.session_id && !saved.deadlineAt) {
    state.deadlineAt = Date.now() + cycleMs;
  }

  collect(current);
  persist(); // Preserve the absolute deadline and session before entering the outer wait.
  let readError = null;
  while (state.session_id && current.exit_code == null && Number.isFinite(state.deadlineAt) && !state.result) {
    const remaining = state.deadlineAt - Date.now();
    if (remaining <= 0) break;
    if (remaining < 5_000) {
      await new Promise((resolve) => setTimeout(resolve, remaining));
      break; // Empty reads have a five-second floor.
    }
    try {
      current = await tools.write_stdin({
        session_id: state.session_id,
        chars: "",
        yield_time_ms: Math.min(pollMs, remaining),
        max_output_tokens: 16_000,
      });
      collect(current);
      state.session_id = current.session_id ?? state.session_id;
      persist();
    } catch (error) {
      readError = error;
      rememberError(error);
      break;
    }
  }

  if (current.exit_code != null) state.exitCode = current.exit_code;
  if (state.result && terminalStatus(state.result.status) && (!saved.result || current.exit_code != null)) {
    return finish(terminalStatus(state.result.status), state.result.status);
  }

  // Terminal failures and health checkpoints both require a read of the original run.
  try {
    const run = await readOriginalRun();
    if (!run) return finish("unknown");
    const outcome = terminalStatus(run.status);
    if (outcome) {
      state.result = run;
      if (run.error) rememberError(run.error);
      return finish(outcome, run.status);
    }
    if (run.active || ["running", "queued", "working", "in_progress"].includes(run.status)) {
      if (Number.isFinite(state.deadlineAt) && Date.now() >= state.deadlineAt) return finish("checkpoint", "running");
      rememberError(readError ?? "Original run is active, but its local wait cannot continue.");
      return finish("error", "running");
    }
    return finish("unknown", run.status);
  } catch (error) {
    rememberError(error);
    return finish("unknown");
  }
})
