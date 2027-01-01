//! 本机离线语音：通过 sherpa-onnx C API FFI 在进程内直接跑 ONNX Runtime。
//!
//! 为什么不用 Python worker：常驻 Python 解释器与每请求一次 JSON/base64 编解码带来的开销
//! 远大于模型本身；直接加载 sherpa-onnx-c-api.dll 与 onnxruntime.dll，模型只加载一次，
//! 音频字节直接交给 C API，推理与 WAV 封装都在 Rust 进程内完成，仍不触发任何网络请求。
//! C 结构体布局按 sherpa-onnx 2.0.4 的 c-api.h 定义，并用单元测试锁定尺寸与关键字段偏移。

use anyhow::{anyhow, Context, Result};
use libloading::Library;
use std::ffi::{c_char, c_void, CString};
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::Duration;

// ---- C API 结构体布局 ----
// 只用 opaque 字节数组占位未使用字段，保证与 c-api.h 的 sizeof / offsetof 完全一致；
// 所有原生字符串由 CStrings 持有，生命周期覆盖整个 LocalSpeech。

#[repr(C, align(8))]
#[derive(Clone, Copy)]
struct FeatCfg {
    sample_rate: i32,
    feature_dim: i32,
}

#[repr(C, align(8))]
#[derive(Clone, Copy)]
struct SenseVoiceCfg {
    model: *const c_char,
    language: *const c_char,
    use_itn: i32,
    _pad: [u8; 4],
}

#[repr(C, align(8))]
#[derive(Clone, Copy)]
struct OfflineModelCfg {
    _head: [u8; 96],
    tokens: *const c_char,
    num_threads: i32,
    debug: i32,
    provider: *const c_char,
    _pad1: [u8; 32],
    sense_voice: SenseVoiceCfg,
    _tail: [u8; 344],
}

#[repr(C, align(8))]
#[derive(Clone, Copy)]
struct OfflineRecognizerCfg {
    feat_config: FeatCfg,
    model_config: OfflineModelCfg,
    lm_config: [u8; 16],
    decoding_method: *const c_char,
    max_active_paths: i32,
    _pad1: [u8; 16],
    rule_fsts: *const c_char,
    _tail: [u8; 56],
}

#[repr(C, align(8))]
#[derive(Clone, Copy)]
struct OfflineRecognizerResult {
    text: *const c_char,
    _tail: [u8; 120],
}

#[repr(C, align(8))]
#[derive(Clone, Copy)]
struct VitsCfg {
    model: *const c_char,
    lexicon: *const c_char,
    tokens: *const c_char,
    data_dir: *const c_char,
    noise_scale: f32,
    noise_scale_w: f32,
    length_scale: f32,
    _pad: [u8; 4],
    dict_dir: *const c_char,
}

#[repr(C, align(8))]
#[derive(Clone, Copy)]
struct KokoroCfg {
    model: *const c_char,
    voices: *const c_char,
    tokens: *const c_char,
    data_dir: *const c_char,
    length_scale: f32,
    _pad1: [u8; 4],
    dict_dir: *const c_char,
    lexicon: *const c_char,
    lang: *const c_char,
}

#[repr(C, align(8))]
#[derive(Clone, Copy)]
struct OfflineTtsModelCfg {
    vits: VitsCfg,
    num_threads: i32,
    debug: i32,
    provider: *const c_char,
    _pad1: [u8; 56],
    kokoro: KokoroCfg,
    _tail: [u8; 232],
}

#[repr(C, align(8))]
#[derive(Clone, Copy)]
struct OfflineTtsCfg {
    model: OfflineTtsModelCfg,
    rule_fsts: *const c_char,
    max_num_sentences: i32,
    _pad1: [u8; 4],
    rule_fars: *const c_char,
    silence_scale: f32,
    _pad2: [u8; 4],
}

#[repr(C, align(8))]
#[derive(Clone, Copy)]
struct GeneratedAudio {
    samples: *const f32,
    n: i32,
    sample_rate: i32,
}

#[repr(C, align(8))]
#[derive(Clone, Copy)]
struct GenerationCfg {
    silence_scale: f32,
    speed: f32,
    sid: i32,
    _pad: [u8; 92],
}

