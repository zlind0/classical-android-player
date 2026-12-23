package com.aurora.music.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aurora.music.data.llm.llmGpuCrashMarker
import com.aurora.music.data.siri.SiriMemory
import com.aurora.music.data.siri.limitSiriMemory
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "aurora_settings")

// Classical fork (local-only): single on-device library. Server sessions are gone;
// ServerType stays as a single-value type so persisted Session JSON keeps parsing.
enum class ServerType { LOCAL }

// 曲库来源：MEDIastore（系统媒体库）或 FILE（用户手选目录 + 文件直扫）。
// 默认 MEDIastore，老用户升级行为不变；无 MediaStore 的老设备切 FILE。
enum class LibrarySource { MEDIastore, FILE }

fun librarySourceOf(raw: String?): LibrarySource =
    if (raw == LibrarySource.FILE.name) LibrarySource.FILE else LibrarySource.MEDIastore

// Local session stamped on the on-device library; server auth fields are unused.
data class Session(
    val server: String,
    val username: String,
    val salt: String,
    val token: String,
    val     type: ServerType = ServerType.LOCAL,
    val userId: String = "",
    val imageUrl: String = "",
    // spotify web-player only client-token + app-version that /v1 requires alongside the bearer
    val clientToken: String = "",
    val clientVersion: String = "",
) {
    val isValid: Boolean get() = server.isNotBlank() && username.isNotBlank() && token.isNotBlank()

    val typeLabel: String get() = "On this device"
}

fun Session.accountKey(): String = "${type.name}|$server|$username|$userId"

data class PlaybackPrefs(
    val skipSilence: Boolean = false,
    val crossfadeSec: Int = 0,
    val gapless: Boolean = true,
    val defaultSpeed: Float = 1.0f,
    val monoAudio: Boolean = false,
    val preferHighRes: Boolean = false, // float output off so speed pitch eq chain work everywhere
    val bitPerfectUsb: Boolean = false,
    val independentOutput: Boolean = false, // dont grab audio focus other apps keep playing through the speaker
)

// matches autoeq PK/LSC/HSC
object BandType { const val PEAK = 0; const val LOW_SHELF = 1; const val HIGH_SHELF = 2 }

data class ParamBand(val freqHz: Float, val gainDb: Float, val q: Float, val type: Int = BandType.PEAK)

object DrivingMode {
    const val OFF = 0
    const val NATURAL = 1
    const val BALANCED = 2
    const val STRONG = 3
    const val CUSTOM = 4
    fun label(v: Int) = when (v) {
        NATURAL -> "Natural"
        BALANCED -> "Balanced"
        STRONG -> "Strong"
        CUSTOM -> "Custom"
        else -> "Off"
    }
}

object DspMode { const val SYSTEM = 0; const val CUSTOM = 1; const val OFF = 2 }

data class AudioPrefs(
    val eqEnabled: Boolean = false,
    val eqPreset: Int = -1,                 // -1 = custom
    val eqBands: List<Int> = emptyList(),   // millibel gain per band
    val bassBoost: Int = 0,
    val virtualizer: Int = 0,
    val loudnessGain: Int = 0,
    val replayGain: Int = 0,                // 0=off 1=track 2=album
    val dspMode: Int = DspMode.SYSTEM,
    val dspGraphicBands: List<Float> = emptyList(),
    val dspParametric: List<ParamBand> = emptyList(),
    val dspPreampDb: Float = 0f,
    val dspBalance: Float = 0f,             // -1 L .. +1 R
    val dspWidth: Float = 1f,               // 0 mono 1 normal 2 wide
    val dspCrossfeed: Float = 0f,
    val dspLimiterEnabled: Boolean = false,
    val dspLimiterCeilingDb: Float = -0.3f,
    val dspCompEnabled: Boolean = false,
    val dspCompThreshDb: Float = -18f,
    val dspCompRatio: Float = 2f,
    // Driving mode upward leveler (v0.8, decoupled from compressor)
    val dspDriveMode: Int = DrivingMode.OFF,   // 0 off 1 natural 2 balanced 3 strong 4 custom
    val dspDriveTargetDb: Float = -16f,        // target loudness / pull-back ceiling (LUFS)
    val dspDriveFloorOffsetDb: Float = -12f,   // floor = target + offset (LUFS)
    val dspDriveHoldSec: Float = 5f,           // continuous seconds below floor before boost
    val dspDriveBoostRateDb: Float = 2f,       // upward ramp rate (dB/s)
    val dspDriveMaxBoostDb: Float = 20f,       // maximum upward boost (dB)
    val dspDriveDownRateDb: Float = 6f,        // real-time pull-back rate (dB/s)
    val dspDriveLookaheadSec: Float = 3f,      // track loudness map lookahead window (s)
    val dspDriveLookaheadDownRateDb: Float = 4f, // pre-emptive lookahead ramp-down rate (dB/s)
    val dspDriveMicroLookaheadMs: Float = 100f,  // real-time transient delay lookahead (ms)
    val dspDrivePeakCeilingDb: Float = -1f,    // peak safety ceiling (dBFS)
    val dspDriveSilenceGateDb: Float = -55f,   // silence gate (LUFS)
    val dspDriveBassCutRatio: Float = 0.35f,   // inverse equal-loudness bass cut ratio (0..0.6)
    val dspDriveBassCutFreqHz: Float = 150f,   // 1st-order low-shelf cutoff (Hz)
    val dspCompAttackMs: Float = 80f,
    val dspCompReleaseMs: Float = 400f,
    val dspCompKneeDb: Float = 6f,
    val dspCompMakeupDb: Float = 0f,
    val dspMakeupAuto: Boolean = true,
    val dspConvEnabled: Boolean = false,
    val dspConvIrPath: String = "",
    val dspConvIrName: String = "",
    val dspConvMakeupDb: Float = 0f,
    val dspGraphicLayout: Int = 3,          // index into DspCoeffBuilder.GRAPHIC_LAYOUTS (3 = 16-band user EQ)
    val dspSaturation: Float = 0f,
    val dspDelayLeftMs: Float = 0f,
    val dspDelayRightMs: Float = 0f,
    val dspTrimLeftDb: Float = 0f,
    val dspTrimRightDb: Float = 0f,
    val dspAutoHeadroom: Boolean = true,   // v0.5: automatic preamp = -max positive gain (plan §28)
    // v0.7 module switches: off = bypassed (values preserved, not mixed). All default off.
    val dspGraphicEnabled: Boolean = false,
    val dspParametricEnabled: Boolean = false,
    val dspGainEnabled: Boolean = false,
    val dspSpatialEnabled: Boolean = false,
    val dspHarmEnabled: Boolean = false,
    val dspAlignEnabled: Boolean = false,
    val dspDriveLastMode: Int = DrivingMode.NATURAL,
    val replayGainLast: Int = 1,             // last non-off RG mode for the header switch restore
    val dspCorrLastId: String = "",          // last non-flat correction id for the header switch restore
)

data class UiPrefs(
    // 只放大列表内容与正在播放元数据，100% = 关闭
    val largeFontScale: Float = 1f,
    // 横屏隐藏系统状态栏（默认开，可在外观里关掉）
    val hideStatusBarLandscape: Boolean = true,
)

// scoped to serverId so a pin persists across logouts but only reappears on that connection
data class Pin(
    val id: String = "",
    val kind: String = "",        // album | playlist | artist
    val title: String = "",
    val subtitle: String = "",
    val coverUrl: String = "",
    val serverId: String = "",
)

data class EqBinding(
    val deviceKey: String = "",
    val deviceLabel: String = "",
    val profileName: String = "",
    val preampDb: Float = 0f,
    val bands: List<ParamBand> = emptyList(),
    // v0.5+: CorrectionProfile id; when set, the binding applies it instead of raw bands
    val correctionId: String = "",
)

// 悬浮窗偏好：切后台时显示的方形封面窗。
// sizeDp/posX/posY 只在手势放手（拖动/捏合结束）和设置滑杆松手时写入，
// 手势过程中只更新 WindowManager，不碰 DataStore。
data class FloatingPrefs(
    val enabled: Boolean = true,
    val pinchZoom: Boolean = true,
    val sizeDp: Float = 280f,
    // px 绝对坐标；Int.MIN_VALUE = 从未定位，按“右侧垂直居中”自动摆放
    val posX: Int = Int.MIN_VALUE,
    val posY: Int = Int.MIN_VALUE,
) {
    companion object {
        const val MIN_SIZE_DP = 200f
        const val MAX_SCREEN_FRACTION = 0.8f
        const val UNPLACED = Int.MIN_VALUE
    }
}

class SettingsStore(private val context: Context) {

    private val gson = Gson()

