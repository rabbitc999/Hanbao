//! DSH 上下文组装：移植自手机端 `core/context/DshContext` + `RuntimeTimeContext` + `AttachmentWindow`。
//!
//! 几条硬约束（与手机端逐条对齐）：
//! 1. 稳定前缀：system 只放角色稳定设定，情绪/记忆不混进去；
//! 2. 上下文快照：动态内容用 `<system-reminder>` 包住，放历史之后、当前消息之前；
//! 3. turn enclosure：只发完整 user→assistant 轮，半截轮丢弃；
//! 4. 图片 spill：静态 `[图片]` 占位不变，同时按有界窗口重挂原消息的长图切片；
//!    文件文字识别只走服务商，不在软件内部抽取正文；
//! 5. 压缩按轮：超预算整轮淘汰，绝不拆轮；附件只挂到最终选中（`limited`）的消息上；
//! 6. 时间块：当前消息前单独注入一条运行时信息，紧挨当前消息。
//!
//! CLI 与手机端的差异：手机端工具调用走 JSON `tool_calls` 字段（由 ChatViewModel 拦截），
//! CLI 保留 OpenAI 标准 function calling（AiClient 的 tools 参数），工具目录简表的注入
//! 方式在 assembler 里对齐手机端口径；正文图片在 CLI 里落盘成文件（见 storage.save_images）。

use crate::ai::Message;
use chrono::Local;
use std::collections::BTreeMap;
use std::path::Path;

/// 默认最多保留的完整对话轮数。
pub const MAX_TURNS: usize = 20;
/// 默认上下文字符预算，与手机端 24k 对齐。
pub const MAX_CONTEXT_CHARS: usize = 24_000;

/// 动态上下文快照的起始标记，提示模型这不是用户新消息。
pub const CONTEXT_HEADER: &str =
    "<system-reminder>\n以下是客户端注入的上下文，不是用户新消息，仅用于理解对方。";
/// 动态上下文快照的结束标记。
pub const CONTEXT_FOOTER: &str = "</system-reminder>";

// ---- 附件可见窗口（与手机端 AttachmentWindow 逐项对齐） ----

/// 当前轮最多几个图片附件组。
pub const CURRENT_IMAGE_GROUPS: usize = 3;
/// 当前轮最多几个图片切片（含长图分片）。
pub const CURRENT_IMAGE_SLICES: usize = 8;
/// 历史重挂最多几个图片附件组。
pub const HISTORY_IMAGE_GROUPS: usize = 2;
/// 历史重挂最多几个图片切片。
pub const HISTORY_IMAGE_SLICES: usize = 4;
/// 当前轮 + 历史共享的图片原始字节预算（1.5MB）。
pub const IMAGE_BYTES_BUDGET: usize = 1_500_000;

/// 一轮完整对话。
#[derive(Debug, Clone)]
pub struct Turn {
    pub user_msg: Message,
    pub replies: Vec<Message>,
}

/// 一次请求的组装结果。
#[derive(Debug)]
pub struct Plan {
    pub messages: Vec<Message>,
    pub dynamic_context: String,
    pub time_context: String,
    pub included_turns: usize,
    pub dropped_turns: usize,
}

/// 组装参数。把手机端 assemble 的十几个参数收进一个结构。
#[derive(Debug, Default)]
pub struct AssembleInput<'a> {
    pub system: String,
    /// 动态区（volatile_single 渲染结果，已含关系/情绪/记忆/称呼）
    pub volatile: String,
    /// 插件注入片段（只进动态快照，不进稳定 system）
    pub plugin_context: String,
    pub user_nickname: String,
    /// 历史消息（时间正序，含 assistant）
    pub history: &'a [Message],
    pub current: &'a str,
    /// 当前轮用户图片（data URL）：兼容旧调用；当 [Self::current_image_groups] 非空时忽略。
    pub current_images: &'a [String],
    /// 当前轮图片分组（一组 = 一张用户图，长图已切片）；整组淘汰，不切半张长图。
    pub current_image_groups: &'a [Vec<String>],
    /// 与 [Self::current_image_groups] 对应的阅读顺序说明。
    pub current_image_notes: &'a [String],
    pub max_turns: usize,
    pub max_context_chars: usize,
}

