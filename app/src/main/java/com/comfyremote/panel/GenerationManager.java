package com.comfyremote.panel;

import android.content.Context;

import org.json.JSONObject;

import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * V1.9 queue engine. UI submissions are snapshotted immediately and a single-thread
 * submitter preserves tap order. ComfyUI remains the source of truth for GPU order.
 */
public final class GenerationManager {
    public interface JobListener { void onJobChanged(JobRecord job); }

    private static final ExecutorService SUBMITTER = Executors.newSingleThreadExecutor();
    private static final ExecutorService MONITOR_POOL = Executors.newCachedThreadPool();
    private static final java.util.concurrent.ScheduledExecutorService PROGRESS_WRITER = Executors.newSingleThreadScheduledExecutor();
    private static final Set<String> SUBMITTING = ConcurrentHashMap.newKeySet();
    private static final Set<String> CHECKING_SUBMISSIONS = ConcurrentHashMap.newKeySet();
    private static final Map<String,Long> LAST_RECEIPT_CHECK = new ConcurrentHashMap<>();
    private static final Map<String,Long> LAST_SOCKET_ATTEMPT = new ConcurrentHashMap<>();
    private static final Set<String> MONITORING = ConcurrentHashMap.newKeySet();
    private static final Map<String, MonitorSignal> MONITOR_SIGNALS = new ConcurrentHashMap<>();
    private static final class MonitorSignal { boolean urgent; }
    private static final java.util.concurrent.atomic.AtomicBoolean RESUMING = new java.util.concurrent.atomic.AtomicBoolean();
    private static final Set<JobListener> LISTENERS = new CopyOnWriteArraySet<>();
    private static final Map<String, ComfyProgressSocket.Handle> SOCKETS = new ConcurrentHashMap<>();
    private static final Map<String, Long> SOCKET_TOKENS = new ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicLong NEXT_SOCKET_TOKEN = new java.util.concurrent.atomic.AtomicLong();
    // V2.3: best-effort execution timestamps for output nodes, used to identify the last generated image.
    private static final Map<String, Map<String, Long>> NODE_EXECUTED_AT = new ConcurrentHashMap<>();

    private GenerationManager() {}

    public static void addListener(JobListener l) { if (l != null) LISTENERS.add(l); }
    public static void removeListener(JobListener l) { if (l != null) LISTENERS.remove(l); }

    public static void enqueueSubmission(Context context, String localId) {
        if (localId == null || localId.isEmpty() || !SUBMITTING.add(localId)) return;
        Context app = context.getApplicationContext();
        SUBMITTER.submit(() -> {
            try { submitStoredJob(app, localId); }
            finally { SUBMITTING.remove(localId); }
        });
    }

    public static void resumePending(Context context, String fallbackServer) {
        if (!RESUMING.compareAndSet(false, true)) return;
        Context app = context.getApplicationContext();
        MONITOR_POOL.submit(() -> {
            try { resumePendingInBackground(app, fallbackServer); }
            finally { RESUMING.set(false); }
        });
    }

    private static void resumePendingInBackground(Context app, String fallbackServer) {
        List<JobRecord> jobs = JobStore.list(app);
        List<JobRecord> local = new ArrayList<>();
        for (JobRecord job : jobs) {
            if (job.isTerminal()) continue;
            if((job.promptId==null||job.promptId.isEmpty()) &&
                    (JobRecord.SUBMISSION_UNKNOWN.equals(job.status)||
                    (JobRecord.SUBMITTING.equals(job.status)&&!"preparing".equals(job.submissionPhase)))){
                if(!SUBMITTING.contains(job.localId))checkSubmissionReceipt(app,job.localId);
                continue;
            }
            if ((job.promptId == null || job.promptId.isEmpty()) && job.hasSubmissionPayload() &&
                    (JobRecord.LOCAL_QUEUED.equals(job.status) || JobRecord.SUBMITTING.equals(job.status))) {
                local.add(job);
            } else if (job.promptId != null && !job.promptId.isEmpty()) {
                ensureProgressSocket(app,job,serverFor(job,fallbackServer));
                monitorPrompt(app, serverFor(job, fallbackServer), job.localId, job.promptId);
            }
        }
        local.sort(Comparator.comparingLong(j -> j.submittedAt));
        for (JobRecord job : local) enqueueSubmission(app, job.localId);
    }

