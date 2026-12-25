//! Zero-spool HTTP 206 byte-range streaming protocol (`pagewise-book://`) for large EPUB/PDF/MOBI files (D2.1).
//!
//! Routes:
//!   - `/local/<urlEncodedRelPath>`       -> seeks & reads directly from app `data_dir` (no full-file RAM buffer)
//!   - `/saf/<folderId>/<urlEncodedDoc>`  -> delegates random-access `pread` slices to `MonitoredFolderPlugin`
use serde_json::json;
use std::io::{Read, Seek, SeekFrom};
use std::path::{Component, Path, PathBuf};
use tauri::http::{header, Request, Response, StatusCode};
use tauri::{AppHandle, Manager, UriSchemeResponder};

const MAX_RANGE_CHUNK: u64 = 2 * 1024 * 1024;

pub fn handle_book_stream_request(
    app: AppHandle,
    request: Request<Vec<u8>>,
    responder: UriSchemeResponder,
) {
    if request.method().as_str().eq_ignore_ascii_case("OPTIONS") {
        let resp = Response::builder()
            .status(StatusCode::NO_CONTENT)
            .header("Access-Control-Allow-Origin", "*")
            .header("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS")
            .header("Access-Control-Allow-Headers", "Range, Content-Type")
            .header(
                "Access-Control-Expose-Headers",
                "Content-Range, Accept-Ranges, Content-Length, X-Pagewise-Size",
            )
            .header("Access-Control-Max-Age", "600")
            .body(Vec::new())
            .unwrap_or_else(|_| Response::new(Vec::new()));
        responder.respond(resp);
        return;
    }

    let uri_path = request.uri().path().to_string();
    let query_range = parse_query_range(request.uri().query());
    let range_header = request
        .headers()
        .get(header::RANGE)
        .and_then(|v| v.to_str().ok())
        .map(|s| s.to_string());
    let is_head = request.method().as_str().eq_ignore_ascii_case("HEAD");

    tauri::async_runtime::spawn(async move {
        let resp = if let Some(rest) = uri_path.strip_prefix("/local/") {
            serve_local(&app, rest, query_range, range_header.as_deref(), is_head).await
        } else if let Some(rest) = uri_path.strip_prefix("/saf/") {
            serve_saf(&app, rest, query_range, range_header.as_deref(), is_head).await
        } else {
            empty_response(StatusCode::NOT_FOUND, "not_found")
        };
        responder.respond(resp);
    });
}

fn parse_query_range(query: Option<&str>) -> Option<(u64, u64)> {
    let q = query?;
    let mut offset: Option<u64> = None;
    let mut length: Option<u64> = None;
    for pair in q.split('&') {
        if let Some((k, v)) = pair.split_once('=') {
            match k {
                "offset" => offset = v.parse::<u64>().ok(),
                "length" => length = v.parse::<u64>().ok(),
                _ => {}
            }
        }
    }
    let off = offset?;
    let len = length?.max(1).min(MAX_RANGE_CHUNK);
    Some((off, len))
}

fn empty_response(status: StatusCode, body: &str) -> Response<Vec<u8>> {
    Response::builder()
        .status(status)
        .header(header::CONTENT_TYPE, "text/plain; charset=utf-8")
        .header("Access-Control-Allow-Origin", "*")
        .header("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS")
        .header("Access-Control-Allow-Headers", "Range, Content-Type")
        .header(
            "Access-Control-Expose-Headers",
            "Content-Range, Accept-Ranges, Content-Length, X-Pagewise-Size",
        )
        .body(body.as_bytes().to_vec())
        .unwrap_or_else(|_| Response::new(Vec::new()))
}