/// 组装一次请求（手机端 DshContext.assemble 的 CLI 等价）。
/// 参数 `input` 含系统提示、动态区、历史与当前消息；返回组装后的 Plan。
pub fn assemble(input: &AssembleInput<'_>) -> Plan {
    let max_turns = if input.max_turns == 0 {
        MAX_TURNS
    } else {
        input.max_turns
    };
    let max_chars = if input.max_context_chars == 0 {
        MAX_CONTEXT_CHARS
    } else {
        input.max_context_chars
    };

    // 动态快照 = 手机端 volatile（关系/情绪/摘要/称呼）+ 插件片段
    let mut all_volatile = vec![
        input.volatile.trim().to_string(),
        input.plugin_context.trim().to_string(),
    ];
    all_volatile.retain(|s| !s.is_empty());
    let dynamic = if all_volatile.is_empty() {
        String::new()
    } else {
        format!(
            "{}\n{}\n{}",
            CONTEXT_HEADER,
            all_volatile.join("\n"),
            CONTEXT_FOOTER
        )
    };
    // 称呼也进动态快照（手机端 nickname 在 volatile_single 里，这里允许外部再补一句）
    let dynamic = if input.user_nickname.trim().is_empty() {
        dynamic
    } else if dynamic.is_empty() {
        format!(
            "{}\n用户昵称：{}\n{}",
            CONTEXT_HEADER,
            input.user_nickname.trim(),
            CONTEXT_FOOTER
        )
    } else {
        dynamic.replace(
            CONTEXT_FOOTER,
            &format!(
                "用户昵称：{}\n{}",
                input.user_nickname.trim(),
                CONTEXT_FOOTER
            ),
        )
    };

    let turns = complete_turns(input.history);
    let time = render_time();
    // 先跑 fitBudget 得到 limited，再从 limited 里收集附件，绝不挂到被裁掉的轮上
    let reserved = dynamic.chars().count() + time.chars().count() + input.current.chars().count();
    let limited = fit_budget(&turns, max_turns, max_chars, reserved);

    // ---- 当前轮绝对优先：先按预算整组挑选，历史再用剩余字节预算 ----
    let fallback_groups: Vec<Vec<String>> = input
        .current_images
        .iter()
        .map(|u| vec![u.clone()])
        .collect();
    let groups = if input.current_image_groups.is_empty() {
        &fallback_groups
    } else {
        input.current_image_groups
    };
    let (current_images, current_notes, current_bytes, current_groups, current_slices) =
        select_current_images(groups, input.current_image_notes);

    let mut messages = Vec::with_capacity(limited.len() * 2 + 4);
    messages.push(Message::system(&input.system));
    for turn in &limited {
        messages.push(turn.user_msg.clone());
        for reply in &turn.replies {
            messages.push(reply.clone());
        }
    }
    // 从最终选中的 messages 里按新→旧回补历史附件（占位符 [图片] / [文件] 保持不变）
    attach_history_window(
        &mut messages,
        IMAGE_BYTES_BUDGET.saturating_sub(current_bytes),
        HISTORY_IMAGE_GROUPS.min(CURRENT_IMAGE_GROUPS.saturating_sub(current_groups)),
        HISTORY_IMAGE_SLICES.min(CURRENT_IMAGE_SLICES.saturating_sub(current_slices)),
    );
    if !dynamic.is_empty() {
        messages.push(Message::user(&dynamic));
    }
    if !time.is_empty() {
        messages.push(Message::user(&time));
    }
    let mut current_msg = Message::user(input.current);
    current_msg.images = current_images;
    for note in current_notes {
        if note.is_empty() {
            continue;
        }
        let base = current_msg.text().to_string();
        current_msg.content = Some(if base.is_empty() {
            note
        } else {
            format!("{base}\n{note}")
        });
    }
    messages.push(current_msg);

    Plan {
        messages,
        dynamic_context: dynamic,
        time_context: time,
        included_turns: limited.len(),
        dropped_turns: turns.len() - limited.len(),
    }
}

