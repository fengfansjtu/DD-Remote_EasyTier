package com.ybblab.ddremote.engine;

oneway interface IRemoteEngineListener {
    void onFrame(long frameAtMs, in byte[] jpeg, boolean assist);
    void onH264(int streamId, long ptsUs, int flags, in byte[] data, boolean assist);
    void onAudio(int streamId, long ptsUs, int flags, in byte[] data);
    void onState(String json);
}
