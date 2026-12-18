package org.webrtc;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import java.util.Arrays;

/**
 * Prefer WebRTC's normal encoder. On devices with only an Android software AVC
 * encoder (including stock emulators), use that codec through the same MediaCodec
 * bridge. This small adapter needs package access to the pinned WebRTC SDK.
 */
public final class CameraEncoderFactory implements VideoEncoderFactory {
    private final DefaultVideoEncoderFactory standard;
    private final VideoCodecInfo[] codecs;
    private String softwareName;
    private Integer color;

    public CameraEncoderFactory(EglBase.Context context) {
        standard = new DefaultVideoEncoderFactory(context, false, false);
        VideoCodecInfo[] supported = standard.getSupportedCodecs();
        if (Arrays.stream(supported).noneMatch(codec -> "H264".equalsIgnoreCase(codec.name))) {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (!info.isEncoder() || !MediaCodecUtils.isSoftwareOnly(info)
                        || !MediaCodecUtils.codecSupportsType(info, VideoCodecMimeType.H264)) continue;
                color = MediaCodecUtils.selectColorFormat(MediaCodecUtils.ENCODER_COLOR_FORMATS,
                        info.getCapabilitiesForType(VideoCodecMimeType.H264.mimeType()));
                if (color == null) continue;
                softwareName = info.getName();
                supported = Arrays.copyOf(supported, supported.length + 1);
                supported[supported.length - 1] = H264Utils.DEFAULT_H264_BASELINE_PROFILE_CODEC;
                break;
            }
        }
        codecs = supported;
    }

    public boolean getSoftwareAvc() { return softwareName != null; }

    @Override public VideoCodecInfo[] getSupportedCodecs() { return codecs.clone(); }

    @Override public VideoEncoder createEncoder(VideoCodecInfo info) {
        if (softwareName == null || !"H264".equalsIgnoreCase(info.name)) return standard.createEncoder(info);
        if (!H264Utils.isSameH264Profile(info.params, H264Utils.getDefaultH264Params(false))) return null;
        return new HardwareVideoEncoder(new MediaCodecWrapperFactoryImpl(), softwareName, VideoCodecMimeType.H264,
                null, color, info.params, 2, 2000, new BaseBitrateAdjuster(), null);
    }
}
