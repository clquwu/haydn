//! What `QuilibriumNative.kt` calls. Every call may block, so never from the main thread.

use crate::{blind, merge, Delivery, Error, Reply, Result};
use jni::objects::{JByteArray, JClass, JObject, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jobjectArray, jstring};
use jni::JNIEnv;
use rand_core::{OsRng, RngCore};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::{Arc, OnceLock};

const DONE: u8 = 0;
const INCOMPLETE: u8 = 1;
const ASK_SERVER: u8 = 2;

fn runtime() -> &'static tokio::runtime::Runtime {
    static RUNTIME: OnceLock<tokio::runtime::Runtime> = OnceLock::new();
    RUNTIME.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread().worker_threads(2).enable_all().build().expect("threads can be started")
    })
}

/// Errors and panics become an `IOException`, and the answer is then `default`.
fn run<T>(env: &mut JNIEnv, default: T, work: impl FnOnce(&mut JNIEnv) -> Result<T>) -> T {
    let why = match catch_unwind(AssertUnwindSafe(|| work(env))) {
        Ok(Ok(answer)) => return answer,
        Ok(Err(error)) => error.to_string(),
        Err(_) => "Quilibrium stopped unexpectedly".to_string(),
    };
    if !env.exception_check().unwrap_or(true) {
        let _ = env.throw_new("java/io/IOException", why);
    }
    default
}

impl From<jni::errors::Error> for Error {
    fn from(_: jni::errors::Error) -> Self {
        Error::Other("Android didn't take the answer")
    }
}

/// # Safety
/// `handle` comes from `open` and `close` wasn't called with it.
unsafe fn delivery(handle: jlong) -> Arc<Delivery> {
    let held = unsafe { &*(handle as *const Arc<Delivery>) };
    held.clone()
}

fn text(env: &mut JNIEnv, from: &JString) -> Result<String> {
    Ok(env.get_string(from)?.into())
}

fn byte_arrays(env: &mut JNIEnv, all: &[Vec<u8>]) -> Result<jobjectArray> {
    let list = env.new_object_array(all.len() as i32, "[B", JObject::null())?;
    for (index, bytes) in all.iter().enumerate() {
        let bytes = env.byte_array_from_slice(bytes)?;
        env.set_object_array_element(&list, index as i32, &bytes)?;
        env.delete_local_ref(bytes)?;
    }
    Ok(list.into_raw())
}

#[no_mangle]
extern "system" fn Java_chat_haydn_shared_QuilibriumNative_open(mut env: JNIEnv, _: JClass, folder: JString, secrets: JString) -> jlong {
    run(&mut env, 0, |env| {
        let folder = text(env, &folder)?;
        let secrets = serde_json::from_str(&text(env, &secrets)?).map_err(|_| Error::Other("not a list of secrets"))?;
        let delivery = Arc::new(Delivery::open(std::path::Path::new(&folder), &secrets)?);
        Ok(Box::into_raw(Box::new(delivery)) as jlong)
    })
}

/// # Safety
/// See [`delivery`]. No other call may be under way.
#[no_mangle]
unsafe extern "system" fn Java_chat_haydn_shared_QuilibriumNative_close(mut env: JNIEnv, _: JClass, handle: jlong) {
    run(&mut env, (), |_| {
        drop(unsafe { Box::from_raw(handle as *mut Arc<Delivery>) });
        Ok(())
    })
}

/// # Safety
/// See [`delivery`].
#[no_mangle]
unsafe extern "system" fn Java_chat_haydn_shared_QuilibriumNative_setChat(mut env: JNIEnv, _: JClass, handle: jlong, chat: JString) {
    let delivery = unsafe { delivery(handle) };
    run(&mut env, (), |env| {
        let chat = serde_json::from_str(&text(env, &chat)?).map_err(|_| Error::Other("not a chat"))?;
        delivery.set_chat(&chat)
    })
}

