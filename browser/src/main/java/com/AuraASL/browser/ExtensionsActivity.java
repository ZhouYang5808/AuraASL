package com.AuraASL.browser;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/** 扩展管理页：安装 zip/crx/xpi、启停、卸载、查看隔离注入与 DNR 状态。 */
public class ExtensionsActivity extends Activity {
    private static final int BG = 0xFF0F1319;
    private static final int CARD = 0xFF141A24;
    private static final int TEXT = 0xFFE6EDF3;
    private static final int MUTED = 0xFF8FA3BD;
    private static final int ACCENT = 0xFF7FB6FF;
    private static final int REQ_PICK = 41;
    private static final int MAX_PACKAGE_BYTES = 32 * 1024 * 1024;

    private ExtensionRuntime runtime;
    private TextView statusView;
    private LinearLayout listContainer;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        runtime = BrowserApp.core().getExtensions();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setFitsSystemWindows(true);
        root.setPadding(dp(14), dp(12), dp(14), dp(8));
        setContentView(root);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("扩展");
        title.setTextColor(TEXT);
        title.setTextSize(20);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView back = new TextView(this);
        back.setText("返回");
        back.setTextColor(TEXT);
        back.setTextSize(13);
        back.setGravity(Gravity.CENTER);
        GradientDrawable bbg = new GradientDrawable();
        bbg.setColor(0xFF2A3342);
        bbg.setCornerRadius(dp(18));
        back.setBackground(bbg);
        back.setPadding(dp(14), dp(6), dp(14), dp(6));
        back.setOnClickListener(v -> finish());
        header.addView(back);

        statusView = new TextView(this);
        statusView.setTextColor(MUTED);
        statusView.setTextSize(12);
        statusView.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(8);
        slp.bottomMargin = dp(8);
        root.addView(statusView, slp);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(actions, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView pick = pill("选择扩展包（zip / crx / xpi）", 0xFF2B6FD6, TEXT, 13);
        pick.setOnClickListener(v -> pickPackage());
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(0, dp(40), 1.35f);
        plp.rightMargin = dp(8);
        actions.addView(pick, plp);

        TextView sample = pill("安装示例扩展", 0xFF2A3342, TEXT, 13);
        sample.setOnClickListener(v -> installSample());
        actions.addView(sample, new LinearLayout.LayoutParams(0, dp(40), 1f));

        TextView hint = new TextView(this);
        hint.setText("支持 MV2 / MV3 的常见子集：内容脚本（隔离世界）、后台脚本 / service worker、"
                + "storage、runtime 消息、tabs 基础、DNR 静态规则（block / allow / redirect / modifyHeaders）。"
                + "扩展页面（popup / options）、scripting、tabs.sendMessage 暂未支持。");
        hint.setTextColor(0xFF6B7788);
        hint.setTextSize(11);
        hint.setLineSpacing(dp(1), 1f);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = dp(8);
        hlp.bottomMargin = dp(6);
        root.addView(hint, hlp);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listContainer, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        if (runtime == null) return;
        statusView.setText(runtime.statusText());
        listContainer.removeAllViews();
        List<ExtensionStore.Installed> list = runtime.allInstalled();
        if (list.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("尚未安装扩展。\n\n可点「选择扩展包」从下载目录选 ZIP / CRX / XPI；"
                    + "或点「安装示例扩展」后访问 https://example.com ，页面右下角会出现"
                    + "「AuraASL 示例扩展已注入 · 后台回复 pong」徽标。");
            empty.setTextColor(MUTED);
            empty.setTextSize(13);
            empty.setLineSpacing(dp(3), 1f);
            empty.setPadding(dp(4), dp(18), dp(4), dp(8));
            listContainer.addView(empty);
            return;
        }
        for (ExtensionStore.Installed inst : list) {
            listContainer.addView(buildCard(inst));
        }
    }