fn build_ok_response(total: u64, body: Vec<u8>) -> Response<Vec<u8>> {
    Response::builder()
        .status(StatusCode::OK)
        .header(header::CONTENT_TYPE, "application/octet-stream")
        .header(header::ACCEPT_RANGES, "bytes")
        .header(header::CONTENT_LENGTH, body.len().to_string())
        .header("X-Pagewise-Size", total.to_string())
        .header("Access-Control-Allow-Origin", "*")
        .header("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS")
        .header("Access-Control-Allow-Headers", "Range, Content-Type")
        .header(
            "Access-Control-Expose-Headers",
            "Content-Range, Accept-Ranges, Content-Length, X-Pagewise-Size",
        )
        .body(body)
        .unwrap_or_else(|_| Response::new(Vec::new()))
}

fn build_payload_too_large_response(total: u64) -> Response<Vec<u8>> {
    let body = b"range_required".to_vec();
    Response::builder()
        .status(StatusCode::PAYLOAD_TOO_LARGE)
        .header(header::CONTENT_TYPE, "text/plain; charset=utf-8")
        .header(header::ACCEPT_RANGES, "bytes")
        .header(header::CONTENT_LENGTH, body.len().to_string())
        .header("X-Pagewise-Size", total.to_string())
        .header("Access-Control-Allow-Origin", "*")
        .header("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS")
        .header("Access-Control-Allow-Headers", "Range, Content-Type")
        .header(
            "Access-Control-Expose-Headers",
            "Content-Range, Accept-Ranges, Content-Length, X-Pagewise-Size",
        )
        .body(body)
        .unwrap_or_else(|_| Response::new(Vec::new()))
}

fn percent_decode(input: &str) -> Option<String> {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            let hi = (bytes[i + 1] as char).to_digit(16)?;
            let lo = (bytes[i + 2] as char).to_digit(16)?;
            out.push(((hi << 4) | lo) as u8);
            i += 3;
        } else {
            out.push(bytes[i]);
            i += 1;
        }
    }
    String::from_utf8(out).ok()
}

fn parse_range(header: Option<&str>, total: u64) -> Option<(u64, u64)> {
    let h = header?.trim();
    let spec = h.strip_prefix("bytes=")?;
    let first = spec.split(',').next()?.trim();
    let (start_s, end_s) = first.split_once('-')?;
    if total == 0 {
        return Some((0, 0));
    }
    let start = if start_s.is_empty() {
        let suffix: u64 = end_s.parse().ok()?;
        total.saturating_sub(suffix)
    } else {
        start_s.parse().ok()?
    };
    if start >= total {
        return None;
    }
    let raw_end = if end_s.is_empty() {
        total - 1
    } else {
        end_s.parse::<u64>().ok()?.min(total - 1)
    };
    let clamped_end = raw_end.min(start.saturating_add(MAX_RANGE_CHUNK - 1));
    if clamped_end < start {
        return None;
    }
    Some((start, clamped_end))
}

fn resolve_safe_local_path(app: &AppHandle, encoded_rel: &str) -> Option<PathBuf> {
    let decoded = percent_decode(encoded_rel)?;
    let rel = Path::new(&decoded);
    if rel.is_absolute() {
        return None;
    }
    for comp in rel.components() {
        match comp {
            Component::Normal(_) => {}
            _ => return None,
        }
    }
    let base = app.path().app_data_dir().ok()?.canonicalize().ok()?;
    let candidate = base.join(rel).canonicalize().ok()?;
    if !candidate.starts_with(&base) || !candidate.is_file() {
        return None;
    }
    Some(candidate)
}

