package dev.t3talk.probe;

import android.content.Intent;
import android.content.ContextParams;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.RemoteException;
import android.speech.RecognitionService;
import android.speech.SpeechRecognizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

/** Script two turns through the real Android speech service binding. No mic recording. */
public final class Recognition extends RecognitionService {
    private static final AtomicInteger count = new AtomicInteger();
    private final Handler h = new Handler(Looper.getMainLooper());

    @Override protected void onStartListening(Intent intent, Callback callback) {
        // The probe provides scripted text. Use the same caller identity a device
        // recognizer would use to attribute an AudioRecord, without opening a microphone.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            createContext(new ContextParams.Builder()
                .setNextAttributionSource(callback.getCallingAttributionSource()).build());
        }
        int n = count.get();
        Setup.event("listening");
        try { callback.readyForSpeech(new Bundle()); }
        catch (RemoteException disconnected) { return; }
        h.postDelayed(() -> {
            try {
                if (n > 1) { callback.error(SpeechRecognizer.ERROR_SPEECH_TIMEOUT); return; }
                callback.beginningOfSpeech();
                callback.rmsChanged(5f);
                callback.endOfSpeech();
                Bundle answer = new Bundle();
                answer.putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, new ArrayList<>(
                    Collections.singletonList(n == 0 ? "Wie viele Threads laufen gerade in T3?" : "Tschüss")));
                count.compareAndSet(n, n + 1);
                callback.results(answer);
            } catch (RemoteException ignored) { }
        }, n == 0 ? 500 : 2500);
    }
    @Override protected void onStopListening(Callback c) { h.removeCallbacksAndMessages(null); }
    @Override protected void onCancel(Callback c) { h.removeCallbacksAndMessages(null); }
}
