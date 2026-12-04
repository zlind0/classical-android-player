//! Cover image resizing and AVIF encoding for compressed ebook archives.

use anyhow::{anyhow, Context, Result};
use image::imageops::FilterType;
use image::GenericImageView;
use ravif::{Encoder, Img};
use rgb::RGB8;
use sha2::{Digest, Sha256};

const MAX_INPUT_BYTES: usize = 16 * 1024 * 1024;
const MAX_INPUT_DIM: u32 = 16_384;

#[derive(Debug, Clone)]
pub struct EncodedCover {
    pub width: u32,
    pub height: u32,
    pub data: Vec<u8>,
    pub hash: [u8; 16],
}

/// Decodes raw image bytes (JPEG/PNG/WEBP/GIF/BMP/TIFF), downscales so that
/// `max(width, height) <= max_px` (without upscaling), composites alpha onto a
/// white background, and encodes as AVIF.
pub fn encode_cover_avif(raw: &[u8], max_px: u32, quality: f32) -> Result<EncodedCover> {
    if raw.is_empty() || raw.len() > MAX_INPUT_BYTES {
        return Err(anyhow!("cover bytes empty or too large ({})", raw.len()));
    }
    let img = image::load_from_memory(raw).context("decode cover image")?;
    let (w, h) = img.dimensions();
    if w == 0 || h == 0 || w > MAX_INPUT_DIM || h > MAX_INPUT_DIM {
        return Err(anyhow!("invalid cover dimensions {w}x{h}"));
    }

    let resized = if w > max_px || h > max_px {
        img.resize(max_px, max_px, FilterType::CatmullRom)
    } else {
        img
    };

    let rgba = resized.to_rgba8();
    let (rw, rh) = rgba.dimensions();
    let mut rgb_pixels = Vec::with_capacity((rw * rh) as usize);
    for px in rgba.pixels() {
        let [r, g, b, a] = px.0;
        if a == 255 {
            rgb_pixels.push(RGB8::new(r, g, b));
        } else {
            let alpha = a as u16;
            let inv = 255 - alpha;
            let out_r = ((r as u16 * alpha + 255 * inv) / 255) as u8;
            let out_g = ((g as u16 * alpha + 255 * inv) / 255) as u8;
            let out_b = ((b as u16 * alpha + 255 * inv) / 255) as u8;
            rgb_pixels.push(RGB8::new(out_r, out_g, out_b));
        }
    }

    let encoded = Encoder::new()
        .with_quality(quality.clamp(10.0, 100.0))
        .with_speed(6)
        .encode_rgb(Img::new(&rgb_pixels, rw as usize, rh as usize))
        .map_err(|e| anyhow!("encode avif: {e}"))?;

    let digest = Sha256::digest(&encoded.avif_file);
    let mut hash = [0u8; 16];
    hash.copy_from_slice(&digest[..16]);

    Ok(EncodedCover {
        width: rw,
        height: rh,
        data: encoded.avif_file,
        hash,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use image::{ImageBuffer, ImageFormat, Rgba};
    use std::io::Cursor;

    fn make_png(w: u32, h: u32) -> Vec<u8> {
        let img: ImageBuffer<Rgba<u8>, Vec<u8>> = ImageBuffer::from_fn(w, h, |x, y| {
            Rgba([(x % 255) as u8, (y % 255) as u8, 128, 255])
        });
        let mut out = Vec::new();
        img.write_to(&mut Cursor::new(&mut out), ImageFormat::Png)
            .unwrap();
        out
    }

    #[test]
    fn resizes_large_cover_to_400_max_edge_avif() {
        let png = make_png(800, 1200);
        let enc = encode_cover_avif(&png, 400, 62.0).unwrap();
        assert_eq!(enc.height, 400);
        assert!(enc.width <= 400 && enc.width > 0);
        assert!(enc.data.len() > 16);
        assert_eq!(&enc.data[4..12], b"ftypavif");
    }

    #[test]
    fn does_not_upscale_small_cover() {
        let png = make_png(180, 240);
        let enc = encode_cover_avif(&png, 400, 62.0).unwrap();
        assert_eq!(enc.width, 180);
        assert_eq!(enc.height, 240);
        assert_eq!(&enc.data[4..12], b"ftypavif");
    }
}
