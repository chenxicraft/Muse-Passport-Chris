package ai.muse.passport;

import android.app.*;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.*;
import android.os.*;
import com.chaquo.python.*;
import java.util.*;
import java.util.concurrent.*;
import java.nio.charset.StandardCharsets;
import java.time.LocalTime;
import java.io.File;
import java.io.IOException;
import org.json.JSONObject;

@SuppressWarnings("MissingPermission")
public final class BridgeService extends Service {
    public static final String ACTION_SDK_SETTINGS="ai.muse.passport.SDK_SETTINGS";
    static final String ACTION_OTA = "ai.muse.passport.OTA";
    static final String ACTION_POWER_USAGE = "ai.muse.passport.POWER_USAGE";
    static final String ACTION_RETRY_MUSE = "ai.muse.passport.RETRY_MUSE";
    static final String ACTION_SWITCH_DEVICE = "ai.muse.passport.SWITCH_DEVICE";
    static volatile int otaBuild;
    static volatile int batteryPct = -1;
    static volatile boolean batteryUsageSupported;
    static volatile PassportBatteryUsage batteryUsage;
    static volatile boolean passportConnected;
    static volatile boolean otaBusy, otaCanCancel;
    static volatile String otaStatus = "连接 Passport 后可以检查固件更新";
    private final ExecutorService otaIo = Executors.newSingleThreadExecutor();
    private volatile boolean otaCancelled;
    private int otaRequestId;
    // Written on the BLE handler, read by the OTA uploader between windows.
    private volatile boolean otaWriteCommands;
    private volatile boolean otaWindowsEnabled;
    private volatile int otaWindow = 1;
    private volatile boolean otaDeflate;
    private BluetoothGatt otaPhyGatt;
    private static final int OTA_ATT_VALUE_MAX = 495;
    private PendingOta pendingOta;
    private record PendingOta(int id, int op, boolean writeCommand, boolean window,
                              CompletableFuture<PassportTransfer.Reply> result) {}
    public static volatile boolean sdkSettingsSupported, sdkTokenConfigured, sdkSettingsPending;
    public static volatile String sdkSettingsStatus="连接 Passport 后可设置 SDK token";
    private int settingsRequest;
    public static final String ACTION_STOP="ai.muse.passport.STOP";
    private static final UUID SERVICE=UUID.fromString("4d757365-0010-4000-8000-6a6f6c6c7900");
    private static final UUID RX=UUID.fromString("4d757365-0011-4000-8000-6a6f6c6c7900");
    private static final UUID TX=UUID.fromString("4d757365-0012-4000-8000-6a6f6c6c7900");
    private static final UUID CCC=UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    public static volatile String status="尚未连接";
    public static volatile boolean running;
    enum SpeechFeedback {
        IDLE(""), LISTENING("松手发送"), TRANSCRIBING("正在转文字…"), SENT("等待 Muse 回复…"),
        UNCLEAR("我没听清，请重新说"), ERROR("语音识别失败，请重试");