    private object Keys {
        val SERVER = stringPreferencesKey("server")
        val USERNAME = stringPreferencesKey("username")
        val SALT = stringPreferencesKey("salt")
        val TOKEN = stringPreferencesKey("token")
        val SERVER_TYPE = stringPreferencesKey("server_type")
        val USER_ID = stringPreferencesKey("user_id")
        val USER_IMAGE = stringPreferencesKey("user_image")
        val SKIP_SILENCE = booleanPreferencesKey("skip_silence")
        val CROSSFADE = intPreferencesKey("crossfade_sec")
        val GAPLESS = booleanPreferencesKey("gapless")
        val DEFAULT_SPEED = floatPreferencesKey("default_speed")
        val MONO = booleanPreferencesKey("mono_audio")
        val PREFER_HIRES = booleanPreferencesKey("prefer_hires")
        val BIT_PERFECT_USB = booleanPreferencesKey("bit_perfect_usb")
        val INDEPENDENT_OUTPUT = booleanPreferencesKey("independent_output")
        val SONIC_AUTO_ANALYZE = booleanPreferencesKey("sonic_auto_analyze")
        val LRCLIB = booleanPreferencesKey("lrclib_enabled")
        val AIRPLAY_DEBUG_LOG = booleanPreferencesKey("airplay_debug_log")
        val AIRPLAY_BUFFER_MS = intPreferencesKey("airplay_buffer_ms")
        val AIRPLAY_RESEND_AUTO = booleanPreferencesKey("airplay_resend_auto")
        val AIRPLAY_RESEND_WAIT_MS = intPreferencesKey("airplay_resend_wait_ms")
        val AIRPLAY_RESEND_RETRY_MS = intPreferencesKey("airplay_resend_retry_ms")
        val AIRPLAY_RESEND_MAX_RETRIES = intPreferencesKey("airplay_resend_max_retries")
        val AIRPLAY_PLC_ENABLED = booleanPreferencesKey("airplay_plc_enabled")
        val AIRPLAY_PLC_MAX_MS = intPreferencesKey("airplay_plc_max_ms")
        val LIBRARY_SOURCE = stringPreferencesKey("library_source")
        val HAPTICS = booleanPreferencesKey("haptics")
        val PINS = stringPreferencesKey("library_pins")   // not cleared on logout
        val ARTIST_ENRICHMENT = booleanPreferencesKey("artist_enrichment")
        val RECENT_SEARCHES = stringPreferencesKey("recent_searches")
        val ACOUSTID_KEY = stringPreferencesKey("acoustid_key")           // survives logout
        val CORRECTION_PROFILES = stringPreferencesKey("correction_profiles")
        val ACTIVE_CORRECTION = stringPreferencesKey("active_correction_id")
        val CORRECTION_LOWCUT = floatPreferencesKey("correction_lowcut_hz")
        val CORRECTION_HIGHCUT = floatPreferencesKey("correction_highcut_hz")
        val AUDIO_PROFILES = stringPreferencesKey("audio_profiles")
        val DEVICE_PROFILES = stringPreferencesKey("device_profiles")   // "deviceKey:profileId;..."
        val EQ_BINDINGS = stringPreferencesKey("eq_bindings")
        val AUTOEQ_SWITCH = booleanPreferencesKey("autoeq_autoswitch")
        val AUTOEQ_PROFILE = stringPreferencesKey("autoeq_active_profile")
        val LIKED_PLAYLISTS = stringSetPreferencesKey("liked_playlists")
        val EQ_ENABLED = booleanPreferencesKey("eq_enabled")
        val EQ_PRESET = intPreferencesKey("eq_preset")
        val EQ_BANDS = stringPreferencesKey("eq_bands")
        val BASS_BOOST = intPreferencesKey("bass_boost")
        val VIRTUALIZER = intPreferencesKey("virtualizer")
        val LOUDNESS = intPreferencesKey("loudness_gain")
        val REPLAY_GAIN = intPreferencesKey("replay_gain")
        val DSP_MODE = intPreferencesKey("dsp_mode")
        val DSP_GRAPHIC = stringPreferencesKey("dsp_graphic")        // "0.0,1.5,-2.0,..."
        val DSP_PARAMETRIC = stringPreferencesKey("dsp_parametric")  // "f:g:q;f:g:q"
        val DSP_PREAMP = floatPreferencesKey("dsp_preamp")
        val DSP_BALANCE = floatPreferencesKey("dsp_balance")
        val DSP_WIDTH = floatPreferencesKey("dsp_width")
        val DSP_CROSSFEED = floatPreferencesKey("dsp_crossfeed")
        val DSP_LIMITER = booleanPreferencesKey("dsp_limiter")
        val DSP_CEILING = floatPreferencesKey("dsp_ceiling")
        val DSP_COMP = booleanPreferencesKey("dsp_comp")
        val DSP_COMP_THRESH = floatPreferencesKey("dsp_comp_thresh")
        val DSP_COMP_RATIO = floatPreferencesKey("dsp_comp_ratio")
        val DSP_DRIVE_MODE = intPreferencesKey("dsp_drive_mode")
        val DSP_DRIVE_TARGET = floatPreferencesKey("dsp_drive_target")
        val DSP_DRIVE_FLOOR_OFFSET = floatPreferencesKey("dsp_drive_floor_offset")
        val DSP_DRIVE_HOLD_SEC = floatPreferencesKey("dsp_drive_hold_sec")
        val DSP_DRIVE_BOOST_RATE = floatPreferencesKey("dsp_drive_boost_rate")
        val DSP_DRIVE_MAX_BOOST = floatPreferencesKey("dsp_drive_max_boost")
        val DSP_DRIVE_DOWN_RATE = floatPreferencesKey("dsp_drive_down_rate")
        val DSP_DRIVE_LOOKAHEAD_SEC = floatPreferencesKey("dsp_drive_lookahead_sec")
        val DSP_DRIVE_LOOKAHEAD_RATE = floatPreferencesKey("dsp_drive_lookahead_rate")
        val DSP_DRIVE_MICRO_LOOKAHEAD = floatPreferencesKey("dsp_drive_micro_lookahead")
        val DSP_DRIVE_PEAK_CEILING = floatPreferencesKey("dsp_drive_peak_ceiling")
        val DSP_DRIVE_SILENCE_GATE = floatPreferencesKey("dsp_drive_silence_gate")
        val DSP_DRIVE_BASS_CUT_RATIO = floatPreferencesKey("dsp_drive_bass_cut_ratio")
        val DSP_DRIVE_BASS_CUT_FREQ = floatPreferencesKey("dsp_drive_bass_cut_freq")
        val DSP_COMP_ATTACK = floatPreferencesKey("dsp_comp_attack")
        val DSP_COMP_RELEASE = floatPreferencesKey("dsp_comp_release")
        val DSP_COMP_KNEE = floatPreferencesKey("dsp_comp_knee")
        val DSP_COMP_MAKEUP = floatPreferencesKey("dsp_comp_makeup")
        val DSP_MAKEUP_AUTO = booleanPreferencesKey("dsp_makeup_auto")
        val DSP_CONV = booleanPreferencesKey("dsp_conv_enabled")
        val DSP_CONV_PATH = stringPreferencesKey("dsp_conv_path")
        val DSP_CONV_NAME = stringPreferencesKey("dsp_conv_name")
        val DSP_CONV_MAKEUP = floatPreferencesKey("dsp_conv_makeup")
        val DSP_GRAPHIC_LAYOUT = intPreferencesKey("dsp_graphic_layout")
        val DSP_SATURATION = floatPreferencesKey("dsp_saturation")
        val DSP_DELAY_L = floatPreferencesKey("dsp_delay_l")
        val DSP_DELAY_R = floatPreferencesKey("dsp_delay_r")
        val DSP_TRIM_L = floatPreferencesKey("dsp_trim_l")
        val DSP_TRIM_R = floatPreferencesKey("dsp_trim_r")
        val DSP_AUTO_HEADROOM = booleanPreferencesKey("dsp_auto_headroom")
        val DSP_GRAPHIC_EN = booleanPreferencesKey("dsp_graphic_en")
        val DSP_PARAM_EN = booleanPreferencesKey("dsp_param_en")
        val DSP_GAIN_EN = booleanPreferencesKey("dsp_gain_en")
        val DSP_SPATIAL_EN = booleanPreferencesKey("dsp_spatial_en")
        val DSP_HARM_EN = booleanPreferencesKey("dsp_harm_en")
        val DSP_ALIGN_EN = booleanPreferencesKey("dsp_align_en")
        val DSP_DRIVE_LAST = intPreferencesKey("dsp_drive_last")
        val RG_LAST = intPreferencesKey("rg_last")
        val DSP_CORR_LAST = stringPreferencesKey("dsp_corr_last")
        val UI_LARGE_FONT_SCALE = floatPreferencesKey("ui_large_font_scale")
        val UI_HIDE_STATUS_LANDSCAPE = booleanPreferencesKey("ui_hide_status_landscape")
        val FLOAT_ENABLED = booleanPreferencesKey("float_enabled")
        val FLOAT_PINCH = booleanPreferencesKey("float_pinch")
        val FLOAT_SIZE = floatPreferencesKey("float_size_dp")
        val FLOAT_X = intPreferencesKey("float_pos_x")
        val FLOAT_Y = intPreferencesKey("float_pos_y")
        val INTRO_ENDPOINT = stringPreferencesKey("intro_llm_endpoint")
        val INTRO_API_KEY = stringPreferencesKey("intro_llm_api_key")
        val INTRO_MODEL = stringPreferencesKey("intro_llm_model")
        val INTRO_OUTPUT_SPEC_PROMPT = stringPreferencesKey("intro_llm_output_spec_prompt")
        val INTRO_COMPOSITION_PROMPT = stringPreferencesKey("intro_llm_composition_prompt")
        val INTRO_MOVEMENT_PROMPT = stringPreferencesKey("intro_llm_movement_prompt")
        val INTRO_TTS_RATE = floatPreferencesKey("intro_tts_rate")
        val INTRO_TTS_VOICE = stringPreferencesKey("intro_tts_voice")
        val INTRO_TTS_ENGINE = stringPreferencesKey("intro_tts_engine")
        val INTRO_TTS_PITCH = floatPreferencesKey("intro_tts_pitch")
        val INTRO_TTS_MIGRATED = booleanPreferencesKey("intro_tts_migrated")
        val INTRO_TTS_VOLUME = floatPreferencesKey("intro_tts_volume")
        val INTRO_BRIEF_MINOR = booleanPreferencesKey("intro_brief_minor")
        val INTRO_CACHE_ENABLED = booleanPreferencesKey("intro_cache_enabled")
        /** 局域网介绍缓存同步：和同一局域网里的其他设备互相补齐解说词。 */
        val INTRO_LAN_SYNC = booleanPreferencesKey("intro_lan_sync")
        val INTRO_AUTO_ON_MANUAL_SKIP = booleanPreferencesKey("intro_auto_on_manual_skip")
        val APPLE_MUSIC_INTRO = booleanPreferencesKey("apple_music_intro")
        val INTRO_ALWAYS_ON = booleanPreferencesKey("intro_always_on")
        val INTRO_COLD_START_MODE = stringPreferencesKey("intro_cold_start_mode")
        val INTRO_ANNOUNCED_COMPOSITIONS = stringSetPreferencesKey("intro_announced_compositions")
        val INTRO_REPEAT_INTERVAL_MINUTES = intPreferencesKey("intro_repeat_interval_minutes")
        val INTRO_PREFETCH_LEAD_SEC = intPreferencesKey("intro_prefetch_lead_sec")
        val EBOOK_DUCK_OTHERS = booleanPreferencesKey("ebook_duck_others")
        val EBOOK_MUSIC_LEVEL = floatPreferencesKey("ebook_music_level")
        val ABOOK_ALLOW_MIX = booleanPreferencesKey("abook_allow_mix")
        val ABOOK_DUCK_OTHERS = booleanPreferencesKey("abook_duck_others")
        val ABOOK_SEEK_SEC = intPreferencesKey("abook_seek_sec")
        val ABOOK_SKIP_KEYWORDS = stringSetPreferencesKey("abook_skip_keywords")
        // 有声书离线字幕（ASR）
        val SUB_ENABLED = booleanPreferencesKey("sub_enabled")
        val SUB_MODEL_ID = stringPreferencesKey("sub_model_id")
        val SUB_LOOKAHEAD_SEC = intPreferencesKey("sub_lookahead_sec")
        val SUB_THREADS = intPreferencesKey("sub_threads")
        /** 线程数默认值从 2 提到 4 的一次性迁移标记。 */
        val SUB_THREADS_V2 = booleanPreferencesKey("sub_threads_v2")
        val SUB_SOURCE = stringPreferencesKey("sub_source")
        // 有声书多模态翻译（Gemma 4 / LiteRT-LM）
        val LLM_MODEL_ID = stringPreferencesKey("llm_model_id")
        val LLM_SOURCE = stringPreferencesKey("llm_source")
        val LLM_TARGET_AUDIO_SEC = intPreferencesKey("llm_target_audio_sec")
        val LLM_MAX_OUTPUT_TOKENS = intPreferencesKey("llm_max_output_tokens")
        val LLM_CONTEXT_TOKENS = intPreferencesKey("llm_context_tokens")
        val LLM_TEMPERATURE = floatPreferencesKey("llm_temperature")
        val LLM_USE_GPU = booleanPreferencesKey("llm_use_gpu")
        val LLM_TARGET_LANGUAGE = stringPreferencesKey("llm_target_language")
        /** 调试信息：诊断日志 + 播放页底部的模型 / 切片状态。 */
        val LLM_DEBUG_INFO = booleanPreferencesKey("llm_debug_info")
        /** 有声书提前翻译时间（秒）：后台预翻至少覆盖播放位置之后这么久。 */
        val LLM_PRE_TRANSLATE_SEC = intPreferencesKey("llm_pre_translate_sec")
        /** 点开翻译时暂停播放，直到当前一句翻译完成。 */
        val LLM_PAUSE_UNTIL_FIRST = booleanPreferencesKey("llm_pause_until_first")
        // AI 智能：在线模型配置、任务配置、本地模型 context 覆盖
        val AI_ONLINE_CONFIGS = stringPreferencesKey("ai_online_configs")
        val AI_TASKS = stringPreferencesKey("ai_tasks")
        /** 歌曲名翻译最大输出 token 默认值 1024 → 10000 的一次性迁移标记。 */
        val SONG_TRANSLATION_MAX_TOKENS_V2 = booleanPreferencesKey("song_translation_max_tokens_v2")
        val SONG_TRANSLATION_MAX_TOKENS_V3 = booleanPreferencesKey("song_translation_max_tokens_v3")
        /** 歌曲介绍最大输出 token 默认值 4000 → 100000 的一次性迁移标记。 */
        val SONG_INTRO_MAX_TOKENS_V2 = booleanPreferencesKey("song_intro_max_tokens_v2")
        /** 曲库翻译模式开关：跨页面、跨启动保持。 */
        val SONG_TRANSLATION_ENABLED = booleanPreferencesKey("song_translation_enabled")
        /** 局域网翻译缓存同步：和同一局域网里的其他设备互相补齐译文。 */
        val SONG_TRANSLATION_LAN_SYNC = booleanPreferencesKey("song_translation_lan_sync")
        val AI_LOCAL_CONTEXT = stringPreferencesKey("ai_local_context_tokens")
        val EEXPORT_USE_INTERNAL = booleanPreferencesKey("eexport_use_internal")
        val EEXPORT_INTERNAL_CODE = stringPreferencesKey("eexport_internal_code")
        val EEXPORT_ENGINE = stringPreferencesKey("eexport_engine")
        val EEXPORT_RATE = floatPreferencesKey("eexport_rate")
        val EEXPORT_PITCH = floatPreferencesKey("eexport_pitch")
        val EEXPORT_THREADS = intPreferencesKey("eexport_threads")
        val EEXPORT_ROOT = longPreferencesKey("eexport_root")
        val EEXPORT_OVERWRITE = booleanPreferencesKey("eexport_overwrite")
        val DOWNLOAD_REMOTE_ARTWORK = booleanPreferencesKey("download_remote_artwork")
        val CACHE_POLICIES = stringPreferencesKey("cache_policies")
    }

    val uiPrefs: Flow<UiPrefs> = context.dataStore.data.map { p ->
        UiPrefs(
            largeFontScale = (p[Keys.UI_LARGE_FONT_SCALE] ?: 1f).coerceIn(1f, 2f),
            hideStatusBarLandscape = p[Keys.UI_HIDE_STATUS_LANDSCAPE] ?: true,
        )
    }

