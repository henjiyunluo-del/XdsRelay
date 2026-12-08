package com.nz.xdsrelay;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;

/**
 * BLE 外设（纯净标准功率计兼容版，适配 iGPSPORT BSC100 Max 等标准 BLE 码表）：
 *   1. 按安卓规范通过 onServiceAdded 逐个异步注册 GATT 服务，避免服务表丢失；
 *   2. 停止 200ms 高频重启广播与私有厂商数据，保持 0x1818 纯净稳定广播；
 *   3. 剥离 0x1819 定位导航服务，仅暴露标准 0x1818 骑行功率 + 0x180F 电池 + 0x180A 设备信息。
 */
public class CpsServer {

    private static final String TAG = "XDS-P";

    public interface Listener {
        void onAdvertising(boolean running, String detail);
        void onClients(List<String> clients);
        void onSubscribed(UUID characteristic);
    }

    public interface ActiveCheck {
        boolean isActive();
    }

    /** 保留常量以兼容工程内其他文件引用 */
    public static final int XDS_COMPANY_ID = 0x0A0C;

    private final Context ctx;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Listener listener;
    private ActiveCheck activeCheck;

    private BluetoothAdapter adapter;
    private BluetoothGattServer server;
    private BluetoothLeAdvertiser advertiser;

    private BluetoothGattCharacteristic cpsMeasurement;
    private BluetoothGattCharacteristic cpsFeature;
    private BluetoothGattCharacteristic sensorLocation;
    private BluetoothGattCharacteristic batteryLevel;

    private final Queue<BluetoothGattService> pendingServices = new ArrayDeque<>();
    private final Map<String, BluetoothDevice> clients = new LinkedHashMap<>();
    private final Map<String, Set<UUID>> subscriptions = new LinkedHashMap<>();
    private final Map<String, Set<UUID>> forced = new LinkedHashMap<>();

    private int publishTick;
    private int notifyErrLogged;

    private boolean advertising;
    private volatile boolean advertisingLive;
    private int lastMtu = 23;

    private byte[] lastCps = new byte[0];
    private int lastBattery = 100;

    private long lnSent, cpsSent;

    public CpsServer(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        BluetoothManager bm = (BluetoothManager) this.ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = bm != null ? bm.getAdapter() : BluetoothAdapter.getDefaultAdapter();
        if (adapter != null) advertiser = adapter.getBluetoothLeAdvertiser();
    }

    public void setListener(Listener l) { this.listener = l; }
    public void setActiveCheck(ActiveCheck c) { this.activeCheck = c; }
    public boolean isAdvertising() { return advertising; }

    public String advHealth() {
        if (!advertising) return "关";
        return advertisingLive ? "纯净功率计在播 (0x1818)" : "正在启动";
    }

    public int clientCount() { return clients.size(); }
    public int getLastMtu() { return lastMtu; }