    private static void submitStoredJob(Context context, String localId) {
        JobRecord job = JobStore.find(context, localId);
        if (job == null || job.isTerminal() || !job.hasSubmissionPayload()) return;
        if(JobRecord.SUBMISSION_UNKNOWN.equals(job.status)||"attempted".equals(job.submissionPhase)){
            checkSubmissionReceipt(context,localId);return;
        }
        String server = serverFor(job, "8188");
        boolean requestStarted=false;
        try {
            job = JobStore.loadSubmission(context, localId);
            JobStore.markSubmitting(context, localId);
            notifyListeners(JobStore.find(context, localId));
            ComfyApiClient api = new ComfyApiClient(server);
            // The original Qwen Image 2.1 collection uses QW21-%date:yyyyMMddhhmmss%.
            // Default SaveImage treats this as literal text on affected installations.
            // Resolve only in the submission copy and append a stable per-job suffix,
            // preventing separate prompts from referring to the same server filename.
            JSONObject submittedPrompt = new JSONObject(job.promptJson);
            java.util.Iterator<String> nodes = submittedPrompt.keys();
            while (nodes.hasNext()) {
                JSONObject node = submittedPrompt.optJSONObject(nodes.next());
                if (node == null) continue;
                JSONObject inputs = node.optJSONObject("inputs");
                if (inputs == null) continue;
                Object value = inputs.opt("filename_prefix");
                if (!(value instanceof String)) continue;
                String replacement = SubmissionFilenamePolicy.forTask((String) value, job.localId, job.submittedAt);
                if (!replacement.equals(value)) inputs.put("filename_prefix", replacement);
            }
            // V2.8.4: recover correct JSON types from live COMBO definitions for
            // existing profiles saved by old releases (e.g. CreateVideo.bit_depth "8" -> 8).
            // This runs off the main thread and only fetches schemas for suspect values.
            // Server-side validation remains authoritative if schema lookup is unavailable.
            boolean requiresVideoGuard = SaveVideoFormatGuard.hasSaveVideo(submittedPrompt);
            boolean requiresSeedResolution = SeedPolicy.needsResolution(submittedPrompt);
            JSONObject submissionInfo = null;
            boolean requiresDynamicCheck =
                    PromptValueNormalizer.needsRequiredDynamicInspection(submittedPrompt);
            if (requiresSeedResolution || requiresVideoGuard || requiresDynamicCheck ||
                    PromptValueNormalizer.needsComboNormalization(submittedPrompt)) {
                try {
                    JSONObject objectInfo = WorkflowUiConverter.getObjectInfoCached(server);
                    submissionInfo = objectInfo;
                    PromptValueNormalizer.normalizeComboValues(submittedPrompt, objectInfo);
                    JSONObject configuredPrompt = null;
                    if (DynamicComboGuard.needsUiRecovery(submittedPrompt, objectInfo) &&
                            job.workflowId != null && !job.workflowId.isEmpty()) {
                        WorkflowProfile profile = WorkflowStore.loadById(context, job.workflowId);
                        JSONObject sourceUi = profile == null ? null : profile.uiObjectOrNull();
                        if (sourceUi != null) configuredPrompt = DynamicComboGuard.configuredFromUi(sourceUi);
                    }
                    DynamicComboGuard.repair(submittedPrompt, objectInfo, configuredPrompt);
                    // Guard ALL native SaveVideo nodes, not just schema fields marked
                    // COMFY_DYNAMICCOMBO_V3 / required. ComfyUI revisions can expose
                    // format as plain COMBO or under optional in /object_info.
                    if (requiresVideoGuard) {
                        // A previously saved subworkflow can carry an incorrectly mapped
                        // {"codec":...} object in SaveVideo.format. Recover the
                        // actual format widget from the original UI before fallback.
                        if (SaveVideoFormatGuard.needsUiRecovery(submittedPrompt) &&
                                job.workflowId != null && !job.workflowId.isEmpty()) {
                            try {
                                WorkflowProfile originalProfile =
                                        WorkflowStore.loadById(context, job.workflowId);
                                if (originalProfile != null)
                                    SaveVideoFormatGuard.repairConvertedBranch(
                                            originalProfile.uiObjectOrNull(), submittedPrompt, objectInfo);
                            } catch (Exception e) {
                                android.util.Log.w("GenerationManager",
                                        "无法从原始 UI 恢复 SaveVideo 格式，改用服务器节点定义", e);
                            }
                        }
                        SaveVideoFormatGuard.ensureSubmissionFormats(submittedPrompt, objectInfo);
                    }
                    PromptValueNormalizer.ensureRequiredDynamicInputs(submittedPrompt, objectInfo);
                } catch (Exception e) {
                    if (requiresSeedResolution || requiresVideoGuard || requiresDynamicCheck)
                        throw new Exception("提交参数检查失败：" + safeMessage(e), e);
                    android.util.Log.w("GenerationManager", "跳过 COMBO 类型兼容预检查", e);
                }
            }
            JSONObject seeds = SeedPolicy.resolve(submittedPrompt, submissionInfo);
            JobStore.freezeSubmission(context, localId, submittedPrompt, seeds);
            JobStore.markSubmissionAttempted(context,localId,api.getClientId());
            JobRecord beforePost=JobStore.find(context,localId);
            if(beforePost==null||beforePost.isTerminal())return;
            requestStarted=true;
            String promptId = api.queuePrompt(submittedPrompt);
            JobRecord afterSubmit = JobStore.find(context, localId);
            if (afterSubmit == null || afterSubmit.isTerminal()) {
                try { api.deleteQueuePrompt(promptId); } catch (Exception ignored) {}
                return;
            }
            JobStore.attachPrompt(context, localId, promptId, api.getClientId());
            notifyListeners(JobStore.find(context, localId));
            startProgressSocket(context, localId, promptId, api.getClientId(), server);
            monitorPrompt(context, server, localId, promptId);
        } catch (Exception e) {
            JobRecord current = JobStore.find(context, localId);
            if (current != null && !current.isTerminal()) {
                boolean rejected=e instanceof ComfyApiClient.HttpFailure &&
                        ((ComfyApiClient.HttpFailure)e).code>=400&&((ComfyApiClient.HttpFailure)e).code<500&&
                        ((ComfyApiClient.HttpFailure)e).code!=408;
                if(requestStarted&&!rejected){
                    update(context,localId,JobRecord.SUBMISSION_UNKNOWN,"提交回执未确认，请核对服务器状态；本任务不会自动重发",-1);
                    checkSubmissionReceipt(context,localId);return;
                }
                String error = "提交失败：" + safeMessage(e);
                JobStore.saveErrorDetails(context, localId, error);
                update(context, localId, JobRecord.FAILED,
                        error.length() > 750 ? error.substring(0, 750) + "…" : error, 0);
            }
        }
    }

