package com.aunh.timedwake.ui;

import android.text.InputFilter;
import android.widget.EditText;

/** 分钟输入框只接受完整的数字片段，取值范围和提交时机由所属界面决定。 */
public final class MinuteInputFilter {
    private MinuteInputFilter() {
    }

    public static void attach(EditText input) {
        // 保留已有过滤器的顺序，在系统剔除非法字符前检查原始替换片段。
        InputFilter[] original = input.getFilters();
        InputFilter[] filters = new InputFilter[original.length + 1];
        System.arraycopy(original, 0, filters, 1, original.length);
        filters[0] = (source, start, end, dest, dstart, dend) -> {
            if (start == end) {
                return null;
            }
            // 按当前数字键盘的规则判断，避免把 1.5 改成 15。拒绝替换时还要保留选区内的原文。
            if (input.getKeyListener() instanceof InputFilter digits
                    && digits.filter(source, start, end, dest, dstart, dend) != null) {
                return dest.subSequence(dstart, dend);
            }
            return null;
        };
        input.setFilters(filters);
    }
}