    public List<String> clientNames() {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, BluetoothDevice> e : clients.entrySet()) {
            out.add(name(e.getValue()) + "  " + e.getKey());
        }
        return out;
    }

    public long cpsSentCount() { return cpsSent; }
    public long lnSentCount() { return lnSent; }

    // ================================================================
    //  启动与停止（规范异步注册服务 -> 再启动纯净广播）
    // ================================================================

    @SuppressLint("MissingPermission")
    public boolean start() {
        if (adapter == null) {
            log("没有蓝牙适配器");
            return false;
        }
        if (!adapter.isEnabled()) {
            log("蓝牙未开启");
            return false;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE)
                != PackageManager.PERMISSION_GRANTED) {
            log("缺少 BLUETOOTH_ADVERTISE 权限");
            return false;
        }
        if (advertiser == null) {
            advertiser = adapter.getBluetoothLeAdvertiser();
        }
        if (advertiser == null) {
            log("本机不支持 BLE 外设广播");
            return false;
        }
        if (advertising) {
            log("广播已经在运行，忽略重复启动");
            return true;
        }

        clients.clear();
        subscriptions.clear();
        forced.clear();
        pendingServices.clear();
        notifyErrLogged = 0;

        if (server == null) {
            BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            server = bm != null ? bm.openGattServer(ctx, serverCallback) : null;
            if (server == null) {
                log("openGattServer 失败");
                return false;
            }
        }

        advertising = true;
        advertisingLive = false;

        if (server.getService(BleUuids.CPS_SERVICE) != null) {
            startCleanAdvertising();
        } else {
            enqueueServices();
            addNextService();
        }
        return true;
    }

    private void enqueueServices() {
        pendingServices.clear();

        // 1. 标准骑行功率服务 0x1818
        BluetoothGattService cps = new BluetoothGattService(
                BleUuids.CPS_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY);

        // 标准蓝牙功率测量 0x2A63 严格为 NOTIFY
        cpsMeasurement = new BluetoothGattCharacteristic(
                BleUuids.CPS_MEASUREMENT,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                0);
        BluetoothGattDescriptor cpsCccd = new BluetoothGattDescriptor(
                BleUuids.CCCD,
                BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE);
        cpsCccd.setValue(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE);
        cpsMeasurement.addDescriptor(cpsCccd);
        cpsMeasurement.setValue(new byte[]{0x00, 0x00, 0x00, 0x00});
        cps.addCharacteristic(cpsMeasurement);

        cpsFeature = new BluetoothGattCharacteristic(
                BleUuids.CPS_FEATURE,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ);
        cpsFeature.setValue(BleCodec.cpsFeature());
        cps.addCharacteristic(cpsFeature);

        sensorLocation = new BluetoothGattCharacteristic(
                BleUuids.CPS_SENSOR_LOCATION,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ);
        sensorLocation.setValue(BleCodec.sensorLocation());
        cps.addCharacteristic(sensorLocation);

        // 2. 标准电池服务 0x180F
        BluetoothGattService bas = new BluetoothGattService(
                BleUuids.BATTERY_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY);
        batteryLevel = new BluetoothGattCharacteristic(
                BleUuids.BATTERY_LEVEL,
                BluetoothGattCharacteristic.PROPERTY_READ | BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ);
        BluetoothGattDescriptor batCccd = new BluetoothGattDescriptor(
                BleUuids.CCCD,
                BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE);
        batCccd.setValue(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE);
        batteryLevel.addDescriptor(batCccd);
        batteryLevel.setValue(new byte[]{(byte) lastBattery});
        bas.addCharacteristic(batteryLevel);

        // 3. 标准设备信息服务 0x180A
        BluetoothGattService dis = new BluetoothGattService(
                BleUuids.DIS_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY);
        dis.addCharacteristic(readOnly(BleUuids.DIS_MANUFACTURER, "XDS-Relay"));
        dis.addCharacteristic(readOnly(BleUuids.DIS_MODEL, "AD350 Power"));
        dis.addCharacteristic(readOnly(BleUuids.DIS_FIRMWARE, "1.0"));

        pendingServices.add(cps);
        pendingServices.add(bas);
        pendingServices.add(dis);
    }

    @SuppressLint("MissingPermission")
    private void addNextService() {
        if (server == null) return;
        BluetoothGattService next = pendingServices.poll();
        if (next == null) {
            log("GATT 服务表注册完成，启动纯净 0x1818 广播");
            startCleanAdvertising();
            return;
        }
        boolean ok = server.addService(next);
        if (!ok) {
            log("⚠ addService 失败: " + shortUuid(next.getUuid()));
            handler.post(this::addNextService);
        }
    }

    @SuppressLint("MissingPermission")
    private void startCleanAdvertising() {
        if (!advertising || advertiser == null) return;

        AdvertiseSettings settings = new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(true)
                .setTimeout(0)
                .build();

        // 纯净广播包：只广播 0x1818 标准骑行功率服务，不塞私有厂商数据
        AdvertiseData advData = new AdvertiseData.Builder()
                .addServiceUuid(new ParcelUuid(BleUuids.CPS_SERVICE))
                .setIncludeDeviceName(false)
                .setIncludeTxPowerLevel(false)
                .build();

        // 扫描响应：仅附带设备名称，不混入 0x1819
        AdvertiseData scanResponse = new AdvertiseData.Builder()
                .setIncludeDeviceName(true)
                .build();

        try {
            advertiser.startAdvertising(settings, advData, scanResponse, advertiseCallback);
        } catch (SecurityException e) {
            advertising = false;
            log("开始广播被拒绝: " + e.getMessage());
        } catch (Exception e) {
            advertising = false;
            log("开始广播异常: " + e);
        }
    }

    private static BluetoothGattCharacteristic readOnly(UUID uuid, String value) {
        BluetoothGattCharacteristic c = new BluetoothGattCharacteristic(
                uuid,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ);
        c.setValue(BleCodec.utf8(value, 24));
        return c;
    }

    @SuppressLint("MissingPermission")
    public void stop() {
        handler.removeCallbacksAndMessages(null);
        pendingServices.clear();
        try {
            if (advertiser != null) advertiser.stopAdvertising(advertiseCallback);
        } catch (Exception ignore) {}
        advertising = false;
        advertisingLive = false;
        try {
            if (server != null) {
                server.clearServices();
                server.close();
            }
        } catch (Exception ignore) {}
        server = null;
        clients.clear();
        subscriptions.clear();
        forced.clear();
        notifyAdvertising(false, "已停止");
        notifyClients();
        log("转发已停止");
    }

    // 保留接口兼容性，不再高频重启广播，避免打断码表连接
    public void publishTelemetry(byte[] payload) {
        // 纯净码表模式下禁用广播包高频刷新
    }

    public static byte[] buildTelemetry(boolean hasPower, int powerW, int cadence, int batteryPct,
                                        boolean hasGps, double lat, double lon, double altMsl,
                                        float speedMps, float heading, int fixQuality, int satsUsed,
                                        double balanceLeftPct,
                                        boolean recRecording, boolean recPaused) {
        return new byte[20];
    }

    private final AdvertiseCallback advertiseCallback = new AdvertiseCallback() {
        @Override
        public void onStartSuccess(AdvertiseSettings settingsInEffect) {
            advertising = true;
            advertisingLive = true;
            String mode = settingsInEffect != null
                    ? ("mode=" + settingsInEffect.getMode() + " tx=" + settingsInEffect.getTxPowerLevel())
                    : "";
            notifyAdvertising(true, mode);
            log("纯净功率计广播已启动 (0x1818) " + mode);
        }

        @Override
        public void onStartFailure(int errorCode) {
            advertising = false;
            advertisingLive = false;
            notifyAdvertising(false, "失败 " + advertiseError(errorCode));
            log("广播启动失败: " + advertiseError(errorCode) + " (" + errorCode + ")");
        }
    };

    private static String advertiseError(int code) {
        switch (code) {
            case AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED: return "已经启动过";
            case AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE: return "广播数据过长";
            case AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED: return "本机不支持该特性";
            case AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR: return "内部错误";
            case AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS: return "广播实例已用满";
            default: return "未知错误";
        }
    }

    // ================================================================
    //  数据下发
    // ================================================================

    public void publishPower(byte[] payload) {
        lastCps = payload;
        if (cpsMeasurement != null) cpsMeasurement.setValue(payload);
        notifyAll(cpsMeasurement, payload);
        cpsSent++;
        if (++publishTick % 20 == 0) {
            log("已推送 功率 " + cpsSent + " 包 · 客户端 "
                    + clients.size() + " 个 · 订阅中 " + subscriptions.size()
                    + " / 兼容模式 " + forced.size());
        }
    }

    public void publishLocation(byte[] payload) {
        // 纯净功率计模式下已关闭 0x1819，保留方法避免编译报错
        lnSent++;
    }

    public void publishBattery(int percent) {
        lastBattery = Math.max(0, Math.min(100, percent));
        byte[] v = new byte[]{(byte) lastBattery};
        if (batteryLevel != null) batteryLevel.setValue(v);
        notifyAll(batteryLevel, v);
    }

    @SuppressLint("MissingPermission")
    private void notifyAll(BluetoothGattCharacteristic ch, byte[] value) {
        if (server == null || ch == null || clients.isEmpty()) return;
        for (Map.Entry<String, BluetoothDevice> e : clients.entrySet()) {
            String addr = e.getKey();
            Set<UUID> subs = subscriptions.get(addr);
            Set<UUID> forcedSubs = forced.get(addr);
            boolean ok = (subs != null && subs.contains(ch.getUuid()))
                    || (forcedSubs != null && forcedSubs.contains(ch.getUuid()));
            if (!ok) continue;
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    int rc = server.notifyCharacteristicChanged(e.getValue(), ch, false, value);
                    if (rc != 0 && notifyErrLogged < 6) {
                        notifyErrLogged++;
                        log("⚠ 通知发送被拒，返回状态 " + rc + "（特征 " + shortUuid(ch.getUuid()) + "）");
                    }
                } else {
                    ch.setValue(value);
                    server.notifyCharacteristicChanged(e.getValue(), ch, false);
                }
            } catch (Exception ignore) {}
        }
    }

    @SuppressLint("MissingPermission")
    private void armIfNotSubscribed(String addr) {
        if (server == null || !clients.containsKey(addr)) return;
        Set<UUID> subs = subscriptions.get(addr);
        if (subs != null && !subs.isEmpty()) return;
        if (forced.containsKey(addr)) return;

        Set<UUID> f = new LinkedHashSet<>();
        f.add(BleUuids.CPS_MEASUREMENT);
        f.add(BleUuids.BATTERY_LEVEL);
        forced.put(addr, f);
        armCccd(cpsMeasurement);
        armCccd(batteryLevel);
        log("客户端 " + addr + " 3 秒内未完成订阅，进入兼容推送模式");
        notifyClients();
    }

    private void armCccd(BluetoothGattCharacteristic ch) {
        if (ch == null) return;
        BluetoothGattDescriptor d = ch.getDescriptor(BleUuids.CCCD);
        if (d != null) d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
    }

    @SuppressLint("MissingPermission")
    private void sendCurrentTo(BluetoothDevice device, String address, UUID charUuid) {
        if (server == null) return;
        BluetoothGattCharacteristic target = null;
        byte[] value = null;
        if (cpsMeasurement != null && cpsMeasurement.getUuid().equals(charUuid)) {
            target = cpsMeasurement;
            value = lastCps.length > 0 ? lastCps : new byte[]{0x00, 0x00, 0x00, 0x00};
        } else if (batteryLevel != null && batteryLevel.getUuid().equals(charUuid)) {
            target = batteryLevel;
            value = new byte[]{(byte) lastBattery};
        }
        if (target == null || value == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                server.notifyCharacteristicChanged(device, target, false, value);
            } else {
                target.setValue(value);
                server.notifyCharacteristicChanged(device, target, false);
            }
        } catch (Exception ignore) {}
    }

    // ================================================================
    //  GATT Server 回调
    // ================================================================

    private final BluetoothGattServerCallback serverCallback = new BluetoothGattServerCallback() {

        @Override
        public void onServiceAdded(int status, BluetoothGattService service) {
            log("服务已注册 " + shortUuid(service.getUuid()) + " status=" + status);
            handler.post(CpsServer.this::addNextService);
        }

        @SuppressLint("MissingPermission")
        @Override
        public void onConnectionStateChange(BluetoothDevice device, int status, int newState) {
            String addr = device != null ? device.getAddress() : "?";
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                if (!advertisingLive) {
                    log("收到残留连接（本机尚未广播）" + addr + "，主动断开");
                    try {
                        server.cancelConnection(device);
                    } catch (Exception ignore) {}
                    return;
                }
                clients.put(addr, device);
                subscriptions.put(addr, new LinkedHashSet<>());
                forced.remove(addr);
                log("客户端接入 " + name(device) + "  " + addr);
                handler.postDelayed(() -> armIfNotSubscribed(addr), 3000L);
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                clients.remove(addr);
                subscriptions.remove(addr);
                forced.remove(addr);
                log("客户端断开 " + name(device) + "  " + addr);
            }
            notifyClients();
        }

        @Override
        public void onMtuChanged(BluetoothDevice device, int mtu) {
            lastMtu = mtu;
            log(name(device) + " 协商 MTU=" + mtu);
        }

        @SuppressLint("MissingPermission")
        @Override
        public void onCharacteristicReadRequest(BluetoothDevice device, int requestId, int offset,
                                                BluetoothGattCharacteristic characteristic) {
            log("收到读取特征 " + shortUuid(characteristic.getUuid()) + " 来自 " + name(device));
            byte[] value = characteristic.getValue();
            if (value == null) value = new byte[0];
            byte[] slice;
            if (offset >= value.length) {
                slice = new byte[0];
            } else {
                slice = new byte[value.length - offset];
                System.arraycopy(value, offset, slice, 0, slice.length);
            }
            if (server != null) {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice);
            }
        }

        @SuppressLint("MissingPermission")
        @Override
        public void onCharacteristicWriteRequest(BluetoothDevice device, int requestId,
                                                 BluetoothGattCharacteristic characteristic,
                                                 boolean preparedWrite, boolean responseNeeded,
                                                 int offset, byte[] value) {
            log("收到写入 " + shortUuid(characteristic.getUuid()) + " 来自 " + name(device));
            if (responseNeeded && server != null) {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null);
            }
        }

        @SuppressLint("MissingPermission")
        @Override
        public void onDescriptorReadRequest(BluetoothDevice device, int requestId, int offset,
                                            BluetoothGattDescriptor descriptor) {
            byte[] value = descriptor.getValue();
            if (value == null) value = new byte[]{0, 0};
            if (server != null) {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
            }
        }

        @SuppressLint("MissingPermission")
        @Override
        public void onDescriptorWriteRequest(BluetoothDevice device, int requestId,
                                             BluetoothGattDescriptor descriptor,
                                             boolean preparedWrite, boolean responseNeeded,
                                             int offset, byte[] value) {
            UUID chUuid = descriptor.getCharacteristic().getUuid();
            String addr = device.getAddress();
            boolean enable = value != null && value.length > 0 && (value[0] & 0x01) != 0;
            Set<UUID> subs = subscriptions.get(addr);
            if (subs == null) {
                subs = new LinkedHashSet<>();
                subscriptions.put(addr, subs);
            }

            if (enable) {
                subs.add(chUuid);
                forced.remove(addr);
                log("✓ " + name(device) + " 成功订阅 " + shortUuid(chUuid));
            } else {
                subs.remove(chUuid);
                log(name(device) + " 取消订阅 " + shortUuid(chUuid));
            }
            descriptor.setValue(value);

            if (responseNeeded && server != null) {
                server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, null);
            }

            if (enable) {
                final BluetoothDevice dev = device;
                final UUID uuid = chUuid;
                handler.postDelayed(() -> {
                    sendCurrentTo(dev, addr, uuid);
                    if (listener != null) listener.onSubscribed(uuid);
                }, 250L);
            }
        }
    };

    private void notifyAdvertising(boolean running, String detail) {
        if (listener != null) listener.onAdvertising(running, detail);
    }

    private void notifyClients() {
        if (listener != null) listener.onClients(clientNames());
    }

    private void log(String msg) {
        Logs.add(TAG, msg);
    }

    @SuppressLint("MissingPermission")
    private static String name(BluetoothDevice d) {
        if (d == null) return "(未知)";
        try {
            String n = d.getName();
            return n == null || n.isEmpty() ? "(无名)" : n;
        } catch (Exception e) {
            return "(无名)";
        }
    }

    private static String shortUuid(UUID u) {
        String s = u.toString();
        if (s.startsWith("0000") && s.endsWith("-0000-1000-8000-00805f9b34fb")) {
            return "0x" + s.substring(4, 8).toUpperCase(java.util.Locale.ROOT);
        }
        return s;
    }
}
