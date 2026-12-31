package android.app;

import android.content.Context;
import android.content.DialogInterface;

/** 预览机最小桩：记录「打开方式」对话框内容，不真正弹窗 */
public class AlertDialog {
    public String title;
    public String message;
    public CharSequence[] items;
    public CharSequence negative;
    public DialogInterface.OnClickListener itemsListener;

    public static class Builder {
        private final AlertDialog dialog = new AlertDialog();

        public Builder(Context context, int theme) {
        }

        public Builder setTitle(CharSequence title) {
            dialog.title = title == null ? null : title.toString();
            return this;
        }

        public Builder setMessage(CharSequence message) {
            dialog.message = message == null ? null : message.toString();
            return this;
        }

        public Builder setItems(CharSequence[] items, DialogInterface.OnClickListener listener) {
            dialog.items = items;
            dialog.itemsListener = listener;
            return this;
        }

        public Builder setNegativeButton(CharSequence text, DialogInterface.OnClickListener listener) {
            dialog.negative = text;
            return this;
        }

        public AlertDialog show() {
            return dialog;
        }

        public AlertDialog create() {
            return dialog;
        }
    }
}