    val audioPrefs: Flow<AudioPrefs> = context.dataStore.data.map { p ->
        AudioPrefs(
            eqEnabled = p[Keys.EQ_ENABLED] ?: false,
            eqPreset = p[Keys.EQ_PRESET] ?: -1,
            eqBands = p[Keys.EQ_BANDS]?.split(",")?.mapNotNull { it.toIntOrNull() } ?: emptyList(),
            bassBoost = p[Keys.BASS_BOOST] ?: 0,
            virtualizer = p[Keys.VIRTUALIZER] ?: 0,
            loudnessGain = p[Keys.LOUDNESS] ?: 0,
            replayGain = p[Keys.REPLAY_GAIN] ?: 0,
            dspMode = p[Keys.DSP_MODE] ?: DspMode.SYSTEM,
            dspGraphicBands = p[Keys.DSP_GRAPHIC]?.split(",")?.mapNotNull { it.toFloatOrNull() } ?: emptyList(),
            dspParametric = parseParametric(p[Keys.DSP_PARAMETRIC]),
            dspPreampDb = p[Keys.DSP_PREAMP] ?: 0f,
            dspBalance = p[Keys.DSP_BALANCE] ?: 0f,
            dspWidth = p[Keys.DSP_WIDTH] ?: 1f,
            dspCrossfeed = p[Keys.DSP_CROSSFEED] ?: 0f,
            dspLimiterEnabled = p[Keys.DSP_LIMITER] ?: false,
            dspLimiterCeilingDb = p[Keys.DSP_CEILING] ?: -0.3f,
            dspCompEnabled = p[Keys.DSP_COMP] ?: false,
            dspCompThreshDb = p[Keys.DSP_COMP_THRESH] ?: -18f,
            dspCompRatio = p[Keys.DSP_COMP_RATIO] ?: 2f,
            dspDriveMode = p[Keys.DSP_DRIVE_MODE] ?: DrivingMode.OFF,
            dspDriveTargetDb = p[Keys.DSP_DRIVE_TARGET] ?: -16f,
            dspDriveFloorOffsetDb = p[Keys.DSP_DRIVE_FLOOR_OFFSET] ?: -12f,
            dspDriveHoldSec = p[Keys.DSP_DRIVE_HOLD_SEC] ?: 5f,
            dspDriveBoostRateDb = p[Keys.DSP_DRIVE_BOOST_RATE] ?: 2f,
            dspDriveMaxBoostDb = p[Keys.DSP_DRIVE_MAX_BOOST] ?: 20f,
            dspDriveDownRateDb = p[Keys.DSP_DRIVE_DOWN_RATE] ?: 6f,
            dspDriveLookaheadSec = p[Keys.DSP_DRIVE_LOOKAHEAD_SEC] ?: 3f,
            dspDriveLookaheadDownRateDb = p[Keys.DSP_DRIVE_LOOKAHEAD_RATE] ?: 4f,
            dspDriveMicroLookaheadMs = p[Keys.DSP_DRIVE_MICRO_LOOKAHEAD] ?: 100f,
            dspDrivePeakCeilingDb = p[Keys.DSP_DRIVE_PEAK_CEILING] ?: -1f,
            dspDriveSilenceGateDb = p[Keys.DSP_DRIVE_SILENCE_GATE] ?: -55f,
            dspDriveBassCutRatio = p[Keys.DSP_DRIVE_BASS_CUT_RATIO] ?: 0.35f,
            dspDriveBassCutFreqHz = p[Keys.DSP_DRIVE_BASS_CUT_FREQ] ?: 150f,
            dspCompAttackMs = p[Keys.DSP_COMP_ATTACK] ?: 80f,
            dspCompReleaseMs = p[Keys.DSP_COMP_RELEASE] ?: 400f,
            dspCompKneeDb = p[Keys.DSP_COMP_KNEE] ?: 6f,
            dspCompMakeupDb = p[Keys.DSP_COMP_MAKEUP] ?: 0f,
            dspMakeupAuto = p[Keys.DSP_MAKEUP_AUTO] ?: true,
            dspConvEnabled = p[Keys.DSP_CONV] ?: false,
            dspConvIrPath = p[Keys.DSP_CONV_PATH].orEmpty(),
            dspConvIrName = p[Keys.DSP_CONV_NAME].orEmpty(),
            dspConvMakeupDb = p[Keys.DSP_CONV_MAKEUP] ?: 0f,
            dspGraphicLayout = p[Keys.DSP_GRAPHIC_LAYOUT] ?: 0,
            dspSaturation = p[Keys.DSP_SATURATION] ?: 0f,
            dspDelayLeftMs = p[Keys.DSP_DELAY_L] ?: 0f,
            dspDelayRightMs = p[Keys.DSP_DELAY_R] ?: 0f,
            dspTrimLeftDb = p[Keys.DSP_TRIM_L] ?: 0f,
            dspTrimRightDb = p[Keys.DSP_TRIM_R] ?: 0f,
            dspAutoHeadroom = p[Keys.DSP_AUTO_HEADROOM] ?: true,
            dspGraphicEnabled = p[Keys.DSP_GRAPHIC_EN] ?: false,
            dspParametricEnabled = p[Keys.DSP_PARAM_EN] ?: false,
            dspGainEnabled = p[Keys.DSP_GAIN_EN] ?: false,
            dspSpatialEnabled = p[Keys.DSP_SPATIAL_EN] ?: false,
            dspHarmEnabled = p[Keys.DSP_HARM_EN] ?: false,
            dspAlignEnabled = p[Keys.DSP_ALIGN_EN] ?: false,
            dspDriveLastMode = p[Keys.DSP_DRIVE_LAST] ?: DrivingMode.NATURAL,
            replayGainLast = p[Keys.RG_LAST] ?: 1,
            dspCorrLastId = p[Keys.DSP_CORR_LAST].orEmpty(),
        )
    }

    private fun parseParametric(s: String?): List<ParamBand> {
        if (s.isNullOrBlank()) return emptyList()
        return s.split(";").mapNotNull { entry ->
            val parts = entry.split(":")
            if (parts.size < 3) return@mapNotNull null
            val f = parts[0].toFloatOrNull() ?: return@mapNotNull null
            val g = parts[1].toFloatOrNull() ?: return@mapNotNull null
            val q = parts[2].toFloatOrNull() ?: return@mapNotNull null
            val t = parts.getOrNull(3)?.toIntOrNull() ?: BandType.PEAK
            ParamBand(f, g, q, t)
        }
    }

    val lrclibEnabled: Flow<Boolean> = context.dataStore.data.map { it[Keys.LRCLIB] ?: true }

    /** AirPlay 诊断日志开关（默认关，排查「有封面没声音」时手动打开）。 */
    val airPlayDebugLog: Flow<Boolean> = context.dataStore.data.map { it[Keys.AIRPLAY_DEBUG_LOG] ?: false }

    /** AirPlay 音频参数：固定缓冲、重传、PLC。 */
    val airPlayConfig: Flow<com.aurora.music.data.cast.receiver.airplay.AirPlayConfig> =
        context.dataStore.data.map { p ->
            com.aurora.music.data.cast.receiver.airplay.AirPlayConfig(
                bufferMs = p[Keys.AIRPLAY_BUFFER_MS]
                    ?: com.aurora.music.data.cast.receiver.airplay.AirPlayConfig.DEFAULT_BUFFER_MS,
                resendAuto = p[Keys.AIRPLAY_RESEND_AUTO] ?: true,
                resendWaitMs = p[Keys.AIRPLAY_RESEND_WAIT_MS]
                    ?: com.aurora.music.data.cast.receiver.airplay.AirPlayConfig.DEFAULT_RESEND_WAIT_MS,
                resendRetryMs = p[Keys.AIRPLAY_RESEND_RETRY_MS]
                    ?: com.aurora.music.data.cast.receiver.airplay.AirPlayConfig.DEFAULT_RESEND_RETRY_MS,
                resendMaxRetries = p[Keys.AIRPLAY_RESEND_MAX_RETRIES]
                    ?: com.aurora.music.data.cast.receiver.airplay.AirPlayConfig.DEFAULT_RESEND_MAX_RETRIES,
                plcEnabled = p[Keys.AIRPLAY_PLC_ENABLED] ?: true,
                plcMaxMs = p[Keys.AIRPLAY_PLC_MAX_MS]
                    ?: com.aurora.music.data.cast.receiver.airplay.AirPlayConfig.DEFAULT_PLC_MAX_MS,
            ).sanitized()
        }.distinctUntilChanged()

    val librarySource: Flow<LibrarySource> =
        context.dataStore.data.map { librarySourceOf(it[Keys.LIBRARY_SOURCE]) }.distinctUntilChanged()

    suspend fun setLibrarySource(v: LibrarySource) = context.dataStore.edit { it[Keys.LIBRARY_SOURCE] = v.name }

    val haptics: Flow<Boolean> = context.dataStore.data.map { it[Keys.HAPTICS] ?: false }

    val acoustIdKey: Flow<String> = context.dataStore.data.map { it[Keys.ACOUSTID_KEY] ?: "" }

    // distinctUntilChanged so a settings write doesnt re-fire and wipe a just-applied correction
    val eqBindings: Flow<List<EqBinding>> = context.dataStore.data.map { parseBindings(it[Keys.EQ_BINDINGS]) }.distinctUntilChanged()
    val autoEqAutoSwitch: Flow<Boolean> = context.dataStore.data.map { it[Keys.AUTOEQ_SWITCH] ?: false }.distinctUntilChanged()
    val activeEqProfile: Flow<String> = context.dataStore.data.map { it[Keys.AUTOEQ_PROFILE] ?: "" }

    // v0.5 correction profiles (128-band device correction)
    val correctionProfiles: Flow<List<CorrectionProfile>> = context.dataStore.data.map { p ->
        parseCorrections(p[Keys.CORRECTION_PROFILES])
    }.distinctUntilChanged()
    val activeCorrectionId: Flow<String> = context.dataStore.data.map { it[Keys.ACTIVE_CORRECTION] ?: "flat" }.distinctUntilChanged()
    // Correction frequency cutoffs in Hz, 0 = off. Outside the window the curve
    // holds the edge value (see applyCorrectionCutoffs).
    val correctionLowcutHz: Flow<Float> = context.dataStore.data.map { it[Keys.CORRECTION_LOWCUT] ?: 0f }.distinctUntilChanged()
    val correctionHighcutHz: Flow<Float> = context.dataStore.data.map { it[Keys.CORRECTION_HIGHCUT] ?: 0f }.distinctUntilChanged()
    suspend fun setCorrectionLowcutHz(v: Float) = context.dataStore.edit { it[Keys.CORRECTION_LOWCUT] = v.coerceAtLeast(0f) }
    suspend fun setCorrectionHighcutHz(v: Float) = context.dataStore.edit { it[Keys.CORRECTION_HIGHCUT] = v.coerceAtLeast(0f) }

    private fun parseCorrections(json: String?): List<CorrectionProfile> = runCatching {
        if (json.isNullOrBlank()) emptyList()
        else gson.fromJson<List<CorrectionProfile>>(json, object : TypeToken<List<CorrectionProfile>>() {}.type) ?: emptyList()
    }.getOrDefault(emptyList())

    suspend fun upsertCorrectionProfile(profile: CorrectionProfile) = context.dataStore.edit { p ->
        val cur = parseCorrections(p[Keys.CORRECTION_PROFILES]).filterNot { it.id == profile.id }
        p[Keys.CORRECTION_PROFILES] = gson.toJson(cur + profile)
    }

    suspend fun removeCorrectionProfile(id: String) = context.dataStore.edit { p ->
        if (id == "flat") return@edit
        p[Keys.CORRECTION_PROFILES] = gson.toJson(parseCorrections(p[Keys.CORRECTION_PROFILES]).filterNot { it.id == id })
        if (p[Keys.ACTIVE_CORRECTION] == id) p.remove(Keys.ACTIVE_CORRECTION)
    }

    suspend fun setActiveCorrectionId(id: String) = context.dataStore.edit { it[Keys.ACTIVE_CORRECTION] = id }

    // v0.5 audio profiles (whole-chain snapshots) + per-output mapping
    val audioProfiles: Flow<List<AudioProfile>> = context.dataStore.data.map { p ->
        runCatching {
            val json = p[Keys.AUDIO_PROFILES]
            if (json.isNullOrBlank()) emptyList()
            else gson.fromJson<List<AudioProfile>>(json, object : TypeToken<List<AudioProfile>>() {}.type) ?: emptyList()
        }.getOrDefault(emptyList())
    }.distinctUntilChanged()

    suspend fun upsertAudioProfile(profile: AudioProfile) = context.dataStore.edit { p ->
        val cur = runCatching {
            val json = p[Keys.AUDIO_PROFILES]
            if (json.isNullOrBlank()) emptyList<AudioProfile>()
            else gson.fromJson<List<AudioProfile>>(json, object : TypeToken<List<AudioProfile>>() {}.type) ?: emptyList()
        }.getOrDefault(emptyList()).filterNot { it.id == profile.id }
        p[Keys.AUDIO_PROFILES] = gson.toJson(cur + profile)
    }

    suspend fun removeAudioProfile(id: String) = context.dataStore.edit { p ->
        val cur = runCatching {
            val json = p[Keys.AUDIO_PROFILES]
            if (json.isNullOrBlank()) emptyList<AudioProfile>()
            else gson.fromJson<List<AudioProfile>>(json, object : TypeToken<List<AudioProfile>>() {}.type) ?: emptyList()
        }.getOrDefault(emptyList())
        p[Keys.AUDIO_PROFILES] = gson.toJson(cur.filterNot { it.id == id })
        val map = parseDeviceProfiles(p[Keys.DEVICE_PROFILES]).filterValues { it != id }
        p[Keys.DEVICE_PROFILES] = map.entries.joinToString(";") { "${it.key}:${it.value}" }
    }

    val deviceProfiles: Flow<Map<String, String>> = context.dataStore.data.map { parseDeviceProfiles(it[Keys.DEVICE_PROFILES]) }.distinctUntilChanged()