// ---- C API 函数表 ----

struct Api {
    create_recognizer: unsafe extern "C" fn(*const OfflineRecognizerCfg) -> *const c_void,
    destroy_recognizer: unsafe extern "C" fn(*const c_void),
    create_stream: unsafe extern "C" fn(*const c_void) -> *const c_void,
    destroy_stream: unsafe extern "C" fn(*const c_void),
    accept_waveform: unsafe extern "C" fn(*const c_void, i32, *const f32, i32),
    decode_stream: unsafe extern "C" fn(*const c_void, *const c_void),
    get_result: unsafe extern "C" fn(*const c_void) -> *const OfflineRecognizerResult,
    destroy_result: unsafe extern "C" fn(*const OfflineRecognizerResult),
    create_tts: unsafe extern "C" fn(*const OfflineTtsCfg) -> *const c_void,
    destroy_tts: unsafe extern "C" fn(*const c_void),
    tts_generate: unsafe extern "C" fn(
        *const c_void,
        *const c_char,
        *const GenerationCfg,
        *const c_void,
        *mut c_void,
    ) -> *const GeneratedAudio,
    destroy_audio: unsafe extern "C" fn(*const GeneratedAudio),
}

impl Api {
    /// 从已加载的 C API 动态库解析全部符号；任一符号缺失即视为原生库版本不匹配。
    unsafe fn load(lib: &Library) -> Result<Self> {
        macro_rules! sym {
            ($name:literal, $ty:ty) => {
                *lib.get::<$ty>(concat!($name, "\0").as_bytes())
                    .with_context(|| format!("缺少 sherpa-onnx 符号 {}", $name))?
            };
        }
        Ok(Self {
            create_recognizer: sym!(
                "SherpaOnnxCreateOfflineRecognizer",
                unsafe extern "C" fn(*const OfflineRecognizerCfg) -> *const c_void
            ),
            destroy_recognizer: sym!(
                "SherpaOnnxDestroyOfflineRecognizer",
                unsafe extern "C" fn(*const c_void)
            ),
            create_stream: sym!(
                "SherpaOnnxCreateOfflineStream",
                unsafe extern "C" fn(*const c_void) -> *const c_void
            ),
            destroy_stream: sym!(
                "SherpaOnnxDestroyOfflineStream",
                unsafe extern "C" fn(*const c_void)
            ),
            accept_waveform: sym!(
                "SherpaOnnxAcceptWaveformOffline",
                unsafe extern "C" fn(*const c_void, i32, *const f32, i32)
            ),
            decode_stream: sym!(
                "SherpaOnnxDecodeOfflineStream",
                unsafe extern "C" fn(*const c_void, *const c_void)
            ),
            get_result: sym!(
                "SherpaOnnxGetOfflineStreamResult",
                unsafe extern "C" fn(*const c_void) -> *const OfflineRecognizerResult
            ),
            destroy_result: sym!(
                "SherpaOnnxDestroyOfflineRecognizerResult",
                unsafe extern "C" fn(*const OfflineRecognizerResult)
            ),
            create_tts: sym!(
                "SherpaOnnxCreateOfflineTts",
                unsafe extern "C" fn(*const OfflineTtsCfg) -> *const c_void
            ),
            destroy_tts: sym!(
                "SherpaOnnxDestroyOfflineTts",
                unsafe extern "C" fn(*const c_void)
            ),
            tts_generate: sym!(
                "SherpaOnnxOfflineTtsGenerateWithConfig",
                unsafe extern "C" fn(
                    *const c_void,
                    *const c_char,
                    *const GenerationCfg,
                    *const c_void,
                    *mut c_void,
                ) -> *const GeneratedAudio
            ),
            destroy_audio: sym!(
                "SherpaOnnxDestroyOfflineTtsGeneratedAudio",
                unsafe extern "C" fn(*const GeneratedAudio)
            ),
        })
    }
}

// ---- 原生库目录探测 ----