    public static void checkSubmissionReceipt(Context context,String localId){
        if(!CHECKING_SUBMISSIONS.add(localId))return;
        Context app=context.getApplicationContext();
        SUBMITTER.execute(()->{
            try{
                JobRecord job=JobStore.find(app,localId);if(job==null||job.isTerminal()||!safe(job.promptId).isEmpty())return;
                long now=android.os.SystemClock.elapsedRealtime();Long previous=LAST_RECEIPT_CHECK.get(localId);
                if(previous!=null&&now-previous<60000)return;
                LAST_RECEIPT_CHECK.put(localId,now);
                if(safe(job.clientId).isEmpty()){
                    update(app,localId,JobRecord.SUBMISSION_UNKNOWN,"旧版本未保存回执标识，请在电脑确认任务；本任务不会自动重发",-1);return;
                }
                update(app,localId,JobRecord.SUBMISSION_UNKNOWN,"正在核对服务器回执；不会自动重发",-1);
                String id=new ComfyApiClient(serverFor(job,"8188")).findSubmissionReceipt(job.clientId);
                JobRecord latest=JobStore.find(app,localId);if(latest==null||latest.isTerminal())return;
                if(!id.isEmpty()){
                    JobStore.attachPrompt(app,localId,id,job.clientId);notifyListeners(JobStore.find(app,localId));
                    startProgressSocket(app,localId,id,job.clientId,serverFor(job,"8188"));
                    monitorPrompt(app,serverFor(job,"8188"),localId,id);LAST_RECEIPT_CHECK.remove(localId);
                }else update(app,localId,JobRecord.SUBMISSION_UNKNOWN,"未找到回执。请在电脑确认任务；核对范围为队列与最近 5 个历史任务，不会自动重发",-1);
            }catch(Exception error){update(app,localId,JobRecord.SUBMISSION_UNKNOWN,"回执核对暂不可用；不会自动重发。稍后可再次核对",-1);}
            finally{CHECKING_SUBMISSIONS.remove(localId);}
        });
    }

    private static void ensureProgressSocket(Context context,JobRecord job,String server){
        if(safe(job.clientId).isEmpty())return;
        synchronized(SOCKETS){
            ComfyProgressSocket.Handle handle=SOCKETS.get(job.promptId);
            long now=android.os.SystemClock.elapsedRealtime();Long last=LAST_SOCKET_ATTEMPT.get(job.promptId);
            if((handle==null||!handle.isActive())&&(last==null||now-last>=30000))
                startProgressSocket(context,job.localId,job.promptId,job.clientId,server);
        }
    }