    private fun parseDeviceProfiles(s: String?): Map<String, String> {
        if (s.isNullOrBlank()) return emptyMap()
        return s.split(";").mapNotNull { e ->
            val kv = e.split(":", limit = 2)
            if (kv.size == 2 && kv[0].isNotBlank() && kv[1].isNotBlank()) kv[0] to kv[1] else null
        }.toMap()
    }

    suspend fun bindDeviceProfile(deviceKey: String, profileId: String) = context.dataStore.edit { p ->
        val map = parseDeviceProfiles(p[Keys.DEVICE_PROFILES]).toMutableMap()
        if (profileId.isBlank()) map.remove(deviceKey) else map[deviceKey] = profileId
        p[Keys.DEVICE_PROFILES] = map.entries.joinToString(";") { "${it.key}:${it.value}" }
    }

    private fun parseBindings(json: String?): List<EqBinding> = runCatching {
        if (json.isNullOrBlank()) emptyList()
        else gson.fromJson<List<EqBinding>>(json, object : TypeToken<List<EqBinding>>() {}.type) ?: emptyList()
    }.getOrDefault(emptyList())

    val pins: Flow<List<Pin>> = context.dataStore.data.map { p -> parsePins(p[Keys.PINS]) }

    private fun parsePins(json: String?): List<Pin> = runCatching {
        if (json.isNullOrBlank()) emptyList()
        else gson.fromJson<List<Pin>>(json, object : TypeToken<List<Pin>>() {}.type) ?: emptyList()
    }.getOrDefault(emptyList())

    // persisted locally because subsonic has no playlist-star
    val likedPlaylists: Flow<Set<String>> = context.dataStore.data.map { it[Keys.LIKED_PLAYLISTS] ?: emptySet() }

    val session: Flow<Session?> = context.dataStore.data.map { p ->
        val s = Session(
            server = p[Keys.SERVER].orEmpty(),
            username = p[Keys.USERNAME].orEmpty(),
            salt = p[Keys.SALT].orEmpty(),
            token = p[Keys.TOKEN].orEmpty(),
            type = runCatching { ServerType.valueOf(p[Keys.SERVER_TYPE] ?: "LOCAL") }.getOrDefault(ServerType.LOCAL),
            userId = p[Keys.USER_ID].orEmpty(),
            imageUrl = p[Keys.USER_IMAGE].orEmpty(),
        )
        if (s.isValid) s else null
    }

    val playbackPrefs: Flow<PlaybackPrefs> = context.dataStore.data.map { p ->
        PlaybackPrefs(
            skipSilence = p[Keys.SKIP_SILENCE] ?: false,
            crossfadeSec = p[Keys.CROSSFADE] ?: 0,
            gapless = p[Keys.GAPLESS] ?: true,
            defaultSpeed = p[Keys.DEFAULT_SPEED] ?: 1.0f,
            monoAudio = p[Keys.MONO] ?: false,
            preferHighRes = p[Keys.PREFER_HIRES] ?: false,
            bitPerfectUsb = p[Keys.BIT_PERFECT_USB] ?: false,
            independentOutput = p[Keys.INDEPENDENT_OUTPUT] ?: false,
        )
    }

    val sonicAutoAnalyze: Flow<Boolean> = context.dataStore.data.map { it[Keys.SONIC_AUTO_ANALYZE] ?: false }
    suspend fun setSonicAutoAnalyze(v: Boolean) = context.dataStore.edit { it[Keys.SONIC_AUTO_ANALYZE] = v }

    // off keeps artist names from ever leaving the device
    val artistEnrichment: Flow<Boolean> = context.dataStore.data.map { it[Keys.ARTIST_ENRICHMENT] ?: true }
    suspend fun setArtistEnrichment(v: Boolean) = context.dataStore.edit { it[Keys.ARTIST_ENRICHMENT] = v }

    /** 曲库翻译模式：开 = 界面出现元数据时懒翻译；关 = 只显示原文。 */
    val songTranslationEnabled: Flow<Boolean> =
        context.dataStore.data.map { it[Keys.SONG_TRANSLATION_ENABLED] ?: true }
            .distinctUntilChanged()
    suspend fun setSongTranslationEnabled(v: Boolean) =
        context.dataStore.edit { it[Keys.SONG_TRANSLATION_ENABLED] = v }

    val songTranslationLanSync: Flow<Boolean> =
        context.dataStore.data.map { it[Keys.SONG_TRANSLATION_LAN_SYNC] ?: true }
            .distinctUntilChanged()

    suspend fun setSongTranslationLanSync(v: Boolean) =
        context.dataStore.edit { it[Keys.SONG_TRANSLATION_LAN_SYNC] = v }

    val recentSearches: Flow<List<String>> = context.dataStore.data.map { parseStringList(it[Keys.RECENT_SEARCHES]) }

    private fun parseStringList(json: String?): List<String> = runCatching {
        if (json.isNullOrBlank()) emptyList()
        else gson.fromJson<List<String>>(json, object : TypeToken<List<String>>() {}.type) ?: emptyList()
    }.getOrDefault(emptyList())

    suspend fun addRecentSearch(query: String) {
        val q = query.trim()
        if (q.length < 2) return
        context.dataStore.edit { p ->
            val cur = parseStringList(p[Keys.RECENT_SEARCHES])
            val next = (listOf(q) + cur.filterNot { it.equals(q, ignoreCase = true) }).take(12)
            p[Keys.RECENT_SEARCHES] = gson.toJson(next)
        }
    }

    suspend fun removeRecentSearch(query: String) = context.dataStore.edit { p ->
        p[Keys.RECENT_SEARCHES] = gson.toJson(parseStringList(p[Keys.RECENT_SEARCHES]).filterNot { it.equals(query, ignoreCase = true) })
    }

    suspend fun clearRecentSearches() = context.dataStore.edit { it.remove(Keys.RECENT_SEARCHES) }

    suspend fun saveSession(session: Session) {
        context.dataStore.edit { p ->
            p[Keys.SERVER] = session.server
            p[Keys.USERNAME] = session.username
            p[Keys.SALT] = session.salt
            p[Keys.TOKEN] = session.token
            p[Keys.SERVER_TYPE] = session.type.name
            p[Keys.USER_ID] = session.userId
            p[Keys.USER_IMAGE] = session.imageUrl
        }
    }

    suspend fun clearSession() {
        context.dataStore.edit { p ->
            p.remove(Keys.SERVER); p.remove(Keys.USERNAME); p.remove(Keys.SALT); p.remove(Keys.TOKEN)
            p.remove(Keys.SERVER_TYPE); p.remove(Keys.USER_ID); p.remove(Keys.USER_IMAGE)
        }
    }

    suspend fun setSkipSilence(v: Boolean) = context.dataStore.edit { it[Keys.SKIP_SILENCE] = v }
    suspend fun setCrossfade(sec: Int) = context.dataStore.edit { it[Keys.CROSSFADE] = sec }
    suspend fun setGapless(v: Boolean) = context.dataStore.edit { it[Keys.GAPLESS] = v }
    suspend fun setDefaultSpeed(v: Float) = context.dataStore.edit { it[Keys.DEFAULT_SPEED] = v }
    suspend fun setMono(v: Boolean) = context.dataStore.edit { it[Keys.MONO] = v }
    suspend fun setPreferHighRes(v: Boolean) = context.dataStore.edit { it[Keys.PREFER_HIRES] = v }
    suspend fun setBitPerfectUsb(v: Boolean) = context.dataStore.edit { it[Keys.BIT_PERFECT_USB] = v }
    suspend fun setIndependentOutput(v: Boolean) = context.dataStore.edit { it[Keys.INDEPENDENT_OUTPUT] = v }
    suspend fun setLrclibEnabled(v: Boolean) = context.dataStore.edit { it[Keys.LRCLIB] = v }
    suspend fun setAirPlayDebugLog(v: Boolean) = context.dataStore.edit { it[Keys.AIRPLAY_DEBUG_LOG] = v }

    suspend fun setAirPlayConfig(config: com.aurora.music.data.cast.receiver.airplay.AirPlayConfig) {
        val c = config.sanitized()
        context.dataStore.edit { p ->
            p[Keys.AIRPLAY_BUFFER_MS] = c.bufferMs
            p[Keys.AIRPLAY_RESEND_AUTO] = c.resendAuto
            p[Keys.AIRPLAY_RESEND_WAIT_MS] = c.resendWaitMs
            p[Keys.AIRPLAY_RESEND_RETRY_MS] = c.resendRetryMs
            p[Keys.AIRPLAY_RESEND_MAX_RETRIES] = c.resendMaxRetries
            p[Keys.AIRPLAY_PLC_ENABLED] = c.plcEnabled
            p[Keys.AIRPLAY_PLC_MAX_MS] = c.plcMaxMs
        }
    }
    suspend fun setHaptics(v: Boolean) = context.dataStore.edit { it[Keys.HAPTICS] = v }
    suspend fun setAcoustIdKey(v: String) = context.dataStore.edit { it[Keys.ACOUSTID_KEY] = v.trim() }
    suspend fun setAutoEqAutoSwitch(v: Boolean) = context.dataStore.edit { it[Keys.AUTOEQ_SWITCH] = v }
    suspend fun setActiveEqProfile(name: String) = context.dataStore.edit { it[Keys.AUTOEQ_PROFILE] = name }

    suspend fun upsertEqBinding(binding: EqBinding) = context.dataStore.edit { p ->
        val cur = parseBindings(p[Keys.EQ_BINDINGS]).filterNot { it.deviceKey == binding.deviceKey }
        p[Keys.EQ_BINDINGS] = gson.toJson(cur + binding)
    }

    suspend fun removeEqBinding(deviceKey: String) = context.dataStore.edit { p ->
        p[Keys.EQ_BINDINGS] = gson.toJson(parseBindings(p[Keys.EQ_BINDINGS]).filterNot { it.deviceKey == deviceKey })
    }

    suspend fun togglePin(pin: Pin) = context.dataStore.edit { p ->
        val cur = parsePins(p[Keys.PINS])
        fun same(x: Pin) = x.id == pin.id && x.kind == pin.kind && x.serverId == pin.serverId
        val next = if (cur.any(::same)) cur.filterNot(::same) else cur + pin
        p[Keys.PINS] = gson.toJson(next)
    }

    suspend fun setPlaylistLiked(id: String, liked: Boolean) = context.dataStore.edit { p ->
        val set = (p[Keys.LIKED_PLAYLISTS] ?: emptySet()).toMutableSet()
        if (liked) set.add(id) else set.remove(id)
        p[Keys.LIKED_PLAYLISTS] = set
    }

    suspend fun setEqEnabled(v: Boolean) = context.dataStore.edit { it[Keys.EQ_ENABLED] = v }
    suspend fun setEqPreset(v: Int) = context.dataStore.edit { it[Keys.EQ_PRESET] = v }
    suspend fun setEqBands(v: List<Int>) = context.dataStore.edit { it[Keys.EQ_BANDS] = v.joinToString(",") }
    suspend fun setBassBoost(v: Int) = context.dataStore.edit { it[Keys.BASS_BOOST] = v }
    suspend fun setVirtualizer(v: Int) = context.dataStore.edit { it[Keys.VIRTUALIZER] = v }
    suspend fun setLoudness(v: Int) = context.dataStore.edit { it[Keys.LOUDNESS] = v }
    suspend fun setReplayGain(v: Int) = context.dataStore.edit { it[Keys.REPLAY_GAIN] = v }

