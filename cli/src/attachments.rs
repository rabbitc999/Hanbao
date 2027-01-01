//! 入站附件下载与图片编码（QQ / 微信通道共用）。
//!
//! 安全约束对齐 dsh-qqbot 的下载器：只允许 HTTPS（测试回环 HTTP 例外）、拒绝解析到
//! 私有 / 回环 / 链路本地地址的主机（SSRF 防护）、限制体积上限与超时。

use anyhow::{anyhow, Context, Result};
use base64::Engine as _;
use futures::StreamExt;
use image::codecs::jpeg::JpegEncoder;
use image::{DynamicImage, ImageBuffer, Rgb, RgbImage};
use std::io::Cursor;
use std::net::IpAddr;
use std::time::Duration;

/// 单张入站图片下载上限（10MB）。
pub const MAX_IMAGE_BYTES: usize = 10 * 1024 * 1024;
/// 单个入站文件下载上限（20MB）。
pub const MAX_FILE_BYTES: usize = 20 * 1024 * 1024;

/// 按魔数识别图片 MIME（不信平台声明的 Content-Type）。
pub fn sniff_image_mime(bytes: &[u8]) -> &'static str {
    if bytes.len() >= 8
        && bytes[0] == 0x89
        && bytes[1] == b'P'
        && bytes[2] == b'N'
        && bytes[3] == b'G'
    {
        return "image/png";
    }
    if bytes.len() >= 3 && bytes[0] == 0xFF && bytes[1] == 0xD8 && bytes[2] == 0xFF {
        return "image/jpeg";
    }
    if bytes.len() >= 6 && (&bytes[..6] == b"GIF87a" || &bytes[..6] == b"GIF89a") {
        return "image/gif";
    }
    if bytes.len() >= 12 && &bytes[..4] == b"RIFF" && &bytes[8..12] == b"WEBP" {
        return "image/webp";
    }
    if bytes.len() >= 2 && &bytes[..2] == b"BM" {
        return "image/bmp";
    }
    "application/octet-stream"
}

/// 图片 MIME → 落盘扩展名。
pub fn image_ext(bytes: &[u8]) -> &'static str {
    match sniff_image_mime(bytes) {
        "image/png" => "png",
        "image/jpeg" => "jpg",
        "image/gif" => "gif",
        "image/webp" => "webp",
        "image/bmp" => "bmp",
        _ => "bin",
    }
}

/// 字节 → `data:<mime>;base64,...`（OpenAI 兼容的多模态 image_url 用）。
pub fn image_data_url(bytes: &[u8]) -> String {
    format!(
        "data:{};base64,{}",
        sniff_image_mime(bytes),
        base64::engine::general_purpose::STANDARD.encode(bytes)
    )
}

/// 把 `//host/path` 补成 `https://host/path`。
pub fn normalize_url(url: &str) -> String {
    let u = url.trim();
    if u.starts_with("//") {
        format!("https:{u}")
    } else {
        u.to_string()
    }
}

fn is_private_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            let o = v4.octets();
            v4.is_loopback()
                || v4.is_private()
                || v4.is_link_local()
                || v4.is_unspecified()
                || v4.is_multicast()
                || o[0] == 0
                || (o[0] == 100 && (o[1] & 0xC0) == 64) // 100.64.0.0/10
        }
        IpAddr::V6(v6) => {
            v6.is_loopback() || v6.is_unspecified() || v6.is_multicast()
                || (v6.segments()[0] & 0xfe00) == 0xfc00 // ULA
                || (v6.segments()[0] & 0xffc0) == 0xfe80 // link-local
        }
    }
}

