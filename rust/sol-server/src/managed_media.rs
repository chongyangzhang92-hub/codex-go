// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
//! Media shares the user's existing balance. The isolated Grok group in Sub2
//! owns billing, credentials and job storage. Never relay a provider URL or key.
use super::*;
use serde::Serialize;
use subtle::ConstantTimeEq;

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct Model {
    id: String,
    display_name: String,
    capability: String,
    unit: String,
    price_usd: String,
    available: bool,
    recommended: bool,
}

#[derive(Default, Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Directory {
    group: i64,
    models: Vec<Model>,
}

impl Directory {
    pub fn load(path: PathBuf) -> Option<Self> {
        let meta = path.symlink_metadata().ok()?;
        if !path.is_absolute() || !meta.is_file() || meta.len() > 65536 {
            return None;
        }
        Self::parse(&std::fs::read(path).ok()?)
    }
    fn parse(data: &[u8]) -> Option<Self> {
        let dir: Self = serde_json::from_slice(data).ok()?;
        if dir.group <= 0 || dir.models.len() > 64 {
            return None;
        }
        let mut ids = HashSet::new();
        let mut preferred = HashSet::new();
        for row in &dir.models {
            let id = row.id.strip_prefix("go-")?;
            if !(1..=93).contains(&id.len())
                || !id.bytes().all(|b| {
                    b.is_ascii_lowercase() || b.is_ascii_digit() || matches!(b, b'.' | b'-')
                })
                || !ids.insert(id)
                || !(1..=64).contains(&row.display_name.len())
                || !row
                    .display_name
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b" ._()+-".contains(&b))
                || !matches!(
                    (row.capability.as_str(), row.unit.as_str()),
                    ("image", "image")
                        | ("video", "second")
                        | ("speech", "character" | "second" | "minute")
                        | ("transcription", "second" | "minute")
                )
                || !catalog::rate(&row.price_usd)
                || (row.available && !row.price_usd.bytes().any(|b| matches!(b, b'1'..=b'9')))
                || row.recommended && (!row.available || !preferred.insert(&row.capability))
            {
                return None;
            }
        }
        Some(dir)
    }
    pub fn advertise(&self, status: &mut Value) {
        if !self.models.is_empty() {
            status["media_models"] = json!(&self.models)
        }
    }
    fn select(&self, id: &str, cap: &str) -> ApiResult<&str> {
        self.models
            .iter()
            .find(|m| m.available && m.id == id && m.capability == cap)
            .and_then(|m| m.id.strip_prefix("go-"))
            .ok_or_else(denied)
    }
}

