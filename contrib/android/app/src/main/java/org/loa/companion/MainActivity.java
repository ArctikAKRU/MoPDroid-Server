package org.loa.companion;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.UriPermission;
import android.content.pm.PackageManager;
import android.content.res.AssetFileDescriptor;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.SystemClock;
import android.window.OnBackInvokedDispatcher;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.system.Os;
import android.system.StructStatVfs;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewParent;
import android.webkit.MimeTypeMap;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;
import org.loa.companion.core.ActionNote;
import org.loa.companion.core.AccountAdmin;
import org.loa.companion.core.AppFlavor;
import org.loa.companion.core.AppIdentity;
import org.loa.companion.core.AccountGuide;
import org.loa.companion.core.BackendConfig;
import org.loa.companion.core.AppEnd;
import org.loa.companion.core.BackupCatalog;
import org.loa.companion.core.BackupExporter;
import org.loa.companion.core.BackupGuard;
import org.loa.companion.core.BackupTransfer;
import org.loa.companion.core.BatteryGuide;
import org.loa.companion.core.BundledWorld;
import org.loa.companion.core.CompanionLayout;
import org.loa.companion.core.CompanionOperations;
import org.loa.companion.core.CompanionSettings;
import org.loa.companion.core.ControlHelper;
import org.loa.companion.core.DashboardCache;
import org.loa.companion.core.DashboardState;
import org.loa.companion.core.DashboardTheme;
import org.loa.companion.core.DesiredRun;
import org.loa.companion.core.DatabasePackage;
import org.loa.companion.core.ExtractionAvailability;
import org.loa.companion.core.ExtractionGate;
import org.loa.companion.core.ExtractionNote;
import org.loa.companion.core.ExtractionProgress;
import org.loa.companion.core.ExtractionRunStore;
import org.loa.companion.core.ExtractionStatusStore;
import org.loa.companion.core.ExtractionStorage;
import org.loa.companion.core.ExtractionThermal;
import org.loa.companion.core.FailureHints;
import org.loa.companion.core.FailureRecord;
import org.loa.companion.core.GameDataExport;
import org.loa.companion.core.GameDataGaps;
import org.loa.companion.core.GameDataInspection;
import org.loa.companion.core.GameDataManifest;
import org.loa.companion.core.GameDataRepair;
import org.loa.companion.core.HelperRunner;
import org.loa.companion.core.ImportFeedback;
import org.loa.companion.core.ImportProgress;
import org.loa.companion.core.ImportRecovery;
import org.loa.companion.core.ImportRunStore;
import org.loa.companion.core.ImportSession;
import org.loa.companion.core.NavigationBack;
import org.loa.companion.core.MmapReplay;
import org.loa.companion.core.OfflineSetup;
import org.loa.companion.core.PortSync;
import org.loa.companion.core.PowerState;
import org.loa.companion.core.PressureLog;
import org.loa.companion.core.ReadinessCache;
import org.loa.companion.core.RefreshSession;
import org.loa.companion.core.RuntimeAssets;
import org.loa.companion.core.SafImport;
import org.loa.companion.core.ServerLifecycle;
import org.loa.companion.core.SetupState;
import org.loa.companion.core.SourceValidation;
import org.loa.companion.core.StagingProgress;
import org.loa.companion.core.StatusSummary;
import org.loa.companion.core.StoppedHold;
import org.loa.companion.core.TileProgress;
import org.loa.companion.core.WorldContent;
import org.loa.companion.core.WorldSetup;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

