package com.wstxda.switchai.service;
oneway interface IVoiceHfpCallback {
    void onReady(boolean ok);
    void onHangUp(long eventTimeMs);
    void onStopped();
    void onSpeakerVolume(long eventTimeMs);
}
