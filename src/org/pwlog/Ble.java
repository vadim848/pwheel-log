package org.pwlog;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Build;
import android.os.SystemClock;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** BLE text console of the P.Wheel: ASCII command + CRLF to FFF1, reply as notifications on FFF2, ends with "OK". */
final class Ble {
    static final UUID FFF1 = UUID.fromString("0000fff1-0000-1000-8000-00805f9b34fb");
    static final UUID FFF2 = UUID.fromString("0000fff2-0000-1000-8000-00805f9b34fb");
    static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    /**
     * Read-only commands only. Each one was checked in the firmware decompile (project notes):
     * none of them writes settings or flash. Anything else is refused here, on purpose.
     */
    static final Set<String> ALLOWED = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "set show real", "set show battery", "set motor state", "set show info",
            "set show mileage", "set show record", "set motor info")));

    private final Context ctx;
    private final BluetoothAdapter adapter;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic tx, nf;
    private final StringBuilder rx = new StringBuilder();
    private long lastRx;
    private final Object L = new Object();
    private volatile int state; // 0 idle, 1 connecting, 2 ready, -1 lost
    private final Object op = new Object();
    private volatile boolean opDone;

    Ble(Context c) {
        ctx = c.getApplicationContext();
        BluetoothManager m = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = m == null ? null : m.getAdapter();
    }

    boolean adapterOn() { return adapter != null && adapter.isEnabled(); }
    boolean ready() { return state == 2; }

    /** Scan for a device whose name starts with prefix (or with the given address). Returns address or null. */
    String find(final String prefix, String knownAddr, long timeoutMs) {
        if (!adapterOn()) return null;
        BluetoothLeScanner s = adapter.getBluetoothLeScanner();
        if (s == null) return null;
        final String[] found = {null};
        final Object lock = new Object();
        ScanCallback cb = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult r) {
                ScanRecord rec = r.getScanRecord();
                String n = rec != null ? rec.getDeviceName() : null;
                if (n == null) { try { n = r.getDevice().getName(); } catch (SecurityException e) { n = null; } }
                if (n != null && n.startsWith(prefix)) {
                    synchronized (lock) { if (found[0] == null) { found[0] = r.getDevice().getAddress(); lock.notifyAll(); } }
                }
            }
        };
        // with the screen off Android delivers nothing to an unfiltered scan, so filter by address once it is known
        List<ScanFilter> filters = null;
        if (knownAddr != null) {
            filters = new ArrayList<>();
            filters.add(new ScanFilter.Builder().setDeviceAddress(knownAddr).build());
        }
        ScanSettings st = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
        try {
            s.startScan(filters, st, cb);
            synchronized (lock) {
                long end = SystemClock.elapsedRealtime() + timeoutMs;
                while (found[0] == null) {
                    long w = end - SystemClock.elapsedRealtime();
                    if (w <= 0) break;
                    lock.wait(w);
                }
            }
        } catch (InterruptedException ignored) {
        } finally {
            try { s.stopScan(cb); } catch (Exception ignored) { }
        }
        return found[0];
    }

    boolean connect(String addr, long timeoutMs) {
        close();
        if (!adapterOn()) return false;
        BluetoothDevice d = adapter.getRemoteDevice(addr);
        state = 1;
        gatt = d.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE);
        long end = SystemClock.elapsedRealtime() + timeoutMs;
        while (state == 1 && SystemClock.elapsedRealtime() < end) SystemClock.sleep(50);
        if (state != 2) { close(); return false; }
        return true;
    }

    void close() {
        state = 0;
        BluetoothGatt g = gatt;
        gatt = null; tx = null; nf = null;
        if (g != null) {
            try { g.disconnect(); } catch (Exception ignored) { }
            try { g.close(); } catch (Exception ignored) { }
        }
    }

    /** Send one whitelisted command and collect the reply until "OK" or 250 ms of silence (max 2 s). */
    String ask(String cmd) {
        if (!ALLOWED.contains(cmd)) throw new IllegalArgumentException("command not allowed: " + cmd);
        BluetoothGatt g = gatt;
        BluetoothGattCharacteristic c = tx;
        if (g == null || c == null || state != 2) return "";
        synchronized (L) { rx.setLength(0); }
        byte[] b = (cmd + "\r\n").getBytes(StandardCharsets.US_ASCII);
        opDone = false;
        boolean ok;
        if (Build.VERSION.SDK_INT >= 33) {
            ok = g.writeCharacteristic(c, b, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == BluetoothStatusCodes.SUCCESS;
        } else {
            c.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
            c.setValue(b);
            ok = g.writeCharacteristic(c);
        }
        if (!ok) return "";
        waitOp(1000);
        long t0 = SystemClock.elapsedRealtime();
        String r = "";
        while (SystemClock.elapsedRealtime() - t0 < 2000 && state == 2) {
            SystemClock.sleep(20);
            synchronized (L) {
                r = rx.toString();
                if (r.length() > 0 && (r.contains("OK") || SystemClock.elapsedRealtime() - lastRx > 250)) break;
            }
        }
        return r;
    }

    private void waitOp(long ms) {
        synchronized (op) {
            long end = SystemClock.elapsedRealtime() + ms;
            while (!opDone) {
                long w = end - SystemClock.elapsedRealtime();
                if (w <= 0) break;
                try { op.wait(w); } catch (InterruptedException e) { return; }
            }
        }
    }

    private void signalOp() { synchronized (op) { opDone = true; op.notifyAll(); } }

    private void onData(byte[] v) {
        if (v == null) return;
        synchronized (L) { rx.append(new String(v, StandardCharsets.US_ASCII)); lastRx = SystemClock.elapsedRealtime(); }
    }

    private final BluetoothGattCallback cb = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                if (!g.discoverServices()) state = -1;
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                state = -1;
            }
        }

        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) { state = -1; return; }
            for (BluetoothGattService s : g.getServices()) {
                BluetoothGattCharacteristic a = s.getCharacteristic(FFF1), b = s.getCharacteristic(FFF2);
                if (a != null) tx = a;
                if (b != null) nf = b;
            }
            if (tx == null || nf == null) { state = -1; return; }
            g.setCharacteristicNotification(nf, true);
            BluetoothGattDescriptor d = nf.getDescriptor(CCCD);
            if (d == null) { g.requestMtu(185); return; }
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            } else {
                d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                g.writeDescriptor(d);
            }
        }

        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            if (!g.requestMtu(185)) state = 2;
        }

        @Override public void onMtuChanged(BluetoothGatt g, int mtu, int status) { state = 2; }

        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) { signalOp(); }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            if (FFF2.equals(c.getUuid())) onData(value);
        }

        @SuppressWarnings("deprecation")
        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            // Android 12 and older call only this variant
            if (Build.VERSION.SDK_INT < 33 && FFF2.equals(c.getUuid())) onData(c.getValue());
        }
    };
}
