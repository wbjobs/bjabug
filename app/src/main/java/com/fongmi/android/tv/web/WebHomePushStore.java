package com.fongmi.android.tv.web;

import android.text.TextUtils;

import com.github.catvod.utils.Json;
import com.google.common.net.HttpHeaders;
import com.google.gson.JsonObject;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class WebHomePushStore {

    private static final Map<String, Spec> SPECS = new ConcurrentHashMap<>();

    public static void put(String url, JsonObject options) {
        if (TextUtils.isEmpty(url) || options == null) return;
        Map<String, String> headers = new HashMap<>(HeaderPolicy.parse(options.get("headers")));
        String referer = Json.safeString(options, "referer");
        if (!TextUtils.isEmpty(referer)) headers.put(HttpHeaders.REFERER, referer);
        boolean includeCookies = "include".equals(Json.safeString(options, "credentials"));
        SPECS.put(url, new Spec(headers, includeCookies));
    }

    public static Map<String, String> headers(String url) {
        Spec spec = SPECS.get(url);
        if (spec == null) return new HashMap<>();
        Map<String, String> result = HeaderPolicy.withDefaultUa(spec.headers);
        if (spec.includeCookies) {
            String merged = CookieBridge.merge(header(result, HttpHeaders.COOKIE), CookieBridge.get(url));
            if (!TextUtils.isEmpty(merged)) {
                result.keySet().removeIf(HttpHeaders.COOKIE::equalsIgnoreCase);
                result.put("Cookie", merged);
            }
        }
        addBrowserCodeHeader(result);
        return result;
    }

    private static void addBrowserCodeHeader(Map<String, String> headers) {
        if (hasHeader(headers, "browser-code")) return;
        String cookie = header(headers, HttpHeaders.COOKIE);
        if (TextUtils.isEmpty(cookie)) return;
        for (String part : cookie.split(";")) {
            String value = part.trim();
            if (!value.startsWith("browser-code=")) continue;
            headers.put("browser-code", value.substring("browser-code=".length()));
            return;
        }
    }

    private static boolean hasHeader(Map<String, String> headers, String name) {
        return headers.keySet().stream().anyMatch(name::equalsIgnoreCase);
    }

    private static String header(Map<String, String> headers, String name) {
        for (Map.Entry<String, String> entry : headers.entrySet()) if (name.equalsIgnoreCase(entry.getKey())) return entry.getValue();
        return "";
    }

    private record Spec(Map<String, String> headers, boolean includeCookies) {
    }
}
