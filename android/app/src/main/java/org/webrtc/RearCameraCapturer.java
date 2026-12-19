package org.webrtc;

import android.annotation.SuppressLint;
import android.content.Context;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.os.Handler;
import android.util.Range;
import android.view.Surface;

import java.util.Collections;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * WebRTC owns the capture thread, retries, frame statistics and lifecycle. The back lens
 * needs its own repeating Camera2 request because a second client cannot turn on the
 * torch while this device is open. No reflection or separate system torch is involved.
 */
public final class RearCameraCapturer extends Camera2Capturer {
    private volatile Session current;
    private boolean triedCustomSession;

    public RearCameraCapturer(Context context, String name, CameraEventsHandler handler) {
        super(context, name, handler);
    }

    @Override protected void createCameraSession(CameraSession.CreateSessionCallback callback,
            CameraSession.Events events, Context context, SurfaceTextureHelper helper, String id,
            int width, int height, int fps) {
        // Keep WebRTC's ordinary camera as a fallback on devices rejecting the custom request.
        if (triedCustomSession) {
            super.createCameraSession(callback, events, context, helper, id, width, height, fps);
            return;
        }
        triedCustomSession = true;
        new Session(callback, events, context, helper).open(id, width, height, fps);
    }

    public boolean hasSession() { return current != null; }

    public boolean hasTorch() {
        Session session = current;
        return session != null && session.flash;
    }

    public void torch(boolean enabled, BooleanSupplier valid, Consumer<Boolean> result) {
        Session session = current;
        if (session == null || !session.flash || !session.handler.post(() -> {
            if (session == current && valid.getAsBoolean()) session.changeLight(enabled, result);
            else result.accept(false);
        })) result.accept(false);
    }

    private final class Session extends CameraDevice.StateCallback implements CameraSession {
        private final CreateSessionCallback callback;
        private final Events events;
        private final Context context;
        private final SurfaceTextureHelper helper;
        private final Handler handler;
        private CameraDevice device;
        private CameraCaptureSession stream;
        private CaptureRequest.Builder request;
        private Surface surface;
        private boolean stopped, flash;
        private int orientation, fps;
        private CameraCharacteristics info;
        private Consumer<Boolean> pending;

        Session(CreateSessionCallback callback, Events events, Context context, SurfaceTextureHelper helper) {
            this.callback = callback;
            this.events = events;
            this.context = context;
            this.helper = helper;
            this.handler = helper.getHandler();
        }

        @SuppressLint("MissingPermission") // RtcVideo checks permission immediately before opening.
        void open(String id, int width, int height, int fps) {
            try {
                CameraManager manager = context.getSystemService(CameraManager.class);
                info = manager.getCameraCharacteristics(id);
                this.fps = fps;
                flash = Boolean.TRUE.equals(info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE));
                orientation = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
                Size size = CameraEnumerationAndroid.getClosestSupportedSize(
                        Camera2Enumerator.getSupportedSizes(info), width, height);
                helper.setTextureSize(size.width, size.height);
                events.onCameraOpening();
                manager.openCamera(id, this, handler);
            } catch (CameraAccessException | RuntimeException e) {
                fail();
            }
        }

