package ai.muse.passport;

import android.Manifest;
import android.animation.ObjectAnimator;
import android.animation.PropertyValuesHolder;
import android.animation.ValueAnimator;
import android.app.*;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.*;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** A device companion: select Passport, connect, then talk on the device. */
@SuppressWarnings("MissingPermission")
public final class MainActivity extends Activity {
    private static final int BG = 0xfff2f2f2, PAPER = 0xfffdfdfd;
    private static final int INK = 0xff252829, MUTED = 0xff5e6569;
    private static final int BLUE = 0xffe5edf1, BLUE_INK = 0xff4a6472;
    private static final int SAGE = 0xffe7ede3, SAGE_INK = 0xff4b604a;
    private static final int DISCONNECTED_DOT = 0xff859198, BLUETOOTH_DOT = 0xffba830e, MUSE_DOT = 0xff3a885d;
    private final Handler tick=new Handler(Looper.getMainLooper());
    private final ExecutorService updateMetadata = Executors.newSingleThreadExecutor();
    private int metadataRevision;
    private PassportUpdates.Release firmwareMetadata;
    private List<String> firmwareNotes = Collections.emptyList();
    private boolean checkingCatalog;
    private String catalogStatus = "";
    private TextView state, deviceName, deviceBattery, stateHint, batterySummary;
    private Button connect, retryMuse;
    private FrameLayout connectionAction;
    private View connectionDot;
    private int displayedBattery = -2;
    private int displayedConnectionColor;
    private TextView firmwareStatus, firmwareVersion;
    private Button firmwareUpdate, firmwareCancel;
    private ImageButton refreshUpdates;
    private PassportAppUpdate appUpdate;
    private boolean foreground, checkOnEntry;
    private Dialog appUpdatePrompt, firmwareUpdatePrompt;
    private TextView appUpdateStatus, appVersion;
    private Button appUpdateButton, appUpdateCancel;
    private TextView speechModel, headerFeedback;
    private ImageView headerAvatar;
    private ObjectAnimator listeningPulse;
    private BridgeService.SpeechFeedback shownSpeech;
    private final Runnable speechChanged = this::renderSpeechFeedback;
    private Button basicSpeechModel, highAccuracySpeechModel, downloadSpeechModel;
    private OfflineTranscriber transcriber;
    private BluetoothLeScanner scanner;
    private Dialog picker, connectionGuide;
    private ArrayAdapter<String> devicesAdapter;
    private ListView foundDevices;
    private TextView scanHint;
    private ProgressBar scanProgress;
    private TextView pairingProgress;
    private Button pairingContinue;
    private boolean guidedFlow, firstRunGuide;
    private final LinkedHashMap<String,BluetoothDevice> devices=new LinkedHashMap<>();
    private boolean scanning,connectAfterSelection, appOfferHighlighted;
    private final Runnable scanTimeout = () -> {
        if (!scanning) return;
        stopScan();
        scanHint.setText(devices.isEmpty() ? "没找到设备。请确认 Passport 已开机并刷入桥接固件，再重新搜索。"
                : "选择名称和 Passport 屏幕上显示的一致的设备。");
    };
    private final Runnable refresh=new Runnable() { public void run() {
        if (state==null) return;
        String rawStatus = BridgeService.status;
        boolean connected = BridgeService.passportConnected;
        boolean museReady = connected && "Muse 已连接".equals(rawStatus);
        boolean gatewayError = connected && "Muse 服务暂时不可用，正在自动重试".equals(rawStatus);
        String status = gatewayError ? "Muse 暂时连不上" : rawStatus;
        int dotColor = museReady ? MUSE_DOT : connected ? BLUETOOTH_DOT : DISCONNECTED_DOT;
        if (displayedConnectionColor != dotColor) {
            displayedConnectionColor = dotColor;
            connectionDot.setBackground(background(dotColor, 10));
        }
        if (!TextUtils.equals(state.getText(), status)) {
            state.setTextSize(status.length() <= 12 ? 22 : 17);
            state.setText(status);
        }
        boolean museUnavailable = gatewayError || connected && (rawStatus.contains("正在重试")
                || rawStatus.startsWith("Passport 尚未在 Muse App 中配对"));
        stateHint.setVisibility(museUnavailable ? View.VISIBLE : connected ? View.GONE : View.INVISIBLE);
        retryMuse.setVisibility(gatewayError ? View.VISIBLE : View.GONE);
        if (pairingProgress != null) {
            String pairing = connected ? "Passport 已通过蓝牙连上。"
                    : "如果手机弹出配对窗口，输入 Passport 屏幕上的六位数字。已配对的设备会直接连接。";
            if ("Passport 尚未在 Muse App 中配对".equals(rawStatus)) {
                pairing = "蓝牙已连接。请打开 Muse App，按设备配对提示完成账号绑定。";
            }
            setText(pairingProgress, pairing);
            setText(pairingContinue, connected ? "进入首页" : "返回首页");
        }
        connect.setVisibility(connected ? View.GONE : View.VISIBLE);
        connect.setEnabled(!BridgeService.running);
        setText(connect, BridgeService.running ? "连接中…" : "连接设备");
        connectionAction.setVisibility(!connected || gatewayError ? View.VISIBLE : View.GONE);
        int firmwareBuild = BridgeService.otaBuild;
        setText(firmwareVersion, firmwareBuild > 0 ? "1.0.5-ota." + firmwareBuild : "连接后读取版本");
        String firmwareMessage = BridgeService.otaBusy || (connected && catalogStatus.isEmpty())
                ? BridgeService.otaStatus : catalogStatus;
        setText(firmwareStatus, firmwareMessage);
        firmwareStatus.setVisibility(firmwareMessage.isEmpty()
                || "连接 Passport 后可以检查固件更新".equals(firmwareMessage) ? View.GONE : View.VISIBLE);
        boolean canInstallFirmware = firmwareOffer() != null;
        firmwareUpdate.setVisibility(BridgeService.otaCanCancel ? View.GONE : View.VISIBLE);
        setText(firmwareUpdate, canInstallFirmware ? "有新版本" : checkingCatalog ? "检查中…" : "检查更新");
        if (firmwareUpdate.isSelected() != canInstallFirmware) {
            firmwareUpdate.setSelected(canInstallFirmware);
            firmwareUpdate.setBackground(pressable(canInstallFirmware ? 0xff2d4a58 : PAPER, 24));
            firmwareUpdate.setTextColor(new ColorStateList(new int[][]{
                    {-android.R.attr.state_enabled}, {}
            }, new int[]{canInstallFirmware ? 0xffd2dce1 : MUTED, canInstallFirmware ? Color.WHITE : INK}));
        }
        firmwareUpdate.setContentDescription(canInstallFirmware ? "有新版本，查看固件更新详情" : "检查固件更新");
        firmwareUpdate.setEnabled(!BridgeService.otaBusy && !checkingCatalog && !appUpdate.canCancel);
        firmwareCancel.setVisibility(BridgeService.otaCanCancel ? View.VISIBLE : View.GONE);
        setVersionAndSize(appVersion, appUpdate.packageVersion(), appUpdate.packageBytes());
        setText(appUpdateStatus, appUpdate.message);
        appUpdateStatus.setVisibility(appUpdate.message.isEmpty() ? View.GONE : View.VISIBLE);
        boolean hasAppOffer = appUpdate.hasOffer();
        if (hasAppOffer != appOfferHighlighted) {
            appOfferHighlighted = hasAppOffer;
            appUpdateButton.setBackground(pressable(hasAppOffer ? SAGE : BG, 24));
            appUpdateButton.setTextColor(new ColorStateList(new int[][]{
                    {-android.R.attr.state_enabled}, {}
            }, new int[]{MUTED, hasAppOffer ? SAGE_INK : INK}));
        }
        setText(appUpdateButton, appUpdate.button());
        appUpdateButton.setContentDescription(appUpdate.button() + " Muse Passport");
        appUpdateButton.setVisibility(appUpdate.hasUpdate() && !appUpdate.canCancel ? View.VISIBLE : View.GONE);
        appUpdateButton.setEnabled(!appUpdate.busy && !BridgeService.otaBusy);
        appUpdateCancel.setVisibility(appUpdate.canCancel ? View.VISIBLE : View.GONE);
        boolean checking = appUpdate.busy || BridgeService.otaBusy;
        refreshUpdates.setEnabled(!checking);
        refreshUpdates.setAlpha(checking ? 0.45f : 1f);
        refreshSpeechModel();
        String selected=getSharedPreferences("bridge",0).getString("name","");
        setText(deviceName, selected.isEmpty() ? "Passport" : selected);
        refreshBatterySummary();
        int batteryPct = BridgeService.batteryPct;
        deviceBattery.setVisibility(connected ? View.VISIBLE : View.GONE);
        if (batteryPct != displayedBattery) {
            displayedBattery = batteryPct;
            setText(deviceBattery, batteryPct >= 0
                    ? String.format(Locale.getDefault(), "电量 %d%%", batteryPct) : "电量暂不可用");
        }
        if (firstRunGuide && foreground && hasWindowFocus()) {
            firstRunGuide = false;
            showConnectionGuide();
        }
        if (checkOnEntry && (updateServer().isEmpty() || appUpdate.checkOnEntry(updateServer()))) {
            checkOnEntry = false;
        }
        tick.postDelayed(this,500);
    }};
    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private TextView text(String value, int size, int color, boolean medium) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setIncludeFontPadding(false);
        view.setLineSpacing(dp(4), 1);
        view.setTypeface(Typeface.create(medium ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        return view;
    }

    private void setText(TextView view, String value) {
        if (!TextUtils.equals(view.getText(), value)) view.setText(value);
    }

    private void setVersionAndSize(TextView view, String version, long bytes) {
        setText(view, bytes > 0 ? version + " · " + Formatter.formatFileSize(this, bytes) : version);
    }

    private void loadUpdateMetadata(boolean requested) {
        int revision = ++metadataRevision;
        String server = updateServer();
        if (server.isEmpty()) {
            checkingCatalog = false;
            catalogStatus = "";
            if (requested) editUpdateServer();
            return;
        }
        checkingCatalog = true;
        catalogStatus = requested ? "正在检查固件更新…" : "";
        updateMetadata.execute(() -> {
            try {
                PassportUpdates.Release release = PassportUpdates.check(PassportUpdates.server(server));
                List<String> notes = PassportUpdates.details(release, false).notes();
                tick.post(() -> {
                    if (!isDestroyed() && revision == metadataRevision) {
                        firmwareMetadata = release;
                        firmwareNotes = notes;
                        checkingCatalog = false;
                        if (requested) {
                            int build = BridgeService.otaBuild;
                            catalogStatus = build > 0 ? (release.build() <= build ? "当前固件已是最新版本" : "")
                                    : "连接 Passport 后可比对已安装版本";
                        }
                    }
                });
            } catch (Exception error) {
                tick.post(() -> {
                    if (!isDestroyed() && revision == metadataRevision) {
                        checkingCatalog = false;
                        if (requested) {
                            String message = error.getMessage();
                            catalogStatus = "更新服务器暂时无法响应。请稍后重新检查。".equals(message)
                                    ? message : "固件检查失败，请检查更新服务器和网络";
                        }
                    }
                });
            }
        });
    }

    private GradientDrawable background(int color, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radius));
        return drawable;
    }

    private void stopListeningPulse() {
        if (listeningPulse != null) {
            listeningPulse.cancel();
            listeningPulse = null;
        }
        headerAvatar.setScaleX(1f);
        headerAvatar.setScaleY(1f);
    }

    private void renderSpeechFeedback() {
        BridgeService.SpeechFeedback feedback = BridgeService.currentSpeechFeedback();
        if (shownSpeech == feedback) return;
        shownSpeech = feedback;
        stopListeningPulse();
        int outline = switch (feedback) {
            case LISTENING -> 0xff719e7c;
            case TRANSCRIBING, SENT -> 0xff8ea7b3;
            case UNCLEAR, ERROR -> 0xffbc9484;
            case IDLE -> Color.TRANSPARENT;
        };
        GradientDrawable portrait = background(PAPER, 28);
        if (outline != Color.TRANSPARENT) portrait.setStroke(dp(2), outline);
        headerAvatar.setBackground(portrait);
        setText(headerFeedback, feedback.text);
        headerFeedback.setTextColor(feedback == BridgeService.SpeechFeedback.LISTENING ? SAGE_INK : MUTED);
        headerFeedback.setVisibility(feedback == BridgeService.SpeechFeedback.IDLE ? View.GONE : View.VISIBLE);
        if (feedback == BridgeService.SpeechFeedback.LISTENING && ValueAnimator.areAnimatorsEnabled()) {
            listeningPulse = ObjectAnimator.ofPropertyValuesHolder(headerAvatar,
                    PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.045f),
                    PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.045f));
            listeningPulse.setDuration(700);
            listeningPulse.setRepeatMode(ValueAnimator.REVERSE);
            listeningPulse.setRepeatCount(ValueAnimator.INFINITE);
            listeningPulse.start();
        }
    }

    private RippleDrawable pressable(int color, int radius) {
        return new RippleDrawable(ColorStateList.valueOf(0x15252829),
                background(color, radius), background(Color.WHITE, radius));
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout row() {
        LinearLayout layout = new LinearLayout(this);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    private void add(LinearLayout parent, View child, int top) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(top);
        parent.addView(child, params);
    }

    private void spacer(LinearLayout row, int width) {
        row.addView(new View(this), new LinearLayout.LayoutParams(dp(width), 0));
    }

    private LinearLayout card(LinearLayout parent, int color) {
        LinearLayout card = column();
        card.setPadding(dp(18), dp(18), dp(18), dp(18));
        card.setBackground(background(color, 22));
        add(parent, card, 14);
        return card;
    }

    private Button button(String value, boolean primary) {
        Button button = new Button(this);
        button.setText(value);
        button.setAllCaps(false);
        button.setTextSize(14);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setLetterSpacing(0);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setPadding(dp(13), dp(9), dp(13), dp(9));
        button.setStateListAnimator(null);
        button.setBackground(pressable(primary ? INK : PAPER, 26));
        button.setTextColor(new ColorStateList(new int[][]{
                {-android.R.attr.state_enabled}, {}
        }, new int[]{MUTED, primary ? Color.WHITE : INK}));
        return button;
    }

    private ImageView icon(int drawable, int tint) {
        ImageView icon = new ImageView(this);
        icon.setImageResource(drawable);
        icon.setImageTintList(ColorStateList.valueOf(tint));
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return icon;
    }

    private void buildDeviceSection(LinearLayout box) {
        LinearLayout deviceCard = card(box, BLUE);
        deviceCard.setPadding(dp(18), dp(22), dp(18), dp(22));
        LinearLayout header = row();
        addUpdateIcon(header, R.drawable.ic_ui_device, 0xfff4f8fa, BLUE_INK);
        spacer(header, 9);
        deviceName = text("", 16, INK, true);
        deviceName.setMaxLines(2);
        deviceName.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(deviceName, new LinearLayout.LayoutParams(0, -2, 1));
        deviceBattery = text("", 14, BLUE_INK, true);
        deviceBattery.setGravity(Gravity.END);
        deviceBattery.setPaddingRelative(dp(8), 0, 0, 0);
        deviceBattery.setVisibility(View.GONE);
        deviceBattery.setTooltipText("查看电量统计");
        deviceBattery.setMinHeight(dp(48));
        deviceBattery.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        deviceBattery.setOnClickListener(ignored -> showBatteryUsage());
        header.addView(deviceBattery, new LinearLayout.LayoutParams(-2, -2));
        add(deviceCard, header, 0);

        LinearLayout connectionState = row();
        connectionDot = new View(this);
        connectionDot.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        connectionState.addView(connectionDot, new LinearLayout.LayoutParams(dp(9), dp(9)));
        spacer(connectionState, 9);
        state = text(BridgeService.status, 22, INK, true);
        state.setMinHeight(dp(32));
        state.setGravity(Gravity.CENTER_VERTICAL);
        state.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        connectionState.addView(state, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout statusGroup = column();
        add(statusGroup, connectionState, 0);
        stateHint = text("可以先在手机上打开一次 Muse App，再回来重试。", 13, BLUE_INK, false);
        stateHint.setPaddingRelative(dp(18), 0, 0, 0);
        stateHint.setVisibility(View.INVISIBLE);
        add(statusGroup, stateHint, 3);
        add(deviceCard, statusGroup, 24);
        connectionAction = new FrameLayout(this);
        retryMuse = button("立即重试", true);
        retryMuse.setOnClickListener(view -> startService(new Intent(this, BridgeService.class)
                .setAction(BridgeService.ACTION_RETRY_MUSE)));
        retryMuse.setVisibility(View.GONE);
        connectionAction.addView(retryMuse, new FrameLayout.LayoutParams(-1, -1));
        connect = button("连接设备", true);
        connect.setOnClickListener(view -> {
            if (hasSelectedDevice()) prepare(true);
            else showConnectionGuide();
        });
        connectionAction.addView(connect, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout.LayoutParams actionPosition = new LinearLayout.LayoutParams(-1, dp(54));
        actionPosition.topMargin = dp(14);
        deviceCard.addView(connectionAction, actionPosition);

        LinearLayout firmware = column();
        LinearLayout footer = row();
        LinearLayout details = column();
        add(details, text("当前固件", 14, INK, true), 0);
        firmwareVersion = text("连接后读取版本", 13, MUTED, false);
        add(details, firmwareVersion, 4);
        footer.addView(details, new LinearLayout.LayoutParams(0, -2, 1));
        spacer(footer, 6);
        firmwareUpdate = button("检查更新", false);
        firmwareUpdate.setOnClickListener(view -> {
            PassportUpdates.Release release = firmwareOffer();
            if (release == null) loadUpdateMetadata(true);
            else confirmFirmwareUpdate(release);
        });
        footer.addView(firmwareUpdate, new LinearLayout.LayoutParams(-2, -2));
        firmwareCancel = button("取消更新", false);
        firmwareCancel.setOnClickListener(view -> updateAction("cancel", null));
        firmwareCancel.setVisibility(View.GONE);
        footer.addView(firmwareCancel, new LinearLayout.LayoutParams(-2, -2));
        add(firmware, footer, 0);
        firmwareStatus = text("", 13, BLUE_INK, false);
        firmwareStatus.setVisibility(View.GONE);
        add(firmware, firmwareStatus, 8);
        add(deviceCard, firmware, 20);
    }

    private void showBatteryUsage() {
        if (batterySummary != null) return;
        LinearLayout body = column();
        batterySummary = text("", 16, INK, false);
        add(body, batterySummary, 0);
        add(body, text("只统计电池供电时的使用和待机。若墙充时设备没有识别到接电，可在设备电量页按上键标记充电。", 13, MUTED, false), 16);
        Dialog dialog = panel("电量统计", body);
        add(body, panelButton("完成", true, dialog::dismiss), 16);
        dialog.setOnDismissListener(ignored -> batterySummary = null);
        refreshBatterySummary();
        if (BridgeService.passportConnected && BridgeService.batteryUsageSupported && BridgeService.running) {
            startService(new Intent(this, BridgeService.class).setAction(BridgeService.ACTION_POWER_USAGE));
        }
        showPanel(dialog);
    }

    private void refreshBatterySummary() {
        if (batterySummary == null) return;
        PassportBatteryUsage usage = BridgeService.batteryUsage;
        String summary;
        if (!BridgeService.passportConnected) summary = "连接 Passport 后可读取设备上的耗电记录。";
        else if (!BridgeService.batteryUsageSupported) {
            summary = "当前固件只提供剩余电量。更新固件后，可在这里查看使用和待机耗电。";
        } else if (usage == null) summary = "正在读取 Passport 的电量记录。";
        else summary = usage.summary();
        setText(batterySummary, summary);
    }

    private void showSpeechModel() {
        LinearLayout speech = column();
        add(speech, text("录音在手机离线转写，只把文字发给 Muse。", 14, MUTED, false), 0);
        basicSpeechModel = modelOption(speech, "基础离线识别", false, 16);
        highAccuracySpeechModel = modelOption(speech, "高精度离线识别", true, 8);
        speechModel = text("", 13, MUTED, false);
        speechModel.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(speech, speechModel, 10);
        downloadSpeechModel = panelButton("下载模型 · 约 240 MB", false, () -> {
            if (!transcriber.highAccuracyInstalled()) transcriber.selectHighAccuracy(true);
            transcriber.downloadModel();
            refreshSpeechModel();
        });
        add(speech, downloadSpeechModel, 10);
        Dialog dialog = panel("语音模型", speech);
        add(speech, panelButton("完成", true, dialog::dismiss), 16);
        refreshSpeechModel();
        dialog.setOnDismissListener(ignored -> {
            speechModel = null;
            basicSpeechModel = null;
            highAccuracySpeechModel = null;
            downloadSpeechModel = null;
        });
        showPanel(dialog);
    }

    private Button modelOption(LinearLayout parent, String label, boolean highAccuracy, int top) {
        Button option = panelButton(label, false, () -> {
            transcriber.selectHighAccuracy(highAccuracy);
            refreshSpeechModel();
        });
        option.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        option.setPaddingRelative(dp(14), dp(6), dp(14), dp(6));
        option.setBackground(pressable(BG, 16));
        add(parent, option, top);
        return option;
    }

    private void renderModelOption(Button option, String label, boolean selected) {
        setText(option, label);
        if (option.isSelected() == selected) return;
        option.setSelected(selected);
        option.setBackground(pressable(selected ? SAGE : BG, 16));
    }

    private void refreshSpeechModel() {
        if (speechModel == null) return;
        boolean installed = transcriber.highAccuracyInstalled();
        boolean highAccuracy = transcriber.usesHighAccuracy();
        renderModelOption(basicSpeechModel, highAccuracy ? "基础离线识别" : "基础离线识别 · 当前使用", !highAccuracy);
        renderModelOption(highAccuracySpeechModel, highAccuracy ? "高精度离线识别 · 当前使用"
                : installed ? "高精度离线识别 · 已下载" : "高精度离线识别 · 未下载", highAccuracy);
        highAccuracySpeechModel.setEnabled(installed);
        String status = transcriber.modelStatus();
        setText(speechModel, status);
        speechModel.setVisibility(status.isEmpty() ? View.GONE : View.VISIBLE);
        setText(downloadSpeechModel, installed ? "重新下载并替换模型" : "下载模型 · 约 240 MB");
        downloadSpeechModel.setEnabled(!transcriber.downloading());
    }

    private void buildDeviceOptions(LinearLayout box) {
        LinearLayout options = row();
        options.setGravity(Gravity.TOP);
        options.setBaselineAligned(false);
        add(box, options, 14);
        addDeviceOption(options, "语音识别模型", R.drawable.ic_ui_mic, SAGE, SAGE_INK, this::showSpeechModel);
        spacer(options, 10);
        addDeviceOption(options, "设备 Token 设置", R.drawable.ic_ui_key, BLUE, BLUE_INK, () -> {
            if (BridgeService.sdkSettingsSupported && !BridgeService.sdkSettingsPending) deviceSettings();
            else showMessagePanel("设备 Token 设置", BridgeService.sdkSettingsStatus);
        });
    }

    private void addDeviceOption(LinearLayout parent, String label, int drawable, int fill, int tint, Runnable action) {
        LinearLayout option = column();
        option.setPadding(dp(14), dp(12), dp(14), dp(14));
        option.setBackground(pressable(PAPER, 22));
        option.setContentDescription(label);
        option.setFocusable(true);
        option.setOnClickListener(view -> action.run());
        LinearLayout indicators = row();
        addUpdateIcon(indicators, drawable, fill, tint);
        indicators.addView(new View(this), new LinearLayout.LayoutParams(0, 0, 1));
        indicators.addView(icon(R.drawable.ic_ui_chevron, MUTED), new LinearLayout.LayoutParams(dp(18), dp(18)));
        add(option, indicators, 0);
        TextView title = text(label, 15, INK, true);
        title.setMinHeight(Math.round(title.getTextSize() * 1.5f));
        add(option, title, 10);
        parent.addView(option, new LinearLayout.LayoutParams(0, -2, 1));
    }

    private void buildUpdatesSection(LinearLayout box) {
        LinearLayout updates = card(box, PAPER);
        LinearLayout title = row();
        addUpdateIcon(title, R.drawable.ic_ui_app, SAGE, SAGE_INK);
        spacer(title, 10);
        LinearLayout info = column();
        TextView heading = text("App 更新", 16, INK, true);
        if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        add(info, heading, 0);
        appVersion = text(appUpdate.installedVersion, 13, MUTED, false);
        add(info, appVersion, 4);
        title.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        refreshUpdates = new ImageButton(this);
        refreshUpdates.setImageResource(R.drawable.ic_ui_refresh);
        refreshUpdates.setBackground(pressable(BG, 24));
        refreshUpdates.setContentDescription("检查 App 更新");
        refreshUpdates.setOnClickListener(view -> {
            if (updateServer().isEmpty()) editUpdateServer();
            else appUpdate.recheck(updateServer());
        });
        title.addView(refreshUpdates, new LinearLayout.LayoutParams(dp(44), dp(44)));
        add(updates, title, 0);
        appUpdateStatus = text("", 13, MUTED, false);
        add(updates, appUpdateStatus, 8);
        appUpdateButton = button("下载更新", false);
        appUpdateButton.setOnClickListener(view -> showAppUpdatePrompt());
        appUpdateButton.setVisibility(View.GONE);
        add(updates, appUpdateButton, 8);
        appUpdateCancel = button("取消下载", false);
        appUpdateCancel.setOnClickListener(view -> appUpdate.cancel());
        appUpdateCancel.setVisibility(View.GONE);
        add(updates, appUpdateCancel, 8);
    }

    private void showAppUpdatePrompt() {
        if (appUpdatePrompt != null || !appUpdate.hasUpdate()) return;
        LinearLayout body = sheetBody();
        TextView heading = text("发现 App 新版本", 22, INK, true);
        if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        add(body, heading, 0);
        Dialog prompt = bottomSheet(body);
        appUpdatePrompt = prompt;
        prompt.setOnDismissListener(ignored -> appUpdatePrompt = null);
        add(body, text("Muse Passport " + appUpdate.packageVersion() + " · "
                + Formatter.formatFileSize(this, appUpdate.packageBytes()), 17, INK, true), 10);
        add(body, text("当前版本 " + appUpdate.installedVersion, 14, MUTED, false), 7);
        addReleaseNotes(body, appUpdate.releaseNotes());
        String action = appUpdate.hasOffer() ? "下载并更新" : "安装更新";
        panelActions(body, panelButton("稍后", false, prompt::dismiss), panelButton(action, true, () -> {
            prompt.dismiss();
            appUpdate.act(updateServer());
        }));
        showBottomSheet(prompt);
    }

    private void addReleaseNotes(LinearLayout body, List<String> notes) {
        TextView heading = text("更新日志", 16, INK, true);
        if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        add(body, heading, 16);
        if (notes.isEmpty()) {
            add(body, text("该版本暂无更新日志。", 14, MUTED, false), 8);
        } else {
            for (String line : notes) add(body, text("• " + line, 14, INK, false), 8);
        }
    }

    private void addUpdateIcon(LinearLayout parent, int drawable, int fill, int tint) {
        ImageView icon = icon(drawable, tint);
        icon.setPadding(dp(8), dp(8), dp(8), dp(8));
        icon.setBackground(background(fill, 12));
        parent.addView(icon, new LinearLayout.LayoutParams(dp(36), dp(36)));
    }

    private void showMore(View anchor) {
        LinearLayout menu = column();
        menu.setPadding(dp(8), dp(8), dp(8), dp(8));
        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(menu);
        PopupWindow popup = new PopupWindow(scroll, dp(230), ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setBackgroundDrawable(background(PAPER, 22));
        popup.setElevation(dp(8));
        popup.setOutsideTouchable(true);

        addMenuOption(menu, popup, "电量统计", this::showBatteryUsage);
        addMenuOption(menu, popup, "更新服务器", this::editUpdateServer);
        addMenuOption(menu, popup, "切换设备", () -> {
            if (BridgeService.otaBusy || BridgeService.sdkSettingsPending) {
                showMessagePanel("切换设备", "请在当前设备操作完成后再切换。");
            } else {
                showConnectionGuide();
            }
        });
        if (BridgeService.running) {
            if (!BridgeService.otaBusy) addMenuOption(menu, popup, "断开连接",
                    () -> stopService(new Intent(this, BridgeService.class)));
        }
        addMenuOption(menu, popup, "使用帮助", () -> showMessagePanel("使用帮助",
                "按住 Passport 中键说话，松手发送。用上下键滚动回复。\n\n"
                        + "首次连接时，在手机上输入 Passport 显示的六位配对码。"
                        + "连接后可在首页的「设备 Token 设置」中保存 SDK token，再到 Muse App 完成账号配置。"));
        int[] location = new int[2];
        anchor.getLocationOnScreen(location);
        WindowInsets insets = anchor.getRootWindowInsets();
        int bottom = insets == null ? 0 : safeArea(insets).bottom;
        View decor = getWindow().getDecorView();
        int[] windowLocation = new int[2];
        decor.getLocationOnScreen(windowLocation);
        int available = Math.max(dp(48), windowLocation[1] + decor.getHeight() - bottom
                - location[1] - anchor.getHeight() - dp(6));
        menu.measure(View.MeasureSpec.makeMeasureSpec(dp(230), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        popup.setHeight(Math.min(menu.getMeasuredHeight(), available));
        popup.showAsDropDown(anchor, 0, dp(6), Gravity.END);
    }

    private void addMenuOption(LinearLayout menu, PopupWindow popup, String label, Runnable action) {
        Button option = button(label, false);
        option.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        option.setBackground(pressable(PAPER, 14));
        option.setOnClickListener(view -> {
            popup.dismiss();
            action.run();
        });
        add(menu, option, 0);
    }

    private Dialog panel(String title, LinearLayout body) {
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout content = column();
        content.setPadding(dp(20), dp(20), dp(20), dp(20));
        content.setBackground(background(PAPER, 28));
        TextView heading = text(title, 20, INK, true);
        if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        add(content, heading, 0);
        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(body);
        add(content, scroll, 14);
        content.setFocusableInTouchMode(true);
        dialog.setContentView(content);
        content.requestFocus();
        Window window = dialog.getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        dialog.setCanceledOnTouchOutside(true);
        return dialog;
    }

    private void showPanel(Dialog dialog) {
        dialog.show();
        int width = Math.min(getResources().getDisplayMetrics().widthPixels - dp(40), dp(480));
        dialog.getWindow().setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private Button panelButton(String label, boolean primary, Runnable action) {
        Button control = button(label, primary);
        if (!primary) control.setBackground(pressable(BG, 24));
        control.setOnClickListener(view -> action.run());
        return control;
    }

    private void panelActions(LinearLayout body, Button cancel, Button confirm) {
        LinearLayout buttons = row();
        buttons.setBaselineAligned(false);
        buttons.addView(cancel, new LinearLayout.LayoutParams(0, -2, 1));
        spacer(buttons, 8);
        buttons.addView(confirm, new LinearLayout.LayoutParams(0, -2, 1));
        add(body, buttons, 16);
    }

    private void showMessagePanel(String title, String message) {
        LinearLayout body = column();
        Dialog dialog = panel(title, body);
        add(body, text(message, 14, MUTED, false), 0);
        add(body, panelButton("知道了", true, dialog::dismiss), 16);
        showPanel(dialog);
    }

    private EditText panelField(int inputType) {
        EditText field = new EditText(this);
        field.setSingleLine();
        field.setTextSize(15);
        field.setTextColor(INK);
        field.setInputType(inputType);
        field.setMinHeight(dp(48));
        field.setPaddingRelative(dp(13), dp(8), dp(13), dp(8));
        field.setBackground(background(BG, 14));
        return field;
    }

    private static void edgeToEdge(Window window) {
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
            WindowInsetsController controller = window.getDecorView().getWindowInsetsController();
            if (controller != null) {
                int appearance = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(appearance, appearance);
            }
        } else {
            window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
    }

    private static android.graphics.Rect safeArea(WindowInsets insets) {
        if (Build.VERSION.SDK_INT >= 30) {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout());
            int bottom = insets.getInsets(WindowInsets.Type.navigationBars() | WindowInsets.Type.displayCutout()
                    | WindowInsets.Type.systemGestures() | WindowInsets.Type.tappableElement()
                    | WindowInsets.Type.ime()).bottom;
            return new android.graphics.Rect(bars.left, bars.top, bars.right, bottom);
        }
        int bottom = insets.getSystemWindowInsetBottom();
        if (Build.VERSION.SDK_INT >= 29) {
            bottom = Math.max(bottom, insets.getSystemGestureInsets().bottom);
        }
        return new android.graphics.Rect(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                insets.getSystemWindowInsetRight(), bottom);
    }

    private void applyInsets(LinearLayout content) {
        edgeToEdge(getWindow());
        int side = dp(Math.max(22, (getResources().getConfiguration().screenWidthDp - 560) / 2));
        content.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Rect area = safeArea(insets);
            content.setPadding(side + area.left, area.top + dp(12), side + area.right, area.bottom);
            return insets;
        });
    }

    @Override public void onCreate(Bundle bundle) {
        super.onCreate(bundle);
        if (bundle != null) {
            connectAfterSelection = bundle.getBoolean("connect_after_selection");
            guidedFlow = bundle.getBoolean("guided_flow");
        }
        // Remove obsolete options from earlier versions; the system owns routing.
        getSharedPreferences("bridge", 0).edit().remove("socks").remove("port").apply();
        appUpdate = new PassportAppUpdate(this, updateServer());
        transcriber = OfflineTranscriber.get(this);

        LinearLayout root = column();
        root.setBackgroundColor(BG);
        LinearLayout header = row();
        headerAvatar = new ImageView(this);
        headerAvatar.setImageResource(R.drawable.passport_portrait);
        headerAvatar.setBackground(background(PAPER, 28));
        headerAvatar.setPadding(dp(5), dp(5), dp(5), dp(5));
        headerAvatar.setClipToOutline(true);
        headerAvatar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        header.addView(headerAvatar, new LinearLayout.LayoutParams(dp(52), dp(52)));
        spacer(header, 12);
        LinearLayout heading = column();
        add(heading, text(getString(R.string.app_name), 24, INK, true), 0);
        headerFeedback = text("", 13, MUTED, true);
        headerFeedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        headerFeedback.setVisibility(View.GONE);
        add(heading, headerFeedback, 3);
        header.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
        spacer(header, 8);
        ImageButton menu = new ImageButton(this);
        menu.setImageResource(R.drawable.ic_ui_more);
        menu.setBackground(pressable(PAPER, 26));
        menu.setContentDescription("更多选项");
        menu.setOnClickListener(this::showMore);
        header.addView(menu, new LinearLayout.LayoutParams(dp(48), dp(48)));
        add(root, header, 0);

        ScrollView scroll = new ScrollView(this);
        scroll.setId(R.id.passport_scroll);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        LinearLayout body = column();
        body.setPadding(0, dp(4), 0, dp(24));
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        buildDeviceSection(body);
        buildDeviceOptions(body);
        buildUpdatesSection(body);
        setContentView(root);
        applyInsets(root);
        root.requestApplyInsets();
        firstRunGuide = !hasSelectedDevice()
                && !getSharedPreferences("bridge", 0).getBoolean("connection_guide_seen", false);
        if (getIntent().getBooleanExtra("connect", false)
                && !getSharedPreferences("bridge", 0).getString("device", "").isEmpty()) {
            tick.post(() -> prepare(true));
        }
    }

    private String updateServer() {
        return getSharedPreferences("bridge",0).getString("ota_server",PassportUpdates.DEFAULT_SERVER);
    }

    private void updateAction(String action, PassportUpdates.Release release) {
        if (!BridgeService.running) return;
        Intent request = new Intent(this, BridgeService.class).setAction(BridgeService.ACTION_OTA).putExtra("action", action);
        if (release != null) request.putExtra("server", release.server().toString()).putExtra("manifest", release.manifest());
        startService(request);
    }

    private PassportUpdates.Release firmwareOffer() {
        return BridgeService.passportConnected && BridgeService.otaBuild > 0 && firmwareMetadata != null
                && firmwareMetadata.build() > BridgeService.otaBuild ? firmwareMetadata : null;
    }

    private void confirmFirmwareUpdate(PassportUpdates.Release release) {
        if (firmwareUpdatePrompt != null) return;
        LinearLayout body = sheetBody();
        TextView heading = text("发现固件新版本", 22, INK, true);
        if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        add(body, heading, 0);
        add(body, text("1.0.5-ota." + release.build() + " · " + Formatter.formatFileSize(this, release.size()), 16, INK, true), 10);
        add(body, text("当前版本 1.0.5-ota." + BridgeService.otaBuild, 14, MUTED, false), 6);
        addReleaseNotes(body, firmwareNotes);
        add(body, text("保持 Passport 开机，手机放在附近。写入完成后设备会自动重启。", 14, MUTED, false), 14);
        Dialog sheet = bottomSheet(body);
        firmwareUpdatePrompt = sheet;
        sheet.setOnDismissListener(ignored -> firmwareUpdatePrompt = null);
        panelActions(body, panelButton("稍后", false, sheet::dismiss), panelButton("更新", true, () -> {
            sheet.dismiss();
            PassportUpdates.Release latest = firmwareOffer();
            if (!appUpdate.canCancel && latest != null && latest.build() == release.build()
                    && latest.server().equals(release.server()) && Arrays.equals(latest.sha256(), release.sha256())) {
                updateAction("install", latest);
            } else {
                showMessagePanel("固件更新", "设备或更新状态已变化，请重新检查固件更新。");
            }
        }));
        showBottomSheet(sheet);
    }

    private void editUpdateServer() {
        if (BridgeService.otaBusy || appUpdate.busy) {
            showMessagePanel("更新服务器", "请在当前更新操作结束后修改。");
            return;
        }
        EditText address = panelField(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        address.setContentDescription("更新服务器地址");
        address.setText(updateServer());
        address.setHint("https://updates.example.org/passport/");
        LinearLayout body = column();
        add(body, address, 0);
        Dialog dialog = panel("更新服务器", body);
        Button save = panelButton("保存", true, () -> {
            try {
                String input = address.getText().toString().trim();
                String value = input.isEmpty() ? "" : PassportUpdates.server(input).toString();
                getSharedPreferences("bridge",0).edit().putString("ota_server",value).apply();
                appUpdate.serverChanged();
                checkOnEntry = true;
                firmwareMetadata = null;
                loadUpdateMetadata(false);
                dialog.dismiss();
            } catch (IllegalArgumentException error) {
                address.setError("请输入可访问的 HTTPS 地址");
            }
        });
        panelActions(body, panelButton("取消", false, dialog::dismiss), save);
        showPanel(dialog);
    }
    private void deviceSettings() {
        LinearLayout body = column();
        Dialog dialog = panel("设备 Token 设置", body);
        add(body, text(BridgeService.sdkTokenConfigured ? "SDK token 已设置" : "尚未设置 SDK token", 15, INK, true), 0);
        add(body, text("SDK token 用于 Muse 开发者设备授权，可在 gadgets.muse.ai 的账号设置中创建。"
                + "保存或清除后 Passport 会重启，并保留已有账号配对。", 14, MUTED, false), 8);
        add(body, panelButton("设置 SDK token", true, () -> {
            dialog.dismiss();
            editSdkToken();
        }), 16);
        Button clear = panelButton("清除 token", false, () -> {
            dialog.dismiss();
            confirmClearToken();
        });
        clear.setEnabled(BridgeService.sdkTokenConfigured);
        panelActions(body, panelButton("关闭", false, dialog::dismiss), clear);
        showPanel(dialog);
    }

    private void confirmClearToken() {
        LinearLayout body = column();
        Dialog dialog = panel("清除 SDK token？", body);
        add(body, text("后续账号配对或授权续期可能需要重新设置 token。已有 Muse 账号配对信息会保留。", 14, MUTED, false), 0);
        panelActions(body, panelButton("取消", false, dialog::dismiss), panelButton("清除", true, () -> {
            sendSdkSettings("clear", null);
            dialog.dismiss();
        }));
        showPanel(dialog);
    }
    private void editSdkToken() {
        EditText input = panelField(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setHint("mgst_…");
        input.setSaveEnabled(false);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        LinearLayout box = column();
        add(box, text("通过已配对的加密蓝牙连接保存到 Passport。本应用不持久保存或回显 token。", 14, MUTED, false), 0);
        add(box, input, 12);
        Dialog dialog = panel("设置 SDK token", box);
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.setOnDismissListener(d->input.getText().clear());
        Button save = panelButton("保存到设备", true, () -> {
            String token=input.getText().toString().trim();
            if(!token.matches("mgst_[A-Za-z0-9_-]{1,58}")){input.setError("请输入以 mgst_ 开头、最多 63 个字符的 SDK token");return;}
            sendSdkSettings("set",token);input.getText().clear();dialog.dismiss();
        });
        panelActions(box, panelButton("取消", false, dialog::dismiss), save);
        showPanel(dialog);
    }
    private void sendSdkSettings(String action,String token) {
        if(!BridgeService.sdkSettingsSupported || BridgeService.sdkSettingsPending){Toast.makeText(this,"请先连接 Passport",Toast.LENGTH_SHORT).show();return;}
        Intent request=new Intent(this,BridgeService.class).setAction(BridgeService.ACTION_SDK_SETTINGS).putExtra("sdk_action",action);
        if(token!=null)request.putExtra("sdk_token",token);
        startService(request);
    }

    private boolean hasSelectedDevice() {
        return !getSharedPreferences("bridge", 0).getString("device", "").isEmpty();
    }

    private LinearLayout sheetBody() {
        LinearLayout page = column();
        page.setPadding(dp(22), dp(22), dp(22), dp(20));
        GradientDrawable surface = background(PAPER, 0);
        float corner = dp(28);
        surface.setCornerRadii(new float[]{corner, corner, corner, corner, 0, 0, 0, 0});
        page.setBackground(surface);
        return page;
    }

    private LinearLayout setupPage(int step, String title) {
        LinearLayout page = sheetBody();
        TextView heading = text(title, 22, INK, true);
        if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        add(page, heading, 0);
        ProgressBar progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(3);
        progress.setProgress(step);
        progress.setProgressTintList(ColorStateList.valueOf(BLUE_INK));
        progress.setProgressBackgroundTintList(ColorStateList.valueOf(BLUE));
        progress.setContentDescription("连接进度，第 " + step + " 步，共 3 步");
        LinearLayout.LayoutParams meter = new LinearLayout.LayoutParams(-1, dp(6));
        meter.topMargin = dp(12);
        page.addView(progress, meter);
        return page;
    }

    private Dialog bottomSheet(LinearLayout page) {
        return bottomSheet(page, false);
    }

    private Dialog bottomSheet(LinearLayout page, boolean fillHeight) {
        Dialog dialog = new Dialog(this, R.style.PassportSheetDialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        FrameLayout overlay = new FrameLayout(this);
        overlay.setOnClickListener(ignored -> dialog.dismiss());
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClickable(true);
        scroll.setClipToOutline(true);
        scroll.setBackground(page.getBackground());
        page.setBackground(null);
        scroll.addView(page);
        FrameLayout.LayoutParams place = new FrameLayout.LayoutParams(
                Math.min(getResources().getDisplayMetrics().widthPixels, dp(520)),
                fillHeight ? getWindow().getDecorView().getHeight() * 2 / 3 : ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        overlay.addView(scroll, place);
        overlay.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Rect area = safeArea(insets);
            int width = Math.min(Math.max(1, overlay.getWidth() - area.left - area.right), dp(520));
            if (overlay.getWidth() == 0) width = Math.min(getResources().getDisplayMetrics().widthPixels
                    - area.left - area.right, dp(520));
            if (place.width != width) {
                place.width = width;
                scroll.setLayoutParams(place);
            }
            overlay.setPadding(area.left, area.top + dp(12), area.right, 0);
            page.setPadding(dp(22), dp(22), dp(22), dp(20) + area.bottom);
            return insets;
        });
        dialog.setContentView(overlay);
        Window window = dialog.getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND | WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        if (Build.VERSION.SDK_INT >= 29) window.setNavigationBarContrastEnforced(false);
        window.setDimAmount(0.45f);
        window.setWindowAnimations(R.style.PassportBottomSheet);
        edgeToEdge(window);
        return dialog;
    }

    private void showBottomSheet(Dialog dialog) {
        dialog.show();
        dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        dialog.getWindow().getDecorView().requestApplyInsets();
    }

    private void anchorGuideActions(LinearLayout page) {
        page.addView(new View(this), new LinearLayout.LayoutParams(-1, 0, 1));
    }

    private void showConnectionGuide() {
        getSharedPreferences("bridge", 0).edit().putBoolean("connection_guide_seen", true).apply();
        LinearLayout page = setupPage(1, "准备连接 Passport");
        add(page, text("打开已刷入蓝牙桥接固件的 Passport，把它放在手机旁边。若手机询问附近设备权限，请允许搜索。", 15, MUTED, false), 12);
        anchorGuideActions(page);
        panelActions(page, panelButton("稍后", false, () -> connectionGuide.dismiss()), panelButton("开始搜索", true, () -> {
            connectionGuide.dismiss();
            guidedFlow = true;
            requestBluetoothAccess();
        }));
        connectionGuide = bottomSheet(page, true);
        connectionGuide.setOnDismissListener(ignored -> connectionGuide = null);
        showBottomSheet(connectionGuide);
    }

    private void showPairingGuide() {
        LinearLayout page = setupPage(3, "确认蓝牙配对");
        pairingProgress = text("如果手机弹出配对窗口，输入 Passport 屏幕上的六位数字。已配对的设备会直接连接。", 15, MUTED, false);
        pairingProgress.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(page, pairingProgress, 12);
        anchorGuideActions(page);
        pairingContinue = panelButton("返回首页", true, () -> connectionGuide.dismiss());
        add(page, pairingContinue, 16);
        connectionGuide = bottomSheet(page, true);
        connectionGuide.setOnDismissListener(ignored -> {
            connectionGuide = null;
            pairingProgress = null;
            pairingContinue = null;
        });
        showBottomSheet(connectionGuide);
    }

    private void prepare(boolean connectAfter) {
        guidedFlow = false;
        connectAfterSelection=connectAfter;
        requestBluetoothAccess();
    }

    private void requestBluetoothAccess() {
        List<String> required=new ArrayList<>();
        if(Build.VERSION.SDK_INT>=31){required.add(Manifest.permission.BLUETOOTH_SCAN);required.add(Manifest.permission.BLUETOOTH_CONNECT);}
        else required.add(Manifest.permission.ACCESS_FINE_LOCATION);
        if((connectAfterSelection || guidedFlow) && Build.VERSION.SDK_INT>=33)required.add(Manifest.permission.POST_NOTIFICATIONS);
        List<String> missing=new ArrayList<>();for(String p:required)if(checkSelfPermission(p)!=PackageManager.PERMISSION_GRANTED)missing.add(p);
        if(!missing.isEmpty()){requestPermissions(missing.toArray(new String[0]),1);return;}
        continueAction();
    }
    private void continueAction() {
        BluetoothAdapter adapter=((BluetoothManager)getSystemService(BLUETOOTH_SERVICE)).getAdapter();
        if(adapter==null){guidedFlow=false;Toast.makeText(this,"这台手机不支持蓝牙",Toast.LENGTH_LONG).show();return;}
        if(!adapter.isEnabled()){startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE),2);return;}
        if(!guidedFlow && connectAfterSelection && hasSelectedDevice())startBridge();
        else selectDevice(adapter);
    }
    private void startBridge() {
        Intent service=new Intent(this,BridgeService.class);
        if(Build.VERSION.SDK_INT>=26)startForegroundService(service);else startService(service);
    }
    private void selectDevice(BluetoothAdapter adapter) {
        if (BridgeService.otaBusy || BridgeService.sdkSettingsPending) {
            guidedFlow = false;
            showMessagePanel("切换设备", "请在当前设备操作完成后再切换。");
            return;
        }
        stopScan();devices.clear();
        LinearLayout list = setupPage(2, "选择你的 Passport");
        scanHint=text("",15,MUTED,false);
        scanHint.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        LinearLayout scanningStatus = row();
        scanProgress = new ProgressBar(this);
        scanProgress.setIndeterminateTintList(ColorStateList.valueOf(BLUE_INK));
        scanProgress.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        scanningStatus.addView(scanProgress, new LinearLayout.LayoutParams(dp(18), dp(18)));
        scanHint.setPaddingRelative(dp(8), 0, 0, 0);
        scanningStatus.addView(scanHint, new LinearLayout.LayoutParams(0, -2, 1));
        add(list, scanningStatus, 12);
        foundDevices = new ListView(this);
        devicesAdapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, new ArrayList<>());
        foundDevices.setAdapter(devicesAdapter);
        foundDevices.setVisibility(View.GONE);
        list.addView(foundDevices, new LinearLayout.LayoutParams(-1, dp(52)));
        anchorGuideActions(list);
        panelActions(list, panelButton("取消", false, () -> picker.dismiss()),
                panelButton("重新搜索", true, () -> scanForDevices(adapter)));
        picker = bottomSheet(list, true);
        picker.setOnDismissListener(d->{stopScan();picker=null;scanProgress=null;foundDevices=null;guidedFlow=false;});
        foundDevices.setOnItemClickListener((parent,view,index,id)->{
            BluetoothDevice selected=new ArrayList<>(devices.values()).get(index);
            String label=devicesAdapter.getItem(index);
            boolean showSteps = guidedFlow;
            picker.dismiss();
            guidedFlow = false;
            if (BridgeService.running) {
                String current = getSharedPreferences("bridge", 0).getString("device", "");
                if (current.equals(selected.getAddress())) return;
                startService(new Intent(this, BridgeService.class).setAction(BridgeService.ACTION_SWITCH_DEVICE)
                        .putExtra("device", selected.getAddress()).putExtra("name", label));
                return;
            }
            getSharedPreferences("bridge",0).edit().putString("device",selected.getAddress()).putString("name",label).apply();
            if (showSteps) showPairingGuide();
            if (showSteps || connectAfterSelection) startBridge();
        });
        showBottomSheet(picker);
        scanForDevices(adapter);
    }

    private void scanForDevices(BluetoothAdapter adapter) {
        stopScan();
        devices.clear();
        devicesAdapter.clear();
        foundDevices.setVisibility(View.GONE);
        scanHint.setText("正在搜索附近的 Passport，请保持设备开机。");
        scanner=adapter.getBluetoothLeScanner();
        if(scanner==null){scanHint.setText("蓝牙暂不可用，请稍后重试");return;}
        scanning=true;
        scanProgress.setVisibility(View.VISIBLE);
        scanner.startScan(null,new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),scanCallback);
        tick.postDelayed(scanTimeout, 15_000);
    }
    private final ScanCallback scanCallback=new ScanCallback(){
        @Override public void onScanResult(int type,ScanResult result){runOnUiThread(()->{
            if(!scanning || result.getScanRecord()==null)return;
            String name=result.getScanRecord().getDeviceName();if(name==null || !name.startsWith("MuseGadget-"))return;
            String address=result.getDevice().getAddress();
            if (!devices.containsKey(address)) {
                devices.put(address, result.getDevice());
                devicesAdapter.add(name);
                foundDevices.setVisibility(View.VISIBLE);
                foundDevices.getLayoutParams().height = dp(52 * Math.min(3, devices.size()));
                foundDevices.requestLayout();
                scanHint.setText("选择名称和 Passport 屏幕上显示的一致的设备。");
            }
        });}
        @Override public void onScanFailed(int code){runOnUiThread(()->{if(scanHint!=null)scanHint.setText("搜索暂不可用，请稍后重试");stopScan();});}
    };
    private void stopScan() {
        tick.removeCallbacks(scanTimeout);
        if (scanning && scanner != null) scanner.stopScan(scanCallback);
        scanning = false;
        if (scanProgress != null) scanProgress.setVisibility(View.GONE);
    }
    @Override public void onRequestPermissionsResult(int r,String[] p,int[] results){
        super.onRequestPermissionsResult(r,p,results);if(r!=1)return;
        for(int i=0;i<p.length;i++)if(!p[i].equals(Manifest.permission.POST_NOTIFICATIONS) && results[i]!=PackageManager.PERMISSION_GRANTED){guidedFlow=false;Toast.makeText(this,"需要蓝牙权限才能选择和连接 Passport",Toast.LENGTH_LONG).show();return;}
        continueAction(); // Notification refusal does not block the foreground service.
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request==2){if(result==RESULT_OK)continueAction();else guidedFlow=false;}
        else if(request==PassportAppUpdate.INSTALL_PERMISSION)appUpdate.permissionReturned();
    }
    @Override protected void onSaveInstanceState(Bundle out){
        out.putBoolean("connect_after_selection",connectAfterSelection);
        out.putBoolean("guided_flow",guidedFlow);
        super.onSaveInstanceState(out);
    }
    @Override protected void onStart() {
        super.onStart();
        foreground = true;
        checkOnEntry = true;
        loadUpdateMetadata(false);
    }
    @Override protected void onStop() {
        foreground = false;
        super.onStop();
    }
    @Override public void onResume(){
        super.onResume();
        BridgeService.observeSpeech(speechChanged);
        tick.post(refresh);
    }
    @Override public void onPause(){
        BridgeService.stopObservingSpeech(speechChanged);
        stopListeningPulse();
        shownSpeech = null;
        tick.removeCallbacks(refresh);
        if(picker!=null)picker.dismiss();
        stopScan();
        super.onPause();
    }
    @Override protected void onDestroy(){
        updateMetadata.shutdownNow();
        if(appUpdate!=null)appUpdate.close();
        super.onDestroy();
    }
}
