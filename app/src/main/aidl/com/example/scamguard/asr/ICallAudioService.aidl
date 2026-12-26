package com.example.scamguard.asr;

import android.os.ParcelFileDescriptor;

interface ICallAudioService {
    ParcelFileDescriptor startCapture(int sampleRate);
    void stopCapture();
    void destroy();
}