    private static void startProgressSocket(Context context, String localId, String promptId, String clientId, String server) {
        closeSocket(promptId);
        final long socketToken = NEXT_SOCKET_TOKEN.incrementAndGet();
        SOCKET_TOKENS.put(promptId, socketToken);
        LAST_SOCKET_ATTEMPT.put(promptId,android.os.SystemClock.elapsedRealtime());
        try {
            ComfyProgressSocket.Handle handle = ComfyProgressSocket.connect(server, clientId, new ComfyProgressSocket.Listener() {
                private long lastProgressAt;
                private final Object eventLock = new Object();
                private int eventGeneration;
                private Runnable pendingProgress;
                private boolean progressScheduled;
                private String lastProgressNode = "";
                private double lastValue, lastMax;
                private void invalidateProgress() {
                    synchronized (eventLock) { eventGeneration++; pendingProgress = null; lastProgressAt = 0; }
                }
                private void measured(double value, double max, String node, String label, String message) {
                    if (!Double.isFinite(value) || !Double.isFinite(max) || max <= 0) return;
                    synchronized (eventLock) {
                        int epoch = eventGeneration;
                        Runnable write = () -> { synchronized (eventLock) {
                            if (epoch != eventGeneration || !Long.valueOf(socketToken).equals(SOCKET_TOKENS.get(promptId))) return;
                            JobStore.updateNodeProgress(context, localId, value, max, node, label, message);
                            notifyListeners(JobStore.find(context, localId));
                        }};
                        long now = android.os.SystemClock.elapsedRealtime();
                        boolean boundary = !node.equals(lastProgressNode) || value < lastValue || max != lastMax || value >= max;
                        lastProgressNode = node; lastValue = value; lastMax = max;
                        if (boundary || lastProgressAt == 0 || now - lastProgressAt >= 250) {
                            pendingProgress = null; lastProgressAt = now; write.run();
                        } else {
                            pendingProgress = write;
                            if (!progressScheduled) {
                                progressScheduled = true;
                                PROGRESS_WRITER.schedule(() -> { synchronized (eventLock) {
                                    progressScheduled = false;
                                    Runnable latest = pendingProgress; pendingProgress = null;
                                    lastProgressAt = android.os.SystemClock.elapsedRealtime();
                                    if (latest != null) latest.run();
                                }}, 250, java.util.concurrent.TimeUnit.MILLISECONDS);
                            }
                        }
                    }
                }
                private String directorNode = "";
                private boolean matches(String p) { return promptId.equals(p) && Long.valueOf(socketToken).equals(SOCKET_TOKENS.get(promptId)); }
                private boolean scopedCustom(String p, String node) {
                    if (!Long.valueOf(socketToken).equals(SOCKET_TOKENS.get(promptId))) return false;
                    if (p != null && !p.isEmpty()) return matches(p);
                    JobRecord current = JobStore.find(context, localId);
                    // Legacy custom events omit prompt_id. Accept only a node already
                    // confirmed executing for this task, never a blank-id progress broadcast.
                    return current != null && !current.isTerminal() && JobRecord.RUNNING.equals(current.status)
                            && node != null && !node.isEmpty() && node.equals(current.currentNode);
                }

                @Override public void onProgress(String p, int value, int max, String node) {
                    if (!matches(p) || max <= 0 || (!directorNode.isEmpty() && directorNode.equals(node))) return;
                    measured(value, max, node, "当前节点进度", "正在执行节点 " + node);
                }

                @Override public void onDirectorProgress(String p, String node, int percent, String message) {
                    if (!scopedCustom(p, node)) return;
                    directorNode = node;
                    measured(percent, 100, node, "导演台节点进度", message);
                }

                @Override public void onDirectorValues(String p, String node, double value, double max, String message) {
                    if (!scopedCustom(p, node)) return;
                    directorNode = node;
                    measured(value, max, node, "导演台节点进度", message);
                }

                @Override public void onPhase(String p, String node, String message) {
                    if (!scopedCustom(p, node)) return;
                    invalidateProgress(); directorNode = "";
                    JobStore.markPhase(context, localId, node, message);
                    notifyListeners(JobStore.find(context, localId));
                }

                @Override public void onProgressState(String p, JSONObject nodes) {
                    if (!matches(p)) return;
                    JobRecord current = JobStore.find(context, localId);
                    if (current == null || current.isTerminal()) return;
                    String chosen = ProgressDisplay.activeNode(nodes, current.currentNode);
                    if (chosen.isEmpty() || chosen.equals(directorNode)) return;
                    JSONObject state = nodes.optJSONObject(chosen);
                    double max = state.optDouble("max", 0), value = state.optDouble("value", 0);
                    if (max > 0) measured(value, max, chosen, "当前节点进度", "正在执行节点 " + chosen);
                    else {
                        invalidateProgress();
                        JobStore.markPhase(context, localId, chosen, "正在执行节点 " + chosen + "（服务器未提供步数）");
                        notifyListeners(JobStore.find(context, localId));
                    }
                }

                @Override public void onExecutionEnd(String p) {
                    if (!matches(p)) return;
                    invalidateProgress();
                    JobStore.updateStatus(context, localId, JobRecord.SYNCING, "执行已结束，正在向服务器确认结果", -1);
                    notifyListeners(JobStore.find(context, localId));
                }

                @Override public void onExecuting(String p, String node) {
                    if ((p == null || p.isEmpty()) && node != null && !node.isEmpty()) {
                        // Core ComfyUI sends the reconnect node without a prompt_id. Verify
                        // this task is really running before assigning that node to it.
                        final int request;
                        synchronized (eventLock) { request = eventGeneration; }
                        MONITOR_POOL.execute(() -> {
                            try {
                                if (!ComfyApiClient.QUEUE_RUNNING.equals(new ComfyApiClient(server).getExecutionState(promptId))) return;
                                synchronized (eventLock) {
                                    if (request != eventGeneration || !Long.valueOf(socketToken).equals(SOCKET_TOKENS.get(promptId))) return;
                                    invalidateProgress();
                                    JobStore.markNodeExecuting(context, localId, node, "重新连接，服务器确认正在执行节点 " + node);
                                    notifyListeners(JobStore.find(context, localId));
                                }
                            } catch (Exception ignored) { /* The monitor keeps reconciling. */ }
                        });
                        return;
                    }
                    if (!matches(p)) return;
                    if (node != null && !node.isEmpty()) {
                        NODE_EXECUTED_AT.computeIfAbsent(promptId, x -> new ConcurrentHashMap<>())
                                .put(node, System.currentTimeMillis());
                        if (!node.equals(directorNode)) directorNode = "";
                        invalidateProgress();
                        JobStore.markNodeExecuting(context, localId, node, "正在执行节点 " + node);
                        notifyListeners(JobStore.find(context, localId));
                    }
                }

                @Override public void onExecutionStart(String p) {
                    if (!matches(p)) return;
                    invalidateProgress();
                    JobStore.markPhase(context, localId, "", "ComfyUI 已开始生成");
                    notifyListeners(JobStore.find(context, localId));
                }
            });
            SOCKETS.put(promptId, handle);
        } catch (Exception ignored) {}
    }