/// 校验 URL 并解析地址：只允许 https（`allow_loopback` 时允许 http + 回环，供单测/本机调试）；
/// 拒绝私有 / 回环 / 链路本地地址（防 SSRF）。
pub async fn check_url(url: &str, allow_loopback: bool) -> Result<url::Url> {
    let parsed = url::Url::parse(url).with_context(|| format!("非法 URL：{url}"))?;
    let scheme = parsed.scheme();
    let host = parsed
        .host_str()
        .ok_or_else(|| anyhow!("URL 缺少主机名"))?
        .to_string();
    let port = parsed
        .port_or_known_default()
        .unwrap_or(if scheme == "https" { 443 } else { 80 });
    let is_loopback_host = matches!(host.as_str(), "127.0.0.1" | "localhost" | "::1");
    if scheme == "http" {
        if !(allow_loopback && is_loopback_host) {
            anyhow::bail!("仅允许 HTTPS 链接，拒绝：{scheme}");
        }
    } else if scheme != "https" {
        anyhow::bail!("仅允许 HTTPS 链接，拒绝：{scheme}");
    }
    // 解析所有地址并逐个检查（防 DNS rebinding 到内网）
    let addrs: Vec<IpAddr> = match tokio::net::lookup_host((host.as_str(), port)).await {
        Ok(iter) => iter.map(|a| a.ip()).collect(),
        Err(e) => anyhow::bail!("解析附件主机失败 {host}：{e}"),
    };
    if addrs.is_empty() {
        anyhow::bail!("附件主机无解析结果：{host}");
    }
    for ip in addrs {
        if allow_loopback && is_loopback_host && ip.is_loopback() {
            continue;
        }
        if is_private_ip(ip) {
            anyhow::bail!("拒绝访问内网地址：{host} -> {ip}");
        }
    }
    Ok(parsed)
}

/// 下载 URL 内容（带 SSRF 校验、体积上限、30 秒超时）。通道生产路径 `allow_loopback=false`。
pub async fn download_url(url: &str, max_bytes: usize, allow_loopback: bool) -> Result<Vec<u8>> {
    let normalized = normalize_url(url);
    let _checked = check_url(&normalized, allow_loopback).await?;
    let client = reqwest::Client::builder()
        .timeout(Duration::from_secs(30))
        .redirect(reqwest::redirect::Policy::limited(3))
        .build()
        .context("构造附件下载客户端失败")?;
    let resp = client
        .get(&normalized)
        .send()
        .await
        .context("下载附件失败")?;
    let status = resp.status();
    if !status.is_success() {
        anyhow::bail!("附件下载 HTTP {status}");
    }
    if let Some(len) = resp.content_length() {
        if len as usize > max_bytes {
            anyhow::bail!("附件超过大小上限（{} > {} 字节）", len, max_bytes);
        }
    }
    let mut out: Vec<u8> = Vec::new();
    let mut stream = resp.bytes_stream();
    while let Some(chunk) = stream.next().await {
        let chunk = chunk.context("读取附件数据失败")?;
        if out.len() + chunk.len() > max_bytes {
            anyhow::bail!("附件超过大小上限（>{max_bytes} 字节）");
        }
        out.extend_from_slice(&chunk);
    }
    if out.is_empty() {
        anyhow::bail!("附件内容为空");
    }
    Ok(out)
}

/// 解析微信 CDN 的 `aes_key`（两种编码：base64(16 字节) 或 base64(32 位 hex 字符串)）。
pub fn parse_wx_aes_key(aes_key_b64: &str) -> Result<[u8; 16]> {
    let decoded = base64::engine::general_purpose::STANDARD
        .decode(aes_key_b64.trim())
        .map_err(|_| anyhow!("aes_key 不是合法 base64"))?;
    if decoded.len() == 16 {
        let mut out = [0u8; 16];
        out.copy_from_slice(&decoded);
        return Ok(out);
    }
    if decoded.len() == 32 && decoded.iter().all(|b| b.is_ascii_hexdigit()) {
        let s = std::str::from_utf8(&decoded).map_err(|_| anyhow!("aes_key 非法"))?;
        let mut out = [0u8; 16];
        for i in 0..16 {
            out[i] = u8::from_str_radix(&s[i * 2..i * 2 + 2], 16)
                .map_err(|_| anyhow!("aes_key 非法 hex"))?;
        }
        return Ok(out);
    }
    anyhow::bail!(
        "aes_key 无法解析为 16 字节密钥（解码长度={}）",
        decoded.len()
    );
}

