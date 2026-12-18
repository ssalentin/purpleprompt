# Call latency

[Back to Purple Prompt](../README.md) · [Measured times in milliseconds](latency.csv)

We measured the 0.3.0 call path against the 0.4 optimizations carried into 0.5.0. Each number below is a median of six trials per version. The two tests start their clocks at different points. Do not add them together.

## Android 15 with a local WebRTC peer

| Interval | Earlier build | Optimized build |
| --- | ---: | ---: |
| Request to first microphone callback | 1,909 ms | 197.5 ms |
| Request to connected voice session | 1,851 ms | 1,810 ms |
| Final user turn to dispatch | 155.5 ms | 4 ms |
| Accepted request to first result | 1,816 ms | 851 ms |

One x86-64 Pixel 6 emulator ran both builds against the same [local peer](../scripts/emulator-peer.py). The peer added 1,250 ms to every measured session setup. We alternated blocks of three calls, with a warmup after each install. The baseline was `2d39238`, the 0.3 path instrumented for timing, and the optimized build was `0cc665a`. [The comparison runner](../scripts/emulator-test.py) measures monotonic timestamps in the app. A workflow dispatch with an earlier, instrumented commit as `comparison` runs both APKs on the same virtual device.

The mic starts while the connection is still being negotiated. Earlier builds waited for the session before capturing audio. The mic callback tells us when Android supplies audio to the app. This test uses synthetic sound, a simulated T3 task and no hardware microphone or Bluetooth device. Dispatch is the time to hand the command to the network client, not the time for an agent to finish work.

## Live ChatGPT calls

| Time since the completed WebRTC offer | Earlier build | Optimized build |
| --- | ---: | ---: |
| Signalling response | 2,301.5 ms | 711.5 ms |
| Session ready | 2,637.5 ms | 1,084 ms |
| First audible greeting | 4,140 ms | 2,268.5 ms |

We alternated twelve real GPT-Live calls from one server using the same managed ChatGPT sign-in, a synthetic WebRTC client and silent input. The first six pairs compare starting a new Codex helper at call time with preparing an empty helper ahead of time. The greeting delay also changed from 490 to 90 ms. No Android device, user speech or mobile data link was involved. The preparation step does not create a billable voice session or open a microphone.

Use `TALK_PREWARM=0` to disable helper preparation. This switch changes only that part of the call path. The historical comparison also includes the other changes in the optimized build. These small samples describe these runs. Network conditions, phone startup, speech providers and project work all affect the result on a particular device.
