package com.fongmi.android.tv.web;

import android.text.TextUtils;
import android.webkit.CookieManager;

import com.github.catvod.net.CookieStore;
import com.github.catvod.net.OkCookieJar;

import java.util.List;

import okhttp3.Headers;
import okhttp3.HttpUrl;

public class CookieBridge implements OkCookieJar.CookieProvider {

    private static volatile CookieBridge INSTANCE;

    public static CookieBridge get() {
        if (INSTANCE != null) return INSTANCE;
        synchronized (CookieBridge.class) {
            if (INSTANCE == null) INSTANCE = new CookieBridge();
        }
        return INSTANCE;
    }

    public static void register() {
        OkCookieJar.setProvider(get());
    }

    public static String fetchCookie(String url) {
        try {
            return CookieManager.getInstance().getCookie(url);
        } catch (Throwable e) {
            return "";
        }
    }

    public static void set(String url, Headers headers) {
        List<String> cookies = headers.values("Set-Cookie");
        if (cookies.isEmpty()) return;
        CookieManager manager = CookieManager.getInstance();
        StringBuilder builder = new StringBuilder();
        for (String cookie : cookies) {
            manager.setCookie(url, cookie);
            String item = cookie.split(";", 2)[0].trim();
            if (!item.isEmpty()) {
                if (builder.length() > 0) builder.append("; ");
                builder.append(item);
            }
        }
        manager.flush();
        // Also persist to CookieStore so OkHttp requests inherit these cookies
        String value = builder.toString();
        if (!TextUtils.isEmpty(value)) {
            try {
                HttpUrl httpUrl = HttpUrl.parse(url);
                if (httpUrl != null) CookieStore.save(httpUrl, value);
            } catch (Throwable ignored) {
            }
        }
    }

    public static void apply(HttpUrl url, okhttp3.Request.Builder builder, boolean include, boolean hasCookie) {
        if (!include || hasCookie) return;
        String cookie = fetchCookie(url.toString());
        if (!TextUtils.isEmpty(cookie)) {
            builder.header("Cookie", cookie);
            // Sync to CookieStore so subsequent OkHttp requests (e.g. ExoPlayer segments) carry them
            CookieStore.save(url, cookie);
        }
    }

    // CookieProvider implementation

    @Override
    public String get(String url) {
        return fetchCookie(url);
    }

    @Override
    public void set(String url, String cookie) {
        if (TextUtils.isEmpty(url) || TextUtils.isEmpty(cookie)) return;
        try {
            CookieManager manager = CookieManager.getInstance();
            for (String part : cookie.split(";")) {
                String item = part.trim();
                if (!item.isEmpty()) manager.setCookie(url, item);
            }
            manager.flush();
        } catch (Throwable ignored) {
        }
    }
}