/// 微信 CDN 图片的 AES-128-ECB（PKCS7）解密。`key_b64` 来自 `parse` 前的原始 base64 串。
pub fn decrypt_wx_image(ciphertext: &[u8], aes_key_b64: &str) -> Result<Vec<u8>> {
    use aes::cipher::{BlockDecrypt, KeyInit};
    let key = parse_wx_aes_key(aes_key_b64)?;
    if ciphertext.is_empty() || ciphertext.len() % 16 != 0 {
        anyhow::bail!("密文长度不是 16 的倍数");
    }
    let cipher =
        aes::Aes128::new_from_slice(&key).map_err(|_| anyhow!("AES-128 key 初始化失败"))?;
    let mut out = ciphertext.to_vec();
    for block in out.chunks_exact_mut(16) {
        cipher.decrypt_block(aes::cipher::generic_array::GenericArray::from_mut_slice(
            block,
        ));
    }
    // 去 PKCS7 padding
    let Some(&pad_byte) = out.last() else {
        anyhow::bail!("PKCS7 padding 非法：密文为空");
    };
    let pad = pad_byte as usize;
    if pad == 0
        || pad > 16
        || pad > out.len()
        || out[out.len() - pad..].iter().any(|b| *b as usize != pad)
    {
        anyhow::bail!("PKCS7 padding 非法");
    }
    out.truncate(out.len() - pad);
    Ok(out)
}

// ---------- 长图切分（与手机端 LongImageSlicer 逐项对齐） ----------

/// 单片长边上限；超过才等比缩。
pub const MAX_SLICE_EDGE: u32 = 1536;
/// 短边下限：短边 ≤1536 时保持原分辨率不缩，这是保中文可读的关键。
pub const MIN_SHORT_EDGE: u32 = 512;
/// 自适应切分时的输出短边上限：6 片稠密中文截图压在这之内才能守住 1.5MB 共享图片预算。
pub const ADAPT_MAX_SHORT_EDGE: u32 = 900;
/// 相邻切片重叠像素（约 10%）。
pub const OVERLAP: u32 = 128;
/// 单张长图最多几片。
pub const MAX_SLICES: usize = 6;
/// JPEG 编码质量。
pub const SLICE_QUALITY: u8 = 80;
/// 触发长图切分的最小短边。
pub const MIN_SLICE_SHORT_EDGE: u32 = 320;
/// 触发长图切分的宽高比阈值。
pub const LONG_RATIO: f32 = 2.5;
/// 长边超过此值且比例 >2.0 时也按长图切。
pub const LONG_EDGE_HINT: u32 = 2400;

/// 单个切片的裁剪框与输出尺寸（原图坐标）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SliceBox {
    pub x: u32,
    pub y: u32,
    pub width: u32,
    pub height: u32,
    pub out_width: u32,
    pub out_height: u32,
}

/// 一张图的完整处理计划。
#[derive(Debug, Clone)]
pub struct SlicePlan {
    /// EXIF 校正后的宽高。
    pub width: u32,
    pub height: u32,
    pub boxes: Vec<SliceBox>,
    /// true = 竖图沿 y 轴切，false = 横图沿 x 轴切。
    pub vertical: bool,
    pub sliced: bool,
    /// true = 即使自适应缩放后仍超过 MAX_SLICES，只保留前 6 段。
    pub truncated: bool,
}

impl SlicePlan {
    /// 拼进 prompt 的阅读顺序说明；普通图为空。
    pub fn note(&self) -> String {
        if self.truncated {
            return format!(
                "【长图过长，仅展示前 {} 段，完整内容可按需读取】",
                self.boxes.len()
            );
        }
        if !self.sliced || self.boxes.len() <= 1 {
            return String::new();
        }
        let dir = if self.vertical {
            "从上到下"
        } else {
            "从左到右"
        };
        format!("【长图，共 {} 段，按{dir}顺序拼接】", self.boxes.len())
    }

    /// 是否覆盖了原图长轴（单测验证用）。
    pub fn covers_long_axis(&self) -> bool {
        let long = self.width.max(self.height);
        let last = match self.boxes.last() {
            Some(b) => b,
            None => return false,
        };
        if self.vertical {
            last.y + last.height >= long
        } else {
            last.x + last.width >= long
        }
    }
}

