package com.comfyremote.panel;

import android.content.Context;
import android.util.AtomicFile;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Small, server-isolated input definitions. Never stores or recompiles a workflow. */
final class ParameterMetadataCache {
    static final long FRESH_MS = 5 * 60_000L;
    private static final long MAX_BYTES = 8 * 1024 * 1024L;
    private static final Object DISK_LOCK = new Object();

    static Set<String> classes(JSONObject prompt) {
        Set<String> names = new LinkedHashSet<>();
        Iterator<String> ids = prompt.keys();
        while (ids.hasNext()) {
            JSONObject node = prompt.optJSONObject(ids.next());
            if (node == null) continue;
            String name = node.optString("class_type", "");
            if (!name.isEmpty()) names.add(name);
        }
        return names;
    }

    static final class Snapshot {
        final JSONObject info = new JSONObject();
        final Set<String> stale = new LinkedHashSet<>();
        final int total;
        Snapshot(int total) { this.total = total; }
        boolean complete() { return info.length() == total; }
        boolean fresh() { return stale.isEmpty(); }
    }

    static Snapshot load(Context context, String server, Set<String> classes) {
        synchronized (DISK_LOCK) {
            JSONObject entries = read(file(context, server));
            Snapshot result = new Snapshot(classes.size());
            long now = System.currentTimeMillis();
            for (String name : classes) {
                JSONObject entry = entries.optJSONObject(name);
                JSONObject definition = entry == null ? null : entry.optJSONObject("definition");
                if (definition != null && definition.optJSONObject("input") != null) {
                    try { result.info.put(name, definition); } catch (Exception ignored) {}
                    long age = now - entry.optLong("at", 0);
                    if (age < 0 || age >= FRESH_MS) result.stale.add(name);
                } else result.stale.add(name);
            }
            return result;
        }
    }

    /** Keep cached options on failure. No cache lock is held during HTTP. */
    static Snapshot refresh(Context context, String server, Set<String> classes, boolean force,
                            BooleanSupplier wanted) throws Exception {
        Snapshot before = load(context, server, classes);
        Set<String> needed = force ? classes : before.stale;
        ComfyApiClient api = new ComfyApiClient(server);
        for (String name : needed) {
            if (!wanted.getAsBoolean()) return load(context, server, classes);
            JSONObject response;
            try { response = api.getNodeInfo(name); }
            catch (java.io.FileNotFoundException unsupported) {
                // Older proxies may expose only the aggregate endpoint. Fetch it once.
                if (!wanted.getAsBoolean()) return load(context, server, classes);
                response = api.getObjectInfo();
                if (wanted.getAsBoolean()) save(context, server, classes, response);
                return load(context, server, classes);
            }
            if (wanted.getAsBoolean()) save(context, server, java.util.Collections.singleton(name), response);
        }
        return load(context, server, classes);
    }

    private static void save(Context context, String server, Set<String> names, JSONObject response) throws Exception {
        synchronized (DISK_LOCK) {
            File path = file(context, server);
            JSONObject entries = read(path);
            for (String name : names) {
                JSONObject node = response.optJSONObject(name);
                JSONObject input = node == null ? null : node.optJSONObject("input");
                // An empty/unknown class response must not erase a usable offline definition.
                if (input == null) {
                    JSONObject previous = entries.optJSONObject(name);
                    if (previous != null) previous.put("at", 0);
                    continue;
                }
                JSONObject compact = new JSONObject().put("input", input);
                entries.put(name, new JSONObject().put("at", System.currentTimeMillis()).put("definition", compact));
            }
            byte[] bytes = entries.toString().getBytes(StandardCharsets.UTF_8);
            // Evict the oldest definitions instead of accumulating an entire server schema.
            while (bytes.length > MAX_BYTES && entries.length() > 0) {
                String oldest = null; long at = Long.MAX_VALUE;
                Iterator<String> keys = entries.keys();
                while (keys.hasNext()) {
                    String key = keys.next(); long value = entries.getJSONObject(key).optLong("at", 0);
                    if (oldest == null || value < at) { oldest = key; at = value; }
                }
                entries.remove(oldest);
                bytes = entries.toString().getBytes(StandardCharsets.UTF_8);
            }
            AtomicFile atomic = new AtomicFile(path);
            FileOutputStream out = null;
            try { out = atomic.startWrite(); out.write(bytes); atomic.finishWrite(out); }
            catch (Exception e) { if (out != null) atomic.failWrite(out); throw e; }
            File[] files = path.getParentFile().listFiles((dir, name) -> name.endsWith(".json"));
            if (files != null && files.length > 8) {
                java.util.Arrays.sort(files, java.util.Comparator.comparingLong(File::lastModified));
                int excess = files.length - 8;
                for (File f : files) if (excess > 0 && !f.equals(path)) { if (f.delete()) excess--; }
            }
        }
    }

    static File file(Context context, String server) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                    ComfyApiClient.normalizeBase(server).getBytes(StandardCharsets.UTF_8));
            StringBuilder key = new StringBuilder();
            for (byte b : digest) key.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
            File dir = new File(context.getCacheDir(), "parameter-metadata-v1");
            if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) throw new IllegalStateException("无法创建参数缓存");
            return new File(dir, key + ".json");
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static JSONObject read(File file) {
        if (file.length() > MAX_BYTES) return new JSONObject();
        try { return new JSONObject(new String(new AtomicFile(file).readFully(), StandardCharsets.UTF_8)); }
        catch (Exception ignored) { return new JSONObject(); }
    }
}
