package com.phonescreen.mirror;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

import org.json.JSONObject;

public class CaptureService extends Service {

    private static final String TAG = "PhoneScreenCapture";
    private static final String CHANNEL_ID = "phonescreen_capture";
    private static final int NOTIFY_ID = 2026;
    private static final String ACTION_STOP = "com.phonescreen.mirror.STOP";
    private static final int MAX_WIDTH = 640;
    private static final long FRAME_INTERVAL_MS = 33; // 目标约 30 FPS
    // 队列积压上限压到约 1~2 帧：Wi-Fi 慢时不让旧帧堆积几秒再一次性排空，
    // 否则表现就是画面定住、过一会突然跳一下。宁可主动跳帧也不要延迟累积。
    private static final long MAX_WS_QUEUE_BYTES = 120 * 1024;
    // 先流畅后清晰：以中低质量起步，让首帧就能快速编码，
    // 之后根据编码耗时缓慢提升清晰度，避免冷启动时卡在高质量上
    private static final int JPEG_QUALITY_DEFAULT = 60;
    private static final int JPEG_QUALITY_MIN = 52;
    private static final int JPEG_QUALITY_MAX = 72;

    static volatile boolean running = false;
    static volatile String lastMessage = "";

    public static boolean isRunning() {
        return running;
    }

    private HandlerThread captureThread;
    private Handler captureHandler;
    private MediaProjection mediaProjection;
    private MediaProjection.Callback projectionCallback;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;

    private WebSocket webSocket;
    private OkHttpClient httpClient;
    private DisplayManager displayManager;
    private int displayWidth = 1;
    private int displayHeight = 1;
    private int captureDensity = 1;
    private int captureWidth = 1;
    private int captureHeight = 1;

    // 手机在投屏过程中横竖屏切换时，重建虚拟显示以保持画面方向正确。
    // 旋转动画期间该回调会连续触发多次，必须防抖，且任何失败都不能中断投屏连接。
    private final DisplayManager.DisplayListener displayListener =
            new DisplayManager.DisplayListener() {
                @Override
                public void onDisplayAdded(int displayId) {}

                @Override
                public void onDisplayRemoved(int displayId) {}

                @Override
                public void onDisplayChanged(int displayId) {
                    if (displayId != Display.DEFAULT_DISPLAY || stopping || mediaProjection == null) return;
                    captureHandler.removeCallbacks(rotationCheckRunnable);
                    captureHandler.postDelayed(rotationCheckRunnable, 500);
                }
            };

    private final Runnable rotationCheckRunnable = this::doCheckRotation;

    private Bitmap reusableBitmap;
    private int[] reusablePixels;
    private final ByteArrayOutputStream jpegOutput = new ByteArrayOutputStream(96 * 1024);
    private int bitmapWidth = -1;
    private int bitmapHeight = -1;
    private int jpegQuality = JPEG_QUALITY_DEFAULT;
    private long lastFrameTime = 0;

