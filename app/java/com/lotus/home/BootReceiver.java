package com.lotus.home;

import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "LotusBleBoot";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String act = intent.getAction();
        boolean shouldStart = Intent.ACTION_BOOT_COMPLETED.equals(act);
        if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(act)) {
            int st = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF);
            shouldStart = (st == BluetoothAdapter.STATE_ON);
        }
        if (shouldStart) {
            try {
                Log.i(TAG, "Starting BleConfigService on " + act);
                context.startForegroundService(new Intent(context, BleConfigService.class));
            } catch (Throwable t) {
                Log.e(TAG, "startForegroundService err", t);
            }
        }
    }
}