async fn serve_local(
    app: &AppHandle,
    encoded_rel: &str,
    query_range: Option<(u64, u64)>,
    range_header: Option<&str>,
    is_head: bool,
) -> Response<Vec<u8>> {
    let Some(path) = resolve_safe_local_path(app, encoded_rel) else {
        return empty_response(StatusCode::NOT_FOUND, "not_found");
    };
    let range_owned = range_header.map(|s| s.to_string());
    let res = tauri::async_runtime::spawn_blocking(move || -> Result<(StatusCode, u64, u64, u64, Vec<u8>), StatusCode> {
        let mut file = std::fs::File::open(&path).map_err(|_| StatusCode::NOT_FOUND)?;
        let total = file.metadata().map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?.len();
        if let Some((start, len)) = query_range {
            if total == 0 || start >= total {
                return Err(StatusCode::RANGE_NOT_SATISFIABLE);
            }
            let end = start.saturating_add(len - 1).min(total - 1);
            if is_head {
                return Ok((StatusCode::OK, start, end, total, Vec::new()));
            }
            let read_len = (end - start + 1) as usize;
            file.seek(SeekFrom::Start(start)).map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
            let mut buf = vec![0u8; read_len];
            file.read_exact(&mut buf).map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
            return Ok((StatusCode::OK, start, end, total, buf));
        }
        if let Some(rh) = range_owned.as_deref() {
            let Some((start, end)) = parse_range(Some(rh), total) else {
                return Err(StatusCode::RANGE_NOT_SATISFIABLE);
            };
            if is_head || total == 0 {
                return Ok((StatusCode::PARTIAL_CONTENT, start, end, total, Vec::new()));
            }
            let len = (end - start + 1) as usize;
            file.seek(SeekFrom::Start(start)).map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
            let mut buf = vec![0u8; len];
            file.read_exact(&mut buf).map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
            Ok((StatusCode::PARTIAL_CONTENT, start, end, total, buf))
        } else if is_head {
            Ok((StatusCode::OK, 0, 0, total, Vec::new()))
        } else if total > MAX_RANGE_CHUNK {
            Ok((StatusCode::PAYLOAD_TOO_LARGE, 0, 0, total, Vec::new()))
        } else {
            let read_len = total as usize;
            let mut buf = vec![0u8; read_len];
            if read_len > 0 {
                file.read_exact(&mut buf).map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
            }
            Ok((StatusCode::OK, 0, total.saturating_sub(1), total, buf))
        }
    })
    .await;

    match res {
        Ok(Ok((StatusCode::OK, _, _, total, buf))) => build_ok_response(total, buf),
        Ok(Ok((StatusCode::PAYLOAD_TOO_LARGE, _, _, total, _))) => build_payload_too_large_response(total),
        Ok(Ok((status, start, end, total, buf))) => build_range_response(status, start, end, total, buf),
        Ok(Err(status)) => empty_response(status, "range_error"),
        Err(_) => empty_response(StatusCode::INTERNAL_SERVER_ERROR, "io_error"),
    }
}

fn map_saf_error(code: &str) -> StatusCode {
    match code {
        "permission_denied" => StatusCode::FORBIDDEN,
        "not_found" | "invalid_reference" => StatusCode::NOT_FOUND,
        "busy" | "unavailable" => StatusCode::SERVICE_UNAVAILABLE,
        _ => StatusCode::INTERNAL_SERVER_ERROR,
    }
}