    suspend fun setDspMode(v: Int) = context.dataStore.edit { it[Keys.DSP_MODE] = v }
    suspend fun setDspGraphicBands(v: List<Float>) = context.dataStore.edit { it[Keys.DSP_GRAPHIC] = v.joinToString(",") }
    suspend fun setDspParametric(v: List<ParamBand>) = context.dataStore.edit {
        it[Keys.DSP_PARAMETRIC] = v.joinToString(";") { b -> "${b.freqHz}:${b.gainDb}:${b.q}:${b.type}" }
    }
    suspend fun setDspPreamp(v: Float) = context.dataStore.edit { it[Keys.DSP_PREAMP] = v }
    suspend fun setDspBalance(v: Float) = context.dataStore.edit { it[Keys.DSP_BALANCE] = v }
    suspend fun setDspWidth(v: Float) = context.dataStore.edit { it[Keys.DSP_WIDTH] = v }
    suspend fun setDspCrossfeed(v: Float) = context.dataStore.edit { it[Keys.DSP_CROSSFEED] = v }
    suspend fun setDspLimiterEnabled(v: Boolean) = context.dataStore.edit { it[Keys.DSP_LIMITER] = v }
    suspend fun setDspCeiling(v: Float) = context.dataStore.edit { it[Keys.DSP_CEILING] = v }
    suspend fun setDspCompEnabled(v: Boolean) = context.dataStore.edit { it[Keys.DSP_COMP] = v }
    suspend fun setDspCompThresh(v: Float) = context.dataStore.edit { it[Keys.DSP_COMP_THRESH] = v }
    suspend fun setDspCompRatio(v: Float) = context.dataStore.edit { it[Keys.DSP_COMP_RATIO] = v }
    suspend fun setDspDriveMode(v: Int) = context.dataStore.edit { it[Keys.DSP_DRIVE_MODE] = v }
    suspend fun setDspDriveTarget(v: Float) = context.dataStore.edit { it[Keys.DSP_DRIVE_TARGET] = v }
    suspend fun setDspDriveFloorOffset(v: Float) = context.dataStore.edit { it[Keys.DSP_DRIVE_FLOOR_OFFSET] = v }
    suspend fun setDspDriveHoldSec(v: Float) = context.dataStore.edit { it[Keys.DSP_DRIVE_HOLD_SEC] = v }
    suspend fun setDspDriveBoostRate(v: Float) = context.dataStore.edit { it[Keys.DSP_DRIVE_BOOST_RATE] = v }
    suspend fun setDspDriveMaxBoost(v: Float) = context.dataStore.edit { it[Keys.DSP_DRIVE_MAX_BOOST] = v }
    suspend fun setDspDriveDownRate(v: Float) = context.dataStore.edit { it[Keys.DSP_DRIVE_DOWN_RATE] = v }
    suspend fun setDspDriveLookaheadSec(v: Float) = context.dataStore.edit { it[Keys.DSP_DRIVE_LOOKAHEAD_SEC] = v }
    suspend fun setDspDriveLookaheadDownRate(v: Float) = context.dataStore.edit { it[Keys.DSP_DRIVE_LOOKAHEAD_RATE] = v }
    suspend fun setDspDriveMicroLookaheadMs(v: Float) = context.dataStore.edit { it[Keys.DSP_DRIVE_MICRO_LOOKAHEAD] = v }
    suspend fun setDspDrivePeakCeiling(v: Float) = context.dataStore.edit { it[Keys.DSP_DRIVE_PEAK_CEILING] = v }
    suspend fun setDspDriveSilenceGate(v: Float) = context.dataStore.edit { it[Keys.DSP_DRIVE_SILENCE_GATE] = v }
    suspend fun setDspDriveBassCutRatio(v: Float) = context.dataStore.edit { it[Keys.DSP_DRIVE_BASS_CUT_RATIO] = v }
    suspend fun setDspDriveBassCutFreq(v: Float) = context.dataStore.edit { it[Keys.DSP_DRIVE_BASS_CUT_FREQ] = v }
    suspend fun setDspCompAttack(v: Float) = context.dataStore.edit { it[Keys.DSP_COMP_ATTACK] = v }
    suspend fun setDspCompRelease(v: Float) = context.dataStore.edit { it[Keys.DSP_COMP_RELEASE] = v }
    suspend fun setDspCompKnee(v: Float) = context.dataStore.edit { it[Keys.DSP_COMP_KNEE] = v }
    suspend fun setDspCompMakeup(v: Float) = context.dataStore.edit { it[Keys.DSP_COMP_MAKEUP] = v }
    suspend fun setDspMakeupAuto(v: Boolean) = context.dataStore.edit { it[Keys.DSP_MAKEUP_AUTO] = v }
    suspend fun setDspConvEnabled(v: Boolean) = context.dataStore.edit { it[Keys.DSP_CONV] = v }
    suspend fun setDspConvMakeup(v: Float) = context.dataStore.edit { it[Keys.DSP_CONV_MAKEUP] = v }
    suspend fun setDspConvIr(path: String, name: String) = context.dataStore.edit {
        it[Keys.DSP_CONV_PATH] = path; it[Keys.DSP_CONV_NAME] = name
    }
    suspend fun setDspGraphicLayout(v: Int) = context.dataStore.edit { it[Keys.DSP_GRAPHIC_LAYOUT] = v }
    suspend fun setDspSaturation(v: Float) = context.dataStore.edit { it[Keys.DSP_SATURATION] = v }
    suspend fun setDspDelayLeft(v: Float) = context.dataStore.edit { it[Keys.DSP_DELAY_L] = v }
    suspend fun setDspDelayRight(v: Float) = context.dataStore.edit { it[Keys.DSP_DELAY_R] = v }
    suspend fun setDspTrimLeft(v: Float) = context.dataStore.edit { it[Keys.DSP_TRIM_L] = v }
    suspend fun setDspTrimRight(v: Float) = context.dataStore.edit { it[Keys.DSP_TRIM_R] = v }
    suspend fun setDspAutoHeadroom(v: Boolean) = context.dataStore.edit { it[Keys.DSP_AUTO_HEADROOM] = v }
    suspend fun setDspGraphicEnabled(v: Boolean) = context.dataStore.edit { it[Keys.DSP_GRAPHIC_EN] = v }
    suspend fun setDspParametricEnabled(v: Boolean) = context.dataStore.edit { it[Keys.DSP_PARAM_EN] = v }
    suspend fun setDspGainEnabled(v: Boolean) = context.dataStore.edit { it[Keys.DSP_GAIN_EN] = v }
    suspend fun setDspSpatialEnabled(v: Boolean) = context.dataStore.edit { it[Keys.DSP_SPATIAL_EN] = v }
    suspend fun setDspHarmEnabled(v: Boolean) = context.dataStore.edit { it[Keys.DSP_HARM_EN] = v }
    suspend fun setDspAlignEnabled(v: Boolean) = context.dataStore.edit { it[Keys.DSP_ALIGN_EN] = v }
    suspend fun setDspDriveLastMode(v: Int) = context.dataStore.edit { it[Keys.DSP_DRIVE_LAST] = v }

    /**
     * 播放页旋钮只切换开关：开 → 关（记住档位），关 → 上次档位（默认 Natural）。
     * 档位本身由设置页决定，这里不再循环档位。
     */
    suspend fun toggleDspDriveMode() = context.dataStore.edit { p ->
        val cur = p[Keys.DSP_DRIVE_MODE] ?: DrivingMode.OFF
        if (cur == DrivingMode.OFF) {
            p[Keys.DSP_DRIVE_MODE] =
                p[Keys.DSP_DRIVE_LAST]?.takeIf { it != DrivingMode.OFF } ?: DrivingMode.NATURAL
        } else {
            p[Keys.DSP_DRIVE_LAST] = cur
            p[Keys.DSP_DRIVE_MODE] = DrivingMode.OFF
        }
    }
    suspend fun setReplayGainLast(v: Int) = context.dataStore.edit { it[Keys.RG_LAST] = v }
    suspend fun setDspCorrLastId(v: String) = context.dataStore.edit { it[Keys.DSP_CORR_LAST] = v }

    suspend fun setLargeFontScale(v: Float) = context.dataStore.edit { it[Keys.UI_LARGE_FONT_SCALE] = v.coerceIn(1f, 2f) }
    suspend fun setHideStatusBarLandscape(v: Boolean) = context.dataStore.edit { it[Keys.UI_HIDE_STATUS_LANDSCAPE] = v }

    val floatingPrefs: Flow<FloatingPrefs> = context.dataStore.data.map { p ->
        FloatingPrefs(
            enabled = p[Keys.FLOAT_ENABLED] ?: true,
            pinchZoom = p[Keys.FLOAT_PINCH] ?: true,
            sizeDp = (p[Keys.FLOAT_SIZE] ?: 280f).coerceIn(FloatingPrefs.MIN_SIZE_DP, 1200f),
            posX = p[Keys.FLOAT_X] ?: FloatingPrefs.UNPLACED,
            posY = p[Keys.FLOAT_Y] ?: FloatingPrefs.UNPLACED,
        )
    }.distinctUntilChanged()

    suspend fun setFloatingEnabled(v: Boolean) = context.dataStore.edit { it[Keys.FLOAT_ENABLED] = v }
    suspend fun setFloatingPinch(v: Boolean) = context.dataStore.edit { it[Keys.FLOAT_PINCH] = v }
    suspend fun setFloatingSize(v: Float) = context.dataStore.edit {
        it[Keys.FLOAT_SIZE] = v.coerceIn(FloatingPrefs.MIN_SIZE_DP, 1200f)
    }
    suspend fun setFloatingPosition(x: Int, y: Int) = context.dataStore.edit {
        it[Keys.FLOAT_X] = x; it[Keys.FLOAT_Y] = y
    }

    val songIntroPrefs: Flow<SongIntroPrefs> = context.dataStore.data.map { p ->
        val outputSpec = p[Keys.INTRO_OUTPUT_SPEC_PROMPT].takeIf { !it.isNullOrBlank() } ?: DEFAULT_SONG_INTRO_OUTPUT_SPEC
        val composition = p[Keys.INTRO_COMPOSITION_PROMPT].takeIf { !it.isNullOrBlank() } ?: DEFAULT_SONG_INTRO_COMPOSITION_PROMPT
        val movement = p[Keys.INTRO_MOVEMENT_PROMPT].takeIf { !it.isNullOrBlank() } ?: DEFAULT_SONG_INTRO_MOVEMENT_PROMPT
        SongIntroPrefs(
            llmEndpoint = p[Keys.INTRO_ENDPOINT].orEmpty(),
            llmApiKey = p[Keys.INTRO_API_KEY].orEmpty(),
            llmModel = p[Keys.INTRO_MODEL].orEmpty(),
            outputSpecPrompt = outputSpec,
            compositionPrompt = composition,
            movementPrompt = movement,
            promptCustomized = outputSpec != DEFAULT_SONG_INTRO_OUTPUT_SPEC ||
                composition != DEFAULT_SONG_INTRO_COMPOSITION_PROMPT ||
                movement != DEFAULT_SONG_INTRO_MOVEMENT_PROMPT,
            ttsRate = (p[Keys.INTRO_TTS_RATE] ?: 1.0f).coerceIn(0.5f, 2.0f),
            ttsVoice = p[Keys.INTRO_TTS_VOICE].orEmpty(),
            ttsEngine = p[Keys.INTRO_TTS_ENGINE].orEmpty(),
            ttsPitch = (p[Keys.INTRO_TTS_PITCH] ?: 1.0f).coerceIn(0.5f, 2.0f),
            briefMinorIntro = p[Keys.INTRO_BRIEF_MINOR] ?: true,
            cacheEnabled = p[Keys.INTRO_CACHE_ENABLED] ?: true,
            autoIntroOnManualSkip = p[Keys.INTRO_AUTO_ON_MANUAL_SKIP] ?: true,
            repeatIntervalMinutes = resolveIntroRepeatIntervalMinutes(p[Keys.INTRO_REPEAT_INTERVAL_MINUTES]),
            prefetchLeadSec = (p[Keys.INTRO_PREFETCH_LEAD_SEC] ?: 60).coerceIn(15, 120),
            coldStartMode = IntroColdStartMode.fromDbValue(p[Keys.INTRO_COLD_START_MODE]),
        )
    }.distinctUntilChanged()

    val appleMusicIntroEnabled: Flow<Boolean> = context.dataStore.data
        .map { it[Keys.APPLE_MUSIC_INTRO] ?: false }
        .distinctUntilChanged()

    suspend fun setAppleMusicIntroEnabled(enabled: Boolean) = context.dataStore.edit {
        it[Keys.APPLE_MUSIC_INTRO] = enabled
    }

    /** 介绍常开（? ON）是否保持：跨进程重启持久化。 */
    val introAlwaysOn: Flow<Boolean> = context.dataStore.data
        .map { it[Keys.INTRO_ALWAYS_ON] ?: false }
        .distinctUntilChanged()

    /** 已经播报过详细作品解说的作品键（albumKey + major title），跨重启保留。 */
    val introAnnouncedCompositions: Flow<Set<MajorKey>> = context.dataStore.data
        .map { p ->
            (p[Keys.INTRO_ANNOUNCED_COMPOSITIONS] ?: emptySet())
                .mapNotNull { decodeMajorKeyForStore(it) }
                .toSet()
        }
        .distinctUntilChanged()

    /**
     * 统一 TTS 设置（电子书听书与歌曲介绍共用，两处设置页都是修改入口）：
     * 沿用 intro_tts_* 四键；engine 缺省 = 内置（与电子书旧默认一致），
     * 老用户显式选过系统默认（""）或指定包名不受影响。
     */
    val unifiedTts: Flow<UnifiedTtsPrefs> = context.dataStore.data.map { p ->
        UnifiedTtsPrefs(
            engine = p[Keys.INTRO_TTS_ENGINE] ?: TTS_ENGINE_INTERNAL,
            voice = p[Keys.INTRO_TTS_VOICE].orEmpty(),
            rate = (p[Keys.INTRO_TTS_RATE] ?: 1f).coerceIn(0.5f, 2f),
            pitch = (p[Keys.INTRO_TTS_PITCH] ?: 1f).coerceIn(0.5f, 2f),
            volume = (p[Keys.INTRO_TTS_VOLUME] ?: 1f).coerceIn(0.2f, 2f),
            duckOthers = p[Keys.EBOOK_DUCK_OTHERS] ?: false,
            ownMusicLevel = (p[Keys.EBOOK_MUSIC_LEVEL] ?: 0.2f).coerceIn(0.05f, 1f),
        )
    }.distinctUntilChanged()