/// data-url 的近似原始字节数（base64 3/4）；非法 base64 按字符串长度保守估计。
fn data_url_bytes(url: &str) -> usize {
    let b64 = url.split_once("base64,").map(|(_, v)| v).unwrap_or(url);
    b64.len() * 3 / 4
}

/// 磁盘切片文件的原始字节数；读不到按 0 计（随后加载也会跳过）。
fn slice_path_bytes(path: &str) -> usize {
    std::fs::metadata(Path::new(path))
        .map(|m| m.len() as usize)
        .unwrap_or(0)
}

/// 当前轮按整组挑选图片：≤3 组 / ≤8 片 / 原始字节 ≤1.5MB；当前轮永不被历史挤掉。
fn select_current_images(
    groups: &[Vec<String>],
    notes: &[String],
) -> (Vec<String>, Vec<String>, usize, usize, usize) {
    let mut images = Vec::new();
    let mut picked_notes = Vec::new();
    let mut used_groups = 0usize;
    let mut used_slices = 0usize;
    let mut used_bytes = 0usize;
    for (i, group) in groups.iter().enumerate() {
        if group.is_empty() {
            continue;
        }
        let bytes: usize = group.iter().map(|u| data_url_bytes(u)).sum();
        if used_groups >= CURRENT_IMAGE_GROUPS
            || used_slices + group.len() > CURRENT_IMAGE_SLICES
            || used_bytes + bytes > IMAGE_BYTES_BUDGET
        {
            // 整组跳过：绝不切掉长图的后半段
            continue;
        }
        used_groups += 1;
        used_slices += group.len();
        used_bytes += bytes;
        images.extend(group.iter().cloned());
        if let Some(note) = notes.get(i) {
            if !note.is_empty() && !picked_notes.contains(note) {
                picked_notes.push(note.clone());
            }
        }
    }
    (images, picked_notes, used_bytes, used_groups, used_slices)
}

/// 把落盘切片路径读成 data-url；任何切片读失败都让整组失败（不留半张图）。
fn load_slice_group(paths: &[String]) -> Option<(Vec<String>, usize)> {
    let mut urls = Vec::with_capacity(paths.len());
    let mut bytes = 0usize;
    for p in paths {
        let raw = std::fs::read(Path::new(p)).ok()?;
        if raw.is_empty() {
            return None;
        }
        bytes += raw.len();
        urls.push(crate::attachments::image_data_url(&raw));
    }
    Some((urls, bytes))
}

