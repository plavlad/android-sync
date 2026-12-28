package com.sync.iphonesync;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public class SyncService extends Service {
    public static final String TAG = "iPhoneSync";
    public static final String ACTION_STATUS_UPDATE = "com.sync.iphonesync.STATUS_UPDATE";
    public static final String EXTRA_STATUS = "status";
    public static final String EXTRA_LOG = "log";

    public static final String PREF_NAME = "iphonesync_prefs";
    public static final String PREF_TARGET_MAC = "target_mac";
    public static final String DEFAULT_MAC = "10:7D:C8:02:90:27";

    public static final UUID ANCS_SERVICE_UUID  = UUID.fromString("7905f431-b5ce-4e99-a40f-4b1e122d00d0");
    public static final UUID NOTIF_SOURCE_UUID  = UUID.fromString("9fbf120d-6301-42d9-8c58-25e699a21dbd");
    public static final UUID CONTROL_POINT_UUID = UUID.fromString("69d1d8f3-45e1-49a8-9821-9bbdf552d88f");
    public static final UUID DATA_SOURCE_UUID   = UUID.fromString("22eac6e9-24d6-4bb5-be44-b36ace7c7bfb");
    public static final UUID CCCD_UUID          = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private static final String CHANNEL_ID = "iphonesync_channel";
    private static final int NOTIF_ID = 1001;
    private static final int MAX_LOG_LINES = 80;

    private static final int MAX_DIRECT_RETRIES = 2;
    private static final long DIRECT_CONNECT_TIMEOUT_MS = 15_000L;
    private static final long ANCS_READY_TIMEOUT_MS = 18_000L;
    private static final long DISCOVER_DELAY_MS = 600L;
    private static final long WATCHDOG_INTERVAL_MS = 45_000L;
    private static final long ACL_NUDGE_DELAY_MS = 1_500L;
    private static final int MAX_DISCOVER_RETRIES = 2;

    public static final String STATE_DISCONNECTED = "DISCONNECTED";
    public static final String STATE_WAITING = "WAITING";
    public static final String STATE_CONNECTING = "CONNECTING";
    public static final String STATE_CONNECTED = "CONNECTED";

    public static volatile SyncService instance;

    private Handler handler;
    private BluetoothGatt bluetoothGatt;
    private BluetoothGattCharacteristic controlPointChar;

    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private MediaSessionManager mediaSessionManager;
    private ComponentName listenerComponent;

    // All BLE state below is mutated strictly on the main Handler thread.
    private String connState = STATE_DISCONNECTED;
    private boolean isConnected = false;
    private boolean isAncsReady = false;
    private boolean isPassiveAutoConnect = false;
    private boolean isReceiverRegistered = false;
    private int directRetryCount = 0;
    private int discoverRetryCount = 0;
    private int gattGeneration = 0;
    private long lastConnectAttemptMs = 0L;
    private String lastNotificationText = "";

    private boolean isCallActive = false;
    private boolean wasPlayingBeforeCall = false;
    private final List<String> packagesToResume = new ArrayList<>();
    private final Map<Integer, Integer> activeCallUids = new HashMap<>();
    private final Deque<String> logBuffer = new ArrayDeque<>(MAX_LOG_LINES);
    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss", Locale.US);

    private final Runnable directReconnectRunnable = () -> startConnectionAttempt(false, "плановое переподключение");

    private final Runnable passiveReconnectRunnable = () -> startConnectionAttempt(true, "фоновое ожидание iPhone");

    private final Runnable connectTimeoutRunnable = () -> {
        if (isConnected) return;
        if (!isPassiveAutoConnect && bluetoothGatt != null) {
            log("Таймаут прямого подключения (15с), закрываю GATT.");
            closeCurrentGatt();
            scheduleNextAttempt(false, -1);
        }
    };

    private final Runnable ancsReadyTimeoutRunnable = () -> {
        if (!isConnected || isAncsReady) return;
        log("Таймаут активации ANCS (18с), сбрасываю соединение.");
        closeCurrentGatt();
        scheduleNextAttempt(false, -1);
    };

    private final Runnable discoverRunnable = () -> {
        if (!isConnected || bluetoothGatt == null || isAncsReady) return;
        try {
            boolean started = bluetoothGatt.discoverServices();
            if (!started) {
                log("discoverServices() вернул false.");
                handleAncsSetupFailure("discoverServices=false");
            }
        } catch (SecurityException e) {
            log("Нет BLUETOOTH_CONNECT для discoverServices: " + e.getMessage());
            closeCurrentGatt();
            scheduleNextAttempt(false, -1);
        } catch (Exception e) {
            log("Ошибка discoverServices: " + e.getMessage());
            handleAncsSetupFailure("discoverServices exception");
        }
    };

    private final Runnable aclNudgeRunnable = () -> {
        if (isAncsReady) return;
        if (isConnected && bluetoothGatt != null) {
            // Link is already up; give ANCS timeout a chance to finish.
            return;
        }
        BluetoothAdapter adapter = getBluetoothAdapter();
        if (adapter == null || !adapter.isEnabled()) return;
        if (isPassiveAutoConnect) {
            log("Обнаружен ACL-сигнал iPhone — переключаюсь на прямое подключение.");
            directRetryCount = 0;
            startConnectionAttempt(false, "ACL_CONNECTED");
        }
    };

    private final Runnable watchdogRunnable = new Runnable() {
        @Override
        public void run() {
            try {
                runWatchdogCheck();
            } finally {
                handler.postDelayed(this, WATCHDOG_INTERVAL_MS);
            }
        }
    };

    private final BroadcastReceiver btReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String action = intent.getAction();
            handler.post(() -> handleBtBroadcast(action, intent));
        }
    };

    public boolean isConnected() {
        return isConnected && isAncsReady;
    }

    public boolean isBleLinkUp() {
        return isConnected;
    }

    public String getConnectionState() {
        return connState;
    }

    public boolean isCallActive() {
        return isCallActive;
    }

    public List<String> getRecentLogs() {
        synchronized (logBuffer) {
            return new ArrayList<>(logBuffer);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        handler = new Handler(Looper.getMainLooper());
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        mediaSessionManager = (MediaSessionManager) getSystemService(Context.MEDIA_SESSION_SERVICE);
        listenerComponent = new ComponentName(this, MediaListener.class);

        createNotificationChannel();
        startForegroundSafe("Поиск iPhone...");
        registerBtReceiver();

        log("Служба синхронизации v1.1.0 запущена.");
        startConnectionAttempt(false, "старт службы");
        handler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS);
    }

    private void startForegroundSafe(String text) {
        Notification notification = buildNotification(text);
        lastNotificationText = text;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(NOTIF_ID, notification);
            }
        } catch (Exception e) {
            Log.e(TAG, "startForeground(connectedDevice) fallback: " + e.getMessage());
            startForeground(NOTIF_ID, notification);
        }
    }

    private void registerBtReceiver() {
        if (isReceiverRegistered) return;
        IntentFilter filter = new IntentFilter();
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(btReceiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(btReceiver, filter);
        }
        isReceiverRegistered = true;
    }

    private void handleBtBroadcast(String action, Intent intent) {
        if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
            int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
            if (state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF) {
                log("Bluetooth выключен — закрываю GATT.");
                cancelConnectionTimers();
                closeCurrentGatt();
                setConnState(STATE_DISCONNECTED);
                updateNotification("Bluetooth выключен");
            } else if (state == BluetoothAdapter.STATE_ON) {
                log("Bluetooth включён — запускаю переподключение.");
                directRetryCount = 0;
                startConnectionAttempt(false, "Bluetooth ON");
            }
            return;
        }

        BluetoothDevice dev = getDeviceExtra(intent);
        String targetMac = getTargetMac();
        if (dev == null || dev.getAddress() == null || !targetMac.equalsIgnoreCase(dev.getAddress())) {
            return;
        }

        if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) {
            int bond = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR);
            if (bond == BluetoothDevice.BOND_BONDED) {
                log("Сопряжение с iPhone восстановлено (BOND_BONDED).");
                if (isConnected && !isAncsReady) {
                    handler.removeCallbacks(discoverRunnable);
                    handler.postDelayed(discoverRunnable, DISCOVER_DELAY_MS);
                } else if (!isConnected) {
                    directRetryCount = 0;
                    startConnectionAttempt(false, "BOND_BONDED");
                }
            }
        } else if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
            if (!isAncsReady) {
                handler.removeCallbacks(aclNudgeRunnable);
                handler.postDelayed(aclNudgeRunnable, ACL_NUDGE_DELAY_MS);
            }
        } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
            handler.removeCallbacks(aclNudgeRunnable);
        }
    }

    @SuppressWarnings("deprecation")
    private BluetoothDevice getDeviceExtra(Intent intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
        }
        return intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
    }

    private void runWatchdogCheck() {
        BluetoothAdapter adapter = getBluetoothAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            return;
        }
        if (isAncsReady && bluetoothGatt != null) {
            return;
        }
        long elapsed = SystemClock.elapsedRealtime() - lastConnectAttemptMs;
        if (bluetoothGatt == null) {
            log("Watchdog: GATT отсутствует — запускаю ожидание iPhone.");
            startConnectionAttempt(true, "watchdog (null)");
        } else if (!isPassiveAutoConnect && !isConnected && elapsed > DIRECT_CONNECT_TIMEOUT_MS + 5_000L) {
            log("Watchdog: прямое подключение зависло — перезапуск.");
            closeCurrentGatt();
            scheduleNextAttempt(false, -1);
        } else if (isConnected && !isAncsReady && elapsed > ANCS_READY_TIMEOUT_MS + 5_000L) {
            log("Watchdog: ANCS завис — перезапуск.");
            closeCurrentGatt();
            scheduleNextAttempt(false, -1);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        handler.post(() -> {
            if (!isAncsReady && bluetoothGatt == null) {
                directRetryCount = 0;
                startConnectionAttempt(false, "onStartCommand");
            }
        });
        return START_STICKY;
    }

    private void setConnState(String state) {
        connState = state;
        Intent it = new Intent(ACTION_STATUS_UPDATE);
        it.setPackage(getPackageName());
        it.putExtra(EXTRA_STATUS, state);
        sendBroadcast(it);
    }

    private void log(String msg) {
        String line = "[" + timeFmt.format(new Date()) + "] " + msg;
        Log.i(TAG, msg);
        synchronized (logBuffer) {
            if (logBuffer.size() >= MAX_LOG_LINES) {
                logBuffer.removeFirst();
            }
            logBuffer.addLast(line);
        }
        Intent it = new Intent(ACTION_STATUS_UPDATE);
        it.setPackage(getPackageName());
        it.putExtra(EXTRA_LOG, line);
        it.putExtra(EXTRA_STATUS, connState);
        sendBroadcast(it);
    }

    public void triggerReconnect() {
        handler.post(() -> {
            log("Запрошено ручное переподключение.");
            cancelConnectionTimers();
            closeCurrentGatt();
            directRetryCount = 0;
            startConnectionAttempt(false, "ручной запрос");
        });
    }

    private String getTargetMac() {
        SharedPreferences sp = getSharedPreferences(PREF_NAME, MODE_PRIVATE);
        return sp.getString(PREF_TARGET_MAC, DEFAULT_MAC);
    }

    private BluetoothAdapter getBluetoothAdapter() {
        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        return bm != null ? bm.getAdapter() : null;
    }

    private BluetoothDevice resolveTargetDevice(BluetoothAdapter adapter, String targetMac) {
        try {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    if (targetMac.equalsIgnoreCase(d.getAddress())) {
                        return d;
                    }
                }
            }
        } catch (SecurityException e) {
            log("Нет BLUETOOTH_CONNECT для getBondedDevices: " + e.getMessage());
        }
        try {
            return adapter.getRemoteDevice(targetMac);
        } catch (Exception e) {
            log("Некорректный MAC адрес: " + targetMac);
            return null;
        }
    }

    private void startConnectionAttempt(boolean autoConnect, String reason) {
        cancelConnectionTimers();
        BluetoothAdapter adapter = getBluetoothAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            closeCurrentGatt();
            setConnState(STATE_DISCONNECTED);
            updateNotification("Bluetooth выключен");
            log("Bluetooth недоступен (" + reason + ") — жду включения.");
            return;
        }

        String targetMac = getTargetMac();
        BluetoothDevice targetDevice = resolveTargetDevice(adapter, targetMac);
        if (targetDevice == null) {
            setConnState(STATE_DISCONNECTED);
            handler.postDelayed(passiveReconnectRunnable, 15_000L);
            return;
        }

        closeCurrentGatt();

        isPassiveAutoConnect = autoConnect;
        discoverRetryCount = 0;
        lastConnectAttemptMs = SystemClock.elapsedRealtime();
        final int gen = ++gattGeneration;

        String devName;
        try {
            devName = targetDevice.getName();
        } catch (SecurityException e) {
            devName = null;
        }
        if (devName == null || devName.isEmpty()) devName = "iPhone";

        setConnState(autoConnect ? STATE_WAITING : STATE_CONNECTING);
        if (autoConnect) {
            log("Фоновое авто-подключение (autoConnect=true) к " + devName + " [" + targetMac + "] (" + reason + ")");
            updateNotification("Ожидание iPhone...");
        } else {
            log("Прямое подключение к " + devName + " [" + targetMac + "] (" + reason + ")");
            updateNotification("Подключение к " + devName + "...");
        }

        try {
            BluetoothGatt gatt = targetDevice.connectGatt(
                this,
                autoConnect,
                createGattCallback(gen),
                BluetoothDevice.TRANSPORT_LE
            );
            if (gatt == null) {
                log("connectGatt вернул null.");
                scheduleNextAttempt(false, -1);
                return;
            }
            bluetoothGatt = gatt;
            if (!autoConnect) {
                handler.postDelayed(connectTimeoutRunnable, DIRECT_CONNECT_TIMEOUT_MS);
            }
        } catch (SecurityException e) {
            log("Нет BLUETOOTH_CONNECT для connectGatt: " + e.getMessage());
            setConnState(STATE_DISCONNECTED);
            updateNotification("Нет разрешения Bluetooth");
            handler.postDelayed(passiveReconnectRunnable, 15_000L);
        } catch (Exception e) {
            log("Ошибка вызова connectGatt: " + e.getMessage());
            scheduleNextAttempt(false, -1);
        }
    }

    private void scheduleNextAttempt(boolean wasConnectedBeforeDrop, int status) {
        cancelConnectionTimers();
        if (wasConnectedBeforeDrop) {
            directRetryCount = 0;
        }
        BluetoothAdapter adapter = getBluetoothAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            setConnState(STATE_DISCONNECTED);
            updateNotification("Bluetooth выключен");
            return;
        }
        if (directRetryCount < MAX_DIRECT_RETRIES) {
            directRetryCount++;
            long delayMs = (directRetryCount == 1) ? 2_000L : 5_000L;
            if (status == 133) {
                delayMs += 1_500L;
            }
            setConnState(STATE_WAITING);
            updateNotification("Переподключение...");
            log("Попытка #" + directRetryCount + " через " + (delayMs / 1000.0) + "с...");
            handler.postDelayed(directReconnectRunnable, delayMs);
        } else {
            // Switch to controller-managed passive autoConnect=true (instant wake on iPhone return, no GATT spam).
            setConnState(STATE_WAITING);
            handler.postDelayed(passiveReconnectRunnable, 1_500L);
        }
    }

    private void cancelConnectionTimers() {
        handler.removeCallbacks(directReconnectRunnable);
        handler.removeCallbacks(passiveReconnectRunnable);
        handler.removeCallbacks(connectTimeoutRunnable);
        handler.removeCallbacks(ancsReadyTimeoutRunnable);
        handler.removeCallbacks(discoverRunnable);
        handler.removeCallbacks(aclNudgeRunnable);
    }

    private void cancelAllTimers() {
        cancelConnectionTimers();
        handler.removeCallbacks(watchdogRunnable);
    }

    private void closeCurrentGatt() {
        isConnected = false;
        isAncsReady = false;
        controlPointChar = null;
        BluetoothGatt g = bluetoothGatt;
        bluetoothGatt = null;
        gattGeneration++;
        if (g != null) {
            safeCloseGatt(g);
        }
    }

    private void safeCloseGatt(BluetoothGatt g) {
        try {
            g.disconnect();
        } catch (Exception ignored) {}
        try {
            g.close();
        } catch (Exception ignored) {}
    }

    private void refreshGattCache(BluetoothGatt gatt) {
        try {
            Method refresh = gatt.getClass().getMethod("refresh");
            Object ok = refresh.invoke(gatt);
            log("Сброс кэша GATT: " + ok);
        } catch (Exception ignored) {}
    }

    private void handleAncsSetupFailure(String reason) {
        handler.removeCallbacks(discoverRunnable);
        handler.removeCallbacks(ancsReadyTimeoutRunnable);
        if (bluetoothGatt == null) return;
        if (discoverRetryCount < MAX_DISCOVER_RETRIES) {
            discoverRetryCount++;
            long delay = 1_200L * discoverRetryCount;
            log("ANCS не готов (" + reason + "), повтор #" + discoverRetryCount + " через " + delay + "мс.");
            refreshGattCache(bluetoothGatt);
            handler.postDelayed(discoverRunnable, delay);
            handler.postDelayed(ancsReadyTimeoutRunnable, ANCS_READY_TIMEOUT_MS);
        } else {
            log("ANCS не поднялся (" + reason + "), переподключаюсь.");
            closeCurrentGatt();
            scheduleNextAttempt(false, -1);
        }
    }

    private BluetoothGattCallback createGattCallback(final int gen) {
        return new BluetoothGattCallback() {
            private boolean isCurrent(BluetoothGatt gatt) {
                return gen == gattGeneration && gatt == bluetoothGatt;
            }

            @Override
            public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
                handler.post(() -> {
                    if (!isCurrent(gatt)) {
                        safeCloseGatt(gatt);
                        return;
                    }
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        handler.removeCallbacks(connectTimeoutRunnable);
                        handler.removeCallbacks(directReconnectRunnable);
                        handler.removeCallbacks(passiveReconnectRunnable);
                        handler.removeCallbacks(aclNudgeRunnable);

                        isConnected = true;
                        isAncsReady = false;
                        lastConnectAttemptMs = SystemClock.elapsedRealtime();
                        setConnState(STATE_CONNECTING);
                        log("BLE подключён (status=" + status + "), запускаю поиск ANCS...");
                        updateNotification("Подключение к ANCS...");

                        handler.removeCallbacks(discoverRunnable);
                        handler.postDelayed(discoverRunnable, DISCOVER_DELAY_MS);
                        handler.removeCallbacks(ancsReadyTimeoutRunnable);
                        handler.postDelayed(ancsReadyTimeoutRunnable, ANCS_READY_TIMEOUT_MS);
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        boolean wasUp = isConnected || isAncsReady;
                        log("Соединение с iPhone разорвано (status=" + status + ", wasReady=" + isAncsReady + ").");
                        closeCurrentGatt();
                        setConnState(STATE_WAITING);
                        updateNotification("Отключено. Ожидание iPhone...");
                        scheduleNextAttempt(wasUp, status);
                    }
                });
            }

            @Override
            public void onServicesDiscovered(BluetoothGatt gatt, int status) {
                handler.post(() -> {
                    if (!isCurrent(gatt)) return;
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        handleAncsSetupFailure("onServicesDiscovered status=" + status);
                        return;
                    }
                    BluetoothGattService ancsService = gatt.getService(ANCS_SERVICE_UUID);
                    if (ancsService == null) {
                        handleAncsSetupFailure("ANCS сервис не найден");
                        return;
                    }
                    controlPointChar = ancsService.getCharacteristic(CONTROL_POINT_UUID);
                    if (!subscribeCharacteristic(gatt, ancsService, DATA_SOURCE_UUID)) {
                        handleAncsSetupFailure("ошибка подписки DATA_SOURCE");
                    }
                });
            }

            @Override
            public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
                handler.post(() -> {
                    if (!isCurrent(gatt)) return;
                    UUID charUuid = descriptor.getCharacteristic().getUuid();
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        if (status == BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION
                                || status == BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION
                                || status == 137) {
                            log("Ожидаю шифрование/ключ iPhone (status=" + status + ")...");
                        }
                        handleAncsSetupFailure("onDescriptorWrite " + charUuid + " status=" + status);
                        return;
                    }
                    if (DATA_SOURCE_UUID.equals(charUuid)) {
                        BluetoothGattService service = gatt.getService(ANCS_SERVICE_UUID);
                        if (service == null || !subscribeCharacteristic(gatt, service, NOTIF_SOURCE_UUID)) {
                            handleAncsSetupFailure("ошибка подписки NOTIF_SOURCE");
                        }
                    } else if (NOTIF_SOURCE_UUID.equals(charUuid)) {
                        handler.removeCallbacks(ancsReadyTimeoutRunnable);
                        isAncsReady = true;
                        directRetryCount = 0;
                        discoverRetryCount = 0;
                        setConnState(STATE_CONNECTED);
                        updateNotification("Подключено (Синхронизация активна)");
                        log("Каналы ANCS активны. Мониторинг вызовов запущен.");
                    }
                });
            }

            @Override
            @SuppressWarnings("deprecation")
            public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return;
                byte[] copy = characteristic.getValue() != null ? characteristic.getValue().clone() : null;
                UUID uuid = characteristic.getUuid();
                handler.post(() -> {
                    if (!isCurrent(gatt)) return;
                    handleCharacteristicChanged(uuid, copy);
                });
            }

            @Override
            public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, byte[] value) {
                byte[] copy = value != null ? value.clone() : null;
                UUID uuid = characteristic.getUuid();
                handler.post(() -> {
                    if (!isCurrent(gatt)) return;
                    handleCharacteristicChanged(uuid, copy);
                });
            }
        };
    }

    @SuppressWarnings("deprecation")
    private boolean subscribeCharacteristic(BluetoothGatt gatt, BluetoothGattService service, UUID charUuid) {
        BluetoothGattCharacteristic ch = service.getCharacteristic(charUuid);
        if (ch == null) return false;
        try {
            if (!gatt.setCharacteristicNotification(ch, true)) return false;
            BluetoothGattDescriptor desc = ch.getDescriptor(CCCD_UUID);
            if (desc == null) return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                int res = gatt.writeDescriptor(desc, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                return res == BluetoothGatt.GATT_SUCCESS;
            } else {
                desc.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                return gatt.writeDescriptor(desc);
            }
        } catch (SecurityException e) {
            log("Нет BLUETOOTH_CONNECT при подписке: " + e.getMessage());
            return false;
        }
    }

    private void handleCharacteristicChanged(UUID uuid, byte[] val) {
        if (val == null) return;
        if (NOTIF_SOURCE_UUID.equals(uuid) && val.length >= 8) {
            int eventId = val[0] & 0xFF;     // 0=Added, 1=Modified, 2=Removed
            int eventFlags = val[1] & 0xFF;  // bit 2 (0x04) = PreExisting
            int categoryId = val[2] & 0xFF;  // 1=IncomingCall, 12=Active/InCall

            ByteBuffer bb = ByteBuffer.wrap(val, 4, 4);
            bb.order(ByteOrder.LITTLE_ENDIAN);
            int uid = bb.getInt();

            // Игнорируем архивные уведомления при первом подключении
            if ((eventFlags & 0x04) != 0) {
                return;
            }

            if (categoryId == 1) {
                if (eventId == 0) {
                    activeCallUids.put(uid, categoryId);
                    setCallState(true, "Входящий вызов (звонок)");
                } else if (eventId == 2) {
                    activeCallUids.remove(uid);
                    handler.postDelayed(() -> {
                        if (activeCallUids.isEmpty()) {
                            setCallState(false, "Вызов сброшен");
                        }
                    }, 600);
                }
            } else if (categoryId == 12) {
                if (eventId == 0) {
                    activeCallUids.put(uid, categoryId);
                    setCallState(true, "Разговор активен");
                } else if (eventId == 2) {
                    activeCallUids.remove(uid);
                    if (activeCallUids.isEmpty()) {
                        setCallState(false, "Разговор завершен");
                    }
                }
            }
        }
    }

    public synchronized void setCallState(boolean active, String reason) {
        if (active) {
            if (isCallActive) return;
            isCallActive = true;

            checkPreCallPlaybackState();

            if (wasPlayingBeforeCall) {
                log(">>> [ПАУЗА ВИДЕО] " + reason + " (Медиа воспроизводилось) <<<");
                updateNotification("Звонок активен: Пауза видео");
                pauseAllMedia();
            } else {
                log(">>> [ЗВОНОК] " + reason + " (Видео уже было на паузе — оставляем на паузе) <<<");
                updateNotification("Звонок активен (видео на паузе)");
            }
        } else {
            if (!isCallActive) return;
            isCallActive = false;

            if (wasPlayingBeforeCall) {
                log(">>> [ВОЗОБНОВЛЕНИЕ ВИДЕО] " + reason + " (Возврат к воспроизведению) <<<");
                updateNotification(isAncsReady ? "Подключено (Синхронизация активна)" : "Ожидание iPhone...");
                resumeAllMedia();
            } else {
                log(">>> [ЗВОНОК ОКОНЧЕН] " + reason + " (Медиа НЕ возобновляется, т.к. стояло на паузе до звонка) <<<");
                updateNotification(isAncsReady ? "Подключено (Синхронизация активна)" : "Ожидание iPhone...");
            }

            wasPlayingBeforeCall = false;
            packagesToResume.clear();
        }
    }

    private void checkPreCallPlaybackState() {
        wasPlayingBeforeCall = false;
        packagesToResume.clear();

        try {
            List<MediaController> controllers = mediaSessionManager.getActiveSessions(listenerComponent);
            if (controllers != null) {
                for (MediaController mc : controllers) {
                    PlaybackState ps = mc.getPlaybackState();
                    if (ps != null) {
                        int state = ps.getState();
                        log("Сессия " + mc.getPackageName() + " перед звонком: state=" + state);
                        if (state == PlaybackState.STATE_PLAYING
                                || state == PlaybackState.STATE_BUFFERING
                                || state == PlaybackState.STATE_FAST_FORWARDING
                                || state == PlaybackState.STATE_REWINDING) {
                            wasPlayingBeforeCall = true;
                            packagesToResume.add(mc.getPackageName());
                        }
                    }
                }
            }
        } catch (Exception e) {
            log("Ошибка проверки MediaSession: " + e.getMessage());
        }

        if (!wasPlayingBeforeCall && audioManager != null && audioManager.isMusicActive()) {
            wasPlayingBeforeCall = true;
            log("AudioManager.isMusicActive() == true (обнаружено активное аудио)");
        }

        log("Состояние до звонка: " + (wasPlayingBeforeCall ? "ИГРАЕТ (будет возобновлено)" : "НА ПАУЗЕ (возобновляться НЕ будет)"));
    }

    private void pauseAllMedia() {
        try {
            List<MediaController> controllers = mediaSessionManager.getActiveSessions(listenerComponent);
            if (controllers != null) {
                for (MediaController mc : controllers) {
                    log("Пауза плеера: " + mc.getPackageName());
                    mc.getTransportControls().pause();
                }
            }
        } catch (Exception e) {
            log("Ошибка MediaSession: " + e.getMessage());
        }

        try {
            AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build();
            focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attrs)
                .build();
            audioManager.requestAudioFocus(focusRequest);
        } catch (Exception e) {
            log("Ошибка AudioFocus: " + e.getMessage());
        }

        long now = SystemClock.uptimeMillis();
        audioManager.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0));
        audioManager.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0));
    }

    private void resumeAllMedia() {
        try {
            List<MediaController> controllers = mediaSessionManager.getActiveSessions(listenerComponent);
            if (controllers != null) {
                for (MediaController mc : controllers) {
                    if (packagesToResume.isEmpty() || packagesToResume.contains(mc.getPackageName())) {
                        log("Возобновление плеера: " + mc.getPackageName());
                        mc.getTransportControls().play();
                    }
                }
            }
        } catch (Exception e) {
            log("Ошибка MediaSession: " + e.getMessage());
        }

        try {
            if (focusRequest != null) {
                audioManager.abandonAudioFocusRequest(focusRequest);
            }
        } catch (Exception e) {
            log("Ошибка abandonAudioFocus: " + e.getMessage());
        }

        long now = SystemClock.uptimeMillis();
        audioManager.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY, 0));
        audioManager.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY, 0));
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel chan = new NotificationChannel(
                CHANNEL_ID,
                "iPhone Sync Service",
                NotificationManager.IMPORTANCE_LOW
            );
            chan.setDescription("Фоновая служба синхронизации звонков с iPhone");
            chan.setShowBadge(false);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.createNotificationChannel(chan);
            }
        }
    }

    private Notification buildNotification(String text) {
        Intent notifyIntent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(
            this, 0, notifyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        Notification.Builder builder = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            ? new Notification.Builder(this, CHANNEL_ID)
            : new Notification.Builder(this);

        builder.setContentTitle("iPhone Sync")
               .setContentText(text)
               .setSmallIcon(android.R.drawable.ic_dialog_info)
               .setContentIntent(pi)
               .setOngoing(true)
               .setOnlyAlertOnce(true);

        return builder.build();
    }

    private void updateNotification(String text) {
        if (text.equals(lastNotificationText)) return;
        lastNotificationText = text;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIF_ID, buildNotification(text));
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (isReceiverRegistered) {
            try {
                unregisterReceiver(btReceiver);
            } catch (Exception ignored) {}
            isReceiverRegistered = false;
        }
        cancelAllTimers();
        closeCurrentGatt();
        instance = null;
        log("Служба синхронизации остановлена.");
    }
}
