package com.AuraASL.browser;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** 规则的本地存储：未保存时使用 assets 里的默认规则。 */
final class RuleStore {
    private static final String PREF = "aura_browser";
    private static final String KEY = "rules_text";
    private final Context ctx;

    RuleStore(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    static String defaultText(Context ctx) {
        try (InputStream in = ctx.getAssets().open("default_rules.txt")) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    String loadText() {
        SharedPreferences p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        String s = p.getString(KEY, null);
        return s == null ? defaultText(ctx) : s;
    }

    void saveText(String text) {
        RuleEngine.parse(text); // 校验语法，失败抛 IllegalArgumentException
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(KEY, text).apply();
    }

    void resetDefault() {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().remove(KEY).apply();
    }
}
