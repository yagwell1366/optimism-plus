//! Android stages validated images under a random UUID in the private outbox.
//! Only that ID crosses JNI. Never interpret a request field as a filesystem path.
use std::fs::File;
use std::io::{self, Read, Write};
use std::path::Path;

use base64::{engine::general_purpose::STANDARD, write::EncoderWriter};
use serde_json::{json, Value};
use uuid::Uuid;

use crate::error::{CoreError, Result};

pub(super) const MAX_IMAGES: usize = 8;
const MAX_TOTAL_BYTES: u64 = 32 * 1024 * 1024;
const MAX_BYTES: u64 = 8 * 1024 * 1024;

fn unavailable(_: io::Error) -> CoreError {
    CoreError::Validation("Image unavailable. Please attach it again.".into())
}

pub(super) fn load(dir: &Path, ids: &[Uuid]) -> Result<Vec<String>> {
    if ids.len() > MAX_IMAGES {
        return Err(CoreError::Validation("Choose up to 8 images.".into()));
    }
    let mut remaining = MAX_TOTAL_BYTES;
    ids.iter()
        .map(|&id| data_url(dir, id, &mut remaining))
        .collect()
}

/// Image-only turns have no text part. Move each URL into the payload without cloning it.
pub(super) fn user_message(text: String, images: Vec<String>) -> Value {
    if images.is_empty() {
        return json!({ "role": "user", "content": text });
    }
    let mut parts = Vec::with_capacity(images.len() + 1);
    if !text.trim().is_empty() {
        parts.push(json!({ "type": "text", "text": text }));
    }
    for url in images {
        let mut part = json!({ "type": "image_url", "image_url": {} });
        part["image_url"]["url"] = Value::String(url);
        parts.push(part);
    }
    let mut message = json!({ "role": "user" });
    message["content"] = Value::Array(parts);
    message
}

fn data_url(dir: &Path, id: Uuid, budget: &mut u64) -> Result<String> {
    let path = dir.join(id.to_string());
    let meta = path.symlink_metadata().map_err(unavailable)?;
    if !meta.is_file() || !(12..=MAX_BYTES).contains(&meta.len()) {
        return Err(CoreError::Validation("Choose an image up to 8 MiB.".into()));
    }
    *budget = budget
        .checked_sub(meta.len())
        .ok_or_else(|| CoreError::Validation("Choose images up to 32 MiB in total.".into()))?;
    let mut file = File::open(path).map_err(unavailable)?;
    let mut header = [0; 12];
    file.read_exact(&mut header).map_err(unavailable)?;
    let mime = if header.starts_with(b"\xff\xd8\xff") {
        "jpeg"
    } else if header.starts_with(b"\x89PNG\r\n\x1a\n") {
        "png"
    } else if header.starts_with(b"GIF87a") || header.starts_with(b"GIF89a") {
        "gif"
    } else if header.starts_with(b"RIFF") && &header[8..] == b"WEBP" {
        "webp"
    } else {
        return Err(CoreError::Validation("Choose a valid image.".into()));
    };

    let mut bytes = Vec::with_capacity(24 + (meta.len() as usize).div_ceil(3) * 4);
    write!(bytes, "data:image/{mime};base64,")?;
    let mut encoder = EncoderWriter::new(&mut bytes, &STANDARD);
    encoder.write_all(&header)?;
    let remaining = meta.len() - header.len() as u64;
    let copied = io::copy(&mut file.take(remaining + 1), &mut encoder).map_err(unavailable)?;
    if copied != remaining {
        return Err(CoreError::Validation(
            "Image changed. Please reattach it.".into(),
        ));
    }
    encoder.finish()?;
    drop(encoder);
    String::from_utf8(bytes).map_err(|_| CoreError::Internal("Image encoding failed".into()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use base64::Engine;

    #[test]
    fn optional_caption_and_ordered_images() {
        for text in ["", "  "] {
            let parts = user_message(text.into(), vec!["a".into(), "b".into()]);
            assert_eq!(
                parts["content"],
                json!([
                    {"type": "image_url", "image_url": {"url": "a"}},
                    {"type": "image_url", "image_url": {"url": "b"}}
                ])
            );
        }
        let one = user_message(String::new(), vec!["photo".into()]);
        assert_eq!(one["content"].as_array().unwrap().len(), 1);
        assert_eq!(one["content"][0]["type"], "image_url");
        let captioned = user_message("Compare".into(), vec!["a".into(), "b".into()]);
        assert_eq!(captioned["content"][0]["text"], "Compare");
        assert_eq!(captioned["content"][2]["image_url"]["url"], "b");
        assert_eq!(user_message("plain".into(), vec![])["content"], "plain");
    }

    #[test]
    fn batch_limits_apply_before_allocating_the_next_image() {
        let dir = tempfile::tempdir().unwrap();
        let id = Uuid::new_v4();
        std::fs::write(dir.path().join(id.to_string()), b"RIFF0000WEBP").unwrap();
        assert!(load(dir.path(), &[id; MAX_IMAGES + 1]).is_err());
        let mut budget = 23;
        assert!(data_url(dir.path(), id, &mut budget).is_ok());
        assert!(data_url(dir.path(), id, &mut budget).is_err());
    }

    #[test]
    fn encodes_original_bytes_across_buffer_and_padding_boundaries() {
        let dir = tempfile::tempdir().unwrap();
        let id = Uuid::new_v4();
        let path = dir.path().join(id.to_string());
        for (index, (header, mime)) in [
            (&b"\xff\xd8\xff"[..], "jpeg"),
            (b"\x89PNG\r\n\x1a\n", "png"),
            (b"GIF89a", "gif"),
            (b"RIFF0000WEBP", "webp"),
        ]
        .iter()
        .enumerate()
        {
            let mut image = header.to_vec();
            image.resize(65535 + index, 0xff);
            std::fs::write(&path, &image).unwrap();
            let url = load(dir.path(), &[id]).unwrap().remove(0);
            let (prefix, data) = url.split_once(',').unwrap();
            assert_eq!(format!("data:image/{mime};base64"), prefix);
            assert_eq!(STANDARD.decode(data).unwrap(), image);
        }
    }

    #[test]
    fn rejects_missing_non_image_truncated_and_oversize_files() {
        let dir = tempfile::tempdir().unwrap();
        let id = Uuid::new_v4();
        let path = dir.path().join(id.to_string());
        assert!(load(dir.path(), &[id]).is_err());
        std::fs::write(&path, b"GIF89a").unwrap();
        assert!(load(dir.path(), &[id]).is_err());
        std::fs::write(&path, b"RIFF0000WAVE").unwrap();
        assert!(load(dir.path(), &[id]).is_err());
        std::fs::write(&path, b"RIFF0000WEBP").unwrap();
        File::options()
            .write(true)
            .open(&path)
            .unwrap()
            .set_len(MAX_BYTES + 1)
            .unwrap();
        assert!(load(dir.path(), &[id]).is_err());
        let err = serde_json::from_str::<super::super::ChatRequest>(
            r#"{"provider":"openai","image_id":"../memories.db"}"#,
        );
        assert!(err.is_err());
    }
}
