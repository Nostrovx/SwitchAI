package com.wstxda.switchai.service;
import com.wstxda.switchai.service.IVoiceHfpCallback;
interface IVoiceHfpMonitor {
    oneway void start(IVoiceHfpCallback callback) = 1;
    void destroy() = 16777114;
}
