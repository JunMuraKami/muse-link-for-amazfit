package app.muselink.amazfit;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

public class MainActivity extends Activity {
    private EditText endpointInput;
    private EditText intervalInput;
    private EditText encryptionKeyInput;
    private TextView statusView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        layout.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("Muse Link for Amazfit");
        title.setTextSize(22);
        layout.addView(title);

        TextView description = new TextView(this);
        description.setText(
                "ZeppアプリのDBから歩数・心拍・睡眠などの直近分と、端末の位置情報を、"
                        + "自分で用意した受け口へHTTPSで送ります。\n"
                        + "初回送信時にroot許可を求められます。送信先URLはこの端末の中だけに保存されます。");
        description.setPadding(0, dp(12), 0, dp(16));
        layout.addView(description);

        TextView endpointLabel = new TextView(this);
        endpointLabel.setText("送信先URL（/health-秘密文字列 まで）");
        layout.addView(endpointLabel);

        endpointInput = new EditText(this);
        endpointInput.setSingleLine(false);
        endpointInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_URI);
        endpointInput.setHint("https://…/health-…");
        endpointInput.setText(HealthSender.endpoint(this));
        layout.addView(endpointInput);

        TextView intervalLabel = new TextView(this);
        intervalLabel.setText("送信間隔（分、最小15）");
        intervalLabel.setPadding(0, dp(12), 0, 0);
        layout.addView(intervalLabel);

        intervalInput = new EditText(this);
        intervalInput.setSingleLine(true);
        intervalInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        intervalInput.setText(String.valueOf(HealthSender.intervalMinutes(this)));
        layout.addView(intervalInput);

        TextView keyLabel = new TextView(this);
        keyLabel.setText("暗号化キー（空なら平文送信）");
        keyLabel.setPadding(0, dp(12), 0, 0);
        layout.addView(keyLabel);

        encryptionKeyInput = new EditText(this);
        encryptionKeyInput.setSingleLine(false);
        encryptionKeyInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        encryptionKeyInput.setHint("base64の32バイトキー");
        encryptionKeyInput.setText(HealthSender.encryptionKey(this));
        layout.addView(encryptionKeyInput);

        layout.addView(button("設定を保存", v -> {
            saveSettings();
            String keyProblem = HealthSender.encryptionKeyProblem(
                    HealthSender.encryptionKey(this));
            showStatus(keyProblem == null ? "設定を保存しました"
                    : "設定を保存しましたが、" + keyProblem);
        }));
        layout.addView(button("今すぐ送信", v -> sendNow()));
        layout.addView(button("定期送信を開始", v -> {
            try {
                saveSettings();
                String keyProblem = HealthSender.encryptionKeyProblem(
                        HealthSender.encryptionKey(this));
                if (keyProblem != null) {
                    showStatus("開始できません: " + keyProblem);
                    return;
                }
                HealthSender.schedule(this);
                showStatus("定期送信を開始しました（"
                        + HealthSender.intervalMinutes(this) + "分ごと）");
            } catch (Exception e) {
                showStatus("開始失敗: " + e.getMessage());
            }
        }));
        layout.addView(button("定期送信を停止", v -> {
            HealthSender.cancel(this);
            showStatus("定期送信を停止しました");
        }));
        layout.addView(button("位置情報の許可を開く", v -> {
            if (!LocationCollector.hasPermission(this)) {
                requestPermissions(new String[]{
                        "android.permission.ACCESS_FINE_LOCATION",
                        "android.permission.ACCESS_COARSE_LOCATION"}, 1);
            } else {
                // Background location (for periodic sends) is granted
                // from the app settings screen on Android 11+.
                Intent intent = new Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName()));
                startActivity(intent);
                showStatus("定期送信でも位置を送るには、権限→位置情報→"
                        + "「常に許可」にしてください");
            }
        }));
        layout.addView(button("電池最適化の除外を開く", v -> {
            Intent intent = new Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        }));

        statusView = new TextView(this);
        statusView.setPadding(0, dp(16), 0, 0);
        statusView.setTextIsSelectable(true);
        layout.addView(statusView);
        showStatus(HealthSender.lastStatus(this)
                + "\n定期送信: " + (HealthSender.enabled(this) ? "有効" : "無効"));

        ScrollView scroll = new ScrollView(this);
        scroll.addView(layout);
        setContentView(scroll);
    }

    private Button button(String label, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(listener);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(8);
        button.setLayoutParams(params);
        return button;
    }

    private void saveSettings() {
        int interval = HealthSender.DEFAULT_INTERVAL_MINUTES;
        try {
            interval = Integer.parseInt(intervalInput.getText().toString().trim());
        } catch (Exception ignored) {
            // Keep the default; HealthSender also clamps to the 15-minute floor.
        }
        HealthSender.saveSettings(
                this, endpointInput.getText().toString(), interval,
                encryptionKeyInput.getText().toString());
        intervalInput.setText(String.valueOf(HealthSender.intervalMinutes(this)));
    }

    private void sendNow() {
        saveSettings();
        showStatus("送信中…（root許可が出たら許可してください）");
        new Thread(() -> {
            try {
                String status = HealthSender.sendOnce(this);
                runOnUiThread(() -> showStatus(status));
            } catch (Exception e) {
                runOnUiThread(() -> showStatus(e.getMessage()));
            }
        }).start();
    }

    private void showStatus(String status) {
        statusView.setText(status);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
