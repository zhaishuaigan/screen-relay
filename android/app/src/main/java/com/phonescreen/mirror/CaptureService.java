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
import android.util.DisplayMetrics;
import android.util.Log;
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

public class CaptureService extends Service {

    private static final String TAG = "PhoneScreenCapture";
    private static final String CHANNEL_ID = "phonescreen_capture";
    private static final int NOTIFY_ID = 2026;
    private static final String ACTION_STOP = "com.phonescreen.mirror.STOP";
    private static final int MAX_WIDTH = 720;
    private static final long FRAME_INTERVAL_MS = 33; // 目标约 30 FPS
    private static final long MAX_WS_QUEUE_BYTES = 512 * 1024;
    private static final int JPEG_QUALITY_DEFAULT = 72;
    private static final int JPEG_QUALITY_MIN = 58;
    private static final int JPEG_QUALITY_MAX = 78;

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
            int width = size[0];
            int height = size[1];
            int density = size[2];
            if (width > MAX_WIDTH) {
                float scale = (float) MAX_WIDTH / width;
                height = Math.round(height * scale);
                width = MAX_WIDTH;
            }
            width &= ~1;
            height &= ~1;

            imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3);
            imageReader.setOnImageAvailableListener(this::onImageAvailable, captureHandler);

            virtualDisplay = mediaProjection.createVirtualDisplay(
                    "PhoneScreenMirror",
                    width, height, density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    imageReader.getSurface(), null, captureHandler);

            String device = Build.MANUFACTURER + " " + Build.MODEL;
            String wsUrl = "ws://" + host + ":" + port + "/ws"
                    + "?token=" + urlEncode(token == null ? "" : token)
                    + "&device=" + urlEncode(device)
                    + "&w=" + width + "&h=" + height;

            connectWebSocket(wsUrl, width, height, device);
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
        // Wi-Fi 较慢时 OkHttp 会排队，超过阈值就跳帧，避免画面延迟越来越高
        if (webSocket.queueSize() > MAX_WS_QUEUE_BYTES) return;
        long now = System.currentTimeMillis();
        if (now - lastFrameTime < FRAME_INTERVAL_MS) return;
        lastFrameTime = now;

        Image image = reader.acquireLatestImage();
        if (image == null) return;
        try {
            long encodeStart = System.currentTimeMillis();
            byte[] jpeg = imageToJpeg(image);
            long encodeCost = System.currentTimeMillis() - encodeStart;
            adjustQuality(encodeCost);
            if (jpeg != null && webSocket != null) {
                webSocket.send(ByteString.of(jpeg));
            }
        } catch (Throwable t) {
            Log.w(TAG, "frame error", t);
        } finally {
            image.close();
        }
    }

    private void adjustQuality(long encodeCost) {
        if (encodeCost > 42 && jpegQuality > JPEG_QUALITY_MIN) {
            jpegQuality -= 2;
        } else if (encodeCost < 16 && jpegQuality < JPEG_QUALITY_MAX) {
            jpegQuality += 1;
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

    private int[] getDisplaySize() {
        DisplayMetrics metrics = new DisplayMetrics();
        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            android.view.WindowMetrics windowMetrics = wm.getCurrentWindowMetrics();
            android.graphics.Rect bounds = windowMetrics.getBounds();
            metrics.densityDpi = Math.round(windowMetrics.getDensity() * 160);
            return new int[]{bounds.width(), bounds.height(), metrics.densityDpi};
        } else {
            wm.getDefaultDisplay().getRealMetrics(metrics);
            return new int[]{metrics.widthPixels, metrics.heightPixels, metrics.densityDpi};
        }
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