/// 定位 sherpa-onnx C API 与 onnxruntime 所在的目录。
fn resolve_lib_dir(configured: &str) -> Option<PathBuf> {
    let mut candidates = Vec::new();
    if !configured.trim().is_empty() {
        candidates.push(PathBuf::from(configured.trim()));
    }
    if let Ok(v) = std::env::var("SHERPA_ONNX_LIB_DIR") {
        if !v.trim().is_empty() {
            candidates.push(PathBuf::from(v.trim()));
        }
    }
    // 只在启动时向 Python 询问一次安装路径，不再常驻解释器；用户配置 sherpa_lib_dir 时完全不调用 Python。
    if let Ok(out) = std::process::Command::new("python")
        .args([
            "-c",
            "import sherpa_onnx,os;print(os.path.join(os.path.dirname(sherpa_onnx.__file__),'lib'))",
        ])
        .output()
    {
        if out.status.success() {
            let s = String::from_utf8_lossy(&out.stdout).trim().to_string();
            if !s.is_empty() {
                candidates.push(PathBuf::from(s));
            }
        }
    }
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            candidates.push(dir.to_path_buf());
        }
    }
    candidates.push(PathBuf::from("."));
    candidates
        .into_iter()
        .find(|d| d.join(sherpa_dll_name()).is_file() && d.join(onnxruntime_dll_name()).is_file())
}

#[cfg(windows)]
fn sherpa_dll_name() -> &'static str {
    "sherpa-onnx-c-api.dll"
}
#[cfg(not(windows))]
fn sherpa_dll_name() -> &'static str {
    "libsherpa-onnx-c-api.so"
}
#[cfg(windows)]
fn onnxruntime_dll_name() -> &'static str {
    "onnxruntime.dll"
}
#[cfg(not(windows))]
fn onnxruntime_dll_name() -> &'static str {
    "libonnxruntime.so"
}

// ---- 引擎状态与字符串所有权 ----

struct CStrings {
    provider: CString,
    decoding_method: CString,
    language: Option<CString>,
    asr_model: Option<CString>,
    asr_tokens: Option<CString>,
    tts_model: Option<CString>,
    tts_tokens: Option<CString>,
    tts_voices: Option<CString>,
    tts_lexicon: Option<CString>,
    tts_rule_fsts: Option<CString>,
}

impl CStrings {
    fn opt(s: &str) -> Option<CString> {
        (!s.trim().is_empty()).then(|| CString::new(s).ok()).flatten()
    }
}

#[derive(Default)]
struct Engines {
    recognizer: *const c_void,
    tts: *const c_void,
}

// C 句柄只在推理锁内访问，由 LocalSpeech 的 Drop 统一释放。
unsafe impl Send for Engines {}

/// 推理内核：Arc 共享给 spawn_blocking，确保原生字符串与句柄的生命周期。
struct Inner {
    api: Api,
    strs: CStrings,
    asr_cfg: Option<crate::config::RelayLocalAsrConfig>,
    tts_cfg: Option<crate::config::RelayLocalTtsConfig>,
    engines: Mutex<Engines>,
    timeout: Duration,
}

// C API 句柄只在推理锁内访问，销毁顺序由 LocalSpeech 的字段顺序保证。
unsafe impl Send for Inner {}
unsafe impl Sync for Inner {}

impl Drop for Inner {
    fn drop(&mut self) {
        if let Ok(e) = self.engines.lock() {
            unsafe {
                if !e.recognizer.is_null() {
                    (self.api.destroy_recognizer)(e.recognizer);
                }
                if !e.tts.is_null() {
                    (self.api.destroy_tts)(e.tts);
                }
            }
        }
    }
}

/// 进程内离线语音引擎：模型按首次请求懒加载，之后复用，推理串行执行。
pub struct LocalSpeech {
    /// 先释放 Inner（销毁模型句柄），再释放动态库；顺序不能颠倒。
    inner: Arc<Inner>,
    /// 必须保持动态库常驻，函数指针才能在后续请求中有效。
    _lib: Library,
}

// C API 句柄只在推理锁内访问，动态库句柄本身是线程安全的。
unsafe impl Send for LocalSpeech {}
unsafe impl Sync for LocalSpeech {}

