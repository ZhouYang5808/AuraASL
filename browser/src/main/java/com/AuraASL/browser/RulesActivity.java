package com.AuraASL.browser;

import android.app.Activity;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/** 规则编辑页：查看代理状态、编辑规则文本（保存前校验语法）、恢复默认规则。 */
public class RulesActivity extends Activity {
    private static final int BG = 0xFF0F1319;
    private static final int TEXT = 0xFFE6EDF3;
    private static final int MUTED = 0xFF8FA3BD;

    private EditText editor;
    private TextView status;
    private RuleStore store;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        store = new RuleStore(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setFitsSystemWindows(true);
        root.setPadding(dp(14), dp(14), dp(14), dp(10));
        setContentView(root);

        TextView title = new TextView(this);
        title.setText("规则");
        title.setTextColor(TEXT);
        title.setTextSize(20);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        status = new TextView(this);
        status.setTextColor(MUTED);
        status.setTextSize(12);
        status.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(8);
        slp.bottomMargin = dp(10);
        root.addView(status, slp);

        editor = new EditText(this);
        editor.setText(store.loadText());
        editor.setTypeface(Typeface.MONOSPACE);
        editor.setTextSize(13);
        editor.setTextColor(TEXT);
        editor.setHintTextColor(0xFF6B7788);
        editor.setGravity(Gravity.TOP | Gravity.START);
        editor.setHorizontallyScrolling(false);
        editor.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        editor.setPadding(dp(12), dp(12), dp(12), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF141A24);
        bg.setCornerRadius(dp(10));
        bg.setStroke(dp(1), 0xFF232C3A);
        editor.setBackground(bg);
        root.addView(editor, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(10);
        root.addView(row, rlp);

        TextView save = pill("保存", 0xFF2B6FD6, TEXT);
        save.setOnClickListener(v -> onSave());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(42), 1f);
        lp.rightMargin = dp(8);
        row.addView(save, lp);

        TextView reset = pill("恢复默认", 0xFF2A3342, TEXT);
        reset.setOnClickListener(v -> onReset());
        lp = new LinearLayout.LayoutParams(0, dp(42), 1f);
        lp.rightMargin = dp(8);
        row.addView(reset, lp);

        TextView back = pill("返回", 0xFF2A3342, TEXT);
        back.setOnClickListener(v -> finish());
        row.addView(back, new LinearLayout.LayoutParams(0, dp(42), 1f));
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
    }

    private void refreshStatus() {
        BrowserCore app = BrowserApp.core();
        status.setText(app == null ? "" : app.statusText());
    }

    private void onSave() {
        String text = editor.getText().toString();
        try {
            store.saveText(text);
            BrowserCore app = BrowserApp.core();
            if (app != null) app.reloadRules(text);
            Toast.makeText(this, "已保存，规则立即生效", Toast.LENGTH_SHORT).show();
        } catch (IllegalArgumentException e) {
            Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
        }
        refreshStatus();
    }

    private void onReset() {
        String def = RuleStore.defaultText(this);
        store.resetDefault();
        editor.setText(def);
        BrowserCore app = BrowserApp.core();
        if (app != null) app.reloadRules(def);
        Toast.makeText(this, "已恢复默认规则", Toast.LENGTH_SHORT).show();
        refreshStatus();
    }

    private TextView pill(String text, int color, int textColor) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextColor(textColor);
        v.setTextSize(14);
        v.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(21));
        v.setBackground(bg);
        return v;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
