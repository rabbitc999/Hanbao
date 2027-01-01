//! 中转站语音音色目录：本机 Kokoro 中文音色与在线厂商公开音色。
//!
//! 为什么单独成表：手机端连的是局域网中转站，Base URL 里没有厂商域名，
//! 无法沿用 Android 的 ProviderCatalog 反查音色；由中转站按实际生效的
//! 上游协议 / 本机模型返回可选音色，手机端就能直接铺角色音色芯片。
//! 这里只含公开音色 ID 与显示名，不含任何上游地址或密钥。

use serde::Serialize;

// ---- 音色数据 ----

/** 一个可选音色；sid 仅本机 Kokoro 使用，在线音色为 None。 */
#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
pub struct VoiceOption {
    pub id: String,
    pub label: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub sid: Option<i32>,
}

/// 本机 Kokoro 中文音色，id 与 sid 对齐 Android KokoroVoices.kt。
const KOKORO_ZH: &[(&str, &str, i32)] = &[
    ("zf_xiaobei", "晓蓓（女）", 45),
    ("zf_xiaoni", "晓妮（女）", 46),
    ("zf_xiaoxiao", "晓晓（女）", 47),
    ("zf_xiaoyi", "晓伊（女）", 48),
    ("zm_yunjian", "云健（男）", 49),
    ("zm_yunxi", "云希（男）", 50),
    ("zm_yunxia", "云夏（男）", 51),
    ("zm_yunyang", "云扬（男）", 52),
];

/// 本机 Kokoro 默认音色 id，与 Android KokoroVoices.DEFAULT_ID 一致。
pub const KOKORO_DEFAULT_ID: &str = "zf_xiaoxiao";

/// 本机 Kokoro 中文音色的最大已知 sid，超出范围一律回退默认，避免原生层越界。
pub const KOKORO_MAX_SID: i32 = 52;

// ---- 对外查询 ----

/** 本机 Kokoro 的 8 个中文音色，供 /relay/audio/models 返回。 */
pub fn kokoro_voices() -> Vec<VoiceOption> {
    KOKORO_ZH
        .iter()
        .map(|(id, label, sid)| VoiceOption {
            id: (*id).into(),
            label: (*label).into(),
            sid: Some(*sid),
        })
        .collect()
}

/// 按 Kokoro 音色 id 查模型音色序号；未知 id 返回 None。
pub fn kokoro_sid(id: &str) -> Option<i32> {
    KOKORO_ZH
        .iter()
        .find(|(candidate, _, _)| *candidate == id)
        .map(|(_, _, sid)| *sid)
}

/// 按上游协议返回公开音色；与 Android ProviderCatalog.kt 的 ttsVoices 对齐。
/// 没有固定公开音色的协议（如 ElevenLabs）返回空表，由配置 voices 或手机端自定义补充。
pub fn upstream_voices(protocol: &str) -> Vec<VoiceOption> {
    let entries: &[(&str, &str)] = match protocol {
        "deepseek_tools" => &[
            ("stella", "海星（女声）"),
            ("tide", "暗潮（男声）"),
        ],
        "openai_speech" => &[
            ("alloy", "Alloy"),
            ("ash", "Ash"),
            ("coral", "Coral"),
            ("echo", "Echo"),
            ("fable", "Fable"),
            ("nova", "Nova"),
            ("onyx", "Onyx"),
            ("sage", "Sage"),
            ("shimmer", "Shimmer"),
        ],
        "dashscope_tts" => &[
            ("longanhuan_v3.1", "龙安欢_v3.1（女声）"),
            ("longyan_v3.1", "龙颜_v3.1（温暖女声）"),
            ("longcheng_v3.1", "龙橙_v3.1（磁性男声）"),
            ("longze_v3.1", "龙泽_v3.1（元气男声）"),
        ],
        "minimax_t2a" => &[
            ("female-shaonv", "少女音色"),
            ("female-tianmei", "甜美女性"),
            ("female-yujie", "御姐音色"),
            ("male-qn-qingse", "青涩青年"),
            ("male-qn-jingying", "精英青年"),
            ("junlang_nanyou", "俊朗男友"),
        ],
        _ => &[],
    };
    entries
        .iter()
        .map(|(id, label)| VoiceOption {
            id: (*id).into(),
            label: (*label).into(),
            sid: None,
        })
        .collect()
}

/// 解析配置里的自定义音色列表，格式 `id|显示名,id2|显示名2`（显示名可省略）。
/// 用于 ElevenLabs 这类音色 ID 只能在控制台获取的厂商，或补齐私有克隆音色。
pub fn parse_configured_voices(raw: &str) -> Vec<VoiceOption> {
    raw.split(',')
        .filter_map(|entry| {
            let entry = entry.trim();
            if entry.is_empty() {
                return None;
            }
            let (id, label) = match entry.split_once('|') {
                Some((id, label)) => (id.trim(), label.trim()),
                None => (entry, entry),
            };
            if id.is_empty() {
                return None;
            }
            Some(VoiceOption {
                id: id.into(),
                label: if label.is_empty() { id.into() } else { label.into() },
                sid: None,
            })
        })
        .collect()
}

// ---- 单元测试 ----
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn kokoro_voices_match_android_ids_and_sids() {
        let voices = kokoro_voices();
        assert_eq!(voices.len(), 8);
        assert_eq!(voices[0].id, "zf_xiaobei");
        assert_eq!(voices[0].sid, Some(45));
        assert_eq!(kokoro_sid(KOKORO_DEFAULT_ID), Some(47));
        assert_eq!(kokoro_sid("nonexistent"), None);
    }

    #[test]
    fn upstream_voices_and_configured_voices_are_parsed() {
        let ds = upstream_voices("deepseek_tools");
        assert_eq!(ds.len(), 2);
        assert_eq!(ds[0].id, "stella");
        assert!(upstream_voices("elevenlabs_tts").is_empty());
        let custom = parse_configured_voices("voice123|海星, tide");
        assert_eq!(custom.len(), 2);
        assert_eq!(custom[0].label, "海星");
        assert_eq!(custom[1].id, "tide");
        assert_eq!(custom[1].label, "tide");
    }
}
