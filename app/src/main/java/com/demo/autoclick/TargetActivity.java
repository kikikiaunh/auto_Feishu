package com.demo.autoclick;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Button;
import android.widget.TextView;

/**
 * 点击靶子页：验证"无障碍手势是否真的点到了预期坐标"。
 * 命中次数是硬证据 —— 只有真的发生了点击，计数才会增长。
 */
public class TargetActivity extends Activity {

    private int count = 0;
    private TextView tvResult;
    private TextView tvCount;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_target);
        tvResult = findViewById(R.id.tv_result);
        tvCount = findViewById(R.id.tv_count);
        Button target = findViewById(R.id.target_button);
        LogBuffer.i("STAGE=TARGET_ACTIVITY_SHOWN pkg=" + getPackageName());
        target.setOnClickListener(v -> {
            count++;
            tvResult.setText("已收到点击：" + System.currentTimeMillis());
            tvCount.setText("命中次数：" + count);
            LogBuffer.i("STAGE=TARGET_CLICK_RECEIVED count=" + count);
        });
    }
}