/// # Safety
/// See [`delivery`].
#[no_mangle]
unsafe extern "system" fn Java_chat_haydn_shared_QuilibriumNative_forgetChat(mut env: JNIEnv, _: JClass, handle: jlong, group: JString) {
    let delivery = unsafe { delivery(handle) };
    run(&mut env, (), |env| delivery.forget_chat(&text(env, &group)?))
}

/// # Safety
/// See [`delivery`].
#[no_mangle]
unsafe extern "system" fn Java_chat_haydn_shared_QuilibriumNative_exchange(
    mut env: JNIEnv,
    _: JClass,
    handle: jlong,
    group: JString,
    request: JByteArray,
) -> jbyteArray {
    let delivery = unsafe { delivery(handle) };
    run(&mut env, std::ptr::null_mut(), |env| {
        let (group, request) = (text(env, &group)?, env.convert_byte_array(&request)?);
        let (kind, reply) = match delivery.exchange(&group, &request)? {
            Reply::Done(reply) => (DONE, reply),
            Reply::Incomplete(reply) => (INCOMPLETE, reply),
            Reply::AskServer => (ASK_SERVER, Vec::new()),
        };
        Ok(env.byte_array_from_slice(&[&[kind], &reply[..]].concat())?.into_raw())
    })
}

/// See [`Delivery::alert`].
///
/// # Safety
/// See [`delivery`].
#[no_mangle]
unsafe extern "system" fn Java_chat_haydn_shared_QuilibriumNative_alert(mut env: JNIEnv, _: JClass, handle: jlong, group: JString) {
    let delivery = unsafe { delivery(handle) };
    run(&mut env, (), |env| delivery.alert(&text(env, &group)?))
}

/// # Safety
/// See [`delivery`].
#[no_mangle]
unsafe extern "system" fn Java_chat_haydn_shared_QuilibriumNative_receive(
    mut env: JNIEnv,
    _: JClass,
    handle: jlong,
    groups: JString,
) -> jstring {
    let delivery = unsafe { delivery(handle) };
    run(&mut env, std::ptr::null_mut(), |env| {
        let groups: Option<Vec<String>> = serde_json::from_str(&text(env, &groups)?).map_err(|_| Error::Other("not a list of chats"))?;
        let synced = runtime().block_on(delivery.receive(groups.as_deref()))?;
        let answer = serde_json::to_string(&synced).map_err(|_| Error::Other("can't be written"))?;
        Ok(env.new_string(answer)?.into_raw())
    })
}

/// See [`Delivery::receive_new`].
///
/// # Safety
/// See [`delivery`].
#[no_mangle]
unsafe extern "system" fn Java_chat_haydn_shared_QuilibriumNative_receiveNew(
    mut env: JNIEnv,
    _: JClass,
    handle: jlong,
    group: JString,
) {
    let delivery = unsafe { delivery(handle) };
    run(&mut env, (), |env| {
        let group = text(env, &group)?;
        runtime().block_on(delivery.receive_new(&group)).map(drop)
    })
}

/// Goes on after this returned, see [`Delivery::prepare`].
///
/// # Safety
/// See [`delivery`].
#[no_mangle]
unsafe extern "system" fn Java_chat_haydn_shared_QuilibriumNative_prepare(
    mut env: JNIEnv,
    _: JClass,
    handle: jlong,
    group: JString,
) {
    let delivery = unsafe { delivery(handle) };
    run(&mut env, (), |env| {
        let group = text(env, &group)?;
        runtime().spawn(async move { delivery.prepare(&group).await });
        Ok(())
    })
}

/// True if a node has everything now, see [`Delivery::send_first`].
///
/// # Safety
/// See [`delivery`].
#[no_mangle]
unsafe extern "system" fn Java_chat_haydn_shared_QuilibriumNative_sendFirst(
    mut env: JNIEnv,
    _: JClass,
    handle: jlong,
    group: JString,
) -> jboolean {
    let delivery = unsafe { delivery(handle) };
    run(&mut env, 0, |env| {
        let group = text(env, &group)?;
        runtime().block_on(delivery.send_first(&group))?;
        Ok(!delivery.is_waiting(&group)? as jboolean)
    })
}

