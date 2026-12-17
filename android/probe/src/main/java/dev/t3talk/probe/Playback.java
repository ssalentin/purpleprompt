package dev.t3talk.probe;

import android.media.AudioFormat;
import android.speech.tts.SynthesisCallback;
import android.speech.tts.SynthesisRequest;
import android.speech.tts.TextToSpeech;
import android.speech.tts.TextToSpeechService;
import java.util.Locale;

/** Real TTS binder and playout lifecycle, with synthetic PCM on a disposable emulator. */
public final class Playback extends TextToSpeechService {
    @Override protected String[] onGetLanguage() { return new String[]{"deu", "DEU", ""}; }
    @Override protected int onIsLanguageAvailable(String lang, String country, String variant) {
        return "deu".equals(lang) || "eng".equals(lang)
            ? TextToSpeech.LANG_COUNTRY_AVAILABLE : TextToSpeech.LANG_NOT_SUPPORTED;
    }
    @Override protected int onLoadLanguage(String lang, String c, String v) { return onIsLanguageAvailable(lang, c, v); }
    @Override protected void onStop() { }
    @Override protected void onSynthesizeText(SynthesisRequest req, SynthesisCallback cb) {
        String text = req.getCharSequenceText().toString().toLowerCase(Locale.ROOT);
        if (text.contains("tschüss")) Setup.event("farewell");
        else if (text.contains("thread") || text.contains("aktiv") || text.contains("auftrag") ||
                 text.contains("läuft") || text.contains("laufen")) Setup.event("spoken");
        else if (text.contains("hallo")) Setup.event("greeting");
        if (cb.start(16000, AudioFormat.ENCODING_PCM_16BIT, 1) == TextToSpeech.SUCCESS) {
            byte[] pcm = new byte[Math.min(1600, cb.getMaxBufferSize())];
            for (int i = 0; i + 1 < pcm.length; i += 2) {
                int x = (int) (512 * Math.sin(i * Math.PI * 440 / 16000));
                pcm[i] = (byte)x;
                pcm[i+1] = (byte)(x >> 8);
            }
            for (int i = 0; i < 4; i++) if (cb.audioAvailable(pcm, 0, pcm.length) != TextToSpeech.SUCCESS) break;
        }
        cb.done();
    }
}