impl LocalSpeech {
    /// 按中转站配置加载原生库；两侧离线语音均未开启或原生库缺失时返回 None。
    pub fn from_config(cfg: &crate::config::Config) -> Option<Arc<Self>> {
        let r = &cfg.relay;
        if !r.local_asr.enabled && !r.local_tts.enabled {
            return None;
        }
        let dir = resolve_lib_dir(&r.sherpa_lib_dir)?;
        let path = dir.join(sherpa_dll_name());
        // 先加载 onnxruntime.dll，确保 Windows 能从同一目录解析 C API 的导入依赖。
        let ort = unsafe { Library::new(dir.join(onnxruntime_dll_name())) };
        let lib = unsafe { Library::new(&path) };
        match (ort, lib) {
            (Ok(_ort), Ok(lib)) => match unsafe { Api::load(&lib) } {
                Ok(api) => {
                    let strs = CStrings {
                        provider: CString::new("cpu").expect("固定字符串无 NUL"),
                        decoding_method: CString::new("greedy_search").expect("固定字符串无 NUL"),
                        language: CStrings::opt(&r.local_asr.language),
                        asr_model: CStrings::opt(&r.local_asr.model),
                        asr_tokens: CStrings::opt(&r.local_asr.tokens),
                        tts_model: CStrings::opt(&r.local_tts.model),
                        tts_tokens: CStrings::opt(&r.local_tts.tokens),
                        tts_voices: CStrings::opt(&r.local_tts.voices),
                        tts_lexicon: CStrings::opt(&r.local_tts.lexicon),
                        tts_rule_fsts: CStrings::opt(&r.local_tts.rule_fsts.join(",")),
                    };
                    Some(Arc::new(Self {
                        inner: Arc::new(Inner {
                            api,
                            strs,
                            asr_cfg: r.local_asr.enabled.then(|| r.local_asr.clone()),
                            tts_cfg: r.local_tts.enabled.then(|| r.local_tts.clone()),
                            engines: Mutex::new(Engines::default()),
                            timeout: Duration::from_secs(r.local_speech_timeout_secs.max(10)),
                        }),
                        _lib: lib,
                    }))
                }
                Err(e) => {
                    eprintln!("[relay] sherpa-onnx 符号加载失败（{}）：{e:#}", path.display());
                    None
                }
            },
            (Err(e1), _) => {
                eprintln!("[relay] onnxruntime 加载失败（{}）：{e1:#}", dir.display());
                None
            }
            (_, Err(e)) => {
                eprintln!("[relay] sherpa-onnx C API 加载失败（{}）：{e:#}", path.display());
                None
            }
        }
    }

