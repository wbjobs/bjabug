package com.github.catvod.net;

import android.text.TextUtils;

import com.github.catvod.crawler.SpiderDebug;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import okhttp3.Cookie;
import okhttp3.CookieJar;
import okhttp3.HttpUrl;

public class OkCookieJar implements CookieJar {

    private static volatile CookieProvider provider;

    public interface CookieProvider {
        String get(String url);
        void set(String url, String cookie);
    }

    public static void setProvider(CookieProvider provider) {
        OkCookieJar.provider = provider;
    }

    @Override
    public void saveFromResponse(HttpUrl url, List<Cookie> cookies) {
        if (cookies == null || cookies.isEmpty()) return;
        StringBuilder builder = new StringBuilder();
        for (Cookie cookie : cookies) {
            if (cookie == null) continue;
            if (builder.length() > 0) builder.append("; ");
            builder.append(cookie.name()).append('=').append(cookie.value());
        }
        String value = builder.toString();
        if (TextUtils.isEmpty(value)) return;
        CookieStore.save(url, value);
        if (provider != null) {
            try {
                provider.set(url.toString(), value);
            } catch (Throwable e) {
                SpiderDebug.log("cookie-jar", "provider set failed url=%s error=%s", url, e.getMessage());
            }
        }
    }

    @Override
    public List<Cookie> loadForRequest(HttpUrl url) {
        Map<String, Cookie> dedup = new LinkedHashMap<>();
        // Load from in-memory CookieStore first (lower priority)
        String stored = CookieStore.get(url.host());
        parseCookies(url, stored, dedup);
        // Load from provider (CookieManager/WebView) — overrides CookieStore
        if (provider != null) {
            try {
                String provided = provider.get(url.toString());
                if (!TextUtils.isEmpty(provided)) parseCookies(url, provided, dedup);
            } catch (Throwable e) {
                SpiderDebug.log("cookie-jar", "provider get failed url=%s error=%s", url, e.getMessage());
            }
        }
        return new ArrayList<>(dedup.values());
    }

    private void parseCookies(HttpUrl url, String cookieStr, Map<String, Cookie> out) {
        if (TextUtils.isEmpty(cookieStr)) return;
        for (String part : cookieStr.split(";")) {
            String item = part.trim();
            if (item.isEmpty() || !item.contains("=")) continue;
            String[] pair = item.split("=", 2);
            String name = pair[0].trim();
            String value = pair.length > 1 ? pair[1].trim() : "";
            if (name.isEmpty()) continue;
            try {
                Cookie cookie = new Cookie.Builder()
                        .name(name)
                        .value(value)
                        .domain(url.host())
                        .path("/")
                        .build();
                out.put(name, cookie);
            } catch (Throwable ignored) {
            }
        }
    }
}