    /** 电子书旧 TTS 设置一次性迁入统一设置（仅统一侧全新且旧侧改过时搬，之后不再动）。 */
    suspend fun migrateEbookTts(mapped: UnifiedTtsPrefs, customized: Boolean) {
        if (context.dataStore.data.first()[Keys.INTRO_TTS_MIGRATED] == true) return
        val cur = unifiedTts.first()
        val curDefault = cur.engine == TTS_ENGINE_INTERNAL && cur.voice.isBlank() &&
            cur.rate == 1f && cur.pitch == 1f && cur.volume == 1f &&
            !cur.duckOthers && cur.ownMusicLevel == 0.2f
        if (curDefault && customized) {
            context.dataStore.edit {
                it[Keys.INTRO_TTS_ENGINE] = mapped.engine
                it[Keys.INTRO_TTS_VOICE] = mapped.voice
                it[Keys.INTRO_TTS_RATE] = mapped.rate
                it[Keys.INTRO_TTS_PITCH] = mapped.pitch
            }
        }
        context.dataStore.edit { it[Keys.INTRO_TTS_MIGRATED] = true }
    }

    suspend fun setIntroEndpoint(v: String) = context.dataStore.edit { it[Keys.INTRO_ENDPOINT] = v.trim().trimEnd('/') }
    suspend fun setIntroApiKey(v: String) = context.dataStore.edit { it[Keys.INTRO_API_KEY] = v.trim() }
    suspend fun setIntroModel(v: String) = context.dataStore.edit { it[Keys.INTRO_MODEL] = v.trim() }
    suspend fun setIntroOutputSpecPrompt(v: String) = context.dataStore.edit { it[Keys.INTRO_OUTPUT_SPEC_PROMPT] = v }
    suspend fun setIntroCompositionPrompt(v: String) = context.dataStore.edit { it[Keys.INTRO_COMPOSITION_PROMPT] = v }
    suspend fun setIntroMovementPrompt(v: String) = context.dataStore.edit { it[Keys.INTRO_MOVEMENT_PROMPT] = v }
    suspend fun setIntroTtsRate(v: Float) = context.dataStore.edit { it[Keys.INTRO_TTS_RATE] = v.coerceIn(0.5f, 2.0f) }
    suspend fun setIntroTtsVoice(v: String) = context.dataStore.edit { it[Keys.INTRO_TTS_VOICE] = v.trim() }
    suspend fun setIntroTtsEngine(v: String) = context.dataStore.edit { it[Keys.INTRO_TTS_ENGINE] = v.trim() }
    suspend fun setIntroTtsPitch(v: Float) = context.dataStore.edit { it[Keys.INTRO_TTS_PITCH] = v.coerceIn(0.5f, 2.0f) }
    suspend fun setIntroBriefMinor(v: Boolean) = context.dataStore.edit { it[Keys.INTRO_BRIEF_MINOR] = v }
    suspend fun setIntroCacheEnabled(v: Boolean) = context.dataStore.edit { it[Keys.INTRO_CACHE_ENABLED] = v }

    val introLanSync: Flow<Boolean> =
        context.dataStore.data.map { it[Keys.INTRO_LAN_SYNC] ?: true }
            .distinctUntilChanged()

    suspend fun setIntroLanSync(v: Boolean) =
        context.dataStore.edit { it[Keys.INTRO_LAN_SYNC] = v }
    suspend fun setIntroAutoOnManualSkip(v: Boolean) = context.dataStore.edit { it[Keys.INTRO_AUTO_ON_MANUAL_SKIP] = v }
    suspend fun setIntroColdStartMode(v: IntroColdStartMode) = context.dataStore.edit { it[Keys.INTRO_COLD_START_MODE] = v.dbValue }
    suspend fun markIntroCompositionAnnounced(key: MajorKey) = context.dataStore.edit {
        it[Keys.INTRO_ANNOUNCED_COMPOSITIONS] =
            (it[Keys.INTRO_ANNOUNCED_COMPOSITIONS] ?: emptySet()) + key.encodeForStore()
    }
    suspend fun clearIntroAnnouncedCompositions() = context.dataStore.edit {
        it.remove(Keys.INTRO_ANNOUNCED_COMPOSITIONS)
    }
    suspend fun setIntroAlwaysOn(v: Boolean) = context.dataStore.edit { it[Keys.INTRO_ALWAYS_ON] = v }
    suspend fun setIntroRepeatIntervalMinutes(minutes: Int) = context.dataStore.edit {
        it[Keys.INTRO_REPEAT_INTERVAL_MINUTES] = resolveIntroRepeatIntervalMinutes(minutes)
    }
    suspend fun setIntroPrefetchLeadSec(v: Int) = context.dataStore.edit {
        it[Keys.INTRO_PREFETCH_LEAD_SEC] = v.coerceIn(15, 120)
    }
    suspend fun setTtsVolume(v: Float) = context.dataStore.edit { it[Keys.INTRO_TTS_VOLUME] = v.coerceIn(0.2f, 2.0f) }
    suspend fun setDuckOthers(v: Boolean) = context.dataStore.edit { it[Keys.EBOOK_DUCK_OTHERS] = v }
    suspend fun setOwnMusicLevel(v: Float) = context.dataStore.edit { it[Keys.EBOOK_MUSIC_LEVEL] = v.coerceIn(0.05f, 1.0f) }

    // ---- 有声书设置（设置 → 有声书设置大类，全局） ----

    data class AudiobookPrefs(
        /** 允许其他应用同时播放音乐（丢掉独占焦点，互不暂停） */
        val allowMix: Boolean = false,
        /** 共存时压低站外音量（MAY_DUCK 焦点；仅 allowMix 开时生效） */
        val duckOthers: Boolean = true,
        /** 快进/快退步长秒（5..120，step 5） */
        val seekSec: Int = 30,
        /** 跳过章节关键字（章节名包含任一即剔除） */
        val skipKeywords: Set<String> = setOf("目录", "版权", "注释", "参考"),
    )

    val audiobookPrefs: Flow<AudiobookPrefs> = context.dataStore.data.map { p ->
        AudiobookPrefs(
            allowMix = p[Keys.ABOOK_ALLOW_MIX] ?: false,
            duckOthers = p[Keys.ABOOK_DUCK_OTHERS] ?: true,
            seekSec = (p[Keys.ABOOK_SEEK_SEC] ?: 30).coerceIn(5, 120),
            skipKeywords = (p[Keys.ABOOK_SKIP_KEYWORDS] ?: setOf("目录", "版权", "注释", "参考"))
                .map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
        )
    }.distinctUntilChanged()

    suspend fun setAbookAllowMix(v: Boolean) = context.dataStore.edit { it[Keys.ABOOK_ALLOW_MIX] = v }
    suspend fun setAbookDuckOthers(v: Boolean) = context.dataStore.edit { it[Keys.ABOOK_DUCK_OTHERS] = v }
    suspend fun setAbookSeekSec(v: Int) = context.dataStore.edit { it[Keys.ABOOK_SEEK_SEC] = v.coerceIn(5, 120) }
    suspend fun setAbookSkipKeywords(v: Set<String>) = context.dataStore.edit {
        it[Keys.ABOOK_SKIP_KEYWORDS] = v.map { s -> s.trim() }.filter { s -> s.isNotEmpty() }.toSet()
    }

    // ---- 有声书离线字幕（ASR，权重按需下载） ----

    data class SubtitlePrefs(
        /** 播放页是否提供字幕（关掉则隐藏字幕键，同时停止后台转写） */
        val enabled: Boolean = true,
        /** 当前使用的模型 id；空 = 自动取第一个已安装的 */
        val modelId: String = "",
        /** 提前识别量（秒）：字幕始终领先播放位置这么多 */
        val lookAheadSec: Int = 60,
        /** 推理线程数 */
        val threads: Int = 4,
        /** 下载源（mirror / hf） */
        val source: String = "mirror",
    )

    val subtitlePrefs: Flow<SubtitlePrefs> = context.dataStore.data.map { p ->
        SubtitlePrefs(
            enabled = p[Keys.SUB_ENABLED] ?: true,
            modelId = p[Keys.SUB_MODEL_ID] ?: "",
            lookAheadSec = (p[Keys.SUB_LOOKAHEAD_SEC] ?: 60).coerceIn(20, 300),
            threads = (p[Keys.SUB_THREADS] ?: 4).coerceIn(1, 6),
            source = p[Keys.SUB_SOURCE] ?: "mirror",
        )
    }.distinctUntilChanged()

    suspend fun setSubtitleEnabled(v: Boolean) = context.dataStore.edit { it[Keys.SUB_ENABLED] = v }
    suspend fun setSubtitleModelId(v: String) = context.dataStore.edit { it[Keys.SUB_MODEL_ID] = v.trim() }
    suspend fun setSubtitleLookAhead(v: Int) = context.dataStore.edit { it[Keys.SUB_LOOKAHEAD_SEC] = v.coerceIn(20, 300) }
    suspend fun setSubtitleThreads(v: Int) = context.dataStore.edit { it[Keys.SUB_THREADS] = v.coerceIn(1, 6) }

    /**
     * 识别线程默认值 2 → 4。只在用户没主动改过（存的还是旧默认 2）时搬一次，
     * 同时把 AI 任务 JSON 里那份一起改掉，否则 applyTaskDto 会用旧值盖回去。
     */
    suspend fun migrateSubtitleThreads() {
        val p = context.dataStore.data.first()
        if (p[Keys.SUB_THREADS_V2] == true) return
        if (p[Keys.SUB_THREADS] == 2) {
            context.dataStore.edit { it[Keys.SUB_THREADS] = 4 }
        }
        val task = aiTasks.first()[AiTaskId.AUDIOBOOK_SUBTITLE]
        if (task != null && task.threads == 2) {
            setAiTask(AiTaskId.AUDIOBOOK_SUBTITLE, task.copy(threads = 4))
        }
        context.dataStore.edit { it[Keys.SUB_THREADS_V2] = true }
    }
    suspend fun setSubtitleSource(v: String) = context.dataStore.edit { it[Keys.SUB_SOURCE] = v.trim() }

    /**
     * 歌曲名翻译最大输出 token 默认值 1024 → 100000。只在用户没主动改过
     * （存的还是旧默认 1024）时搬一次；改过其它值的不动。
     */
    suspend fun migrateSongTranslationMaxTokens() {
        val p = context.dataStore.data.first()
        if (p[Keys.SONG_TRANSLATION_MAX_TOKENS_V2] == true) return
        val task = aiTasks.first()[AiTaskId.SONG_NAME_TRANSLATION]
        if (task != null && task.maxTokens == 1024) {
            setAiTask(AiTaskId.SONG_NAME_TRANSLATION, task.copy(maxTokens = MAX_OUTPUT_TOKENS_LIMIT))
        }
        context.dataStore.edit { it[Keys.SONG_TRANSLATION_MAX_TOKENS_V2] = true }
    }

    /**
     * 歌曲名翻译最大输出 token 默认值 10000 → 100000（上一版默认值）。
     * 只搬存的还是旧默认 10000 的条目；用户改过其它值的不动。
     */
    suspend fun migrateSongTranslationMaxTokensV3() {
        val p = context.dataStore.data.first()
        if (p[Keys.SONG_TRANSLATION_MAX_TOKENS_V3] == true) return
        val task = aiTasks.first()[AiTaskId.SONG_NAME_TRANSLATION]
        if (task != null && task.maxTokens == 10_000) {
            setAiTask(AiTaskId.SONG_NAME_TRANSLATION, task.copy(maxTokens = MAX_OUTPUT_TOKENS_LIMIT))
        }
        context.dataStore.edit { it[Keys.SONG_TRANSLATION_MAX_TOKENS_V3] = true }
    }

    /**
     * 歌曲介绍最大输出 token 默认值 4000 → 100000（支持整部百乐章套曲一次输出）。
     * 只在存的还是旧默认（4000 或 1024）时迁移一次；用户改过其它值的不动。
     */
    suspend fun migrateSongIntroMaxTokens() {
        val p = context.dataStore.data.first()
        if (p[Keys.SONG_INTRO_MAX_TOKENS_V2] == true) return
        val task = aiTasks.first()[AiTaskId.SONG_INTRO]
        if (task != null && (task.maxTokens == 4000 || task.maxTokens == 1024)) {
            setAiTask(AiTaskId.SONG_INTRO, task.copy(maxTokens = MAX_OUTPUT_TOKENS_LIMIT))
        }
        context.dataStore.edit { it[Keys.SONG_INTRO_MAX_TOKENS_V2] = true }
    }

    // ---- 有声书多模态翻译（Gemma 4 音频输入） ----

    data class MultimodalPrefs(
        /** 当前激活的模型 id；空 = 自动取第一个已安装的 */
        val modelId: String = "",
        /** 下载源（mirror / hf） */
        val source: String = "mirror",
        /** 目标翻译时长（秒）：把 VAD 片段尽量拼到这么长，最大 30（Gemma 音频上限） */
        val targetAudioSec: Int = 30,
        /** 单段译文最大输出 token */
        val maxOutputTokens: Int = 20_000,
        /** 模型上下文长度 */
        val contextTokens: Int = 8192,
        /** 采样温度：翻译任务用低温 */
        val temperature: Float = 0.3f,
        /** 优先 GPU；GPU 崩溃会留下标记，下次自动降级 CPU */
        val useGpu: Boolean = true,
        /** 翻译目标语言 */
        val targetLanguage: String = "简体中文",
        /** 提前翻译时间（秒）：后台预翻尽量覆盖播放位置之后这么久（20–120，默认 40） */
        val preTranslateSec: Int = 40,
        /** 点开翻译时暂停播放，直到播放位置所在的那一句翻译完成（默认开） */
        val pauseUntilFirst: Boolean = true,
    )