    /// 本机 ASR：接收 16 位 PCM WAV，返回识别文本。
    pub async fn transcribe(&self, wav: Vec<u8>) -> Result<String> {
        let inner = self.inner.clone();
        if inner.asr_cfg.is_none() {
            anyhow::bail!("本地 ASR 未配置");
        }
        let (samples, rate) = decode_wav_mono(&wav).context("音频解析失败，需要 16 位 PCM WAV")?;
        let mono = resample(&samples, rate, 16_000);
        let timeout = inner.timeout;
        tokio::time::timeout(timeout, tokio::task::spawn_blocking(move || unsafe {
            let Some(cfg) = inner.asr_cfg.as_ref() else {
                anyhow::bail!("本地 ASR 未配置");
            };
            let api = &inner.api;
            let strs = &inner.strs;
            let mut e = inner.engines.lock().map_err(|_| anyhow!("语音引擎锁损坏"))?;
            if e.recognizer.is_null() {
                let rec_cfg = OfflineRecognizerCfg {
                    feat_config: FeatCfg { sample_rate: 16_000, feature_dim: 80 },
                    model_config: OfflineModelCfg {
                        _head: [0; 96],
                        tokens: ptr(&strs.asr_tokens),
                        num_threads: cfg.num_threads.max(1) as i32,
                        debug: 0,
                        provider: strs.provider.as_ptr(),
                        _pad1: [0; 32],
                        sense_voice: SenseVoiceCfg {
                            model: ptr(&strs.asr_model),
                            language: ptr(&strs.language),
                            use_itn: 1,
                            _pad: [0; 4],
                        },
                        _tail: [0; 344],
                    },
                    lm_config: [0; 16],
                    decoding_method: strs.decoding_method.as_ptr(),
                    max_active_paths: 2,
                    _pad1: [0; 16],
                    rule_fsts: std::ptr::null(),
                    _tail: [0; 56],
                };
                let rec = (api.create_recognizer)(&rec_cfg);
                if rec.is_null() {
                    anyhow::bail!("SenseVoice 识别器创建失败，请检查模型与词表路径");
                }
                e.recognizer = rec;
            }
            let stream = (api.create_stream)(e.recognizer);
            if stream.is_null() {
                anyhow::bail!("识别流创建失败");
            }
            (api.accept_waveform)(stream, 16_000, mono.as_ptr(), mono.len() as i32);
            (api.decode_stream)(e.recognizer, stream);
            let result = (api.get_result)(stream);
            let text = if result.is_null() || (*result).text.is_null() {
                String::new()
            } else {
                std::ffi::CStr::from_ptr((*result).text)
                    .to_string_lossy()
                    .into_owned()
            };
            if !result.is_null() {
                (api.destroy_result)(result);
            }
            (api.destroy_stream)(stream);
            Ok(text)
        }))
        .await
        .context("本地 ASR 推理超时")?
        .context("本地 ASR 推理线程异常")?
    }

    /// 本机 TTS：直接生成 16 位 PCM WAV 字节，避免 base64 / JSON 跨进程传输。
    pub async fn synthesize(&self, text: &str, speaker: i32, speed: f32) -> Result<Vec<u8>> {
        let inner = self.inner.clone();
        if inner.tts_cfg.is_none() {
            anyhow::bail!("本地 TTS 未配置");
        }
        let text = text.trim().to_string();
        let timeout = inner.timeout;
        tokio::time::timeout(timeout, tokio::task::spawn_blocking(move || unsafe {
            let Some(cfg) = inner.tts_cfg.as_ref() else {
                anyhow::bail!("本地 TTS 未配置");
            };
            let api = &inner.api;
            let strs = &inner.strs;
            let mut e = inner.engines.lock().map_err(|_| anyhow!("语音引擎锁损坏"))?;
            if e.tts.is_null() {
                let vits = VitsCfg {
                    model: ptr(&strs.tts_model),
                    lexicon: ptr(&strs.tts_lexicon),
                    tokens: ptr(&strs.tts_tokens),
                    data_dir: std::ptr::null(),
                    noise_scale: 0.667,
                    noise_scale_w: 0.8,
                    length_scale: 1.0,
                    _pad: [0; 4],
                    dict_dir: std::ptr::null(),
                };
                let kokoro = KokoroCfg {
                    model: if cfg.kind == "vits" { std::ptr::null() } else { ptr(&strs.tts_model) },
                    voices: ptr(&strs.tts_voices),
                    tokens: ptr(&strs.tts_tokens),
                    data_dir: std::ptr::null(),
                    length_scale: 1.0,
                    _pad1: [0; 4],
                    dict_dir: std::ptr::null(),
                    lexicon: ptr(&strs.tts_lexicon),
                    lang: std::ptr::null(),
                };
                let tts_cfg = OfflineTtsCfg {
                    model: OfflineTtsModelCfg {
                        vits: if cfg.kind == "vits" { vits } else { zeroed() },
                        num_threads: cfg.num_threads.max(1) as i32,
                        debug: 0,
                        provider: strs.provider.as_ptr(),
                        _pad1: [0; 56],
                        kokoro: if cfg.kind == "vits" { zeroed() } else { kokoro },
                        _tail: [0; 232],
                    },
                    rule_fsts: ptr(&strs.tts_rule_fsts),
                    max_num_sentences: 1,
                    _pad1: [0; 4],
                    rule_fars: std::ptr::null(),
                    silence_scale: 0.2,
                    _pad2: [0; 4],
                };
                let tts = (api.create_tts)(&tts_cfg);
                if tts.is_null() {
                    anyhow::bail!("离线 TTS 创建失败，请检查模型、词表与音色路径");
                }
                e.tts = tts;
            }
            let text_c = CString::new(text.as_str()).map_err(|_| anyhow!("合成文本包含 NUL"))?;
            let gen = GenerationCfg {
                silence_scale: 0.2,
                speed: if speed > 0.0 { speed } else { 1.0 },
                sid: speaker,
                _pad: [0; 92],
            };
            let audio = (api.tts_generate)(e.tts, text_c.as_ptr(), &gen, std::ptr::null(), std::ptr::null_mut());
            if audio.is_null() {
                anyhow::bail!("合成结果为空");
            }
            let n = (*audio).n.max(0) as usize;
            let rate = if (*audio).sample_rate > 0 { (*audio).sample_rate } else { 24_000 };
            let samples = if n == 0 || (*audio).samples.is_null() {
                Vec::new()
            } else {
                std::slice::from_raw_parts((*audio).samples, n).to_vec()
            };
            (api.destroy_audio)(audio);
            if samples.is_empty() {
                anyhow::bail!("合成结果为空");
            }
            Ok(encode_wav_pcm16(&samples, rate))
        }))
        .await
        .context("本地 TTS 推理超时")?
        .context("本地 TTS 推理线程异常")?
    }
}

