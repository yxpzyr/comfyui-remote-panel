# 当前工程：3.0beta3

版本号43，基于3.0beta2修复队列真实节点进度和任务状态同步。见CHANGELOG_3.0beta3.md及随包验证记录。

# 历史工程：3.0beta2

基于 3.0beta1，版本号 42。修复节点参数选项自动加载、工作流与服务器切换的元数据竞争，并增加离线定义缓存。保留 3.0beta1 本地离线工作流切换修复。详见 CHANGELOG_3.0beta2.md。验证和发布状态以随包记录为准。

# 历史工程：3.0beta

基于 2.8.14（06ab8a3e527d5884a43d9b7edd92c028a5a95fbf），版本号 40。工作流元数据索引、列表复用、参数延迟创建、提交回执恢复与多 Android 版本验证见 CHANGELOG_3.0beta.md 和 build-v3-beta.yml。

以下为保留的历史项目记录。

## V2.7.3 (2026-10-11)

修复 Qwen Image 2.1 SaveImage 的 `%date:...%` 字面占位符产生同名输出、图库重复引用和 Android 相册同名文件下载失败。新增提交时唯一命名、相册重名改名重试、图库同服务器路径合并；保留 V2.7.2 签名与既有功能。详见 V2.7.3_CHANGELOG.md。

# Historical release: V2.7.1

Gallery bandwidth/memory/performance stabilization; see V2.7_CHANGELOG.md and docs/V2.7_TEST_PLAN.md.

# ComfyUI Remote Panel

**历史版本：V2.7.1 源码版**

V2.4 is based on the permanently signed V2.3 `main` configuration and keeps the V2.3 task-level gallery/final-output behavior.

## V2.4 main changes

- Multi-select workflow JSON import with sequential parsing and partial-failure reporting.
- One-level logical workflow folders with stable UUIDs, `未分类`, and virtual `★ 常用` / `全部工作流` views.
- Safe folder deletion: workflows move to `未分类` instead of being deleted.
- Move workflows between folders without changing workflow IDs, preserving remembered inputs, masks, parameters and output selections.
- Folder-scoped duplicate names.
- Mask editor supports two-finger pinch zoom and two-finger pan up to roughly 10x while single-finger paint/erase remains intact.
- Permanent PKCS12 release signing remains configured in Gradle and GitHub Actions.

## Verification status

- Source-level brace/syntax sanity checks completed for modified Java files.
- Version/signing workflow references checked.
- This environment does not contain a full Android SDK/Gradle Android toolchain; GitHub Actions remains the authoritative `assembleRelease` verification step after upload.


V2.4.1: 已将 V2.4 的分类筛选重构为文件管理器式工作流库，并新增整目录导入。版本 15 / 2.4.1。


V2.5: 工作流库新增全局搜索；高级设置升级为按节点折叠的完整 scalar widget 参数编辑器，并加入临时参数/显式保存/离开确认。版本 16 / 2.5.0。

## V2.7.1

Fix `GalleryActivity.buildUi()` Java variable name collision (`right`). No gallery behavior changes beyond compilation fix. See V2.7.1_CHANGELOG.md.


V2.7.2：图库历史排序与临时预览标识修复，详见 V2.7.2_CHANGELOG.md。
