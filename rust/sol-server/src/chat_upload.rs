// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
//! Optional compression on the authenticated mobile chat hop. Provider requests
//! still pass through the same JSON, context, tool and billing checks.
use super::{ApiError, ApiResult, error, internal, invalid, proxy};
use axum::{
    Json,
    body::{Body, Bytes},
    extract::{FromRequest, Request},
    http::{HeaderMap, StatusCode, header},
};
use flate2::bufread::GzDecoder;
use serde_json::Value;
use std::io::Read;

pub(super) const CAPABILITY: &str = "x-codex-go-chat-encoding";

fn compressed(h: &HeaderMap) -> ApiResult<bool> {
    let mut values = h.get_all(header::CONTENT_ENCODING).iter();
    let Some(encoding) = values.next() else {
        return Ok(false);
    };
    if values.next().is_none() {
        if encoding.as_bytes().eq_ignore_ascii_case(b"identity") {
            return Ok(false);
        }
        if encoding.as_bytes().eq_ignore_ascii_case(b"gzip") {
            return Ok(true);
        }
    }
    Err(error(
        StatusCode::UNSUPPORTED_MEDIA_TYPE,
        "unsupported_content_encoding",
    ))
}

fn reject(status: StatusCode) -> ApiError {
    if status == StatusCode::PAYLOAD_TOO_LARGE {
        error(status, "request_too_large")
    } else {
        invalid()
    }
}

fn decode(wire: &[u8]) -> ApiResult<Vec<u8>> {
    let mut reader = GzDecoder::new(wire);
    let mut data = Vec::with_capacity(wire.len().min(64 * 1024));
    reader
        .by_ref()
        .take((proxy::MAX_BODY_BYTES + 1) as u64)
        .read_to_end(&mut data)
        .map_err(|_| invalid())?;
    if data.len() > proxy::MAX_BODY_BYTES {
        return Err(reject(StatusCode::PAYLOAD_TOO_LARGE));
    }
    // Parsing a single member through EOF also checks the trailer and CRC.
    // Reject concatenated documents or trailing bytes, including empty members.
    if !reader.into_inner().is_empty() {
        return Err(invalid());
    }
    Ok(data)
}

// Preserve the legacy JSON extractor and its pre-auth wire size limit. For gzip,
// read the same bounded wire bytes, then authenticate before inflating.
pub(super) enum Upload {
    Json(Value),
    Gzip(Bytes, axum::http::HeaderValue),
}
impl Upload {
    pub(super) async fn read(req: Request) -> ApiResult<Self> {
        if !compressed(req.headers())? {
            return parse(req).await.map(Self::Json);
        }
        let content_type = req
            .headers()
            .get(header::CONTENT_TYPE)
            .cloned()
            .ok_or_else(invalid)?;
        let bytes = Bytes::from_request(req, &())
            .await
            .map_err(|e| reject(e.status()))?;
        if bytes.len() > proxy::MAX_BODY_BYTES {
            return Err(reject(StatusCode::PAYLOAD_TOO_LARGE));
        }
        Ok(Self::Gzip(bytes, content_type))
    }

    pub(super) async fn into_json(self) -> ApiResult<Value> {
        match self {
            Self::Json(value) => Ok(value),
            Self::Gzip(bytes, content_type) => {
                let decoded = tokio::task::spawn_blocking(move || decode(&bytes))
                    .await
                    .map_err(|_| internal())??;
                let mut req = Request::new(Body::from(decoded));
                req.headers_mut().insert(header::CONTENT_TYPE, content_type);
                parse(req).await
            }
        }
    }
}

async fn parse(req: Request) -> ApiResult<Value> {
    let Json(value) = Json::<Value>::from_request(req, &())
        .await
        .map_err(|e| reject(e.status()))?;
    Ok(value)
}

#[cfg(test)]
mod tests {
    use super::*;
    use flate2::{Compression, write::GzEncoder};
    use std::io::Write;
    fn zip(data: &[u8]) -> Vec<u8> {
        let mut encoder = GzEncoder::new(Vec::new(), Compression::fast());
        encoder.write_all(data).unwrap();
        encoder.finish().unwrap()
    }
    #[test]
    fn accepts_exactly_one_valid_member_and_both_size_limits() {
        let limit = proxy::MAX_BODY_BYTES;
        let payload = vec![b'x'; limit];
        let data = zip(&payload);
        assert_eq!(decode(&data).unwrap(), payload);
        assert_eq!(
            decode(&zip(&vec![b' '; limit + 1])).unwrap_err().0,
            StatusCode::PAYLOAD_TOO_LARGE
        );
        let mut corrupt = data.clone();
        let pos = corrupt.len() - 8;
        corrupt[pos] ^= 1;
        for bad in [
            corrupt,
            data[..data.len() - 1].to_vec(),
            [data.clone(), zip(b"")].concat(),
            [data, vec![1]].concat(),
            b"{}".to_vec(),
        ] {
            assert_eq!(decode(&bad).unwrap_err().0, StatusCode::BAD_REQUEST);
        }
    }
    #[test]
    fn encodings_are_unambiguous() {
        let mut h = HeaderMap::new();
        assert!(!compressed(&h).unwrap());
        for (s, expected) in [("identity", false), ("gzip", true), ("GZip", true)] {
            h.insert(header::CONTENT_ENCODING, s.parse().unwrap());
            assert_eq!(compressed(&h).unwrap(), expected);
        }
        h.append(header::CONTENT_ENCODING, "gzip".parse().unwrap());
        assert_eq!(
            compressed(&h).unwrap_err().0,
            StatusCode::UNSUPPORTED_MEDIA_TYPE
        );
        for s in ["", "br", "gzip, identity", "deflate"] {
            h.insert(header::CONTENT_ENCODING, s.parse().unwrap());
            assert_eq!(
                compressed(&h).unwrap_err().0,
                StatusCode::UNSUPPORTED_MEDIA_TYPE
            );
        }
    }
    #[tokio::test]
    async fn identity_and_gzip_use_the_same_json_boundary() {
        let body = serde_json::json!({"model":"go-assistant","messages":[{"role":"user","content":"透明传输🧭".repeat(8192)}],"stream":true});
        let encode = |data: &[u8], ct: &'static str| {
            axum::http::Request::post("/")
                .header(header::CONTENT_TYPE, ct)
                .header(header::CONTENT_ENCODING, "gzip")
                .body(Body::from(zip(data)))
                .unwrap()
        };
        let json = serde_json::to_vec(&body).unwrap();
        let plain = axum::http::Request::post("/")
            .header(header::CONTENT_TYPE, "application/json")
            .body(Body::from(json.clone()))
            .unwrap();
        for req in [plain, encode(&json, "application/json; charset=utf-8")] {
            let read = Upload::read(req).await.unwrap();
            assert_eq!(read.into_json().await.unwrap(), body);
        }
        for bad in [
            encode(b"{}{}", "application/json"),
            encode(b"{}", "text/plain"),
        ] {
            assert_eq!(
                Upload::read(bad)
                    .await
                    .unwrap()
                    .into_json()
                    .await
                    .unwrap_err()
                    .0,
                StatusCode::BAD_REQUEST
            );
        }
    }
}