#[inline]
fn ptr(v: &Option<CString>) -> *const c_char {
    v.as_ref().map_or(std::ptr::null(), |s| s.as_ptr())
}

#[inline]
fn zeroed<T: Copy>() -> T {
    // 全零字节对 c-api.h 中纯指针 / i32 / f32 的配置结构体是合法的空配置。
    unsafe { std::mem::zeroed() }
}

// ---- WAV 编解码与重采样 ----

/// 解析 RIFF/WAVE，取首个 fmt 与 data chunk 并混成单声道 f32；不信任头里声明的 data 长度。
fn decode_wav_mono(wav: &[u8]) -> Result<(Vec<f32>, i32)> {
    if wav.len() < 44 || &wav[0..4] != b"RIFF" || &wav[8..12] != b"WAVE" {
        anyhow::bail!("不是 WAV 音频");
    }
    let mut fmt: Option<(u16, u16, u32, u16)> = None;
    let mut data: Option<&[u8]> = None;
    let mut pos = 12usize;
    while pos + 8 <= wav.len() {
        let id = &wav[pos..pos + 4];
        let len = u32::from_le_bytes(wav[pos + 4..pos + 8].try_into().unwrap()) as usize;
        let start = pos + 8;
        let end = start.saturating_add(len).min(wav.len());
        match id {
            b"fmt " => {
                if end - start < 16 {
                    anyhow::bail!("WAV fmt 块过短");
                }
                let format = u16::from_le_bytes(wav[start..start + 2].try_into().unwrap());
                let channels = u16::from_le_bytes(wav[start + 2..start + 4].try_into().unwrap());
                let rate = u32::from_le_bytes(wav[start + 4..start + 8].try_into().unwrap());
                let bits = u16::from_le_bytes(wav[start + 14..start + 16].try_into().unwrap());
                fmt = Some((format, channels, rate, bits));
            }
            b"data" => data = Some(&wav[start..end]),
            _ => {}
        }
        pos = end + (len % 2);
    }
    let (format, channels, rate, bits) = fmt.ok_or_else(|| anyhow!("WAV 缺少 fmt 块"))?;
    let bytes = data.ok_or_else(|| anyhow!("WAV 缺少 data 块"))?;
    if channels == 0 || rate == 0 {
        anyhow::bail!("WAV 声道数或采样率非法");
    }
    let frame_size = (bits as usize / 8) * channels as usize;
    if frame_size == 0 {
        anyhow::bail!("WAV 位深不受支持");
    }
    let frames = bytes.len() / frame_size;
    let mut mono = vec![0f32; frames];
    for i in 0..frames {
        let mut sum = 0f32;
        for ch in 0..channels as usize {
            let off = i * frame_size + ch * (bits as usize / 8);
            let sample = match (format, bits) {
                (1, 16) => i16::from_le_bytes(bytes[off..off + 2].try_into().unwrap()) as f32 / 32768.0,
                (1, 8) => (bytes[off] as f32 - 128.0) / 128.0,
                (3, 32) => f32::from_le_bytes(bytes[off..off + 4].try_into().unwrap()),
                _ => anyhow::bail!("仅支持 8/16 位 PCM 与 32 位浮点 WAV"),
            };
            sum += sample;
        }
        mono[i] = sum / channels as f32;
    }
    Ok((mono, rate as i32))
}