    /** A foreground visit should not wait out a background reconnect backoff. */
    public static void refreshActiveStatus(Context context) {
        Context app = context.getApplicationContext();
        MONITOR_POOL.execute(() -> {
            for (JobRecord job : JobStore.list(app)) {
                if (job.isTerminal() || safe(job.promptId).isEmpty()) continue;
                MonitorSignal signal = MONITOR_SIGNALS.computeIfAbsent(job.promptId, key -> new MonitorSignal());
                synchronized (signal) { signal.urgent = true; signal.notifyAll(); }
            }
        });
    }

    public static void monitorPrompt(Context context, String server, String localId, String promptId) {
        if (promptId == null || promptId.isEmpty()) return;
        if (!MONITORING.add(promptId)) return;
        MONITOR_SIGNALS.computeIfAbsent(promptId, key -> new MonitorSignal());
        Context app = context.getApplicationContext();
        MONITOR_POOL.submit(() -> {
            try { monitorLoop(app, server, localId, promptId); }
            finally {
                MONITORING.remove(promptId);
                MONITOR_SIGNALS.remove(promptId);
                NODE_EXECUTED_AT.remove(promptId);
                JobRecord j = JobStore.find(app, localId);
                if (j == null || j.isTerminal()) {closeSocket(promptId);LAST_SOCKET_ATTEMPT.remove(promptId);}
            }
        });
    }

