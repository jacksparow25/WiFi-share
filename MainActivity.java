package com.app.shipshare;

import android.os.Bundle;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(WifiSharePlugin.class);
        super.onCreate(savedInstanceState);
    }
}