        final String text;
        SpeechFeedback(String text) { this.text = text; }
    }
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static Runnable speechListener;
    private static volatile BridgeService speechService;
    private volatile SpeechFeedback speechFeedback = SpeechFeedback.IDLE;
    private int speechRequest = -1;
    private final Runnable clearSpeech = () -> publishSpeech(SpeechFeedback.IDLE);
    private HandlerThread thread;
    private Handler handler;
    private final ExecutorService python=Executors.newSingleThreadExecutor();
    private BluetoothAdapter adapter;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic rx;
    private BluetoothLeScanner scanner;
    private PyObject backend;
    private Network network;
    private SpeechEngine speech;
    private OfflineTranscriber transcriber;
    private volatile boolean speechSupported, speechFollowSupported;
    private final BridgeProtocol protocol=new BridgeProtocol();
    private final ArrayDeque<Write> writes=new ArrayDeque<>();
    private boolean busy, scanning, stopping, subscribed;
    private final Runnable syncClock = new Runnable() {
        @Override public void run() {
            if (stopping || !subscribed) return;
            int time = LocalTime.now().toSecondOfDay();
            enqueue(BridgeProtocol.CLOCK, 0,
                    new byte[]{(byte) time, (byte)(time >>> 8), (byte)(time >>> 16), 0},
                    null, null);
            handler.postDelayed(this, 600_000);
        }
    };
    private final Runnable pollBattery = new Runnable() {
        @Override public void run() {
            if (stopping || !subscribed) return;
            requestPowerStatus();
            handler.postDelayed(this, 30_000);
        }
    };
    private void requestPowerStatus() {
        if (!stopping && subscribed && !otaBusy) enqueue(BridgeProtocol.POWER_STATUS, 0,
                batteryUsageSupported ? new byte[]{1} : new byte[0], null, null);
    }
    private int mtu=23, sequence=1, failures;
    private volatile long epoch;
    private record Write(byte[] packet, CountDownLatch complete, java.util.concurrent.atomic.AtomicBoolean ok,
                         boolean withoutResponse) {}
    @Override public void onCreate() {
        super.onCreate();
        transcriber=OfflineTranscriber.get(this);
        python.execute(() -> {
            try { transcriber.prepare(); }
            catch (Exception e) { transcriber.reportUnavailable(e); }
        });
        thread=new HandlerThread("PassportBLE"); thread.start(); handler=new Handler(thread.getLooper());
        speechService = this;
        adapter=((BluetoothManager)getSystemService(BLUETOOTH_SERVICE)).getAdapter();
        registerBondReceiver();
        NotificationManager nm=getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("bridge","Passport 连接",NotificationManager.IMPORTANCE_LOW));
    }
    private Notification notification() {
        PendingIntent open=PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class),PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop=PendingIntent.getService(this,1,new Intent(this,BridgeService.class).setAction(ACTION_STOP),PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this,"bridge").setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(getString(R.string.app_name)).setContentText(otaBusy ? otaStatus : status).setContentIntent(open)
                .addAction(new Notification.Action.Builder(null,"断开",stop).build()).setOngoing(true).build();
    }
    public void setStatus(String text) {
        status=text;
        if (running) getSystemService(NotificationManager.class).notify(1,notification());
    }

    static void observeSpeech(Runnable listener) {
        speechListener = listener;
        listener.run();
    }

    static void stopObservingSpeech(Runnable listener) {
        if (speechListener == listener) speechListener = null;
    }

    static SpeechFeedback currentSpeechFeedback() {
        BridgeService service = speechService;
        return service == null ? SpeechFeedback.IDLE : service.speechFeedback;
    }

    private void publishSpeech(SpeechFeedback feedback) {
        handler.removeCallbacks(clearSpeech);
        speechFeedback = feedback;
        if (feedback == SpeechFeedback.IDLE) speechRequest = -1;
        if (feedback == SpeechFeedback.SENT || feedback == SpeechFeedback.UNCLEAR || feedback == SpeechFeedback.ERROR) {
            handler.postDelayed(clearSpeech, 3000);
        }
        MAIN.post(() -> {
            if (speechListener != null) speechListener.run();
        });
    }

    public void setSpeechFeedback(long connection, int request, String state) {
        SpeechFeedback feedback = SpeechFeedback.valueOf(state);
        handler.post(() -> {
            if (stopping || connection != epoch) return;
            if (feedback == SpeechFeedback.LISTENING) speechRequest = request;
            if (request == speechRequest || (feedback == SpeechFeedback.IDLE && request == -1)) {
                publishSpeech(feedback);
            }
        });
    }
    @Override public int onStartCommand(Intent intent,int flags,int startId) {
        if (intent!=null && ACTION_STOP.equals(intent.getAction())) { stopSelf(); return START_NOT_STICKY; }
        if (intent != null && ACTION_POWER_USAGE.equals(intent.getAction())) {
            handler.post(this::requestPowerStatus);
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_RETRY_MUSE.equals(intent.getAction())) {
            handler.post(() -> {
                PyObject bridge = backend;
                if (!stopping && subscribed && bridge != null) python.execute(() -> bridge.callAttr("retry_muse"));
            });
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_SWITCH_DEVICE.equals(intent.getAction())) {
            String address = intent.getStringExtra("device");
            String name = intent.getStringExtra("name");
            handler.post(() -> {
                if (stopping || !running || otaBusy || sdkSettingsPending
                        || address == null || !BluetoothAdapter.checkBluetoothAddress(address) || name == null) return;
                getSharedPreferences("bridge", 0).edit().putString("device", address).putString("name", name).apply();
                clearConnection();
                failures = 0;
                scan();
            });
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_OTA.equals(intent.getAction())) {
            String action = intent.getStringExtra("action");
            String server = intent.getStringExtra("server");
            byte[] manifest = intent.getByteArrayExtra("manifest");
            handler.post(() -> firmwareUpdate(action, server, manifest));
            return START_NOT_STICKY;
        }
        if (intent!=null && ACTION_SDK_SETTINGS.equals(intent.getAction())) {
            String action=intent.getStringExtra("sdk_action");
            String token=intent.getStringExtra("sdk_token");
            intent.removeExtra("sdk_token");
            handler.post(() -> updateSdkSettings(action,token));
            return START_NOT_STICKY;
        }
        if (!running) {
            running=true; stopping=false; status="正在查找 Passport…";
            startForeground(1,notification()); handler.post(this::scan);
        }
        return START_NOT_STICKY;
    }
    private final ScanCallback scanCallback=new ScanCallback() {
        @Override public void onScanResult(int type,ScanResult result) { handler.post(() -> {
            if (!scanning || gatt!=null) return;
            BluetoothDevice d=result.getDevice();
            String preferred=getSharedPreferences("bridge",0).getString("device","");
            if (!preferred.isEmpty() && !preferred.equals(d.getAddress())) return;
            getSharedPreferences("bridge",0).edit().putString("device",d.getAddress()).apply();
            stopScan(); connect(d);
        }); }
        @Override public void onScanFailed(int error) { handler.post(() -> retry("蓝牙扫描失败 ("+error+")")); }
    };
    private void scan() {
        if (stopping || scanning || gatt!=null) return;
        if (getSharedPreferences("bridge",0).getString("device","").isEmpty()) {
            setStatus("请在应用中选择 Passport"); stopSelf(); return;
        }
        if (adapter==null || !adapter.isEnabled()) { retry("请打开手机蓝牙"); return; }
        scanner=adapter.getBluetoothLeScanner();
        if (scanner==null) { retry("蓝牙暂不可用"); return; }
        setStatus("正在查找 Passport；请保持设备开机"); scanning=true;
        // Name filter: the bridge service is discovered after connection because
        // firmware advertising already contains the Muse setup service UUID.
        String preferred=getSharedPreferences("bridge",0).getString("device","");
        ScanFilter.Builder filter=new ScanFilter.Builder();
        if (!preferred.isEmpty()) filter.setDeviceAddress(preferred);
        else filter.setDeviceName(getSharedPreferences("bridge",0).getString("name",""));
        scanner.startScan(Collections.singletonList(filter.build()),new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),scanCallback);
        long scanEpoch = epoch;
        handler.postDelayed(() -> {
            if (scanning && epoch == scanEpoch) { stopScan(); retry("还没找到 Passport，继续查找…"); }
        },15000);
    }
    private void stopScan() { if (scanning && scanner!=null) scanner.stopScan(scanCallback); scanning=false; }
    private void connect(BluetoothDevice device) {
        epoch++; mtu=23; rx=null; subscribed=false; protocol.reset();
        setStatus("正在连接 Passport 蓝牙…");
        gatt=device.connectGatt(this,false,gattCallback,BluetoothDevice.TRANSPORT_LE);
        long generation=epoch;
        handler.postDelayed(() -> { if (epoch==generation && !subscribed) retry("蓝牙配对超时，请确认手机配对弹窗"); },60000);
    }
    private final BluetoothGattCallback gattCallback=new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g,int code,int state) { handler.post(() -> {
            if (g!=gatt || stopping) return;
            if (code!=0 || state==BluetoothProfile.STATE_DISCONNECTED) { retry("Passport 已断开，正在重连…"); return; }
            if (state==BluetoothProfile.STATE_CONNECTED) {
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
                if (!g.requestMtu(498)) g.discoverServices();
            }
        }); }
        @Override public void onMtuChanged(BluetoothGatt g,int value,int code) { handler.post(() -> {
            if (g!=gatt) return; if (code==0) mtu=value; g.discoverServices();
        }); }
        @Override public void onPhyUpdate(BluetoothGatt g, int txPhy, int rxPhy, int status) {
            handler.post(() -> {
                if (g == gatt && otaBusy) android.util.Log.i("PassportOTA",
                        "PHY: tx=" + txPhy + " rx=" + rxPhy + " status=" + status);
            });
        }
        @Override public void onServicesDiscovered(BluetoothGatt g,int code) { handler.post(() -> {
            if (g!=gatt) return;
            BluetoothGattService s=g.getService(SERVICE);
            if (code!=0 || s==null) { retry("Passport 需要刷入蓝牙桥接固件"); return; }
            rx=s.getCharacteristic(RX);
            if (rx==null || s.getCharacteristic(TX)==null) { retry("Passport 蓝牙协议不完整"); return; }
            if (g.getDevice().getBondState()!=BluetoothDevice.BOND_BONDED) {
                setStatus("请在手机上配对，并输入 Passport 屏幕上的六位数字");
                if (!g.getDevice().createBond()) retry("无法开始蓝牙配对");
            } else subscribe();
        }); }
        @Override public void onDescriptorWrite(BluetoothGatt g,BluetoothGattDescriptor d,int code) { handler.post(() -> {
            if (g!=gatt) return;
            if (code!=0) { retry("蓝牙认证失败，请重新配对"); return; }
            subscribed=true; failures=0;
            setStatus("蓝牙已连接，正在获取 Muse 配对信息…");
            Network newNetwork=new Network(); network=newNetwork;
            long generation=epoch;
            python.execute(() -> {
                try {
                    PyObject b=Python.getInstance().getModule("passport_bridge").callAttr("Bridge",BridgeService.this,newNetwork,generation);
                    handler.post(() -> {
                        if (generation!=epoch || stopping) { python.execute(() -> b.callAttr("stop")); newNetwork.close(); return; }
                        backend=b; enqueue(BridgeProtocol.HELLO,0,new byte[0],null,null);
                    });
                } catch (Exception e) { handler.post(() -> retry("Muse 运行模块启动失败")); }
            });
        }); }
        @Override public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c,byte[] value) { onPacket(g,value.clone()); }
        @Override public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c) {
            if (Build.VERSION.SDK_INT<33) onPacket(g,c.getValue().clone());
        }
        @Override public void onCharacteristicWrite(BluetoothGatt g,BluetoothGattCharacteristic c,int code) { handler.post(() -> {
            if (g!=gatt || writes.isEmpty()) return;
            Write w=writes.removeFirst(); busy=false;
            if (code!=0) { if (w.complete!=null) { w.ok.set(false); w.complete.countDown(); } retry("蓝牙发送失败"); return; }
            if (w.complete!=null) w.complete.countDown(); pump();
        }); }
    };
    private void onPacket(BluetoothGatt g,byte[] packet) { handler.post(() -> {
        if (g!=gatt || !subscribed) return;
        try {
            BridgeProtocol.Message m=protocol.feed(packet);
            if (m==null) return;
            PendingOta pending = pendingOta;
            boolean fastAck = m.type()==BridgeProtocol.OTA && pending!=null && pending.writeCommand()
                    && pending.id()==m.id();
            enqueue(BridgeProtocol.ACK,m.sequence(),new byte[0],null,null,fastAck);
            if (m.type()==BridgeProtocol.CREDENTIALS) {
                JSONObject info=new JSONObject(new String(m.body(),StandardCharsets.UTF_8));
                passportConnected = true;
                sdkTokenConfigured=info.optBoolean("sdk_token_configured",false);
                sdkSettingsSupported=info.optBoolean("sdk_settings",false);
                otaBuild=info.optInt("ota_build",0);
                otaDeflate = info.optBoolean("ota_deflate", false);
                otaWindow=mtu>=185 ? Math.min(PassportTransfer.MAX_WINDOW, info.optInt("ota_window",1)) : 1;
                handler.removeCallbacks(syncClock);
                if (info.optBoolean("local_clock")) syncClock.run();
                handler.removeCallbacks(pollBattery);
                setBatteryPct(info.optInt("battery_pct", -1));
                batteryUsageSupported = info.optBoolean("battery_usage_v1");
                if (batteryUsageSupported) pollBattery.run();
                else if (info.has("battery_pct")) handler.postDelayed(pollBattery, 30_000);
                speechSupported="opus-16000-60-v1".equals(info.optString("reply_speech")) && mtu>=140;
                speechFollowSupported=speechSupported && "source-v1".equals(info.optString("speech_follow")) && mtu>=144;
                if (!sdkSettingsPending) sdkSettingsStatus=sdkSettingsSupported
                        ? (sdkTokenConfigured?"SDK token 已设置":"尚未设置 SDK token")
                        : "请升级 Passport 固件以设置 SDK token";
            }
            if (m.type() == BridgeProtocol.POWER_STATUS) {
                if (m.body().length == 1) setBatteryPct(Byte.toUnsignedInt(m.body()[0]));
                else if (batteryUsageSupported) {
                    PassportBatteryUsage stats = PassportBatteryUsage.decode(m.body());
                    if (stats != null) {
                        batteryUsage = stats;
                        setBatteryPct(stats.percent());
                    }
                }
                return;
            }
            if (m.type() == BridgeProtocol.OTA) {
                if (pending != null && m.id() == pending.id()) {
                    try {
                        PassportTransfer.Reply value = PassportTransfer.decode(m.body(), pending.op());
                        if (pending.writeCommand() && value.code() != 0) {
                            retry("蓝牙快速写入未确认，正在降速续传…");
                        } else {
                            pending.result().complete(value);
                        }
                    } catch (IOException error) {
                        if (pending.writeCommand()) retry("蓝牙写入应答异常，正在降速续传…");
                        else pending.result().completeExceptionally(error);
                    }
                }
                return;
            }
            if (m.type()==BridgeProtocol.SDK_SETTINGS) {
                if (m.id()!=settingsRequest || !sdkSettingsPending) return;
                JSONObject reply=new JSONObject(new String(m.body(),StandardCharsets.UTF_8));
                sdkSettingsPending=false;
                if (!reply.optBoolean("ok")) {
                    sdkSettingsStatus="保存失败，请检查 token 格式并重试";
                } else {
                    sdkTokenConfigured=reply.optBoolean("configured");
                    sdkSettingsStatus=sdkTokenConfigured?"已保存到 Passport，设备正在重启…":"已清除，设备正在重启…";
                }
                return;
            }
            if (m.type()==BridgeProtocol.SPEECH_STATUS) { return; }
            PyObject b=backend;
            if (b!=null) python.execute(() -> b.callAttr("feed",m.type(),m.id(),m.body()));
        } catch (Exception e) { retry("蓝牙数据顺序错误，请重连"); }
    }); }
    private void updateSdkSettings(String action,String token) {
        if (!running || !subscribed || !sdkSettingsSupported || sdkSettingsPending) {
            sdkSettingsStatus="请先连接支持设备设置的 Passport"; return;
        }
        if (!"clear".equals(action) && (!"set".equals(action) || token==null || !token.matches("mgst_[A-Za-z0-9_-]{1,58}"))) {
            sdkSettingsStatus="token 应以 mgst_ 开头，最多 63 个字符"; return;
        }
        try {
            JSONObject request=new JSONObject().put("action",action);
            if ("set".equals(action)) request.put("token",token);
            byte[] body=request.toString().getBytes(StandardCharsets.UTF_8);
            int id=settingsRequest=(settingsRequest+1)&65535;
            long generation=epoch;
            sdkSettingsPending=true; sdkSettingsStatus="正在保存到 Passport…";
            enqueue(BridgeProtocol.SDK_SETTINGS,id,body,null,null);
            Arrays.fill(body,(byte)0);
            handler.postDelayed(() -> {
                if (generation==epoch && id==settingsRequest && sdkSettingsPending) {
                    sdkSettingsPending=false;
                    sdkSettingsStatus="未收到保存确认，请重连后检查设置状态";
                }
            },10000);
        } catch (Exception e) {
            sdkSettingsPending=false; sdkSettingsStatus="无法保存，请重新连接后再试";
        }
    }
    private void subscribe() {
        if (gatt==null || rx==null) return;
        BluetoothGattCharacteristic tx=gatt.getService(SERVICE).getCharacteristic(TX);
        if (!gatt.setCharacteristicNotification(tx,true)) { retry("无法启用蓝牙接收"); return; }
        BluetoothGattDescriptor descriptor=tx.getDescriptor(CCC);
        if (descriptor==null) { retry("蓝牙通知描述符缺失"); return; }
        if (Build.VERSION.SDK_INT>=33) {
            if (gatt.writeDescriptor(descriptor,BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)!=BluetoothStatusCodes.SUCCESS) retry("无法启用蓝牙通知");
        } else {
            descriptor.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            if (!gatt.writeDescriptor(descriptor)) retry("无法启用蓝牙通知");
        }
    }
    private final BroadcastReceiver bondReceiver=new BroadcastReceiver() {
        @Override public void onReceive(Context context,Intent intent) { handler.post(() -> {
            BluetoothDevice d=intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            if (gatt==null || d==null || !d.equals(gatt.getDevice())) return;
            int state=intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE,0);
            if (state==BluetoothDevice.BOND_BONDED) subscribe();
            else if (state==BluetoothDevice.BOND_NONE) retry("配对取消，请在手机上重新配对");
        }); }
    };
    @Override public void onTaskRemoved(Intent root) { /* Keep the user-started connection while screen is locked. */ }
    private void enqueue(int type,int id,byte[] body,CountDownLatch complete,java.util.concurrent.atomic.AtomicBoolean ok) {
        enqueue(type,id,body,complete,ok,false);
    }
    private void enqueue(int type,int id,byte[] body,CountDownLatch complete,java.util.concurrent.atomic.AtomicBoolean ok,
                         boolean otaWriteCommand) {
        enqueue(type,id,body,complete,ok,otaWriteCommand,244);
    }
    private void enqueue(int type,int id,byte[] body,CountDownLatch complete,java.util.concurrent.atomic.AtomicBoolean ok,
                         boolean otaWriteCommand,int attributeLimit) {
        if (gatt==null || rx==null || !subscribed || writes.size()>256) {
            if (complete!=null) { ok.set(false); complete.countDown(); } return;
        }
        List<byte[]> packets=BridgeProtocol.packets(type,id,sequence++ & 65535,body,mtu,attributeLimit);
        if (type==BridgeProtocol.SPEECH_DATA && packets.size()!=1) {
            if(complete!=null){ok.set(false);complete.countDown();}return;
        }
        boolean withoutResponse = otaWriteCommand || type == BridgeProtocol.SPEECH_DATA;
        for (int i=0;i<packets.size();i++) {
            writes.addLast(new Write(packets.get(i),i==packets.size()-1?complete:null,ok,withoutResponse));
        }
        pump();
    }
    private void pump() {
        if (busy || writes.isEmpty() || gatt==null) return;
        busy=true; Write write=writes.peekFirst(); byte[] data=write.packet;
        int mode=write.withoutResponse?BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE:BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        boolean accepted;
        if (Build.VERSION.SDK_INT>=33) accepted=gatt.writeCharacteristic(rx,data,mode)==BluetoothStatusCodes.SUCCESS;
        else { rx.setWriteType(mode); rx.setValue(data); accepted=gatt.writeCharacteristic(rx); }
        if (!accepted) { busy=false; retry("蓝牙发送繁忙，正在重连…"); }
    }
    public boolean sendMessage(int type,int id,byte[] body) {
        return sendMessage(type,id,body,epoch);
    }
    private boolean sendMessage(int type,int id,byte[] body,long connection) {
        CountDownLatch done=new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean ok=new java.util.concurrent.atomic.AtomicBoolean(true);
        handler.post(() -> {
            if(connection!=epoch){ok.set(false);done.countDown();return;}
            enqueue(type,id,body,done,ok);
        });
        try { return done.await(30,TimeUnit.SECONDS) && ok.get(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
    }
    public byte[] speechReady() {
        return new byte[0]; // This edition only displays text replies.
    }
    public void beginTranscription(int id) throws Exception {
        transcriber.begin(id);
    }
    public void feedTranscription(int id,byte[] pcm) throws Exception {transcriber.feed(id,pcm);}
    public String finishTranscription(int id) throws Exception {return transcriber.finish(id);}
    public void cancelTranscription(int id) {transcriber.cancel(id);}
    public void replySpeech(long session,String text,long limit,long connection) {replySpeech(session,text,limit,connection,false);}
    public void replySpeech(long session,String text,long limit,long connection,boolean follow) {
        // Deliberately silent: never synthesize or transmit reply audio.
    }
    private static void setBatteryPct(int value) {
        batteryPct = value >= 0 && value <= 100 ? value : -1;
    }

    private void clearConnection() {
        handler.removeCallbacks(syncClock);
        handler.removeCallbacks(pollBattery);
        batteryPct = -1;
        batteryUsageSupported = false;
        batteryUsage = null;
        passportConnected = false;
        publishSpeech(SpeechFeedback.IDLE);
        python.execute(() -> transcriber.cancelAll());
        speechSupported=false; speechFollowSupported=false;
        epoch++; stopScan(); subscribed=false; rx=null; protocol.reset();
        sdkSettingsSupported=false;
        otaBuild=0;
        otaWindow=1;
        otaDeflate=false;
        otaPhyGatt=null;
        if (pendingOta != null) {
            if (pendingOta.writeCommand() && !pendingOta.result().isDone()) {
                if (pendingOta.window()) otaWindowsEnabled = false;
                else otaWriteCommands = false;
            }
            pendingOta.result().completeExceptionally(new PassportTransfer.Disconnected());
            pendingOta=null;
        }
        if (sdkSettingsPending) sdkSettingsStatus="连接已中断，请重连后检查设置状态";
        sdkSettingsPending=false;
        if (gatt!=null) { gatt.disconnect(); gatt.close(); gatt=null; }
        for (Write w:writes) if (w.complete!=null) { w.ok.set(false); w.complete.countDown(); }
        writes.clear(); busy=false;
        PyObject b=backend; backend=null;
        if (b!=null) python.execute(() -> b.callAttr("stop"));
        if (network!=null) { network.close(); network=null; }
    }
    private void retry(String text) {
        clearConnection(); setStatus(text);
        if (!stopping) {
            long generation=epoch;
            handler.postDelayed(() -> { if (!stopping && epoch==generation) scan(); },Math.min(30000,2000L<<Math.min(failures++,4)));
        }
    }
    @Override public void onDestroy() {
        stopping=true; running=false;
        if (speechService == this) speechService = null;
        otaCancelled=true;
        otaIo.shutdownNow();
        handler.post(() -> { clearConnection(); python.shutdown(); thread.quitSafely(); });
        unregisterReceiver(bondReceiver);
        status="已断开"; stopForeground(STOP_FOREGROUND_REMOVE); super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) { return null; }
    @Override public void onStart(Intent intent,int startId) { super.onStart(intent,startId); }
    private void registerBondReceiver() {
        IntentFilter f=new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        if (Build.VERSION.SDK_INT>=33) registerReceiver(bondReceiver,f,Context.RECEIVER_EXPORTED);
        else registerReceiver(bondReceiver,f);
    }

    private void otaProgress(String text) {
        if (text.equals(otaStatus)) return;
        otaStatus = text;
        if (running) getSystemService(NotificationManager.class).notify(1, notification());
    }

    private void firmwareUpdate(String action, String server, byte[] manifest) {
        if ("cancel".equals(action)) {
            if (otaCanCancel) otaCancelled = true;
            return;
        }
        if (otaBusy || !"install".equals(action)) return;
        if (!subscribed || otaBuild <= 0) {
            otaProgress(subscribed ? "当前固件需要先通过 USB 安装 OTA 版" : "请先连接 Passport");
            return;
        }
        PassportUpdates.Release selected;
        try {
            if (manifest == null) throw new IOException("Missing firmware manifest");
            selected = PassportUpdates.parse(PassportUpdates.server(server), manifest);
        } catch (Exception error) {
            otaProgress("无法验证更新信息，请重新检查固件更新。");
            return;
        }
        if (selected.build() <= otaBuild) return;
        otaWriteCommands = true;
        otaWindowsEnabled = true;
        otaCancelled = false;
        otaBusy = otaCanCancel = true;
        otaProgress("正在下载签名固件…");
        otaIo.execute(() -> installFirmware(selected));
    }

    private void installFirmware(PassportUpdates.Release release) {
        File image = null;
        try {
            image = PassportUpdates.download(release, getCacheDir(), () -> otaCancelled,
                    progress -> otaProgress("正在下载签名固件 · " + progress + "%"));
            PassportTransfer.upload(new PassportTransfer.Link() {
                @Override public PassportTransfer.Reply exchange(byte[] request) throws Exception {
                    return otaExchange(request);
                }
                @Override public int windowBlocks() {
                    return otaWindowsEnabled && otaWriteCommands ? otaWindow : 1;
                }
                @Override public boolean supportsDeflate() { return otaDeflate; }
                @Override public PassportTransfer.Reply writeWindow(byte[][] requests) throws Exception {
                    return otaExchangeWindow(requests);
                }
            }, release, image, () -> otaCancelled, this::otaProgress);
            otaCanCancel = false;
            if (otaCancelled) throw new InterruptedException();
            otaProgress("校验完成，等待 Passport 重启并验证…");
            PassportTransfer.commit(this::otaExchange);
            awaitInstalled(release.build());
            otaProgress("已更新至 1.0.5-ota." + release.build());
        } catch (InterruptedException cancelled) {
            if (running) {
                try { otaExchange(new byte[]{PassportTransfer.CANCEL}); }
                catch (Exception ignored) { /* The device expires abandoned transfers. */ }
            }
            otaProgress("已取消更新");
        } catch (Exception error) {
            otaProgress("更新未完成。" + updateReason(error));
        } finally {
            if (image != null) image.delete();
            endOta();
        }
    }

    private void endOta() {
        otaCanCancel = false;
        otaBusy = false;
        handler.post(() -> {
            if (gatt!=null && gatt==otaPhyGatt) {
                int available=BluetoothDevice.PHY_LE_1M_MASK | BluetoothDevice.PHY_LE_2M_MASK;
                gatt.setPreferredPhy(available, available, BluetoothDevice.PHY_OPTION_NO_PREFERRED);
            }
            otaPhyGatt=null;
        });
        if (running) getSystemService(NotificationManager.class).notify(1, notification());
    }

    private static String updateReason(Exception error) {
        String message = error.getMessage();
        if (message != null && message.matches("[\\p{IsHan}。A-Za-z0-9 ·%]{1,90}")) return message;
        return "可保持设备开机后重试。";
    }

    private void awaitInstalled(int target) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 90_000;
        while (running && SystemClock.elapsedRealtime() < deadline) {
            if (otaBuild == target) {
                try {
                    PassportTransfer.Reply result = otaExchange(new byte[]{PassportTransfer.STATUS});
                    if (result.code() == 0 && result.value() == target) return;
                } catch (PassportTransfer.Disconnected ignored) { /* Wait for BLE discovery. */ }
            }
            Thread.sleep(1200);
        }
        throw new IOException("尚未收到新固件启动确认，请重连后检查版本");
    }

    private PassportTransfer.Reply otaExchange(byte[] data) throws Exception {
        return otaExchangeWindow(new byte[][]{data.clone()});
    }

    private PassportTransfer.Reply otaExchangeWindow(byte[][] requests) throws Exception {
        CompletableFuture<PassportTransfer.Reply> reply = new CompletableFuture<>();
        int last = requests.length - 1;
        byte op = requests[last][0];
        boolean window = last>0 || op==PassportTransfer.WRITE_LZ4 || op==PassportTransfer.WRITE_DEFLATE;
        Runnable timeout = () -> {
            if (pendingOta != null && pendingOta.result() == reply && !reply.isDone()) {
                retry("蓝牙快速写入未确认，正在降速续传…");
            }
        };
        handler.post(() -> {
            if (stopping || !subscribed || otaBuild <= 0 || gatt == null) {
                reply.completeExceptionally(new PassportTransfer.Disconnected());
                return;
            }
            if (op==PassportTransfer.START && otaPhyGatt!=gatt) {
                android.util.Log.i("PassportOTA", "MTU=" + mtu + ", window=" + otaWindow
                        + ", deflate=" + otaDeflate + ", writesWithoutResponse=" + otaWriteCommands);
            }
            if (op==PassportTransfer.START && otaWriteCommands && otaPhyGatt!=gatt && adapter.isLe2MPhySupported()) {
                gatt.setPreferredPhy(BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_LE_2M_MASK,
                        BluetoothDevice.PHY_OPTION_NO_PREFERRED);
                otaPhyGatt=gatt;
            }
            boolean writeCommand = otaWriteCommands && (window || op==PassportTransfer.WRITE) && rx != null
                    && (rx.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0;
            if (window && (!otaWindowsEnabled || !writeCommand || otaWindow<requests.length || otaWindow<2 || writes.size()>128)) {
                otaWindowsEnabled=false;
                reply.completeExceptionally(new PassportTransfer.Disconnected());
                return;
            }
            int firstId = (otaRequestId + 1) & 65535;
            otaRequestId += requests.length;
            pendingOta = new PendingOta((firstId+last)&65535, op, writeCommand, window, reply);
            if (writeCommand) handler.postDelayed(timeout, 5000);
            for (int i=0; i<requests.length; i++) {
                enqueue(BridgeProtocol.OTA,(firstId+i)&65535,requests[i],null,null,writeCommand,
                        window ? OTA_ATT_VALUE_MAX : 244);
            }
        });
        try { return reply.get(35, TimeUnit.SECONDS); }
        catch (TimeoutException error) { throw new PassportTransfer.Disconnected(); }
        catch (ExecutionException error) {
            if (error.getCause() instanceof Exception cause) throw cause;
            throw error;
        } finally {
            handler.post(() -> {
                handler.removeCallbacks(timeout);
                if (pendingOta != null && pendingOta.result() == reply) pendingOta = null;
            });
        }
    }
}