        @SuppressWarnings("deprecation") // The handler overload supports Android 8 as well.
        @Override public void onOpened(CameraDevice camera) {
            if (stopped) { camera.close(); return; }
            device = camera;
            try {
                surface = new Surface(helper.getSurfaceTexture());
                request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                request.addTarget(surface);
                request.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                Range<Integer>[] ranges = info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
                if (ranges != null && ranges.length != 0) {
                    int unit = Camera2Enumerator.getFpsUnitFactor(ranges);
                    CameraEnumerationAndroid.CaptureFormat.FramerateRange range =
                            CameraEnumerationAndroid.getClosestSupportedFramerateRange(
                                    Camera2Enumerator.convertFramerates(ranges, unit), fps);
                    request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(range.min / unit, range.max / unit));
                }
                if (supports(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO))
                    request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                if (supports(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON))
                    request.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
                else if (supports(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON))
                    request.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON);
                if (flash) request.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF);
                device.createCaptureSession(Collections.singletonList(surface), new CameraCaptureSession.StateCallback() {
                    @Override public void onConfigured(CameraCaptureSession session) {
                        if (stopped) { session.close(); return; }
                        stream = session;
                        try {
                            stream.setRepeatingRequest(request.build(), null, handler);
                            helper.startListening(Session.this::frame);
                        } catch (CameraAccessException | RuntimeException e) {
                            fail();
                            return;
                        }
                        current = Session.this;
                        callback.onDone(Session.this);
                    }
                    @Override public void onConfigureFailed(CameraCaptureSession session) {
                        session.close();
                        fail();
                    }
                }, handler);
            } catch (CameraAccessException | RuntimeException e) {
                fail();
            }
        }

        private boolean supports(CameraCharacteristics.Key<int[]> key, int value) {
            int[] options = info.get(key);
            if (options != null) for (int option : options) if (option == value) return true;
            return false;
        }

        private void frame(VideoFrame raw) {
            if (stopped) return;
            int rotation = (orientation + 360 - CameraSession.getDeviceOrientation(context)) % 360;
            VideoFrame frame = new VideoFrame(CameraSession.createTextureBufferWithModifiedTransformMatrix(
                    (TextureBufferImpl) raw.getBuffer(), false, -orientation), rotation, raw.getTimestampNs());
            try { events.onFrameCaptured(this, frame); }
            finally { frame.release(); }
        }

        void changeLight(boolean enabled, Consumer<Boolean> result) {
            if (stopped || pending != null) { result.accept(false); return; }
            pending = result;
            int mode = enabled ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF;
            try {
                request.set(CaptureRequest.FLASH_MODE, mode);
                stream.setRepeatingRequest(request.build(), new CameraCaptureSession.CaptureCallback() {
                    @Override public void onCaptureCompleted(CameraCaptureSession session, CaptureRequest capture,
                            TotalCaptureResult metadata) {
                        if (stopped || pending != result) return;
                        Integer actual = metadata.get(CaptureResult.FLASH_MODE);
                        Integer state = metadata.get(CaptureResult.FLASH_STATE);
                        if (actual != null && actual != mode) return;
                        if (state != null && (state == CaptureResult.FLASH_STATE_FIRED) != enabled) return;
                        pending = null;
                        result.accept(true);
                    }
                }, handler);
                handler.postDelayed(() -> {
                    if (pending == result) lightFailed(result);
                }, 1800);
            } catch (CameraAccessException | RuntimeException e) {
                lightFailed(result);
            }
        }

        private void lightFailed(Consumer<Boolean> result) {
            pending = null;
            // Do not leave an unconfirmed lamp on. Closing the camera is the last resort.
            try {
                request.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF);
                stream.setRepeatingRequest(request.build(), null, handler);
            } catch (CameraAccessException | RuntimeException e) { fail(); }
            result.accept(false);
        }

        @Override public void onDisconnected(CameraDevice camera) {
            if (device != camera) camera.close();
            fail();
        }
        @Override public void onError(CameraDevice camera, int error) { onDisconnected(camera); }
        @Override public void onClosed(CameraDevice camera) {
            if (!stopped) fail();
        }
        private void fail() {
            if (stopped) return;
            boolean started = current == this;
            stop();
            if (started) events.onCameraError(this, "Rear camera interrupted");
            else callback.onFailure(FailureType.ERROR, "Rear camera unavailable");
        }

        @Override public void stop() {
            if (stopped) return;
            stopped = true;
            pending = null;
            if (current == this) {
                current = null;
                helper.stopListening();
            }
            try {
                if (stream != null) stream.close();
            } finally {
                // Releases the session-owned torch, including on disconnect.
                if (device != null) device.close();
                if (surface != null) surface.release();
            }
        }
    }
}
