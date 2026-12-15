package org.chubur.mineTV.media.ffmpeg;

/**
 * Byte offsets of the few FFmpeg struct fields MineTV reads or writes directly, for FFmpeg 8.1
 * (libavutil 60, libavcodec 62, libavformat 62) on 64-bit targets. They were computed from the n8.1 public
 * headers (see PLAN.md §2) and are only used after {@link FfmpegLibrary} verified the library majors.
 * Everything else goes through FFmpeg functions. {@link FfmpegLibrary} validates the layout against defaults
 * of freshly allocated structs at load time.
 */
public final class FfmpegLayouts {

    private FfmpegLayouts() {
    }

    /** Required major versions. */
    public static final int AVUTIL_MAJOR = 60;
    public static final int AVCODEC_MAJOR = 62;
    public static final int AVFORMAT_MAJOR = 62;
    public static final int SWSCALE_MAJOR = 9;
    public static final int SWRESAMPLE_MAJOR = 6;
    public static final int AVFILTER_MAJOR = 11;

    // AVFormatContext
    public static final long FMT_PB = 32;                // AVIOContext * (custom I/O when set before open)
    public static final long FMT_NB_STREAMS = 44;        // unsigned int
    public static final long FMT_STREAMS = 48;           // AVStream **
    public static final long FMT_START_TIME = 96;        // int64_t, AV_TIME_BASE units
    public static final long FMT_DURATION = 104;         // int64_t, AV_TIME_BASE units
    public static final long FMT_PROBESIZE = 136;        // int64_t, default 5 000 000
    public static final long FMT_FPS_PROBE_SIZE = 208;   // int, default -1
    public static final long FMT_INTERRUPT_CALLBACK = 216; // AVIOInterruptCB { int (*callback)(void*); void *opaque; }
    public static final long FMT_DUMP_SEPARATOR = 440;   // uint8_t *, default ", "
    public static final long FMT_IO_OPEN = 448;          // int (*io_open)(AVFormatContext*, AVIOContext**, const char*, int, AVDictionary**)
    public static final long FMT_IO_CLOSE2 = 456;        // int (*io_close2)(AVFormatContext*, AVIOContext*)

    // AVStream
    public static final long STREAM_INDEX = 8;           // int
    public static final long STREAM_CODECPAR = 16;       // AVCodecParameters *
    public static final long STREAM_TIME_BASE = 32;      // AVRational {int num, int den}
    public static final long STREAM_START_TIME = 40;     // int64_t
    public static final long STREAM_DURATION = 48;       // int64_t
    public static final long STREAM_DISPOSITION = 64;    // int (AV_DISPOSITION_*)
    public static final long STREAM_METADATA = 80;       // AVDictionary *
    public static final long STREAM_AVG_FRAME_RATE = 88; // AVRational

    // AVCodecParameters
    public static final long PAR_CODEC_TYPE = 0;         // enum AVMediaType
    public static final long PAR_CODEC_ID = 4;           // enum AVCodecID
    public static final long PAR_WIDTH = 72;             // int
    public static final long PAR_HEIGHT = 76;            // int
    public static final long PAR_CH_LAYOUT = 128;        // AVChannelLayout (24 bytes)
    public static final long PAR_SAMPLE_RATE = 152;      // int

    // AVCodec (libavcodec/codec.h): the public fields come first
    public static final long CODEC_NAME = 0;             // const char *

    // AVChannelLayout
    public static final long CHLAYOUT_NB_CHANNELS = 4;   // int
    public static final long CHLAYOUT_SIZE = 24;

    // AVPacket
    public static final long PKT_PTS = 8;                // int64_t
    public static final long PKT_DTS = 16;               // int64_t
    public static final long PKT_DATA = 24;              // uint8_t *
    public static final long PKT_SIZE = 32;              // int
    public static final long PKT_STREAM_INDEX = 36;      // int
    public static final long PKT_FLAGS = 40;             // int (AV_PKT_FLAG_*)
    public static final int PKT_FLAG_KEY = 0x0001;       // AV_PKT_FLAG_KEY
    public static final long PKT_DURATION = 64;          // int64_t
    public static final long PKT_POS = 72;               // int64_t, byte position in the input, -1 if unknown

    // AVIOContext (avio.h)
    public static final long AVIO_BUFFER = 8;            // unsigned char * (after const AVClass *av_class)
    public static final long AVIO_OPAQUE = 40;           // void *

    // AVFrame
    public static final long FRAME_DATA = 0;             // uint8_t *data[8]
    public static final long FRAME_LINESIZE = 64;        // int linesize[8]
    public static final long FRAME_EXTENDED_DATA = 96;   // uint8_t **
    public static final long FRAME_WIDTH = 104;          // int
    public static final long FRAME_HEIGHT = 108;         // int
    public static final long FRAME_NB_SAMPLES = 112;     // int
    public static final long FRAME_FORMAT = 116;         // int
    public static final long FRAME_PTS = 136;            // int64_t
    public static final long FRAME_SAMPLE_RATE = 180;    // int
    public static final long FRAME_BEST_EFFORT_TIMESTAMP = 304; // int64_t
    public static final long FRAME_CH_LAYOUT = 384;      // AVChannelLayout
    public static final long FRAME_DURATION = 408;       // int64_t

    /** {@code AV_NOPTS_VALUE}. */
    public static final long NOPTS = Long.MIN_VALUE;
    /** {@code AV_TIME_BASE}. */
    public static final long TIME_BASE = 1_000_000L;
    /** {@code AVMEDIA_TYPE_VIDEO}. */
    public static final int MEDIA_VIDEO = 0;
    /** {@code AVMEDIA_TYPE_AUDIO}. */
    public static final int MEDIA_AUDIO = 1;
    /** {@code AVMEDIA_TYPE_SUBTITLE}. */
    public static final int MEDIA_SUBTITLE = 3;
    /** {@code AVSEEK_FLAG_BACKWARD}. */
    public static final int SEEK_BACKWARD = 1;
    /** {@code AVERROR_EOF} = -MKTAG('E','O','F',' '). */
    public static final int ERROR_EOF = -(('E') | ('O' << 8) | ('F' << 16) | (' ' << 24));
    /** {@code AVERROR_EXIT} = -MKTAG('E','X','I','T'). */
    public static final int ERROR_EXIT = -(('E') | ('X' << 8) | ('I' << 16) | ('T' << 24));

    /** @return {@code AVERROR(EAGAIN)} of the running OS (EAGAIN is 35 on macOS, 11 elsewhere) */
    public static int errorAgain() {
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        return os.contains("mac") || os.contains("darwin") ? -35 : -11;
    }
}