    private volatile boolean stopping = false;

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        captureThread = new HandlerThread("capture", android.os.Process.THREAD_PRIORITY_DISPLAY);
        captureThread.start();
        captureHandler = new Handler(captureThread.getLooper());
        displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        if (displayManager != null) {
            displayManager.registerDisplayListener(displayListener, captureHandler);
        }
        startForeground(NOTIFY_ID, buildNotification("准备投屏…"));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || !ACTION_STOP.equals(intent.getAction())) {
            if (intent != null) {
                lastMessage = "正在连接电脑…";
                updateNotification(lastMessage);
                broadcastStatus(MainActivity.STATE_CONNECTING, lastMessage);
                captureHandler.post(() -> startCapture(intent));
            }
        } else {
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void startCapture(Intent intent) {
        try {
            int resultCode = intent.getIntExtra("resultCode", 0);
            Intent data;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                data = intent.getParcelableExtra("captureData", Intent.class);
            } else {
                data = intent.getParcelableExtra("captureData");
            }
            if (data == null) {
                fail("屏幕录制授权数据丢失，请重新开始投屏");
                return;
            }
            data.setExtrasClassLoader(getClassLoader());

            String host = intent.getStringExtra("host");
            int port;
            try {
                port = Integer.parseInt(intent.getStringExtra("port"));
            } catch (Exception ignored) {
                try {
                    port = Integer.parseInt(ConfigStore.getPort(this));
                } catch (Exception fallback) {
                    port = 8899;
                }
            }
            String token = intent.getStringExtra("token");

            MediaProjectionManager manager =
                    (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            mediaProjection = manager.getMediaProjection(resultCode, data);
            if (mediaProjection == null) {
                fail("无法获取屏幕录制权限，请重试");
                return;
            }

            // Android 14（API 34）起强制要求：createVirtualDisplay 之前必须先注册回调，
            // 否则抛出 IllegalStateException: Must register a callback before starting capture
            projectionCallback = new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    super.onStop();
                    // 用户从系统下拉栏或设置中撤销了屏幕录制授权
                    if (!stopping) {
                        captureHandler.post(() -> {
                            if (!stopping) {
                                fail("屏幕录制授权已被系统停止，请重新点击开始投屏");
                            }
                        });
                    }
                }
            };
            mediaProjection.registerCallback(projectionCallback, captureHandler);

            int[] size = getDisplaySize();
            displayWidth = size[0];
            displayHeight = size[1];
            captureDensity = size[2];
            // 控制指令使用比例坐标，安卓端按真实屏幕尺寸还原，投屏缩放不影响点击位置
            RemoteInputController.configure(displayWidth, displayHeight);
            int[] capture = computeCaptureSize(size);
            captureWidth = capture[0];
            captureHeight = capture[1];
            int width = captureWidth;
            int height = captureHeight;

            String device = Build.MANUFACTURER + " " + Build.MODEL;
            String wsUrl = "ws://" + host + ":" + port + "/ws"
                    + "?token=" + urlEncode(token == null ? "" : token)
                    + "&device=" + urlEncode(device)
                    + "&w=" + width + "&h=" + height;

            // 提前异步发起 WebSocket 握手，与编码器预热重叠，缩短首帧等待
            connectWebSocket(wsUrl, width, height, device);

            // 首帧前先分配像素缓冲并预热 JPEG 编码器（Skia 初始化 + ART JIT），
            // 避免第一帧现场分配 4.x MB 数组、也不必冷启动编码器造成开头卡顿
            warmupEncoder(width, height);

            imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3);
            imageReader.setOnImageAvailableListener(this::onImageAvailable, captureHandler);

            virtualDisplay = mediaProjection.createVirtualDisplay(
                    "PhoneScreenMirror",
                    width, height, captureDensity,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    imageReader.getSurface(), null, captureHandler);
        } catch (Throwable t) {
            Log.e(TAG, "startCapture failed", t);
            fail("启动投屏失败：" + t.getMessage());
        }
    }

    private void connectWebSocket(String url, int width, int height, String device) {
        httpClient = new OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .pingInterval(10, TimeUnit.SECONDS)
                .build();
        Request request = new Request.Builder().url(url).build();
        webSocket = httpClient.newWebSocket(request, new WebSocketListener() {
            @Override
            public void onOpen(WebSocket ws, Response response) {
                super.onOpen(ws, response);
                running = true;
                lastMessage = "已连接电脑，正在投屏";
                updateNotification(lastMessage);
                broadcastStatus(MainActivity.STATE_CONNECTED, lastMessage);
            }

            @Override
            public void onMessage(WebSocket ws, String text) {
                super.onMessage(ws, text);
                if (TextUtils.isEmpty(text)) return;
                try {
                    JSONObject message = new JSONObject(text);
                    if ("input".equals(message.optString("type", ""))) {
                        RemoteInputController.handle(message);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "invalid control message", t);
                }
            }

            @Override
            public void onFailure(WebSocket ws, Throwable t, Response response) {
                super.onFailure(ws, t, response);
                if (!stopping) {
                    String msg = "连接电脑失败，请检查 IP、端口、配对码以及是否同一局域网";
                    fail(msg);
                }
            }

            @Override
            public void onClosed(WebSocket ws, int code, String reason) {
                super.onClosed(ws, code, reason);
                if (!stopping) stopSelf();
            }
        });
    }

    private void onImageAvailable(ImageReader reader) {
        if (stopping || webSocket == null) return;
        // 必须先取走并关闭 image，再决定是否编码发送。
        // 若在限帧/队列判断处直接 return，ImageReader 的缓冲区(3 张)会被占满，
        // VirtualDisplay 随即停止送帧，表现就是电脑画面卡住不动。
        Image image = reader.acquireLatestImage();
        if (image == null) return;
        try {
            long now = System.currentTimeMillis();
            long queued = webSocket.queueSize();

            // 网络队列积压是主信号：Wi-Fi 慢时先按队列降质量、缩小帧体积，
            // 让发送队列尽快排空。即使本帧要跳过也要先调，才能尽快降下来。
            tuneQualityForNetwork(queued);

            // 队列积压超过上限就跳帧，绝不让旧帧堆积几秒再一次性涌出（定住跳帧的根因）
            if (queued > MAX_WS_QUEUE_BYTES) return;
            if (now - lastFrameTime < FRAME_INTERVAL_MS) return;
            lastFrameTime = now;

            long encodeStart = System.currentTimeMillis();
            byte[] jpeg = imageToJpeg(image);
            long encodeCost = System.currentTimeMillis() - encodeStart;
            // 只有队列基本排空、编码也快，才缓慢回升清晰度；网络一有压力立刻让位
            if (queued < 24 * 1024 && encodeCost < 16 && jpegQuality < JPEG_QUALITY_MAX) {
                jpegQuality += 1;
            }
            if (jpeg != null && webSocket != null) {
                webSocket.send(ByteString.of(jpeg));
            }
        } catch (Throwable t) {
            Log.w(TAG, "frame error", t);
        } finally {
            // 无论是否发送，都要关闭 image 释放缓冲区
            image.close();
        }
    }

    // 以网络发送队列的长度为主信号调节画质：
    // 队列越满说明 Wi-Fi 越慢，越要降质量减小每帧体积，从根源上加快排空。
    // 只有在队列空闲时才允许回升，避免"编码快→升质量→更大帧→更堵"的恶性循环。
    private void tuneQualityForNetwork(long queued) {
        if (queued > MAX_WS_QUEUE_BYTES / 2 && jpegQuality > JPEG_QUALITY_MIN) {
            jpegQuality = Math.max(JPEG_QUALITY_MIN, jpegQuality - 3);
        } else if (queued > MAX_WS_QUEUE_BYTES / 4 && jpegQuality > JPEG_QUALITY_MIN) {
            jpegQuality = Math.max(JPEG_QUALITY_MIN, jpegQuality - 1);
        }
    }

    // 在首帧真正到来前完成一次性开销：分配像素缓冲 + 用纯色图跑几次 JPEG 编码，
    // 触发 Skia 编码器初始化与 ART JIT 预热，让首帧与普通帧走同样的快速路径。
    private void warmupEncoder(int width, int height) {
        try {
            if (bitmapWidth != width || bitmapHeight != height) {
                reusableBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                reusablePixels = new int[width * height];
                bitmapWidth = width;
                bitmapHeight = height;
            }
            int solid = 0xFF202830;
            java.util.Arrays.fill(reusablePixels, solid);
            reusableBitmap.setPixels(reusablePixels, 0, width, 0, 0, width, height);
            for (int i = 0; i < 3; i++) {
                jpegOutput.reset();
                reusableBitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, jpegOutput);
            }
            Log.d(TAG, "encoder warmed up " + width + "x" + height);
        } catch (Throwable t) {
            Log.w(TAG, "encoder warmup failed", t);
        }
    }

    private byte[] imageToJpeg(Image image) {
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buffer = plane.getBuffer();
        int rowStride = plane.getRowStride();
        int pixelStride = plane.getPixelStride();
        int width = image.getWidth();
        int height = image.getHeight();

        if (bitmapWidth != width || bitmapHeight != height) {
            reusableBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            reusablePixels = new int[width * height];
            bitmapWidth = width;
            bitmapHeight = height;
        }

        if (pixelStride == 4 && (rowStride & 3) == 0) {
            // 快速路径：ImageReader 的 RGBA 字节序为 RRGGBBAA，
            // 按 BIG_ENDIAN 读成 int 后右移 8 位即为 0xAARRGGBB。
            IntBuffer ints = buffer.duplicate().order(ByteOrder.BIG_ENDIAN).asIntBuffer();
            int rowWords = rowStride / 4;
            for (int y = 0; y < height; y++) {
                int src = y * rowWords;
                int dst = y * width;
                for (int x = 0; x < width; x++) {
                    int rgba = ints.get(src + x);
                    reusablePixels[dst + x] = 0xFF000000 | (rgba >>> 8);
                }
            }
        } else {
            // 兼容路径：少数机型 stride 不是 4 字节对齐
            for (int y = 0; y < height; y++) {
                int rowBase = y * rowStride;
                int pixelIndex = y * width;
                for (int x = 0; x < width; x++) {
                    int offset = rowBase + x * pixelStride;
                    int r = buffer.get(offset) & 0xFF;
                    int g = buffer.get(offset + 1) & 0xFF;
                    int b = buffer.get(offset + 2) & 0xFF;
                    reusablePixels[pixelIndex + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
            }
        }
        reusableBitmap.setPixels(reusablePixels, 0, width, 0, 0, width, height);

        jpegOutput.reset();
        boolean ok = reusableBitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, jpegOutput);
        return ok ? jpegOutput.toByteArray() : null;
    }

    // 按最大宽度缩放并做 2 字节对齐，ImageReader 与虚拟显示共用同一尺寸
    private int[] computeCaptureSize(int[] size) {
        int width = size[0];
        int height = size[1];
        if (width > MAX_WIDTH) {
            float scale = (float) MAX_WIDTH / width;
            height = Math.round(height * scale);
            width = MAX_WIDTH;
        }
        return new int[]{width & ~1, height & ~1};
    }

    // 投屏中旋转手机：重建采集通道以匹配新的宽高。
    // 关键：先建新通道再释放旧通道，全程画面/连接不中断；任何失败都只回滚到旧通道，
    // 绝不调用 fail()/stopSelf()，否则手机一横屏电脑端就会断开。
    private void doCheckRotation() {
        if (stopping || mediaProjection == null || virtualDisplay == null) return;
        int[] size = getDisplaySize();
        if (size[0] == displayWidth && size[1] == displayHeight) return;
        Log.d(TAG, "orientation changed: " + displayWidth + "x" + displayHeight
                + " -> " + size[0] + "x" + size[1]);

        int newDisplayWidth = size[0];
        int newDisplayHeight = size[1];
        int newDensity = size[2];
        int[] capture = computeCaptureSize(size);
        int newCaptureWidth = capture[0];
        int newCaptureHeight = capture[1];

        // Android 14 起，同一个 MediaProjection(token) 只能 createVirtualDisplay 一次，
        // 重复调用会抛 SecurityException 并使 token 失效，导致投屏断开。
        // 因此旋转时绝不重建 VirtualDisplay：用它的 resize() + setSurface() 原地切换尺寸，
        // 只新建一个 ImageReader（新建不受 token 限制），全程连接不中断。
        ImageReader oldReader = imageReader;
        ImageReader newReader = null;
        try {
            newReader = ImageReader.newInstance(newCaptureWidth, newCaptureHeight, PixelFormat.RGBA_8888, 3);
            newReader.setOnImageAvailableListener(this::onImageAvailable, captureHandler);

            // 原地调整虚拟显示尺寸并换到新 surface（不调用 createVirtualDisplay）
            virtualDisplay.resize(newCaptureWidth, newCaptureHeight, newDensity);
            virtualDisplay.setSurface(newReader.getSurface());

            // 切换成功，提交新状态；virtualDisplay 实例自始至终是同一个
            imageReader = newReader;
            displayWidth = newDisplayWidth;
            displayHeight = newDisplayHeight;
            captureDensity = newDensity;
            captureWidth = newCaptureWidth;
            captureHeight = newCaptureHeight;
            RemoteInputController.configure(displayWidth, displayHeight);
            warmupEncoder(captureWidth, captureHeight);
            notifyResolution();

            // 最后才释放旧 reader（其 surface 已被替换，不会再有新帧）
            if (oldReader != null) oldReader.close();
            Log.d(TAG, "orientation switched via resize+setSurface: "
                    + captureWidth + "x" + captureHeight);
        } catch (Throwable t) {
            // 切换失败：把虚拟显示尺寸和 surface 恢复到旧通道，保持投屏不中断
            Log.w(TAG, "reconfigure capture failed, keep old channel", t);
            if (newReader != null) {
                try { newReader.close(); } catch (Throwable ignored) {}
            }
            try {
                virtualDisplay.resize(captureWidth, captureHeight, captureDensity);
                if (oldReader != null) virtualDisplay.setSurface(oldReader.getSurface());
            } catch (Throwable ignored) {}
            imageReader = oldReader;
        }
    }

    private void notifyResolution() {
        if (webSocket == null) return;
        try {
            JSONObject message = new JSONObject();
            message.put("type", "device");
            message.put("width", displayWidth);
            message.put("height", displayHeight);
            webSocket.send(message.toString());
        } catch (Throwable ignored) {
        }
    }

    private int[] getDisplaySize() {
        DisplayMetrics metrics = new DisplayMetrics();
        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // 用最大窗口指标反映物理屏幕尺寸：MainActivity 锁竖屏时，
            // getCurrentWindowMetrics 可能仍是竖屏 bounds，导致检测不到横屏旋转。
            android.view.WindowMetrics windowMetrics = wm.getMaximumWindowMetrics();
            android.graphics.Rect bounds = windowMetrics.getBounds();
            int density = Math.round(windowMetrics.getDensity() * 160);
            if (bounds.width() > 0 && bounds.height() > 0) {
                return new int[]{bounds.width(), bounds.height(), density};
            }
        }
        wm.getDefaultDisplay().getRealMetrics(metrics);
        return new int[]{metrics.widthPixels, metrics.heightPixels, metrics.densityDpi};
    }

    private void fail(String message) {
        lastMessage = message;
        updateNotification(message);
        running = false;
        broadcastStatus(MainActivity.STATE_FAILED, message);
        stopSelf();
    }

    private void broadcastStatus(String state, String message) {
        Intent intent = new Intent(MainActivity.ACTION_STATUS);
        intent.setPackage(getPackageName());
        intent.putExtra(MainActivity.EXTRA_STATE, state);
        intent.putExtra(MainActivity.EXTRA_MESSAGE, message);
        sendBroadcast(intent);
    }

    private void updateNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIFY_ID, buildNotification(text));
    }

    private Notification buildNotification(String text) {
        Intent stopIntent = new Intent(this, CaptureService.class);
        stopIntent.setAction(ACTION_STOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getService(this, 1, stopIntent, flags);

        Intent openIntent = new Intent(this, MainActivity.class);
        int openFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) openFlags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent openPi = PendingIntent.getActivity(this, 2, openIntent, openFlags);

        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_cast)
                .setContentTitle("手机同屏")
                .setContentText(text)
                .setContentIntent(openPi)
                .setOngoing(true)
                .addAction(R.drawable.ic_stat_cast, "停止投屏", pi);
        return builder.build();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "手机同屏投屏服务", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("显示投屏运行状态");
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(channel);
        }
    }

    @Override
    public void onDestroy() {
        stopping = true;
        if (displayManager != null) {
            try {
                displayManager.unregisterDisplayListener(displayListener);
            } catch (Throwable ignored) {
            }
            displayManager = null;
        }
        running = false;
        lastMessage = "已停止投屏";
        broadcastStatus(MainActivity.STATE_STOPPED, lastMessage);
        if (webSocket != null) {
            webSocket.close(1000, "stop");
            webSocket = null;
        }
        if (httpClient != null) {
            httpClient.dispatcher().executorService().shutdown();
            httpClient = null;
        }
        if (virtualDisplay != null) {
            virtualDisplay.release();
            virtualDisplay = null;
        }
        if (imageReader != null) {
            imageReader.close();
            imageReader = null;
        }
        if (mediaProjection != null) {
            // 先注销回调，避免主动 stop() 再次触发 onStop 造成重复处理
            if (projectionCallback != null) {
                try {
                    mediaProjection.unregisterCallback(projectionCallback);
                } catch (Throwable ignored) {
                }
                projectionCallback = null;
            }
            try {
                mediaProjection.stop();
            } catch (Throwable ignored) {
            }
            mediaProjection = null;
        }
        if (reusableBitmap != null && !reusableBitmap.isRecycled()) {
            reusableBitmap.recycle();
            reusableBitmap = null;
        }
        if (captureThread != null) {
            captureThread.quitSafely();
            captureThread = null;
        }
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private static String urlEncode(String value) {
        try {
            return java.net.URLEncoder.encode(value, "UTF-8");
        } catch (Exception e) {
            return value;
        }
    }
}
