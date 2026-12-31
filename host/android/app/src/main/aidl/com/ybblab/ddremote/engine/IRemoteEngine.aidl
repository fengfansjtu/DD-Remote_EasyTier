package com.ybblab.ddremote.engine;

import android.os.Bundle;
import android.os.IBinder;
import com.ybblab.ddremote.engine.IRemoteEngineListener;
import com.ybblab.ddremote.engine.IRemoteTextInput;
import com.ybblab.ddremote.engine.IRemoteAppLauncher;

interface IRemoteEngine {
    int getProtocolVersion();
    int getUid();
    void attach(IBinder owner, IRemoteEngineListener listener, IRemoteTextInput textInput, IRemoteAppLauncher launcher);
    Bundle execute(String command);
    boolean setAssistSurface(String slot, in Bundle args);
}
