package com.phonescreen.mirror;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.google.zxing.integration.android.IntentIntegrator;
import com.google.zxing.integration.android.IntentResult;

public class MainActivity extends AppCompatActivity {

    private static final int REQ_CAPTURE = 1001;
    private static final int REQ_NOTIFY = 1002;

    // 服务状态广播，与 CaptureService 约定一致
    static final String ACTION_STATUS = "com.phonescreen.mirror.STATUS";
    static final String EXTRA_STATE = "state";
    static final String EXTRA_MESSAGE = "message";
    static final String STATE_CONNECTING = "connecting";
    static final String STATE_CONNECTED = "connected";
    static final String STATE_FAILED = "failed";
    static final String STATE_STOPPED = "stopped";

    private EditText etHost;
    private EditText etPort;
    private EditText etToken;
    private TextView tvStatus;
    private ProgressBar progress;
    private Button btnStart;
    private Button btnStop;
    private Button btnScan;
    private Button btnAccessibility;
    private Button btnImeSettings;
    private Button btnImeSwitch;
    private TextView tvControlStatus;

    private MediaProjectionManager projectionManager;
    private volatile boolean serviceRunning = false;
    private boolean receiverRegistered = false;

    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String state = intent.getStringExtra(EXTRA_STATE);
            String message = intent.getStringExtra(EXTRA_MESSAGE);
            if (!TextUtils.isEmpty(message)) tvStatus.setText(message);
            if (STATE_CONNECTED.equals(state)) {
                serviceRunning = true;
                setLoading(false);
                btnStart.setEnabled(false);
                btnStop.setEnabled(true);
            } else if (STATE_FAILED.equals(state) || STATE_STOPPED.equals(state)) {
                serviceRunning = false;
                setLoading(false);
                btnStart.setEnabled(true);
                btnStop.setEnabled(false);
                if (STATE_FAILED.equals(state) && !TextUtils.isEmpty(message)) {
                    Toast.makeText(MainActivity.this, message, Toast.LENGTH_LONG).show();
                }
            } else if (STATE_CONNECTING.equals(state)) {
                setLoading(true);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        etHost = findViewById(R.id.etHost);
        etPort = findViewById(R.id.etPort);
        etToken = findViewById(R.id.etToken);
        tvStatus = findViewById(R.id.tvStatus);
        progress = findViewById(R.id.progress);
        btnStart = findViewById(R.id.btnStart);
        btnStop = findViewById(R.id.btnStop);
        btnScan = findViewById(R.id.btnScan);
        btnAccessibility = findViewById(R.id.btnAccessibility);
        btnImeSettings = findViewById(R.id.btnImeSettings);
        btnImeSwitch = findViewById(R.id.btnImeSwitch);
        tvControlStatus = findViewById(R.id.tvControlStatus);

        projectionManager = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);

        btnScan.setOnClickListener(v -> {
            IntentIntegrator integrator = new IntentIntegrator(MainActivity.this);
            integrator.setPrompt("将手机摄像头对准电脑上的二维码");
            integrator.setBeepEnabled(false);
            integrator.setDesiredBarcodeFormats(IntentIntegrator.QR_CODE);
            // 竖屏扫码
            integrator.setCaptureActivity(PortraitCaptureActivity.class);
            integrator.setOrientationLocked(true);
            integrator.initiateScan();
        });

        btnStart.setOnClickListener(v -> startMirror());
        btnStop.setOnClickListener(v -> stopMirror());

