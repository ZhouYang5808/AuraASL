package android.content;

/** 预览机最小桩：对话框按钮 / 列表点击回调 */
public interface DialogInterface {
    interface OnClickListener {
        void onClick(DialogInterface dialog, int which);
    }
}
