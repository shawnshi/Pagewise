//! Pure `std` local hybrid knowledge index core (BM25 + CJK unigram/bigram + Int8 vector RRF).
//! Zero external crate dependencies so host `rustc --test` runs instantaneously and Android
//! `libpagewise_lib.so` stays lean (< 150 KiB increment) without depending on system SQLite FTS5.

use std::collections::{HashMap, HashSet};

#[derive(Clone, Debug, PartialEq)]
pub struct ChunkRecord {
    pub id: String,
    pub book_id: String,
    pub format: String,
    pub spine_index: i32,
    pub block_index: i32,
    pub page_number: i32,
    pub chapter: String,
    pub locator: String,
    pub text: String,
    pub char_hash: String,
    pub vector_i8: Option<Vec<i8>>,
    pub vector_scale: f32,
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct SpoilerHorizon {
    pub max_spine_index: Option<i32>,
    pub max_block_index: Option<i32>,
    pub max_page_number: Option<i32>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct ChunkHit {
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

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct IndexStats {
    pub chunk_count: usize,
    pub book_count: usize,
    pub term_count: usize,
    pub vector_chunk_count: usize,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct CitationVerifyResult {
    pub sanitized_answer: String,
    pub verified_refs: Vec<String>,
    pub stripped_refs: Vec<String>,
}

fn is_cjk(c: char) -> bool {
    matches!(
        c as u32,
        0x3400..=0x4DBF
            | 0x4E00..=0x9FFF
            | 0xF900..=0xFAFF
            | 0x20000..=0x2A6DF
            | 0x2A700..=0x2B73F
            | 0x2B740..=0x2B81F
            | 0x2B820..=0x2CEAF
    )
}

/// Hybrid CJK (unigram + adjacent bigram) + lowercase ASCII alphanumeric tokenizer.
pub fn tokenize(text: &str) -> Vec<String> {
    let mut tokens = Vec::new();
    let mut ascii_buf = String::new();
    let mut prev_cjk: Option<char> = None;

    for ch in text.chars() {
        if ch.is_ascii_alphanumeric() {
            prev_cjk = None;
            ascii_buf.push(ch.to_ascii_lowercase());
        } else {
            if !ascii_buf.is_empty() {
                tokens.push(std::mem::take(&mut ascii_buf));
            }
            if is_cjk(ch) {
                tokens.push(ch.to_string());
                if let Some(p) = prev_cjk {
                    let mut bg = String::with_capacity(p.len_utf8() + ch.len_utf8());
                    bg.push(p);
                    bg.push(ch);
                    tokens.push(bg);
                }
                prev_cjk = Some(ch);
            } else {
                prev_cjk = None;
            }
        }
    }
    if !ascii_buf.is_empty() {
        tokens.push(ascii_buf);
    }
    tokens
}

pub fn quantize_f32_to_i8(vec: &[f32]) -> (Vec<i8>, f32) {
    if vec.is_empty() {
        return (Vec::new(), 1.0);
    }
    let mut max_abs = 0.0f32;
    for &v in vec {
        if v.is_finite() {
            let a = v.abs();
            if a > max_abs {
                max_abs = a;
            }
        }
    }
    if max_abs <= 1e-12 {
        return (vec![0i8; vec.len()], 1.0);
    }
    let scale = max_abs / 127.0;
    let out = vec
        .iter()
        .map(|&v| {
            if !v.is_finite() {
                0i8
            } else {
                (v / scale).round().clamp(-127.0, 127.0) as i8
            }
        })
        .collect();
    (out, scale)
}

pub fn cosine_i8(a: &[i8], b: &[i8]) -> f32 {
    if a.is_empty() || a.len() != b.len() {
        return 0.0;
    }
    let mut dot = 0i64;
    let mut na = 0i64;
    let mut nb = 0i64;
    for (&x, &y) in a.iter().zip(b.iter()) {
        let xi = x as i64;
        let yi = y as i64;
        dot += xi * yi;
        na += xi * xi;
        nb += yi * yi;
    }
    if na == 0 || nb == 0 {
        return 0.0;
    }
    (dot as f64 / ((na as f64).sqrt() * (nb as f64).sqrt())) as f32
}

/// Hard spoiler-horizon check executed strictly BEFORE BM25 / vector scoring.
pub fn passes_horizon(chunk: &ChunkRecord, horizon: &SpoilerHorizon) -> bool {
    if let Some(max_spine) = horizon.max_spine_index {
        if chunk.spine_index > max_spine {
            return false;
        }
        if chunk.spine_index == max_spine {
            if let Some(max_block) = horizon.max_block_index {
                if chunk.block_index > max_block {
                    return false;
                }
            }
        }
    }
    if let Some(max_page) = horizon.max_page_number {
        if chunk.page_number > max_page {
            return false;
        }
    }
    true
}

fn make_snippet(text: &str, max_chars: usize) -> String {
    let normalized = text.split_whitespace().collect::<Vec<_>>().join(" ");
    let mut count = 0usize;
    let mut end = normalized.len();
    for (idx, _) in normalized.char_indices() {
        if count == max_chars {
            end = idx;
            break;
        }
        count += 1;
    }
    if end < normalized.len() {
        format!("{}…", &normalized[..end])
    } else {
        normalized
    }
}

fn escape_field(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for ch in raw.chars() {
        match ch {
            '\\' => out.push_str("\\\\"),
            '\t' => out.push_str("\\t"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            _ => out.push(ch),
        }
    }
    out
}

fn unescape_field(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut chars = raw.chars();
    while let Some(ch) = chars.next() {
        if ch == '\\' {
            match chars.next() {
                Some('\\') => out.push('\\'),
                Some('t') => out.push('\t'),
                Some('n') => out.push('\n'),
                Some('r') => out.push('\r'),
                Some(other) => {
                    out.push('\\');
                    out.push(other);
                }
                None => out.push('\\'),
            }
        } else {
            out.push(ch);
        }
    }
    out
}

fn encode_i8_vec(vec: &[i8]) -> String {
    vec.iter()
        .map(|v| format!("{:02x}", *v as u8))
        .collect::<String>()
}

fn decode_i8_vec(hex: &str) -> Option<Vec<i8>> {
    if hex.is_empty() || hex.len() % 2 != 0 {
        return None;
    }
    let mut out = Vec::with_capacity(hex.len() / 2);
    let bytes = hex.as_bytes();
    for i in (0..bytes.len()).step_by(2) {
        let s = std::str::from_utf8(&bytes[i..i + 2]).ok()?;
        let val = u8::from_str_radix(s, 16).ok()?;
        out.push(val as i8);
    }
    Some(out)
}

#[derive(Default)]
pub struct HybridIndex {
    chunks: Vec<Option<ChunkRecord>>,
    id_to_slot: HashMap<String, u32>,
    doc_lens: Vec<u32>,
    total_tokens: u64,
    live_docs: usize,
    postings: HashMap<String, Vec<(u32, u16)>>,
    doc_terms: HashMap<u32, Vec<(String, u16)>>,
}

impl HybridIndex {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn stats(&self) -> IndexStats {
        let mut books = HashSet::new();
        let mut vectors = 0usize;
        for c in self.chunks.iter().flatten() {
            books.insert(c.book_id.as_str());
            if c.vector_i8.is_some() {
                vectors += 1;
            }
        }
        IndexStats {
            chunk_count: self.live_docs,
            book_count: books.len(),
            term_count: self.postings.len(),
            vector_chunk_count: vectors,
        }
    }

    fn remove_slot_postings(&mut self, slot: u32) {
        if let Some(terms) = self.doc_terms.remove(&slot) {
            for (term, _) in terms {
                if let Some(list) = self.postings.get_mut(&term) {
                    list.retain(|&(s, _)| s != slot);
                    if list.is_empty() {
                        self.postings.remove(&term);
                    }
                }
            }
        }
        let old_len = self.doc_lens[slot as usize] as u64;
        self.total_tokens = self.total_tokens.saturating_sub(old_len);
        self.doc_lens[slot as usize] = 0;
    }

    pub fn upsert(&mut self, record: ChunkRecord) {
        let id = record.id.clone();
        let slot = if let Some(&existing) = self.id_to_slot.get(&id) {
            self.remove_slot_postings(existing);
            existing
        } else {
            let s = self.chunks.len() as u32;
            self.chunks.push(None);
            self.doc_lens.push(0);
            self.id_to_slot.insert(id, s);
            self.live_docs += 1;
            s
        };

        let tokens = tokenize(&format!("{} {}", record.chapter, record.text));
        let len = tokens.len() as u32;
        let mut freq: HashMap<String, u16> = HashMap::new();
        for tok in tokens {
            let entry = freq.entry(tok).or_insert(0);
            *entry = entry.saturating_add(1);
        }

        let mut terms_for_doc = Vec::with_capacity(freq.len());
        for (term, tf) in freq {
            self.postings.entry(term.clone()).or_default().push((slot, tf));
            terms_for_doc.push((term, tf));
        }

        self.doc_lens[slot as usize] = len;
        self.total_tokens += len as u64;
        self.doc_terms.insert(slot, terms_for_doc);
        self.chunks[slot as usize] = Some(record);
    }

    pub fn delete_book(&mut self, book_id: &str) -> usize {
        let slots: Vec<u32> = self
            .chunks
            .iter()
            .enumerate()
            .filter_map(|(idx, slot)| {
                slot.as_ref()
                    .filter(|c| c.book_id == book_id)
                    .map(|_| idx as u32)
            })
            .collect();
        let removed = slots.len();
        for slot in slots {
            if let Some(chunk) = self.chunks[slot as usize].take() {
                self.id_to_slot.remove(&chunk.id);
                self.remove_slot_postings(slot);
                self.live_docs = self.live_docs.saturating_sub(1);
            }
        }
        removed
    }

    pub fn search(
        &self,
        query: &str,
        book_id: Option<&str>,
        horizon: Option<&SpoilerHorizon>,
        query_vector: Option<&[i8]>,
        limit: usize,
    ) -> Vec<ChunkHit> {
        if limit == 0 || self.live_docs == 0 {
            return Vec::new();
        }
        let n = self.live_docs as f32;
        let avg_dl = ((self.total_tokens as f32) / n).max(1.0);
        let k1 = 1.5f32;
        let b = 0.75f32;

        let q_terms_raw = tokenize(query);
        let mut q_terms_seen = HashSet::new();
        let mut q_terms = Vec::new();
        for t in q_terms_raw {
            if q_terms_seen.insert(t.clone()) {
                q_terms.push(t);
            }
        }

        let mut bm25_scores: HashMap<u32, (f32, Vec<String>)> = HashMap::new();
        for term in &q_terms {
            let Some(list) = self.postings.get(term) else {
                continue;
            };
            let df = list.len() as f32;
            let idf = ((n - df + 0.5) / (df + 0.5) + 1.0).ln().max(0.0);
            for &(slot, tf) in list {
                let Some(chunk) = self.chunks[slot as usize].as_ref() else {
                    continue;
                };
                if let Some(bid) = book_id {
                    if chunk.book_id != bid {
                        continue;
                    }
                }
                if let Some(h) = horizon {
                    if !passes_horizon(chunk, h) {
                        continue;
                    }
                }
                let dl = self.doc_lens[slot as usize] as f32;
                let tf_f = tf as f32;
                let weight = idf * (tf_f * (k1 + 1.0)) / (tf_f + k1 * (1.0 - b + b * (dl / avg_dl)));
                let entry = bm25_scores.entry(slot).or_insert_with(|| (0.0, Vec::new()));
                entry.0 += weight;
                if !entry.1.contains(term) {
                    entry.1.push(term.clone());
                }
            }
        }

        let mut bm25_ranked: Vec<(u32, f32)> = bm25_scores
            .iter()
            .map(|(&s, (sc, _))| (s, *sc))
            .collect();
        bm25_ranked.sort_by(|a, b| b.1.total_cmp(&a.1));

        let final_ranked: Vec<(u32, f32)> = if let Some(qv) = query_vector {
            let mut vec_ranked: Vec<(u32, f32)> = Vec::new();
            for (idx, maybe_chunk) in self.chunks.iter().enumerate() {
                let Some(chunk) = maybe_chunk.as_ref() else {
                    continue;
                };
                if let Some(bid) = book_id {
                    if chunk.book_id != bid {
                        continue;
                    }
                }
                if let Some(h) = horizon {
                    if !passes_horizon(chunk, h) {
                        continue;
                    }
                }
                if let Some(cv) = chunk.vector_i8.as_deref() {
                    let sim = cosine_i8(qv, cv);
                    if sim > 0.0 {
                        vec_ranked.push((idx as u32, sim));
                    }
                }
            }
            vec_ranked.sort_by(|a, b| b.1.total_cmp(&a.1));

            let mut rrf: HashMap<u32, f32> = HashMap::new();
            for (rank, (slot, _)) in bm25_ranked.iter().enumerate() {
                *rrf.entry(*slot).or_insert(0.0) += 1.0 / (60.0 + (rank as f32) + 1.0);
            }
            for (rank, (slot, _)) in vec_ranked.iter().enumerate() {
                *rrf.entry(*slot).or_insert(0.0) += 1.0 / (60.0 + (rank as f32) + 1.0);
            }
            let mut merged: Vec<(u32, f32)> = rrf.into_iter().collect();
            merged.sort_by(|a, b| b.1.total_cmp(&a.1));
            merged
        } else {
            bm25_ranked
        };

        final_ranked
            .into_iter()
            .take(limit)
            .filter_map(|(slot, score)| {
                let chunk = self.chunks[slot as usize].as_ref()?;
                let matched_terms = bm25_scores
                    .get(&slot)
                    .map(|(_, t)| t.clone())
                    .unwrap_or_default();
                Some(ChunkHit {
                    chunk_id: chunk.id.clone(),
                    book_id: chunk.book_id.clone(),
                    chapter: chunk.chapter.clone(),
                    locator: chunk.locator.clone(),
                    spine_index: chunk.spine_index,
                    block_index: chunk.block_index,
                    page_number: chunk.page_number,
                    snippet: make_snippet(&chunk.text, 160),
                    score,
                    matched_terms,
                })
            })
            .collect()
    }

    /// Compact TSV line format (`PWIDX1`); corrupted lines are skipped cleanly on load.
    pub fn serialize_compact(&self) -> String {
        let mut out = String::from("PWIDX1\n");
        for chunk in self.chunks.iter().flatten() {
            let vec_hex = chunk
                .vector_i8
                .as_deref()
                .map(encode_i8_vec)
                .unwrap_or_default();
            let line = format!(
                "{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\n",
                escape_field(&chunk.id),
                escape_field(&chunk.book_id),
                escape_field(&chunk.format),
                chunk.spine_index,
                chunk.block_index,
                chunk.page_number,
                escape_field(&chunk.chapter),
                escape_field(&chunk.locator),
                escape_field(&chunk.text),
                escape_field(&chunk.char_hash),
                vec_hex,
                chunk.vector_scale,
            );
            out.push_str(&line);
        }
        out
    }

    pub fn deserialize_compact(raw: &str) -> Self {
        let mut idx = Self::new();
        for (i, line) in raw.lines().enumerate() {
            if i == 0 && line == "PWIDX1" {
                continue;
            }
            if line.is_empty() {
                continue;
            }
            let parts: Vec<&str> = line.split('\t').collect();
            if parts.len() != 12 {
                continue;
            }
            let (Ok(spine_index), Ok(block_index), Ok(page_number), Ok(vector_scale)) = (
                parts[3].parse::<i32>(),
                parts[4].parse::<i32>(),
                parts[5].parse::<i32>(),
                parts[11].parse::<f32>(),
            ) else {
                continue;
            };
            let vector_i8 = if parts[10].is_empty() {
                None
            } else {
                decode_i8_vec(parts[10])
            };
            idx.upsert(ChunkRecord {
                id: unescape_field(parts[0]),
                book_id: unescape_field(parts[1]),
                format: unescape_field(parts[2]),
                spine_index,
                block_index,
                page_number,
                chapter: unescape_field(parts[6]),
                locator: unescape_field(parts[7]),
                text: unescape_field(parts[8]),
                char_hash: unescape_field(parts[9]),
                vector_i8,
                vector_scale,
            });
        }
        idx
    }
}

/// Deterministic Citation Guard: verifies `[C#]` and `[P#]` tags against an explicit allowlist.
pub fn verify_citations(answer: &str, allowed_ids: &[String]) -> CitationVerifyResult {
    let allowed: HashSet<String> = allowed_ids.iter().map(|s| s.to_ascii_uppercase()).collect();
    let mut verified_refs = Vec::new();
    let mut stripped_refs = Vec::new();
    let mut out = String::with_capacity(answer.len());

    let chars: Vec<char> = answer.chars().collect();
    let mut i = 0usize;
    while i < chars.len() {
        if chars[i] == '[' && i + 2 < chars.len() {
            let prefix = chars[i + 1].to_ascii_uppercase();
            if prefix == 'C' || prefix == 'P' {
                let mut j = i + 2;
                while j < chars.len() && chars[j].is_ascii_digit() {
                    j += 1;
                }
                if j > i + 2 && j < chars.len() && chars[j] == ']' {
                    let ref_id: String = chars[i + 1..j].iter().collect::<String>().to_ascii_uppercase();
                    if allowed.contains(&ref_id) {
                        if !verified_refs.contains(&ref_id) {
                            verified_refs.push(ref_id);
                        }
                        for &ch in &chars[i..=j] {
                            out.push(ch);
                        }
                    } else if !stripped_refs.contains(&ref_id) {
                        stripped_refs.push(ref_id);
                    }
                    i = j + 1;
                    continue;
                }
            }
        }
        out.push(chars[i]);
        i += 1;
    }

    CitationVerifyResult {
        sanitized_answer: out,
        verified_refs,
        stripped_refs,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Instant;

    fn sample(id: &str, book: &str, spine: i32, block: i32, page: i32, text: &str) -> ChunkRecord {
        ChunkRecord {
            id: id.into(),
            book_id: book.into(),
            format: "epub".into(),
            spine_index: spine,
            block_index: block,
            page_number: page,
            chapter: format!("Ch.{spine}"),
            locator: format!("epubcfi(/6/{spine}!/4/{block})"),
            text: text.into(),
            char_hash: id.into(),
            vector_i8: None,
            vector_scale: 1.0,
        }
    }

    #[test]
    fn cjk_bigram_and_bm25_ranking() {
        let mut idx = HybridIndex::new();
        idx.upsert(sample("c1", "b1", 1, 0, 1, "医疗信息化的核心是电子病历与互联互通五乙评审。"));
        idx.upsert(sample("c2", "b1", 1, 1, 2, "今天天气不错，适合在花园散步读书。"));
        idx.upsert(sample("c3", "b1", 1, 2, 3, "电子病历系统在 DRG 医保控费与临床决策中发挥关键作用。"));
        let hits = idx.search("电子病历 DRG", Some("b1"), None, None, 5);
        assert!(!hits.is_empty());
        assert_eq!(hits[0].chunk_id, "c3");
        assert!(hits.iter().all(|h| h.chunk_id != "c2"));
    }

    #[test]
    fn spoiler_horizon_hard_blocks_future_sections_and_pages() {
        let mut idx = HybridIndex::new();
        idx.upsert(sample("s1", "b1", 1, 0, 5, "伏笔：主角在第一章发现了密室钥匙。"));
        idx.upsert(sample("s2", "b1", 1, 5, 12, "同章后段：密室钥匙被藏在书架后。"));
        idx.upsert(sample("s3", "b1", 3, 0, 88, "结局剧透：密室钥匙打开了最终真相。"));

        let epub_horizon = SpoilerHorizon {
            max_spine_index: Some(1),
            max_block_index: Some(2),
            max_page_number: None,
        };
        let epub_hits = idx.search("密室钥匙", Some("b1"), Some(&epub_horizon), None, 10);
        assert_eq!(epub_hits.len(), 1);
        assert_eq!(epub_hits[0].chunk_id, "s1");

        let pdf_horizon = SpoilerHorizon {
            max_spine_index: None,
            max_block_index: None,
            max_page_number: Some(15),
        };
        let pdf_hits = idx.search("密室钥匙", Some("b1"), Some(&pdf_horizon), None, 10);
        assert_eq!(pdf_hits.len(), 2);
        assert!(pdf_hits.iter().all(|h| h.chunk_id != "s3"));
    }

    #[test]
    fn int8_quantization_and_rrf_boost() {
        let (q_vec, _) = quantize_f32_to_i8(&[0.9, 0.1, -0.2, 0.8]);
        let (other_vec, _) = quantize_f32_to_i8(&[-0.8, 0.2, 0.9, -0.5]);
        assert!(cosine_i8(&q_vec, &q_vec) > 0.99);
        assert!(cosine_i8(&q_vec, &other_vec) < 0.0);

        let mut idx = HybridIndex::new();
        let mut c1 = sample("c1", "b1", 1, 0, 1, "系统架构与数据库事务");
        c1.vector_i8 = Some(other_vec);
        let mut c2 = sample("c2", "b1", 1, 1, 2, "系统解耦与知识检索");
        c2.vector_i8 = Some(q_vec.clone());
        idx.upsert(c1);
        idx.upsert(c2);

        let hits = idx.search("系统", Some("b1"), None, Some(&q_vec), 2);
        assert_eq!(hits[0].chunk_id, "c2");
    }

    #[test]
    fn upsert_delete_and_persistence_roundtrip() {
        let mut idx = HybridIndex::new();
        let mut c1 = sample("c1", "b1", 1, 0, 1, "初版正文\t带制表符\n换行");
        c1.vector_i8 = Some(vec![12, -34, 56, 78]);
        idx.upsert(c1);
        idx.upsert(sample("c2", "b2", 1, 0, 1, "另一本书内容"));
        // Idempotent overwrite
        idx.upsert(sample("c1", "b1", 1, 0, 1, "更新后的正文内容"));
        assert_eq!(idx.stats().chunk_count, 2);

        let raw = format!("{}\ncorrupted_line\n", idx.serialize_compact());
        let restored = HybridIndex::deserialize_compact(&raw);
        assert_eq!(restored.stats().chunk_count, 2);
        assert_eq!(restored.search("更新", Some("b1"), None, None, 5).len(), 1);
        assert_eq!(restored.search("初版", Some("b1"), None, None, 5).len(), 0);

        let mut mutable = restored;
        assert_eq!(mutable.delete_book("b1"), 1);
        assert_eq!(mutable.stats().chunk_count, 1);
        assert_eq!(mutable.stats().book_count, 1);
    }

    #[test]
    fn citation_guard_strips_hallucinated_refs() {
        let allowed = vec!["C1".into(), "P3".into()];
        let res = verify_citations("根据原文 [C1] 与 [C99]，以及第 3 页 [p3] 和 [P404]。", &allowed);
        assert_eq!(res.verified_refs, vec!["C1", "P3"]);
        assert_eq!(res.stripped_refs, vec!["C99", "P404"]);
        assert!(!res.sanitized_answer.contains("[C99]"));
        assert!(!res.sanitized_answer.contains("[P404]"));
        assert!(res.sanitized_answer.contains("[C1]"));
    }

    #[test]
    fn benchmark_10k_chunks_under_55ms() {
        let mut idx = HybridIndex::new();
        for i in 0..10_000 {
            let text = if i == 7777 {
                "临床决策支持系统与电子病历六级闭环评估的关键难点在于语义对齐。"
            } else {
                "阅读器排版优化与墨水屏刷新调度确保翻页响应迅捷且无明显残影。"
            };
            idx.upsert(sample(
                &format!("k{i}"),
                &format!("b{}", i % 200),
                (i % 20) as i32,
                (i % 50) as i32,
                (i % 300) as i32,
                text,
            ));
        }
        let t0 = Instant::now();
        let hits = idx.search("电子病历 语义对齐", None, None, None, 10);
        let elapsed_ms = t0.elapsed().as_secs_f64() * 1000.0;
        assert_eq!(hits[0].chunk_id, "k7777");
        assert!(
            elapsed_ms < 55.0,
            "10k chunk search took {:.2}ms (SLO < 55ms)",
            elapsed_ms
        );
    }
}