/// 按 EXIF 校正后的尺寸计算切分计划。
pub fn slice_plan(width: u32, height: u32, orientation: u8) -> SlicePlan {
    let transposed = (5..=8).contains(&orientation);
    let w = if transposed {
        height.max(1)
    } else {
        width.max(1)
    };
    let h = if transposed {
        width.max(1)
    } else {
        height.max(1)
    };
    let short = w.min(h);
    let long = w.max(h);
    let vertical = h >= w;
    let ratio = long as f32 / short as f32;
    let sliced = short >= MIN_SLICE_SHORT_EDGE
        && (ratio > LONG_RATIO || (long > LONG_EDGE_HINT && ratio > 2.0));

    let initial_scale = if short > MAX_SLICE_EDGE {
        (MIN_SHORT_EDGE as f32 / short as f32).max(MAX_SLICE_EDGE as f32 / short as f32)
    } else {
        1.0
    };
    let clamp_edge = |v: f32| (v.round() as u32).clamp(1, MAX_SLICE_EDGE);

    if !sliced {
        let s = 1.0_f32.min(MAX_SLICE_EDGE as f32 / long as f32);
        return SlicePlan {
            width: w,
            height: h,
            boxes: vec![SliceBox {
                x: 0,
                y: 0,
                width: w,
                height: h,
                out_width: clamp_edge(w as f32 * s),
                out_height: clamp_edge(h as f32 * s),
            }],
            vertical,
            sliced: false,
            truncated: false,
        };
    }

    // 在原图坐标系里按给定缩放比算切片长边、重叠与步长
    let geometry = |s: f32| -> (u32, u32, u32) {
        let len = (MAX_SLICE_EDGE as f32 / s).round().max(1.0) as u32;
        let ov = (OVERLAP as f32 / s).round().max(1.0) as u32;
        (
            len,
            ov.min(len / 4),
            len.saturating_sub(ov.min(len / 4)).max(1),
        )
    };
    let needed_of = |geo: (u32, u32, u32)| -> usize {
        ((long.saturating_sub(geo.1) as f32 / geo.2 as f32).ceil() as u32).max(1) as usize
    };

    let mut scale = initial_scale;
    if needed_of(geometry(scale)) > MAX_SLICES {
        // 理想分辨率需要超过 6 片：不再直接截断尾部，而是自适应缩放让 6 片盖住全图。
        // 输出坐标里每片长 1536、相邻重叠 128，6 片最多覆盖 8576 输出像素；
        // 同时把短边压到 ADAPT_MAX_SHORT_EDGE 以内，守住当前轮 1.5MB 图片预算。
        let coverage_out = MAX_SLICES as u32 * MAX_SLICE_EDGE - (MAX_SLICES as u32 - 1) * OVERLAP;
        let fit_scale = (1.0_f32.min(coverage_out as f32 / long as f32))
            .min(ADAPT_MAX_SHORT_EDGE as f32 / short as f32);
        // 只有缩小后短边仍不低于触发阈值才自适应；极端长图（ratio >30）才保留截断兜底。
        if fit_scale * short as f32 >= MIN_SLICE_SHORT_EDGE as f32 {
            scale = fit_scale;
        }
    }

    let (slice_len, overlap, step) = geometry(scale);
    let needed = needed_of((slice_len, overlap, step));
    let count = needed.min(MAX_SLICES);
    let truncated = needed > MAX_SLICES;
    let mut boxes = Vec::with_capacity(count);
    for i in 0..count {
        let start = (i as u32) * step;
        let end = (start + slice_len).min(long);
        let length = end.saturating_sub(start).max(1);
        let (bw, bh) = if vertical { (w, length) } else { (length, h) };
        boxes.push(SliceBox {
            x: if vertical { 0 } else { start },
            y: if vertical { start } else { 0 },
            width: bw,
            height: bh,
            out_width: clamp_edge(bw as f32 * scale),
            out_height: clamp_edge(bh as f32 * scale),
        });
    }
    SlicePlan {
        width: w,
        height: h,
        boxes,
        vertical,
        sliced: true,
        truncated,
    }
}