/// True if a node has everything now.
///
/// # Safety
/// See [`delivery`].
#[no_mangle]
unsafe extern "system" fn Java_chat_haydn_shared_QuilibriumNative_send(
    mut env: JNIEnv,
    _: JClass,
    handle: jlong,
    group: JString,
) -> jboolean {
    let delivery = unsafe { delivery(handle) };
    run(&mut env, 0, |env| {
        let group = text(env, &group)?;
        runtime().block_on(delivery.send(&group))?;
        Ok(!delivery.is_waiting(&group)? as jboolean)
    })
}

/// # Safety
/// See [`delivery`].
#[no_mangle]
unsafe extern "system" fn Java_chat_haydn_shared_QuilibriumNative_forServer(
    mut env: JNIEnv,
    _: JClass,
    handle: jlong,
    group: JString,
    all: jboolean,
) -> jobjectArray {
    let delivery = unsafe { delivery(handle) };
    run(&mut env, std::ptr::null_mut(), |env| {
        let requests = delivery.for_server(&text(env, &group)?, all != 0)?;
        byte_arrays(env, &requests)
    })
}

/// # Safety
/// See [`delivery`].
#[no_mangle]
unsafe extern "system" fn Java_chat_haydn_shared_QuilibriumNative_handedOver(
    mut env: JNIEnv,
    _: JClass,
    handle: jlong,
    group: JString,
    request: JByteArray,
) {
    let delivery = unsafe { delivery(handle) };
    run(&mut env, (), |env| delivery.handed_over(&text(env, &group)?, &env.convert_byte_array(&request)?))
}

/// # Safety
/// See [`delivery`].
#[no_mangle]
unsafe extern "system" fn Java_chat_haydn_shared_QuilibriumNative_wasRead(
    mut env: JNIEnv,
    _: JClass,
    handle: jlong,
    group: JString,
    count: jlong,
) {
    let delivery = unsafe { delivery(handle) };
    run(&mut env, (), |env| delivery.was_read(&text(env, &group)?, count as u64))
}

/// # Safety
/// See [`delivery`].
#[no_mangle]
unsafe extern "system" fn Java_chat_haydn_shared_QuilibriumNative_setProxy(mut env: JNIEnv, _: JClass, handle: jlong, proxy: JString) {
    let delivery = unsafe { delivery(handle) };
    run(&mut env, (), |env| {
        let proxy = text(env, &proxy)?;
        delivery.set_proxy((!proxy.is_empty()).then_some(proxy));
        Ok(())
    })
}

/// # Safety
/// See [`delivery`].
#[no_mangle]
unsafe extern "system" fn Java_chat_haydn_shared_QuilibriumNative_networkChanged(mut env: JNIEnv, _: JClass, handle: jlong) {
    let delivery = unsafe { delivery(handle) };
    run(&mut env, (), |_| {
        delivery.network_changed();
        Ok(())
    })
}

/// # Safety
/// See [`delivery`].
#[no_mangle]
unsafe extern "system" fn Java_chat_haydn_shared_QuilibriumNative_cleanUp(mut env: JNIEnv, _: JClass, handle: jlong) {
    let delivery = unsafe { delivery(handle) };
    run(&mut env, (), |_| delivery.clean_up())
}

/// # Safety
/// See [`delivery`].
#[no_mangle]
unsafe extern "system" fn Java_chat_haydn_shared_QuilibriumNative_chats(mut env: JNIEnv, _: JClass, handle: jlong) -> jstring {
    let delivery = unsafe { delivery(handle) };
    run(&mut env, std::ptr::null_mut(), |env| {
        let groups: Vec<String> = delivery.chats()?.into_iter().map(|chat| chat.group).collect();
        let answer = serde_json::to_string(&groups).map_err(|_| Error::Other("can't be written"))?;
        Ok(env.new_string(answer)?.into_raw())
    })
}

