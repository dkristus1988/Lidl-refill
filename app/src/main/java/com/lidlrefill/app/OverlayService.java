package com.lidlrefill.app;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.preference.PreferenceManager;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import java.io.File;
import java.util.ArrayList;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class OverlayService extends AccessibilityService {
    private static final String TAG = "LidlRefill";

    private WindowManager windowManager;
    private FrameLayout floatingView;
    private TextView tvStatus;

    private SharedPreferences prefs;
    private static final String PREF_SWIPE_START_X = "swipe_start_x";
    private static final String PREF_SWIPE_START_Y = "swipe_start_y";
    private static final String PREF_SWIPE_END_X = "swipe_end_x";
    private static final String PREF_SWIPE_END_Y = "swipe_end_y";
    private static final String PREF_REFILL_X = "refill_x";
    private static final String PREF_REFILL_Y = "refill_y";
    private static final String PREF_CROP_LEFT = "crop_left";
    private static final String PREF_CROP_TOP = "crop_top";
    private static final String PREF_CROP_RIGHT = "crop_right";
    private static final String PREF_CROP_BOTTOM = "crop_bottom";

    private ArrayList<Double> volumeHistory = new ArrayList<>();
    private ArrayList<Long> timeHistory = new ArrayList<>();
    private static final int MAX_HISTORY = 10;
    private double averageConsumptionRate = 0.04;

    private int screenWidth, screenHeight;
    private boolean isProcessing = false;
    private boolean isRunning = false;
    private boolean isAutoRefillSelected = false;
    private File lastScreenshotFile = null;
    private double lastDetectedVolume = 0.0;

    private int cropLeft = 0, cropTop = 0, cropRight = 0, cropBottom = 0;
    private boolean cropSet = false;

    private Point swipeStart = new Point(0, 0);
    private Point swipeEnd = new Point(0, 0);
    private Point refillButton = new Point(500, 500);

    private Handler handler = new Handler(Looper.getMainLooper());
    private Random random = new Random();
    private TextRecognizer textRecognizer;
    private File[] screenshotFolders;

    // ============ ZEITEN (EXAKT NACH DEINER VORGABE) ============
    private static final long WAIT_AFTER_REFILL_CLICK = 5000;   // 5 Sekunden nach Refill-Klick
    private static final long WAIT_AFTER_SWIPE = 10000;          // 10 Sekunden nach Swipe
    private static final long WAIT_AFTER_REFILL_LONG_MIN = 3 * 60 * 1000; // 3 Minuten
    private static final long WAIT_AFTER_REFILL_LONG_MAX = 5 * 60 * 1000; // 5 Minuten
    private static final double REFILL_THRESHOLD = 0.30;
    private static final double MIN_CONSUMPTION_RATE = 0.04;

    @Override
    public void onCreate() {
        super.onCreate();
        Log.d(TAG, "onCreate");
        initializeResources();
        createOverlay();
        updateStatus("● Bereit");
    }

    private void initializeResources() {
        prefs = PreferenceManager.getDefaultSharedPreferences(this);
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (windowManager == null) {
            Log.e(TAG, "WindowManager null");
            stopSelf();
            return;
        }
        Point size = new Point();
        windowManager.getDefaultDisplay().getSize(size);
        screenWidth = size.x;
        screenHeight = size.y;

        loadCropCoordinates();
        loadPositions();

        int savedIndex = prefs.getInt("consumption_index", 3);
        isAutoRefillSelected = (savedIndex == 3);

        textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);

        screenshotFolders = new File[]{
                new File(Environment.getExternalStorageDirectory(), "Pictures/Screenshots"),
                new File(Environment.getExternalStorageDirectory(), "DCIM/Screenshots"),
                new File(Environment.getExternalStorageDirectory(), "Download"),
                new File(Environment.getExternalStorageDirectory(), "Pictures"),
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                new File(Environment.getExternalStorageDirectory(), "DCIM")
        };
    }

    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
        Log.d(TAG, "onServiceConnected");
        if (windowManager == null) initializeResources();
        AccessibilityServiceInfo info = new AccessibilityServiceInfo();
        info.flags = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                | AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE;
        info.eventTypes = AccessibilityEvent.TYPES_ALL_MASK;
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
        info.packageNames = null;
        setServiceInfo(info);

        if (floatingView == null) createOverlay();
        isRunning = true;
        updateStatus("✅ Bereit");
    }

    @Override
    public boolean onUnbind(Intent intent) {
        handler.removeCallbacksAndMessages(null);
        return true;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (floatingView != null && floatingView.isAttachedToWindow()) {
            try { windowManager.removeView(floatingView); } catch (Exception ignored) {}
        }
        super.onDestroy();
    }

    // ============ OVERLAY ============
    private void createOverlay() {
        if (floatingView != null && floatingView.isAttachedToWindow()) return;
        floatingView = new FrameLayout(this);
        floatingView.setBackgroundColor(Color.argb(200, 0, 0, 0));
        tvStatus = new TextView(this);
        tvStatus.setText("Lidl Refill aktiv");
        tvStatus.setTextColor(Color.WHITE);
        tvStatus.setTextSize(14);
        floatingView.addView(tvStatus);

        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        params.x = 0; params.y = 100;
        try { windowManager.addView(floatingView, params); }
        catch (Exception e) { Log.e(TAG, "Overlay addView fehlgeschlagen", e); floatingView = null; }
    }

    private void updateStatus(String text) {
        if (tvStatus != null) tvStatus.setText(text);
    }

    // ============ POSITIONEN & CROP LADEN ============
    private void loadCropCoordinates() {
        cropLeft = prefs.getInt(PREF_CROP_LEFT, -1);
        cropTop = prefs.getInt(PREF_CROP_TOP, -1);
        cropRight = prefs.getInt(PREF_CROP_RIGHT, -1);
        cropBottom = prefs.getInt(PREF_CROP_BOTTOM, -1);
        if (cropLeft >= 0 && cropTop >= 0 && cropRight >= 0 && cropBottom >= 0) {
            cropSet = true;
        } else {
            cropLeft = screenWidth / 4; cropTop = screenHeight / 4;
            cropRight = screenWidth * 3 / 4; cropBottom = screenHeight * 2 / 3;
        }
    }

    private void loadPositions() {
        swipeStart.x = prefs.getInt(PREF_SWIPE_START_X, 0);
        swipeStart.y = prefs.getInt(PREF_SWIPE_START_Y, 0);
        swipeEnd.x = prefs.getInt(PREF_SWIPE_END_X, 0);
        swipeEnd.y = prefs.getInt(PREF_SWIPE_END_Y, 0);
        refillButton.x = prefs.getInt(PREF_REFILL_X, 500);
        refillButton.y = prefs.getInt(PREF_REFILL_Y, 500);
    }

    // ============ SWIPE-GESTE (PULL TO REFRESH) ============
    private void performSwipe() {
        if (swipeStart.x == 0 && swipeStart.y == 0) {
            Log.w(TAG, "Swipe-Position nicht gesetzt");
            startCountdownThread(WAIT_AFTER_SWIPE, this::performScreenshotAndOcr);
            return;
        }
        int jitter = 15;
        float sx = swipeStart.x + random.nextInt(jitter * 2) - jitter;
        float sy = swipeStart.y + random.nextInt(jitter * 2) - jitter;
        float ex = swipeEnd.x + random.nextInt(jitter * 2) - jitter;
        float ey = swipeEnd.y + random.nextInt(jitter * 2) - jitter;

        Path path = new Path();
        path.moveTo(sx, sy);
        path.lineTo(ex, ey);

        long duration = 350 + random.nextInt(250);
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0, duration);
        GestureDescription gesture = new GestureDescription.Builder().addStroke(stroke).build();

        dispatchGesture(gesture, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription g) {
                Log.d(TAG, "Swipe abgeschlossen – warte " + (WAIT_AFTER_SWIPE / 1000) + "s");
                startCountdownThread(WAIT_AFTER_SWIPE, OverlayService.this::performScreenshotAndOcr);
            }
            @Override public void onCancelled(GestureDescription g) {
                Log.w(TAG, "Swipe abgebrochen");
                startCountdownThread(WAIT_AFTER_SWIPE, OverlayService.this::performScreenshotAndOcr);
            }
        }, handler);
    }

    // ============ REFILL-KLICK ============
    private void performRefillClick() {
        float x = refillButton.x + random.nextInt(20) - 10;
        float y = refillButton.y + random.nextInt(20) - 10;
        Path p = new Path();
        p.moveTo(x, y);
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, 90 + random.nextInt(50)))
                .build();
        dispatchGesture(gesture, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription g) {
                Log.d(TAG, "Refill-Klick abgeschlossen – warte " + (WAIT_AFTER_REFILL_CLICK / 1000) + "s");
                // 5 Sekunden warten, dann Swipe (Pull-to-Refresh)
                startCountdownThread(WAIT_AFTER_REFILL_CLICK, OverlayService.this::performSwipe);
            }
            @Override public void onCancelled(GestureDescription g) {
                Log.w(TAG, "Refill-Klick abgebrochen");
                startCountdownThread(WAIT_AFTER_REFILL_CLICK, OverlayService.this::performSwipe);
            }
        }, handler);
    }

    // ============ SCREENSHOT & OCR ============
    private void performScreenshotAndOcr() {
        if (isProcessing) return;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return;
        isProcessing = true;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
                @Override public void onSuccess(ScreenshotResult result) {
                    Bitmap bmp = Bitmap.wrapHardwareBuffer(
                            result.getHardwareBuffer(), result.getColorSpace());
                    if (bmp != null) {
                        Bitmap software = bmp.copy(Bitmap.Config.ARGB_8888, false);
                        bmp.recycle();
                        result.getHardwareBuffer().close();
                        if (software != null) { handleScreenshotBitmap(software); return; }
                    }
                    result.getHardwareBuffer().close();
                    isProcessing = false;
                    updateStatus("❌ Screenshot fehlgeschlagen");
                }
                @Override public void onFailure(int errorCode) {
                    isProcessing = false;
                    updateStatus("❌ Screenshot Fehler: " + errorCode);
                }
            });
        } else {
            performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT);
            startCountdownThread(5000, () -> findScreenshotInAllFolders(1));
        }
    }

    private void handleScreenshotBitmap(Bitmap fullBitmap) {
        Bitmap cropped = createPartialScreenshot(fullBitmap);
        fullBitmap.recycle();
        if (cropped == null) { isProcessing = false; return; }
        performOcrOnBitmap(cropped);
    }

    private void findScreenshotInAllFolders(int attempt) {
        if (!isProcessing || attempt > 20) { isProcessing = false; return; }
        File latestFile = null; long latestTime = 0;
        for (File folder : screenshotFolders) {
            if (folder == null || !folder.exists()) continue;
            File[] files = folder.listFiles((dir, name) ->
                    name.toLowerCase().endsWith(".png") || name.toLowerCase().endsWith(".jpg"));
            if (files == null) continue;
            for (File file : files) {
                if (file.lastModified() > latestTime) { latestTime = file.lastModified(); latestFile = file; }
            }
        }
        if (latestFile == null) {
            startCountdownThread(1000, () -> findScreenshotInAllFolders(attempt + 1));
            return;
        }
        lastScreenshotFile = latestFile;
        Bitmap fullBitmap = BitmapFactory.decodeFile(latestFile.getAbsolutePath());
        if (fullBitmap == null) { isProcessing = false; return; }
        handleScreenshotBitmap(fullBitmap);
    }

    private Bitmap createPartialScreenshot(Bitmap fullScreenshot) {
        try {
            if (!cropSet || cropLeft < 0 || cropTop < 0 || cropRight < 0 || cropBottom < 0) {
                cropLeft = screenWidth / 4; cropTop = screenHeight / 4;
                cropRight = screenWidth * 3 / 4; cropBottom = screenHeight * 2 / 3;
                cropSet = true;
            }
            int left = Math.max(0, Math.min(cropLeft, fullScreenshot.getWidth() - 10));
            int top = Math.max(0, Math.min(cropTop, fullScreenshot.getHeight() - 10));
            int right = Math.min(fullScreenshot.getWidth(), Math.max(cropRight, left + 50));
            int bottom = Math.min(fullScreenshot.getHeight(), Math.max(cropBottom, top + 50));
            if (right - left < 50 || bottom - top < 50) return null;
            return Bitmap.createBitmap(fullScreenshot, left, top, right - left, bottom - top);
        } catch (Exception e) { Log.e(TAG, "Crop Fehler", e); return null; }
    }

    private void performOcrOnBitmap(Bitmap screenshot) {
        if (screenshot == null) { isProcessing = false; return; }
        int maxWidth = 1600;
        Bitmap scaledBitmap = screenshot;
        if (screenshot.getWidth() > maxWidth) {
            float ratio = (float) maxWidth / screenshot.getWidth();
            scaledBitmap = Bitmap.createScaledBitmap(screenshot, maxWidth,
                    (int) (screenshot.getHeight() * ratio), true);
            screenshot.recycle();
        }
        InputImage image = InputImage.fromBitmap(scaledBitmap, 0);
        textRecognizer.process(image)
                .addOnSuccessListener(visionText -> {
                    String resultText = visionText.getText();
                    Double volume = parseVolume(resultText);
                    isProcessing = false;

                    if (lastScreenshotFile != null && lastScreenshotFile.exists()) {
                        lastScreenshotFile.delete(); lastScreenshotFile = null;
                    }

                    if (volume != null) {
                        lastDetectedVolume = volume;
                        updateConsumptionHistory(volume);
                        updateStatus("✅ " + String.format("%.2f", volume) + " GB");
                        handleVolumeCheck(volume);
                    } else {
                        // Kein Wert erkannt → 3-5 Minuten warten, dann erneut prüfen
                        updateStatus("⚠️ Kein Wert – warte 3-5 Min");
                        startCountdownThread(getHumanFallbackWaitTime(),
                                OverlayService.this::performScreenshotAndOcr);
                    }
                    scaledBitmap.recycle();
                })
                .addOnFailureListener(e -> {
                    isProcessing = false;
                    updateStatus("❌ OCR Fehler");
                    scaledBitmap.recycle();
                    startCountdownThread(getHumanFallbackWaitTime(),
                            OverlayService.this::performScreenshotAndOcr);
                });
    }

    // ============ VOLUMEN-PARSING (GB + MB) ============
    private Double parseVolume(String text) {
        if (text == null) return null;
        try {
            Matcher gb = Pattern.compile("(\\d+[.,]?\\d*)\\s*GB", Pattern.CASE_INSENSITIVE).matcher(text);
            if (gb.find()) {
                double v = Double.parseDouble(gb.group(1).replace(",", "."));
                return (v >= 0 && v <= 50) ? v : null;
            }
            Matcher mb = Pattern.compile("(\\d+[.,]?\\d*)\\s*MB", Pattern.CASE_INSENSITIVE).matcher(text);
            if (mb.find()) {
                double v = Double.parseDouble(mb.group(1).replace(",", ".")) / 1024.0;
                return (v >= 0 && v <= 50) ? v : null;
            }
        } catch (NumberFormatException e) { Log.w(TAG, "OCR-Zahl ungültig: " + text); }
        return null;
    }

    // ============ VERBRAUCHSHISTORIE ============
    private void updateConsumptionHistory(double currentVolume) {
        long currentTime = System.currentTimeMillis();
        volumeHistory.add(currentVolume);
        timeHistory.add(currentTime);
        if (volumeHistory.size() > MAX_HISTORY) {
            volumeHistory.remove(0); timeHistory.remove(0);
        }
        if (volumeHistory.size() >= 2) calculateAverageConsumption();
    }

    private void calculateAverageConsumption() {
        double totalConsumption = 0; long totalTimeMinutes = 0;
        for (int i = 1; i < volumeHistory.size(); i++) {
            double diff = volumeHistory.get(i - 1) - volumeHistory.get(i);
            if (diff > 0) {
                totalConsumption += diff;
                totalTimeMinutes += (timeHistory.get(i) - timeHistory.get(i - 1)) / 60000;
            }
        }
        if (totalTimeMinutes > 0) {
            averageConsumptionRate = Math.max(totalConsumption / totalTimeMinutes, MIN_CONSUMPTION_RATE);
        }
    }

    // ============ WARTEZEIT-BERECHNUNG ============
    private long calculateDynamicWaitTime() {
        if (averageConsumptionRate <= 0 || Double.isNaN(averageConsumptionRate)) {
            return getHumanFallbackWaitTime();
        }
        double availableBuffer = lastDetectedVolume - REFILL_THRESHOLD;
        if (availableBuffer <= 0) return 0L;
        double waitMinutes = availableBuffer / averageConsumptionRate;
        if (Double.isNaN(waitMinutes) || waitMinutes <= 0) return getHumanFallbackWaitTime();
        waitMinutes = Math.max(3, Math.min(5, waitMinutes));
        return (long) (waitMinutes * 60 * 1000);
    }

    private long getHumanFallbackWaitTime() {
        return WAIT_AFTER_REFILL_LONG_MIN
                + (long) (random.nextDouble() * (WAIT_AFTER_REFILL_LONG_MAX - WAIT_AFTER_REFILL_LONG_MIN));
    }

    // ============ ENTSCHEIDUNG: REFILL ODER WARTEN ============
    private void handleVolumeCheck(double currentVolume) {
        if (currentVolume <= REFILL_THRESHOLD) {
            Log.d(TAG, "Volumen " + currentVolume + " GB <= Schwelle → Refill");
            updateStatus("♻️ Refill wird geklickt...");
            performRefillClick();
        } else {
            long wait = calculateDynamicWaitTime();
            Log.d(TAG, "Volumen " + currentVolume + " GB → warte " + (wait / 60000) + " Min");
            updateStatus("⏳ Warte " + (wait / 60000) + " Min");
            startCountdownThread(wait, () -> {
                if (isRunning) performScreenshotAndOcr();
            });
        }
    }

    private void startCountdownThread(long waitTimeMs, Runnable onFinish) {
        handler.postDelayed(() -> { if (onFinish != null) onFinish.run(); }, waitTimeMs);
    }
}
