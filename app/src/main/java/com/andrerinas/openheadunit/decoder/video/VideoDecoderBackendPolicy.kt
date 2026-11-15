package com.andrerinas.openheadunit.decoder.video

import com.andrerinas.openheadunit.utils.Settings

/** Shared by decoder startup and transport credits; availability always belongs to the stream codec. */
object VideoDecoderBackendPolicy {
    fun useBundled(
        codec: VideoDecoder.CodecType,
        forceSoftware: Boolean,
        softwareDecoder: Settings.SoftwareVideoDecoder,
        available: (VideoDecoder.CodecType) -> Boolean = { FfmpegVideoDecoder.isAvailable(it) },
    ): Boolean = forceSoftware &&
        softwareDecoder == Settings.SoftwareVideoDecoder.BUNDLED_FFMPEG && available(codec)

    /**
     * The max_unacked announced for the video channel: how many complete DATA messages the phone
     * may have in flight before it waits for an ack, which the transport sends only after the
     * decode. Every message in the window is latency the picture carries, so it is kept short on
     * the slow SoCs this app targets for the hardware decoder as well as the bundled one.
     */
    fun videoAckWindow(wireless: Boolean, bundled: Boolean): Int = when {
        bundled -> if (wireless) 6 else 8
        else -> if (wireless) 6 else 8
    }
}