/// 线性插值重采样；目标采样率相同则直接返回，避免多余拷贝。
fn resample(samples: &[f32], from: i32, to: i32) -> Vec<f32> {
    if samples.is_empty() || from == to || from <= 0 || to <= 0 {
        return samples.to_vec();
    }
    let n = ((samples.len() as f64) * (to as f64) / (from as f64)).round().max(1.0) as usize;
    let last = (samples.len() - 1) as f64;
    (0..n)
        .map(|i| {
            let x = (i as f64) * last / ((n - 1).max(1) as f64);
            let lo = x.floor() as usize;
            let hi = (lo + 1).min(samples.len() - 1);
            let t = (x - lo as f64) as f32;
            samples[lo] * (1.0 - t) + samples[hi] * t
        })
        .collect()
}

/// 把 [-1,1] 的 f32 采样封装成单声道 16 位 PCM WAV。
/// 也供 ElevenLabs 等返回裸 PCM 的上游复用，避免在中转站引入音频转码依赖。
pub fn encode_wav_pcm16(samples: &[f32], sample_rate: i32) -> Vec<u8> {
    let data_len = samples.len() * 2;
    let mut out = Vec::with_capacity(44 + data_len);
    out.extend_from_slice(b"RIFF");
    out.extend_from_slice(&(36 + data_len as u32).to_le_bytes());
    out.extend_from_slice(b"WAVE");
    out.extend_from_slice(b"fmt ");
    out.extend_from_slice(&16u32.to_le_bytes());
    out.extend_from_slice(&1u16.to_le_bytes());
    out.extend_from_slice(&1u16.to_le_bytes());
    out.extend_from_slice(&(sample_rate as u32).to_le_bytes());
    out.extend_from_slice(&((sample_rate as u32) * 2).to_le_bytes());
    out.extend_from_slice(&2u16.to_le_bytes());
    out.extend_from_slice(&16u16.to_le_bytes());
    out.extend_from_slice(b"data");
    out.extend_from_slice(&(data_len as u32).to_le_bytes());
    for s in samples {
        let v = (s.clamp(-1.0, 1.0) * 32767.0) as i16;
        out.extend_from_slice(&v.to_le_bytes());
    }
    out
}

// ---- multipart 解析 ----

