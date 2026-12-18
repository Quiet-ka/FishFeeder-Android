package com.fishfeeder.app;

import android.content.Context;
import android.graphics.Rect;
import android.util.AttributeSet;
import android.view.View;
import android.widget.EditText;
import android.widget.ScrollView;

/**
 * 普通 ScrollView 有两个「自动滚动」的毛病：
 * 1. 子控件（按钮）一旦拿到焦点，ScrollView 会自动滚过去把它露出来；
 * 2. 子控件请求把某块区域滚进可视区（例如焦点恢复、弹窗关闭后）也会自动滚。
 * 在手机上就表现为：点一下按钮，页面自己跳到别的位置。
 *
 * 这里把这两种自动滚动都关掉，页面只跟随手指滑动；
 * 只有输入框（EditText）拿焦点时保留系统默认行为，方便打字时输入框不被键盘挡住。
 */
public class NoJumpScrollView extends ScrollView {

    public NoJumpScrollView(Context context) {
        super(context);
    }

    public NoJumpScrollView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public NoJumpScrollView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    @Override
    public void requestChildFocus(View child, View focused) {
        if (focused instanceof EditText) {
            super.requestChildFocus(child, focused);
            return;
        }
        /* 按钮等普通控件拿到焦点时：不调用 ScrollView 的滚动逻辑，
         * 只把焦点事件向上转给父容器，避免页面自己跳走 */
        if (getParent() != null) {
            getParent().requestChildFocus(this, focused);
        }
    }

    @Override
    public boolean requestChildRectangleOnScreen(View child, Rect rectangle, boolean immediate) {
        /* 子控件要求「把这块区域滚进屏幕」时不响应，页面只跟手指走 */
        return false;
    }
}
