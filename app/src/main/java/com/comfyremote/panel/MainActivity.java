package com.comfyremote.panel;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int REQ_WORKFLOW = 101;
    private static final int REQ_BACKGROUND = 102;
    private static final int REQ_SPLASH = 103;
    private static final int REQ_IMAGE_BASE = 1000;
    private static final int REQ_MULTI_IMAGE_BASE = 2000;
    private static final int REQ_MASK_EDITOR_BASE = 3000;
    private static final String FOLDER_ALL = "__all__";
    private static final String FOLDER_FAVORITES = "__favorites__";
    private static final String PREF_FOLDER_FILTER = "workflow_folder_filter_v24";

    private final ExecutorService pool = Executors.newFixedThreadPool(6);
    // Keep batch uploads/submissions strictly ordered.
    private final ExecutorService batchPool = Executors.newSingleThreadExecutor();
    private SharedPreferences prefs;

    private EditText addressEdit;
    private TextView connectionState, workflowState, statusText;
    private Button submitButton, queueButton, saveAllButton, advancedToggleButton, folderFilterButton, refreshParametersButton, saveParameterChangesButton, variantButton;
    private LinearLayout workflowStrip, inputList, parameterList, outputSelectorList, outputList, collectionNodeList;
    private LinearLayout connectionCardView, parameterCardView, outputSelectCardView, collectionNodeCardView;
    private ScrollView mainScroll;
    private boolean advancedExpanded = false;
    private boolean nodeInventoryExpanded = false;
    private boolean variantSwitching = false;
    private volatile boolean workflowImporting = false;
    private boolean refreshWorkflowsOnResume = false;
    private volatile int libraryLoadGeneration;
    private boolean workflowLoading;
    private int connectionRequestGeneration;
    private String connectedServer="";
    private final ExecutorService workflowPool=Executors.newSingleThreadExecutor();

    private final List<ImageBinding> imageBindings = new ArrayList<>();
    private final List<FieldBinding> fieldBindings = new ArrayList<>();
    private final List<OutputNodeBinding> outputNodeBindings = new ArrayList<>();
    private final List<OutputBinding> outputBindings = new ArrayList<>();
    // V2.3 keeps full task output metadata but downloads only the final image on the home screen.
    private final List<ImageRef> currentOutputRefs = new ArrayList<>();
    private JobRecord currentOutputJob;
    private final Map<String, Map<String, Uri>> sessionInputUris = new HashMap<>();
    private final Set<String> outputRefreshInFlight = new HashSet<>();
    private final Set<String> expandedParameterNodes = new HashSet<>();
    private final Map<String, Object> transientParameterValues = new HashMap<>();
    private volatile boolean parameterRefreshInFlight = false;
    private JSONObject parameterObjectInfo = null;
    private String parameterMetadataProfileId = "";
    private String parameterMetadataContext = "";
    private String parameterMetadataNote = "";
    private boolean parameterMetadataComplete;
    private volatile int parameterRequestGeneration;
    private String parameterRequestContext = "";
    private final ExecutorService parameterPool = Executors.newFixedThreadPool(2);
    private final android.os.Handler parameterHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable parameterRetry;
    private final Object objectInfoLock = new Object();
    private JSONObject cachedObjectInfo;
    private String cachedObjectInfoServer = "";
    private long cachedObjectInfoAt = 0L;

    private List<WorkflowProfile> profiles = new ArrayList<>();
    private List<WorkflowFolder> workflowFolders = new ArrayList<>();
    private String workflowFolderFilter = FOLDER_ALL;
    private WorkflowProfile activeProfile;
    private String lastPreviewedPromptId = "";
    private volatile boolean screenVisible;
    private boolean latestSyncInFlight, queueCountInFlight;
    private boolean textWorkflowMode;
    private String loadingOutputKey = "";
    private int outputLoadGeneration;
    private int restoredScrollY;

    private final GenerationManager.JobListener jobListener = job -> runOnUiThread(() -> {
        refreshQueueButton();
        if (job == null) return;
        if (JobRecord.COMPLETED.equals(job.status)) {
            statusText.setText("状态：" + job.workflowName + " 已完成 · " + job.message);
            if ((job.hasTextOutput() || job.expectsTextOutput || !job.outputRefs().isEmpty()) && (!safe(job.promptId).equals(lastPreviewedPromptId) || currentOutputRefs.isEmpty())) {
                loadJobOutputs(job);
            }
        } else if (JobRecord.FAILED.equals(job.status)) {
            statusText.setText("状态：任务失败 · " + job.message);
        }
    });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        ThemeManager.prepare(this);
        super.onCreate(savedInstanceState);
        ThemeManager.applyWindow(this);
        prefs = getSharedPreferences("comfy_remote", MODE_PRIVATE);
        workflowFolders = WorkflowFolderStore.load(this);
        workflowFolderFilter = prefs.getString(PREF_FOLDER_FILTER, FOLDER_ALL);
        normalizeFolderFilter();
        boolean warmLibrary=WorkflowStore.isSummaryIndexReady(this);
        if(warmLibrary){
            profiles=WorkflowStore.loadSummaries(this);
            WorkflowProfile selected=WorkflowStore.find(profiles,WorkflowStore.getActiveId(this));
            if(selected==null&&!profiles.isEmpty())selected=profiles.get(0);
            resolveActiveProfile();restoreUiSession(savedInstanceState);
        }
        buildUi();
        rebuildWorkflowStrip();
        rebuildDynamicControls();
        mainScroll.post(() -> mainScroll.scrollTo(0, restoredScrollY));
        if(!warmLibrary)reloadLibraryInBackground(savedInstanceState);
        GenerationManager.resumePending(this, currentServer());
        syncLatestCompletedOutput();
    }

    @Override protected void onStart() {
        super.onStart();
        screenVisible = true;
        if (advancedExpanded) refreshParameterMetadataAsync(false);
        if (currentOutputJob != null && !outputBindings.isEmpty())
            renderFinalOutput(currentOutputJob, new ArrayList<>(currentOutputRefs), outputBindings.get(0));
        GenerationManager.addListener(jobListener);
        refreshQueueButton();
        syncLatestCompletedOutput();
    }

    @Override protected void onResume() {
        super.onResume();
        if (refreshWorkflowsOnResume) {
            refreshWorkflowsOnResume = false;
            reloadLibraryInBackground(null);
        }
        GenerationManager.resumePending(this, currentServer());
        refreshQueueButton();
        syncLatestCompletedOutput();
    }

    @Override protected void onStop() {
        screenVisible = false;
        cancelParameterRefresh();
        outputLoadGeneration++;
        loadingOutputKey = "";
        captureSessionInputs();
        // V2.5: temporary parameter edits are intentionally NOT persisted on background/exit.
        saveOutputSelection();
        GenerationManager.removeListener(jobListener);
        super.onStop();
    }

    @Override protected void onDestroy() {
        screenVisible = false;
        libraryLoadGeneration++;
        outputLoadGeneration++;
        cancelParameterRefresh();parameterPool.shutdownNow();
        workflowPool.shutdownNow();pool.shutdown(); batchPool.shutdown();
        super.onDestroy();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        try {
            JSONObject state = new JSONObject();
            state.put("workflow", activeProfile == null ? "" : activeProfile.id);
            state.put("variant", activeProfile == null ? "" : activeProfile.activeVariantId);
            state.put("advanced", advancedExpanded); state.put("inventory", nodeInventoryExpanded);
            state.put("parameters", new JSONObject(transientParameterValues));
            state.put("expanded", new JSONArray(expandedParameterNodes));
            state.put("scroll", mainScroll == null ? 0 : mainScroll.getScrollY());
            MainSessionState.save(this, out, state);
        } catch (Exception e) { android.util.Log.w("MainActivity", "无法保存临时界面状态", e); }
        super.onSaveInstanceState(out);
    }

    private void restoreUiSession(Bundle saved) {
        JSONObject state = MainSessionState.restore(this, saved);
        if (state == null || activeProfile == null || !activeProfile.id.equals(state.optString("workflow")) ||
                !safe(activeProfile.activeVariantId).equals(state.optString("variant"))) return;
        advancedExpanded = state.optBoolean("advanced"); nodeInventoryExpanded = state.optBoolean("inventory");
        restoredScrollY = state.optInt("scroll");
        JSONObject parameters = state.optJSONObject("parameters");
        if (parameters != null) {
            java.util.Iterator<String> keys = parameters.keys();
            while (keys.hasNext()) { String key = keys.next(); transientParameterValues.put(key, parameters.opt(key)); }
        }
        JSONArray expanded = state.optJSONArray("expanded");
        if (expanded != null) for (int i = 0; i < expanded.length(); i++) expandedParameterNodes.add(expanded.optString(i));
    }

    private void buildUi() {
        mainScroll = new ScrollView(this);
        mainScroll.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(18), dp(18), dp(28));
        root.setBackgroundColor(ThemeManager.background(this));
        mainScroll.addView(root);
        applyCustomBackground(mainScroll, root);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView mainTitle = text("ComfyUI 远程面板", 25, true);
        Button appearanceBtn = button(ThemeManager.isDark(this) ? "🌙 外观" : "☀ 外观");
        titleRow.addView(mainTitle, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        titleRow.addView(appearanceBtn, new LinearLayout.LayoutParams(dp(96), dp(44)));
        root.addView(titleRow);
        appearanceBtn.setOnClickListener(v -> showAppearanceMenu());
        TextView subtitle = text("3.0beta3 · 队列真实进度与状态同步修复", 13, false);
        subtitle.setTextColor(ThemeManager.secondary(this));
        subtitle.setPadding(0, dp(4), 0, dp(12));
        root.addView(subtitle);

        LinearLayout workflowCard = cardWithTopMargin(root);
        workflowCard.addView(sectionTitle("工作流"));
        LinearLayout workflowButtons = new LinearLayout(this);
        workflowButtons.setOrientation(LinearLayout.HORIZONTAL);
        Button importBtn = button("＋ 导入");
        Button listBtn = button("工作流库");
        Button manageBtn = button("管理当前");
        workflowButtons.addView(importBtn, weightedButton());
        LinearLayout.LayoutParams listLp = weightedButton(); listLp.setMargins(dp(8), 0, dp(8), 0);
        workflowButtons.addView(listBtn, listLp);
        workflowButtons.addView(manageBtn, weightedButton());
        workflowCard.addView(workflowButtons);
        workflowState = text("当前：未选择", 13, false);
        workflowState.setTextColor(ThemeManager.secondary(this));
        workflowState.setPadding(0, dp(8), 0, dp(6));
        workflowCard.addView(workflowState);
        variantButton = button("合集功能 ▼");
        variantButton.setVisibility(View.GONE);
        LinearLayout.LayoutParams variantLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46));
        variantLp.setMargins(0, dp(5), 0, dp(8));
        workflowCard.addView(variantButton, variantLp);
        variantButton.setOnClickListener(v -> chooseVariant());

        HorizontalScrollView workflowScroll = new HorizontalScrollView(this);
        workflowScroll.setHorizontalScrollBarEnabled(false);
        workflowStrip = new LinearLayout(this);
        workflowStrip.setOrientation(LinearLayout.HORIZONTAL);
        workflowScroll.addView(workflowStrip);
        workflowCard.addView(workflowScroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        TextView workflowTip = text("快捷切换当前文件夹的常用或最近更新工作流；其余工作流从“更多”或“工作流库”选择。", 12, false);
        workflowTip.setTextColor(ThemeManager.muted(this));
        workflowTip.setPadding(0, dp(6), 0, 0);
        workflowCard.addView(workflowTip);
        Button directorEntry = button("H3 导演台 · 分镜与长片");
        workflowCard.addView(directorEntry);
        directorEntry.setOnClickListener(v -> showDirectorMenu());
        importBtn.setOnClickListener(v -> showWorkflowImportMenu());
        listBtn.setOnClickListener(v -> openWorkflowLibrary(null));
        manageBtn.setOnClickListener(v -> manageCurrentWorkflow());

        advancedToggleButton = button("⚙ 展开高级设置（连接 / 参数 / 输出节点）");
        LinearLayout.LayoutParams advLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46));
        advLp.setMargins(0, dp(12), 0, 0);
        root.addView(advancedToggleButton, advLp);
        advancedToggleButton.setOnClickListener(v -> {
            advancedExpanded = !advancedExpanded;
            applyAdvancedVisibility();
            if (advancedExpanded) refreshParameterMetadataAsync(false);
            else cancelParameterRefresh();
        });

        connectionCardView = cardWithTopMargin(root);
        connectionCardView.addView(sectionTitle("ComfyUI 端口地址"));
        LinearLayout connRow = new LinearLayout(this);
        connRow.setOrientation(LinearLayout.HORIZONTAL);
        connRow.setGravity(Gravity.CENTER_VERTICAL);
        addressEdit = new EditText(this);
        addressEdit.setSingleLine(true);
        addressEdit.setHint("8188 或 127.0.0.1:8188");
        addressEdit.setText(prefs.getString("server", "8188"));
        addressEdit.setTextSize(15);
        addressEdit.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                cancelParameterRefresh();
                if (parameterList != null) rebuildParameterControls();
                if (advancedExpanded && screenVisible) {
                    parameterRetry = () -> { parameterRetry = null; refreshParameterMetadataAsync(false); };
                    parameterHandler.postDelayed(parameterRetry, 700);
                }
            }
            public void afterTextChanged(Editable s) {}
        });
        connRow.addView(addressEdit, new LinearLayout.LayoutParams(0, dp(48), 1f));
        Button connectBtn = button("连接");
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(dp(84), dp(48));
        btnLp.setMargins(dp(8), 0, 0, 0);
        connRow.addView(connectBtn, btnLp);
        connectionCardView.addView(connRow);
        connectionState = text("● 未检测", 13, false);
        connectionState.setTextColor(ThemeManager.muted(this));
        connectionState.setPadding(0, dp(6), 0, 0);
        connectionCardView.addView(connectionState);
        connectBtn.setOnClickListener(v -> testConnection());

        LinearLayout inputCard = cardWithTopMargin(root);
        inputCard.addView(sectionTitle("输入图片"));
        TextView inputTip = text("V2.4 继续自动识别支持 MASK 的图片输入节点并显示“编辑蒙版遮罩”。蒙版写入 PNG Alpha 后与原图一起提交；普通图片节点不会显示该功能。", 12, false);
        inputTip.setTextColor(ThemeManager.muted(this));
        inputTip.setPadding(0, 0, 0, dp(8));
        inputCard.addView(inputTip);
        inputList = new LinearLayout(this);
        inputList.setOrientation(LinearLayout.VERTICAL);
        inputCard.addView(inputList);
        Button clearInputsBtn = button("清空本工作流已记住的输入图");
        LinearLayout.LayoutParams clearLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        clearLp.setMargins(0, dp(4), 0, 0);
        inputCard.addView(clearInputsBtn, clearLp);
        clearInputsBtn.setOnClickListener(v -> clearPersistedInputs());

        collectionNodeCardView = cardWithTopMargin(root);
        collectionNodeCardView.addView(sectionTitle("合集节点与运行状态（包含旁路、前端工具）"));
        TextView inventoryTip = text("这不是全部可执行参数：灰色前端控制器不会提交到 /prompt；被旁路的 LoRA 需显式开启才会运行。所有状态均以当前子功能编译图为准。", 12, false);
        inventoryTip.setTextColor(ThemeManager.muted(this));
        collectionNodeCardView.addView(inventoryTip);
        collectionNodeList = new LinearLayout(this);
        collectionNodeList.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams invLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        invLp.setMargins(0, dp(8), 0, 0);
        collectionNodeCardView.addView(collectionNodeList, invLp);

        parameterCardView = cardWithTopMargin(root);
        parameterCardView.addView(sectionTitle("节点参数"));
        TextView paramTip = text("支持 INT / FLOAT / BOOLEAN / COMBO / STRING。数值范围优先读取 ComfyUI /object_info；修改后仅临时用于生成，点“保存参数改动”才会永久记住。", 12, false);
        paramTip.setTextColor(ThemeManager.muted(this));
        paramTip.setPadding(0, 0, 0, dp(8));
        parameterCardView.addView(paramTip);
        parameterList = new LinearLayout(this);
        parameterList.setOrientation(LinearLayout.VERTICAL);

        LinearLayout parameterActions = new LinearLayout(this);
        parameterActions.setOrientation(LinearLayout.HORIZONTAL);
        refreshParametersButton = button("重新检测参数节点");
        saveParameterChangesButton = button("保存参数改动");
        saveParameterChangesButton.setVisibility(View.GONE);
        parameterActions.addView(refreshParametersButton, weightedButton());
        LinearLayout.LayoutParams saveParamLp = weightedButton(); saveParamLp.setMargins(dp(8), 0, 0, 0);
        parameterActions.addView(saveParameterChangesButton, saveParamLp);
        LinearLayout.LayoutParams paramActionsLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        paramActionsLp.setMargins(0, dp(6), 0, 0);
        parameterCardView.addView(parameterActions, paramActionsLp);
        refreshParametersButton.setOnClickListener(v -> refreshParameterMetadataAsync(true));
        saveParameterChangesButton.setOnClickListener(v -> commitCurrentParameterOverrides());
        LinearLayout.LayoutParams parameterListLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        parameterListLp.setMargins(0, dp(8), 0, 0);
        parameterCardView.addView(parameterList, parameterListLp);

        outputSelectCardView = cardWithTopMargin(root);
        outputSelectCardView.addView(sectionTitle("输出节点"));
        TextView outputSelectTip = text("工作流有多个输出点时，可独立开启/关闭。未勾选的输出节点不会参与本次 ComfyUI 执行；至少保留一个输出。", 12, false);
        outputSelectTip.setTextColor(ThemeManager.muted(this));
        outputSelectTip.setPadding(0, 0, 0, dp(8));
        outputSelectCardView.addView(outputSelectTip);
        outputSelectorList = new LinearLayout(this);
        outputSelectorList.setOrientation(LinearLayout.VERTICAL);
        outputSelectCardView.addView(outputSelectorList);
        Button refreshOutputBtn = button("重新检测输出节点");
        LinearLayout.LayoutParams outputRefreshLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        outputRefreshLp.setMargins(0, dp(6), 0, 0);
        outputSelectCardView.addView(refreshOutputBtn, outputRefreshLp);
        refreshOutputBtn.setOnClickListener(v -> refreshOutputMetadataAsync(true));

        LinearLayout outputCard = cardWithTopMargin(root);
        outputCard.addView(sectionTitle("最近完成输出"));
        outputList = new LinearLayout(this);
        outputList.setOrientation(LinearLayout.VERTICAL);
        outputCard.addView(outputList);
        outputList.addView(text("V2.4 主页只加载最后生成的最终图；多图任务点 📁 可查看全部过程图。", 13, false));
        saveAllButton = button("全部保存当前输出");
        saveAllButton.setEnabled(false);
        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46));
        saveLp.setMargins(0, dp(8), 0, 0);
        outputCard.addView(saveAllButton, saveLp);
        saveAllButton.setOnClickListener(v -> saveAllOutputs());

        LinearLayout actionCard = cardWithTopMargin(root);
        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        submitButton = button("▶ 生成当前图");
        queueButton = button("队列");
        Button galleryBtn = button("图库");
        buttons.addView(submitButton, weightedButton());
        LinearLayout.LayoutParams mid = weightedButton(); mid.setMargins(dp(8), 0, dp(8), 0);
        buttons.addView(queueButton, mid);
        buttons.addView(galleryBtn, weightedButton());
        actionCard.addView(buttons);
        statusText = text("状态：等待操作", 14, false);
        statusText.setPadding(0, dp(12), 0, 0);
        actionCard.addView(statusText);
        submitButton.setOnClickListener(v -> submitGeneration());
        queueButton.setOnClickListener(v -> {
            saveAddress();
            startActivity(new Intent(this, QueueActivity.class));
        });
        galleryBtn.setOnClickListener(v -> {
            saveAddress();
            startActivity(new Intent(this, GalleryActivity.class));
        });

        TextView tip = text("批量图片会先顺序上传，再按同一顺序进入手机提交队列；ComfyUI 最终仍按自身队列执行。", 12, false);
        tip.setTextColor(ThemeManager.muted(this));
        tip.setPadding(0, dp(16), 0, 0);
        root.addView(tip);
        applyAdvancedVisibility();
        setContentView(mainScroll);
    }

    private void reloadLibraryInBackground(Bundle saved) {
        final int request=++libraryLoadGeneration;
        final String expected=WorkflowStore.getActiveId(this);
        final WorkflowProfile beforeLoad=activeProfile;
        final String beforeVariant=beforeLoad==null?"":safe(beforeLoad.activeVariantId);
        final long beforeUpdated=beforeLoad==null?0:beforeLoad.updatedAt;
        if(profiles.isEmpty())workflowState.setText("正在读取工作流…");
        workflowLoading=true;refreshSubmitEnabled();
        workflowPool.execute(()->{
            try{
                List<WorkflowFolder> nextFolders=WorkflowFolderStore.load(this);
                List<WorkflowProfile> nextProfiles=WorkflowStore.loadSummaries(this);
                WorkflowProfile summary=WorkflowStore.find(nextProfiles,expected);
                if(summary==null&&!nextProfiles.isEmpty())summary=nextProfiles.get(0);
                final WorkflowProfile next=loadFullProfileOrNull(summary);
                runOnUiThread(()->{
                    if(isDestroyed()||request!=libraryLoadGeneration)return;
                    workflowLoading=false;refreshSubmitEnabled();
                    if(!expected.equals(WorkflowStore.getActiveId(this)))return;
                    if(activeProfile!=beforeLoad || (activeProfile!=null&&activeProfile.id.equals(expected)&&
                            (!beforeVariant.equals(safe(activeProfile.activeVariantId))||beforeUpdated!=activeProfile.updatedAt)))return;
                    String previous=activeProfile==null?"":activeProfile.id;
                    profiles=nextProfiles;workflowFolders=nextFolders;activeProfile=next;normalizeFolderFilter();
                    if(next!=null)WorkflowStore.setActiveId(this,next.id);
                    if(!previous.equals(next==null?"":next.id)){
                        transientParameterValues.clear();expandedParameterNodes.clear();parameterObjectInfo=null;parameterMetadataProfileId="";
                    }
                    if(saved!=null)restoreUiSession(saved);
                    rebuildWorkflowStrip();rebuildDynamicControls();applyAdvancedVisibility();
                    if(next==null&&!profiles.isEmpty())statusText.setText("状态：本地工作流读取失败，原文件已保留，请重新选择");
                    if(saved!=null)mainScroll.post(()->mainScroll.scrollTo(0,restoredScrollY));
                });
            }catch(Exception error){runOnUiThread(()->{if(!isDestroyed()&&request==libraryLoadGeneration){workflowLoading=false;refreshSubmitEnabled();showError("读取工作流失败",error);}});}
        });
    }

    private void resolveActiveProfile() {
        String activeId = WorkflowStore.getActiveId(this);
        WorkflowProfile selected = WorkflowStore.find(profiles, activeId);
        if (selected == null && !profiles.isEmpty()) {
            selected = profiles.get(0);
            WorkflowStore.setActiveId(this, selected.id);
        }
        // Keep only the selected large graph in RAM; strip/library rows remain metadata-only.
        activeProfile = loadFullProfileOrNull(selected);
    }

    private WorkflowProfile loadFullProfileOrNull(WorkflowProfile profile) {
        if (profile == null) return null;
        try {
            // Local selection never recompiles, discovers variants, or contacts the server.
            return profile.metadataOnly ? WorkflowStore.loadById(this,profile.id) : profile;
        } catch (Exception e) {
            android.util.Log.e("MainActivity", "无法加载所选工作流 " + profile.id, e);
            return null;
        }
    }

    private void refreshProfiles() {
        workflowFolders = WorkflowFolderStore.load(this);
        normalizeFolderFilter();
        profiles = WorkflowStore.loadSummaries(this);
        resolveActiveProfile();
        rebuildWorkflowStrip();
    }

    private void rebuildWorkflowStrip() {
        if (workflowStrip == null) return;
        workflowStrip.removeAllViews();
        List<WorkflowProfile> visible = profilesForHomeStrip();
        if (visible.isEmpty()) {
            TextView empty = text(profiles.isEmpty() ? "还没有保存的工作流" : "当前分类没有工作流", 13, false);
            empty.setTextColor(ThemeManager.muted(this));
            workflowStrip.addView(empty);
        } else {
            WorkflowStore.sort(visible);
            List<WorkflowProfile> shortcuts=new ArrayList<>(visible.subList(0,Math.min(12,visible.size())));
            if(activeProfile!=null&&WorkflowStore.find(visible,activeProfile.id)!=null&&WorkflowStore.find(shortcuts,activeProfile.id)==null){
                shortcuts.add(0,WorkflowStore.find(visible,activeProfile.id));
                if(shortcuts.size()>12)shortcuts.remove(shortcuts.size()-1);
            }
            for (WorkflowProfile profile : shortcuts) {
                boolean active = activeProfile != null && activeProfile.id.equals(profile.id);
                Button b = button((profile.favorite ? "★ " : "") + profile.name);
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(active ? ThemeManager.selected(this) : ThemeManager.imagePlaceholder(this));
                bg.setCornerRadius(dp(12));
                if (active) bg.setStroke(dp(2), ThemeManager.accent(this));
                b.setBackground(bg);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44));
                lp.setMargins(0, 0, dp(8), 0);
                workflowStrip.addView(b, lp);
                b.setOnClickListener(v -> switchWorkflow(profile.id));
            }
            if(visible.size()>shortcuts.size()){
                Button more=button("更多…");more.setOnClickListener(v->showWorkflowList());
                workflowStrip.addView(more,new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,dp(44)));
            }
        }
        if (variantButton != null) {
            boolean isCollection = activeProfile != null && activeProfile.isCollection();
            variantButton.setVisibility(isCollection ? View.VISIBLE : View.GONE);
            if (isCollection) {
                variantButton.setText("合集功能：" + WorkflowVariants.label(activeProfile.variants, activeProfile.activeVariantId) + " ▼");
                variantButton.setEnabled(!variantSwitching);
            }
        }
        if (profiles.isEmpty()) workflowState.setText("当前：未选择");
        else {
            String current = activeProfile == null ? "未选择" : activeProfile.name;
            String folder = activeProfile == null ? "未分类" : folderNameForProfile(activeProfile);
            workflowState.setText("当前：" + current + " · 📁 " + folder + " · 本文件夹 " + visible.size() + " / 总计 " + profiles.size());
        }
    }

    private List<WorkflowProfile> profilesForHomeStrip() {
        List<WorkflowProfile> out = new ArrayList<>();
        if (activeProfile == null) {
            out.addAll(profiles);
            return out;
        }
        String activeFolder = effectiveFolderId(activeProfile);
        for (WorkflowProfile p : profiles) if (activeFolder.equals(effectiveFolderId(p))) out.add(p);
        return out;
    }

    private void showWorkflowImportMenu() {
        if (workflowImporting) { toast("工作流正在导入，请稍候"); return; }
        new AlertDialog.Builder(this)
                .setTitle("导入工作流")
                .setItems(new String[]{"导入工作流文件（可多选）", "📂 导入整个文件夹", "打开工作流库"}, (d, which) -> {
                    if (which == 0) chooseWorkflow();
                    else if (which == 1) openWorkflowLibrary(WorkflowLibraryActivity.ACTION_IMPORT_FOLDER);
                    else openWorkflowLibrary(null);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void openWorkflowLibrary(String autoAction) {
        runAfterParameterChangesHandled(() -> {
            Intent i = new Intent(this, WorkflowLibraryActivity.class);
            if (autoAction != null && !autoAction.isEmpty()) i.putExtra(WorkflowLibraryActivity.EXTRA_AUTO_ACTION, autoAction);
            refreshWorkflowsOnResume = true;
            startActivity(i);
        });
    }

    private void showWorkflowList() {
        if (profiles == null || profiles.isEmpty()) { toast("还没有保存的工作流"); return; }
        List<WorkflowProfile> visible = profilesForCurrentFilter();
        if (visible.isEmpty()) { toast("当前分类没有工作流"); return; }
        WorkflowStore.sort(visible);
        String[] names = new String[visible.size()];
        int checked = -1;
        for (int i = 0; i < visible.size(); i++) {
            WorkflowProfile p = visible.get(i);
            String folderPrefix = FOLDER_ALL.equals(workflowFolderFilter) ? "〔" + folderNameForProfile(p) + "〕 " : "";
            names[i] = folderPrefix + (p.favorite ? "★ " : "") + p.name;
            if (activeProfile != null && activeProfile.id.equals(p.id)) checked = i;
        }
        final int initial = checked;
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("工作流库 · " + folderFilterLabel())
                .setSingleChoiceItems(names, checked, null)
                .setNegativeButton("关闭", null)
                .create();
        dialog.setOnShowListener(x -> dialog.getListView().setOnItemClickListener((parent, view, position, id) -> {
            String profileId = visible.get(position).id;
            dialog.dismiss();
            if (position != initial || activeProfile == null || !profileId.equals(activeProfile.id)) switchWorkflow(profileId);
        }));
        dialog.show();
    }

    private List<WorkflowProfile> profilesForCurrentFilter() {
        List<WorkflowProfile> out = new ArrayList<>();
        for (WorkflowProfile p : profiles) {
            String folderId = effectiveFolderId(p);
            if (FOLDER_ALL.equals(workflowFolderFilter)) out.add(p);
            else if (FOLDER_FAVORITES.equals(workflowFolderFilter)) { if (p.favorite) out.add(p); }
            else if (safe(workflowFolderFilter).equals(folderId)) out.add(p);
        }
        return out;
    }

    private String effectiveFolderId(WorkflowProfile p) {
        if (p == null || p.folderId == null || p.folderId.isEmpty()) return "";
        return WorkflowFolderStore.find(workflowFolders, p.folderId) == null ? "" : p.folderId;
    }

    private String folderNameForProfile(WorkflowProfile p) {
        String id = effectiveFolderId(p);
        if (id.isEmpty()) return "未分类";
        WorkflowFolder f = WorkflowFolderStore.find(workflowFolders, id);
        return f == null ? "未分类" : f.name;
    }

    private String folderFilterLabel() {
        if (FOLDER_ALL.equals(workflowFolderFilter)) return "全部工作流";
        if (FOLDER_FAVORITES.equals(workflowFolderFilter)) return "★ 常用";
        if (workflowFolderFilter == null || workflowFolderFilter.isEmpty()) return "未分类";
        WorkflowFolder f = WorkflowFolderStore.find(workflowFolders, workflowFolderFilter);
        return f == null ? "未分类" : f.name;
    }

    private void normalizeFolderFilter() {
        if (workflowFolderFilter == null || workflowFolderFilter.isEmpty() ||
                FOLDER_ALL.equals(workflowFolderFilter) || FOLDER_FAVORITES.equals(workflowFolderFilter)) return;
        if (WorkflowFolderStore.find(workflowFolders, workflowFolderFilter) == null) workflowFolderFilter = FOLDER_ALL;
    }

    private void setFolderFilter(String id) {
        workflowFolderFilter = id == null ? FOLDER_ALL : id;
        normalizeFolderFilter();
        prefs.edit().putString(PREF_FOLDER_FILTER, workflowFolderFilter).apply();
        rebuildWorkflowStrip();
    }

    private void showFolderFilterMenu() {
        List<String> labels = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        labels.add("全部工作流"); ids.add(FOLDER_ALL);
        labels.add("★ 常用"); ids.add(FOLDER_FAVORITES);
        labels.add("未分类"); ids.add("");
        for (WorkflowFolder f : workflowFolders) { labels.add(f.name); ids.add(f.id); }
        new AlertDialog.Builder(this)
                .setTitle("选择工作流分类")
                .setItems(labels.toArray(new String[0]), (d, which) -> setFolderFilter(ids.get(which)))
                .setNegativeButton("取消", null)
                .show();
    }

    private void showFolderManager() {
        if (workflowImporting) { toast("工作流正在导入，请等待完成后再管理文件夹"); return; }
        List<String> labels = new ArrayList<>();
        labels.add("＋ 新建文件夹");
        for (WorkflowFolder f : workflowFolders) labels.add("📁 " + f.name);
        new AlertDialog.Builder(this)
                .setTitle("管理工作流文件夹")
                .setMessage("文件夹是逻辑分类。删除文件夹不会删除里面的工作流，工作流会自动移回“未分类”。")
                .setItems(labels.toArray(new String[0]), (d, which) -> {
                    if (which == 0) createFolderDialog();
                    else manageFolder(workflowFolders.get(which - 1));
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void createFolderDialog() {
        EditText edit = new EditText(this);
        edit.setSingleLine(true);
        edit.setHint("例如：动漫转真人");
        new AlertDialog.Builder(this)
                .setTitle("新建文件夹")
                .setView(edit)
                .setNegativeButton("取消", null)
                .setPositiveButton("创建", (d, w) -> {
                    String name = edit.getText().toString().trim();
                    if (name.isEmpty()) { toast("文件夹名称不能为空"); return; }
                    WorkflowFolder f = WorkflowFolderStore.create(this, name);
                    workflowFolders = WorkflowFolderStore.load(this);
                    setFolderFilter(f.id);
                    toast("已创建文件夹：" + f.name);
                }).show();
    }

    private void manageFolder(WorkflowFolder folder) {
        if (folder == null) return;
        new AlertDialog.Builder(this)
                .setTitle(folder.name)
                .setItems(new String[]{"进入这个文件夹", "重命名", "删除文件夹"}, (d, which) -> {
                    if (which == 0) setFolderFilter(folder.id);
                    else if (which == 1) renameFolderDialog(folder);
                    else deleteFolderConfirm(folder);
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void renameFolderDialog(WorkflowFolder folder) {
        EditText edit = new EditText(this);
        edit.setSingleLine(true);
        edit.setText(folder.name);
        edit.setSelectAllOnFocus(true);
        new AlertDialog.Builder(this)
                .setTitle("重命名文件夹")
                .setView(edit)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", (d, w) -> {
                    String name = edit.getText().toString().trim();
                    if (name.isEmpty()) { toast("文件夹名称不能为空"); return; }
                    WorkflowFolderStore.rename(this, folder.id, name);
                    workflowFolders = WorkflowFolderStore.load(this);
                    rebuildWorkflowStrip();
                }).show();
    }

    private void deleteFolderConfirm(WorkflowFolder folder) {
        int count = 0;
        for (WorkflowProfile p : profiles) if (folder.id.equals(effectiveFolderId(p))) count++;
        new AlertDialog.Builder(this)
                .setTitle("删除文件夹？")
                .setMessage("不会删除工作流。这个文件夹里的 " + count + " 个工作流会移回“未分类”。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (d, w) -> {
                    List<WorkflowProfile> latest = WorkflowStore.loadSummaries(this);
                    for (WorkflowProfile p : latest) {
                        if (!folder.id.equals(safe(p.folderId))) continue;
                        p.folderId = "";
                        p.name = WorkflowStore.uniqueName(latest, p.name, "", p.id);
                        WorkflowStore.upsert(this, p);
                    }
                    WorkflowFolderStore.delete(this, folder.id);
                    workflowFolders = WorkflowFolderStore.load(this);
                    profiles = WorkflowStore.loadSummaries(this);
                    if (folder.id.equals(workflowFolderFilter)) workflowFolderFilter = "";
                    prefs.edit().putString(PREF_FOLDER_FILTER, workflowFolderFilter).apply();
                    resolveActiveProfile();
                    rebuildWorkflowStrip();
                    rebuildDynamicControls();
                    toast("文件夹已删除，工作流已移到未分类");
                }).show();
    }

    private void applyAdvancedVisibility() {
        int visibility = advancedExpanded ? View.VISIBLE : View.GONE;
        if (connectionCardView != null) connectionCardView.setVisibility(visibility);
        if (parameterCardView != null) parameterCardView.setVisibility(visibility);
        if (collectionNodeCardView != null) collectionNodeCardView.setVisibility(visibility == View.VISIBLE &&
                activeProfile != null && activeProfile.isCollection() ? View.VISIBLE : View.GONE);
        if (outputSelectCardView != null) outputSelectCardView.setVisibility(visibility);
        if (advancedToggleButton != null) {
            advancedToggleButton.setText(advancedExpanded
                    ? "⚙ 收起高级设置（连接 / 参数 / 输出节点）"
                    : "⚙ 展开高级设置（连接 / 参数 / 输出节点）");
        }
    }

    private void applyCustomBackground(ScrollView scroll, LinearLayout root) {
        String uriText = CustomizationStore.getBackgroundUri(this);
        if (uriText == null || uriText.isEmpty()) return;
        try {
            Bitmap bitmap = decodeScaled(Uri.parse(uriText), 1800, 2400);
            BitmapDrawable drawable = new BitmapDrawable(getResources(), bitmap);
            drawable.setGravity(Gravity.FILL);
            scroll.setBackground(drawable);
            root.setBackgroundColor(Color.TRANSPARENT);
        } catch (Exception ignored) {
            CustomizationStore.setBackgroundUri(this, "");
        }
    }

    private void clearPersistedInputs() {
        if (activeProfile == null) { toast("请先选择工作流"); return; }
        File dir = new File(getFilesDir(), "masks_v22");
        File[] files = dir.listFiles();
        if (files != null) {
            String prefix = activeProfile.id.replaceAll("[^A-Za-z0-9._-]", "_") + "_";
            if (activeProfile.isCollection()) {
                // Do not delete the masks belonging to another sub-function of this collection.
                java.util.Set<String> activePaths = new java.util.HashSet<>();
                java.util.Iterator<String> keys = activeProfile.inputMaskPaths.keys();
                while (keys.hasNext()) activePaths.add(activeProfile.inputMaskPaths.optString(keys.next(), ""));
                for (File f : files) if (f.getName().startsWith(prefix) && activePaths.contains(f.getAbsolutePath())) f.delete();
            } else {
                for (File f : files) if (f.getName().startsWith(prefix)) f.delete();
            }
        }
        activeProfile.inputUris = new JSONObject();
        activeProfile.inputMaskPaths = new JSONObject();
        WorkflowStore.upsert(this, activeProfile);
        sessionInputUris.remove(activeProfile.id);
        rebuildInputControls();
        statusText.setText("状态：已清空当前工作流记住的输入图和蒙版");
    }

    private void chooseVariant() {
        if (activeProfile == null || !activeProfile.isCollection() || variantSwitching) return;
        final JSONArray variants = activeProfile.variants;
        final String[] labels = new String[variants.length()];
        int checked = 0;
        for (int i = 0; i < variants.length(); i++) {
            JSONObject v = variants.optJSONObject(i);
            if (v == null) continue;
            labels[i] = v.optString("title", "子功能 " + (i + 1));
            if (activeProfile.activeVariantId.equals(v.optString("id", ""))) checked = i;
        }
        new AlertDialog.Builder(this).setTitle("选择合集子功能")
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    dialog.dismiss();
                    JSONObject selected = variants.optJSONObject(which);
                    if (selected == null) return;
                    String target = selected.optString("id", "");
                    if (activeProfile != null && !target.equals(activeProfile.activeVariantId))
                        runAfterParameterChangesHandled(() -> switchVariant(target));
                })
                .setNegativeButton("取消", null).show();
    }

    private void switchVariant(String selectedId) {
        final WorkflowProfile profile = activeProfile;
        if (profile == null || !profile.isCollection() || variantSwitching) return;
        final String oldVariantId = profile.activeVariantId;
        if (selectedId.equals(oldVariantId)) return;
        captureSessionInputs();
        saveOutputSelection();
        variantSwitching = true;
        rebuildWorkflowStrip();
        statusText.setText("状态：正在解析合集功能 " + WorkflowVariants.label(profile.variants, selectedId) + "…");
        final String server = currentServer();
        pool.submit(() -> {
            try {
                // Reopening an already configured subworkflow needs no network round-trip.
                // activateVariant() restores its persisted prompt and parameters from variantStates.
                JSONObject compiled = profile.hasSavedVariantPrompt(selectedId) ? new JSONObject()
                        : WorkflowVariants.compile(profile.uiObjectOrNull(), profile.variants, selectedId, server);
                runOnUiThread(() -> {
                    variantSwitching = false;
                    if (activeProfile == null || !profile.id.equals(activeProfile.id) ||
                            !oldVariantId.equals(activeProfile.activeVariantId)) return;
                    try {
                        activeProfile.activateVariant(selectedId, compiled);
                        List<WorkflowUtils.OutputChoice> outputs = WorkflowVariants.finalOutputs(
                                activeProfile.promptObject(), activeProfile.variants, selectedId, null);
                        if (activeProfile.outputChoices().isEmpty()) activeProfile.setOutputChoices(outputs, false, false);
                        WorkflowStore.upsert(this, activeProfile);
                        transientParameterValues.clear();
                        expandedParameterNodes.clear();
                        parameterObjectInfo = null;
                        parameterMetadataProfileId = "";
                        sessionInputUris.remove(activeProfile.id);
                        rebuildWorkflowStrip();
                        rebuildDynamicControls();
                        statusText.setText("状态：已切换到 " + WorkflowVariants.label(activeProfile.variants, selectedId));
                    } catch (Exception e) { showError("切换合集功能失败", e); rebuildWorkflowStrip(); }
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    variantSwitching = false;
                    rebuildWorkflowStrip();
                    showError("该子功能无法执行", new Exception("未切换工作流，也没有提交任务。\n" + e.getMessage(), e));
                });
            }
        });
    }

    private void switchWorkflow(String profileId) {
        if (!workflowLoading && activeProfile != null && activeProfile.id.equals(profileId)) return;
        runAfterParameterChangesHandled(() -> switchWorkflowNow(profileId));
    }

    private void switchWorkflowNow(String profileId) {
        captureSessionInputs();saveOutputSelection();
        WorkflowProfile summary=WorkflowStore.find(profiles,profileId);
        if(summary==null){toast("找不到本地工作流，请重新打开工作流库");return;}
        final int request=++libraryLoadGeneration;
        variantSwitching=false;workflowLoading=true;refreshSubmitEnabled();
        statusText.setText("状态：正在切换到 "+summary.name+"…");
        workflowPool.execute(()->{
            if(request!=libraryLoadGeneration)return;
            WorkflowProfile next=loadFullProfileOrNull(summary);
            runOnUiThread(()->{
                if(isDestroyed()||request!=libraryLoadGeneration)return;
                workflowLoading=false;
                if(next==null){refreshSubmitEnabled();showError("工作流读取失败",new Exception("本地工作流无法读取，当前工作流未更改；请检查文件是否完整"));return;}
                activateWorkflow(next);
            });
        });
    }

    private void activateWorkflow(WorkflowProfile next){
        transientParameterValues.clear();
        expandedParameterNodes.clear();
        parameterObjectInfo = null;
        parameterMetadataProfileId = "";
        activeProfile = next;
        WorkflowStore.setActiveId(this, next.id);
        rebuildWorkflowStrip();
        rebuildDynamicControls();
        statusText.setText("状态：已切换到 " + next.name);
    }

    private void chooseWorkflow() {
        if (workflowImporting) { toast("工作流正在导入，请稍候"); return; }
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        i.setType("application/json");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/json", "text/plain", "application/octet-stream"});
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(i, REQ_WORKFLOW);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;

        if (requestCode >= REQ_MASK_EDITOR_BASE && requestCode < REQ_MASK_EDITOR_BASE + 1000) {
            int idx = requestCode - REQ_MASK_EDITOR_BASE;
            if (idx < 0 || idx >= imageBindings.size()) return;
            String path = data.getStringExtra(MaskEditorActivity.EXTRA_OUTPUT_PATH);
            if (path != null && !path.isEmpty()) onMaskEdited(imageBindings.get(idx), path);
            return;
        }

        if (requestCode >= REQ_MULTI_IMAGE_BASE && requestCode < REQ_MASK_EDITOR_BASE) {
            int idx = requestCode - REQ_MULTI_IMAGE_BASE;
            if (idx < 0 || idx >= imageBindings.size()) return;
            List<Uri> uris = collectUris(data);
            if (uris.isEmpty()) return;
            for (Uri uri : uris) takeReadPermission(uri);
            if (uris.size() == 1) loadInputPreview(imageBindings.get(idx), uris.get(0));
            else confirmBatchGeneration(imageBindings.get(idx), uris);
            return;
        }

        if (requestCode == REQ_WORKFLOW) {
            List<Uri> uris = collectUris(data);
            if (uris.isEmpty()) return;
            for (Uri workflowUri : uris) takeReadPermission(workflowUri);
            showImportFolderChooser(uris);
            return;
        }

        Uri uri = data.getData();
        if (uri == null) return;
        takeReadPermission(uri);
        if (requestCode == REQ_BACKGROUND) {
            CustomizationStore.setBackgroundUri(this, uri.toString());
            toast("主界面背景已保存");
            recreate();
            return;
        }
        if (requestCode == REQ_SPLASH) {
            CustomizationStore.setSplashUri(this, uri.toString());
            toast("启动页图片已保存，下次启动生效");
            return;
        }
        if (requestCode >= REQ_IMAGE_BASE && requestCode < REQ_MULTI_IMAGE_BASE) {
            int idx = requestCode - REQ_IMAGE_BASE;
            if (idx >= 0 && idx < imageBindings.size()) loadInputPreview(imageBindings.get(idx), uri);
        }
    }

    private void takeReadPermission(Uri uri) {
        if (uri == null) return;
        try { getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) {}
    }

    private List<Uri> collectUris(Intent data) {
        List<Uri> out = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri uri = clip.getItemAt(i).getUri();
                if (uri != null && !out.contains(uri)) out.add(uri);
            }
        }
        Uri single = data.getData();
        if (single != null && !out.contains(single)) out.add(single);
        return out;
    }

    private void showImportFolderChooser(List<Uri> uris) {
        if (uris == null || uris.isEmpty()) return;
        List<String> labels = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        labels.add("未分类"); ids.add("");
        for (WorkflowFolder f : workflowFolders) { labels.add(f.name); ids.add(f.id); }
        int checked = 0;
        if (!FOLDER_ALL.equals(workflowFolderFilter) && !FOLDER_FAVORITES.equals(workflowFolderFilter)) {
            for (int i = 0; i < ids.size(); i++) if (safe(workflowFolderFilter).equals(ids.get(i))) checked = i;
        }
        final int[] chosen = new int[]{checked};
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle((uris.size() > 1 ? "批量导入 " + uris.size() + " 个工作流" : "导入工作流") + "到…")
                .setSingleChoiceItems(labels.toArray(new String[0]), checked, (d, which) -> chosen[0] = which)
                .setNegativeButton("取消", null)
                .setPositiveButton("开始导入", null)
                .create();
        dialog.setOnShowListener(x -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String folderId = ids.get(Math.max(0, Math.min(chosen[0], ids.size() - 1)));
            dialog.dismiss();
            startWorkflowImport(uris, folderId);
        }));
        dialog.show();
    }

    private void startWorkflowImport(List<Uri> uris, String folderId) {
        if (workflowImporting) { toast("已经有一批工作流正在导入"); return; }
        workflowImporting = true;
        final List<Uri> batch = new ArrayList<>(uris);
        final String destination = folderId == null ? "" : folderId;
        final String previousActiveId = activeProfile == null ? "" : activeProfile.id;
        final String serverForImport = currentServer();
        workflowState.setText("当前：准备导入 " + batch.size() + " 个工作流…");
        pool.submit(() -> {
            List<WorkflowProfile> latest = WorkflowStore.load(this);
            List<String> failures = new ArrayList<>();
            List<WorkflowProfile> imported = new ArrayList<>();
            JSONObject objectInfo = null;
            try { objectInfo = getObjectInfoCached(serverForImport); } catch (Exception ignored) {}
            final JSONObject detectedObjectInfo = objectInfo;
            for (int i = 0; i < batch.size(); i++) {
                Uri uri = batch.get(i);
                int current = i + 1;
                runOnUiThread(() -> workflowState.setText("当前：正在导入 " + current + " / " + batch.size() + " · " + getDisplayName(uri)));
                try {
                    WorkflowProfile profile = importWorkflowProfile(uri, destination, latest, detectedObjectInfo, serverForImport);
                    imported.add(profile);
                    latest.add(profile);
                } catch (Exception e) {
                    failures.add(getDisplayName(uri) + "：" + safe(e.getMessage()));
                }
            }

            if (previousActiveId.isEmpty() && !imported.isEmpty()) WorkflowStore.setActiveId(this, imported.get(0).id);
            else if (!previousActiveId.isEmpty()) WorkflowStore.setActiveId(this, previousActiveId);

            runOnUiThread(() -> {
                workflowFolders = WorkflowFolderStore.load(this);
                profiles = WorkflowStore.loadSummaries(this);
                resolveActiveProfile();
                rebuildWorkflowStrip();
                rebuildDynamicControls();
                workflowImporting = false;
                int ok = imported.size();
                int failed = failures.size();
                statusText.setText("状态：工作流导入完成 · 成功 " + ok + " · 失败 " + failed);
                if (failed == 0) {
                    toast((batch.size() > 1 ? "批量" : "") + "导入完成：" + ok + " 个");
                } else {
                    StringBuilder msg = new StringBuilder("成功 ").append(ok).append("，失败 ").append(failed).append("。\n\n");
                    int show = Math.min(12, failures.size());
                    for (int i = 0; i < show; i++) msg.append("• ").append(failures.get(i)).append("\n");
                    if (failures.size() > show) msg.append("…另有 ").append(failures.size() - show).append(" 个失败项");
                    new AlertDialog.Builder(this)
                            .setTitle("导入完成")
                            .setMessage(msg.toString())
                            .setPositiveButton("知道了", null)
                            .show();
                }
            });
        });
    }

    private WorkflowProfile importWorkflowProfile(Uri uri, String folderId, List<WorkflowProfile> latest, JSONObject objectInfo, String server) throws Exception {
        String raw = readText(uri, 32 * 1024 * 1024);
        JSONObject json = new JSONObject(raw);
        boolean uiFormat = json.optJSONArray("nodes") != null ||
                (json.optJSONObject("workflow") != null && json.optJSONObject("workflow").optJSONArray("nodes") != null);
        JSONArray variants = uiFormat ? WorkflowVariants.detect(json, objectInfo) : new JSONArray();
        String initialVariant = variants.length() > 0 ? WorkflowVariants.initialVariantId(variants) : "";
        JSONObject prompt = variants.length() > 0
                ? WorkflowVariants.compile(json, variants, initialVariant, server)
                : (uiFormat ? WorkflowUiConverter.toApiPrompt(json, server) : WorkflowUtils.extractPromptObject(json));
        String name = WorkflowStore.uniqueName(latest, getDisplayName(uri), folderId);
        JSONObject uiCopy = uiFormat ? new JSONObject(json.toString()) : null;
        WorkflowProfile profile = WorkflowProfile.create(name, prompt, uiCopy);
        profile.folderId = folderId == null ? "" : folderId;
        if (variants.length() > 0) profile.initializeCollection(variants, initialVariant);
        if (objectInfo != null) profile.setOutputChoices((variants.length() > 0 ? WorkflowVariants.finalOutputs(prompt, variants, initialVariant, objectInfo) : WorkflowUtils.findOutputNodes(prompt, objectInfo)), true, false);
        else profile.setOutputChoices((variants.length() > 0 ? WorkflowVariants.finalOutputs(prompt, variants, initialVariant, null) : WorkflowUtils.findOutputNodes(prompt)), false, false);
        WorkflowStore.upsert(this, profile);
        return profile;
    }

    private void manageCurrentWorkflow() {
        if (activeProfile == null) { toast("请先导入一个工作流"); return; }
        String starAction = activeProfile.favorite ? "取消常用置顶" : "★ 设为常用置顶";
        new AlertDialog.Builder(this)
                .setTitle(activeProfile.name + " · " + folderNameForProfile(activeProfile))
                .setItems(new String[]{"重命名", "移动到文件夹", starAction, "删除这个工作流", "检查旧版合集识别（需连接）"}, (dialog, which) -> {
                    if (which == 0) renameCurrentWorkflow();
                    else if (which == 1) showMoveCurrentWorkflowDialog();
                    else if (which == 2) toggleFavorite();
                    else if(which==3)runAfterParameterChangesHandled(this::deleteCurrentWorkflow);
                    else runAfterParameterChangesHandled(this::reviewCurrentCollection);
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void reviewCurrentCollection(){
        if(activeProfile==null||workflowLoading||variantSwitching)return;
        if(!activeProfile.isCollection()||activeProfile.collectionDetectionVersion==WorkflowVariants.DETECTION_VERSION){toast("当前没有待检查的旧版合集");return;}
        final String id=activeProfile.id,server=currentServer();final int request=++libraryLoadGeneration;
        variantSwitching=true;refreshSubmitEnabled();statusText.setText("状态：正在检查旧版合集识别…");
        pool.execute(()->{
            try{
                new ComfyApiClient(server).testConnection();
                WorkflowProfile reviewed=WorkflowStore.open(this,id,server);
                runOnUiThread(()->{
                    if(isDestroyed()||request!=libraryLoadGeneration)return;
                    variantSwitching=false;activateWorkflow(reviewed);
                    statusText.setText(reviewed.isCollection()?"状态：检查完成，保留独立合集功能":"状态：检查完成，已恢复为完整工作流");
                });
            }catch(Exception error){runOnUiThread(()->{
                if(isDestroyed()||request!=libraryLoadGeneration)return;
                variantSwitching=false;refreshSubmitEnabled();statusText.setText("状态：检查未完成，继续使用本地已保存工作流");
                showError("合集检查未完成",error);
            });}
        });
    }

    private void showMoveCurrentWorkflowDialog() {
        if (activeProfile == null) return;
        List<String> labels = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        labels.add("未分类"); ids.add("");
        for (WorkflowFolder f : workflowFolders) { labels.add(f.name); ids.add(f.id); }
        String currentFolder = effectiveFolderId(activeProfile);
        int checked = 0;
        for (int i = 0; i < ids.size(); i++) if (currentFolder.equals(ids.get(i))) checked = i;
        new AlertDialog.Builder(this)
                .setTitle("移动工作流到…")
                .setSingleChoiceItems(labels.toArray(new String[0]), checked, (dialog, which) -> {
                    String target = ids.get(which);
                    dialog.dismiss();
                    if (target.equals(effectiveFolderId(activeProfile))) return;
                    List<WorkflowProfile> latest = WorkflowStore.loadSummaries(this);
                    String renamed = WorkflowStore.uniqueName(latest, activeProfile.name, target, activeProfile.id);
                    boolean changedName = !renamed.equals(activeProfile.name);
                    activeProfile.name = renamed;
                    activeProfile.folderId = target;
                    WorkflowStore.upsert(this, activeProfile);
                    workflowFolderFilter = target;
                    prefs.edit().putString(PREF_FOLDER_FILTER, workflowFolderFilter).apply();
                    refreshProfiles();
                    if (changedName) toast("已移动；目标文件夹存在同名工作流，自动重命名为 " + renamed);
                    else toast("已移动到 " + folderNameForProfile(activeProfile));
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void renameCurrentWorkflow() {
        EditText edit = new EditText(this);
        edit.setSingleLine(true);
        edit.setText(activeProfile.name);
        edit.setSelectAllOnFocus(true);
        new AlertDialog.Builder(this)
                .setTitle("重命名工作流")
                .setView(edit)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", (d, w) -> {
                    String name = edit.getText().toString().trim();
                    if (name.isEmpty()) { toast("名称不能为空"); return; }
                    String unique = WorkflowStore.uniqueName(WorkflowStore.loadSummaries(this), name, effectiveFolderId(activeProfile), activeProfile.id);
                    activeProfile.name = unique;
                    WorkflowStore.upsert(this, activeProfile);
                    refreshProfiles();
                    if (!unique.equals(name)) toast("同一文件夹已有同名工作流，已改为 " + unique);
                })
                .show();
    }

    private void toggleFavorite() {
        activeProfile.favorite = !activeProfile.favorite;
        WorkflowStore.upsert(this, activeProfile);
        refreshProfiles();
        toast(activeProfile.favorite ? "已设为常用" : "已取消常用");
    }

    private void deleteCurrentWorkflow() {
        WorkflowProfile deleting = activeProfile;
        new AlertDialog.Builder(this)
                .setTitle("删除工作流？")
                .setMessage("只删除手机 App 中保存的工作流配置，不会删除电脑上的模型或 ComfyUI 文件。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (d, w) -> {
                    sessionInputUris.remove(deleting.id);
                    File maskDir = new File(getFilesDir(), "masks_v22");
                    File[] maskFiles = maskDir.listFiles();
                    if (maskFiles != null) {
                        String prefix = deleting.id.replaceAll("[^A-Za-z0-9._-]", "_") + "_";
                        for (File f : maskFiles) if (f.getName().startsWith(prefix)) f.delete();
                    }
                    WorkflowStore.delete(this, deleting.id);
                    profiles = WorkflowStore.loadSummaries(this);
                    resolveActiveProfile();
                    rebuildWorkflowStrip();
                    rebuildDynamicControls();
                })
                .show();
    }

    private void rebuildDynamicControls() {
        try { textWorkflowMode = activeProfile != null && TextOutputs.expectsText(activeProfile.promptObject()); }
        catch (Exception ignored) { textWorkflowMode = false; }
        rebuildInputControls();
        rebuildParameterControls();
        rebuildCollectionNodeInventory();
        rebuildOutputNodeControls();
        refreshSubmitEnabled();
        if (advancedExpanded && screenVisible) refreshParameterMetadataAsync(false);
    }

    private void rebuildInputControls() {
        inputList.removeAllViews();
        imageBindings.clear();
        if (activeProfile == null) {
            inputList.addView(text("先导入或选择一个工作流", 13, false));
            refreshSubmitEnabled();
            return;
        }
        try {
            List<WorkflowUtils.NodeChoice> nodes = WorkflowUtils.findLoadMediaNodes(activeProfile.promptObject());
            Set<String> optionalImageIds = new HashSet<>();
            if (activeProfile.isCollection()) {
                for (WorkflowUtils.NodeChoice opt : WorkflowVariants.optionalImageInputs(
                        activeProfile.uiObjectOrNull(), activeProfile.variants, activeProfile.activeVariantId)) {
                    optionalImageIds.add(opt.id);
                    boolean alreadyListed = false;
                    for (WorkflowUtils.NodeChoice existing : nodes) if (existing.id.equals(opt.id)) { alreadyListed = true; break; }
                    if (!alreadyListed) nodes.add(opt);
                }
            }
            if (nodes.isEmpty()) {
                inputList.addView(text(textWorkflowMode ? "文字提示词工作流：展开高级设置，在节点参数中填写大致内容，再点“生成提示词”。"
                        : "这个工作流没有检测到可从手机替换的图片或视频文件输入；绝对路径型视频加载器需要在电脑端配置。", 13, false));
                refreshSubmitEnabled();
                return;
            }
            Map<String, Uri> remembered = sessionInputUris.get(activeProfile.id);
            for (int i = 0; i < nodes.size(); i++) {
                WorkflowUtils.NodeChoice n = nodes.get(i);
                ImageBinding b = new ImageBinding(i, n);
                final boolean optionalImage = optionalImageIds.contains(n.id);
                final boolean branchEnabled = !optionalImage || activeProfile.isAuxImageEnabled(n.id);
                String key = inputKey(n);
                String persisted = activeProfile.savedInputUri(key);
                if (persisted != null && !persisted.isEmpty()) {
                    try { b.uri = Uri.parse(persisted); } catch (Exception ignored) {}
                }
                if (b.uri == null && remembered != null) b.uri = remembered.get(key);
                b.maskSupported = n.maskCapable;
                b.maskPath = activeProfile.savedMaskPath(key);
                if (!b.maskPath.isEmpty() && !new File(b.maskPath).isFile()) {
                    b.maskPath = "";
                    activeProfile.setSavedMaskPath(key, "");
                }
                imageBindings.add(b);

                LinearLayout box = miniCard();
                TextView label = text((optionalImage ? "可选参考图 " : n.videoInput ? "输入视频 " : "输入图 ") + (i + 1) + " · " + n.title + " · 节点 " + n.id, 13, true);
                box.addView(label);
                if (optionalImage) {
                    Switch enableBranch = new Switch(this);
                    enableBranch.setText("启用此参考图分支（默认保持原工作流旁路）");
                    enableBranch.setChecked(branchEnabled);
                    box.addView(enableBranch);
                    TextView note = text("关闭时不参与生成；开启后重新解析节点连线，才会使用这张参考图片。", 11, false);
                    note.setTextColor(ThemeManager.muted(this));
                    box.addView(note);
                    final boolean[] ignoringProgrammaticToggle = {false};
                    enableBranch.setOnCheckedChangeListener((view, checked) -> {
                        if (ignoringProgrammaticToggle[0]) return;
                        // Keep the displayed switch consistent with the CURRENT compiled prompt
                        // while preflight/unsaved-changes dialogs are pending (including Cancel).
                        ignoringProgrammaticToggle[0] = true;
                        enableBranch.setChecked(!checked);
                        ignoringProgrammaticToggle[0] = false;
                        if (variantSwitching) return;
                        runAfterParameterChangesHandled(() -> setAuxImageBranch(n.id, checked));
                    });
                }
                b.replaceSwitch = new Switch(this);
                b.replaceSwitch.setText("替换此输入（关闭则保留工作流原输入）");
                b.replaceSwitch.setChecked(branchEnabled && activeProfile.savedReplaceEnabled(key, true));
                b.replaceSwitch.setEnabled(branchEnabled);
                box.addView(b.replaceSwitch);
                b.preview = previewImage();
                b.preview.setAlpha(branchEnabled ? 1f : 0.35f);
                box.addView(b.preview, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(178)));
                if (n.videoInput) {
                    b.videoInfo = text("▶ 视频输入 · 支持 MP4 / WebM / MKV / MOV / M4V / AVI", 11, false);
                    b.videoInfo.setTextColor(ThemeManager.muted(this));
                    box.addView(b.videoInfo);
                }

                LinearLayout pickRow = new LinearLayout(this);
                pickRow.setOrientation(LinearLayout.HORIZONTAL);
                b.selectButton = button(b.uri == null ? (n.videoInput ? "选择视频" : "选择单张") : "文件：" + getDisplayName(b.uri));
                b.batchButton = button(n.videoInput ? "批量视频" : "批量选择");
                pickRow.addView(b.selectButton, weightedButton());
                LinearLayout.LayoutParams batchLp = weightedButton();
                batchLp.setMargins(dp(8), 0, 0, 0);
                pickRow.addView(b.batchButton, batchLp);
                LinearLayout.LayoutParams pickRowLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                pickRowLp.setMargins(0, dp(6), 0, 0);
                box.addView(pickRow, pickRowLp);

                b.maskRow = new LinearLayout(this);
                b.maskRow.setOrientation(LinearLayout.HORIZONTAL);
                b.maskButton = button("🎨 编辑蒙版遮罩");
                b.clearMaskButton = button("清除蒙版");
                b.maskRow.addView(b.maskButton, weightedButton());
                LinearLayout.LayoutParams maskClearLp = weightedButton();
                maskClearLp.setMargins(dp(8), 0, 0, 0);
                b.maskRow.addView(b.clearMaskButton, maskClearLp);
                b.maskButton.setEnabled(branchEnabled);
                b.clearMaskButton.setEnabled(branchEnabled);
                LinearLayout.LayoutParams maskRowLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                maskRowLp.setMargins(0, dp(6), 0, 0);
                box.addView(b.maskRow, maskRowLp);
                b.maskState = text("", 11, false);
                b.maskState.setPadding(0, dp(4), 0, 0);
                box.addView(b.maskState);
                b.maskButton.setOnClickListener(v -> openMaskEditor(b));
                b.clearMaskButton.setOnClickListener(v -> clearMaskForBinding(b, true));
                updateMaskUi(b);

                b.uploadState = text(b.uri == null ? (n.videoInput ? "等待选择视频" : "等待选择图片") : (b.replaceSwitch.isChecked() ? "准备上传…" : "已记住文件，但当前保留工作流原输入"), 11, false);
                if (!branchEnabled) b.uploadState.setText("此参考图已关闭，不参与生成；已选文件仅保留");
                b.uploadState.setTextColor(ThemeManager.muted(this));
                b.uploadState.setPadding(0, dp(5), 0, 0);
                box.addView(b.uploadState);
                b.selectButton.setEnabled(branchEnabled);
                b.batchButton.setEnabled(branchEnabled);
                b.selectButton.setOnClickListener(v -> chooseInputImage(b));
                b.batchButton.setOnClickListener(v -> chooseInputImages(b));
                b.replaceSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
                    if (activeProfile != null) {
                        activeProfile.setSavedReplaceEnabled(inputKey(b.choice), isChecked);
                        WorkflowStore.upsert(this, activeProfile);
                    }
                    if (isChecked && b.uri != null && (b.remoteFilename == null || b.remoteFilename.isEmpty()) && !b.uploading) {
                        startInputUpload(b, b.uri);
                    } else if (!isChecked && b.uploadState != null) {
                        b.uploadState.setText(b.uri == null ? "保留工作流原输入" : "已记住文件，但当前保留工作流原输入");
                        b.uploadState.setTextColor(ThemeManager.muted(this));
                    }
                    refreshSubmitEnabled();
                });
                LinearLayout.LayoutParams boxLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                boxLp.setMargins(0, 0, 0, dp(10));
                inputList.addView(box, boxLp);
                if (b.uri != null) {
                    loadPreviewOnly(b, b.uri);
                    if (branchEnabled && b.replaceSwitch.isChecked()) startInputUpload(b, b.uri);
                }
            }
            refreshMaskCapabilitiesAsync(activeProfile.id);
        } catch (Exception e) {
            inputList.addView(text("读取工作流输入失败：" + e.getMessage(), 13, false));
        }
        refreshSubmitEnabled();
    }

    private void setAuxImageBranch(String nodeId, boolean enabled) {
        final WorkflowProfile profile = activeProfile;
        if (profile == null || !profile.isCollection() || variantSwitching) return;
        captureSessionInputs();
        saveOutputSelection();
        final String variantId = profile.activeVariantId;
        final String server = currentServer();
        final Set<String> selectedInputs = new HashSet<>();
        if (profile.enabledAuxImages != null) {
            java.util.Iterator<String> ids = profile.enabledAuxImages.keys();
            while (ids.hasNext()) {
                String id = ids.next();
                if (profile.isAuxImageEnabled(id)) selectedInputs.add(id);
            }
        }
        if (enabled) selectedInputs.add(nodeId); else selectedInputs.remove(nodeId);
        variantSwitching = true;
        refreshSubmitEnabled();
        statusText.setText("状态：正在" + (enabled ? "启用" : "关闭") + "可选参考图节点 " + nodeId + "…");
        pool.submit(() -> {
            try {
                JSONObject compiled = WorkflowVariants.compile(profile.uiObjectOrNull(), profile.variants,
                        variantId, server, selectedInputs, profile.auxLoRAIds());
                runOnUiThread(() -> {
                    variantSwitching = false;
                    if (activeProfile == null || !profile.id.equals(activeProfile.id) ||
                            !variantId.equals(activeProfile.activeVariantId)) return;
                    profile.promptJson = compiled.toString();
                    profile.setAuxImageEnabled(nodeId, enabled);
                    // A disabled auxiliary loader is never an active image replacement.
                    if (!enabled) profile.setSavedReplaceEnabled(nodeId + "|image", false);
                    else profile.setSavedReplaceEnabled(nodeId + "|image", true);
                    WorkflowStore.upsert(this, profile);
                    rebuildDynamicControls();
                    statusText.setText("状态：参考图节点 " + nodeId + (enabled ? " 已启用" : " 已恢复旁路"));
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    variantSwitching = false;
                    rebuildInputControls();
                    refreshSubmitEnabled();
                    showError("切换可选参考图失败", e);
                });
            }
        });
    }

    private void chooseInputImage(ImageBinding binding) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        i.setType(binding.choice.videoInput ? "video/*" : "image/*");
        startActivityForResult(i, REQ_IMAGE_BASE + binding.index);
    }

    private void chooseInputImages(ImageBinding binding) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        i.setType(binding.choice.videoInput ? "video/*" : "image/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(i, REQ_MULTI_IMAGE_BASE + binding.index);
    }

    private void loadInputPreview(ImageBinding binding, Uri uri) {
        // A mask is spatially tied to its source image; never reuse it after image replacement.
        clearMaskForBinding(binding, false);
        binding.uri = uri;
        binding.remoteFilename = "";
        binding.uploadError = "";
        binding.replaceSwitch.setChecked(true);
        binding.selectButton.setText("文件：" + getDisplayName(uri));
        if (activeProfile != null) {
            String key = inputKey(binding.choice);
            sessionInputUris.computeIfAbsent(activeProfile.id, x -> new HashMap<>()).put(key, uri);
            activeProfile.setSavedInputUri(key, uri.toString());
            activeProfile.setSavedReplaceEnabled(key, true);
            WorkflowStore.upsert(this, activeProfile);
        }
        statusText.setText("状态：已选择" + (binding.choice.videoInput ? "输入视频 " : "输入图 ") + (binding.index + 1) + "，正在上传到 ComfyUI…");
        loadPreviewOnly(binding, uri);
        InputUploadReceipts.forget(this, InputUploadReceipts.key(this, currentServer(), uri,
                binding.maskPath, binding.choice.videoInput));
        startInputUpload(binding, uri);
    }

    private void startInputUpload(ImageBinding binding, Uri uri) {
        if (binding == null || uri == null) return;
        final long token = ++binding.uploadToken;
        binding.uploading = true;
        binding.remoteFilename = "";
        binding.uploadError = "";
        if (binding.uploadState != null) {
            binding.uploadState.setText(binding.choice.videoInput ? "正在上传视频…（文件较大时请保持网络连接）" : "上传中…");
            binding.uploadState.setTextColor(ThemeManager.warning(this));
        }
        refreshSubmitEnabled();
        final String server = currentServer();
        pool.submit(() -> {
            try {
                ComfyApiClient api = new ComfyApiClient(server);
                String receiptKey = InputUploadReceipts.key(this, server, uri, binding.maskPath, binding.choice.videoInput);
                String existing = InputUploadReceipts.find(this, receiptKey);
                File masked = binding.maskPath == null || binding.maskPath.isEmpty() ? null : new File(binding.maskPath);
                ComfyApiClient.UploadResult uploaded;
                final String remoteFilename;
                if (!existing.isEmpty()) {
                    remoteFilename = existing;
                } else {
                if (binding.choice.videoInput) {
                    uploaded = api.uploadVideo(this, uri, sent -> runOnUiThread(() -> {
                        if (token != binding.uploadToken || binding.uploadState == null) return;
                        binding.uploadState.setText("视频上传中 · " + (sent / (1024 * 1024)) + " MB 已发送");
                    }));
                } else {
                    uploaded = masked != null && masked.isFile()
                            ? api.uploadImageFile(masked) : api.uploadImage(this, uri);
                }
                remoteFilename = uploaded.workflowFilename();
                InputUploadReceipts.remember(this, receiptKey, remoteFilename);
                }
                runOnUiThread(() -> {
                    if (isDestroyed() || token != binding.uploadToken || binding.uri == null || !binding.uri.equals(uri)) return;
                    binding.uploading = false;
                    binding.remoteFilename = remoteFilename;
                    if (binding.uploadState != null) {
                        binding.uploadState.setText(binding.choice.videoInput ? "✓ 视频已上传到 ComfyUI/input，可开始处理"
                                : binding.maskPath == null || binding.maskPath.isEmpty() ? "✓ 已上传，可开始生成" : "✓ 原图 + 蒙版已上传，可开始生成");
                        binding.uploadState.setTextColor(ThemeManager.success(this));
                    }
                    statusText.setText("状态：" + (binding.choice.videoInput ? "输入视频 " : "输入图 ") + (binding.index + 1) + " 已上传，可开始执行");
                    refreshSubmitEnabled();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (token != binding.uploadToken) return;
                    binding.uploading = false;
                    binding.uploadError = e.getMessage() == null ? e.toString() : e.getMessage();
                    if (binding.uploadState != null) {
                        binding.uploadState.setText("上传失败 · 请重新选择" + (binding.choice.videoInput ? "视频" : "图片") + "重试");
                        binding.uploadState.setTextColor(ThemeManager.error(this));
                    }
                    statusText.setText("状态：输入" + (binding.choice.videoInput ? "视频" : "图片") + "上传失败");
                    refreshSubmitEnabled();
                });
            }
        });
    }

    private void loadPreviewOnly(ImageBinding binding, Uri uri) {
        pool.submit(() -> {
            try {
                Bitmap bitmap;
                String videoDuration = "";
                if (binding.choice.videoInput) {
                    MediaMetadataRetriever retriever = new MediaMetadataRetriever();
                    try {
                        retriever.setDataSource(this, uri);
                        bitmap = retriever.getScaledFrameAtTime(0L,
                                MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 640, 640);
                        String duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                        if (duration != null) {
                            long seconds = Long.parseLong(duration) / 1000L;
                            videoDuration = String.format(java.util.Locale.ROOT,
                                    "%02d:%02d:%02d", seconds / 3600L, (seconds / 60L) % 60L, seconds % 60L);
                        }
                    } finally {
                        retriever.release();
                    }
                } else {
                    bitmap = decodeScaled(uri, 1200, 1200);
                }
                final String displayDuration = videoDuration;
                runOnUiThread(() -> {
                    if (binding.uri == null || !binding.uri.equals(uri)) return;
                    if (binding.preview != null && bitmap != null) binding.preview.setImageBitmap(bitmap);
                    if (binding.videoInfo != null)
                        binding.videoInfo.setText("▶ 已选视频" + (displayDuration.isEmpty() ? "" : " · 时长 " + displayDuration));
                });
            } catch (Exception e) {
                // Thumbnail extraction is best-effort. An unsupported codec must not stop upload.
                if (binding.choice.videoInput) {
                    runOnUiThread(() -> {
                        if (binding.videoInfo != null && uri.equals(binding.uri))
                            binding.videoInfo.setText("▶ 已选视频 · 当前编码无法提取封面，仍可上传");
                    });
                } else runOnUiThread(() -> toast("图片预览失败：" + e.getMessage()));
            }
        });
    }

    private void refreshSubmitEnabled() {
        if (submitButton == null) return;
        if(variantButton!=null)variantButton.setEnabled(!variantSwitching&&!workflowLoading);
        submitButton.setText(textWorkflowMode ? "▶ 生成提示词" : "▶ 生成当前图");
        boolean ready = activeProfile != null && !variantSwitching && !workflowLoading;
        if (ready) {
            for (ImageBinding b : imageBindings) {
                if (b.replaceSwitch != null && b.replaceSwitch.isChecked()) {
                    if (b.uri == null || b.uploading || b.remoteFilename == null || b.remoteFilename.isEmpty()) {
                        ready = false;
                        break;
                    }
                }
            }
        }
        if (ready && !outputNodeBindings.isEmpty() && countEnabledOutputs() == 0) ready = false;
        submitButton.setEnabled(ready);
    }

    private void captureSessionInputs() {
        if (activeProfile == null || imageBindings.isEmpty()) return;
        Map<String, Uri> map = sessionInputUris.computeIfAbsent(activeProfile.id, x -> new HashMap<>());
        for (ImageBinding b : imageBindings) {
            String key = inputKey(b.choice);
            if (b.uri == null) {
                map.remove(key);
                activeProfile.setSavedInputUri(key, "");
            } else {
                map.put(key, b.uri);
                activeProfile.setSavedInputUri(key, b.uri.toString());
            }
            activeProfile.setSavedReplaceEnabled(key, b.replaceSwitch == null || b.replaceSwitch.isChecked());
            activeProfile.setSavedMaskPath(key, b.maskPath == null ? "" : b.maskPath);
        }
        WorkflowStore.upsert(this, activeProfile);
    }

    private String inputKey(WorkflowUtils.NodeChoice n) { return n.id + "|" + n.inputName; }

    /** Refresh mask capability from ComfyUI /object_info so custom image loaders are supported too. */
    private void refreshMaskCapabilitiesAsync(String profileId) {
        if (profileId == null || profileId.isEmpty() || activeProfile == null) return;
        final JSONObject prompt;
        try { prompt = activeProfile.promptObject(); } catch (Exception e) { return; }
        final String server = currentServer();
        pool.submit(() -> {
            try {
                JSONObject objectInfo = getObjectInfoCached(server);
                List<WorkflowUtils.NodeChoice> detected = WorkflowUtils.findLoadImageNodes(prompt, objectInfo);
                Map<String, Boolean> support = new HashMap<>();
                for (WorkflowUtils.NodeChoice n : detected) support.put(inputKey(n), n.maskCapable);
                runOnUiThread(() -> {
                    if (activeProfile == null || !profileId.equals(activeProfile.id)) return;
                    for (ImageBinding b : imageBindings) {
                        Boolean v = support.get(inputKey(b.choice));
                        if (v != null) b.maskSupported = v;
                        updateMaskUi(b);
                    }
                });
            } catch (Exception ignored) {
                // Offline: keep the conservative class-name detection already shown in the UI.
            }
        });
    }

    private void updateMaskUi(ImageBinding b) {
        if (b == null || b.maskRow == null) return;
        b.maskRow.setVisibility(b.maskSupported ? View.VISIBLE : View.GONE);
        if (b.maskState != null) {
            b.maskState.setVisibility(b.maskSupported ? View.VISIBLE : View.GONE);
            if (b.maskSupported) {
                boolean hasMask = b.maskPath != null && !b.maskPath.isEmpty() && new File(b.maskPath).isFile();
                b.maskState.setText(hasMask ? "✓ 已绘制蒙版：红色涂抹区域会作为 MASK" : "支持蒙版：当前未绘制遮罩");
                b.maskState.setTextColor(hasMask ? ThemeManager.success(this) : ThemeManager.muted(this));
                if (b.maskButton != null) b.maskButton.setText(hasMask ? "🎨 编辑蒙版（已绘制）" : "🎨 编辑蒙版遮罩");
                if (b.clearMaskButton != null) b.clearMaskButton.setEnabled(hasMask);
            }
        }
        if (b.maskButton != null) b.maskButton.setEnabled(b.uri != null);
    }

    private void openMaskEditor(ImageBinding b) {
        if (b == null || !b.maskSupported) return;
        if (b.uri == null) { toast("请先选择输入图片，再编辑蒙版"); return; }
        if (activeProfile == null) return;
        File out = maskFileFor(activeProfile.id, inputKey(b.choice));
        Intent i = new Intent(this, MaskEditorActivity.class);
        i.putExtra(MaskEditorActivity.EXTRA_SOURCE_URI, b.uri.toString());
        i.putExtra(MaskEditorActivity.EXTRA_EXISTING_MASK_PATH, b.maskPath == null ? "" : b.maskPath);
        i.putExtra(MaskEditorActivity.EXTRA_OUTPUT_PATH, out.getAbsolutePath());
        startActivityForResult(i, REQ_MASK_EDITOR_BASE + b.index);
    }

    private File maskFileFor(String profileId, String key) {
        File dir = new File(getFilesDir(), "masks_v22");
        if (!dir.exists()) dir.mkdirs();
        String safeId = profileId == null ? "workflow" : profileId.replaceAll("[^A-Za-z0-9._-]", "_");
        String hash = Integer.toHexString((key == null ? "" : key).hashCode());
        return new File(dir, safeId + "_" + hash + ".png");
    }

    private void onMaskEdited(ImageBinding b, String path) {
        if (b == null || path == null || path.isEmpty() || !new File(path).isFile()) {
            toast("蒙版文件保存失败");
            return;
        }
        b.maskPath = path;
        b.remoteFilename = "";
        b.uploadError = "";
        if (b.replaceSwitch != null) b.replaceSwitch.setChecked(true);
        if (activeProfile != null) {
            activeProfile.setSavedMaskPath(inputKey(b.choice), path);
            WorkflowStore.upsert(this, activeProfile);
        }
        updateMaskUi(b);
        statusText.setText("状态：蒙版已保存，正在把原图 + 蒙版上传到 ComfyUI…");
        if (b.uri != null) startInputUpload(b, b.uri);
    }

    private void clearMaskForBinding(ImageBinding b, boolean reuploadOriginal) {
        if (b == null) return;
        String old = b.maskPath == null ? "" : b.maskPath;
        b.maskPath = "";
        if (!old.isEmpty()) {
            try { new File(old).delete(); } catch (Exception ignored) {}
        }
        if (activeProfile != null) {
            activeProfile.setSavedMaskPath(inputKey(b.choice), "");
            WorkflowStore.upsert(this, activeProfile);
        }
        updateMaskUi(b);
        if (reuploadOriginal && b.uri != null && b.replaceSwitch != null && b.replaceSwitch.isChecked()) {
            b.remoteFilename = "";
            statusText.setText("状态：蒙版已清除，正在重新上传原图…");
            startInputUpload(b, b.uri);
        } else if (reuploadOriginal) {
            statusText.setText("状态：蒙版已清除");
        }
    }

    /** Show EVERY relevant source node, even if it is bypassed or frontend-only.
     * Do not equate presence here with an executable API node. */
    private void rebuildCollectionNodeInventory() {
        if (collectionNodeList == null || collectionNodeCardView == null) return;
        collectionNodeList.removeAllViews();
        boolean visible = activeProfile != null && activeProfile.isCollection();
        collectionNodeCardView.setVisibility(visible && advancedExpanded ? View.VISIBLE : View.GONE);
        if (!visible) return;
        try {
            final WorkflowProfile profile = activeProfile;
            JSONObject source = profile.uiObjectOrNull();
            JSONObject prompt = profile.promptObject();
            Set<String> enabledImages = new HashSet<>();
            if (profile.enabledAuxImages != null) {
                java.util.Iterator<String> keys = profile.enabledAuxImages.keys();
                while (keys.hasNext()) {
                    String id=keys.next();
                    if (profile.isAuxImageEnabled(id)) enabledImages.add(id);
                }
            }
            List<WorkflowNodeInventory.Entry> nodes = WorkflowNodeInventory.entries(
                    source, profile.variants, profile.activeVariantId, prompt, enabledImages);
            int executing = 0, bypassed = 0, frontend = 0;
            for (WorkflowNodeInventory.Entry n : nodes) {
                if (n.frontend) frontend++;
                else if (n.enabled) executing++;
                else bypassed++;
            }
            TextView overview = text("当前功能：" + WorkflowVariants.label(profile.variants, profile.activeVariantId)
                    + "\n正在执行 " + executing + " · 旁路/未执行 " + bypassed
                    + " · 前端辅助 " + frontend, 13, true);
            overview.setPadding(dp(4), dp(8), dp(4), dp(12));
            collectionNodeList.addView(overview);
            Button showAll = button(nodeInventoryExpanded ? "收起全部节点结构" : "展开全部节点结构（含旁路 / 前端）");
            collectionNodeList.addView(showAll);
            LinearLayout detailList = new LinearLayout(this);
            detailList.setOrientation(LinearLayout.VERTICAL);
            detailList.setVisibility(nodeInventoryExpanded ? View.VISIBLE : View.GONE);
            showAll.setOnClickListener(v -> {
                nodeInventoryExpanded = !nodeInventoryExpanded;
                detailList.setVisibility(nodeInventoryExpanded ? View.VISIBLE : View.GONE);
                showAll.setText(nodeInventoryExpanded ? "收起全部节点结构" : "展开全部节点结构（含旁路 / 前端）");
            });
            EditText nodeFilter = new EditText(this);
            nodeFilter.setSingleLine(true);
            nodeFilter.setTextSize(13);
            nodeFilter.setHint("查找节点编号、名称或类型，如 690 / LoRA / Bypasser");
            detailList.addView(nodeFilter);
            List<View> filterableRows = new ArrayList<>();
            List<String> filterLabels = new ArrayList<>();
            nodeFilter.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                    String q = s.toString().trim().toLowerCase(java.util.Locale.ROOT);
                    for (int i = 0; i < filterableRows.size(); i++)
                        filterableRows.get(i).setVisibility(filterLabels.get(i).contains(q) ? View.VISIBLE : View.GONE);
                }
                @Override public void afterTextChanged(Editable e) {}
            });
            collectionNodeList.addView(detailList);
            for (WorkflowNodeInventory.Entry n : nodes) {
                LinearLayout item = miniCard();
                TextView name = text("节点 " + n.id + " · " + n.title
                        + (n.title.equals(n.type) ? "" : " · " + n.type), 13, true);
                item.addView(name);
                TextView state = text(n.status, 12, true);
                state.setTextColor(n.enabled ? ThemeManager.success(this) : ThemeManager.secondary(this));
                state.setPadding(0, dp(4), 0, dp(3));
                item.addView(state);
                TextView details = text(n.description, 12, false);
                details.setTextColor(ThemeManager.muted(this));
                item.addView(details);
                if (n.availableLoRA) {
                    Switch sw = new Switch(this);
                    sw.setText("启用此 LoRA（影响当前功能生成结果）");
                    sw.setTextSize(12);
                    sw.setChecked(profile.isAuxLoRAEnabled(n.id));
                    sw.setOnClickListener(v -> {
                        boolean requested = sw.isChecked();
                        sw.setChecked(!requested); // Display COMMITTED state until recompile succeeds.
                        if (!variantSwitching) runAfterParameterChangesHandled(() -> setAuxLoRABranch(n.id, requested));
                    });
                    item.addView(sw);
                }
                LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                rowLp.setMargins(0, 0, 0, dp(8));
                detailList.addView(item, rowLp);
                filterableRows.add(item);
                filterLabels.add((n.id + " " + n.title + " " + n.type + " " + n.status)
                        .toLowerCase(java.util.Locale.ROOT));
            }
        } catch (Exception e) {
            collectionNodeList.addView(text("无法读取合集结构：" + e.getMessage(), 12, false));
        }
    }

    private void setAuxLoRABranch(String nodeId, boolean enabled) {
        final WorkflowProfile profile = activeProfile;
        if (profile == null || !profile.isCollection() || variantSwitching) return;
        captureSessionInputs();
        saveOutputSelection();
        final String variantId = profile.activeVariantId;
        final String server = currentServer();
        Set<String> loras = profile.auxLoRAIds();
        if (enabled) loras.add(nodeId); else loras.remove(nodeId);
        Set<String> images = new HashSet<>();
        if (profile.enabledAuxImages != null) {
            java.util.Iterator<String> keys = profile.enabledAuxImages.keys();
            while (keys.hasNext()) {
                String id = keys.next();
                if (profile.isAuxImageEnabled(id)) images.add(id);
            }
        }
        variantSwitching = true;
        refreshSubmitEnabled();
        statusText.setText("状态：正在校验并" + (enabled ? "启用" : "旁路") + " LoRA 节点 " + nodeId + "…");
        pool.submit(() -> {
            try {
                JSONObject compiled = WorkflowVariants.compile(profile.uiObjectOrNull(), profile.variants,
                        variantId, server, images, loras);
                runOnUiThread(() -> {
                    variantSwitching = false;
                    if (activeProfile == null || !profile.id.equals(activeProfile.id) ||
                            !variantId.equals(activeProfile.activeVariantId)) return;
                    profile.promptJson = compiled.toString();
                    profile.setAuxLoRAEnabled(nodeId, enabled);
                    WorkflowStore.upsert(this, profile);
                    rebuildDynamicControls();
                    statusText.setText("状态：LoRA 节点 " + nodeId + (enabled ? " 已启用" : " 已旁路"));
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    variantSwitching = false;
                    rebuildCollectionNodeInventory();
                    refreshSubmitEnabled();
                    showError("LoRA 开关校验失败", new Exception("未保存开关、未提交任务。\n" + e.getMessage(), e));
                });
            }
        });
    }

    private void rebuildParameterControls() {
        parameterList.removeAllViews();
        fieldBindings.clear();
        if (activeProfile == null) {
            parameterList.addView(text("当前没有工作流", 13, false));
            updateSaveParameterButton();
            return;
        }
        try {
            JSONObject schema = parameterContext().equals(parameterMetadataContext) ? parameterObjectInfo : null;
            List<WorkflowUtils.FieldChoice> fields = WorkflowUtils.findEditableFields(activeProfile.promptObject(), schema);
            if (fields.isEmpty()) {
                parameterList.addView(text("当前本地记录中没有可编辑参数；展开高级设置后会自动补读电脑端节点定义，已读取的选项可离线使用。", 13, false));
                updateSaveParameterButton();
                return;
            }

            Map<String, List<WorkflowUtils.FieldChoice>> groups = new LinkedHashMap<>();
            for (WorkflowUtils.FieldChoice f : fields) {
                if (!groups.containsKey(f.nodeId)) groups.put(f.nodeId, new ArrayList<>());
                groups.get(f.nodeId).add(f);
            }

            for (Map.Entry<String, List<WorkflowUtils.FieldChoice>> entry : groups.entrySet()) {
                List<WorkflowUtils.FieldChoice> nodeFields = entry.getValue();
                if (nodeFields.isEmpty()) continue;
                WorkflowUtils.FieldChoice first = nodeFields.get(0);
                LinearLayout nodeBox = miniCard();
                TextView header = text("", 14, true);
                header.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                header.setPadding(dp(12), dp(10), dp(12), dp(10));
                header.setMinHeight(dp(52));
                LinearLayout content = new LinearLayout(this);
                content.setOrientation(LinearLayout.VERTICAL);
                boolean expanded = expandedParameterNodes.contains(first.nodeId);
                content.setVisibility(expanded ? View.VISIBLE : View.GONE);
                header.setText((expanded ? "▾ " : "▸ ") + first.nodeLabel() + "\n可调参数 " + nodeFields.size());
                nodeBox.addView(header, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
                nodeBox.addView(content);
                header.setOnClickListener(v -> {
                    boolean nowExpanded = content.getVisibility() != View.VISIBLE;
                    if(nowExpanded&&content.getChildCount()==0){
                        fieldBindings.removeIf(binding->binding.choice.nodeId.equals(first.nodeId));
                        for(WorkflowUtils.FieldChoice f:nodeFields)addParameterField(content,f);
                    }
                    content.setVisibility(nowExpanded ? View.VISIBLE : View.GONE);
                    if (nowExpanded) expandedParameterNodes.add(first.nodeId); else expandedParameterNodes.remove(first.nodeId);
                    header.setText((nowExpanded ? "▾ " : "▸ ") + first.nodeLabel() + "\n可调参数 " + nodeFields.size());
                });

                for (WorkflowUtils.FieldChoice f : nodeFields) {
                    if(expanded)addParameterField(content,f);
                    else {FieldBinding binding=new FieldBinding(f);binding.baselineValue=committedParameterValue(f);fieldBindings.add(binding);}
                }
                LinearLayout.LayoutParams nodeLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                nodeLp.setMargins(0, 0, 0, dp(8));
                parameterList.addView(nodeBox, nodeLp);
            }

            TextView source = text(parameterContext().equals(parameterMetadataContext) && !parameterMetadataNote.isEmpty()
                    ? parameterMetadataNote : "本地参数识别；展开高级设置后自动补全下拉选项和数值范围，已缓存的定义可离线使用。", 11, false);
            source.setTextColor(schema != null && parameterMetadataComplete ? ThemeManager.success(this) : ThemeManager.warning(this));
            parameterList.addView(source);
            updateSaveParameterButton();
        } catch (Exception e) {
            parameterList.addView(text("读取可编辑参数失败：" + e.getMessage(), 13, false));
            updateSaveParameterButton();
        }
    }

    private Object committedParameterValue(WorkflowUtils.FieldChoice f){
        String key=WorkflowProfile.overrideKey(f.nodeId,f.inputName);
        return activeProfile.overrides.has(key)?activeProfile.overrides.opt(key):f.value;
    }
    private Object shownParameterValue(WorkflowUtils.FieldChoice f){
        String key=WorkflowProfile.overrideKey(f.nodeId,f.inputName);
        Object shown=transientParameterValues.containsKey(key)?transientParameterValues.get(key):committedParameterValue(f);
        if (f.kind == WorkflowUtils.FieldChoice.COMBO && DynamicComboGuard.isDefinition(shown)) {
            Object restored = f.value;
            try {
                JSONObject original = DynamicComboGuard.configuredFromUi(activeProfile.uiObjectOrNull())
                        .optJSONObject(f.nodeId);
                JSONObject originalValues = original == null ? null : original.optJSONObject("inputs");
                Object configured = originalValues == null ? null : originalValues.opt(f.inputName);
                if (configured != null && f.options.contains(String.valueOf(configured))) restored = configured;
            } catch (Exception ignored) {}
            if (restored == null || restored instanceof JSONObject || !f.options.contains(String.valueOf(restored)))
                restored = DynamicComboGuard.optionKey(shown);
            shown = restored;
            // Keep the repair temporary until the user explicitly saves parameter edits.
            transientParameterValues.put(key, restored);
        }
        return shown;
    }
    private void addParameterField(LinearLayout parent, WorkflowUtils.FieldChoice f) {
        Object committed=committedParameterValue(f);
        Object shown=shownParameterValue(f);
        FieldBinding b = new FieldBinding(f);
        b.baselineValue = committed;
        b.initializing = true;
        fieldBindings.add(b);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(8), dp(7), dp(8), dp(7));
        TextView label = text(f.label(), 12, true);
        box.addView(label);
        String range = f.rangeSummary();
        if (!range.isEmpty()) {
            TextView rangeView = text(range, 10, false);
            rangeView.setTextColor(ThemeManager.muted(this));
            box.addView(rangeView);
        }

        if (f.kind == WorkflowUtils.FieldChoice.BOOL) {
            Switch sw = new Switch(this);
            sw.setText("启用");
            sw.setChecked(shown instanceof Boolean ? (Boolean) shown : Boolean.parseBoolean(String.valueOf(shown)));
            b.switchView = sw;
            box.addView(sw);
            sw.setOnCheckedChangeListener((buttonView, isChecked) -> onParameterWidgetChanged(b));
        } else if (f.kind == WorkflowUtils.FieldChoice.COMBO && !f.options.isEmpty()) {
            Spinner spinner = new Spinner(this);
            List<String> displayedOptions = new ArrayList<>(f.options);
            String wanted = String.valueOf(shown == null ? "" : shown);
            int selected = f.options.indexOf(wanted);
            if (selected < 0) {
                b.unavailableComboValue = shown;
                b.unavailableComboIndex = displayedOptions.size();
                displayedOptions.add(wanted + "（电脑端当前无此选项，请重新选择）");
                selected = b.unavailableComboIndex;
            }
            ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, displayedOptions);
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            spinner.setAdapter(adapter);
            spinner.setSelection(selected, false);
            b.spinnerView = spinner;
            box.addView(spinner, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)));
            spinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
                @Override public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) { onParameterWidgetChanged(b); }
                @Override public void onNothingSelected(android.widget.AdapterView<?> parent) {}
            });
        } else {
            EditText ed = new EditText(this);
            ed.setText(String.valueOf(shown == null ? "" : shown));
            ed.setTextSize(14);
            if (f.kind == WorkflowUtils.FieldChoice.TEXT) {
                ed.setSingleLine(false);
                ed.setMinLines(3);
                ed.setGravity(Gravity.TOP | Gravity.START);
            } else {
                ed.setSingleLine(true);
                if (f.kind == WorkflowUtils.FieldChoice.INT) ed.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED);
                else if (f.kind == WorkflowUtils.FieldChoice.FLOAT) ed.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL | InputType.TYPE_NUMBER_FLAG_SIGNED);
            }
            b.editView = ed;
            box.addView(ed, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            ed.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) { onParameterWidgetChanged(b); }
                @Override public void afterTextChanged(Editable s) {}
            });
            if (f.kind == WorkflowUtils.FieldChoice.INT && SeedPolicy.isSeed(f.inputName)) {
                LinearLayout seedActions = new LinearLayout(this);
                Button dice = button("🎲 掷骰子");
                Button random = button("每次随机（-1）");
                seedActions.addView(dice, new LinearLayout.LayoutParams(0, dp(48), 1));
                seedActions.addView(random, new LinearLayout.LayoutParams(0, dp(48), 1));
                box.addView(seedActions);
                box.addView(text("-1：每次提交自动随机；掷骰子：生成并显示一个固定种子。", 11, false));
                dice.setOnClickListener(v -> {
                    if (f.hasMax()) {
                        try { ed.setText(Long.toString(SeedPolicy.roll(f.min, f.max))); }
                        catch (Exception error) { showError("种子范围无效", error); }
                    } else {
                        dice.setEnabled(false);
                        final long request = ++b.seedRequest;
                        final String server = currentServer();
                        pool.execute(() -> {
                            try {
                                long value = SeedPolicy.roll(f.classType, f.inputName, WorkflowUiConverter.getObjectInfoCached(server));
                                runOnUiThread(() -> { if (!isDestroyed() && fieldBindings.contains(b) && request == b.seedRequest) ed.setText(Long.toString(value)); });
                            } catch (Exception error) { runOnUiThread(() -> { if (!isDestroyed() && fieldBindings.contains(b) && request == b.seedRequest) showError("无法随机种子", error); }); }
                            finally { runOnUiThread(() -> dice.setEnabled(true)); }
                        });
                    }
                });
                random.setOnClickListener(v -> { b.seedRequest++; ed.setText("-1"); });
            }
        }
        b.initializing = false;
        parent.addView(box);
    }

    private void onParameterWidgetChanged(FieldBinding b) {
        if (b == null || b.initializing || activeProfile == null || !fieldBindings.contains(b)) return;
        b.seedRequest++;
        String key = WorkflowProfile.overrideKey(b.choice.nodeId, b.choice.inputName);
        Object value = readFieldValueLenient(b);
        if (valuesEquivalent(value, b.baselineValue)) transientParameterValues.remove(key);
        else transientParameterValues.put(key, value);
        updateSaveParameterButton();
    }

    private void updateSaveParameterButton() {
        if (saveParameterChangesButton == null) return;
        boolean dirty = hasUnsavedParameterChanges();
        saveParameterChangesButton.setVisibility(dirty ? View.VISIBLE : View.GONE);
        saveParameterChangesButton.setEnabled(dirty);
    }

    private boolean hasUnsavedParameterChanges() {
        if (activeProfile == null || fieldBindings.isEmpty()) return false;
        for (FieldBinding b : fieldBindings) {
            if (!valuesEquivalent(readFieldValueLenient(b), b.baselineValue)) return true;
        }
        return false;
    }

    private String parameterContext() {
        if (activeProfile == null) return "";
        return ComfyApiClient.normalizeBase(currentServer()) + "\n" + activeProfile.id + "\n"
                + activeProfile.activeVariantId + "\n" + activeProfile.promptJson;
    }

    private void cancelParameterRefresh() {
        parameterRequestGeneration++;
        parameterRefreshInFlight = false;
        parameterRequestContext = "";
        if (parameterRetry != null) parameterHandler.removeCallbacks(parameterRetry);
        parameterRetry = null;
        if (refreshParametersButton != null) refreshParametersButton.setEnabled(true);
    }

    private void refreshParameterMetadataAsync(boolean userInitiated) {
        if (activeProfile == null) { if (userInitiated) toast("请先选择工作流"); return; }
        if (!userInitiated && (!advancedExpanded || !screenVisible)) return;
        final String context = parameterContext();
        if (parameterRefreshInFlight && context.equals(parameterRequestContext)) return;
        if (userInitiated) {
            WorkflowUiConverter.clearObjectInfoCache();
            synchronized (objectInfoLock) {
                cachedObjectInfo = null; cachedObjectInfoServer = ""; cachedObjectInfoAt = 0L;
            }
        }
        if (parameterRetry != null) parameterHandler.removeCallbacks(parameterRetry);
        parameterRetry = null;
        final int request = ++parameterRequestGeneration;
        final String profileId = activeProfile.id;
        final String server = currentServer();
        final Set<String> classes;
        try { classes = ParameterMetadataCache.classes(activeProfile.promptObject()); }
        catch (Exception e) { if (userInitiated) showError("读取工作流参数失败", e); return; }
        parameterRefreshInFlight = true;
        parameterRequestContext = context;
        refreshParametersButton.setEnabled(false);
        java.util.function.BooleanSupplier wanted = () -> !isDestroyed() && screenVisible && request == parameterRequestGeneration;
        // Disk reads are short and local. They must not wait behind HTTP or recompile graphs.
        workflowPool.execute(() -> {
            if (!wanted.getAsBoolean()) return;
            ParameterMetadataCache.Snapshot cached = ParameterMetadataCache.load(this, server, classes);
            runOnUiThread(() -> {
                if (!wanted.getAsBoolean()) return;
                applyParameterMetadata(request, context, profileId, cached,
                    cached.fresh() && !userInitiated ? "✓ 已自动补全当前工作流参数选项和数值范围，已缓存供离线使用。" : "正在自动补全参数选项；已有参数可继续编辑。");
                parameterPool.execute(() -> {
                if (!wanted.getAsBoolean()) return;
                String failure = "";
                ParameterMetadataCache.Snapshot result;
                try { result = ParameterMetadataCache.refresh(this, server, classes, userInitiated, wanted); }
                catch (Exception error) {
                    result = ParameterMetadataCache.load(this, server, classes);
                    failure = "暂时无法读取电脑端节点定义，保留现有选项；稍后自动重试。";
                }
                final ParameterMetadataCache.Snapshot snapshot = result;
                final boolean needsRetry = !failure.isEmpty() || !snapshot.fresh();
                final String note = !failure.isEmpty() ? failure : snapshot.complete() && snapshot.fresh()
                        ? "✓ 已自动补全当前工作流参数选项和数值范围，已缓存供离线使用。"
                        : "已读取 " + snapshot.info.length() + "/" + snapshot.total + " 类节点定义；其余暂用本地识别，稍后自动重试。";
                runOnUiThread(() -> {
                    if (!wanted.getAsBoolean() || !context.equals(parameterContext())) return;
                    parameterRefreshInFlight = false;
                    refreshParametersButton.setEnabled(true);
                    applyParameterMetadata(request, context, profileId, snapshot, note);
                    if (userInitiated) toast(snapshot.complete() && snapshot.fresh() ? "参数选项已更新" : "部分定义未能读取，已保留现有选项");
                    // Recheck while this panel is visible: transient failures recover, and model
                    // lists added on the PC become visible without another manual detection.
                    parameterRetry = () -> { parameterRetry = null; if (context.equals(parameterContext())) refreshParameterMetadataAsync(false); };
                    parameterHandler.postDelayed(parameterRetry, needsRetry ? 30_000L : ParameterMetadataCache.FRESH_MS);
                });
                });
            });
        });
    }

    private void applyParameterMetadata(int request, String context, String profileId,
                                        ParameterMetadataCache.Snapshot snapshot, String note) {
        if (isDestroyed() || !screenVisible || request != parameterRequestGeneration || !context.equals(parameterContext())) return;
        boolean changed = !context.equals(parameterMetadataContext) || parameterObjectInfo == null
                || !parameterObjectInfo.toString().equals(snapshot.info.toString()) || !note.equals(parameterMetadataNote);
        parameterObjectInfo = snapshot.info;
        parameterMetadataProfileId = profileId;
        parameterMetadataContext = context;
        parameterMetadataComplete = snapshot.complete();
        parameterMetadataNote = note;
        if (changed) rebuildParameterControls();
    }

    private void rebuildOutputNodeControls() {
        if (outputSelectorList == null) return;
        outputSelectorList.removeAllViews();
        outputNodeBindings.clear();
        if (activeProfile == null) {
            outputSelectorList.addView(text("当前没有工作流", 13, false));
            return;
        }
        List<WorkflowUtils.OutputChoice> choices = activeProfile.outputChoices();
        if (choices.isEmpty()) {
            try {
                choices = WorkflowUtils.findOutputNodes(activeProfile.promptObject());
                if (!choices.isEmpty()) {
                    activeProfile.setOutputChoices(choices, false, false);
                    WorkflowStore.upsert(this, activeProfile);
                }
            } catch (Exception ignored) {}
        }
        if (choices.isEmpty()) {
            TextView empty = text("暂未检测到明确的输出节点。可以点“重新检测输出节点”读取 ComfyUI /object_info。", 13, false);
            empty.setTextColor(ThemeManager.muted(this));
            outputSelectorList.addView(empty);
        } else {
            Set<String> selected = activeProfile.selectedOutputNodeIds();
            if (selected.isEmpty()) {
                for (WorkflowUtils.OutputChoice c : choices) selected.add(c.id);
                activeProfile.setSelectedOutputNodeIds(selected);
                WorkflowStore.upsert(this, activeProfile);
            }
            for (WorkflowUtils.OutputChoice choice : choices) {
                OutputNodeBinding binding = new OutputNodeBinding(choice);
                outputNodeBindings.add(binding);
                LinearLayout box = miniCard();
                Switch sw = new Switch(this);
                sw.setText(choice.label());
                sw.setChecked(selected.contains(choice.id));
                binding.switchView = sw;
                box.addView(sw);
                String lowerOutputType = choice.classType == null ? "" : choice.classType.toLowerCase(java.util.Locale.ROOT);
                String outputNote = lowerOutputType.contains("preview")
                        ? "注意：PreviewImage 只保存到 ComfyUI/temp，不会写入电脑 output；请同时启用 SaveImage。"
                        : "关闭后，本次提交会从 API Prompt 中移除此输出节点。";
                TextView note = text(outputNote, 11, false);
                note.setTextColor(ThemeManager.muted(this));
                box.addView(note);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                lp.setMargins(0, 0, 0, dp(8));
                outputSelectorList.addView(box, lp);
                sw.setOnCheckedChangeListener((buttonView, isChecked) -> {
                    if (!isChecked && countEnabledOutputs() == 0) {
                        buttonView.setChecked(true);
                        toast("至少保留一个输出节点");
                        return;
                    }
                    saveOutputSelection();
                    refreshSubmitEnabled();
                });
            }
            TextView verified = text(activeProfile.outputNodesVerified ? "✓ 已根据当前 ComfyUI 节点定义确认输出点" : "当前为本地识别结果；连接成功后可进一步确认输出节点。", 11, false);
            verified.setTextColor(activeProfile.outputNodesVerified ? ThemeManager.success(this) : ThemeManager.warning(this));
            outputSelectorList.addView(verified);
        }
        if (!activeProfile.outputNodesVerified) refreshOutputMetadataAsync(false);
    }

    private int countEnabledOutputs() {
        int n = 0;
        for (OutputNodeBinding b : outputNodeBindings) if (b.switchView != null && b.switchView.isChecked()) n++;
        return n;
    }

    private void saveOutputSelection() {
        if (activeProfile == null || outputNodeBindings.isEmpty()) return;
        Set<String> selected = new LinkedHashSet<>();
        for (OutputNodeBinding b : outputNodeBindings) if (b.switchView != null && b.switchView.isChecked()) selected.add(b.choice.id);
        if (selected.isEmpty()||selected.equals(activeProfile.selectedOutputNodeIds())) return;
        activeProfile.setSelectedOutputNodeIds(selected);
        WorkflowStore.upsert(this, activeProfile);
    }

    private void refreshOutputMetadataAsync(boolean userInitiated) {
        if (activeProfile == null) { if (userInitiated) toast("请先选择工作流"); return; }
        if(!userInitiated&&!hasConfirmedConnection())return;
        final String profileId = activeProfile.id;
        final String variantAtStart = activeProfile.activeVariantId;
        if (!outputRefreshInFlight.add(profileId)) { if (userInitiated) toast("正在检测输出节点…"); return; }
        if (userInitiated) statusText.setText("状态：正在读取 ComfyUI 输出节点定义…");
        final String server = currentServer();
        pool.submit(() -> {
            try {
                WorkflowProfile profile = WorkflowStore.loadById(this, profileId);
                if (profile == null || !variantAtStart.equals(profile.activeVariantId)) return;
                JSONObject objectInfo = getObjectInfoCached(server);
                List<WorkflowUtils.OutputChoice> detectedTmp = WorkflowUtils.findOutputNodes(profile.promptObject(), objectInfo);
                if (detectedTmp.isEmpty()) detectedTmp = WorkflowUtils.findOutputNodes(profile.promptObject());
                if (profile.isCollection()) detectedTmp = WorkflowVariants.finalOutputs(
                        profile.promptObject(), profile.variants, variantAtStart, objectInfo);
                final List<WorkflowUtils.OutputChoice> detected = detectedTmp;
                WorkflowProfile newest = WorkflowStore.loadById(this, profileId);
                if (newest == null || !variantAtStart.equals(newest.activeVariantId)) return;
                newest.setOutputChoices(detected, true, true);
                WorkflowStore.upsert(this, newest);
                runOnUiThread(() -> {
                    if (activeProfile != null && profileId.equals(activeProfile.id)
                            && variantAtStart.equals(activeProfile.activeVariantId)) {
                        // Avoid reloading the entire library for one node-schema refresh.
                        activeProfile.setOutputChoices(detected, true, true);
                        rebuildOutputNodeControls();
                        refreshSubmitEnabled();
                    }
                    if (userInitiated) {
                        statusText.setText("状态：输出节点检测完成 · " + detected.size() + " 个");
                        toast("检测到 " + detected.size() + " 个输出节点");
                    }
                });
            } catch (Exception e) {
                if (userInitiated) runOnUiThread(() -> showError("输出节点检测失败", e));
            } finally {
                outputRefreshInFlight.remove(profileId);
            }
        });
    }

    private void commitCurrentParameterOverrides() {
        if (activeProfile == null || fieldBindings.isEmpty()) return;
        try {
            List<FieldOverride> values = snapshotFieldOverrides();
            for (FieldOverride item : values) {
                String key = WorkflowProfile.overrideKey(item.choice.nodeId, item.choice.inputName);
                activeProfile.overrides.put(key, item.value);
            }
            WorkflowStore.upsert(this, activeProfile);
            transientParameterValues.clear();
            for (FieldBinding b : fieldBindings) b.baselineValue = readFieldValue(b);
            updateSaveParameterButton();
            statusText.setText("状态：已保存当前工作流参数改动");
            toast("参数改动已保存");
        } catch (Exception e) {
            showError("参数无法保存", e);
        }
    }

    private void discardTransientParameterChanges() {
        transientParameterValues.clear();
        rebuildParameterControls();
    }

    private void runAfterParameterChangesHandled(Runnable action) {
        if (!hasUnsavedParameterChanges()) { action.run(); return; }
        new AlertDialog.Builder(this)
                .setTitle("参数有未保存改动")
                .setMessage("这些改动目前只会临时用于生成。离开当前工作流前要保存吗？")
                .setPositiveButton("保存并继续", (d, w) -> {
                    commitCurrentParameterOverrides();
                    if (!hasUnsavedParameterChanges()) action.run();
                })
                .setNeutralButton("放弃改动", (d, w) -> {
                    discardTransientParameterChanges();
                    action.run();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private Object readFieldValue(FieldBinding b) throws Exception {
        WorkflowUtils.FieldChoice f = b.choice;
        Object value;
        if(b.switchView==null&&b.spinnerView==null&&b.editView==null){
            Object shown=shownParameterValue(f);
            if(f.kind==WorkflowUtils.FieldChoice.INT)value=Long.parseLong(String.valueOf(shown).trim());
            else if(f.kind==WorkflowUtils.FieldChoice.FLOAT)value=Double.parseDouble(String.valueOf(shown).trim());
            else if(f.kind==WorkflowUtils.FieldChoice.BOOL)value=shown instanceof Boolean?shown:Boolean.parseBoolean(String.valueOf(shown));
            else if(f.kind==WorkflowUtils.FieldChoice.COMBO&&!f.options.isEmpty()){
                int index=f.options.indexOf(String.valueOf(shown));
                value=index<0?shown:f.rawComboValueAt(index);
            }else value=shown;
        } else if (f.kind == WorkflowUtils.FieldChoice.BOOL) {
            value = b.switchView != null && b.switchView.isChecked();
        } else if (f.kind == WorkflowUtils.FieldChoice.COMBO && b.spinnerView != null) {
            value = comboValue(b);
        } else {
            String raw = b.editView == null ? "" : b.editView.getText().toString().trim();
            if (f.kind == WorkflowUtils.FieldChoice.INT) {
                try { value = Long.parseLong(raw); }
                catch (Exception e) { throw new Exception(f.nodeLabel() + " · " + f.inputName + " 需要整数，当前为：" + raw); }
            } else if (f.kind == WorkflowUtils.FieldChoice.FLOAT) {
                try { value = Double.parseDouble(raw); }
                catch (Exception e) { throw new Exception(f.nodeLabel() + " · " + f.inputName + " 需要数字，当前为：" + raw); }
            } else if (f.kind == WorkflowUtils.FieldChoice.CONTROL && f.value instanceof Number) {
                try { value = f.value instanceof Integer || f.value instanceof Long ? Long.parseLong(raw) : Double.parseDouble(raw); }
                catch (Exception e) { throw new Exception(f.nodeLabel() + " · " + f.inputName + " 数值格式不正确：" + raw); }
            } else value = b.editView == null ? "" : b.editView.getText().toString();
        }

        if (value instanceof Number) {
            double n = ((Number) value).doubleValue();
            if(!Double.isFinite(n))throw new Exception(f.nodeLabel()+" · "+f.inputName+" 需要有限数值");
            boolean autoSeed = f.kind == WorkflowUtils.FieldChoice.INT && SeedPolicy.isSeed(f.inputName) && n == -1;
            if (f.kind == WorkflowUtils.FieldChoice.INT && SeedPolicy.isSeed(f.inputName) && n < -1)
                throw new Exception("种子只支持 -1（每次随机）或非负固定数值");
            if (!autoSeed && f.hasMin() && n < f.min) throw new Exception(f.nodeLabel() + " · " + f.inputName + " 不能小于 " + f.min);
            if (f.hasMax() && n > f.max) throw new Exception(f.nodeLabel() + " · " + f.inputName + " 不能大于 " + f.max);
        }
        if (f.kind == WorkflowUtils.FieldChoice.COMBO && !f.options.isEmpty() && !f.options.contains(String.valueOf(value))) {
            throw new Exception(f.nodeLabel() + " · " + f.inputName + " 不是当前 ComfyUI 支持的选项");
        }
        return value;
    }

    private Object comboValue(FieldBinding b) {
        int index = b.spinnerView.getSelectedItemPosition();
        return index == b.unavailableComboIndex ? b.unavailableComboValue : b.choice.rawComboValueAt(index);
    }

    private Object readFieldValueLenient(FieldBinding b) {
        try { return readFieldValue(b); }
        catch (Exception ignored) {
            if (b.editView == null && b.spinnerView == null && b.switchView == null) return shownParameterValue(b.choice);
            if (b.editView != null) return b.editView.getText().toString();
            if (b.spinnerView != null && b.spinnerView.getSelectedItem() != null)
                return comboValue(b);
            return b.switchView != null && b.switchView.isChecked();
        }
    }

    private static boolean valuesEquivalent(Object a, Object b) {
        if (a == b) return true;
        if (a == null || b == null || a == JSONObject.NULL || b == JSONObject.NULL) return false;
        if (a instanceof Number && b instanceof Number) {
            try{return new java.math.BigDecimal(a.toString()).compareTo(new java.math.BigDecimal(b.toString()))==0;}
            catch(NumberFormatException invalid){return false;}
        }
        return String.valueOf(a).equals(String.valueOf(b));
    }

    private List<FieldOverride> snapshotFieldOverrides() throws Exception {
        List<FieldOverride> out = new ArrayList<>();
        for (FieldBinding b : fieldBindings) out.add(new FieldOverride(b.choice, readFieldValue(b)));
        return out;
    }

    private void launchDirector(String profileId) {
        getSharedPreferences("h3_director_drafts_v1", MODE_PRIVATE).edit().putString("last_workflow", profileId).apply();
        startActivity(new Intent(this, H3DirectorActivity.class)
                .putExtra("workflow_id", profileId).putExtra("server", currentServer()));
    }

    private void showDirectorMenu() {
        java.util.ArrayList<String> labels = new java.util.ArrayList<>();
        java.util.ArrayList<String> targets = new java.util.ArrayList<>();
        try {
            if (activeProfile != null && H3DirectorPlan.hasDirector(activeProfile.promptObject())) {
                labels.add("编辑当前导演台项目"); targets.add(activeProfile.id);
            }
        } catch (Exception ignored) {}
        String recent = getSharedPreferences("h3_director_drafts_v1", MODE_PRIVATE).getString("last_workflow", "");
        if (!recent.isEmpty() && !targets.contains(recent)) {
            labels.add("继续上次导演台项目"); targets.add(recent);
        }
        labels.add("新建两段练习（约10秒）"); targets.add("asset:h3-director-phone-10s.json");
        labels.add("新建六段项目（约一分钟）"); targets.add("asset:h3-director-phone-60s.json");
        new AlertDialog.Builder(this).setTitle("H3 手机导演台")
                .setItems(labels.toArray(new String[0]), (dialog, which) -> {
                    String target = targets.get(which);
                    try {
                        if (target.startsWith("asset:")) {
                            String name = target.substring(6);
                            byte[] bytes;
                            try (java.io.InputStream input = getAssets().open(name);
                                 java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
                                byte[] buffer = new byte[8192]; int count;
                                while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                                bytes = output.toByteArray();
                            }
                            WorkflowProfile created = WorkflowProfile.create(name.contains("60s") ? "H3导演台·一分钟项目" : "H3导演台·两段练习",
                                    new JSONObject(new String(bytes, java.nio.charset.StandardCharsets.UTF_8)), null);
                            WorkflowStore.upsert(this, created); launchDirector(created.id);
                        } else launchDirector(target);
                    } catch (Exception error) { showError("打开导演台", error); }
                }).setNegativeButton("取消", null).show();
    }

    private void submitGeneration() {
        try {
            if (activeProfile != null && H3DirectorPlan.hasDirector(activeProfile.promptObject())) {
                launchDirector(activeProfile.id); return;
            }
        } catch (Exception error) { showError("打开导演台", error); return; }
        if (variantSwitching) { toast("正在切换合集功能，请稍候"); return; }
        if (activeProfile == null) { toast("请先导入或选择工作流"); return; }
        saveAddress();
        saveOutputSelection();
        captureSessionInputs();

        final WorkflowProfile profile;
        final List<ImageJob> imageJobs = snapshotImageJobs();
        final List<FieldOverride> overrides;
        try { profile = activeProfile.submissionSnapshot(); overrides = snapshotFieldOverrides(); }
        catch (Exception e) { showError("参数不合法", e); return; }

        for (ImageJob j : imageJobs) {
            if (!j.replace) continue;
            if (j.uri == null) {
                showError("缺少输入文件", new Exception("输入" + (j.choice.videoInput ? "视频 " : "图 ") + (j.index + 1)
                        + " 已开启“替换此输入”，请先选择文件；如果想保留工作流原输入，请关闭该开关。"));
                return;
            }
            if (j.uploading || j.remoteFilename == null || j.remoteFilename.isEmpty()) {
                toast(j.uploadError == null || j.uploadError.isEmpty() ? "输入文件还在上传，请完成上传后再执行"
                        : "输入文件上传失败：" + j.uploadError);
                return;
            }
        }

        final String server = currentServer();
        pool.submit(() -> {
            try {
                JSONObject prompt = profile.submissionPrompt(server);
                applyFieldOverrides(prompt, overrides);
                List<WorkflowUtils.OutputChoice> availableOutputs = profile.outputChoices();
                Set<String> selectedOutputs = profile.selectedOutputNodeIds();
                if (!availableOutputs.isEmpty()) {
                    if (selectedOutputs.isEmpty()) throw new Exception("至少选择一个输出节点");
                    prompt = WorkflowUtils.keepSelectedOutputNodes(prompt, availableOutputs, selectedOutputs);
                }
                for (ImageJob b : imageJobs) {
                    if (!b.replace) continue;
                    WorkflowUtils.setInputValue(prompt, b.choice.id, b.choice.inputName, b.remoteFilename);
                }

                final String previewUri = firstInputUri(imageJobs);
                final boolean textMode = TextOutputs.expectsText(prompt);
                final JobRecord record = JobRecord.create(profile.id, profile.name, buildInputSummary(imageJobs),
                        previewUri, server, prompt.toString());
                record.selectedOutputNodeIdsJson = new JSONArray(selectedOutputs).toString();
                record.outputSelectionSummary = WorkflowUtils.outputSummary(availableOutputs, selectedOutputs);
                JobStore.add(this, record);
                GenerationManager.notifySubmitted(this, record.localId);
                GenerationManager.enqueueSubmission(this, record.localId);

                // V2.1: keep the chosen input image visible and persisted for this workflow.
                runOnUiThread(() -> {
                    statusText.setText(textMode ? "状态：已加入提示词生成队列，输入内容已保留"
                            : "状态：已加入提交队列 · 当前图片/视频输入已保留，可再次处理或更换文件");
                    refreshQueueButton();
                    refreshSubmitEnabled();
                    toast("已加入队列");
                });
            } catch (Exception e) {
                runOnUiThread(() -> showError("准备任务失败", e));
            }
        });
    }

    private void confirmBatchGeneration(ImageBinding target, List<Uri> uris) {
        if (target == null || uris == null || uris.isEmpty()) return;
        if (activeProfile == null) { toast("请先选择工作流"); return; }
        new AlertDialog.Builder(this)
                .setTitle("批量处理 " + uris.size() + (target.choice.videoInput ? " 段视频？" : " 张图片？"))
                .setMessage("这些" + (target.choice.videoInput ? "视频" : "图片") + "将替换“输入"
                        + (target.choice.videoInput ? "视频 " : "图 ") + (target.index + 1)
                        + "”，并逐个上传到 ComfyUI、逐个加入队列；不会复用图片蒙版。其他输入文件沿用当前设置。")
                .setNegativeButton("取消", null)
                .setPositiveButton("按顺序加入队列", (d, w) -> startBatchGeneration(target, new ArrayList<>(uris)))
                .show();
    }

    private void startBatchGeneration(ImageBinding target, List<Uri> uris) {
        if (activeProfile == null || target == null || uris == null || uris.isEmpty()) return;
        target.replaceSwitch.setChecked(true);
        clearMaskForBinding(target, false);
        saveAddress();
        saveOutputSelection();
        captureSessionInputs();

        final WorkflowProfile profile;
        try { profile = activeProfile.submissionSnapshot(); }
        catch (Exception e) { showError("准备任务失败", e); return; }
        final String profileId = profile.id;
        final String targetKey = inputKey(target.choice);
        final int targetIndex = target.index;
        final List<ImageJob> baseJobs = snapshotImageJobs();
        final List<FieldOverride> overrides;
        try { overrides = snapshotFieldOverrides(); }
        catch (Exception e) { showError("参数不合法", e); return; }
        final List<WorkflowUtils.OutputChoice> availableOutputs = new ArrayList<>(profile.outputChoices());
        final Set<String> selectedOutputs = new LinkedHashSet<>(profile.selectedOutputNodeIds());
        final String server = currentServer();

        for (ImageJob j : baseJobs) {
            if (!j.replace || j.index == targetIndex) continue;
            if (j.uri == null || j.uploading || j.remoteFilename == null || j.remoteFilename.isEmpty()) {
                showError("批量处理前还有输入未就绪", new Exception("输入文件 " + (j.index + 1)
                        + " 尚未上传完成，请先完成其他启用的输入上传。"));
                return;
            }
        }
        if (!availableOutputs.isEmpty() && selectedOutputs.isEmpty()) {
            toast("至少选择一个输出节点");
            return;
        }

        statusText.setText("状态：准备批量处理 " + uris.size() + (target.choice.videoInput ? " 段视频…" : " 张图片…"));
        toast("已开始按顺序上传并提交 " + uris.size() + " 个文件");

        batchPool.submit(() -> {
            int ok = 0;
            int failed = 0;
            Uri lastOkUri = null;
            String lastOkRemote = "";
            ComfyApiClient api = new ComfyApiClient(server);
            for (int i = 0; i < uris.size(); i++) {
                Uri uri = uris.get(i);
                int displayIndex = i + 1;
                runOnUiThread(() -> statusText.setText("状态：批量 " + displayIndex + "/" + uris.size() + " · 正在上传 " + getDisplayName(uri)));
                try {
                    ComfyApiClient.UploadResult uploaded = target.choice.videoInput
                            ? api.uploadVideo(this, uri) : api.uploadImage(this, uri);
                    List<ImageJob> jobs = new ArrayList<>();
                    for (ImageJob base : baseJobs) {
                        if (base.index == targetIndex) {
                            jobs.add(new ImageJob(base.index, base.choice, uri, true, uploaded.workflowFilename(), false, ""));
                        } else {
                            jobs.add(new ImageJob(base.index, base.choice, base.uri, base.replace,
                                    base.remoteFilename, false, base.uploadError));
                        }
                    }

                    JSONObject prompt = profile.submissionPrompt(server);
                    applyFieldOverrides(prompt, overrides);
                    if (!availableOutputs.isEmpty()) {
                        prompt = WorkflowUtils.keepSelectedOutputNodes(prompt, availableOutputs, selectedOutputs);
                    }
                    for (ImageJob job : jobs) {
                        if (!job.replace) continue;
                        WorkflowUtils.setInputValue(prompt, job.choice.id, job.choice.inputName, job.remoteFilename);
                    }

                    JobRecord record = JobRecord.create(profile.id, profile.name, buildInputSummary(jobs),
                            firstInputUri(jobs), server, prompt.toString());
                    record.selectedOutputNodeIdsJson = new JSONArray(selectedOutputs).toString();
                    record.outputSelectionSummary = WorkflowUtils.outputSummary(availableOutputs, selectedOutputs);
                    JobStore.add(this, record);
                    GenerationManager.notifySubmitted(this, record.localId);
                    GenerationManager.enqueueSubmission(this, record.localId);
                    ok++;
                    lastOkUri = uri;
                    lastOkRemote = uploaded.workflowFilename();
                    int currentOk = ok;
                    runOnUiThread(() -> {
                        refreshQueueButton();
                        statusText.setText("状态：批量 " + displayIndex + "/" + uris.size() + " 已加入队列 · 已成功 " + currentOk + " 个");
                    });
                } catch (Exception e) {
                    failed++;
                    int currentFailed = failed;
                    runOnUiThread(() -> statusText.setText("状态：批量 " + displayIndex + "/" + uris.size() + " 上传/入队失败 · 已失败 " + currentFailed + " 张"));
                }
            }

            if (lastOkUri != null) {
                WorkflowProfile latest = WorkflowStore.loadById(this, profileId);
                if (latest != null) {
                    latest.setSavedInputUri(targetKey, lastOkUri.toString());
                    latest.setSavedReplaceEnabled(targetKey, true);
                    WorkflowStore.upsert(this, latest);
                }
            }
            final int finalOk = ok;
            final int finalFailed = failed;
            final Uri finalLastUri = lastOkUri;
            final String finalLastRemote = lastOkRemote;
            runOnUiThread(() -> {
                if (finalLastUri != null && activeProfile != null && profileId.equals(activeProfile.id)
                        && targetIndex >= 0 && targetIndex < imageBindings.size()) {
                    ImageBinding current = imageBindings.get(targetIndex);
                    current.uri = finalLastUri;
                    current.remoteFilename = finalLastRemote;
                    current.uploading = false;
                    current.uploadError = "";
                    current.replaceSwitch.setChecked(true);
                    current.selectButton.setText("文件：" + getDisplayName(finalLastUri));
                    current.uploadState.setText("✓ 批量最后一张已上传，可继续单张生成");
                    current.uploadState.setTextColor(ThemeManager.success(this));
                    sessionInputUris.computeIfAbsent(profileId, x -> new HashMap<>()).put(targetKey, finalLastUri);
                    loadPreviewOnly(current, finalLastUri);
                    activeProfile = WorkflowStore.loadById(this, profileId);
                }
                refreshQueueButton();
                refreshSubmitEnabled();
                statusText.setText("状态：批量处理完成 · 成功 " + finalOk + " 个" + (finalFailed > 0 ? " · 失败 " + finalFailed + " 个" : ""));
                toast("批量完成：成功 " + finalOk + " 个文件" + (finalFailed > 0 ? "，失败 " + finalFailed + " 个" : ""));
            });
        });
    }

    private List<ImageJob> snapshotImageJobs() {
        List<ImageJob> out = new ArrayList<>();
        for (ImageBinding b : imageBindings) {
            out.add(new ImageJob(b.index, b.choice, b.uri,
                    b.replaceSwitch != null && b.replaceSwitch.isChecked(),
                    b.remoteFilename, b.uploading, b.uploadError));
        }
        return out;
    }

    private String firstInputUri(List<ImageJob> jobs) {
        for (ImageJob j : jobs) if (j.replace && j.uri != null) return j.uri.toString();
        return "";
    }

    private String buildInputSummary(List<ImageJob> jobs) {
        List<String> names = new ArrayList<>();
        for (ImageJob j : jobs) if (j.replace && j.uri != null) names.add(getDisplayName(j.uri));
        if (names.isEmpty()) return "使用工作流原输入";
        return String.join("、", names);
    }

    private void applyFieldOverrides(JSONObject prompt, List<FieldOverride> overrides) throws Exception {
        for (FieldOverride b : overrides) {
            JSONObject node = prompt.optJSONObject(b.choice.nodeId);
            if (node == null) continue;
            JSONObject inputs = node.optJSONObject("inputs");
            if (inputs == null || !inputs.has(b.choice.inputName)) continue;
            inputs.put(b.choice.inputName, b.value);
        }
    }

    private void syncLatestCompletedOutput() {
        if (!screenVisible || latestSyncInFlight || pool.isShutdown()) return;
        latestSyncInFlight = true;
        pool.submit(() -> {
            JobRecord latest = null;
            try { latest = JobStore.latestCompleted(getApplicationContext()); }
            catch (Exception e) { android.util.Log.w("MainActivity", "无法读取最新任务", e); }
            final JobRecord completed = latest;
            runOnUiThread(() -> {
                latestSyncInFlight = false;
                if (!screenVisible || isDestroyed() || completed == null) return;
                if (!safe(completed.promptId).equals(lastPreviewedPromptId)) loadJobOutputs(completed);
            });
        });
    }

    private void loadJobOutputs(JobRecord job) {
        if (job == null || !screenVisible || isDestroyed() || pool.isShutdown()) return;
        final String outputKey = safe(job.promptId);
        if (outputKey.equals(loadingOutputKey)) return;
        loadingOutputKey = outputKey;
        final int generation = ++outputLoadGeneration;
        if (job.expectsTextOutput && !job.hasTextOutput() && job.outputRefs().isEmpty()) {
            loadingOutputKey = ""; lastPreviewedPromptId = outputKey; currentOutputJob = job;
            currentOutputRefs.clear(); outputBindings.clear(); outputList.removeAllViews();
            outputList.addView(text("工作流已执行完成，但文本节点未返回内容；可在队列查看任务详情。", 13, false));
            saveAllButton.setEnabled(false); return;
        }
        if (job.hasTextOutput() && job.textOutputsJson.equals("[]")) {
            pool.execute(() -> {
                try {
                    JobRecord loaded = JobStore.loadTextResults(getApplicationContext(), job.localId);
                    runOnUiThread(() -> {
                        if (!screenVisible || isDestroyed() || generation != outputLoadGeneration) return;
                        loadingOutputKey = ""; if (loaded != null) loadJobOutputs(loaded);
                    });
                } catch (Exception error) {
                    runOnUiThread(() -> {
                        if (!screenVisible || isDestroyed() || generation != outputLoadGeneration) return;
                        loadingOutputKey = ""; statusText.setText("状态：文本结果读取失败");
                    });
                }
            });
            return;
        }
        if (job.hasTextOutput() && job.outputRefs().isEmpty()) {
            loadingOutputKey = ""; lastPreviewedPromptId = outputKey;
            currentOutputJob = job; currentOutputRefs.clear(); outputBindings.clear();
            outputList.removeAllViews(); outputList.addView(TextResultView.create(this, job));
            saveAllButton.setText("复制全部提示词"); saveAllButton.setEnabled(true);
            return;
        }
        final String serverForJob = job.server == null || job.server.isEmpty() ? currentServer() : job.server;
        pool.submit(() -> {
            try {
                ComfyApiClient api = new ComfyApiClient(serverForJob);
                List<ImageRef> refs = new ArrayList<>(job.outputRefs());
                boolean legacyOrder = refs.isEmpty() || lacksV23OutputOrder(refs);
                if (legacyOrder && job.promptId != null && !job.promptId.isEmpty()) {
                    List<ImageRef> remote = new ArrayList<>();
                    try {
                        JSONObject history = api.getHistoryStatusForPrompt(job.promptId);
                        remote = api.parseAllImagesForPrompt(history, job.promptId);
                    } catch (Exception ignored) {}
                    if (remote.isEmpty()) {
                        try {
                            // Gallery metadata streaming avoids rebuilding 300 large prompt graphs.
                            for (ImageRef candidate : api.getGalleryHistoryRefs(300, 10000)) {
                                if (job.promptId.equals(candidate.promptId)) remote.add(candidate);
                            }
                        } catch (Exception ignored) {}
                    }
                    refs = mergeOutputRefs(refs, remote);
                }
                if (refs.isEmpty()) {
                    runOnUiThread(() -> {
                        if (!screenVisible || isDestroyed() || generation != outputLoadGeneration) return;
                        loadingOutputKey = "";
                        lastPreviewedPromptId = outputKey;
                        currentOutputRefs.clear();
                        currentOutputJob = null;
                        outputList.removeAllViews();
                        outputList.addView(text("任务已完成，但没有可读取的图片或视频记录。", 13, false));
                        saveAllButton.setEnabled(false);
                        saveAllButton.setText("全部保存当前输出");
                    });
                    return;
                }

                ImageRef finalRef = ImageRef.chooseFinalSaved(refs);
                if (finalRef == null) return;
                Bitmap bmp = null; // Shared thumbnail cache loads only after the visible tile exists.
                OutputBinding finalOutput = new OutputBinding(finalRef, serverForJob, bmp);
                List<ImageRef> fullRefs = new ArrayList<>(refs);
                runOnUiThread(() -> {
                    if (!screenVisible || isDestroyed() || generation != outputLoadGeneration) return;
                    loadingOutputKey = "";
                    lastPreviewedPromptId = safe(job.promptId);
                    renderFinalOutput(job, fullRefs, finalOutput);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (!screenVisible || isDestroyed() || generation != outputLoadGeneration) return;
                    loadingOutputKey = "";
                    statusText.setText("状态：最终输出加载失败 · " + safe(e.getMessage()));
                });
            }
        });
    }

    private boolean lacksV23OutputOrder(List<ImageRef> refs) {
        if (refs == null || refs.isEmpty()) return true;
        for (ImageRef ref : refs) if (ref != null && (ref.generatedAt > 0 || ref.outputOrder > 0)) return false;
        return true;
    }

    private List<ImageRef> mergeOutputRefs(List<ImageRef> local, List<ImageRef> remote) {
        java.util.LinkedHashMap<String, ImageRef> map = new java.util.LinkedHashMap<>();
        if (local != null) for (ImageRef ref : local) if (ref != null && !ref.filename.isEmpty()) map.put(ref.key(), ref);
        if (remote != null) for (ImageRef ref : remote) {
            if (ref == null || ref.filename.isEmpty()) continue;
            ImageRef old = map.get(ref.key());
            if (old == null || (old.generatedAt <= 0 && old.outputOrder <= 0)) map.put(ref.key(), ref);
        }
        return new ArrayList<>(map.values());
    }

    private void renderFinalOutput(JobRecord job, List<ImageRef> fullRefs, OutputBinding finalOutput) {
        outputBindings.clear();
        outputBindings.add(finalOutput);
        currentOutputRefs.clear();
        currentOutputRefs.addAll(fullRefs);
        currentOutputJob = job;
        outputList.removeAllViews();

        LinearLayout box = miniCard();
        String title = (finalOutput.ref.isTemporary() ? "临时预览（不在电脑 output） · " : "最终输出 · ")
                + finalOutput.ref.filename;
        if (fullRefs.size() > 1) title += " · 共 " + fullRefs.size() + " 个文件";
        box.addView(text(title, 12, true));
        FrameLayout imageFrame = new FrameLayout(this);
        ImageView image = previewImage();
        image.setImageBitmap(finalOutput.bitmap);
        GalleryThumbnailLoader.load(this, finalOutput.server, finalOutput.ref, image, 650,
                () -> screenVisible && !isFinishing() && !isDestroyed() && currentOutputJob == job);
        if (finalOutput.bitmap == null) {
            image.setBackgroundColor(ThemeManager.imagePlaceholder(this));
        }
        imageFrame.addView(image, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(235)));
        if (finalOutput.ref.isVideo()) {
            Button play = button("▶ 播放视频");
            FrameLayout.LayoutParams playLp = new FrameLayout.LayoutParams(dp(128), dp(50));
            playLp.gravity = Gravity.CENTER;
            imageFrame.addView(play, playLp);
            play.setOnClickListener(v -> VideoPlayerActivity.open(this, finalOutput.server, finalOutput.ref));
            image.setOnClickListener(v -> VideoPlayerActivity.open(this, finalOutput.server, finalOutput.ref));
        }
        if (fullRefs.size() > 1) {
            Button folder = button("📁 " + fullRefs.size());
            FrameLayout.LayoutParams folderLp = new FrameLayout.LayoutParams(dp(92), dp(46));
            folderLp.gravity = Gravity.END | Gravity.BOTTOM;
            folderLp.setMargins(0, 0, dp(8), dp(8));
            imageFrame.addView(folder, folderLp);
            folder.setOnClickListener(v -> openTaskOutputs(job));
        }
        box.addView(imageFrame, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(235)));

        box.addView(text("服务器文件位置：" + finalOutput.ref.serverRelativePath(), 11, false));
        if (finalOutput.ref.isTemporary()) {
            box.addView(text("本次仅找到 temp 临时预览：该文件不会出现在电脑 ComfyUI/output，"
                    + "请在高级设置中检查是否启用了 SaveImage、SaveVideo 等保存节点。", 12, false));
        }

        Button save = button(finalOutput.ref.isVideo() ? "下载原始视频" : "保存这张");
        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        saveLp.setMargins(0, dp(6), 0, 0);
        box.addView(save, saveLp);
        save.setOnClickListener(v -> saveOneOutput(finalOutput));
        outputList.addView(box, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        saveAllButton.setEnabled(!fullRefs.isEmpty());
        saveAllButton.setText(fullRefs.size() > 1 ? "全部保存当前输出 (" + fullRefs.size() + ")" : "全部保存当前输出");
    }

    private void openTaskOutputs(JobRecord job) {
        if (job == null) return;
        Intent i = new Intent(this, TaskOutputActivity.class);
        i.putExtra(TaskOutputActivity.EXTRA_LOCAL_ID, safe(job.localId));
        i.putExtra(TaskOutputActivity.EXTRA_PROMPT_ID, safe(job.promptId));
        i.putExtra(TaskOutputActivity.EXTRA_SERVER, safe(job.server));
        i.putExtra(TaskOutputActivity.EXTRA_TITLE, job.workflowName == null ? "任务全部图片" : job.workflowName);
        startActivity(i);
    }

    private void saveOneOutput(OutputBinding o) {
        pool.submit(() -> {
            try {
                new ComfyApiClient(o.server).saveMedia(this, o.ref);
                runOnUiThread(() -> toast(o.ref.isVideo() ? "已保存到 Movies/ComfyRemote" : "已保存到 Pictures/ComfyRemote"));
            } catch (Exception e) { runOnUiThread(() -> showError("保存失败", e)); }
        });
    }

    private void saveAllOutputs() {
        if (currentOutputJob != null && currentOutputJob.hasTextOutput() && currentOutputRefs.isEmpty()) {
            TextResultView.copy(this, TextOutputs.combined(currentOutputJob.textOutputsJson)); return;
        }
        if (currentOutputRefs.isEmpty()) { toast("当前没有输出文件"); return; }
        final List<ImageRef> refs = new ArrayList<>(currentOutputRefs);
        final String serverForJob = currentOutputJob != null && currentOutputJob.server != null && !currentOutputJob.server.isEmpty()
                ? currentOutputJob.server : currentServer();
        saveAllButton.setEnabled(false);
        statusText.setText("状态：正在保存当前任务全部 " + refs.size() + " 个文件…");
        pool.submit(() -> {
            ComfyApiClient api = new ComfyApiClient(serverForJob);
            int ok = 0;
            for (int i = 0; i < refs.size(); i++) {
                ImageRef ref = refs.get(i);
                try {
                    api.saveMedia(this, ref);
                    ok++;
                } catch (Exception ignored) {}
                int done = i + 1;
                int good = ok;
                runOnUiThread(() -> statusText.setText("状态：全部保存中 " + done + " / " + refs.size() + " · 成功 " + good));
            }
            int finalOk = ok;
            runOnUiThread(() -> {
                saveAllButton.setEnabled(true);
                statusText.setText("状态：全部保存完成 · " + finalOk + " / " + refs.size());
                toast("已保存 " + finalOk + " 个文件到 ComfyRemote 相册/视频目录");
            });
        });
    }

    private void refreshQueueButton() {
        if (queueButton == null || queueCountInFlight || pool.isShutdown()) return;
        queueCountInFlight = true;
        pool.submit(() -> {
            int count = 0;
            try { for (JobRecord job : JobStore.list(getApplicationContext())) if (!job.isTerminal()) count++; }
            catch (Exception error) { android.util.Log.w("MainActivity", "无法读取任务计数", error); }
            final int active = count;
            runOnUiThread(() -> {
                queueCountInFlight = false;
                if (screenVisible && !isDestroyed()) queueButton.setText(active == 0 ? "队列" : "队列 (" + active + ")");
            });
        });
    }

    private JSONObject getObjectInfoCached(String server) throws Exception {
        return WorkflowUiConverter.getObjectInfoCached(server);
    }

    private boolean hasConfirmedConnection(){
        return !connectedServer.isEmpty()&&connectedServer.equals(ComfyApiClient.normalizeBase(currentServer()));
    }

    private void testConnection() {
        saveAddress();
        final String server=currentServer();final int request=++connectionRequestGeneration;
        connectionState.setText("● 正在检测…");
        connectionState.setTextColor(ThemeManager.warning(this));
        pool.submit(() -> {
            try {
                new ComfyApiClient(server).testConnection();
                runOnUiThread(() -> {
                    if(isDestroyed()||request!=connectionRequestGeneration||!server.equals(currentServer()))return;
                    connectedServer=ComfyApiClient.normalizeBase(server);
                    connectionState.setText("● 已连接  " + ComfyApiClient.normalizeBase(server));
                    connectionState.setTextColor(ThemeManager.success(this));
                    refreshOutputMetadataAsync(false);
                    if(advancedExpanded)refreshParameterMetadataAsync(false);
                    toast("ComfyUI 连接成功");
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if(isDestroyed()||request!=connectionRequestGeneration||!server.equals(currentServer()))return;
                    connectedServer="";
                    connectionState.setText("● 连接失败");
                    connectionState.setTextColor(ThemeManager.error(this));
                    showError("连接失败", e);
                });
            }
        });
    }

    private void showAppearanceMenu() {
        String[] items = new String[]{
                "外观模式（跟随系统 / 浅色 / 深色）",
                "选择主界面背景图片",
                "清除主界面背景",
                "选择启动页图片",
                "清除启动页图片",
                "App 图标样式"
        };
        new AlertDialog.Builder(this)
                .setTitle("外观与个性化")
                .setItems(items, (dialog, which) -> {
                    if (which == 0) showThemeModeDialog();
                    else if (which == 1) chooseCustomizationImage(REQ_BACKGROUND);
                    else if (which == 2) {
                        CustomizationStore.setBackgroundUri(this, "");
                        toast("已恢复默认背景");
                        recreate();
                    } else if (which == 3) chooseCustomizationImage(REQ_SPLASH);
                    else if (which == 4) {
                        CustomizationStore.setSplashUri(this, "");
                        toast("已恢复默认启动页");
                    } else showIconMenu();
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void showThemeModeDialog() {
        String current = ThemeManager.getMode(this);
        int checked = ThemeManager.MODE_LIGHT.equals(current) ? 1 : ThemeManager.MODE_DARK.equals(current) ? 2 : 0;
        String[] items = new String[]{"跟随系统", "浅色模式", "深色模式"};
        new AlertDialog.Builder(this)
                .setTitle("外观模式")
                .setSingleChoiceItems(items, checked, (dialog, which) -> {
                    String mode = which == 1 ? ThemeManager.MODE_LIGHT : which == 2 ? ThemeManager.MODE_DARK : ThemeManager.MODE_SYSTEM;
                    ThemeManager.setMode(this, mode);
                    dialog.dismiss();
                    recreate();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void chooseCustomizationImage(int requestCode) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        i.setType("image/*");
        startActivityForResult(i, requestCode);
    }

    private void showIconMenu() {
        String current = IconSwitcher.getChoice(this);
        String[] values = new String[]{IconSwitcher.DEFAULT, IconSwitcher.MINIMAL, IconSwitcher.BLUE};
        String[] labels = new String[]{"霓虹节点沙发（默认）", "极简节点", "蓝色节点"};
        int checked = 0;
        for (int i = 0; i < values.length; i++) if (values[i].equals(current)) checked = i;
        new AlertDialog.Builder(this)
                .setTitle("App 图标样式")
                .setMessage("Android 不允许已安装 App 把任意相册图片直接变成桌面 Launcher 图标，因此 App 继续提供 3 个预置图标即时切换。主界面背景和启动页仍可使用任意图片。")
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    IconSwitcher.apply(this, values[which]);
                    dialog.dismiss();
                    toast("图标已切换；部分桌面可能需要几秒刷新");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private String safe(String s) { return s == null ? "" : s; }

    private void saveAddress() {
        prefs.edit().putString("server", addressEdit.getText().toString().trim()).apply();
    }

    private String currentServer() {
        String s = addressEdit == null ? prefs.getString("server", "8188") : addressEdit.getText().toString().trim();
        return s == null || s.isEmpty() ? "8188" : s;
    }

    private void setStatus(String text) { runOnUiThread(() -> statusText.setText("状态：" + text)); }
    private String shortId(String id) { return id == null || id.length() <= 8 ? id : id.substring(0, 8); }

    private String readText(Uri uri, int maxBytes) throws Exception {
        try (InputStream in = getContentResolver().openInputStream(uri); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            if (in == null) throw new Exception("无法打开文件");
            byte[] buf = new byte[32 * 1024];
            int n, total = 0;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) throw new Exception("工作流文件过大");
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private String getDisplayName(Uri uri) {
        if (uri == null) return "";
        try (android.database.Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) {}
        return uri.getLastPathSegment() == null ? "图片" : uri.getLastPathSegment();
    }

    private Bitmap decodeScaled(Uri uri, int maxW, int maxH) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream in = getContentResolver().openInputStream(uri)) { BitmapFactory.decodeStream(in, null, bounds); }
        int sample = 1;
        while (bounds.outWidth / sample > maxW * 2 || bounds.outHeight / sample > maxH * 2) sample *= 2;
        BitmapFactory.Options opts = new BitmapFactory.Options(); opts.inSampleSize = sample;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            Bitmap b = BitmapFactory.decodeStream(in, null, opts);
            if (b == null) throw new Exception("无法解码图片");
            return b;
        }
    }

    public static Bitmap decodeScaled(byte[] bytes, int maxW, int maxH) {
        if (bytes == null || bytes.length == 0) return null;
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        int sample = 1;
        while (bounds.outWidth / sample > maxW * 2 || bounds.outHeight / sample > maxH * 2) sample *= 2;
        BitmapFactory.Options opts = new BitmapFactory.Options(); opts.inSampleSize = sample;
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
    }

    private void showError(String title, Exception e) {
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(e.getMessage() == null ? e.toString() : e.getMessage())
                .setPositiveButton("知道了", null)
                .show();
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    private LinearLayout cardWithTopMargin(LinearLayout root) {
        LinearLayout c = card();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(14), 0, 0);
        root.addView(c, lp);
        return c;
    }

    private LinearLayout card() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(14), dp(14), dp(14), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(ThemeManager.card(this));
        bg.setCornerRadius(dp(16));
        l.setBackground(bg);
        return l;
    }

    private LinearLayout miniCard() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(10), dp(10), dp(10), dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(ThemeManager.miniCard(this));
        bg.setCornerRadius(dp(12));
        l.setBackground(bg);
        return l;
    }

    private TextView sectionTitle(String s) {
        TextView t = text(s, 16, true);
        t.setPadding(0, 0, 0, dp(10));
        return t;
    }

    private TextView text(String s, int sp, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(ThemeManager.text(this));
        if (bold) t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        return t;
    }

    private Button button(String s) {
        Button b = new Button(this);
        b.setText(s);
        b.setTextSize(14);
        b.setAllCaps(false);
        return b;
    }

    private ImageView previewImage() {
        ImageView i = new ImageView(this);
        i.setScaleType(ImageView.ScaleType.FIT_CENTER);
        i.setBackgroundColor(ThemeManager.imagePlaceholder(this));
        i.setPadding(dp(4), dp(4), dp(4), dp(4));
        return i;
    }

    private LinearLayout.LayoutParams weightedButton() { return new LinearLayout.LayoutParams(0, dp(50), 1f); }
    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private static final class ImageJob {
        final int index;
        final WorkflowUtils.NodeChoice choice;
        final Uri uri;
        final boolean replace;
        final String remoteFilename;
        final boolean uploading;
        final String uploadError;
        ImageJob(int index, WorkflowUtils.NodeChoice choice, Uri uri, boolean replace,
                 String remoteFilename, boolean uploading, String uploadError) {
            this.index = index; this.choice = choice; this.uri = uri; this.replace = replace;
            this.remoteFilename = remoteFilename == null ? "" : remoteFilename;
            this.uploading = uploading;
            this.uploadError = uploadError == null ? "" : uploadError;
        }
    }

    private static final class FieldOverride {
        final WorkflowUtils.FieldChoice choice;
        final Object value;
        FieldOverride(WorkflowUtils.FieldChoice choice, Object value) { this.choice = choice; this.value = value; }
    }

    private static final class ImageBinding {
        final int index;
        final WorkflowUtils.NodeChoice choice;
        Uri uri;
        Switch replaceSwitch;
        ImageView preview;
        TextView videoInfo;
        Button selectButton;
        Button batchButton;
        LinearLayout maskRow;
        Button maskButton;
        Button clearMaskButton;
        TextView maskState;
        TextView uploadState;
        boolean maskSupported = false;
        String maskPath = "";
        String remoteFilename = "";
        String uploadError = "";
        boolean uploading = false;
        long uploadToken = 0;
        ImageBinding(int index, WorkflowUtils.NodeChoice choice) { this.index = index; this.choice = choice; }
    }

    private static final class OutputNodeBinding {
        final WorkflowUtils.OutputChoice choice;
        Switch switchView;
        OutputNodeBinding(WorkflowUtils.OutputChoice choice) { this.choice = choice; }
    }

    private static final class FieldBinding {
        long seedRequest;
        final WorkflowUtils.FieldChoice choice;
        EditText editView;
        Switch switchView;
        Spinner spinnerView;
        Object baselineValue;
        int unavailableComboIndex = -1;
        Object unavailableComboValue;
        boolean initializing;
        FieldBinding(WorkflowUtils.FieldChoice choice) { this.choice = choice; }
    }

    private static final class OutputBinding {
        final ImageRef ref;
        final String server;
        final Bitmap bitmap;
        OutputBinding(ImageRef ref, String server, Bitmap bitmap) {
            this.ref = ref; this.server = server; this.bitmap = bitmap;
        }
    }
}