pub(super) fn routes() -> Router<AppState> {
    Router::new()
        .route("/v1/images/generations", post(generate))
        .route("/v1/videos", post(generate))
        .route("/v1/videos/{job}", get(video_status))
        .route("/v1/videos/{job}/content", get(video_content))
        .route("/v1/audio/speech", post(generate))
        .route("/v1/audio/transcriptions", post(transcribe))
        .layer(DefaultBodyLimit::max(5 * 1024 * 1024))
}
async fn session(s: &AppState, h: &HeaderMap, poll: bool) -> ApiResult<(Arc<Service>, Identity)> {
    let cfg = enabled(s)?;
    let token = auth::extract_bearer_token(h)
        .filter(|v| v.len() == 70 && v.starts_with("go_mt_"))
        .ok_or_else(auth_error)?;
    let (id, _) = resolve(s, &token, false).await?;
    if cfg.media.group <= 0 {
        return Err(denied());
    }
    if poll {
        throttle(s, &id.uid, "media_poll", 16., 3.)?
    } else {
        throttle(s, &id.uid, "media_run", 6., 1.)?
    }
    Ok((cfg, id))
}
fn media_key(cfg: &Service, id: &Identity) -> Zeroizing<String> {
    Zeroizing::new(format!("go_{}", cfg.derive("media", &id.subject).as_str()))
}
async fn provision_key(cfg: &Service, id: &Identity) -> ApiResult<Zeroizing<String>> {
    let key = media_key(cfg, id);
    let _guard = cfg.creation[id.subject.as_bytes()[0] as usize % cfg.creation.len()]
        .lock()
        .await;
    let check = cfg
        .client
        .get(format!("{}/v1/usage", cfg.origin))
        .bearer_auth(key.as_str())
        .timeout(Duration::from_secs(4))
        .send()
        .await
        .map_err(|_| internal())?;
    if check.status() == StatusCode::OK {
        return Ok(key);
    }
    if check.status() != StatusCode::UNAUTHORIZED {
        return Err(denied());
    }
    // Only a missing key may result in provisioning. Never retry a generation.
    let (jwt, _) = cfg.login(id).await?;
    let group = cfg.media.group;
    let obj=cfg.native("/api/v1/keys",Access::User(&jwt),Some(json!({
        "name":"codex go media","custom_key":key.as_str(),"group_id":group,"ip_whitelist":["127.0.0.1"]
    }))).await?;
    if obj["key"] != key.as_str() || obj["group_id"] != group || obj["status"] != "active" {
        return Err(denied());
    }
    Ok(key)
}
fn request(cfg: &Service, method: Method, path: &str, key: &str) -> reqwest::RequestBuilder {
    cfg.client
        .request(method, format!("{}/v1/{}", cfg.origin, path))
        .bearer_auth(key)
        .timeout(Duration::from_secs(145))
}
async fn checked(res: reqwest::Response) -> ApiResult<reqwest::Response> {
    match res.status() {
        StatusCode::OK | StatusCode::ACCEPTED => Ok(res),
        StatusCode::TOO_MANY_REQUESTS => Err(error(StatusCode::TOO_MANY_REQUESTS, "media_busy")),
        StatusCode::PAYMENT_REQUIRED => {
            Err(error(StatusCode::PAYMENT_REQUIRED, "insufficient_quota"))
        }
        StatusCode::BAD_REQUEST => Err(invalid()),
        StatusCode::FORBIDDEN => {
            let payload = bytes(res, 4096).await?;
            if proxy::sub2_credit_exhausted(&payload) {
                Err(error(StatusCode::PAYMENT_REQUIRED, "insufficient_quota"))
            } else {
                Err(denied())
            }
        }
        StatusCode::UNAUTHORIZED => Err(denied()),
        _ => Err(error(StatusCode::BAD_GATEWAY, "media_unavailable")),
    }
}
async fn bytes(mut res: reqwest::Response, limit: usize) -> ApiResult<Vec<u8>> {
    let mut data = Vec::new();
    while let Some(chunk) = res.chunk().await.map_err(|_| internal())? {
        if data.len() + chunk.len() > limit {
            return Err(internal());
        }
        data.extend_from_slice(&chunk);
    }
    Ok(data)
}
async fn payload(res: reqwest::Response, limit: usize) -> ApiResult<Value> {
    serde_json::from_slice(&bytes(res, limit).await?).map_err(|_| internal())
}