/// 从 JPEG APP1 Exif 段解析 Orientation（TIFF IFD0 tag 0x0112）；失败返回 1。
pub fn exif_orientation(bytes: &[u8]) -> u8 {
    if bytes.len() < 12 || bytes[0] != 0xFF || bytes[1] != 0xD8 {
        return 1;
    }
    let mut pos = 2usize;
    while pos + 4 <= bytes.len() {
        if bytes[pos] != 0xFF {
            pos += 1;
            continue;
        }
        while pos < bytes.len() && bytes[pos] == 0xFF {
            pos += 1;
        }
        if pos >= bytes.len() {
            return 1;
        }
        let marker = bytes[pos];
        pos += 1;
        if marker == 0xD9 || marker == 0xDA {
            return 1;
        }
        if marker == 0x01 || (0xD0..=0xD7).contains(&marker) {
            continue;
        }
        if pos + 2 > bytes.len() {
            return 1;
        }
        let len = u16::from_be_bytes([bytes[pos], bytes[pos + 1]]) as usize;
        if len < 2 || pos + len > bytes.len() {
            return 1;
        }
        let seg = &bytes[pos + 2..pos + len];
        if marker == 0xE1 && seg.len() >= 12 && &seg[..6] == b"Exif\0\0" {
            return parse_tiff_orientation(&seg[6..]);
        }
        pos += len;
    }
    1
}

/// TIFF 头 + IFD0 里找 Orientation。
fn parse_tiff_orientation(tiff: &[u8]) -> u8 {
    if tiff.len() < 8 {
        return 1;
    }
    let little = &tiff[..2] == b"II";
    if !little && &tiff[..2] != b"MM" {
        return 1;
    }
    let u16_at = |at: usize| -> u16 {
        if at + 2 > tiff.len() {
            return 0;
        }
        let b = [tiff[at], tiff[at + 1]];
        if little {
            u16::from_le_bytes(b)
        } else {
            u16::from_be_bytes(b)
        }
    };
    let u32_at = |at: usize| -> u32 {
        if at + 4 > tiff.len() {
            return 0;
        }
        let b = [tiff[at], tiff[at + 1], tiff[at + 2], tiff[at + 3]];
        if little {
            u32::from_le_bytes(b)
        } else {
            u32::from_be_bytes(b)
        }
    };
    if u16_at(2) != 0x002A {
        return 1;
    }
    let ifd = u32_at(4) as usize;
    if ifd + 2 > tiff.len() {
        return 1;
    }
    let entries = u16_at(ifd) as usize;
    for i in 0..entries.min(128) {
        let at = ifd + 2 + i * 12;
        if at + 12 > tiff.len() {
            break;
        }
        if u16_at(at) == 0x0112 && u16_at(at + 2) == 3 {
            let v = u16_at(at + 8);
            return if (1..=8).contains(&v) { v as u8 } else { 1 };
        }
    }
    1
}

/// 图片预处理结果：切片 JPEG 字节列表与阅读顺序说明。
#[derive(Debug, Clone)]
pub struct ProcessedImage {
    pub slices: Vec<Vec<u8>>,
    pub width: u32,
    pub height: u32,
    pub note: String,
}

/// EXIF 校正 → 长图切片 / 普通图长边 ≤1536 → JPEG q80（透明通道合成白底）。
///
/// 解码或编码失败返回 Err，调用方按原图直出降级，不让一张坏图卡住整轮对话。
pub fn slice_long_image(bytes: &[u8]) -> Result<Vec<Vec<u8>>> {
    Ok(preprocess_image(bytes)?.slices)
}

/// 同 [slice_long_image]，同时返回校正后的尺寸与阅读顺序说明。
pub fn preprocess_image(bytes: &[u8]) -> Result<ProcessedImage> {
    let orientation = exif_orientation(bytes);
    let decoded = image::load_from_memory(bytes).context("解析图片失败")?;
    let oriented = apply_orientation(decoded, orientation);
    let plan = slice_plan(oriented.width(), oriented.height(), 1);
    let rgb = flatten_white(&oriented);
    let mut slices = Vec::with_capacity(plan.boxes.len());
    for b in &plan.boxes {
        let mut cropped = image::imageops::crop_imm(&rgb, b.x, b.y, b.width, b.height).to_image();
        if cropped.width() != b.out_width || cropped.height() != b.out_height {
            cropped = image::imageops::resize(
                &cropped,
                b.out_width,
                b.out_height,
                image::imageops::FilterType::Triangle,
            );
        }
        let mut out = Cursor::new(Vec::new());
        let encoder = JpegEncoder::new_with_quality(&mut out, SLICE_QUALITY);
        cropped
            .write_with_encoder(encoder)
            .context("编码 JPEG 切片失败")?;
        slices.push(out.into_inner());
    }
    Ok(ProcessedImage {
        width: plan.width,
        height: plan.height,
        slices,
        note: plan.note(),
    })
}

