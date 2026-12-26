package com.lidlrefill.app;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.content.ContentUris;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.HardwareBuffer;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.preference.PreferenceManager;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Log;
import android.util.TypedValue;
import android.view.Display;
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
import java.io.InputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class OverlayService extends AccessibilityService {
    private static final String TAG = "LidlRefill";

    // ============ UI ============
    private WindowManager windowManager;
    private FrameLayout floatingView;
    private LinearLayout panel;
    private TextView tvStatus, tvCycle, tvOcrResult, tvRate;
    private Button btnSwipePlace, btnRefillPlace;
    private Button btnSwipeTest, btnRefillTest, btnStopAuto, btnStartAuto;
    private Button btnClose, btnCrop;

    // ============ PLACEMENT ============
    private enum PlacementMode { NONE, SWIPE, REFILL }
    private PlacementMode placementMode = PlacementMode.NONE;
    private LinearLayout placementBar;
    private View swipeMarker;
    private View refillMarker;
    private int swipeMarkerWidthPx;
    private int swipeMarkerHeightPx;

    // ============ PREFERENCES ============
    private SharedPreferences prefs;
    private static final String PREF_SWIPE_CENTER_X = "swipe_center_x";
    private static final String PREF_SWIPE_CENTER_Y = "swipe_center_y";
    private static final String PREF_SWIPE_LENGTH = "swipe_length";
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
    private int cycleCount = 1;
    private File lastScreenshotFile = null;
    private String lastOcrText = "";
    private long screenshotTime = 0;
    private double lastDetectedVolume = 0.0;
    private double currentRefillThreshold = 0.30;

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

    // ============ HANDLER & RANDOM ============
    private Handler handler = new Handler(Looper.getMainLooper());
    private Random random = new Random();

    // ============ COUNTDOWN ============
    private Runnable countdownRunnable = null;
    private long countdownEndTime = 0;
    private int countdownGeneration = 0;
    private String statusMessage = "● Bereit";
    private String countdownText = null;
    private boolean backupCountdown = false;

    // ============ OCR ============
    private TextRecognizer textRecognizer;
    private File[] screenshotFolders;

    // ============ ZEITEN ============
    private static final long WAIT_AFTER_REFILL_CLICK = 5000;
    private static final long WAIT_AFTER_SWIPE = 10000;
    private static final long SCREENSHOT_SAVE_DELAY = 10000;
    private static final long HIDE_BEFORE_SCREENSHOT_DELAY = 350;
    private static final long WAIT_AFTER_REFILL_LONG_MIN = 3 * 60 * 1000;
    private static final long WAIT_AFTER_REFILL_LONG_MAX = 5 * 60 * 1000;
    private static final long WAIT_OCR_ERROR_MIN = 3 * 60 * 1000;
    private static final long WAIT_OCR_ERROR_MAX = 5 * 60 * 1000;

    private static final double REFILL_THRESHOLD_MIN = 0.20;
    private static final double REFILL_THRESHOLD_MAX = 0.50;
    private static final double MIN_CONSUMPTION_RATE = 0.04;

    @Override
    public void onCreate() {
        super.onCreate();
        Log.d(TAG, "onCreate");
        initializeResources();
        chooseNextRefillThreshold();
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

        swipeMarkerWidthPx = dp(64);
        swipeMarkerHeightPx = Math.max(dp(160), Math.min(dp(240), (int)(screenHeight * 0.30f)));

        loadCropCoordinates();
        loadPositions();

        textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);

        screenshotFolders = new File[]{
                new File(Environment.getExternalStorageDirectory(), "Pictures/Screenshots"),
                new File(Environment.getExternalStorageDirectory(), "DCIM/Screenshots"),
                new File(Environment.getExternalStorageDirectory(), "Screenshots"),
                new File(Environment.getExternalStorageDirectory(), "Pictures"),
                new File(Environment.getExternalStorageDirectory(), "DCIM"),
                new File(Environment.getExternalStorageDirectory(), "Download"),
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)
        };
    }

    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
        Log.d(TAG, "onServiceConnected");
        if (windowManager == null) initializeResources();

        // Die Fähigkeiten (Gesten und Screenshot) kommen aus
        // accessibility_service_config.xml. Hier nicht mit einer neu
        // erzeugten ServiceInfo überschreiben: das kann Flags verlieren.
        AccessibilityServiceInfo info = getServiceInfo();
        if (info == null) {
            Log.e(TAG, "Accessibility-ServiceInfo fehlt");
            updateStatus("❌ Accessibility-Konfiguration fehlt");
            return;
        }
        Log.i(TAG, "Accessibility capabilities=" + info.getCapabilities()
                + ", flags=" + info.flags);

        if (floatingView == null || !floatingView.isAttachedToWindow()) {
            createOverlay();
        }
        isScreenshotReady = true;
        updateStatus("✅ Bereit");
    }

    @Override
    public boolean onUnbind(Intent intent) {
        cancelCountdown();
        handler.removeCallbacksAndMessages(null);
        cropAutoCloseHandler.removeCallbacksAndMessages(null);
        return true;
    }

    @Override
    public void onDestroy() {
        cancelCountdown();
        handler.removeCallbacksAndMessages(null);
        cropAutoCloseHandler.removeCallbacksAndMessages(null);
        removeCropFrame();
        if (cropOverlayView != null) {
            try { windowManager.removeView(cropOverlayView); } catch (Exception ignored) {}
            cropOverlayView = null;
        }
        removePlacementViews();
        if (floatingView != null) {
            try { windowManager.removeView(floatingView); } catch (Exception ignored) {}
            floatingView = null;
        }
        if (textRecognizer != null) {
            try { textRecognizer.close(); } catch (Exception ignored) {}
            textRecognizer = null;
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
            cropLeft = 0;
            cropTop = 0;
            cropRight = screenWidth;
            cropBottom = screenHeight;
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
        if (isCropMode) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "❌ Overlay-Berechtigung fehlt!", Toast.LENGTH_LONG).show();
            return;
        }
        isCropMode = true;
        isDrawingCrop = false;
        cropFrameVisible = false;
        // Das komplette Haupt-Overlay ausblenden; die Crop-Auswahl läuft
        // als separates Fenster weiter und bleibt dadurch bedienbar.
        if (floatingView != null) floatingView.setVisibility(View.GONE);
        Toast.makeText(this, "✂️ Ziehe das OCR-Rechteck auf und tippe danach auf Fertig.", Toast.LENGTH_LONG).show();
        createCropOverlay();
    }

    private void finishCropSelection() {
        if (!isCropMode || isDrawingCrop) return;
        int left = (int)Math.min(cropStartX, cropEndX);
        int top = (int)Math.min(cropStartY, cropEndY);
        int right = (int)Math.max(cropStartX, cropEndX);
        int bottom = (int)Math.max(cropStartY, cropEndY);
        if (right - left <= 50 || bottom - top <= 50) {
            Toast.makeText(this, "⚠️ Bitte zuerst ein gültiges Rechteck aufziehen.", Toast.LENGTH_LONG).show();
            return;
        }
        cropLeft = left;
        cropTop = top;
        cropRight = right;
        cropBottom = bottom;
        saveCropCoordinates();
        closeCropMode();
    }

    private void closeCropMode() {
        isCropMode = false;
        isDrawingCrop = false;
        removeCropFrame();
        if (cropOverlayView != null) {
            try { windowManager.removeView(cropOverlayView); } catch (Exception ignored) {}
            cropOverlayView = null;
        }
        cropAutoCloseHandler.removeCallbacksAndMessages(null);
        cropAutoCloseRunnable = null;
        if (floatingView != null) floatingView.setVisibility(View.VISIBLE);
        if (panel != null) panel.setVisibility(View.VISIBLE);
        updateStatus("● Crop-Modus beendet");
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
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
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

        View touchLayer = new View(this);
        touchLayer.setBackgroundColor(Color.TRANSPARENT);
        touchLayer.setOnTouchListener((v, event) -> {
            float rawX = Math.max(0, Math.min(screenWidth, event.getRawX()));
            float rawY = Math.max(0, Math.min(screenHeight, event.getRawY()));
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    cropStartX = rawX;
                    cropStartY = rawY;
                    cropEndX = rawX;
                    cropEndY = rawY;
                    isDrawingCrop = true;
                    removeCropFrame();
                    showCropFrame(cropStartX, cropStartY, cropEndX, cropEndY);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    cropEndX = rawX;
                    cropEndY = rawY;
                    if (isDrawingCrop) {
                        showCropFrame(Math.min(cropStartX, cropEndX),
                                Math.min(cropStartY, cropEndY),
                                Math.max(cropStartX, cropEndX),
                                Math.max(cropStartY, cropEndY));
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    cropEndX = rawX;
                    cropEndY = rawY;
                    isDrawingCrop = false;
                    showCropFrame(Math.min(cropStartX, cropEndX),
                            Math.min(cropStartY, cropEndY),
                            Math.max(cropStartX, cropEndX),
                            Math.max(cropStartY, cropEndY));
                    return true;
            }
            return false;
        });
        container.addView(touchLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout cropControls = new LinearLayout(this);
        cropControls.setOrientation(LinearLayout.VERTICAL);
        cropControls.setPadding(dp(10), dp(8), dp(10), dp(8));
        cropControls.setBackground(roundedBg(Color.parseColor("#E61E1E1E"), 12));

        // Während der Auswahl bleibt nur der Fertig-Button eingeblendet.

        Button doneButton = new Button(this);
        doneButton.setText("✅ Fertig");
        doneButton.setAllCaps(false);
        doneButton.setTextColor(Color.WHITE);
        doneButton.setBackground(roundedBg(Color.parseColor("#FF2E7D32"), 8));
        LinearLayout.LayoutParams doneButtonParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        doneButtonParams.setMargins(dp(3), dp(3), dp(3), dp(3));
        cropControls.addView(doneButton, doneButtonParams);
        FrameLayout.LayoutParams controlsParams = new FrameLayout.LayoutParams(
                Math.min(screenWidth - dp(32), dp(300)),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        controlsParams.topMargin = dp(24);
        container.addView(cropControls, controlsParams);
        doneButton.setOnClickListener(v -> finishCropSelection());

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        try {
            windowManager.addView(container, params);
            cropOverlayView = container;
        } catch (Exception e) {
            isCropMode = false;
            cropOverlayView = null;
            if (floatingView != null) floatingView.setVisibility(View.VISIBLE);
            if (panel != null) panel.setVisibility(View.VISIBLE);
            Log.e(TAG, "Crop-Overlay konnte nicht geöffnet werden", e);
        }
    }

    // ============ MENSCHLICHE GESTEN ============
    private Path buildHumanSwipePath(float sx, float sy, float ex, float ey) {
        Path path = new Path();
        path.moveTo(sx, sy);

        float dx = ex - sx;
        float dy = ey - sy;
        float len = (float) Math.sqrt(dx * dx + dy * dy);
        if (len < 1f) len = 1f;

        float px = -dy / len;
        float py = dx / len;
        float curveMagnitude = Math.max(10f, Math.min(45f, len * 0.05f));
        float curve = (random.nextFloat() - 0.5f) * 2f * curveMagnitude;

        float midX = (sx + ex) / 2f + px * curve;
        float midY = (sy + ey) / 2f + py * curve;

        path.quadTo(midX, midY, ex, ey);
        return path;
    }

    private void performSwipe() {
        if (!swipePlaced || swipeStart.y == 0 || swipeEnd.y == 0) {
            Toast.makeText(this, "⚠️ Bitte zuerst den Swipe-Strich positionieren", Toast.LENGTH_SHORT).show();
            return;
        }

        float cx = (swipeStart.x + swipeEnd.x) / 2f;
        float topY = Math.min(swipeStart.y, swipeEnd.y);
        float bottomY = Math.max(swipeStart.y, swipeEnd.y);
        float baseLen = bottomY - topY;
        if (baseLen < 80f) baseLen = Math.max(120f, swipeMarkerHeightPx);

        float sx = cx + (random.nextFloat() - 0.5f) * 54f;
        float sy = topY + (random.nextFloat() - 0.5f) * 36f;
        float lengthFactor = 0.85f + random.nextFloat() * 0.20f;
        float ey = sy + baseLen * lengthFactor + (random.nextFloat() - 0.5f) * 30f;
        float ex = sx + (random.nextFloat() - 0.5f) * 64f;

        sx = Math.max(10, Math.min(screenWidth - 10, sx));
        sy = Math.max(10, Math.min(screenHeight - 10, sy));
        ex = Math.max(10, Math.min(screenWidth - 10, ex));
        ey = Math.max(10, Math.min(screenHeight - 10, ey));

        Path path = buildHumanSwipePath(sx, sy, ex, ey);
        long duration = 300 + random.nextInt(350);

        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, duration))
                .build();

        Log.d(TAG, "Swipe: (" + sx + "," + sy + ") -> (" + ex + "," + ey + "), D=" + duration + "ms");

        dispatchGesture(gesture, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription g) {
                updateStatus("🔄 Swipe ok");
                startCountdownThread(WAIT_AFTER_SWIPE, OverlayService.this::performScreenshotAndOcr);
            }
            @Override public void onCancelled(GestureDescription g) {
                startCountdownThread(WAIT_AFTER_SWIPE, OverlayService.this::performScreenshotAndOcr);
            }
        }, handler);
    }

    private void performRefillClick() {
        if (!refillPlaced) {
            Toast.makeText(this, "⚠️ Bitte zuerst Refill-Position setzen", Toast.LENGTH_SHORT).show();
            return;
        }

        float x = refillButton.x + (random.nextFloat() - 0.5f) * 44f;
        float y = refillButton.y + (random.nextFloat() - 0.5f) * 44f;
        x = Math.max(5, Math.min(screenWidth - 5, x));
        y = Math.max(5, Math.min(screenHeight - 5, y));

        Path p = new Path();
        p.moveTo(x, y);
        p.lineTo(x + 0.6f, y + 0.6f);

        long tapDuration = 65 + random.nextInt(80);

        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, tapDuration))
                .build();

        Log.d(TAG, "Refill-Tap @ (" + x + "," + y + ") D=" + tapDuration + "ms");

        dispatchGesture(gesture, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription g) {
                updateStatus("♻️ Refill geklickt");
                startNextCycleAfterRefill();
            }
            @Override public void onCancelled(GestureDescription g) {
                startNextCycleAfterRefill();
            }
        }, handler);
    }

    // ============ SCREENSHOT & OCR (KORRIGIERT) ============
    private void performScreenshotAndOcr() {
        Log.i(TAG, "OCR-Jetzt gedrückt; serviceConnected=" + isScreenshotReady
                + ", processing=" + isProcessing + ", sdk=" + Build.VERSION.SDK_INT);
        if (isProcessing) {
            updateStatus("⏳ Screenshot/OCR läuft bereits...");
            Toast.makeText(this, "Screenshot/OCR läuft bereits", Toast.LENGTH_SHORT).show();
            return;
        }
        if (isCropMode) {
            updateStatus("⚠️ Crop-Modus zuerst beenden");
            Toast.makeText(this, "⚠️ Crop-Modus aktiv! Beende zuerst", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!isScreenshotReady || getServiceInfo() == null) {
            updateStatus("❌ Accessibility-Dienst nicht verbunden – Dienst aus/an schalten");
            Toast.makeText(this, "Lidl Refill Accessibility-Dienst ist nicht verbunden", Toast.LENGTH_LONG).show();
            Log.e(TAG, "Screenshot abgebrochen: Accessibility Service nicht verbunden");
            return;
        }

        isProcessing = true;
        screenshotTime = System.currentTimeMillis();
        lastScreenshotFile = null;
        updateStatus("📸 OCR-Taste erkannt – Bildschirmaufnahme startet...");
        Toast.makeText(this, "📸 Bildschirmaufnahme startet...", Toast.LENGTH_SHORT).show();

        final boolean wasVisible = floatingView != null && floatingView.getVisibility() == View.VISIBLE;
        if (floatingView != null) floatingView.setVisibility(View.INVISIBLE);

        handler.postDelayed(() -> {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                fallbackTakeScreenshotWithFile(wasVisible);
                return;
            }

            AccessibilityServiceInfo info = getServiceInfo();
            int caps = info != null ? info.getCapabilities() : 0;
            boolean canScreenshot = (caps
                    & AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT) != 0;
            if (!canScreenshot) {
                restoreOverlayAfterCapture(wasVisible);
                isProcessing = false;
                updateStatus("❌ Screenshot-Funktion nicht freigegeben (Capability fehlt)");
                Log.e(TAG, "CAPABILITY_CAN_TAKE_SCREENSHOT fehlt; capabilities=" + caps
                        + ". Prüfe Android-Bedienungshilfe und App-Neuinstallation.");
                Toast.makeText(this, "Screenshot-Funktion fehlt. Lidl Refill in Bedienungshilfen aus- und einschalten.", Toast.LENGTH_LONG).show();
                return;
            }

            final Runnable captureTimeout = () -> {
                if (isProcessing) {
                    restoreOverlayAfterCapture(wasVisible);
                    isProcessing = false;
                    updateStatus("❌ Android-Screenshot antwortet nicht (Zeitüberschreitung)");
                    Log.e(TAG, "takeScreenshot callback timeout after 15 seconds");
                    Toast.makeText(this, "Android-Screenshot hat nicht geantwortet. Bitte Bedienungshilfe neu starten.", Toast.LENGTH_LONG).show();
                }
            };
            handler.postDelayed(captureTimeout, 15000);

            try {
                Log.i(TAG, "Calling AccessibilityService.takeScreenshot, display=" + Display.DEFAULT_DISPLAY
                        + ", capabilities=" + caps);
                takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
                    @Override
                    public void onSuccess(ScreenshotResult result) {
                        handler.removeCallbacks(captureTimeout);
                        Bitmap softwareBitmap = null;
                        HardwareBuffer buffer = result.getHardwareBuffer();
                        try {
                            if (buffer == null) throw new IllegalStateException("HardwareBuffer ist null");
                            Bitmap hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
                            if (hardwareBitmap == null) throw new IllegalStateException("HardwareBitmap ist null");
                            softwareBitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false);
                            hardwareBitmap.recycle();
                            if (softwareBitmap == null) throw new IllegalStateException("Screenshot-Kopie ist null");
                            Log.i(TAG, "Screenshot erfolgreich: " + softwareBitmap.getWidth()
                                    + "x" + softwareBitmap.getHeight());
                        } catch (Exception e) {
                            Log.e(TAG, "Screenshot-Bitmap-Verarbeitung fehlgeschlagen", e);
                        } finally {
                            if (buffer != null) buffer.close();
                            restoreOverlayAfterCapture(wasVisible);
                        }

                        if (softwareBitmap == null) {
                            isProcessing = false;
                            updateStatus("❌ Screenshot-Bild konnte nicht verarbeitet werden");
                            Toast.makeText(OverlayService.this, "Screenshot-Bild konnte nicht verarbeitet werden", Toast.LENGTH_LONG).show();
                            return;
                        }
                        updateStatus("✅ Screenshot aufgenommen – OCR läuft...");
                        handleScreenshotBitmap(softwareBitmap);
                    }

                    @Override
                    public void onFailure(int errorCode) {
                        handler.removeCallbacks(captureTimeout);
                        Log.e(TAG, "takeScreenshot fehlgeschlagen, errorCode=" + errorCode);
                        restoreOverlayAfterCapture(wasVisible);
                        isProcessing = false;
                        updateStatus("❌ Screenshot fehlgeschlagen (Android-Code " + errorCode + ")");
                        Toast.makeText(OverlayService.this, "Screenshot fehlgeschlagen (Code "
                                + errorCode + "). Bedienungshilfe neu starten.", Toast.LENGTH_LONG).show();
                    }
                });
            } catch (Exception e) {
                handler.removeCallbacks(captureTimeout);
                restoreOverlayAfterCapture(wasVisible);
                isProcessing = false;
                Log.e(TAG, "takeScreenshot Aufruf warf Exception", e);
                updateStatus("❌ Screenshot-Aufruf: " + e.getClass().getSimpleName());
                Toast.makeText(this, "Screenshot-Fehler: " + e.getClass().getSimpleName(), Toast.LENGTH_LONG).show();
            }
        }, HIDE_BEFORE_SCREENSHOT_DELAY);
    }

    private void restoreOverlayAfterCapture(boolean wasVisible) {
        if (wasVisible && floatingView != null) {
            floatingView.setVisibility(View.VISIBLE);
        }
    }

    // Speichert den aufgenommenen Bildschirm im privaten App-Bilderordner.
    // Dafür sind weder READ_MEDIA_IMAGES noch MANAGE_EXTERNAL_STORAGE nötig.
    private File saveScreenshotToAppStorage(Bitmap bitmap) {
        File picturesDir = getExternalFilesDir(Environment.DIRECTORY_PICTURES);
        if (picturesDir == null) picturesDir = getFilesDir();
        if (!picturesDir.exists() && !picturesDir.mkdirs()) {
            Log.e(TAG, "Screenshot-Ordner konnte nicht angelegt werden: "
                    + picturesDir.getAbsolutePath());
            return null;
        }

        File output = new File(picturesDir, "LidlRefill_" + screenshotTime + ".png");
        try (FileOutputStream stream = new FileOutputStream(output)) {
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) {
                throw new IllegalStateException("PNG-Komprimierung fehlgeschlagen");
            }
            stream.flush();
            Log.i(TAG, "Screenshot gespeichert: " + output.getAbsolutePath());
            return output;
        } catch (Exception e) {
            Log.e(TAG, "Screenshot speichern fehlgeschlagen", e);
            return null;
        }
    }

    private void fallbackTakeScreenshotWithFile(boolean wasVisible) {
        // Nur für ältere Android-Versionen; auf Android 11+ wird der
        // direkte Accessibility-Screenshot verwendet.
        Log.w(TAG, "Fallback: GLOBAL_ACTION_TAKE_SCREENSHOT");
        updateStatus("📸 Screenshot-Fallback – warte auf Bilddatei...");
        boolean accepted = performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT);
        if (!accepted) {
            restoreOverlayAfterCapture(wasVisible);
            isProcessing = false;
            updateStatus("❌ Android hat den Screenshot-Fallback abgelehnt");
            scheduleRetryAfterError();
            return;
        }
        handler.postDelayed(() -> {
            restoreOverlayAfterCapture(wasVisible);
            findScreenshotInAllFolders(1);
        }, SCREENSHOT_SAVE_DELAY);
    }

    private void handleScreenshotBitmap(Bitmap fullBitmap) {
        if (fullBitmap == null) {
            isProcessing = false;
            updateStatus("❌ Screenshot-Bild ist leer");
            scheduleRetryAfterError();
            return;
        }

        // Screenshot vor OCR sichern, damit die Aufnahme auch nach OCR-Fehlern
        // zur Diagnose erhalten bleibt.
        lastScreenshotFile = saveScreenshotToAppStorage(fullBitmap);
        if (lastScreenshotFile == null) {
            Log.w(TAG, "Screenshot wurde nicht dauerhaft gespeichert; OCR läuft mit Bitmap weiter");
        }

        Bitmap cropped = createPartialScreenshot(fullBitmap);
        fullBitmap.recycle();
        if (cropped == null) {
            deleteScreenshotAfterOcr();
            isProcessing = false;
            updateStatus("❌ OCR-Ausschnitt ungültig – Crop-Bereich prüfen");
            scheduleRetryAfterError();
            return;
        }
        performOcrOnBitmap(cropped);
    }

    // ============ MEDIASTORE-SUCHE ============
    private Bitmap tryLoadScreenshotFromMediaStore() {
        try {
            Uri collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
            String[] projection = {
                    MediaStore.Images.Media._ID,
                    MediaStore.Images.Media.DISPLAY_NAME,
                    MediaStore.Images.Media.DATE_MODIFIED
            };
            // Nicht auf bestimmte Dateinamen vertrauen: Hersteller verwenden
            // z.B. Screenshot_, Bildschirmfoto_ oder lokalisierte Namen.
            long minSec = Math.max(0, (screenshotTime / 1000) - 3);
            String selection = MediaStore.Images.Media.DATE_ADDED + " >= ?";
            String[] selectionArgs = { String.valueOf(minSec) };
            String sortOrder = MediaStore.Images.Media.DATE_ADDED + " DESC";

            try (Cursor cursor = getContentResolver().query(
                    collection, projection, selection, selectionArgs, sortOrder)) {
                if (cursor != null && cursor.moveToFirst()) {
                    long id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID));
                    String name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME));
                    Uri uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
                    Log.d(TAG, "MediaStore Screenshot: " + name + " → " + uri);
                    try (InputStream is = getContentResolver().openInputStream(uri)) {
                        if (is != null) {
                            return BitmapFactory.decodeStream(is);
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "MediaStore Suche Fehler", e);
        }
        return null;
    }

    private void findScreenshotInAllFolders(int attempt) {
        if (!isProcessing) return;
        if (attempt > 20) {
            isProcessing = false;
            updateStatus("❌ Screenshot nicht gefunden");
            scheduleRetryAfterError();
            return;
        }

        Bitmap mediaBitmap = tryLoadScreenshotFromMediaStore();
        if (mediaBitmap != null) {
            handleScreenshotBitmap(mediaBitmap);
            return;
        }

        File latestFile = null;
        long latestTime = 0;
        for (File folder : screenshotFolders) {
            if (folder == null || !folder.exists()) continue;
            File[] files = folder.listFiles((dir, name) -> {
                String lower = name.toLowerCase();
                return lower.endsWith(".png") || lower.endsWith(".jpg")
                        || lower.endsWith(".jpeg") || lower.endsWith(".webp");
            });
            if (files == null) continue;
            for (File file : files) {
                long mod = file.lastModified();
                if (mod >= screenshotTime - 15000 && mod > latestTime) {
                    latestTime = mod;
                    latestFile = file;
                }
            }
        }

        if (latestFile == null) {
            // Polling darf den eigentlichen Overlay-Countdown nicht ersetzen.
            handler.postDelayed(() -> findScreenshotInAllFolders(attempt + 1), 1000);
            return;
        }

        lastScreenshotFile = latestFile;
        Log.d(TAG, "Screenshot Datei gefunden: " + latestFile.getAbsolutePath());
        Bitmap fullBitmap = BitmapFactory.decodeFile(latestFile.getAbsolutePath());
        if (fullBitmap == null) {
            isProcessing = false;
            updateStatus("❌ Screenshot laden fehlgeschlagen");
            scheduleRetryAfterError();
            return;
        }
        handleScreenshotBitmap(fullBitmap);
    }

    private Bitmap createPartialScreenshot(Bitmap fullScreenshot) {
        try {
            if (!cropSet) {
                Log.w(TAG, "Kein OCR-Crop gesetzt; verwende vollständigen Screenshot "
                        + fullScreenshot.getWidth() + "x" + fullScreenshot.getHeight());
                return fullScreenshot.copy(Bitmap.Config.ARGB_8888, false);
            }
            // Gespeicherte Crop-Koordinaten stammen von der Displaygröße.
            // Die Screenshot-Bitmap kann eine abweichende Pixelauflösung haben.
            float scaleX = screenWidth > 0
                    ? (float) fullScreenshot.getWidth() / (float) screenWidth : 1f;
            float scaleY = screenHeight > 0
                    ? (float) fullScreenshot.getHeight() / (float) screenHeight : 1f;
            int left = Math.max(0, Math.min(Math.round(cropLeft * scaleX), fullScreenshot.getWidth() - 10));
            int top = Math.max(0, Math.min(Math.round(cropTop * scaleY), fullScreenshot.getHeight() - 10));
            int right = Math.min(fullScreenshot.getWidth(), Math.max(Math.round(cropRight * scaleX), left + 50));
            int bottom = Math.min(fullScreenshot.getHeight(), Math.max(Math.round(cropBottom * scaleY), top + 50));
            if (right - left < 50 || bottom - top < 50) return null;
            Log.i(TAG, "OCR-Crop: " + left + "," + top + " bis " + right + "," + bottom
                    + " => " + (right - left) + "x" + (bottom - top)
                    + " (Screenshot " + fullScreenshot.getWidth() + "x" + fullScreenshot.getHeight()
                    + ", Display " + screenWidth + "x" + screenHeight + ")");
            return Bitmap.createBitmap(fullScreenshot, left, top, right - left, bottom - top);
        } catch (Exception e) {
            Log.e(TAG, "Crop Fehler", e);
            return null;
        }
    }

    private void deleteScreenshotAfterOcr() {
        File screenshot = lastScreenshotFile;
        lastScreenshotFile = null;
        if (screenshot == null) return;

        try {
            if (screenshot.exists()) {
                boolean deleted = screenshot.delete();
                if (deleted) {
                    Log.i(TAG, "Screenshot nach erfolgreicher OCR gelöscht: "
                            + screenshot.getName());
                } else {
                    Log.w(TAG, "Screenshot konnte nach OCR nicht gelöscht werden: "
                            + screenshot.getAbsolutePath());
                }
            }
        } catch (SecurityException e) {
            Log.e(TAG, "Keine Berechtigung zum Löschen des OCR-Screenshots", e);
        }
    }

    private void performOcrOnBitmap(Bitmap screenshot) {
        if (screenshot == null) {
            isProcessing = false;
            return;
        }

        final Bitmap finalScaledBitmap;
        int w = screenshot.getWidth();
        int h = screenshot.getHeight();
        // Kleine OCR-Ausschnitte hochskalieren, große Bilder aber nicht unnötig
        // verkleinern. So bleiben Ziffern und Einheiten möglichst detailreich.
        if (w > 2400) {
            float ratio = 2400f / w;
            finalScaledBitmap = Bitmap.createScaledBitmap(screenshot, 2400,
                    Math.max(1, (int) (h * ratio)), true);
            if (finalScaledBitmap != screenshot) screenshot.recycle();
        } else if (w < 1600) {
            float ratio = 1600f / w;
            finalScaledBitmap = Bitmap.createScaledBitmap(screenshot, 1600,
                    Math.max(1, (int) (h * ratio)), true);
            if (finalScaledBitmap != screenshot) screenshot.recycle();
        } else {
            finalScaledBitmap = screenshot;
        }
        Log.i(TAG, "OCR-Bildgröße: " + w + "x" + h + " -> "
                + finalScaledBitmap.getWidth() + "x" + finalScaledBitmap.getHeight());

        InputImage image = InputImage.fromBitmap(finalScaledBitmap, 0);
        textRecognizer.process(image)
                .addOnSuccessListener(visionText -> {
                    String resultText = visionText.getText();
                    lastOcrText = resultText;
                    Log.d(TAG, "OCR Rohtext:\n" + resultText);

                    Double volume = parseVolume(resultText);
                    // OCR ist abgeschlossen: die temporäre Aufnahme wird unabhängig
                    // davon entfernt, ob ein GB-Wert erkannt wurde.
                    deleteScreenshotAfterOcr();
                    isProcessing = false;

                    if (volume != null) {
                        lastDetectedVolume = volume;
                        updateConsumptionHistory(volume);
                        updateOcrResult(" " + String.format(Locale.US, "%.2f", volume) + " GB");
                        updateStatus("✅ " + String.format(Locale.US, "%.2f", volume) + " GB");
                        handleVolumeCheck(volume);
                    } else {
                        lastDetectedVolume = 0.0;
                        // Ohne erkannten GB-Wert bleibt die OCR-Anzeige neutral.
                        // Die Backup-Wartezeit wird ausschließlich im Status-Countdown angezeigt.
                        updateOcrResult(" --");
                        Log.w(TAG, "Kein GB/MB-Wert erkannt. OCR-Text: " + resultText
                                + ", isRunning=" + isRunning);
                        // Bei jedem OCR-Fehlschlag erneut den Backup-Countdown starten.
                        // Der Bot bleibt aktiv und versucht es nach Ablauf erneut.
                        Log.w(TAG, "Keine Zahl erkannt; erneuter Backup-Versuch wird geplant.");
                        scheduleRetryAfterError();
                        updateStatus("⚠️ Keine Zahl erkannt – Backup aktiv");
                    }
                    if (!finalScaledBitmap.isRecycled()) finalScaledBitmap.recycle();
                })
                .addOnFailureListener(e -> {
                    deleteScreenshotAfterOcr();
                    isProcessing = false;
                    updateStatus("❌ OCR Fehler");
                    if (!finalScaledBitmap.isRecycled()) finalScaledBitmap.recycle();
                    if (isRunning) scheduleRetryAfterError();
                });
    }

    private void scheduleRetryAfterError() {
        // Wenn Crop/OCR keinen verwertbaren GB-Wert liefert, greift immer
        // derselbe menschliche Backup-Zeitraum wie bei fehlender Verbrauchsrate.
        long wait = getHumanFallbackWaitTime();
        Log.w(TAG, "OCR ohne verwertbaren GB-Wert; Backup-Wartezeit: "
                + (wait / 1000) + " Sekunden");
        // Backup-Countdown bei jedem fehlgeschlagenen Messversuch anzeigen.
        startCountdownThread(wait, () -> {
            if (isRunning) performSwipe();
        }, true);
    }

    private Double parseVolume(String text) {
        if (text == null) return null;
        String normalized = text.replace('\n', ' ').replace('\r', ' ');
        try {
            Matcher gb = Pattern.compile("(\\d+[.,]?\\d*)\\s*GB", Pattern.CASE_INSENSITIVE).matcher(normalized);
            if (gb.find()) {
                double v = Double.parseDouble(gb.group(1).replace(",", "."));
                return (v >= 0 && v <= 50) ? v : null;
            }
            Matcher mb = Pattern.compile("(\\d+[.,]?\\d*)\\s*MB", Pattern.CASE_INSENSITIVE).matcher(normalized);
            if (mb.find()) {
                double v = Double.parseDouble(mb.group(1).replace(",", ".")) / 1024.0;
                return (v >= 0 && v <= 50) ? v : null;
            }
        } catch (NumberFormatException e) {
            Log.w(TAG, "Parse Fehler: " + normalized);
        }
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
        if (volumeHistory.size() < 2 || timeHistory.size() != volumeHistory.size()) {
            updateRate();
            return;
        }

        double totalConsumption = 0.0;
        long totalElapsedMillis = 0L;

        for (int i = 1; i < volumeHistory.size(); i++) {
            long elapsedMillis = timeHistory.get(i) - timeHistory.get(i - 1);
            if (elapsedMillis <= 0L) continue;

            // Nur tatsächliche Abnahmen als Verbrauch zählen.
            // Die verstrichene Zeit jedes gültigen Messintervalls wird
            // aber berücksichtigt, damit OCR-Schwankungen die Rate
            // nicht künstlich erhöhen.
            double decrease = volumeHistory.get(i - 1) - volumeHistory.get(i);
            if (decrease > 0.0) {
                totalConsumption += decrease;
            }
            totalElapsedMillis += elapsedMillis;
        }

        if (totalElapsedMillis > 0L) {
            double elapsedMinutes = totalElapsedMillis / 60000.0;
            double calculatedRate = totalConsumption / elapsedMinutes;
            if (Double.isFinite(calculatedRate) && calculatedRate >= 0.0) {
                averageConsumptionRate = Math.max(calculatedRate, MIN_CONSUMPTION_RATE);
            }
        }

        updateRate();
    }

    private void startNextCycleAfterRefill() {
        cycleCount++;
        chooseNextRefillThreshold();
        updateCycle();
        startCountdownThread(WAIT_AFTER_REFILL_CLICK, OverlayService.this::performSwipe);
    }

    private void chooseNextRefillThreshold() {
        currentRefillThreshold = REFILL_THRESHOLD_MIN
                + random.nextDouble() * (REFILL_THRESHOLD_MAX - REFILL_THRESHOLD_MIN);
        Log.i(TAG, String.format(java.util.Locale.US,
                "Neuer Refill-Schwellenwert: %.3f GB", currentRefillThreshold));
    }

    private long calculateDynamicWaitTime() {
        if (averageConsumptionRate <= 0 || !Double.isFinite(averageConsumptionRate)) {
            return getHumanFallbackWaitTime();
        }

        double availableBuffer = lastDetectedVolume - currentRefillThreshold;
        if (availableBuffer <= 0) return 0L;

        // Für jeden gültigen Messwert denselben zufälligen Anteil
        // der geschätzten Zeit bis zum Refill-Schwellenwert verwenden.
        // Auch unter 1 GB gibt es keine abweichende Wartezeitregel.
        double waitMinutes = availableBuffer / averageConsumptionRate;
        if (!Double.isFinite(waitMinutes) || waitMinutes <= 0) {
            return getHumanFallbackWaitTime();
        }

        // Zufällig zwischen 40 % (inklusive) und 50 % (exklusive).
        double randomFactor = 0.40 + random.nextDouble() * 0.10;
        double randomizedWaitMinutes = waitMinutes * randomFactor;
        return (long) (randomizedWaitMinutes * 60 * 1000);
    }

    private long getHumanFallbackWaitTime() {
        // Obergrenze inklusiv: möglich sind 3:00 bis einschließlich 5:00 Minuten.
        return WAIT_AFTER_REFILL_LONG_MIN
                + (long) (random.nextDouble()
                * (WAIT_AFTER_REFILL_LONG_MAX - WAIT_AFTER_REFILL_LONG_MIN + 1));
    }

    private void handleVolumeCheck(double currentVolume) {
        if (currentVolume <= currentRefillThreshold) {
            updateStatus("♻️ Refill wird geklickt...");
            performRefillClick();
        } else {
            long wait = calculateDynamicWaitTime();
            updateStatus("⏳ Nächster Check");
            startCountdownThread(wait, () -> {
                if (isRunning) performSwipe();
            });
        }
    }

    // ============ COUNTDOWN ============
    private void startCountdownThread(long waitTimeMs, Runnable onFinish) {
        startCountdownThread(waitTimeMs, onFinish, false);
    }

    private void startCountdownThread(long waitTimeMs, Runnable onFinish, boolean isBackup) {
        cancelCountdown();
        backupCountdown = isBackup;
        final int myGeneration = ++countdownGeneration;
        countdownEndTime = System.currentTimeMillis() + waitTimeMs;

        updateCountdownFromRemaining(waitTimeMs);

        countdownRunnable = new Runnable() {
            @Override
            public void run() {
                if (myGeneration != countdownGeneration) return;
                long remaining = countdownEndTime - System.currentTimeMillis();
                if (remaining <= 0) {
                    countdownText = null;
                    backupCountdown = false;
                    renderStatus();
                    countdownRunnable = null;
                    if (onFinish != null) onFinish.run();
                } else {
                    updateCountdownFromRemaining(remaining);
                    handler.postDelayed(this, 1000);
                }
            }
        };
        handler.postDelayed(countdownRunnable, 1000);
    }

    private void updateCountdownFromRemaining(long remainingMs) {
        long totalSecs = Math.max(0, (remainingMs + 999) / 1000);
        long mins = totalSecs / 60;
        long secs = totalSecs % 60;
        countdownText = backupCountdown
                ? String.format(Locale.US, "⚠ Backup: %d:%02d", mins, secs)
                : String.format(Locale.US, "⏳ Wartezeit: %d:%02d", mins, secs);
        renderStatus();
    }

    private void cancelCountdown() {
        countdownGeneration++;
        countdownText = null;
        backupCountdown = false;
        renderStatus();
        if (countdownRunnable != null) {
            handler.removeCallbacks(countdownRunnable);
            countdownRunnable = null;
        }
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

    private GradientDrawable roundedBgStroke(int color, int radiusDp, int strokeColor, int strokeWidthDp) {
        GradientDrawable d = roundedBg(color, radiusDp);
        d.setStroke(dp(strokeWidthDp), strokeColor);
        return d;
    }

    private void createOverlay() {
        if (floatingView != null && floatingView.isAttachedToWindow()) return;

        floatingView = new FrameLayout(this);
        floatingView.setBackgroundColor(Color.TRANSPARENT);

        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(12), dp(10), dp(12), dp(12));
        panel.setClickable(true);
        GradientDrawable panelBg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.parseColor("#F00B1020"), Color.parseColor("#F0060A12")});
        panelBg.setCornerRadius(dp(20));
        panelBg.setStroke(dp(1), Color.parseColor("#CC8B5CF6"));
        panel.setBackground(panelBg);
        panel.setElevation(dp(10));

        TextView header = new TextView(this);
        header.setText("LIDL REFILL  ⋮⋮");
        header.setTextColor(Color.WHITE);
        header.setTextSize(15);
        header.setTypeface(null, Typeface.BOLD);
        header.setGravity(Gravity.CENTER);
        header.setPadding(dp(8), dp(10), dp(8), dp(10));
        header.setBackground(roundedBgStroke(Color.parseColor("#FF111827"), 12, Color.parseColor("#FF8B5CF6"), 1));
        header.setLetterSpacing(0.12f);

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

        tvStatus = makeTextView("● Bereit");
        // Screenshot-Diagnose auf kleinen Displays gut lesbar darstellen.
        tvStatus.setTextSize(16);
        tvStatus.setMaxLines(3);
        tvStatus.setMinHeight(dp(48));
        tvStatus.setPadding(dp(6), dp(6), dp(6), dp(6));
        tvStatus.setTextColor(Color.parseColor("#FF67E8F9"));
        tvStatus.setBackground(roundedBgStroke(Color.parseColor("#FF101827"), 10, Color.parseColor("#FF22D3EE"), 1));
        tvCycle = makeTextView(String.format(Locale.GERMANY, "Zyklus: %d | %.2f GB",
                cycleCount, currentRefillThreshold));
        tvOcrResult = makeTextView("OCR: --");
        tvOcrResult.setTextColor(Color.parseColor("#FF67E8F9"));
        tvRate = makeTextView("Rate: 0.04 GB/Min");
        tvRate.setTextColor(Color.parseColor("#FFC4B5FD"));
        tvCycle.setTextColor(Color.parseColor("#FFA5B4FC"));

        panel.addView(tvStatus);

        // Messwerte in zwei Zeilen: OCR und Rate oben, Zyklus darunter.
        TextView[] metricViews = {tvCycle, tvOcrResult, tvRate};
        for (TextView metric : metricViews) {
            metric.setTextSize(10);
            metric.setMaxLines(1);
            metric.setSingleLine(true);
            metric.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            metric.setPadding(0, dp(3), 0, dp(3));
        }

        LinearLayout metricsRow = new LinearLayout(this);
        metricsRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams metricsRowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        panel.addView(metricsRow, metricsRowParams);

        LinearLayout.LayoutParams ocrParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ocrParams.setMargins(dp(2), dp(2), dp(6), dp(2));
        metricsRow.addView(tvOcrResult, ocrParams);

        LinearLayout.LayoutParams rateParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rateParams.setMargins(0, dp(2), dp(2), dp(2));
        metricsRow.addView(tvRate, rateParams);

        LinearLayout.LayoutParams cycleParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cycleParams.setMargins(dp(2), 0, dp(2), dp(2));
        panel.addView(tvCycle, cycleParams);

        btnStartAuto = makeButton("Bot-Ein");
        btnStartAuto.setTextColor(Color.parseColor("#FF86EFAC"));
        btnStartAuto.setBackground(roundedBgStroke(Color.parseColor("#FF10251D"), 12, Color.parseColor("#FF22C55E"), 1));
        btnStopAuto = makeButton("Bot-Aus");
        btnStopAuto.setTextColor(Color.parseColor("#FFFCA5A5"));
        btnStopAuto.setBackground(roundedBgStroke(Color.parseColor("#FF2A1118"), 12, Color.parseColor("#FFFB7185"), 1));
        btnSwipePlace = makeButton("S");
        btnRefillPlace = makeButton("R");
        btnSwipeTest = makeButton("Swipe+OCR Test");
        btnSwipeTest.setTextSize(10);
        btnSwipeTest.setSingleLine(true);
        btnSwipeTest.setIncludeFontPadding(false);
        btnRefillTest = makeButton("R-Test");
        btnCrop = makeButton("✂️ Crop");
        btnClose = makeButton("✖ Schließen");
        btnClose.setTextColor(Color.parseColor("#FFFDA4AF"));
        btnClose.setBackground(roundedBgStroke(Color.parseColor("#FF24111A"), 12, Color.parseColor("#FFFB7185"), 1));

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.addView(btnStartAuto, weightParams());
        row1.addView(btnStopAuto, weightParams());
        panel.addView(row1);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.addView(btnCrop, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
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

        LinearLayout.LayoutParams closeParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        closeParams.setMargins(dp(3), dp(3), dp(3), dp(3));
        panel.addView(btnClose, closeParams);

        floatingView.addView(panel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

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
            cancelCountdown();
            handler.removeCallbacksAndMessages(null);
            updateStatus("⏹ Bot gestoppt");
        });
        btnSwipePlace.setOnClickListener(v -> showPlacementUi(PlacementMode.SWIPE));
        btnRefillPlace.setOnClickListener(v -> showPlacementUi(PlacementMode.REFILL));
        btnSwipeTest.setOnClickListener(v -> performSwipe());
        btnRefillTest.setOnClickListener(v -> performRefillClick());
        btnCrop.setOnClickListener(v -> startCropMode());
        btnClose.setOnClickListener(v -> stopAutoAndClose());

        // Compact overlay: use about one third of the display width and center it.
        int overlayWidth = Math.max(dp(240), screenWidth / 3);
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                overlayWidth,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        params.x = 0;
        params.y = dp(80);
        // Keep the overlay fully opaque to avoid vendor-specific touch rejection
        // caused by partially transparent application windows.
        params.alpha = 1.0f;

        try {
            windowManager.addView(floatingView, params);
        } catch (Exception e) {
            Log.e(TAG, "Overlay addView fehlgeschlagen", e);
            floatingView = null;
        }
    }

    // ============ PLACEMENT MODE ============
    private void showPlacementUi(PlacementMode mode) {
        if (placementMode != PlacementMode.NONE) {
            finishPlacement(false);
        }
        placementMode = mode;
        cancelCountdown();

        if (panel != null) panel.setVisibility(View.GONE);

        placementBar = new LinearLayout(this);
        placementBar.setOrientation(LinearLayout.VERTICAL);
        placementBar.setPadding(dp(10), dp(8), dp(10), dp(10));
        placementBar.setBackground(roundedBg(Color.parseColor("#E61E1E1E"), 12));

        // Während der Positionierung bleibt nur der Fertig-Button eingeblendet.

        Button btnDone = new Button(this);
        btnDone.setText("✅ Fertig");
        btnDone.setAllCaps(false);
        btnDone.setTextColor(Color.WHITE);
        btnDone.setBackground(roundedBg(Color.parseColor("#FF2E7D32"), 8));
        btnDone.setOnClickListener(v -> finishPlacement(true));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.setMargins(0, dp(6), 0, 0);
        placementBar.addView(btnDone, blp);

        floatingView.removeAllViews();
        floatingView.addView(placementBar);

        if (mode == PlacementMode.SWIPE) {
            int centerX;
            int centerY;
            if (swipePlaced) {
                centerX = (swipeStart.x + swipeEnd.x) / 2;
                centerY = (swipeStart.y + swipeEnd.y) / 2;
                int len = Math.abs(swipeEnd.y - swipeStart.y);
                if (len > dp(120)) swipeMarkerHeightPx = Math.min(dp(360), len);
            } else {
                centerX = screenWidth / 2;
                centerY = screenHeight / 2;
            }
            swipeMarker = createVerticalSwipeMarker();
            addMarkerToWindow(
                    swipeMarker,
                    centerX - swipeMarkerWidthPx / 2,
                    centerY - swipeMarkerHeightPx / 2,
                    swipeMarkerWidthPx,
                    swipeMarkerHeightPx
            );
        } else {
            if (!refillPlaced) {
                refillButton.x = screenWidth / 2;
                refillButton.y = screenHeight / 2;
            }
            refillMarker = createRefillMarker();
            int mw = dp(56);
            int mh = dp(56);
            addMarkerToWindow(refillMarker, refillButton.x - mw / 2, refillButton.y - mh / 2, mw, mh);
        }
    }

    private View createVerticalSwipeMarker() {
        FrameLayout marker = new FrameLayout(this);
        marker.setBackground(roundedBgStroke(Color.parseColor("#CC143322"), 16, Color.parseColor("#00E676"), 2));

        View line = new View(this);
        line.setBackgroundColor(Color.parseColor("#00E676"));
        FrameLayout.LayoutParams lineLp = new FrameLayout.LayoutParams(dp(4), ViewGroup.LayoutParams.MATCH_PARENT);
        lineLp.gravity = Gravity.CENTER_HORIZONTAL;
        lineLp.topMargin = dp(14);
        lineLp.bottomMargin = dp(14);
        marker.addView(line, lineLp);

        TextView topArrow = new TextView(this);
        topArrow.setText("▼");
        topArrow.setTextColor(Color.parseColor("#00E676"));
        topArrow.setTextSize(16);
        topArrow.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(24));
        topLp.gravity = Gravity.TOP;
        marker.addView(topArrow, topLp);

        TextView bottomArrow = new TextView(this);
        bottomArrow.setText("▼");
        bottomArrow.setTextColor(Color.parseColor("#00E676"));
        bottomArrow.setTextSize(16);
        bottomArrow.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams botLp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(24));
        botLp.gravity = Gravity.BOTTOM;
        marker.addView(bottomArrow, botLp);

        TextView label = new TextView(this);
        label.setText("SWIPE");
        label.setTextColor(Color.WHITE);
        label.setTextSize(11);
        label.setTypeface(null, Typeface.BOLD);
        label.setGravity(Gravity.CENTER);
        label.setBackground(roundedBg(Color.parseColor("#CC000000"), 8));
        label.setPadding(dp(4), dp(2), dp(4), dp(2));
        FrameLayout.LayoutParams lblLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lblLp.gravity = Gravity.CENTER;
        marker.addView(label, lblLp);

        attachDragListener(marker);
        return marker;
    }

    private View createRefillMarker() {
        TextView marker = new TextView(this);
        marker.setText("R");
        marker.setTextColor(Color.BLACK);
        marker.setTextSize(14);
        marker.setTypeface(null, Typeface.BOLD);
        marker.setGravity(Gravity.CENTER);
        marker.setBackground(roundedBgStroke(Color.parseColor("#CC00E676"), 28, Color.WHITE, 2));
        attachDragListener(marker);
        return marker;
    }

    private void attachDragListener(View marker) {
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
                }
                return false;
            }
        });
    }

    private void finishPlacement(boolean save) {
        if (save) {
            if (placementMode == PlacementMode.SWIPE && swipeMarker != null) {
                WindowManager.LayoutParams lp = (WindowManager.LayoutParams) swipeMarker.getLayoutParams();
                int centerX = lp.x + swipeMarkerWidthPx / 2;
                int centerY = lp.y + swipeMarkerHeightPx / 2;
                centerX = Math.max(20, Math.min(screenWidth - 20, centerX));
                centerY = Math.max(swipeMarkerHeightPx / 2, Math.min(screenHeight - swipeMarkerHeightPx / 2, centerY));

                int half = swipeMarkerHeightPx / 2;
                swipeStart.set(centerX, centerY - half);
                swipeEnd.set(centerX, centerY + half);
                swipePlaced = true;

                prefs.edit()
                        .putInt(PREF_SWIPE_CENTER_X, centerX)
                        .putInt(PREF_SWIPE_CENTER_Y, centerY)
                        .putInt(PREF_SWIPE_LENGTH, swipeMarkerHeightPx)
                        .putBoolean(PREF_SWIPE_PLACED, true)
                        .apply();
                Toast.makeText(this, "✅ Swipe-Strich gespeichert", Toast.LENGTH_SHORT).show();
            } else if (placementMode == PlacementMode.REFILL && refillMarker != null) {
                WindowManager.LayoutParams lp = (WindowManager.LayoutParams) refillMarker.getLayoutParams();
                int mw = lp.width;
                int mh = lp.height;
                refillButton.x = lp.x + mw / 2;
                refillButton.y = lp.y + mh / 2;
                refillPlaced = true;

                prefs.edit()
                        .putInt(PREF_REFILL_X, refillButton.x)
                        .putInt(PREF_REFILL_Y, refillButton.y)
                        .putBoolean(PREF_REFILL_PLACED, true)
                        .apply();
                Toast.makeText(this, "✅ Refill-Position gespeichert", Toast.LENGTH_SHORT).show();
            }
        }

        removePlacementViews();

        if (floatingView != null && panel != null) {
            floatingView.removeAllViews();
            floatingView.addView(panel);
            panel.setVisibility(View.VISIBLE);
        }
        placementMode = PlacementMode.NONE;
    }

    private void removePlacementViews() {
        if (swipeMarker != null && swipeMarker.isAttachedToWindow()) {
            try { windowManager.removeView(swipeMarker); } catch (Exception ignored) {}
        }
        if (refillMarker != null && refillMarker.isAttachedToWindow()) {
            try { windowManager.removeView(refillMarker); } catch (Exception ignored) {}
        }
        swipeMarker = null;
        refillMarker = null;
    }

    private void addMarkerToWindow(View marker, int x, int y, int width, int height) {
        if (marker == null) return;
        if (marker.isAttachedToWindow()) {
            try { windowManager.removeView(marker); } catch (Exception ignored) {}
        }
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                width, height,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = x;
        lp.y = y;
        try { windowManager.addView(marker, lp); } catch (Exception e) { Log.e(TAG, "Marker addView Fehler", e); }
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
        b.setTextSize(12);
        b.setTextColor(Color.parseColor("#FFBAE6FD"));
        b.setAllCaps(false);
        b.setGravity(Gravity.CENTER);
        b.setMinHeight(dp(50));
        b.setMinimumHeight(dp(50));
        b.setPadding(dp(8), dp(8), dp(8), dp(8));
        b.setIncludeFontPadding(true);
        b.setClickable(true);
        b.setFocusable(true);
        b.setFilterTouchesWhenObscured(false);
        b.setBackground(roundedBgStroke(Color.parseColor("#FF111827"), 12, Color.parseColor("#FF38BDF8"), 1));
        b.setElevation(dp(2));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(3), dp(3), dp(3), dp(3));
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
        cancelCountdown();
        handler.removeCallbacksAndMessages(null);
        finishPlacement(false);
        closeCropMode();
        if (floatingView != null) {
            try { windowManager.removeView(floatingView); } catch (Exception ignored) {}
            floatingView = null;
        }
        // AccessibilityService wird vom Android-System verwaltet. disableSelf()
        // deaktiviert ihn dauerhaft, damit Android ihn nicht erneut bindet
        // und das Overlay nicht im Hintergrund wieder erscheint.
        disableSelf();
        stopSelf();
    }

    // ============ UI-UPDATES ============
    private void updateStatus(String text) {
        statusMessage = text;
        renderStatus();
    }

    private void renderStatus() {
        if (tvStatus == null) return;
        // Ein aktiver Countdown hat immer Vorrang vor Statusmeldungen.
        String visibleStatus = countdownText != null ? countdownText : statusMessage;
        tvStatus.setText(visibleStatus);
    }

    private void updateCycle() {
        if (tvCycle != null) {
            tvCycle.setText(String.format(Locale.GERMANY, "Zyklus: %d | %.2f GB",
                    cycleCount, currentRefillThreshold));
        }
    }

    private void updateOcrResult(String text) {
        if (tvOcrResult != null) tvOcrResult.setText("OCR:" + text);
    }

    private void updateRate() {
        if (tvRate != null) tvRate.setText(String.format(Locale.US, "Rate: %.2f GB/Min", averageConsumptionRate));
    }

    // ============ POSITIONEN LADEN ============
    private void loadPositions() {
        swipePlaced = prefs.getBoolean(PREF_SWIPE_PLACED, false);
        refillPlaced = prefs.getBoolean(PREF_REFILL_PLACED, false);

        int cx = prefs.getInt(PREF_SWIPE_CENTER_X, screenWidth / 2);
        int cy = prefs.getInt(PREF_SWIPE_CENTER_Y, screenHeight / 2);
        int len = prefs.getInt(PREF_SWIPE_LENGTH, swipeMarkerHeightPx);
        if (len > dp(80)) swipeMarkerHeightPx = Math.min(dp(360), len);

        swipeStart.set(cx, cy - swipeMarkerHeightPx / 2);
        swipeEnd.set(cx, cy + swipeMarkerHeightPx / 2);

        refillButton.x = prefs.getInt(PREF_REFILL_X, screenWidth / 2);
        refillButton.y = prefs.getInt(PREF_REFILL_Y, screenHeight / 2);
    }
}