fn text<'a>(v: &'a Value, key: &str, max: usize) -> ApiResult<&'a str> {
    v[key]
        .as_str()
        .filter(|s| !s.trim().is_empty() && s.len() <= max)
        .ok_or_else(invalid)
}
fn prepare(dir: &Directory, cap: &str, body: &Value) -> ApiResult<Value> {
    let model = dir.select(text(body, "model", 96)?, cap)?;
    match cap {
        "image" => {
            if body["n"] != 1 {
                return Err(invalid());
            }
            let ratio = match body["size"].as_str().unwrap_or("1024x1024") {
                "1024x1024" | "1:1" => "1:1",
                "1024x1792" | "1024x1536" | "9:16" => "9:16",
                "1792x1024" | "1536x1024" | "16:9" => "16:9",
                _ => return Err(invalid()),
            };
            Ok(
                json!({"model":model,"prompt":text(body,"prompt",16000)?,"n":1,"response_format":"b64_json","aspect_ratio":ratio}),
            )
        }
        "video" => {
            let duration = body["duration"]
                .as_u64()
                .filter(|s| (1..=15).contains(s))
                .ok_or_else(invalid)?;
            let aspect = body["aspect_ratio"].as_str().unwrap_or("9:16");
            if !matches!(aspect, "9:16" | "16:9" | "1:1" | "3:4" | "4:3") {
                return Err(invalid());
            }
            Ok(
                json!({"model":model,"prompt":text(body,"prompt",16000)?,"duration":duration,"aspect_ratio":aspect,"resolution":"480p"}),
            )
        }
        "speech" => Ok(
            json!({"model":model,"text":text(body,"input",12000)?,"voice_id":"eve","output_format":{"codec":"mp3"}}),
        ),
        _ => Err(invalid()),
    }
}

async fn generate(
    State(s): State<AppState>,
    h: HeaderMap,
    OriginalUri(uri): OriginalUri,
    Json(body): Json<Value>,
) -> ApiResult<Response> {
    let (cfg, id) = session(&s, &h, false).await?;
    let (cap, path) = if uri.path().ends_with("/images/generations") {
        ("image", "images/generations")
    } else if uri.path().ends_with("/audio/speech") {
        ("speech", "tts")
    } else {
        ("video", "videos/generations")
    };
    let input = prepare(&cfg.media, cap, &body)?;
    let key = provision_key(&cfg, &id).await?;
    let res = checked(
        request(&cfg, Method::POST, path, &key)
            .json(&input)
            .send()
            .await
            .map_err(|_| internal())?,
    )
    .await?;
    if cap == "speech" {
        let audio = bytes(res, 8 * 1024 * 1024).await?;
        if !(audio.starts_with(b"ID3") || audio.first() == Some(&0xff)) {
            return Err(internal());
        }
        return Ok((
            [
                ("content-type", "audio/mpeg"),
                ("cache-control", "no-store"),
            ],
            audio,
        )
            .into_response());
    }
    let v = payload(res, 16 * 1024 * 1024).await?;
    let out = if cap == "image" {
        let b64 = text(&v["data"][0], "b64_json", 16 * 1024 * 1024)?;
        if !b64
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"+/=".contains(&b))
        {
            return Err(internal());
        }
        json!({"model":body["model"],"data":[{"b64_json":b64}]})
    } else {
        let job = v["request_id"]
            .as_str()
            .filter(|v| valid_job(v))
            .ok_or_else(internal)?;
        json!({"model":body["model"],"id":ticket(&cfg,&id,job),"status":"pending"})
    };
    Ok(Json(out).into_response())
}
fn valid_job(job: &str) -> bool {
    (1..=92).contains(&job.len())
        && job
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"_-".contains(&b))
}
fn ticket(cfg: &Service, id: &Identity, job: &str) -> String {
    format!(
        "{}_{}",
        job,
        cfg.derive("media-video", &format!("{}\0{job}", id.subject))
            .as_str()
    )
}
fn open_job<'a>(cfg: &Service, id: &Identity, value: &'a str) -> ApiResult<&'a str> {
    let (job, _) = value.rsplit_once('_').ok_or_else(denied)?;
    if !valid_job(job) || !bool::from(ticket(cfg, id, job).as_bytes().ct_eq(value.as_bytes())) {
        return Err(denied());
    }
    Ok(job)
}
async fn video_status(
    State(s): State<AppState>,
    h: HeaderMap,
    Path(value): Path<String>,
) -> ApiResult<Json<Value>> {
    let (cfg, id) = session(&s, &h, true).await?;
    let job = open_job(&cfg, &id, &value)?;
    let res = checked(
        request(
            &cfg,
            Method::GET,
            &format!("videos/{job}"),
            &media_key(&cfg, &id),
        )
        .send()
        .await
        .map_err(|_| internal())?,
    )
    .await?;
    let v = payload(res, 128 * 1024).await?;
    let status = match v["status"].as_str() {
        Some("pending" | "processing" | "queued" | "in_progress") => "pending",
        Some("done" | "completed" | "succeeded") if v["video"]["respect_moderation"] != false => {
            "completed"
        }
        _ => "failed",
    };
    Ok(Json(
        json!({"id":value,"status":status,"content":status=="completed"}),
    ))
}
async fn video_content(
    State(s): State<AppState>,
    h: HeaderMap,
    Path(value): Path<String>,
) -> ApiResult<Response> {
    let (cfg, id) = session(&s, &h, true).await?;
    let job = open_job(&cfg, &id, &value)?;
    let res = checked(
        request(
            &cfg,
            Method::GET,
            &format!("videos/{job}/content"),
            &media_key(&cfg, &id),
        )
        .send()
        .await
        .map_err(|_| internal())?,
    )
    .await?;
    if res
        .headers()
        .get("content-type")
        .and_then(|v| v.to_str().ok())
        .is_none_or(|v| !v.starts_with("video/mp4") && !v.starts_with("application/octet-stream"))
    {
        return Err(internal());
    }
    Ok((
        [
            ("content-type", "video/mp4"),
            ("cache-control", "private, no-store"),
        ],
        axum::body::Body::from_stream(res.bytes_stream()),
    )
        .into_response())
}