/// 从 Android OpenAI 兼容转写请求的 multipart 中取出名为 `file` 的音频字节。
/// 只用标准库做边界切分，避免为单一字段引入额外上传依赖。
pub fn extract_multipart_file(body: &[u8], content_type: &str) -> Option<Vec<u8>> {
    let boundary = content_type
        .split(';')
        .find_map(|p| p.trim().strip_prefix("boundary="))?
        .trim()
        .trim_matches('"');
    if boundary.is_empty() {
        return None;
    }
    let delim = format!("--{boundary}");
    let d = delim.as_bytes();
    let mut start = 0usize;
    while let Some(rel) = body[start..].windows(d.len()).position(|w| w == d) {
        let part_start = start + rel + d.len();
        // 结束边界 "--boundary--"：没有后续 part
        if body.get(part_start..part_start + 2) == Some(b"--") {
            break;
        }
        let next = body[part_start..]
            .windows(d.len())
            .position(|w| w == d)
            .map(|p| part_start + p)
            .unwrap_or(body.len());
        let mut part = &body[part_start..next];
        if part.starts_with(b"\r\n") {
            part = &part[2..];
        }
        if part.ends_with(b"\r\n") {
            part = &part[..part.len() - 2];
        }
        let split = part.windows(4).position(|w| w == b"\r\n\r\n")?;
        let headers = String::from_utf8_lossy(&part[..split]);
        if headers.contains("name=\"file\"") || headers.contains("name=file") {
            return Some(part[split + 4..].to_vec());
        }
        start = next;
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::mem::{offset_of, size_of};

    #[test]
    fn ffi_struct_layout_matches_sherpa_onnx_c_api() {
        assert_eq!(size_of::<SenseVoiceCfg>(), 24);
        assert_eq!(size_of::<OfflineModelCfg>(), 520);
        assert_eq!(offset_of!(OfflineModelCfg, tokens), 96);
        assert_eq!(offset_of!(OfflineModelCfg, num_threads), 104);
        assert_eq!(offset_of!(OfflineModelCfg, debug), 108);
        assert_eq!(offset_of!(OfflineModelCfg, provider), 112);
        assert_eq!(offset_of!(OfflineModelCfg, sense_voice), 152);
        assert_eq!(size_of::<OfflineRecognizerCfg>(), 640);
        assert_eq!(offset_of!(OfflineRecognizerCfg, model_config), 8);
        assert_eq!(offset_of!(OfflineRecognizerCfg, lm_config), 528);
        assert_eq!(offset_of!(OfflineRecognizerCfg, decoding_method), 544);
        assert_eq!(offset_of!(OfflineRecognizerCfg, max_active_paths), 552);
        assert_eq!(offset_of!(OfflineRecognizerCfg, rule_fsts), 576);
        assert_eq!(size_of::<OfflineRecognizerResult>(), 128);
        assert_eq!(size_of::<VitsCfg>(), 56);
        assert_eq!(size_of::<KokoroCfg>(), 64);
        assert_eq!(size_of::<OfflineTtsModelCfg>(), 424);
        assert_eq!(offset_of!(OfflineTtsModelCfg, vits), 0);
        assert_eq!(offset_of!(OfflineTtsModelCfg, num_threads), 56);
        assert_eq!(offset_of!(OfflineTtsModelCfg, debug), 60);
        assert_eq!(offset_of!(OfflineTtsModelCfg, provider), 64);
        assert_eq!(offset_of!(OfflineTtsModelCfg, kokoro), 128);
        assert_eq!(size_of::<OfflineTtsCfg>(), 456);
        assert_eq!(offset_of!(OfflineTtsCfg, rule_fsts), 424);
        assert_eq!(offset_of!(OfflineTtsCfg, max_num_sentences), 432);
        assert_eq!(offset_of!(OfflineTtsCfg, rule_fars), 440);
        assert_eq!(offset_of!(OfflineTtsCfg, silence_scale), 448);
        assert_eq!(size_of::<GeneratedAudio>(), 16);
        assert_eq!(size_of::<GenerationCfg>(), 104);
        assert_eq!(offset_of!(GenerationCfg, speed), 4);
        assert_eq!(offset_of!(GenerationCfg, sid), 8);
    }

    #[test]
    fn multipart_extracts_file_part_only() {
        let ct = "multipart/form-data; boundary=XYZ";
        let body = b"--XYZ\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\n\r\n--XYZ\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\nContent-Type: audio/wav\r\n\r\nRIFFabcd\r\n--XYZ--\r\n";
        assert_eq!(
            extract_multipart_file(body, ct),
            Some(b"RIFFabcd".to_vec())
        );
        assert_eq!(extract_multipart_file(body, "application/json"), None);
    }

    #[test]
    fn wav_roundtrip_and_resample() {
        let pcm: Vec<f32> = (0..800).map(|i| (i as f32 / 800.0 * 0.5) - 0.25).collect();
        let wav = encode_wav_pcm16(&pcm, 24_000);
        let (decoded, rate) = decode_wav_mono(&wav).unwrap();
        assert_eq!(rate, 24_000);
        assert_eq!(decoded.len(), pcm.len());
        assert!((decoded[100] - pcm[100]).abs() < 0.001);
        let out = resample(&decoded, 24_000, 16_000);
        assert_eq!(out.len(), 533);
    }
}
