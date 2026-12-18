//! Android stages validated images under a random UUID in the private outbox.
//! Only that ID crosses JNI. Never interpret a request field as a filesystem path.
use std::fs::File;
use std::io::{self, Read, Write};
use std::path::Path;

use base64::{engine::general_purpose::STANDARD, write::EncoderWriter};
use uuid::Uuid;

use crate::error::{CoreError, Result};

const MAX_BYTES: u64 = 8 * 1024 * 1024;

fn unavailable(_: io::Error) -> CoreError {
    CoreError::Validation("Image unavailable. Please attach it again.".into())
}

pub(super) fn data_url(dir: &Path, id: Uuid) -> Result<String> {
    let path = dir.join(id.to_string());
    let meta = path.symlink_metadata().map_err(unavailable)?;
    if !meta.is_file() || !(12..=MAX_BYTES).contains(&meta.len()) {
        return Err(CoreError::Validation("Choose an image up to 8 MiB.".into()));
    }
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
            let url = data_url(dir.path(), id).unwrap();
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
        assert!(data_url(dir.path(), id).is_err());
        std::fs::write(&path, b"GIF89a").unwrap();
        assert!(data_url(dir.path(), id).is_err());
        std::fs::write(&path, b"RIFF0000WAVE").unwrap();
        assert!(data_url(dir.path(), id).is_err());
        std::fs::write(&path, b"RIFF0000WEBP").unwrap();
        File::options()
            .write(true)
            .open(&path)
            .unwrap()
            .set_len(MAX_BYTES + 1)
            .unwrap();
        assert!(data_url(dir.path(), id).is_err());
        let err = serde_json::from_str::<super::super::ChatRequest>(
            r#"{"provider":"openai","image_id":"../memories.db"}"#,
        );
        assert!(err.is_err());
    }
}
