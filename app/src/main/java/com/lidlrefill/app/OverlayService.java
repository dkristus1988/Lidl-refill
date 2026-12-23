package com.lidlrefill.app;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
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
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import com.google.android.gms.tasks.OnFailureListener;
import com.google.android.gms.tasks.OnSuccessListener;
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
    private TextView tvStatus, tvCountdown, tvCycle, tvOcrResult, tvRate;
    private Spinner spinnerConsumption;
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

    // ============ VERBRAUCHS-HISTORIE ============
    private ArrayList<Double> volumeHistory = new ArrayList<>();
    private ArrayList<Long> timeHistory = new ArrayList<>();
    private static final int MAX_HISTORY = 10;
    private double averageConsumptionRate = 0.04; // Startwert (GB/Min)

    // ============ REFILL STATE ============
    private enum RefillState { IDLE, AFTER_REFILL_WAIT, AFTER_SWIPE_WAIT, CHECK_VOLUME, WAITING, REFILL }
    private RefillState refillState = RefillState.IDLE;
    private boolean justRefilled = false;
    private long lastRefillTime = 0;
    private int refillCycleCount = 0;

    // ============ SCREEN ============
    private int screenWidth, screenHeight;

    // ============ STATE ============
    private boolean isScreenshotReady = false;
    private boolean isProcessing = false;
    private boolean isRunning = false;
    private boolean isAutoRefillMode = false;
    private boolean isAutoRefillSelected = false;
    private boolean isWaiting = false;
    private boolean isCropMode = false;
    private boolean cropSet = false;
    private int cycleCount = 0;
    private int totalSwipes = 0;
    private File lastScreenshotFile = null;
    private String lastOcrText = "";
    private long screenshotTime = 0;
    private double lastDetectedVolume = 0.0;
    private long countdownStartTime = 0;
    private long currentWaitTime = 0;
    private boolean countdownActive = false;

    // ============ CROP ============
    private int cropLeft = 0, cropTop = 0, cropRight = 0, cropBottom = 0;
    private View cropOverlayView = null;
    private float cropStartX = 0, cropStartY = 0;
    private float cropEndX = 0, cropEndY = 0;
    private boolean isDrawingCrop = false;
    private boolean cropButtonClicked = false;
    private Handler cropAutoCloseHandler = new Handler(Looper.getMainLooper());
    private Runnable cropAutoCloseRunnable = null;

    // ============ CROP RAHMEN (SEPARATES VIEW) ============
    private View cropFrameView = null;
    private boolean cropFrameVisible = false;

    // ============ POSITIONEN ============
    private Point swipeStart = new Point(0, 0);
    private Point swipeEnd = new Point(0, 0);
    private Point refillButton = new Point(500, 500);
    private boolean swipePlaced = false;
    private boolean refillPlaced = false;

    // ============ VISUAL HELPERS ============
    private View swipeVisual, refillVisual;
    private View activeVisual = null;
    private float lastX, lastY, dragOffsetX, dragOffsetY;

    // ============ OVERLAY DRAGGING ============
    private boolean isOverlayDragging = false;
    private float overlayDragX = 0, overlayDragY = 0;

    // ============ HANDLER & RANDOM ============
    private Handler handler = new Handler(Looper.getMainLooper());
    private Random random = new Random();

    // ============ OCR ============
    private TextRecognizer textRecognizer;
    private String ocrResult = " OCR: --";

    // ============ SCREENSHOT FOLDERS ============
    private File[] screenshotFolders = null;
    private String foundFolderPath = "";

    // ============ MODES ============
    private enum Mode { NONE, SWIPE_PLACE, REFILL_PLACE }
    private Mode currentMode = Mode.NONE;

    // ============ ZEITEN (ANGEPASST) ============
    private static final long WAIT_AFTER_SWIPE_MIN = 8000;
    private static final long WAIT_AFTER_SWIPE_MAX = 14000;

    // NACH REFILL: 20-35 Sekunden warten (menschlich, mindestens 20 Sekunden)
    private static final long WAIT_AFTER_REFILL_MIN = 20 * 1000; // 20 Sekunden
    private static final long WAIT_AFTER_REFILL_MAX = 35 * 1000; // 35 Sekunden

    // NACH REFILL (LANGE WARTE): jetzt 3-5 Minuten (statt 15-20 Minuten)
    private static final long WAIT_AFTER_REFILL_LONG_MIN = 3 * 60 * 1000; // 3 Minuten
    private static final long WAIT_AFTER_REFILL_LONG_MAX = 5 * 60 * 1000; // 5 Minuten

    // ZWISCHEN SWIPE UND OCR: 10-15 Sekunden warten
    private static final long WAIT_BETWEEN_SWIPE_AND_OCR_MIN = 10 * 1000; // 10 Sekunden
    private static final long WAIT_BETWEEN_SWIPE_AND_OCR_MAX = 15 * 1000; // 15 Sekunden

    // NACH SCREENSHOT: 5-10 Sekunden warten (auf Screenshot-Datei)
    private static final long WAIT_AFTER_SCREENSHOT_MIN = 5 * 1000; // 5 Sekunden
    private static final long WAIT_AFTER_SCREENSHOT_MAX = 10 * 1000; // 10 Sekunden

    // Max Wartezeit bei niedrigem Volumen
    private static final long MAX_WAIT_LOW_VOLUME = 30 * 60 * 1000; // 30 Minuten

    // ============ REFILL-SCHWELLWERT: 0,30 GB ============
    private static final double REFILL_THRESHOLD = 0.30;

    // ============ MINDEST-VERBRAUCHSRATE (Streaming) ============
    private static final double MIN_CONSUMPTION_RATE = 0.04; // 0,04 GB/Min (Streaming)

    // ============ CONSUMPTION OPTIONS ============
    private static final String[] CONSUMPTION_LABELS = {
            " Surfen (18-22 Min)",
            " FullHD (11-14 Min)",
            " 4K (6-9 Min)",
            "♻️ AUTOREFILL (0,30 GB)"
    };
    private int currentModeIndex = 0;

    // ============ PHASES ============
    private enum Phase { IDLE, SWIPE, WAIT_AFTER_SWIPE, OCR, WAIT_AFTER_OCR, REFILL, WAIT_AFTER_REFILL }
    private Phase currentPhase = Phase.IDLE;

    @Override
    public void onCreate() {
        super.onCreate();
        Log.d(TAG, "onCreate - Service wird initialisiert");

        prefs = PreferenceManager.getDefaultSharedPreferences(this);

        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        Display display = wm.getDefaultDisplay();
        Point size = new Point();
        display.getSize(size);
        screenWidth = size.x;
        screenHeight = size.y;

        loadCropCoordinates();
        loadPositions();

        int savedIndex = prefs.getInt("consumption_index", 3);
        currentModeIndex = savedIndex;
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
        for (File folder : screenshotFolders) {
            if (folder != null && folder.exists()) {
                foundFolderPath = folder.getAbsolutePath();
                Log.d(TAG, " Screenshot-Ordner gefunden: " + foundFolderPath);
                break;
            }
        }

        createOverlay();
        createVisualHelpers();

        updateStatus("● Bereit");
        updateCountdown("⏱ Warte: --:--");
        updateCycle();
        updateOcrResult(" OCR: --");
        updateRate();
    }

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

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {}

    @Override
    public void onInterrupt() {}

    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
        Log.d(TAG, "onServiceConnected - Accessibility verbunden");

        AccessibilityServiceInfo info = new AccessibilityServiceInfo();
        info.flags = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                | AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE;
        info.eventTypes = AccessibilityEvent.TYPES_ALL_MASK;
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC;
        info.packageNames = null;
        setServiceInfo(info);

        isScreenshotReady = true;
        updateStatus("✅ Screenshot bereit");
        Toast.makeText(this, "✅ Native Screenshot aktiv!", Toast.LENGTH_SHORT).show();
    }

    // ============ CROP-MODUS ============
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
        cropButtonClicked = false;
        cropFrameVisible = false;
        updateStatus("✂️ Ziehe Bereich für OCR (3s Auto-Close)");
        Toast.makeText(this, "✂️ Ziehe Bereich auf dem Display", Toast.LENGTH_LONG).show();
        createCropOverlay();
    }

    private void closeCropMode() {
        isCropMode = false;
        cropButtonClicked = false;
        removeCropFrame();
        if (cropOverlayView != null) {
            try {
                windowManager.removeView(cropOverlayView);
            } catch (Exception e) {}
            cropOverlayView = null;
        }
        cropAutoCloseHandler.removeCallbacks(cropAutoCloseRunnable);
        cropAutoCloseRunnable = null;
        updateStatus("● Crop-Modus beendet");
        Toast.makeText(this, "✂️ Crop-Modus beendet", Toast.LENGTH_SHORT).show();
    }

    private void scheduleAutoClose() {
        cropAutoCloseHandler.removeCallbacks(cropAutoCloseRunnable);
        cropAutoCloseRunnable = () -> {
            if (isCropMode && !isDrawingCrop) {
                Log.d(TAG, "⏰ Auto-Close: Crop-Modus wird geschlossen");
                closeCropMode();
            }
        };
        cropAutoCloseHandler.postDelayed(cropAutoCloseRunnable, 3000);
    }

    // ===== SEPARATER FRAME VIEW =====
    private void showCropFrame(float left, float top, float right, float bottom) {
        if (cropFrameView != null && cropFrameVisible) {
            WindowManager.LayoutParams params = (WindowManager.LayoutParams) cropFrameView.getLayoutParams();
            params.x = (int)left;
            params.y = (int)top;
            params.width = Math.max(10, (int)(right - left));
            params.height = Math.max(10, (int)(bottom - top));
            try {
                windowManager.updateViewLayout(cropFrameView, params);
            } catch (Exception e) {
                Log.e(TAG, "Frame aktualisieren fehlgeschlagen", e);
            }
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
                paint.setColor(Color.BLACK);
                paint.setStrokeWidth(4);
                paint.setStyle(Paint.Style.STROKE);
                paint.setAntiAlias(true);
                canvas.drawRect(0, 0, getWidth(), getHeight(), paint);
            }
        };

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                width, height,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE,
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
            Log.e(TAG, "Frame hinzufügen fehlgeschlagen", e);
            cropFrameView = null;
            cropFrameVisible = false;
        }
    }

    private void removeCropFrame() {
        if (cropFrameView != null) {
            try {
                windowManager.removeView(cropFrameView);
            } catch (Exception e) {
                Log.e(TAG, "Frame entfernen fehlgeschlagen", e);
            }
            cropFrameView = null;
        }
        cropFrameVisible = false;
    }

    private void createCropOverlay() {
        if (cropOverlayView != null) {
            try {
                windowManager.removeView(cropOverlayView);
            } catch (Exception e) {}
            cropOverlayView = null;
        }
        FrameLayout container = new FrameLayout(this);
        container.setBackgroundColor(Color.TRANSPARENT);

        cropOverlayView = new View(this) {
            @Override
            protected void onDraw(Canvas canvas) {
                super.onDraw(canvas);
            }
        };

        cropOverlayView.setOnTouchListener((v, event) -> {
            if (cropButtonClicked) {
                return false;
            }
            float rawX = event.getRawX();
            float rawY = event.getRawY();
            rawX = Math.max(0, Math.min(screenWidth, rawX));
            rawY = Math.max(0, Math.min(screenHeight, rawY));

            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    cropStartX = rawX;
                    cropStartY = rawY;
                    cropEndX = rawX;
                    cropEndY = rawY;
                    isDrawingCrop = true;
                    showCropFrame(cropStartX, cropStartY, cropEndX, cropEndY);
                    cropAutoCloseHandler.removeCallbacks(cropAutoCloseRunnable);
                    Log.d(TAG, "✂️ Crop START: " + cropStartX + ", " + cropStartY);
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
                    Log.d(TAG, "✂️ Crop ENDE: " + left + "," + top + " - " + right + "," + bottom);

                    if (right - left > 50 && bottom - top > 50) {
                        cropLeft = left;
                        cropTop = top;
                        cropRight = right;
                        cropBottom = bottom;
                        saveCropCoordinates();
                        Toast.makeText(OverlayService.this, "✅ Crop Bereich gespeichert!", Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(OverlayService.this, "⚠️ Bereich zu klein!", Toast.LENGTH_SHORT).show();
                    }

                    handler.postDelayed(() -> {
                        removeCropFrame();
                        if (isCropMode) {
                            updateStatus("✂️ Crop-Modus aktiv - 3s Auto-Close");
                        }
                    }, 500);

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
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
                PixelFormat.TRANSLUCENT
        );
        params.gravity = Gravity.TOP | Gravity.START;
        params.x = 0;
        params.y = 0;

        try {
            windowManager.addView(container, params);
            cropOverlayView = container;
        } catch (Exception e) {
            Log.e(TAG, "Fehler beim Crop-Overlay: " + e.getMessage());
            Toast.makeText(this, "❌ Crop-Overlay konnte nicht erstellt werden!", Toast.LENGTH_LONG).show();
            isCropMode = false;
            cropOverlayView = null;
        }
    }

    // ============ SCREENSHOT & OCR ============
    private void performScreenshotAndOcr() {
        if (isProcessing) {
            Toast.makeText(this, "⏳ Bitte warten, OCR läuft noch...", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!isScreenshotReady) {
            Toast.makeText(this, "⚠️ Screenshot noch nicht bereit", Toast.LENGTH_SHORT).show();
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            Toast.makeText(this, "❌ Benötigt Android 9+ für Screenshot", Toast.LENGTH_LONG).show();
            updateStatus("❌ Android 9+ benötigt");
            return;
        }
        if (isCropMode) {
            Toast.makeText(this, "⚠️ Crop-Modus aktiv! Beende zuerst", Toast.LENGTH_SHORT).show();
            return;
        }

        isProcessing = true;
        screenshotTime = System.currentTimeMillis();

        // STEP 1: Screenshot auslösen
        updateStatus(" Schritt 1/5: Screenshot wird ausgelöst...");
        updateOcrResult(" Screenshot...");
        Log.d(TAG, " Schritt 1/5: Screenshot wird ausgelöst");
        Toast.makeText(this, " Screenshot wird ausgelöst", Toast.LENGTH_SHORT).show();
        performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT);
        Log.d(TAG, "✅ Native Screenshot wurde ausgelöst");

        // STEP 2: Warten auf Screenshot
        long waitTime = WAIT_AFTER_SCREENSHOT_MIN
                + (long)(random.nextDouble() * (WAIT_AFTER_SCREENSHOT_MAX - WAIT_AFTER_SCREENSHOT_MIN));
        updateStatus(" Schritt 2/5: Warte auf Screenshot (" + (waitTime/1000) + "s)...");
        Log.d(TAG, "⏳ Schritt 2/5: Warte " + (waitTime/1000) + "s auf Screenshot");
        startCountdownThread(waitTime, () -> {
            Log.d(TAG, " Schritt 2/5: Warte vorbei, suche Screenshot...");
            updateStatus(" Schritt 3/5: Suche Screenshot...");
            findScreenshotInAllFolders(1);
        });
    }

    private void findScreenshotInAllFolders(int attempt) {
        if (!isProcessing) {
            Log.d(TAG, "⚠️ Screenshot-Suche abgebrochen (isProcessing=false)");
            return;
        }
        if (attempt > 20) {
            updateStatus("❌ Screenshot nicht gefunden (25s)");
            updateOcrResult("❌ Zeitüberschreitung");
            Toast.makeText(this, "❌ Screenshot nicht gefunden nach 25 Sekunden!", Toast.LENGTH_LONG).show();
            isProcessing = false;
            return;
        }

        Log.d(TAG, " Suche Screenshot (Versuch " + attempt + "/20)");
        updateStatus(" Schritt 3/5: Suche Screenshot (" + attempt + "/20)...");

        // Neueste Screenshot-Datei finden
        File latestFile = null;
        long latestTime = 0;
        for (File folder : screenshotFolders) {
            if (folder == null || !folder.exists()) continue;
            File[] files = folder.listFiles((dir, name) ->
                    name.toLowerCase().endsWith(".png") || name.toLowerCase().endsWith(".jpg"));
            if (files == null || files.length == 0) continue;
            for (File file : files) {
                if (file.lastModified() > latestTime) {
                    latestTime = file.lastModified();
                    latestFile = file;
                }
            }
        }

        if (latestFile == null) {
            // Nach 1 Sekunde erneut versuchen
            startCountdownThread(1000, () -> {
                if (isProcessing) {
                    findScreenshotInAllFolders(attempt + 1);
                }
            });
            return;
        }

        lastScreenshotFile = latestFile;
        long waitTime = (System.currentTimeMillis() - screenshotTime) / 1000;
        Log.d(TAG, " Screenshot gefunden nach " + waitTime + "s: " + latestFile.getAbsolutePath());
        updateStatus(" Schritt 3/5: Screenshot gefunden (" + waitTime + "s) ✅");
        Toast.makeText(this, " Screenshot gefunden nach " + waitTime + "s", Toast.LENGTH_SHORT).show();

        // STEP 4: Screenshot laden und Crop-Bereich ausschneiden
        updateStatus(" Schritt 4/5: Lade Screenshot & Crop-Bereich...");
        Log.d(TAG, " Schritt 4/5: Lade Screenshot & Crop-Bereich");
        Bitmap fullBitmap = BitmapFactory.decodeFile(latestFile.getAbsolutePath());
        if (fullBitmap == null) {
            updateStatus("❌ Screenshot laden fehlgeschlagen");
            updateOcrResult("❌ Laden fehlgeschlagen");
            Toast.makeText(this, "❌ Screenshot konnte nicht geladen werden!", Toast.LENGTH_LONG).show();
            isProcessing = false;
            return;
        }

        Bitmap croppedBitmap = createPartialScreenshot(fullBitmap);
        fullBitmap.recycle();

        if (croppedBitmap == null) {
            updateStatus("❌ Teilscreenshot fehlgeschlagen");
            updateOcrResult("❌ Cropping fehlgeschlagen");
            Toast.makeText(this, "❌ Teilscreenshot fehlgeschlagen!", Toast.LENGTH_LONG).show();
            isProcessing = false;
            return;
        }

        // STEP 5: OCR ausführen
        updateStatus(" Schritt 5/5: OCR wird ausgeführt...");
        Log.d(TAG, " Schritt 5/5: OCR wird ausgeführt");
        Toast.makeText(this, " OCR wird ausgeführt...", Toast.LENGTH_SHORT).show();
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

            if (right - left < 50 || bottom - top < 50) {
                Log.e(TAG, "❌ Teilscreenshot zu klein");
                return null;
            }
            Log.d(TAG, "✂️ Crop-Bereich: " + left + "," + top + " - " + right + "," + bottom);
            return Bitmap.createBitmap(fullScreenshot, left, top, right - left, bottom - top);
        } catch (Exception e) {
            Log.e(TAG, "❌ Teilscreenshot Fehler: " + e.getMessage());
            return null;
        }
    }

    private void performOcrOnBitmap(Bitmap screenshot) {
        if (screenshot == null) {
            updateStatus("❌ Bitmap ist null");
            updateOcrResult("❌ Bitmap null");
            isProcessing = false;
            return;
        }
        if (!isProcessing) {
            Log.d(TAG, "⚠️ OCR abgebrochen (isProcessing=false)");
            return;
        }

        updateStatus(" Schritt 5/5: OCR wird verarbeitet...");
        updateOcrResult(" OCR...");

        Bitmap scaledBitmap = Bitmap.createScaledBitmap(
                screenshot, screenshot.getWidth() * 2, screenshot.getHeight() * 2, true);
        InputImage image = InputImage.fromBitmap(scaledBitmap, 0);

        textRecognizer.process(image)
                .addOnSuccessListener(visionText -> {
                    String resultText = visionText.getText();
                    lastOcrText = resultText;
                    Log.d(TAG, " OCR Rohergebnis:\n" + resultText);

                    String volume = extractVolumeImproved(resultText);
                    isProcessing = false;

                    // Screenshot-Datei löschen
                    if (lastScreenshotFile != null && lastScreenshotFile.exists()) {
                        lastScreenshotFile.delete();
                        lastScreenshotFile = null;
                    }

                    if (volume != null) {
                        double currentVolume = Double.parseDouble(volume.replace(",", "."));
                        lastDetectedVolume = currentVolume;
                        updateConsumptionHistory(currentVolume);
                        ocrResult = " " + volume + " GB";
                        updateOcrResult(ocrResult);
                        updateStatus("✅ OCR: " + volume + " GB");
                        Toast.makeText(OverlayService.this, "✅ OCR: " + volume + " GB", Toast.LENGTH_LONG).show();

                        // Wenn Auto-Modus läuft, Volume-Check ausführen
                        if (isAutoRefillSelected || isAutoRefillMode) {
                            handleVolumeCheck(currentVolume);
                        }
                    } else {
                        lastDetectedVolume = 0.0;
                        ocrResult = " Kein GB-Wert";
                        updateOcrResult(ocrResult);
                        updateStatus("⚠️ Kein GB-Wert gefunden");
                        Toast.makeText(OverlayService.this, "⚠️ Kein GB-Wert gefunden", Toast.LENGTH_LONG).show();

                        if (isAutoRefillSelected || isAutoRefillMode) {
                            Toast.makeText(OverlayService.this, "♻️ Kein Wert erkannt → Refill", Toast.LENGTH_SHORT).show();
                            startCountdownThread(1000, () -> {
                                if (isRunning) {
                                    performRefill();
                                }
                            });
                        }
                    }

                    scaledBitmap.recycle();
                    screenshot.recycle();
                })
                .addOnFailureListener(e -> {
                    isProcessing = false;
                    updateStatus("❌ OCR Fehler: " + e.getMessage());
                    updateOcrResult("❌ OCR Fehler");
                    Toast.makeText(OverlayService.this, "❌ OCR Fehler: " + e.getMessage(), Toast.LENGTH_LONG).show();
                    scaledBitmap.recycle();
                    screenshot.recycle();
                });
    }

    // ============ VERBRAUCHS-HISTORIE ============
    private void updateConsumptionHistory(double currentVolume) {
        long currentTime = System.currentTimeMillis();

        // Prüfen ob gerade refillt wurde (Volumen-Sprung nach oben)
        if (volumeHistory.size() > 0) {
            double lastVolume = volumeHistory.get(volumeHistory.size() - 1);
            if (currentVolume > lastVolume + 0.5) {
                justRefilled = true;
                lastRefillTime = currentTime;
                refillCycleCount++;
                Log.d(TAG, " Refill erkannt! Volumen: " + lastVolume + " → " + currentVolume);
            }
        }

        volumeHistory.add(currentVolume);
        timeHistory.add(currentTime);

        if (volumeHistory.size() > MAX_HISTORY) {
            volumeHistory.remove(0);
            timeHistory.remove(0);
        }

        if (volumeHistory.size() >= 2) {
            calculateAverageConsumption();
        }

        Log.d(TAG, " Verbrauchshistorie: " + volumeHistory.size() + " Werte");
        Log.d(TAG, " Durchschnittlicher Verbrauch: " + averageConsumptionRate + " GB/Min");
    }

    private void calculateAverageConsumption() {
        if (volumeHistory.size() < 2 || timeHistory.size() < 2) return;

        double totalConsumption = 0;
        long totalTimeMinutes = 0;

        for (int i = 1; i < volumeHistory.size(); i++) {
            double diff = volumeHistory.get(i - 1) - volumeHistory.get(i);
            if (diff > 0) {
                totalConsumption += diff;
                long timeDiff = timeHistory.get(i) - timeHistory.get(i - 1);
                totalTimeMinutes += timeDiff / 60000;
            }
        }

        if (totalTimeMinutes > 0) {
            averageConsumptionRate = totalConsumption / totalTimeMinutes;
            if (averageConsumptionRate < MIN_CONSUMPTION_RATE) {
                averageConsumptionRate = MIN_CONSUMPTION_RATE;
            }
        }
        updateRate();
    }

    // ============ NEUE METHODE: Dynamische Wartezeit mit menschlichem Fallback ============
    private long calculateDynamicWaitTime() {
        if (averageConsumptionRate <= 0 || Double.isNaN(averageConsumptionRate)
                || Double.isInfinite(averageConsumptionRate)) {
            Log.w(TAG, "Keine gültige Verbrauchsrate -> menschlicher Fallback (3-5 Min)");
            return getHumanFallbackWaitTime();
        }

        double availableBuffer = lastDetectedVolume - REFILL_THRESHOLD;
        if (availableBuffer <= 0) {
            Log.w(TAG, "Volumen bereits unter Schwellenwert -> sofortige Prüfung");
            return 0L;
        }

        double waitMinutes = availableBuffer / averageConsumptionRate;

        if (Double.isNaN(waitMinutes) || Double.isInfinite(waitMinutes) || waitMinutes <= 0) {
            Log.w(TAG, "Berechnete Wartezeit unplausibel -> menschlicher Fallback (3-5 Min)");
            return getHumanFallbackWaitTime();
        }

        // Begrenzung auf einen sinnvollen Rahmen (3 bis 5 Minuten)
        waitMinutes = Math.max(3, Math.min(5, waitMinutes));

        long waitMs = (long)(waitMinutes * 60 * 1000);
        Log.d(TAG, "Dynamische Wartezeit: " + waitMinutes + " Min (" + waitMs + " ms)");
        return waitMs;
    }

    private long getHumanFallbackWaitTime() {
        long min = WAIT_AFTER_REFILL_LONG_MIN; // 3 Minuten
        long max = WAIT_AFTER_REFILL_LONG_MAX; // 5 Minuten
        long waitMs = min + (long)(random.nextDouble() * (max - min));
        Log.d(TAG, "Menschlicher Fallback: " + (waitMs / 60000) + " Min (" + waitMs + " ms)");
        return waitMs;
    }

    // ============ STEUERUNGS-METHODEN ============

    private void handleVolumeCheck(double currentVolume) {
        if (currentVolume <= REFILL_THRESHOLD) {
            Log.d(TAG, "Volumen " + currentVolume + " GB <= Schwelle " + REFILL_THRESHOLD + " GB -> Refill");
            performRefill();
        } else {
            long waitTime = calculateDynamicWaitTime();
            startCountdownThread(waitTime, () -> {
                if (isRunning) {
                    performScreenshotAndOcr();
                }
            });
        }
    }

    private void performRefill() {
        Log.d(TAG, "Refill wird ausgeführt...");
        // TODO: Tatsächlichen Klick auf den Refill-Button implementieren
        refillState = RefillState.AFTER_REFILL_WAIT;
        long waitTime = WAIT_AFTER_REFILL_MIN
                + (long)(random.nextDouble() * (WAIT_AFTER_REFILL_MAX - WAIT_AFTER_REFILL_MIN));
        startCountdownThread(waitTime, () -> {
            if (isRunning) {
                performScreenshotAndOcr();
            }
        });
    }

    private void startCountdownThread(long waitTimeMs, Runnable onFinish) {
        currentWaitTime = waitTimeMs;
        countdownStartTime = System.currentTimeMillis();
        countdownActive = true;
        handler.postDelayed(() -> {
            countdownActive = false;
            if (onFinish != null) {
                onFinish.run();
            }
        }, waitTimeMs);
    }

    // ============ UI-UPDATES ============
    private void updateStatus(String text) {
        if (tvStatus != null) {
            tvStatus.setText(text);
        }
    }

    private void updateCountdown(String text) {
        if (tvCountdown != null) {
            tvCountdown.setText(text);
        }
    }

    private void updateCycle() {
        if (tvCycle != null) {
            tvCycle.setText("Zyklus: " + cycleCount);
        }
    }

    private void updateOcrResult(String text) {
        if (tvOcrResult != null) {
            tvOcrResult.setText(text);
        }
    }

    private void updateRate() {
        if (tvRate != null) {
            tvRate.setText(String.format(" Rate: %.2f GB/Min", averageConsumptionRate));
        }
    }

    // ============ HELFER ============
    private void createOverlay() {
        // Overlay-Erstellung (in der Originaldatei vorhanden)
    }
    
    private void createVisualHelpers() {
        // Visuelle Helfer (in der Originaldatei vorhanden)
    }

    private void loadPositions() {
        // Laden der gespeicherten Positionen (in der Originaldatei vorhanden)
    }

    private String extractVolumeImproved(String text) {
        Pattern pattern = Pattern.compile("(\\d+[.,]?\\d*)\\s*GB", Pattern.CASE_INSENSITIVE);
        Matcher matcher = pattern.matcher(text);
        if (matcher.find()) {
            return matcher.group(1);
        }
        return null;
    }
}
