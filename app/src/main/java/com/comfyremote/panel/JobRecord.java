package com.comfyremote.panel;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public final class JobRecord {
    public static final String LOCAL_QUEUED = "LOCAL_QUEUED";
    public static final String SUBMITTING = "SUBMITTING";
    public static final String SUBMISSION_UNKNOWN = "SUBMISSION_UNKNOWN";
    public static final String UPLOADING = "UPLOADING"; // kept for migration / older records
    public static final String QUEUED = "QUEUED";
    public static final String RUNNING = "RUNNING";
    public static final String SYNCING = "SYNCING";
    public static final String VERIFYING = "VERIFYING";
    public static final String COMPLETED = "COMPLETED";
    public static final String FAILED = "FAILED";
    public static final String CANCELLED = "CANCELLED";

    public String localId;
    public String promptId;
    public String clientId = "";
    public String submissionPhase = "";
    public String textOutputsJson = "[]";
    public String resolvedSeedsJson = "{}";
    public boolean textResultSaved;
    public boolean expectsTextOutput;
    public boolean hasTextOutput() { return textResultSaved || !TextOutputs.combined(textOutputsJson).isEmpty(); }
    public String workflowId;
    public String workflowName;
    public String inputSummary;
    public String inputPreviewUri;
    public String server;
    public String promptJson;
    public boolean submissionPayloadSaved;

    public boolean hasSubmissionPayload() {
        return submissionPayloadSaved || (promptJson != null && !promptJson.isEmpty());
    }
    public String status;
    public String message;
    public long submittedAt;
    public long promptSubmittedAt;
    public long startedAt;
    public long completedAt;
    public long updatedAt;
    public int outputCount;
    public int progressPercent;
    public String progressScope = "";
    public String progressLabel = "";
    public double progressValue, progressMax;
    public long progressUpdatedAt;
    public String currentNode;
    public String outputRefsJson;
    public String selectedOutputNodeIdsJson;
    public String outputSelectionSummary;

    public JobRecord() {}

    public static JobRecord create(String workflowId, String workflowName, String inputSummary,
                                   String inputPreviewUri, String server, String promptJson) {
        JobRecord j = new JobRecord();
        j.localId = UUID.randomUUID().toString();
        j.promptId = "";
        j.workflowId = workflowId == null ? "" : workflowId;
        j.workflowName = workflowName == null ? "工作流" : workflowName;
        j.inputSummary = inputSummary == null ? "" : inputSummary;
        j.inputPreviewUri = inputPreviewUri == null ? "" : inputPreviewUri;
        j.server = server == null ? "8188" : server;
        j.promptJson = promptJson == null ? "" : promptJson;
        j.status = LOCAL_QUEUED;
        j.message = "已加入本地提交队列";
        j.submittedAt = System.currentTimeMillis();
        j.updatedAt = j.submittedAt;
        j.progressPercent = 0;
        j.currentNode = "";
        j.outputRefsJson = "[]";
        j.selectedOutputNodeIdsJson = "[]";
        j.outputSelectionSummary = "";
        return j;
    }


    public Set<String> selectedOutputNodeIds() {
        Set<String> out = new LinkedHashSet<>();
        try {
            JSONArray a = new JSONArray(selectedOutputNodeIdsJson == null || selectedOutputNodeIdsJson.isEmpty() ? "[]" : selectedOutputNodeIdsJson);
            for (int i = 0; i < a.length(); i++) { String id = a.optString(i, ""); if (!id.isEmpty()) out.add(id); }
        } catch (Exception ignored) {}
        return out;
    }

    public boolean isTerminal() {
        return COMPLETED.equals(status) || FAILED.equals(status) || CANCELLED.equals(status);
    }

    public List<ImageRef> outputRefs() {
        List<ImageRef> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(outputRefsJson == null || outputRefsJson.isEmpty() ? "[]" : outputRefsJson);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o != null) {
                    long ts = o.optLong("timestamp", 0L);
                    if (ts <= 0) ts = completedAt > 0 ? completedAt : updatedAt;
                    out.add(ImageRef.fromJson(o, ts, o.optString("prompt_id", promptId)));
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    public ImageRef finalOutputRef() {
        return ImageRef.chooseFinal(outputRefs());
    }

    public long totalDurationMs() {
        long end = completedAt > 0 ? completedAt : System.currentTimeMillis();
        return submittedAt > 0 ? Math.max(0, end - submittedAt) : 0;
    }

    public long generationDurationMs() {
        long start = startedAt > 0 ? startedAt : promptSubmittedAt;
        long end = completedAt > 0 ? completedAt : System.currentTimeMillis();
        return start > 0 ? Math.max(0, end - start) : 0;
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("local_id", localId);
            o.put("prompt_id", promptId);
            o.put("client_id", clientId);
            o.put("submission_phase", submissionPhase);
            o.put("text_outputs_json", textOutputsJson);
            o.put("text_result_saved", hasTextOutput());
            o.put("resolved_seeds_json", resolvedSeedsJson);
            o.put("expects_text_output", expectsTextOutput);
            o.put("workflow_id", workflowId);
            o.put("workflow_name", workflowName);
            o.put("input_summary", inputSummary);
            o.put("input_preview_uri", inputPreviewUri);
            o.put("server", server);
            o.put("prompt_json", promptJson);
            o.put("submission_payload_saved", hasSubmissionPayload());
            o.put("status", status);
            o.put("message", message);
            o.put("submitted_at", submittedAt);
            o.put("prompt_submitted_at", promptSubmittedAt);
            o.put("started_at", startedAt);
            o.put("completed_at", completedAt);
            o.put("updated_at", updatedAt);
            o.put("output_count", outputCount);
            o.put("progress_percent", progressPercent);
            o.put("progress_scope", progressScope); o.put("progress_label", progressLabel);
            o.put("progress_value", progressValue); o.put("progress_max", progressMax);
            o.put("progress_updated_at", progressUpdatedAt);
            o.put("current_node", currentNode);
            o.put("output_refs_json", outputRefsJson);
            o.put("selected_output_node_ids_json", selectedOutputNodeIdsJson);
            o.put("output_selection_summary", outputSelectionSummary);
        } catch (Exception ignored) {}
        return o;
    }

    public static JobRecord fromJson(JSONObject o) {
        JobRecord j = new JobRecord();
        j.localId = o.optString("local_id", UUID.randomUUID().toString());
        j.promptId = o.optString("prompt_id", "");
        j.clientId = o.optString("client_id", "");
        j.submissionPhase = o.optString("submission_phase", "");
        j.textOutputsJson = o.optString("text_outputs_json", "[]");
        j.textResultSaved = o.optBoolean("text_result_saved", false);
        j.resolvedSeedsJson = o.optString("resolved_seeds_json", "{}");
        j.expectsTextOutput = o.optBoolean("expects_text_output", false);
        j.workflowId = o.optString("workflow_id", "");
        j.workflowName = o.optString("workflow_name", "工作流");
        j.inputSummary = o.optString("input_summary", "");
        j.inputPreviewUri = o.optString("input_preview_uri", "");
        j.server = o.optString("server", "8188");
        j.promptJson = o.optString("prompt_json", "");
        j.submissionPayloadSaved = o.optBoolean("submission_payload_saved", false);
        j.status = o.optString("status", FAILED);
        j.message = o.optString("message", "");
        j.submittedAt = o.optLong("submitted_at", System.currentTimeMillis());
        j.promptSubmittedAt = o.optLong("prompt_submitted_at", 0L);
        j.startedAt = o.optLong("started_at", 0L);
        j.completedAt = o.optLong("completed_at", 0L);
        j.updatedAt = o.optLong("updated_at", j.submittedAt);
        j.outputCount = o.optInt("output_count", 0);
        j.progressPercent = o.optInt("progress_percent", COMPLETED.equals(j.status) ? 100 : 0);
        j.currentNode = o.optString("current_node", "");
        j.progressScope = o.optString("progress_scope", ""); j.progressLabel = o.optString("progress_label", "");
        j.progressValue = o.optDouble("progress_value", 0); j.progressMax = o.optDouble("progress_max", 0);
        j.progressUpdatedAt = o.optLong("progress_updated_at", 0);
        // Older percentages were synthetic. Keep the task and outputs, discard only that estimate.
        if (j.progressScope.isEmpty() && !COMPLETED.equals(j.status)) j.progressPercent = 0;
        if (!o.has("progress_scope") && SYNCING.equals(j.status)
                && !j.message.contains("已确认成功") && !j.message.contains("已执行成功")) j.status = VERIFYING;
        j.outputRefsJson = o.optString("output_refs_json", "[]");
        j.selectedOutputNodeIdsJson = o.optString("selected_output_node_ids_json", "[]");
        j.outputSelectionSummary = o.optString("output_selection_summary", "");
        // V1.8 migration: an interrupted upload without a prompt becomes locally queued only
        // when enough payload exists to safely resume; otherwise retain the old failure semantics.
        if (UPLOADING.equals(j.status) && j.promptId.isEmpty()) {
            if (j.hasSubmissionPayload()) {
                j.status = LOCAL_QUEUED;
                j.message = "等待恢复提交";
            } else {
                j.status = FAILED;
                j.message = "V1.8 未完成提交缺少可恢复快照，请重新提交";
                if (j.completedAt <= 0) j.completedAt = j.updatedAt;
            }
        }
        return j;
    }
}