        btnAccessibility.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                Toast.makeText(this, "找到「手机同屏」并打开它，即可用电脑鼠标点击/滑动手机", Toast.LENGTH_LONG).show();
            } catch (Exception e) {
                Toast.makeText(this, "无法打开无障碍设置，请到系统设置中手动开启", Toast.LENGTH_LONG).show();
            }
        });
        btnImeSettings.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS));
                Toast.makeText(this, "找到「手机同屏远程输入法」并勾选启用", Toast.LENGTH_LONG).show();
            } catch (Exception e) {
                Toast.makeText(this, "无法打开输入法设置，请到系统设置中手动开启", Toast.LENGTH_LONG).show();
            }
        });
        btnImeSwitch.setOnClickListener(v -> {
            try {
                InputMethodManager manager = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                if (manager != null) manager.showInputMethodPicker();
            } catch (Exception e) {
                Toast.makeText(this, "请到系统输入法列表中手动切换", Toast.LENGTH_LONG).show();
            }
        });

        // 先恢复上次保存的连接信息，再用本次扫码/深链的信息覆盖
        restoreSavedInfo();
        handleDeepLink(getIntent());
        requestNotificationPermissionIfNeeded();
        updateControlStatus();
    }

    /** 启动时回填上次保存的电脑 IP、端口与配对码，方便直接点「开始投屏」。 */
    private void restoreSavedInfo() {
        String host = ConfigStore.getHost(this);
        String port = ConfigStore.getPort(this);
        String token = ConfigStore.getToken(this);
        if (!TextUtils.isEmpty(host)) etHost.setText(host);
        if (!TextUtils.isEmpty(port)) etPort.setText(port);
        if (!TextUtils.isEmpty(token)) etToken.setText(token);
        if (!TextUtils.isEmpty(host) && !TextUtils.isEmpty(token)) {
            tvStatus.setText("已恢复上次连接信息，点击「开始投屏」即可连接");
        }
    }

    /** 显示鼠标/键盘权限状态，方便用户在开始投屏前确认。 */
    private void updateControlStatus() {
        boolean mouse = RemoteControlService.isConnected();
        boolean keyboard = RemoteImeService.isActive();
        String status;
        if (mouse && keyboard) {
            status = "鼠标控制：已开启 · 键盘输入：已启用";
        } else if (mouse) {
            status = "鼠标控制：已开启 · 键盘输入：未启用（可打字到输入框）";
        } else if (keyboard) {
            status = "鼠标控制：未开启 · 键盘输入：已启用";
        } else {
            status = "鼠标控制：未开启 · 键盘输入：使用无障碍兜底";
        }
        tvControlStatus.setText(status);
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!receiverRegistered) {
            ContextCompat.registerReceiver(this, statusReceiver,
                    new IntentFilter(ACTION_STATUS), ContextCompat.RECEIVER_NOT_EXPORTED);
            receiverRegistered = true;
        }
    }

    @Override
    protected void onStop() {
        if (receiverRegistered) {
            unregisterReceiver(statusReceiver);
            receiverRegistered = false;
        }
        super.onStop();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleDeepLink(intent);
    }

    private void handleDeepLink(Intent intent) {
        Uri data = intent.getData();
        if (data == null || !"phonescreen".equals(data.getScheme())) return;
        applyConnectionInfo(data.getQueryParameter("host"),
                data.getQueryParameter("port"), data.getQueryParameter("token"),
                "已读取连接信息，点击「开始投屏」即可");
    }

    private void applyConnectionInfo(String host, String port, String token, String statusText) {
        // 二维码 URI 形如 phonescreen://connect?host=<IP>&port=8899&token=123456
        // 注意：真正的 IP 在查询参数 host 中，uri.getHost() 返回的是字面量 "connect"。
        if (TextUtils.isEmpty(host) || "connect".equalsIgnoreCase(host)) {
            Toast.makeText(this, "二维码中的电脑 IP 无效，请手动输入", Toast.LENGTH_LONG).show();
            return;
        }
        if (!TextUtils.isEmpty(host)) etHost.setText(host);
        if (!TextUtils.isEmpty(port)) etPort.setText(port);
        if (!TextUtils.isEmpty(token)) etToken.setText(token);
        // 扫码/深链识别到后立即保存，下次打开可直接恢复
        ConfigStore.save(this,
                etHost.getText().toString().trim(),
                etPort.getText().toString().trim(),
                etToken.getText().toString().trim());
        tvStatus.setText(statusText);
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this,
                        new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFY);
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        // 通知权限被拒也不阻断投屏，仅影响前台服务提示
    }

    private void setLoading(boolean loading) {
        progress.setVisibility(loading ? View.VISIBLE : View.GONE);
    }

    private void startMirror() {
        if (serviceRunning || CaptureService.isRunning()) {
            Toast.makeText(this, "正在投屏中", Toast.LENGTH_SHORT).show();
            return;
        }
        String host = etHost.getText().toString().trim();
        String portStr = etPort.getText().toString().trim();
        String token = etToken.getText().toString().trim();

        if (TextUtils.isEmpty(host)) {
            etHost.setError("请输入电脑的局域网 IP");
            return;
        }
        if (TextUtils.isEmpty(portStr)) portStr = "8899";
        if (TextUtils.isEmpty(token)) {
            etToken.setError("请输入电脑显示的 6 位配对码");
            return;
        }

        int port;
        try {
            port = Integer.parseInt(portStr);
            if (port < 1 || port > 65535) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            etPort.setError("端口不合法");
            return;
        }

        ConfigStore.save(this, host, portStr, token);
        if (!RemoteControlService.isConnected()) {
            Toast.makeText(this, "未开启无障碍服务，电脑端暂不能用鼠标点击手机", Toast.LENGTH_LONG).show();
        }
        tvStatus.setText("正在申请屏幕录制权限…");
        setLoading(true);
        btnStart.setEnabled(false);
        startActivityForResult(projectionManager.createScreenCaptureIntent(), REQ_CAPTURE);
    }

    private void stopMirror() {
        stopService(new Intent(this, CaptureService.class));
        serviceRunning = false;
        setLoading(false);
        btnStart.setEnabled(true);
        btnStop.setEnabled(false);
        tvStatus.setText("已停止投屏");
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        IntentResult scanResult = IntentIntegrator.parseActivityResult(requestCode, resultCode, data);
        if (scanResult != null) {
            String contents = scanResult.getContents();
            if (!TextUtils.isEmpty(contents)) {
                applyScannedText(contents);
            } else {
                Toast.makeText(this, "已取消扫码", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode == REQ_CAPTURE) {
            if (resultCode == RESULT_OK && data != null) {
                btnStop.setEnabled(true);
                tvStatus.setText("正在连接电脑…");
                setLoading(true);

                Intent serviceIntent = new Intent(this, CaptureService.class);
                serviceIntent.putExtra("resultCode", resultCode);
                serviceIntent.putExtra("captureData", data);
                serviceIntent.putExtra("host", ConfigStore.getHost(this));
                serviceIntent.putExtra("port", ConfigStore.getPort(this));
                serviceIntent.putExtra("token", ConfigStore.getToken(this));
                ContextCompat.startForegroundService(this, serviceIntent);
            } else {
                setLoading(false);
                btnStart.setEnabled(true);
                btnStop.setEnabled(false);
                tvStatus.setText("未获得屏幕录制授权，投屏取消");
                Toast.makeText(this, "需要允许录制屏幕才能投屏", Toast.LENGTH_LONG).show();
            }
        }
    }

    private void applyScannedText(String text) {
        try {
            Uri uri = Uri.parse(text);
            if ("phonescreen".equals(uri.getScheme())) {
                applyConnectionInfo(uri.getQueryParameter("host"),
                        uri.getQueryParameter("port"), uri.getQueryParameter("token"),
                        "已识别二维码，点击「开始投屏」即可");
                return;
            }
        } catch (Exception ignored) {
        }
        Toast.makeText(this, "二维码不是有效的手机同屏连接码", Toast.LENGTH_LONG).show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        serviceRunning = CaptureService.isRunning();
        updateControlStatus();
        btnStart.setEnabled(!serviceRunning);
        btnStop.setEnabled(serviceRunning);
        if (serviceRunning) {
            tvStatus.setText(TextUtils.isEmpty(CaptureService.lastMessage)
                    ? "正在投屏中…" : CaptureService.lastMessage);
            setLoading(false);
        }
    }
}
