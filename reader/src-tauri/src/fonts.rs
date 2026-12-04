//! 系统字体枚举: 供阅读排版设置选择本机已安装字体

use std::sync::OnceLock;

static SYSTEM_FONTS: OnceLock<Vec<String>> = OnceLock::new();

#[tauri::command]
pub async fn list_system_fonts() -> Result<Vec<String>, String> {
    if let Some(cached) = SYSTEM_FONTS.get() {
        return Ok(cached.clone());
    }
    let names = tauri::async_runtime::spawn_blocking(|| {
        let mut db = fontdb::Database::new();
        db.load_system_fonts();
        let mut names: Vec<String> = db
            .faces()
            .filter_map(|face| face.families.first().map(|(name, _)| name.clone()))
            .collect();
        names.sort();
        names.dedup();
        names
    })
    .await
    .map_err(|error| format!("读取系统字体失败: {error}"))?;
    let _ = SYSTEM_FONTS.set(names.clone());
    Ok(names)
}