    val multimodalPrefs: Flow<MultimodalPrefs> = context.dataStore.data.map { p ->
        MultimodalPrefs(
            modelId = p[Keys.LLM_MODEL_ID] ?: "",
            source = p[Keys.LLM_SOURCE] ?: "mirror",
            targetAudioSec = (p[Keys.LLM_TARGET_AUDIO_SEC] ?: 30).coerceIn(5, 30),
            maxOutputTokens = (p[Keys.LLM_MAX_OUTPUT_TOKENS] ?: 20_000).coerceIn(128, MAX_OUTPUT_TOKENS_LIMIT),
            contextTokens = (p[Keys.LLM_CONTEXT_TOKENS] ?: 8192).coerceIn(2048, 32768),
            temperature = (p[Keys.LLM_TEMPERATURE] ?: 0.3f).coerceIn(0f, 2f),
            useGpu = p[Keys.LLM_USE_GPU] ?: true,
            targetLanguage = p[Keys.LLM_TARGET_LANGUAGE] ?: "简体中文",
            preTranslateSec = (p[Keys.LLM_PRE_TRANSLATE_SEC] ?: 40).coerceIn(20, 120),
            pauseUntilFirst = p[Keys.LLM_PAUSE_UNTIL_FIRST] ?: true,
        )
    }.distinctUntilChanged()

    suspend fun setMultimodalModelId(v: String) = context.dataStore.edit { it[Keys.LLM_MODEL_ID] = v.trim() }
    suspend fun setMultimodalSource(v: String) = context.dataStore.edit { it[Keys.LLM_SOURCE] = v.trim() }
    suspend fun setMultimodalTargetAudioSec(v: Int) = context.dataStore.edit {
        it[Keys.LLM_TARGET_AUDIO_SEC] = v.coerceIn(5, 30)
    }
    suspend fun setMultimodalMaxOutputTokens(v: Int) = context.dataStore.edit {
        it[Keys.LLM_MAX_OUTPUT_TOKENS] = v.coerceIn(128, MAX_OUTPUT_TOKENS_LIMIT)
    }
    suspend fun setMultimodalContextTokens(v: Int) = context.dataStore.edit {
        it[Keys.LLM_CONTEXT_TOKENS] = v.coerceIn(2048, 32768)
    }
    suspend fun setMultimodalTemperature(v: Float) = context.dataStore.edit {
        it[Keys.LLM_TEMPERATURE] = v.coerceIn(0f, 2f)
    }
    suspend fun setMultimodalUseGpu(v: Boolean) {
        context.dataStore.edit { it[Keys.LLM_USE_GPU] = v }
        // 用户明确重新开启 GPU：清掉「上次 GPU 崩过」的标记，再试一次。
        if (v) runCatching { llmGpuCrashMarker(context).delete() }
    }
    suspend fun setMultimodalTargetLanguage(v: String) = context.dataStore.edit {
        it[Keys.LLM_TARGET_LANGUAGE] = v.trim().ifBlank { "简体中文" }
    }
    suspend fun setMultimodalPreTranslateSec(v: Int) = context.dataStore.edit {
        it[Keys.LLM_PRE_TRANSLATE_SEC] = v.coerceIn(20, 120)
    }
    suspend fun setMultimodalPauseUntilFirst(v: Boolean) = context.dataStore.edit {
        it[Keys.LLM_PAUSE_UNTIL_FIRST] = v
    }

    // ---- AI 智能：模型管理与任务配置 ----

    private data class OnlineLlmConfigDto(
        var id: String = "",
        var name: String = "",
        var endpoint: String = "",
        var apiKey: String = "",
        var model: String = "",
        var parentId: String = "",
    )

    private data class AiTaskDto(
        var localEnabled: Boolean? = null,
        var onlineEnabled: Boolean? = null,
        var preferOnline: Boolean? = null,
        var onlineConfigId: String? = null,
        var maxTokens: Int? = null,
        var temperature: Float? = null,
        var translationMode: String? = null,
        var targetLanguage: String? = null,
        var targetAudioSec: Int? = null,
        var linesPerRequest: Int? = null,
        var lineCharLimit: Int? = null,
        var preTranslateSec: Int? = null,
        var pauseUntilFirst: Boolean? = null,
        var lookAheadSec: Int? = null,
        var threads: Int? = null,
        var debugInfo: Boolean? = null,
        var maxLibrarySteps: Int? = null,
        var siriSpeakToolHints: Boolean? = null, // Legacy backups.
        var siriToolHintMode: SiriToolHintMode? = null,
        var siriListeningMode: SiriListeningMode? = null,
        var siriPauseMusicWhileListening: Boolean? = null,
        var siriDuckMusicWhileSpeaking: Boolean? = null,
        var siriRate: Float? = null,
        var siriVoice: String? = null,
        var autoFontScale: Int? = null,
        var localBatchSize: Int? = null,
        var onlineBatchSize: Int? = null,
    )

    private fun parseOnlineConfigs(
        raw: String?,
        fallback: OnlineLlmConfig,
    ): List<OnlineLlmConfig> {
        val parsed = if (raw.isNullOrBlank()) {
            emptyList()
        } else {
            runCatching {
                val type = object : TypeToken<List<OnlineLlmConfigDto>>() {}.type
                gson.fromJson<List<OnlineLlmConfigDto>>(raw, type).orEmpty()
            }.getOrDefault(emptyList())
        }
        val default = parsed.firstOrNull { it.id == OnlineLlmConfig.DEFAULT_ID }?.let {
            OnlineLlmConfig(
                id = OnlineLlmConfig.DEFAULT_ID,
                name = OnlineLlmConfig.DEFAULT_NAME,
                endpoint = it.endpoint,
                apiKey = it.apiKey,
                model = it.model,
            )
        } ?: fallback
        val derived = parsed
            .filter { it.id.isNotBlank() && it.id != OnlineLlmConfig.DEFAULT_ID }
            .distinctBy { it.id }
            .map {
                OnlineLlmConfig(
                    id = it.id,
                    name = it.name.ifBlank { "配置" },
                    endpoint = it.endpoint,
                    apiKey = it.apiKey,
                    model = it.model,
                    parentId = it.parentId.ifBlank { OnlineLlmConfig.DEFAULT_ID },
                )
            }
        return listOf(default) + derived
    }

    /**
     * 在线配置：第一次读取时用旧「歌曲介绍」的 endpoint / key / model 作为默认配置，
     * 老用户升级后不需要重新填一遍。
     */
    val onlineLlmConfigs: Flow<List<OnlineLlmConfig>> = context.dataStore.data.map { p ->
        parseOnlineConfigs(
            raw = p[Keys.AI_ONLINE_CONFIGS],
            fallback = OnlineLlmConfig.default(
                endpoint = p[Keys.INTRO_ENDPOINT].orEmpty(),
                apiKey = p[Keys.INTRO_API_KEY].orEmpty(),
                model = p[Keys.INTRO_MODEL].orEmpty(),
            ),
        )
    }.distinctUntilChanged()

    private fun defaultAiTask(p: Preferences, taskId: String): AiTaskPrefs = when (taskId) {
        AiTaskId.AUDIOBOOK_SUBTITLE -> AiTaskPrefs(
            localEnabled = true,
            onlineEnabled = false,
            preferOnline = false,
            maxTokens = 20_000,
            temperature = 0f,
            lookAheadSec = (p[Keys.SUB_LOOKAHEAD_SEC] ?: 60).coerceIn(20, 300),
            threads = (p[Keys.SUB_THREADS] ?: 4).coerceIn(1, 6),
        )
        AiTaskId.AUDIOBOOK_TRANSLATION -> AiTaskPrefs(
            localEnabled = true,
            onlineEnabled = false,
            preferOnline = false,
            maxTokens = (p[Keys.LLM_MAX_OUTPUT_TOKENS] ?: 20_000).coerceIn(128, MAX_OUTPUT_TOKENS_LIMIT),
            temperature = (p[Keys.LLM_TEMPERATURE] ?: 0.3f).coerceIn(0f, 2f),
            translationMode = AiTranslationMode.DIRECT_AUDIO,
            targetLanguage = p[Keys.LLM_TARGET_LANGUAGE] ?: "简体中文",
            targetAudioSec = (p[Keys.LLM_TARGET_AUDIO_SEC] ?: 30).coerceIn(5, 30),
            linesPerRequest = 12,
            lineCharLimit = 1000,
            preTranslateSec = (p[Keys.LLM_PRE_TRANSLATE_SEC] ?: 40).coerceIn(20, 120),
            pauseUntilFirst = p[Keys.LLM_PAUSE_UNTIL_FIRST] ?: true,
            // 调试信息从「本地多模态大模型」搬到有声书翻译；老开关的值作为默认值迁移过来。
            debugInfo = p[Keys.LLM_DEBUG_INFO] ?: false,
            autoFontScale = 200,
        )
        AiTaskId.SONG_INTRO -> {
            val endpoint = p[Keys.INTRO_ENDPOINT].orEmpty()
            AiTaskPrefs(
                localEnabled = true,
                onlineEnabled = endpoint.isNotBlank(),
                preferOnline = endpoint.isNotBlank(),
                maxTokens = MAX_OUTPUT_TOKENS_LIMIT,
                temperature = 0.7f,
            )
        }
        AiTaskId.EBOOK_TRANSLATION -> AiTaskPrefs(
            localEnabled = true,
            onlineEnabled = false,
            preferOnline = false,
            maxTokens = 20_000,
            temperature = 0.3f,
        )
        AiTaskId.SONG_NAME_TRANSLATION -> AiTaskPrefs(
            localEnabled = true,
            onlineEnabled = false,
            preferOnline = false,
            maxTokens = MAX_OUTPUT_TOKENS_LIMIT,
            temperature = 0.2f,
            targetLanguage = "简体中文",
            localBatchSize = 10,
            onlineBatchSize = 100,
        )
        AiTaskId.SIRI -> AiTaskPrefs(maxTokens = 2048, debugInfo = true)
        else -> AiTaskPrefs()
    }

    private fun applyTaskDto(base: AiTaskPrefs, dto: AiTaskDto?): AiTaskPrefs {
        if (dto == null) return base
        return base.copy(
            localEnabled = dto.localEnabled ?: base.localEnabled,
            onlineEnabled = dto.onlineEnabled ?: base.onlineEnabled,
            preferOnline = dto.preferOnline ?: base.preferOnline,
            onlineConfigId = dto.onlineConfigId?.ifBlank { base.onlineConfigId } ?: base.onlineConfigId,
            maxTokens = (dto.maxTokens ?: base.maxTokens).coerceIn(64, MAX_OUTPUT_TOKENS_LIMIT),
            temperature = (dto.temperature ?: base.temperature).coerceIn(0f, 2f),
            translationMode = dto.translationMode?.takeIf {
                it == AiTranslationMode.ASR_TEXT || it == AiTranslationMode.DIRECT_AUDIO
            } ?: base.translationMode,
            targetLanguage = dto.targetLanguage?.ifBlank { base.targetLanguage } ?: base.targetLanguage,
            targetAudioSec = (dto.targetAudioSec ?: base.targetAudioSec).coerceIn(5, 30),
            linesPerRequest = (dto.linesPerRequest ?: base.linesPerRequest).coerceIn(4, 24),
            lineCharLimit = (dto.lineCharLimit ?: base.lineCharLimit).coerceIn(200, 4000),
            preTranslateSec = (dto.preTranslateSec ?: base.preTranslateSec).coerceIn(20, 120),
            pauseUntilFirst = dto.pauseUntilFirst ?: base.pauseUntilFirst,
            lookAheadSec = (dto.lookAheadSec ?: base.lookAheadSec).coerceIn(20, 300),
            threads = (dto.threads ?: base.threads).coerceIn(1, 6),
            debugInfo = dto.debugInfo ?: base.debugInfo,
            maxLibrarySteps = (dto.maxLibrarySteps ?: base.maxLibrarySteps).coerceIn(1, 50),
            siriToolHintMode = dto.siriToolHintMode ?: dto.siriSpeakToolHints?.let {
                if (it) SiriToolHintMode.ON else SiriToolHintMode.OFF
            } ?: base.siriToolHintMode,
            siriListeningMode = dto.siriListeningMode ?: base.siriListeningMode,
            siriDuckMusicWhileSpeaking = dto.siriDuckMusicWhileSpeaking ?: base.siriDuckMusicWhileSpeaking,
            siriPauseMusicWhileListening = dto.siriPauseMusicWhileListening ?: base.siriPauseMusicWhileListening,
            siriRate = (dto.siriRate ?: base.siriRate).coerceIn(0.5f, 2f),
            siriVoice = dto.siriVoice ?: base.siriVoice,
            autoFontScale = (dto.autoFontScale ?: base.autoFontScale).coerceIn(100, 300),
            localBatchSize = (dto.localBatchSize ?: base.localBatchSize).coerceIn(5, 20),
            onlineBatchSize = (dto.onlineBatchSize ?: base.onlineBatchSize).coerceIn(50, 200),
        )
    }