/// # Safety
/// See [`delivery`].
#[no_mangle]
unsafe extern "system" fn Java_chat_haydn_shared_QuilibriumNative_post(mut env: JNIEnv, _: JClass, handle: jlong, group: JString, letter: JByteArray) {
    let delivery = unsafe { delivery(handle) };
    run(&mut env, (), |env| delivery.post(&text(env, &group)?, &env.convert_byte_array(&letter)?))
}

/// # Safety
/// See [`delivery`].
#[no_mangle]
unsafe extern "system" fn Java_chat_haydn_shared_QuilibriumNative_letters(mut env: JNIEnv, _: JClass, handle: jlong, group: JString) -> jobjectArray {
    let delivery = unsafe { delivery(handle) };
    run(&mut env, std::ptr::null_mut(), |env| {
        // The number first, in 8 bytes.
        let letters: Vec<Vec<u8>> = delivery.letters(&text(env, &group)?)?.into_iter().map(|(number, letter)| [&number.to_be_bytes(), &letter[..]].concat()).collect();
        byte_arrays(env, &letters)
    })
}

/// # Safety
/// See [`delivery`].
#[no_mangle]
unsafe extern "system" fn Java_chat_haydn_shared_QuilibriumNative_took(mut env: JNIEnv, _: JClass, handle: jlong, group: JString, number: jlong) {
    let delivery = unsafe { delivery(handle) };
    run(&mut env, (), |env| delivery.took(&text(env, &group)?, number as u64))
}

/// Null if this phone doesn't know it either.
///
/// # Safety
/// See [`delivery`].
#[no_mangle]
unsafe extern "system" fn Java_chat_haydn_shared_QuilibriumNative_registration(mut env: JNIEnv, _: JClass, handle: jlong, group: JString) -> jbyteArray {
    let delivery = unsafe { delivery(handle) };
    run(&mut env, std::ptr::null_mut(), |env| {
        let request = delivery.registration(&text(env, &group)?)?;
        Ok(match request {
            Some(request) => env.byte_array_from_slice(&request)?.into_raw(),
            None => std::ptr::null_mut(),
        })
    })
}

#[no_mangle]
extern "system" fn Java_chat_haydn_shared_QuilibriumNative_merge(
    mut env: JNIEnv,
    _: JClass,
    request: JByteArray,
    own: JByteArray,
    server: JByteArray,
) -> jbyteArray {
    run(&mut env, std::ptr::null_mut(), |env| {
        let [request, own, server] = [request, own, server].map(|bytes| env.convert_byte_array(&bytes));
        Ok(env.byte_array_from_slice(&merge(&request?, &own?, &server?))?.into_raw())
    })
}

/// `VoucherNative.kt`. For each: the number, what hides it, and what the server may see, 32 bytes each.
#[no_mangle]
extern "system" fn Java_chat_haydn_shared_VoucherNative_hide(mut env: JNIEnv, _: JClass, count: jint) -> jbyteArray {
    run(&mut env, std::ptr::null_mut(), |env| {
        let mut all = Vec::new();
        for _ in 0..count {
            let (mut number, mut random) = ([0; 32], [0; 64]);
            OsRng.fill_bytes(&mut number);
            OsRng.fill_bytes(&mut random);
            let hidden = blind::hide(number, random);
            all.extend([hidden.input, hidden.blind.to_bytes(), hidden.shown].concat());
        }
        Ok(env.byte_array_from_slice(&all)?.into_raw())
    })
}

/// `hidden` as it came from `hide`. For each, 64 bytes that pay together with its number.
#[no_mangle]
extern "system" fn Java_chat_haydn_shared_VoucherNative_open(
    mut env: JNIEnv,
    _: JClass,
    key: JByteArray,
    hidden: JByteArray,
    signed: JByteArray,
    proof: JByteArray,
) -> jbyteArray {
    run(&mut env, std::ptr::null_mut(), |env| {
        let [key, hidden, signed, proof] = [key, hidden, signed, proof].map(|bytes| env.convert_byte_array(&bytes));
        let paid = blind::open(&key?, &hidden?, &signed?, &proof?).ok_or(Error::Other("the server signed with another key"))?;
        Ok(env.byte_array_from_slice(&paid)?.into_raw())
    })
}
