use super::{advance, normalize, MAX_SAMPLES};
use jni::{
    objects::{JByteArray, JFloatArray, JObject},
    JNIEnv,
};

fn read<'a>(env: &JNIEnv, input: &JByteArray, length: i32, buf: &'a mut [i8]) -> Option<&'a [i8]> {
    if length <= 0 || length % 2 != 0 || length > env.get_array_length(input).ok()? {
        return None;
    }
    let bytes = buf.get_mut(..length as usize)?;
    env.get_byte_array_region(input, 0, bytes).ok()?;
    Some(bytes)
}

#[no_mangle]
pub extern "system" fn Java_com_ayaf_personalassistant_voice_audio_NativeAudio_convert(
    env: JNIEnv,
    _this: JObject,
    input: JByteArray,
    length: i32,
    output: JFloatArray,
) -> i32 {
    let mut buf = [0; MAX_SAMPLES * 2];
    let Some(bytes) = read(&env, &input, length, &mut buf) else {
        return 0;
    };
    let count = length / 2;
    if env.get_array_length(&output).ok() != Some(count) {
        return 0;
    }
    let mut floats = [0.0; MAX_SAMPLES];
    let out = &mut floats[..count as usize];
    normalize(bytes, out);
    if env.set_float_array_region(&output, 0, out).is_err() {
        return 0;
    }
    count
}

#[no_mangle]
pub extern "system" fn Java_com_ayaf_personalassistant_voice_audio_NativeAudio_endpoint(
    env: JNIEnv,
    _this: JObject,
    input: JByteArray,
    length: i32,
    state: i64,
) -> i64 {
    let mut buf = [0; MAX_SAMPLES * 2];
    read(&env, &input, length, &mut buf).map_or(state, |bytes| advance(state, bytes))
}

#[no_mangle]
pub extern "system" fn Java_com_ayaf_personalassistant_voice_audio_NativeAudio_phrase(
    env: JNIEnv,
    _this: JObject,
    input: jni::objects::JCharArray,
    length: i32,
    flush: jni::sys::jboolean,
) -> i32 {
    let mut buf = [0; super::speech::LIMIT];
    if length <= 0 || length > env.get_array_length(&input).unwrap_or(0) {
        return -1;
    }
    let Some(chars) = buf.get_mut(..length as usize) else {
        return -1;
    };
    if env.get_char_array_region(&input, 0, chars).is_err() {
        return -1;
    }
    let (end, n) = super::speech::phrase(chars, flush != 0);
    if n > 0 && env.set_char_array_region(&input, 0, &chars[..n]).is_err() {
        return -1;
    }
    ((end as i32) << 16) | n as i32
}