    private static void monitorLoop(Context context, String server, String localId, String promptId) {
        ComfyApiClient api = new ComfyApiClient(server);
        int consecutiveNetworkErrors = 0;
        int stableOutputTicks = 0;

        LinkedHashMap<String, ImageRef> observed = new LinkedHashMap<>();
        JobRecord initial = JobStore.find(context, localId);
        int nextOrder = 0;
        if (initial != null) {
            for (ImageRef ref : initial.outputRefs()) {
                if (ref == null || ref.filename.isEmpty()) continue;
                observed.put(ref.key(), ref);
                nextOrder = Math.max(nextOrder, ref.outputOrder);
            }
        }

        for (int tick = 0; tick < 1800; tick++) {
            MonitorSignal signal = MONITOR_SIGNALS.computeIfAbsent(promptId, key -> new MonitorSignal());
            try { synchronized (signal) {
                if (!signal.urgent) signal.wait(Math.min(60000L, 5000L * (1L << Math.min(4, consecutiveNetworkErrors))));
                signal.urgent = false;
            }}
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
            JobRecord current = JobStore.find(context, localId);
            if (current == null || current.isTerminal()) return;
            ensureProgressSocket(context,current,server);

            try {
                long checkedAt = System.currentTimeMillis();
                String liveState = api.getExecutionState(promptId);
                checkedAt = Math.min(checkedAt, api.getExecutionStateObservedAt());
                JobRecord latest = JobStore.find(context, localId);
                if (latest == null || latest.isTerminal()) return;
                boolean applyState = latest.updatedAt <= checkedAt;
                if (applyState && ComfyApiClient.QUEUE_RUNNING.equals(liveState)) {
                    if (!JobRecord.RUNNING.equals(latest.status)) {
                        JobStore.markStarted(context, localId, "服务器确认任务正在执行；等待当前节点进度");
                        notifyListeners(JobStore.find(context, localId));
                    }
                }
                if (applyState && ComfyApiClient.QUEUE_PENDING.equals(liveState)) {
                    JobStore.markQueued(context, localId, "服务器确认任务仍在排队");
                    notifyListeners(JobStore.find(context, localId));
                }
                if ("cancelled".equals(liveState)) {
                    update(context, localId, JobRecord.CANCELLED, "服务器确认任务已取消", -1);
                    return;
                }
                JSONObject history = null;
                try { history = api.getHistoryStatusForPrompt(promptId); }
                catch (FileNotFoundException ignored) {}

                if (history != null) {
                    String err = api.historyError(history, promptId);
                    if (!err.isEmpty()) {
                        // Fetch the original graph only once on failure to retain node diagnostics.
                        try { history = api.getHistoryForPrompt(promptId); } catch (Exception ignored) {}
                        String detail = api.historyErrorDetails(history, promptId);
                        JobStore.saveErrorDetails(context, localId,
                                "Prompt ID: " + promptId + "\n" + detail);
                        update(context, localId, JobRecord.FAILED,
                                "ComfyUI 执行失败：" + err, 0);
                        return;
                    }

                    java.util.Set<String> allowedOutputs = current.selectedOutputNodeIds();
                    List<ImageRef> refs = api.parseAllImagesForPrompt(history, promptId, allowedOutputs);
                    org.json.JSONArray texts = TextOutputs.parse(history, promptId, allowedOutputs);
                    if (api.isHistoryCompleted(history, promptId) && (texts.length() > 0 || current.expectsTextOutput)) {
                        JobStore.complete(context, localId, refs, texts,
                                texts.length() > 0 ? "提示词生成完成，可查看或复制文本结果" : "执行已完成，文本节点未返回内容");
                        notifyListeners(JobStore.find(context, localId));
                        return;
                    }

                    int before = observed.size();
                    int orderBefore = nextOrder;
                    nextOrder = mergeObserved(promptId, observed, refs, nextOrder);
                    boolean outputsChanged = observed.size() != before || nextOrder != orderBefore;
                    if (outputsChanged) {
                        stableOutputTicks = 0;
                        JobStore.observeOutputs(context, localId, new ArrayList<>(observed.values()));
                        notifyListeners(JobStore.find(context, localId));
                    } else if (!observed.isEmpty()) {
                        stableOutputTicks++;
                    }

                    if (api.isHistoryCompleted(history, promptId)) {
                        // Do not finish on the first image. V2.3 waits for ComfyUI to mark the
                        // whole prompt complete, then the newest observed output becomes final.
                        if (observed.isEmpty()) {
                            List<ImageRef> fallbackRefs = new ArrayList<>();
                            try {
                                // Avoid loading hundreds of huge video prompt graphs into Android memory.
                                {
                                    for (ImageRef candidate : api.getGalleryHistoryRefs(15, 1000))
                                        if (promptId.equals(candidate.promptId) && (allowedOutputs.isEmpty() || allowedOutputs.contains(candidate.sourceNodeId)))
                                            fallbackRefs.add(candidate);
                                }
                            } catch (Exception ignored) {}
                            nextOrder = mergeObserved(promptId, observed, fallbackRefs, nextOrder);
                        }

                        if (!observed.isEmpty()) {
                            complete(context, localId, new ArrayList<>(observed.values()));
                            return;
                        }

                        JobStore.complete(context, localId, new ArrayList<>(),
                                "ComfyUI 已确认执行完成，但选定输出未返回可下载的媒体记录；请检查保存节点和输出选择");
                        notifyListeners(JobStore.find(context, localId));
                        return;
                    }

                    if (!observed.isEmpty()) {
                        if (outputsChanged) {
                            JobStore.markStarted(context, localId,
                                    "已产生 " + observed.size() + " 张输出，等待任务最终完成");
                            notifyListeners(JobStore.find(context, localId));
                        }
                        // Compatibility fallback: some custom ComfyUI history implementations do not
                        // expose status.completed. Never finish while the prompt is still queued/running;
                        // after it disappears from the queue and outputs stay unchanged for ~20 seconds,
                        // accept the observed list as complete.
                        String outputQueueState = liveState;
                        if (ComfyApiClient.QUEUE_RUNNING.equals(outputQueueState) ||
                                ComfyApiClient.QUEUE_PENDING.equals(outputQueueState)) {
                            stableOutputTicks = 0;
                        } else if ("completed".equals(liveState)) {
                            complete(context, localId, new ArrayList<>(observed.values()));
                            return;
                        } else {
                            update(context, localId, JobRecord.VERIFYING, "已收到输出，正在确认任务最终状态", -1);
                        }
                        consecutiveNetworkErrors = 0;
                        continue;
                    }
                }

                if (ComfyApiClient.QUEUE_RUNNING.equals(liveState) || ComfyApiClient.QUEUE_PENDING.equals(liveState)) {
                    consecutiveNetworkErrors = 0;
                    continue;
                }
                update(context, localId, JobRecord.VERIFYING,
                        "尚未确认服务器最终状态，正在查询；不会按等待时间推算百分比", -1);
                consecutiveNetworkErrors = 0;
            } catch (Exception e) {
                consecutiveNetworkErrors++;
                // Network failures are NOT evidence that video generation failed.
                // Large videos can temporarily block the server or a mobile connection.
                // Keep the job recoverable; the server's explicit history error alone
                // can confirm an execution failure.
                if (consecutiveNetworkErrors >= 10) {
                    update(context, localId, JobRecord.VERIFYING,
                            "暂时无法读取 ComfyUI 状态（已尝试 " + consecutiveNetworkErrors +
                                    " 次）。不代表生成失败，正在恢复连接：" + safeMessage(e), -1);
                } else {
                    update(context, localId, JobRecord.VERIFYING,
                            "连接暂时中断，重新检查执行状态（" + consecutiveNetworkErrors + " 次）", -1);
                }
            }
        }
        // Never declare a long-running video FAILED solely because monitoring timed out.
        // ResumePending can reattach when the app is reopened.
        update(context, localId, JobRecord.VERIFYING,
                "未能确认 ComfyUI 最终状态。任务未被判为失败；重新打开 App 可继续查询", -1);
    }

