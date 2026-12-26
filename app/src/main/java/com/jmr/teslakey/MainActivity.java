/*
 * Copyright 2026 JMR
 *
 * This file is part of TeslaKey and is licensed under GPL-3.0-only.
 */
package com.jmr.teslakey;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.nfc.NfcAdapter;
import android.nfc.cardemulation.CardEmulation;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.Switch;
import android.widget.TextView;

import com.jmr.teslakey.nfc.AndroidKeystoreCredential;
import com.jmr.teslakey.nfc.TeslaKeyService;

import java.security.GeneralSecurityException;
import java.util.LinkedHashMap;
import java.util.Map;

public final class MainActivity extends Activity {
    private static final int REQUEST_BLE_SCAN = 41;

    private NfcAdapter nfcAdapter;
    private ComponentName serviceComponent;
    private boolean ready;
    private BluetoothLeScanner bleScanner;
    private ScanCallback bleScanCallback;
    private Button bleScanButton;
    private TextView bleResults;
    private final Map<String, String> discoveredDevices = new LinkedHashMap<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        TextView status = findViewById(R.id.status);
        TextView keySecurity = findViewById(R.id.key_security);
        Switch requireUnlock = findViewById(R.id.require_unlock);
        bleScanButton = findViewById(R.id.ble_scan);
        bleResults = findViewById(R.id.ble_results);

        SharedPreferences preferences = getSharedPreferences(
                TeslaKeyService.PREFERENCES, Context.MODE_PRIVATE);
        requireUnlock.setChecked(preferences.getBoolean(TeslaKeyService.REQUIRE_UNLOCK, true));
        requireUnlock.setOnCheckedChangeListener((button, checked) ->
                preferences.edit().putBoolean(TeslaKeyService.REQUIRE_UNLOCK, checked).apply());

        bleScanButton.setOnClickListener(view -> {
            if (bleScanCallback != null) {
                stopBleScan();
            } else {
                beginBleScan();
            }
        });

        PackageManager packageManager = getPackageManager();
        boolean hceSupported = packageManager.hasSystemFeature(
                PackageManager.FEATURE_NFC_HOST_CARD_EMULATION);
        nfcAdapter = NfcAdapter.getDefaultAdapter(this);
        if (!hceSupported || nfcAdapter == null) {
            status.setText(R.string.status_unsupported);
            requireUnlock.setEnabled(false);
        } else {
            if (isSecureNfcEnabled(nfcAdapter)) {
                requireUnlock.setChecked(true);
                requireUnlock.setEnabled(false);
                requireUnlock.setText(R.string.secure_nfc_forces_unlock);
            }
            try {
                AndroidKeystoreCredential credential = new AndroidKeystoreCredential(this);
                credential.ensureKeyExists();
                keySecurity.setText(getString(
                        R.string.key_security_format, credential.securityLevelDescription()));
                if (!credential.isHardwareBacked()) {
                    status.setText(R.string.status_key_not_hardware);
                    requireUnlock.setEnabled(false);
                } else {
                    status.setText(R.string.status_ready);
                    serviceComponent = new ComponentName(this, TeslaKeyService.class);
                    ready = true;
                }
            } catch (GeneralSecurityException | RuntimeException failure) {
                status.setText(R.string.status_key_error);
                requireUnlock.setEnabled(false);
            }
        }

        BluetoothManager bluetoothManager = getSystemService(BluetoothManager.class);
        BluetoothAdapter bluetoothAdapter =
                bluetoothManager == null ? null : bluetoothManager.getAdapter();
        bleScanner = bluetoothAdapter == null ? null : bluetoothAdapter.getBluetoothLeScanner();
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
                || bleScanner == null) {
            bleScanButton.setEnabled(false);
            bleResults.setText(R.string.ble_unavailable);
        }
    }

    private void beginBleScan() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{Manifest.permission.BLUETOOTH_SCAN}, REQUEST_BLE_SCAN);
            return;
        }
        if (bleScanner == null) {
            bleResults.setText(R.string.ble_unavailable);
            return;
        }

        discoveredDevices.clear();
        bleResults.setText(R.string.ble_scanning);
        bleScanButton.setText(R.string.ble_scan_stop);
        bleScanCallback = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                String name = result.getScanRecord() == null
                        ? null : result.getScanRecord().getDeviceName();
                if (name == null || name.trim().isEmpty()) {
                    name = "Unnamed BLE device";
                }
                // Use the address only as an in-memory deduplication key; never display or save it.
                discoveredDevices.put(result.getDevice().getAddress(),
                        name + "  ·  " + result.getRssi() + " dBm");
                runOnUiThread(MainActivity.this::renderBleResults);
            }

            @Override
            public void onBatchScanResults(java.util.List<ScanResult> results) {
                for (ScanResult result : results) {
                    onScanResult(0, result);
                }
            }

            @Override
            public void onScanFailed(int errorCode) {
                runOnUiThread(() -> {
                    bleResults.setText("BLE scan failed (error " + errorCode + ").");
                    stopBleScan();
                });
            }
        };
        try {
            bleScanner.startScan(bleScanCallback);
        } catch (SecurityException | IllegalStateException failure) {
            bleScanCallback = null;
            bleScanButton.setText(R.string.ble_scan_start);
            bleResults.setText("Unable to start BLE scan: " + failure.getClass().getSimpleName());
        }
    }

    private void renderBleResults() {
        if (discoveredDevices.isEmpty()) {
            bleResults.setText(R.string.ble_no_results);
            return;
        }
        StringBuilder text = new StringBuilder();
        for (String device : discoveredDevices.values()) {
            if (text.length() > 0) text.append('\n');
            text.append(device);
        }
        bleResults.setText(text.toString());
    }

    private void stopBleScan() {
        if (bleScanCallback != null && bleScanner != null) {
            try {
                bleScanner.stopScan(bleScanCallback);
            } catch (SecurityException | IllegalStateException ignored) {
                // Scanner may already have stopped because Bluetooth was disabled.
            }
        }
        bleScanCallback = null;
        if (bleScanButton != null) bleScanButton.setText(R.string.ble_scan_start);
    }

    @Override
    public void onRequestPermissionsResult(
            int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_BLE_SCAN) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                beginBleScan();
            } else {
                bleResults.setText(R.string.ble_permission);
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!ready || nfcAdapter == null || serviceComponent == null) return;
        try {
            CardEmulation.getInstance(nfcAdapter).setPreferredService(this, serviceComponent);
        } catch (RuntimeException ignored) {
            // AID routing still works without foreground preference support.
        }
    }

    @Override
    protected void onPause() {
        stopBleScan();
        if (ready && nfcAdapter != null) {
            try {
                CardEmulation.getInstance(nfcAdapter).unsetPreferredService(this);
            } catch (RuntimeException ignored) {
                // Nothing to clean up when foreground preference is unsupported.
            }
        }
        super.onPause();
    }

    private static boolean isSecureNfcEnabled(NfcAdapter adapter) {
        try {
            return adapter.isSecureNfcEnabled();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }
}