async fn transcribe(
    State(s): State<AppState>,
    h: HeaderMap,
    data: Bytes,
) -> ApiResult<Json<Value>> {
    let (cfg, id) = session(&s, &h, false).await?;
    let content_type = h
        .get("content-type")
        .and_then(|x| x.to_str().ok())
        .ok_or_else(invalid)?;
    let boundary = content_type
        .strip_prefix("multipart/form-data; boundary=")
        .filter(|b| valid_job(b))
        .ok_or_else(invalid)?;
    // The Android recorder always sends model first. Do not allow arbitrary
    // alternate routes, repeated models, or additional uploaded files.
    let marker = format!("--{boundary}\r\n");
    let parts: Vec<_> = data
        .windows(marker.len())
        .enumerate()
        .filter(|(_, s)| *s == marker.as_bytes())
        .map(|(i, _)| i)
        .take(4)
        .collect();
    if !(2..=3).contains(&parts.len()) || parts[0] != 0 {
        return Err(invalid());
    }
    let mut model = None;
    let mut wav = None;
    for (i, &pos) in parts.iter().enumerate() {
        let blob = &data[pos + marker.len()..parts.get(i + 1).copied().unwrap_or(data.len())];
        let n = blob
            .windows(4)
            .position(|s| s == b"\r\n\r\n")
            .ok_or_else(invalid)?;
        let header = std::str::from_utf8(&blob[..n]).map_err(|_| invalid())?;
        let content = &blob[n + 4..];
        if header.contains("name=\"model\"") && model.is_none() {
            model = Some(std::str::from_utf8(content).map_err(|_| invalid())?.trim());
        } else if header.contains("name=\"file\"") && wav.is_none() {
            let end = format!("\r\n--{boundary}--\r\n");
            let audio = content.strip_suffix(end.as_bytes()).ok_or_else(invalid)?;
            if audio.len() < 44 || !audio.starts_with(b"RIFF") || &audio[8..12] != b"WAVE" {
                return Err(invalid());
            }
            wav = Some(audio);
        } else if !header.contains("name=\"language\"") {
            return Err(invalid());
        }
    }
    let route = cfg
        .media
        .select(model.ok_or_else(invalid)?, "transcription")?;
    let mut form=format!("{marker}Content-Disposition: form-data; name=\"model\"\r\n\r\n{route}\r\n{marker}Content-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\nContent-Type: audio/wav\r\n\r\n").into_bytes();
    form.extend_from_slice(wav.ok_or_else(invalid)?);
    form.extend_from_slice(format!("\r\n--{boundary}--\r\n").as_bytes());
    let key = provision_key(&cfg, &id).await?;
    let res = checked(
        request(&cfg, Method::POST, "stt", &key)
            .header("content-type", content_type)
            .body(form)
            .send()
            .await
            .map_err(|_| internal())?,
    )
    .await?;
    let value = payload(res, 128 * 1024).await?;
    Ok(Json(json!({"text":text(&value,"text",48000)?})))
}