public final class MainActivity extends Activity
        implements GameServerService.Listener, ExtractionService.Listener,
        ImportSession.Listener {
    private static final String WAIT_FOR_GAME_DATA = "Wait for game-data " +
            "preparation to finish before starting";
    private static final int REQUEST_NOTIFICATIONS = 1002;
    private static final int REQUEST_EXPORT = 1003;
    private static final int REQUEST_DB_ZIP = 1004;
    private static final int REQUEST_REPAIR_TREE = 1005;
    private static final int REQUEST_TRANSFER_ZIP = 1006;
    private static final int REQUEST_COPY_TREE = 1007;
    // Android keeps the code while another app shows the folders, and may
    // end this one meanwhile: so each says by itself what was asked for.
    private static final int REQUEST_IMPORT_TREE = 1008;
    private static final int REQUEST_GENERATE_TREE = 1009;
    private static final Pattern BACKUP_NAME =
            Pattern.compile("[A-Za-z0-9._-]{1,64}");

    private final ExecutorService executor =
            Executors.newSingleThreadExecutor();
    private final ExecutorService readinessExecutor =
            Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService staleTicker =
            Executors.newSingleThreadScheduledExecutor();
    private final RefreshSession refreshSession = new RefreshSession();
    private final DashboardCache dashboardCache = new DashboardCache();
    private final ReadinessCache readinessCache = new ReadinessCache();
    private volatile boolean serverActionStart = true;
    private volatile boolean serverActionAttach = false;
    private final Object dashboardRefreshLock = new Object();
    private final Object dataCoverageLock = new Object();
    static final Object activityLock = new Object();
    private volatile SetupState.Snapshot setupSnapshot;

    private LinearLayout setupCardView;
    private TextView setupTitleView;
    private TextView setupMessageView;
    private Button setupOpenButton;
    private Button setupSkipButton;
    private Button setupStateRepairButton;
    private LinearLayout settingsSetupCard;
    private TextView settingsSetupTitleView;
    private TextView settingsSetupMessageView;
    private Button settingsSetupActionButton;
    private volatile boolean setupStateRepairing = false;
    private ImportCard gameImportCard;
    private ImportCard homeImportCard;
    private ImportCard transferImportCard;
    private Button transferDiscardButton;
    private final List<Button> importStartButtons = new ArrayList<>();
    private final ImportSession importSession = ImportSession.shared();
    /** ImportService keeps the phone awake for every import of a screen. */
    private static final Runnable KEPT_BY_SERVICE = () -> { };
    private volatile BundledWorld bundledWorld;
    private volatile boolean bundledWorldRead;
    /** The service answers a tap at once and says when it is done. */
    private static final long SERVICE_ANSWER_MILLIS = 15000L;
    private volatile String resumeRefusal = "";
    private TextView statusView;
    private TextView problemView;
    private TextView readinessView;
    private TextView dataView;
    private TextView backupView;
    private TextView pairingView;
    private TextView clientsView;
    private TextView outputView;
    private EditText authPortInput;
    private EditText worldPortInput;
    private EditText controlPortInput;
    private EditText idleTimeoutInput;
    private EditText batteryStopInput;
    private EditText batteryStartInput;
    private EditText playerbotsInput;
    private Button initDatabaseButton;
    private EditText accountUsernameInput;
    private EditText accountPasswordInput;
    private CheckBox accountGmCheck;
    private CheckBox powerSaveStopCheck;

    private static final long DASHBOARD_POLL_MILLIS = 10000L;
    private static final long DASHBOARD_STALE_MILLIS = 30000L;

    private LinearLayout contentHost;
    private LinearLayout bottomNav;
    private LinearLayout[] navItems = new LinearLayout[4];
    private TextView[] navIcons = new TextView[4];
    private TextView[] navLabels = new TextView[4];
    private ScrollView[] tabScreens = new ScrollView[4];
    private ScrollView serverConfigScreen;
    private ScrollView gameDataScreen;
    private ScrollView backupsScreen;
    private ScrollView diagnosticsScreen;
    private ScrollView advancedScreen;
    private ConfigEditor configEditor;
    private View configListScreen;
    private View configEditScreen;
    private NetworkSettings networkSettings;
    private DatabasePage databasePage;
    private CharacterPage characterPage;
    private View characterScreen;
    private View databaseScreen;
    private View networkScreen;
    private int activeTab = 0;
    private int subscreenReturnTab = 3;
    private String activeSubscreen = "";
    private boolean layoutBuilt = false;
    private LinearLayout metricRowTop;
    private LinearLayout metricRowBottom;
    private LinearLayout memoryCard;
    private LinearLayout temperatureCard;
    private LinearLayout playersCard;
    private LinearLayout botsCard;
    private TextView statusDot;
    private TextView statusLabelView;
    private TextView staleView;
    private TextView uptimeView;
    private TextView readinessDetailView;
    private TextView lastErrorView;
    private TextView dbStateView;
    private TextView dbIconView;
    private TextView authStateView;
    private TextView authIconView;
    private TextView worldStateView;
    private TextView worldIconView;
    private TextView memoryValue;
    private TextView memoryUnit;
    private TextView memoryDetail;
    private TextView temperatureValue;
    private TextView temperatureUnit;
    private TextView temperatureDetail;
    private TextView playersValue;
    private TextView playersUnit;
    private TextView playersDetail;
    private TextView botsValue;
    private TextView botsUnit;
    private TextView botsDetail;
    private TextView actionNoteView;
    private volatile String startFailureNotice = "";
    private TextView connectionAddressView;
    private TextView connectionPortsView;
    private TextView connectionScopeView;
    private TextView realmScopeView;
    private TextView connectionWarningView;
    private LinearLayout gapsCard;
    private TextView gapsView;
    private volatile GameDataGaps gameDataGaps = GameDataGaps.NONE;
    private Button standardPortsButton;
    private TextView playerbotsLiveView;
    private TextView playerbotsLiveDetailView;
    private TextView playerbotsTargetView;
    private Button lastControl;
    private final Map<Button, ActionSlot> actionSlots = new LinkedHashMap<>();
    private final ActionSlot statusSlot = new ActionSlot(null);
    private ActionSlot latestSlot;
    private static final AtomicInteger pendingTasks = new AtomicInteger();
    private static final Object recoveryLock = new Object();
    private LinearLayout stripView;
    private TextView stripText;
    private ProgressBar stripBar;
    private Button stripButton;
    private boolean stripShowsImport = false;
    private Button dashboardActionButton;
    private Button extractionButton;
    private Button extractionPauseButton;
    private Button extractionCancelButton;
    private Button gameRepairButton;
    private ProgressBar extractionProgressBar;
    private TextView extractionStatusView;
    private TextView extractionProgressView;
    private TextView gameDataStorageView;
    private volatile String gameDataValidatedSummary = "";
    private volatile long gameDataShownFreeBytes = Long.MIN_VALUE;
    private TextView sourceCheckView;
    private static final String NO_EXTRACTION = "No extraction on record";
    private TextView extractionDetailView;
    private Button sourceCheckRetryButton;
    private Uri lastOriginalSourceUri;
    private String lastOriginalSourceLocale = "";
    private String lastOriginalSourceFailure = "";
    private boolean lastOriginalSourceFailed;
    private boolean originalSourceVerified;
    private volatile int originalSourceGeneration;
    private TextView gameDataHealthView;
    private LinearLayout firstAccountCard;
    private TextView firstAccountMessageView;
    private Button firstAccountRetryButton;
    private Button firstAccountSkipButton;
    private LinearLayout connectionCardView;
    private volatile boolean accountGuideSkipped = false;
    private volatile String accountGuideKey = "";
    private volatile Integer accountCount = null;
    private volatile boolean accountCountFailed = false;
    private volatile boolean accountCountPending = false;
    private volatile String accountCountInFlight = "";
    private volatile boolean accountGuideReady = false;
    private volatile boolean serverActionPending = false;
    private volatile boolean serverActionRecovery = false;
    private volatile long serverActionStartedMillis = 0L;
    private volatile DashboardState dashboard;
    /** For the game client, as in the settings read last. */
    private volatile String connectionAddress =
            CompanionSettings.address(AppFlavor.DEFAULT_AUTH_PORT);
    private volatile long lastRefreshDoneElapsed = 0L;
    private volatile boolean dashboardRefreshing = false;
    private boolean dashboardRefreshQueued = false;
    private boolean dashboardFullReadinessQueued = false;
    private volatile boolean activityResumed = false;
    private String dataCoverageFingerprint = "";
    private String dataCoverageState = DashboardState.COVERAGE_UNCHECKED;
    private final ExtractionGate extractionGate = new ExtractionGate();
    private boolean batteryGuideShown = false;
    private BatteryNotice batteryNotice;
    private LinearLayout keepRunningCard;
    private TextView keepRunningView;
    private volatile String keepRunningText = "";
    private TextView batteryGuideView;
    private volatile ExtractionAvailability extractionAvailability =
            ExtractionAvailability.of(ExtractionAvailability.AVAILABLE,
                    false, "", 0);
    private volatile ExtractionProgress extractionProgress = null;
    private volatile String extractionRunId = "";
    private SensorManager sensorManager;
    private Sensor ambientSensor;
    private SensorEventListener ambientListener;
    private boolean sensorRegistered = false;
    private volatile float ambientTempC = Float.NaN;
    private volatile String ambientTempSource = "";
    private volatile boolean importCancelled = false;
    private volatile boolean assetsCancelled = false;
    private volatile boolean importing = false;
    private volatile boolean repairing = false;
    private volatile String pendingExportName = null;
    /** Of the screen before this one, whose picker is still to answer. */
    private volatile String restoredExportName = null;
    private volatile long statusCheckedElapsedMillis = 0L;
    private volatile String statusBaseText = "";
    private volatile boolean destroyed = false;
    private boolean resumedOnce = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        if (savedInstanceState != null) {
            CharacterPage.restoreWaiting(savedInstanceState.getString(
                    "character_export"));
            restoreScreen(savedInstanceState.getString("screen"));
            restoreOriginalSourceState(savedInstanceState);
            String export = savedInstanceState.getString("export_backup");
            restoredExportName = export != null &&
                    BACKUP_NAME.matcher(export).matches() ? export : null;
        }
        if (Build.VERSION.SDK_INT >= 33) {
            OnBackInvokedDispatcher dispatcher = getOnBackInvokedDispatcher();
            if (dispatcher != null) {
                dispatcher.registerOnBackInvokedCallback(
                        OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                        this::handleBack);
            }
        }
        GameServerService.setListener(this);
        ExtractionService.setListener(this);
        importSession.listen(this);
        staleTicker.scheduleAtFixedRate(() -> {
            try {
                tickDashboard();
                refreshStaleIndicator();
                if (importSession.running()) {
                    postUi(this::renderImportCards);
                }
                postUi(this::renderStrip);
                postUi(() -> {
                    if (CharacterPage.SCREEN.equals(activeSubscreen)) {
                        characterPage.tick();
                    }
                });
            } catch (Exception ignored) {
            }
        }, 1, 1, TimeUnit.SECONDS);
        requestNotificationPermission();
        refreshSettingsFields();
        requestDashboardRefresh();
        requestExtractionStateRefresh();
        requestSetupStateRefresh();
        loadAccountGuidePreference();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString("screen", screenKey());
        outState.putString("export_backup", chosenExportName());
        outState.putString("character_export", CharacterPage.waitingToSave());
        outState.putString("original_source_uri",
                lastOriginalSourceUri == null ? "" :
                        lastOriginalSourceUri.toString());
        outState.putString("original_source_locale",
                lastOriginalSourceLocale == null ? "" :
                        lastOriginalSourceLocale);
        outState.putString("original_source_failure",
                lastOriginalSourceFailure == null ? "" :
                        lastOriginalSourceFailure);
    }

    private String chosenExportName() {
        String name = pendingExportName;
        return name != null ? name : restoredExportName;
    }

    private void restoreOriginalSourceState(Bundle state) {
        if (state == null) {
            return;
        }
        String uriText = state.getString("original_source_uri");
        lastOriginalSourceUri = uriText == null || uriText.isEmpty() ?
                null : Uri.parse(uriText);
        String locale = state.getString("original_source_locale");
        lastOriginalSourceLocale = locale == null ? "" : locale;
        String failure = state.getString("original_source_failure");
        lastOriginalSourceFailure = failure == null ? "" : failure;
        if (!lastOriginalSourceFailure.isEmpty()) {
            lastOriginalSourceFailed = true;
            applyOriginalSourceStatus(lastOriginalSourceFailure, true,
                    hasPersistedReadPermission(lastOriginalSourceUri));
        }
    }

    @Override
    protected void onPause() {
        activityResumed = false;
        importSession.screenVisible(false);
        stopTemperatureMonitoring();
        super.onPause();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyResponsiveLayout();
    }

    @Override
    protected void onResume() {
        super.onResume();
        activityResumed = true;
        importSession.screenVisible(true);
        if (!importSession.running()) {
            ImportService.clearOutcome(this);
        }
        GameServerService.clearOutcome(this);
        startTemperatureMonitoring();
        executor.execute(() -> {
            try {
                markActivity();
            } catch (Exception ignored) {
            }
        });
        if (resumedOnce) {
            long nowElapsed = SystemClock.elapsedRealtime();
            long done = lastRefreshDoneElapsed;
            if (done <= 0L ||
                    nowElapsed - done >= DASHBOARD_POLL_MILLIS) {
                requestStatusRefresh();
            }
        } else {
            resumedOnce = true;
        }
        requestExtractionStateRefresh();
        requestSetupStateRefresh();
        renderBatteryGuide();
        syncServiceActionState();
        maybeAttachRunningService();
    }

    private void syncServiceActionState() {
        if (GameServerService.isActionPending()) {
            if (!serverActionPending) {
                serverActionPending = true;
                serverActionStartedMillis = SystemClock.elapsedRealtime();
            }
        } else if (serverActionPending && serverActionStartedMillis > 0L &&
                SystemClock.elapsedRealtime() - serverActionStartedMillis >
                        SERVICE_ANSWER_MILLIS) {
            serverActionPending = false;
            serverActionRecovery = false;
            serverActionStartedMillis = 0L;
        }
        applyPendingActionUi();
    }

    private boolean recoveryRunning() {
        if (GameServerService.isRecoveryPending()) {
            return true;
        }
        return serverActionRecovery && !GameServerService.isActionPending();
    }

    private boolean recoveryDataCheck() {
        if (GameServerService.isRecoveryPending()) {
            return GameServerService.recoveryDataCheckRunning();
        }
        return serverActionRecovery && !GameServerService.isActionPending();
    }

    private String recoveryNoticeText() {
        String notice = GameServerService.recoveryMessage();
        if (!notice.isEmpty()) {
            return notice;
        }
        if (serverActionRecovery && !GameServerService.isActionPending()) {
            return FailureHints.recoveryMessage(true, true);
        }
        return "";
    }

    /** Whether the pending action starts the server or stops it. */
    private boolean pendingStart() {
        return GameServerService.isActionPending() ?
                !GameServerService.isStopPending() : serverActionStart;
    }

    /** The last status read must not contradict a tap that is worked on. */
    private void applyServerState(DashboardState state) {
        if (state == null || statusLabelView == null) {
            return;
        }
        boolean pending = serverActionPending ||
                GameServerService.isActionPending();
        String label = state.statusWhile(pending, pendingStart());
        int tone = !label.equals(state.statusLabel) ? DashboardTheme.GOLD :
                DashboardState.TONE_HEALTHY.equals(state.statusTone) ?
                        DashboardTheme.HEALTHY :
                        DashboardState.TONE_GOLD.equals(state.statusTone) ?
                                DashboardTheme.GOLD : DashboardTheme.SECONDARY;
        statusLabelView.setText(label);
        statusLabelView.setTextColor(tone);
        statusDot.setTextColor(tone);
        applyService(dbStateView, dbIconView, state.database, pending);
        applyService(authStateView, authIconView, state.authentication,
                pending);
        applyService(worldStateView, worldIconView, state.worldServer,
                pending);
    }

    private void applyPendingActionUi() {
        boolean pending = serverActionPending || GameServerService.isActionPending();
        applyServerState(dashboard);
        if (dashboardActionButton != null) {
            if (pending) {
                String label = pendingActionText();
                dashboardActionButton.setText(label);
                dashboardActionButton.setEnabled(false);
                dashboardActionButton.setAlpha(0.55f);
                dashboardActionButton.setContentDescription(label +
                        " - waiting for the foreground service result");
            }
        }
        if (pending && actionNoteView != null) {
            String recovery = recoveryNoticeText();
            actionNoteView.setText(!recovery.isEmpty() ? recovery :
                    (serverActionAttach ?
                    "Attaching to the running local server. Waiting for the foreground service..." :
                    (serverActionStart ?
                        "Starting the local server. Waiting for the foreground service..." :
                        "Stopping safely. Waiting for the foreground service...")));
        }
    }

    /** Unchanged text is left alone so screen readers do not repeat it. */
    private void setActionNote(String text, boolean failure) {
        actionNoteView.setTextSize(failure ? 14f : 12f);
        actionNoteView.setTextColor(failure ? DashboardTheme.GOLD :
                DashboardTheme.SECONDARY);
        actionNoteView.setContentDescription(null);
        if (!text.contentEquals(actionNoteView.getText())) {
            actionNoteView.setText(text);
        }
    }

    /** The last failed start, shown at the Start control until one succeeds. */
    private static String loadStartFailureNotice(CompanionLayout layout) {
        FailureRecord record = newestFailure(layout);
        if (!record.isOpen()) {
            return "";
        }
        String when = new SimpleDateFormat("MMM d, HH:mm", Locale.US)
                .format(new Date(record.recordedAtMillis()));
        return (AppEnd.isLoss(record.code()) ? "The server was ended (" :
                "The last start failed (") + when + ").\n" +
                FailureHints.failureReport(record);
    }

    private static FailureRecord newestFailure(CompanionLayout layout) {
        FailureRecord stored = FailureRecord.load(
                FailureRecord.defaultPath(layout.stateDir()));
        FailureRecord live = GameServerService.lastFailure();
        return !stored.hasFailure() || (live.hasFailure() &&
                live.recordedAtMillis() >= stored.recordedAtMillis()) ?
                live : stored;
    }

    private String pendingActionText() {
        String label = GameServerService.pendingActionLabel();
        if (!label.isEmpty()) {
            return label;
        }
        if (serverActionRecovery) {
            return "Recovering\u2026";
        }
        if (serverActionAttach) {
            return "Attaching\u2026";
        }
        return serverActionStart ? "Starting\u2026" : "Stopping\u2026";
    }

    @Override
    public void onServerServiceResult(String message) {
        boolean pending = GameServerService.isActionPending();
        serverActionPending = pending;
        if (!pending) {
            serverActionRecovery = false;
        }
        serverActionStartedMillis = pending ?
                (serverActionStartedMillis > 0L ? serverActionStartedMillis :
                        SystemClock.elapsedRealtime()) : 0L;
        refreshSession.invalidate();
        final String text = message == null ? "" : message;
        final String hint = FailureHints.hintFromMessage(text);
        final String outcome = hint.isEmpty() || text.contains(hint) ? text :
                text + "\nHint: " + hint;
        final boolean verified = "Server running".equals(text) ||
                "Server stopped".equals(text);
        postUi(() -> {
            showStatus(pending ? ActionNote.progress(outcome) : verified ?
                    ActionNote.done(outcome) : ActionNote.problem(outcome),
                    actionNoteView);
            if (actionNoteView != null) {
                actionNoteView.setText(outcome);
                actionNoteView.setContentDescription(
                        "Server action result: " + outcome);
            }
            if (verified && lastErrorView != null) {
                lastErrorView.setText("");
                lastErrorView.setVisibility(View.GONE);
            }
            applyPendingActionUi();
        });
        requestStatusRefresh();
    }

    @Override
    public void onExtractionUpdate(ExtractionAvailability availability,
                                   String message, boolean finished) {
        if (availability == null) {
            return;
        }
        extractionGate.answered();
        extractionAvailability = availability;
        if (ExtractionAvailability.RUNNING.equals(availability.state)) {
            importSession.clearGameDataOutcome();
            postUi(this::renderImportCards);
        }
        final String text = message == null ? "" : message;
        if (!finished) {
            postUi(() -> {
                if (!destroyed) {
                    applyExtractionAvailability(availability);
                }
            });
            if (!text.isEmpty()) {
                showStatus(ActionNote.progress(text), extractionStatusView);
            }
            return;
        }
        if (!ExtractionStatusStore.validRunId(extractionRunId)) {
            String current = ExtractionService.currentRunId();
            if (ExtractionStatusStore.validRunId(current)) {
                extractionRunId = current;
            }
        }
        if (ExtractionAvailability.COMPLETED.equals(availability.state)) {
            invalidateDataCoverage();
        }
        postUi(() -> {
            applyExtractionAvailability(availability);
            if (!text.isEmpty() && dataView != null &&
                    ExtractionAvailability.COMPLETED.equals(
                            availability.state)) {
                dataView.setText(text);
            }
        });
        if (ExtractionAvailability.COMPLETED.equals(availability.state)) {
            showStatus(ActionNote.done("Extraction complete; output staged " +
                    "and verified"), extractionStatusView);
            recordSetupProgress();
            requestSetupStateRefresh();
            requestDashboardRefresh();
            try {
                executor.execute(() -> {
                    if (destroyed) {
                        return;
                    }
                    try {
                        markActivity();
                        ensurePrivateDatabaseForSetup();
                    } catch (Exception exc) {
                        postUi(() -> {
                            if (!destroyed) {
                                showProblemAt(extractionButton,
                                        "Game data staged; database still " +
                                        "needs preparation: " +
                                        safeMessage(exc));
                            }
                        });
                    }
                });
            } catch (RejectedExecutionException ignored) {
            }
        } else {
            // Ends the progress line, whatever the outcome.
            showStatus(ActionNote.done(text), extractionStatusView);
            if (!text.isEmpty() && ExtractionAvailability.FAILED.equals(
                    availability.state)) {
                String hint = FailureHints.hintFromMessage(text);
                showProblemAt(extractionButton, text +
                        (hint.isEmpty() ? "" : "\nHint: " + hint));
            }
        }
    }

    @Override
    public void onExtractionIdle() {
        ExtractionAvailability shown = extractionAvailability;
        if (shown != null &&
                ExtractionAvailability.RUNNING.equals(shown.state)) {
            // The last word was missed or overtaken; the record has it.
            requestExtractionStateRefresh();
        }
        requestSetupStateRefresh();
        postUi(() -> {
            ActionSlot slot = actionSlots.get(dashboardActionButton);
            if (slot != null && slot.note != null &&
                    WAIT_FOR_GAME_DATA.equals(slot.note.text)) {
                slot.clear();
                renderStrip();
            }
        });
    }

    @Override
    public void onExtractionProgress(ExtractionProgress progress) {
        if (progress == null) {
            return;
        }
        if (progress.running() && ended(extractionAvailability)) {
            // Overtaken by the end of the run, which is on the screen.
            return;
        }
        extractionProgress = progress;
        if (ExtractionStatusStore.validRunId(progress.runId)) {
            extractionRunId = progress.runId;
        }
        postUi(() -> {
            if (!destroyed && !(progress.running() &&
                    ended(extractionAvailability))) {
                applyExtractionProgressView(progress);
            }
        });
    }

    private static boolean ended(ExtractionAvailability availability) {
        return ExtractionAvailability.PAUSED.equals(availability.state) ||
                ExtractionAvailability.FAILED.equals(availability.state) ||
                ExtractionAvailability.COMPLETED.equals(availability.state);
    }

    private void applyExtractionProgressView(ExtractionProgress progress) {
        if (extractionProgressView != null) {
            if (progress == null) {
                extractionProgressView.setText("");
            } else {
                extractionProgressView.setText(progress.screenText(
                        extractionAvailability.statusText));
            }
        }
        if (extractionDetailView != null) {
            extractionDetailView.setText(progress == null ? NO_EXTRACTION :
                    progress.detailText());
        }
        if (progress != null && progress.freeBytes >= 0) {
            updateFreshStorageInfo(progress.freeBytes);
        }
        if (extractionProgressBar != null && progress != null &&
                progress.overallPercent >= 0 &&
                (progress.running() || progress.paused())) {
            extractionProgressBar.setVisibility(View.VISIBLE);
            extractionProgressBar.setIndeterminate(false);
            extractionProgressBar.setProgress(progress.overallPercent);
            extractionProgressBar.setContentDescription(
                    "Extraction progress. " + progress.overallText());
        }
        if (extractionPauseButton != null) {
            boolean canPause = progress != null && progress.running() &&
                    ExtractionService.isRunning();
            extractionPauseButton.setVisibility(canPause ?
                    View.VISIBLE : View.GONE);
            extractionPauseButton.setEnabled(canPause);
        }
    }

    private void maybeAttachRunningService() {
        if (destroyed) {
            return;
        }
        if (serverActionPending || GameServerService.isActionPending() ||
                GameServerService.isActive()) {
            return;
        }
        executor.execute(() -> {
            try {
                CompanionLayout layout = layout();
                layout.ensureLayout();
                if (serverActionPending || GameServerService.isActionPending() ||
                        GameServerService.isActive() ||
                        ServerLifecycle.manualStopRequested(layout)) {
                    return;
                }
                ensureBackendConfig();
                HelperRunner.Result status = HelperRunner.status(
                        nativeLib("libcompanion_backend.so"),
                        layout.backendConfig());
                if (!status.ok()) {
                    return;
                }
                JSONObject root = new JSONObject(status.stdout);
                String state = root.optString("state", "unknown");
                boolean identityVerified =
                        root.optBoolean("identity_verified", false);
                String failureClass = root.optString("failure_class", "");
                if ("running".equals(state) && identityVerified &&
                        "none".equals(failureClass)) {
                    postUi(() -> {
                        if (!destroyed && !serverActionPending &&
                                !GameServerService.isActionPending() &&
                                !GameServerService.isActive()) {
                            attachRunningServer();
                        }
                    });
                }
            } catch (Exception ignored) {
            }
        });
    }

    private void requestSetupStateRefresh() {
        try {
            executor.execute(() -> {
                if (destroyed) {
                    return;
                }
                try {
                    CompanionLayout layout = layout();
                    layout.ensureLayout();
                    synchronized (recoveryLock) {
                        if (!importSession.running() &&
                                !ExtractionService.isRunning()) {
                            // It takes the lock their helper needs.
                            recoverInterruptedPublication(layout);
                            recoverInterruptedTiles(layout);
                            recoverInterruptedRestore(layout);
                        }
                    }
                    recordSetupProgress(layout);
                    SetupState.Snapshot snapshot = SetupState.evaluate(layout);
                    setupSnapshot = snapshot;
                    refreshImportFeedback(layout, snapshot);
                    final BackupTransfer.State transfer =
                            BackupTransfer.state(layout);
                    importSession.reopenTransfer(transfer);
                    importSession.reopenTiles(unsettledTiles(layout,
                            snapshot));
                    postUi(() -> {
                        if (!destroyed) {
                            showTransferDiscard(transfer);
                            applySetupState(snapshot);
                            renderImportCards();
                        }
                    });
                    refreshGaps(layout);
                } catch (Exception ignored) {
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    private void refreshGaps(CompanionLayout layout) {
        GameDataGaps found;
        try {
            found = GameDataGaps.find(layout);
        } catch (IOException | RuntimeException exc) {
            // Readiness reports data that cannot be read.
            return;
        }
        boolean changed = found.any() != gameDataGaps.any();
        gameDataGaps = found;
        postUi(() -> {
            if (gapsCard != null) {
                gapsView.setText(found.text());
                gapsCard.setVisibility(found.any() ? View.VISIBLE :
                        View.GONE);
            }
        });
        if (changed) {
            requestDashboardRefresh();
        }
    }

    /** A generation settles its own tiles; imported data may not. */
    private int unsettledTiles(CompanionLayout layout,
                               SetupState.Snapshot setup) {
        if (!setup.gameDataValid || extractionBusy()) {
            return 0;
        }
        try {
            return MmapReplay.unsettled(layout);
        } catch (IOException | RuntimeException exc) {
            // Readiness reports data that cannot be read.
            return 0;
        }
    }

    private void refreshImportFeedback(CompanionLayout layout,
                                       SetupState.Snapshot snapshot) {
        if (importSession.settle(snapshot) || extractionBusy()) {
            return;
        }
        try {
            ImportProgress saved = ImportRunStore.read(layout);
            importSession.reopen(saved, ImportFeedback.reopened(saved,
                    snapshot, importResumable(layout, saved)));
        } catch (Exception ignored) {
            // An unreadable record is reported by the next import itself.
        }
    }

    private static boolean importResumable(CompanionLayout layout,
                                           ImportProgress saved) {
        try {
            if (SafImport.pendingSource(layout.stateDir()) != null) {
                return true;
            }
        } catch (Exception ignored) {
        }
        return saved != null &&
                ImportProgress.ROUTE_DATA.equals(saved.route) &&
                ImportProgress.STATE_RUNNING.equals(saved.state) &&
                saved.stageComplete(ImportProgress.STAGE_COPY);
    }

    /** Shows the import at once, before any work starts. UI thread. */
    private void beginImportCard() {
        importSession.begin(SystemClock.elapsedRealtime());
        showImportStart();
    }

    private void showImportStart() {
        if (setupSnapshot != null) {
            applySetupState(setupSnapshot);
        }
        revealImportCard();
    }

    /** Why no import may start now, or empty. UI thread, like every start. */
    private String importBlocker() {
        if (extractionBusy()) {
            return "Extraction is running";
        }
        if (repairing) {
            return "Game-data repair is running";
        }
        if (hasGameRepairJournal()) {
            return "Finish interrupted game-data repair first";
        }
        return databaseImportBlocker();
    }

    /** It touches no game data, so it only has to meet no other task. */
    private String databaseImportBlocker() {
        if (importBusy()) {
            return "Import already running";
        }
        if (GameServerService.isActionPending()) {
            return "Wait until the server action has finished";
        }
        if (pendingTasks.get() > 0) {
            return "Wait until the current task has finished";
        }
        return "";
    }

    private boolean extractionBusy() {
        return extractionGate.busy(ExtractionService.isRunning(),
                SystemClock.elapsedRealtime());
    }

    private boolean importBusy() {
        return importing || importSession.running();
    }

    private String waitForImport() {
        return importSession.exportRunning() ?
                "The game data is being copied. Wait until this has " +
                        "finished, or cancel it first." :
                importSession.tilesRunning() ?
                "The movement maps are being checked. Wait until this has " +
                        "finished, or cancel it first." :
                importSession.transfer() ?
                "A backup from another device is being moved here. Wait " +
                        "until it has finished." :
                importSession.databaseRunning() ?
                "The server database import is running. Wait until it has " +
                        "finished." :
                "A game data import is running. Wait until it has " +
                        "finished, or cancel it first.";
    }

    /**
     * On its own thread, so the screens keep refreshing and closing one ends
     * nothing. Without the service it runs only while the app is open.
     */
    private void runImport(Runnable work) {
        try {
            // Not startForegroundService: Android kills the app if that is
            // refused afterwards, and an import only starts from a screen.
            startService(new Intent(this, ImportService.class)
                    .setAction(ImportService.START));
        } catch (RuntimeException ignored) {
        }
        new Thread(() -> {
            synchronized (recoveryLock) {
                // A recovery that began before this import has ended now.
            }
            work.run();
        }, "game-data-import").start();
    }

    @Override
    public void onImportEnded() {
        invalidateDataCoverage();
        postUi(this::renderImportCards);
        requestSetupStateRefresh();
        requestExtractionStateRefresh();
        requestDashboardRefresh();
    }

    private void revealImportCard() {
        renderImportCards();
        boolean transfer = importSession.transfer();
        showSubscreen(transfer ? "backups" : "game");
        ScrollView screen = transfer ? backupsScreen : gameDataScreen;
        if (screen != null) {
            screen.smoothScrollTo(0, 0);
        }
    }

    /** UI thread. A running import keeps its own card. */
    private void refuseImport(String reason) {
        logResult(reason);
        importSession.refuse(reason);
        revealImportCard();
    }

    private String withImportCard(Callable<String> task) throws Exception {
        Exception failure = null;
        boolean databaseFollows = false;
        String result;
        try {
            result = task.call();
        } catch (Exception exc) {
            failure = exc;
            throw exc;
        } finally {
            databaseFollows = endImportCard(failure);
        }
        if (!databaseFollows) {
            return result;
        }
        try {
            return result + "\n" + fillWorldDatabase(bundledSql(), false);
        } catch (Exception exc) {
            // The game data is in place; the card says what is left to do.
            return result + "\n" + safeMessage(exc);
        }
    }

    /** True when the session goes on with the server database. */
    private boolean endImportCard(Exception failure) {
        ImportProgress record = importSession.record();
        ImportFeedback end = null;
        try {
            CompanionLayout layout = layout();
            SetupState.Snapshot snapshot = SetupState.evaluate(layout);
            if (failure != null) {
                end = ImportFeedback.stopped(record,
                        ImportRunStore.OUTCOME_CANCELLED.equals(
                                ImportRunStore.classify(failure)),
                        ImportFeedback.report(safeMessage(failure),
                                System.currentTimeMillis()),
                        importResumable(layout, record));
            } else if (record != null && ImportProgress.STATE_COMPLETED.equals(
                    record.state)) {
                BundledWorld world = bundledWorld();
                if (world != null && world.fits(snapshot) &&
                        SetupState.needsWorldPackage(snapshot) &&
                        importSession.continueWithDatabase(
                                SystemClock.elapsedRealtime())) {
                    return true;
                }
                end = ImportFeedback.completed(record,
                        importSession.copy(),
                        SetupState.needsWorldPackage(snapshot) ?
                                ImportFeedback.databaseStep(snapshot, world) :
                                ImportFeedback.Action.NONE);
            } else if (record != null &&
                    "DATABASE_PENDING".equals(record.code)) {
                end = ImportFeedback.databasePending(record.message,
                        SetupState.showInitDatabaseAction(snapshot));
            }
        } catch (Exception exc) {
            if (failure != null) {
                end = ImportFeedback.stopped(record, false,
                        safeMessage(failure), false);
            }
        }
        importSession.end(end);
        return false;
    }

    private void renderImportCards() {
        ImportFeedback view = importSession.view(
                SystemClock.elapsedRealtime());
        boolean transfer = importSession.transfer();
        if (gameImportCard != null) {
            gameImportCard.show(transfer ? null : view);
        }
        if (transferImportCard != null) {
            transferImportCard.show(transfer ? view : null);
        }
        if (homeImportCard != null) {
            // Once finished, the setup card on Home names the next step. It
            // also reports a server database that is still missing.
            homeImportCard.show(view != null && (view.tone ==
                    ImportFeedback.Tone.DONE || (view.asksForDatabase() &&
                    SetupState.needsWorldPackage(setupSnapshot))) ?
                    null : view);
        }
        for (Button button : importStartButtons) {
            button.setEnabled(!importSession.running());
        }
    }

    private void runImportCardAction(ImportFeedback.Action action) {
        switch (action) {
            case CANCEL:
                importSession.cancel();
                renderImportCards();
                break;
            case RESUME:
                startResumeImport();
                break;
            case CHOOSE_FOLDER:
                ImportProgress record = importSession.record();
                chooseGameDataFolderForRoute(record != null &&
                        ImportProgress.ROUTE_ORIGINAL.equals(record.route) ?
                        SetupState.ROUTE_EXTRACT : SetupState.ROUTE_IMPORT);
                break;
            case INIT_DATABASE:
                confirmInitDatabase();
                break;
            case WORLD_BUNDLED:
                startDatabaseImport(bundledSql(), false);
                break;
            case WORLD_PACKAGE:
                confirmDatabasePackage();
                break;
            case WORLD_CONTINUE:
                startDatabaseImport(WorldSetup.UNPACKED, false);
                break;
            case WORLD_RESTART:
                confirmDatabaseRestart();
                break;
            case EXTRACT:
                onExtractionAction();
                break;
            case CHECK_TILES:
                startTileCheck();
                break;
            case EXPORT_CHOOSE:
                chooseCopyFolder();
                break;
            case TRANSFER_CHOOSE:
                chooseTransferBackup();
                break;
            case TRANSFER_PREPARE:
                startTransfer(null);
                break;
            case TRANSFER_INSTALL:
                confirmTransferInstall();
                break;
            default:
                break;
        }
    }

    /**
     * The import, shown where it was started. Game data has the full card,
     * Home a short one. Text is only set when it changes, so a screen reader
     * announces a new step once and not every second.
     */
    private final class ImportCard {
        private final LinearLayout root = card();
        private final TextView heading = textView("", 19f,
                DashboardTheme.GOLD, true);
        private final TextView step = textView("", 15f,
                DashboardTheme.HEADER, true);
        private final ProgressBar bar = new ProgressBar(MainActivity.this,
                null, android.R.attr.progressBarStyleHorizontal);
        private final TextView detail = textView("", 15f,
                DashboardTheme.HEADER, false);
        private final TextView time = textView("", 14f,
                DashboardTheme.HEADER, false);
        private final TextView next = textView("", 15f,
                DashboardTheme.HEADER, true);
        private final Button button;
        private final boolean full;
        private ImportFeedback.Action action = ImportFeedback.Action.NONE;

        ImportCard(boolean full) {
            this.full = full;
            GradientDrawable shape = rounded(DashboardTheme.CARD, 16);
            shape.setStroke(dp(2), DashboardTheme.GOLD);
            root.setBackground(shape);
            heading.setAccessibilityLiveRegion(
                    View.ACCESSIBILITY_LIVE_REGION_POLITE);
            // On Home this line carries the percentage; do not read out each.
            step.setAccessibilityLiveRegion(full ?
                    View.ACCESSIBILITY_LIVE_REGION_POLITE :
                    View.ACCESSIBILITY_LIVE_REGION_NONE);
            bar.setMax(100);
            ColorStateList gold = ColorStateList.valueOf(DashboardTheme.GOLD);
            bar.setProgressTintList(gold);
            bar.setIndeterminateTintList(gold);
            button = full ? styledButton("", true,
                    () -> runImportCardAction(action)) :
                    styledButton("Open Game data", true,
                            MainActivity.this::revealImportCard);
            addBlock(root, heading, 6);
            addBlock(root, step, 8);
            addBlock(root, bar, 8);
            addBlock(root, detail, 6);
            addBlock(root, time, 6);
            addBlock(root, next, 10);
            addBlock(root, button, 0);
            root.setVisibility(View.GONE);
        }

        void show(ImportFeedback view) {
            if (view == null) {
                root.setVisibility(View.GONE);
                return;
            }
            put(heading, view.heading);
            put(step, full ? view.step : view.shortLine());
            put(detail, full ? view.detail : "");
            put(time, full ? view.time : "");
            put(next, full ? view.next : "");
            boolean busy = view.percent == ImportFeedback.BAR_BUSY;
            bar.setVisibility(view.percent == ImportFeedback.BAR_NONE ?
                    View.GONE : View.VISIBLE);
            bar.setIndeterminate(busy);
            if (view.percent >= 0) {
                bar.setProgress(view.percent);
            }
            bar.setContentDescription(busy ? "This step is running" :
                    "This step: " + Math.max(0, view.percent) + " percent");
            if (full) {
                action = view.action;
                put(button, action.label);
            } else {
                put(button, importSession.transfer() ? "Open Backups" :
                        "Open Game data");
            }
            root.setVisibility(View.VISIBLE);
        }

        private void put(TextView target, String text) {
            if (!text.contentEquals(target.getText())) {
                target.setText(text);
            }
            target.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
        }
    }

    /** Turns the copy's own counters into what the card shows. */
    private final class ImportCopyMeter {
        private long totalFiles = -1L;
        private long totalBytes = -1L;
        private long startedMs;

        void listed(long files, long bytes) {
            totalFiles = files;
            totalBytes = bytes;
            startedMs = SystemClock.elapsedRealtime();
            importSession.copy(new ImportFeedback.Copy(0L, 0L, 0L, files,
                    bytes, 0L));
        }

        void update(SafImport.Progress progress) {
            importSession.copy(new ImportFeedback.Copy(progress.files,
                    progress.skipped, progress.bytes, totalFiles, totalBytes,
                    SystemClock.elapsedRealtime() - startedMs));
        }
    }

    private void recoverInterruptedPublication(CompanionLayout layout) {
        try {
            if (CompanionOperations.recoverPublication(
                    nativeLib("libcompanion_data.so"), layout)) {
                invalidateDataCoverage();
            }
        } catch (IOException | RuntimeException ignored) {
            // A running stage holds the lock, or the state needs attention;
            // SetupState reports the unresolved condition either way.
        }
    }

    /** The app was ended while checked movement maps were added. */
    private void recoverInterruptedTiles(CompanionLayout layout) {
        try {
            if (MmapReplay.recover(layout)) {
                invalidateDataCoverage();
            }
        } catch (IOException | RuntimeException ignored) {
            // The next check of the movement maps tries again and reports.
        }
    }

    /** The app was ended while a restore exchanged the database. */
    private void recoverInterruptedRestore(CompanionLayout layout) {
        try {
            CompanionOperations.recoverRestore(
                    nativeLib("libcompanion_backup.so"), layout);
        } catch (IOException | RuntimeException ignored) {
            // The helper may still be at work, or the server is running. A
            // start is refused with the reason until this has succeeded.
        }
    }

    private void recordSetupProgress() {
        try {
            recordSetupProgress(layout());
        } catch (Exception ignored) {
        }
    }

    private void recordSetupProgress(CompanionLayout layout)
            throws IOException {
        layout.ensureLayout();
        SetupState.Snapshot snapshot = SetupState.evaluate(layout);
        if (snapshot.setupComplete && !snapshot.onboardingDone) {
            SetupState.markOnboardingComplete(layout, snapshot.route);
        }
    }

    private void applySetupState(SetupState.Snapshot snapshot) {
        setupSnapshot = snapshot;
        if (setupCardView == null || snapshot == null) {
            return;
        }
        if (initDatabaseButton != null) {
            initDatabaseButton.setVisibility(
                    !importSession.running() &&
                            SetupState.showInitDatabaseAction(snapshot) ?
                            View.VISIBLE : View.GONE);
        }
        boolean needsAttention = snapshot.repairRequired || snapshot.stateError;
        boolean worldStep = SetupState.needsWorldPackage(snapshot);
        // Half-written files of a running import are no fault to report.
        boolean showHome = !importSession.running() &&
                SetupState.showHomeSetupCard(snapshot);
        boolean showSettings = !importSession.running() &&
                SetupState.showSettingsSetupRow(snapshot);
        String title;
        String message;
        String action;
        if (snapshot.repairRequired) {
            title = "Setup needs attention";
            message = "Setup stopped before finishing (" +
                    snapshot.repairCode + "). Existing database and game " +
                    "data were left untouched; repair from Game data.";
            action = "Open repair options";
        } else if (snapshot.stateError) {
            if (SetupState.KIND_NEWER.equals(snapshot.stateKind)) {
                title = "Setup preferences need a newer version";
                message = "Saved setup preferences were written by a " +
                        "different companion version and were left " +
                        "untouched. Existing database and game data are " +
                        "unchanged; install the matching newer APK or " +
                        "continue from Game data.";
            } else if (SetupState.KIND_CORRUPT.equals(
                    snapshot.stateKind)) {
                title = "Setup state needs review";
                message = "Saved setup preferences could not be read. " +
                        "Existing database and game data were left " +
                        "untouched; reset only the setup preferences or " +
                        "continue from Game data.";
            } else {
                title = "Setup preferences need review";
                message = "Saved setup preferences could not be checked " +
                        "safely and were left untouched. Existing " +
                        "database and game data are unchanged; copy " +
                        "diagnostics or continue from Game data.";
            }
            action = "Open Game data";
        } else if (worldStep) {
            ImportFeedback failure = importSession.databaseFailure();
            ImportFeedback.Action step = databaseStep(snapshot);
            title = step == ImportFeedback.Action.WORLD_CONTINUE ?
                    "One step left: finish the server database" :
                    step == ImportFeedback.Action.WORLD_BUNDLED ?
                    "One step left: set up the server database" :
                    "One step left: add the server database";
            message = (failure == null ? "" :
                    "The last import did not succeed.\n" + failure.detail +
                            "\n\n") +
                    (step == ImportFeedback.Action.WORLD_CONTINUE ?
                    "The import was interrupted after " +
                            snapshot.worldUnfinished.doneParts + " of " +
                            snapshot.worldUnfinished.parts + " parts. " +
                            "Continue it here; no file has to be chosen " +
                            "again." :
                    step == ImportFeedback.Action.WORLD_RESTART ?
                    ImportFeedback.START_OVER :
                    step == ImportFeedback.Action.WORLD_BUNDLED ?
                    "The server needs its creatures, quests and items. " +
                            "They are part of this app, so you need no " +
                            "file and no internet. Game data and accounts " +
                            "are not changed." :
                    WorldContent.INCOMPLETE.equals(snapshot.worldBlocker) ?
                    "An earlier import was interrupted. Choose the same " +
                            "database package (.zip) to continue it." :
                    "The server needs its creatures, quests and items. " +
                            "Choose your server database package (.zip). " +
                            "Game data and accounts are not changed.");
            action = step.label;
        } else if (SetupState.PHASE_INCOMPLETE.equals(snapshot.phase)) {
            title = "Continue setup";
            message = "Some setup steps are still missing. Completed database " +
                    "and game data steps are preserved; continue from Game " +
                    "data.";
            action = "Continue setup";
        } else {
            title = "Set up your server data";
            message = "Choose how to prepare game data and initialize the " +
                    "local database. Nothing starts until you press Start, " +
                    "and no default account or credentials are created.";
            action = "Open Game data";
        }
        setupTitleView.setText(title);
        setupMessageView.setText(message);
        setupOpenButton.setText(action);
        setupSkipButton.setVisibility(needsAttention || worldStep ?
                View.GONE : View.VISIBLE);
        setupSkipButton.setEnabled(true);
        boolean repairableState = !snapshot.repairRequired &&
                snapshot.stateError &&
                SetupState.KIND_CORRUPT.equals(snapshot.stateKind);
        setupStateRepairButton.setVisibility(repairableState ?
                View.VISIBLE : View.GONE);
        setupStateRepairButton.setEnabled(repairableState &&
                !setupStateRepairing);
        setSetupActionsEnabled(!setupStateRepairing);
        setupCardView.setContentDescription(title + ". " + message);
        setupCardView.setVisibility(showHome ? View.VISIBLE : View.GONE);
        if (settingsSetupCard != null) {
            String settingsAction = snapshot.stateError &&
                    SetupState.KIND_CORRUPT.equals(snapshot.stateKind) ?
                    "Open setup reset" : action;
            settingsSetupTitleView.setText(title);
            settingsSetupMessageView.setText(message);
            settingsSetupActionButton.setText(settingsAction);
            settingsSetupCard.setContentDescription(title + ". " + message);
            settingsSetupCard.setVisibility(showSettings ?
                    View.VISIBLE : View.GONE);
        }
    }

    /** What the last attempt asked for, or what the saved state needs. */
    private ImportFeedback.Action databaseStep(SetupState.Snapshot snapshot) {
        ImportFeedback failure = importSession.databaseFailure();
        ImportFeedback.Action step = ImportFeedback.databaseStep(snapshot,
                bundledWorld());
        return failure != null && failure.action ==
                ImportFeedback.Action.WORLD_RESTART && step !=
                ImportFeedback.Action.NONE ? failure.action : step;
    }

    private void openHomeSetupAction() {
        if (SetupState.needsWorldPackage(setupSnapshot)) {
            runImportCardAction(databaseStep(setupSnapshot));
        } else {
            showSubscreen("game");
        }
    }

    private void openSettingsSetupAction() {
        SetupState.Snapshot current = setupSnapshot;
        if (SetupState.needsWorldPackage(current)) {
            runImportCardAction(databaseStep(current));
            return;
        }
        if (current != null && current.stateError &&
                SetupState.KIND_CORRUPT.equals(current.stateKind)) {
            switchTab(0);
            return;
        }
        showSubscreen("game");
    }

    private void setSetupActionsEnabled(boolean enabled) {
        if (setupOpenButton != null) {
            setupOpenButton.setEnabled(enabled);
        }
        if (settingsSetupActionButton != null) {
            settingsSetupActionButton.setEnabled(enabled);
        }
    }

    private void skipOnboarding() {
        if (setupSkipButton != null) {
            setupSkipButton.setEnabled(false);
        }
        runSideTask("Skipping setup", () -> {
            try {
                CompanionLayout layout = layout();
                layout.ensureLayout();
                SetupState.Snapshot current = setupSnapshot;
                String route = current == null ? SetupState.ROUTE_NONE :
                        current.route;
                SetupState.markOnboardingSkipped(layout, route);
                SetupState.Snapshot snapshot = SetupState.evaluate(layout);
                setupSnapshot = snapshot;
                postUi(() -> applySetupState(snapshot));
                return "Setup skipped; you can finish from Game data later.";
            } catch (Exception exc) {
                postUi(() -> {
                    if (setupSkipButton != null) {
                        setupSkipButton.setEnabled(true);
                    }
                });
                throw exc;
            }
        });
    }

    private static String repairErrorText(Throwable exc) {
        String message = exc == null ? "" : exc.getMessage();
        if ("SETUP_STATE_FOREIGN_FORMAT".equals(message)) {
            return "saved preferences were written by a different " +
                    "companion version and were left untouched.";
        }
        if ("SETUP_STATE_REPAIR_UNSAFE".equals(message) ||
                "SETUP_STATE_QUARANTINE_UNSAFE".equals(message)) {
            return "the preferences record could not be preserved safely " +
                    "and was left untouched.";
        }
        if ("SETUP_STATE_QUARANTINE_CONFLICT".equals(message)) {
            return "all private quarantine copies are already used and " +
                    "were left untouched.";
        }
        if ("SETUP_STATE_QUARANTINE_FAILED".equals(message)) {
            return "a private copy could not be saved; preferences were " +
                    "left untouched.";
        }
        if ("SETUP_STATE_READ_FAILED".equals(message)) {
            return "saved preferences could not be read and were left " +
                    "untouched.";
        }
        if ("SETUP_STATE_CHANGED".equals(message)) {
            return "setup preferences changed while resetting; check the " +
                    "card and try again.";
        }
        if ("SETUP_STATE_RESET_UNVERIFIED".equals(message)) {
            return "the reset could not be verified; review the current " +
                    "setup card before continuing.";
        }
        if ("SETUP_STATE_CONFLICT".equals(message)) {
            return "saved preferences could not be safely replaced and " +
                    "were left untouched.";
        }
        return "could not save a private copy; existing setup data was " +
                "left untouched.";
    }

    private void confirmRepairSetupState() {
        if (setupStateRepairing) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Reset setup preferences?")
                .setMessage("Saves a private copy of the unreadable " +
                        "preferences, then resets onboarding and route " +
                        "choices. Database, game data, accounts and " +
                        "characters are untouched, and a running server " +
                        "keeps its current configuration until restart.")
                .setNegativeButton("Keep", null)
                .setPositiveButton("Reset preferences", (dialog, which) ->
                        repairSetupState())
                .show();
    }

    private void repairSetupState() {
        if (setupStateRepairing) {
            return;
        }
        setupStateRepairing = true;
        if (setupStateRepairButton != null) {
            setupStateRepairButton.setEnabled(false);
        }
        setSetupActionsEnabled(false);
        runSideTask("Resetting setup preferences", () -> {
            try {
                CompanionLayout layout = layout();
                SetupState.RepairResult result =
                        SetupState.repairCorruptState(layout);
                SetupState.Snapshot snapshot = SetupState.evaluate(layout);
                postUi(() -> endSetupStateRepair(snapshot));
                if (SetupState.OUTCOME_RESET.equals(result.outcome)) {
                    return "Setup preferences reset; existing server data " +
                            "was left untouched.";
                }
                if (SetupState.OUTCOME_MISSING.equals(result.outcome)) {
                    return "No saved setup preferences were found; nothing " +
                            "was reset.";
                }
                return "Saved setup preferences were already readable; " +
                        "nothing was reset.";
            } catch (Exception exc) {
                SetupState.Snapshot refreshed = null;
                try {
                    refreshed = SetupState.evaluate(layout());
                } catch (Exception ignored) {
                }
                final SetupState.Snapshot snapshot = refreshed;
                postUi(() -> endSetupStateRepair(snapshot));
                throw new IOException("Reset failed: " +
                        repairErrorText(exc));
            }
        });
    }

    /** UI thread. Null when the state could not be read either. */
    private void endSetupStateRepair(SetupState.Snapshot snapshot) {
        setupStateRepairing = false;
        if (snapshot == null) {
            setSetupActionsEnabled(true);
        } else {
            setupSnapshot = snapshot;
            applySetupState(snapshot);
        }
        if (setupStateRepairButton != null) {
            setupStateRepairButton.setEnabled(snapshot != null &&
                    SetupState.KIND_CORRUPT.equals(snapshot.stateKind) &&
                    !snapshot.repairRequired);
        }
    }

    @Override
    public void onBackPressed() {
        handleBack();
    }

    void handleBack() {
        if (leavesEditor(this::handleBack)) {
            return;
        }
        String parent = NavigationBack.parent(activeSubscreen);
        if (!parent.isEmpty()) {
            showSubscreen(parent);
            return;
        }
        if (activeSubscreen != null && !activeSubscreen.isEmpty()) {
            int target = NavigationBack.backTarget(activeTab, activeSubscreen,
                    subscreenReturnTab);
            activeSubscreen = "";
            if (target == NavigationBack.NO_TARGET) {
                showTab(0, false);
            } else {
                showTab(target, false);
            }
            return;
        }
        int target = NavigationBack.backTarget(activeTab, activeSubscreen,
                subscreenReturnTab);
        if (target != NavigationBack.NO_TARGET) {
            activeSubscreen = "";
            showTab(target, false);
        }
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        if (batteryNotice != null && batteryNotice.open()) {
            batteryNotice.close();
        }
        if (configEditor != null) {
            configEditor.retain();
        }
        if (characterPage != null) {
            characterPage.retain();
        }
        activityResumed = false;
        stopTemperatureMonitoring();
        importCancelled = true;
        assetsCancelled = true;
        if (!importSession.kept()) {
            // Nothing holds the process, so stop where a resume is safe.
            importSession.cancel();
        }
        importSession.unlisten(this);
        staleTicker.shutdownNow();
        readinessExecutor.shutdown();
        GameServerService.removeListener(this);
        ExtractionService.removeListener(this);
        super.onDestroy();
    }

    private void invalidateDataCoverage() {
        synchronized (dataCoverageLock) {
            dataCoverageFingerprint = "";
            dataCoverageState = DashboardState.COVERAGE_UNCHECKED;
        }
        readinessCache.invalidate();
    }

    private static void appendFileIdentity(StringBuilder out, Path path) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(path,
                    BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile() || attrs.isSymbolicLink()) {
                out.append("x");
                return;
            }
            out.append(attrs.size()).append(':')
                    .append(attrs.lastModifiedTime().toMillis());
        } catch (IOException | SecurityException exc) {
            out.append("missing");
        }
    }

    private String dataFingerprint(CompanionLayout layout) {
        if (layout == null) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        appendFileIdentity(out, layout.gameManifest());
        out.append('|');
        appendFileIdentity(out, layout.gameDataDir().resolve(
                ".loa-game-data-staged.json"));
        out.append('|');
        out.append(Files.exists(layout.gameManifestPending(),
                LinkOption.NOFOLLOW_LINKS) ? "1" : "0");
        return out.toString();
    }

    private String resolveDataCoverage(boolean manifestPresent,
                                       String fingerprint,
                                       boolean readinessOk,
                                       List<StatusSummary.Item> items) {
        String evaluated = DashboardState.coverageFromReadiness(
                manifestPresent, readinessOk, items);
        if (gameDataGaps.any() && manifestPresent) {
            // The server's own checks do not look for these files.
            evaluated = DashboardState.COVERAGE_INCOMPLETE;
        }
        synchronized (dataCoverageLock) {
            if (!manifestPresent) {
                dataCoverageFingerprint = "";
                dataCoverageState = DashboardState.COVERAGE_UNCHECKED;
            } else if (!fingerprint.equals(dataCoverageFingerprint)) {
                dataCoverageFingerprint = fingerprint;
                dataCoverageState = evaluated == null ?
                        DashboardState.COVERAGE_UNCHECKED : evaluated;
            } else if (evaluated != null) {
                dataCoverageState = evaluated;
            }
            return DashboardState.coverageFor(manifestPresent,
                    dataCoverageState);
        }
    }

    private void refreshStaleIndicator() {
        if (destroyed) {
            return;
        }
        long checked = statusCheckedElapsedMillis;
        String base = statusBaseText;
        if (checked <= 0L || base.isEmpty()) {
            return;
        }
        boolean stale = StatusSummary.stale(SystemClock.elapsedRealtime(),
                checked, StatusSummary.DEFAULT_MAX_AGE_MILLIS);
        final String text = stale ?
                "Stale: status result is older than " +
                (StatusSummary.DEFAULT_MAX_AGE_MILLIS / 1000L) +
                "s; Refresh status & readiness before trusting server state.\n" +
                base : base;
        runOnUiThread(() -> {
            if (!destroyed && statusView != null &&
                    !text.contentEquals(statusView.getText())) {
                statusView.setText(text);
            }
        });
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                        PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{
                    Manifest.permission.POST_NOTIFICATIONS},
                    REQUEST_NOTIFICATIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_NOTIFICATIONS &&
                (grantResults == null || grantResults.length == 0 ||
                 grantResults[0] != PackageManager.PERMISSION_GRANTED)) {
            showStatus(ActionNote.done("Notification permission not granted; " +
                    "app status remains visible here and control-service " +
                    "status may only appear in the system task manager."),
                    null);
        }
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(DashboardTheme.BACKGROUND);
        root.setFitsSystemWindows(true);

        root.addView(buildStrip());

        contentHost = new LinearLayout(this);
        contentHost.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams hostParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        contentHost.setLayoutParams(hostParams);
        root.addView(contentHost);

        View navDivider = new View(this);
        navDivider.setBackgroundColor(DashboardTheme.DIVIDER);
        LinearLayout.LayoutParams navDividerParams =
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, dp(1));
        navDivider.setLayoutParams(navDividerParams);
        root.addView(navDivider);

        bottomNav = new LinearLayout(this);
        bottomNav.setOrientation(LinearLayout.HORIZONTAL);
        bottomNav.setBackgroundColor(DashboardTheme.CARD);
        bottomNav.setPadding(dp(4), dp(4), dp(4), dp(4));
        root.addView(bottomNav);

        tabScreens[0] = buildHomeScreen();
        tabScreens[1] = buildAccountsScreen();
        tabScreens[2] = buildPlayerbotsScreen();
        tabScreens[3] = buildSettingsScreen();
        serverConfigScreen = buildServerConfigScreen();
        gameDataScreen = buildGameDataScreen();
        backupsScreen = buildBackupsScreen();
        diagnosticsScreen = buildDiagnosticsScreen();
        advancedScreen = buildAdvancedScreen();
        configEditor = new ConfigEditor(this);
        configListScreen = configEditor.buildList();
        configEditScreen = configEditor.buildEditor();
        networkSettings = new NetworkSettings(this);
        networkScreen = networkSettings.build();
        databasePage = new DatabasePage(this);
        databaseScreen = databasePage.build();
        characterPage = new CharacterPage(this);
        characterScreen = characterPage.build();

        String[] labels = {"Home", "Accounts", "Playerbots", "Settings"};
        String[] glyphs = {"\u2302", "\u263a", "\u25c8", "\u2699"};
        String[] descriptions = {"Home dashboard", "Accounts", "Playerbots",
                "Settings"};
        for (int i = 0; i < 4; i++) {
            final int index = i;
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER);
            item.setPadding(dp(4), dp(6), dp(4), dp(6));
            item.setMinimumHeight(dp(52));
            item.setClickable(true);
            item.setFocusable(true);
            item.setContentDescription(descriptions[i]);
            LinearLayout.LayoutParams itemParams = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            item.setLayoutParams(itemParams);
            TextView icon = textView(glyphs[i], 20f, DashboardTheme.SECONDARY,
                    false);
            icon.setGravity(Gravity.CENTER);
            icon.setContentDescription(descriptions[i] + " icon");
            TextView label = textView(labels[i], 11f, DashboardTheme.SECONDARY,
                    true);
            label.setGravity(Gravity.CENTER);
            item.addView(icon);
            item.addView(label);
            item.setOnClickListener(v -> switchTab(index));
            navItems[i] = item;
            navIcons[i] = icon;
            navLabels[i] = label;
            bottomNav.addView(item);
        }

        setContentView(root);
        layoutBuilt = true;
        showTab(activeTab, false);
        applyResponsiveLayout();
    }

    ScrollView scrollScreen(View content) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(DashboardTheme.BACKGROUND);
        scroll.addView(content);
        return scroll;
    }

    LinearLayout screenBody() {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(18), dp(18), dp(18), dp(24));
        return body;
    }

    GradientDrawable goldFrame() {
        GradientDrawable shape = rounded(DashboardTheme.CARD, 16);
        shape.setStroke(dp(2), DashboardTheme.GOLD);
        return shape;
    }

    /** For the one step a notice is about. */
    Button goldButton(String label, Runnable action) {
        Button button = styledButton(label, true, action);
        button.setTextColor(DashboardTheme.BACKGROUND);
        button.setBackground(rounded(DashboardTheme.GOLD, 14));
        return button;
    }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radiusDp));
        return shape;
    }

    LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(DashboardTheme.CARD, 16));
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        return card;
    }

    void addBlock(LinearLayout parent, View child, int bottomDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        params.setMargins(0, 0, 0, dp(bottomDp));
        child.setLayoutParams(params);
        parent.addView(child);
    }

    TextView textView(String text, float sizeSp, int color,
                              boolean bold) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(sizeSp);
        view.setTextColor(color);
        if (bold) {
            view.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return view;
    }

    private TextView sectionTitle(String text) {
        TextView view = textView(text, 22f, DashboardTheme.HEADER, true);
        return view;
    }

    private LinearLayout headerBlock(String title, String subtitle,
                                     String glyph) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView mark = textView(glyph == null ? "\u25c8" : glyph, 26f,
                DashboardTheme.GOLD, true);
        mark.setPadding(0, 0, dp(12), 0);
        row.addView(mark);
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        titles.setLayoutParams(titleParams);
        titles.addView(textView(title, 24f, DashboardTheme.HEADER, true));
        if (subtitle != null) {
            titles.addView(textView(subtitle, 13f, DashboardTheme.SECONDARY,
                    false));
        }
        row.addView(titles);
        return row;
    }

    LinearLayout subHeader(String title) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        Button back = styledButton("\u2039 Back", false, () -> {
            if (!NavigationBack.parent(activeSubscreen).isEmpty()) {
                handleBack();
                return;
            }
            activeSubscreen = "";
            showTab(subscreenReturnTab, true);
        });
        LinearLayout.LayoutParams backParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        backParams.setMargins(0, 0, dp(12), 0);
        back.setLayoutParams(backParams);
        row.addView(back);
        TextView titleView = textView(title, 22f, DashboardTheme.HEADER, true);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        titleView.setLayoutParams(titleParams);
        row.addView(titleView);
        return row;
    }

    Button styledButton(String label, boolean accent, Runnable action) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(15f);
        button.setTextColor(accent ? DashboardTheme.GOLD :
                DashboardTheme.HEADER);
        button.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable shape = rounded(DashboardTheme.CONTROL, 14);
        shape.setStroke(dp(1), DashboardTheme.DIVIDER);
        button.setBackground(shape);
        button.setPadding(dp(16), dp(12), dp(16), dp(12));
        button.setMinimumHeight(dp(48));
        button.setOnClickListener(v -> {
            ActionSlot slot = actionSlots.get(button);
            if (slot != null && slot.busy()) {
                return;
            }
            lastControl = button;
            action.run();
        });
        return button;
    }

    private void addActionButton(LinearLayout parent, String label,
                                 Runnable action, int bottomDp) {
        Button button = styledButton(label, false, action);
        addBlock(parent, button, bottomDp);
    }

    private void divider(LinearLayout parent) {
        View line = new View(this);
        line.setBackgroundColor(DashboardTheme.DIVIDER);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1));
        params.setMargins(0, dp(12), 0, dp(12));
        line.setLayoutParams(params);
        parent.addView(line);
    }

    private ScrollView buildHomeScreen() {
        LinearLayout body = screenBody();

        LinearLayout header = headerBlock(AppIdentity.title(),
                "Legends of Azeroth \u00b7 5.4.8", "\u25c8");
        TextView gear = textView("\u2699", 24f, DashboardTheme.GOLD, true);
        gear.setMinimumWidth(dp(48));
        gear.setMinimumHeight(dp(48));
        gear.setGravity(Gravity.CENTER);
        gear.setClickable(true);
        gear.setFocusable(true);
        gear.setContentDescription("Open settings");
        gear.setOnClickListener(v -> switchTab(3));
        header.addView(gear);
        addBlock(body, header, 16);

        homeImportCard = new ImportCard(false);
        addBlock(body, homeImportCard.root, 16);

        setupCardView = card();
        setupCardView.setVisibility(View.GONE);
        setupTitleView = textView("Finish setting up", 16f,
                DashboardTheme.HEADER, true);
        setupCardView.addView(setupTitleView);
        setupMessageView = textView("", 13f, DashboardTheme.SECONDARY, false);
        setupMessageView.setPadding(0, dp(4), 0, dp(8));
        setupCardView.addView(setupMessageView);
        LinearLayout setupButtons = new LinearLayout(this);
        setupButtons.setOrientation(LinearLayout.HORIZONTAL);
        setupOpenButton = styledButton("Open Game data", true,
                this::openHomeSetupAction);
        LinearLayout.LayoutParams setupOpenParams =
                new LinearLayout.LayoutParams(0,
                        LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        setupOpenParams.setMargins(0, 0, dp(8), 0);
        setupOpenButton.setLayoutParams(setupOpenParams);
        setupButtons.addView(setupOpenButton);
        setupSkipButton = styledButton("Skip for now", false,
                this::skipOnboarding);
        LinearLayout.LayoutParams setupSkipParams =
                new LinearLayout.LayoutParams(0,
                        LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        setupSkipParams.setMargins(dp(8), 0, 0, 0);
        setupSkipButton.setLayoutParams(setupSkipParams);
        setupButtons.addView(setupSkipButton);
        setupCardView.addView(setupButtons);
        setupStateRepairButton = styledButton("Reset setup preferences",
                false, this::confirmRepairSetupState);
        setupStateRepairButton.setVisibility(View.GONE);
        addBlock(setupCardView, setupStateRepairButton, 0);
        addBlock(body, setupCardView, 16);

        LinearLayout statusCard = card();
        LinearLayout statusTop = new LinearLayout(this);
        statusTop.setOrientation(LinearLayout.HORIZONTAL);
        statusTop.setGravity(Gravity.CENTER_VERTICAL);
        statusDot = textView("\u25cf", 14f, DashboardTheme.SECONDARY, false);
        statusDot.setPadding(0, 0, dp(8), 0);
        statusTop.addView(statusDot);
        statusLabelView = textView("Checking status", 16f,
                DashboardTheme.HEADER, true);
        LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        statusLabelView.setLayoutParams(labelParams);
        statusLabelView.setAccessibilityLiveRegion(
                View.ACCESSIBILITY_LIVE_REGION_POLITE);
        statusTop.addView(statusLabelView);
        realmScopeView = textView("Local realm", 12f,
                DashboardTheme.SECONDARY, false);
        statusTop.addView(realmScopeView);
        statusCard.addView(statusTop);
        staleView = textView("", 12f, DashboardTheme.GOLD, false);
        staleView.setVisibility(View.GONE);
        statusCard.addView(staleView);
        uptimeView = textView("--:--:--", 42f, 0xFFFFFFFF, true);
        uptimeView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        uptimeView.setAccessibilityLiveRegion(
                View.ACCESSIBILITY_LIVE_REGION_NONE);
        statusCard.addView(uptimeView);
        TextView uptimeLabel = textView("Server uptime", 12f,
                DashboardTheme.SECONDARY, false);
        statusCard.addView(uptimeLabel);
        divider(statusCard);

        addServiceRow(statusCard, "Database", true);
        addServiceRow(statusCard, "Authentication", false);
        addServiceRow(statusCard, "World server", false);
        divider(statusCard);
        readinessDetailView = textView("Readiness: Unknown \u00b7 " +
                "Game data unchecked", 12f, DashboardTheme.SECONDARY, false);
        statusCard.addView(readinessDetailView);
        lastErrorView = textView("", 12f, DashboardTheme.GOLD, false);
        lastErrorView.setVisibility(View.GONE);
        statusCard.addView(lastErrorView);
        addBlock(body, statusCard, 16);

        keepRunningCard = card();
        keepRunningCard.setVisibility(View.GONE);
        keepRunningCard.addView(textView(BatteryGuide.KEEP_TITLE, 16f,
                DashboardTheme.HEADER, true));
        keepRunningView = textView("", 13f, DashboardTheme.SECONDARY, false);
        keepRunningView.setPadding(0, dp(4), 0, 0);
        keepRunningCard.addView(keepRunningView);
        addNavButton(keepRunningCard, BatteryGuide.OPEN,
                this::openBatterySettings);
        addBlock(body, keepRunningCard, 16);
        renderKeepRunning();

        metricRowTop = new LinearLayout(this);
        metricRowTop.setOrientation(LinearLayout.HORIZONTAL);
        memoryCard = metricCard("Memory", "\u25a3");
        memoryValue = metricsByCard.get(memoryCard).value;
        memoryUnit = metricsByCard.get(memoryCard).unit;
        memoryDetail = metricsByCard.get(memoryCard).detail;
        temperatureCard = metricCard("Temperature", "\u25c9");
        temperatureValue = metricsByCard.get(temperatureCard).value;
        temperatureUnit = metricsByCard.get(temperatureCard).unit;
        temperatureDetail = metricsByCard.get(temperatureCard).detail;
        metricRowTop.addView(memoryCard);
        metricRowTop.addView(temperatureCard);
        addBlock(body, metricRowTop, 16);

        metricRowBottom = new LinearLayout(this);
        metricRowBottom.setOrientation(LinearLayout.HORIZONTAL);
        playersCard = metricCard("Players", "\u263a");
        playersValue = metricsByCard.get(playersCard).value;
        playersUnit = metricsByCard.get(playersCard).unit;
        playersDetail = metricsByCard.get(playersCard).detail;
        botsCard = metricCard("Active bots", "\u2699");
        botsValue = metricsByCard.get(botsCard).value;
        botsUnit = metricsByCard.get(botsCard).unit;
        botsDetail = metricsByCard.get(botsCard).detail;
        metricRowBottom.addView(playersCard);
        metricRowBottom.addView(botsCard);
        addBlock(body, metricRowBottom, 16);

        dashboardActionButton = styledButton("Checking status...", true,
                this::onDashboardAction);
        dashboardActionButton.setEnabled(false);
        dashboardActionButton.setAlpha(0.55f);
        addBlock(body, dashboardActionButton, 8);
        actionNoteView = textView("Checking the local server state...", 12f,
                DashboardTheme.SECONDARY, false);
        actionNoteView.setAccessibilityLiveRegion(
                View.ACCESSIBILITY_LIVE_REGION_POLITE);
        addBlock(body, actionNoteView, 16);

        firstAccountCard = card();
        firstAccountCard.setVisibility(View.GONE);
        firstAccountCard.addView(textView("Create your first game account",
                16f, DashboardTheme.HEADER, true));
        firstAccountMessageView = textView("", 12f,
                DashboardTheme.SECONDARY, false);
        firstAccountMessageView.setPadding(0, dp(4), 0, dp(8));
        firstAccountCard.addView(firstAccountMessageView);
        LinearLayout firstAccountButtons = new LinearLayout(this);
        firstAccountButtons.setOrientation(LinearLayout.HORIZONTAL);
        Button openAccounts = styledButton("Create first account", true,
                () -> switchTab(1));
        firstAccountButtons.addView(openAccounts);
        firstAccountRetryButton = styledButton("Check again", false,
                this::retryAccountCount);
        firstAccountRetryButton.setVisibility(View.GONE);
        LinearLayout.LayoutParams retryParams = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        retryParams.setMargins(dp(8), 0, 0, 0);
        firstAccountRetryButton.setLayoutParams(retryParams);
        firstAccountButtons.addView(firstAccountRetryButton);
        firstAccountCard.addView(firstAccountButtons);
        firstAccountSkipButton = styledButton("Skip tips", false,
                this::skipAccountGuide);
        addBlock(firstAccountCard, firstAccountSkipButton, 0);
        addBlock(body, firstAccountCard, 16);

        LinearLayout connectionCard = card();
        connectionCardView = connectionCard;
        connectionCardView.setVisibility(View.GONE);
        connectionCard.addView(textView("Connection address", 12f,
                DashboardTheme.SECONDARY, false));
        connectionAddressView = textView(CompanionSettings.address(
                AppFlavor.DEFAULT_AUTH_PORT), 20f,
                DashboardTheme.HEADER, true);
        connectionAddressView.setTypeface(Typeface.MONOSPACE,
                Typeface.BOLD);
        connectionAddressView.setPadding(0, dp(4), 0, dp(8));
        connectionCard.addView(connectionAddressView);
        connectionWarningView = textView("", 13f, DashboardTheme.GOLD, false);
        connectionWarningView.setVisibility(View.GONE);
        connectionCard.addView(connectionWarningView);
        Button copy = styledButton("Copy address", false, () -> {
            copyConnectionAddress();
        });
        connectionCard.addView(copy);
        connectionPortsView = textView("", 13f, DashboardTheme.SECONDARY,
                false);
        connectionPortsView.setPadding(0, dp(8), 0, 0);
        connectionCard.addView(connectionPortsView);
        standardPortsButton = styledButton("Use the standard address", false,
                this::confirmStandardPorts);
        standardPortsButton.setVisibility(View.GONE);
        connectionCard.addView(standardPortsButton);
        connectionScopeView = textView("", 12f, DashboardTheme.SECONDARY,
                false);
        connectionCard.addView(connectionScopeView);
        addBlock(body, connectionCard, 16);

        LinearLayout resultCard = card();
        resultCard.addView(textView("Latest result", 12f,
                DashboardTheme.SECONDARY, false));
        outputView = valueText();
        resultCard.addView(outputView);
        addBlock(body, resultCard, 16);

        return scrollScreen(body);
    }

    private static final class MetricViews {
        final TextView value, unit, detail;
        final String label;
        MetricViews(TextView value, TextView unit, TextView detail, String label) {
            this.value = value;
            this.unit = unit;
            this.detail = detail;
            this.label = label;
        }
    }

    private final java.util.Map<LinearLayout, MetricViews> metricsByCard =
            new java.util.IdentityHashMap<>();

    private LinearLayout metricCard(String label, String glyph) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(DashboardTheme.CARD, 16));
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout labelRow = new LinearLayout(this);
        labelRow.setOrientation(LinearLayout.HORIZONTAL);
        labelRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView icon = textView(glyph, 13f, DashboardTheme.GOLD, false);
        icon.setPadding(0, 0, dp(6), 0);
        labelRow.addView(icon);
        labelRow.addView(textView(label, 12f, DashboardTheme.SECONDARY,
                false));
        card.addView(labelRow);
        LinearLayout valueRow = new LinearLayout(this);
        valueRow.setOrientation(LinearLayout.HORIZONTAL);
        valueRow.setGravity(Gravity.BOTTOM);
        TextView value = textView("\u2014", 28f, 0xFFFFFFFF, true);
        valueRow.addView(value);
        TextView unit = textView("", 12f, DashboardTheme.SECONDARY, false);
        unit.setPadding(dp(6), 0, 0, dp(4));
        valueRow.addView(unit);
        card.addView(valueRow);
        TextView detail = textView("Unavailable", 11f,
                DashboardTheme.SECONDARY, false);
        card.addView(detail);
        metricsByCard.put(card, new MetricViews(value, unit, detail, label));
        return card;
    }

    private void addServiceRow(LinearLayout card, String label,
                               boolean database) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, dp(6));
        TextView name = textView(label, 14f, DashboardTheme.HEADER, false);
        LinearLayout.LayoutParams nameParams = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        name.setLayoutParams(nameParams);
        row.addView(name);
        TextView state = textView("Unknown", 13f,
                DashboardTheme.SECONDARY, false);
        state.setPadding(0, 0, dp(10), 0);
        row.addView(state);
        TextView icon = textView("\u25cb", 16f,
                DashboardTheme.SECONDARY, false);
        icon.setContentDescription("Unknown health");
        row.addView(icon);
        card.addView(row);
        if (database) {
            dbStateView = state;
            dbIconView = icon;
        } else if ("Authentication".equals(label)) {
            authStateView = state;
            authIconView = icon;
        } else {
            worldStateView = state;
            worldIconView = icon;
        }
    }

    private ScrollView buildAccountsScreen() {
        LinearLayout body = screenBody();
        addBlock(body, headerBlock("Accounts", "Local game accounts", "\u263a"),
                16);

        LinearLayout accountCard = card();
        accountCard.addView(textView("Game account (server running)", 16f,
                DashboardTheme.HEADER, true));
        accountUsernameInput = new EditText(this);
        accountUsernameInput.setHint("account_username");
        accountUsernameInput.setSingleLine(true);
        styleInput(accountUsernameInput);
        accountPasswordInput = new EditText(this);
        accountPasswordInput.setHint("account_password");
        accountPasswordInput.setSingleLine(true);
        accountPasswordInput.setInputType(InputType.TYPE_CLASS_TEXT |
                InputType.TYPE_TEXT_VARIATION_PASSWORD);
        styleInput(accountPasswordInput);
        accountCard.addView(labeled(
                "Account username (1-16 letters/digits/underscore)",
                accountUsernameInput));
        accountCard.addView(labeled(
                "Account password (1-16 printable ASCII, spaces allowed)",
                accountPasswordInput));
        TextView accountHelp = valueText();
        accountHelp.setText("Original client limit: 1-16 single-line printable " +
                "ASCII characters. ASCII letters are case-insensitive; spaces " +
                "and symbols are used exactly as entered.\n" +
                "Fresh setup creates no default account or credentials. " +
                "Start the server explicitly, then create your own account " +
                "here and log in manually from the game client.");
        accountCard.addView(accountHelp);
        // Off at every start and after every creation: a choice for one
        // account, never a setting.
        accountGmCheck = new CheckBox(this);
        accountGmCheck.setText("Make this a GM account");
        accountGmCheck.setTextColor(DashboardTheme.HEADER);
        accountGmCheck.setChecked(false);
        accountGmCheck.setSaveEnabled(false);
        accountCard.addView(accountGmCheck);
        accountCard.addView(textView("A GM account has full administrator " +
                "rights in the game: it can use every GM command, for " +
                "example to teleport, create items, and change or ban other " +
                "players. Without this mark the account is a normal player, " +
                "also if you name it admin. Existing accounts are not " +
                "changed.", 12f, DashboardTheme.SECONDARY, false));
        Button create = button("Create game account", () -> {
            final String username = accountUsernameInput.getText().toString();
            final String password = accountPasswordInput.getText().toString();
            try {
                AccountAdmin.normalizeUsername(username);
            } catch (IOException exc) {
                refuseAccountInput(accountUsernameInput, "Enter 1-16 " +
                        "letters, digits or underscores (original client " +
                        "limit).");
                return;
            }
            try {
                AccountAdmin.validatePassword(password);
            } catch (IOException exc) {
                refuseAccountInput(accountPasswordInput, "Enter 1-16 " +
                        "single-line printable ASCII characters; spaces and " +
                        "symbols are allowed.");
                return;
            }
            final boolean gameMaster = accountGmCheck.isChecked();
            runTask("Creating game account", () -> {
                markActivity();
                return createGameAccount(username, password, gameMaster);
            });
        });
        accountCard.addView(create);
        addBlock(body, accountCard, 16);

        LinearLayout characters = card();
        characters.addView(textView("Characters (server stopped)", 16f,
                DashboardTheme.HEADER, true));
        characters.addView(textView("Bring a character from a file into an " +
                "account, or save one as a file.", 13f,
                DashboardTheme.SECONDARY, false));
        addNavButton(characters, "Character Management",
                () -> showSubscreen(CharacterPage.SCREEN));
        addBlock(body, characters, 16);
        return scrollScreen(body);
    }

    private void refuseAccountInput(EditText input, String reason) {
        showProblem(reason);
        input.setError(reason);
        input.requestFocus();
    }

    private ScrollView buildPlayerbotsScreen() {
        LinearLayout body = screenBody();
        addBlock(body, headerBlock("Playerbots", "Live server population", "\u2699"),
                16);

        LinearLayout liveCard = card();
        liveCard.addView(textView("Active now", 12f,
                DashboardTheme.SECONDARY, false));
        playerbotsLiveView = textView("\u2014", 32f, 0xFFFFFFFF, true);
        liveCard.addView(playerbotsLiveView);
        playerbotsLiveDetailView = textView(
                "Measured from online characters flagged as playerbot accounts.",
                12f, DashboardTheme.SECONDARY, false);
        liveCard.addView(playerbotsLiveDetailView);
        addBlock(body, liveCard, 16);

        LinearLayout targetCard = card();
        targetCard.addView(textView("Target", 12f,
                DashboardTheme.SECONDARY, false));
        playerbotsTargetView = textView("50", 28f, DashboardTheme.HEADER,
                true);
        targetCard.addView(playerbotsTargetView);
        targetCard.addView(textView(
                "New installs default to 50 playerbots and remain configurable. " +
                "Existing settings are preserved on upgrades. Live bots are " +
                "counted independently from this target.",
                12f, DashboardTheme.SECONDARY, false));
        LinearLayout.LayoutParams targetButtonGap =
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
        Button configure = styledButton("Configure in server settings",
                false, this::openPlayerbotsTarget);
        configure.setLayoutParams(targetButtonGap);
        targetCard.addView(configure);
        addBlock(body, targetCard, 16);
        return scrollScreen(body);
    }

    private void openPlayerbotsTarget() {
        showSubscreen("server");
        postUi(() -> {
            if (!destroyed && playerbotsInput != null) {
                playerbotsInput.requestFocus();
            }
        });
    }

    private ScrollView buildSettingsScreen() {
        LinearLayout body = screenBody();
        addBlock(body, headerBlock("Settings", "Server and maintenance", "\u2699"),
                16);
        settingsSetupCard = card();
        settingsSetupCard.setVisibility(View.GONE);
        settingsSetupTitleView = textView("Start here", 18f,
                DashboardTheme.HEADER, true);
        settingsSetupCard.addView(settingsSetupTitleView);
        settingsSetupMessageView = textView("", 13f,
                DashboardTheme.SECONDARY, false);
        settingsSetupMessageView.setPadding(0, dp(4), 0, dp(8));
        settingsSetupCard.addView(settingsSetupMessageView);
        settingsSetupActionButton = styledButton("Open Game data", true,
                this::openSettingsSetupAction);
        addBlock(settingsSetupCard, settingsSetupActionButton, 0);
        addBlock(body, settingsSetupCard, 16);
        TextView explicitNote = textView(
                "Server control stays explicit: Start server and Stop server " +
                "are on Home. The app never starts the server automatically " +
                "or signs you in.",
                12f, DashboardTheme.SECONDARY, false);
        addBlock(body, explicitNote, 16);

        LinearLayout destinations = card();
        destinations.addView(textView("Destinations", 16f,
                DashboardTheme.HEADER, true));
        addNavButton(destinations, "Server configuration",
                () -> showSubscreen("server"));
        addNavButton(destinations, "Game data", () -> showSubscreen("game"));
        addNavButton(destinations, "Backups", () -> showSubscreen("backups"));
        addNavButton(destinations, "Character Management",
                () -> showSubscreen(CharacterPage.SCREEN));
        addNavButton(destinations, "Diagnostics",
                () -> showSubscreen("diagnostics"));
        addNavButton(destinations, "Advanced", () -> showSubscreen("advanced"));
        addBlock(body, destinations, 16);

        LinearLayout battery = card();
        battery.addView(textView("Working in the background", 16f,
                DashboardTheme.HEADER, true));
        batteryGuideView = textView("", 13f, DashboardTheme.SECONDARY, false);
        batteryGuideView.setPadding(0, dp(4), 0, 0);
        battery.addView(batteryGuideView);
        addNavButton(battery, BatteryGuide.OPEN, this::openBatterySettings);
        addBlock(body, battery, 16);
        renderBatteryGuide();
        return scrollScreen(body);
    }

    private BatteryGuide.Mode batteryMode() {
        try {
            return BatteryGuide.mode(getSystemService(PowerManager.class)
                            .isIgnoringBatteryOptimizations(getPackageName()),
                    getSystemService(ActivityManager.class)
                            .isBackgroundRestricted());
        } catch (RuntimeException exc) {
            return BatteryGuide.Mode.OPTIMIZED;
        }
    }

    private void renderBatteryGuide() {
        if (batteryGuideView != null) {
            batteryGuideView.setText(BatteryGuide.status(batteryMode()) +
                    "\n\n" + BatteryGuide.advice() + "\n\n" +
                    BatteryGuide.WHILE_PLAYING);
        }
        if (batteryNotice != null && batteryNotice.open()) {
            batteryNotice.refresh(batteryMode());
        }
    }

    /** Only once there is a server that could be ended. */
    private void renderKeepRunning() {
        if (keepRunningCard == null) {
            return;
        }
        SetupState.Snapshot setup = setupSnapshot;
        String text = setup == null || !setup.dbValid ||
                !setup.gameDataValid ? "" : keepRunningText;
        if (!text.contentEquals(keepRunningView.getText())) {
            keepRunningView.setText(text);
        }
        keepRunningCard.setVisibility(text.isEmpty() ? View.GONE :
                View.VISIBLE);
    }

    /** Android's own page for this app; nothing is changed from here. */
    private void openBatterySettings() {
        if (!openAppSettings()) {
            showProblem("This phone did not open the page. " +
                    BatteryGuide.manualSteps());
        }
    }

    boolean openAppSettings() {
        try {
            startActivity(new Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.parse("package:" + getPackageName())));
            return true;
        } catch (RuntimeException exc) {
            return false;
        }
    }

    /**
     * True while the notice is open: nothing has begun, and only its Continue
     * runs {@code next}, which asks again and is let through.
     */
    private boolean askBatteryGuide(boolean interrupted, Runnable next) {
        if (batteryGuideShown) {
            return false;
        }
        if (batteryNotice != null && batteryNotice.open()) {
            return true;
        }
        BatteryGuide.Mode mode = batteryMode();
        boolean seen = false;
        try {
            seen = BatteryGuide.seen(layout());
        } catch (Exception ignored) {
        }
        if (!BatteryGuide.offer(mode, seen, interrupted)) {
            return false;
        }
        batteryNotice = new BatteryNotice(this, mode, () -> {
            batteryGuideShown = true;
            executor.execute(() -> {
                try {
                    BatteryGuide.saveSeen(layout());
                } catch (Exception ignored) {
                    // The advice only comes once more.
                }
            });
            next.run();
        });
        return true;
    }

    void batteryNoticeCancelled() {
        showUi("Nothing was started.");
    }

    private void addNavButton(LinearLayout parent, String label,
                              Runnable action) {
        Button button = styledButton(label, false, action);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        params.setMargins(0, dp(6), 0, 0);
        button.setLayoutParams(params);
        parent.addView(button);
    }

    private ScrollView buildServerConfigScreen() {
        LinearLayout body = screenBody();
        addBlock(body, subHeader("Server configuration"), 16);

        LinearLayout fields = card();
        authPortInput = numberInput("auth_port");
        worldPortInput = numberInput("world_port");
        controlPortInput = numberInput("control_port");
        idleTimeoutInput = numberInput("idle_timeout_seconds");
        batteryStopInput = numberInput("battery_stop_percent");
        batteryStartInput = numberInput("battery_start_min_percent");
        playerbotsInput = numberInput("playerbots_bots");
        powerSaveStopCheck = new CheckBox(this);
        powerSaveStopCheck.setText("Stop gracefully on battery saver");
        powerSaveStopCheck.setTextColor(DashboardTheme.HEADER);
        fields.addView(labeled("Playerbots target (0 disables)",
                playerbotsInput));
        fields.addView(powerSaveStopCheck);
        fields.addView(labeled("Stop below battery % (0 disables)",
                batteryStopInput));
        fields.addView(labeled("Do not restart below battery % (0 disables)",
                batteryStartInput));
        TextView advancedLabel = textView("Advanced", 14f,
                DashboardTheme.HEADER, true);
        advancedLabel.setPadding(0, dp(10), 0, 0);
        fields.addView(advancedLabel);
        fields.addView(labeled("Auth port", authPortInput));
        fields.addView(labeled("World port", worldPortInput));
        fields.addView(labeled("Control port (loopback)", controlPortInput));
        fields.addView(labeled("Idle stop seconds (0 disables)", idleTimeoutInput));
        addBlock(body, fields, 16);

        Button save = styledButton("Save settings", false, () -> {
            final String auth = authPortInput.getText().toString();
            final String world = worldPortInput.getText().toString();
            final String control = controlPortInput.getText().toString();
            final String idle = idleTimeoutInput.getText().toString();
            final String batteryStop = batteryStopInput.getText().toString();
            final String batteryStart = batteryStartInput.getText().toString();
            final String bots = playerbotsInput.getText().toString();
            final boolean powerStop = powerSaveStopCheck.isChecked();
            runTask("Saving settings", () -> {
                markActivity();
                return saveSettings(auth, world, control, idle, batteryStop,
                        batteryStart, bots, powerStop);
            });
        });
        addBlock(body, save, 12);
        Button refresh = styledButton("Reload saved values", false,
                () -> runSideTask("Loading settings", () -> {
                    markActivity();
                    final CompanionSettings settings = loadSettings();
                    postUi(() -> applySettingsFields(settings));
                    return "Settings loaded";
                }));
        addBlock(body, refresh, 12);
        return scrollScreen(body);
    }

    private ScrollView buildGameDataScreen() {
        LinearLayout body = screenBody();
        addBlock(body, subHeader("Game data"), 16);

        gameImportCard = new ImportCard(true);
        addBlock(body, gameImportCard.root, 16);

        gapsCard = card();
        gapsCard.addView(textView("This game data is incomplete", 16f,
                DashboardTheme.GOLD, true));
        gapsView = textView(gameDataGaps.text(), 13f, DashboardTheme.HEADER,
                false);
        gapsCard.addView(gapsView);
        gapsCard.setVisibility(gameDataGaps.any() ? View.VISIBLE :
                View.GONE);
        addBlock(body, gapsCard, 16);

        LinearLayout routeCard = card();
        routeCard.addView(textView("Choose how to prepare game data", 16f,
                DashboardTheme.HEADER, true));
        routeCard.addView(textView(
                "Route 1 - Import existing server data. Select a folder that " +
                "already contains DBC/DB2, Maps, VMaps and MMaps. Verified " +
                "files are reused; the app explains exactly which missing or " +
                "incompatible files need replacement or regeneration.",
                12f, DashboardTheme.SECONDARY, false));
        importStartButtons.add(addCardButton(routeCard,
                "Import existing server data",
                () -> chooseGameDataFolderForRoute(SetupState.ROUTE_IMPORT)));
        routeCard.addView(textView(
                "Route 2 - Generate from original MoP 5.4.8 build 18414 " +
                "folder. Select the local original game folder read-only. " +
                "The app validates build, locale and patch chain, then " +
                "extracts DBC/DB2, Maps, VMaps and MMaps on this device. " +
                "One-time work; use a charger and keep the phone cool. " +
                "It can continue in the background and resume after " +
                "interruption.",
                12f, DashboardTheme.SECONDARY, false));
        importStartButtons.add(addCardButton(routeCard,
                "Generate from MoP 5.4.8 folder",
                () -> chooseGameDataFolderForRoute(
                        SetupState.ROUTE_EXTRACT)));
        sourceCheckView = textView("", 12f,
                DashboardTheme.SECONDARY, false);
        sourceCheckView.setAccessibilityLiveRegion(
                View.ACCESSIBILITY_LIVE_REGION_POLITE);
        sourceCheckView.setPadding(0, dp(8), 0, 0);
        routeCard.addView(sourceCheckView);
        sourceCheckRetryButton = styledButton("Retry original folder check",
                false, this::retryOriginalSourceCheck);
        sourceCheckRetryButton.setVisibility(View.GONE);
        addBlock(routeCard, sourceCheckRetryButton, 8);
        gameDataStorageView = textView(
                "Checking free space...", 12f,
                DashboardTheme.SECONDARY, false);
        gameDataStorageView.setPadding(0, dp(8), 0, 0);
        routeCard.addView(gameDataStorageView);
        addBlock(body, routeCard, 16);

        LinearLayout gameCard = card();
        gameCard.addView(textView("Preparation progress", 16f,
                DashboardTheme.HEADER, true));
        gameCard.addView(textView(
                "Originals stay read-only. Nothing is overwritten; completed " +
                "stages and verified units are preserved for resume.",
                12f, DashboardTheme.SECONDARY, false));
        extractionStatusView = textView("", 12f,
                DashboardTheme.SECONDARY, false);
        extractionStatusView.setContentDescription(
                "On-phone DBC/maps/VMaps/MMaps extraction status");
        // Read out when it changes; the numbers below change all the time.
        extractionStatusView.setAccessibilityLiveRegion(
                View.ACCESSIBILITY_LIVE_REGION_POLITE);
        gameCard.addView(extractionStatusView);
        extractionProgressView = textView("", 12f,
                DashboardTheme.SECONDARY, false);
        gameCard.addView(extractionProgressView);
        extractionProgressBar = new ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal);
        extractionProgressBar.setMax(100);
        extractionProgressBar.setVisibility(View.GONE);
        gameCard.addView(extractionProgressBar);
        extractionButton = styledButton("Extract game data on phone",
                true, this::onExtractionAction);
        addBlock(gameCard, extractionButton, 8);
        extractionPauseButton = styledButton("Pause extraction", false,
                this::pauseExtraction);
        extractionPauseButton.setVisibility(View.GONE);
        addBlock(gameCard, extractionPauseButton, 8);
        extractionCancelButton = styledButton("Cancel extraction", false,
                this::confirmCancelExtraction);
        extractionCancelButton.setVisibility(View.GONE);
        addBlock(gameCard, extractionCancelButton, 8);
        applyExtractionAvailability(extractionAvailability);
        importStartButtons.add(addCardButton(gameCard,
                "Resume previous import", this::startResumeImport));
        dataView = valueText();
        gameCard.addView(dataView);
        addBlock(body, gameCard, 16);

        LinearLayout healthCard = card();
        healthCard.addView(textView("Check and repair game data", 16f,
                DashboardTheme.HEADER, true));
        healthCard.addView(textView(
                "Checks each table, map, collision and movement file against " +
                "the staged manifest. Ready files are reused; missing, " +
                "damaged, wrong-version and extra files are listed by " +
                "category before any repair changes data.",
                12f, DashboardTheme.SECONDARY, false));
        gameDataHealthView = valueText();
        healthCard.addView(gameDataHealthView);
        addCardButton(healthCard, "Check game data", () -> runTask(
                "Checking game data",
                () -> { markActivity(); return checkGameData(); }));
        gameRepairButton = styledButton("Repair missing items", false,
                this::chooseRepairSource);
        addBlock(healthCard, gameRepairButton, 8);
        addCardButton(healthCard, "Copy game data to a folder",
                this::chooseCopyFolder);
        addBlock(body, healthCard, 16);

        LinearLayout databaseCard = card();
        databaseCard.addView(textView("Database", 16f,
                DashboardTheme.HEADER, true));
        initDatabaseButton = styledButton("Initialize database", false,
                this::confirmInitDatabase);
        initDatabaseButton.setVisibility(View.GONE);
        addBlock(databaseCard, initDatabaseButton, 8);
        addCardButton(databaseCard, "Import server database package (.zip)",
                this::confirmDatabasePackage);
        addBlock(body, databaseCard, 16);
        return scrollScreen(body);
    }

    private ScrollView buildBackupsScreen() {
        LinearLayout body = screenBody();
        addBlock(body, subHeader("Backups"), 16);
        transferImportCard = new ImportCard(true);
        addBlock(body, transferImportCard.root, 16);
        LinearLayout backups = card();
        backups.addView(textView("Offline backups (stop server first)", 16f,
                DashboardTheme.HEADER, true));
        addCardButton(backups, "Backup now", () -> runTask("Creating backup",
                () -> { markActivity(); return createBackup(); }));
        addCardButton(backups, "Refresh backup list", () -> runSideTask(
                "Reading backups",
                () -> { markActivity(); return refreshBackupList(); }));
        backupView = valueText();
        backups.addView(backupView);
        addCardButton(backups, "Restore latest backup",
                this::confirmRestoreLatest);
        addCardButton(backups, "Export latest backup", this::startExportLatest);
        addBlock(body, backups, 16);

        LinearLayout transfer = card();
        transfer.addView(textView("Move from another device", 16f,
                DashboardTheme.HEADER, true));
        transfer.addView(textView("On the other device: Backup now, then " +
                "Export latest backup. Copy the ZIP to this phone and choose " +
                "it here. Its accounts, characters and bots replace the ones " +
                "on this device after you confirm. Game data and settings of " +
                "this device stay.", 14f, DashboardTheme.HEADER, false));
        importStartButtons.add(addCardButton(transfer,
                "Choose backup from another device",
                this::chooseTransferBackup));
        transferDiscardButton = addCardButton(transfer,
                "Discard the unpacked backup", () -> runTask(
                        "Discarding the unpacked backup",
                        () -> { markActivity(); return discardTransfer(); }));
        transferDiscardButton.setVisibility(View.GONE);
        addBlock(body, transfer, 16);
        return scrollScreen(body);
    }

    private ScrollView buildDiagnosticsScreen() {
        LinearLayout body = screenBody();
        addBlock(body, subHeader("Diagnostics"), 16);
        LinearLayout statusCard = card();
        statusCard.addView(textView("Server status", 16f,
                DashboardTheme.HEADER, true));
        statusView = valueText();
        statusCard.addView(statusView);
        readinessView = valueText();
        statusCard.addView(readinessView);
        addCardButton(statusCard, "Refresh status & readiness",
                () -> runSideTask("Refreshing status",
                        () -> { markActivity(); return refreshStatusAndReadiness(); }));
        addBlock(body, statusCard, 16);

        LinearLayout problemCard = card();
        problemCard.addView(textView("Last server problem", 16f,
                DashboardTheme.HEADER, true));
        problemView = valueText();
        problemCard.addView(problemView);
        addBlock(body, problemCard, 16);

        LinearLayout extractionCard = card();
        extractionCard.addView(textView("Game data extraction", 16f,
                DashboardTheme.HEADER, true));
        extractionDetailView = valueText();
        extractionDetailView.setText(NO_EXTRACTION);
        extractionCard.addView(extractionDetailView);
        addBlock(body, extractionCard, 16);

        LinearLayout diagCard = card();
        diagCard.addView(textView("Redacted diagnostics", 16f,
                DashboardTheme.HEADER, true));
        diagCard.addView(textView(
                "Copies redacted status and settings summary. Secrets, tokens, " +
                "logs and pairing codes are never included.",
                12f, DashboardTheme.SECONDARY, false));
        addCardButton(diagCard, "Copy redacted diagnostics",
                () -> runSideTask("Building diagnostics",
                        () -> { markActivity(); return copyDiagnostics(); }));
        addBlock(body, diagCard, 16);
        return scrollScreen(body);
    }

    private ScrollView buildAdvancedScreen() {
        LinearLayout body = screenBody();
        addBlock(body, subHeader("Advanced"), 16);
        LinearLayout controlCard = card();
        controlCard.addView(textView("Control service", 16f,
                DashboardTheme.HEADER, true));
        addCardButton(controlCard, "Start control service",
                this::startControlService);
        addCardButton(controlCard, "Stop control service", () -> {
            markActivityAsync();
            stopService(new Intent(this, CompanionService.class));
            showUi("Control service stop requested; backend runtime is kept");
        });
        addCardButton(controlCard, "Generate pairing code",
                () -> runSideTask("Generating pairing code",
                        () -> { markActivity(); return generatePairing(); }));
        addCardButton(controlCard, "Refresh paired clients", () -> runSideTask(
                "Reading paired clients",
                () -> { markActivity(); return pairedClientsSummary(); }));
        pairingView = valueText();
        controlCard.addView(pairingView);
        clientsView = valueText();
        controlCard.addView(clientsView);
        addCardButton(controlCard, "Revoke all paired clients",
                this::confirmRevokeAll);
        addBlock(body, controlCard, 16);

        LinearLayout gameToolsCard = card();
        gameToolsCard.addView(textView("Game-data tools", 16f,
                DashboardTheme.HEADER, true));
        gameToolsCard.addView(textView(
                "Manual folder and verification controls used only when " +
                "recovering an interrupted preparation or troubleshooting.",
                12f, DashboardTheme.SECONDARY, false));
        addCardButton(gameToolsCard, "Select game-data folder",
                () -> openTreePicker(SetupState.ROUTE_IMPORT));
        addCardButton(gameToolsCard, "Prepare runtime assets", () -> runTask(
                "Preparing runtime assets",
                () -> { markActivity(); return ensureRuntimeAssets(); }));
        addCardButton(gameToolsCard, "Verify staged game data", () -> runTask(
                "Verifying game data",
                () -> { markActivity(); return verifyStagedData(); }));
        addCardButton(gameToolsCard,
                "Cancel import / asset preparation", () -> {
                    importCancelled = true;
                    assetsCancelled = true;
                    ImportFeedback view = importSession.running() ?
                            importSession.view(
                                    SystemClock.elapsedRealtime()) : null;
                    importSession.cancel();
                    showUi(view != null && view.action !=
                            ImportFeedback.Action.CANCEL ?
                            "This step cannot be cancelled any more" :
                            "Cancellation requested");
                });
        addBlock(body, gameToolsCard, 16);

        LinearLayout filesCard = card();
        filesCard.addView(textView("Server Config Files", 16f,
                DashboardTheme.HEADER, true));
        filesCard.addView(textView("Edit authserver.conf and " +
                "worldserver.conf as text. " + ConfigEditor.WARNING, 12f,
                DashboardTheme.SECONDARY, false));
        addNavButton(filesCard, "Server Config Files",
                () -> showSubscreen(ConfigEditor.LIST));
        addBlock(body, filesCard, 16);

        LinearLayout networkCard = card();
        networkCard.addView(textView("Realm Network Settings", 16f,
                DashboardTheme.HEADER, true));
        networkCard.addView(textView("Play on this phone only, or let other " +
                "devices in your own Wi-Fi join.", 12f,
                DashboardTheme.SECONDARY, false));
        addNavButton(networkCard, "Realm Network Settings",
                () -> showSubscreen(NetworkSettings.SCREEN));
        addBlock(body, networkCard, 16);

        LinearLayout databaseCard = card();
        databaseCard.addView(textView("Database Access", 16f,
                DashboardTheme.HEADER, true));
        databaseCard.addView(textView("For experienced users: how the " +
                "database can be reached, and why SQL programs cannot " +
                "connect.", 12f, DashboardTheme.SECONDARY, false));
        addNavButton(databaseCard, "Database Access",
                () -> showSubscreen(DatabasePage.SCREEN));
        addBlock(body, databaseCard, 16);

        LinearLayout lifecycleCard = card();
        lifecycleCard.addView(textView("Lifecycle", 16f,
                DashboardTheme.HEADER, true));
        addCardButton(lifecycleCard, "Close screen, keep server running",
                this::finishAndRemoveTask);
        addBlock(body, lifecycleCard, 16);
        return scrollScreen(body);
    }

    Button addCardButton(LinearLayout parent, String label,
                                 Runnable action) {
        Button button = styledButton(label, false, action);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        params.setMargins(0, dp(8), 0, 0);
        button.setLayoutParams(params);
        parent.addView(button);
        return button;
    }

    /** True while unsaved text of the editor is asked about. */
    private boolean leavesEditor(Runnable next) {
        return ConfigEditor.EDIT.equals(activeSubscreen) &&
                configEditor.asksBefore(next);
    }

    private void switchTab(int tab) {
        if (leavesEditor(() -> switchTab(tab))) {
            return;
        }
        activeSubscreen = "";
        showTab(tab, true);
    }

    private void showTab(int tab, boolean refresh) {
        if (!layoutBuilt || tab < 0 || tab > 3) {
            return;
        }
        activeTab = tab;
        contentHost.removeAllViews();
        contentHost.addView(tabScreens[tab]);
        updateNavColors();
        contentHost.post(this::renderStrip);
        if (refresh && (tab == 0 || tab == 2)) {
            requestStatusRefresh();
        }
    }

    void showSubscreen(String name) {
        if (!layoutBuilt) {
            return;
        }
        if (activeSubscreen.isEmpty()) {
            subscreenReturnTab = activeTab;
        }
        View screen;
        if ("server".equals(name)) {
            screen = serverConfigScreen;
            activeTab = 3;
        } else if ("game".equals(name)) {
            screen = gameDataScreen;
            activeTab = 3;
        } else if ("backups".equals(name)) {
            screen = backupsScreen;
            activeTab = 3;
        } else if ("diagnostics".equals(name)) {
            screen = diagnosticsScreen;
            activeTab = 3;
        } else if ("advanced".equals(name)) {
            screen = advancedScreen;
            activeTab = 3;
        } else if (ConfigEditor.LIST.equals(name) ||
                ConfigEditor.EDIT.equals(name)) {
            boolean edit = ConfigEditor.EDIT.equals(name) &&
                    configEditor.hasFile();
            name = edit ? ConfigEditor.EDIT : ConfigEditor.LIST;
            screen = edit ? configEditScreen : configListScreen;
            configEditor.refresh();
            configEditor.serverState(!GameServerService.isActive() &&
                    !GameServerService.isActionPending());
            activeTab = 3;
        } else if (NetworkSettings.SCREEN.equals(name)) {
            screen = networkScreen;
            networkSettings.refresh();
            activeTab = 3;
        } else if (DatabasePage.SCREEN.equals(name)) {
            screen = databaseScreen;
            databasePage.refresh();
            activeTab = 3;
        } else if (CharacterPage.SCREEN.equals(name)) {
            screen = characterScreen;
            characterPage.refresh();
            // Opened from the accounts it stays there.
            activeTab = subscreenReturnTab == 1 ? 1 : 3;
        } else {
            return;
        }
        activeSubscreen = name;
        contentHost.removeAllViews();
        contentHost.addView(screen);
        updateNavColors();
        contentHost.post(this::renderStrip);
    }

    private void updateNavColors() {
        int[] labels = {0, 1, 2, 3};
        for (int i = 0; i < labels.length; i++) {
            boolean active = activeTab == i;
            int color = active ? DashboardTheme.GOLD : DashboardTheme.SECONDARY;
            navIcons[i].setTextColor(color);
            navLabels[i].setTextColor(color);
            navItems[i].setSelected(active);
        }
    }

    private String screenKey() {
        return activeSubscreen.isEmpty() ? "tab:" + activeTab :
                "sub:" + activeSubscreen;
    }

    private void restoreScreen(String key) {
        if (key == null) {
            return;
        }
        if (key.startsWith("tab:")) {
            try {
                int tab = Integer.parseInt(key.substring(4));
                if (tab >= 0 && tab <= 3) {
                    showTab(tab, false);
                }
            } catch (NumberFormatException ignored) {
            }
        } else if (key.startsWith("sub:")) {
            subscreenReturnTab = 3;
            showSubscreen(key.substring(4));
        }
    }

    private void applyResponsiveLayout() {
        if (!layoutBuilt || metricRowTop == null) {
            return;
        }
        Configuration config = getResources().getConfiguration();
        int widthDp = config.screenWidthDp;
        boolean single = (widthDp > 0 && widthDp < 340) ||
                config.fontScale >= 1.8f;
        setMetricRow(metricRowTop, single);
        setMetricRow(metricRowBottom, single);
    }

    private void setMetricRow(LinearLayout row, boolean single) {
        if (row == null || row.getChildCount() < 2) {
            return;
        }
        row.setOrientation(single ? LinearLayout.VERTICAL :
                LinearLayout.HORIZONTAL);
        for (int i = 0; i < 2; i++) {
            View child = row.getChildAt(i);
            LinearLayout.LayoutParams params;
            if (single) {
                params = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
                params.setMargins(0, 0, 0, i == 0 ? dp(16) : 0);
            } else {
                params = new LinearLayout.LayoutParams(0,
                        LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                params.setMargins(i == 0 ? 0 : dp(8), 0,
                        i == 0 ? dp(8) : 0, 0);
            }
            child.setLayoutParams(params);
        }
    }

    void styleInput(EditText input) {
        input.setTextColor(DashboardTheme.HEADER);
        input.setHintTextColor(DashboardTheme.SECONDARY);
        GradientDrawable background = rounded(DashboardTheme.CONTROL, 10);
        background.setStroke(dp(1), DashboardTheme.SECONDARY);
        input.setBackground(background);
        input.setMinimumHeight(dp(48));
        input.setPadding(dp(12), dp(10), dp(12), dp(10));
    }

    private void onDashboardAction() {
        DashboardState current = dashboard;
        if (serverActionPending) {
            return;
        }
        if (current == null) {
            requestDashboardRefresh();
            return;
        }
        DashboardState now = current.atElapsedRealtime(
                SystemClock.elapsedRealtime());
        if (DashboardState.ACTION_RECHECK.equals(now.actionKind)) {
            requestDashboardRefresh();
            return;
        }
        if (DashboardState.ACTION_BUSY.equals(now.actionKind) ||
                !now.actionEnabled) {
            return;
        }
        if (DashboardState.ACTION_RECOVER.equals(now.actionKind)) {
            // Cut off while starting or stopping, it never ran: this is a
            // start the owner asks for, not a restart of a running server.
            serverAction(true, false, !ServerLifecycle
                    .isPendingPersistedState(now.persistedState));
            return;
        }
        if (DashboardState.ACTION_STOP.equals(now.actionKind)) {
            confirmStopServer();
            return;
        }
        serverAction(true);
    }

    private void confirmStopServer() {
        new AlertDialog.Builder(this)
                .setTitle("Stop server safely")
                .setMessage("Stop the local server? Players will be " +
                        "disconnected and the database will shut down " +
                        "gracefully.")
                .setPositiveButton("Stop safely", (dialog, which) ->
                        serverAction(false))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void copyConnectionAddress() {
        copyText("Connection address", connectionAddressView == null ?
                "" : connectionAddressView.getText().toString());
    }

    void copyText(String label, String text) {
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        if (text.isEmpty() || clipboard == null) {
            showProblem("The address could not be copied. Try again in a " +
                    "moment.");
            return;
        }
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text));
        showUi(label + " copied");
    }

    private void requestDashboardRefresh() {
        requestDashboardRefresh(true);
    }

    private void requestStatusRefresh() {
        requestDashboardRefresh(false);
    }

    private void requestDashboardRefresh(boolean fullReadiness) {
        synchronized (dashboardRefreshLock) {
            if (destroyed) {
                return;
            }
            if (fullReadiness) {
                dashboardFullReadinessQueued = true;
            }
            if (dashboardRefreshing) {
                dashboardRefreshQueued = true;
                return;
            }
            dashboardRefreshing = true;
        }
        try {
            executor.execute(() -> {
                if (destroyed) {
                    synchronized (dashboardRefreshLock) {
                        dashboardRefreshQueued = false;
                        dashboardFullReadinessQueued = false;
                        dashboardRefreshing = false;
                    }
                    return;
                }
                for (;;) {
                    boolean fullNow;
                    synchronized (dashboardRefreshLock) {
                        fullNow = dashboardFullReadinessQueued;
                        dashboardFullReadinessQueued = false;
                    }
                    try {
                        markActivity();
                        refreshDashboard(fullNow);
                    } catch (Exception exc) {
                        String message = safeMessage(exc);
                        String hint = FailureHints.hintFromMessage(message);
                        showStatus(ActionNote.problem("Refresh failed: " +
                                message + (hint.isEmpty() ? "" :
                                "\nHint: " + hint)), null);
                    }
                    boolean again;
                    synchronized (dashboardRefreshLock) {
                        lastRefreshDoneElapsed =
                                SystemClock.elapsedRealtime();
                        if (destroyed) {
                            dashboardRefreshQueued = false;
                            dashboardFullReadinessQueued = false;
                            dashboardRefreshing = false;
                            return;
                        }
                        again = dashboardRefreshQueued;
                        dashboardRefreshQueued = false;
                        if (!again) {
                            dashboardRefreshing = false;
                            return;
                        }
                    }
                }
            });
        } catch (RejectedExecutionException exc) {
            synchronized (dashboardRefreshLock) {
                dashboardRefreshing = false;
                dashboardRefreshQueued = false;
                dashboardFullReadinessQueued = false;
            }
        }
    }

    private void tickDashboard() {
        if (destroyed) {
            return;
        }
        long actionStarted = serverActionStartedMillis;
        if (serverActionPending && !GameServerService.isActionPending() &&
                actionStarted > 0L &&
                SystemClock.elapsedRealtime() - actionStarted >
                        SERVICE_ANSWER_MILLIS) {
            // The service is done, only its answer did not get here. What
            // the server does is read anew instead of guessed.
            serverActionPending = false;
            serverActionRecovery = false;
            serverActionStartedMillis = 0L;
            showStatus(ActionNote.done("The server action has ended. The " +
                    "server card shows the present state."), actionNoteView);
            postUi(this::applyPendingActionUi);
            requestDashboardRefresh();
        }
        final DashboardState current = dashboard;
        final long nowElapsed = SystemClock.elapsedRealtime();
        if (current != null) {
            final DashboardState refreshed =
                    current.atElapsedRealtime(nowElapsed);
            final String uptime = refreshed.uptimeTextAt(nowElapsed);
            final boolean rerender = refreshed.stale != current.stale ||
                    refreshed.statusStale != current.statusStale ||
                    refreshed.readingsStale != current.readingsStale ||
                    refreshed.observedExpired != current.observedExpired ||
                    (refreshed.observedExpired &&
                            refreshed.staleAgeSeconds !=
                                    current.staleAgeSeconds);
            postUi(() -> {
                if (destroyed || dashboard != current) {
                    return;
                }
                if (rerender) {
                    dashboard = refreshed;
                    applyDashboardState(refreshed);
                }
                if (uptimeView != null && refreshed.uptimeAvailable) {
                    uptimeView.setText(uptime);
                }
            });
        }
        if (activityResumed && activeSubscreen.isEmpty() &&
                (activeTab == 0 || activeTab == 2) &&
                !dashboardRefreshing) {
            long done = lastRefreshDoneElapsed;
            if (current == null || done <= 0L ||
                    nowElapsed - done >= DASHBOARD_POLL_MILLIS) {
                requestStatusRefresh();
            }
        }
    }

    private void updateStaleView(boolean stale, long ageSeconds) {
        if (staleView == null) {
            return;
        }
        if (stale) {
            String text = DashboardState.ageNote(true, ageSeconds,
                    dashboardRefreshing);
            if (!text.contentEquals(staleView.getText())) {
                staleView.setText(text);
            }
            staleView.setVisibility(View.VISIBLE);
        } else {
            if (staleView.getText().length() > 0) {
                staleView.setText("");
            }
            staleView.setVisibility(View.GONE);
        }
    }

    private void applyDashboardState(DashboardState state) {
        dashboard = state;
        if (statusLabelView == null) {
            return;
        }
        applyServerState(state);
        uptimeView.setText(state.uptimeText);
        updateStaleView(state.observedExpired, state.staleAgeSeconds);
        readinessDetailView.setText("Readiness: " + state.readinessText +
                " \u00b7 " + state.coverageText);
        // Neither Start nor Recover can work before the server database is
        // there; the card above names that step.
        boolean databaseFirst = !recoveryRunning() &&
                SetupState.needsWorldPackage(setupSnapshot);
        String errorNotice = databaseFirst ? "" : state.recoveryMessage;
        if (!databaseFirst && errorNotice.isEmpty() &&
                !state.lastError.isEmpty()) {
            errorNotice = state.lastErrorHistorical ?
                    FailureHints.historicalMessage(state.lastError) :
                    FailureHints.userMessage(state.lastError);
        }
        if (errorNotice.isEmpty()) {
            lastErrorView.setText("");
            lastErrorView.setVisibility(View.GONE);
        } else {
            lastErrorView.setText(errorNotice);
            lastErrorView.setVisibility(View.VISIBLE);
        }
        applyReading(memoryCard, memoryValue, memoryUnit, memoryDetail,
                state.memory);
        applyReading(temperatureCard, temperatureValue, temperatureUnit,
                temperatureDetail, state.temperature);
        applyReading(playersCard, playersValue, playersUnit, playersDetail,
                state.players);
        applyReading(botsCard, botsValue, botsUnit, botsDetail,
                state.activeBots);
        boolean pending = serverActionPending || GameServerService.isActionPending();
        String actionLabel = state.actionLabel;
        if (pending) {
            actionLabel = pendingActionText();
        }
        dashboardActionButton.setText(actionLabel);
        dashboardActionButton.setContentDescription(actionLabel +
                (pending ? " - waiting for the foreground service result" :
                        " - " + state.actionNote));
        boolean actionEnabled = state.actionEnabled && !pending;
        dashboardActionButton.setEnabled(actionEnabled);
        dashboardActionButton.setAlpha(actionEnabled ? 1.0f : 0.55f);
        String pendingNote = !pending ? "" :
                (state.recoveryMessage.isEmpty() ? recoveryNoticeText() :
                        state.recoveryMessage);
        if (pending && !state.loadingNote.isEmpty()) {
            pendingNote = pendingNote.isEmpty() ? state.loadingNote :
                    pendingNote + "\n" + state.loadingNote;
        }
        String idleNote = databaseFirst ? "The server can start as soon as " +
                "its database is imported. See the step above." :
                state.actionNote;
        boolean showFailure = !pending && !startFailureNotice.isEmpty() &&
                !DashboardState.PROCESS_RUNNING.equals(state.process) &&
                !DashboardState.PROCESS_STARTING.equals(state.process) &&
                !DashboardState.PROCESS_STOPPING.equals(state.process);
        setActionNote(pending ?
                (!pendingNote.isEmpty() ? pendingNote :
                        (serverActionAttach ?
                        "Attaching to the running local server. Waiting for the foreground service result..." :
                        (serverActionStart ?
                        "Starting the local server. Waiting for the foreground service result..." :
                        "Stopping safely. Waiting for the foreground service result..."))) :
                (showFailure ? startFailureNotice + "\n" + idleNote :
                        idleNote), showFailure);
        connectionAddressView.setText(connectionAddress);
        if (playerbotsLiveView != null) {
            if (state.activeBots.available) {
                playerbotsLiveView.setText(state.activeBots.value + " " +
                        state.activeBots.unit);
                playerbotsLiveDetailView.setText(
                        "Measured from online characters flagged as " +
                        "playerbot accounts" +
                        (state.activeBots.stale ?
                        " \u00b7 stale " +
                        DashboardState.formatAge(
                                state.activeBots.ageSeconds) : ""));
            } else {
                playerbotsLiveView.setText("\u2014");
                playerbotsLiveDetailView.setText(
                        "Unavailable while the database is not running.");
            }
            playerbotsTargetView.setText(
                    Integer.toString(state.configuredBots));
        }
        boolean verifiedReady = state.identityVerified && !state.stale &&
                !state.checking &&
                DashboardState.PROCESS_RUNNING.equals(state.process) &&
                DashboardState.READINESS_READY.equals(state.readiness);
        if (connectionCardView != null) {
            connectionCardView.setVisibility(verifiedReady ?
                    View.VISIBLE : View.GONE);
        }
        updateAccountGuidance(state);
    }

    private void loadAccountGuidePreference() {
        try {
            executor.execute(() -> {
                boolean skipped = false;
                try {
                    CompanionLayout layout = layout();
                    layout.ensureLayout();
                    skipped = AccountGuide.loadSkipped(layout);
                } catch (Exception ignored) {
                    skipped = false;
                }
                final boolean value = skipped;
                postUi(() -> {
                    if (!destroyed) {
                        accountGuideSkipped = value;
                        renderAccountGuide();
                    }
                });
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    private void updateAccountGuidance(DashboardState state) {
        boolean running = state != null && state.identityVerified &&
                DashboardState.PROCESS_RUNNING.equals(state.process);
        if (!running) {
            accountGuideReady = false;
            if (!accountGuideKey.isEmpty()) {
                accountGuideKey = "";
                accountCount = null;
                accountCountFailed = false;
                accountCountPending = false;
            }
            renderAccountGuide();
            return;
        }
        boolean ready = !state.stale && !state.checking &&
                DashboardState.READINESS_READY.equals(state.readiness);
        accountGuideReady = ready;
        if (!ready) {
            renderAccountGuide();
            return;
        }
        String key = state.identity + "|" + state.sessionId;
        if (!key.equals(accountGuideKey)) {
            accountGuideKey = key;
            accountCount = null;
            accountCountFailed = false;
            accountCountPending = false;
            renderAccountGuide();
            requestAccountCount(key);
            return;
        }
        renderAccountGuide();
    }

    private void requestAccountCount(String key) {
        if (key == null || key.isEmpty() ||
                key.equals(accountCountInFlight)) {
            return;
        }
        accountCountInFlight = key;
        accountCountPending = true;
        accountCountFailed = false;
        accountCount = null;
        try {
            executor.execute(() -> {
                Integer parsed = null;
                boolean failed = false;
                try {
                    CompanionLayout layout = layout();
                    layout.ensureLayout();
                    HelperRunner.Result result =
                            CompanionOperations.accountCount(
                                    nativeLib("libcompanion_db.so"), layout,
                                    new File(getApplicationInfo()
                                            .nativeLibraryDir).toPath());
                    if (!result.ok()) {
                        failed = true;
                    } else {
                        parsed = AccountAdmin.parseAccountCount(
                                result.stdout);
                    }
                } catch (Exception exc) {
                    failed = true;
                }
                final Integer count = parsed;
                final boolean didFail = failed;
                final String requestKey = key;
                postUi(() -> {
                    if (requestKey.equals(accountCountInFlight)) {
                        accountCountInFlight = "";
                    }
                    if (destroyed || !requestKey.equals(accountGuideKey)) {
                        return;
                    }
                    accountCountPending = false;
                    accountCount = count;
                    accountCountFailed = didFail;
                    renderAccountGuide();
                });
            });
        } catch (RejectedExecutionException exc) {
            accountCountInFlight = "";
            accountCountPending = false;
            accountCountFailed = true;
            renderAccountGuide();
        }
    }

    private void retryAccountCount() {
        String key = accountGuideKey;
        if (key.isEmpty()) {
            return;
        }
        accountCountFailed = false;
        accountCount = null;
        accountCountPending = true;
        accountCountInFlight = "";
        renderAccountGuide();
        requestAccountCount(key);
    }

    private void skipAccountGuide() {
        final Button control = lastControl;
        accountGuideSkipped = true;
        renderAccountGuide();
        try {
            executor.execute(() -> {
                try {
                    CompanionLayout layout = layout();
                    layout.ensureLayout();
                    AccountGuide.saveSkipped(layout, true);
                } catch (Exception exc) {
                    postUi(() -> {
                        if (!destroyed) {
                            showProblemAt(control, "Could not save tip " +
                                    "preference: " + safeMessage(exc));
                        }
                    });
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    private void renderAccountGuide() {
        if (firstAccountCard == null || firstAccountMessageView == null) {
            return;
        }
        boolean ready = accountGuideReady && !accountGuideKey.isEmpty();
        Integer count = accountCountFailed ? null : accountCount;
        String action = AccountGuide.action(accountGuideSkipped, ready,
                count);
        if (AccountGuide.ACTION_CREATE_FIRST.equals(action)) {
            firstAccountMessageView.setText(
                    "The server is running and verified, and no game " +
                    "accounts exist yet. Create a username and password in " +
                    "Accounts, then log in manually from your game client. " +
                    "Credentials are never displayed or shared here.");
            firstAccountRetryButton.setVisibility(View.GONE);
            firstAccountSkipButton.setVisibility(View.VISIBLE);
            firstAccountCard.setVisibility(View.VISIBLE);
        } else if (AccountGuide.ACTION_CHECK_AGAIN.equals(action) &&
                !accountCountPending) {
            firstAccountMessageView.setText(
                    "Couldn't verify existing game accounts yet. Normal " +
                    "account controls remain available in Accounts; check " +
                    "again when the server stays ready.");
            firstAccountRetryButton.setVisibility(View.VISIBLE);
            firstAccountSkipButton.setVisibility(View.VISIBLE);
            firstAccountCard.setVisibility(View.VISIBLE);
        } else {
            firstAccountCard.setVisibility(View.GONE);
        }
    }

    /** Keeps the line below the button in step with the run itself. */
    private void updateExtractionNote(ExtractionAvailability availability) {
        ActionSlot slot = actionSlots.get(extractionButton);
        String next = ExtractionNote.next(slot == null || slot.note == null ?
                "" : slot.note.text, availability.state,
                ExtractionService.isRunning());
        if (next == null) {
            return;
        }
        if (next.isEmpty()) {
            slot.clear();
            return;
        }
        if (slot == null) {
            slot = new ActionSlot(extractionButton);
            actionSlots.put(extractionButton, slot);
        }
        // Not an answer to a tap: other buttons keep theirs.
        slot.show(ActionNote.done(next));
    }

    private void applyExtractionAvailability(
            ExtractionAvailability availability) {
        if (extractionStatusView != null) {
            extractionStatusView.setText(availability.statusText);
            extractionStatusView.setContentDescription(
                    "On-phone DBC/maps/VMaps/MMaps extraction: " +
                            availability.statusText);
        }
        if (extractionButton != null) {
            extractionButton.setText(availability.actionLabel);
            extractionButton.setEnabled(availability.actionEnabled);
            extractionButton.setAlpha(availability.actionEnabled ? 1.0f : 0.55f);
            updateExtractionNote(availability);
        }
        if (extractionPauseButton != null) {
            boolean canPause = ExtractionAvailability.RUNNING.equals(
                    availability.state) && ExtractionService.isRunning();
            extractionPauseButton.setVisibility(canPause ?
                    View.VISIBLE : View.GONE);
            extractionPauseButton.setEnabled(canPause);
            extractionPauseButton.setAlpha(canPause ? 1.0f : 0.55f);
        }
        if (extractionCancelButton != null) {
            extractionCancelButton.setVisibility(
                    availability.showCancel ? View.VISIBLE : View.GONE);
            extractionCancelButton.setEnabled(availability.showCancel);
            extractionCancelButton.setAlpha(availability.showCancel ?
                    1.0f : 0.55f);
        }
        if (extractionProgressBar != null) {
            extractionProgressBar.setVisibility(
                    availability.showProgress ? View.VISIBLE : View.GONE);
            extractionProgressBar.setIndeterminate(
                    availability.indeterminate);
            if (!availability.indeterminate) {
                extractionProgressBar.setProgress(
                        availability.progressPercent);
            }
            extractionProgressBar.setContentDescription(
                    "Extraction progress");
        }
        ExtractionProgress progress = extractionProgress;
        if (progress != null && ended(availability)) {
            applyExtractionProgressView(progress);
        } else if (progress == null || !progress.running() ||
                !ExtractionAvailability.RUNNING.equals(availability.state)) {
            // Also the numbers and the error of the run before this one.
            applyExtractionProgressView(null);
        }
        settleOriginalSourceNote(availability);
    }

    private void applyService(TextView stateView, TextView iconView,
                              DashboardState.Service service,
                              boolean pending) {
        if (stateView == null || iconView == null) {
            return;
        }
        String text = DashboardState.serviceWhile(service, pending,
                pendingStart());
        stateView.setText(text);
        int color = service.healthy ? DashboardTheme.HEALTHY :
                DashboardTheme.SECONDARY;
        stateView.setTextColor(color);
        iconView.setText(service.healthy ? "\u2713" :
                ("Stopped".equals(service.stateText) ? "\u25cb" : "!"));
        iconView.setTextColor(service.healthy ? DashboardTheme.HEALTHY :
                ("Stopped".equals(service.stateText) ?
                        DashboardTheme.SECONDARY : DashboardTheme.GOLD));
        iconView.setContentDescription(service.label + " " + text);
    }

    private void applyReading(LinearLayout cardView, TextView valueView,
                              TextView unitView, TextView detailView,
                              DashboardState.Reading reading) {
        if (cardView == null || valueView == null) {
            return;
        }
        valueView.setText(reading.value);
        unitView.setText(reading.unit);
        String detail = reading.detail;
        if (reading.available && reading.stale) {
            detail = detail + " \u00b7 stale " +
                    DashboardState.formatAge(reading.ageSeconds);
        }
        detailView.setText(detail);
        valueView.setAlpha(reading.stale && reading.available ? 0.6f : 1.0f);
        cardView.setAlpha(1.0f);
        String label = metricsByCard.get(cardView).label;
        cardView.setContentDescription(label + ", " + reading.value +
                (reading.unit.isEmpty() ? "" : " " + reading.unit) +
                ", " + reading.detail +
                (reading.stale && reading.available ? ", stale" : ""));
    }

    private void showPorts(CompanionSettings settings) {
        if (connectionPortsView == null) {
            return;
        }
        connectionAddress = settings.realmlist();
        connectionAddressView.setText(connectionAddress);
        realmScopeView.setText(settings.thisDeviceOnly() ? "Local realm" :
                "LAN realm");
        connectionScopeView.setText((settings.thisDeviceOnly() ?
                "Loopback only: no other device reaches this server." :
                "Offered in your local network, see Settings, Advanced, " +
                        "Realm Network Settings.") +
                " Credentials are never copied or displayed here.");
        boolean standard = settings.standardPorts();
        connectionPortsView.setText("Login port " + settings.authPort +
                ", world port " + settings.worldPort + (standard ?
                ". These are the standard ports: set realmlist to " +
                        connectionAddress + " in the game client." :
                ". The game client expects the standard ports " +
                        CompanionSettings.STANDARD_AUTH_PORT + " and " +
                        CompanionSettings.STANDARD_WORLD_PORT +
                        " unless its address names another one."));
        standardPortsButton.setVisibility(standard ? View.GONE :
                View.VISIBLE);
    }

    /** Only on request: the ports may be the owner's own choice. */
    private void confirmStandardPorts() {
        new AlertDialog.Builder(this)
                .setTitle("Use the standard address?")
                .setMessage("The server then uses the ports " +
                        CompanionSettings.STANDARD_AUTH_PORT +
                        " and " + CompanionSettings.STANDARD_WORLD_PORT +
                        ". Accounts, characters and game data stay as they " +
                        "are. Stop this server first. If another server " +
                        "app on this phone uses the same ports, only one " +
                        "of them can run at a time.")
                .setPositiveButton("Use these ports", (dialog, which) ->
                        runTask("Changing the address",
                                this::useStandardPorts))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private String useStandardPorts() throws Exception {
        markActivity();
        CompanionSettings existing = loadSettings();
        applySettings(existing, existing.withGamePorts(
                CompanionSettings.STANDARD_AUTH_PORT,
                CompanionSettings.STANDARD_WORLD_PORT));
        return "The server now uses " + loadSettings().realmlist() +
                ". Start it to connect.";
    }

    private static final class TemperatureSnapshot {
        boolean supported;
        double celsius;
        String source;
        boolean battery;
    }

    private void startTemperatureMonitoring() {
        if (sensorManager == null) {
            sensorManager = getSystemService(SensorManager.class);
        }
        if (sensorManager == null) {
            return;
        }
        if (ambientSensor == null) {
            ambientSensor = sensorManager.getDefaultSensor(
                    Sensor.TYPE_AMBIENT_TEMPERATURE);
        }
        if (ambientSensor != null && !sensorRegistered) {
            if (ambientListener == null) {
                ambientListener = new SensorEventListener() {
                    @Override
                    public void onSensorChanged(SensorEvent event) {
                        if (event != null && event.values != null &&
                                event.values.length > 0 &&
                                !Float.isNaN(event.values[0])) {
                            ambientTempC = event.values[0];
                            ambientTempSource = ambientSensor == null ?
                                    "Ambient temperature" :
                                    ambientSensor.getName();
                        }
                    }

                    @Override
                    public void onAccuracyChanged(Sensor sensor, int accuracy) {
                    }
                };
            }
            sensorRegistered = sensorManager.registerListener(ambientListener,
                    ambientSensor, SensorManager.SENSOR_DELAY_NORMAL);
        }
    }

    private void stopTemperatureMonitoring() {
        if (sensorManager != null && sensorRegistered &&
                ambientListener != null) {
            sensorManager.unregisterListener(ambientListener);
            sensorRegistered = false;
        }
    }

    private int readBatteryTemperatureDeciC() {
        try {
            Intent battery = registerReceiver(null,
                    new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (battery != null) {
                return battery.getIntExtra(
                        BatteryManager.EXTRA_TEMPERATURE,
                        ExtractionProgress.UNKNOWN_TEMPERATURE);
            }
        } catch (RuntimeException ignored) {
        }
        return ExtractionProgress.UNKNOWN_TEMPERATURE;
    }

    private TemperatureSnapshot readTemperature() {
        TemperatureSnapshot snapshot = new TemperatureSnapshot();
        float ambient = ambientTempC;
        if (!Float.isNaN(ambient) && ambient > -80f && ambient < 150f) {
            snapshot.supported = true;
            snapshot.celsius = ambient;
            snapshot.source = ambientTempSource.isEmpty() ?
                    "Ambient temperature" : ambientTempSource;
            return snapshot;
        }
        int tenths = Integer.MIN_VALUE;
        try {
            Intent battery = registerReceiver(null,
                    new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (battery != null) {
                tenths = battery.getIntExtra(
                        BatteryManager.EXTRA_TEMPERATURE,
                        Integer.MIN_VALUE);
            }
        } catch (RuntimeException ignored) {
        }
        if (tenths != Integer.MIN_VALUE && tenths > -800 && tenths < 1500) {
            snapshot.supported = true;
            snapshot.celsius = tenths / 10.0;
            snapshot.source = "Battery sensor";
            snapshot.battery = true;
        }
        return snapshot;
    }

    int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private TextView label(String text, float size) {
        TextView view = textView(text, size, DashboardTheme.HEADER, true);
        view.setPadding(0, dp(12), 0, dp(4));
        return view;
    }

    private TextView valueText() {
        TextView view = textView("Not loaded", 13f,
                DashboardTheme.SECONDARY, false);
        view.setTextIsSelectable(true);
        view.setPadding(0, dp(4), 0, dp(8));
        return view;
    }

    private Button button(String text, Runnable action) {
        Button button = styledButton(text, false, action);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        params.setMargins(0, dp(8), 0, 0);
        button.setLayoutParams(params);
        return button;
    }

    private EditText numberInput(String hint) {
        EditText input = new EditText(this);
        input.setHint(hint);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setSingleLine(true);
        styleInput(input);
        return input;
    }

    LinearLayout labeled(String label, EditText input) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(0, dp(6), 0, dp(4));
        TextView text = textView(label, 12f, DashboardTheme.SECONDARY, false);
        row.addView(text);
        row.addView(input);
        return row;
    }

    CompanionLayout layout() throws IOException {
        return new CompanionLayout(getFilesDir().toPath());
    }

    private Path nativeLib(String name) {
        return new File(getApplicationInfo().nativeLibraryDir, name).toPath();
    }

    private CompanionSettings loadSettings() throws IOException {
        CompanionLayout layout = layout();
        layout.ensureLayout();
        return CompanionSettings.load(layout);
    }

    private void refreshSettingsFields() {
        executor.execute(() -> {
            try {
                final CompanionSettings settings = loadSettings();
                postUi(() -> applySettingsFields(settings));
            } catch (Exception exc) {
                showStatus(ActionNote.problem("Settings load failed: " +
                        safeMessage(exc)), null);
            }
        });
    }

    private void applySettingsFields(CompanionSettings settings) {
        authPortInput.setText(Integer.toString(settings.authPort));
        worldPortInput.setText(Integer.toString(settings.worldPort));
        controlPortInput.setText(Integer.toString(settings.controlPort));
        idleTimeoutInput.setText(Integer.toString(settings.idleTimeout));
        batteryStopInput.setText(Integer.toString(settings.batteryStopPercent));
        batteryStartInput.setText(Integer.toString(
                settings.batteryStartMinPercent));
        playerbotsInput.setText(Integer.toString(settings.playerbotsBots));
        powerSaveStopCheck.setChecked("stop".equals(settings.onPowerSave));
        showPorts(settings);
        if (playerbotsTargetView != null) {
            playerbotsTargetView.setText(
                    Integer.toString(settings.playerbotsBots));
        }
    }

    private void markActivityAsync() {
        executor.execute(() -> {
            try {
                markActivity();
            } catch (Exception exc) {
                showStatus(ActionNote.problem("Activity state failed: " +
                        safeMessage(exc)), null);
            }
        });
    }

    private void markActivity() throws IOException {
        synchronized (activityLock) {
            CompanionLayout layout = layout();
            layout.ensureLayout();
            Path activityFile = layout.runDir().resolve("activity");
            long seq = PowerState.readSeq(activityFile) + 1;
            PowerState.writeActivity(activityFile, seq);
        }
    }

    private BackendConfig ensureBackendConfig() throws IOException {
        CompanionLayout layout = layout();
        layout.ensureLayout();
        CompanionSettings settings = loadSettings();
        BackendConfig config = BackendConfig.create(layout,
                new File(getApplicationInfo().nativeLibraryDir).toPath(),
                settings);
        config.write(layout.backendConfig());
        return config;
    }

    private String refreshStatusAndReadiness() throws Exception {
        return refreshDashboard(true);
    }

    private String refreshStatusOnly() throws Exception {
        return refreshDashboard(false);
    }

    private String refreshDashboard(boolean fullReadiness) throws Exception {
        long refreshToken = refreshSession.begin();
        ensureBackendConfig();
        CompanionLayout layout = layout();
        CompanionSettings currentSettings = loadSettings();
        boolean manifestBefore = CompanionOperations.hasGameDataManifest(layout);
        String fingerprintBefore = dataFingerprint(layout);
        Path backend = nativeLib("libcompanion_backend.so");
        long observedElapsed = SystemClock.elapsedRealtime();
        long observedWall = System.currentTimeMillis();
        HelperRunner.Result status = HelperRunner.status(backend,
                layout.backendConfig());
        HelperRunner.Result metricsResult = HelperRunner.metrics(backend,
                layout.backendConfig());
        String statusText = "Status: " + status.redactedSummary();
        if (status.ok()) {
            statusText = formatStatus(status.stdout);
        }

        DashboardState.Input input = new DashboardState.Input();
        input.statusOk = status.ok();
        input.metricsOk = metricsResult.ok();
        input.configuredBots = currentSettings.playerbotsBots;
        input.recoveryRunning = recoveryRunning();
        input.recoveryDataCheck = recoveryDataCheck();
        input.observedElapsedRealtime = observedElapsed;
        input.observedWallMillis = observedWall;
        input.nowWallMillis = observedWall;
        input.staleAfterMillis = DASHBOARD_STALE_MILLIS;
        boolean manifestPresent = CompanionOperations.hasGameDataManifest(layout);
        String parsedState = "";
        String parsedSession = "";
        String parsedGeneration = "";
        String parsedFailure = "";
        boolean parsedVerified = false;
        if (status.ok()) {
            try {
                JSONObject root = new JSONObject(status.stdout);
                input.runtimeState = root.optString("state", "");
                parsedState = input.runtimeState;
                input.identity = root.optString("identity", "");
                input.identityVerified =
                        root.optBoolean("identity_verified", false);
                parsedVerified = input.identityVerified;
                input.recoverySafe = root.optBoolean("recovery_safe", false);
                input.failureClass = root.optString("failure_class", "");
                parsedFailure = input.failureClass;
                parsedSession = root.optString("session_id", "");
                if ("null".equals(parsedSession)) {
                    parsedSession = "";
                }
                input.sessionId = parsedSession;
                parsedGeneration = root.optString("runtime_generation", "");
                if ("null".equals(parsedGeneration)) {
                    parsedGeneration = "";
                }
                JSONObject telemetry = root.optJSONObject("telemetry");
                if (telemetry != null) {
                    input.telemetryState =
                            telemetry.optString("state", "");
                    input.heartbeatAgeSeconds =
                            telemetry.optLong("heartbeat_age_seconds", -1L);
                }
                input.persistedState = root.optString("persisted_state", "");
                if ("null".equals(input.persistedState)) {
                    input.persistedState = "";
                }
                if (input.persistedState.isEmpty()) {
                    JSONObject lastGood = root.optJSONObject("last_good");
                    if (lastGood != null) {
                        input.persistedState =
                                lastGood.optString("state", "");
                    }
                    if ("null".equals(input.persistedState)) {
                        input.persistedState = "";
                    }
                }
                JSONObject db = root.optJSONObject("database");
                if (db != null) {
                    input.databaseState = db.optString("state", "");
                }
                JSONArray services = root.optJSONArray("services");
                if (services != null) {
                    for (int i = 0; i < services.length(); i++) {
                        JSONObject service = services.optJSONObject(i);
                        if (service == null) {
                            continue;
                        }
                        String name = service.optString("name", "");
                        boolean readyFlag = service.optBoolean("ready", false);
                        String serviceState = service.optString("state", "");
                        if ("auth".equals(name)) {
                            input.authState = serviceState;
                            input.authReady = readyFlag;
                        } else if ("world".equals(name)) {
                            input.worldState = serviceState;
                            input.worldReady = readyFlag;
                            input.worldLoading =
                                    service.optString("loading", "");
                        }
                    }
                }
                input.lastError = shownError(root);
            } catch (Exception exc) {
                input.statusOk = false;
            }
        }
        if ("running".equals(parsedState) && parsedVerified &&
                "none".equals(parsedFailure)) {
            input.lastError = "";
        }
        final String problemText = noteServerLoss(layout, status, parsedState,
                input.recoverySafe);
        startFailureNotice = loadStartFailureNotice(layout);
        FailureRecord ended = newestFailure(layout);
        keepRunningText = BatteryGuide.keepRunning(batteryMode(),
                DesiredRun.read(layout), ended.isOpen() &&
                        AppEnd.isLoss(ended.code()),
                System.currentTimeMillis());
        postUi(this::renderKeepRunning);
        boolean liveState = "running".equals(parsedState) ||
                "degraded".equals(parsedState);
        boolean readinessEligible = input.statusOk && parsedVerified &&
                liveState && !parsedSession.isEmpty() &&
                !parsedGeneration.isEmpty() &&
                input.lastError.isEmpty() &&
                "fresh".equals(input.telemetryState) &&
                !"telemetry_stale".equals(parsedFailure) &&
                !"telemetry_unverified".equals(parsedFailure) &&
                !"data_invalid".equals(parsedFailure) &&
                !"identity_lost".equals(parsedFailure) &&
                !"identity_unverified".equals(parsedFailure);
        ReadinessCache.Decision readinessDecision = readinessCache.decide(
                fingerprintBefore, parsedSession, parsedGeneration, parsedState,
                fullReadiness, readinessEligible,
                SystemClock.elapsedRealtime());
        long readinessToken = readinessDecision.token;
        if (readinessToken != 0L) {
            startReadinessCheck(readinessToken, layout, backend,
                    layout.backendConfig(), fingerprintBefore, parsedSession,
                    parsedGeneration, parsedState);
        }
        ReadinessCache.Snapshot cachedReadiness = readinessDecision.snapshot;
        boolean readinessKnown = cachedReadiness.available;
        boolean readinessOkValue = readinessKnown && cachedReadiness.ok;
        input.readinessOk = readinessOkValue;
        input.readinessKnown = readinessKnown;
        String readyText;
        if (readinessKnown) {
            if (readinessOkValue) {
                readyText = formatReadiness(cachedReadiness.stdout);
                try {
                    JSONObject root = new JSONObject(cachedReadiness.stdout);
                    JSONArray array = root.optJSONArray("items");
                    if (array != null) {
                        for (int i = 0; i < array.length(); i++) {
                            JSONObject item = array.optJSONObject(i);
                            if (item == null) {
                                input.readiness.add(new StatusSummary.Item("",
                                        "", ""));
                                continue;
                            }
                            input.readiness.add(new StatusSummary.Item(
                                    item.optString("id", ""),
                                    item.optString("status", ""),
                                    item.optString("code", "")));
                        }
                    }
                } catch (Exception exc) {
                    input.readinessOk = false;
                    input.readinessKnown = false;
                    readyText = "Readiness: invalid result";
                }
            } else {
                String summary = cachedReadiness.summary.isEmpty()
                        ? "readiness check failed" : cachedReadiness.summary;
                readyText = "Readiness: " + summary;
            }
        } else if (readinessDecision.pending && readinessEligible) {
            readyText = "Readiness: checking";
        } else if (cachedReadiness.historical) {
            readyText = "Readiness: last result stale";
        } else if (!cachedReadiness.summary.isEmpty()) {
            readyText = "Readiness: " + cachedReadiness.summary;
        } else {
            readyText = "Readiness: unknown";
        }
        input.readinessPending = !readinessKnown && readinessDecision.pending &&
                readinessEligible;
        if (metricsResult.ok()) {
            try {
                JSONObject root = new JSONObject(metricsResult.stdout);
                if (!root.isNull("uptime_seconds")) {
                    input.uptimeSeconds = root.optLong("uptime_seconds");
                }
                if (!root.isNull("memory_kb")) {
                    input.memoryKb = root.optLong("memory_kb");
                }
                input.memorySource = root.optString("memory_source", "");
                if (!root.isNull("players_online")) {
                    input.playersOnline = root.optLong("players_online");
                }
                if (!root.isNull("active_bots")) {
                    input.activeBots = root.optLong("active_bots");
                }
            } catch (Exception exc) {
                input.metricsOk = false;
            }
        }
        boolean freshMetrics = status.ok() && parsedVerified && liveState &&
                !"telemetry_stale".equals(parsedFailure) &&
                metricsResult.ok();
        if (status.ok()) {
            if (!liveState || parsedSession.isEmpty()) {
                dashboardCache.observeSession(parsedSession, false);
            } else {
                dashboardCache.observeSession(parsedSession, true);
            }
        }
        long cacheNowElapsed = SystemClock.elapsedRealtime();
        if (freshMetrics) {
            dashboardCache.observeUptime(cacheNowElapsed, input.uptimeSeconds);
            dashboardCache.observeMemory(cacheNowElapsed, input.memoryKb,
                    input.memorySource);
            dashboardCache.observePlayers(cacheNowElapsed, input.playersOnline);
            dashboardCache.observeActiveBots(cacheNowElapsed, input.activeBots);
        }
        if (dashboardCache.hasSamples()) {
            DashboardCache.Snapshot cached =
                    dashboardCache.snapshot(cacheNowElapsed);
            if ((!freshMetrics || input.uptimeSeconds == null) &&
                    cached.uptime.available) {
                input.uptimeSeconds = cached.uptime.value;
                input.uptimeCached = true;
                input.uptimeCacheAgeSeconds = cached.uptime.ageSeconds;
            }
            if ((!freshMetrics || input.memoryKb == null) &&
                    cached.memory.available) {
                input.memoryKb = cached.memory.value;
                input.memorySource = cached.memory.source;
                input.memoryCached = true;
                input.memoryCacheAgeSeconds = cached.memory.ageSeconds;
            }
            if ((!freshMetrics || input.playersOnline == null) &&
                    cached.players.available) {
                input.playersOnline = cached.players.value;
                input.playersCached = true;
                input.playersCacheAgeSeconds = cached.players.ageSeconds;
            }
            if ((!freshMetrics || input.activeBots == null) &&
                    cached.activeBots.available) {
                input.activeBots = cached.activeBots.value;
                input.botsCached = true;
                input.botsCacheAgeSeconds = cached.activeBots.ageSeconds;
            }
        }
        if (!freshMetrics) {
            input.metricsOk = false;
        }
        String coverageFingerprint = dataFingerprint(layout);
        boolean stableGeneration = manifestBefore == manifestPresent &&
                fingerprintBefore.equals(coverageFingerprint);
        input.coverage = resolveDataCoverage(manifestPresent,
                coverageFingerprint,
                input.readinessOk && stableGeneration, input.readiness);
        TemperatureSnapshot temperature = readTemperature();
        input.temperatureSupported = temperature.supported;
        input.temperatureC = temperature.celsius;
        input.temperatureSource = temperature.source;
        input.temperatureFromBattery = temperature.battery;
        DashboardState state = new DashboardState(input);

        String overall = formatOverall(status, input.readinessOk,
                input.readinessPending,
                readinessKnown && readinessOkValue ? cachedReadiness.stdout : "");
        String composed = overall + "\n" + statusText;
        final String statusFinal = composed;
        final String readyFinal = readyText;
        final long statusElapsed = observedElapsed;
        if (!refreshSession.isCurrent(refreshToken)) {
            lastRefreshDoneElapsed = SystemClock.elapsedRealtime();
            return "Refresh superseded";
        }
        String localFinal = null;
        String backupsFinal = null;
        if (fullReadiness) {
            try {
                localFinal = localStateSummary(layout);
                backupsFinal = formatBackupList();
            } catch (Exception exc) {
                localFinal = "Local state unavailable: " + safeMessage(exc);
                backupsFinal = localFinal;
            }
        }
        final String localText = localFinal;
        final String backupsText = backupsFinal;
        final DashboardState dashboardFinal = state;
        final String realmlist = currentSettings.realmlist();
        final String unreachable = NetworkSettings.problem(currentSettings);
        postUi(() -> {
            if (!refreshSession.isCurrent(refreshToken)) {
                return;
            }
            connectionAddress = realmlist;
            connectionWarningView.setText(unreachable);
            connectionWarningView.setVisibility(unreachable.isEmpty() ?
                    View.GONE : View.VISIBLE);
            statusBaseText = statusFinal;
            statusCheckedElapsedMillis = statusElapsed;
            if (statusView != null) {
                statusView.setText(statusFinal);
            }
            if (readinessView != null) {
                readinessView.setText(readyFinal);
            }
            if (problemView != null) {
                problemView.setText(problemText);
            }
            if (dataView != null && localText != null) {
                dataView.setText(localText);
            }
            if (backupView != null && backupsText != null) {
                backupView.setText(backupsText);
            }
            applyDashboardState(dashboardFinal);
        });
        lastRefreshDoneElapsed = SystemClock.elapsedRealtime();
        return fullReadiness
                ? "Status refreshed; readiness check scheduled"
                : "Status refreshed";
    }

    /**
     * Finds out why a server is gone that nobody stopped, once, and returns
     * the facts for Diagnostics. Without the service in this process a mark
     * can only be left from an earlier one.
     */
    private String noteServerLoss(CompanionLayout layout,
                                  HelperRunner.Result status, String state,
                                  boolean confirmedLost) {
        String steps = "";
        String memory = "";
        FailureRecord recorded = FailureRecord.empty();
        try {
            if (status.ok()) {
                JSONObject root = new JSONObject(status.stdout);
                steps = root.optString("loading_steps", "");
                memory = root.optString("memory_mb", "");
                recorded = GameServerService.recordedFailure(root);
            }
            List<AppEnd> ends = AndroidAppEnds.read(this);
            long started = AppEnd.unfinished(layout);
            if (started > 0L && !GameServerService.isActive() &&
                    !GameServerService.isActionPending() &&
                    (confirmedLost || "stopped".equals(state))) {
                // One that stopped by its own rules was not lost.
                if (confirmedLost &&
                        !ServerLifecycle.manualStopRequested(layout)) {
                    GameServerService.rememberLoss(layout.stateDir(),
                            AppEnd.loss(started, ends, steps,
                                    newestFailure(layout), recorded,
                                    System.currentTimeMillis()));
                }
                AppEnd.serverEnded(layout);
            }
            String report = AppEnd.report(newestFailure(layout), recorded,
                    ends, steps, memory) + DesiredRun.report(layout,
                    System.currentTimeMillis());
            return report.isEmpty() ? "Nothing recorded" : report.trim();
        } catch (Exception exc) {
            return "Not available: " + safeMessage(exc);
        }
    }

    private boolean fingerprintMatches(CompanionLayout layout,
                                       String expected) {
        try {
            return expected.equals(dataFingerprint(layout));
        } catch (Exception ignored) {
            return false;
        }
    }

    private void startReadinessCheck(long token, CompanionLayout layout,
                                     Path backend, Path config,
                                     String fingerprint, String session,
                                     String runtimeGeneration, String state) {
        try {
            readinessExecutor.execute(() -> {
                if (destroyed || !readinessCache.isCurrent(token)) {
                    return;
                }
                boolean committed = false;
                try {
                    HelperRunner.Result result =
                            HelperRunner.readiness(backend, config);
                    if (destroyed ||
                            !fingerprintMatches(layout, fingerprint)) {
                        return;
                    }
                    committed = readinessCache.commit(token, fingerprint,
                            session, runtimeGeneration, state, result.ok(),
                            result.stdout, result.redactedSummary(),
                            SystemClock.elapsedRealtime());
                } catch (Exception exc) {
                    if (destroyed ||
                            !fingerprintMatches(layout, fingerprint)) {
                        return;
                    }
                    committed = readinessCache.commit(token, fingerprint,
                            session, runtimeGeneration, state, false, "",
                            safeMessage(exc),
                            SystemClock.elapsedRealtime());
                } finally {
                    readinessCache.abandon(token);
                }
                if (committed && !destroyed) {
                    requestStatusRefresh();
                }
            });
        } catch (RejectedExecutionException exc) {
            readinessCache.abandon(token);
        }
    }

    private String formatOverall(HelperRunner.Result status,
                                 boolean readinessKnown,
                                 boolean readinessPending,
                                 String readinessStdout) {
        String runtimeState = "";
        String lastError = "";
        if (status != null && status.ok()) {
            try {
                JSONObject root = new JSONObject(status.stdout);
                runtimeState = root.optString("state", "");
                lastError = shownError(root);
            } catch (Exception exc) {
                runtimeState = "";
            }
        }
        if (!readinessKnown) {
            if (readinessPending) {
                return "Overall: Verifying readiness";
            }
            if ("running".equals(runtimeState)) {
                return "Overall: Readiness unknown";
            }
        }
        List<StatusSummary.Item> items = new ArrayList<StatusSummary.Item>();
        if (readinessKnown) {
            try {
                JSONObject root = new JSONObject(readinessStdout);
                JSONArray array = root.optJSONArray("items");
                if (array != null) {
                    for (int i = 0; i < array.length(); i++) {
                        JSONObject item = array.optJSONObject(i);
                        if (item == null) {
                            items.add(new StatusSummary.Item("", "", ""));
                            continue;
                        }
                        items.add(new StatusSummary.Item(
                                item.optString("id", ""),
                                item.optString("status", ""),
                                item.optString("code", "")));
                    }
                }
            } catch (Exception exc) {
                items.clear();
                items.add(new StatusSummary.Item("readiness", "fail",
                        "BACKEND_READINESS_INVALID"));
            }
        }
        StatusSummary summary = StatusSummary.evaluate(runtimeState, lastError,
                items);
        String hint = "OK".equals(summary.code) ? "" :
                FailureHints.hint(summary.code);
        return hint.isEmpty() ? summary.headline() :
                summary.headline() + "\nHint: " + hint;
    }

    private static String shownError(JSONObject status) {
        return StatusSummary.cause(status.optString("last_error", ""),
                status.optString("recorded_error", ""));
    }

    private String formatStatus(String stdout) {
        try {
            JSONObject root = new JSONObject(stdout);
            StringBuilder out = new StringBuilder();
            out.append("Runtime: ").append(root.optString("state", "unknown"));
            JSONObject db = root.optJSONObject("database");
            if (db != null) {
                out.append("\nDatabase: ").append(db.optString("state", "unknown"));
            }
            JSONArray services = root.optJSONArray("services");
            if (services != null) {
                for (int i = 0; i < services.length(); i++) {
                    JSONObject service = services.optJSONObject(i);
                    if (service == null) {
                        continue;
                    }
                    out.append("\nService ").append(service.optString("name", "?"))
                            .append(": ").append(service.optString("state", "?"))
                            .append(service.optBoolean("ready", false) ?
                                    " ready" : " not-ready");
                }
            }
            String lastError = shownError(root);
            if (!lastError.isEmpty()) {
                out.append("\nLast error: ").append(lastError);
                String hint = FailureHints.hintFromMessage(lastError);
                if (!hint.isEmpty()) {
                    out.append("\nHint: ").append(hint);
                }
            }
            return out.toString();
        } catch (Exception exc) {
            return "Status parse failed (redacted)";
        }
    }

    private String formatReadiness(String stdout) {
        try {
            JSONObject root = new JSONObject(stdout);
            StringBuilder out = new StringBuilder();
            JSONArray items = root.optJSONArray("items");
            if (items != null) {
                int ready = 0;
                for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.optJSONObject(i);
                    if (item == null) {
                        continue;
                    }
                    boolean itemReady = "pass".equals(item.optString("status"));
                    if (itemReady) {
                        ready++;
                    }
                    out.append(StatusSummary.shownId(
                            item.optString("id", "?"), itemReady,
                            item.optString("detail", ""))).append(": ")
                            .append(itemReady ? "ready" : "not-ready");
                    if (!itemReady) {
                        String code = item.optString("code", "?");
                        out.append(" code=").append(code);
                        String hint = FailureHints.hint(code);
                        if ("mmap_coverage".equals(item.optString("id"))) {
                            // Counts and a few tiles, no private paths.
                            out.append("\n  ").append(item.optString(
                                    "detail", ""));
                        }
                        if (!hint.isEmpty()) {
                            out.append("\n  Hint: ").append(hint);
                        }
                    }
                    out.append("\n");
                }
                out.insert(0, "Ready " + ready + "/" + items.length() + "\n");
            }
            return out.toString().trim();
        } catch (Exception exc) {
            return "Readiness parse failed (redacted)";
        }
    }

    private String localStateSummary(CompanionLayout layout)
            throws IOException {
        List<BackupCatalog.Entry> backups = BackupCatalog.scan(layout);
        BackupCatalog.Entry latest = BackupCatalog.latestUsable(backups);
        int usable = 0;
        for (BackupCatalog.Entry entry : backups) {
            if (entry.usable) {
                usable++;
            }
        }
        StringBuilder out = new StringBuilder();
        out.append("Database: ").append(
                CompanionOperations.hasCompletedDbInit(layout) ?
                        "initialized" : "not initialized").append("\n");
        boolean manifestPresent =
                CompanionOperations.hasGameDataManifest(layout);
        boolean stagedMarkerPresent =
                CompanionOperations.hasStagedGameDataMarker(layout);
        out.append("Game data: ").append(
                manifestPresent && stagedMarkerPresent ?
                        "staged manifest and marker present; verify before starting" :
                        manifestPresent ?
                                "manifest present; staged marker missing" :
                                "not imported").append("\n");
        out.append("Backups: ").append(backups.size())
                .append(" (usable ").append(usable).append(")");
        if (latest != null) {
            out.append(" (latest usable ").append(latest.name).append(")");
        }
        return out.toString();
    }

    private String formatBackupList() throws IOException {
        return BackupCatalog.format(BackupCatalog.scan(layout()));
    }

    private String refreshBackupList() throws IOException {
        final String text = formatBackupList();
        postUi(() -> backupView.setText(text));
        return text;
    }

    private void serverAction(boolean start) {
        serverAction(start, false, false);
    }

    private void serverAction(boolean start, boolean autoRecovery) {
        serverAction(start, autoRecovery, autoRecovery);
    }

    private void serverAction(boolean start, boolean autoRecovery,
                              boolean recovery) {
        if (serverActionPending) {
            return;
        }
        if (start && autoRecovery &&
                (GameServerService.isActive() ||
                        GameServerService.isActionPending())) {
            return;
        }
        if (start && importSession.running()) {
            showProblemAt(dashboardActionButton, waitForImport());
            return;
        }
        if (start && (importBusy() || repairing || extractionBusy())) {
            showProblemAt(dashboardActionButton, WAIT_FOR_GAME_DATA);
            return;
        }
        if (start && hasGameRepairJournal()) {
            showProblemAt(dashboardActionButton, "Finish interrupted " +
                    "game-data repair before starting");
            return;
        }
        refreshSession.invalidate();
        readinessCache.invalidate();
        serverActionPending = true;
        serverActionRecovery = start && recovery;
        serverActionStart = start;
        serverActionAttach = false;
        serverActionStartedMillis = SystemClock.elapsedRealtime();
        applyPendingActionUi();
        try {
            Intent intent = new Intent(this, GameServerService.class)
                    .setAction(start ? GameServerService.START :
                            GameServerService.STOP);
            if (start) {
                intent.putExtra(GameServerService.EXTRA_AUTO_RECOVERY,
                        autoRecovery);
                intent.putExtra(GameServerService.EXTRA_RECOVERY, recovery);
            }
            startForegroundService(intent);
            showStatus(ActionNote.progress(recovery ?
                    FailureHints.RECOVERY_CHECKING_MESSAGE :
                    (start ? "Starting server in background..." :
                            "Stopping server safely...")), actionNoteView);
        } catch (RuntimeException error) {
            serverActionPending = false;
            serverActionRecovery = false;
            serverActionAttach = false;
            serverActionStartedMillis = 0L;
            applyPendingActionUi();
            showProblemAt(dashboardActionButton, "Cannot start foreground " +
                    "service. Keep app visible and retry.");
        }
    }

    private void attachRunningServer() {
        if (serverActionPending || GameServerService.isActive() ||
                GameServerService.isActionPending()) {
            return;
        }
        refreshSession.invalidate();
        readinessCache.invalidate();
        serverActionPending = true;
        serverActionRecovery = false;
        serverActionStart = true;
        serverActionAttach = true;
        serverActionStartedMillis = SystemClock.elapsedRealtime();
        applyPendingActionUi();
        try {
            startForegroundService(new Intent(this, GameServerService.class)
                    .setAction(GameServerService.ATTACH));
            showStatus(ActionNote.progress("Attaching to running server..."),
                    actionNoteView);
        } catch (RuntimeException error) {
            serverActionPending = false;
            serverActionRecovery = false;
            serverActionAttach = false;
            serverActionStartedMillis = 0L;
            applyPendingActionUi();
            showProblemAt(dashboardActionButton, "Cannot attach foreground " +
                    "service. Keep app visible and retry.");
        }
    }

    private String generatePairing() throws Exception {
        CompanionLayout layout = layout();
        layout.ensureLayout();
        ControlHelper.Pairing pairing = ControlHelper.pair(
                nativeLib("libcompanion_control.so"), layout.controlDir(),
                "control", "Android device", 120);
        String expires = pairing.expiresAt > 0 ?
                new Date(pairing.expiresAt * 1000L).toString() : "shortly";
        String message = "One-time pairing code: " + pairing.code +
                "\nExpires: " + expires +
                "\nUse with a control-scoped client on the loopback API.";
        postUi(() -> pairingView.setText(message));
        return "Pairing code generated (one-time, short-lived)";
    }

    private String pairedClientsSummary() throws Exception {
        CompanionLayout layout = layout();
        layout.ensureLayout();
        Path clients = layout.controlDir().resolve("clients.json");
        StringBuilder out = new StringBuilder();
        if (!Files.exists(clients, LinkOption.NOFOLLOW_LINKS)) {
            out.append("No paired clients");
        } else if (Files.isSymbolicLink(clients) ||
                !Files.isRegularFile(clients, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("CLIENTS_FILE_UNSAFE");
        } else {
            byte[] raw = Files.readAllBytes(clients);
            if (raw.length > 1024 * 1024) {
                throw new IOException("CLIENTS_FILE_TOO_LARGE");
            }
            JSONObject root = new JSONObject(new String(raw,
                    StandardCharsets.UTF_8));
            JSONArray array = root.optJSONArray("clients");
            int count = 0;
            if (array != null) {
                for (int i = 0; i < array.length(); i++) {
                    JSONObject client = array.optJSONObject(i);
                    if (client == null) {
                        continue;
                    }
                    count++;
                    out.append(client.optString("client_id", "?"))
                            .append(" (").append(client.optString("label", "?"))
                            .append(") scopes=");
                    JSONArray scopes = client.optJSONArray("scopes");
                    out.append(scopes == null ? "?" : scopes.toString())
                            .append("\n");
                }
            }
            if (count == 0) {
                out.append("No paired clients");
            }
        }
        final String text = out.toString().trim();
        postUi(() -> clientsView.setText(text));
        return "Paired clients refreshed";
    }

    private void confirmRevokeAll() {
        new AlertDialog.Builder(this)
                .setTitle("Revoke all paired clients")
                .setMessage("All paired control clients will lose access. Continue?")
                .setPositiveButton("Revoke all", (dialog, which) -> runSideTask(
                        "Revoking paired clients", () -> {
                            markActivity();
                            return revokeAllClients();
                        }))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private String revokeAllClients() throws Exception {
        CompanionLayout layout = layout();
        layout.ensureLayout();
        Path clients = layout.controlDir().resolve("clients.json");
        List<String> ids = new ArrayList<>();
        if (Files.exists(clients, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(clients) ||
                    !Files.isRegularFile(clients, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("CLIENTS_FILE_UNSAFE");
            }
            byte[] raw = Files.readAllBytes(clients);
            if (raw.length > 1024 * 1024) {
                throw new IOException("CLIENTS_FILE_TOO_LARGE");
            }
            JSONObject root = new JSONObject(new String(raw,
                    StandardCharsets.UTF_8));
            JSONArray array = root.optJSONArray("clients");
            if (array != null) {
                for (int i = 0; i < array.length(); i++) {
                    JSONObject client = array.optJSONObject(i);
                    if (client != null) {
                        String id = client.optString("client_id", "");
                        if (id.matches("[A-Za-z0-9._-]{1,64}")) {
                            ids.add(id);
                        }
                    }
                }
            }
        }
        Path control = nativeLib("libcompanion_control.so");
        int revoked = 0;
        for (String id : ids) {
            if (ControlHelper.revoke(control, layout.controlDir(), id)) {
                revoked++;
            }
        }
        pairedClientsSummary();
        return "Revoked " + revoked + " paired client(s)";
    }

    private void confirmInitDatabase() {
        SetupState.Snapshot snapshot = setupSnapshot;
        if (snapshot == null) {
            showUi("Setup state is still loading; try again.");
            requestSetupStateRefresh();
            return;
        }
        if (!SetupState.showInitDatabaseAction(snapshot)) {
            if (snapshot.dbValid || snapshot.dbEvidence) {
                new AlertDialog.Builder(this)
                        .setTitle("Database already present")
                        .setMessage("Existing database files were detected. " +
                                "Initialization never overwrites existing " +
                                "data; restore from a backup or use a fresh " +
                                "app installation if you need a new database.")
                        .setPositiveButton("Close", null)
                        .show();
            } else {
                new AlertDialog.Builder(this)
                        .setTitle("Setup state needs review")
                        .setMessage("Setup preferences could not be checked " +
                                "safely. Existing data was left untouched; " +
                                "review the setup card on Home before " +
                                "initializing the database.")
                        .setPositiveButton("Close", null)
                        .show();
            }
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Initialize database")
                .setMessage("Create the offline MariaDB data directory and initialize game databases? Existing initialized data is never overwritten.")
                .setPositiveButton("Initialize database",
                        (dialog, which) -> runTask(
                        "Initializing database", () -> {
                            markActivity();
                            return initDatabase();
                        }))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private String ensurePrivateDatabaseForSetup() throws Exception {
        CompanionLayout layout = layout();
        layout.ensureLayout();
        SetupState.Snapshot snapshot = SetupState.evaluate(layout);
        if (snapshot.dbValid) {
            return "Private database already initialized; existing data kept.";
        }
        if (snapshot.dbEvidence) {
            return "Existing database files detected and left untouched.";
        }
        if (GameServerService.isActive() ||
                GameServerService.isActionPending()) {
            return "Database initialization skipped while the server is active.";
        }
        OfflineSetup.Result result = runOfflineSetup(layout);
        return result.summary;
    }

    private String initDatabase() throws Exception {
        readinessCache.invalidate();
        try {
            CompanionLayout layout = layout();
            layout.ensureLayout();
            SetupState.Snapshot beforeInit = SetupState.evaluate(layout);
            if (!SetupState.showInitDatabaseAction(beforeInit)) {
                requestSetupStateRefresh();
                if (beforeInit.dbValid || beforeInit.dbEvidence) {
                    return "Existing database files detected and left " +
                            "untouched.";
                }
                return "Setup state needs review before database " +
                        "initialization; nothing was changed.";
            }
            OfflineSetup.Result result = runOfflineSetup(layout);
            if (result.initialized) {
                recordSetupProgress();
                requestSetupStateRefresh();
            }
            readinessCache.invalidate();
            return "Database initialized\n" + result.summary + "\n" +
                    refreshStatusAndReadiness();
        } catch (Exception exc) {
            readinessCache.invalidate();
            throw exc;
        }
    }

    private OfflineSetup.Result runOfflineSetup(CompanionLayout layout)
            throws Exception {
        assetsCancelled = false;
        final long[] lastUiMs = new long[]{0L};
        RuntimeAssets.Listener listener = new RuntimeAssets.Listener() {
            @Override
            public boolean isCancelled() {
                return assetsCancelled;
            }

            @Override
            public void heartbeat() throws IOException {
                markActivity();
            }

            @Override
            public void progress(RuntimeAssets.Progress progress) {
                long now = System.currentTimeMillis();
                if (now - lastUiMs[0] > 500) {
                    lastUiMs[0] = now;
                    final long completed = progress.completed;
                    final long total = progress.totalFiles;
                    final long skipped = progress.skipped;
                    postUi(() -> dataView.setText(
                            "Preparing runtime assets... files=" +
                                    completed + "/" + total +
                                    " skipped=" + skipped));
                }
            }
        };
        CompanionOperations.CancellationCheck cancellation = () -> {
            if (assetsCancelled) {
                throw new IOException("RUNTIME_ASSET_CANCELLED");
            }
        };
        return OfflineSetup.ensureDatabase(layout,
                new File(getApplicationInfo().nativeLibraryDir).toPath(),
                new AndroidAssetSource(getAssets()), listener, cancellation);
    }

    private void confirmDatabasePackage() {
        String blocker = databaseImportBlocker();
        if (!blocker.isEmpty()) {
            showProblem(blocker);
            return;
        }
        if (setupSnapshot != null && setupSnapshot.worldUnfinished != null) {
            new AlertDialog.Builder(this)
                    .setTitle("Unfinished database import")
                    .setMessage(setupSnapshot.worldUnfinished.doneParts +
                            " of " + setupSnapshot.worldUnfinished.parts +
                            " parts are done. Continue it, or choose a " +
                            "package (.zip). A different package replaces " +
                            "the unfinished import only after you confirm.")
                    .setPositiveButton("Continue import", (dialog, which) ->
                            startDatabaseImport(WorldSetup.UNPACKED, false))
                    .setNeutralButton("Choose ZIP", (dialog, which) ->
                            chooseDatabasePackage())
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Import server database package")
                .setMessage("Select the owner-supplied database package (.zip)? " +
                        "It must contain world.sql plus auth.sql, " +
                        "characters.sql and playerbots.sql at the ZIP root. " +
                        "Stop the server first; the database must be " +
                        "initialized. Existing world data is never " +
                        "overwritten, and interrupted imports resume with " +
                        "the same package.")
                .setPositiveButton("Choose ZIP", (dialog, which) ->
                        chooseDatabasePackage())
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void confirmDatabaseRestart() {
        new AlertDialog.Builder(this)
                .setTitle("Start over with this package?")
                .setMessage("The unfinished import cannot be completed with " +
                        "the package you chose. " + ImportFeedback.START_OVER)
                .setPositiveButton("Start over", (dialog, which) ->
                        startDatabaseImport(WorldSetup.UNPACKED, true))
                .setNeutralButton("Choose ZIP", (dialog, which) ->
                        chooseDatabasePackage())
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void chooseDatabasePackage() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/zip");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQUEST_DB_ZIP);
        } catch (Exception exc) {
            String message = "DB_PACKAGE_PICKER_UNAVAILABLE";
            String hint = FailureHints.hint(message);
            showProblem("Failed: " + message +
                    (hint.isEmpty() ? "" : "\nHint: " + hint));
        }
    }

    /** The content inside this app, or null when this build has none. */
    private BundledWorld bundledWorld() {
        if (!bundledWorldRead) {
            bundledWorld = AndroidWorldSeed.load(getAssets());
            bundledWorldRead = true;
        }
        return bundledWorld;
    }

    private WorldSetup.SqlFile bundledSql() {
        return WorldSetup.bundled(bundledWorld(), importSession,
                KEPT_BY_SERVICE);
    }

    private String importWorldDatabase(CompanionLayout layout,
                                       WorldSetup.SqlFile file,
                                       boolean startOver) throws Exception {
        layout.ensureLayout();
        requireEndedRuntime(layout);
        readinessCache.invalidate();
        try {
            String result = WorldSetup.fill(layout,
                    new File(getApplicationInfo().nativeLibraryDir).toPath(),
                    file, startOver, importSession,
                    KEPT_BY_SERVICE);
            GameServerService.closeStartFailure(layout.stateDir());
            recordSetupProgress();
            return result;
        } finally {
            readinessCache.invalidate();
        }
    }

    private Path unpackDatabasePackage(Uri uri, CompanionLayout layout)
            throws IOException {
        AssetFileDescriptor file = null;
        InputStream raw = null;
        try {
            file = getContentResolver().openAssetFileDescriptor(uri, "r");
            raw = file == null ? null : file.createInputStream();
        } catch (IOException | RuntimeException exc) {
            if (file != null) {
                file.close();
            }
        }
        if (raw == null) {
            throw new IOException("DB_PACKAGE_OPEN_FAILED");
        }
        try (InputStream in = raw) {
            return DatabasePackage.extractWorldSql(in, layout.dbTmpDir(),
                    WorldSetup.unpacking(importSession, file.getLength(),
                            KEPT_BY_SERVICE));
        }
    }

    private void startDatabaseImport(final WorldSetup.SqlFile file,
                                     final boolean startOver) {
        String blocker = databaseImportBlocker();
        if (!blocker.isEmpty()) {
            showProblem(blocker);
            return;
        }
        importSession.beginDatabase(SystemClock.elapsedRealtime());
        if (file == WorldSetup.UNPACKED) {
            importSession.copy(ImportFeedback.Copy.startingDatabase());
        }
        showImportStart();
        runImport(() -> callTask(() -> fillWorldDatabase(file, startOver)));
    }

    /** In a session that has begun; ends it with the result. */
    private String fillWorldDatabase(WorldSetup.SqlFile file,
                                     boolean startOver) throws Exception {
        CompanionLayout layout = null;
        Exception failure = null;
        try {
            layout = layout();
            markActivity();
            return importWorldDatabase(layout, file, startOver);
        } catch (Exception exc) {
            failure = exc;
            throw exc;
        } finally {
            WorldSetup.end(layout, importSession, bundledWorld(), failure,
                    failure == null ? "" : safeMessage(failure));
        }
    }

    private String gameDataCopyBlocker() {
        String blocker = importBlocker();
        // Not known yet when a picker answers a new screen; the copy itself
        // refuses game data that is not finished.
        return !blocker.isEmpty() ? blocker : setupSnapshot != null &&
                !setupSnapshot.gameDataValid ?
                "There is no finished game data to copy yet" : "";
    }

    private void chooseCopyFolder() {
        String blocker = gameDataCopyBlocker();
        if (!blocker.isEmpty()) {
            showProblem(blocker);
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION |
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQUEST_COPY_TREE);
        } catch (RuntimeException exc) {
            showProblem("Failed: EXPORT_PICKER_UNAVAILABLE\nHint: " +
                    FailureHints.hint("EXPORT_PICKER_UNAVAILABLE"));
        }
    }

    private void startGameDataCopy(Uri folder) {
        String blocker = gameDataCopyBlocker();
        if (!blocker.isEmpty()) {
            showProblem(blocker);
            return;
        }
        importSession.beginExport(SystemClock.elapsedRealtime());
        showImportStart();
        runImport(() -> callTask(() -> copyGameData(folder)));
    }

    /** In a session that has begun; ends it with the result. */
    private String copyGameData(Uri folder) throws Exception {
        ImportFeedback end = null;
        final long started = SystemClock.elapsedRealtime();
        try {
            markActivity();
            GameDataExport.Result result = GameDataExport.run(layout(),
                    new AndroidTreeTarget(folder),
                    new GameDataExport.Listener() {
                        @Override
                        public boolean cancelled() {
                            return importSession.cancelled();
                        }

                        @Override
                        public void progress(long done, long total) {
                            importSession.copy(ImportFeedback.Copy.export(
                                    done, total, SystemClock.elapsedRealtime() -
                                            started));
                        }
                    });
            end = ImportFeedback.exported(result);
            return "Game data copied files=" + result.files + " bytes=" +
                    result.bytes;
        } catch (Exception exc) {
            end = ImportFeedback.exportStopped(
                    ImportRunStore.OUTCOME_CANCELLED.equals(
                            ImportRunStore.classify(exc)),
                    ImportFeedback.report(safeMessage(exc),
                            System.currentTimeMillis()));
            throw exc;
        } finally {
            importSession.end(end);
        }
    }

    private void startTileCheck() {
        String blocker = importBlocker();
        if (!blocker.isEmpty()) {
            showProblem(blocker);
            return;
        }
        importSession.beginTiles(SystemClock.elapsedRealtime());
        showImportStart();
        runImport(() -> callTask(this::checkTiles));
    }

    /** In a session that has begun; ends it with the result. */
    private String checkTiles() throws Exception {
        ImportFeedback end = null;
        try {
            CompanionLayout layout = layout();
            markActivity();
            layout.ensureLayout();
            requireEndedRuntime(layout);
            readinessCache.invalidate();
            MmapReplay.Result result = MmapReplay.run(layout,
                    new File(getApplicationInfo().nativeLibraryDir).toPath(),
                    new TileProgress(importSession,
                            this::readBatteryTemperatureDeciC));
            end = ImportFeedback.tilesDone(result);
            return "Movement maps checked: nothing to walk on=" +
                    result.explained + " built again=" + result.built;
        } catch (Exception exc) {
            String message = safeMessage(exc);
            end = ImportFeedback.tilesStopped(
                    ImportRunStore.OUTCOME_CANCELLED.equals(
                            ImportRunStore.classify(exc)),
                    ImportFeedback.report(message,
                            System.currentTimeMillis()));
            throw exc;
        } finally {
            readinessCache.invalidate();
            importSession.end(end);
        }
    }

    private void chooseTransferBackup() {
        String blocker = transferBlocker();
        if (!blocker.isEmpty()) {
            showProblem(blocker);
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/zip");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQUEST_TRANSFER_ZIP);
        } catch (RuntimeException exc) {
            showProblem("Failed: DB_PACKAGE_PICKER_UNAVAILABLE\nHint: " +
                    FailureHints.hint("DB_PACKAGE_PICKER_UNAVAILABLE"));
        }
    }

    private String transferBlocker() {
        if (extractionBusy()) {
            return "Wait until the game data has been created";
        }
        if (setupSnapshot != null && !setupSnapshot.dbValid) {
            return "Set up this device first: the private database is not " +
                    "ready yet. Home shows the next step.";
        }
        return databaseImportBlocker();
    }

    /** Why characters cannot be moved now, or empty. */
    String characterBlocker() {
        if (extractionBusy()) {
            return "Wait until the game data has been created";
        }
        if (setupSnapshot != null && !setupSnapshot.dbValid) {
            return "Set up this device first: the private database is not " +
                    "ready yet. Home shows the next step.";
        }
        String blocker = databaseImportBlocker();
        return blocker.isEmpty() && GameServerService.isActive() ?
                "Stop the server on Home first: characters can only be " +
                        "moved while nobody plays." : blocker;
    }

    /** Asks the server itself, right before the database is used. */
    void requireStoppedForCharacters() throws Exception {
        markActivity();
        requireStoppedRuntime();
    }

    /** Reads the file if there is one, then prepares what is unpacked. */
    private void startTransfer(final Uri file) {
        String blocker = transferBlocker();
        if (!blocker.isEmpty()) {
            showProblem(blocker);
            return;
        }
        importSession.beginTransfer(SystemClock.elapsedRealtime());
        if (file == null) {
            importSession.copy(ImportFeedback.Copy.preparingTransfer());
        }
        showImportStart();
        runImport(() -> callTask(() -> withTransferCard(layout -> {
            requireStoppedForBackup();
            if (file != null) {
                unpackTransfer(file, layout);
                importSession.copy(ImportFeedback.Copy.preparingTransfer());
            }
            BackupTransfer.State state = BackupTransfer.prepare(layout,
                    nativeLibDir(), loadSettings().worldPort);
            importSession.end(ImportFeedback.transferWaiting(state));
            return "Backup from the other device is ready: " +
                    state.summary();
        })));
    }

    private void unpackTransfer(Uri uri, CompanionLayout layout)
            throws IOException {
        AssetFileDescriptor file = null;
        InputStream raw = null;
        try {
            file = getContentResolver().openAssetFileDescriptor(uri, "r");
            raw = file == null ? null : file.createInputStream();
        } catch (IOException | RuntimeException exc) {
            if (file != null) {
                file.close();
            }
        }
        if (raw == null) {
            throw new IOException("TRANSFER_OPEN_FAILED");
        }
        try (InputStream in = raw) {
            BackupTransfer.unpack(layout, in, WorldSetup.unpacking(
                    importSession, file.getLength(), KEPT_BY_SERVICE));
        }
    }

    private void confirmTransferInstall() {
        String blocker = transferBlocker();
        if (!blocker.isEmpty()) {
            showProblem(blocker);
            return;
        }
        runSideTask("Checking the backup from the other device", () -> {
            final BackupTransfer.State state = BackupTransfer.state(layout());
            if (state.stage != BackupTransfer.Stage.READY) {
                throw new IOException("TRANSFER_MISSING");
            }
            postUi(() -> new AlertDialog.Builder(this)
                    .setTitle("Replace this device's data?")
                    .setMessage("The other device's backup has " +
                            state.summary() + ". They replace all accounts, " +
                            "characters and bots on this device.\n\nWhat is " +
                            "here now is saved as a backup first; Restore " +
                            "latest backup brings it back. Game data and " +
                            "settings stay.")
                    .setPositiveButton("Replace", (dialog, which) ->
                            startTransferInstall())
                    .setNegativeButton("Cancel", null)
                    .show());
            return "Confirmation requested";
        });
    }

    private void startTransferInstall() {
        String blocker = transferBlocker();
        if (!blocker.isEmpty()) {
            showProblem(blocker);
            return;
        }
        importSession.beginTransfer(SystemClock.elapsedRealtime());
        importSession.copy(ImportFeedback.Copy.savingDevice());
        showImportStart();
        runImport(() -> callTask(() -> withTransferCard(layout -> {
            requireStoppedForBackup();
            readinessCache.invalidate();
            String saved;
            try {
                saved = BackupTransfer.install(layout, nativeLibDir(),
                        loadSettings().worldPort, newBackupName(),
                        () -> importSession.copy(
                                ImportFeedback.Copy.exchangingDevice()));
            } finally {
                readinessCache.invalidate();
            }
            // The data has moved; nothing below may report it as failed.
            importSession.end(ImportFeedback.transferDone(saved,
                    startIsNext(layout)));
            GameServerService.closeStartFailure(layout.stateDir());
            recordSetupProgress();
            return "Accounts and characters moved to this device; its own " +
                    "data is saved as " + saved;
        })));
    }

    private static boolean startIsNext(CompanionLayout layout) {
        try {
            SetupState.Snapshot setup = SetupState.evaluate(layout);
            return setup.gameDataValid && setup.worldBlocker.isEmpty();
        } catch (IOException exc) {
            return false;
        }
    }

    private interface TransferTask {
        String run(CompanionLayout layout) throws Exception;
    }

    /** In a session that has begun; a failure ends it with its card. */
    private String withTransferCard(TransferTask task) throws Exception {
        CompanionLayout layout = null;
        try {
            layout = layout();
            layout.ensureLayout();
            markActivity();
            return task.run(layout);
        } catch (Exception exc) {
            importSession.end(ImportFeedback.transferStopped(
                    ImportRunStore.OUTCOME_CANCELLED.equals(
                            ImportRunStore.classify(exc)),
                    ImportFeedback.report(safeMessage(exc),
                            System.currentTimeMillis()),
                    BackupTransfer.state(layout)));
            throw exc;
        }
    }

    private String discardTransfer() throws IOException {
        if (importSession.running()) {
            throw new IOException("IMPORT_RUNNING");
        }
        CompanionLayout layout = layout();
        BackupTransfer.discard(layout);
        importSession.forgetTransfer();
        final BackupTransfer.State left = BackupTransfer.state(layout);
        postUi(() -> {
            showTransferDiscard(left);
            renderImportCards();
        });
        return "The unpacked backup was removed. This device's data and the " +
                "ZIP file were not changed.";
    }

    private void showTransferDiscard(BackupTransfer.State state) {
        if (transferDiscardButton != null) {
            transferDiscardButton.setVisibility(state.stage ==
                    BackupTransfer.Stage.NONE ? View.GONE : View.VISIBLE);
        }
    }

    Path nativeLibDir() {
        return new File(getApplicationInfo().nativeLibraryDir).toPath();
    }

    private String createGameAccount(String username, String password,
                                     boolean gameMaster) throws Exception {
        CompanionLayout layout = layout();
        layout.ensureLayout();
        HelperRunner.Result result = CompanionOperations.createAccount(
                nativeLib("libcompanion_db.so"), layout,
                new File(getApplicationInfo().nativeLibraryDir).toPath(),
                username, password, gameMaster);
        if (!result.ok() ||
                !result.stdout.contains("COMPANION_DB_ACCOUNT_OK")) {
            throw new IOException("ACCOUNT_CREATE_FAILED " +
                    result.redactedSummary());
        }
        String summary = AccountAdmin.createdSummary(result.stdout,
                gameMaster);
        postUi(() -> {
            if (accountPasswordInput != null) {
                accountPasswordInput.setText("");
            }
            if (accountGmCheck != null) {
                accountGmCheck.setChecked(false);
            }
            invalidateAccountGuideAfterAccountChange();
        });
        return summary;
    }

    private void startControlService() {
        markActivityAsync();
        try {
            startForegroundService(new Intent(this, CompanionService.class));
            showUi("Control service start requested");
        } catch (RuntimeException exc) {
            String message = "Control service start failed: " + safeMessage(exc);
            String hint = FailureHints.hintFromMessage(message);
            showProblem(message + (hint.isEmpty() ? "" : "\nHint: " + hint));
        }
    }

    private void updateGameDataStorageInfo(CompanionLayout layout) {
        long usable;
        try {
            usable = ExtractionStorage.usableSpace(layout.stateDir());
        } catch (Exception exc) {
            usable = -1L;
        }
        gameDataValidatedSummary = SourceValidation.persistedSummary(
                layout.extractionSourceFile());
        gameDataShownFreeBytes = usable;
        final String storageText = storageText(gameDataValidatedSummary,
                usable);
        postUi(() -> {
            if (!destroyed && gameDataStorageView != null) {
                gameDataStorageView.setText(storageText);
            }
        });
    }

    private void updateFreshStorageInfo(long freshFreeBytes) {
        if (freshFreeBytes < 0 ||
                freshFreeBytes == gameDataShownFreeBytes) {
            return;
        }
        gameDataShownFreeBytes = freshFreeBytes;
        final String storageText = storageText(gameDataValidatedSummary,
                freshFreeBytes);
        postUi(() -> {
            if (!destroyed && gameDataStorageView != null) {
                gameDataStorageView.setText(storageText);
            }
        });
    }

    private static String storageText(String validated, long usable) {
        String free = usable >= 0 ?
                ExtractionProgress.formatBytes(usable) : "unavailable";
        String text = "Free space: " + free +
                "\nGenerating needs room for a copy of the game files plus " +
                "about " + ExtractionProgress.formatBytes(
                        2L * ExtractionStorage.GENERATED_SET_BYTES) +
                " while it runs; about half of that stays in use. Checked " +
                "at the start and before every stage.";
        if (validated != null && !validated.isEmpty()) {
            text = validated + "\n" + text;
        }
        return text;
    }

    private void chooseGameDataFolderForRoute(String route) {
        if (askBatteryGuide(false,
                () -> chooseGameDataFolderForRoute(route))) {
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    CompanionLayout layout = layout();
                    layout.ensureLayout();
                    SetupState.setRoute(layout, route);
                    SetupState.Snapshot snapshot = SetupState.evaluate(layout);
                    setupSnapshot = snapshot;
                    postUi(() -> {
                        if (!destroyed && setupCardView != null) {
                            applySetupState(snapshot);
                        }
                    });
                } catch (Exception ignored) {
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
        openTreePicker(route);
    }

    private void openTreePicker(String route) {
        if (askBatteryGuide(false, () -> openTreePicker(route))) {
            return;
        }
        chooseGameDataFolder(SetupState.ROUTE_EXTRACT.equals(route) ?
                REQUEST_GENERATE_TREE : REQUEST_IMPORT_TREE);
    }

    private void invalidateAccountGuideAfterAccountChange() {
        accountCount = null;
        accountCountFailed = false;
        accountCountPending = false;
        accountCountInFlight = "";
        renderAccountGuide();
        if (accountGuideReady && !accountGuideKey.isEmpty()) {
            requestAccountCount(accountGuideKey);
        }
    }

    private String activeExtractionRunId() {
        String live = ExtractionService.currentRunId();
        if (ExtractionStatusStore.validRunId(live)) {
            return live;
        }
        String stored = extractionRunId;
        return ExtractionStatusStore.validRunId(stored) ? stored : "";
    }

    private void pauseExtraction() {
        if (!ExtractionService.isRunning()) {
            showUi("No extraction is running");
            return;
        }
        String runId = activeExtractionRunId();
        if (runId.isEmpty()) {
            showUi("Extraction is still starting; retry pause shortly");
            return;
        }
        try {
            startService(new Intent(this, ExtractionService.class)
                    .setAction(ExtractionService.PAUSE)
                    .putExtra(ExtractionService.EXTRA_RUN_ID, runId));
            showUi("Pausing stops the current map or stage. Completed " +
                    "stages and finished maps are saved; Resume restarts " +
                    "only the unfinished map or stage.");
        } catch (RuntimeException exc) {
            showProblem("Cannot request extraction pause");
        }
    }

    private void confirmCancelExtraction() {
        boolean pausedNow = extractionAvailability != null &&
                ExtractionAvailability.PAUSED.equals(
                        extractionAvailability.state);
        if (!ExtractionService.isRunning() && !pausedNow) {
            showUi("No extraction is running");
            return;
        }
        final String runId = activeExtractionRunId();
        if (runId.isEmpty() && !pausedNow) {
            showUi("Extraction is still starting; retry cancel shortly");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Cancel extraction?")
                .setMessage("Cancel on-phone extraction and remove the " +
                        "private source copy and partial extraction " +
                        "work/output? Completed stages are discarded, so " +
                        "starting again requires selecting the original " +
                        "folder again. The original folder is not changed " +
                        "and existing initialized databases are not " +
                        "deleted; any in-progress database preparation may " +
                        "need to run again.")
                .setPositiveButton("Cancel extraction", (dialog, which) -> {
                    boolean active = ExtractionService.isRunning();
                    boolean paused = extractionAvailability != null &&
                            ExtractionAvailability.PAUSED.equals(
                                    extractionAvailability.state);
                    String currentId = active ?
                            ExtractionService.currentRunId() :
                            extractionRunId;
                    if ((!active && !paused) || !runId.equals(currentId)) {
                        showUi("Extraction already finished or changed");
                        return;
                    }
                    try {
                        startService(new Intent(this,
                                ExtractionService.class).setAction(
                                ExtractionService.CANCEL)
                                .putExtra(ExtractionService.EXTRA_RUN_ID,
                                        runId));
                        showUi("Extraction cancellation requested");
                    } catch (RuntimeException exc) {
                        showProblem("Cannot request extraction cancellation");
                    }
                })
                .setNegativeButton("Keep extracting", null)
                .show();
    }

    private boolean hasGameRepairJournal() {
        try {
            CompanionLayout layout = layout();
            return Files.exists(layout.gameRepairJournal(),
                    LinkOption.NOFOLLOW_LINKS);
        } catch (Exception exc) {
            return true;
        }
    }

    private void chooseRepairSource() {
        if (extractionBusy()) {
            showUi("Extraction is running");
            return;
        }
        if (importBusy()) {
            showUi("Import already running");
            return;
        }
        if (repairing) {
            showUi("Game-data repair already running");
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION |
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQUEST_REPAIR_TREE);
        } catch (Exception exc) {
            showProblem("Folder picker unavailable: " + safeMessage(exc));
        }
    }

    private void launchRepairSourceImport(Uri treeUri) {
        if (extractionBusy()) {
            showUi("Extraction is running");
            return;
        }
        if (importBusy()) {
            showUi("Import already running");
            return;
        }
        if (repairing) {
            showUi("Game-data repair already running");
            return;
        }
        importCancelled = false;
        importing = true;
        runTask("Preparing repair source", () -> {
            try {
                markActivity();
                return prepareRepairSource(treeUri);
            } finally {
                importing = false;
            }
        });
    }

    private String prepareRepairSource(Uri treeUri) throws Exception {
        CompanionLayout layout = layout();
        layout.ensureLayout();
        requireStoppedRuntime();
        if (!Files.isRegularFile(layout.gameManifest(),
                LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(layout.gameManifest())) {
            throw new IOException("GAME_DATA_MANIFEST_MISSING");
        }
        Path sourceRoot = SafImport.prepareRoot(
                layout.gameRepairSourceDir(),
                layout.gameRepairSourceStateDir(), treeUri.toString());
        final long[] lastUiMs = new long[]{0L};
        SafImport.Listener listener = new SafImport.Listener() {
            @Override
            public boolean isCancelled() {
                return importCancelled;
            }

            @Override
            public void heartbeat() throws IOException {
                markActivity();
            }

            @Override
            public void progress(SafImport.Progress progress) {
                long now = System.currentTimeMillis();
                if (now - lastUiMs[0] > 500) {
                    lastUiMs[0] = now;
                    final long files = progress.files;
                    final long bytes = progress.bytes;
                    final long skipped = progress.skipped;
                    postUi(() -> {
                        if (gameDataHealthView != null) {
                            gameDataHealthView.setText(
                                    "Preparing repair source... files=" +
                                            files + " skipped=" + skipped +
                                            " bytes=" + bytes);
                        }
                    });
                }
            }
        };
        String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
        SafImport.Result copied = SafImport.copyTree(
                new AndroidTreeSource(treeUri), rootDocId, sourceRoot,
                SafImport.Limits.DEFAULT, listener);
        if (importCancelled || copied.cancelled) {
            throw new IOException("REPAIR_SOURCE_CANCELLED copied=" +
                    copied.files + " skipped=" + copied.skipped);
        }
        GameDataInspection.RootSearch search =
                GameDataInspection.findDataRoot(sourceRoot);
        if (search.ambiguous) {
            throw new IOException("GAME_DATA_ROOT_AMBIGUOUS candidates=" +
                    search.candidates.size() +
                    "; select a folder with a single dbc/maps/vmaps/mmaps/" +
                    "cameras root");
        }
        if (search.root == null) {
            throw new IOException("GAME_DATA_ROOT_MISSING select a folder " +
                    "containing dbc, maps, vmaps, mmaps and cameras");
        }
        GameDataRepair.Plan plan = GameDataRepair.plan(
                layout.gameDataDir(), layout.gameManifest(), search.root);
        final String planText = plan.describe();
        postUi(() -> {
            if (gameDataHealthView != null) {
                gameDataHealthView.setText(planText);
            }
        });
        boolean journal = Files.exists(layout.gameRepairJournal(),
                LinkOption.NOFOLLOW_LINKS);
        boolean canFinish = plan.actionable(journal);
        if (!canFinish) {
            return planText +
                    "\nNo exact repair can run from this source. Keep the " +
                    "existing data unchanged and choose a complete compatible " +
                    "source or regenerate.";
        }
        final Path repairRoot = search.root;
        postUi(() -> confirmGameDataRepair(plan, repairRoot, planText));
        return "Repair plan ready (replace " + plan.replacementPaths.size() +
                ", quarantine " + plan.quarantinePaths.size() + ")";
    }

    private void confirmGameDataRepair(GameDataRepair.Plan plan,
                                       final Path repairRoot,
                                       String planText) {
        new AlertDialog.Builder(this)
                .setTitle("Repair game data?")
                .setMessage(planText +
                        "\n\nVerified files are reused. The server must be " +
                        "stopped. Damaged and extra files are moved outside " +
                        "game-data into quarantine, replacements are " +
                        "installed from the selected source, and native " +
                        "verification must pass before the ready marker is " +
                        "restored. The manifest stays unchanged.")
                .setPositiveButton("Repair", (dialog, which) ->
                        startGameDataRepair(repairRoot))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void startGameDataRepair(Path sourceRoot) {
        if (repairing) {
            showUi("Game-data repair already running");
            return;
        }
        if (importBusy()) {
            showUi("Import already running");
            return;
        }
        if (extractionBusy()) {
            showUi("Extraction is running");
            return;
        }
        repairing = true;
        importCancelled = false;
        runTask("Repairing game data", () -> {
            try {
                markActivity();
                return repairGameData(sourceRoot);
            } finally {
                repairing = false;
            }
        });
    }

    private String repairGameData(Path sourceRoot) throws Exception {
        CompanionLayout layout = layout();
        layout.ensureLayout();
        requireStoppedRuntime();
        if (ExtractionService.isRunning()) {
            throw new IOException("EXTRACTION_RUNNING");
        }
        GameDataRepair.Result result = GameDataRepair.repair(
                layout, sourceRoot,
                (repairLayout, manifest) -> {
                    HelperRunner.Result verify =
                            CompanionOperations.verifyGameDataForRepair(
                                    nativeLib("libcompanion_data.so"),
                                    repairLayout);
                    if (!verify.ok() || !verify.stdout.contains(
                            "COMPANION_DATA_VERIFY_OK")) {
                        throw new IOException("DATA_VERIFY_FAILED " +
                                verify.redactedSummary());
                    }
                },
                () -> {
                    if (importCancelled) {
                        throw new IOException("REPAIR_CANCELLED");
                    }
                    markActivity();
                });
        SafImport.cleanup(layout.gameRepairSourceDir(),
                layout.gameRepairSourceStateDir());
        invalidateDataCoverage();
        GameDataManifest.Stored stored =
                GameDataManifest.read(layout.gameManifest());
        GameDataInspection.Report after = GameDataInspection.inspect(
                layout.gameDataDir(), stored, true);
        final String reportText = after.describe();
        postUi(() -> {
            if (gameDataHealthView != null) {
                gameDataHealthView.setText(reportText);
            }
            if (dataView != null) {
                dataView.setText(result.summary);
            }
        });
        requestSetupStateRefresh();
        requestDashboardRefresh();
        return result.summary + "\n" + reportText;
    }

    private String checkGameData() throws Exception {
        CompanionLayout layout = layout();
        layout.ensureLayout();
        if (!Files.isRegularFile(layout.gameManifest(),
                LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(layout.gameManifest())) {
            throw new IOException("GAME_DATA_MANIFEST_MISSING");
        }
        GameDataManifest.Stored stored =
                GameDataManifest.read(layout.gameManifest());
        GameDataInspection.Report report = GameDataInspection.inspect(
                layout.gameDataDir(), stored, true);
        StringBuilder text = new StringBuilder(report.describe());
        if (Files.exists(layout.gameRepairJournal(),
                LinkOption.NOFOLLOW_LINKS)) {
            text.append("\nInterrupted repair journal present: " +
                    "choose Repair missing items to verify and finish " +
                    "recovery.");
        }
        final String finalText = text.toString();
        postUi(() -> {
            if (gameDataHealthView != null) {
                gameDataHealthView.setText(finalText);
            }
        });
        return finalText;
    }

    private void chooseGameDataFolder(int request) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION |
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(intent, request);
        } catch (Exception exc) {
            showProblem("Folder picker unavailable: " + safeMessage(exc));
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode,
                                    Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_DB_ZIP) {
            if (resultCode != RESULT_OK || data == null ||
                    data.getData() == null) {
                showUi("Database package import cancelled");
                return;
            }
            final Uri database = data.getData();
            startDatabaseImport(layout -> unpackDatabasePackage(database,
                    layout), false);
            return;
        }
        if (requestCode == REQUEST_TRANSFER_ZIP) {
            if (resultCode != RESULT_OK || data == null ||
                    data.getData() == null) {
                showUi("No backup chosen; nothing was changed");
                return;
            }
            startTransfer(data.getData());
            return;
        }
        if (requestCode == REQUEST_COPY_TREE) {
            if (resultCode != RESULT_OK || data == null ||
                    data.getData() == null) {
                showUi("No folder chosen; nothing was copied");
                return;
            }
            startGameDataCopy(data.getData());
            return;
        }
        if (requestCode == REQUEST_EXPORT) {
            String name = chosenExportName();
            pendingExportName = null;
            restoredExportName = null;
            if (resultCode != RESULT_OK || data == null ||
                    data.getData() == null) {
                showUi("Backup export cancelled");
                return;
            }
            if (name == null) {
                showProblem("It is no longer known which backup this file " +
                        "was for, so nothing was written to it. Tap Export " +
                        "latest backup again.");
                return;
            }
            final Uri exportUri = data.getData();
            runSideTask("Exporting backup", () -> {
                markActivity();
                return exportBackup(name, exportUri);
            });
            return;
        }
        if (requestCode == CharacterPage.REQUEST_OPEN ||
                requestCode == CharacterPage.REQUEST_SAVE) {
            characterPage.answered(requestCode, resultCode, data);
            return;
        }
        if (requestCode == REQUEST_REPAIR_TREE) {
            if (resultCode != RESULT_OK || data == null ||
                    data.getData() == null) {
                showUi("Repair source selection cancelled");
                return;
            }
            Uri repairUri = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(repairUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {
            }
            launchRepairSourceImport(repairUri);
            return;
        }
        if (requestCode != REQUEST_IMPORT_TREE &&
                requestCode != REQUEST_GENERATE_TREE) {
            return;
        }
        String route = requestCode == REQUEST_GENERATE_TREE ?
                SetupState.ROUTE_EXTRACT : SetupState.ROUTE_IMPORT;
        if (resultCode != RESULT_OK || data == null ||
                data.getData() == null) {
            showUi("No folder chosen; nothing was changed");
            return;
        }
        Uri treeUri = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException ignored) {
        }
        launchImport(treeUri, route);
    }

    private void launchImport(Uri treeUri, final String route) {
        String blocker = importBlocker();
        if (!blocker.isEmpty()) {
            refuseImport(blocker);
            return;
        }
        beginImportCard();
        if (SetupState.ROUTE_EXTRACT.equals(route)) {
            lastOriginalSourceUri = treeUri;
            lastOriginalSourceLocale = "";
            setOriginalSourceChecking(
                    "Checking selected original game folder...");
            runOriginalSourceTask("Importing game data", treeUri, "",
                    () -> withImportCard(() -> {
                        markActivity();
                        return importGameData(treeUri, route, false);
                    }));
            return;
        }
        runImport(() -> callTask(() -> withImportCard(() -> {
            markActivity();
            return importGameData(treeUri, route, false);
        })));
    }

    private void startResumeImport() {
        String blocker = importBlocker();
        if (!blocker.isEmpty()) {
            refuseImport(blocker);
            return;
        }
        if (askBatteryGuide(true, this::startResumeImport)) {
            return;
        }
        beginImportCard();
        runImport(() -> callTask(() -> {
            resumeRefusal = "";
            String result = withImportCard(() -> {
                markActivity();
                return resumePreviousImport();
            });
            final String refusal = resumeRefusal;
            if (!refusal.isEmpty()) {
                importSession.refuse(refusal);
                postUi(this::revealImportCard);
            }
            return result;
        }));
    }

    private String refuseResume(String reason) {
        resumeRefusal = reason;
        return reason;
    }

    private String resumePreviousImport() throws Exception {
        CompanionLayout layout = layout();
        layout.ensureLayout();
        String source = SafImport.pendingSource(layout.stateDir());
        ImportProgress priorImport = null;
        try {
            priorImport = ImportRunStore.read(layout);
        } catch (Exception ignored) {
        }
        boolean dataStagesReady = source == null && priorImport != null &&
                ImportProgress.ROUTE_DATA.equals(priorImport.route) &&
                ImportProgress.STATE_RUNNING.equals(priorImport.state) &&
                priorImport.stageComplete(ImportProgress.STAGE_COPY);
        if (source == null && !dataStagesReady) {
            return refuseResume("No interrupted game-data import to resume");
        }
        final Uri treeUri = source == null ? Uri.parse("") :
                Uri.parse(source);
        String route = SetupState.ROUTE_IMPORT;
        try {
            if (SetupState.ROUTE_EXTRACT.equals(
                    SetupState.load(layout).route)) {
                route = SetupState.ROUTE_EXTRACT;
            }
        } catch (Exception ignored) {
        }
        if (dataStagesReady) {
            route = SetupState.ROUTE_IMPORT;
        }
        return importGameData(treeUri, route, true);
    }

    /** A folder that the owner has chosen to be written to. */
    private final class AndroidTreeTarget extends AndroidTreeSource
            implements GameDataExport.Target {
        AndroidTreeTarget(Uri treeUri) {
            super(treeUri);
        }

        private Uri uri(String id) {
            return DocumentsContract.buildDocumentUriUsingTree(treeUri, id);
        }

        @Override
        public String root() {
            return DocumentsContract.getTreeDocumentId(treeUri);
        }

        @Override
        public String create(String parent, String name, boolean folder)
                throws IOException {
            int dot = name.lastIndexOf('.');
            // The type the storage expects for this name; with another one
            // it would add an extension of its own.
            String known = folder || dot < 0 ? null :
                    MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                            name.substring(dot + 1).toLowerCase(Locale.ROOT));
            Uri made;
            try {
                made = DocumentsContract.createDocument(getContentResolver(),
                        uri(parent), folder ?
                                DocumentsContract.Document.MIME_TYPE_DIR :
                                known != null ? known :
                                        "application/octet-stream", name);
            } catch (RuntimeException exc) {
                throw new IOException("EXPORT_CREATE_FAILED", exc);
            }
            if (made == null) {
                throw new IOException("EXPORT_CREATE_FAILED");
            }
            String id = DocumentsContract.getDocumentId(made);
            if (id.endsWith("/" + name) || id.endsWith(":" + name)) {
                return id;
            }
            for (SafImport.Doc doc : children(parent)) {
                if (id.equals(doc.id) && name.equals(doc.name)) {
                    return id;
                }
            }
            delete(id);
            throw new IOException("EXPORT_CREATE_FAILED");
        }

        @Override
        public OutputStream write(String file) throws IOException {
            try {
                OutputStream out = getContentResolver().openOutputStream(
                        uri(file), "wt");
                if (out != null) {
                    return out;
                }
            } catch (RuntimeException exc) {
                throw new IOException("EXPORT_OPEN_FAILED", exc);
            }
            throw new IOException("EXPORT_OPEN_FAILED");
        }

        @Override
        public void delete(String file) throws IOException {
            try {
                if (DocumentsContract.deleteDocument(getContentResolver(),
                        uri(file))) {
                    return;
                }
            } catch (RuntimeException exc) {
                throw new IOException("EXPORT_DELETE_FAILED", exc);
            }
            throw new IOException("EXPORT_DELETE_FAILED");
        }

        @Override
        public long freeBytes(String file) {
            try (ParcelFileDescriptor open = getContentResolver()
                    .openFileDescriptor(uri(file), "r")) {
                StructStatVfs space = Os.fstatvfs(open.getFileDescriptor());
                return space.f_bavail * space.f_frsize;
            } catch (Exception exc) {
                // Not every storage says; a full one ends the copy.
                return -1L;
            }
        }
    }

    private class AndroidTreeSource implements SafImport.TreeSource {
        final Uri treeUri;

        AndroidTreeSource(Uri treeUri) {
            this.treeUri = treeUri;
        }

        @Override
        public List<SafImport.Doc> children(String parentDocId)
                throws IOException {
            Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                    treeUri, parentDocId);
            String[] projection = new String[]{
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED
            };
            List<SafImport.Doc> docs = new ArrayList<>();
            try (Cursor cursor = getContentResolver().query(childrenUri,
                    projection, null, null, null)) {
                if (cursor == null) {
                    throw new IOException("IMPORT_QUERY_FAILED");
                }
                int idIndex = cursor.getColumnIndex(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID);
                int nameIndex = cursor.getColumnIndex(
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME);
                int mimeIndex = cursor.getColumnIndex(
                        DocumentsContract.Document.COLUMN_MIME_TYPE);
                int sizeIndex = cursor.getColumnIndex(
                        DocumentsContract.Document.COLUMN_SIZE);
                int modifiedIndex = cursor.getColumnIndex(
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED);
                if (idIndex < 0 || nameIndex < 0 || mimeIndex < 0) {
                    throw new IOException("IMPORT_QUERY_COLUMNS");
                }
                while (cursor.moveToNext()) {
                    String id = cursor.getString(idIndex);
                    if (id == null) {
                        throw new IOException("IMPORT_QUERY_FAILED");
                    }
                    String name = cursor.getString(nameIndex);
                    String mime = cursor.getString(mimeIndex);
                    long size = sizeIndex >= 0 && !cursor.isNull(sizeIndex) ?
                            cursor.getLong(sizeIndex) : -1L;
                    long modified = modifiedIndex >= 0 &&
                            !cursor.isNull(modifiedIndex) ?
                            cursor.getLong(modifiedIndex) : -1L;
                    docs.add(new SafImport.Doc(id, name, mime, size,
                            modified));
                }
            } catch (RuntimeException exc) {
                throw new IOException("IMPORT_QUERY_FAILED", exc);
            }
            return docs;
        }

        @Override
        public InputStream open(String docId) throws IOException {
            Uri fileUri = DocumentsContract.buildDocumentUriUsingTree(
                    treeUri, docId);
            try {
                InputStream in = getContentResolver().openInputStream(
                        fileUri);
                if (in == null) {
                    throw new IOException("IMPORT_OPEN_FAILED");
                }
                return in;
            } catch (RuntimeException exc) {
                throw new IOException("IMPORT_OPEN_FAILED", exc);
            }
        }
    }

    private String ensureRuntimeAssets() throws Exception {
        assetsCancelled = false;
        CompanionLayout layout = layout();
        layout.ensureLayout();
        final long[] lastUiMs = new long[]{0L};
        RuntimeAssets.Listener listener = new RuntimeAssets.Listener() {
            @Override
            public boolean isCancelled() {
                return assetsCancelled;
            }

            @Override
            public void heartbeat() throws IOException {
                markActivity();
            }

            @Override
            public void progress(RuntimeAssets.Progress progress) {
                long now = System.currentTimeMillis();
                if (now - lastUiMs[0] > 500) {
                    lastUiMs[0] = now;
                    final long completed = progress.completed;
                    final long total = progress.totalFiles;
                    final long skipped = progress.skipped;
                    postUi(() -> dataView.setText(
                            "Preparing runtime assets... files=" +
                                    completed + "/" + total +
                                    " skipped=" + skipped));
                }
            }
        };
        RuntimeAssets.Result result = RuntimeAssets.extract(
                new AndroidAssetSource(getAssets()), layout.runtimeDir(),
                RuntimeAssets.Limits.DEFAULT, listener);
        if (assetsCancelled || result.cancelled) {
            throw new IOException("RUNTIME_ASSET_CANCELLED completed=" +
                    result.completed + "/" + result.totalFiles);
        }
        return "Runtime assets ready (files=" + result.totalFiles +
                ", written=" + result.written + ", skipped=" +
                result.skipped + ", reset=" + result.reset + ")";
    }

    private static int importFiles(long files) {
        return (int) Math.max(0L, Math.min(files, 10000000L));
    }

    private void ensureImportStage(ImportRunStore.Handle run, String stage,
                                   String message, long now)
            throws IOException {
        if (run.progress().stageComplete(stage)) {
            return;
        }
        importSession.record(ImportRunStore.advance(run, stage, 0, -1,
                message, now));
        postUi(this::renderImportCards);
    }

    private void completeImportStage(ImportRunStore.Handle run,
                                     String stage, String message,
                                     long now) throws IOException {
        importSession.record(ImportRunStore.advance(run, stage, 1, 1,
                message, now));
        postUi(this::renderImportCards);
    }

    /** Shows each checked file and honours Cancel between two files. */
    private GameDataManifest.Listener importCheckMeter(
            SafImport.Result copied) {
        final long files = copied == null ? -1L :
                copied.files + copied.skipped;
        final long bytes = copied == null ? -1L : copied.bytes;
        final long started = SystemClock.elapsedRealtime();
        importSession.check(new ImportFeedback.Copy(0L, 0L, 0L, files, bytes,
                0L));
        return (doneFiles, doneBytes) -> {
            failIfImportCancelled();
            importSession.check(new ImportFeedback.Copy(doneFiles, 0L,
                    doneBytes, files, bytes,
                    SystemClock.elapsedRealtime() - started));
        };
    }

    /** Cancel and progress while the helper saves; ends before the switch. */
    private final class ImportSaveMonitor
            implements CompanionOperations.CancellationCheck {
        private String pass = "";
        private long started;

        @Override
        public void check() throws IOException {
            failIfImportCancelled();
        }

        @Override
        public void progress(StagingProgress part) {
            long now = SystemClock.elapsedRealtime();
            if (!part.pass.equals(pass)) {
                pass = part.pass;
                started = now;
            }
            importSession.check(ImportFeedback.Copy.saving(part,
                    now - started));
        }
    }

    private void failIfImportCancelled() throws IOException {
        if (importSession.cancelled()) {
            throw new IOException("IMPORT_CANCELLED");
        }
    }

    private void postImportProgress(ImportRunStore.Handle run, String stage,
                                    int done, int total, String message,
                                    long now) {
        try {
            ImportRunStore.advance(run, stage, done, total, message, now);
        } catch (IOException ignored) {
        }
    }

    private boolean dataTempSourcePresent(CompanionLayout layout) {
        Path root = layout.gameImportDir();
        if (Files.isSymbolicLink(root) ||
                !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        for (String name : GameDataManifest.REQUIRED_ROOTS) {
            Path child = root.resolve(name);
            if (Files.isSymbolicLink(child) ||
                    !Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            try (java.util.stream.Stream<Path> files = Files.list(child)) {
                boolean any = false;
                for (Path entry : (Iterable<Path>) files::iterator) {
                    if (Files.isRegularFile(entry,
                            LinkOption.NOFOLLOW_LINKS) &&
                            !Files.isSymbolicLink(entry)) {
                        any = true;
                        break;
                    }
                }
                if (!any) {
                    return false;
                }
            } catch (IOException exc) {
                return false;
            }
        }
        return true;
    }

    private boolean privateOriginalSourcePresent(CompanionLayout layout) {
        Path data = layout.gameImportDir().resolve("Data");
        if (Files.isSymbolicLink(data) ||
                !Files.isDirectory(data, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try (java.util.stream.Stream<Path> entries = Files.list(data)) {
            for (Path entry : (Iterable<Path>) entries::iterator) {
                if (Files.isRegularFile(entry,
                        LinkOption.NOFOLLOW_LINKS) &&
                        !Files.isSymbolicLink(entry)) {
                    return true;
                }
            }
        } catch (IOException exc) {
            return false;
        }
        return false;
    }

    private boolean stagedGameDataValid(CompanionLayout layout) {
        if (!CompanionOperations.hasStagedGameDataMarker(layout) ||
                !CompanionOperations.hasValidStagedMarker(layout)) {
            return false;
        }
        if (Files.exists(layout.gameManifestPending(),
                LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try {
            return SetupState.evaluate(layout).gameDataValid;
        } catch (IOException exc) {
            return false;
        }
    }

    private String applyImportRecovery(ImportRunStore.Handle run,
                                       CompanionLayout layout)
            throws IOException {
        final boolean staged = stagedGameDataValid(layout);
        final boolean temp = dataTempSourcePresent(layout);
        final boolean original = privateOriginalSourcePresent(layout);
        final boolean persisted = SourceValidation.hasPersisted(
                layout.extractionSourceFile());
        ImportRecovery.Evidence evidence = new ImportRecovery.Evidence() {
            @Override
            public boolean stagedDataValid() {
                return staged;
            }

            @Override
            public boolean tempSourcePresent() {
                return temp;
            }

            @Override
            public boolean privateSourcePresent() {
                return original;
            }

            @Override
            public boolean persistedSourceValid() {
                return persisted;
            }
        };
        ImportRecovery.Decision decision =
                ImportRecovery.evaluate(run.progress(), evidence);
        if (!decision.rewinds()) {
            return "";
        }
        ImportRunStore.restartStage(run, decision.stage, decision.reason,
                System.currentTimeMillis());
        return decision.reason;
    }

    private String importGameData(Uri treeUri, String route, boolean resume)
            throws Exception {
        if (SetupState.ROUTE_EXTRACT.equals(route)) {
            CompanionLayout layout = layout();
            layout.ensureLayout();
            ImportProgress prior = resume ? ImportRunStore.read(layout) :
                    null;
            if (prior != null &&
                    ImportProgress.ROUTE_ORIGINAL.equals(prior.route) &&
                    ImportProgress.STATE_RUNNING.equals(prior.state) &&
                    !prior.locale.isEmpty()) {
                return copyAndValidateOriginalSource(treeUri,
                        prior.locale, true);
            }
            return prepareOriginalGameSource(treeUri);
        }
        CompanionLayout layout = layout();
        layout.ensureLayout();
        requireStoppedRuntime();
        ImportRunStore.Handle importRun = ImportRunStore.begin(layout,
                ImportProgress.ROUTE_DATA, "", resume,
                System.currentTimeMillis());
        try {
            return importGameDataBody(treeUri, importRun);
        } catch (Exception exc) {
            if (!isRecoveryRestart(exc)) {
                try {
                    ImportRunStore.fail(importRun, exc, safeMessage(exc),
                            System.currentTimeMillis());
                } catch (Exception ignored) {
                }
            }
            throw exc;
        } finally {
            importSession.record(importRun.progress());
            importRun.close();
        }
    }

    private static boolean isRecoveryRestart(Throwable error) {
        String message = error == null ? null : error.getMessage();
        return message != null &&
                message.contains("IMPORT_RECOVERY_RESTART");
    }

    private String importGameDataBody(Uri treeUri,
                                      ImportRunStore.Handle importRun)
            throws Exception {
        CompanionLayout layout = layout();
        layout.ensureLayout();
        applyImportRecovery(importRun, layout);
        AndroidTreeSource treeSource = new AndroidTreeSource(treeUri);
        String rootDocId = null;
        GameDataInspection.TreeRootSearch treeRoot = null;
        Path importRoot = null;
        GameDataManifest.Result manifest = null;
        SafImport.Result copied = null;
        long now = System.currentTimeMillis();
        if (!ImportRunStore.stageComplete(importRun,
                ImportProgress.STAGE_PREFLIGHT)) {
            ensureImportStage(importRun, ImportProgress.STAGE_PREFLIGHT,
                    "Checking import source", now);
            rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
            treeRoot = GameDataInspection.findDataRoot(treeSource, rootDocId);
            if (treeRoot.hasDataFolder && treeRoot.docId == null) {
                throw new IOException("EXTRACTION_SOURCE_ROUTE_REQUIRED Use " +
                        "Generate from MoP 5.4.8 folder for original game " +
                        "archives.");
            }
            if (treeRoot.ambiguous) {
                throw new IOException("GAME_DATA_ROOT_AMBIGUOUS candidates=" +
                        treeRoot.candidates.size() +
                        "; select a folder with a single dbc/maps/vmaps/mmaps/" +
                        "cameras set.");
            }
            if (treeRoot.docId == null) {
                throw new IOException("GAME_DATA_ROOT_MISSING select a folder " +
                        "containing dbc, maps, vmaps, mmaps and cameras");
            }
            if (treeRoot.rootHasData) {
                throw new IOException("EXTRACTION_SOURCE_ROUTE_REQUIRED Use " +
                        "Generate from MoP 5.4.8 folder for original game " +
                        "archives.");
            }
            GameDataExport.requireFinished(treeSource, treeRoot.docId);
            String previousRoot = SafImport.pendingRoot(layout.stateDir());
            if (!treeRoot.rel.equals(previousRoot)) {
                SafImport.cleanup(layout.gameImportDir(), layout.stateDir());
            }
            CompanionOperations.requireStagingPreflight(
                    nativeLib("libcompanion_data.so"), layout);
            importRoot = SafImport.prepareRoot(layout.gameImportDir(),
                    layout.stateDir(), treeUri.toString());
            SafImport.savePendingRoot(layout.stateDir(), treeRoot.rel);
            completeImportStage(importRun, ImportProgress.STAGE_PREFLIGHT,
                    "Import source checked", System.currentTimeMillis());
        }
        if (!ImportRunStore.stageComplete(importRun,
                ImportProgress.STAGE_COPY)) {
            ensureImportStage(importRun, ImportProgress.STAGE_COPY,
                    "Copying game data", System.currentTimeMillis());
            if (treeRoot == null) {
                if (rootDocId == null) {
                    rootDocId = DocumentsContract.getTreeDocumentId(
                            treeUri);
                }
                treeRoot = GameDataInspection.findDataRoot(treeSource, rootDocId);
                if (treeRoot.docId == null) {
                    throw new IOException("GAME_DATA_ROOT_MISSING select a " +
                            "folder containing dbc, maps, vmaps, mmaps and " +
                            "cameras");
                }
            }
            if (importRoot == null) {
                importRoot = SafImport.prepareRoot(layout.gameImportDir(),
                        layout.stateDir(), treeUri.toString());
            }
            final long[] lastUiMs = new long[]{0L};
            final Path copyTarget = importRoot;
            final ImportCopyMeter meter = new ImportCopyMeter();
            SafImport.Listener listener = new SafImport.Listener() {
                @Override
                public void listed(long files, long bytes)
                        throws IOException {
                    ExtractionStorage.requireImport(usableFreeBytes(layout),
                            bytes, ExtractionStorage.treeBytes(copyTarget));
                    meter.listed(files, bytes);
                }

                @Override
                public boolean isCancelled() {
                    return importSession.cancelled();
                }

                @Override
                public void heartbeat() throws IOException {
                    markActivity();
                }

                @Override
                public void progress(SafImport.Progress progress) {
                    meter.update(progress);
                    long time = System.currentTimeMillis();
                    if (time - lastUiMs[0] > 500) {
                        lastUiMs[0] = time;
                        final long files = progress.files;
                        final long bytes = progress.bytes;
                        final long skipped = progress.skipped;
                        final String message = "Importing files=" + files +
                                " skipped=" + skipped + " bytes=" + bytes;
                        postImportProgress(importRun,
                                ImportProgress.STAGE_COPY,
                                importFiles(files), -1, message, time);
                    }
                }
            };
            try {
                copied = SafImport.copyRoots(
                treeSource, treeRoot.docId,
                        GameDataManifest.REQUIRED_ROOTS, copyTarget,
                        SafImport.Limits.DEFAULT, listener);
            } catch (IOException exc) {
                if (sourceChanged(exc)) {
                    SafImport.cleanup(copyTarget, layout.stateDir());
                }
                throw exc;
            }
            if (importSession.cancelled() || copied.cancelled) {
                throw new IOException("IMPORT_CANCELLED copied=" +
                        copied.files + " skipped=" + copied.skipped);
            }
            GameDataExport.keepList(treeSource, treeRoot.docId,
                    layout.gameImportList());
            completeImportStage(importRun, ImportProgress.STAGE_COPY,
                    "Source copy complete files=" + copied.files,
                    System.currentTimeMillis());
            importRoot = layout.gameImportDir();
        }
        if (!ImportRunStore.stageComplete(importRun,
                ImportProgress.STAGE_MANIFEST)) {
            ensureImportStage(importRun, ImportProgress.STAGE_MANIFEST,
                    "Generating manifest", System.currentTimeMillis());
            if (importRoot == null) {
                importRoot = layout.gameImportDir();
            }
            if (isOriginalMpqImport(importRoot)) {
                SafImport.cleanup(importRoot, layout.stateDir());
                SourceValidation.clearPersisted(
                        layout.extractionSourceFile());
                throw new IOException("EXTRACTION_SOURCE_ROUTE_REQUIRED Use " +
                        "Generate from MoP 5.4.8 folder for original game " +
                        "archives.");
            }
            SourceValidation.clearPersisted(layout.extractionSourceFile());
            manifest = GameDataManifest.generate(importRoot,
                    GameDataManifest.localeOf(importRoot, "enUS"),
                    "android-companion-saf-import",
                    importCheckMeter(copied));
            completeImportStage(importRun, ImportProgress.STAGE_MANIFEST,
                    "Manifest generated (" + manifest.fileCount +
                            " files)", System.currentTimeMillis());
        }
        if (!ImportRunStore.stageComplete(importRun,
                ImportProgress.STAGE_STAGE)) {
            ensureImportStage(importRun, ImportProgress.STAGE_STAGE,
                    "Staging verified game data",
                    System.currentTimeMillis());
            if (importRoot == null) {
                importRoot = layout.gameImportDir();
            }
            if (manifest == null) {
                manifest = GameDataManifest.generate(importRoot,
                        GameDataManifest.localeOf(importRoot, "enUS"),
                        "android-companion-saf-import",
                        importCheckMeter(null));
            }
            failIfImportCancelled();
            try {
                GameDataExport.requireSame(layout.gameImportList(), manifest);
            } catch (IOException exc) {
                // The next try has to copy again.
                SafImport.cleanup(importRoot, layout.stateDir());
                throw exc;
            }
            stageVerifiedGameData(layout, importRoot, manifest);
            Files.deleteIfExists(layout.gameImportList());
            completeImportStage(importRun, ImportProgress.STAGE_STAGE,
                    "Staged and verified game data",
                    System.currentTimeMillis());
        }
        final ExtractionAvailability available =
                ExtractionAvailability.of(ExtractionAvailability.AVAILABLE,
                        false, "", 0);
        if (!ImportRunStore.stageComplete(importRun,
                ImportProgress.STAGE_CLEANUP)) {
            ensureImportStage(importRun, ImportProgress.STAGE_CLEANUP,
                    "Cleaning import root", System.currentTimeMillis());
            try {
                ExtractionStatusStore.clear(layout.extractionStatusFile());
                extractionRunId = "";
            } catch (Exception ignored) {
            }
            SafImport.cleanup(importRoot != null ? importRoot :
                    layout.gameImportDir(), layout.stateDir());
            layout.ensureLayout();
            postUi(() -> applyExtractionAvailability(available));
            completeImportStage(importRun, ImportProgress.STAGE_CLEANUP,
                    "Import root cleaned", System.currentTimeMillis());
        } else {
            layout.ensureLayout();
            postUi(() -> applyExtractionAvailability(available));
        }
        boolean databaseReady = false;
        String databaseNote = "Database ready.";
        if (!ImportRunStore.stageComplete(importRun,
                ImportProgress.STAGE_DATABASE)) {
            ensureImportStage(importRun, ImportProgress.STAGE_DATABASE,
                    "Preparing private database",
                    System.currentTimeMillis());
            try {
                databaseNote = ensurePrivateDatabaseForSetup();
                SetupState.Snapshot snapshot = SetupState.evaluate(layout);
                databaseReady = snapshot.dbValid;
            } catch (Exception exc) {
                databaseNote = "Database preparation needs attention: " +
                        safeMessage(exc);
                databaseReady = false;
            }
            if (databaseReady) {
                completeImportStage(importRun,
                        ImportProgress.STAGE_DATABASE,
                        "Database ready", System.currentTimeMillis());
            } else {
                ImportRunStore.failCode(importRun, "DATABASE_PENDING",
                        databaseNote, System.currentTimeMillis());
            }
        } else {
            databaseReady = true;
        }
        if (databaseReady && ImportProgress.STATE_RUNNING.equals(
                importRun.progress().state)) {
            String recovery = applyImportRecovery(importRun, layout);
            if (!recovery.isEmpty()) {
                throw new IOException("IMPORT_RECOVERY_RESTART " +
                        recovery);
            }
            ImportRunStore.finish(importRun, System.currentTimeMillis());
        }
        StringBuilder summary = new StringBuilder(
                "Game data staged and verified");
        if (manifest != null) {
            summary.append("\nFiles: ").append(manifest.fileCount)
                    .append("\nDBC: ").append(manifest.coverage("dbc"))
                    .append(" Maps: ").append(manifest.coverage("maps"))
                    .append(" Vmaps: ").append(manifest.coverage("vmaps"))
                    .append(" Mmaps: ").append(manifest.coverage("mmaps"))
                    .append(" Cameras: ").append(
                            manifest.coverage("cameras"));
        }
        if (copied != null) {
            summary.append("\nCopied: ").append(copied.files)
                    .append(", unchanged skipped: ").append(copied.skipped)
                    .append(", bytes: ").append(copied.bytes);
        }
        summary.append("\n").append(databaseNote);
        final String summaryText = summary.toString();
        postUi(() -> dataView.setText(summaryText));
        return databaseReady ? "Game data import complete" :
                "Game data staged; database needs preparation";
    }

    private long usableFreeBytes(CompanionLayout layout) {
        try {
            return ExtractionStorage.usableSpace(layout.stateDir());
        } catch (Exception exc) {
            return -1L;
        }
    }

    private static boolean sourceChanged(IOException exc) {
        return SafImport.isSourceChanged(exc);
    }

    private IOException sourceFailure(SourceValidation.Result result) {
        String message = result.reason();
        String friendly = result.userMessage();
        if (!friendly.isEmpty()) {
            message = message + " " + friendly;
        }
        return new IOException(message);
    }

    private void applyOriginalSourceStatus(String message, boolean error,
                                           boolean retryable) {
        if (sourceCheckView != null) {
            sourceCheckView.setText(message);
            sourceCheckView.setTextColor(error ?
                    DashboardTheme.GOLD : DashboardTheme.SECONDARY);
        }
        if (sourceCheckRetryButton != null) {
            if (retryable) {
                sourceCheckRetryButton.setVisibility(View.VISIBLE);
                sourceCheckRetryButton.setEnabled(true);
                sourceCheckRetryButton.setText(
                        lastOriginalSourceLocale == null ||
                                lastOriginalSourceLocale.isEmpty() ?
                                "Retry original folder check" :
                                "Retry " + lastOriginalSourceLocale +
                                        " check");
            } else if (error && lastOriginalSourceFailed &&
                    lastOriginalSourceUri != null) {
                sourceCheckRetryButton.setVisibility(View.VISIBLE);
                sourceCheckRetryButton.setEnabled(true);
                sourceCheckRetryButton.setText("Choose folder again");
            } else {
                sourceCheckRetryButton.setVisibility(View.GONE);
                sourceCheckRetryButton.setEnabled(false);
            }
        }
    }

    private void applyOriginalSourceInfo(String message) {
        lastOriginalSourceFailed = false;
        lastOriginalSourceFailure = "";
        originalSourceVerified = false;
        applyOriginalSourceStatus(message, false, false);
    }

    /**
     * Whether and how to start is said by the card of the extraction, which
     * knows. Here is only what has become of the chosen folder.
     */
    private void showCheckedSource(Uri treeUri, String locale,
                                   String summary) {
        postUi(() -> {
            if (!destroyed) {
                applyOriginalSourceInfo("Original " + locale + " game " +
                        "folder checked. Nothing has been copied yet.");
                confirmOriginalGameSource(treeUri, locale, summary);
            }
        });
    }

    private void showVerifiedSource(String locale, String facts) {
        postUi(() -> {
            if (!destroyed) {
                extractionAvailability = ExtractionAvailability.of(
                        ExtractionAvailability.AVAILABLE, true, "", 0);
                applyExtractionAvailability(extractionAvailability);
                if (dataView != null) {
                    dataView.setText(facts);
                }
                applyOriginalSourceInfo("Original " + locale +
                        " game files verified.");
                originalSourceVerified = true;
            }
        });
    }

    /** Takes back what the run has overtaken, but never an error. */
    private void settleOriginalSourceNote(
            ExtractionAvailability availability) {
        if (sourceCheckView == null || lastOriginalSourceFailed) {
            return;
        }
        boolean over = originalSourceVerified ?
                ExtractionAvailability.ACTION_CHOOSE_SOURCE.equals(
                        availability.action) :
                ExtractionAvailability.RUNNING.equals(availability.state);
        if (over && sourceCheckView.getText().length() > 0) {
            applyOriginalSourceInfo("");
        }
    }

    private void setOriginalSourceChecking(final String message) {
        postUi(() -> {
            if (destroyed) {
                return;
            }
            originalSourceVerified = false;
            if (sourceCheckView != null) {
                sourceCheckView.setText(message);
                sourceCheckView.setTextColor(DashboardTheme.SECONDARY);
            }
            if (sourceCheckRetryButton != null &&
                    lastOriginalSourceFailed) {
                sourceCheckRetryButton.setVisibility(View.VISIBLE);
                sourceCheckRetryButton.setEnabled(false);
                sourceCheckRetryButton.setText("Checking...");
            } else if (sourceCheckRetryButton != null) {
                sourceCheckRetryButton.setVisibility(View.GONE);
                sourceCheckRetryButton.setEnabled(false);
            }
        });
    }

    private void setOriginalSourceInfo(final String message) {
        postUi(() -> {
            if (!destroyed) {
                applyOriginalSourceInfo(message);
            }
        });
    }

    private boolean hasPersistedReadPermission(Uri uri) {
        if (uri == null) {
            return false;
        }
        for (UriPermission permission :
                getContentResolver().getPersistedUriPermissions()) {
            if (uri.equals(permission.getUri()) &&
                    permission.isReadPermission()) {
                return true;
            }
        }
        return false;
    }

    private void retryOriginalSourceCheck() {
        if (lastOriginalSourceUri == null ||
                !hasPersistedReadPermission(lastOriginalSourceUri)) {
            lastOriginalSourceFailed = false;
            lastOriginalSourceFailure = "";
            setOriginalSourceInfo("Folder access expired. Choose the folder " +
                    "again to retry.");
            chooseGameDataFolderForRoute(SetupState.ROUTE_EXTRACT);
            return;
        }
        if (lastOriginalSourceLocale == null ||
                lastOriginalSourceLocale.isEmpty()) {
            launchImport(lastOriginalSourceUri, SetupState.ROUTE_EXTRACT);
            return;
        }
        startOriginalSourceCheck(lastOriginalSourceUri,
                lastOriginalSourceLocale);
    }

    private void postOriginalSourceFailure(final Uri treeUri,
                                           final String locale,
                                           final Exception exc) {
        final String message = safeMessage(exc);
        final String hint = FailureHints.hintFromMessage(message);
        final String shown = "Check failed: " + message +
                (hint.isEmpty() || message.contains(hint) ?
                        "" : "\nHint: " + hint) +
                "\n\nCheck the selected folder or retry" +
                (locale == null || locale.isEmpty() ?
                        "." : " " + locale + ".");
        postUi(() -> {
            if (destroyed) {
                return;
            }
            if (treeUri != null) {
                lastOriginalSourceUri = treeUri;
            }
            if (locale != null && !locale.isEmpty()) {
                lastOriginalSourceLocale = locale;
            }
            boolean canRetry = hasPersistedReadPermission(treeUri);
            lastOriginalSourceFailed = true;
            lastOriginalSourceFailure = shown;
            applyOriginalSourceStatus(shown, true, canRetry);
            String title = "Game data check failed" +
                    (locale == null || locale.isEmpty() ?
                            "" : " (" + locale + ")");
            String retryLabel = locale == null || locale.isEmpty() ?
                    "Retry" : "Retry " + locale;
            AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                    .setTitle(title)
                    .setMessage(shown);
            if (canRetry) {
                dialog.setPositiveButton(retryLabel, (d, which) ->
                                retryOriginalSourceCheck())
                        .setNegativeButton("Choose folder again",
                                (d, which) ->
                                        chooseGameDataFolderForRoute(
                                                SetupState.ROUTE_EXTRACT));
            } else {
                dialog.setPositiveButton("Choose folder again",
                        (d, which) -> chooseGameDataFolderForRoute(
                                SetupState.ROUTE_EXTRACT));
            }
            dialog.show();
        });
    }

    private static boolean originalSourceCancelled(Throwable exc) {
        for (Throwable current = exc; current != null;
             current = current.getCause()) {
            String message = current.getMessage();
            if (message != null &&
                    (message.startsWith("IMPORT_CANCELLED") ||
                            message.startsWith("EXTRACTION_CANCELLED"))) {
                return true;
            }
        }
        return false;
    }

    private void runOriginalSourceTask(final String label,
                                       final Uri treeUri,
                                       final String locale,
                                       final Callable<String> task) {
        final int generation = ++originalSourceGeneration;
        logResult(label + "...");
        Runnable work = () -> {
            Exception failure = null;
            String result = "";
            try {
                result = task.call();
            } catch (Exception exc) {
                failure = exc;
            } finally {
                importing = false;
            }
            if (generation != originalSourceGeneration) {
                return;
            }
            if (failure != null) {
                if (originalSourceCancelled(failure)) {
                    setOriginalSourceInfo(
                            "Cancelled. Completed checks remain saved.");
                    logResult("Cancelled");
                } else {
                    postOriginalSourceFailure(treeUri, locale, failure);
                }
                return;
            }
            logResult(result);
        };
        if (importSession.running()) {
            runImport(work);
            return;
        }
        try {
            executor.execute(work);
        } catch (RuntimeException exc) {
            importing = false;
            postOriginalSourceFailure(treeUri, locale, exc);
        }
    }

    private SourceValidation.Result checkOriginalPreflight(
            SourceValidation.TreeScan scan, String locale, long freeBytes,
            long presentBytes) throws IOException {
        SourceValidation.Result pre = SourceValidation.preflight(
                scan, locale);
        if (!SourceValidation.OK.equals(pre.code)) {
            throw sourceFailure(pre);
        }
        pre = SourceValidation.requireSpace(pre, freeBytes, presentBytes);
        if (!SourceValidation.OK.equals(pre.code)) {
            throw sourceFailure(pre);
        }
        return pre;
    }

    private String prepareOriginalGameSource(Uri treeUri) throws Exception {
        CompanionLayout layout = layout();
        layout.ensureLayout();
        requireStoppedRuntime();
        AndroidTreeSource source = new AndroidTreeSource(treeUri);
        String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
        SourceValidation.TreeScan scan =
                SourceValidation.scanTree(source, rootDocId);
        SourceValidation.Result pre =
                SourceValidation.preflight(scan, null);
        if (SourceValidation.PICK_LOCALE.equals(pre.code)) {
            final List<String> options =
                    new ArrayList<>(pre.localeOptions);
            if (options.isEmpty()) {
                throw sourceFailure(pre);
            }
            setOriginalSourceChecking("Choose a language for the " +
                    "original game folder.");
            postUi(() -> promptExtractionLocale(treeUri, options));
            return "Several languages found. Choose one language to " +
                    "extract.";
        }
        if (!SourceValidation.OK.equals(pre.code)) {
            throw sourceFailure(pre);
        }
        long freeBytes = usableFreeBytes(layout);
        long presentBytes = SourceValidation.presentBytes(layout);
        pre = SourceValidation.requireSpace(pre, freeBytes, presentBytes);
        if (!SourceValidation.OK.equals(pre.code)) {
            throw sourceFailure(pre);
        }
        final String summary = pre.plan.summary(freeBytes, presentBytes);
        final String locale = pre.plan.locale;
        showCheckedSource(treeUri, locale, summary);
        return "Folder layout checked: client target " +
                SourceValidation.CLIENT_BUILD + " (expected data chain " +
                SourceValidation.CHAIN_HEAD + ") locale=" + locale +
                ". Confirm to copy and verify.";
    }

    private void promptExtractionLocale(final Uri treeUri,
                                        final List<String> options) {
        if (destroyed) {
            return;
        }
        final String[] labels = options.toArray(new String[0]);
        new AlertDialog.Builder(this)
                .setTitle("Choose game language")
                .setItems(labels, (dialog, which) -> {
                    if (which < 0 || which >= options.size()) {
                        return;
                    }
                    startOriginalSourceCheck(treeUri, options.get(which));
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void startOriginalSourceCheck(final Uri treeUri,
                                          final String locale) {
        if (extractionBusy()) {
            showUi("Extraction is running");
            return;
        }
        if (repairing) {
            showUi("Game-data repair is running");
            return;
        }
        if (importBusy()) {
            showUi("Import already running");
            return;
        }
        importCancelled = false;
        importing = true;
        lastOriginalSourceUri = treeUri;
        lastOriginalSourceLocale = locale;
        setOriginalSourceChecking("Checking original game folder for " +
                locale + "...");
        runOriginalSourceTask("Checking original game folder (" + locale +
                ")", treeUri, locale, () -> {
                    markActivity();
                    return checkOriginalGameSource(treeUri, locale);
                });
    }

    private String checkOriginalGameSource(Uri treeUri, String locale)
            throws Exception {
        CompanionLayout layout = layout();
        layout.ensureLayout();
        requireStoppedRuntime();
        AndroidTreeSource source = new AndroidTreeSource(treeUri);
        String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
        SourceValidation.TreeScan scan =
                SourceValidation.scanTree(source, rootDocId);
        long freeBytes = usableFreeBytes(layout);
        long presentBytes = SourceValidation.presentBytes(layout);
        SourceValidation.Result pre = checkOriginalPreflight(
                scan, locale, freeBytes, presentBytes);
        final String summary = pre.plan.summary(freeBytes, presentBytes);
        final String selected = pre.plan.locale;
        showCheckedSource(treeUri, selected, summary);
        return "Ready to copy " + pre.plan.archives.size() +
                " archives for " + selected + ". Confirm to prepare.";
    }

    private void confirmOriginalGameSource(final Uri treeUri,
                                           final String locale,
                                           String summary) {
        if (destroyed) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Prepare original game data?")
                .setMessage(summary +
                        "\n\nOnly the listed archives are copied into " +
                        "private app storage; the original folder stays " +
                        "read-only. The private copy is checked again with " +
                        "the bundled extractor before extraction is enabled.")
                .setPositiveButton("Copy and validate", (dialog, which) ->
                        startOriginalSourceCopy(treeUri, locale))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void startOriginalSourceCopy(final Uri treeUri,
                                         final String locale) {
        String blocker = importBlocker();
        if (!blocker.isEmpty()) {
            refuseImport(blocker);
            return;
        }
        lastOriginalSourceUri = treeUri;
        lastOriginalSourceLocale = locale;
        beginImportCard();
        setOriginalSourceChecking("Copying and validating " + locale +
                " original game archives...");
        runOriginalSourceTask("Preparing original game data", treeUri,
                locale, () -> withImportCard(() -> {
                    markActivity();
                    return copyAndValidateOriginalSource(
                            treeUri, locale, false);
                }));
    }

    private String copyAndValidateOriginalSource(Uri treeUri, String locale,
                                                 boolean resume)
            throws Exception {
        CompanionLayout layout = layout();
        layout.ensureLayout();
        requireStoppedRuntime();
        ImportRunStore.Handle importRun = ImportRunStore.begin(layout,
                ImportProgress.ROUTE_ORIGINAL,
                locale == null ? "" : locale, resume,
                System.currentTimeMillis());
        try {
            return copyAndValidateOriginalSourceBody(treeUri, locale,
                    importRun);
        } catch (Exception exc) {
            if (!isRecoveryRestart(exc)) {
                try {
                    ImportRunStore.fail(importRun, exc, safeMessage(exc),
                            System.currentTimeMillis());
                } catch (Exception ignored) {
                }
            }
            throw exc;
        } finally {
            importSession.record(importRun.progress());
            importRun.close();
        }
    }

    private String copyAndValidateOriginalSourceBody(Uri treeUri,
                                                      String locale,
                                                      ImportRunStore.Handle
                                                              importRun)
            throws Exception {
        CompanionLayout layout = layout();
        layout.ensureLayout();
        applyImportRecovery(importRun, layout);
        String activeLocale = locale;
        if (activeLocale == null || activeLocale.isEmpty()) {
            activeLocale = importRun.progress().locale;
        }
        if (activeLocale == null || activeLocale.isEmpty()) {
            throw new IOException("IMPORT_LOCALE_MISSING");
        }
        final String copyLocale = activeLocale;
        AndroidTreeSource source = new AndroidTreeSource(treeUri);
        String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
        SourceValidation.TreeScan scan = null;
        SourceValidation.Result pre = null;
        List<SafImport.Selection> selections = new ArrayList<>();
        Path importRoot = null;
        SafImport.Result copied = null;
        SourceValidation.Result verified = null;
        long now = System.currentTimeMillis();
        boolean needSource = !ImportRunStore.stageComplete(importRun,
                ImportProgress.STAGE_RECHECK);
        if (needSource) {
            scan = SourceValidation.scanTree(source, rootDocId);
            long freeBytes = usableFreeBytes(layout);
            long presentBytes = SourceValidation.presentBytes(layout);
            pre = checkOriginalPreflight(scan, activeLocale, freeBytes,
                    presentBytes);
            if (!ImportRunStore.stageComplete(importRun,
                    ImportProgress.STAGE_PREFLIGHT)) {
                ensureImportStage(importRun,
                        ImportProgress.STAGE_PREFLIGHT,
                        "Checking original game source", now);
                for (String rel : pre.plan.archives) {
                    String docId = scan.docId(rel);
                    SourceValidation.Entry entry = scan.entry(rel);
                    if (docId == null || docId.isEmpty() ||
                            entry == null) {
                        throw new IOException(
                                "EXTRACTION_SOURCE_CHANGED " + rel);
                    }
                    long size = entry.size < 0L ? -1L : entry.size;
                    selections.add(new SafImport.Selection(rel, docId,
                            size));
                }
                CompanionOperations.requireStagingPreflight(
                        nativeLib("libcompanion_data.so"), layout);
                importRoot = SafImport.prepareRoot(
                        layout.gameImportDir(), layout.stateDir(),
                        treeUri.toString());
                SourceValidation.clearPersisted(
                        layout.extractionSourceFile());
                completeImportStage(importRun,
                        ImportProgress.STAGE_PREFLIGHT,
                        "Original game source checked",
                        System.currentTimeMillis());
            }
            if (!ImportRunStore.stageComplete(importRun,
                    ImportProgress.STAGE_COPY)) {
                ensureImportStage(importRun, ImportProgress.STAGE_COPY,
                        "Copying original game archives",
                        System.currentTimeMillis());
                if (selections.isEmpty()) {
                    for (String rel : pre.plan.archives) {
                        String docId = scan.docId(rel);
                        SourceValidation.Entry entry = scan.entry(rel);
                        if (docId == null || docId.isEmpty() ||
                                entry == null) {
                            throw new IOException(
                                    "EXTRACTION_SOURCE_CHANGED " + rel);
                        }
                        long size = entry.size < 0L ? -1L :
                                entry.size;
                        selections.add(new SafImport.Selection(rel, docId,
                                size));
                    }
                }
                if (importRoot == null) {
                    importRoot = SafImport.prepareRoot(
                            layout.gameImportDir(), layout.stateDir(),
                            treeUri.toString());
                }
                final long[] lastUiMs = new long[]{0L};
                final Path copyTarget = importRoot;
                final ImportCopyMeter meter = new ImportCopyMeter();
                SafImport.Listener listener = new SafImport.Listener() {
                    @Override
                    public void listed(long files, long bytes) {
                        meter.listed(files, bytes);
                    }

                    @Override
                    public boolean isCancelled() {
                        return importSession.cancelled();
                    }

                    @Override
                    public void heartbeat() throws IOException {
                        markActivity();
                    }

                    @Override
                    public void progress(SafImport.Progress progress) {
                        meter.update(progress);
                        long time = System.currentTimeMillis();
                        if (time - lastUiMs[0] > 500) {
                            lastUiMs[0] = time;
                            final long files = progress.files;
                            final long bytes = progress.bytes;
                            final long skipped = progress.skipped;
                            final String message =
                                    "Copying original game archives files=" +
                                            files + " skipped=" + skipped +
                                            " bytes=" + bytes;
                            postImportProgress(importRun,
                                    ImportProgress.STAGE_COPY,
                                    importFiles(files), -1, message,
                                    time);
                        }
                    }
                };
                try {
                    copied = SafImport.copySelection(source, selections,
                            copyTarget, SafImport.Limits.DEFAULT, listener);
                } catch (IOException exc) {
                    if (sourceChanged(exc)) {
                        SafImport.cleanup(copyTarget, layout.stateDir());
                        SourceValidation.clearPersisted(
                                layout.extractionSourceFile());
                    }
                    throw exc;
                }
                if (importSession.cancelled() || copied.cancelled) {
                    throw new IOException("IMPORT_CANCELLED copied=" +
                            copied.files + " skipped=" + copied.skipped);
                }
                completeImportStage(importRun,
                        ImportProgress.STAGE_COPY,
                        "Original archives copied files=" + copied.files,
                        System.currentTimeMillis());
                importRoot = layout.gameImportDir();
            }
            if (!ImportRunStore.stageComplete(importRun,
                    ImportProgress.STAGE_RECHECK)) {
                ensureImportStage(importRun,
                        ImportProgress.STAGE_RECHECK,
                        "Rechecking original source",
                        System.currentTimeMillis());
                if (importRoot == null) {
                    importRoot = layout.gameImportDir();
                }
                Map<String, Long> copiedSizes = new LinkedHashMap<>();
                for (String rel : pre.plan.archives) {
                    copiedSizes.put(rel,
                            Files.size(importRoot.resolve(rel)));
                }
                try {
                    SourceValidation.TreeScan recheck =
                            SourceValidation.scanTree(source, rootDocId);
                    if (!SourceValidation.selectionUnchanged(scan, recheck,
                            pre.plan.archives, copiedSizes)) {
                        throw new SafImport.ChangedException(
                                "EXTRACTION_SOURCE_CHANGED");
                    }
                } catch (IOException exc) {
                    if (sourceChanged(exc)) {
                        SafImport.cleanup(importRoot, layout.stateDir());
                        SourceValidation.clearPersisted(
                                layout.extractionSourceFile());
                    }
                    throw exc;
                }
                if (importSession.cancelled()) {
                    long files = copied == null ? 0L : copied.files;
                    long skipped = copied == null ? 0L :
                            copied.skipped;
                    throw new IOException("IMPORT_CANCELLED copied=" +
                            files + " skipped=" + skipped);
                }
                Set<String> keep = new LinkedHashSet<>(
                        pre.plan.archives);
                SafImport.pruneSelection(importRoot, keep);
                completeImportStage(importRun,
                        ImportProgress.STAGE_RECHECK,
                        "Original source unchanged",
                        System.currentTimeMillis());
            }
        }
        if (importRoot == null) {
            importRoot = layout.gameImportDir();
        }
        if (!ImportRunStore.stageComplete(importRun,
                ImportProgress.STAGE_VERIFY)) {
            ensureImportStage(importRun, ImportProgress.STAGE_VERIFY,
                    "Validating private copy with bundled extractor",
                    System.currentTimeMillis());
            setOriginalSourceChecking("Validating private " + copyLocale +
                    " copy with bundled extractor...");
            verified = SourceValidation.verifyPrivateSource(
                    importRoot, nativeLib("libmapextractor.so"),
                    activeLocale);
            if (!SourceValidation.OK.equals(verified.code)) {
                SafImport.cleanup(importRoot, layout.stateDir());
                SourceValidation.clearPersisted(
                        layout.extractionSourceFile());
                layout.ensureLayout();
                throw sourceFailure(verified);
            }
            completeImportStage(importRun, ImportProgress.STAGE_VERIFY,
                    "Private copy verified",
                    System.currentTimeMillis());
        }
        if (!ImportRunStore.stageComplete(importRun,
                ImportProgress.STAGE_PERSIST)) {
            ensureImportStage(importRun, ImportProgress.STAGE_PERSIST,
                    "Saving verified original source",
                    System.currentTimeMillis());
            if (verified == null) {
                verified = SourceValidation.verifyPrivateSource(
                        importRoot, nativeLib("libmapextractor.so"),
                        activeLocale);
                if (!SourceValidation.OK.equals(verified.code)) {
                    SafImport.cleanup(importRoot, layout.stateDir());
                    SourceValidation.clearPersisted(
                            layout.extractionSourceFile());
                    layout.ensureLayout();
                    throw sourceFailure(verified);
                }
            }
            SourceValidation.persist(layout.extractionSourceFile(),
                    verified);
            ExtractionStatusStore.Stored marked =
                    ExtractionRunStore.markAvailable(layout);
            extractionRunId = marked.runId;
            completeImportStage(importRun, ImportProgress.STAGE_PERSIST,
                    "Verified original source ready",
                    System.currentTimeMillis());
        }
        if (ImportProgress.STATE_RUNNING.equals(
                importRun.progress().state)) {
            String recovery = applyImportRecovery(importRun, layout);
            if (!recovery.isEmpty()) {
                throw new IOException("IMPORT_RECOVERY_RESTART " +
                        recovery);
            }
            ImportRunStore.finish(importRun, System.currentTimeMillis());
        }
        StringBuilder facts = new StringBuilder(verified != null ?
                verified.describe() : "Original game files verified");
        if (copied != null) {
            facts.append("\nCopied: ").append(copied.files)
                    .append(", unchanged skipped: ").append(copied.skipped)
                    .append(", bytes: ").append(copied.bytes);
        }
        showVerifiedSource(copyLocale, facts.toString());
        return facts.toString();
    }

    private boolean isOriginalMpqImport(Path importRoot) {
        Path data = importRoot.resolve("Data");
        if (Files.isSymbolicLink(data) ||
                !Files.isDirectory(data, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        boolean completeLoose = true;
        for (String rootName : GameDataManifest.REQUIRED_ROOTS) {
            Path root = importRoot.resolve(rootName);
            if (Files.isSymbolicLink(root) ||
                    !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
                completeLoose = false;
                break;
            }
        }
        return !completeLoose;
    }

    private boolean extractionSourceReady(CompanionLayout layout) {
        Path data = layout.gameImportDir().resolve("Data");
        return !importBusy() && !Files.isSymbolicLink(data) &&
                Files.isDirectory(data, LinkOption.NOFOLLOW_LINKS) &&
                SourceValidation.hasPersisted(
                        layout.extractionSourceFile());
    }

    private void requestExtractionStateRefresh() {
        if (ExtractionService.isRunning()) {
            ExtractionAvailability live =
                    ExtractionService.currentAvailability();
            if (live == null) {
                live = ExtractionAvailability.of(
                        ExtractionAvailability.RUNNING, true, "", -1);
            }
            extractionAvailability = live;
            final ExtractionAvailability current = live;
            final ExtractionProgress liveProgress =
                    ExtractionService.currentProgress();
            String liveId = ExtractionService.currentRunId();
            if (ExtractionStatusStore.validRunId(liveId)) {
                extractionRunId = liveId;
            } else if (liveProgress == null ||
                    !ExtractionStatusStore.validRunId(
                            liveProgress.runId)) {
                extractionRunId = "";
            }
            if (liveProgress != null) {
                extractionProgress = liveProgress;
            }
            postUi(() -> {
                applyExtractionAvailability(current);
                applyExtractionProgressView(extractionProgress);
            });
            return;
        }
        executor.execute(() -> {
            try {
                if (extractionBusy()) {
                    return;
                }
                CompanionLayout layout = layout();
                layout.ensureLayout();
                updateGameDataStorageInfo(layout);
                boolean sourceReady = extractionSourceReady(layout);
                long now = System.currentTimeMillis();
                ExtractionRunStore.Snapshot snapshot =
                        ExtractionRunStore.reconcileIfIdle(layout, now);
                ExtractionStatusStore.Stored stored = snapshot.status;
                ExtractionProgress progress = snapshot.progress;
                boolean blocked = snapshot.childBusy || snapshot.parentBusy;
                String state = ExtractionAvailability.AVAILABLE;
                String reason = "";
                String runId = "";
                boolean corrupt = snapshot.corrupt;
                if (corrupt) {
                    state = ExtractionAvailability.FAILED;
                    reason = "EXTRACTION_STATUS_RECOVERY_REQUIRED";
                    stored = null;
                    progress = null;
                } else if (stored != null) {
                    state = stored.state;
                    reason = stored.reason;
                    runId = stored.runId;
                    if (ExtractionAvailability.RUNNING.equals(state) &&
                            blocked) {
                        state = ExtractionAvailability.FAILED;
                        reason = "EXTRACTION_CHILD_BUSY";
                        progress = null;
                    } else if (ExtractionAvailability.RUNNING.equals(
                            state)) {
                        ExtractionAvailability recovered =
                                ExtractionAvailability.recover(state,
                                        sourceReady);
                        state = recovered.state;
                        reason = ExtractionAvailability.INTERRUPTED + ": " +
                                ExtractionNote.interruption(
                                        AndroidAppEnds.read(this),
                                        progress == null ? 0L :
                                                progress.updatedAtMillis);
                        if (progress != null && progress.running()) {
                            progress = progress.failedDelta(0L, now,
                                    ExtractionAvailability.INTERRUPTED);
                        }
                    }
                }
                boolean prerequisites = !corrupt && !blocked &&
                        sourceReady && stored != null &&
                        (ExtractionAvailability.AVAILABLE.equals(state) ||
                         ExtractionAvailability.FAILED.equals(state) ||
                         ExtractionAvailability.PAUSED.equals(state));
                int percent = progress != null && progress.overallPercent >= 0 ?
                        progress.overallPercent : 0;
                final ExtractionAvailability availability =
                        ExtractionAvailability.of(state, prerequisites,
                                reason, percent);
                final ExtractionProgress progressSnapshot = progress;
                final String runIdSnapshot = runId;
                if (extractionBusy()) {
                    return;
                }
                extractionAvailability = availability;
                extractionProgress = progressSnapshot;
                extractionRunId = runIdSnapshot;
                postUi(() -> {
                    if (!extractionBusy()) {
                        applyExtractionAvailability(availability);
                        applyExtractionProgressView(progressSnapshot);
                    }
                });
            } catch (Exception ignored) {
            }
        });
    }

    private void onExtractionAction() {
        ExtractionAvailability current = extractionAvailability;
        if (current != null &&
                ExtractionAvailability.ACTION_CHOOSE_SOURCE.equals(
                        current.action)) {
            chooseGameDataFolderForRoute(SetupState.ROUTE_EXTRACT);
            return;
        }
        if (current != null &&
                ExtractionAvailability.ACTION_REPAIR.equals(current.action)) {
            chooseGameDataRepair();
            return;
        }
        startExtraction();
    }

    private void chooseGameDataRepair() {
        if (extractionBusy()) {
            showUi("Extraction is running");
            return;
        }
        if (importBusy() || repairing) {
            showUi("Game-data work is already running");
            return;
        }
        try {
            CompanionLayout layout = layout();
            layout.ensureLayout();
            if (!Files.isRegularFile(layout.gameManifest(),
                    LinkOption.NOFOLLOW_LINKS) ||
                    Files.isSymbolicLink(layout.gameManifest())) {
                showUi("Game-data manifest is missing. Choose the original " +
                        "folder again or import a complete game-data set.");
                return;
            }
        } catch (Exception exc) {
            showProblem("Cannot check game data: " + safeMessage(exc));
            return;
        }
        chooseRepairSource();
    }

    private void startExtraction() {
        if (extractionBusy()) {
            showUi("Extraction already running");
            return;
        }
        if (repairing) {
            showUi("Game-data repair must finish before extraction");
            return;
        }
        if (importBusy()) {
            showUi("Import must finish before extraction");
            return;
        }
        if (hasGameRepairJournal()) {
            showUi("Finish interrupted game-data repair first");
            return;
        }
        // Its prompt to start has been followed.
        importSession.clearGameDataOutcome();
        postUi(this::renderImportCards);
        int startTemperature = readBatteryTemperatureDeciC();
        if (ExtractionThermal.tooHotToStart(startTemperature)) {
            String reason = ExtractionThermal.hotStartReason(startTemperature);
            ExtractionAvailability hot = ExtractionAvailability.of(
                    ExtractionAvailability.FAILED, true, reason, 0);
            extractionAvailability = hot;
            applyExtractionAvailability(hot);
            String hint = FailureHints.hintFromMessage(reason);
            showProblem(hot.statusText +
                    (hint.isEmpty() ? "" : "\nHint: " + hint));
            return;
        }
        ExtractionAvailability run = extractionAvailability;
        if (askBatteryGuide(run != null && run.interrupted(),
                this::startExtraction)) {
            return;
        }
        String expectedRunId = extractionRunId == null ? "" :
                extractionRunId;
        if (!ExtractionStatusStore.validRunId(expectedRunId)) {
            expectedRunId = "";
        }
        extractionGate.asked(SystemClock.elapsedRealtime());
        extractionRunId = "";
        extractionAvailability = ExtractionAvailability.of(
                ExtractionAvailability.RUNNING, true, "", -1);
        postUi(() -> applyExtractionAvailability(extractionAvailability));
        try {
            startForegroundService(new Intent(this, ExtractionService.class)
                    .setAction(ExtractionService.START)
                    .putExtra(ExtractionService.EXTRA_RUN_ID,
                            expectedRunId));
            showUi(ExtractionNote.STARTING);
        } catch (RuntimeException exc) {
            extractionGate.answered();
            boolean sourceReady = false;
            try {
                CompanionLayout layout = layout();
                layout.ensureLayout();
                sourceReady = extractionSourceReady(layout);
            } catch (Exception ignored) {
            }
            ExtractionAvailability failed = ExtractionAvailability.of(
                    ExtractionAvailability.FAILED, sourceReady,
                    "FOREGROUND_SERVICE_START_FAILED", 0);
            extractionAvailability = failed;
            postUi(() -> applyExtractionAvailability(failed));
            String hint = FailureHints.hintFromMessage(
                    "FOREGROUND_SERVICE_START_FAILED");
            showProblem("Cannot start extraction foreground service. Keep app " +
                    "visible and retry." +
                    (hint.isEmpty() ? "" : "\nHint: " + hint));
        }
    }

    private void stageVerifiedGameData(CompanionLayout layout, Path source,
            GameDataManifest.Result manifest) throws IOException {
        invalidateDataCoverage();
        CompanionOperations.stageVerifiedGameData(
                nativeLib("libcompanion_data.so"), layout, source, manifest,
                new ImportSaveMonitor(), () -> {
                    failIfImportCancelled();
                    importSession.check(ImportFeedback.Copy.switching());
                });
        invalidateDataCoverage();
        requestSetupStateRefresh();
    }

    private String verifyStagedData() throws Exception {
        CompanionLayout layout = layout();
        layout.ensureLayout();
        HelperRunner.Result result = CompanionOperations.verifyGameData(
                nativeLib("libcompanion_data.so"), layout);
        if (!result.ok() ||
                !result.stdout.contains("COMPANION_DATA_VERIFY_OK")) {
            invalidateDataCoverage();
            throw new IOException("DATA_VERIFY_FAILED " +
                    result.redactedSummary());
        }
        invalidateDataCoverage();
        requestDashboardRefresh();
        final String text = "Staged game data verified";
        postUi(() -> dataView.setText(text));
        return text;
    }

    private void requireStoppedForBackup() throws Exception {
        requireStoppedRuntime();
    }

    /**
     * Like requireStoppedRuntime, but also accepts a session that has died,
     * such as a failed start. The helper then proves, under the runtime lock,
     * that none of its processes is left.
     */
    private void requireEndedRuntime(CompanionLayout layout)
            throws Exception {
        if (GameServerService.isActionPending()) {
            throw new IOException("RUNTIME_NOT_STOPPED");
        }
        ensureBackendConfig();
        Path backend = nativeLib("libcompanion_backend.so");
        HelperRunner.Result status = HelperRunner.status(backend,
                layout.backendConfig());
        JSONObject root = new JSONObject(status.ok() ? status.stdout : "{}");
        if (!ServerLifecycle.isConfirmedLost(
                root.optString("failure_class", ""),
                root.optBoolean("recovery_safe", false),
                root.optString("identity", ""),
                root.optBoolean("identity_verified", false))) {
            requireStoppedRuntime();
            return;
        }
        HelperRunner.Result ended = HelperRunner.prepare(backend,
                layout.backendConfig(), java.time.Duration.ofSeconds(
                        Math.min(3600L,
                                loadSettings().shutdownTimeout + 120L)),
                true);
        if (!ended.ok() ||
                !ended.stdout.contains("COMPANION_PREPARE_STOPPED")) {
            String code = ended.errorCode();
            throw new IOException(code.isEmpty() ? "RUNTIME_NOT_STOPPED" :
                    code + ended.safeStage());
        }
    }

    /**
     * For changes of the server's own files: proven to have ended, and kept
     * from starting until the caller is done.
     */
    StoppedHold holdStopped(CompanionLayout layout) throws Exception {
        requireEndedRuntime(layout);
        if (PortSync.hasPending(layout)) {
            Path libs = new File(getApplicationInfo().nativeLibraryDir)
                    .toPath();
            PortSync.recover(layout, loadSettings(), libs,
                    CompanionOperations.realmUpdater(layout, libs));
        }
        return StoppedHold.acquire(nativeLib("libcompanion_backend.so"),
                layout.backendConfig());
    }

    private void requireStoppedRuntime() throws Exception {
        ensureBackendConfig();
        CompanionLayout layout = layout();
        HelperRunner.Result status = HelperRunner.status(
                nativeLib("libcompanion_backend.so"), layout.backendConfig());
        String state = "";
        if (status.ok()) {
            try {
                state = new JSONObject(status.stdout).optString("state", "");
            } catch (Exception ignored) {
                state = "";
            }
        }
        BackupGuard.requireStopped(status, state);
    }

    private static String newBackupName() throws IOException {
        SimpleDateFormat stamp = new SimpleDateFormat("yyyyMMdd-HHmmss",
                Locale.US);
        stamp.setTimeZone(TimeZone.getTimeZone("UTC"));
        String name = "backup-" + stamp.format(new Date());
        if (!BACKUP_NAME.matcher(name).matches()) {
            throw new IOException("INVALID_BACKUP_NAME");
        }
        return name;
    }

    private String createBackup() throws Exception {
        requireStoppedForBackup();
        CompanionLayout layout = layout();
        layout.ensureLayout();
        String name = newBackupName();
        HelperRunner.Result result = CompanionOperations.backup(
                nativeLib("libcompanion_backup.so"), layout, name);
        if (!result.ok() ||
                !result.stdout.contains("COMPANION_BACKUP_OK")) {
            throw new IOException("BACKUP_FAILED " + result.redactedSummary());
        }
        try {
            final String backupsFinal = formatBackupList();
            final String localFinal = localStateSummary(layout);
            postUi(() -> {
                backupView.setText(backupsFinal);
                dataView.setText(localFinal);
            });
        } catch (Exception ignored) {
        }
        return "Backup created: " + name;
    }

    private void confirmRestoreLatest() {
        runTask("Finding latest backup", () -> {
            markActivity();
            requireStoppedForBackup();
            List<BackupCatalog.Entry> entries = BackupCatalog.scan(layout());
            BackupCatalog.Entry latest = BackupCatalog.latestUsable(entries);
            if (latest == null) {
                return entries.isEmpty() ?
                        "No backups found" :
                        "No usable backups found; check Refresh backup list";
            }
            final String name = latest.name;
            postUi(() -> new AlertDialog.Builder(this)
                    .setTitle("Restore latest backup")
                    .setMessage("Restore " + name +
                            "? The server must be stopped. This replaces the current database and configuration with the backup. Game data and original files are not changed.")
                    .setPositiveButton("Restore this backup",
                            (dialog, which) -> runTask(
                            "Restoring backup", () -> {
                                markActivity();
                                return restoreBackup(name);
                            }))
                    .setNegativeButton("Cancel", null)
                    .show());
            return "Restore confirmation requested for " + name;
        });
    }

    private void startExportLatest() {
        runSideTask("Selecting backup to export", () -> {
            markActivity();
            if (pendingExportName != null) {
                return "Backup export already in progress";
            }
            List<BackupCatalog.Entry> entries = BackupCatalog.scan(layout());
            BackupCatalog.Entry latest = BackupCatalog.latestUsable(entries);
            if (latest == null) {
                return entries.isEmpty() ?
                        "No backups found" :
                        "No usable backups found; check Refresh backup list";
            }
            final String name = latest.name;
            pendingExportName = name;
            restoredExportName = null;
            postUi(() -> {
                try {
                    Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("application/zip");
                    intent.putExtra(Intent.EXTRA_TITLE, "loa-" + name + ".zip");
                    startActivityForResult(intent, REQUEST_EXPORT);
                } catch (RuntimeException exc) {
                    pendingExportName = null;
                    showProblem("Failed: EXPORT_PICKER_UNAVAILABLE\nHint: " +
                            FailureHints.hint("EXPORT_PICKER_UNAVAILABLE"));
                }
            });
            return "Choose export location for " + name;
        });
    }

    private String exportBackup(String name, Uri destination) throws Exception {
        CompanionLayout layout = layout();
        layout.ensureLayout();
        OutputStream raw;
        try {
            raw = getContentResolver().openOutputStream(destination, "wt");
        } catch (Exception exc) {
            throw new IOException("EXPORT_OPEN_FAILED");
        }
        if (raw == null) {
            throw new IOException("EXPORT_OPEN_FAILED");
        }
        try (OutputStream out = new BufferedOutputStream(raw)) {
            BackupExporter.export(layout, name, out);
        } catch (Exception exc) {
            try {
                getContentResolver().delete(destination, null, null);
            } catch (Exception ignored) {
            }
            String message = exc.getMessage() == null ? "" : exc.getMessage();
            if (message.startsWith("BACKUP_") ||
                    message.startsWith("EXPORT_") ||
                    "SHA256_UNAVAILABLE".equals(message)) {
                throw exc;
            }
            throw new IOException("EXPORT_FAILED");
        }
        return "Backup exported: " + name +
                ". It holds your accounts and characters: keep the file " +
                "private. On another phone choose it under Backups.";
    }

    private String restoreBackup(String name) throws Exception {
        requireStoppedForBackup();
        CompanionLayout layout = layout();
        layout.ensureLayout();
        // The ports of this installation, not the ones in the backup.
        CompanionSettings settings = loadSettings();
        HelperRunner.Result result = CompanionOperations.restore(
                nativeLib("libcompanion_backup.so"), layout, name);
        if (!result.ok() ||
                !result.stdout.contains("COMPANION_RESTORE_OK")) {
            throw new IOException("RESTORE_FAILED " + result.redactedSummary());
        }
        Path libs = nativeLibDir();
        PortSync.adoptRestored(layout, settings, libs,
                CompanionOperations.realmUpdater(layout, libs));
        try {
            final String localFinal = localStateSummary(layout);
            postUi(() -> dataView.setText(localFinal));
        } catch (Exception ignored) {
        }
        return "Backup restored: " + name;
    }

    private String saveSettings(String authText, String worldText,
                                String controlText, String idleText,
                                String batteryStopText,
                                String batteryStartText, String botsText,
                                boolean powerStop) throws Exception {
        CompanionSettings existing = loadSettings();
        CompanionSettings settings = loadSettings();
        settings.authPort = parseSetting("auth_port", authText);
        settings.worldPort = parseSetting("world_port", worldText);
        settings.controlPort = parseSetting("control_port", controlText);
        settings.idleTimeout = parseSetting("idle_timeout", idleText);
        settings.batteryStopPercent = parseSetting("battery_stop_percent",
                batteryStopText);
        settings.batteryStartMinPercent = parseSetting(
                "battery_start_min_percent", batteryStartText);
        settings.playerbotsBots = parseSetting("playerbots_bots", botsText);
        settings.onPowerSave = powerStop ? "stop" : "ignore";
        settings.validate();
        if (!applySettings(existing, settings)) {
            return "Settings saved (no changes)";
        }
        return "Saved. Applies next time the server starts " +
                "(restart the control service for its port).";
    }

    /** False if nothing was different. Changes need a stopped server. */
    private boolean applySettings(CompanionSettings existing,
                                  CompanionSettings settings)
            throws Exception {
        boolean changed = CompanionSettings.backendChanged(existing, settings);
        if (changed) {
            requireStoppedRuntime();
        }
        CompanionLayout layout = layout();
        layout.ensureLayout();
        Path nativeLibDir =
                new File(getApplicationInfo().nativeLibraryDir).toPath();
        PortSync.RealmUpdater updater =
                CompanionOperations.realmUpdater(layout, nativeLibDir);
        if (PortSync.hasPending(layout)) {
            requireStoppedRuntime();
            PortSync.recover(layout, existing, nativeLibDir, updater);
            throw new IOException("SETTINGS_RECOVERED_RETRY");
        }
        PortSync.apply(layout, existing, settings, nativeLibDir, updater,
                saved -> saved.save(layout.settingsFile()));
        if (changed) {
            settingsChanged(settings);
        } else {
            postUi(() -> applySettingsFields(settings));
        }
        return changed;
    }

    /** Saved ones: what was found out about the server before is outdated. */
    void settingsChanged(CompanionSettings settings) {
        readinessCache.invalidate();
        postUi(() -> applySettingsFields(settings));
    }

    private int parseSetting(String name, String raw) throws IOException {
        String value = raw == null ? "" : raw.trim();
        if (!value.matches("[0-9]{1,10}")) {
            throw new IOException("INVALID_SETTING " + name);
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException exc) {
            throw new IOException("INVALID_SETTING " + name);
        }
    }

    private String copyDiagnostics() throws Exception {
        CompanionLayout layout = layout();
        layout.ensureLayout();
        StringBuilder out = new StringBuilder();
        out.append(AppIdentity.title()).append(" ")
                .append(AppIdentity.VERSION)
                .append(" diagnostics (redacted)\n");
        if (CompanionOperations.hasCompletedDbInit(layout)) {
            out.append("db_init=complete\n");
        } else {
            out.append("db_init=not-initialized\n");
        }
        out.append("game_manifest=")
                .append(CompanionOperations.hasGameDataManifest(layout) ?
                        "present" : "absent").append("\n");
        try {
            out.append("settings=")
                    .append(loadSettings().diagnosticsSummary()).append("\n");
        } catch (Exception exc) {
            out.append("settings=unavailable\n");
        }
        try {
            out.append("game_data_gaps=")
                    .append(GameDataGaps.find(layout).diagnostics())
                    .append("\n");
        } catch (IOException | RuntimeException exc) {
            out.append("game_data_gaps=unavailable\n");
        }
        ExtractionProgress extraction = extractionProgress;
        out.append("extraction=").append(extraction == null ? "none" :
                extraction.state + "; " + extraction.numbersText().replace(
                        "\n", "; ")).append("\n");
        List<String> backups = CompanionOperations.listBackups(layout);
        out.append("backups=").append(backups.size()).append("\n");
        ensureBackendConfig();
        HelperRunner.Result status = HelperRunner.status(
                nativeLib("libcompanion_backend.so"), layout.backendConfig());
        out.append("status=").append(status.redactedSummary()).append("\n");
        String steps = "";
        String memory = "";
        FailureRecord recorded = FailureRecord.empty();
        if (status.ok()) {
            try {
                JSONObject root = new JSONObject(status.stdout);
                steps = root.optString("loading_steps", "");
                memory = root.optString("memory_mb", "");
                recorded = GameServerService.recordedFailure(root);
                out.append("runtime_state=")
                        .append(root.optString("state", "unknown")).append("\n");
                JSONObject db = root.optJSONObject("database");
                if (db != null) {
                    out.append("database_state=")
                            .append(db.optString("state", "unknown"))
                            .append("\n");
                }
            } catch (Exception ignored) {
                out.append("runtime_state=unparsed\n");
            }
        }
        out.append(AppEnd.report(newestFailure(layout), recorded,
                AndroidAppEnds.read(this), steps, memory));
        out.append(DesiredRun.report(layout, System.currentTimeMillis()));
        out.append("battery_mode=").append(batteryMode())
                .append(" low_memory_kills_reported=")
                .append(PressureWatch.lowMemoryReported()).append("\n");
        out.append(PressureLog.report(layout));
        HelperRunner.Result readiness = HelperRunner.readiness(
                nativeLib("libcompanion_backend.so"), layout.backendConfig());
        out.append("readiness=").append(readiness.redactedSummary())
                .append("\n");
        final String summary = out.toString();
        postUi(() -> {
            ClipboardManager clipboard = getSystemService(
                    ClipboardManager.class);
            if (clipboard != null) {
                clipboard.setPrimaryClip(ClipData.newPlainText(
                        "LoA diagnostics", summary));
            }
        });
        return "Redacted diagnostics copied (no tokens, logs, or pairing codes)";
    }

    /** Looks something up for a screen, which shows itself what came of it. */
    void lookUp(Runnable task) {
        executor.execute(task);
    }

    /** For actions that must not meet a running import. */
    void runTask(String label, Callable<String> task) {
        if (importSession.running()) {
            showProblem(waitForImport());
            return;
        }
        runSideTask(label, task);
    }

    /**
     * Runs one action; its button shows it from the tap to the result. Direct
     * calls touch neither game data nor the database nor the server.
     */
    void runSideTask(String label, Callable<String> task) {
        final Button control = lastControl;
        final boolean queued = pendingTasks.getAndIncrement() > 0;
        postUi(() -> taskNote(control, queued ? ActionNote.waiting(label) :
                ActionNote.busy(label), true));
        executor.execute(() -> {
            if (queued) {
                postUi(() -> taskNote(control, ActionNote.busy(label),
                        false));
            }
            final ActionNote end;
            try {
                end = callTask(task);
            } finally {
                pendingTasks.decrementAndGet();
            }
            postUi(() -> endTask(control, end));
        });
    }

    private void taskNote(Button control, ActionNote note, boolean reveal) {
        if (control == null) {
            showStatus(note, null);
        } else {
            noteAction(control, note, reveal);
        }
    }

    private void endTask(Button control, ActionNote end) {
        ActionSlot slot = actionSlots.get(control);
        ActionNote held = slot == null ? null : slot.held;
        if (slot != null) {
            slot.held = null;
        }
        taskNote(control, held == null ||
                end.tone == ActionNote.Tone.FAILED ? end : held, false);
    }

    private ActionNote callTask(Callable<String> task) {
        ActionNote end;
        try {
            end = ActionNote.done(task.call());
        } catch (Exception exc) {
            long now = System.currentTimeMillis();
            end = ActionNote.failed(safeMessage(exc), new SimpleDateFormat(
                    "HH:mm", Locale.US).format(new Date(now)), now);
        }
        logResult(end.text);
        return end;
    }

    private String safeMessage(Exception exc) {
        String message = exc.getMessage();
        if (message == null || message.trim().isEmpty()) {
            return exc.getClass().getSimpleName();
        }
        String trimmed = message.trim();
        if (trimmed.length() > 400) {
            trimmed = trimmed.substring(0, 400);
        }
        return trimmed.replaceAll("[\\x00-\\x1f\\x7f]", " ");
    }

    void postUi(final Runnable action) {
        runOnUiThread(() -> {
            if (!destroyed) {
                action.run();
            }
        });
    }

    /** An answer to the last tap, beside the button that was tapped. */
    private void showUi(String text) {
        logResult(text);
        postUi(() -> answer(lastControl, ActionNote.done(text)));
    }

    void showProblem(String text) {
        showProblemAt(lastControl, text);
    }

    /** For what a dialog started: its answer goes below this button. */
    void answerAt(Button control) {
        lastControl = control;
    }

    /** Its subject is gone. What still runs says its own last word. */
    void forgetAnswer(Button control) {
        ActionSlot slot = actionSlots.get(control);
        if (slot != null && !slot.busy()) {
            slot.clear();
        }
    }

    /** For answers that come later, when another button may be the last. */
    void showProblemAt(Button control, String text) {
        logResult(text);
        postUi(() -> answer(control, ActionNote.problem(text)));
    }

    private void answer(Button control, ActionNote note) {
        ActionSlot slot = actionSlots.get(control);
        if (slot != null && slot.busy()) {
            // Its task still runs: say it at the end, keep the button blocked.
            slot.held = note;
            return;
        }
        // Only scroll to it when it answers the last tap.
        taskNote(control, note, control == lastControl);
    }

    /**
     * News nobody tapped for. {@code home} is the view that shows it in full;
     * the strip repeats it only while that view is out of sight.
     */
    private void showStatus(ActionNote note, View home) {
        if (!note.text.isEmpty()) {
            logResult(note.text);
        }
        postUi(() -> {
            if (note.text.isEmpty()) {
                statusSlot.clear();
                return;
            }
            if (statusSlot.seen && statusSlot.note != null &&
                    statusSlot.note.text.equals(note.text)) {
                return;
            }
            statusSlot.home = home;
            noteAction(null, note, false);
        });
    }

    private void logResult(String text) {
        postUi(() -> {
            if (outputView != null) {
                outputView.setText(text);
            }
        });
    }

    /** One action's note and where it is shown. UI thread only. */
    private final class ActionSlot {
        private final Button control;
        private View home;
        private TextView view;
        private ActionNote note;
        private ActionNote held;
        private String name = "";
        private boolean seen;

        ActionSlot(Button control) {
            this.control = control;
        }

        boolean busy() {
            return note != null && note.tone == ActionNote.Tone.BUSY;
        }

        void show(ActionNote next) {
            boolean wasBusy = busy();
            note = next;
            seen = false;
            if (control == null) {
                return;
            }
            name = control.getText().toString();
            if (wasBusy != busy()) {
                control.setAlpha(busy() ? 0.55f : 1.0f);
            }
            if (view == null) {
                view = insertBelow(control);
            }
            if (view == null) {
                return;
            }
            view.setVisibility(next.text.isEmpty() ? View.GONE :
                    View.VISIBLE);
            view.setTextColor(next.tone == ActionNote.Tone.FAILED ?
                    DashboardTheme.GOLD : DashboardTheme.HEADER);
            if (!next.text.contentEquals(view.getText())) {
                view.setText(next.text);
            }
        }

        void clear() {
            note = null;
            if (view != null) {
                view.setVisibility(View.GONE);
            }
        }
    }

    private TextView insertBelow(View control) {
        View anchor = control;
        ViewParent parent = control.getParent();
        while (parent instanceof LinearLayout && ((LinearLayout) parent)
                .getOrientation() == LinearLayout.HORIZONTAL) {
            anchor = (View) parent;
            parent = anchor.getParent();
        }
        if (!(parent instanceof LinearLayout)) {
            return null;
        }
        TextView view = textView("", 14f, DashboardTheme.HEADER, true);
        view.setAccessibilityLiveRegion(
                View.ACCESSIBILITY_LIVE_REGION_POLITE);
        view.setPadding(dp(4), dp(8), dp(4), dp(8));
        LinearLayout box = (LinearLayout) parent;
        box.addView(view, box.indexOfChild(anchor) + 1);
        return view;
    }

    private void noteAction(Button control, ActionNote note,
                            boolean reveal) {
        ActionSlot slot = statusSlot;
        if (control != null) {
            slot = actionSlots.get(control);
            if (slot == null) {
                slot = new ActionSlot(control);
                actionSlots.put(control, slot);
            }
        }
        if (control != null && !slot.busy()) {
            // A new action: old successes go, failures stay at their button.
            for (ActionSlot other : actionSlots.values()) {
                if (other != slot && other.note != null &&
                        other.note.tone == ActionNote.Tone.DONE) {
                    other.clear();
                }
            }
        }
        slot.show(note);
        latestSlot = slot;
        final View view = slot.view;
        if (reveal && view != null) {
            view.post(() -> view.requestRectangleOnScreen(new Rect(0, 0,
                    view.getWidth(), view.getHeight())));
        }
        contentHost.post(this::renderStrip);
    }

    private static boolean onScreen(View view) {
        return view != null && view.isShown() &&
                view.getGlobalVisibleRect(new Rect());
    }

    private LinearLayout buildStrip() {
        stripView = new LinearLayout(this);
        stripView.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable shape = rounded(DashboardTheme.CARD, 12);
        shape.setStroke(dp(2), DashboardTheme.GOLD);
        stripView.setBackground(shape);
        stripView.setPadding(dp(14), dp(10), dp(14), dp(10));
        stripText = textView("", 14f, DashboardTheme.HEADER, true);
        stripText.setMaxLines(5);
        stripText.setEllipsize(TextUtils.TruncateAt.END);
        stripText.setAccessibilityLiveRegion(
                View.ACCESSIBILITY_LIVE_REGION_POLITE);
        addBlock(stripView, stripText, 4);
        stripBar = new ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal);
        stripBar.setIndeterminate(true);
        stripBar.setIndeterminateTintList(
                ColorStateList.valueOf(DashboardTheme.GOLD));
        addBlock(stripView, stripBar, 0);
        stripButton = styledButton("", true, () -> { });
        // Not an action of its own: it must not become the last control.
        stripButton.setOnClickListener(v -> {
            if (stripShowsImport) {
                importSession.outcomeShown();
                revealImportCard();
            } else if (latestSlot != null) {
                latestSlot.seen = true;
                renderStrip();
            }
        });
        addBlock(stripView, stripButton, 0);
        stripView.setVisibility(View.GONE);
        return stripView;
    }

    /** Shows what is running or has ended out of sight. UI thread. */
    private void renderStrip() {
        if (stripView == null || !layoutBuilt) {
            return;
        }
        boolean importVisible = (gameImportCard != null &&
                onScreen(gameImportCard.root)) || (homeImportCard != null &&
                onScreen(homeImportCard.root)) ||
                (transferImportCard != null &&
                onScreen(transferImportCard.root));
        boolean importRuns = importSession.running();
        if (importVisible && !importRuns) {
            importSession.outcomeShown();
        }
        if (statusSlot.busy() && statusSlot.home != null &&
                (statusSlot.home == actionNoteView ? !serverActionPending :
                !extractionBusy())) {
            // It ended without a last word; its own screen has the state.
            statusSlot.clear();
        }
        ActionSlot hidden = null;
        List<ActionSlot> all = new ArrayList<>(actionSlots.values());
        all.add(statusSlot);
        for (ActionSlot slot : all) {
            if (slot.note == null || slot.note.text.isEmpty()) {
                continue;
            }
            boolean visible = onScreen(slot.home != null ? slot.home :
                    slot.view);
            if (visible && !slot.busy()) {
                slot.seen = true;
            } else if (!visible && slot.busy()) {
                hidden = slot;
            }
        }
        if (hidden == null && latestSlot != null &&
                latestSlot.note != null && !latestSlot.busy() &&
                !latestSlot.seen && !latestSlot.note.text.isEmpty()) {
            hidden = latestSlot;
        }
        ImportFeedback view = null;
        if (!importVisible && (importRuns ||
                !importSession.outcomeSeen())) {
            view = importSession.view(SystemClock.elapsedRealtime());
        }
        stripShowsImport = view != null;
        if (view == null && hidden == null) {
            stripView.setVisibility(View.GONE);
            return;
        }
        String text = view != null ? view.heading + "\n" + view.shortLine() :
                hidden.note.brief(hidden.name);
        boolean busy = view != null ? importRuns : hidden.busy();
        stripText.setAccessibilityLiveRegion(busy ?
                View.ACCESSIBILITY_LIVE_REGION_NONE :
                View.ACCESSIBILITY_LIVE_REGION_POLITE);
        if (!text.contentEquals(stripText.getText())) {
            stripText.setText(text);
        }
        stripBar.setVisibility(busy ? View.VISIBLE : View.GONE);
        String label = view != null ? "Show import" : "OK";
        if (!label.contentEquals(stripButton.getText())) {
            stripButton.setText(label);
        }
        stripButton.setVisibility(view == null && busy ? View.GONE :
                View.VISIBLE);
        stripView.setVisibility(View.VISIBLE);
    }
}
