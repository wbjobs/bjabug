package com.fongmi.android.tv.web;

import android.text.TextUtils;
import android.webkit.CookieManager;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import okhttp3.HttpUrl;
import okhttp3.Response;

public class CookieBridge {

    public static String get(String url) {
        try {
            return CookieManager.getInstance().getCookie(url);
        } catch (Throwable e) {
            return "";
        }
    }

    public static String merge(String pageCookie, String storedCookie) {
        Map<String, String> map = new LinkedHashMap<>();
        putCookies(map, storedCookie);
        putCookies(map, pageCookie);
        if (map.isEmpty()) return "";
        StringBuilder builder = new StringBuilder();
        for (Map.Entry<String, String> entry : map.entrySet()) {
            if (builder.length() > 0) builder.append("; ");
            builder.append(entry.getKey()).append('=').append(entry.getValue());
        }
        return builder.toString();
    }

    public static void apply(HttpUrl url, okhttp3.Request.Builder builder, boolean include) {
        if (!include) return;
        String pageCookie = builder.build().header("Cookie");
        String merged = merge(pageCookie, get(url.toString()));
        if (!TextUtils.isEmpty(merged)) builder.header("Cookie", merged);
    }

    public static void set(Response response) {
        if (response == null) return;
        CookieManager manager = CookieManager.getInstance();
        boolean wrote = write(manager, response);
        for (Response prior = response.priorResponse(); prior != null; prior = prior.priorResponse()) wrote |= write(manager, prior);
        if (wrote) manager.flush();
    }

    private static boolean write(CookieManager manager, Response response) {
        int code = response.code();
        if (code == 401 || code == 403) return false;
        List<String> cookies = response.headers().values("Set-Cookie");
        if (cookies.isEmpty()) return false;
        String url = response.request().url().toString();
        for (String cookie : cookies) manager.setCookie(url, cookie);
        return true;
    }

    private static void putCookies(Map<String, String> map, String cookie) {
        if (TextUtils.isEmpty(cookie)) return;
        for (String part : cookie.split(";")) {
            String item = part.trim();
            int index = item.indexOf('=');
            if (index <= 0) continue;
            map.put(item.substring(0, index).trim(), item.substring(index + 1).trim());
        }
    }
}
