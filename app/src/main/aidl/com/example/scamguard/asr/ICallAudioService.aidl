package com.example.scamguard.asr;

import android.os.ParcelFileDescriptor;

interface ICallAudioService {
    ParcelFileDescriptor startCapture(int sampleRate);
    String getLastError();
    void stopCapture();
    void destroy();
}
