package com.comfyremote.panel;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.util.JsonReader;
import android.util.JsonToken;
import android.provider.OpenableColumns;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class ComfyApiClient {
    public static final String QUEUE_RUNNING = "running";
    public static final String QUEUE_PENDING = "pending";
    public static final String QUEUE_UNKNOWN = "unknown";

    private final String base;
    private long executionStateObservedAt;
    private final String clientId = UUID.randomUUID().toString();

    public ComfyApiClient(String baseUrl) {
        this.base = normalizeBase(baseUrl);
    }

    public String getBase() { return base; }
    public String getClientId() { return clientId; }

    public String findSubmissionReceipt(String client) throws Exception {
        if(client==null||client.isEmpty())return "";
        String queued=readSubmissionReceipt("/queue",client,false);
        if(!queued.isEmpty())return queued;
        return readSubmissionReceipt("/history?max_items=5",client,true);
    }
    private String readSubmissionReceipt(String path,String client,boolean history)throws Exception{
        for(String endpoint:new String[]{path,"/api"+path}){
            HttpURLConnection connection=(HttpURLConnection)new URL(base+endpoint).openConnection();
            connection.setConnectTimeout(8000);connection.setReadTimeout(15000);
            try{
                int code=connection.getResponseCode();if(code==404)continue;
                if(code!=200)throw new java.io.IOException("核对回执 HTTP "+code);
                try(InputStream in=connection.getInputStream()){return SubmissionReceipt.read(in,client,history);}
            }finally{connection.disconnect();}
        }return "";
    }

    static final class HttpFailure extends Exception {
        final int code;
        HttpFailure(int code,String detail){super(detail);this.code=code;}
    }

    public static String normalizeBase(String text) {
        String s = text == null ? "" : text.trim();
        if (s.matches("^\\d{2,5}$")) s = "127.0.0.1:" + s;
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://" + s;
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    public void testConnection() throws Exception {
        Exception last = null;
        for (String path : new String[]{"/system_stats", "/history?max_items=1", "/api/system_stats"}) {
            try {
                HttpResult r = request("GET", path, null, null, 5000, 8000);
                if (r.code >= 200 && r.code < 300) return;
                last = new Exception("HTTP " + r.code + " " + path);
            } catch (Exception e) { last = e; }
        }
        String cause=last==null?"未知错误":String.valueOf(last.getMessage());
        String detail=cause;
        if(cause.contains("unexpected end of stream"))detail="连接被提前关闭；请检查电脑端 ComfyUI 是否仍在监听，以及 Tailscale / 端口转发是否可用";
        else if(last instanceof java.net.ConnectException)detail="目标拒绝连接；请检查电脑端服务和转发目标端口";
        String target;
        try{URL url=new URL(base);target=url.getProtocol()+"://"+url.getHost()+(url.getPort()<0?"":":"+url.getPort());}
        catch(Exception invalid){target="当前地址";}
        throw new Exception("无法连接 ComfyUI（"+target+"）："+detail,last);
    }

    public UploadResult uploadImage(Context context, Uri uri) throws Exception {
        String display = getDisplayName(context, uri);
        if (display == null || display.trim().isEmpty()) display = "input.png";
        display = "mobile_" + System.currentTimeMillis() + "_" + sanitize(display);
        String boundary = "----ComfyRemote" + UUID.randomUUID();

        Exception last = null;
        for (String path : new String[]{"/upload/image", "/api/upload/image"}) {
            HttpURLConnection con = null;
            try {
                URL u = new URL(base + path);
                con = (HttpURLConnection) u.openConnection();
                con.setRequestMethod("POST");
                con.setConnectTimeout(10000);
                con.setReadTimeout(60000);
                con.setDoOutput(true);
                con.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
                try (OutputStream out = con.getOutputStream()) {
                    writePartHeader(out, boundary, "image", display, context.getContentResolver().getType(uri));
                    try (InputStream in = context.getContentResolver().openInputStream(uri)) {
                        if (in == null) throw new Exception("无法读取输入图片");
                        copy(in, out);
                    }
                    out.write("\r\n".getBytes(StandardCharsets.UTF_8));
                    writeField(out, boundary, "type", "input");
                    writeField(out, boundary, "overwrite", "true");
                    out.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
                }
                int code = con.getResponseCode();
                byte[] bytes = readAll(code >= 400 ? con.getErrorStream() : con.getInputStream());
                if (code >= 200 && code < 300) {
                    JSONObject obj = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
                    return new UploadResult(obj.optString("name", display), obj.optString("subfolder", ""), obj.optString("type", "input"));
                }
                last = new Exception("上传失败 HTTP " + code + ": " + new String(bytes, StandardCharsets.UTF_8));
            } catch (Exception e) { last = e; }
            finally { if (con != null) con.disconnect(); }
        }
        throw last == null ? new Exception("上传图片失败") : last;
    }

    /**
     * Upload a local video to ComfyUI/input using the standard /upload/image multipart endpoint.
     * The server accepts arbitrary file bytes under multipart field "image" (not only bitmaps).
     * Chunked HTTP upload keeps even multi-GB videos outside the Android Java heap.
     */
    public UploadResult uploadVideo(Context context, Uri uri,
                                    java.util.function.LongConsumer onProgress) throws Exception {
        String filename = getDisplayName(context, uri);
        if (filename == null || filename.trim().isEmpty()) throw new Exception("无法识别视频文件名");
        filename = sanitize(filename);
        String lower = filename.toLowerCase(java.util.Locale.ROOT);
        if (!(lower.endsWith(".mp4") || lower.endsWith(".webm") || lower.endsWith(".mov")
                || lower.endsWith(".mkv") || lower.endsWith(".m4v") || lower.endsWith(".avi"))) {
            throw new Exception("不支持的视频文件扩展名：" + filename + "，请使用 MP4、WebM、MOV、MKV、M4V 或 AVI");
        }
        String display = "mobile_video_" + UUID.randomUUID().toString().substring(0, 12) + "_" + filename;
        String mime = context.getContentResolver().getType(uri);
        if (mime == null || !mime.startsWith("video/")) mime = videoMimeForFilename(lower);
        long expectedSize = -1L;
        try (Cursor c = context.getContentResolver().query(uri,
                new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) expectedSize = c.getLong(0);
        } catch (Exception ignored) {}
        final long knownSize = expectedSize;
        String boundary = "----ComfyRemoteVideo" + UUID.randomUUID();
        Exception last = null;
        for (String endpoint : new String[]{"/upload/image", "/api/upload/image"}) {
            HttpURLConnection con = null;
            boolean uploadStarted = false;
            try {
                con = (HttpURLConnection) new URL(base + endpoint).openConnection();
                con.setRequestMethod("POST");
                con.setConnectTimeout(12000);
                con.setReadTimeout(120000);
                con.setUseCaches(false);
                con.setDoOutput(true);
                con.setChunkedStreamingMode(64 * 1024);
                con.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
                try (InputStream in = context.getContentResolver().openInputStream(uri)) {
                    if (in == null) throw new Exception("无法读取手机视频，请检查相册权限");
                    try (OutputStream out = con.getOutputStream()) {
                        uploadStarted = true;
                        writePartHeader(out, boundary, "image", display, mime);
                        byte[] buf = new byte[64 * 1024];
                        long sent = 0L, lastReported = 0L;
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            if (Thread.currentThread().isInterrupted())
                                throw new java.io.InterruptedIOException("视频上传已取消");
                            out.write(buf, 0, n);
                            sent += n;
                            if (onProgress != null && sent - lastReported >= 1024 * 1024) {
                                onProgress.accept(sent);
                                lastReported = sent;
                            }
                        }
                        if (sent <= 0) throw new Exception("视频文件为空");
                        if (knownSize >= 0 && sent != knownSize)
                            throw new Exception("读取的视频不完整：" + sent + "/" + knownSize + " 字节");
                        out.write("\r\n".getBytes(StandardCharsets.UTF_8));
                        writeField(out, boundary, "type", "input");
                        writeField(out, boundary, "overwrite", "true");
                        out.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
                        if (onProgress != null) onProgress.accept(sent);
                    }
                }
                int status = con.getResponseCode();
                byte[] response = readAll(status >= 400 ? con.getErrorStream() : con.getInputStream());
                if (status >= 200 && status < 300) {
                    JSONObject obj = new JSONObject(new String(response, StandardCharsets.UTF_8));
                    String storedName = obj.optString("name", "");
                    if (storedName.isEmpty()) throw new Exception("上传接口未返回视频文件名");
                    return new UploadResult(storedName, obj.optString("subfolder", ""),
                            obj.optString("type", "input"));
                }
                // Only fall back for a nonexistent endpoint, never silently repeat a large upload
                // on a validation or storage error.
                last = new Exception("视频上传失败 HTTP " + status + ": " +
                        new String(response, StandardCharsets.UTF_8));
                if (status != 404) break;
                uploadStarted = false;
            } catch (Exception e) {
                last = e;
                if (uploadStarted) break;
            } finally {
                if (con != null) con.disconnect();
            }
        }
        throw last == null ? new Exception("视频上传失败") : last;
    }

    public UploadResult uploadVideo(Context context, Uri uri) throws Exception {
        return uploadVideo(context, uri, null);
    }

    private static String videoMimeForFilename(String lower) {
        if (lower.endsWith(".mp4") || lower.endsWith(".m4v")) return "video/mp4";
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".mov")) return "video/quicktime";
        if (lower.endsWith(".mkv")) return "video/x-matroska";
        if (lower.endsWith(".avi")) return "video/x-msvideo";
        return "application/octet-stream";
    }

    /** Upload an app-private PNG/JPEG file. Used by V2.2 masked RGBA inputs. */
    public UploadResult uploadImageFile(File file) throws Exception {
        if (file == null || !file.isFile()) throw new Exception("蒙版图片文件不存在");
        String display = "mobile_" + System.currentTimeMillis() + "_" + sanitize(file.getName());
        String boundary = "----ComfyRemote" + UUID.randomUUID();
        String lower = file.getName().toLowerCase(java.util.Locale.ROOT);
        String mime = lower.endsWith(".png") ? "image/png" : lower.endsWith(".webp") ? "image/webp" : "image/jpeg";

        Exception last = null;
        for (String path : new String[]{"/upload/image", "/api/upload/image"}) {
            HttpURLConnection con = null;
            try {
                URL u = new URL(base + path);
                con = (HttpURLConnection) u.openConnection();
                con.setRequestMethod("POST");
                con.setConnectTimeout(10000);
                con.setReadTimeout(60000);
                con.setDoOutput(true);
                con.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
                try (OutputStream out = con.getOutputStream()) {
                    writePartHeader(out, boundary, "image", display, mime);
                    try (InputStream in = new FileInputStream(file)) { copy(in, out); }
                    out.write("\r\n".getBytes(StandardCharsets.UTF_8));
                    writeField(out, boundary, "type", "input");
                    writeField(out, boundary, "overwrite", "true");
                    out.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
                }
                int code = con.getResponseCode();
                byte[] bytes = readAll(code >= 400 ? con.getErrorStream() : con.getInputStream());
                if (code >= 200 && code < 300) {
                    JSONObject obj = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
                    return new UploadResult(obj.optString("name", display), obj.optString("subfolder", ""), obj.optString("type", "input"));
                }
                last = new Exception("蒙版图片上传失败 HTTP " + code + ": " + new String(bytes, StandardCharsets.UTF_8));
            } catch (Exception e) { last = e; }
            finally { if (con != null) con.disconnect(); }
        }
        throw last == null ? new Exception("上传蒙版图片失败") : last;
    }

    public String queuePrompt(JSONObject workflow) throws Exception {
        JSONObject body = new JSONObject();
        body.put("prompt", workflow);
        body.put("client_id", clientId);
        // The phone displays textual progress, not binary latent preview frames.
        // This per-prompt setting avoids receiving unused video-frame previews;
        // it does not change saved outputs or the server's startup configuration.
        body.put("extra_data", new JSONObject().put("preview_method", "none"));
        HttpResult r = postJsonAny(new String[]{"/prompt", "/api/prompt"}, body, 10000, 30000);
        JSONObject result = new JSONObject(r.text());
        String id = result.optString("prompt_id", "");
        if (id.isEmpty()) id = result.optString("job_id", "");
        if (id.isEmpty()) throw new JSONException("服务器未返回 prompt_id：" + result);
        return id;
    }

    public JSONObject getHistoryForPrompt(String promptId) throws Exception {
        String enc = URLEncoder.encode(promptId, "UTF-8");
        HttpResult r = getAny(new String[]{"/history/" + enc, "/api/history_v2/" + enc}, 8000, 15000);
        return new JSONObject(r.text());
    }

    /** Progress polling must not materialize the embedded execution graph. */
    public JSONObject getHistoryStatusForPrompt(String promptId) throws Exception {
        String enc = URLEncoder.encode(promptId, "UTF-8");
        Exception last = null;
        for (String path : new String[]{"/history/" + enc, "/api/history_v2/" + enc}) {
            HttpURLConnection con = null;
            try {
                con = (HttpURLConnection) new URL(base + path).openConnection();
                con.setConnectTimeout(8000); con.setReadTimeout(15000);
                int status = con.getResponseCode();
                if (status == 404) { last = new FileNotFoundException(path); continue; }
                if (status != 200) throw new Exception("history HTTP " + status);
                try (InputStream in = con.getInputStream()) { return readHistoryStatus(in, promptId); }
            } finally { if (con != null) con.disconnect(); }
        }
        throw last == null ? new FileNotFoundException(promptId) : last;
    }

    static JSONObject readHistoryStatus(InputStream in, String promptId) throws Exception {
        JSONObject result = new JSONObject();
        try (JsonReader reader = new JsonReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            reader.beginObject();
            while (reader.hasNext()) {
                String id = reader.nextName();
                if (!id.equals(promptId) || reader.peek() != JsonToken.BEGIN_OBJECT) { reader.skipValue(); continue; }
                JSONObject entry = new JSONObject();
                reader.beginObject();
                while (reader.hasNext()) {
                    String field = reader.nextName();
                    if ("outputs".equals(field) || "status".equals(field)) entry.put(field, readGalleryJson(reader, 0));
                    else reader.skipValue();
                }
                reader.endObject();
                result.put(id, entry);
            }
            reader.endObject();
        }
        return result;
    }

    public JSONObject getObjectInfo() throws Exception {
        HttpResult r = getAny(new String[]{"/object_info", "/api/object_info"}, 8000, 30000);
        return new JSONObject(r.text());
    }

    public JSONObject getNodeInfo(String nodeType) throws Exception {
        String name = java.net.URLEncoder.encode(nodeType, "UTF-8").replace("+", "%20");
        HttpResult r = getAny(new String[]{"/object_info/" + name, "/api/object_info/" + name}, 8000, 15000);
        return new JSONObject(r.text());
    }

    /**
     * V2.7 gallery-only streaming history reader. ComfyUI history embeds entire execution
     * prompts; loading 300 prompts as a JSONObject can exhaust a phone's heap. Skip all large
     * prompt payloads and materialize only per-task status/time/output image metadata.
     */
    public List<ImageRef> getGalleryHistoryRefs(int maxItems, int maxImageRefs) throws Exception {
        int count = Math.max(1, Math.min(maxItems, 500));
        Exception last = null;
        for (String path : new String[]{"/history?max_items=" + count, "/api/history_v2?max_items=" + count}) {
            HttpURLConnection con = null;
            try {
                con = (HttpURLConnection) new URL(base + path).openConnection();
                con.setRequestMethod("GET");
                con.setConnectTimeout(8000);
                con.setReadTimeout(28000);
                if (con.getResponseCode() != 200) {
                    last = new Exception("history HTTP " + con.getResponseCode());
                    continue;
                }
                LinkedHashMap<String, ImageRef> dedup = new LinkedHashMap<>();
                try (InputStream in = con.getInputStream();
                     JsonReader reader = new JsonReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    reader.beginObject();
                    while (reader.hasNext()) {
                        String key = reader.nextName();
                        if ("history".equals(key) && reader.peek() == JsonToken.BEGIN_ARRAY) {
                            reader.beginArray();
                            while (reader.hasNext()) parseGalleryHistoryEntry(reader, "", dedup, maxImageRefs);
                            reader.endArray();
                        } else if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                            parseGalleryHistoryEntry(reader, key, dedup, maxImageRefs);
                        } else reader.skipValue();
                    }
                    reader.endObject();
                }
                List<ImageRef> result = new ArrayList<>(dedup.values());
                result.sort(java.util.Comparator.comparingLong((ImageRef r) -> r.timestamp).reversed());
                if (result.size() > maxImageRefs) return new ArrayList<>(result.subList(0, maxImageRefs));
                return result;
            } catch (Exception e) { last = e; }
            finally { if (con != null) con.disconnect(); }
        }
        throw last == null ? new Exception("history 请求失败") : last;
    }

    private void parseGalleryHistoryEntry(JsonReader reader, String fallbackPromptId,
                                          LinkedHashMap<String, ImageRef> dedup, int maxImages) throws Exception {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) { reader.skipValue(); return; }
        JSONObject entry = new JSONObject();
        String promptId = fallbackPromptId;
        reader.beginObject();
        while (reader.hasNext()) {
            String name = reader.nextName();
            if ("outputs".equals(name) || "status".equals(name)) {
                Object value = readGalleryJson(reader, 0);
                if (value != null) entry.put(name, value);
            } else if ("timestamp".equals(name)) {
                Object value = readGalleryJson(reader, 0);
                if (value != null) entry.put(name, value);
            } else if ("prompt_id".equals(name) && reader.peek() == JsonToken.STRING) {
                promptId = reader.nextString();
            } else if ("prompt".equals(name) && reader.peek() == JsonToken.BEGIN_ARRAY) {
                // Legacy array: [number, promptId, giant prompt graph, ...]
                reader.beginArray();
                if (reader.hasNext()) reader.skipValue();
                if (reader.hasNext()) {
                    if (reader.peek() == JsonToken.STRING) promptId = reader.nextString();
                    else reader.skipValue();
                }
                while (reader.hasNext()) reader.skipValue();
                reader.endArray();
            } else reader.skipValue();
        }
        reader.endObject();
        if (promptId == null) promptId = "";
        entry.put("prompt_id", promptId);
        // Gallery timestamps must originate from real ComfyUI history metadata.
        // Legacy entries without a trustworthy timestamp remain 0 (unknown), not "now".
        // The old parseImagesFromAllHistory() fallback assigned every undated historical
        // entry the CURRENT time, causing old images to jump to the newest gallery page.
        long timestamp = historyTimestamp(entry, 0L);
        long now = System.currentTimeMillis();
        if (timestamp > now + 24L * 60 * 60 * 1000) timestamp = 0L;
        LinkedHashMap<String, ImageRef> images = new LinkedHashMap<>();
        for (ImageRef ref : parseImagesFromEntry(entry, promptId, timestamp))
            images.put(ref.key(), ref);
        for (ImageRef ref : parseImagesDeepFromEntry(entry, promptId, timestamp, null))
            images.putIfAbsent(ref.key(), ref);
        for (ImageRef ref : images.values()) {
            String key = promptId + "|" + ref.key();
            ImageRef old = dedup.get(key);
            if (old == null || (old.timestamp <= 0 && ref.timestamp > 0)
                    || (old.timestamp > 0 && ref.timestamp > old.timestamp)) dedup.put(key, ref);
        }
    }

    /** Parse only outputs/status metadata, never the huge workflow graph. */
    static Object readGalleryJson(JsonReader r, int depth) throws Exception {
        if (depth > 20) { r.skipValue(); return null; }
        JsonToken token = r.peek();
        if (token == JsonToken.BEGIN_OBJECT) {
            JSONObject obj = new JSONObject();
            r.beginObject();
            while (r.hasNext()) {
                String name = r.nextName();
                Object child = readGalleryJson(r, depth + 1);
                if (child != null) obj.put(name, child);
            }
            r.endObject();
            return obj;
        }
        if (token == JsonToken.BEGIN_ARRAY) {
            JSONArray arr = new JSONArray();
            r.beginArray();
            while (r.hasNext()) {
                Object child = readGalleryJson(r, depth + 1);
                arr.put(child == null ? JSONObject.NULL : child);
            }
            r.endArray();
            return arr;
        }
        if (token == JsonToken.BOOLEAN) return r.nextBoolean();
        if (token == JsonToken.NULL) { r.nextNull(); return JSONObject.NULL; }
        if (token == JsonToken.STRING) return r.nextString();
        if (token == JsonToken.NUMBER) {
            String raw = r.nextString();
            try { return Long.valueOf(raw); }
            catch (NumberFormatException ignored) {
                try { return Double.valueOf(raw); }
                catch (NumberFormatException ignored2) { return raw; }
            }
        }
        r.skipValue();
        return null;
    }

    public JSONObject getAllHistory() throws Exception {
        return getAllHistory(120);
    }

    public JSONObject getAllHistory(int maxItems) throws Exception {
        int n = Math.max(1, Math.min(maxItems, 500));
        HttpResult r = getAny(new String[]{"/history?max_items=" + n, "/api/history_v2?max_items=" + n}, 8000, 25000);
        return new JSONObject(r.text());
    }

    public List<ImageRef> parseImagesFromPromptHistory(JSONObject history, String promptId) {
        return parseImagesFromPromptHistory(history, promptId, null);
    }

    public List<ImageRef> parseImagesFromPromptHistory(JSONObject history, String promptId, java.util.Set<String> allowedOutputNodes) {
        JSONObject entry = findPromptEntry(history, promptId);
        if (entry == null) return new ArrayList<>();
        return parseImagesFromEntry(entry, promptId, historyTimestamp(entry, System.currentTimeMillis()), allowedOutputNodes);
    }

    public List<ImageRef> parseImagesDeepForPrompt(JSONObject history, String promptId) {
        return parseImagesDeepForPrompt(history, promptId, null);
    }

    public List<ImageRef> parseImagesDeepForPrompt(JSONObject history, String promptId, java.util.Set<String> allowedOutputNodes) {
        JSONObject entry = findPromptEntry(history, promptId);
        if (entry == null) return new ArrayList<>();
        long ts = historyTimestamp(entry, System.currentTimeMillis());
        return parseImagesDeepFromEntry(entry, promptId, ts, allowedOutputNodes);
    }

    /** Merge standard `images` arrays and non-standard nested image records for one prompt. */
    public List<ImageRef> parseAllImagesForPrompt(JSONObject history, String promptId, java.util.Set<String> allowedOutputNodes) {
        LinkedHashMap<String, ImageRef> merged = new LinkedHashMap<>();
        for (ImageRef ref : parseImagesFromPromptHistory(history, promptId, allowedOutputNodes)) merged.put(ref.key(), ref);
        for (ImageRef ref : parseImagesDeepForPrompt(history, promptId, allowedOutputNodes)) merged.putIfAbsent(ref.key(), ref);
        return new ArrayList<>(merged.values());
    }

    public List<ImageRef> parseAllImagesForPrompt(JSONObject history, String promptId) {
        return parseAllImagesForPrompt(history, promptId, null);
    }

    public List<ImageRef> parseImagesFromAllHistory(JSONObject history, int limit) {
        LinkedHashMap<String, ImageRef> dedupe = new LinkedHashMap<>();
        int safeLimit = Math.max(1, limit);
        long fallback = System.currentTimeMillis();

        JSONArray historyArray = history.optJSONArray("history");
        if (historyArray != null) {
            for (int i = 0; i < historyArray.length(); i++) {
                JSONObject entry = historyArray.optJSONObject(i);
                if (entry == null) continue;
                String promptId = promptIdFromEntry(entry, "");
                long ts = historyTimestamp(entry, fallback - i);
                List<ImageRef> refs = parseImagesFromEntry(entry, promptId, ts);
                List<ImageRef> deep = parseImagesDeepFromEntry(entry, promptId, ts, null);
                refs.addAll(deep);
                for (ImageRef ref : refs) putNewest(dedupe, ref);
            }
        } else {
            List<String> keys = new ArrayList<>();
            Iterator<String> it = history.keys();
            while (it.hasNext()) keys.add(it.next());
            int order = 0;
            for (String key : keys) {
                JSONObject entry = history.optJSONObject(key);
                if (entry == null) continue;
                String promptId = promptIdFromEntry(entry, key);
                long ts = historyTimestamp(entry, fallback - order++);
                List<ImageRef> refs = parseImagesFromEntry(entry, promptId, ts);
                List<ImageRef> deep = parseImagesDeepFromEntry(entry, promptId, ts, null);
                refs.addAll(deep);
                for (ImageRef ref : refs) putNewest(dedupe, ref);
            }
        }

        List<ImageRef> out = new ArrayList<>(dedupe.values());
        out.sort(java.util.Comparator.comparingLong((ImageRef x) -> x.timestamp).reversed());
        if (out.size() > safeLimit) return new ArrayList<>(out.subList(0, safeLimit));
        return out;
    }

    private void putNewest(LinkedHashMap<String, ImageRef> map, ImageRef ref) {
        String prompt = ref.promptId == null ? "" : ref.promptId;
        String key = prompt + "|" + ref.key();
        ImageRef old = map.get(key);
        if (old == null || ref.timestamp >= old.timestamp) map.put(key, ref);
    }

    private JSONObject findPromptEntry(JSONObject history, String promptId) {
        if (history == null) return null;
        JSONObject direct = promptId == null ? null : history.optJSONObject(promptId);
        if (direct != null) return direct;
        if (history.has("outputs")) {
            String p = promptIdFromEntry(history, "");
            if (promptId == null || promptId.isEmpty() || p.isEmpty() || promptId.equals(p)) return history;
        }
        JSONArray a = history.optJSONArray("history");
        if (a != null) {
            for (int i = 0; i < a.length(); i++) {
                JSONObject e = a.optJSONObject(i);
                if (e != null && promptId != null && promptId.equals(promptIdFromEntry(e, ""))) return e;
            }
        }
        Iterator<String> keys = history.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            JSONObject e = history.optJSONObject(key);
            if (e != null && promptId != null && promptId.equals(promptIdFromEntry(e, key))) return e;
        }
        return null;
    }

    private String promptIdFromEntry(JSONObject entry, String fallback) {
        if (entry == null) return fallback == null ? "" : fallback;
        String id = entry.optString("prompt_id", "");
        if (!id.isEmpty()) return id;
        JSONArray prompt = entry.optJSONArray("prompt");
        if (prompt != null && prompt.length() > 1) {
            String p = prompt.optString(1, "");
            if (!p.isEmpty()) return p;
        }
        return fallback == null ? "" : fallback;
    }

    private List<ImageRef> parseImagesFromEntry(JSONObject entry, String promptId, long timestamp) {
        return parseImagesFromEntry(entry, promptId, timestamp, null);
    }

    private List<ImageRef> parseImagesFromEntry(JSONObject entry, String promptId, long timestamp, java.util.Set<String> allowedOutputNodes) {
        List<ImageRef> refs = new ArrayList<>();
        JSONObject outputs = entry.optJSONObject("outputs");
        if (outputs == null) return refs;
        int fallbackOrder = 0;
        Iterator<String> nodes = outputs.keys();
        while (nodes.hasNext()) {
            String nodeId = nodes.next();
            if (allowedOutputNodes != null && !allowedOutputNodes.isEmpty() && !allowedOutputNodes.contains(nodeId)) continue;
            JSONObject node = outputs.optJSONObject(nodeId);
            if (node == null) continue;
            // SaveVideo's UI result uses "videos"; legacy image workflows use "images".
            // Some custom video savers expose "gifs". Preserve the actual extension.
            for (String mediaKey : new String[]{"images", "videos", "gifs"}) {
                JSONArray items = node.optJSONArray(mediaKey);
                if (items == null) continue;
                for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.optJSONObject(i);
                    if (item != null && !item.optString("filename", "").isEmpty()) {
                        ImageRef ref = ImageRef.fromJson(item, timestamp, promptId, nodeId);
                        refs.add(new ImageRef(ref.filename, ref.subfolder, ref.type, ref.timestamp, ref.promptId,
                                ref.sourceNodeId, ref.generatedAt, ref.outputOrder > 0 ? ref.outputOrder : ++fallbackOrder));
                    }
                }
            }
        }
        return refs;
    }

    private List<ImageRef> parseImagesDeepFromEntry(JSONObject entry, String promptId, long timestamp,
                                                     java.util.Set<String> allowedOutputNodes) {
        List<ImageRef> out = new ArrayList<>();
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        JSONObject outputs = entry == null ? null : entry.optJSONObject("outputs");
        if (outputs == null) return out;
        Iterator<String> nodes = outputs.keys();
        while (nodes.hasNext()) {
            String nodeId = nodes.next();
            if (allowedOutputNodes != null && !allowedOutputNodes.isEmpty() && !allowedOutputNodes.contains(nodeId)) continue;
            collectImagesDeep(outputs.opt(nodeId), out, seen, timestamp, promptId, nodeId, 0);
        }
        // Deep parsing can discover non-standard nested image records. Give them deterministic
        // fallback order for old history; live V2.3 monitoring replaces this with real first-seen order.
        List<ImageRef> ordered = new ArrayList<>();
        int order = 0;
        for (ImageRef ref : out) {
            ordered.add(new ImageRef(ref.filename, ref.subfolder, ref.type, ref.timestamp, ref.promptId,
                    ref.sourceNodeId, ref.generatedAt, ref.outputOrder > 0 ? ref.outputOrder : ++order));
        }
        return ordered;
    }

    private void collectImagesDeep(Object value, List<ImageRef> out, java.util.Set<String> seen,
                                   long timestamp, String promptId, String sourceNodeId, int depth) {
        if (value == null || value == JSONObject.NULL || depth > 12) return;
        if (value instanceof JSONObject) {
            JSONObject o = (JSONObject) value;
            String filename = o.optString("filename", "");
            if (!filename.isEmpty()) {
                ImageRef ref = ImageRef.fromJson(o, timestamp, promptId, sourceNodeId);
                if (seen.add(ref.key())) out.add(ref);
            }
            Iterator<String> it = o.keys();
            while (it.hasNext()) collectImagesDeep(o.opt(it.next()), out, seen, timestamp, promptId, sourceNodeId, depth + 1);
        } else if (value instanceof JSONArray) {
            JSONArray a = (JSONArray) value;
            for (int i = 0; i < a.length(); i++) collectImagesDeep(a.opt(i), out, seen, timestamp, promptId, sourceNodeId, depth + 1);
        }
    }

    private long historyTimestamp(JSONObject entry, long fallback) {
        long best = 0L;
        JSONObject status = entry == null ? null : entry.optJSONObject("status");
        JSONArray messages = status == null ? null : status.optJSONArray("messages");
        if (messages != null) {
            for (int i = 0; i < messages.length(); i++) {
                JSONArray msg = messages.optJSONArray(i);
                if (msg == null || msg.length() < 2) continue;
                JSONObject data = msg.optJSONObject(1);
                if (data == null) continue;
                long ts = data.optLong("timestamp", 0L);
                if (ts > 0 && ts < 10_000_000_000L) ts *= 1000L;
                if (ts > best) best = ts;
            }
        }
        if (best <= 0) {
            long ts = entry == null ? 0 : entry.optLong("timestamp", 0L);
            if (ts > 0 && ts < 10_000_000_000L) ts *= 1000L;
            best = ts;
        }
        return best > 0 ? best : fallback;
    }

    public boolean isHistoryCompleted(JSONObject history, String promptId) {
        JSONObject entry = findPromptEntry(history, promptId);
        if (entry == null) return false;
        JSONObject status = entry.optJSONObject("status");
        if (status == null) return false;
        if (status.optBoolean("completed", false)) return true;
        String s = status.optString("status_str", "").toLowerCase(java.util.Locale.ROOT);
        return s.equals("success") || s.equals("completed") || s.equals("error");
    }

    public String historyError(JSONObject history, String promptId) {
        JSONObject entry = findPromptEntry(history, promptId);
        return ComfyExecutionError.summary(entry == null ? null : entry.optJSONObject("status"));
    }

    /** Full execution traceback and server-side submitted sink inputs for diagnostics. */
    public String historyErrorDetails(JSONObject history, String promptId) {
        JSONObject entry = findPromptEntry(history, promptId);
        String details = ComfyExecutionError.details(entry == null ? null : entry.optJSONObject("status"));
        if (!details.isEmpty()) {
            // Server history stores the effective execution graph at prompt[2].
            // This lets users verify whether SaveVideo.format was actually sent,
            // independently of any cached client-side workflow JSON.
            String formats = SaveVideoFormatGuard.submittedFormats(entry);
            if (!formats.isEmpty()) details += "\n\nComfyUI 接收的视频保存参数：\n" + formats;
        }
        return details;
    }

    private static final java.util.Map<String, Long> JOB_API_UNAVAILABLE = new java.util.concurrent.ConcurrentHashMap<>();

    /** Recent ComfyUI exposes compact task summaries; avoid transferring queued graphs every tick. */
    public String getExecutionState(String promptId) throws Exception {
        executionStateObservedAt = System.currentTimeMillis();
        long now = android.os.SystemClock.elapsedRealtime();
        Long until = JOB_API_UNAVAILABLE.get(base);
        if (until == null || until <= now) {
            HttpURLConnection con = (HttpURLConnection)new URL(base + "/api/jobs/" + URLEncoder.encode(promptId, "UTF-8")).openConnection();
            con.setConnectTimeout(8000); con.setReadTimeout(15000);
            try {
                int code = con.getResponseCode();
                if (code == 404 || code == 405) {
                    if (code == 404) {
                        try (InputStream error = con.getErrorStream()) {
                            ByteArrayOutputStream small = new ByteArrayOutputStream();
                            byte[] chunk = new byte[1024]; int n;
                            while (error != null && small.size() < 4096 && (n=error.read(chunk,0,Math.min(chunk.length,4096-small.size()))) > 0) small.write(chunk,0,n);
                            if (small.toString("UTF-8").contains("Job not found")) return QUEUE_UNKNOWN;
                        }
                    }
                    if (JOB_API_UNAVAILABLE.size() >= 8) JOB_API_UNAVAILABLE.clear();
                    JOB_API_UNAVAILABLE.put(base, now + 60_000L);
                } else {
                    if (code != 200) throw new java.io.IOException("job HTTP " + code);
                    String state = "", id = "";
                    try (InputStream in=con.getInputStream(); JsonReader reader=new JsonReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                        reader.beginObject();
                        while(reader.hasNext()) {
                            String name=reader.nextName();
                            if ((name.equals("status") || name.equals("id")) && reader.peek()==JsonToken.STRING) {
                                if(name.equals("status")) state=reader.nextString(); else id=reader.nextString();
                            } else reader.skipValue();
                        }
                        reader.endObject();
                    }
                    if (!id.isEmpty() && !id.equals(promptId)) throw new java.io.IOException("服务器返回的任务编号不匹配");
                    if ("in_progress".equals(state)) return QUEUE_RUNNING;
                    if ("pending".equals(state)) return QUEUE_PENDING;
                    if ("completed".equals(state) || "failed".equals(state) || "cancelled".equals(state)) return state;
                    // Some older proxies return an empty generic JSON response for unknown routes.
                    JOB_API_UNAVAILABLE.put(base, now + 60_000L);
                }
            } finally { con.disconnect(); }
        }
        return getQueueState(promptId);
    }

    public long getExecutionStateObservedAt() { return executionStateObservedAt; }

    public String getQueueState(String promptId) throws Exception {
        synchronized (QUEUE_CACHE) {
            QueueSnapshot snapshot = QUEUE_CACHE.get(base);
            long now = System.currentTimeMillis();
            if (snapshot == null || now - snapshot.loadedAt >= 10000 || now < snapshot.loadedAt) {
                Exception last = null;
                for (String path : new String[]{"/queue", "/api/queue"}) {
                    HttpURLConnection con = null;
                    try {
                        con = (HttpURLConnection) new URL(base + path).openConnection();
                        con.setConnectTimeout(8000); con.setReadTimeout(15000);
                        if (con.getResponseCode() == 404) continue;
                        if (con.getResponseCode() != 200) throw new Exception("queue HTTP " + con.getResponseCode());
                        try (InputStream in = con.getInputStream()) { snapshot = new QueueSnapshot(readQueueStates(in), now); }
                        if (QUEUE_CACHE.size() >= 4) QUEUE_CACHE.clear();
                        QUEUE_CACHE.put(base, snapshot); break;
                    } catch (Exception e) { last = e; }
                    finally { if (con != null) con.disconnect(); }
                }
                if (snapshot == null || snapshot.loadedAt < now) {
                    if (last != null) throw last;
                    throw new Exception("无法读取队列状态");
                }
            }
            executionStateObservedAt = snapshot.observedAt;
            return snapshot.states.getOrDefault(promptId, QUEUE_UNKNOWN);
        }
    }

    private static final java.util.Map<String, QueueSnapshot> QUEUE_CACHE = new java.util.HashMap<>();
    private static final class QueueSnapshot {
        final long loadedAt = System.currentTimeMillis();
        final long observedAt;
        final java.util.Map<String, String> states;
        QueueSnapshot(java.util.Map<String, String> states, long observedAt) { this.states = states; this.observedAt = observedAt; }
    }

    static java.util.Map<String, String> readQueueStates(InputStream in) throws Exception {
        java.util.Map<String, String> states = new java.util.HashMap<>();
        try (JsonReader reader = new JsonReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            reader.beginObject();
            while (reader.hasNext()) {
                String field = reader.nextName();
                String status = field.equals("queue_running") || field.equals("running") ? QUEUE_RUNNING
                        : field.equals("queue_pending") || field.equals("pending") ? QUEUE_PENDING : null;
                if (status == null || reader.peek() != JsonToken.BEGIN_ARRAY) { reader.skipValue(); continue; }
                reader.beginArray();
                while (reader.hasNext()) {
                    String id = "";
                    if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                        reader.beginArray(); int column = 0;
                        while (reader.hasNext()) {
                            if (column++ == 1 && reader.peek() == JsonToken.STRING) id = reader.nextString();
                            else reader.skipValue();
                        }
                        reader.endArray();
                    } else if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                        reader.beginObject();
                        while (reader.hasNext()) {
                            if (reader.nextName().equals("prompt_id") && reader.peek() == JsonToken.STRING) id = reader.nextString();
                            else reader.skipValue();
                        }
                        reader.endObject();
                    } else reader.skipValue();
                    if (!id.isEmpty()) states.put(id, status);
                }
                reader.endArray();
            }
            reader.endObject();
        }
        return states;
    }

    private boolean queueArrayContains(JSONArray a, String promptId) {
        if (a == null || promptId == null) return false;
        for (int i = 0; i < a.length(); i++) {
            Object item = a.opt(i);
            if (item instanceof JSONArray) {
                JSONArray row = (JSONArray) item;
                for (int j = 0; j < row.length(); j++) {
                    Object v = row.opt(j);
                    if (promptId.equals(String.valueOf(v))) return true;
                }
            } else if (item instanceof JSONObject) {
                JSONObject o = (JSONObject) item;
                if (promptId.equals(o.optString("prompt_id", ""))) return true;
            }
        }
        return false;
    }

    public void deleteQueuePrompt(String promptId) throws Exception {
        JSONObject body = new JSONObject();
        body.put("delete", new JSONArray().put(promptId));
        postJsonAny(new String[]{"/queue", "/api/queue"}, body, 8000, 15000);
    }

    /** Absolute URL for native streaming playback; never request a JPEG preview for video. */
    public String videoUrl(ImageRef ref) throws Exception {
        return base + "/view?filename=" + enc(ref.filename)
                + "&subfolder=" + enc(ref.subfolder) + "&type=" + enc(ref.type);
    }

    /** Download the original output to the correct Android media collection.
     * Images preserve existing behavior; videos are copied a chunk at a time.
     */
    public void saveMedia(Context context, ImageRef ref) throws Exception {
        if (!ref.isVideo()) {
            ImageDownload original = fetchImage(ref);
            MediaSaver.saveImage(context, original.bytes, ref.filename, original.mime);
            return;
        }
        String query = "?filename=" + enc(ref.filename) + "&subfolder=" + enc(ref.subfolder)
                + "&type=" + enc(ref.type);
        Exception last = null;
        for (String path : new String[]{"/view" + query, "/api/view" + query}) {
            HttpURLConnection con = null;
            boolean responseStarted = false;
            try {
                con = (HttpURLConnection) new URL(base + path).openConnection();
                con.setRequestMethod("GET");
                con.setConnectTimeout(12000);
                con.setReadTimeout(90000);
                con.setUseCaches(false);
                int code = con.getResponseCode();
                if (code != 200) {
                    last = new Exception("视频下载 HTTP " + code);
                    continue;
                }
                responseStarted = true;
                String mime = MediaSaver.guessMime(ref.filename);
                long expectedBytes = con.getContentLengthLong();
                try (InputStream in = con.getInputStream()) {
                    MediaSaver.saveVideo(context, in, ref.filename, mime, expectedBytes);
                }
                return;
            } catch (Exception e) {
                // If the server started sending the video, a network/storage/length error
                // must surface to the user, not be mistaken for a 404 on a fallback URL.
                if (responseStarted) throw e;
                last = e;
            } finally {
                if (con != null) con.disconnect();
            }
        }
        throw last == null ? new Exception("无法下载视频") : last;
    }

    public ImageDownload fetchImage(ImageRef ref) throws Exception {
        if (ref == null || ref.isVideo())
            throw new IllegalArgumentException("视频必须使用播放或流式下载接口，不能作为图片读取");
        String q = "?filename=" + enc(ref.filename) + "&subfolder=" + enc(ref.subfolder) + "&type=" + enc(ref.type);
        HttpResult r = getAny(new String[]{"/view" + q, "/api/view" + q}, 10000, 60000);
        return new ImageDownload(r.body, r.contentType == null ? MediaSaver.guessMime(ref.filename) : r.contentType);
    }

    /** Compressed image preview for gallery tiles; never use this method for saving originals. */
    public ImageDownload fetchImagePreview(ImageRef ref, int quality, int maxBytes) throws Exception {
        return fetchImagePreview(ref, quality, maxBytes, () -> true);
    }

    public ImageDownload fetchImagePreview(ImageRef ref, int quality, int maxBytes,
                                           java.util.function.BooleanSupplier keepGoing) throws Exception {
        if (ref == null || ref.isVideo())
            throw new IllegalArgumentException("视频不自动下载缩略图");
        int q = Math.max(35, Math.min(85, quality));
        String query = "?filename=" + enc(ref.filename) + "&subfolder=" + enc(ref.subfolder)
                + "&type=" + enc(ref.type) + "&preview=jpeg;" + q + "&channel=rgb";
        Exception last = null;
        for (String path : new String[]{"/view" + query, "/api/view" + query}) {
            if (!keepGoing.getAsBoolean() || Thread.currentThread().isInterrupted())
                throw new java.io.InterruptedIOException("预览请求已取消");
            HttpURLConnection con = null;
            try {
                con = (HttpURLConnection) new URL(base + path).openConnection();
                con.setRequestMethod("GET");
                con.setConnectTimeout(7000);
                con.setReadTimeout(20000);
                con.setUseCaches(false);
                int status = con.getResponseCode();
                if (status != 200) {
                    last = new Exception("预览图片 HTTP " + status);
                    continue;
                }
                if (con.getContentLengthLong() > maxBytes) throw new Exception("预览超过流量上限");
                try (InputStream in = con.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                    byte[] buf = new byte[32 * 1024];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (!keepGoing.getAsBoolean() || Thread.currentThread().isInterrupted())
                            throw new java.io.InterruptedIOException("预览请求已取消");
                        if (out.size() + n > maxBytes) throw new Exception("预览超过流量上限");
                        out.write(buf, 0, n);
                    }
                    String mime = con.getContentType();
                    if (mime != null && !mime.startsWith("image/")) throw new Exception("服务器未返回预览图片");
                    return new ImageDownload(out.toByteArray(), mime == null ? "image/jpeg" : mime);
                }
            } catch (Exception e) { last = e; }
            finally { if (con != null) con.disconnect(); }
        }
        throw last == null ? new Exception("预览不可用") : last;
    }

    public void interrupt() throws Exception {
        postEmptyAny(new String[]{"/interrupt", "/api/interrupt"}, 5000, 10000);
    }

    private HttpResult getAny(String[] paths, int connect, int read) throws Exception {
        Exception last = null;
        for (String p : paths) {
            try {
                HttpResult r = request("GET", p, null, null, connect, read);
                if (r.code >= 200 && r.code < 300) return r;
                if (r.code == 404) last = new FileNotFoundException("HTTP 404 " + p);
                else last = new Exception("HTTP " + r.code + " " + p + ": " + r.text());
            } catch (Exception e) { last = e; }
        }
        throw last == null ? new Exception("请求失败") : last;
    }

    private HttpResult postJsonAny(String[] paths, JSONObject body, int connect, int read) throws Exception {
        byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
        Exception last = null;
        for (String p : paths) {
            // /prompt is a non-idempotent operation. Retrying it on another endpoint after
            // a timeout may submit the same generation twice. Fall back only when this URL
            // explicitly does not exist, and retain the server's real validation response.
            HttpResult r = request("POST", p, data, "application/json; charset=utf-8", connect, read);
            if (r.code >= 200 && r.code < 300) return r;
            if (r.code != 404 && r.code != 405)
                throw new HttpFailure(r.code,"HTTP " + r.code + " " + p + ": " + describePromptError(r.text()));
            last = new HttpFailure(r.code,"HTTP " + r.code + " " + p);
        }
        throw last == null ? new Exception("请求失败") : last;
    }

    /**
     * ComfyUI /prompt rejects invalid nodes with an error + node_errors map.
     * Keep the actual cause instead of overwriting it with a second /api/prompt 404.
     */
    public static String describePromptError(String body) {
        if (body == null || body.trim().isEmpty()) return "服务器没有返回错误详情";
        try {
            JSONObject response = new JSONObject(body);
            StringBuilder out = new StringBuilder();
            JSONObject error = response.optJSONObject("error");
            if (error != null) {
                String reason = error.optString("message", "");
                String details = error.optString("details", "");
                if (!reason.isEmpty()) out.append(reason);
                if (!details.isEmpty()) out.append(" · ").append(details);
            }
            JSONObject nodeErrors = response.optJSONObject("node_errors");
            if (nodeErrors != null) {
                java.util.Iterator<String> ids = nodeErrors.keys();
                int count = 0;
                while (ids.hasNext() && count < 4) {
                    String id = ids.next();
                    JSONObject node = nodeErrors.optJSONObject(id);
                    out.append(" · 节点 ").append(id);
                    if (node != null) {
                        String classType = node.optString("class_type", "");
                        if (!classType.isEmpty()) out.append(" (").append(classType).append(")");
                        JSONArray errors = node.optJSONArray("errors");
                        if (errors != null && errors.length() > 0) {
                            JSONObject first = errors.optJSONObject(0);
                            if (first != null) {
                                String message = first.optString("message", first.optString("type", ""));
                                String details = first.optString("details", "");
                                if (!message.isEmpty()) out.append(": ").append(message);
                                if (!details.isEmpty()) out.append(" ").append(details);
                            }
                        }
                    }
                    count++;
                }
            }
            return out.length() == 0 ? body : out.toString();
        } catch (Exception ignored) {
            return body;
        }
    }

    private void postEmptyAny(String[] paths, int connect, int read) throws Exception {
        Exception last = null;
        for (String p : paths) {
            try {
                HttpResult r = request("POST", p, new byte[0], "application/json", connect, read);
                if (r.code >= 200 && r.code < 300) return;
                last = new Exception("HTTP " + r.code + " " + p);
            } catch (Exception e) { last = e; }
        }
        throw last == null ? new Exception("请求失败") : last;
    }

    private HttpResult request(String method, String path, byte[] body, String contentType, int connectTimeout, int readTimeout) throws Exception {
        HttpURLConnection con = (HttpURLConnection) new URL(base + path).openConnection();
        try {
            con.setRequestMethod(method);
            con.setConnectTimeout(connectTimeout);
            con.setReadTimeout(readTimeout);
            con.setUseCaches(false);
            con.setRequestProperty("Accept", "*/*");
            if (body != null) {
                con.setDoOutput(true);
                con.setFixedLengthStreamingMode(body.length);
                if (contentType != null) con.setRequestProperty("Content-Type", contentType);
                try (OutputStream out = con.getOutputStream()) { out.write(body); }
            }
            int code = con.getResponseCode();
            InputStream stream = code >= 400 ? con.getErrorStream() : con.getInputStream();
            byte[] bytes = readAll(stream);
            return new HttpResult(code, bytes, con.getContentType());
        } finally { con.disconnect(); }
    }

    private static String enc(String s) throws Exception { return URLEncoder.encode(s == null ? "" : s, "UTF-8"); }

    private static void writePartHeader(OutputStream out, String boundary, String field, String filename, String mime) throws Exception {
        if (mime == null || mime.trim().isEmpty()) mime = "application/octet-stream";
        String h = "--" + boundary + "\r\n" +
                "Content-Disposition: form-data; name=\"" + field + "\"; filename=\"" + filename.replace("\"", "") + "\"\r\n" +
                "Content-Type: " + mime + "\r\n\r\n";
        out.write(h.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeField(OutputStream out, String boundary, String name, String value) throws Exception {
        String s = "--" + boundary + "\r\n" +
                "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n";
        out.write(s.getBytes(StandardCharsets.UTF_8));
    }

    private static void copy(InputStream in, OutputStream out) throws Exception {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
    }

    private static byte[] readAll(InputStream in) throws Exception {
        if (in == null) return new byte[0];
        try (InputStream input = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            copy(input, out);
            return out.toByteArray();
        }
    }

    private static String sanitize(String name) {
        return name.replaceAll("[^a-zA-Z0-9._\\-\\u4e00-\\u9fa5]", "_");
    }

    private static String getDisplayName(Context context, Uri uri) {
        try (Cursor c = context.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) {}
        return uri.getLastPathSegment();
    }

    public static class UploadResult {
        public final String name, subfolder, type;
        public UploadResult(String name, String subfolder, String type) {
            this.name = name; this.subfolder = subfolder; this.type = type;
        }
        public String workflowFilename() { return subfolder == null || subfolder.isEmpty() ? name : subfolder + "/" + name; }
    }

    public static class ImageDownload {
        public final byte[] bytes;
        public final String mime;
        public ImageDownload(byte[] bytes, String mime) { this.bytes = bytes; this.mime = mime; }
    }

    private static class HttpResult {
        final int code; final byte[] body; final String contentType;
        HttpResult(int code, byte[] body, String contentType) { this.code = code; this.body = body; this.contentType = contentType; }
        String text() { return new String(body, StandardCharsets.UTF_8); }
    }
}
