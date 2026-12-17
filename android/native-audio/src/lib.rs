//! Stateless JNI bridge for mono 16 kHz, little-endian PCM16.
#![deny(unsafe_op_in_unsafe_fn)]

const MAX_SAMPLES: usize = 4096;
const RATE: u32 = 16_000;
const MAX_TIME: u32 = 45 * RATE;
const THRESHOLD: u64 = 350 * 350;

fn samples(bytes: &[i8]) -> impl Iterator<Item = i16> + '_ {
    bytes
        .chunks_exact(2)
        .map(|b| i16::from_le_bytes([b[0] as u8, b[1] as u8]))
}

fn normalize(bytes: &[i8], output: &mut [f32]) {
    for (out, sample) in output.iter_mut().zip(samples(bytes)) {
        *out = sample as f32 * (1.0 / 32768.0);
    }
}

// Keep the two sample counters in a Kotlin-owned Long. No native handles,
// lifetime management or shared mutable state between microphone sessions.
fn advance(state: i64, bytes: &[i8]) -> i64 {
    let frames = (bytes.len() / 2) as u32;
    if frames == 0 || state < 0 {
        return state;
    }
    let elapsed = (state >> 32) as u32;
    let previous = state as u32;
    if elapsed >= MAX_TIME || previous > elapsed {
        return -1;
    }
    let total = elapsed + frames;
    let energy: u64 = samples(bytes)
        .map(|v| {
            let v = i32::from(v);
            (v * v) as u64
        })
        .sum();
    let last = if energy / u64::from(frames) > THRESHOLD {
        total
    } else {
        previous
    };
    if total >= MAX_TIME || (last != 0 && total - last > 2 * RATE) {
        -1
    } else {
        (i64::from(total) << 32) | i64::from(last)
    }
}

mod bridge;
mod speech;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn signed_pcm_and_partial_buffer() {
        let mut out = [7.0; 5];
        normalize(&[0, -128, -1, -1, 0, 0, -1, 127], &mut out);
        assert_eq!(out, [-1.0, -1.0 / 32768.0, 0.0, 32767.0 / 32768.0, 7.0]);
    }

    #[test]
    fn silence_only_stops_at_limit() {
        let mut state = 0;
        for _ in 0..449 {
            state = advance(state, &[0; 3200]);
            assert!(state > 0);
        }
        assert_eq!(advance(state, &[0; 3200]), -1);
    }

    #[test]
    fn exact_threshold_and_loud_chunk_do_not_overflow() {
        assert_eq!(advance(0, &[94, 1]) as u32, 0);
        assert_eq!(advance(0, &[95, 1]) as u32, 1);
        assert_eq!(
            advance(0, &[0, -128].repeat(MAX_SAMPLES)) as u32,
            MAX_SAMPLES as u32
        );
    }

    #[test]
    fn pauses_restart_after_speech() {
        let mut state = 0;
        for _ in 0..2 {
            state = advance(state, &[0, -128]);
            for _ in 0..20 {
                state = advance(state, &[0; 3200]);
            }
            assert!(state > 0);
        }
        assert_eq!(advance(state, &[0, 0]), -1);
        assert_eq!(advance(-1, &[95, 1]), -1);
    }
}