#[cfg(test)]
mod tests {
    use super::*;
    fn sample() -> Value {
        json!({"group":30,"models":[
            {"id":"go-pic","display_name":"Picture","available":true,"recommended":true,"capability":"image","unit":"image","price_usd":"0.016632"},
            {"id":"go-film","display_name":"Video","available":true,"recommended":true,"capability":"video","unit":"second","price_usd":"0.0252"},
            {"id":"go-offline","display_name":"Not ready","available":false,"recommended":false,"capability":"speech","unit":"character","price_usd":"0"}]})
    }
    fn parsed(v: &Value) -> Option<Directory> {
        Directory::parse(v.to_string().as_bytes())
    }

    #[test]
    fn public_media_has_no_group_unknown_routes_or_zero_priced_activations() {
        let mut doc = sample();
        let dir = parsed(&doc).unwrap();
        let mut status = json!({});
        dir.advertise(&mut status);
        assert_eq!(status, json!({"media_models":doc["models"]}));
        assert!(dir.select("go-offline", "speech").is_err());
        assert!(dir.select("go-pic", "video").is_err());
        assert!(dir.select("go-nonexistent", "speech").is_err());
        for (field, value) in [
            ("id", json!("go-../x")),
            ("price_usd", json!("0.00")),
            ("unit", json!("second")),
            ("endpoint", json!("external")),
        ] {
            let mut v = sample();
            v["models"][0][field] = value;
            assert!(parsed(&v).is_none());
        }
        doc["models"][0]["id"] = json!("go-film");
        assert!(parsed(&doc).is_none());
    }

    #[test]
    fn native_media_only_sends_quoted_parameters() {
        let d = parsed(&sample()).unwrap();
        let req = json!({"model":"go-pic","n":1,"size":"1024x1024","prompt":"test","webhook":"elsewhere"});
        let body = prepare(&d, "image", &req).unwrap();
        assert_eq!(body["model"], "pic");
        assert!(body.get("webhook").is_none());
        let mut v = json!({"model":"go-film","duration":5,"prompt":"test","resolution":"4k"});
        assert_eq!(prepare(&d, "video", &v).unwrap()["resolution"], "480p");
        v["duration"] = json!(1000);
        assert!(prepare(&d, "video", &v).is_err());
        assert!(prepare(&d, "image", &v).is_err());
    }
    #[test]
    fn media_jobs_and_billing_keys_belong_to_one_identity() {
        let service = Service::build(
            PRIVATE.into(),
            Zeroizing::new("a".repeat(64)),
            Zeroizing::new("b".repeat(64)),
            1,
            2,
        )
        .unwrap();
        let owner = |s: &str| Identity {
            uid: s.into(),
            subject: s.into(),
            session: "test".into(),
            eligible: false,
            expires: 1,
            bound: Some(1),
        };
        let a = owner("a");
        let b = owner("b");
        let t = ticket(&service, &a, "job_1");
        assert_eq!(open_job(&service, &a, &t).unwrap(), "job_1");
        assert!(open_job(&service, &b, &t).is_err());
        assert!(open_job(&service, &a, &t.replace("job_1", "job_2")).is_err());
        assert!(open_job(&service, &a, &ticket(&service, &a, "../../etc")).is_err());
        assert!(media_key(&service, &a) != media_key(&service, &b));
        assert!(media_key(&service, &a) != service.key(&a));
    }
}