    val aiTasks: Flow<Map<String, AiTaskPrefs>> = context.dataStore.data.map { p ->
        val stored = if (p[Keys.AI_TASKS].isNullOrBlank()) {
            emptyMap()
        } else {
            runCatching {
                val type = object : TypeToken<Map<String, AiTaskDto>>() {}.type
                gson.fromJson<Map<String, AiTaskDto>>(p[Keys.AI_TASKS].orEmpty(), type).orEmpty()
            }.getOrDefault(emptyMap())
        }
        AiTaskId.all.associateWith { id -> applyTaskDto(defaultAiTask(p, id), stored[id]) }
    }.distinctUntilChanged()

    internal val siriMemory: Flow<SiriMemory> = context.dataStore.data.map { it.readSiriMemory() }
        .distinctUntilChanged()

    internal suspend fun setSiriMemory(text: String) {
        context.dataStore.edit { it.writeSiriMemory(text, System.currentTimeMillis()) }
    }

    fun aiTaskPrefs(taskId: String): Flow<AiTaskPrefs> =
        aiTasks.map { it[taskId] ?: AiTaskPrefs() }.distinctUntilChanged()

    suspend fun setAiTask(taskId: String, prefs: AiTaskPrefs) = context.dataStore.edit { p ->
        val type = object : TypeToken<MutableMap<String, AiTaskDto>>() {}.type
        val map: MutableMap<String, AiTaskDto> = if (p[Keys.AI_TASKS].isNullOrBlank()) {
            mutableMapOf()
        } else {
            runCatching {
                gson.fromJson<MutableMap<String, AiTaskDto>>(p[Keys.AI_TASKS].orEmpty(), type)
            }.getOrNull() ?: mutableMapOf()
        }
        map[taskId] = AiTaskDto(
            localEnabled = prefs.localEnabled,
            onlineEnabled = prefs.onlineEnabled,
            preferOnline = prefs.preferOnline,
            onlineConfigId = prefs.onlineConfigId,
            maxTokens = prefs.maxTokens,
            temperature = prefs.temperature,
            translationMode = prefs.translationMode,
            targetLanguage = prefs.targetLanguage,
            targetAudioSec = prefs.targetAudioSec,
            linesPerRequest = prefs.linesPerRequest,
            lineCharLimit = prefs.lineCharLimit,
            preTranslateSec = prefs.preTranslateSec,
            pauseUntilFirst = prefs.pauseUntilFirst,
            lookAheadSec = prefs.lookAheadSec,
            threads = prefs.threads,
            debugInfo = prefs.debugInfo,
            maxLibrarySteps = prefs.maxLibrarySteps,
            siriToolHintMode = prefs.siriToolHintMode,
            siriListeningMode = prefs.siriListeningMode,
            siriDuckMusicWhileSpeaking = prefs.siriDuckMusicWhileSpeaking,
            siriPauseMusicWhileListening = prefs.siriPauseMusicWhileListening,
            siriRate = prefs.siriRate,
            siriVoice = prefs.siriVoice,
            autoFontScale = prefs.autoFontScale,
            localBatchSize = prefs.localBatchSize,
            onlineBatchSize = prefs.onlineBatchSize,
        )
        p[Keys.AI_TASKS] = gson.toJson(map)
    }

    private fun onlineConfigsJson(configs: List<OnlineLlmConfig>): String {
        val default = configs.firstOrNull { it.isDefault } ?: OnlineLlmConfig.default()
        val ordered = listOf(default) + configs.filterNot { it.isDefault }
        return gson.toJson(ordered.map {
            OnlineLlmConfigDto(
                id = it.id,
                name = if (it.isDefault) OnlineLlmConfig.DEFAULT_NAME else it.name,
                endpoint = it.endpoint.trim().trimEnd('/'),
                apiKey = it.apiKey.trim(),
                model = it.model.trim(),
                parentId = it.parentId,
            )
        })
    }

    suspend fun setOnlineLlmConfigs(configs: List<OnlineLlmConfig>) = context.dataStore.edit { p ->
        p[Keys.AI_ONLINE_CONFIGS] = onlineConfigsJson(configs)
    }

    /** 原子更新一条配置，避免连续输入时用旧的列表覆盖别的字段。 */
    suspend fun updateOnlineLlmConfig(
        id: String,
        transform: (OnlineLlmConfig) -> OnlineLlmConfig,
    ) = context.dataStore.edit { p ->
        val current = parseOnlineConfigs(
            raw = p[Keys.AI_ONLINE_CONFIGS],
            fallback = OnlineLlmConfig.default(
                endpoint = p[Keys.INTRO_ENDPOINT].orEmpty(),
                apiKey = p[Keys.INTRO_API_KEY].orEmpty(),
                model = p[Keys.INTRO_MODEL].orEmpty(),
            ),
        )
        p[Keys.AI_ONLINE_CONFIGS] = onlineConfigsJson(
            current.map { if (it.id == id) transform(it) else it },
        )
    }

    /** 从 [parentId] 复制一份配置；返回新配置 id。 */
    suspend fun addOnlineLlmConfig(parentId: String, name: String): String {
        val current = onlineLlmConfigs.first()
        val parent = current.firstOrNull { it.id == parentId } ?: current.first()
        val id = "cfg_${System.currentTimeMillis().toString(36)}"
        val created = OnlineLlmConfig(
            id = id,
            name = name.ifBlank { "配置 ${current.size}" },
            endpoint = parent.endpoint,
            apiKey = parent.apiKey,
            model = parent.model,
            parentId = parent.id,
        )
        setOnlineLlmConfigs(current + created)
        return id
    }

    suspend fun deleteOnlineLlmConfig(id: String) {
        if (id == OnlineLlmConfig.DEFAULT_ID) return
        setOnlineLlmConfigs(onlineLlmConfigs.first().filterNot { it.id == id })
    }

    /** 本地多模态模型单独覆盖 context 大小（key = 模型 id，value = tokens）。 */
    val localLlmContextTokens: Flow<Map<String, Int>> = context.dataStore.data.map { p ->
        val raw = p[Keys.AI_LOCAL_CONTEXT]
        val parsed = if (raw.isNullOrBlank()) {
            emptyMap<String, Int>()
        } else {
            runCatching {
                val type = object : TypeToken<Map<String, Int>>() {}.type
                gson.fromJson<Map<String, Int>>(raw, type).orEmpty()
            }.getOrDefault(emptyMap())
        }
        parsed.mapValues { (_, v) -> v.coerceIn(2048, 32768) }
    }.distinctUntilChanged()

    suspend fun setLocalLlmContextTokens(modelId: String, tokens: Int) = context.dataStore.edit { p ->
        val type = object : TypeToken<MutableMap<String, Int>>() {}.type
        val map: MutableMap<String, Int> = if (p[Keys.AI_LOCAL_CONTEXT].isNullOrBlank()) {
            mutableMapOf()
        } else {
            runCatching {
                gson.fromJson<MutableMap<String, Int>>(p[Keys.AI_LOCAL_CONTEXT].orEmpty(), type)
            }.getOrNull() ?: mutableMapOf()
        }
        map[modelId] = tokens.coerceIn(2048, 32768)
        p[Keys.AI_LOCAL_CONTEXT] = gson.toJson(map)
    }

    // ---- 电子书转有声书设置（转换页，默认语速 1.1x，默认不覆盖） ----

    data class EbookExportPrefs(
        val useInternal: Boolean = true,
        val internalCode: String = "zh-CN-XiaoxiaoNeural",
        val systemEnginePkg: String = "",
        val rate: Float = 1.1f,
        val pitch: Float = 1f,
        /** <= 0 = 跟随 CPU 核数。 */
        val threads: Int = 0,
        /** 上次使用的有声书来源 rootId，-1 = 未选过。 */
        val lastRootId: Long = -1L,
        val overwrite: Boolean = false,
    )

    val ebookExportPrefs: Flow<EbookExportPrefs> = context.dataStore.data.map { p ->
        EbookExportPrefs(
            useInternal = p[Keys.EEXPORT_USE_INTERNAL] ?: true,
            internalCode = p[Keys.EEXPORT_INTERNAL_CODE] ?: "zh-CN-XiaoxiaoNeural",
            systemEnginePkg = p[Keys.EEXPORT_ENGINE].orEmpty(),
            rate = (p[Keys.EEXPORT_RATE] ?: 1.1f).coerceIn(0.5f, 2f),
            pitch = (p[Keys.EEXPORT_PITCH] ?: 1f).coerceIn(0.5f, 2f),
            threads = p[Keys.EEXPORT_THREADS] ?: 0,
            lastRootId = p[Keys.EEXPORT_ROOT] ?: -1L,
            overwrite = p[Keys.EEXPORT_OVERWRITE] ?: false,
        )
    }.distinctUntilChanged()

    suspend fun setEexportUseInternal(v: Boolean) = context.dataStore.edit { it[Keys.EEXPORT_USE_INTERNAL] = v }
    suspend fun setEexportInternalCode(v: String) = context.dataStore.edit { it[Keys.EEXPORT_INTERNAL_CODE] = v }
    suspend fun setEexportEngine(v: String) = context.dataStore.edit { it[Keys.EEXPORT_ENGINE] = v.trim() }
    suspend fun setEexportRate(v: Float) = context.dataStore.edit { it[Keys.EEXPORT_RATE] = v.coerceIn(0.5f, 2f) }
    suspend fun setEexportPitch(v: Float) = context.dataStore.edit { it[Keys.EEXPORT_PITCH] = v.coerceIn(0.5f, 2f) }
    suspend fun setEexportThreads(v: Int) = context.dataStore.edit { it[Keys.EEXPORT_THREADS] = v }
    suspend fun setEexportRoot(v: Long) = context.dataStore.edit { it[Keys.EEXPORT_ROOT] = v }
    suspend fun setEexportOverwrite(v: Boolean) = context.dataStore.edit { it[Keys.EEXPORT_OVERWRITE] = v }

    val downloadRemoteArtwork: Flow<Boolean> = context.dataStore.data.map {
        it[Keys.DOWNLOAD_REMOTE_ARTWORK] ?: false
    }.distinctUntilChanged()

    suspend fun setDownloadRemoteArtwork(enabled: Boolean) {
        context.dataStore.edit { it[Keys.DOWNLOAD_REMOTE_ARTWORK] = enabled }
    }

    private data class CachePolicyDto(val maxMb: Int = 0, val maxAgeDays: Int = 0)

    val cachePolicies: Flow<Map<CacheCategory, CachePolicy>> = context.dataStore.data.map { p ->
        val raw = p[Keys.CACHE_POLICIES].orEmpty()
        val parsed = if (raw.isBlank()) {
            emptyMap()
        } else {
            runCatching {
                val type = object : TypeToken<Map<String, CachePolicyDto>>() {}.type
                gson.fromJson<Map<String, CachePolicyDto>>(raw, type) ?: emptyMap()
            }.getOrDefault(emptyMap())
        }
        CacheCategory.entries.associateWith { cat ->
            val dto = parsed[cat.id]
            if (dto == null) cat.defaultPolicy()
            else CachePolicy(dto.maxMb.coerceAtLeast(0), dto.maxAgeDays.coerceAtLeast(-1))
        }
    }.distinctUntilChanged()

    suspend fun setCachePolicy(category: CacheCategory, policy: CachePolicy) {
        context.dataStore.edit { p ->
            val raw = p[Keys.CACHE_POLICIES].orEmpty()
            val map = if (raw.isBlank()) {
                mutableMapOf()
            } else {
                runCatching {
                    val type = object : TypeToken<MutableMap<String, CachePolicyDto>>() {}.type
                    gson.fromJson<MutableMap<String, CachePolicyDto>>(raw, type) ?: mutableMapOf()
                }.getOrDefault(mutableMapOf())
            }
            map[category.id] = CachePolicyDto(policy.maxMb.coerceAtLeast(0), policy.maxAgeDays.coerceAtLeast(-1))
            p[Keys.CACHE_POLICIES] = gson.toJson(map)
        }
    }

    suspend fun resetCachePolicies() {
        context.dataStore.edit { it.remove(Keys.CACHE_POLICIES) }
    }

    suspend fun exportPrefs(): PrefsBackup = context.dataStore.data.first().toBackup()

    suspend fun importPrefs(backup: PrefsBackup, replace: Boolean) {
        context.dataStore.edit { it.restoreBackup(backup, replace) }
    }
}

private val siriSummaryKey = stringPreferencesKey("siri_memory")
private val siriUpdatedKey = longPreferencesKey("siri_memory_updated")

internal fun Preferences.readSiriMemory() =
    SiriMemory(this[siriSummaryKey].orEmpty().limitSiriMemory(), this[siriUpdatedKey] ?: 0L)

internal fun androidx.datastore.preferences.core.MutablePreferences.writeSiriMemory(text: String, now: Long) {
    if (text.isBlank()) {
        remove(siriSummaryKey)
        remove(siriUpdatedKey)
    } else {
        this[siriSummaryKey] = text.trim().limitSiriMemory()
        this[siriUpdatedKey] = now
    }
}
