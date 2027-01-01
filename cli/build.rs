//! CLI 构建脚本：编译前把仓库根 `prompt/` 下的提示词模板同步到 `cli/prompts/`。
//!
//! 提示词唯一真相源在仓库根目录的 `prompt/`，`cli/prompts/` 只是构建产物（不入库）。
//! `src/template.rs` 用 `include_str!` 在编译期读取 `cli/prompts/*.tmpl`，因此复制必须
//! 发生在 rustc 编译之前——Cargo 会在编译本 crate 前先运行本脚本，正好满足这个时机。
//! `prompt/` 目录与其中每个模板都声明 rerun-if-changed，模板增删改都会触发重新同步。

use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};

/// 读取源目录下的全部 .tmpl 模板，按文件名排序返回。
fn read_templates(src: &Path) -> BTreeMap<String, Vec<u8>> {
    let entries = fs::read_dir(src)
        .unwrap_or_else(|e| panic!("读取提示词源目录失败 {}: {e}", src.display()));
    let mut files = BTreeMap::new();
    for entry in entries {
        let path: PathBuf = entry.expect("读取提示词源目录项失败").path();
        if !path.is_file() || path.extension().and_then(|s| s.to_str()) != Some("tmpl") {
            continue;
        }
        let name = path
            .file_name()
            .and_then(|s| s.to_str())
            .expect("提示词文件名不是合法 UTF-8")
            .to_string();
        let content = fs::read(&path)
            .unwrap_or_else(|e| panic!("读取提示词模板失败 {}: {e}", path.display()));
        println!("cargo:rerun-if-changed={}", path.display());
        files.insert(name, content);
    }
    if files.is_empty() {
        panic!("提示词源目录为空：{}", src.display());
    }
    files
}

fn main() {
    let manifest_dir = Path::new(env!("CARGO_MANIFEST_DIR"));
    let src = manifest_dir.join("../prompt");
    let dst = manifest_dir.join("prompts");
    println!("cargo:rerun-if-changed={}", src.display());

    let files = read_templates(&src);
    fs::create_dir_all(&dst)
        .unwrap_or_else(|e| panic!("创建 CLI 提示词目录失败 {}: {e}", dst.display()));

    // 删除源目录里已经不存在的旧模板，保证删除操作也能传播到 CLI 端。
    for entry in fs::read_dir(&dst).unwrap_or_else(|e| panic!("读取 CLI 提示词目录失败: {e}")) {
        let path = entry.expect("读取 CLI 提示词目录项失败").path();
        if path.extension().and_then(|s| s.to_str()) != Some("tmpl") {
            continue;
        }
        let name = path.file_name().and_then(|s| s.to_str()).unwrap_or("");
        if !files.contains_key(name) {
            let _ = fs::remove_file(&path);
        }
    }

    // 内容一致时不重写，避免每次构建都刷新 mtime。
    for (name, content) in &files {
        let path = dst.join(name);
        if fs::read(&path).map(|old| old == *content).unwrap_or(false) {
            continue;
        }
        fs::write(&path, content)
            .unwrap_or_else(|e| panic!("写入 CLI 提示词模板失败 {}: {e}", path.display()));
    }
}