/// 按 EXIF Orientation 旋转 / 镜像。
fn apply_orientation(img: DynamicImage, orientation: u8) -> DynamicImage {
    use image::imageops::{flip_horizontal, flip_vertical, rotate180, rotate270, rotate90};
    match orientation {
        2 => DynamicImage::ImageRgb8(flip_horizontal(&img.to_rgb8())),
        3 => DynamicImage::ImageRgb8(rotate180(&img.to_rgb8())),
        4 => DynamicImage::ImageRgb8(flip_vertical(&img.to_rgb8())),
        5 => transpose_rgb(&img.to_rgb8()),
        6 => DynamicImage::ImageRgb8(rotate90(&img.to_rgb8())),
        7 => transverse_rgb(&img.to_rgb8()),
        8 => DynamicImage::ImageRgb8(rotate270(&img.to_rgb8())),
        _ => img,
    }
}

/// 主对角线转置（EXIF 5），输出尺寸 w×h → h×w。
fn transpose_rgb(src: &RgbImage) -> DynamicImage {
    let (w, h) = src.dimensions();
    let out = ImageBuffer::from_fn(h, w, |x, y| *src.get_pixel(y, x));
    DynamicImage::ImageRgb8(out)
}

/// 副对角线转置（EXIF 7），输出尺寸 w×h → h×w。
fn transverse_rgb(src: &RgbImage) -> DynamicImage {
    let (w, h) = src.dimensions();
    let out = ImageBuffer::from_fn(h, w, |x, y| *src.get_pixel(w - 1 - y, h - 1 - x));
    DynamicImage::ImageRgb8(out)
}

