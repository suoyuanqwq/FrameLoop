package com.maplecode.steadyrec;

import android.content.Intent;

/** User request (or the concrete profile selected by the codec policy). Units are pixels, fps, bps, s. */
final class RecordingConfig {
    static final String AVC = "video/avc", HEVC = "video/hevc";
    static final int RATE_VBR = 0, RATE_CBR = 1;
    static final int AUDIO_NONE = 0, AUDIO_MIC = 1, AUDIO_PLAYBACK = 2, AUDIO_MIXED = 3, AUDIO_TARGET = 4;
    static final int MIN_DIMENSION = 64, MAX_DIMENSION = 7680;
    private static final String PREFIX = "com.maplecode.steadyrec.config.";

    final int width, height, fps, bitrate, rateMode, keyInterval, audioSource;
    final String mime, audioPackage;
    final boolean adaptive;

    RecordingConfig(int width, int height, int fps, int bitrate, String mime, int rateMode,
                    int keyInterval, int audioSource, boolean adaptive) {
        this(width, height, fps, bitrate, mime, rateMode, keyInterval, audioSource, adaptive, null);
    }

    RecordingConfig(int width, int height, int fps, int bitrate, String mime, int rateMode,
                    int keyInterval, int audioSource, boolean adaptive, String audioPackage) {
        if (width < MIN_DIMENSION || width > MAX_DIMENSION || height < MIN_DIMENSION || height > MAX_DIMENSION) {
            throw new IllegalArgumentException(AppLanguage.text(R.string.engine_config_dimensions));
        }
        if (fps < 1 || fps > 120) throw new IllegalArgumentException(AppLanguage.text(R.string.engine_config_fps));
        if (bitrate < 500_000 || bitrate > 160_000_000) throw new IllegalArgumentException(AppLanguage.text(R.string.engine_config_bitrate));
        if (!AVC.equals(mime) && !HEVC.equals(mime)) throw new IllegalArgumentException(AppLanguage.text(R.string.engine_config_codec));
        if (rateMode != RATE_VBR && rateMode != RATE_CBR) throw new IllegalArgumentException(AppLanguage.text(R.string.engine_config_rate_mode));
        if (keyInterval < 1 || keyInterval > 10) throw new IllegalArgumentException(AppLanguage.text(R.string.engine_config_key_interval));
        if (audioSource < AUDIO_NONE || audioSource > AUDIO_TARGET) throw new IllegalArgumentException(AppLanguage.text(R.string.engine_config_audio_source));
        if (audioSource == AUDIO_TARGET && (audioPackage == null || audioPackage.isEmpty())) {
            throw new IllegalArgumentException(AppLanguage.text(R.string.engine_audio_target_required));
        }
        this.audioPackage = audioSource == AUDIO_TARGET ? audioPackage : null;
        this.width = width;
        this.height = height;
        this.fps = fps;
        this.bitrate = bitrate;
        this.mime = mime;
        this.rateMode = rateMode;
        this.keyInterval = keyInterval;
        this.audioSource = audioSource;
        this.adaptive = adaptive;
    }

    void putInto(Intent intent) {
        intent.putExtra(PREFIX + "w", width).putExtra(PREFIX + "h", height)
                .putExtra(PREFIX + "fps", fps).putExtra(PREFIX + "bps", bitrate)
                .putExtra(PREFIX + "mime", mime).putExtra(PREFIX + "rate", rateMode)
                .putExtra(PREFIX + "key", keyInterval).putExtra(PREFIX + "audio", audioSource)
                .putExtra(PREFIX + "auto", adaptive).putExtra(PREFIX + "audio_package", audioPackage);
    }

    static RecordingConfig from(Intent intent) {
        return new RecordingConfig(intent.getIntExtra(PREFIX + "w", 0), intent.getIntExtra(PREFIX + "h", 0),
                intent.getIntExtra(PREFIX + "fps", 0), intent.getIntExtra(PREFIX + "bps", 0),
                intent.getStringExtra(PREFIX + "mime"), intent.getIntExtra(PREFIX + "rate", -1),
                intent.getIntExtra(PREFIX + "key", 0), intent.getIntExtra(PREFIX + "audio", -1),
                intent.getBooleanExtra(PREFIX + "auto", false), intent.getStringExtra(PREFIX + "audio_package"));
    }

    RecordingConfig withSwappedDimensions() {
        return new RecordingConfig(height, width, fps, bitrate, mime, rateMode, keyInterval, audioSource, adaptive, audioPackage);
    }

    boolean usesMicrophone() { return audioSource == AUDIO_MIC || audioSource == AUDIO_MIXED; }

    String describe() { return describe(audioSource); }

    String describe(int actualAudioSource) {
        return AppLanguage.text(R.string.engine_profile, width, height, fps, bitrate / 1_000_000.0,
                HEVC.equals(mime) ? "H.265" : "H.264", rateMode == RATE_CBR ? "CBR" : "VBR", audioName(actualAudioSource));
    }

    static String audioName(int source) {
        switch (source) {
            case AUDIO_TARGET: return AppLanguage.text(R.string.engine_source_target);
            case AUDIO_MIXED: return AppLanguage.text(R.string.engine_source_mixed);
            case AUDIO_MIC: return AppLanguage.text(R.string.engine_source_mic);
            case AUDIO_PLAYBACK: return AppLanguage.text(R.string.engine_source_playback);
            default: return AppLanguage.text(R.string.engine_source_none);
        }
    }

    RecordingConfig withoutAudio() {
        return new RecordingConfig(width, height, fps, bitrate, mime, rateMode, keyInterval, AUDIO_NONE, adaptive);
    }
}