    /**
     * Adds newly appearing outputs in first-seen order. generatedAt prefers the WebSocket node
     * execution timestamp; when unavailable, the first observation time is used. This makes the
     * final-image rule independent from filenames and node IDs while remaining backward compatible.
     */
    private static int mergeObserved(String promptId, LinkedHashMap<String, ImageRef> observed,
                                     List<ImageRef> refs, int nextOrder) {
        if (refs == null || refs.isEmpty()) return nextOrder;
        long now = System.currentTimeMillis();
        Map<String, Long> nodeTimes = NODE_EXECUTED_AT.get(promptId);
        for (ImageRef ref : refs) {
            if (ref == null || ref.filename == null || ref.filename.isEmpty()) continue;
            ImageRef existing = observed.get(ref.key());
            if (existing != null) {
                String node = existing.sourceNodeId == null || existing.sourceNodeId.isEmpty()
                        ? ref.sourceNodeId : existing.sourceNodeId;
                long generatedAt = existing.generatedAt;
                int order = existing.outputOrder;
                if (generatedAt <= 0) {
                    if (nodeTimes != null && node != null && !node.isEmpty()) {
                        Long t = nodeTimes.get(node);
                        if (t != null) generatedAt = t;
                    }
                    if (generatedAt <= 0) generatedAt = now;
                }
                if (order <= 0) order = ++nextOrder;
                if (!safe(node).equals(safe(existing.sourceNodeId)) || generatedAt != existing.generatedAt || order != existing.outputOrder) {
                    observed.put(ref.key(), new ImageRef(existing.filename, existing.subfolder, existing.type,
                            existing.timestamp, existing.promptId, node, generatedAt, order));
                }
                continue;
            }
            long generatedAt = 0L;
            if (nodeTimes != null && ref.sourceNodeId != null && !ref.sourceNodeId.isEmpty()) {
                Long t = nodeTimes.get(ref.sourceNodeId);
                if (t != null) generatedAt = t;
            }
            if (generatedAt <= 0) generatedAt = now;
            int order = ++nextOrder;
            observed.put(ref.key(), new ImageRef(ref.filename, ref.subfolder, ref.type,
                    ref.timestamp, ref.promptId, ref.sourceNodeId, generatedAt, order));
        }
        return nextOrder;
    }