/// RGBA / 调色板 / 灰度统一成 RGB，透明像素与白底合成（否则模型看到黑底）。
fn flatten_white(img: &DynamicImage) -> RgbImage {
    let rgba = img.to_rgba8();
    ImageBuffer::from_fn(rgba.width(), rgba.height(), |x, y| {
        let p = rgba.get_pixel(x, y);
        let a = p[3] as f32 / 255.0;
        Rgb([
            (p[0] as f32 * a + 255.0 * (1.0 - a)).round() as u8,
            (p[1] as f32 * a + 255.0 * (1.0 - a)).round() as u8,
            (p[2] as f32 * a + 255.0 * (1.0 - a)).round() as u8,
        ])
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use aes::cipher::{BlockEncrypt, KeyInit};

    #[test]
    fn sniff_mime_and_data_url() {
        let png = [0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A, 1, 2];
        assert_eq!(sniff_image_mime(&png), "image/png");
        assert_eq!(image_ext(&png), "png");
        assert!(image_data_url(&png).starts_with("data:image/png;base64,"));
        assert_eq!(sniff_image_mime(&[0xFF, 0xD8, 0xFF, 0xE0]), "image/jpeg");
        assert_eq!(sniff_image_mime(b"GIF89a...."), "image/gif");
        assert_eq!(sniff_image_mime(b"RIFF\0\0\0\0WEBP"), "image/webp");
        assert_eq!(sniff_image_mime(b"plain bytes"), "application/octet-stream");
        assert_eq!(normalize_url("//cdn.example/a"), "https://cdn.example/a");
    }

    #[tokio::test]
    async fn ssrf_blocks_private_and_plain_http() {
        // 生产模式（不允许回环）拒绝 localhost / 127.0.0.1 与 http
        assert!(check_url("http://127.0.0.1:8080/a", false).await.is_err());
        assert!(check_url("https://127.0.0.1/a", false).await.is_err());
        assert!(check_url("https://10.0.0.1/a", false).await.is_err());
        assert!(check_url("https://169.254.169.254/latest/meta-data", false)
            .await
            .is_err());
        assert!(check_url("https://[::1]/a", false).await.is_err());
        assert!(check_url("file:///etc/passwd", false).await.is_err());
        // 测试回环模式允许 http://127.0.0.1
        assert!(check_url("http://127.0.0.1:8080/a", true).await.is_ok());
    }

    fn encrypt_wx(plain: &[u8], key_b64: &str) -> Vec<u8> {
        let key = parse_wx_aes_key(key_b64).unwrap();
        let cipher = aes::Aes128::new_from_slice(&key).unwrap();
        let pad = 16 - (plain.len() % 16);
        let mut data = plain.to_vec();
        for _ in 0..pad {
            data.push(pad as u8);
        }
        for block in data.chunks_exact_mut(16) {
            cipher.encrypt_block(aes::cipher::generic_array::GenericArray::from_mut_slice(
                block,
            ));
        }
        data
    }

    #[test]
    fn wx_aes_key_forms_and_ecb_decrypt() {
        let key_bytes = [7u8; 16];
        let b64 = base64::engine::general_purpose::STANDARD.encode(key_bytes);
        // 形式 1：base64(16 字节)
        let ct = encrypt_wx(b"hello wx image", &b64);
        assert_eq!(decrypt_wx_image(&ct, &b64).unwrap(), b"hello wx image");
        // 形式 2：base64(32 位 hex 字符串)
        let hex_str: String = key_bytes.iter().map(|b| format!("{b:02x}")).collect();
        let b64_hex = base64::engine::general_purpose::STANDARD.encode(hex_str.as_bytes());
        let ct2 = encrypt_wx(b"another image", &b64_hex);
        assert_eq!(decrypt_wx_image(&ct2, &b64_hex).unwrap(), b"another image");
        // 错 key / 坏数据
        let wrong = base64::engine::general_purpose::STANDARD.encode([9u8; 16]);
        assert!(decrypt_wx_image(&ct, &wrong).is_err());
        assert!(decrypt_wx_image(b"short", &b64).is_err());
    }

    #[tokio::test]
    async fn download_loopback_mock_and_limit() {
        use axum::{routing::get, Router};
        let app = Router::new()
            .route(
                "/img",
                get(|| async { vec![0x89u8, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3] }),
            )
            .route("/big", get(|| async { vec![1u8; 4096] }));
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            let _ = axum::serve(listener, app).await;
        });
        let data = download_url(&format!("http://{addr}/img"), 1024, true)
            .await
            .unwrap();
        assert_eq!(sniff_image_mime(&data), "image/png");
        // 超过上限
        assert!(download_url(&format!("http://{addr}/big"), 100, true)
            .await
            .is_err());
        // 生产模式不允许回环
        assert!(download_url(&format!("http://{addr}/img"), 1024, false)
            .await
            .is_err());
    }

    /// 构造带 Exif Orientation 的最小 JPEG 头，供方向解析单测。
    fn jpeg_with_orientation(orientation: u16, little_endian: bool) -> Vec<u8> {
        let mut tiff = Vec::new();
        tiff.extend_from_slice(if little_endian { b"II" } else { b"MM" });
        tiff.extend_from_slice(&if little_endian {
            42u16.to_le_bytes()
        } else {
            42u16.to_be_bytes()
        });
        tiff.extend_from_slice(&if little_endian {
            8u32.to_le_bytes()
        } else {
            8u32.to_be_bytes()
        });
        tiff.extend_from_slice(&1u16.to_le_bytes());
        tiff.extend_from_slice(&if little_endian {
            0x0112u16.to_le_bytes()
        } else {
            0x0112u16.to_be_bytes()
        }); // Orientation
        tiff.extend_from_slice(&if little_endian {
            3u16.to_le_bytes()
        } else {
            3u16.to_be_bytes()
        }); // SHORT
        tiff.extend_from_slice(&if little_endian {
            1u32.to_le_bytes()
        } else {
            1u32.to_be_bytes()
        }); // count
        let val = if little_endian {
            orientation.to_le_bytes()
        } else {
            orientation.to_be_bytes()
        };
        tiff.extend_from_slice(&[val[0], val[1], 0, 0]);
        let mut out = vec![0xFF, 0xD8];
        let seg_len = (6 + tiff.len() + 2) as u16;
        out.extend_from_slice(&[0xFF, 0xE1]);
        out.extend_from_slice(&seg_len.to_be_bytes());
        out.extend_from_slice(b"Exif\0\0");
        out.extend_from_slice(&tiff);
        out
    }

    #[test]
    fn slice_plan_long_screenshot_and_normal_image() {
        let p = slice_plan(1280, 6457, 1);
        assert!(p.sliced && !p.truncated && p.vertical);
        assert_eq!(p.boxes.len(), 5);
        assert!(p.covers_long_axis());
        assert_eq!(p.boxes[0].out_width, 1280);
        assert_eq!(p.boxes[0].out_height, 1536);
        assert_eq!(p.boxes[1].y, p.boxes[0].y + p.boxes[0].height - OVERLAP);
        assert!(p.note().contains("共 5 段"));

        // 普通 4:3 图不切，长边 ≤1536 不缩放
        let n = slice_plan(1600, 1200, 1);
        assert!(!n.sliced);
        assert_eq!(n.boxes.len(), 1);
        assert_eq!(n.boxes[0].out_width, 1536);
        assert_eq!(n.boxes[0].out_height, 1152);
    }

    #[test]
    fn slice_plan_adapts_to_cover_1280x10912_and_caps_extreme_ratio() {
        let adapted = slice_plan(1280, 10_912, 1);
        assert!(adapted.sliced && !adapted.truncated);
        assert_eq!(adapted.boxes.len(), MAX_SLICES);
        assert!(adapted.covers_long_axis());
        assert_eq!(adapted.boxes[0].out_width, ADAPT_MAX_SHORT_EDGE);
        assert!(adapted.boxes.iter().all(|b| b.out_height <= MAX_SLICE_EDGE));
        assert!(adapted.note().contains("共 6 段"));

        // 短边到触发下限、比例 62.5：自适应会把字缩得不可读，只能截断兜底
        let ultra = slice_plan(320, 20_000, 1);
        assert!(ultra.truncated);
        assert_eq!(ultra.boxes.len(), MAX_SLICES);
        assert!(!ultra.covers_long_axis());
        assert!(ultra.note().contains("仅展示前 6 段"));

        // EXIF 6 把 1280×6457 横/竖互换：原始 6457×1280 校正后仍是 1280×6457
        let rot = slice_plan(6457, 1280, 6);
        assert_eq!((rot.width, rot.height), (1280, 6457));
        assert_eq!(rot.boxes.len(), 5);
        assert_eq!(exif_orientation(&jpeg_with_orientation(6, true)), 6);
        assert_eq!(exif_orientation(&jpeg_with_orientation(8, false)), 8);
        assert_eq!(exif_orientation(&[0x89, b'P', b'N', b'G']), 1);
    }

    #[test]
    fn slice_long_image_decodes_and_overlaps() {
        // 400×3000 长截图：每行颜色按 y 编码，解码切片后核对顺序与重叠
        let mut img = RgbImage::new(400, 3000);
        for y in 0..3000 {
            let c = (y % 256) as u8;
            for x in 0..400 {
                img.put_pixel(x, y, Rgb([c, c, c]));
            }
        }
        let mut png_bytes = Cursor::new(Vec::new());
        DynamicImage::ImageRgb8(img)
            .write_to(&mut png_bytes, image::ImageFormat::Png)
            .unwrap();
        let slices = slice_long_image(&png_bytes.into_inner()).unwrap();
        assert_eq!(slices.len(), 3);
        let decoded: Vec<RgbImage> = slices
            .iter()
            .map(|b| image::load_from_memory(b).unwrap().to_rgb8())
            .collect();
        assert_eq!(decoded[0].dimensions(), (400, 1536));
        assert_eq!(decoded[1].dimensions(), (400, 1536));
        assert_eq!(decoded[2].dimensions(), (400, 3000 - 2 * (1536 - OVERLAP)));
        // 重叠区：第 1 片 y=1408..1535 与第 2 片 y=0..127 是同一段原图
        assert_eq!(decoded[0].get_pixel(0, 1408), decoded[1].get_pixel(0, 0));
        assert_eq!(decoded[1].get_pixel(0, 1408), decoded[2].get_pixel(0, 0));
        // 基本无损：JPEG q80 下像素值误差有限
        let a = decoded[0].get_pixel(10, 100)[0];
        assert!((a as i32 - 100).abs() < 12, "像素偏差过大：{a}");
    }
}