async fn serve_saf(
    app: &AppHandle,
    rest: &str,
    query_range: Option<(u64, u64)>,
    range_header: Option<&str>,
    is_head: bool,
) -> Response<Vec<u8>> {
    let Some((folder_id, doc_encoded)) = rest.split_once('/') else {
        return empty_response(StatusCode::BAD_REQUEST, "invalid_path");
    };
    let Some(doc_id) = percent_decode(doc_encoded) else {
        return empty_response(StatusCode::BAD_REQUEST, "invalid_doc");
    };
    let stat = match crate::monitored_folder::call(
        app.clone(),
        "stat",
        json!({ "folderId": folder_id, "documentId": doc_id }),
    )
    .await
    {
        Ok(v) => v,
        Err(err) => return empty_response(map_saf_error(&err.code), &err.code),
    };
    let total = stat.get("size").and_then(|v| v.as_u64()).unwrap_or(0);
    // Query-param slicing (?offset=&length=) avoids Android WebView's Chromium ByteRange
    // double-skip bug when shouldInterceptRequest returns a pre-sliced ByteArrayInputStream.
    let (start, end, ranged) = if let Some((off, len)) = query_range {
        if total == 0 || off >= total {
            return empty_response(StatusCode::RANGE_NOT_SATISFIABLE, "invalid_range");
        }
        (off, off.saturating_add(len - 1).min(total - 1), false)
    } else if let Some(rh) = range_header {
        let Some((s, e)) = parse_range(Some(rh), total) else {
            return empty_response(StatusCode::RANGE_NOT_SATISFIABLE, "invalid_range");
        };
        (s, e, true)
    } else {
        if is_head {
            return build_ok_response(total, Vec::new());
        }
        if total > MAX_RANGE_CHUNK {
            return build_payload_too_large_response(total);
        }
        (0, total.saturating_sub(1), false)
    };
    if is_head || total == 0 {
        return if ranged {
            build_range_response(StatusCode::PARTIAL_CONTENT, start, end, total, Vec::new())
        } else {
            build_ok_response(total, Vec::new())
        };
    }
    let length = (end - start + 1) as usize;
    let chunk = match crate::monitored_folder::call(
        app.clone(),
        "readRange",
        json!({ "folderId": folder_id, "documentId": doc_id, "offset": start, "length": length }),
    )
    .await
    {
        Ok(v) => v,
        Err(err) => return empty_response(map_saf_error(&err.code), &err.code),
    };
    let Some(b64) = chunk.get("data").and_then(|v| v.as_str()) else {
        return empty_response(StatusCode::INTERNAL_SERVER_ERROR, "invalid_chunk");
    };
    let Some(bytes) = decode_base64(b64) else {
        return empty_response(StatusCode::INTERNAL_SERVER_ERROR, "decode_failed");
    };
    if ranged {
        build_range_response(StatusCode::PARTIAL_CONTENT, start, end, total, bytes)
    } else {
        build_ok_response(total, bytes)
    }
}

fn build_range_response(
    status: StatusCode,
    start: u64,
    end: u64,
    total: u64,
    body: Vec<u8>,
) -> Response<Vec<u8>> {
    let content_range = if total == 0 {
        "bytes */0".to_string()
    } else {
        format!("bytes {start}-{end}/{total}")
    };
    Response::builder()
        .status(status)
        .header(header::CONTENT_TYPE, "application/octet-stream")
        .header(header::ACCEPT_RANGES, "bytes")
        .header(header::CONTENT_RANGE, content_range)
        .header(header::CONTENT_LENGTH, body.len().to_string())
        .header("X-Pagewise-Size", total.to_string())
        .header("Access-Control-Allow-Origin", "*")
        .header("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS")
        .header("Access-Control-Allow-Headers", "Range, Content-Type")
        .header(
            "Access-Control-Expose-Headers",
            "Content-Range, Accept-Ranges, Content-Length, X-Pagewise-Size",
        )
        .body(body)
        .unwrap_or_else(|_| Response::new(Vec::new()))
}

fn decode_base64(input: &str) -> Option<Vec<u8>> {
    fn val(b: u8) -> Option<u32> {
        match b {
            b'A'..=b'Z' => Some((b - b'A') as u32),
            b'a'..=b'z' => Some((b - b'a' + 26) as u32),
            b'0'..=b'9' => Some((b - b'0' + 52) as u32),
            b'+' => Some(62),
            b'/' => Some(63),
            _ => None,
        }
    }
    let clean: Vec<u8> = input.bytes().filter(|b| !b.is_ascii_whitespace()).collect();
    if clean.len() % 4 != 0 {
        return None;
    }
    let mut out = Vec::with_capacity(clean.len() / 4 * 3);
    for chunk in clean.chunks_exact(4) {
        let a = val(chunk[0])?;
        let b = val(chunk[1])?;
        let n = (a << 18) | (b << 12);
        out.push(((n >> 16) & 0xFF) as u8);
        if chunk[2] != b'=' {
            let c = val(chunk[2])?;
            let n2 = n | (c << 6);
            out.push(((n2 >> 8) & 0xFF) as u8);
            if chunk[3] != b'=' {
                let d = val(chunk[3])?;
                out.push(((n2 | d) & 0xFF) as u8);
            }
        }
    }
    Some(out)
}
