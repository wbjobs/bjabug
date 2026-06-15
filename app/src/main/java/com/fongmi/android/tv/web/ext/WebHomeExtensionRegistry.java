package com.fongmi.android.tv.web.ext;

import android.content.SharedPreferences;
import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.bean.Site;
import com.fongmi.android.tv.setting.Setting;
import com.fongmi.android.tv.web.ext.WebHomeExtensionResolver.Node;
import com.fongmi.android.tv.web.ext.WebHomeExtensionResolver.Resolution;
import com.fongmi.android.tv.web.ext.WebHomeExtensionResolver.StatusReason;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.Prefers;
import com.github.catvod.utils.Util;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Registry of WebHome userscript-style extensions injected into the home WebView.
 *
 * <p>State is published as an immutable {@link Generation}. Every mutating path — site switch
 * ({@link #prepare}), global source change ({@link #setGlobalSources}) and refresh / enable-disable
 * ({@link #refresh}, {@link #setExtensionEnabled}) — produces one internally-consistent generation
 * and publishes it atomically. Loads run single-flight on {@link #loader} and are tagged with a
 * generation token via {@link #generation}; a load whose token is stale when it finishes is dropped
 * (its work is superseded), so {@code matched}/{@code ready} counts, per-extension status and the
 * injected list can never drift apart or bleed across sites.
 *
 * <p>The ordering / dependency algorithm is delegated to the pure {@link WebHomeExtensionResolver};
 * telemetry (inject timestamps, script logs, immediate enable/disable feedback) lives in a separate
 * {@link #runtime} map and never touches the immutable generation.
 */
public class WebHomeExtensionRegistry {

    private static final WebHomeExtensionRegistry INSTANCE = new WebHomeExtensionRegistry();
    private static final String PREF_ENABLED = "web_home_ext_enabled_";
    private static final int SITE_ORDER_BASE = 10000;
    private static final int USER_ORDER_BASE = 20000;

    private final List<String> events;
    private final Object lock;
    private final ExecutorService loader;
    private final AtomicInteger generation;
    private final Map<String, Runtime> runtime;

    private volatile Generation current;

    private JsonElement globalSources;
    private String globalBaseUrl;
    private String globalSignature;
    private String cachedGlobalSignature;
    private List<WebHomeExtension> cachedGlobalExtensions;

    private WebHomeExtensionRegistry() {
        this.events = new ArrayList<>();
        this.lock = new Object();
        this.loader = Executors.newSingleThreadExecutor();
        this.generation = new AtomicInteger();
        this.runtime = new ConcurrentHashMap<>();
        this.current = Generation.empty();
        this.globalBaseUrl = "";
        this.globalSignature = "";
        this.cachedGlobalSignature = "";
        this.cachedGlobalExtensions = Collections.emptyList();
    }

    public static WebHomeExtensionRegistry get() {
        return INSTANCE;
    }

    public void setGlobalSources(JsonElement sources, String baseUrl) {
        String signature = (sources == null || sources.isJsonNull() ? "" : sources.toString()) + "@" + (baseUrl == null ? "" : baseUrl);
        synchronized (lock) {
            if (signature.equals(globalSignature)) return;
            globalSources = sources == null || sources.isJsonNull() ? null : sources.deepCopy();
            globalBaseUrl = baseUrl == null ? "" : baseUrl;
            globalSignature = signature;
            cachedGlobalSignature = "";
            cachedGlobalExtensions = Collections.emptyList();
            generation.incrementAndGet();
            current = Generation.empty();
            event("sources updated");
        }
    }

    public void prepare(Site site, Runnable callback) {
        if (site == null || site.isEmpty()) {
            if (callback != null) App.post(callback);
            return;
        }
        String siteKey = site.getKey();
        if (!Setting.isWebHomeExtension()) {
            publishIfCurrent(generation.get(), Generation.empty(siteKey));
            if (callback != null) App.post(callback);
            return;
        }
        if (!hasGlobalSources() && WebHomeExtensionSourceStore.enabledCount() == 0 && isEmpty(site.getExtensions())) {
            publishIfCurrent(generation.get(), Generation.empty(siteKey));
            if (callback != null) App.post(callback);
            return;
        }
        int token = generation.get();
        loader.submit(() -> {
            try {
                Generation g = compute(site);
                publishIfCurrent(token, g);
                SpiderDebug.log("webhome-ext", "prepared site=%s matched=%s ready=%s", siteKey, g.matchedCount, g.readyCount);
            } catch (Throwable e) {
                publishIfCurrent(token, Generation.empty(siteKey));
                event("prepare failed " + e.getMessage());
                SpiderDebug.log("webhome-ext", "prepare failed site=%s error=%s", siteKey, e.getMessage());
            } finally {
                if (callback != null) App.post(callback);
            }
        });
    }

    public void refresh(Site site, Runnable callback) {
        generation.incrementAndGet();
        synchronized (lock) {
            cachedGlobalSignature = "";
            cachedGlobalExtensions = Collections.emptyList();
        }
        prepare(site == null || site.isEmpty() ? VodConfig.get().getHome() : site, callback);
    }

    public List<WebHomeExtension> get(String siteKey) {
        if (!Setting.isWebHomeExtension()) return Collections.emptyList();
        Generation g = current;
        return g.siteKey.equals(siteKey) ? g.ready : Collections.emptyList();
    }

    public void clear() {
        synchronized (lock) {
            generation.incrementAndGet();
            current = Generation.empty();
            cachedGlobalSignature = "";
            cachedGlobalExtensions = Collections.emptyList();
            events.clear();
            event("cache cleared");
        }
        runtime.clear();
        Path.clear(Path.cache("webhome_ext"));
    }

    public void setExtensionEnabled(String id, boolean enabled) {
        if (TextUtils.isEmpty(id)) return;
        Prefers.put(prefKey(id), enabled);
        Runtime r = runtime(id);
        r.overlayStatus = enabled ? "enabled" : "disabled";
        r.overlayReason = "";
        r.overlayAt = System.currentTimeMillis();
        generation.incrementAndGet();
        event((enabled ? "enabled " : "disabled ") + id);
    }

    public boolean isExtensionEnabled(WebHomeExtension extension) {
        SharedPreferences prefers = Prefers.getPrefers();
        String key = prefKey(extension.getId());
        return prefers.contains(key) ? prefers.getBoolean(key, extension.isDefaultEnabled()) : extension.isDefaultEnabled();
    }

    public Snapshot snapshot() {
        Generation g = current;
        List<Item> items = new ArrayList<>();
        for (LoadState state : g.states.values()) items.add(item(g, state, runtime.get(state.ext.getId())));
        items.sort(Comparator.comparing(Item::sortKey));
        List<String> log;
        synchronized (lock) {
            log = List.copyOf(events);
        }
        return new Snapshot(
                Setting.isWebHomeExtension(),
                g.siteKey,
                g.sourceCount,
                g.installedCount,
                g.matchedCount,
                g.readyCount,
                g.preparedAt,
                List.copyOf(items),
                log
        );
    }

    public void recordInject(WebHomeExtension extension, String siteKey, String targetRunAt) {
        Runtime r = runtime(extension.getId());
        r.injectedSiteKey = siteKey == null ? "" : siteKey;
        r.injectedRunAt = targetRunAt == null ? "" : targetRunAt;
        r.lastInjectAt = System.currentTimeMillis();
        event("inject " + extension.getId() + " " + targetRunAt);
    }

    public void recordScriptLog(JsonObject payload) {
        String message = payload == null ? "" : safeString(payload, "message");
        String id = "";
        if (payload != null && payload.has("data") && payload.get("data").isJsonObject()) id = safeString(payload.getAsJsonObject("data"), "id");
        if (TextUtils.isEmpty(id)) id = payload == null ? "" : safeString(payload, "id");
        if (TextUtils.isEmpty(id)) {
            event("script " + message);
            return;
        }
        Runtime r = runtime(id);
        r.lastLog = message;
        r.lastLogAt = System.currentTimeMillis();
        event("script " + id + " " + message);
    }

    private void publishIfCurrent(int token, Generation g) {
        synchronized (lock) {
            if (generation.get() == token) current = g;
        }
    }

    private Generation compute(Site site) {
        String siteKey = site.getKey();
        List<WebHomeExtension> all = new ArrayList<>();
        all.addAll(loadGlobalExtensions());
        all.addAll(loadSiteExtensions(site));
        all.addAll(loadUserExtensions(site));

        List<WebHomeExtension> deduped = dedupe(all);
        Map<String, WebHomeExtension> byId = new LinkedHashMap<>();
        for (WebHomeExtension extension : deduped) byId.put(extension.getId(), extension);

        List<Node> nodes = new ArrayList<>();
        for (WebHomeExtension extension : deduped) nodes.add(new ExtNode(extension));
        Resolution resolution = WebHomeExtensionResolver.resolve(nodes, siteKey);

        List<WebHomeExtension> ready = new ArrayList<>();
        for (Node node : resolution.ready) ready.add(((ExtNode) node).ext);

        Map<String, LoadState> states = new LinkedHashMap<>();
        for (Map.Entry<String, StatusReason> entry : resolution.states.entrySet()) {
            WebHomeExtension extension = byId.get(entry.getKey());
            if (extension == null) continue;
            states.put(entry.getKey(), new LoadState(extension, entry.getValue().status, entry.getValue().reason));
        }

        return new Generation(siteKey, sourceCount(site), byId.size(), resolution.matchedCount, resolution.readyCount, System.currentTimeMillis(), List.copyOf(ready), Collections.unmodifiableMap(states));
    }

    private List<WebHomeExtension> loadGlobalExtensions() {
        JsonElement sources;
        String baseUrl;
        String signature;
        synchronized (lock) {
            signature = globalSignature;
            baseUrl = globalBaseUrl;
            sources = globalSources == null ? null : globalSources.deepCopy();
            if (cachedGlobalSignature.equals(signature)) return new ArrayList<>(cachedGlobalExtensions);
        }
        if (isEmpty(sources)) {
            synchronized (lock) {
                if (globalSignature.equals(signature)) {
                    cachedGlobalSignature = signature;
                    cachedGlobalExtensions = Collections.emptyList();
                }
            }
            return Collections.emptyList();
        }
        List<WebHomeExtension> result = new ArrayList<>();
        Order order = new Order(0);
        for (JsonElement element : elements(sources)) loadElement(result, element, "", baseUrl, false, false, order);
        synchronized (lock) {
            if (globalSignature.equals(signature)) {
                cachedGlobalSignature = signature;
                cachedGlobalExtensions = List.copyOf(result);
                event("global loaded " + result.size());
            }
        }
        return result;
    }

    private List<WebHomeExtension> loadSiteExtensions(Site site) {
        List<WebHomeExtension> result = new ArrayList<>();
        Order order = new Order(SITE_ORDER_BASE);
        for (JsonElement element : elements(site.getExtensions())) loadElement(result, element, site.getKey(), VodConfig.getUrl(), true, true, order);
        return result;
    }

    private List<WebHomeExtension> loadUserExtensions(Site site) {
        List<WebHomeExtension> result = new ArrayList<>();
        Order order = new Order(USER_ORDER_BASE);
        for (WebHomeExtensionSourceStore.Entry entry : WebHomeExtensionSourceStore.enabledEntries()) {
            try {
                if (!entry.matches(site.getKey())) continue;
                loadElement(result, WebHomeExtensionSourceStore.parse(entry.getRaw()), site.getKey(), "", true, true, order);
            } catch (Throwable e) {
                event("user source skipped " + e.getMessage());
                SpiderDebug.log("webhome-ext", "user source skipped id=%s site=%s error=%s", entry.getId(), site.getKey(), e.getMessage());
            }
        }
        return result;
    }

    private void loadElement(List<WebHomeExtension> result, JsonElement element, String siteKey, String baseUrl, boolean siteScoped, boolean defaultEnabled, Order order) {
        try {
            if (element == null || element.isJsonNull()) return;
            if (element.isJsonPrimitive()) {
                loadRemote(result, element.getAsString(), siteKey, baseUrl, siteScoped, defaultEnabled, null, order);
                return;
            }
            if (!element.isJsonObject()) return;
            JsonObject object = element.getAsJsonObject();
            if (object.has("extensions")) {
                for (JsonElement item : elements(object.get("extensions"))) loadElement(result, item, siteKey, baseUrl, siteScoped, defaultEnabled(object, defaultEnabled), order);
                return;
            }
            boolean enabled = defaultEnabled(object, defaultEnabled);
            String manifestUrl = first(object, "manifestUrl", "manifest", "sourceUrl", "url");
            if (!TextUtils.isEmpty(manifestUrl) && !hasEntryScript(object)) {
                loadRemote(result, manifestUrl, siteKey, baseUrl, siteScoped, enabled, object, order);
                return;
            }
            add(result, WebHomeExtension.from(object, siteKey, "", baseUrl, siteScoped, enabled, order.next()));
        } catch (Throwable e) {
            event("load failed " + e.getMessage());
            SpiderDebug.log("webhome-ext", "load failed site=%s order=%s error=%s", siteKey, order.value, e.getMessage());
        }
    }

    private void loadRemote(List<WebHomeExtension> result, String url, String siteKey, String baseUrl, boolean siteScoped, boolean defaultEnabled, JsonObject wrapper, Order order) {
        String sourceUrl = WebHomeExtension.resolve(baseUrl, url == null ? "" : url.trim());
        if (TextUtils.isEmpty(sourceUrl)) return;
        JsonElement element = WebHomeExtension.isScriptUrl(sourceUrl) ? null : WebHomeExtension.json(sourceUrl);
        if (element != null && element.isJsonArray()) {
            for (JsonElement item : elements(element)) loadElement(result, item, siteKey, sourceUrl, siteScoped, defaultEnabled, order);
            return;
        }
        JsonObject object = element != null && element.isJsonObject() ? element.getAsJsonObject() : new JsonObject();
        if (object.has("extensions")) {
            for (JsonElement item : elements(object.get("extensions"))) loadElement(result, item, siteKey, sourceUrl, siteScoped, defaultEnabled, order);
            return;
        }
        if (object.size() == 0 && WebHomeExtension.isScriptUrl(sourceUrl)) {
            object.addProperty("id", "remote_" + Integer.toHexString(sourceUrl.hashCode()));
            object.addProperty("name", sourceUrl.substring(sourceUrl.lastIndexOf('/') + 1));
            JsonArray js = new JsonArray();
            js.add(sourceUrl);
            object.add("js", js);
        }
        object = merge(object, wrapper);
        add(result, WebHomeExtension.from(object, siteKey, sourceUrl, sourceUrl, siteScoped, defaultEnabled, order.next()));
    }

    private JsonObject merge(JsonObject manifest, JsonObject wrapper) {
        JsonObject result = manifest == null ? new JsonObject() : manifest.deepCopy();
        if (wrapper == null) return result;
        for (Map.Entry<String, JsonElement> entry : wrapper.entrySet()) {
            String key = entry.getKey();
            if ("manifestUrl".equals(key) || "manifest".equals(key) || "sourceUrl".equals(key) || "url".equals(key)) continue;
            result.add(key, entry.getValue().deepCopy());
        }
        return result;
    }

    private List<WebHomeExtension> dedupe(List<WebHomeExtension> extensions) {
        LinkedHashMap<String, WebHomeExtension> map = new LinkedHashMap<>();
        for (WebHomeExtension extension : extensions) if (extension != null) map.put(extension.getId(), extension);
        return new ArrayList<>(map.values());
    }

    private void add(List<WebHomeExtension> result, WebHomeExtension extension) {
        if (extension != null) result.add(extension);
    }

    private boolean hasEntryScript(JsonObject object) {
        return object.has("js") || object.has("code");
    }

    private boolean defaultEnabled(JsonObject object, boolean fallback) {
        try {
            if (object.has("disabled") && object.get("disabled").isJsonPrimitive() && object.get("disabled").getAsBoolean()) return false;
            if (object.has("enabled") && object.get("enabled").isJsonPrimitive()) return object.get("enabled").getAsBoolean();
        } catch (Throwable ignored) {
        }
        return fallback;
    }

    private boolean hasGlobalSources() {
        synchronized (lock) {
            return !isEmpty(globalSources);
        }
    }

    private boolean isEmpty(JsonElement element) {
        if (element == null || element.isJsonNull()) return true;
        if (element.isJsonArray()) return element.getAsJsonArray().isEmpty();
        if (element.isJsonPrimitive()) return TextUtils.isEmpty(element.getAsString().trim());
        return false;
    }

    private List<JsonElement> elements(JsonElement element) {
        List<JsonElement> result = new ArrayList<>();
        if (element == null || element.isJsonNull()) return result;
        if (element.isJsonArray()) {
            for (JsonElement item : element.getAsJsonArray()) result.add(item);
        } else {
            result.add(element);
        }
        return result;
    }

    private String first(JsonObject object, String... keys) {
        for (String key : keys) {
            if (!object.has(key) || !object.get(key).isJsonPrimitive()) continue;
            String value = object.get(key).getAsString().trim();
            if (!TextUtils.isEmpty(value)) return value;
        }
        return "";
    }

    private String safeString(JsonObject object, String key) {
        try {
            return object.getAsJsonPrimitive(key).getAsString().trim();
        } catch (Throwable e) {
            return "";
        }
    }

    private int sourceCount(Site site) {
        int global;
        synchronized (lock) {
            global = elements(globalSources).size();
        }
        return WebHomeExtensionSourceStore.enabledCount(site.getKey()) + global + elements(site.getExtensions()).size();
    }

    private Runtime runtime(String id) {
        return runtime.computeIfAbsent(id, key -> new Runtime());
    }

    private Item item(Generation g, LoadState state, Runtime r) {
        WebHomeExtension extension = state.ext;
        String status = state.status;
        String reason = state.reason;
        long time = g.preparedAt;
        if (r != null) {
            if (r.lastInjectAt >= time && r.injectedSiteKey.equals(g.siteKey)) {
                status = "injected";
                reason = r.injectedRunAt;
                time = r.lastInjectAt;
            }
            if (r.overlayAt >= time && !TextUtils.isEmpty(r.overlayStatus)) {
                status = r.overlayStatus;
                reason = r.overlayReason;
            }
        }
        return new Item(extension, isExtensionEnabled(extension), g.siteKey, status, reason,
                r == null ? "" : r.lastLog, r == null ? 0 : r.lastInjectAt, r == null ? 0 : r.lastLogAt);
    }

    private String prefKey(String id) {
        return PREF_ENABLED + Util.md5(id);
    }

    private void event(String message) {
        synchronized (lock) {
            events.add(System.currentTimeMillis() + " " + message);
            while (events.size() > 60) events.remove(0);
        }
        SpiderDebug.log("webhome-ext", message);
    }

    private final class ExtNode implements Node {
        private final WebHomeExtension ext;

        private ExtNode(WebHomeExtension ext) {
            this.ext = ext;
        }

        @Override
        public String id() {
            return ext.getId();
        }

        @Override
        public int runAtOrder() {
            return ext.getRunAtOrder();
        }

        @Override
        public int order() {
            return ext.getOrder();
        }

        @Override
        public List<String> depends() {
            return ext.getDepends();
        }

        @Override
        public boolean matches(String siteKey) {
            return ext.matches(siteKey);
        }

        @Override
        public boolean enabled() {
            return isExtensionEnabled(ext);
        }

        @Override
        public String version() {
            return ext.getVersion();
        }
    }

    private static class Order {
        private int value;

        private Order(int value) {
            this.value = value;
        }

        private int next() {
            return value++;
        }
    }

    private static final class Generation {
        private final String siteKey;
        private final int sourceCount;
        private final int installedCount;
        private final int matchedCount;
        private final int readyCount;
        private final long preparedAt;
        private final List<WebHomeExtension> ready;
        private final Map<String, LoadState> states;

        private Generation(String siteKey, int sourceCount, int installedCount, int matchedCount, int readyCount, long preparedAt, List<WebHomeExtension> ready, Map<String, LoadState> states) {
            this.siteKey = siteKey;
            this.sourceCount = sourceCount;
            this.installedCount = installedCount;
            this.matchedCount = matchedCount;
            this.readyCount = readyCount;
            this.preparedAt = preparedAt;
            this.ready = ready;
            this.states = states;
        }

        private static Generation empty() {
            return empty("");
        }

        private static Generation empty(String siteKey) {
            return new Generation(siteKey == null ? "" : siteKey, 0, 0, 0, 0, System.currentTimeMillis(), List.of(), Map.of());
        }
    }

    private static final class LoadState {
        private final WebHomeExtension ext;
        private final String status;
        private final String reason;

        private LoadState(WebHomeExtension ext, String status, String reason) {
            this.ext = ext;
            this.status = status == null ? "" : status;
            this.reason = reason == null ? "" : reason;
        }
    }

    private static final class Runtime {
        private volatile String injectedSiteKey = "";
        private volatile String injectedRunAt = "";
        private volatile String overlayStatus = "";
        private volatile String overlayReason = "";
        private volatile String lastLog = "";
        private volatile long lastInjectAt;
        private volatile long overlayAt;
        private volatile long lastLogAt;
    }

    public static class Snapshot {
        public final boolean enabled;
        public final String siteKey;
        public final int sourceCount;
        public final int installedCount;
        public final int matchedCount;
        public final int readyCount;
        public final long preparedAt;
        public final List<Item> items;
        public final List<String> events;

        private Snapshot(boolean enabled, String siteKey, int sourceCount, int installedCount, int matchedCount, int readyCount, long preparedAt, List<Item> items, List<String> events) {
            this.enabled = enabled;
            this.siteKey = siteKey;
            this.sourceCount = sourceCount;
            this.installedCount = installedCount;
            this.matchedCount = matchedCount;
            this.readyCount = readyCount;
            this.preparedAt = preparedAt;
            this.items = items;
            this.events = events;
        }
    }

    public static class Item {
        public final String id;
        public final String name;
        public final String version;
        public final String sourceUrl;
        public final String updateUrl;
        public final String runAt;
        public final String matchText;
        public final String excludeText;
        public final String dependsText;
        public final String siteKey;
        public final String status;
        public final String reason;
        public final String lastLog;
        public final boolean enabled;
        public final boolean defaultEnabled;
        public final boolean siteScoped;
        public final boolean remote;
        public final long lastInjectAt;
        public final long lastLogAt;

        private Item(WebHomeExtension extension, boolean enabled, String siteKey, String status, String reason, String lastLog, long lastInjectAt, long lastLogAt) {
            this.id = extension.getId();
            this.name = extension.getName();
            this.version = extension.getVersion();
            this.sourceUrl = extension.getSourceUrl();
            this.updateUrl = extension.getUpdateUrl();
            this.runAt = extension.getRunAt();
            this.matchText = extension.matchText();
            this.excludeText = extension.excludeText();
            this.dependsText = extension.dependsText();
            this.enabled = enabled;
            this.defaultEnabled = extension.isDefaultEnabled();
            this.siteScoped = extension.isSiteScoped();
            this.remote = extension.isRemote();
            this.siteKey = siteKey == null ? "" : siteKey;
            this.status = status == null ? "" : status;
            this.reason = reason == null ? "" : reason;
            this.lastLog = lastLog == null ? "" : lastLog;
            this.lastInjectAt = lastInjectAt;
            this.lastLogAt = lastLogAt;
        }

        private String sortKey() {
            return (enabled ? "0" : "1") + "_" + name + "_" + id;
        }
    }
}