    private static void complete(Context context, String localId, List<ImageRef> refs) {
        boolean savedToOutput = false;
        for (ImageRef ref : refs) if (ref != null && ref.isSavedOutput()) { savedToOutput = true; break; }
        String message = savedToOutput ? "生成完成，共 " + refs.size() + " 个媒体文件记录"
                : "生成完成，但仅发现临时预览/非 output 临时媒体文件；请确认工作流已启用 SaveImage/SaveVideo 保存节点";
        JobStore.complete(context, localId, refs, message);
        notifyListeners(JobStore.find(context, localId));
    }

    public static void cancelPending(Context context, String fallbackServer, JobRecord job) {
        if (job == null) return;
        Context app = context.getApplicationContext();
        if (job.promptId == null || job.promptId.isEmpty()) {
            JobRecord current=JobStore.find(app,job.localId);
            if(current!=null&&("attempted".equals(current.submissionPhase)||JobRecord.SUBMISSION_UNKNOWN.equals(current.status))){
                update(app,job.localId,JobRecord.SUBMISSION_UNKNOWN,"请求已发出，请先核对服务器回执再取消",-1);
                checkSubmissionReceipt(app,job.localId);return;
            }
            update(app, job.localId, JobRecord.CANCELLED, "已取消本地等待提交任务", -1);
            return;
        }
        MONITOR_POOL.submit(() -> {
            try {
                new ComfyApiClient(serverFor(job, fallbackServer)).deleteQueuePrompt(job.promptId);
                update(app, job.localId, JobRecord.CANCELLED, "已从 ComfyUI 等待队列取消", -1);
            } catch (Exception e) {
                update(app, job.localId, job.status, "取消失败：" + safeMessage(e), -1);
            }
        });
    }

    public static void interruptCurrent(Context context, String fallbackServer, JobRecord job) {
        Context app = context.getApplicationContext();
        MONITOR_POOL.submit(() -> {
            try {
                new ComfyApiClient(serverFor(job, fallbackServer)).interrupt();
                if (job != null) update(app, job.localId, JobRecord.CANCELLED, "已请求中断当前 ComfyUI 任务", -1);
            } catch (Exception e) {
                if (job != null) update(app, job.localId, job.status, "中断失败：" + safeMessage(e), -1);
            }
        });
    }

    private static void update(Context context, String localId, String status, String message, int outputCount) {
        JobRecord before = JobStore.find(context, localId);
        boolean meaningful = before == null || !safe(before.status).equals(safe(status)) || !safe(before.message).equals(safe(message)) ||
                (outputCount >= 0 && before.outputCount != outputCount);
        JobStore.updateStatus(context, localId, status, message, outputCount);
        if (meaningful) notifyListeners(JobStore.find(context, localId));
    }

    public static void notifySubmitted(Context context, String localId) { notifyListeners(JobStore.find(context, localId)); }

    private static void notifyListeners(JobRecord job) {
        if (job == null) return;
        for (JobListener listener : LISTENERS) {
            try { listener.onJobChanged(job); } catch (Exception ignored) {}
        }
    }

    private static void closeSocket(String promptId) {
        SOCKET_TOKENS.remove(promptId);
        ComfyProgressSocket.Handle h = SOCKETS.remove(promptId);
        if (h != null) try { h.close(); } catch (Exception ignored) {}
    }

    private static String serverFor(JobRecord job, String fallback) {
        return job != null && job.server != null && !job.server.trim().isEmpty() ? job.server : fallback;
    }
    private static String safe(String s) { return s == null ? "" : s; }
    private static String safeMessage(Exception e) { return e.getMessage() == null ? e.toString() : e.getMessage(); }
}