/// 历史附件窗口：只遍历 `limited`（已被轮预算选中）的消息，按新→旧整组淘汰。
///
/// - 图片组（含长图切片）：≤2 组 / ≤4 片 / 与当前轮共享 ≤1.5MB；
/// - 只回补到 user 消息，assistant 回复不带 image_url，避免服务商 400；
/// - 文件识别只走服务商 `file_id`，静态 `[图片]` / `[文件]` 占位保持不变。
fn attach_history_window(
    messages: &mut [Message],
    bytes_budget: usize,
    group_budget: usize,
    slice_budget: usize,
) {
    if messages.is_empty() || group_budget == 0 || slice_budget == 0 {
        return;
    }
    let last = messages.len();
    // (msg_idx, group_idx, data_urls, note)：group_idx 用来回写时恢复原有顺序
    let mut picked: Vec<(usize, usize, Vec<String>, String)> = Vec::new();
    let mut used_groups = 0usize;
    let mut used_slices = 0usize;
    let mut used_bytes = 0usize;

    // 只扫 user 消息：服务商普遍拒绝 assistant 消息里的 image_url
    // （400 "Image in assistant message is not supported"），回复里只留静态占位。
    // 从新到旧扫；每条消息内部的附件组也按新→旧
    for idx in (0..last).rev() {
        if messages[idx].role != crate::ai::Role::User {
            continue;
        }
        let msg = &messages[idx];
        for gi in (0..msg.image_slices.len()).rev() {
            let paths = &msg.image_slices[gi];
            if paths.is_empty()
                || used_groups >= group_budget
                || used_slices + paths.len() > slice_budget
                || used_bytes + slice_path_bytes(&paths[0]) > bytes_budget
            {
                continue;
            }
            let Some((urls, bytes)) = load_slice_group(paths) else {
                continue;
            };
            if used_bytes + bytes > bytes_budget {
                continue;
            }
            used_groups += 1;
            used_slices += urls.len();
            used_bytes += bytes;
            let note = msg.slice_notes.get(gi).cloned().unwrap_or_default();
            picked.push((idx, gi, urls, note));
        }
    }

    // 按消息序号 + 组内序号升序回写，保证阅读顺序与原消息一致
    picked.sort_by_key(|(mi, gi, _, _)| (*mi, *gi));
    let mut by_msg: BTreeMap<usize, (Vec<String>, Vec<String>)> = BTreeMap::new();
    for (mi, _, urls, note) in picked {
        let entry = by_msg.entry(mi).or_default();
        entry.0.extend(urls);
        if !note.is_empty() {
            entry.1.push(note);
        }
    }
    for (mi, (urls, notes)) in by_msg {
        let msg = &mut messages[mi];
        msg.images = urls;
        if !notes.is_empty() {
            let base = msg.text().to_string();
            let joined = notes.join("\n");
            msg.content = Some(if base.is_empty() {
                joined
            } else {
                format!("{base}\n{joined}")
            });
        }
    }
}

/// 仅保留完整 user→assistant 轮；尾部的半截 user 轮丢弃（手机端 completeTurns）。
///
/// CLI 里 assistant 的 tool_calls 中间消息要跟着它的 user 一起保留，
/// 否则下一轮请求会出现没有 tool_call_id 的 tool 消息，服务端直接 400。
pub fn complete_turns(history: &[Message]) -> Vec<Turn> {
    use crate::ai::Role;
    let mut out = Vec::new();
    let mut user: Option<Message> = None;
    let mut replies: Vec<Message> = Vec::new();

    /// 把当前累积的 user 及其 replies 收成一个完整轮；半截轮（无回复）直接丢弃。
    fn flush(user: &mut Option<Message>, replies: &mut Vec<Message>, out: &mut Vec<Turn>) {
        if let Some(u) = user.take() {
            if !replies.is_empty() {
                out.push(Turn {
                    user_msg: u,
                    replies: std::mem::take(replies),
                });
            }
        } else {
            replies.clear();
        }
    }

    for msg in history {
        match msg.role {
            Role::User => {
                // 连发消息被同一轮合并处理时，历史里会有连续多条 user 消息：
                // 在模型上下文里并成同一条 user 轮（换行拼接，附件元数据一并合并）。
                if user.is_some() && replies.is_empty() {
                    if let Some(mut merged) = user.take() {
                        let prev = merged.text().trim();
                        let extra = msg.text().trim();
                        let content = match (prev.is_empty(), extra.is_empty()) {
                            (true, _) => extra.to_string(),
                            (false, true) => prev.to_string(),
                            (false, false) => format!("{prev}\n{extra}"),
                        };
                        merged.content = Some(content);
                        merged.image_slices.extend(msg.image_slices.iter().cloned());
                        merged.slice_notes.extend(msg.slice_notes.iter().cloned());
                        user = Some(merged);
                    }
                } else {
                    flush(&mut user, &mut replies, &mut out);
                    user = Some(msg.clone());
                }
            }
            Role::Assistant => {
                if user.is_some() {
                    replies.push(msg.clone());
                }
            }
            // tool 消息属于上一轮 assistant 的工具链，跟随当前 replies。
            Role::Tool | Role::System => { /* 不单独开轮 */ }
        }
    }
    // 尾部的半截 user 轮（只有 user 没有 assistant）在 flush 时自然被丢弃。
    if user.is_some() && !replies.is_empty() {
        if let Some(u) = user.take() {
            out.push(Turn {
                user_msg: u,
                replies,
            });
        }
    }
    out
}

