//! Tauri command bridge for the pure-Rust local hybrid knowledge index (R2-S1).
//! Index file is loaded lazily on first command invocation so cold start stays unaffected.

use std::{fs, path::PathBuf, sync::Mutex};

use serde::{Deserialize, Serialize};
use tauri::Manager;

use crate::knowledge_index_core::{
    verify_citations, ChunkHit, ChunkRecord, HybridIndex, IndexStats, SpoilerHorizon,
};

#[derive(Default)]
pub struct KnowledgeIndexState(pub Mutex<Option<HybridIndex>>);

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UpsertChunkInput {
    pub id: String,
    pub book_id: String,
    #[serde(default = "default_format")]
    pub format: String,
    #[serde(default)]
    pub spine_index: i32,
    #[serde(default)]
    pub block_index: i32,
    #[serde(default)]
    pub page_number: i32,
    #[serde(default)]
    pub chapter: String,
    #[serde(default)]
    pub locator: String,
    pub text: String,
    #[serde(default)]
    pub char_hash: String,
    #[serde(default)]
    pub vector_i8: Option<Vec<i8>>,
    #[serde(default = "default_scale")]
    pub vector_scale: f32,
}

fn default_format() -> String {
    "epub".into()
}

fn default_scale() -> f32 {
    1.0
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HorizonInput {
    pub max_spine_index: Option<i32>,
    pub max_block_index: Option<i32>,
    pub max_page_number: Option<i32>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SearchInput {
    pub query: String,
    pub book_id: Option<String>,
    pub horizon: Option<HorizonInput>,
    pub query_vector_i8: Option<Vec<i8>>,
    #[serde(default = "default_limit")]
    pub limit: usize,
}

fn default_limit() -> usize {
    8
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct HitDto {
    pub chunk_id: String,
    pub book_id: String,
    pub chapter: String,
    pub locator: String,
    pub spine_index: i32,
    pub block_index: i32,
    pub page_number: i32,
    pub snippet: String,
    pub score: f32,
    pub matched_terms: Vec<String>,
}

impl From<ChunkHit> for HitDto {
    fn from(h: ChunkHit) -> Self {
        Self {
            chunk_id: h.chunk_id,
            book_id: h.book_id,
            chapter: h.chapter,
            locator: h.locator,
            spine_index: h.spine_index,
            block_index: h.block_index,
            page_number: h.page_number,
            snippet: h.snippet,
            score: h.score,
            matched_terms: h.matched_terms,
        }
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct StatsDto {
    pub chunk_count: usize,
    pub book_count: usize,
    pub term_count: usize,
    pub vector_chunk_count: usize,
}

impl From<IndexStats> for StatsDto {
    fn from(s: IndexStats) -> Self {
        Self {
            chunk_count: s.chunk_count,
            book_count: s.book_count,
            term_count: s.term_count,
            vector_chunk_count: s.vector_chunk_count,
        }
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct VerifyCitationsDto {
    pub sanitized_answer: String,
    pub verified_refs: Vec<String>,
    pub stripped_refs: Vec<String>,
}

fn index_path(app: &tauri::AppHandle) -> Result<PathBuf, String> {
    let base = app
        .path()
        .app_data_dir()
        .map_err(|e| format!("app_data_dir unavailable: {e}"))?;
    Ok(base.join("knowledge_index").join("chunks.pwidx"))
}

fn ensure_loaded<'a>(
    guard: &'a mut Option<HybridIndex>,
    path: &PathBuf,
) -> &'a mut HybridIndex {
    guard.get_or_insert_with(|| match fs::read_to_string(path) {
        Ok(raw) => HybridIndex::deserialize_compact(&raw),
        Err(_) => HybridIndex::new(),
    })
}

fn persist_index(idx: &HybridIndex, path: &PathBuf) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).map_err(|e| format!("mkdir failed: {e}"))?;
    }
    let tmp = path.with_extension("pwidx.tmp");
    fs::write(&tmp, idx.serialize_compact()).map_err(|e| format!("write failed: {e}"))?;
    fs::rename(&tmp, path).map_err(|e| format!("rename failed: {e}"))?;
    Ok(())
}

#[tauri::command]
pub async fn knowledge_index_upsert(
    app: tauri::AppHandle,
    chunks: Vec<UpsertChunkInput>,
) -> Result<StatsDto, String> {
    let path = index_path(&app)?;
    tauri::async_runtime::spawn_blocking(move || {
        let state = app.state::<KnowledgeIndexState>();
        let mut guard = state.0.lock().map_err(|_| "index lock poisoned".to_string())?;
        let idx = ensure_loaded(&mut guard, &path);
        for item in chunks {
            idx.upsert(ChunkRecord {
                id: item.id,
                book_id: item.book_id,
                format: item.format,
                spine_index: item.spine_index,
                block_index: item.block_index,
                page_number: item.page_number,
                chapter: item.chapter,
                locator: item.locator,
                text: item.text,
                char_hash: item.char_hash,
                vector_i8: item.vector_i8,
                vector_scale: item.vector_scale,
            });
        }
        persist_index(idx, &path)?;
        Ok(StatsDto::from(idx.stats()))
    })
    .await
    .map_err(|e| format!("task join error: {e}"))?
}

#[tauri::command]
pub async fn knowledge_index_search(
    app: tauri::AppHandle,
    input: SearchInput,
) -> Result<Vec<HitDto>, String> {
    let path = index_path(&app)?;
    tauri::async_runtime::spawn_blocking(move || {
        let state = app.state::<KnowledgeIndexState>();
        let mut guard = state.0.lock().map_err(|_| "index lock poisoned".to_string())?;
        let idx = ensure_loaded(&mut guard, &path);
        let horizon = input.horizon.map(|h| SpoilerHorizon {
            max_spine_index: h.max_spine_index,
            max_block_index: h.max_block_index,
            max_page_number: h.max_page_number,
        });
        let hits = idx.search(
            &input.query,
            input.book_id.as_deref(),
            horizon.as_ref(),
            input.query_vector_i8.as_deref(),
            input.limit.min(50),
        );
        Ok(hits.into_iter().map(HitDto::from).collect())
    })
    .await
    .map_err(|e| format!("task join error: {e}"))?
}

#[tauri::command]
pub async fn knowledge_index_stats(app: tauri::AppHandle) -> Result<StatsDto, String> {
    let path = index_path(&app)?;
    tauri::async_runtime::spawn_blocking(move || {
        let state = app.state::<KnowledgeIndexState>();
        let mut guard = state.0.lock().map_err(|_| "index lock poisoned".to_string())?;
        let idx = ensure_loaded(&mut guard, &path);
        Ok(StatsDto::from(idx.stats()))
    })
    .await
    .map_err(|e| format!("task join error: {e}"))?
}

#[tauri::command]
pub async fn knowledge_index_delete_book(
    app: tauri::AppHandle,
    book_id: String,
) -> Result<usize, String> {
    let path = index_path(&app)?;
    tauri::async_runtime::spawn_blocking(move || {
        let state = app.state::<KnowledgeIndexState>();
        let mut guard = state.0.lock().map_err(|_| "index lock poisoned".to_string())?;
        let idx = ensure_loaded(&mut guard, &path);
        let removed = idx.delete_book(&book_id);
        if removed > 0 {
            persist_index(idx, &path)?;
        }
        Ok(removed)
    })
    .await
    .map_err(|e| format!("task join error: {e}"))?
}

#[tauri::command]
pub fn knowledge_index_verify_citations(
    answer: String,
    allowed_ids: Vec<String>,
) -> VerifyCitationsDto {
    let res = verify_citations(&answer, &allowed_ids);
    VerifyCitationsDto {
        sanitized_answer: res.sanitized_answer,
        verified_refs: res.verified_refs,
        stripped_refs: res.stripped_refs,
    }
}
