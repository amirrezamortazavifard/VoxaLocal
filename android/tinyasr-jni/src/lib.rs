use jni::objects::{JClass, JFloatArray, JString};
use jni::sys::{jfloat, jint, jlong, jstring};
use jni::JNIEnv;
use serde_json::json;
use std::fs;
use std::sync::Arc;
use tinyasr::{Event, Files, Models, Options, Session, Transcription, Word};

struct EngineHandle {
    models: Arc<Models>,
}

struct SessionHandle {
    _models: Arc<Models>,
    session: Session<'static>,
}

fn words_to_string(words: &[Word]) -> String {
    let mut out = String::new();
    for (i, w) in words.iter().enumerate() {
        if i > 0 && !w.join {
            out.push(' ');
        }
        out.push_str(&w.text);
    }
    out
}

fn parse_langs(spec: &str) -> Vec<&str> {
    let list: Vec<&str> = spec
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .collect();
    if list.is_empty() {
        vec!["fa", "en"]
    } else {
        list
    }
}

fn process_events(events: Vec<Event>) -> (String, String) {
    let mut committed = String::new();
    let mut partial = String::new();

    for ev in events {
        match ev {
            Event::Commit(words) => {
                let text = words_to_string(&words);
                if !text.is_empty() {
                    if !committed.is_empty() {
                        committed.push(' ');
                    }
                    committed.push_str(&text);
                }
            }
            Event::Partial { open, tail } => {
                let mut combined = open;
                combined.extend(tail);
                partial = words_to_string(&combined);
            }
            _ => {}
        }
    }

    (committed, partial)
}

#[no_mangle]
pub extern "system" fn Java_com_voxlocal_android_asr_NativeAsr_nativeLoad(
    mut env: JNIEnv,
    _class: JClass,
    asr_path: JString,
    vad_path: JString,
) -> jlong {
    let asr_str: String = match env.get_string(&asr_path) {
        Ok(s) => s.into(),
        Err(_) => return 0,
    };
    let vad_str: String = match env.get_string(&vad_path) {
        Ok(s) => s.into(),
        Err(_) => return 0,
    };

    let Ok(asr_bytes) = fs::read(&asr_str) else {
        return 0;
    };
    let Ok(vad_bytes) = fs::read(&vad_str) else {
        return 0;
    };

    let Ok(mut models) = Models::load(Files {
        asr: &asr_bytes,
        vad: &vad_bytes,
    }) else {
        return 0;
    };

    let threads = std::thread::available_parallelism()
        .map(|n| n.get())
        .unwrap_or(4)
        .clamp(1, 4);
    models.set_threads(threads);

    let boxed = Box::new(EngineHandle {
        models: Arc::new(models),
    });
    Box::into_raw(boxed) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_voxlocal_android_asr_NativeAsr_nativeFree(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        unsafe {
            drop(Box::from_raw(handle as *mut EngineHandle));
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_voxlocal_android_asr_NativeAsr_nativeStartSession(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    langs: JString,
    beam: jint,
) -> jlong {
    if handle == 0 {
        return 0;
    }
    let engine = unsafe { &*(handle as *const EngineHandle) };
    let lang_str: String = env
        .get_string(&langs)
        .map(Into::into)
        .unwrap_or_else(|_| "fa".to_string());
    let lang_vec = parse_langs(&lang_str);

    let opts = Options {
        start_lang: lang_vec.first().copied().unwrap_or("fa").to_string(),
        beam: (beam.max(1)) as usize,
        ..Default::default()
    };

    // Safety: `_models` Arc keeps `Models` alive for the exact lifetime of `SessionHandle`.
    let models_arc = Arc::clone(&engine.models);
    let models_ref: &'static Models = unsafe { &*(Arc::as_ptr(&models_arc)) };
    let session = Session::new(models_ref, &lang_vec, opts);

    let boxed = Box::new(SessionHandle {
        _models: models_arc,
        session,
    });
    Box::into_raw(boxed) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_voxlocal_android_asr_NativeAsr_nativePushAudio(
    env: JNIEnv,
    _class: JClass,
    session_handle: jlong,
    pcm: JFloatArray,
) -> jstring {
    let empty = env
        .new_string(r#"{"commit":"","partial":""}"#)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut());

    if session_handle == 0 {
        return empty;
    }
    let Ok(len) = env.get_array_length(&pcm) else {
        return empty;
    };
    if len <= 0 {
        return empty;
    }

    let mut buf = vec![0.0 as jfloat; len as usize];
    if env.get_float_array_region(&pcm, 0, &mut buf).is_err() {
        return empty;
    }

    let sh = unsafe { &mut *(session_handle as *mut SessionHandle) };
    let events = sh.session.push(&buf);
    let (commit, partial) = process_events(events);

    let payload = json!({
        "commit": commit,
        "partial": partial,
    })
    .to_string();

    env.new_string(payload)
        .map(|s| s.into_raw())
        .unwrap_or(empty)
}

#[no_mangle]
pub extern "system" fn Java_com_voxlocal_android_asr_NativeAsr_nativeFinishSession(
    env: JNIEnv,
    _class: JClass,
    session_handle: jlong,
) -> jstring {
    let empty = env
        .new_string(r#"{"commit":"","partial":""}"#)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut());

    if session_handle == 0 {
        return empty;
    }

    let sh = unsafe { &mut *(session_handle as *mut SessionHandle) };
    let events = sh.session.finish();
    let (commit, partial) = process_events(events);

    let payload = json!({
        "commit": commit,
        "partial": partial,
    })
    .to_string();

    env.new_string(payload)
        .map(|s| s.into_raw())
        .unwrap_or(empty)
}

#[no_mangle]
pub extern "system" fn Java_com_voxlocal_android_asr_NativeAsr_nativeFreeSession(
    _env: JNIEnv,
    _class: JClass,
    session_handle: jlong,
) {
    if session_handle != 0 {
        unsafe {
            drop(Box::from_raw(session_handle as *mut SessionHandle));
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_voxlocal_android_asr_NativeAsr_nativeTranscribeFile(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    pcm: JFloatArray,
    langs: JString,
    beam: jint,
) -> jstring {
    let empty = env
        .new_string("")
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut());

    if handle == 0 {
        return empty;
    }

    let Ok(len) = env.get_array_length(&pcm) else {
        return empty;
    };
    if len <= 0 {
        return empty;
    }

    let mut buf = vec![0.0 as jfloat; len as usize];
    if env.get_float_array_region(&pcm, 0, &mut buf).is_err() {
        return empty;
    }

    let lang_str: String = env
        .get_string(&langs)
        .map(Into::into)
        .unwrap_or_else(|_| "fa".to_string());
    let lang_vec = parse_langs(&lang_str);

    let engine = unsafe { &*(handle as *const EngineHandle) };
    let transcription = Transcription::new(&engine.models, &buf, &lang_vec, (beam.max(1)) as usize);

    let mut full = String::new();
    for piece in transcription {
        let piece_txt = words_to_string(&piece);
        if !piece_txt.is_empty() {
            if !full.is_empty() {
                full.push(' ');
            }
            full.push_str(&piece_txt);
        }
    }

    env.new_string(full)
        .map(|s| s.into_raw())
        .unwrap_or(empty)
}