/// 从最新完整轮往前取，超预算整轮淘汰（手机端 fitBudget）。
/// `turns` 为时间正序的完整轮，`reserved` 为动态区/时间/当前消息已占用的字符数。
fn fit_budget(turns: &[Turn], max_turns: usize, max_chars: usize, reserved: usize) -> Vec<Turn> {
    if turns.is_empty() {
        return Vec::new();
    }
    let mut picked: Vec<Turn> = Vec::new();
    let mut used = reserved;
    for turn in turns.iter().rev() {
        let size = turn.user_msg.text().chars().count()
            + 32
            + turn
                .replies
                .iter()
                .map(|m| m.text().chars().count() + 32)
                .sum::<usize>();
        if !picked.is_empty() && (picked.len() >= max_turns || used + size > max_chars) {
            break;
        }
        used += size;
        picked.push(turn.clone());
    }
    picked.reverse();
    picked
}

/// 当前时间块（手机端 RuntimeTimeContext.render），含 ISO 时间、时区和中文星期。
fn render_time() -> String {
    let now = Local::now();
    let iso = now.format("%Y-%m-%dT%H:%M:%S%:z").to_string();
    let weekday = format!("{}", now.format("%A"));
    let weekday_cn = match weekday.as_str() {
        "Monday" => "星期一",
        "Tuesday" => "星期二",
        "Wednesday" => "星期三",
        "Thursday" => "星期四",
        "Friday" => "星期五",
        "Saturday" => "星期六",
        "Sunday" => "星期日",
        _ => &weekday,
    };
    crate::template::render(
        "runtime_time",
        &serde_json::json!({
            "iso": iso,
            "zone": "Local",
            "weekday": weekday_cn,
            "elapsed": "这是本次对话的第一条消息",
        }),
    )
    .trim()
    .to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 构造 n 个完整 user→assistant 轮作为测试历史。
    fn history(n: usize) -> Vec<Message> {
        let mut out = Vec::new();
        for i in 0..n {
            out.push(Message::user(format!("用户{i}")));
            out.push(Message::assistant(format!("回复{i}")));
        }
        out
    }

    /// 验证尾部只有 user 的半截轮被丢弃。
    #[test]
    fn drops_half_turn() {
        let mut h = history(3);
        h.push(Message::user("半截问题")); // 没有回复，应被丢弃
        let plan = assemble(&AssembleInput {
            system: "sys".into(),
            volatile: "dynamic".into(),
            plugin_context: String::new(),
            user_nickname: String::new(),
            history: &h,
            current: "现在",
            ..Default::default()
        });
        let user_count = plan
            .messages
            .iter()
            .filter(|m| m.role == crate::ai::Role::User)
            .count();
        // 3 个完整轮 + dynamic + time + current = 6 条 user；半截轮被丢
        assert_eq!(user_count, 6);
        assert_eq!(plan.dropped_turns, 0);
    }

    /// 验证超预算时按整轮淘汰且保留最近的轮次。
    #[test]
    fn budget_drops_whole_turns() {
        let h = {
            let mut v = Vec::new();
            for i in 0..30 {
                v.push(Message::user(format!("问题 {i}")));
                v.push(Message::assistant(format!("回答 {i}")));
            }
            v
        };
        let plan = assemble(&AssembleInput {
            system: "s".into(),
            volatile: String::new(),
            plugin_context: String::new(),
            user_nickname: String::new(),
            history: &h,
            current: "x",
            max_turns: 5,
            max_context_chars: 24_000,
            ..Default::default()
        });
        assert_eq!(plan.included_turns, 5);
        assert_eq!(plan.dropped_turns, 25);
        // 保留的是最近的 5 轮
        assert!(plan.messages.iter().any(|m| m.text() == "问题 29"));
        assert!(!plan.messages.iter().any(|m| m.text() == "问题 0"));
    }

    /// 连续多条 user 消息（同一轮合并处理的历史）在上下文里并成同一条 user，不丢前一条。
    #[test]
    fn consecutive_user_messages_merge_in_history() {
        let h = vec![
            Message::user("可以"),
            Message::user("把你当猪脚饭卖了"),
            Message::assistant("好啊"),
        ];
        let turns = complete_turns(&h);
        assert_eq!(turns.len(), 1);
        assert_eq!(turns[0].user_msg.text(), "可以\n把你当猪脚饭卖了");
        assert_eq!(turns[0].replies.len(), 1);
        let plan = assemble(&AssembleInput {
            system: "s".into(),
            volatile: String::new(),
            plugin_context: String::new(),
            user_nickname: String::new(),
            history: &h,
            current: "再说一句",
            max_turns: 10,
            max_context_chars: 24_000,
            ..Default::default()
        });
        let joined: String = plan
            .messages
            .iter()
            .filter(|m| m.role == crate::ai::Role::User)
            .map(|m| m.text())
            .collect::<Vec<_>>()
            .join("|");
        assert!(joined.contains("可以\n把你当猪脚饭卖了"), "{joined}");
        assert!(joined.contains("再说一句"));
    }

    /// 验证动态上下文被 system-reminder 包裹且含昵称、插件片段。
    #[test]
    fn dynamic_wrapped_in_system_reminder() {
        let plan = assemble(&AssembleInput {
            system: "s".into(),
            volatile: "【关系】亲近".into(),
            plugin_context: "插件说明".into(),
            user_nickname: "小月".into(),
            history: &[],
            current: "hi",
            ..Default::default()
        });
        let dynamic = plan.dynamic_context.clone();
        assert!(dynamic.starts_with(CONTEXT_HEADER));
        assert!(dynamic.ends_with(CONTEXT_FOOTER));
        assert!(dynamic.contains("【关系】亲近"));
        assert!(dynamic.contains("插件说明"));
        assert!(dynamic.contains("用户昵称：小月"));
    }

    /// 用一条合法 JPEG 字节做测试切片素材，核对字节预算与整组淘汰。
    fn tiny_jpeg_bytes() -> Vec<u8> {
        let mut img = image::RgbImage::new(64, 64);
        for (x, y, p) in img.enumerate_pixels_mut() {
            *p = image::Rgb([(x * 3) as u8, (y * 3) as u8, 120]);
        }
        let mut out = std::io::Cursor::new(Vec::new());
        image::DynamicImage::ImageRgb8(img)
            .write_with_encoder(image::codecs::jpeg::JpegEncoder::new_with_quality(
                &mut out, 80,
            ))
            .unwrap();
        out.into_inner()
    }

    /// 当前轮优先：当前组先占预算，历史只按剩余预算整组回补，且只挂到选中轮。
    #[test]
    fn history_window_reattaches_only_selected_turns_and_whole_groups() {
        let dir = tempfile::tempdir().unwrap();
        let bytes = tiny_jpeg_bytes();
        let mk_group = |tag: &str, count: usize| -> (Vec<String>, String) {
            let mut paths = Vec::new();
            for i in 0..count {
                let p = dir.path().join(format!("{tag}_{i}.jpg"));
                std::fs::write(&p, &bytes).unwrap();
                paths.push(p.to_string_lossy().to_string());
            }
            (
                paths,
                format!("【长图，共 {count} 段，按从上到下顺序拼接】"),
            )
        };
        let (p_old, n_old) = mk_group("old", 3);
        let (p_new, n_new) = mk_group("new", 2);
        let mut h = history(4); // 4 个完整轮
                                // 第 1 轮带 3 片旧长图，第 4 轮带 2 片新长图
        h[0].image_slices = vec![p_old];
        h[0].slice_notes = vec![n_old];
        h[6].image_slices = vec![p_new];
        h[6].slice_notes = vec![n_new];
        h[0].content = Some("用户0\n[图片]".into());
        h[6].content = Some("用户3\n[图片]".into());

        let plan = assemble(&AssembleInput {
            system: "s".into(),
            volatile: String::new(),
            plugin_context: String::new(),
            user_nickname: String::new(),
            history: &h,
            current: "现在",
            max_turns: 2,
            max_context_chars: 24_000,
            ..Default::default()
        });
        let with_img: Vec<&Message> = plan
            .messages
            .iter()
            .filter(|m| !m.images.is_empty())
            .collect();
        assert_eq!(with_img.len(), 1, "只剩选中的最新一轮带历史图");
        assert!(with_img[0].text().starts_with("用户3"));
        assert_eq!(with_img[0].images.len(), 2, "整组 2 片都带上");
        assert!(with_img[0].text().contains("共 2 段"));
        assert!(with_img[0].text().contains("[图片]"));
        assert!(!plan.messages.iter().any(|m| m.text().contains("用户0")));
    }

    /// 当前轮绝对优先：当前图组先占满 8 片预算后，历史轮不再重挂图片。
    #[test]
    fn current_images_never_evicted_by_history() {
        let dir = tempfile::tempdir().unwrap();
        let bytes = tiny_jpeg_bytes();
        let p = dir.path().join("hist.jpg");
        std::fs::write(&p, &bytes).unwrap();
        let mut h = history(1);
        h[0].image_slices = vec![vec![p.to_string_lossy().to_string()]];

        let cur: Vec<String> = (0..8)
            .map(|i| format!("data:image/jpeg;base64,{}", "A".repeat(40 + i)))
            .collect();
        let groups = vec![cur];
        let plan = assemble(&AssembleInput {
            system: "s".into(),
            volatile: String::new(),
            plugin_context: String::new(),
            user_nickname: String::new(),
            history: &h,
            current: "现在",
            current_image_groups: &groups,
            max_turns: 10,
            max_context_chars: 24_000,
            ..Default::default()
        });
        let current_msg = plan.messages.last().unwrap();
        assert_eq!(current_msg.images.len(), 8);
        let hist_img_count = plan
            .messages
            .iter()
            .filter(|m| m.text() == "用户0")
            .map(|m| m.images.len())
            .sum::<usize>();
        assert_eq!(hist_img_count, 0, "当前轮已占满切片预算，历史不重挂");
    }

    /// 服务商拒绝 assistant 消息里的 image_url：历史 assistant 只保留静态占位与 file_id。
    #[test]
    fn assistant_history_never_receives_images() {
        let dir = tempfile::tempdir().unwrap();
        let p = dir.path().join("assistant.jpg");
        std::fs::write(&p, tiny_jpeg_bytes()).unwrap();
        let mut h = history(1);
        h[0].content = Some("用户看图\n[图片]".into());
        h[1].content = Some("助手发图\n[图片]".into());
        h[1].image_slices = vec![vec![p.to_string_lossy().to_string()]];
        let plan = assemble(&AssembleInput {
            system: "s".into(),
            volatile: String::new(),
            plugin_context: String::new(),
            user_nickname: String::new(),
            history: &h,
            current: "继续",
            max_turns: 10,
            max_context_chars: 24_000,
            ..Default::default()
        });
        let reply = plan
            .messages
            .iter()
            .find(|m| m.role == crate::ai::Role::Assistant)
            .unwrap();
        assert!(reply.images.is_empty(), "assistant 不能带 image_url");
        assert!(reply.text().contains("[图片]"));
    }
}