    private ViewGroup buildCard(final ExtensionStore.Installed inst) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), 0xFF232C3A);
        card.setBackground(bg);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.bottomMargin = dp(10);
        card.setLayoutParams(clp);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(top, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView name = new TextView(this);
        name.setText(inst.manifest.name);
        name.setTextColor(TEXT);
        name.setTextSize(16);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        top.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView state = new TextView(this);
        state.setText(inst.enabled ? "已启用" : "已停用");
        state.setTextColor(inst.enabled ? 0xFF7CE0A3 : 0xFFB0B8C4);
        state.setTextSize(12);
        top.addView(state);

        TextView meta = new TextView(this);
        meta.setText("v" + inst.manifest.version + " · MV" + inst.manifest.manifestVersion
                + " · " + inst.id);
        meta.setTextColor(MUTED);
        meta.setTextSize(11);
        meta.setPadding(0, dp(4), 0, dp(2));
        card.addView(meta);

        StringBuilder details = new StringBuilder();
        if (inst.manifest.description != null && !inst.manifest.description.isEmpty()) {
            details.append(inst.manifest.description).append('\n');
        }
        details.append("内容脚本 ").append(inst.manifest.contentScripts.size()).append(" 组");
        if (inst.manifest.background != null && inst.manifest.background.hasBackground()) {
            details.append(" · 后台 ").append(inst.manifest.background.entry());
        }
        if (!inst.manifest.ruleResources.isEmpty()) {
            details.append(" · DNR 规则集 ").append(inst.manifest.ruleResources.size()).append(" 个");
        }
        if (!inst.manifest.permissions.isEmpty()) {
            details.append("\n声明权限：").append(join(inst.manifest.permissions));
        }
        if (!inst.manifest.hostPermissions.isEmpty()) {
            details.append("\n站点权限：").append(join(inst.manifest.hostPermissions));
        }
        TextView detail = new TextView(this);
        detail.setText(details.toString());
        detail.setTextColor(MUTED);
        detail.setTextSize(12);
        detail.setLineSpacing(dp(2), 1f);
        detail.setPadding(0, dp(4), 0, dp(8));
        card.addView(detail);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        card.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView toggle = pill(inst.enabled ? "停用" : "启用", 0xFF2A3342, TEXT, 13);
        toggle.setOnClickListener(v -> {
            runtime.setEnabled(inst.id, !inst.enabled);
            refresh();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(36), 1f);
        lp.rightMargin = dp(8);
        row.addView(toggle, lp);

        TextView remove = pill("卸载", 0xFF7A2B2B, 0xFFFFD6D6, 13);
        remove.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("卸载扩展")
                .setMessage("确定卸载「" + inst.manifest.name + "」？其存储数据也会一起删除。")
                .setPositiveButton("卸载", (d, w) -> {
                    runtime.uninstall(inst.id);
                    refresh();
                })
                .setNegativeButton("取消", null)
                .show());
        row.addView(remove, new LinearLayout.LayoutParams(0, dp(36), 1f));

        return card;
    }

    private static String join(List<String> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    private void pickPackage() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                    "application/zip", "application/x-zip-compressed", "application/octet-stream",
                    "application/x-chrome-extension", "application/x-xpinstall"});
            startActivityForResult(i, REQ_PICK);
        } catch (Throwable t) {
            Toast.makeText(this, "无法打开文件选择器：" + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null) return;
        final Uri uri = data.getData();
        if (uri == null) return;
        final byte[] bytes;
        try {
            bytes = readUri(uri);
        } catch (Exception e) {
            new AlertDialog.Builder(this).setTitle("读取失败")
                    .setMessage(e.getMessage() == null ? String.valueOf(e) : e.getMessage())
                    .setPositiveButton("知道了", null).show();
            return;
        }
        final ExtensionPackage pkg;
        try {
            pkg = ExtensionPackage.parse(bytes);
        } catch (IllegalArgumentException e) {
            new AlertDialog.Builder(this).setTitle("不是有效的扩展包")
                    .setMessage(e.getMessage())
                    .setPositiveButton("知道了", null).show();
            return;
        }
        StringBuilder msg = new StringBuilder();
        msg.append("名称：").append(pkg.manifest.name).append("\n版本：").append(pkg.manifest.version)
                .append("\nID：").append(pkg.manifest.id).append("\n\n");
        if (pkg.manifest.description != null && !pkg.manifest.description.isEmpty()) {
            msg.append(pkg.manifest.description).append("\n\n");
        }
        boolean anyPerm = !pkg.manifest.permissions.isEmpty() || !pkg.manifest.hostPermissions.isEmpty();
        msg.append("权限：").append(anyPerm
                ? join(pkg.manifest.permissions) + " " + join(pkg.manifest.hostPermissions) : "无");
        msg.append("\n\n扩展会在网页隔离世界中运行脚本，并按 DNR 规则改写网络请求。请只安装你信任的来源。");
        new AlertDialog.Builder(this)
                .setTitle("安装扩展")
                .setMessage(msg.toString())
                .setPositiveButton("安装", (d, w) -> installBytes(bytes))
                .setNegativeButton("取消", null)
                .show();
    }

    private byte[] readUri(Uri uri) throws IOException {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("无法打开所选文件");
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (bos.size() + n > MAX_PACKAGE_BYTES) throw new IOException("扩展包超过 32MB 限制");
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }
    }

    private void installBytes(byte[] bytes) {
        try {
            ExtensionStore.Installed inst = runtime.installPackage(bytes);
            Toast.makeText(this, "已安装：" + inst.manifest.name, Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            new AlertDialog.Builder(this).setTitle("安装失败")
                    .setMessage(e.getMessage() == null ? String.valueOf(e) : e.getMessage())
                    .setPositiveButton("知道了", null).show();
        }
        refresh();
    }

    private void installSample() {
        try {
            ExtensionStore.Installed inst = runtime.installSample();
            Toast.makeText(this, "已安装：" + inst.manifest.name, Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            new AlertDialog.Builder(this).setTitle("安装失败")
                    .setMessage(e.getMessage() == null ? String.valueOf(e) : e.getMessage())
                    .setPositiveButton("知道了", null).show();
        }
        refresh();
    }

    private TextView pill(String text, int color, int textColor, int size) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextColor(textColor);
        v.setTextSize(size);
        v.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(18));
        v.setBackground(bg);
        return v;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
