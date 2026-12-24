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
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.preference.PreferenceManager;
import android.provider.Settings;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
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

    // ============ UI ============
    private WindowManager windowManager;
    private FrameLayout floatingView;
    private LinearLayout panel;
    private TextView tvStatus, tvCountdown, tvCycle, tvOcrResult, tvRate;
    private Button btnSwipePlace, btnRefillPlace, btnOcrNow;
    private Button btnSwipeTest, btnRefillTest, btnStopAuto, btnStartAuto;
    private Button btnClose, btnCrop;

    // ============ PREFERENCES ============
    private SharedPreferences prefs;
    private static final String PREF_SWIPE_START_X = "swipe_start_x";
    private static final String PREF_SWIPE_START_Y = "swipe_start_y";
    private static final String PREF_SWIPE_END_X = "swipe_end_x";
    private static final String PREF_SWIPE_END_Y = "swipe_end_y";
    private static final String PREF_REFILL_X = "refill_x";
    private static final String PREF_REFILL_Y = "refill_y";
    private static final String PREF_SWIPE_PLACED = "swipe_placed";
    private static final String PREF_REFILL_PLACED = "refill_placed";
    private static final String PREF_CROP_LEFT = "crop_left";
    private static final String PREF_CROP_TOP = "crop_top";
    private static final String PREF_CROP_RIGHT = "crop_right";
    private static final String PREF_CROP_BOTTOM = "crop_bottom";

    // ============ VERBRAUCHSHISTORIE ============
    private ArrayList<Double> volumeHistory = new ArrayList<>();
    private ArrayList<Long> timeHistory = new ArrayList<>();
    private static final int MAX_HISTORY = 10;
    private double averageConsumptionRate = 0.04;

    // ============ STATE ============
    private int screenWidth, screenHeight;
    private boolean isScreenshotReady = false;
    private boolean isProcessing = false;
    private boolean isRunning = false;
    private boolean isCropMode = false;
    private boolean cropSet = false;
    private int cycleCount = 0;
    private File lastScreenshotFile = null;
    private String lastOcrText = "";
    private long screenshotTime = 0;
    private double lastDetectedVolume = 0.0;

    // ============ CROP ============
    private int cropLeft = 0, cropTop = 0, cropRight = 0, cropBottom = 0;
    private View cropOverlayView = null;
    private float cropStartX = 0, cropStartY = 0;
    private float cropEndX = 0, cropEndY = 0;
    private boolean isDrawingCrop = false;
    private Handler cropAutoCloseHandler = new Handler(Looper.getMainLooper());
    private Runnable cropAutoCloseRunnable = null;
    private View cropFrameView = null;
    private boolean cropFrameVisible = false;

    // ============ POSITIONEN ============
    private Point swipeStart = new Point(0, 0);
    private Point swipeEnd = new Point(0, 0);
    private Point refillButton = new Point(500, 500);
    private boolean swipePlaced = false;
    private boolean refillPlaced = false;

    // ============ VISUAL HELPERS ============
    private View swipeStartVisual, swipeEndVisual, refillVisual;

    // ============ HANDLER & RANDOM ============
    private Handler handler = new Handler(Looper.getMainLooper());
    private Random random = new Random();

    // ============ OCR ============
    private TextRecognizer textRecognizer;
    private File[] screenshotFolders;

    // ============ ZEITEN ============
    private static final long WAIT_AFTER_REFILL_CLICK = 5000;
    private static final long WAIT_AFTER_SWIPE = 10000;
    private static final long WAIT_AFTER_REFILL_LONG_MIN = 3 * 60 * 1000;
    private static final long WAIT_AFTER_REFILL_LONG_MAX = 5 * 60 * 1000;
    private static final long WAIT_OCR_ERROR_MIN = 3 * 60 * 1000;
    private static final long WAIT_OCR_ERROR_MAX = 5 * 60 * 1000;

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

        if (floatingView == null || !floatingView.isAttachedToWindow()) {
            createOverlay();
        }
        isScreenshotReady = true;
        updateStatus("✅ Screenshot bereit");
    }

    @Override
    public boolean onUnbind(Intent intent) {
        handler.removeCallbacksAndMessages(null);
        cropAutoCloseHandler.removeCallbacksAndMessages(null);
        return true;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        cropAutoCloseHandler.removeCallbacksAndMessages(null);
        removeCropFrame();
        if (cropOverlayView != null) {
            try { windowManager.removeView(cropOverlayView); } catch (Exception ignored) {}
            cropOverlayView = null;
        }
        if (swipeStartVisual != null) { try { windowManager.removeView(swipeStartVisual); } catch (Exception ignored) {} }
        if (swipeEndVisual != null) { try { windowManager.removeView(swipeEndVisual); } catch (Exception ignored) {} }
        if (refillVisual != null) { try { windowManager.removeView(refillVisual); } catch (Exception ignored) {} }
        if (floatingView != null) {
            try { windowManager.removeView(floatingView); } catch (Exception ignored) {}
            floatingView = null;
        }
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {}

    @Override
    public void onInterrupt() {}

    // ============ CROP ============
    private void loadCropCoordinates() {
        cropLeft = prefs.getInt(PREF_CROP_LEFT, -1);
        cropTop = prefs.getInt(PREF_CROP_TOP, -1);
        cropRight = prefs.getInt(PREF_CROP_RIGHT, -1);
        cropBottom = prefs.getInt(PREF_CROP_BOTTOM, -1);
        if (cropLeft >= 0 && cropTop >= 0 && cropRight >= 0 && cropBottom >= 0) {
            cropSet = true;
        } else {
            cropSet = false;
            cropLeft = screenWidth / 4;
            cropTop = screenHeight / 4;
            cropRight = screenWidth * 3 / 4;
            cropBottom = screenHeight * 2 / 3;
        }
    }

    private void saveCropCoordinates() {
        prefs.edit()
                .putInt(PREF_CROP_LEFT, cropLeft)
                .putInt(PREF_CROP_TOP, cropTop)
                .putInt(PREF_CROP_RIGHT, cropRight)
                .putInt(PREF_CROP_BOTTOM, cropBottom)
                .apply();
        cropSet = true;
        Toast.makeText(this, "✅ Crop gespeichert!", Toast.LENGTH_SHORT).show();
    }

    private void startCropMode() {
        if (isCropMode) {
            closeCropMode();
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "❌ Overlay-Berechtigung fehlt!", Toast.LENGTH_LONG).show();
            return;
        }
        isCropMode = true;
        cropFrameVisible = false;
        updateStatus("✂️ Ziehe Bereich für OCR (3s Auto-Close)");
        createCropOverlay();
    }

    private void closeCropMode() {
        isCropMode = false;
        removeCropFrame();
        if (cropOverlayView != null) {
            try { windowManager.removeView(cropOverlayView); } catch (Exception ignored) {}
            cropOverlayView = null;
        }
        cropAutoCloseHandler.removeCallbacks(cropAutoCloseRunnable);
        cropAutoCloseRunnable = null;
        updateStatus("● Crop-Modus beendet");
    }

    private void scheduleAutoClose() {
        cropAutoCloseHandler.removeCallbacks(cropAutoCloseRunnable);
        cropAutoCloseRunnable = () -> {
            if (isCropMode && !isDrawingCrop) {
                closeCropMode();
            }
        };
        cropAutoCloseHandler.postDelayed(cropAutoCloseRunnable, 3000);
    }

    private void showCropFrame(float left, float top, float right, float bottom) {
        if (cropFrameView != null && cropFrameVisible) {
            WindowManager.LayoutParams params = (WindowManager.LayoutParams) cropFrameView.getLayoutParams();
            params.x = (int)left;
            params.y = (int)top;
            params.width = Math.max(10, (int)(right - left));
            params.height = Math.max(10, (int)(bottom - top));
            try { windowManager.updateViewLayout(cropFrameView, params); } catch (Exception ignored) {}
            return;
        }
        removeCropFrame();
        int width = Math.max(10, (int)(right - left));
        int height = Math.max(10, (int)(bottom - top));

        cropFrameView = new View(this) {
            @Override
            protected void onDraw(Canvas canvas) {
                super.onDraw(canvas);
                Paint paint = new Paint();
                paint.setColor(Color.parseColor("#00E676"));
                paint.setStrokeWidth(5);
                paint.setStyle(Paint.Style.STROKE);
                paint.setAntiAlias(true);
                canvas.drawRect(0, 0, getWidth(), getHeight(), paint);
            }
        };

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                width, height,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
                PixelFormat.TRANSLUCENT
        );
        params.gravity = Gravity.TOP | Gravity.START;
        params.x = (int)left;
        params.y = (int)top;
        cropFrameView.setElevation(1000);

        try {
            windowManager.addView(cropFrameView, params);
            cropFrameVisible = true;
        } catch (Exception e) {
            cropFrameView = null;
            cropFrameVisible = false;
        }
    }

    private void removeCropFrame() {
        if (cropFrameView != null) {
            try { windowManager.removeView(cropFrameView); } catch (Exception ignored) {}
            cropFrameView = null;
        }
        cropFrameVisible = false;
    }

    private void createCropOverlay() {
        if (cropOverlayView != null) {
            try { windowManager.removeView(cropOverlayView); } catch (Exception ignored) {}
            cropOverlayView = null;
        }
        FrameLayout container = new FrameLayout(this);
        container.setBackgroundColor(Color.TRANSPARENT);

        cropOverlayView = new View(this);
        cropOverlayView.setOnTouchListener((v, event) -> {
            float rawX = Math.max(0, Math.min(screenWidth, event.getRawX()));
            float rawY = Math.max(0, Math.min(screenHeight, event.getRawY()));

            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    cropStartX = rawX;
                    cropStartY = rawY;
                    cropEndX = rawX;
                    cropEndY = rawY;
                    isDrawingCrop = true;
                    showCropFrame(cropStartX, cropStartY, cropEndX, cropEndY);
                    cropAutoCloseHandler.removeCallbacks(cropAutoCloseRunnable);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    cropEndX = rawX;
                    cropEndY = rawY;
                    if (isDrawingCrop) {
                        showCropFrame(
                                Math.min(cropStartX, cropEndX),
                                Math.min(cropStartY, cropEndY),
                                Math.max(cropStartX, cropEndX),
                                Math.max(cropStartY, cropEndY)
                        );
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    cropEndX = rawX;
                    cropEndY = rawY;
                    isDrawingCrop = false;
                    int left = (int)Math.min(cropStartX, cropEndX);
                    int top = (int)Math.min(cropStartY, cropEndY);
                    int right = (int)Math.max(cropStartX, cropEndX);
                    int bottom = (int)Math.max(cropStartY, cropEndY);

                    if (right - left > 50 && bottom - top > 50) {
                        cropLeft = left;
                        cropTop = top;
                        cropRight = right;
                        cropBottom = bottom;
                        saveCropCoordinates();
                    } else {
                        Toast.makeText(OverlayService.this, "⚠️ Bereich zu klein!", Toast.LENGTH_SHORT).show();
                    }
                    handler.postDelayed(this::removeCropFrame, 500);
                    scheduleAutoClose();
                    return true;
            }
            return false;
        });

        container.addView(cropOverlayView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
                PixelFormat.TRANSLUCENT
        );
        params.gravity = Gravity.TOP | Gravity.START;

        try {
            windowManager.addView(container, params);
            cropOverlayView = container;
        } catch (Exception e) {
            isCropMode = false;
            cropOverlayView = null;
        }
    }

    // ============ MENSCHLICHE GESTEN ============

    // Erzeugt eine leicht gekrümmte Swipe-Bahn (quadratische Bézier-Kurve)
    private Path buildHumanSwipePath(float sx, float sy, float ex, float ey) {
        Path path = new Path();
        path.moveTo(sx, sy);

        float dx = ex - sx;
        float dy = ey - sy;
        float len = (float) Math.sqrt(dx * dx + dy * dy);
        if (len < 1f) len = 1f;

        // Einheitsvektor senkrecht zur Swipe-Richtung
        float px = -dy / len;
        float py = dx / len;

        // Seitlicher Ausschlag (Krümmung) zwischen ±(4% der Länge), min 12px, max 70px
        float curveMagnitude = Math.max(12f, Math.min(70f, len * 0.04f));
        float curve = (random.nextFloat() - 0.5f) * 2f * curveMagnitude;

        // Mittelpunkt + seitlicher Offset als Kontrollpunkt
        float midX = (sx + ex) / 2f + px * curve;
        float midY = (sy + ey) / 2f + py * curve;

        path.quadTo(midX, midY, ex, ey);
        return path;
    }

    // ============ SWIPE (menschlich variierend) ============
    private void performSwipe() {
        if (!swipePlaced || (swipeStart.x == 0 && swipeStart.y == 0)) {
            Log.w(TAG, "Swipe-Position nicht gesetzt");
            Toast.makeText(this, "⚠️ Bitte zuerst Swipe-Position setzen", Toast.LENGTH_SHORT).show();
            return;
        }

        // Startpunkt: ±22 px Jitter
        float sx = swipeStart.x + (random.nextFloat() - 0.5f) * 44f;
        float sy = swipeStart.y + (random.nextFloat() - 0.5f) * 44f;

        // Richtungsvektor + leichte Längenvariation (0,93 bis 1,07)
        float dx = swipeEnd.x - swipeStart.x;
        float dy = swipeEnd.y - swipeStart.y;
        float lengthFactor = 0.93f + random.nextFloat() * 0.14f;
        float ex = sx + dx * lengthFactor;
        float ey = sy + dy * lengthFactor;

        // Endpunkt: zusätzlich ±18 px Jitter
        ex += (random.nextFloat() - 0.5f) * 36f;
        ey += (random.nextFloat() - 0.5f) * 36f;

        // Auf Bildschirm begrenzen
        ex = Math.max(10, Math.min(screenWidth - 10, ex));
        ey = Math.max(10, Math.min(screenHeight - 10, ey));
        sx = Math.max(10, Math.min(screenWidth - 10, sx));
        sy = Math.max(10, Math.min(screenHeight - 10, sy));

        // Gekrümmte Bahn
        Path path = buildHumanSwipePath(sx, sy, ex, ey);

        // Dauer: 300–700 ms (menschlich)
        long duration = 300 + random.nextInt(400);

        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0, duration);
        GestureDescription gesture = new GestureDescription.Builder().addStroke(stroke).build();

        Log.d(TAG, "Swipe: (" + sx + "," + sy + ") -> (" + ex + "," + ey
                + "), L=" + lengthFactor + ", D=" + duration + "ms");

        dispatchGesture(gesture, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription g) {
                Log.d(TAG, "Swipe abgeschlossen – warte 10s");
                updateStatus("🔄 Swipe ok – warte 10s");
                startCountdownThread(WAIT_AFTER_SWIPE, OverlayService.this::performScreenshotAndOcr);
            }
            @Override public void onCancelled(GestureDescription g) {
                Log.w(TAG, "Swipe abgebrochen");
                startCountdownThread(WAIT_AFTER_SWIPE, OverlayService.this::performScreenshotAndOcr);
            }
        }, handler);
    }

    // ============ REFILL-KLICK (menschlich variierend) ============
    private void performRefillClick() {
        if (!refillPlaced) {
            Toast.makeText(this, "⚠️ Bitte zuerst Refill-Position setzen", Toast.LENGTH_SHORT).show();
            return;
        }

        // Zufälliger Klickpunkt innerhalb ±25 px um das Button-Zentrum
        float x = refillButton.x + (random.nextFloat() - 0.5f) * 50f;
        float y = refillButton.y + (random.nextFloat() - 0.5f) * 50f;

        // Auf Bildschirm begrenzen
        x = Math.max(5, Math.min(screenWidth - 5, x));
        y = Math.max(5, Math.min(screenHeight - 5, y));

        // Sehr kleiner Pfad (damit sicher als Tap erkannt wird)
        Path p = new Path();
        p.moveTo(x, y);
        p.lineTo(x + 0.6f, y + 0.6f);

        // Tippdauer: 70–150 ms (menschlich)
        long tapDuration = 70 + random.nextInt(80);

        Log.d(TAG, "Refill-Tap @ (" + x + "," + y + ") D=" + tapDuration + "ms");

        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, tapDuration))
                .build();

        dispatchGesture(gesture, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription g) {
                Log.d(TAG, "Refill-Klick abgeschlossen – warte 5s");
                updateStatus("♻️ Refill geklickt – warte 5s");
                startCountdownThread(WAIT_AFTER_REFILL_CLICK, OverlayService.this::performSwipe);
            }
            @Override public void onCancelled(GestureDescription g) {
                startCountdownThread(WAIT_AFTER_REFILL_CLICK, OverlayService.this::performSwipe);
            }
        }, handler);
    }

    // ============ SCREENSHOT & OCR ============
    private void performScreenshotAndOcr() {
        if (isProcessing) return;
        if (!isScreenshotReady) {
            Toast.makeText(this, "⚠️ Screenshot noch nicht bereit", Toast.LENGTH_SHORT).show();
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            Toast.makeText(this, "❌ Android 9+ benötigt", Toast.LENGTH_LONG).show();
            return;
        }
        if (isCropMode) {
            Toast.makeText(this, "⚠️ Crop-Modus aktiv! Beende zuerst", Toast.LENGTH_SHORT).show();
            return;
        }

        isProcessing = true;
        screenshotTime = System.currentTimeMillis();
        updateStatus("📸 Screenshot wird ausgelöst...");
        performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT);
        startCountdownThread(5000, () -> findScreenshotInAllFolders(1));
    }

    private void findScreenshotInAllFolders(int attempt) {
        if (!isProcessing) return;
        if (attempt > 20) {
            isProcessing = false;
            updateStatus("❌ Screenshot nicht gefunden");
            scheduleRetryAfterError();
            return;
        }

        File latestFile = null;
        long latestTime = 0;
        for (File folder : screenshotFolders) {
            if (folder == null || !folder.exists()) continue;
            File[] files = folder.listFiles((dir, name) ->
                    name.toLowerCase().endsWith(".png") || name.toLowerCase().endsWith(".jpg"));
            if (files == null) continue;
            for (File file : files) {
                long mod = file.lastModified();
                if (mod >= screenshotTime - 2000 && mod > latestTime) {
                    latestTime = mod;
                    latestFile = file;
                }
            }
        }

        if (latestFile == null) {
            startCountdownThread(1000, () -> findScreenshotInAllFolders(attempt + 1));
            return;
        }

        lastScreenshotFile = latestFile;
        Bitmap fullBitmap = BitmapFactory.decodeFile(latestFile.getAbsolutePath());
        if (fullBitmap == null) {
            isProcessing = false;
            updateStatus("❌ Screenshot laden fehlgeschlagen");
            scheduleRetryAfterError();
            return;
        }

        Bitmap croppedBitmap = createPartialScreenshot(fullBitmap);
        fullBitmap.recycle();
        if (croppedBitmap == null) {
            isProcessing = false;
            updateStatus("❌ Cropping fehlgeschlagen");
            scheduleRetryAfterError();
            return;
        }
        performOcrOnBitmap(croppedBitmap);
    }

    private Bitmap createPartialScreenshot(Bitmap fullScreenshot) {
        try {
            if (!cropSet || cropLeft < 0 || cropTop < 0 || cropRight < 0 || cropBottom < 0) {
                cropLeft = screenWidth / 4;
                cropTop = screenHeight / 4;
                cropRight = screenWidth * 3 / 4;
                cropBottom = screenHeight * 2 / 3;
                cropSet = true;
            }
            int left = Math.max(0, Math.min(cropLeft, fullScreenshot.getWidth() - 10));
            int top = Math.max(0, Math.min(cropTop, fullScreenshot.getHeight() - 10));
            int right = Math.min(fullScreenshot.getWidth(), Math.max(cropRight, left + 50));
            int bottom = Math.min(fullScreenshot.getHeight(), Math.max(cropBottom, top + 50));
            if (right - left < 50 || bottom - top < 50) return null;
            return Bitmap.createBitmap(fullScreenshot, left, top, right - left, bottom - top);
        } catch (Exception e) {
            return null;
        }
    }

    private void performOcrOnBitmap(Bitmap screenshot) {
        if (screenshot == null) {
            isProcessing = false;
            return;
        }

        int maxWidth = 1600;
        final Bitmap finalScaledBitmap;
        if (screenshot.getWidth() > maxWidth) {
            float ratio = (float) maxWidth / screenshot.getWidth();
            finalScaledBitmap = Bitmap.createScaledBitmap(screenshot, maxWidth,
                    (int) (screenshot.getHeight() * ratio), true);
            if (finalScaledBitmap != screenshot) {
                screenshot.recycle();
            }
        } else {
            finalScaledBitmap = screenshot;
        }

        InputImage image = InputImage.fromBitmap(finalScaledBitmap, 0);
        textRecognizer.process(image)
                .addOnSuccessListener(visionText -> {
                    String resultText = visionText.getText();
                    lastOcrText = resultText;
                    Double volume = parseVolume(resultText);
                    isProcessing = false;

                    if (lastScreenshotFile != null && lastScreenshotFile.exists()) {
                        lastScreenshotFile.delete();
                        lastScreenshotFile = null;
                    }

                    if (volume != null) {
                        lastDetectedVolume = volume;
                        updateConsumptionHistory(volume);
                        updateOcrResult(" " + String.format("%.2f", volume) + " GB");
                        updateStatus("✅ " + String.format("%.2f", volume) + " GB");
                        handleVolumeCheck(volume);
                    } else {
                        lastDetectedVolume = 0.0;
                        updateOcrResult(" Kein GB-Wert");
                        updateStatus("⚠️ Kein Wert – warte 3-5 Min");
                        if (isRunning) {
                            scheduleRetryAfterError();
                        }
                    }
                    if (!finalScaledBitmap.isRecycled()) {
                        finalScaledBitmap.recycle();
                    }
                })
                .addOnFailureListener(e -> {
                    isProcessing = false;
                    updateStatus("❌ OCR Fehler – warte 3-5 Min");
                    if (!finalScaledBitmap.isRecycled()) {
                        finalScaledBitmap.recycle();
                    }
                    if (isRunning) {
                        scheduleRetryAfterError();
                    }
                });
    }

    private void scheduleRetryAfterError() {
        long wait = getOcrErrorWaitTime();
        updateStatus("⏳ Fehler – warte " + Math.max(1, wait / 60000) + " Min");
        startCountdownThread(wait, () -> {
            if (isRunning) {
                // Erst Swipe, damit die App aktuelle Daten lädt
                performSwipe();
            }
        });
    }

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
        } catch (NumberFormatException e) {}
        return null;
    }

    // ============ HISTORIE ============
    private void updateConsumptionHistory(double currentVolume) {
        long currentTime = System.currentTimeMillis();
        volumeHistory.add(currentVolume);
        timeHistory.add(currentTime);
        if (volumeHistory.size() > MAX_HISTORY) {
            volumeHistory.remove(0);
            timeHistory.remove(0);
        }
        if (volumeHistory.size() >= 2) calculateAverageConsumption();
    }

    private void calculateAverageConsumption() {
        double totalConsumption = 0;
        long totalTimeMinutes = 0;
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
        updateRate();
    }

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

    private long getOcrErrorWaitTime() {
        return WAIT_OCR_ERROR_MIN
                + (long) (random.nextDouble() * (WAIT_OCR_ERROR_MAX - WAIT_OCR_ERROR_MIN));
    }

    private void handleVolumeCheck(double currentVolume) {
        if (currentVolume <= REFILL_THRESHOLD) {
            updateStatus("♻️ Refill wird geklickt...");
            cycleCount++;
            updateCycle();
            performRefillClick();
        } else {
            long wait = calculateDynamicWaitTime();
            updateStatus("⏳ Warte " + Math.max(1, wait / 60000) + " Min");
            startCountdownThread(wait, () -> {
                if (isRunning) {
                    // Nach Wartezeit: erst Swipe, damit die App den neuen Verbrauch anzeigt
                    performSwipe();
                }
            });
        }
    }

    private void startCountdownThread(long waitTimeMs, Runnable onFinish) {
        long totalSecs = waitTimeMs / 1000;
        long mins = totalSecs / 60;
        long secs = totalSecs % 60;
        updateCountdown(String.format("⏱ Warte: %d:%02d", mins, secs));
        handler.postDelayed(() -> {
            if (onFinish != null) onFinish.run();
        }, waitTimeMs);
    }

    // ============ UI ============
    private int overlayType() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private GradientDrawable roundedBg(int color, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private void createOverlay() {
        if (floatingView != null && floatingView.isAttachedToWindow()) return;

        floatingView = new FrameLayout(this);
        floatingView.setBackgroundColor(Color.TRANSPARENT);

        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(10), dp(8), dp(10), dp(10));
        panel.setBackground(roundedBg(Color.parseColor("#CC1E1E1E"), 14));

        // ===== HEADER (dragbar) =====
        TextView header = new TextView(this);
        header.setText("  Lidl Refill  ⋮⋮");
        header.setTextColor(Color.WHITE);
        header.setTextSize(14);
        header.setTypeface(null, android.graphics.Typeface.BOLD);
        header.setPadding(dp(4), dp(6), dp(4), dp(6));
        header.setBackground(roundedBg(Color.parseColor("#FF333333"), 10));

        header.setOnTouchListener(new View.OnTouchListener() {
            float startX, startY;
            int startParamX, startParamY;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                WindowManager.LayoutParams lp = (WindowManager.LayoutParams) floatingView.getLayoutParams();
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        startX = event.getRawX();
                        startY = event.getRawY();
                        startParamX = lp.x;
                        startParamY = lp.y;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        lp.x = startParamX + (int)(event.getRawX() - startX);
                        lp.y = startParamY + (int)(event.getRawY() - startY);
                        try { windowManager.updateViewLayout(floatingView, lp); } catch (Exception ignored) {}
                        return true;
                }
                return false;
            }
        });
        panel.addView(header);

        // ===== STATUS-ZEILEN =====
        tvStatus = makeTextView("● Bereit");
        tvCountdown = makeTextView("⏱ Warte: --:--");
        tvCycle = makeTextView("Zyklus: 0");
        tvOcrResult = makeTextView("OCR: --");
        tvRate = makeTextView("Rate: 0.04 GB/Min");

        panel.addView(tvStatus);
        panel.addView(tvCountdown);
        panel.addView(tvCycle);
        panel.addView(tvOcrResult);
        panel.addView(tvRate);

        // ===== BUTTONS =====
        btnStartAuto = makeButton("▶ Auto-Start");
        btnStopAuto = makeButton("⏹ Auto-Stop");
        btnOcrNow = makeButton("📸 OCR jetzt");
        btnSwipePlace = makeButton("✋ Swipe setzen");
        btnRefillPlace = makeButton("♻️ Refill setzen");
        btnSwipeTest = makeButton("▶ Swipe-Test");
        btnRefillTest = makeButton("▶ Refill-Test");
        btnCrop = makeButton("✂️ Crop");
        btnClose = makeButton("✖ Schließen");

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.addView(btnStartAuto, weightParams());
        row1.addView(btnStopAuto, weightParams());
        panel.addView(row1);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.addView(btnOcrNow, weightParams());
        row2.addView(btnCrop, weightParams());
        panel.addView(row2);

        LinearLayout row3 = new LinearLayout(this);
        row3.setOrientation(LinearLayout.HORIZONTAL);
        row3.addView(btnSwipePlace, weightParams());
        row3.addView(btnRefillPlace, weightParams());
        panel.addView(row3);

        LinearLayout row4 = new LinearLayout(this);
        row4.setOrientation(LinearLayout.HORIZONTAL);
        row4.addView(btnSwipeTest, weightParams());
        row4.addView(btnRefillTest, weightParams());
        panel.addView(row4);

        panel.addView(btnClose);

        floatingView.addView(panel);

        // ===== BUTTON-AKTIONEN =====
        btnStartAuto.setOnClickListener(v -> {
            if (!swipePlaced || !refillPlaced) {
                Toast.makeText(this, "⚠️ Bitte Swipe und Refill zuerst positionieren", Toast.LENGTH_LONG).show();
                return;
            }
            isRunning = true;
            updateStatus("🔄 Auto gestartet");
            performScreenshotAndOcr();
        });
        btnStopAuto.setOnClickListener(v -> {
            isRunning = false;
            handler.removeCallbacksAndMessages(null);
            updateStatus("⏹ Auto gestoppt");
        });
        btnOcrNow.setOnClickListener(v -> performScreenshotAndOcr());
        btnSwipePlace.setOnClickListener(v -> showPlacementMarker(true));
        btnRefillPlace.setOnClickListener(v -> showPlacementMarker(false));
        btnSwipeTest.setOnClickListener(v -> performSwipe());
        btnRefillTest.setOnClickListener(v -> performRefillClick());
        btnCrop.setOnClickListener(v -> startCropMode());
        btnClose.setOnClickListener(v -> stopAutoAndClose());

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        params.x = 0;
        params.y = dp(80);

        try {
            windowManager.addView(floatingView, params);
        } catch (Exception e) {
            Log.e(TAG, "Overlay addView fehlgeschlagen", e);
            floatingView = null;
            return;
        }
    }

    private TextView makeTextView(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor("#E0E0E0"));
        tv.setTextSize(12);
        tv.setPadding(dp(2), dp(1), dp(2), dp(1));
        return tv;
    }

    private Button makeButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(11);
        b.setTextColor(Color.WHITE);
        b.setAllCaps(false);
        b.setBackground(roundedBg(Color.parseColor("#FF2F6FED"), 8));
        b.setPadding(dp(6), dp(4), dp(6), dp(4));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(2), dp(2), dp(2), dp(2));
        b.setLayoutParams(lp);
        return b;
    }

    private LinearLayout.LayoutParams weightParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(2), dp(2), dp(2), dp(2));
        return lp;
    }

    private void stopAutoAndClose() {
        isRunning = false;
        handler.removeCallbacksAndMessages(null);
        closeCropMode();
        if (floatingView != null) {
            try { windowManager.removeView(floatingView); } catch (Exception ignored) {}
            floatingView = null;
        }
        stopSelf();
    }

    // ============ PLATZIERUNGS-MARKER ============
    private void showPlacementMarker(boolean isSwipe) {
        if (isSwipe) {
            if (swipeStart.x == 0 && swipeStart.y == 0) {
                swipeStart.x = screenWidth / 2;
                swipeStart.y = screenHeight / 4;
                swipeEnd.x = screenWidth / 2;
                swipeEnd.y = screenHeight / 2;
                prefs.edit()
                        .putInt(PREF_SWIPE_START_X, swipeStart.x)
                        .putInt(PREF_SWIPE_START_Y, swipeStart.y)
                        .putInt(PREF_SWIPE_END_X, swipeEnd.x)
                        .putInt(PREF_SWIPE_END_Y, swipeEnd.y)
                        .apply();
            }
            if (swipeStartVisual == null) swipeStartVisual = createMarker(Color.parseColor("#FFEB3B"), "S");
            if (swipeEndVisual == null) swipeEndVisual = createMarker(Color.parseColor("#FF9800"), "E");
            addMarkerIfNeeded(swipeStartVisual, swipeStart.x, swipeStart.y);
            addMarkerIfNeeded(swipeEndVisual, swipeEnd.x, swipeEnd.y);
            swipePlaced = true;
            prefs.edit().putBoolean(PREF_SWIPE_PLACED, true).apply();
        } else {
            if (refillButton.x == 500 && refillButton.y == 500) {
                refillButton.x = screenWidth / 2;
                refillButton.y = screenHeight / 2;
                prefs.edit()
                        .putInt(PREF_REFILL_X, refillButton.x)
                        .putInt(PREF_REFILL_Y, refillButton.y)
                        .apply();
            }
            if (refillVisual == null) refillVisual = createMarker(Color.parseColor("#00E676"), "R");
            addMarkerIfNeeded(refillVisual, refillButton.x, refillButton.y);
            refillPlaced = true;
            prefs.edit().putBoolean(PREF_REFILL_PLACED, true).apply();
        }
        Toast.makeText(this, "Ziehe den Marker an die gewünschte Position", Toast.LENGTH_SHORT).show();
    }

    private void addMarkerIfNeeded(View marker, int x, int y) {
        if (marker == null) return;
        if (marker.isAttachedToWindow()) {
            try { windowManager.removeView(marker); } catch (Exception ignored) {}
        }
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                dp(44), dp(44),
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = x;
        lp.y = y;
        try { windowManager.addView(marker, lp); } catch (Exception ignored) {}
    }

    private View createMarker(int color, String label) {
        TextView marker = new TextView(this);
        marker.setText(label);
        marker.setTextColor(Color.BLACK);
        marker.setTextSize(16);
        marker.setGravity(Gravity.CENTER);
        marker.setBackground(roundedBg(color, 22));

        marker.setOnTouchListener(new View.OnTouchListener() {
            float startX, startY;
            int startXParam, startYParam;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                WindowManager.LayoutParams lp = (WindowManager.LayoutParams) v.getLayoutParams();
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        startX = event.getRawX();
                        startY = event.getRawY();
                        startXParam = lp.x;
                        startYParam = lp.y;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        lp.x = startXParam + (int)(event.getRawX() - startX);
                        lp.y = startYParam + (int)(event.getRawY() - startY);
                        try { windowManager.updateViewLayout(v, lp); } catch (Exception ignored) {}
                        return true;
                    case MotionEvent.ACTION_UP:
                        int newX = lp.x + dp(22);
                        int newY = lp.y + dp(22);

                        if ("S".equals(label)) {
                            swipeStart.x = newX; swipeStart.y = newY;
                            prefs.edit().putInt(PREF_SWIPE_START_X, newX).putInt(PREF_SWIPE_START_Y, newY).apply();
                        } else if ("E".equals(label)) {
                            swipeEnd.x = newX; swipeEnd.y = newY;
                            prefs.edit().putInt(PREF_SWIPE_END_X, newX).putInt(PREF_SWIPE_END_Y, newY).apply();
                        } else if ("R".equals(label)) {
                            refillButton.x = newX; refillButton.y = newY;
                            prefs.edit().putInt(PREF_REFILL_X, newX).putInt(PREF_REFILL_Y, newY).apply();
                        }
                        Toast.makeText(OverlayService.this, "✅ Position gespeichert", Toast.LENGTH_SHORT).show();
                        return true;
                }
                return false;
            }
        });
        return marker;
    }

    // ============ UI-UPDATES ============
    private void updateStatus(String text) {
        if (tvStatus != null) tvStatus.setText(text);
    }

    private void updateCountdown(String text) {
        if (tvCountdown != null) tvCountdown.setText(text);
    }

    private void updateCycle() {
        if (tvCycle != null) tvCycle.setText("Zyklus: " + cycleCount);
    }

    private void updateOcrResult(String text) {
        if (tvOcrResult != null) tvOcrResult.setText("OCR:" + text);
    }

    private void updateRate() {
        if (tvRate != null) tvRate.setText(String.format("Rate: %.2f GB/Min", averageConsumptionRate));
    }

    // ============ POSITIONEN LADEN ============
    private void loadPositions() {
        swipeStart.x = prefs.getInt(PREF_SWIPE_START_X, 0);
        swipeStart.y = prefs.getInt(PREF_SWIPE_START_Y, 0);
        swipeEnd.x = prefs.getInt(PREF_SWIPE_END_X, 0);
        swipeEnd.y = prefs.getInt(PREF_SWIPE_END_Y, 0);
        refillButton.x = prefs.getInt(PREF_REFILL_X, 500);
        refillButton.y = prefs.getInt(PREF_REFILL_Y, 500);
        swipePlaced = prefs.getBoolean(PREF_SWIPE_PLACED, false);
        refillPlaced = prefs.getBoolean(PREF_REFILL_PLACED, false);
    }
}
